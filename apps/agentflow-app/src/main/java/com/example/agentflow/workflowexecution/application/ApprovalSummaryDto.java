package com.example.agentflow.workflowexecution.application;

import com.example.agentflow.workflowexecution.domain.ApprovalStatus;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One item of a run's approval list ({@link ApprovalService#listApprovals}): the discovery view of
 * a single approval request — its identity, the gated step, the redacted {@code action} summary,
 * the requester, the expiry deadline and, once decided, the decision metadata.
 *
 * <p>The internal columns are deliberately absent ({@code payload_fingerprint}, {@code version},
 * the idempotency pair, {@code created_by}, {@code tenant_id}): a client discovering approval ids
 * never needs — and must never receive — the internals the decision path guards on (invariant 8).
 * The {@code runId} is the endpoint's path parameter, not an item field.
 */
public record ApprovalSummaryDto(
    UUID id,
    String stepKey,
    ApprovalStatus status,
    String action,
    String requester,
    OffsetDateTime expiry,
    OffsetDateTime createdAt,
    String decisionActor,
    OffsetDateTime decisionAt,
    String decisionComment) {}
