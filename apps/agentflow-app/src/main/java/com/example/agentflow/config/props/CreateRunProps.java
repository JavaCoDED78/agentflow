package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Per-minute budget for {@code create-run}. Default {@code 60}. */
@Validated
public record CreateRunProps(
    @DefaultValue("60")
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.create-run.max-per-minute must be at least 1")
        int maxPerMinute) {

  /**
   * @return the per-minute budget (default {@code 60})
   */
  public int getMaxPerMinute() {
    return maxPerMinute();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static CreateRunProps defaults() {
    return new CreateRunProps(60);
  }

  /**
   * @return a copy of this instance with maxPerMinute replaced by the given value
   */
  public CreateRunProps withMaxPerMinute(int maxPerMinute) {
    return new CreateRunProps(maxPerMinute);
  }
}
