package com.example.agentflow.knowledgebase.domain;

/**
 * The lifecycle states of an uploaded document, {@code documents.status} (the {@code S10-03} upload
 * returns the {@link #UPLOADED} state; the full state machine, the transitions and their guards
 * live in {@code docs/architecture/document-lifecycle.md}, {@code S10-01}…{@code S10-13}).
 *
 * <p>The set is the canonical vocabulary from {@code docs/domain-glossary.md} §7: {@code UPLOADED →
 * QUEUED → PROCESSING → INDEXED}, with {@code FAILED}, {@code DELETE_REQUESTED} and {@code DELETED}
 * as the failure, deletion-requested and deletion-complete states. {@code UPLOAD_PENDING} is
 * defined in the same reference as the planned initial state (the upload orchestration, {@code
 * S10-02C}) but is not a persisted value yet — the {@code documents.status} CHECK pins only the
 * seven states below.
 *
 * <p>Terminal states: {@link #INDEXED} and {@link #DELETED} are absorbing — the transition table
 * has no outgoing edge from them, so a second transition on a document in either is a domain error
 * (the same guarantee the run state machine gives its terminal states). {@link #FAILED} is
 * absorbing for <em>automatic</em> work (no worker-driven transition fires out of it), but it has
 * exactly one outgoing edge: the explicit, human-command manual retry ({@code FAILED → QUEUED},
 * {@code S10-19}).
 */
public enum DocumentUploadStatus {

  /**
   * The object is stored and the metadata row is committed in the same transaction as the enqueued
   * {@code ingestion-requested} event; the row stays {@code UPLOADED} until a worker claims it.
   */
  UPLOADED,

  /**
   * The document awaits an ingestion worker to claim it; {@code QUEUED} is persisted only by the
   * two retry/release edges ({@code PROCESSING → QUEUED}, {@code FAILED → QUEUED}), never by the
   * upload itself.
   */
  QUEUED,

  /** An ingestion worker holds the lease and is extracting → chunking → embedding → indexing. */
  PROCESSING,

  /** Every chunk is indexed (pgvector + FTS). The document is ready for tenant-scoped search. */
  INDEXED,

  /**
   * Processing failed permanently, or a retryable failure exhausted its bounded retry budget; the
   * one outgoing edge is the explicit manual retry ({@code FAILED → QUEUED}).
   */
  FAILED,

  /**
   * Deletion was requested; the document is drained before the object and its chunks are removed.
   */
  DELETE_REQUESTED,

  /** The object was removed from object storage and its chunks deleted from PostgreSQL. */
  DELETED;

  /**
   * @return {@code true} for the terminal states ({@link #INDEXED}, {@link #FAILED}, {@link
   *     #DELETED}) — absorbing for automatic work; {@code INDEXED} and {@code DELETED} have no
   *     outgoing edge, and {@code FAILED}'s only outgoing edge is the explicit, human-command
   *     manual retry ({@code FAILED → QUEUED}, {@code S10-19})
   */
  public boolean isTerminal() {
    return this == INDEXED || this == FAILED || this == DELETED;
  }
}
