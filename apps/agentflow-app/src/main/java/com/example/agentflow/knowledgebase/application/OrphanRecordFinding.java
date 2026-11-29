package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.util.UUID;

/**
 * One row-side finding of the orphan-sweep ({@code S10-02F}): a tenant-owned document the sweep
 * detected and reported, never deleted.
 *
 * <p>The {@code detail} is a bounded, redacted reason (never a content fragment, never a secret);
 * the {@code status} is the row's current lifecycle state (for a {@code STALE_FAILED_RECORD} this
 * is {@code FAILED}; for a {@code DANGLING_ROW} it is whatever the state machine left).
 *
 * @param kind the finding vocabulary (never null)
 * @param tenantId the owning tenant (from the stored row — never the caller)
 * @param documentId the document id
 * @param status the current lifecycle state of the row
 * @param detail a bounded, redacted reason for the finding (never content; never a secret)
 */
public record OrphanRecordFinding(
    OrphanRecordKind kind,
    UUID tenantId,
    UUID documentId,
    DocumentUploadStatus status,
    String detail) {}
