package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Inbox retry tuning (S06-10). Bound from {@code agentflow.inbox.*}. */
@Validated
public record InboxProps(
    /**
     * The maximum number of <b>local attempts</b> a transient {@code InboxConsumerAction} failure
     * is retried within {@link com.example.agentflow.messaging.application.InboxDedupService}
     * before the row is marked {@code FAILED}. The first attempt counts as one; the default of 3
     * keeps a transient fault from failing immediately while staying bounded. The bounded retry
     * uses a single savepoint re-rolled before each attempt, so it needs at most one savepoint
     * regardless of this value.
     */
    @DefaultValue("3") @Min(value = 1, message = "agentflow.inbox.max-attempts must be at least 1")
        int maxAttempts) {

  /**
   * @return the maximum local attempts on a transient {@code InboxConsumerAction} failure (at least
   *     1)
   */
  public int getMaxAttempts() {
    return maxAttempts();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static InboxProps defaults() {
    return new InboxProps(3);
  }

  /**
   * @return a copy of this instance with maxAttempts replaced by the given value
   */
  public InboxProps withMaxAttempts(int maxAttempts) {
    return new InboxProps(maxAttempts);
  }
}
