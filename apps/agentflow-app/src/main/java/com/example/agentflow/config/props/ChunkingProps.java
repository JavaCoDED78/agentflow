package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Deterministic-chunking parameters (S10-09), bound from {@code agentflow.ingestion.chunking.*}.
 * These back the {@code Chunker} the ingestion worker runs on extracted text. As with the
 * extraction limits, the values live in configuration, not code: the per-chunk character budget and
 * the context overlap are tuned here, and the {@code ChunkingConfig} constructor rejects a
 * nonsensical combination at bean creation (startup), mirroring the {@link IngestionProps} group.
 * The strategy is held as a plain string on purpose &mdash; the global {@code config} package must
 * not import the {@code ingestion.domain} enum (that edge would cycle back through {@code
 * ingestion}), so the {@code DocumentChunkingConfiguration} bean maps it to {@code
 * Strategy.CHARACTER_BOUNDARY}.
 *
 * <p>Two independent bounds:
 *
 * <ul>
 *   <li><b>max-chunk-chars</b> &mdash; the maximum characters retained per chunk (default 500).
 *       Chunks are packed word-boundary-aware up to this budget; a single word longer than it is
 *       kept whole as its own chunk.
 *   <li><b>overlap-chars</b> &mdash; the characters carried forward from the end of one chunk into
 *       the next (default 50), so context is not lost at the boundary. Must be &lt; {@code
 *       max-chunk-chars}.
 * </ul>
 */
@Validated
public record ChunkingProps(
    /** Maximum characters retained per chunk. Default 500; at least 1, a value below 1 fails. */
    @DefaultValue("500")
        @Min(value = 1, message = "agentflow.ingestion.chunking.max-chunk-chars must be at least 1")
        int maxChunkChars,

    /**
     * Characters carried forward from the end of one chunk into the next. Default 50; at least 0
     * and strictly less than {@code max-chunk-chars}.
     */
    @DefaultValue("50")
        @Min(value = 0, message = "agentflow.ingestion.chunking.overlap-chars must be at least 0")
        int overlapChars,

    /**
     * The chunking strategy name (see {@code Strategy}). Held as a string so the global config
     * package does not import the {@code ingestion.domain} enum; the {@code
     * DocumentChunkingConfiguration} bean maps it to the domain strategy.
     */
    @DefaultValue("character-boundary") String strategy) {

  /**
   * @return the maximum characters retained per chunk (default {@code 500})
   */
  public int getMaxChunkChars() {
    return maxChunkChars();
  }

  /**
   * @return the characters carried forward from one chunk into the next (default {@code 50})
   */
  public int getOverlapChars() {
    return overlapChars();
  }

  /**
   * @return the chunking strategy name (default {@code "character-boundary"})
   */
  public String getStrategy() {
    return strategy();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static ChunkingProps defaults() {
    return new ChunkingProps(500, 50, "character-boundary");
  }

  /**
   * @return a copy of this instance with maxChunkChars replaced by the given value
   */
  public ChunkingProps withMaxChunkChars(int maxChunkChars) {
    return new ChunkingProps(maxChunkChars, overlapChars, strategy);
  }

  /**
   * @return a copy of this instance with overlapChars replaced by the given value
   */
  public ChunkingProps withOverlapChars(int overlapChars) {
    return new ChunkingProps(maxChunkChars, overlapChars, strategy);
  }

  /**
   * @return a copy of this instance with strategy replaced by the given value
   */
  public ChunkingProps withStrategy(String strategy) {
    return new ChunkingProps(maxChunkChars, overlapChars, strategy);
  }
}
