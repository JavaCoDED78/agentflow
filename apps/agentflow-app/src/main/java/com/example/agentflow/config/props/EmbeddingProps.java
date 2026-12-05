package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Chunk-embedding batching parameters (S10-12), bound from {@code agentflow.ingestion.embedding.*}.
 * These back the {@code EmbeddingGenerationService} the ingestion worker runs on a chunk set. As
 * with the extraction limits, the value lives in configuration, not code: the per-call batch size
 * sent to the embedding provider is tuned here, and a nonsensical value fails validation at
 * startup. Provider-side rate limiting and retries are the {@code ai} module's resilience layer
 * ({@code ProviderResiliencePolicy}, {@code agentflow.ai.retry.*}), not this group.
 */
@Validated
public record EmbeddingProps(
    /** Maximum chunk texts per embedding call. Default 32; at least 1, a value below 1 fails. */
    @DefaultValue("32")
        @Min(value = 1, message = "agentflow.ingestion.embedding.batch-size must be at least 1")
        int batchSize) {

  /**
   * @return the maximum chunk texts per embedding call (default {@code 32})
   */
  public int getBatchSize() {
    return batchSize();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static EmbeddingProps defaults() {
    return new EmbeddingProps(32);
  }

  /**
   * @return a copy of this instance with batchSize replaced by the given value
   */
  public EmbeddingProps withBatchSize(int batchSize) {
    return new EmbeddingProps(batchSize);
  }
}
