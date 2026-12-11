package com.example.agentflow.workflowexecution.persistence;

import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.time.OffsetDateTime;

/**
 * The tenant-scoped read projection of one {@code workflow_step_runs} row for the run's step list
 * API ({@code GET /api/v1/runs/{runId}/steps}, S16-02 WS3, plan §9.2): the safe, HTTP-boundary
 * fields of a step — its {@code stepKey} (the graph node it runs), its {@link WorkflowStepState},
 * its {@code attempt}, the safe error category ({@code errorCode} / {@code errorSummary}), the
 * redacted inline output ({@code outputInline}) with the {@code outputSchemaVersion} it was
 * checkpointed under, and the row timestamps.
 *
 * <p>The projection deliberately carries <b>no internal fields</b>: the {@code output_ref} value
 * (the object-storage reference of an externalized payload — its <em>presence</em> travels as the
 * {@code outputExternalized} boolean computed in the SQL, so the reference never leaves the
 * database), {@code input_hash}, the {@code lease_epoch} fence and {@code created_by} are not
 * selected at all. The {@code tenant_id} is not carried either — every lookup is scoped to the
 * parent run's {@code tenant_id} in the {@code JOIN ... WHERE} clause (invariant 1), so a
 * cross-tenant run yields no rows and is indistinguishable from a missing one.
 *
 * @param stepKey the graph node the step runs (the step's public identity within its run)
 * @param status the current step state, read from the {@code status} column
 * @param attempt the step's attempt number, read from the {@code attempt} column
 * @param errorCode the safe {@code ErrorClass} token of the step's fault, or {@code null}
 * @param errorSummary the short redacted reason for the fault, or {@code null}
 * @param outputInline the redacted inline step output, or {@code null} when the output was
 *     externalized or no output exists yet
 * @param outputExternalized {@code true} when the step's output is externalized to object storage
 *     (the {@code output_ref} is present; the reference value itself is never read into this
 *     projection)
 * @param outputSchemaVersion the step output-schema version the checkpoint was stored under, or
 *     {@code null} when no output exists yet
 * @param createdAt the instant the step row was created
 * @param updatedAt the instant the step row was last updated, or {@code null}
 */
public record StepReadRow(
    String stepKey,
    WorkflowStepState status,
    int attempt,
    String errorCode,
    String errorSummary,
    String outputInline,
    boolean outputExternalized,
    String outputSchemaVersion,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt) {}
