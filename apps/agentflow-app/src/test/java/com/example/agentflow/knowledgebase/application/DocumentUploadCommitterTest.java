package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the {@code S10-02C} upload committer, {@link DocumentUploadCommitter} — the one
 * transaction that commits the {@code documents} row and its {@code ingestion-requested} event
 * together ({@code ADR-024} rule 2 / invariant 3 / ADR-004).
 *
 * <p>DB-free: the {@link DocumentRepository} and {@link OutboxService} are mocked and the annotated
 * {@code @Transactional} method is invoked directly (no Spring proxies, no {@code DataSource}). The
 * real transactional atomicity is proven by the integration test — {@link DocumentServiceIT} —
 * which rolls the commit back and asserts no row and no event survive; the tests here pin the two
 * writes happening in one call and in the right order, and that a row failure propagates without an
 * event being enqueued.
 */
@ExtendWith(MockitoExtension.class)
class DocumentUploadCommitterTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-3333-4444-555566667777");
  private static final UUID KNOWLEDGE_BASE =
      UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final UUID DOCUMENT = UUID.fromString("9e5a2b7b-1d7a-4b4b-8e7d-f6f1a9a0a176");
  private static final String OBJECT_KEY = "documents/" + TENANT + "/" + DOCUMENT;
  private static final String FILE_NAME = "report.pdf";
  private static final String MIME_TYPE = "application/pdf";
  private static final long SIZE = 1024L;
  private static final String CHECKSUM =
      "deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef";

  @Mock private DocumentRepository documentRepository;
  @Mock private OutboxService outboxService;

  private DocumentUploadCommitter committer;
  private OutboxEvent event;

  @BeforeEach
  void setUp() {
    committer = new DocumentUploadCommitter(documentRepository, outboxService);
    event =
        OutboxEvent.pending(
            DOCUMENT,
            DOCUMENT,
            "document.ingestion-requested.v1",
            "agentflow.document.ingestion-requested.v1",
            "document",
            DOCUMENT,
            TENANT,
            "{\"documentId\":\"" + DOCUMENT + "\"}",
            "{\"correlationId\":\"" + DOCUMENT + "\"}");
  }

  @Test
  void commit_persists_the_document_row_and_enqueues_the_event_in_one_call() {
    committer.commit(
        DOCUMENT,
        TENANT,
        KNOWLEDGE_BASE,
        OBJECT_KEY,
        FILE_NAME,
        MIME_TYPE,
        SIZE,
        CHECKSUM,
        "actor@example.com",
        event);

    verify(documentRepository)
        .insert(
            eq(DOCUMENT),
            eq(TENANT),
            eq(KNOWLEDGE_BASE),
            eq(OBJECT_KEY),
            eq(FILE_NAME),
            eq(MIME_TYPE),
            eq(SIZE),
            eq(CHECKSUM),
            eq("actor@example.com"));
    verify(outboxService).enqueue(event);
  }

  @Test
  void commit_writes_the_row_before_the_event() {
    committer.commit(
        DOCUMENT,
        TENANT,
        KNOWLEDGE_BASE,
        OBJECT_KEY,
        FILE_NAME,
        MIME_TYPE,
        SIZE,
        CHECKSUM,
        null,
        event);

    InOrder order = inOrder(documentRepository, outboxService);
    order
        .verify(documentRepository)
        .insert(any(), any(), any(), any(), any(), any(), anyLong(), any(), any());
    order.verify(outboxService).enqueue(event);
  }

  @Test
  void commit_propagates_the_row_failure_without_enqueuing_the_event() {
    org.mockito.Mockito.doThrow(new IllegalStateException("connection lost"))
        .when(documentRepository)
        .insert(any(), any(), any(), any(), any(), any(), anyLong(), any(), any());

    assertThrows(
        IllegalStateException.class,
        () ->
            committer.commit(
                DOCUMENT,
                TENANT,
                KNOWLEDGE_BASE,
                OBJECT_KEY,
                FILE_NAME,
                MIME_TYPE,
                SIZE,
                CHECKSUM,
                null,
                event));

    // The event is never enqueued when the row cannot be committed — the two writes are atomic
    // (invariant 3). The real atomicity is proven by the integration test; here the row failure
    // propagates unmodified and the outbox is never touched.
    verify(outboxService, never()).enqueue(any());
  }

  @Test
  void commit_propagates_the_outbox_failure_unmodified() {
    org.mockito.Mockito.doThrow(new IllegalStateException("outbox write failed"))
        .when(outboxService)
        .enqueue(any());

    assertThrows(
        IllegalStateException.class,
        () ->
            committer.commit(
                DOCUMENT,
                TENANT,
                KNOWLEDGE_BASE,
                OBJECT_KEY,
                FILE_NAME,
                MIME_TYPE,
                SIZE,
                CHECKSUM,
                null,
                event));

    // The row write also happened — a row is persisted in the same transaction and the caller is
    // responsible for compensating (best-effort delete of the stored object) so a silent
    // double-write can never be reported as done.
    verify(documentRepository)
        .insert(any(), any(), any(), any(), any(), any(), anyLong(), any(), any());
  }

  @Test
  void commit_fails_loudly_with_503_when_no_database_is_wired() {
    DocumentUploadCommitter noDb = new DocumentUploadCommitter(null, outboxService);

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class,
            () ->
                noDb.commit(
                    DOCUMENT,
                    TENANT,
                    KNOWLEDGE_BASE,
                    OBJECT_KEY,
                    FILE_NAME,
                    MIME_TYPE,
                    SIZE,
                    CHECKSUM,
                    null,
                    event));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    verify(outboxService, never()).enqueue(any());
  }

  @Test
  void commit_tolerates_a_null_actor() {
    committer.commit(
        DOCUMENT,
        TENANT,
        KNOWLEDGE_BASE,
        OBJECT_KEY,
        FILE_NAME,
        MIME_TYPE,
        SIZE,
        CHECKSUM,
        null,
        event);

    verify(documentRepository)
        .insert(any(), any(), any(), any(), any(), any(), anyLong(), any(), eq(null));
    verify(outboxService).enqueue(event);
  }

  @Test
  void committer_constructor_accepts_a_null_repository_for_the_skeleton_boot() {
    DocumentUploadCommitter noDb = new DocumentUploadCommitter(null, outboxService);

    assertThat(noDb).isNotNull();
  }
}
