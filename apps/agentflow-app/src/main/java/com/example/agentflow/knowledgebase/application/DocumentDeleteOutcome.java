package com.example.agentflow.knowledgebase.application;

/**
 * The outcome of a document deletion ({@code S10-02E}) — the {@code knowledgebase} application
 * boundary over the tenant-scoped {@code documents} row, the object in Garage and the document's
 * chunks.
 *
 * <p>A repeated delete of an already-{@code DELETED} document is a safe no-op ({@link
 * #ALREADY_ABSENT}): nothing is re-deleted, no event is re-published and nothing changes. A
 * transient storage failure leaves the document in the retryable {@code DELETE_REQUESTED} state
 * ({@link #RETRYABLE_FAILURE}) — the terminal {@code DELETED} is never recorded without a
 * successful object delete, and the cleanup sweep re-drives the pending row after the outage.
 */
public enum DocumentDeleteOutcome {

  /** The object was removed and the document tombstoned to {@code DELETED}. */
  DELETED,

  /** The document was already {@code DELETE_REQUESTED} and/or {@code DELETED} — a safe no-op. */
  ALREADY_ABSENT,

  /**
   * A transient storage failure ({@code UNAVAILABLE} / {@code TIMEOUT}) left the document in {@code
   * DELETE_REQUESTED} — the retryable cleanup state, re-driven by the sweep.
   */
  RETRYABLE_FAILURE
}
