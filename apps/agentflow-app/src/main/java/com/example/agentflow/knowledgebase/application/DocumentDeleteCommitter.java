package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.domain.AuditAction;
import com.example.agentflow.audit.domain.AuditResourceType;
import com.example.agentflow.knowledgebase.persistence.DocumentChunkRepository;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The single transaction that commits the document deletion's terminal state and its audit record
 * together ({@code S10-02E}, {@code ADR-024} rule 1, invariant 3).
 *
 * <p>The object is deliberately <b>not</b> written here — the storage call is a network call that
 * must never hold a pooled connection, so the {@link DocumentDeleteService} deletes the object
 * first and only then invokes this committer, in the exact {@code ADR-024} rule 3 order:
 *
 * <pre>
 *   state transition (DELETE_REQUESTED)  →  object deleted (network, outside any transaction)
 *                                                          →  THIS METHOD
 * </pre>
 *
 * <p>The {@code DELETE_REQUESTED -> DELETED} tombstone, the chunk delete and the {@code DELETE}
 * audit record commit together or roll back together, so a document can never reach the terminal
 * state without its chunks gone and its audit row written — and a rollback (a constraint violation,
 * a lost connection, an audit failure) leaves the document in the retryable {@code
 * DELETE_REQUESTED} state for the cleanup sweep, never a half-deleted row. An audit record that
 * fails never precedes the state it describes (invariant 3 / {@code ADR-004}).
 *
 * <p>A missing {@code DataSource} (S01-02) fails loudly with {@code 503} instead of the application
 * failing to boot.
 */
@Service
public class DocumentDeleteCommitter {

  private final DocumentTransitionService documentTransitionService;
  private final DocumentChunkRepository chunkRepository;
  private final AuditService auditService;

  /**
   * @param documentTransitionService the single writer of {@code documents.status} ({@code
   *     knowledgebase}), or {@code null} when no database is configured (S01-02)
   * @param chunkRepository the tenant-scoped {@code document_chunks} cleanup path, or {@code null}
   *     when no database is configured (S01-02); injected as a constructor <em>parameter</em> with
   *     {@code required = false} so Spring null-injects it when no {@code DataSource} exists
   * @param auditService the audit trail writer ({@code audit}, the {@code knowledgebase -> audit}
   *     edge, ADR-025)
   */
  @Autowired
  public DocumentDeleteCommitter(
      @Autowired(required = false) DocumentTransitionService documentTransitionService,
      @Autowired(required = false) DocumentChunkRepository chunkRepository,
      AuditService auditService) {
    this.documentTransitionService = documentTransitionService;
    this.chunkRepository = chunkRepository;
    this.auditService = auditService;
  }

  /**
   * Commit the terminal state of a deletion: tombstone the document, delete its chunks and record
   * the {@code DELETE} audit in one transaction.
   *
   * <p>The transition is guarded by {@code status = 'DELETE_REQUESTED'}: a document that is no
   * longer in the requested state affects zero rows and reports {@code false} — the idempotent
   * repeated-delete case — so the audit row is never written for a deletion that did not happen,
   * and no chunk is deleted twice. The audit metadata is bounded and redacted (a chunk count, never
   * document content, the object key or any secret).
   *
   * @param tenantId the owning tenant (from the stored row / the verified security context; never
   *     from input)
   * @param documentId the server-issued id of the {@code documents} row
   * @param actorSubject the actor recorded on the audit trail (never a token)
   * @return {@code true} when this call won the tombstone (the audit row was written); {@code
   *     false} when the document was no longer in {@code DELETE_REQUESTED}
   * @throws ResponseStatusException {@code 503} when no database is configured (S01-02)
   */
  @Transactional
  public boolean completeDelete(UUID tenantId, UUID documentId, String actorSubject) {
    requireRepository(
        documentTransitionService,
        "cannot tombstone a deleted document: no database connection is configured");
    requireRepository(
        chunkRepository,
        "cannot delete the chunks of a deleted document: no database connection is configured");
    boolean applied = documentTransitionService.markDeleted(tenantId, documentId);
    if (!applied) {
      return false;
    }
    int chunksRemoved = chunkRepository.deleteByDocument(tenantId, documentId);
    auditService.record(
        tenantId,
        actorSubject,
        AuditAction.DELETE,
        AuditResourceType.DOCUMENT,
        documentId,
        "chunksRemoved=" + chunksRemoved);
    return true;
  }

  /**
   * @param repository the given component, or {@code null} when no database is configured
   * @param message the 503 detail
   * @throws ResponseStatusException {@code 503} when no database connection is configured (S01-02)
   */
  private <T> T requireRepository(T repository, String message) {
    if (repository == null) {
      throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
    return repository;
  }
}
