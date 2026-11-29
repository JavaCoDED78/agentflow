package com.example.agentflow.knowledgebase.persistence;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.util.UUID;

/**
 * The tenant-scoped projection the automatic cleanup sweep ({@code S10-02E}) reads: a document
 * whose conditional {@code DELETE_REQUESTED} transition succeeded but whose object delete failed
 * transiently, so it stays in the retryable cleanup state.
 *
 * <p>It deliberately carries the {@code tenant_id} the sweep re-checks against PostgreSQL — the
 * tenant never comes from the caller (invariant 1, the worker/sweep path) — and the identity that
 * re-drives the cleanup. The {@code status} is always {@code DELETE_REQUESTED} on this read; it is
 * carried so a caller that re-reads the row can tell it apart from a completed deletion.
 *
 * @param tenantId the owning tenant (from the stored row — never the caller)
 * @param documentId the document id
 * @param knowledgeBaseId the parent collection the document was uploaded into
 * @param status the lifecycle state (always {@code DELETE_REQUESTED})
 */
public record PendingDeleteCleanupRow(
    UUID tenantId, UUID documentId, UUID knowledgeBaseId, DocumentUploadStatus status) {}
