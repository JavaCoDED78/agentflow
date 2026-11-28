package com.example.agentflow.knowledgebase.application;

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
 * The single transaction that commits an {@code S10-02C} upload's metadata row and its {@code
 * ingestion-requested} event together ({@code ADR-024} rule 2 / invariant 3 / ADR-004).
 *
 * <p>The whole point of this class is that the row and its event are durable <em>or not at
 * all</em>: both writes run in one {@code @Transactional} method with the default {@code REQUIRED}
 * propagation, so a document is never committed without its outbox event and the event is never
 * committed without durable state. The object itself is deliberately <b>not</b> written here — the
 * storage call is a network call that must never hold a pooled connection, so the {@code
 * DocumentService} stores the original first and only then invokes this committer, in the exact
 * {@code ADR-024} rule 2 order:
 *
 * <pre>
 *   object stored + checksum-verified  →  row committed + event enqueued (THIS METHOD)
 * </pre>
 *
 * <p>A failure here (a constraint violation, a lost connection, an outbox error) rolls the
 * transaction back: the row and the event never commit. The caller ({@code DocumentService#upload})
 * compensates best-effort by deleting the stored object, rethrowing the original failure so the
 * upload fails honestly (never a silent success). A missing {@code DataSource} (S01-02) fails
 * loudly with {@code 503} instead of the application failing to boot.
 */
@Service
public class DocumentUploadCommitter {

  private final DocumentRepository documentRepository;
  private final OutboxService outboxService;

  /**
   * @param documentRepository the tenant-scoped {@code documents} writer, or {@code null} when no
   *     database is configured (S01-02); injected as a constructor <em>parameter</em> with {@code
   *     required = false} so Spring null-injects it when no {@code DataSource} exists
   * @param outboxService the transactional-outbox appender ({@code messaging})
   */
  @Autowired
  public DocumentUploadCommitter(
      @Autowired(required = false) DocumentRepository documentRepository,
      OutboxService outboxService) {
    this.documentRepository = documentRepository;
    this.outboxService = outboxService;
  }

  /**
   * Commit the metadata row and its {@code ingestion-requested} event in one transaction.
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
   * @param createdBy the actor recorded for the audit trail, or {@code null} for a system actor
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
  }

  /**
   * @param repository the {@code documents} writer, or {@code null} when no database is configured
   * @return the repository the given one (never null)
   * @throws ResponseStatusException {@code 503} when no database connection is configured (S01-02)
   */
  private <T> T requireRepository(T repository) {
    if (repository == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "uploading a document is unavailable: no database connection is configured");
    }
    return repository;
  }
}
