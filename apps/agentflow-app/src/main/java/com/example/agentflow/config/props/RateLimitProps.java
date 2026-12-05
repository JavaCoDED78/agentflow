package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * API rate-limit policy (S04-16). Storage-agnostic: it defines only the per-group per-minute
 * budgets; the adapter that enforces them is the {@link com.example.agentflow.common.RateLimiter}
 * port in {@code common}, produced later in the sprint ({@code S04-17} in-memory, {@code S12-19}
 * Redis). It does not depend on Redis: the app boots and throttles with the in-memory adapter until
 * the Redis adapter is added.
 *
 * <p>Every limit is validated at startup so a nonsensical value fails boot rather than silently
 * accepting everything (S01-17). {@code enabled} is a single kill-switch; the fail-open decision on
 * a Redis outage is handled by the adapter, not here (invariant 2). The budgets match {@code
 * docs/architecture/api-conventions.md}.
 */
@Validated
public record RateLimitProps(
    /**
     * Kill-switch. When {@code false} the {@code (tenant, principal)} throttle is disabled and the
     * limiter port fails open. Default {@code true}.
     */
    @DefaultValue("true") boolean enabled,

    /**
     * Per-group per-minute budgets, keyed by {@link com.example.agentflow.common.RateLimitGroup}. A
     * group absent from the map is unthrottled; a budget of {@code 0} disables the group. The
     * nested {@link RateLimitLimitsProps} is {@link Valid}-validated so {@code @Min} fires on a
     * nonsensical value at startup.
     */
    @Valid @DefaultValue RateLimitLimitsProps limits) {

  /**
   * @return whether the {@code (tenant, principal)} throttle is enabled (default {@code true})
   */
  public boolean isEnabled() {
    return enabled();
  }

  /**
   * @return the per-group per-minute budgets (default {@code RateLimitLimitsProps})
   */
  public RateLimitLimitsProps getLimits() {
    return limits();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static RateLimitProps defaults() {
    return new RateLimitProps(true, RateLimitLimitsProps.defaults());
  }

  /**
   * @return a copy of this instance with enabled replaced by the given value
   */
  public RateLimitProps withEnabled(boolean enabled) {
    return new RateLimitProps(enabled, limits);
  }

  /**
   * @return a copy of this instance with limits replaced by the given value
   */
  public RateLimitProps withLimits(RateLimitLimitsProps limits) {
    return new RateLimitProps(enabled, limits);
  }
}
