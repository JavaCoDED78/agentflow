package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Outbox publisher tuning (S06-07). Bound from {@code agentflow.outbox.*}; retry and batch limits
 * live in configuration, not in code (apps/agentflow-app AGENTS.md).
 */
@Validated
public record OutboxProps(
    /**
     * @return the validated outbox publisher settings
     */
    @Valid @DefaultValue PublisherProps publisher) {

  /**
   * @return the validated outbox publisher settings
   */
  public PublisherProps getPublisher() {
    return publisher();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static OutboxProps defaults() {
    return new OutboxProps(PublisherProps.defaults());
  }

  /**
   * @return a copy of this instance with publisher replaced by the given value
   */
  public OutboxProps withPublisher(PublisherProps publisher) {
    return new OutboxProps(publisher);
  }
}
