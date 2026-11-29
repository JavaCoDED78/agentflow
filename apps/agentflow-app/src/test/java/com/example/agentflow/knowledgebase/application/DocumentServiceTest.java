package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.knowledgebase.domain.DocumentContentType;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentLookupRow;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the {@code S10-02C} upload orchestration, {@link DocumentService}, on top of the
 * {@code S10-06} row+event flow.
 *
 * <p>DB-free: {@link DocumentRepository}, {@link OutboxService}, {@link DocumentTransitionService}
 * and {@link DocumentObjectStorageService} are mocked — no {@code DataSource}, no object storage.
 * The {@link DocumentUploadCommitter} is the one collaborator the orchestration delegates to, so it
 * is mocked too and the tests pin the {@code S10-02C} facts that must hold before any storage
 * backend or worker exists:
 *
 * <ul>
 *   <li>the original bytes are stored <b>before</b> anything is committed ({@code ADR-024} rule 2):
 *       the {@code documents} row and the {@code ingestion-requested} event commit in one committer
 *       call, never before the checksum-verified reference is back;
 *   <li>the {@code documents} row is committed with {@link DocumentUploadStatus#UPLOADED},
 *       tenant-scoped through the exact {@code tenantId} passed in (invariant 1), and the event is
 *       appended in the same transaction (invariant 3, {@code ADR-004});
 *   <li>a failure <b>after</b> the store (the commit) is compensated: the reference is logged, the
 *       object is deleted best-effort and the original failure is rethrown — the document is not
 *       created and no event is enqueued; and
 *   <li>a failure <b>before</b> the store (duplicate, outage, missing port) changes nothing.
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class DocumentServiceTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-3333-4444-555566667777");
  private static final UUID KNOWLEDGE_BASE =
      UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final String CHECKSUM =
      "deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef";

  @Mock private DocumentRepository documentRepository;
  @Mock private OutboxService outboxService;
  @Mock private DocumentTransitionService documentTransitionService;
  @Mock private DocumentObjectStorageService documentObjectStorageService;
  @Mock private DocumentUploadCommitter documentUploadCommitter;
  @Mock private KnowledgeBaseRepository knowledgeBaseRepository;

  private DocumentService service;
  private ValidatedUpload validated;

  @BeforeEach
  void setUp() {
    // The parent-knowledge-base ownership guard is on the happy path by default; per-test
    // overrides replace the lenient stub for the guard's own cases.
    org.mockito.Mockito.lenient()
        .when(knowledgeBaseRepository.existsByTenantAndId(any(UUID.class), any(UUID.class)))
        .thenReturn(true);
    service =
        new DocumentService(
            documentRepository,
            outboxService,
            documentTransitionService,
            documentObjectStorageService,
            documentUploadCommitter,
            knowledgeBaseRepository);
    validated =
        new ValidatedUpload(
            "report.pdf",
            DocumentContentType.from("application/pdf"),
            1024,
            CHECKSUM,
            false,
            Optional.empty());
  }

  /**
   * Stub the storage port's {@code storeOriginal} to return a checksum-verified reference — only
   * needed by the tests that actually store the original; kept out of {@code @BeforeEach} so strict
   * stubs stay honest (an unused stub is a failure). The reference mirrors the {@code S10-02B}
   * contract: computed key, declared size, declared sha256.
   */
  private void stubStoreOriginal() {
    when(documentObjectStorageService.storeOriginal(
            any(UUID.class),
            any(UUID.class),
            anyInt(),
            any(InputStream.class),
            anyString(),
            anyLong(),
            any()))
        .thenAnswer(
            invocation -> {
              UUID tenant = invocation.getArgument(0);
              UUID documentId = invocation.getArgument(1);
              long size = invocation.getArgument(5);
              String sha = invocation.getArgument(6);
              return new ObjectReference(
                  "agentflow",
                  "documents/" + tenant + "/" + documentId,
                  "application/pdf",
                  size,
                  sha == null
                      ? "0000000000000000000000000000000000000000000000000000000000000000"
                      : sha);
            });
  }

  /** A fresh payload stream per upload call — the caller transfers it to the storage port. */
  private static InputStream payload() {
    return new ByteArrayInputStream("document-original-bytes".getBytes(StandardCharsets.UTF_8));
  }

  /** The {@code commit} call the mocked committer must make on a successful upload. */
  private OutboxEvent committedEvent() {
    ArgumentCaptor<OutboxEvent> captor = ArgumentCaptor.forClass(OutboxEvent.class);
    verify(documentUploadCommitter)
        .commit(
            any(),
            any(),
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            captor.capture());
    return captor.getValue();
  }

  /**
   * The original bytes are stored <b>before</b> anything is committed ({@code ADR-024} rule 2): the
   * {@code documents} row and the {@code ingestion-requested} event commit in one committer call,
   * never before the checksum-verified reference is back.
   */
  @Test
  void upload_stores_the_original_before_committing() {
    stubStoreOriginal();
    InOrder flow =
        org.mockito.Mockito.inOrder(documentObjectStorageService, documentUploadCommitter);

    service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null);

    flow.verify(documentObjectStorageService)
        .storeOriginal(
            eq(TENANT),
            any(UUID.class),
            eq(0),
            any(InputStream.class),
            eq("application/pdf"),
            eq(1024L),
            eq(CHECKSUM));
    flow.verify(documentUploadCommitter)
        .commit(
            any(),
            any(),
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyLong(),
            any(),
            any(),
            any());
  }

  /**
   * The row is committed under the exact tenant passed in — never a value derived from input
   * (invariant 1) &mdash; with the {@link DocumentUploadStatus#UPLOADED} lifecycle state, the
   * server-generated {@code object_key} and the validated filename / type / size / checksum.
   */
  @Test
  void upload_commits_the_document_row_tenant_scoped_in_up_loaded() {
    stubStoreOriginal();
    DocumentDto result =
        service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), "actor@example.com");

    verify(documentUploadCommitter)
        .commit(
            any(),
            eq(TENANT),
            eq(KNOWLEDGE_BASE),
            anyString(),
            eq("report.pdf"),
            eq("application/pdf"),
            eq(1024L),
            eq(CHECKSUM),
            eq("actor@example.com"),
            any());
    assertThat(result.status()).isEqualTo(DocumentUploadStatus.UPLOADED);
    assertThat(result.knowledgeBaseId()).isEqualTo(KNOWLEDGE_BASE);
    assertThat(result.documentId()).isNotNull();
  }

  /**
   * The {@code ingestion-requested} event is appended to the outbox in the same commit, with the
   * {@code document} aggregate keyed to the new document, the correct event type/topic and the
   * exact tenant &mdash; correlation-complete (the request event's {@code correlationId} is the
   * document id and its {@code causationId} is null, since it has no predecessor event). This is
   * the durable trigger that moves the document {@code UPLOADED -> QUEUED} on the worker.
   */
  @Test
  void upload_appends_the_ingestion_requested_event_to_the_outbox_in_the_same_commit() {
    stubStoreOriginal();
    DocumentDto result = service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null);

    OutboxEvent queued = committedEvent();
    // The versioned event name (document.ingestion-requested.v1) is carried by the topic component
    // (the eventType factory argument has no persisted component); the topic is the delivery
    // target.
    assertThat(queued.topic()).isEqualTo("agentflow.document.ingestion-requested.v1");
    assertThat(queued.aggregateType()).isEqualTo("document");
    assertThat(queued.aggregateId()).isEqualTo(result.documentId());
    assertThat(queued.tenantId()).isEqualTo(TENANT);
    assertThat(queued.eventId()).isEqualTo(queued.aggregateId());
    assertThat(queued.payloadJson()).contains(result.documentId().toString());
    assertThat(queued.payloadJson()).contains(KNOWLEDGE_BASE.toString());
  }

  /**
   * The row insert and the outbox append are two writes in one commit, so the flow asserts they
   * happen together: a successful upload invokes the committer exactly once, carrying the row
   * identity and the event. If either write were moved out of that commit, the row and the event
   * could diverge (invariant 3), and this test would catch it.
   */
  @Test
  void row_and_event_are_written_together_in_one_commit() {
    stubStoreOriginal();
    DocumentDto result = service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null);

    ArgumentCaptor<String> objectKey = ArgumentCaptor.forClass(String.class);
    verify(documentUploadCommitter)
        .commit(
            any(),
            any(),
            any(),
            objectKey.capture(),
            any(),
            any(),
            anyLong(),
            any(),
            any(),
            any(OutboxEvent.class));
    // The object key is server-generated and tenant-scoped, never the client filename.
    assertThat(objectKey.getValue()).startsWith("documents/" + TENANT + "/");
    assertThat(result.documentId()).isNotNull();
  }

  /**
   * The upload returns the async {@link DocumentUploadStatus#UPLOADED} status with the new document
   * id and parent collection. The async status is the whole point of {@code S10-06}: the caller
   * does <b>not</b> wait for parsing ({@code S10-07}) or embedding ({@code S10-11}) — that work is
   * done by the ingestion worker on the event the flow just enqueued.
   */
  @Test
  void upload_returns_the_async_up_loaded_status() {
    stubStoreOriginal();
    DocumentDto result = service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null);

    assertThat(result.status()).isEqualTo(DocumentUploadStatus.UPLOADED);
    assertThat(result.knowledgeBaseId()).isEqualTo(KNOWLEDGE_BASE);
    assertThat(result.documentId()).isNotNull();
  }

  /**
   * The {@code UPLOADED -> QUEUED} transition is <em>not</em> applied here: the flow returns {@code
   * UPLOADED} and leaves {@code QUEUED} to the transition service that the outbox consumer drives.
   * Pinning this keeps {@code DocumentService} the transactional author of the row + event without
   * reaching into the document state machine ({@code S10-01}…{@code S10-13}).
   */
  @Test
  void upload_does_not_transition_the_document_queued() {
    stubStoreOriginal();
    DocumentDto result = service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null);

    assertThat(result.status()).isNotEqualTo(DocumentUploadStatus.QUEUED);
  }

  /**
   * The upload is unavailable without a database, and fails loudly with {@code 503} before anything
   * is stored (S01-02). The repository is absent (a skeleton boot) — the object is never stored and
   * nothing is committed.
   */
  @Test
  void upload_fails_loudly_without_database_before_storing_anything() {
    DocumentService noDb =
        new DocumentService(
            null,
            outboxService,
            documentTransitionService,
            documentObjectStorageService,
            documentUploadCommitter,
            null);

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () -> noDb.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    verify(documentObjectStorageService, never())
        .storeOriginal(any(), any(), anyInt(), any(), any(), anyLong(), any());
    verify(documentUploadCommitter, never())
        .commit(any(), any(), any(), any(), any(), any(), anyLong(), any(), any(), any());
  }

  /**
   * A parent knowledge base that does not exist for this tenant is refused with a single {@code
   * 404}, before anything is read, stored or committed — a missing or cross-tenant collection is
   * indistinguishable (invariant 1).
   */
  @Test
  void upload_refuses_an_unknown_or_cross_tenant_knowledge_base_with_404() {
    org.mockito.Mockito.when(
            knowledgeBaseRepository.existsByTenantAndId(eq(TENANT), eq(KNOWLEDGE_BASE)))
        .thenReturn(false);

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () -> service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    verify(documentObjectStorageService, never())
        .storeOriginal(any(), any(), anyInt(), any(), any(), anyLong(), any());
    verify(documentUploadCommitter, never())
        .commit(any(), any(), any(), any(), any(), any(), anyLong(), any(), any(), any());
  }

  /**
   * A null knowledge-base repository (the S01-02 skeleton, no database) makes the upload
   * unavailable with {@code 503} before anything is stored or committed.
   */
  @Test
  void upload_fails_loudly_without_a_knowledge_base_repository() {
    DocumentService noKb =
        new DocumentService(
            documentRepository,
            outboxService,
            documentTransitionService,
            documentObjectStorageService,
            documentUploadCommitter,
            null);

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () -> noKb.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    verify(documentObjectStorageService, never())
        .storeOriginal(any(), any(), anyInt(), any(), any(), anyLong(), any());
  }

  /**
   * A storage failure <em>before</em> the commit (a transient outage) propagates unmodified — never
   * wrapped, never swallowed — and changes nothing: no row, no event, no object, no delete.
   */
  @Test
  void upload_propagates_the_storage_failure_without_commit() {
    ObjectStorageException failure =
        new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "storage is down");
    when(documentObjectStorageService.storeOriginal(
            any(), any(), anyInt(), any(), any(), anyLong(), any()))
        .thenThrow(failure);

    ObjectStorageException ex =
        assertThrows(
            ObjectStorageException.class,
            () -> service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null));

    assertThat(ex).isSameAs(failure);
    verify(documentUploadCommitter, never())
        .commit(any(), any(), any(), any(), any(), any(), anyLong(), any(), any(), any());
    verify(documentObjectStorageService, never()).deleteOriginal(any(), any());
  }

  /**
   * A missing storage port (the S01-02 / ADR-014 opt-in shape) is a {@code 503} — the upload fails
   * loudly, and nothing is stored or committed.
   */
  @Test
  void upload_wraps_a_missing_port_into_503() {
    when(documentObjectStorageService.storeOriginal(
            any(), any(), anyInt(), any(), any(), anyLong(), any()))
        .thenThrow(new IllegalStateException("no object-storage port is wired"));

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () -> service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    verify(documentUploadCommitter, never())
        .commit(any(), any(), any(), any(), any(), any(), anyLong(), any(), any(), any());
    verify(documentObjectStorageService, never()).deleteOriginal(any(), any());
  }

  /**
   * A commit failure <em>after</em> the object was stored is compensated ({@code ADR-024} §9): the
   * original failure is rethrown, the object is deleted best-effort (idempotent) and the reference
   * is preserved in the log — a silent success is never reported.
   */
  @Test
  void upload_compensates_and_rethrows_on_commit_failure() {
    stubStoreOriginal();
    RuntimeException commitFailure = new RuntimeException("database connection lost");
    org.mockito.Mockito.doThrow(commitFailure)
        .when(documentUploadCommitter)
        .commit(any(), any(), any(), any(), any(), any(), anyLong(), any(), any(), any());

    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null));

    assertThat(ex).isSameAs(commitFailure);
    verify(documentObjectStorageService).deleteOriginal(eq(TENANT), any(UUID.class));
  }

  /**
   * Even if the compensating delete fails, the original commit failure is what propagates — the
   * stored object is left for the orphan sweep and the failure is never replaced by a {@code 503}.
   */
  @Test
  void upload_rethrows_the_commit_failure_when_the_compensating_delete_also_fails() {
    stubStoreOriginal();
    RuntimeException commitFailure = new RuntimeException("database connection lost");
    org.mockito.Mockito.doThrow(commitFailure)
        .when(documentUploadCommitter)
        .commit(any(), any(), any(), any(), any(), any(), anyLong(), any(), any(), any());
    when(documentObjectStorageService.deleteOriginal(any(), any()))
        .thenThrow(new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "delete failed"));

    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null));

    assertThat(ex).isSameAs(commitFailure);
    verify(documentObjectStorageService).deleteOriginal(eq(TENANT), any(UUID.class));
  }

  // --- S10-19: duplicate upload (content SHA-256) and manual retry (FAILED) ---

  /**
   * Duplicate upload (S10-19): a re-upload whose payload SHA-256 matches an existing tenant-owned
   * row is content-identical — {@link #upload} returns that existing document with no bytes stored,
   * no new row and no new event. The idempotency key is {@code (tenant_id, sha256)} (plan §8.2).
   */
  @Test
  void upload_returns_existing_document_on_duplicate_tenant_scoped_checksum() {
    DocumentLookupRow existing =
        new DocumentLookupRow(
            UUID.fromString("11111111-1111-1111-1111-111111111111"),
            KNOWLEDGE_BASE,
            DocumentUploadStatus.QUEUED);
    when(documentRepository.findByTenantAndSha256(TENANT, CHECKSUM))
        .thenReturn(Optional.of(existing));

    DocumentDto result =
        service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), "actor@example.com");

    // Returns the existing document unchanged ...
    assertThat(result.documentId()).isEqualTo(existing.documentId());
    assertThat(result.knowledgeBaseId()).isEqualTo(existing.knowledgeBaseId());
    assertThat(result.status()).isEqualTo(DocumentUploadStatus.QUEUED);
    // ... and nothing is stored, committed or enqueued (the duplicate is absorbed).
    verify(documentObjectStorageService, never())
        .storeOriginal(any(), any(), anyInt(), any(), any(), anyLong(), any());
    verify(documentUploadCommitter, never())
        .commit(any(), any(), any(), any(), any(), any(), anyLong(), any(), any(), any());
    verify(documentRepository, never())
        .insert(any(), any(), any(), any(), any(), any(), anyLong(), any(), any());
    verify(outboxService, never()).enqueue(any());
    // ... and the duplicate lookup is the gate (tenant-scoped, invariant 1).
    verify(documentRepository).findByTenantAndSha256(TENANT, CHECKSUM);
  }

  /**
   * Duplicate upload is tenant-scoped (invariant 1): a content-identical payload from a different
   * tenant is indistinguishable from a missing one, so it is a fresh upload, never a hit.
   */
  @Test
  void upload_on_other_tenant_identical_checksum_is_fresh_upload() {
    stubStoreOriginal();
    when(documentRepository.findByTenantAndSha256(TENANT, CHECKSUM)).thenReturn(Optional.empty());

    DocumentDto result = service.upload(TENANT, KNOWLEDGE_BASE, validated, payload(), null);

    assertThat(result.status()).isEqualTo(DocumentUploadStatus.UPLOADED);
    verify(documentUploadCommitter)
        .commit(
            any(), eq(TENANT), any(), anyString(), any(), any(), anyLong(), any(), any(), any());
  }

  /**
   * Manual retry (S10-19): a {@code FAILED} document is released back to {@code QUEUED} and its
   * {@code ingestion-requested} event is re-enqueued in one transaction, so the next delivery
   * re-drives it. The re-enqueued event keeps the correlation chain (correlationId = document id,
   * tenant-scoped) and uses a fresh event id.
   */
  @Test
  void retry_failed_releases_failed_to_queued_and_reenqueues() {
    UUID documentId = UUID.fromString("11111111-1111-1111-1111-111111111111");
    DocumentLookupRow failed =
        new DocumentLookupRow(documentId, KNOWLEDGE_BASE, DocumentUploadStatus.FAILED);
    when(documentRepository.findByTenantAndId(TENANT, documentId)).thenReturn(Optional.of(failed));

    DocumentDto result = service.retryFailed(TENANT, documentId, "actor@example.com");

    assertThat(result.status()).isEqualTo(DocumentUploadStatus.QUEUED);
    assertThat(result.knowledgeBaseId()).isEqualTo(KNOWLEDGE_BASE);
    // Released to QUEUED ...
    verify(documentTransitionService).releaseFailedToQueued(TENANT, documentId);
    // ... and a fresh ingestion-requested event is re-enqueued, tenant-scoped and
    // correlation-complete.
    ArgumentCaptor<OutboxEvent> event = ArgumentCaptor.forClass(OutboxEvent.class);
    verify(outboxService).enqueue(event.capture());
    OutboxEvent queued = event.getValue();
    assertThat(queued.tenantId()).isEqualTo(TENANT);
    assertThat(queued.aggregateType()).isEqualTo("document");
    assertThat(queued.aggregateId()).isEqualTo(documentId);
    assertThat(queued.eventId()).isNotNull();
    assertThat(queued.topic()).isEqualTo("agentflow.document.ingestion-requested.v1");
  }

  /** A document that is not {@code FAILED} has nothing to retry: {@code retryFailed} rejects it. */
  @Test
  void retry_failed_on_non_failed_document_is_rejected() {
    UUID documentId = UUID.fromString("11111111-1111-1111-1111-111111111111");
    DocumentLookupRow indexed =
        new DocumentLookupRow(documentId, KNOWLEDGE_BASE, DocumentUploadStatus.INDEXED);
    when(documentRepository.findByTenantAndId(TENANT, documentId)).thenReturn(Optional.of(indexed));

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class, () -> service.retryFailed(TENANT, documentId, null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    // Nothing released, nothing re-enqueued.
    verify(documentTransitionService, never()).releaseFailedToQueued(any(), any());
    verify(outboxService, never()).enqueue(any());
  }

  /**
   * Cross-tenant / forged retry target is a {@code 404}: the document is re-checked against {@code
   * (tenant_id, id)} (invariant 1), so a missing tenant-owned document is indistinguishable from
   * any other missing one.
   */
  @Test
  void retry_failed_on_missing_tenant_owned_document_is_not_found() {
    UUID documentId = UUID.fromString("22222222-3333-4444-5555-666677778888");
    when(documentRepository.findByTenantAndId(TENANT, documentId)).thenReturn(Optional.empty());

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class, () -> service.retryFailed(TENANT, documentId, null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    verify(documentTransitionService, never()).releaseFailedToQueued(any(), any());
  }

  /**
   * Manual retry is unavailable without a database, and fails loudly with {@code 503} rather than
   * silently dropping the release (S01-02). The repository is present (a mock) but the transition
   * writer is absent.
   */
  @Test
  void retry_failed_fails_loudly_without_transition_writer() {
    DocumentService noDb =
        new DocumentService(
            documentRepository,
            outboxService,
            null,
            documentObjectStorageService,
            documentUploadCommitter,
            knowledgeBaseRepository);
    UUID documentId = UUID.fromString("11111111-1111-1111-1111-111111111111");

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class, () -> noDb.retryFailed(TENANT, documentId, null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }
}
