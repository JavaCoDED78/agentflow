package com.example.agentflow.knowledgebase.application;

/**
 * The result of a document deletion ({@code S10-02E}) — the safe, bounded outcome the caller maps
 * onto its own behaviour.
 *
 * <p>The {@code detail} is {@code null} on every non-failure path; on {@link
 * DocumentDeleteOutcome#RETRYABLE_FAILURE} it carries the safe, machine-readable storage failure
 * code (e.g. {@code UNAVAILABLE}) — never the raw exception text, the object key, the tenant or any
 * document content (invariant 8).
 *
 * @param outcome the outcome ({@link DocumentDeleteOutcome})
 * @param detail the safe failure code, or {@code null}
 */
public record DocumentDeleteResult(DocumentDeleteOutcome outcome, String detail) {

  public DocumentDeleteResult {
    if (outcome == null) {
      throw new IllegalArgumentException("outcome must not be null");
    }
  }

  /** A {@link DocumentDeleteOutcome#DELETED} result — the terminal success. */
  public static DocumentDeleteResult deleted() {
    return new DocumentDeleteResult(DocumentDeleteOutcome.DELETED, null);
  }

  /** A {@link DocumentDeleteOutcome#ALREADY_ABSENT} result — the idempotent no-op. */
  public static DocumentDeleteResult alreadyAbsent() {
    return new DocumentDeleteResult(DocumentDeleteOutcome.ALREADY_ABSENT, null);
  }

  /**
   * A {@link DocumentDeleteOutcome#RETRYABLE_FAILURE} result carrying the safe failure code (never
   * the raw exception text or the object key).
   *
   * @param safeFailureCode the safe, machine-readable failure code
   */
  public static DocumentDeleteResult retryableFailure(String safeFailureCode) {
    if (safeFailureCode == null || safeFailureCode.isBlank()) {
      throw new IllegalArgumentException("safeFailureCode must not be null or blank");
    }
    return new DocumentDeleteResult(DocumentDeleteOutcome.RETRYABLE_FAILURE, safeFailureCode);
  }
}
