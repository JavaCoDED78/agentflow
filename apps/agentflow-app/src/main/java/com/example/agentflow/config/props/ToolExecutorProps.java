package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Pool and concurrency caps for the bounded tool executor (S08-10). */
@Validated
public record ToolExecutorProps(
    /**
     * Size of the fixed thread pool the tool calls run on. Bounded so a burst of slow calls cannot
     * spawn unbounded threads; the pool threads are shared by every tenant. Default 8. At least 1;
     * a value below 1 fails startup.
     */
    @DefaultValue("8")
        @Min(value = 1, message = "agentflow.tools.executor.pool-size must be at least 1")
        int poolSize,

    /**
     * Maximum number of tool calls the whole process runs at once (the global cap). Calls beyond it
     * are rejected immediately with a {@code concurrency_limited} outcome, never queued. Default
     * 32. At least 1; a value below 1 fails startup.
     */
    @DefaultValue("32")
        @Min(
            value = 1,
            message = "agentflow.tools.executor.global-max-concurrency must be at least 1")
        int globalMaxConcurrency,

    /**
     * Maximum number of tool calls a single tenant may occupy at once (the per-tenant cap), so one
     * noisy tenant cannot starve the rest. Default 8. At least 1; a value below 1 fails startup.
     */
    @DefaultValue("8")
        @Min(
            value = 1,
            message = "agentflow.tools.executor.per-tenant-max-concurrency must be at least 1")
        int perTenantMaxConcurrency) {

  /**
   * @return the tool-call pool size (default {@code 8})
   */
  public int getPoolSize() {
    return poolSize();
  }

  /**
   * @return the global concurrency cap (default {@code 32})
   */
  public int getGlobalMaxConcurrency() {
    return globalMaxConcurrency();
  }

  /**
   * @return the per-tenant concurrency cap (default {@code 8})
   */
  public int getPerTenantMaxConcurrency() {
    return perTenantMaxConcurrency();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static ToolExecutorProps defaults() {
    return new ToolExecutorProps(8, 32, 8);
  }

  /**
   * @return a copy of this instance with poolSize replaced by the given value
   */
  public ToolExecutorProps withPoolSize(int poolSize) {
    return new ToolExecutorProps(poolSize, globalMaxConcurrency, perTenantMaxConcurrency);
  }

  /**
   * @return a copy of this instance with globalMaxConcurrency replaced by the given value
   */
  public ToolExecutorProps withGlobalMaxConcurrency(int globalMaxConcurrency) {
    return new ToolExecutorProps(poolSize, globalMaxConcurrency, perTenantMaxConcurrency);
  }

  /**
   * @return a copy of this instance with perTenantMaxConcurrency replaced by the given value
   */
  public ToolExecutorProps withPerTenantMaxConcurrency(int perTenantMaxConcurrency) {
    return new ToolExecutorProps(poolSize, globalMaxConcurrency, perTenantMaxConcurrency);
  }
}
