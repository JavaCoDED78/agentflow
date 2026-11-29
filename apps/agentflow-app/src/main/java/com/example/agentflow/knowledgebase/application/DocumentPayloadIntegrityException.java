package com.example.agentflow.knowledgebase.application;

/**
 * A typed, permanent integrity fault on the document-payload read path ({@code S10-02D}): the
 * trusted {@code documents} row and the bytes actually stored are not in agreement — the object is
 * missing, the stored size differs from the declared one, the recomputed SHA-256 differs from the
 * declared one, or the trusted row's object key does not match the {@code (tenant_id, document_id)}
 * pair it claims to belong to.
 *
 * <p>The exception carries exactly two pieces of bounded, safe data — a machine-readable {@code
 * errorCode} and a short redacted {@code errorSummary} — and never the document content, the key,
 * the digest or a byte of the payload (invariant 8). Both are safe to persist on the {@code
 * documents} row (the S10-08 safe-failure shape) and to propagate across the {@code knowledgebase}
 * → {@code ingestion} boundary: the {@link IngestionService} marks the document {@code FAILED} with
 * these values and returns a normal, durably-handled outcome — the event is never retried as a
 * transient fault, because the bytes are what they are.
 *
 * <p>This is a <b>permanent</b> fault by construction — re-driving the same event will find the
 * same bytes and fail the same way — so it is handled at the read path, never delegated to the
 * caller's transient/permanent retry classifier.
 */
public final class DocumentPayloadIntegrityException extends RuntimeException {

  /** The bounded, safe error code vocabulary (closed set — a new value is a contract change). */
  public static final String MISSING = "PAYLOAD_MISSING";

  public static final String SIZE_MISMATCH = "PAYLOAD_SIZE_MISMATCH";
  public static final String CHECKSUM_MISMATCH = "PAYLOAD_CHECKSUM_MISMATCH";
  public static final String KEY_MISMATCH = "PAYLOAD_KEY_MISMATCH";

  private final String errorCode;
  private final String errorSummary;

  /**
   * @param errorCode a safe, machine-readable failure token (never {@code null} or blank)
   * @param errorSummary a short, redacted failure summary (never {@code null} or blank); must not
   *     carry the key, the digest, the size as raw content, a byte of the payload or any secret
   */
  public DocumentPayloadIntegrityException(String errorCode, String errorSummary) {
    // The message is computed from the two caller-supplied, bounded, safe values only — never the
    // key, the digest, a byte of the payload or any secret. An invalid argument never escapes the
    // half-constructed exception: the validation below throws before the object is returned.
    super(errorCode + ": " + errorSummary);
    if (errorCode == null || errorCode.isBlank()) {
      throw new IllegalArgumentException("errorCode must not be null or blank");
    }
    if (errorSummary == null || errorSummary.isBlank()) {
      throw new IllegalArgumentException("errorSummary must not be null or blank");
    }
    this.errorCode = errorCode;
    this.errorSummary = errorSummary;
  }

  /**
   * @return the safe, machine-readable failure token (see the class javadoc)
   */
  public String errorCode() {
    return errorCode;
  }

  /**
   * @return the short, redacted failure summary (see the class javadoc)
   */
  public String errorSummary() {
    return errorSummary;
  }
}
