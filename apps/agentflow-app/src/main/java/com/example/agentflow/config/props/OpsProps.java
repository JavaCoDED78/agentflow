package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Per-minute budget for {@code ops}. Default {@code 300}. */
@Validated
public record OpsProps(
    @DefaultValue("300")
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.ops.max-per-minute must be at least 1")
        int maxPerMinute) {

  /**
   * @return the per-minute budget (default {@code 300})
   */
  public int getMaxPerMinute() {
    return maxPerMinute();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static OpsProps defaults() {
    return new OpsProps(300);
  }

  /**
   * @return a copy of this instance with maxPerMinute replaced by the given value
   */
  public OpsProps withMaxPerMinute(int maxPerMinute) {
    return new OpsProps(maxPerMinute);
  }
}
