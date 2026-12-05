package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Step-checkpoint storage settings (S07-07). Bound from {@code agentflow.checkpoint.*}. The
 * checkpoint is the persisted per-step result that lets recovery skip a completed pure step instead
 * of re-executing it (S07-07 acceptance).
 */
@Validated
public record CheckpointProps(
    /**
     * Maximum size, in characters, of a step output stored inline in the {@code
     * workflow_step_runs.output_inline} column. Outputs up to this bound are persisted in the row
     * (the small, hot path for pure steps such as a calculator result); a larger output is written
     * to object storage and only its reference is kept in {@code workflow_step_runs.output_ref} the
     * large-payload path (S07-07). Default 256 KiB; a value below 1 fails startup.
     */
    @DefaultValue("262144")
        @Min(value = 1, message = "agentflow.checkpoint.max-inline-bytes must be at least 1")
        int maxInlineBytes) {

  /**
   * @return the maximum inline checkpoint output size in characters (default {@code 262144}, 256
   *     KiB)
   */
  public int getMaxInlineBytes() {
    return maxInlineBytes();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static CheckpointProps defaults() {
    return new CheckpointProps(262_144);
  }

  /**
   * @return a copy of this instance with maxInlineBytes replaced by the given value
   */
  public CheckpointProps withMaxInlineBytes(int maxInlineBytes) {
    return new CheckpointProps(maxInlineBytes);
  }
}
