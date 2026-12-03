package com.example.agentflow.workflowexecution.application;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import com.example.agentflow.storage.OpenedObject;
import com.example.agentflow.workflowexecution.domain.Checkpoint;
import com.example.agentflow.workflowexecution.domain.CheckpointObjectKey;
import com.example.agentflow.workflowexecution.persistence.CheckpointSnapshot;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The per-step checkpoint seam (S07-07, glossary "Checkpoint"). It is the single place a completed
 * step's output is turned into a reusable, redacted, size-bounded checkpoint, and the single place
 * recovery asks "is this step's result still valid?". The worker calls {@link #saveCheckpoint}
 * after it transitions a step to {@code SUCCEEDED}, and {@link #loadExternalOutputs} / {@link
 * #canReuseCheckpoint} on recovery.
 *
 * <p>Bean gating (S01-02): the checkpoint feature is only present when a database is configured, so
 * the application still boots without one. The step repository is
 * {@code @ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue =
 * "true")}; when no database is configured this whole bean is absent, so the checkpoint methods are
 * never called &mdash; there is no step repository to persist or read a checkpoint from. The
 * object-storage port is <b>optional</b>: when no {@link ObjectStoragePort} bean is wired (a
 * DB-less / storage-less skeleton, or a deploy without a Garage configured), the large-payload path
 * degrades honestly &mdash; a too-large output is <em>not</em> persisted and recovery re-executes
 * the step &mdash; rather than the application failing to boot.
 *
 * <p>Each {@link #saveCheckpoint} call:
 *
 * <ol>
 *   <li>redacts the raw output through {@link CheckpointRedactor} (invariant 8) so no secret lands
 *       in the row or in object storage;
 *   <li>bounds the redacted output to {@code agentflow.checkpoint.max-inline-bytes}: an output that
 *       fits is persisted inline (the small, hot path a pure step such as a calculator result
 *       takes); one that does not fit is externalized through {@link ObjectStoragePort} &mdash; the
 *       payload bytes go to object storage under a server-generated tenant-scoped key and only the
 *       reference (bucket, key, size, checksum, content type) is persisted, in the same guarded
 *       conditional UPDATE as the inline path; and
 *   <li>persists through {@link WorkflowStepRunRepository#saveCheckpoint} / {@link
 *       WorkflowStepRunRepository#saveExternalCheckpoint}, which both guard the write by the
 *       tenant, the {@code lease_epoch} fence and the step being {@code SUCCEEDED} (invariants 1 /
 *       4 / 5).
 * </ol>
 *
 * <p>The large path's write is <b>not</b> one DB transaction with the upload &mdash; the object
 * upload is a network call and must never hold a pooled connection. The two writes (object upload,
 * then the guarded row update) are sequenced put-then-persist, and on any failure after the put the
 * object is deleted <b>best-effort</b> (ADR-024 §9: no untracked object bytes persist); the
 * original failure is always rethrown so the worker can classify it. Neither write is idempotent on
 * purpose &mdash; the row write is the fencing record and the storage write is a replace-on-repeat
 * upsert; a retry of an already-persisted checkpoint replaces the object and re-persists the same
 * reference.
 *
 * <p>Each {@link #loadExternalOutputs} call answers the downstream-wiring read path: it loads and
 * verifies the external-checkpointed outputs of a run (the inline half comes from the repository's
 * {@code findStepOutputs}), so the input mapping sees large payloads too. The same schema-version
 * strictness applies as {@link #canReuseCheckpoint}: a stale-schema checkpoint is never replayed.
 */
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
@Service
public class CheckpointAdapter {

  private static final Logger log = LoggerFactory.getLogger(CheckpointAdapter.class);

  /** The media type persisted alongside a checkpoint object — opaque bytes, never a hint. */
  private static final String CHECKPOINT_CONTENT_TYPE = "application/octet-stream";

  private final WorkflowStepRunRepository stepRepository;
  private final AgentFlowProperties properties;
  private final ObjectStoragePort storagePort;

  /**
   * @param stepRepository the tenant-scoped step repository (the bean is only present when a
   *     database is configured)
   * @param properties the validated application configuration
   * @param storagePort the optional object-storage port; may be {@code null} when no provider is
   *     wired, in which case the large-payload path degrades to non-reusable
   */
  @org.springframework.beans.factory.annotation.Autowired
  public CheckpointAdapter(
      WorkflowStepRunRepository stepRepository,
      AgentFlowProperties properties,
      ObjectProvider<ObjectStoragePort> storagePort) {
    this.stepRepository = Objects.requireNonNull(stepRepository, "stepRepository must not be null");
    this.properties = Objects.requireNonNull(properties, "properties must not be null");
    this.storagePort = storagePort == null ? null : storagePort.getIfAvailable();
  }

  /**
   * Test/seam convenience constructor without an object-storage port (the large-payload path is
   * then absent). Mirrors the optional-dependency idiom: a caller without a port simply cannot
   * externalize.
   *
   * @param stepRepository the tenant-scoped step repository
   * @param properties the validated application configuration
   */
  public CheckpointAdapter(
      WorkflowStepRunRepository stepRepository, AgentFlowProperties properties) {
    this(stepRepository, properties, (ObjectProvider<ObjectStoragePort>) null);
  }

  /**
   * Test/seam convenience constructor taking the object-storage port directly ({@code null} is a
   * valid value — the large-payload path degrades to non-reusable). Spring never auto-wires this
   * constructor (the {@code ObjectProvider} constructor is the one {@code @Autowired}); it exists
   * so a caller can pass the port explicitly.
   *
   * @param stepRepository the tenant-scoped step repository
   * @param properties the validated application configuration
   * @param storagePort the object-storage port; may be {@code null}
   */
  public CheckpointAdapter(
      WorkflowStepRunRepository stepRepository,
      AgentFlowProperties properties,
      ObjectStoragePort storagePort) {
    this.stepRepository = Objects.requireNonNull(stepRepository, "stepRepository must not be null");
    this.properties = Objects.requireNonNull(properties, "properties must not be null");
    this.storagePort = storagePort;
  }

  /**
   * Redact, size-bound and persist a completed step's output as a checkpoint.
   *
   * <p>No-op (nothing is persisted) when the output is {@code null} or empty after redaction. A
   * redacted output that fits the inline bound is persisted inline; one that does not is
   * externalized through the object-storage port (S07-07). When no port is wired, a large output is
   * not persisted at all — the step is treated as non-reusable and will be re-executed on recovery.
   *
   * <p>A successful write returns silently. A rejected write (a lost race, an expired fence, a
   * storage failure) propagates so the caller can classify the failure — the checkpoint is a reuse
   * optimization, never a gate: the step's {@code SUCCEEDED} transition stands regardless.
   *
   * @param tenantId the owning tenant, from the verified security context (invariant 1)
   * @param runId the run the step belongs to
   * @param stepKey the graph node the step runs
   * @param expectedLeaseEpoch the fence the row must still hold
   * @param schemaVersion the current step output-schema version (the "still valid?" key)
   * @param rawOutput the raw step output (untrusted content); may be {@code null}
   */
  public void saveCheckpoint(
      UUID tenantId,
      UUID runId,
      String stepKey,
      int expectedLeaseEpoch,
      String schemaVersion,
      String rawOutput) {
    String safe = CheckpointRedactor.redact(rawOutput);
    if (safe == null || safe.isEmpty()) {
      return;
    }
    int maxInline = properties.getCheckpoint().getMaxInlineBytes();
    if (safe.length() <= maxInline) {
      stepRepository.saveCheckpoint(
          tenantId, runId, stepKey, expectedLeaseEpoch, Checkpoint.of(schemaVersion, safe));
      return;
    }
    saveLargeCheckpoint(tenantId, runId, stepKey, expectedLeaseEpoch, schemaVersion, safe);
  }

  /**
   * Externalize a large checkpoint payload through the object-storage port (S07-07): put the bytes
   * under a server-generated tenant-scoped key, then persist the reference through the guarded row
   * write.
   *
   * <p>On any failure after the put — an unresolvable step row, a rejected guarded write, a storage
   * failure — the object is deleted <b>best-effort</b> (ADR-024 §9: no untracked object bytes
   * persist); the cleanup is never allowed to mask the original failure, which is always rethrown
   * so the worker can classify it (a storage outage is transient, a rejected write is a fence
   * failure). When the step row cannot be resolved the throw happens before any cleanup — nothing
   * was uploaded yet.
   *
   * @throws IllegalStateException if the step row cannot be resolved (the key cannot be built) —
   *     the caller must treat this as a permanent misconfiguration, not a storage fault
   * @throws ObjectStorageException on a storage-path failure (the original failure is rethrown)
   */
  private void saveLargeCheckpoint(
      UUID tenantId,
      UUID runId,
      String stepKey,
      int expectedLeaseEpoch,
      String schemaVersion,
      String safe) {
    if (storagePort == null) {
      log.warn(
          "step '{}' output is {} bytes (inline bound {} bytes) and no object-storage port is wired; the checkpoint is not persisted (S07-07 large path)",
          stepKey,
          safe.length(),
          properties.getCheckpoint().getMaxInlineBytes());
      return;
    }
    UUID stepRunId =
        stepRepository
            .findStepId(tenantId, runId, stepKey)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "step '"
                            + stepKey
                            + "' on run "
                            + runId
                            + " has no row to build the checkpoint key from"));
    String key = CheckpointObjectKey.of(tenantId, runId, stepRunId).value();
    byte[] bytes = safe.getBytes(StandardCharsets.UTF_8);
    String sha256 = sha256Hex(bytes);
    try {
      ObjectReference reference =
          storagePort.put(
              new CreateObjectRequest(
                  key,
                  new ByteArrayInputStream(bytes),
                  CHECKPOINT_CONTENT_TYPE,
                  (long) bytes.length,
                  sha256,
                  Map.of()));
      stepRepository.saveExternalCheckpoint(
          tenantId, runId, stepKey, expectedLeaseEpoch, schemaVersion, reference);
    } catch (Throwable failure) {
      // The object exists (or the put may have left one behind) and the checkpoint row was not
      // persisted: a crash/retry here must not leave an untracked object behind (ADR-024 §9). The
      // delete is best-effort — a cleanup fault is logged, never allowed to mask the original.
      try {
        storagePort.delete(key);
      } catch (Exception cleanupFault) {
        log.warn(
            "orphan checkpoint cleanup for step '{}' failed (non-fatal): {}",
            stepKey,
            CheckpointRedactor.redact(cleanupFault.toString()));
      }
      throw failure;
    }
  }

  /**
   * Load the external-checkpointed outputs of a run, tenant-scoped and size-verified, for the
   * downstream input wiring (S07-07). The inline half comes from the repository's {@code
   * findStepOutputs}; this method complements it.
   *
   * <p>A checkpoint whose stored schema version does not match {@code currentSchemaVersion} — or
   * whose stored reference is missing or undecodable — is skipped (invariant 13: a stale-schema
   * checkpoint is not replayed; it must not be handed to the wiring either). A storage fault
   * (unavailable, timeout) propagates as an {@link ObjectStorageException} — the worker treats it
   * as a transient fault and leaves the run for the next poll instead of closing it. An integrity
   * failure (truncated or hash-mismatched payload) throws {@link ObjectStorageException} with
   * {@link ObjectStorageErrorCode#PERMANENT_FAILURE} — corrupt bytes must fail loudly, never be
   * replayed as the step's output.
   *
   * @param tenantId the owning tenant, from the verified security context (invariant 1)
   * @param runId the run the checkpoints belong to
   * @param currentSchemaVersion the step's current output-schema version
   * @return the external outputs keyed by step key (insertion order follows the storage row order)
   * @throws ObjectStorageException on a storage-path fault, or on an integrity failure
   * @throws IllegalStateException on a corrupt stored reference (the row itself is not decodable)
   */
  public Map<String, String> loadExternalOutputs(
      UUID tenantId, UUID runId, String currentSchemaVersion) {
    Map<String, CheckpointSnapshot> external =
        stepRepository.findExternalCheckpoints(tenantId, runId);
    if (external.isEmpty()) {
      return Map.of();
    }
    Map<String, String> outputs = new LinkedHashMap<>();
    for (Map.Entry<String, CheckpointSnapshot> entry : external.entrySet()) {
      String stepKey = entry.getKey();
      CheckpointSnapshot snapshot = entry.getValue();
      if (currentSchemaVersion == null
          || snapshot.schemaVersion() == null
          || !snapshot.schemaVersion().equals(currentSchemaVersion)
          || !snapshot.ref().isPresent()) {
        continue;
      }
      outputs.put(stepKey, readVerifiedOutput(snapshot.ref().get(), stepKey));
    }
    return outputs;
  }

  /**
   * Read a stored external checkpoint payload, verify it against the reference (length + SHA-256)
   * and return it as UTF-8 text. The read is bounded by the declared size — the stream is never
   * loaded unbounded (the contract's bounded-memory rule: no operation may require the whole object
   * to fit in heap; the declared size is bounded by the step-output bound).
   *
   * @param ref the stored object reference (already validated by the repository)
   * @param stepKey the step this payload belongs to (for the safe error message)
   * @return the payload as UTF-8 text
   * @throws ObjectStorageException with {@link ObjectStorageErrorCode#UNAVAILABLE} on a transient
   *     read fault, with {@link ObjectStorageErrorCode#PERMANENT_FAILURE} on a truncated or
   *     hash-mismatched payload
   */
  private String readVerifiedOutput(ObjectReference ref, String stepKey) {
    if (storagePort == null) {
      throw new IllegalStateException(
          "no object-storage port is wired; cannot load the external checkpoint for step '"
              + stepKey
              + "'");
    }
    long declared = ref.size();
    // The stored reference is server-written, but the row is not strictly trusted: a declared size
    // outside the step-output bound means the row is corrupt, and reading it must fail loudly
    // rather than allocate or replay the payload.
    long maxOutputBytes = properties.getExecution().getMaxOutputBytes();
    if (declared < 0 || declared > maxOutputBytes) {
      throw new ObjectStorageException(
          ObjectStorageErrorCode.PERMANENT_FAILURE,
          "external checkpoint payload for step '"
              + stepKey
              + "' declares an out-of-range size ("
              + declared
              + " bytes, bound "
              + maxOutputBytes
              + ")");
    }
    byte[] buffer = new byte[(int) declared];
    try (OpenedObject opened = storagePort.get(ref.key())) {
      InputStream stream = opened.stream();
      int offset = 0;
      while (offset < buffer.length) {
        int read = stream.read(buffer, offset, buffer.length - offset);
        if (read == -1) {
          break;
        }
        offset += read;
      }
      if (offset != buffer.length) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.PERMANENT_FAILURE,
            "external checkpoint payload for step '"
                + stepKey
                + "' is truncated (expected "
                + declared
                + " bytes, read "
                + offset
                + ")");
      }
      if (!sha256Hex(buffer).equals(ref.sha256())) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.PERMANENT_FAILURE,
            "external checkpoint payload for step '" + stepKey + "' failed integrity verification");
      }
      return new String(buffer, StandardCharsets.UTF_8);
    } catch (IOException | UncheckedIOException e) {
      throw new ObjectStorageException(
          ObjectStorageErrorCode.UNAVAILABLE,
          "external checkpoint payload for step '" + stepKey + "' could not be read",
          e);
    }
  }

  /**
   * Decide whether a completed step's stored checkpoint can satisfy the step again (S07-07
   * acceptance).
   *
   * <p>An inline checkpoint is usable when its schema matches; an externalized checkpoint is usable
   * when its schema matches and the stored object is still present — the reference alone is not
   * enough, because a missing object would be a trap. A stale-schema checkpoint is never reused
   * (invariant 13), and a missing port or missing object is treated as non-reusable.
   *
   * @param tenantId the owning tenant, from the verified security context (invariant 1)
   * @param runId the run the step belongs to
   * @param stepKey the graph node the step runs
   * @param currentSchemaVersion the step's current output-schema version
   * @return {@code true} only when a checkpoint exists for this tenant whose stored schema version
   *     matches {@code currentSchemaVersion} and whose payload is actually readable
   * @throws ObjectStorageException on a storage-path fault (a missing port degrades the answer to
   *     {@code false})
   */
  @Transactional(readOnly = true)
  public boolean canReuseCheckpoint(
      UUID tenantId, UUID runId, String stepKey, String currentSchemaVersion) {
    Optional<CheckpointSnapshot> stored = stepRepository.findCheckpoint(tenantId, runId, stepKey);
    return stored
        .map(
            cp -> {
              if (cp.schemaVersion() == null
                  || currentSchemaVersion == null
                  || !cp.schemaVersion().equals(currentSchemaVersion)) {
                return false;
              }
              if (cp.outputInline() != null) {
                return true;
              }
              if (!cp.ref().isPresent()) {
                return false;
              }
              if (storagePort == null) {
                return false;
              }
              return storagePort.head(cp.ref().get().key()).isPresent();
            })
        .orElse(false);
  }

  /** Lower-case hex SHA-256 of {@code bytes} — the same hex contract the storage port validates. */
  private static String sha256Hex(byte[] bytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(bytes);
      StringBuilder hex = new StringBuilder(hash.length * 2);
      for (byte b : hash) {
        hex.append(String.format("%02x", b));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is unavailable on this JVM", e);
    }
  }
}
