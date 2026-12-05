package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Retry policy for a failed step (S07-10). Bound from {@code agentflow.worker.retry.*}. The values
 * back a {@link com.example.agentflow.workflowexecution.domain.RetryPolicy} value object; they are
 * configuration, not magic numbers (apps/agentflow-app AGENTS.md: retry lives in configuration).
 * The {@code multiplier} and the {@code maxDelay >= baseDelay} relationship are not
 * Jakarta-validated here — {@link com.example.agentflow.workflowexecution.domain.RetryPolicy#of}
 * rejects an invalid combination at bean creation, so a misconfiguration still fails boot.
 */
@Validated
public record WorkerRetryProps(
    /**
     * Maximum number of attempts (the initial attempt plus retries) before a step fails
     * permanently. Default 3.
     */
    @DefaultValue("3")
        @Min(value = 1, message = "agentflow.worker.retry.max-attempts must be at least 1")
        int maxAttempts,

    /**
     * Base delay, in seconds, before the first retry ({@code multiplier^0}). Grows exponentially
     * from it. Default 1; 0 is allowed (no delay on the first retry).
     */
    @DefaultValue("1")
        @Min(value = 0, message = "agentflow.worker.retry.base-delay-seconds must be non-negative")
        long baseDelaySeconds,

    /**
     * Exponential growth factor applied per attempt. {@code 1.0} keeps the delay constant; a value
     * above 1 grows it. Must be at least 1.0 (validated in {@link
     * com.example.agentflow.workflowexecution.domain.RetryPolicy#of}). Default 2.0.
     */
    @DefaultValue("2.0") double multiplier,

    /**
     * Maximum delay, in seconds, every backoff is capped to. Must be at least {@code
     * baseDelay-seconds} (validated in {@link
     * com.example.agentflow.workflowexecution.domain.RetryPolicy#of}). Default 60.
     */
    @DefaultValue("60")
        @Min(value = 1, message = "agentflow.worker.retry.max-delay-seconds must be at least 1")
        long maxDelaySeconds,

    /**
     * Whether full jitter is applied to the computed backoff (reduces a thundering herd while
     * keeping the maximum wait bounded by {@code max-delay-seconds}). Default true.
     */
    @DefaultValue("true") boolean jitter) {

  /**
   * @return the maximum number of attempts before a step fails permanently (default {@code 3})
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
   * @return the exponential growth factor (at least 1.0)
   */
  public double getMultiplier() {
    return multiplier();
  }

  /**
   * @return the capped maximum retry delay in seconds (default {@code 60})
   */
  public long getMaxDelaySeconds() {
    return maxDelaySeconds();
  }

  /**
   * @return whether full jitter is applied to the backoff (default {@code true})
   */
  public boolean isJitter() {
    return jitter();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static WorkerRetryProps defaults() {
    return new WorkerRetryProps(3, 1, 2.0, 60, true);
  }

  /**
   * @return a copy of this instance with maxAttempts replaced by the given value
   */
  public WorkerRetryProps withMaxAttempts(int maxAttempts) {
    return new WorkerRetryProps(maxAttempts, baseDelaySeconds, multiplier, maxDelaySeconds, jitter);
  }

  /**
   * @return a copy of this instance with baseDelaySeconds replaced by the given value
   */
  public WorkerRetryProps withBaseDelaySeconds(long baseDelaySeconds) {
    return new WorkerRetryProps(maxAttempts, baseDelaySeconds, multiplier, maxDelaySeconds, jitter);
  }

  /**
   * @return a copy of this instance with multiplier replaced by the given value
   */
  public WorkerRetryProps withMultiplier(double multiplier) {
    return new WorkerRetryProps(maxAttempts, baseDelaySeconds, multiplier, maxDelaySeconds, jitter);
  }

  /**
   * @return a copy of this instance with maxDelaySeconds replaced by the given value
   */
  public WorkerRetryProps withMaxDelaySeconds(long maxDelaySeconds) {
    return new WorkerRetryProps(maxAttempts, baseDelaySeconds, multiplier, maxDelaySeconds, jitter);
  }

  /**
   * @return a copy of this instance with jitter replaced by the given value
   */
  public WorkerRetryProps withJitter(boolean jitter) {
    return new WorkerRetryProps(maxAttempts, baseDelaySeconds, multiplier, maxDelaySeconds, jitter);
  }
}
