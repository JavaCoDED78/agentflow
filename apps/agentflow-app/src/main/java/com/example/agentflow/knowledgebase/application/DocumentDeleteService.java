package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentLookupRow;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.PendingDeleteCleanupRow;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectStorageException;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The document-deletion application use case ({@code S10-02E}) — the {@code knowledgebase} schema's
 * {@link DocumentUploadStatus#DELETE_REQUESTED}/{@link DocumentUploadStatus#DELETED} lifecycle on
 * top of the {@code S10-02B} storage path.
 *
 * <p>The deletion is deliberately <b>not</b> a single transaction. The order is the {@code ADR-024}
 * rule 3 shape — a tenant-scoped lookup → state transition → object delete → metadata tombstone —
 * because the network call (the object delete) must never hold a pooled connection:
 *
 * <ol>
 *   <li><b>Read the trusted row</b> by the {@code (tenant_id, document_id)} pair — the tenant
 *       predicate is part of the query itself (invariant 1), so a cross-tenant or forged id is
 *       indistinguishable from a missing one;
 *   <li><b>Transition</b> the document to {@code DELETE_REQUESTED} through the single writer — the
 *       lease is drained here (a {@code PROCESSING} document is moved out of its claimed state, so
 *       a worker writing {@code PROCESSING -> INDEXED} after the request affects zero rows) — a
 *       document already in {@code DELETE_REQUESTED} or {@code DELETED} is the idempotent repeated
 *       delete ({@link DocumentDeleteOutcome#ALREADY_ABSENT}, never a second transition);
 *   <li><b>Delete the object</b> through {@link DocumentObjectStorageService} (idempotent — {@link
 *       DeleteResult#ALREADY_ABSENT} is a success) — the network call, never inside a transaction;
 *   <li><b>Commit</b> the tombstone ({@code DELETE_REQUESTED -> DELETED}), the chunk delete and the
 *       {@code DELETE} audit row in one transaction through {@link DocumentDeleteCommitter}.
 * </ol>
 *
 * <p>A transient storage failure ({@code UNAVAILABLE} / {@code TIMEOUT}) leaves the document in
 * {@code DELETE_REQUESTED} — the retryable cleanup state — and returns a {@link
 * DocumentDeleteOutcome#RETRYABLE_FAILURE} result carrying the safe failure code: the terminal
 * {@code DELETED} is never recorded without a successful object delete. The automatic cleanup sweep
 * ({@link #sweepPendingCleanup}, driven by the {@code DocumentCleanupScheduler}) re-drives the
 * pending row after the outage — it never needs to be called by a user, only the scheduler is.
 *
 * <p>A terminal storage failure (anything not retryable) propagates unmodified to the caller's
 * error policy; the document stays in {@code DELETE_REQUESTED} — an honest, inspectable state — and
 * is retried by the sweep on the next tick. A successful deletion never releases an audit record
 * that does not describe the state it records (invariant 3 / {@code ADR-004}): the audit write is
 * in the same transaction as the tombstone and the chunk delete, so a failure of any of the three
 * rolls them back together.
 *
 * <p>The {@code tenantId} comes from the verified security context / the stored row; it is never
 * taken from a request body or a Kafka header (invariant 1). The system actor is deliberately
 * {@code "agentflow-worker"} (the same stable service principal the ingestion/expiry paths record),
 * so a deletion performed by the sweep is auditable as a system action rather than a human one.
 */
@Service
public class DocumentDeleteService {

  /**
   * The stable system principal recorded on the audit trail when the cleanup sweep performs the
   * deletion (the same shape as the expiry sweep's {@code agentflow-worker}). Never a token.
   */
  static final String SYSTEM_ACTOR = "agentflow-worker";

  private static final Logger log = LoggerFactory.getLogger(DocumentDeleteService.class);

  private final DocumentRepository documents;
  private final DocumentTransitionService transitions;
  private final DocumentObjectStorageService storage;
  private final DocumentDeleteCommitter committer;

  /**
   * @param documents the tenant-scoped {@code documents} read path, or {@code null} when no
   *     database is configured (S01-02) — injected as a constructor <em>parameter</em> with {@code
   *     required = false} so Spring null-injects it when no {@code DataSource} exists
   * @param transitions the single writer of {@code documents.status} ({@code knowledgebase}), or
   *     {@code null} when no database is configured (S01-02)
   * @param storage the {@code S10-02B} document-originals storage service (the one path through
   *     which an original is deleted)
   * @param committer the {@code S10-02E} single transaction that commits the tombstone, the chunk
   *     delete and the {@code DELETE} audit record atomically
   */
  @Autowired
  public DocumentDeleteService(
      @Autowired(required = false) DocumentRepository documents,
      @Autowired(required = false) DocumentTransitionService transitions,
      DocumentObjectStorageService storage,
      DocumentDeleteCommitter committer) {
    this.documents = documents;
    this.transitions = transitions;
    this.storage = storage;
    this.committer = committer;
  }

  /**
   * Delete a tenant-owned document: transition it, remove its object and tombstone it.
   *
   * <p>The whole call is idempotent: a document already in {@code DELETE_REQUESTED} or {@code
   * DELETED} produces {@link DocumentDeleteOutcome#ALREADY_ABSENT} and changes nothing — apart from
   * the re-drive case: a {@code DELETE_REQUESTED} document is re-driven (the object delete is
   * idempotent and the cleanup is re-committed once), which is what makes the automatic sweep safe
   * to invoke repeatedly and what makes a repeated human delete complete honestly.
   *
   * @param tenantId the owning tenant (from the verified security context; never from input)
   * @param documentId the tenant-owned document to delete
   * @param actorSubject the actor recorded on the audit trail (never a token) — the human's
   *     principal subject for a human-initiated delete, the system actor for a sweep-driven one
   * @return the bounded outcome record; never {@code null}
   * @throws IllegalArgumentException when either id is structurally {@code null}
   * @throws ResponseStatusException {@code 503} when no database is configured (S01-02); {@code
   *     404} when no tenant-owned document exists
   * @throws ObjectStorageException a terminal storage failure, unmodified — the document stays in
   *     {@code DELETE_REQUESTED} and is retried by the sweep on the next tick
   */
  public DocumentDeleteResult delete(UUID tenantId, UUID documentId, String actorSubject) {
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    if (documentId == null) {
      throw new IllegalArgumentException("documentId must not be null");
    }
    if (actorSubject == null || actorSubject.isBlank()) {
      throw new IllegalArgumentException("actorSubject must not be null or blank");
    }
    requireRepository(
        documents, "deleting a document is unavailable: no database connection is configured");
    requireRepository(
        transitions, "deleting a document is unavailable: no database connection is configured");
    if (storage == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "deleting a document is unavailable: no object-storage port is wired (ADR-014)");
    }
    if (committer == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "deleting a document is unavailable: no database connection is configured");
    }

    DocumentLookupRow row =
        documents
            .findByTenantAndId(tenantId, documentId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "no tenant-owned document " + documentId + " to delete"));

    // Terminal and in-flight deletions: re-drive or no-op, never a second transition or a false
    // success.
    if (row.status() == DocumentUploadStatus.DELETED) {
      return DocumentDeleteResult.alreadyAbsent();
    }
    if (row.status() != DocumentUploadStatus.DELETE_REQUESTED) {
      boolean claimed = transitions.requestDeletion(tenantId, documentId);
      if (!claimed) {
        // A concurrent delete won the race (or the document became DELETED in between). Re-read and
        // decide: the no-op is only valid once the document is terminal; otherwise the cleanup is
        // re-driven, exactly like the sweep.
        DocumentLookupRow fresh =
            documents
                .findByTenantAndId(tenantId, documentId)
                .orElseThrow(
                    () ->
                        new ResponseStatusException(
                            HttpStatus.NOT_FOUND,
                            "no tenant-owned document " + documentId + " to delete"));
        if (fresh.status() == DocumentUploadStatus.DELETED) {
          return DocumentDeleteResult.alreadyAbsent();
        }
      }
    }

    // The object delete: a network call, never inside a transaction.
    DeleteResult deleteOutcome;
    try {
      deleteOutcome = storage.deleteOriginal(tenantId, documentId);
    } catch (ObjectStorageException failure) {
      if (failure.code().retryable()) {
        // A transient Garage failure: the document stays in DELETE_REQUESTED (the retryable
        // cleanup state) — the terminal DELETED is never recorded without a successful object
        // delete.
        log.warn(
            "document delete failed transiently ({}) — document {} stays in DELETE_REQUESTED for the cleanup sweep",
            failure.code(),
            documentId);
        return DocumentDeleteResult.retryableFailure(failure.code().name());
      }
      // A terminal failure: propagate unmodified — the document stays in DELETE_REQUESTED and is
      // re-driven by the sweep on the next tick.
      throw failure;
    }

    // Commit the tombstone, the chunk delete and the audit record atomically.
    boolean applied = committer.completeDelete(tenantId, documentId, actorSubject);
    if (!applied) {
      // The deletion completed concurrently — the document is DELETED and its audit row exists.
      return DocumentDeleteResult.alreadyAbsent();
    }
    log.info(
        "document {} deleted (object {})",
        documentId,
        deleteOutcome == DeleteResult.DELETED ? "deleted" : "absent");
    return DocumentDeleteResult.deleted();
  }

  /**
   * Re-drive the automatic cleanup of every pending {@code DELETE_REQUESTED} document ({@code
   * S10-02E}, the "after recovery, cleanup completes automatically" acceptance criterion).
   *
   * <p>One pass reads a bounded page of the pending rows, ordered by the oldest {@code updated_at}
   * first, and re-drives each one through the same {@link #delete} the user-facing command uses —
   * the tenant comes from the stored row, never from the caller. A failing item never stops the
   * batch: it is left in {@code DELETE_REQUESTED} for the next tick, exactly as a human-invoked
   * transient failure is. The system actor recorded on the audit trail is the same stable principal
   * the other worker paths use.
   *
   * @param limit the maximum number of pending rows to re-drive per pass (bounded; never unbounded)
   * @return the number of rows that completed a deletion this pass
   * @throws IllegalArgumentException when {@code limit} is not positive
   * @throws ResponseStatusException {@code 503} when no database is configured (S01-02)
   */
  public int sweepPendingCleanup(int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive, was " + limit);
    }
    requireRepository(
        documents,
        "sweeping pending document deletions is unavailable: no database connection is configured");
    List<PendingDeleteCleanupRow> pending = documents.findPendingDeleteCleanups(limit);
    int completed = 0;
    for (PendingDeleteCleanupRow row : pending) {
      try {
        DocumentDeleteResult result = delete(row.tenantId(), row.documentId(), SYSTEM_ACTOR);
        if (result.outcome() == DocumentDeleteOutcome.DELETED) {
          completed++;
        }
      } catch (ResponseStatusException terminalFailure) {
        // A terminal failure (e.g. a 503 or a terminal/terminal-like error the delete reported):
        // leave the row in DELETE_REQUESTED and move on — one bad item never stops the batch.
        log.warn(
            "pending document deletion for {} was not completed this pass ({}): {}",
            row.documentId(),
            terminalFailure.getStatusCode(),
            terminalFailure.getReason());
      } catch (ObjectStorageException terminalFailure) {
        // A terminal storage failure propagates out of the delete command — the row stays
        // DELETE_REQUESTED and the sweep moves on.
        log.warn(
            "pending document deletion for {} was not completed this pass: {}",
            row.documentId(),
            terminalFailure.code());
      } catch (Exception failure) {
        // Any other failure leaves the row for the next pass — the sweep must never stop on one
        // bad item.
        log.warn(
            "pending document deletion for {} was not completed this pass: {}",
            row.documentId(),
            failure.toString());
      }
    }
    return completed;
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
