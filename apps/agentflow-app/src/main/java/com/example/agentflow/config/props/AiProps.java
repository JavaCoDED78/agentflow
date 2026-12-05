package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * AI provider resilience settings (S09-09). Bound from {@code agentflow.ai.*}; these keep the
 * provider timeouts, bounded retry-backoff and the parallel-call cap in configuration rather than
 * hard-coded in the adapter. The connect/read timeouts are applied to the underlying HTTP client;
 * the overall timeout, the bounded retry with jitter and the concurrency cap are enforced by the
 * resilient wrapper ({@code ai.provider.ResilientChatModel}).
 */
@Validated
public record AiProps(
    /** The validated timeout settings (connect/read/overall). */
    @Valid @DefaultValue AiTimeoutProps timeout,

    /** The validated retry settings (bounded backoff with jitter). */
    @Valid @DefaultValue AiRetryProps retry,

    /** Maximum number of concurrent chat calls to the provider (default 4, at least 1). */
    @DefaultValue("4")
        @Min(value = 1, message = "agentflow.ai.max-parallel-calls must be at least 1")
        int maxParallelCalls) {

  /**
   * @return the validated timeout settings (connect/read/overall)
   */
  public AiTimeoutProps getTimeout() {
    return timeout();
  }

  /**
   * @return the validated retry settings (bounded backoff with jitter)
   */
  public AiRetryProps getRetry() {
    return retry();
  }

  /**
   * @return the maximum number of concurrent chat calls (default {@code 4})
   */
  public int getMaxParallelCalls() {
    return maxParallelCalls();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static AiProps defaults() {
    return new AiProps(AiTimeoutProps.defaults(), AiRetryProps.defaults(), 4);
  }

  /**
   * @return a copy of this instance with timeout replaced by the given value
   */
  public AiProps withTimeout(AiTimeoutProps timeout) {
    return new AiProps(timeout, retry, maxParallelCalls);
  }

  /**
   * @return a copy of this instance with retry replaced by the given value
   */
  public AiProps withRetry(AiRetryProps retry) {
    return new AiProps(timeout, retry, maxParallelCalls);
  }

  /**
   * @return a copy of this instance with maxParallelCalls replaced by the given value
   */
  public AiProps withMaxParallelCalls(int maxParallelCalls) {
    return new AiProps(timeout, retry, maxParallelCalls);
  }
}
