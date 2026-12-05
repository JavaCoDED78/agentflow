package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Tool-executor bounds (S08-10). Bound from {@code agentflow.tools.executor.*}. The limits live
 * here, not in code (apps/agentflow-app AGENTS.md: budgets and limits are configuration). They back
 * the {@link com.example.agentflow.toolexecution.application.BoundedToolExecutor} bean: the
 * per-tool timeout itself is not configured here — it is part of every {@code ToolDescriptor}
 * (S08-01) — these are the pool and the concurrency caps around the calls.
 */
@Validated
public record ToolsProps(
    /** The tool-executor pool/concurrency settings. */
    @Valid @DefaultValue ToolExecutorProps executor) {

  /**
   * @return the validated tool-executor pool/concurrency settings
   */
  public ToolExecutorProps getExecutor() {
    return executor();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static ToolsProps defaults() {
    return new ToolsProps(ToolExecutorProps.defaults());
  }

  /**
   * @return a copy of this instance with executor replaced by the given value
   */
  public ToolsProps withExecutor(ToolExecutorProps executor) {
    return new ToolsProps(executor);
  }
}
