package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Per-minute budget for {@code upload}. Default {@code 30}. */
@Validated
public record UploadBudgetProps(
    @DefaultValue("30")
        @Min(
            value = 1,
            message = "agentflow.ratelimit.limits.upload.max-per-minute must be at least 1")
        int maxPerMinute) {

  /**
   * @return the per-minute budget (default {@code 30})
   */
  public int getMaxPerMinute() {
    return maxPerMinute();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static UploadBudgetProps defaults() {
    return new UploadBudgetProps(30);
  }

  /**
   * @return a copy of this instance with maxPerMinute replaced by the given value
   */
  public UploadBudgetProps withMaxPerMinute(int maxPerMinute) {
    return new UploadBudgetProps(maxPerMinute);
  }
}
