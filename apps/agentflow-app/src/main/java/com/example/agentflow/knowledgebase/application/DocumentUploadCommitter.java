package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.domain.AuditAction;
import com.example.agentflow.audit.domain.AuditResourceType;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The single transaction that commits an {@code S10-02C} upload's metadata row, its {@code
 * ingestion-requested} event and its {@code UPLOAD} audit record together ({@code ADR-024} rule 2 /
 * invariant 3 / ADR-004, {@code ADR-025}).
 *
 * <p>The whole point of this class is that the three writes are durable <em>or not at all</em>: all
 * three run in one {@code @Transactional} method with the default {@code REQUIRED} propagation, so
 * a document is never committed without its outbox event, and the upload never leaves the trail
 * without an audit row. The object itself is deliberately <b>not</b> written here — the storage
 * call is a network call that must never hold a pooled connection, so the {@code DocumentService}
 * stores the original first and only then invokes this committer, in the exact {@code ADR-024} rule
 * 2 order:
 *
 * <pre>
 *   object stored + checksum-verified  →  row committed + event enqueued + audit record (THIS METHOD)
 * </pre>
 *
 * <p>A failure here (a constraint violation, a lost connection, an outbox error, an audit write
 * failure) rolls the transaction back: the row, the event and the audit record never commit. The
 * caller ({@code DocumentService#upload}) compensates best-effort by deleting the stored object,
 * rethrowing the original failure so the upload fails honestly (never a silent success). A missing
 * {@code DataSource} (S01-02) fails loudly with {@code 503} instead of the application failing to
 * boot.
 */
@Service
public class DocumentUploadCommitter {

  /**
   * The stable system principal recorded on the audit trail when no human actor is recorded for an
   * upload (the same stable service principal the delete and orphan-reconciliation paths use —
   * never a token; {@code ADR-025}). The row's own {@code created_by} stays {@code null} for the
   * system actor, exactly as the row contract allows.
   */
  static final String SYSTEM_ACTOR = "agentflow-worker";

  private final DocumentRepository documentRepository;
  private final OutboxService outboxService;
  private final AuditService auditService;

  /**
   * @param documentRepository the tenant-scoped {@code documents} writer, or {@code null} when no
   *     database is configured (S01-02); injected as a constructor <em>parameter</em> with {@code
   *     required = false} so Spring null-injects it when no {@code DataSource} exists
   * @param outboxService the transactional-outbox appender ({@code messaging})
   * @param auditService the audit trail writer ({@code audit}, the {@code knowledgebase -> audit}
   *     edge, ADR-025); always registered — its {@code AuditRepository} is only present with a
   *     {@code DataSource}, and the caller fails loudly with {@code 503} before the audit record is
   *     ever written when no database is configured
   */
  @Autowired
  public DocumentUploadCommitter(
      @Autowired(required = false) DocumentRepository documentRepository,
      OutboxService outboxService,
      AuditService auditService) {
    this.documentRepository = documentRepository;
    this.outboxService = outboxService;
    this.auditService = auditService;
  }

  /**
   * Commit the metadata row, its {@code ingestion-requested} event and its {@code UPLOAD} audit
   * record in one transaction.
   *
   * <p>The audit record is bounded and content-free — a size marker and the actor (never the
   * filename, the checksum, the object key or any other payload) — and is written only for a row
   * that actually committed, so an audit record can never diverge from the state it describes
   * ({@code ADR-024} rule 1 / invariant 3).
   *
   * @param documentId the server-issued id of the row (also the identity returned to the caller)
   * @param tenantId the owning tenant (from the verified security context; never from input)
   * @param knowledgeBaseId the parent collection the document was uploaded into
   * @param objectKey the server-generated object-storage key the object was stored under
   * @param fileName the server-sanitised, path-free filename
   * @param mimeType the canonical, allowlisted content type
   * @param sizeBytes the payload size in bytes
   * @param checksumSha256 the SHA-256 of the payload, hex-encoded (the ingestion idempotency key
   *     seed, plan §8.2)
   * @param createdBy the actor recorded on the row (nullable — a system actor leaves the row {@code
   *     null}), or {@code null} for a system actor. The audit trail records the verified actor, or
   *     the stable {@code agentflow-worker} system principal when {@code null} — the
   *     mandatory-field audit contract never records a null actor (ADR-025)
   * @param event the {@code ingestion-requested} event to enqueue in the same transaction
   * @throws ResponseStatusException {@code 503} when no database is configured (S01-02)
   */
  @Transactional
  public void commit(
      UUID documentId,
      UUID tenantId,
      UUID knowledgeBaseId,
      String objectKey,
      String fileName,
      String mimeType,
      long sizeBytes,
      String checksumSha256,
      String createdBy,
      OutboxEvent event) {
    requireRepository(documentRepository);
    documentRepository.insert(
        documentId,
        tenantId,
        knowledgeBaseId,
        objectKey,
        fileName,
        mimeType,
        sizeBytes,
        checksumSha256,
        createdBy);
    outboxService.enqueue(event);
    auditService.record(
        tenantId,
        actorForAudit(createdBy),
        AuditAction.UPLOAD,
        AuditResourceType.DOCUMENT,
        documentId,
        "sizeBytes=" + sizeBytes);
  }

  /**
   * @param repository the {@code documents} writer, or {@code null} when no database is configured
   * @return the repository the given one (never null)
   * @throws ResponseStatusException {@code 503} when no database connection is configured (S01-02)
   */
  private static String actorForAudit(String createdBy) {
    if (createdBy == null || createdBy.isBlank()) {
      return SYSTEM_ACTOR;
    }
    return createdBy;
  }

  private <T> T requireRepository(T repository) {
    if (repository == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "uploading a document is unavailable: no database connection is configured");
    }
    return repository;
  }
}
