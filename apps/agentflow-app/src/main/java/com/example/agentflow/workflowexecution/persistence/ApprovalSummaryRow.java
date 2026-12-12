package com.example.agentflow.workflowexecution.persistence;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * One row of a run's approval list ({@link ApprovalRepository#findPage}, the discovery read): the
 * client-visible facts of a single approval request — identity, gated step, the redacted {@code
 * action} summary, requester, deadline and decision metadata.
 *
 * <p>The internal columns are deliberately absent ({@code payload_fingerprint}, {@code version},
 * the idempotency pair, {@code created_by}, {@code tenant_id}): the row feeds the discovery DTO
 * ({@code ApprovalSummaryDto}), and an internal column can never leak by omission (invariant 8).
 * {@code status} is the raw vocabulary string the service maps to the {@code ApprovalStatus} enum.
 */
public record ApprovalSummaryRow(
    UUID id,
    String stepKey,
    String status,
    String action,
    String requester,
    OffsetDateTime expiry,
    OffsetDateTime createdAt,
    String decisionActor,
    OffsetDateTime decisionAt,
    String decisionComment) {}
