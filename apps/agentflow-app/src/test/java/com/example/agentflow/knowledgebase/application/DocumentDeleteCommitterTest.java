package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.domain.AuditAction;
import com.example.agentflow.audit.domain.AuditResourceType;
import com.example.agentflow.knowledgebase.persistence.DocumentChunkRepository;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the {@code S10-02E} terminal-commit transaction, {@link DocumentDeleteCommitter},
 * DB-free: {@link DocumentTransitionService}, {@link DocumentChunkRepository} and {@link
 * AuditService} are all mocked — no {@code DataSource}, no audit table. The tests pin the commit
 * contract:
 *
 * <ul>
 *   <li>the {@code DELETE_REQUESTED -> DELETED} transition is the gate — a lost race (zero rows)
 *       reports {@code false} with no chunk delete and no audit row, so the no-op is only ever
 *       reported once the document is {@code DELETED};
 *   <li>the chunk delete and the {@code DELETE}/{@code DOCUMENT} audit row commit only after the
 *       tombstone won, in one transaction whose rollback re-runs the whole sequence (the
 *       {@code @Transactional} annotation on {@code completeDelete} is the single writer);
 *   <li>the audit metadata is bounded and redacted — a chunk count, never content, key or secret;
 *       and
 *   <li>a missing database (S01-02) fails loudly with {@code 503} instead of the application
 *       failing to boot.
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class DocumentDeleteCommitterTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-3333-4444-555566667777");
  private static final UUID DOCUMENT = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");

  @Mock private DocumentTransitionService transitions;
  @Mock private DocumentChunkRepository chunks;
  @Mock private AuditService audit;

  private DocumentDeleteCommitter committer;

  @BeforeEach
  void setUp() {
    committer = new DocumentDeleteCommitter(transitions, chunks, audit);
  }

  @Test
  void commit_wins_the_tombstone_deletes_the_chunks_and_records_the_audit_row() {
    when(transitions.markDeleted(TENANT, DOCUMENT)).thenReturn(true);
    when(chunks.deleteByDocument(TENANT, DOCUMENT)).thenReturn(3);

    boolean applied = committer.completeDelete(TENANT, DOCUMENT, "user:alice");

    assertThat(applied).isTrue();
    verify(transitions).markDeleted(TENANT, DOCUMENT);
    verify(chunks).deleteByDocument(TENANT, DOCUMENT);
    var metadata = ArgumentCaptor.forClass(String.class);
    verify(audit)
        .record(
            eq(TENANT),
            eq("user:alice"),
            eq(AuditAction.DELETE),
            eq(AuditResourceType.DOCUMENT),
            eq(DOCUMENT),
            metadata.capture());
    // The bounded, redacted metadata: a chunk count, never a key/content/secret/token.
    assertThat(metadata.getValue()).isEqualTo("chunksRemoved=3");
    assertThat(metadata.getValue()).doesNotContain("11111111-2222-3333-4444-555566667777");
    assertThat(metadata.getValue()).doesNotContain(DOCUMENT.toString());
  }

  @Test
  void lost_race_writes_nothing() {
    when(transitions.markDeleted(TENANT, DOCUMENT)).thenReturn(false);

    boolean applied = committer.completeDelete(TENANT, DOCUMENT, "user:alice");

    assertThat(applied).isFalse();
    verify(chunks, never()).deleteByDocument(any(), any());
    verify(audit, never()).record(any(), anyString(), any(), any(), any(), anyString());
  }

  @Test
  void transition_fails_loudly_when_the_database_is_absent_with_503() {
    DocumentDeleteCommitter noDb = new DocumentDeleteCommitter(null, chunks, audit);
    assertThatThrownBy(() -> noDb.completeDelete(TENANT, DOCUMENT, "user:alice"))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(503));
  }

  @Test
  void chunk_repository_absent_fails_loudly_with_503() {
    DocumentDeleteCommitter noChunks = new DocumentDeleteCommitter(transitions, null, audit);
    assertThatThrownBy(() -> noChunks.completeDelete(TENANT, DOCUMENT, "user:alice"))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e -> assertThat(((ResponseStatusException) e).getStatusCode().value()).isEqualTo(503));
  }

  @Test
  void audit_failure_propagates_and_the_committer_never_reports_a_success() {
    when(transitions.markDeleted(TENANT, DOCUMENT)).thenReturn(true);
    when(chunks.deleteByDocument(TENANT, DOCUMENT)).thenReturn(2);
    Mockito.doThrow(new IllegalStateException("audit down"))
        .when(audit)
        .record(any(), anyString(), any(), any(), any(), anyString());

    assertThatThrownBy(() -> committer.completeDelete(TENANT, DOCUMENT, "user:alice"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("audit down");
    // The transition and the chunk delete both ran — the @Transactional annotation on the
    // committer is what rolls the whole sequence back together; the service records the ordering
    // through the mocks, never a second back-door write.
    verify(transitions).markDeleted(TENANT, DOCUMENT);
    verify(chunks).deleteByDocument(TENANT, DOCUMENT);
  }
}
