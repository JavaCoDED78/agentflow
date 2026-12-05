package com.example.agentflow.config.props;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Tenant/ACL-filtered retrieval settings (S10-14). Bound from {@code agentflow.retrieval.*}. These
 * back the {@code knowledgebase.application.RetrievalService} vector search: the caller's {@code
 * topK} is clamped to {@link #maxTopK()}, a missing {@code topK} falls back to {@link
 * #defaultTopK()}, and a nearest-neighbour candidate whose cosine distance exceeds {@link
 * #threshold()} is dropped from the result. The values live in configuration, not in code
 * (apps/agentflow-app AGENTS.md), and are validated at startup so a nonsensical bound fails boot
 * rather than silently retrieving everything or nothing.
 */
@Validated
public record RetrievalProps(
    /**
     * The number of chunks a search returns when the caller does not name a {@code topK}. Default
     * 10; at least 1, a value below 1 fails startup. Must not exceed {@code maxTopK} (validated in
     * {@link com.example.agentflow.knowledgebase.application.RetrievalService} at bean creation).
     */
    @DefaultValue("10")
        @Min(value = 1, message = "agentflow.retrieval.default-top-k must be at least 1")
        int defaultTopK,

    /**
     * The hard ceiling a caller-supplied {@code topK} is clamped to, so one request can never pull
     * an unbounded fragment set out of the index. Default 50; at least 1, a value below 1 fails
     * startup. Must be at least {@code defaultTopK} (validated in the retrieval service at bean
     * creation).
     */
    @DefaultValue("50")
        @Min(value = 1, message = "agentflow.retrieval.max-top-k must be at least 1")
        int maxTopK,

    /**
     * The maximum cosine distance (the pgvector {@code <=>} operator's unit: {@code 0} = identical,
     * {@code 2} = diametrically opposite) a nearest-neighbour candidate may have to stay in the
     * result. Default 0.5; the cosine distance is bounded to {@code [0, 2]} and so is this
     * threshold.
     */
    @DefaultValue("0.5")
        @DecimalMin(
            value = "0.0",
            message = "agentflow.retrieval.threshold must be at least 0.0 (cosine distance)")
        @DecimalMax(
            value = "2.0",
            message = "agentflow.retrieval.threshold must be at most 2.0 (cosine distance)")
        double threshold) {

  /**
   * @return the fallback result size when the caller names no {@code topK} (default {@code 10})
   */
  public int getDefaultTopK() {
    return defaultTopK();
  }

  /**
   * @return the hard ceiling a caller-supplied {@code topK} is clamped to (default {@code 50})
   */
  public int getMaxTopK() {
    return maxTopK();
  }

  /**
   * @return the maximum cosine distance a candidate may have to stay in the result (default {@code
   *     0.5})
   */
  public double getThreshold() {
    return threshold();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static RetrievalProps defaults() {
    return new RetrievalProps(10, 50, 0.5);
  }

  /**
   * @return a copy of this instance with defaultTopK replaced by the given value
   */
  public RetrievalProps withDefaultTopK(int defaultTopK) {
    return new RetrievalProps(defaultTopK, maxTopK, threshold);
  }

  /**
   * @return a copy of this instance with maxTopK replaced by the given value
   */
  public RetrievalProps withMaxTopK(int maxTopK) {
    return new RetrievalProps(defaultTopK, maxTopK, threshold);
  }

  /**
   * @return a copy of this instance with threshold replaced by the given value
   */
  public RetrievalProps withThreshold(double threshold) {
    return new RetrievalProps(defaultTopK, maxTopK, threshold);
  }
}
