package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Bounded-batch poll + bounded-retry backoff for the outbox publisher (S06-07). */
@Validated
public record PublisherProps(
    /**
     * Maximum rows claimed per poll. Bounded so one poll publishes a limited batch and never locks
     * a burst of work onto a single publisher instance. Default 50.
     */
    @DefaultValue("50")
        @Min(value = 1, message = "agentflow.outbox.publisher.batch-size must be at least 1")
        int batchSize,

    /**
     * Maximum publish attempts before a row is held terminal for the DLQ ({@code S06-11}) instead
     * of retrying forever. Default 5.
     */
    @DefaultValue("5")
        @Min(value = 1, message = "agentflow.outbox.publisher.max-attempts must be at least 1")
        int maxAttempts,

    /** Base retry delay in seconds; the backoff grows exponentially from it (0 allowed). */
    @DefaultValue("1")
        @Min(
            value = 0,
            message = "agentflow.outbox.publisher.base-delay-seconds must be non-negative")
        long baseDelaySeconds,

    /** Maximum retry delay in seconds; the exponential backoff is capped at this value. */
    @DefaultValue("60")
        @Min(value = 1, message = "agentflow.outbox.publisher.max-delay-seconds must be at least 1")
        long maxDelaySeconds,

    /**
     * How long a {@code CLAIMED} row may remain un-acked before the poll treats it as a <b>stale
     * claim</b> — its publisher crashed after claiming but before recording the broker outcome (the
     * S06-08 crash window) — and re-publishes it. A live, slow publisher legitimately holds a claim
     * longer, so the bound is generous (default 300s). Re-publishing a row the broker already
     * delivered is a duplicate, not a loss (at-least-once, ADR-003 / S06-08).
     */
    @DefaultValue("300")
        @Min(
            value = 1,
            message = "agentflow.outbox.publisher.claim-timeout-seconds must be at least 1")
        long claimTimeoutSeconds,

    /**
     * Cadence of the production publisher poll loop ({@code OutboxPublisherLifecycle}): the driver
     * sleeps this long between {@code OutboxPublisherService#pollOnce} passes. At least 100 ms; a
     * value below 100 fails startup (a sub-second loop is not a loop, it is a spin — the {@code
     * agentflow.worker.poll-interval-ms} precedent). Bound from {@code
     * agentflow.outbox.publisher.poll-interval-ms}.
     */
    @DefaultValue("1000")
        @Min(
            value = 100,
            message = "agentflow.outbox.publisher.poll-interval-ms must be at least 100")
        long pollIntervalMs) {

  /**
   * @return the batch size bound (default {@code 50})
   */
  public int getBatchSize() {
    return batchSize();
  }

  /**
   * @return the maximum publish attempts before a permanent hold (default {@code 5})
   */
  public int getMaxAttempts() {
    return maxAttempts();
  }

  /**
   * @return the base retry delay in seconds (default {@code 1})
   */
  public long getBaseDelaySeconds() {
    return baseDelaySeconds();
  }

  /**
   * @return the capped maximum retry delay in seconds (default {@code 60})
   */
  public long getMaxDelaySeconds() {
    return maxDelaySeconds();
  }

  /**
   * @return the stale-claim timeout in seconds before a {@code CLAIMED} row is re-published
   *     (default {@code 300})
   */
  public long getClaimTimeoutSeconds() {
    return claimTimeoutSeconds();
  }

  /**
   * @return the production publisher loop cadence in milliseconds (default {@code 1000})
   */
  public long getPollIntervalMs() {
    return pollIntervalMs();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static PublisherProps defaults() {
    return new PublisherProps(50, 5, 1, 60, 300, 1000);
  }

  /**
   * @return a copy of this instance with batchSize replaced by the given value
   */
  public PublisherProps withBatchSize(int batchSize) {
    return new PublisherProps(
        batchSize,
        maxAttempts,
        baseDelaySeconds,
        maxDelaySeconds,
        claimTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with maxAttempts replaced by the given value
   */
  public PublisherProps withMaxAttempts(int maxAttempts) {
    return new PublisherProps(
        batchSize,
        maxAttempts,
        baseDelaySeconds,
        maxDelaySeconds,
        claimTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with baseDelaySeconds replaced by the given value
   */
  public PublisherProps withBaseDelaySeconds(long baseDelaySeconds) {
    return new PublisherProps(
        batchSize,
        maxAttempts,
        baseDelaySeconds,
        maxDelaySeconds,
        claimTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with maxDelaySeconds replaced by the given value
   */
  public PublisherProps withMaxDelaySeconds(long maxDelaySeconds) {
    return new PublisherProps(
        batchSize,
        maxAttempts,
        baseDelaySeconds,
        maxDelaySeconds,
        claimTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with claimTimeoutSeconds replaced by the given value
   */
  public PublisherProps withClaimTimeoutSeconds(long claimTimeoutSeconds) {
    return new PublisherProps(
        batchSize,
        maxAttempts,
        baseDelaySeconds,
        maxDelaySeconds,
        claimTimeoutSeconds,
        pollIntervalMs);
  }

  /**
   * @return a copy of this instance with pollIntervalMs replaced by the given value
   */
  public PublisherProps withPollIntervalMs(long pollIntervalMs) {
    return new PublisherProps(
        batchSize,
        maxAttempts,
        baseDelaySeconds,
        maxDelaySeconds,
        claimTimeoutSeconds,
        pollIntervalMs);
  }
}
