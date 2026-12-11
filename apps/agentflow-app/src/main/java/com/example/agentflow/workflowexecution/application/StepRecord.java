package com.example.agentflow.workflowexecution.application;

import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.time.OffsetDateTime;

/**
 * The public API of one step of a run — the read DTO of {@code GET /api/v1/runs/{runId}/steps}
 * (S16-02 WS3, plan §9.2), assembled from the module's tenant-scoped {@code StepReadRow}
 * projection.
 *
 * <p>It carries the safe fields of one {@code workflow_step_runs} row: the {@code stepKey} (the
 * graph node the step runs — the step's public identity within its run), its {@code status} (the
 * {@link WorkflowStepState} name), its {@code attempt}, the safe error category ({@code errorCode}
 * — the {@code ErrorClass} token of the fault, and {@code errorSummary} — the short redacted
 * reason), the redacted inline step output ({@code outputInline}) with the {@code
 * outputSchemaVersion} it was checkpointed under, and the row timestamps.
 *
 * <p>Internal fields are deliberately <b>absent</b> (they are not fields of this record at all, so
 * they can never leak into the JSON): the {@code output_ref} value — the object-storage reference
 * of an externalized payload travels only as the {@code outputExternalized} marker (the repo's
 * no-internal-keys-at-the-HTTP-boundary convention, the same principle that keeps the
 * knowledge-base {@code object_key} out of the document-status API); the {@code input_hash}; the
 * {@code lease_epoch} fencing token; and {@code created_by}.
 *
 * @param stepKey the graph node the step runs (the step's public identity within its run)
 * @param status the current step state, the {@link WorkflowStepState} name
 * @param attempt the step's attempt number
 * @param errorCode the safe {@code ErrorClass} token of the step's fault, or {@code null} when the
 *     step carries no fault
 * @param errorSummary the short redacted reason for the fault, or {@code null}
 * @param outputInline the redacted inline step output, or {@code null} when the output was
 *     externalized or no output exists yet
 * @param outputExternalized {@code true} when the step's output is externalized to object storage
 *     (the reference value itself is never exposed — marker only)
 * @param outputSchemaVersion the step output-schema version the checkpoint was stored under, or
 *     {@code null} when no output exists yet
 * @param createdAt the instant the step row was created
 * @param updatedAt the instant the step row was last updated, or {@code null}
 */
public record StepRecord(
    String stepKey,
    String status,
    int attempt,
    String errorCode,
    String errorSummary,
    String outputInline,
    boolean outputExternalized,
    String outputSchemaVersion,
    OffsetDateTime createdAt,
    OffsetDateTime updatedAt) {}
