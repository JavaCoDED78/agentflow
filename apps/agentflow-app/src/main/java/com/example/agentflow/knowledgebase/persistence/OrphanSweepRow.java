package com.example.agentflow.knowledgebase.persistence;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * The bounded projection the orphan-sweep reconciliation reads ({@code S10-02F}): one row of the
 * {@code documents} table, carrying the identity, the stored object key, the lifecycle state and
 * the {@code updated_at} instant the sweep uses to judge staleness.
 *
 * <p>It is deliberately narrow — the sweep needs the {@code tenant_id} to re-check its rows against
 * (invariant 1), the {@code object_key} to head the stored object (never a re-derived key) and the
 * {@code status}/{@code updated_at} to tell a stale {@code FAILED} record apart from a live one.
 * The {@code knowledge_base_id}, the fingerprint and the embedding model are deliberately omitted —
 * the sweep never needs them, and keeping the projection small keeps the sweep's reads cheap.
 *
 * @param tenantId the owning tenant (from the stored row — never the caller)
 * @param documentId the document id
 * @param objectKey the stored object-storage key (the sweep heads the object by this exact key)
 * @param status the lifecycle state
 * @param updatedAt the {@code updated_at} instant ({@code null} for a document never transitioned)
 */
public record OrphanSweepRow(
    UUID tenantId,
    UUID documentId,
    String objectKey,
    DocumentUploadStatus status,
    Instant updatedAt) {}
