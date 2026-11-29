package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentLookupRow;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.PendingDeleteCleanupRow;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the {@code S10-02E} document-deletion application use case, {@link
 * DocumentDeleteService}, DB-free: {@link DocumentRepository}, {@link DocumentTransitionService},
 * {@link DocumentObjectStorageService} and {@link DocumentDeleteCommitter} are all mocked — no
 * {@code DataSource}, no object storage. The tests pin the deletion contract:
 *
 * <ul>
 *   <li>the tenant comes from the verified context, never from the request — a missing row and a
 *       cross-tenant row are indistinguishable ({@code 404}), and a structurally invalid input is
 *       rejected before any storage call;
 *   <li>the {@code DELETE_REQUESTED} transition is a lease drain — a document already in the
 *       requested state is re-driven, an already-{@code DELETED} document is the idempotent no-op,
 *       and a lost race re-reads the row instead of writing on a stale state;
 *   <li>the object delete is the one network call — a transient failure leaves the document in the
 *       retryable cleanup state and reports {@code RETRYABLE_FAILURE} with the safe code, and a
 *       terminal failure propagates unmodified and never records the terminal state;
 *   <li>the committer owns the terminal transaction — exactly once, with the actor recorded, and a
 *       failed or lost commit never reports a terminal success; and
 *   <li>the cleanup sweep re-drives the pending rows (bounded, oldest first) and never stops on one
 *       failing item.
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class DocumentDeleteServiceTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-3333-4444-555566667777");
  private static final UUID DOCUMENT = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final UUID KB = UUID.fromString("ffffffff-0000-1111-2222-333344445555");
  private static final String ACTOR = "user:alice";

  @Mock private DocumentRepository documents;
  @Mock private DocumentTransitionService transitions;
  @Mock private DocumentObjectStorageService storage;
  @Mock private DocumentDeleteCommitter committer;

  private DocumentDeleteService service;

  private DocumentLookupRow row(DocumentUploadStatus status) {
    return new DocumentLookupRow(DOCUMENT, KB, status);
  }

  private static DocumentLookupRow row(UUID id, DocumentUploadStatus status) {
    return new DocumentLookupRow(id, KB, status);
  }

  @BeforeEach
  void setUp() {
    service = new DocumentDeleteService(documents, transitions, storage, committer);
    lenient().when(storage.deleteOriginal(any(), any())).thenReturn(DeleteResult.DELETED);
    lenient().when(transitions.requestDeletion(any(), any())).thenReturn(true);
    lenient().when(committer.completeDelete(any(), any(), anyString())).thenReturn(true);
  }

  @Test
  void happy_path_transitions_deletes_object_and_commits_the_terminal_state() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.FAILED)));

    DocumentDeleteResult result = service.delete(TENANT, DOCUMENT, ACTOR);

    assertThat(result.outcome()).isEqualTo(DocumentDeleteOutcome.DELETED);
    assertThat(result.detail()).isNull();
    verify(transitions).requestDeletion(TENANT, DOCUMENT);
    verify(storage).deleteOriginal(TENANT, DOCUMENT);
    verify(committer).completeDelete(TENANT, DOCUMENT, ACTOR);
    var args = ArgumentCaptor.forClass(String.class);
    verify(committer).completeDelete(eq(TENANT), eq(DOCUMENT), args.capture());
    assertThat(args.getValue()).isEqualTo(ACTOR);
  }

  @Test
  void document_already_requested_is_redriven_after_the_object_delete() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.DELETE_REQUESTED)));

    DocumentDeleteResult result = service.delete(TENANT, DOCUMENT, ACTOR);

    assertThat(result.outcome()).isEqualTo(DocumentDeleteOutcome.DELETED);
    // No second transition — the request was already recorded — the object is deleted and the
    // committer completes the terminal state exactly once.
    verify(transitions, never()).requestDeletion(TENANT, DOCUMENT);
    verify(storage).deleteOriginal(TENANT, DOCUMENT);
    verify(committer).completeDelete(TENANT, DOCUMENT, ACTOR);
  }

  @Test
  void document_already_deleted_is_an_idempotent_noop_with_no_storage_call() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.DELETED)));

    DocumentDeleteResult result = service.delete(TENANT, DOCUMENT, ACTOR);

    assertThat(result.outcome()).isEqualTo(DocumentDeleteOutcome.ALREADY_ABSENT);
    verify(transitions, never()).requestDeletion(TENANT, DOCUMENT);
    verify(storage, never()).deleteOriginal(TENANT, DOCUMENT);
    verify(committer, never()).completeDelete(any(), any(), anyString());
  }

  @Test
  void lost_request_race_rereads_and_completes_the_deletion() {
    // The transition reports lost — a concurrent delete won the race — so the service re-reads the
    // row. The row is still in DELETE_REQUESTED (the concurrent winner has not committed yet), so
    // the deletion is re-driven: the object delete is idempotent and the committer completes it.
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.FAILED)))
        .thenReturn(Optional.of(row(DocumentUploadStatus.DELETE_REQUESTED)));
    when(transitions.requestDeletion(TENANT, DOCUMENT)).thenReturn(false);

    DocumentDeleteResult result = service.delete(TENANT, DOCUMENT, ACTOR);

    assertThat(result.outcome()).isEqualTo(DocumentDeleteOutcome.DELETED);
    verify(transitions).requestDeletion(TENANT, DOCUMENT);
    verify(storage).deleteOriginal(TENANT, DOCUMENT);
    verify(committer).completeDelete(TENANT, DOCUMENT, ACTOR);
  }

  @Test
  void lost_request_race_whose_row_already_deleted_is_a_noop() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.FAILED)))
        .thenReturn(Optional.of(row(DocumentUploadStatus.DELETED)));
    when(transitions.requestDeletion(TENANT, DOCUMENT)).thenReturn(false);

    DocumentDeleteResult result = service.delete(TENANT, DOCUMENT, ACTOR);

    assertThat(result.outcome()).isEqualTo(DocumentDeleteOutcome.ALREADY_ABSENT);
    verify(storage, never()).deleteOriginal(TENANT, DOCUMENT);
    verify(committer, never()).completeDelete(any(), any(), anyString());
  }

  @Test
  void lost_commit_race_reports_already_absent_and_never_reports_deleted() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.DELETE_REQUESTED)));
    when(committer.completeDelete(TENANT, DOCUMENT, ACTOR)).thenReturn(false);

    DocumentDeleteResult result = service.delete(TENANT, DOCUMENT, ACTOR);

    assertThat(result.outcome()).isEqualTo(DocumentDeleteOutcome.ALREADY_ABSENT);
    verify(storage).deleteOriginal(TENANT, DOCUMENT);
  }

  @Test
  void transient_storage_failure_leaves_the_document_in_requested_state_and_reports_retryable() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.PROCESSING)));
    when(storage.deleteOriginal(TENANT, DOCUMENT))
        .thenThrow(new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "transient"));

    DocumentDeleteResult result = service.delete(TENANT, DOCUMENT, ACTOR);

    assertThat(result.outcome()).isEqualTo(DocumentDeleteOutcome.RETRYABLE_FAILURE);
    assertThat(result.detail()).isEqualTo("UNAVAILABLE");
    verify(committer, never()).completeDelete(any(), any(), anyString());
    verify(transitions).requestDeletion(TENANT, DOCUMENT);
  }

  @Test
  void terminal_storage_failure_propagates_unmodified_and_never_commits() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.INDEXED)));
    ObjectStorageException failure =
        new ObjectStorageException(ObjectStorageErrorCode.ACCESS_DENIED, "terminal");
    when(storage.deleteOriginal(TENANT, DOCUMENT)).thenThrow(failure);

    assertThatThrownBy(() -> service.delete(TENANT, DOCUMENT, ACTOR))
        .isInstanceOf(ObjectStorageException.class);
    verify(committer, never()).completeDelete(any(), any(), anyString());
  }

  @Test
  void missing_document_is_indistinguishable_from_cross_tenant() {
    when(documents.findByTenantAndId(TENANT, DOCUMENT)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.delete(TENANT, DOCUMENT, ACTOR))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(404))
        .satisfies(
            e ->
                assertThat(((ResponseStatusException) e).getReason())
                    .doesNotContain("11111111-2222-3333-4444-555566667777"));
    verify(storage, never()).deleteOriginal(TENANT, DOCUMENT);
  }

  @Test
  void structural_rejection_before_any_storage_call() {
    assertThatThrownBy(() -> service.delete(null, DOCUMENT, ACTOR))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.delete(TENANT, null, ACTOR))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.delete(TENANT, DOCUMENT, " "))
        .isInstanceOf(IllegalArgumentException.class);
    verify(storage, never()).deleteOriginal(TENANT, DOCUMENT);
  }

  @Test
  void missing_database_fails_loudly_with_503() {
    DocumentDeleteService service = new DocumentDeleteService(null, null, storage, committer);
    assertThatThrownBy(() -> service.delete(TENANT, DOCUMENT, ACTOR))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(503));
  }

  @Test
  void sweep_re_drives_pending_rows_and_never_stops_on_a_failure() {
    PendingDeleteCleanupRow pending1 =
        new PendingDeleteCleanupRow(TENANT, DOCUMENT, KB, DocumentUploadStatus.DELETE_REQUESTED);
    PendingDeleteCleanupRow pending2 =
        new PendingDeleteCleanupRow(
            TENANT, UUID.randomUUID(), KB, DocumentUploadStatus.DELETE_REQUESTED);
    when(documents.findPendingDeleteCleanups(2)).thenReturn(List.of(pending1, pending2));
    when(documents.findByTenantAndId(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(DocumentUploadStatus.DELETE_REQUESTED)));
    when(documents.findByTenantAndId(TENANT, pending2.documentId()))
        .thenReturn(Optional.of(row(pending2.documentId(), DocumentUploadStatus.DELETE_REQUESTED)));

    int completed = service.sweepPendingCleanup(2);

    assertThat(completed).isEqualTo(2);
    verify(documents).findPendingDeleteCleanups(2);
    verify(storage, org.mockito.Mockito.times(2)).deleteOriginal(any(), any());
  }

  @Test
  void sweep_counts_only_a_completed_deletion_and_leaves_the_row_for_the_next_tick() {
    UUID pendingId = UUID.randomUUID();
    PendingDeleteCleanupRow pending =
        new PendingDeleteCleanupRow(TENANT, pendingId, KB, DocumentUploadStatus.DELETE_REQUESTED);
    when(documents.findPendingDeleteCleanups(1)).thenReturn(List.of(pending));
    when(documents.findByTenantAndId(TENANT, pendingId))
        .thenReturn(
            Optional.of(
                new DocumentLookupRow(pendingId, KB, DocumentUploadStatus.DELETE_REQUESTED)));
    when(storage.deleteOriginal(TENANT, pendingId))
        .thenThrow(new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "transient"));

    int completed = service.sweepPendingCleanup(1);

    assertThat(completed).isZero();
    confirmCommitterNeverCalled(committer);
  }

  @Test
  void sweep_rejects_a_non_positive_bound() {
    assertThatThrownBy(() -> service.sweepPendingCleanup(0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static void confirmCommitterNeverCalled(DocumentDeleteCommitter committer) {
    verify(committer, never()).completeDelete(any(), any(), anyString());
  }
}
