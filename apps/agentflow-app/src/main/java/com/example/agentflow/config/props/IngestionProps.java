package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Document-extraction limits (S10-07; the wall-clock bound S14-10). Bound from {@code
 * agentflow.ingestion.*}; these bound the {@code DocumentParser} the ingestion worker runs on an
 * already-uploaded document (extraction happens in the worker, never in the upload use case &mdash;
 * S10-06). The limits live in configuration, not in code: the number of pages read from a PDF, the
 * number of characters retained from the extracted text and the wall-clock time one extraction may
 * take are capped here so a very large or pathological document cannot exhaust a worker. They are
 * validated at startup so a nonsensical limit fails boot rather than silently accepting everything,
 * mirroring the {@link UploadProps} limits.
 *
 * <p>Three independent bounds:
 *
 * <ul>
 *   <li><b>max-pages</b> &mdash; the maximum number of pages read from a PDF (default 100). Pages
 *       beyond this cap are not read; {@code ExtractionResult#truncated()} is {@code true} when the
 *       document has more pages than this.
 *   <li><b>max-chars</b> &mdash; the maximum number of characters retained from the extracted text
 *       (default 500000, ~500 KiB). Text beyond this cap is dropped; {@code
 *       ExtractionResult#truncated()} is {@code true} when it was.
 *   <li><b>max-extraction-seconds</b> &mdash; the maximum wall-clock time one extraction may take
 *       (default 60). A document that would exceed this bound is abandoned: the extraction returns
 *       a {@code TIMEOUT} failure (the document never becomes INDEXED).
 * </ul>
 */
@Validated
public record IngestionProps(
    /** Maximum number of pages read from a PDF. Default 100; at least 1, a value below 1 fails. */
    @DefaultValue("100")
        @Min(value = 1, message = "agentflow.ingestion.max-pages must be at least 1")
        int maxPages,

    /**
     * Maximum number of characters retained from the extracted text. Default 500000 (~500 KiB); at
     * least 1, a value below 1 fails.
     */
    @DefaultValue("500000")
        @Min(value = 1, message = "agentflow.ingestion.max-chars must be at least 1")
        int maxChars,

    /**
     * Maximum number of seconds one extraction may take (the wall-clock bound of the bounded
     * parser). Default 60; at least 1, a value below 1 fails. A document that would exceed this
     * bound is abandoned as a {@code TIMEOUT} failure — the document never becomes INDEXED.
     */
    @DefaultValue("60")
        @Min(value = 1, message = "agentflow.ingestion.max-extraction-seconds must be at least 1")
        int maxExtractionSeconds,

    /**
     * Chunk-embedding batching parameters (S10-12), bound from {@code
     * agentflow.ingestion.embedding.*}.
     */
    @Valid @DefaultValue EmbeddingProps embedding,

    /**
     * Indexing idempotency parameters (S10-13), bound from {@code agentflow.ingestion.indexing.*}.
     */
    @Valid @DefaultValue IndexingProps indexing) {

  /**
   * @return the maximum number of pages read from a PDF (default {@code 100})
   */
  public int getMaxPages() {
    return maxPages();
  }

  /**
   * @return the maximum number of characters retained from the extracted text (default {@code
   *     500000})
   */
  public int getMaxChars() {
    return maxChars();
  }

  /**
   * @return the maximum number of seconds one extraction may take (default {@code 60})
   */
  public int getMaxExtractionSeconds() {
    return maxExtractionSeconds();
  }

  /**
   * @return the chunk-embedding batching parameters (S10-12)
   */
  public EmbeddingProps getEmbedding() {
    return embedding();
  }

  /**
   * @return the indexing idempotency parameters (S10-13)
   */
  public IndexingProps getIndexing() {
    return indexing();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static IngestionProps defaults() {
    return new IngestionProps(
        100, 500_000, 60, EmbeddingProps.defaults(), IndexingProps.defaults());
  }

  /**
   * @return a copy of this instance with maxPages replaced by the given value
   */
  public IngestionProps withMaxPages(int maxPages) {
    return new IngestionProps(maxPages, maxChars, maxExtractionSeconds, embedding, indexing);
  }

  /**
   * @return a copy of this instance with maxChars replaced by the given value
   */
  public IngestionProps withMaxChars(int maxChars) {
    return new IngestionProps(maxPages, maxChars, maxExtractionSeconds, embedding, indexing);
  }

  /**
   * @return a copy of this instance with maxExtractionSeconds replaced by the given value
   */
  public IngestionProps withMaxExtractionSeconds(int maxExtractionSeconds) {
    return new IngestionProps(maxPages, maxChars, maxExtractionSeconds, embedding, indexing);
  }

  /**
   * @return a copy of this instance with embedding replaced by the given value
   */
  public IngestionProps withEmbedding(EmbeddingProps embedding) {
    return new IngestionProps(maxPages, maxChars, maxExtractionSeconds, embedding, indexing);
  }

  /**
   * @return a copy of this instance with indexing replaced by the given value
   */
  public IngestionProps withIndexing(IndexingProps indexing) {
    return new IngestionProps(maxPages, maxChars, maxExtractionSeconds, embedding, indexing);
  }
}
