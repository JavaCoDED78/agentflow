package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Workflow-graph settings. */
@Validated
public record GraphProps(
    /**
     * Maximum serialized size, in bytes, of a workflow graph ({@code graph_json} payload) before
     * the persistence layer rejects it. Defaults to 1 MiB; a value below 1 fails startup. Set from
     * the environment (never hardcoded) so a runaway graph can never fill the database.
     */
    @DefaultValue("1000000")
        @Min(value = 1, message = "agentflow.workflow.graph.max-bytes must be at least 1")
        int maxBytes) {

  /**
   * @return the maximum serialized graph size in bytes (default {@code 1000000}, 1 MiB)
   */
  public int getMaxBytes() {
    return maxBytes();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static GraphProps defaults() {
    return new GraphProps(1_000_000);
  }

  /**
   * @return a copy of this instance with maxBytes replaced by the given value
   */
  public GraphProps withMaxBytes(int maxBytes) {
    return new GraphProps(maxBytes);
  }
}
