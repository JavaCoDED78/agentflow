package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import com.example.agentflow.storage.OpenedObject;
import com.example.agentflow.workflowexecution.domain.Checkpoint;
import com.example.agentflow.workflowexecution.persistence.CheckpointSnapshot;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

/**
 * Unit tests for {@link CheckpointAdapter} (S07-07): redact-before-persist, the inline size bound,
 * and the reuse decision (schema-version match + an inline output). The repository is a mock so the
 * redaction and size-decision logic is asserted without a database; the persistence + tenant scope
 * is covered by {@link WorkflowStepRunRepositoryTest} and the integration suite.
 */
class CheckpointAdapterTest {

  private final WorkflowStepRunRepository repository =
      Mockito.mock(WorkflowStepRunRepository.class);
  private final AgentFlowProperties properties = Mockito.mock(AgentFlowProperties.class);

  @BeforeEach
  void stubExecutionLimit() {
    // The adapter's read path caps the declared size at the step-output bound; the mock has no
    // execution limits by default (null), so stub it with the safe default instance.
    when(properties.getExecution()).thenReturn(new AgentFlowProperties.Execution());
  }

  @Test
  void save_persists_the_redacted_output_and_schema_version() {
    when(properties.getCheckpoint()).thenReturn(new AgentFlowProperties.Checkpoint());
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();

    adapter.saveCheckpoint(tenant, runId, "calculator", 2, "v3", "42");

    verify(repository).saveCheckpoint(tenant, runId, "calculator", 2, Checkpoint.of("v3", "42"));
  }

  @Test
  void save_redacts_before_it_persists() {
    when(properties.getCheckpoint()).thenReturn(new AgentFlowProperties.Checkpoint());
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    adapter.saveCheckpoint(
        UUID.randomUUID(), UUID.randomUUID(), "tool", 1, "v1", "Authorization: Bearer ***");

    // The adapter redacts before persisting (invariant 8): the Bearer token becomes [REDACTED]
    // while the scheme label is kept, so the row carries the redacted form of the raw output.
    String expectedOutput = CheckpointRedactor.redact("Authorization: Bearer ***");
    verify(repository)
        .saveCheckpoint(
            Mockito.any(),
            Mockito.any(),
            Mockito.any(),
            Mockito.anyInt(),
            Mockito.eq(Checkpoint.of("v1", expectedOutput)));
  }

  @Test
  void save_is_a_no_op_for_null_output() {
    when(properties.getCheckpoint()).thenReturn(new AgentFlowProperties.Checkpoint());
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    adapter.saveCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "tool", 1, "v1", null);

    verify(repository, never())
        .saveCheckpoint(
            Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.any());
  }

  @Test
  void save_is_a_no_op_for_empty_output() {
    when(properties.getCheckpoint()).thenReturn(new AgentFlowProperties.Checkpoint());
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    adapter.saveCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "tool", 1, "v1", "");

    verify(repository, never())
        .saveCheckpoint(
            Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.any());
  }

  @Test
  void save_is_a_no_op_when_redacted_output_exceeds_the_inline_bound() {
    // max inline = 4 characters; a 6-character redacted output does not fit and is externalized
    // (S15-06), so it is not persisted inline and is treated as non-reusable.
    AgentFlowProperties.Checkpoint checkpoint = Mockito.mock(AgentFlowProperties.Checkpoint.class);
    when(properties.getCheckpoint()).thenReturn(checkpoint);
    when(checkpoint.getMaxInlineBytes()).thenReturn(4);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    adapter.saveCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "tool", 1, "v1", "abcdef");

    verify(repository, never())
        .saveCheckpoint(
            Mockito.any(), Mockito.any(), Mockito.any(), Mockito.anyInt(), Mockito.any());
  }

  @Test
  void can_reuse_hits_only_when_the_schema_version_matches_an_inline_output() {
    when(repository.findCheckpoint(Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(Optional.of(new CheckpointSnapshot("v3", "42")));
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    assertThat(adapter.canReuseCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "calculator", "v3"))
        .isTrue();
  }

  @Test
  void can_reuse_misses_on_a_schema_version_mismatch() {
    // The step's output contract changed (v4 vs stored v3): reuse must re-execute, not return the
    // stale value (invariant 13 — the schema version is the "is the output still valid?" key).
    when(repository.findCheckpoint(Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(Optional.of(new CheckpointSnapshot("v3", "42")));
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    assertThat(adapter.canReuseCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "calculator", "v4"))
        .isFalse();
  }

  @Test
  void can_reuse_misses_when_no_checkpoint_exists() {
    when(repository.findCheckpoint(Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(Optional.empty());
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    assertThat(adapter.canReuseCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "calculator", "v3"))
        .isFalse();
  }

  @Test
  void can_reuse_misses_when_the_stored_output_is_not_inline() {
    // A checkpoint with only a schema version (output externalized to object storage) proves the
    // step ran but carries no inline value to reuse: recovery re-executes.
    when(repository.findCheckpoint(Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(Optional.of(new CheckpointSnapshot("v3", null)));
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties);

    assertThat(adapter.canReuseCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "calculator", "v3"))
        .isFalse();
  }

  // ── large-payload path (S07-07) ─────────────────────────────────────────────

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
      throw new IllegalStateException(e);
    }
  }

  private static String keyFor(UUID tenant, UUID run, UUID stepRunId) {
    return "checkpoints/" + tenant + "/" + run + "/" + stepRunId;
  }

  private static ObjectReference referenceFor(String key, byte[] bytes) {
    return new ObjectReference(
        "agentflow-checkpoints", key, "application/octet-stream", bytes.length, sha256Hex(bytes));
  }

  private static ObjectMetadata metadataFor(ObjectReference ref) {
    return new ObjectMetadata(
        ref.bucket(),
        ref.key(),
        ref.contentType(),
        ref.size(),
        ref.sha256(),
        Instant.now(),
        "etag-" + ref.sha256().substring(0, 8));
  }

  @Test
  void save_externalizes_a_large_output_and_persists_only_the_reference() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    AgentFlowProperties.Checkpoint checkpoint = new AgentFlowProperties.Checkpoint();
    checkpoint.setMaxInlineBytes(64); // force the large path
    when(properties.getCheckpoint()).thenReturn(checkpoint);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);
    String raw = "x".repeat(200);
    byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    when(repository.findStepId(tenant, runId, "calculator")).thenReturn(Optional.of(stepRunId));
    when(port.put(any(CreateObjectRequest.class))).thenReturn(reference);

    adapter.saveCheckpoint(tenant, runId, "calculator", 4, "v3", raw);

    ArgumentCaptor<CreateObjectRequest> requestCaptor =
        ArgumentCaptor.forClass(CreateObjectRequest.class);
    verify(port).put(requestCaptor.capture());
    assertThat(requestCaptor.getValue().key()).isEqualTo(key);
    assertThat(requestCaptor.getValue().contentType()).isEqualTo("application/octet-stream");
    assertThat(requestCaptor.getValue().contentLength()).isEqualTo((long) bytes.length);
    assertThat(requestCaptor.getValue().sha256()).isEqualTo(sha256Hex(bytes));
    verify(repository)
        .saveExternalCheckpoint(
            eq(tenant), eq(runId), eq("calculator"), eq(4), eq("v3"), eq(reference));
    verify(repository, never()).saveCheckpoint(any(), any(), any(), anyInt(), any());
  }

  @Test
  void save_external_path_cleans_up_and_rethrows_when_the_guarded_write_fails() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    AgentFlowProperties.Checkpoint checkpoint = new AgentFlowProperties.Checkpoint();
    checkpoint.setMaxInlineBytes(64);
    when(properties.getCheckpoint()).thenReturn(checkpoint);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);
    String raw = "y".repeat(200);
    byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    when(repository.findStepId(tenant, runId, "calculator")).thenReturn(Optional.of(stepRunId));
    when(port.put(any(CreateObjectRequest.class))).thenReturn(reference);
    Mockito.doThrow(new RuntimeException("fence lost"))
        .when(repository)
        .saveExternalCheckpoint(any(), any(), any(), anyInt(), any(), any());

    assertThatThrownBy(() -> adapter.saveCheckpoint(tenant, runId, "calculator", 1, "v3", raw))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("fence lost");

    verify(port).delete(key);
  }

  @Test
  void save_external_path_cleans_up_and_rethrows_when_the_put_fails() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    AgentFlowProperties.Checkpoint checkpoint = new AgentFlowProperties.Checkpoint();
    checkpoint.setMaxInlineBytes(64);
    when(properties.getCheckpoint()).thenReturn(checkpoint);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);
    String raw = "z".repeat(200);
    byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    when(repository.findStepId(tenant, runId, "calculator")).thenReturn(Optional.of(stepRunId));
    when(port.put(any(CreateObjectRequest.class)))
        .thenThrow(new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "boom"));

    assertThatThrownBy(() -> adapter.saveCheckpoint(tenant, runId, "calculator", 1, "v3", raw))
        .isInstanceOf(ObjectStorageException.class)
        .hasMessage("boom");

    verify(port).delete(key);
  }

  @Test
  void save_external_path_is_a_no_op_when_no_object_storage_port_is_wired() {
    AgentFlowProperties.Checkpoint checkpoint = new AgentFlowProperties.Checkpoint();
    checkpoint.setMaxInlineBytes(64);
    when(properties.getCheckpoint()).thenReturn(checkpoint);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties); // no port

    adapter.saveCheckpoint(
        UUID.randomUUID(), UUID.randomUUID(), "calculator", 1, "v3", "q".repeat(200));

    verify(repository, never()).saveExternalCheckpoint(any(), any(), any(), anyInt(), any(), any());
    verify(repository, never()).saveCheckpoint(any(), any(), any(), anyInt(), any());
  }

  @Test
  void save_external_path_throws_when_the_step_row_cannot_be_resolved() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    AgentFlowProperties.Checkpoint checkpoint = new AgentFlowProperties.Checkpoint();
    checkpoint.setMaxInlineBytes(64);
    when(properties.getCheckpoint()).thenReturn(checkpoint);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);
    when(repository.findStepId(any(), any(), any())).thenReturn(Optional.empty());

    assertThatThrownBy(
            () ->
                adapter.saveCheckpoint(
                    UUID.randomUUID(), UUID.randomUUID(), "calculator", 1, "v3", "q".repeat(200)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no row");

    verify(port, never()).put(any());
    verify(port, never()).delete(any());
  }

  // ── external-checkpoint reuse & load ────────────────────────────────────────

  @Test
  void can_reuse_hits_an_external_checkpoint_when_the_object_is_still_present() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    byte[] bytes = "payload".getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    when(repository.findCheckpoint(any(), any(), any()))
        .thenReturn(Optional.of(new CheckpointSnapshot("v3", null, Optional.of(reference))));
    when(port.head(key)).thenReturn(Optional.of(metadataFor(reference)));
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);

    assertThat(adapter.canReuseCheckpoint(tenant, runId, "calculator", "v3")).isTrue();
  }

  @Test
  void can_reuse_misses_an_external_checkpoint_when_the_object_is_gone() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    byte[] bytes = "payload".getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    when(repository.findCheckpoint(any(), any(), any()))
        .thenReturn(Optional.of(new CheckpointSnapshot("v3", null, Optional.of(reference))));
    when(port.head(key)).thenReturn(Optional.empty());
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);

    assertThat(adapter.canReuseCheckpoint(tenant, runId, "calculator", "v3")).isFalse();
  }

  @Test
  void can_reuse_misses_an_external_checkpoint_when_no_port_is_wired() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    byte[] bytes = "payload".getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    when(repository.findCheckpoint(any(), any(), any()))
        .thenReturn(Optional.of(new CheckpointSnapshot("v3", null, Optional.of(reference))));
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties); // no port

    assertThat(adapter.canReuseCheckpoint(tenant, runId, "calculator", "v3")).isFalse();
  }

  @Test
  void load_external_outputs_returns_the_verified_payload() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    byte[] bytes = "the-large-payload".getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    CheckpointSnapshot snapshot = new CheckpointSnapshot("v3", null, Optional.of(reference));
    Map<String, CheckpointSnapshot> stored = new LinkedHashMap<>();
    stored.put("calculator", snapshot);
    when(repository.findExternalCheckpoints(tenant, runId)).thenReturn(stored);
    OpenedObject opened = new OpenedObject(metadataFor(reference), new ByteArrayInputStream(bytes));
    when(port.get(key)).thenReturn(opened);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);

    Map<String, String> outputs = adapter.loadExternalOutputs(tenant, runId, "v3");

    assertThat(outputs).containsEntry("calculator", "the-large-payload");
  }

  @Test
  void load_external_outputs_skips_a_stale_schema_checkpoint() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    byte[] bytes = "payload".getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    ObjectReference reference = referenceFor(key, bytes);
    Map<String, CheckpointSnapshot> stored = new LinkedHashMap<>();
    stored.put("calculator", new CheckpointSnapshot("v3", null, Optional.of(reference)));
    when(repository.findExternalCheckpoints(tenant, runId)).thenReturn(stored);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);

    assertThat(adapter.loadExternalOutputs(tenant, runId, "v4")).isEmpty();
    verify(port, never()).get(any());
  }

  @Test
  void load_external_outputs_throws_on_an_integrity_failure() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    byte[] bytes = "tampered-payload".getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    // the declared sha256 belongs to a DIFFERENT payload than the bytes returned
    ObjectReference reference =
        new ObjectReference(
            "agentflow-checkpoints",
            key,
            "application/octet-stream",
            bytes.length,
            sha256Hex("some-other-payload".getBytes(StandardCharsets.UTF_8)));
    Map<String, CheckpointSnapshot> stored = new LinkedHashMap<>();
    stored.put("calculator", new CheckpointSnapshot("v3", null, Optional.of(reference)));
    when(repository.findExternalCheckpoints(tenant, runId)).thenReturn(stored);
    OpenedObject opened = new OpenedObject(metadataFor(reference), new ByteArrayInputStream(bytes));
    when(port.get(key)).thenReturn(opened);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);

    assertThatThrownBy(() -> adapter.loadExternalOutputs(tenant, runId, "v3"))
        .isInstanceOf(ObjectStorageException.class)
        .hasMessageContaining("integrity verification");
  }

  @Test
  void load_external_outputs_throws_on_a_truncated_payload() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    byte[] bytes = "payload".getBytes(StandardCharsets.UTF_8);
    String key = keyFor(tenant, runId, stepRunId);
    // declared size is 2x the bytes the adapter reads back → truncated payload
    ObjectReference reference =
        new ObjectReference(
            "agentflow-checkpoints",
            key,
            "application/octet-stream",
            bytes.length * 2L,
            sha256Hex(bytes));
    Map<String, CheckpointSnapshot> stored = new LinkedHashMap<>();
    stored.put("calculator", new CheckpointSnapshot("v3", null, Optional.of(reference)));
    when(repository.findExternalCheckpoints(tenant, runId)).thenReturn(stored);
    OpenedObject opened = new OpenedObject(metadataFor(reference), new ByteArrayInputStream(bytes));
    when(port.get(key)).thenReturn(opened);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);

    assertThatThrownBy(() -> adapter.loadExternalOutputs(tenant, runId, "v3"))
        .isInstanceOf(ObjectStorageException.class)
        .hasMessageContaining("truncated");
  }

  @Test
  void load_external_outputs_throws_on_an_out_of_range_declared_size() {
    ObjectStoragePort port = Mockito.mock(ObjectStoragePort.class);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    String key = keyFor(tenant, runId, stepRunId);
    // A corrupt row can declare a size far beyond the step-output bound — the adapter must refuse
    // before allocating rather than allocating or replaying the payload.
    ObjectReference reference =
        new ObjectReference(
            "agentflow-checkpoints",
            key,
            "application/octet-stream",
            Long.MAX_VALUE,
            sha256Hex(new byte[0]));
    Map<String, CheckpointSnapshot> stored = new LinkedHashMap<>();
    stored.put("calculator", new CheckpointSnapshot("v3", null, Optional.of(reference)));
    when(repository.findExternalCheckpoints(tenant, runId)).thenReturn(stored);
    CheckpointAdapter adapter = new CheckpointAdapter(repository, properties, port);

    assertThatThrownBy(() -> adapter.loadExternalOutputs(tenant, runId, "v3"))
        .isInstanceOf(ObjectStorageException.class)
        .hasMessageContaining("out-of-range");
    verify(port, never()).get(any());
  }
}
