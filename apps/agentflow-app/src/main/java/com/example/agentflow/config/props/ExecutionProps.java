package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Per-run hard execution limits (S11-13). Bound from {@code agentflow.execution.*}. The worker
 * ({@link com.example.agentflow.workflowexecution.application.WorkflowWorker}) reads these once per
 * run and stops the run in a documented, controlled state the moment a limit is reached. A limit of
 * {@code 0} disables the bound. See {@code docs/architecture/run-state-machine.md} and {@code
 * docs/architecture/step-state-machine.md} for the resulting {@code FAILED} transition and {@code
 * docs/architecture/error-taxonomy.md} for the {@code limit_exceeded} error class.
 */
@Validated
public record ExecutionProps(
    /** Maximum number of steps the engine executes on a single run before stopping it. */
    @DefaultValue("1000") @Min(0L) long maxSteps,

    /** Maximum number of tool calls a run may make before stopping it. */
    @DefaultValue("100") @Min(0L) long maxToolCalls,

    /** Maximum number of retries the engine may spend on a single run. */
    @DefaultValue("10") @Min(0L) long maxRetries,

    /** Maximum wall-clock duration a single run may take, in seconds. */
    @DefaultValue("3600") @Min(0L) long maxWallClockSeconds,

    /**
     * Maximum size, in bytes, of the output of a single step. Exceeding it rejects the step and
     * stops the run (independent of the storage-only {@link CheckpointProps#getMaxInlineBytes()}).
     */
    @DefaultValue("10000000") @Min(0L) long maxOutputBytes,

    /** Maximum number of calls a single step's handler may run concurrently. */
    @DefaultValue("4") @Min(0L) long maxParallelCalls) {

  /**
   * @return the maximum number of steps executed per run
   */
  public long getMaxSteps() {
    return maxSteps();
  }

  /**
   * @return the maximum number of tool calls per run
   */
  public long getMaxToolCalls() {
    return maxToolCalls();
  }

  /**
   * @return the maximum number of retries per run
   */
  public long getMaxRetries() {
    return maxRetries();
  }

  /**
   * @return the maximum wall-clock duration of a run in seconds
   */
  public long getMaxWallClockSeconds() {
    return maxWallClockSeconds();
  }

  /**
   * @return the maximum step-output size in bytes
   */
  public long getMaxOutputBytes() {
    return maxOutputBytes();
  }

  /**
   * @return the maximum number of concurrent calls per step's handler
   */
  public long getMaxParallelCalls() {
    return maxParallelCalls();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static ExecutionProps defaults() {
    return new ExecutionProps(1_000L, 100L, 10L, 3_600L, 10_000_000L, 4L);
  }

  /**
   * @return a copy of this instance with maxSteps replaced by the given value
   */
  public ExecutionProps withMaxSteps(long maxSteps) {
    return new ExecutionProps(
        maxSteps, maxToolCalls, maxRetries, maxWallClockSeconds, maxOutputBytes, maxParallelCalls);
  }

  /**
   * @return a copy of this instance with maxToolCalls replaced by the given value
   */
  public ExecutionProps withMaxToolCalls(long maxToolCalls) {
    return new ExecutionProps(
        maxSteps, maxToolCalls, maxRetries, maxWallClockSeconds, maxOutputBytes, maxParallelCalls);
  }

  /**
   * @return a copy of this instance with maxRetries replaced by the given value
   */
  public ExecutionProps withMaxRetries(long maxRetries) {
    return new ExecutionProps(
        maxSteps, maxToolCalls, maxRetries, maxWallClockSeconds, maxOutputBytes, maxParallelCalls);
  }

  /**
   * @return a copy of this instance with maxWallClockSeconds replaced by the given value
   */
  public ExecutionProps withMaxWallClockSeconds(long maxWallClockSeconds) {
    return new ExecutionProps(
        maxSteps, maxToolCalls, maxRetries, maxWallClockSeconds, maxOutputBytes, maxParallelCalls);
  }

  /**
   * @return a copy of this instance with maxOutputBytes replaced by the given value
   */
  public ExecutionProps withMaxOutputBytes(long maxOutputBytes) {
    return new ExecutionProps(
        maxSteps, maxToolCalls, maxRetries, maxWallClockSeconds, maxOutputBytes, maxParallelCalls);
  }

  /**
   * @return a copy of this instance with maxParallelCalls replaced by the given value
   */
  public ExecutionProps withMaxParallelCalls(long maxParallelCalls) {
    return new ExecutionProps(
        maxSteps, maxToolCalls, maxRetries, maxWallClockSeconds, maxOutputBytes, maxParallelCalls);
  }
}
