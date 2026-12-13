package com.example.agentflow.workflowexecution.persistence;

import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.workflowexecution.domain.Checkpoint;
import com.example.agentflow.workflowexecution.domain.ConflictException;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

/**
 * Tenant-scoped read / conditional-write path for the {@code workflow_step_runs} table, owned by
 * the {@code workflowexecution} module.
 *
 * <p>The step table stores no {@code tenant_id} and no optimistic-lock {@code version}: tenant
 * isolation flows through the parent run (a step references it through {@code run_id}, an FK to
 * {@code workflow_runs.id}), and the {@code lease_epoch} column is the fencing primitive instead of
 * a version (per {@code V3_3_6__create_workflow_runs_and_steps.sql}). So every read and every write
 * here joins {@code workflow_runs} and filters by the parent's {@code tenant_id} (invariant 1): a
 * cross-tenant step is indistinguishable from a missing one.
 *
 * <p>Every write is a conditional update guarded by the current {@code status} AND the current
 * {@code lease_epoch} (invariant 4 / fencing). A zero-rows update &mdash; the step is gone, the
 * parent run is a different tenant, the state no longer matches the domain gate, or the {@code
 * lease_epoch} fence has moved (another worker renewed the lease) &mdash; is mapped to a {@link
 * ConflictException} (409), so two competing step updates never silently overwrite each other.
 *
 * <p>The bean is only registered when a {@link DataSource} exists
 * ({@code @ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue =
 * "true")}), so the application still boots without a database (S01-02); the transition service
 * fails loudly (reports {@code 503}) when the repository is absent.
 */
@Repository
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class WorkflowStepRunRepository {

  private static final String TABLE = "workflow_step_runs";

  /** JSON codec for the {@code output_ref} payload (S07-07, the large-payload path). */
  private static final ObjectMapper REF_MAPPER = new ObjectMapper();

  private final JdbcTemplate jdbc;

  public WorkflowStepRunRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Read a step's transition decision data by its pair {@code (run_id, step_key)} scoped to the
   * parent run's tenant. The {@code tenant_id} predicate is part of the {@code JOIN ... WHERE}
   * clause (invariant 1), so a step whose parent run belongs to another tenant returns {@link
   * Optional#empty()} &mdash; indistinguishable from a missing step.
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run the step belongs to
   * @param stepKey the graph node the step runs
   * @return the snapshot, or {@link Optional#empty()} when no step matches for this tenant
   */
  public Optional<StepStateSnapshot> findState(UUID tenantId, UUID runId, String stepKey) {
    List<StepStateSnapshot> results =
        jdbc.query(
            "SELECT s.id, s.status, s.lease_epoch FROM "
                + TABLE
                + " s JOIN workflow_runs r ON s.run_id = r.id"
                + " WHERE s.run_id = ? AND s.step_key = ? AND r.tenant_id = ?",
            (rs, rowNum) ->
                new StepStateSnapshot(
                    rs.getString("id"),
                    WorkflowStepState.valueOf(rs.getString("status")),
                    rs.getInt("lease_epoch")),
            runId,
            stepKey,
            tenantId);
    return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
  }

  /**
   * 6-argument transition, kept for the existing callers and tests; records no error metadata. The
   * error-recording overload is used to persist a step's {@link
   * com.example.agentflow.common.ErrorClass} and safe reason when the step fails (S07-11); both
   * share the single conditional update below.
   */
  public void transition(
      UUID runId,
      UUID tenantId,
      String stepKey,
      WorkflowStepState expectedState,
      int expectedLeaseEpoch,
      WorkflowStepState next) {
    transition(runId, tenantId, stepKey, expectedState, expectedLeaseEpoch, next, null, null);
  }

  /**
   * Transition a step from {@code expectedState} to {@code next} under a lease check and a single
   * conditional update (invariants 2 and 4), recording the error metadata of a fault and leaving
   * the retry deadline untouched ({@code null}): the 9-arg overload below owns the deadline CASE.
   *
   * <p>{@code errorCode} / {@code errorSummary} are written only when non-null (COALESCE), so a
   * transition that carries no error (a retry or a success) never clobbers the error a previous
   * failed attempt left; the error is set on the faulting transition and cleared by the {@code
   * S07-14} attempt-lifecycle. This is how {@code workflowexecution} persists the {@link
   * com.example.agentflow.common.ErrorClass} token and the short redacted reason for a step that
   * failed (S07-11).
   *
   * @param errorCode the {@code ErrorClass#errorClass()} token for {@code next} (nullable)
   * @param errorSummary the short redacted description ({@code null} or blank preserves the
   *     existing value)
   */
  public void transition(
      UUID runId,
      UUID tenantId,
      String stepKey,
      WorkflowStepState expectedState,
      int expectedLeaseEpoch,
      WorkflowStepState next,
      String errorCode,
      String errorSummary) {
    transition(
        runId,
        tenantId,
        stepKey,
        expectedState,
        expectedLeaseEpoch,
        next,
        errorCode,
        errorSummary,
        null);
  }

  /**
   * Transition a step from {@code expectedState} to {@code next} under a lease check and a single
   * conditional update (invariants 2 and 4), recording the error metadata of a fault (S07-11) and —
   * when the step enters {@code RETRY_WAIT} — its backoff deadline (S16-20).
   *
   * <p>{@code errorCode} / {@code errorSummary} are written only when non-null (COALESCE), so a
   * transition that carries no error (a retry or a success) never clobbers the error a previous
   * failed attempt left; the error is set on the faulting transition and cleared by the {@code
   * S07-14} attempt-lifecycle.
   *
   * <p>The deadline column follows the {@code attempt_started_at} CASE pattern in the same guarded
   * write: {@code next_action_at} is set to {@code nextActionAt} when {@code next} is {@code
   * RETRY_WAIT} and cleared to {@code NULL} whenever the step leaves {@code RETRY_WAIT} (the
   * re-drive to {@code RUNNING} or a terminal outcome) — the column is non-NULL only while the step
   * waits (S16-20). Deadline and state are one durable fact (invariants 3/4): a step is never
   * parked without its deadline, and a deadline never outlives the wait.
   *
   * @param errorCode the {@code ErrorClass#errorClass()} token for {@code next} (nullable)
   * @param errorSummary the short redacted description ({@code null} or blank preserves the
   *     existing value)
   * @param nextActionAt the backoff deadline when {@code next} is {@code RETRY_WAIT} (S16-20);
   *     {@code null} otherwise (the CASE then binds NULL)
   */
  public void transition(
      UUID runId,
      UUID tenantId,
      String stepKey,
      WorkflowStepState expectedState,
      int expectedLeaseEpoch,
      WorkflowStepState next,
      String errorCode,
      String errorSummary,
      Instant nextActionAt) {
    int affected =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " s SET status = ?, updated_at = now()"
                + " , attempt_started_at = CASE WHEN ? THEN now() WHEN ? THEN NULL ELSE attempt_started_at END"
                + " , error_code = COALESCE(?, error_code)"
                + " , error_summary = COALESCE(?, error_summary)"
                // The CAST is required: PostgreSQL resolves an untyped parameter inside a CASE
                // to text, and the timestamptz assignment then fails (S16-20 IT finding).
                + " , next_action_at = CASE WHEN ? THEN CAST(? AS timestamptz) ELSE NULL END"
                + " FROM workflow_runs r"
                + " WHERE s.run_id = r.id AND r.tenant_id = ? AND s.run_id = ?"
                + " AND s.step_key = ? AND s.status = ? AND s.lease_epoch = ?",
            ps -> {
              boolean beginAttempt = next == WorkflowStepState.RUNNING;
              // An attempt concludes when the step leaves RUNNING: on a terminal outcome, or when
              // the re-claim reconciliation re-queues an orphaned in-flight step back to PENDING
              // (S16-04, ADR-031) — the crash-window marker must not survive the re-queue.
              boolean completeAttempt =
                  expectedState == WorkflowStepState.RUNNING
                      && (next.isTerminal() || next == WorkflowStepState.PENDING);
              // S16-20: the retry deadline is parked on entering RETRY_WAIT and cleared whenever
              // the step leaves it (the re-drive to RUNNING or a terminal outcome).
              boolean parkDeadline = next == WorkflowStepState.RETRY_WAIT;
              ps.setString(1, next.name());
              ps.setBoolean(2, beginAttempt);
              ps.setBoolean(3, completeAttempt);
              ps.setString(4, errorCode);
              ps.setString(5, errorSummary);
              ps.setBoolean(6, parkDeadline);
              if (nextActionAt == null) {
                ps.setNull(7, Types.TIMESTAMP_WITH_TIMEZONE);
              } else {
                // pgjdbc cannot map a bare Instant to TIMESTAMP_WITH_TIMEZONE; bind via
                // OffsetDateTime in UTC — the established pattern (ApprovalRepository,
                // KnowledgeBaseRepository; RunLeaseService/RunHeartbeatService likewise).
                ps.setObject(7, OffsetDateTime.ofInstant(nextActionAt, ZoneOffset.UTC));
              }
              ps.setObject(8, tenantId);
              ps.setObject(9, runId);
              ps.setString(10, stepKey);
              ps.setString(11, expectedState.name());
              ps.setInt(12, expectedLeaseEpoch);
            });
    if (affected == 0) {
      throw new ConflictException(
          "step '"
              + stepKey
              + "' on run "
              + runId
              + " is out of date (lease epoch "
              + expectedLeaseEpoch
              + ") or no longer in state '"
              + expectedState
              + "'");
    }
  }

  /**
   * The run's steps parked in {@code RETRY_WAIT} whose backoff deadline ({@code next_action_at})
   * has elapsed — the worker's retry pass re-drives exactly these (S16-20). The readiness resolver
   * only ever considers {@code PENDING} steps, so without this read a parked step is never
   * re-driven until some other event wakes the run.
   *
   * <p>Tenant isolation flows through the parent run join (invariant 1: {@code workflow_step_runs}
   * carries no {@code tenant_id} of its own), the deadline comparison uses the database clock
   * ({@code now()}, the repository convention), and the order is deterministic (by {@code
   * step_key}) so a repeated pass re-drives the same steps in the same order.
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run the steps belong to
   * @return the due steps' keys in deterministic order; empty when none is due
   */
  public List<String> findDueRetryWaitSteps(UUID tenantId, UUID runId) {
    return jdbc.query(
        "SELECT s.step_key FROM "
            + TABLE
            + " s JOIN workflow_runs r ON s.run_id = r.id"
            + " WHERE s.run_id = ? AND r.tenant_id = ? AND s.status = 'RETRY_WAIT'"
            + " AND s.next_action_at IS NOT NULL AND s.next_action_at <= now()"
            + " ORDER BY s.step_key",
        (rs, rowNum) -> rs.getString("step_key"),
        runId,
        tenantId);
  }

  /**
   * Persist a completed step's checkpoint (S07-07): in place, guarded by the parent run's {@code
   * tenant_id}, the current {@code lease_epoch} fence and the step being {@code SUCCEEDED}
   * (invariants 1 / 4 / 5). The output is written to {@code output_inline} and its schema version
   * to {@code output_schema_version}; {@code output_ref} is never written here, so it stays {@code
   * NULL} and the row satisfies the {@code output_ref / output_inline} mutual-exclusion CHECK added
   * by {@code V3_3_15__add_step_checkpoint_outputs.sql}. A zero-rows update &mdash; the step is
   * gone, the parent run is a different tenant, the step is not {@code SUCCEEDED}, or the {@code
   * lease_epoch} fence has moved &mdash; is mapped to a {@link ConflictException} (409), so a stale
   * or non-terminal worker can never persist a bogus checkpoint. The checkpoint is per {@code
   * (run_id, step_key)}, so it is never reused across runs.
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run the step belongs to
   * @param stepKey the graph node the step runs
   * @param expectedLeaseEpoch the fence the row must still hold
   * @param checkpoint the redacted output + its schema version to store
   * @throws ConflictException if zero rows match (missing / cross-tenant / not SUCCEEDED / stale
   *     lease epoch)
   */
  public void saveCheckpoint(
      UUID tenantId, UUID runId, String stepKey, int expectedLeaseEpoch, Checkpoint checkpoint) {
    int affected =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " s SET output_schema_version = ?, output_inline = ?, updated_at = now()"
                + " FROM workflow_runs r"
                + " WHERE s.run_id = r.id AND r.tenant_id = ? AND s.run_id = ?"
                + " AND s.step_key = ? AND s.status = 'SUCCEEDED' AND s.lease_epoch = ?",
            ps -> {
              ps.setString(1, checkpoint.schemaVersion());
              ps.setString(2, checkpoint.output());
              ps.setObject(3, tenantId);
              ps.setObject(4, runId);
              ps.setString(5, stepKey);
              ps.setInt(6, expectedLeaseEpoch);
            });
    if (affected == 0) {
      throw new ConflictException(
          "step '"
              + stepKey
              + "' on run "
              + runId
              + " is not checkpointable (not SUCCEEDED) or out of date (lease epoch "
              + expectedLeaseEpoch
              + ")");
    }
  }

  /**
   * Persist a large-payload checkpoint (S07-07): the object lives in object storage (the bytes are
   * externalized through {@code ObjectStoragePort} by the caller); this write keeps only the
   * reference — bucket, key, size, checksum, content type — in {@code output_ref} (as a JSON
   * document) plus the schema version in {@code output_schema_version}, leaving {@code
   * output_inline} {@code NULL} (the {@code output_ref / output_inline} mutual-exclusion CHECK,
   * V3_3_15). The write is guarded by the same tenant + {@code lease_epoch} fence + {@code
   * SUCCEEDED} step as {@link #saveCheckpoint}. A zero-rows update is mapped to a {@link
   * ConflictException}, so a stale or non-terminal worker can never persist a bogus checkpoint.
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run the step belongs to
   * @param stepKey the graph node the step runs
   * @param expectedLeaseEpoch the fence the row must still hold
   * @param schemaVersion the step output-schema version (the "still valid?" key)
   * @param reference the stored object reference (bucket, key, size, sha256, contentType) the
   *     caller already uploaded through the storage port
   * @throws ConflictException if zero rows match (missing / cross-tenant / not SUCCEEDED / stale
   *     lease epoch)
   */
  public void saveExternalCheckpoint(
      UUID tenantId,
      UUID runId,
      String stepKey,
      int expectedLeaseEpoch,
      String schemaVersion,
      ObjectReference reference) {
    String refJson;
    try {
      refJson = REF_MAPPER.writeValueAsString(reference);
    } catch (Exception e) {
      throw new IllegalArgumentException("cannot encode the checkpoint reference (S07-07)", e);
    }
    int affected =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " s SET output_schema_version = ?, output_ref = ?, output_inline = NULL,"
                + " updated_at = now()"
                + " FROM workflow_runs r"
                + " WHERE s.run_id = r.id AND r.tenant_id = ? AND s.run_id = ?"
                + " AND s.step_key = ? AND s.status = 'SUCCEEDED' AND s.lease_epoch = ?",
            ps -> {
              ps.setString(1, schemaVersion);
              ps.setString(2, refJson);
              ps.setObject(3, tenantId);
              ps.setObject(4, runId);
              ps.setString(5, stepKey);
              ps.setInt(6, expectedLeaseEpoch);
            });
    if (affected == 0) {
      throw new ConflictException(
          "step '"
              + stepKey
              + "' on run "
              + runId
              + " is not checkpointable (not SUCCEEDED) or out of date (lease epoch "
              + expectedLeaseEpoch
              + ")");
    }
  }

  /**
   * Read one step's row id, tenant-scoped (S07-07, the large-payload path). The checkpoint key is
   * derived from the step row's server-issued id, so the adapter asks for it before writing the
   * object — deterministic per step, never from a caller-supplied key.
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run the step belongs to
   * @param stepKey the graph node the step runs
   * @return the step row id, or {@link Optional#empty()} when no step matches for this tenant
   */
  public Optional<UUID> findStepId(UUID tenantId, UUID runId, String stepKey) {
    List<UUID> results =
        jdbc.query(
            "SELECT s.id FROM "
                + TABLE
                + " s JOIN workflow_runs r ON s.run_id = r.id"
                + " WHERE s.run_id = ? AND s.step_key = ? AND r.tenant_id = ?",
            (rs, rowNum) -> rs.getObject("id", UUID.class),
            runId,
            stepKey,
            tenantId);
    return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
  }

  /**
   * Read a completed step's stored checkpoint (S07-07), scoped to the parent run's tenant. The
   * {@code tenant_id} predicate is part of the {@code JOIN ... WHERE} clause (invariant 1), so a
   * step whose parent run belongs to another tenant returns {@link Optional#empty()} &mdash;
   * indistinguishable from a step that never completed. This backs the reuse decision: recovery
   * asks whether a matching checkpoint exists before re-executing the step. For a large-payload
   * checkpoint the {@code output_ref} JSON document is decoded (a corrupt row fails loudly rather
   * than being silently accepted as a missing checkpoint).
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run the step belongs to
   * @param stepKey the graph node the step runs
   * @return the checkpoint, or {@link Optional#empty()} when no step matches for this tenant
   */
  public Optional<CheckpointSnapshot> findCheckpoint(UUID tenantId, UUID runId, String stepKey) {
    List<CheckpointSnapshot> results =
        jdbc.query(
            "SELECT s.step_key, s.output_schema_version, s.output_inline, s.output_ref FROM "
                + TABLE
                + " s JOIN workflow_runs r ON s.run_id = r.id"
                + " WHERE s.run_id = ? AND s.step_key = ? AND r.tenant_id = ?",
            (rs, rowNum) -> {
              String outputInline = rs.getString("output_inline");
              String refJson = rs.getString("output_ref");
              Optional<ObjectReference> ref;
              if (refJson == null || refJson.isBlank()) {
                ref = Optional.empty();
              } else {
                try {
                  ref = Optional.ofNullable(REF_MAPPER.readValue(refJson, ObjectReference.class));
                } catch (Exception e) {
                  throw new IllegalStateException(
                      "stored checkpoint reference for step '"
                          + rs.getString("step_key")
                          + "' could not be decoded",
                      e);
                }
              }
              return new CheckpointSnapshot(
                  rs.getString("output_schema_version"), outputInline, ref);
            },
            runId,
            stepKey,
            tenantId);
    return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
  }

  /**
   * Materialize one {@code PENDING} step row for a graph node of a run (S07-08, the worker event
   * loop). The row references the run (an FK to {@code workflow_runs.id}); tenant isolation flows
   * through that parent — the worker only calls this for a run it has already verified is owned by
   * {@code tenantId} through the tenant-scoped {@code WorkflowRunRepository#findRun} lookup
   * (invariant 1), and every read joins {@code workflow_runs} again and re-checks the parent's
   * {@code tenant_id}. The {@code unique (run_id, step_key, attempt)} guard (S05-08) makes a second
   * materialization of the same node a collision rather than a silent duplicate; the worker
   * materializes each node at most once per run. The {@code lease_epoch} is seeded with the run's
   * claimed epoch (the worker passes the fence it just acquired) so the step's own fence matches
   * the epoch the worker then sends on its transitions (invariant 5).
   *
   * @param runId the run the step belongs to
   * @param tenantId the owning tenant, verified to own {@code runId} by the caller
   * @param stepKey the graph node the step runs
   * @param leaseEpoch the run's claimed lease epoch, seeded as the step fence
   * @param createdBy the actor recorded for the audit trail (nullable)
   */
  public void createStep(
      UUID runId, UUID tenantId, String stepKey, int leaseEpoch, String createdBy) {
    jdbc.update(
        "INSERT INTO "
            + TABLE
            + " (id, run_id, step_key, status, attempt, lease_epoch, created_by) "
            + "VALUES (?, ?, ?, 'PENDING', 1, ?, ?)",
        ps -> {
          ps.setObject(1, UUID.randomUUID());
          ps.setObject(2, runId);
          ps.setString(3, stepKey);
          ps.setInt(4, leaseEpoch);
          if (createdBy == null) {
            ps.setNull(5, Types.VARCHAR);
          } else {
            ps.setString(5, createdBy);
          }
        });
  }

  /**
   * Read every step row of a run with its status and fence, tenant-scoped (S07-08). The {@code
   * tenant_id} predicate is part of the {@code JOIN ... WHERE} clause (invariant 1), so a run owned
   * by another tenant is indistinguishable from a missing one and returns no rows. The ordering is
   * the node creation order, which for a freshly materialized run is the graph's definition order
   * (a stable, deterministic step-selection order).
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run whose step rows to list
   * @return the step rows ordered most-recent-first (empty when the run has no steps for this
   *     tenant)
   */
  public List<StepStatusRow> findStepStatuses(UUID tenantId, UUID runId) {
    List<StepStatusRow> results =
        jdbc.query(
            "SELECT s.step_key, s.status, s.lease_epoch FROM "
                + TABLE
                + " s "
                + "JOIN workflow_runs r ON s.run_id = r.id "
                + "WHERE s.run_id = ? AND r.tenant_id = ? ORDER BY s.created_at DESC",
            (rs, rowNum) ->
                new StepStatusRow(
                    rs.getString("step_key"),
                    WorkflowStepState.valueOf(rs.getString("status")),
                    rs.getInt("lease_epoch")),
            runId,
            tenantId);
    return results;
  }

  /**
   * Read the stored inline output of every {@code SUCCEEDED} step of a run, tenant-scoped (S07-08),
   * as a {@code step_key -> output} map the executor feeds into downstream nodes (the {@code input}
   * wiring of the DSL). The {@code tenant_id} predicate is part of the {@code JOIN ... WHERE}
   * clause (invariant 1); only {@code SUCCEEDED} steps with a non-null inline output are returned,
   * so a step that is not done (or whose output was externalized to an {@code output_ref}) is
   * absent.
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run whose completed outputs to read
   * @return the map, possibly empty (no completed step has an inline output yet)
   */
  public Map<String, String> findStepOutputs(UUID tenantId, UUID runId) {
    Map<String, String> outputs = new LinkedHashMap<>();
    jdbc.query(
        "SELECT s.step_key, s.output_inline FROM "
            + TABLE
            + " s "
            + "JOIN workflow_runs r ON s.run_id = r.id "
            + "WHERE s.run_id = ? AND r.tenant_id = ? AND s.status = 'SUCCEEDED' "
            + "AND s.output_inline IS NOT NULL",
        (rs, rowNum) -> outputs.put(rs.getString("step_key"), rs.getString("output_inline")),
        runId,
        tenantId);
    return outputs;
  }

  /**
   * Read one page of a run's step rows, tenant-scoped, for the run's step-list API (S16-02 WS3,
   * plan §9.2). The {@code tenant_id} predicate is part of the {@code JOIN ... WHERE} clause
   * (invariant 1), so a run owned by another tenant yields no rows — indistinguishable from a run
   * with no steps.
   *
   * <p>The ordering is {@code created_at ASC, step_key ASC}: the node creation order — for a
   * freshly materialized run, the graph's definition order — with the {@code step_key} as the
   * deterministic tie-break (steps materialized in one worker pass share the transaction timestamp,
   * so the tie-break is what makes the order total and stable across pages). The page is bounded by
   * {@code size} rows starting at {@code offset}.
   *
   * <p>The projection carries only the safe HTTP-boundary fields ({@link StepReadRow}): the {@code
   * output_ref} value is never selected — its presence travels as the {@code output_externalized}
   * boolean computed in the SQL itself, so the internal storage reference never leaves the database
   * (the repo's no-internal-keys-at-the-HTTP-boundary convention).
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run whose step rows to list
   * @param size the maximum number of rows in the page (the caller caps it)
   * @param offset the number of rows to skip (the caller computes it from the page index)
   * @return the step rows of the page, in {@code created_at ASC, step_key ASC} order (empty when
   *     the run has no steps for this tenant or the page is past the end)
   */
  public List<StepReadRow> findStepPage(UUID tenantId, UUID runId, int size, int offset) {
    return jdbc.query(
        "SELECT s.step_key, s.status, s.attempt, s.error_code, s.error_summary,"
            + " s.output_inline, s.output_schema_version, s.created_at, s.updated_at,"
            + " (s.output_ref IS NOT NULL) AS output_externalized"
            + " FROM "
            + TABLE
            + " s"
            + " JOIN workflow_runs r ON s.run_id = r.id"
            + " WHERE s.run_id = ? AND r.tenant_id = ?"
            + " ORDER BY s.created_at ASC, s.step_key ASC"
            + " LIMIT ? OFFSET ?",
        (rs, rowNum) ->
            new StepReadRow(
                rs.getString("step_key"),
                WorkflowStepState.valueOf(rs.getString("status")),
                rs.getInt("attempt"),
                rs.getString("error_code"),
                rs.getString("error_summary"),
                rs.getString("output_inline"),
                rs.getBoolean("output_externalized"),
                rs.getString("output_schema_version"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class)),
        runId,
        tenantId,
        size,
        offset);
  }

  /**
   * Count a run's step rows, tenant-scoped — the pagination metadata companion of {@link
   * #findStepPage} (S16-02 WS3). The {@code tenant_id} predicate is part of the {@code JOIN ...
   * WHERE} clause (invariant 1): a run owned by another tenant counts zero steps, exactly like a
   * run with no steps.
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run whose step rows to count
   * @return the number of step rows of the run for this tenant
   */
  public long countSteps(UUID tenantId, UUID runId) {
    Long count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM "
                + TABLE
                + " s JOIN workflow_runs r ON s.run_id = r.id"
                + " WHERE s.run_id = ? AND r.tenant_id = ?",
            Long.class,
            runId,
            tenantId);
    return count == null ? 0L : count;
  }

  /**
   * Read every large-payload (externalized) checkpoint of a run, tenant-scoped, keyed by step key
   * (S07-07). This complements {@link #findStepOutputs}: the inline half comes from the inline map;
   * this query returns the reference half so the caller can load and verify the payloads, without a
   * lookup per step.
   *
   * <p>The {@code tenant_id} predicate is part of the {@code JOIN ... WHERE} clause (invariant 1),
   * so a step whose parent run belongs to another tenant is invisible — a cross-tenant run yields
   * an empty map, never a partial one. A stored row whose {@code output_ref} cannot be decoded
   * throws an {@link IllegalStateException}: a corrupt reference is a data-integrity fault and must
   * fail loudly, never be silently skipped (the caller re-drives the run).
   *
   * @param tenantId the owning tenant (matched against the parent run in the {@code WHERE})
   * @param runId the run the checkpoints belong to
   * @return the external checkpoints keyed by step key (one per step; insertion order follows the
   *     storage row order); never {@code null}
   */
  public Map<String, CheckpointSnapshot> findExternalCheckpoints(UUID tenantId, UUID runId) {
    Map<String, CheckpointSnapshot> external = new LinkedHashMap<>();
    jdbc.query(
        "SELECT s.step_key, s.output_schema_version, s.output_ref FROM "
            + TABLE
            + " s "
            + "JOIN workflow_runs r ON s.run_id = r.id "
            + "WHERE s.run_id = ? AND r.tenant_id = ? AND s.status = 'SUCCEEDED' "
            + "AND s.output_ref IS NOT NULL",
        (rs, rowNum) -> {
          String stepKey = rs.getString("step_key");
          String schemaVersion = rs.getString("output_schema_version");
          String refJson = rs.getString("output_ref");
          ObjectReference ref;
          try {
            ref = REF_MAPPER.readValue(refJson, ObjectReference.class);
          } catch (Exception e) {
            throw new IllegalStateException(
                "stored external checkpoint reference for step '"
                    + stepKey
                    + "' could not be decoded",
                e);
          }
          return external.put(
              stepKey, new CheckpointSnapshot(schemaVersion, null, Optional.ofNullable(ref)));
        },
        runId,
        tenantId);
    return external;
  }
}
