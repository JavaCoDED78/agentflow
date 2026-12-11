package com.example.agentflow.workflowexecution.application;

import java.util.List;

/**
 * A single page of {@link StepRecord} returned by the run's step-list endpoint ({@code GET
 * /api/v1/runs/{runId}/steps}, S16-02 WS3, plan §9.2), together with the pagination metadata the
 * repo's list endpoints carry ({@code WorkflowDefinitionPageDto}, {@code DlqMessagePageDto}).
 *
 * <p>The steps are ordered by {@code created_at ASC, step_key ASC} — the node creation order (for a
 * freshly materialized run, the graph's definition order) with the deterministic {@code step_key}
 * tie-break — so paging is stable across requests.
 *
 * @param items the step records of this page, in {@code created_at ASC, step_key ASC} order
 * @param page the zero-based page index the client requested
 * @param size the effective page size (the requested size clamped to the module's maximum)
 * @param totalElements the total number of step rows of the run (tenant-scoped)
 * @param totalPages the total number of pages for the effective {@code size}
 * @param hasNext whether a page exists after this one
 * @param hasPrevious whether a page exists before this one
 */
public record StepPageDto(
    List<StepRecord> items,
    int page,
    int size,
    long totalElements,
    int totalPages,
    boolean hasNext,
    boolean hasPrevious) {}
