package com.example.agentflow.config.props;

import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Indexing idempotency parameters (S10-13), bound from {@code agentflow.ingestion.indexing.*}.
 * These back the {@code IngestionService} indexing pass. The redelivery policy decides what a
 * redelivered {@code ingestion-requested} event does with an already-indexed document: {@code skip}
 * (the default) leaves the existing index untouched and the pass is a no-op; {@code update}
 * re-embeds and overwrites the chunk rows in place. The value lives in configuration, not code, and
 * an unknown value fails the wiring at startup.
 */
@Validated
public record IndexingProps(
    /**
     * The redelivery policy name (see {@code ingestion.domain.RedeliveryPolicy}). Held as a string
     * so the global {@code config} package does not import the {@code ingestion.domain} enum; the
     * {@code IngestionConfiguration} bean maps it to the domain policy.
     */
    @DefaultValue("skip") String redeliveryPolicy) {

  /**
   * @return the redelivery policy name (default {@code "skip"})
   */
  public String getRedeliveryPolicy() {
    return redeliveryPolicy();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static IndexingProps defaults() {
    return new IndexingProps("skip");
  }

  /**
   * @return a copy of this instance with redeliveryPolicy replaced by the given value
   */
  public IndexingProps withRedeliveryPolicy(String redeliveryPolicy) {
    return new IndexingProps(redeliveryPolicy);
  }
}
