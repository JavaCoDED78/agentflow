package com.example.agentflow.workflowexecution.application;

import java.util.List;

/**
 * A single page of {@link ApprovalSummaryDto} returned by the run's approvals-list endpoint ({@code
 * GET /api/v1/runs/{runId}/approvals}), together with the pagination metadata the repo's list
 * endpoints carry ({@link StepPageDto}, {@code WorkflowDefinitionPageDto}, {@code
 * DlqMessagePageDto}).
 *
 * <p>The items are ordered by {@code created_at ASC, id ASC} — the run's approval timeline, oldest
 * first, with the deterministic {@code id} tie-break — so paging is stable across requests.
 *
 * @param items the approval summaries of this page, in {@code created_at ASC, id ASC} order
 * @param page the zero-based page index the client requested
 * @param size the effective page size (the requested size clamped to the module's maximum)
 * @param totalElements the total number of approval rows of the run (tenant-scoped)
 * @param totalPages the total number of pages for the effective {@code size}
 * @param hasNext whether a page exists after this one
 */
public record ApprovalPageDto(
    List<ApprovalSummaryDto> items,
    int page,
    int size,
    long totalElements,
    int totalPages,
    boolean hasNext) {}
