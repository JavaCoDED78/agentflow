package com.example.agentflow.workflowexecution.application;

import java.util.UUID;

/**
 * The public API of a run's final result — the read DTO of {@code GET /api/v1/runs/{runId}/result}
 * (S16-02 WS3, plan §9.3), returned only for a run that reached {@code SUCCEEDED}.
 *
 * <p>The result is the redacted checkpoint output of the run's {@code FINALIZE} node — the graph's
 * last link and the run's final answer (for the happy path, the {@code {"summary": ...,
 * "citations": [...]}} answer). The {@code output} is the raw redacted text the {@code FINALIZE}
 * step produced; the engine deliberately does not parse it at the HTTP boundary — the JSON contract
 * of the output belongs to the step handler that produced it, and the step outputs are untrusted
 * content (invariant 7). The consumer parses what it asked for.
 *
 * <p>When the {@code FINALIZE} output was too large to store inline, the checkpoint was
 * externalized to object storage: the {@code output} is then {@code null} and {@code
 * outputExternalized} is {@code true} — the marker only, the internal storage reference is never
 * exposed (the repo's no-internal-keys-at-the-HTTP-boundary convention).
 *
 * @param runId the run the result belongs to
 * @param status the run state — {@code SUCCEEDED} for every successful response
 * @param stepKey the graph node that produced the result (the {@code FINALIZE} node's id)
 * @param output the redacted final result text, or {@code null} when the output was externalized
 * @param outputExternalized {@code true} when the result is externalized to object storage (the
 *     reference value itself is never exposed — marker only)
 * @param outputSchemaVersion the output-schema version the result was checkpointed under, or {@code
 *     null}
 */
public record RunResultDto(
    UUID runId,
    String status,
    String stepKey,
    String output,
    boolean outputExternalized,
    String outputSchemaVersion) {}
