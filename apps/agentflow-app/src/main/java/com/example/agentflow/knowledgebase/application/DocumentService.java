package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.domain.DocumentObjectKey;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentLookupRow;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import com.example.agentflow.messaging.application.CorrelationHeaders;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.example.agentflow.storage.ObjectReference;
import java.io.InputStream;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The upload / ingestion-enqueue application use case, {@code S10-02C} on top of the {@code S10-06}
 * row+event flow.
 *
 * <p>{@link #upload} turns a {@link ValidatedUpload} (the {@code S10-03} accept/bound-checked
 * payload) into a durable, queued document. Each call, in strict {@code ADR-024} rule 2 order:
 *
 * <ol>
 *   <li>verifies the parent knowledge base exists for this tenant (invariant 1 — a missing or
 *       cross-tenant collection is refused as {@code 404} before anything is read or written);
 *   <li>re-checks the idempotency key ({@code (tenant_id, sha256)}) — a content-identical upload is
 *       absorbed and returned without storing anything ({@code S10-19});
 *   <li>generates a server-issued {@code documentId} up front (stable across a retry) and its
 *       server-owned {@code object_key};
 *   <li><b>stores the original bytes</b> through {@link DocumentObjectStorageService} and waits for
 *       the checksum-verified reference — <em>before</em> any durable state is written (the network
 *       call never holds a pooled connection, exactly like the {@code workflowexecution} checkpoint
 *       path); and
 *   <li>commits the {@code documents} metadata row (status {@link DocumentUploadStatus#UPLOADED})
 *       and appends the {@code agentflow.document.ingestion-requested.v1} event to the
 *       transactional outbox in <b>one</b> transaction through {@link DocumentUploadCommitter}
 *       (invariant 3, {@code ADR-004}).
 * </ol>
 *
 * <p>A failure <em>before</em> the store (validation, the duplicate check, a storage outage)
 * changes nothing and publishes no event. A failure <em>after</em> the store (the commit, a stream
 * error) leaves the object stored and uncommitted: the flow records the reference (document id,
 * key, size, checksum) in the log, makes a best-effort delete of the object (idempotent — a missing
 * key is a success), and rethrows the original failure &mdash; a silent success is never reported.
 * The {@code S10-02F} orphan sweep is the backstop for an object whose compensating delete itself
 * fails.
 *
 * <p>The upload is deliberately <b>non-blocking on parsing/embedding</b>: the HTTP response returns
 * {@code UPLOADED} as soon as the row + event are durably written, and the {@code QUEUED ->
 * PROCESSING -> INDEXED} work is done later by the ingestion worker on the event (the {@code
 * S10-06} acceptance criterion is preserved). The parser ({@code S10-07}) and the embedding
 * pipeline ({@code S10-11}) are never invoked here, directly or indirectly.
 *
 * <p>The {@code tenantId} comes from the verified security context; it is never taken from the
 * request body, query or a Kafka header (invariant 1). The {@code object_key} is a namespacing
 * defence-in-depth only (invariant 1); the {@code documents} row is always read by {@code
 * (tenant_id, id)} before the key is ever used to read an object, so another tenant's document is
 * indistinguishable from a missing one.
 *
 * <p>The event carries no secret, full prompt or full document payload: it is correlation metadata
 * (the {@code documentId} and the parent {@code knowledgeBaseId}, both opaque identifiers) plus the
 * {@code CorrelationHeaders} (a {@code correlationId} = the document id and a {@code null} {@code
 * causationId}, the request event having no predecessor). Idempotency by content ({@code
 * (tenant_id, sha256)}) is enforced at the consumer, not here (plan §8.2).
 */
@Service
public class DocumentService {

  private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

  private final DocumentRepository documentRepository;
  private final OutboxService outboxService;
  private final DocumentTransitionService documentTransitionService;
  private final DocumentObjectStorageService documentObjectStorageService;
  private final DocumentUploadCommitter documentUploadCommitter;
  private final KnowledgeBaseRepository knowledgeBaseRepository;

  /**
   * @param documentRepository the tenant-scoped {@code documents} writer, or {@code null} when no
   *     database is configured (S01-02); injected as a constructor <em>parameter</em> with {@code
   *     required = false} so Spring null-injects it when no {@code DataSource} exists (the
   *     application still boots without a database; {@link #upload} and {@link #retryFailed} fail
   *     loudly with {@code 503})
   * @param outboxService the transactional-outbox appender ({@code messaging}); used by {@link
   *     #retryFailed} to re-enqueue the request event — the {@code upload} path enqueues through
   *     {@link DocumentUploadCommitter}, so the event never commits outside the row's transaction
   * @param documentTransitionService the single writer of {@code documents.status} ({@code
   *     knowledgebase}); {@code null} when no database is configured (S01-02) — {@link
   *     #retryFailed} fails loudly instead of the application failing to boot (the {@code
   *     DocumentService} idiom)
   * @param documentObjectStorageService the {@code S10-02B} document-originals storage service; the
   *     one path through which the original bytes land in object storage (the caller passes the
   *     server-issued document id, never a bucket or key — invariant 1)
   * @param documentUploadCommitter the {@code S10-02C} single transaction that commits the metadata
   *     row and its {@code ingestion-requested} event atomically
   * @param knowledgeBaseRepository the tenant-scoped {@code knowledge_bases} existence probe, or
   *     {@code null} when no database is configured (S01-02); injected as a constructor
   *     <em>parameter</em> with {@code required = false}, exactly like {@code documentRepository} —
   *     {@link #upload} refuses the upload with {@code 503} when it is absent
   */
  @Autowired
  public DocumentService(
      @Autowired(required = false) DocumentRepository documentRepository,
      OutboxService outboxService,
      @Autowired(required = false) DocumentTransitionService documentTransitionService,
      DocumentObjectStorageService documentObjectStorageService,
      DocumentUploadCommitter documentUploadCommitter,
      @Autowired(required = false) KnowledgeBaseRepository knowledgeBaseRepository) {
    this.documentRepository = documentRepository;
    this.outboxService = outboxService;
    this.documentTransitionService = documentTransitionService;
    this.documentObjectStorageService = documentObjectStorageService;
    this.documentUploadCommitter = documentUploadCommitter;
    this.knowledgeBaseRepository = knowledgeBaseRepository;
  }

  /**
   * Store the original bytes, commit the metadata row and enqueue the {@code ingestion-requested}
   * event in one transaction ({@code S10-02C} on top of {@code S10-06}).
   *
   * <p>The object is stored <em>before</em> any durable state is written ({@code ADR-024} rule 2):
   * a document row never claims an object that does not exist and an event never triggers an
   * ingestion run whose original is missing. {@link #retryFailed} re-drives the same event on an
   * explicit human command, never on a storage failure.
   *
   * @param tenantId the owning tenant (from the verified security context; never from input)
   * @param knowledgeBaseId the parent collection the document is uploaded into
   * @param validated the {@code S10-03} accept/bound-checked upload (filename, type, size,
   *     checksum)
   * @param stream the payload stream; ownership transfers to the storage port — the caller must not
   *     reuse it
   * @param createdBy the actor recorded on the row, or {@code null} for a system actor — the audit
   *     trail then records the stable {@code agentflow-worker} system principal (ADR-025), never a
   *     null actor
   * @return the persisted document in the {@link DocumentUploadStatus#UPLOADED} state: the id, the
   *     parent collection and {@code UPLOADED}. The async status signals that parsing/embedding has
   *     <em>not</em> run and will not be awaited here.
   * @throws org.springframework.web.server.ResponseStatusException {@code 503} when no database or
   *     no object storage is configured (S01-02); the upload fails loudly rather than dropping the
   *     row, the event or the object
   * @throws org.springframework.web.server.ResponseStatusException {@code 404} when the parent
   *     knowledge base does not exist for this tenant (invariant 1 — a cross-tenant collection is
   *     indistinguishable from a missing one)
   * @throws com.example.agentflow.storage.ObjectStorageException the storage port's own failure,
   *     unmodified — the document is not created and no event is enqueued
   * @throws IllegalArgumentException when the validated upload is structurally invalid
   */
  public DocumentDto upload(
      UUID tenantId,
      UUID knowledgeBaseId,
      ValidatedUpload validated,
      InputStream stream,
      String createdBy) {
    requireRepository(documentRepository);
    requireRepository(knowledgeBaseRepository);
    // Tenant-ownership guard (invariant 1): the parent knowledge base must belong to this tenant —
    // a missing or cross-tenant collection is refused as a single 404, before anything is read or
    // stored, so a caller can never write into another tenant's collection. A fresh upload is
    // never silently absorbed into an existing foreign document.
    if (!knowledgeBaseRepository.existsByTenantAndId(tenantId, knowledgeBaseId)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "knowledge base not found");
    }
    // Duplicate upload (S10-19): a re-upload whose payload SHA-256 matches an existing tenant-owned
    // row is content-identical — return that existing document without storing anything and without
    // committing anything. The idempotency key is (tenant_id, sha256) (plan §8.2). The lookup is
    // tenant-scoped (invariant 1): another tenant's content-identical payload is indistinguishable
    // from a missing one, so a cross-tenant lookup is a fresh upload, never a hit.
    Optional<DocumentLookupRow> duplicate =
        documentRepository.findByTenantAndSha256(tenantId, validated.checksumSha256());
    if (duplicate.isPresent()) {
      DocumentLookupRow existing = duplicate.get();
      return new DocumentDto(existing.documentId(), existing.knowledgeBaseId(), existing.status());
    }
    // Stable id across a retry; the row and the event carry it. The object key is server-owned and
    // tenant-scoped (S10-02); its authoritative type is documents.mime_type, so the key carries no
    // content-type extension.
    UUID documentId = UUID.randomUUID();
    String objectKey = DocumentObjectKey.of(tenantId, documentId).value();

    // Store the original BEFORE anything is committed (ADR-024 rule 2): the row must never claim an
    // object that does not exist, and the event must never trigger an ingestion run whose original
    // is missing. The declared content type, size and checksum are verified by the storage port;
    // a short, oversized or content-mismatching payload is an INVALID_REQUEST rejection and the
    // error propagates unmodified — never a silent success.
    ObjectReference stored;
    try {
      stored =
          documentObjectStorageService.storeOriginal(
              tenantId,
              documentId,
              0,
              stream,
              validated.contentType().contentType(),
              validated.sizeBytes(),
              validated.checksumSha256());
    } catch (IllegalStateException e) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "uploading a document is unavailable: no object storage is wired",
          e);
    }

    try {
      OutboxEvent event =
          OutboxEvent.pending(
              documentId,
              documentId,
              "document.ingestion-requested.v1",
              "agentflow.document.ingestion-requested.v1",
              "document",
              documentId,
              tenantId,
              payloadJson(documentId, knowledgeBaseId),
              CorrelationHeaders.of(documentId.toString(), null, null).toJson());
      // One transaction, both writes (ADR-024 rule 2 / invariant 3): the row and its event commit
      // together or not at all. The tenant is scoped through outbox_events.tenant_id (a real FK),
      // never through these headers (invariant 1).
      documentUploadCommitter.commit(
          documentId,
          tenantId,
          knowledgeBaseId,
          objectKey,
          validated.fileName(),
          validated.contentType().contentType(),
          validated.sizeBytes(),
          validated.checksumSha256(),
          createdBy,
          event);
      return new DocumentDto(documentId, knowledgeBaseId, DocumentUploadStatus.UPLOADED);
    } catch (Exception commitFailure) {
      // The original is stored but the row and its event never committed. Preserve the reference —
      // the orphan sweep (S10-02F) and the retry path need it — then make a best-effort delete and
      // rethrow the original failure. A missing object is an idempotent success, so a retry or a
      // repeated sweep is always safe.
      log.warn(
          "upload commit failed for document '{}' after the object was stored — best-effort "
              + "delete of object '{}' (size {}, sha256 {}): {}",
          documentId,
          objectKey,
          stored.size(),
          stored.sha256(),
          commitFailure.toString());
      try {
        documentObjectStorageService.deleteOriginal(tenantId, documentId);
      } catch (Exception deleteFailure) {
        // The delete is a backstop, not the success criterion: keep the reference and let the
        // sweep reconcile, and still rethrow the original failure.
        log.warn(
            "best-effort delete of object '{}' failed — the orphan sweep must reconcile ({})",
            objectKey,
            deleteFailure.toString());
      }
      throw commitFailure;
    }
  }

  /**
   * Manually retry a permanently {@code FAILED} document (the {@code S10-19} retry edge): release
   * it back to {@code QUEUED} and re-enqueue its {@code ingestion-requested} event in one
   * transaction, so the next delivery re-drives the document.
   *
   * <p>Guards mirror the lifecycle transition (invariant 4): the retry first re-checks the document
   * is tenant-owned (findByTenantAndId — a cross-tenant or forged id is a {@code 404}, invariant
   * 1), then only releases a document in the {@code FAILED} state (releaseFailedToQueued is guarded
   * by {@code status = 'FAILED'}; anything else is a {@code 400} — nothing to retry). The release
   * and the outbox commit atomically (invariant 3); a fresh event id is used so the re-request is a
   * new event, not a duplicate of the original request (which the inbox already consumed).
   *
   * @param tenantId the owning tenant (from the verified security context; never from input)
   * @param documentId the tenant-owned document to retry
   * @param createdBy the actor recorded on the re-enqueued event, or {@code null} for a system
   *     actor
   * @return the retried document in the {@link DocumentUploadStatus#QUEUED} state
   * @throws ResponseStatusException {@code 404} when no tenant-owned document exists; {@code 400}
   *     when it is not {@code FAILED}; {@code 503} when no database is configured (S01-02)
   */
  @Transactional
  public DocumentDto retryFailed(UUID tenantId, UUID documentId, String createdBy) {
    requireRepository(documentRepository);
    requireTransition(documentTransitionService);
    DocumentLookupRow document =
        documentRepository
            .findByTenantAndId(tenantId, documentId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "no tenant-owned document " + documentId + " to retry"));
    if (document.status() != DocumentUploadStatus.FAILED) {
      throw new ResponseStatusException(
          HttpStatus.BAD_REQUEST,
          "document "
              + documentId
              + " is "
              + document.status()
              + ": only a FAILED document can be retried");
    }
    documentTransitionService.releaseFailedToQueued(tenantId, documentId);
    UUID eventId = UUID.randomUUID();
    OutboxEvent event =
        OutboxEvent.pending(
            eventId,
            eventId,
            "document.ingestion-requested.v1",
            "agentflow.document.ingestion-requested.v1",
            "document",
            documentId,
            tenantId,
            payloadJson(documentId, document.knowledgeBaseId()),
            CorrelationHeaders.of(documentId.toString(), null, null).toJson());
    outboxService.enqueue(event);
    return new DocumentDto(documentId, document.knowledgeBaseId(), DocumentUploadStatus.QUEUED);
  }

  /**
   * @param repository the {@code documents} writer, or {@code null} when no database is configured
   * @return the repository, or a {@code 503} when no database connection is configured (S01-02)
   */
  private <T> T requireRepository(T repository) {
    if (repository == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "uploading a document is unavailable: no database connection is configured");
    }
    return repository;
  }

  /**
   * @param transition the {@code documents.status} writer, or {@code null} when no database is
   *     configured
   * @throws ResponseStatusException {@code 503} when no database connection is configured (S01-02)
   */
  private void requireTransition(DocumentTransitionService transition) {
    if (transition == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "retrying a document is unavailable: no database connection is configured");
    }
  }

  /**
   * The envelope payload for the {@code ingestion-requested} event: correlation metadata only
   * (opaque identifiers, never a secret, a full prompt or a full document, invariant 8). The values
   * are {@code UUID} ids, so a plain string build is valid JSON and needs no serializer.
   *
   * @param documentId the document id the event describes
   * @param knowledgeBaseId the parent collection the document was uploaded into
   * @return the JSON envelope payload
   */
  private static String payloadJson(UUID documentId, UUID knowledgeBaseId) {
    return "{\"documentId\":\""
        + documentId
        + "\",\"knowledgeBaseId\":\""
        + knowledgeBaseId
        + "\"}";
  }
}
