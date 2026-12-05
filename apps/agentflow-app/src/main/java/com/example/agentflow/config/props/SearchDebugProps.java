package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Per-minute budget for {@code search/debug}. Default {@code 120}. */
@Validated
public record SearchDebugProps(
    @DefaultValue("120")
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.search-debug.max-per-minute must be at least 1")
        int maxPerMinute) {

  /**
   * @return the per-minute budget (default {@code 120})
   */
  public int getMaxPerMinute() {
    return maxPerMinute();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static SearchDebugProps defaults() {
    return new SearchDebugProps(120);
  }

  /**
   * @return a copy of this instance with maxPerMinute replaced by the given value
   */
  public SearchDebugProps withMaxPerMinute(int maxPerMinute) {
    return new SearchDebugProps(maxPerMinute);
  }
}
