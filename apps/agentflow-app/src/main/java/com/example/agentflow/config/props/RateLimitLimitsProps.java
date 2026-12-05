package com.example.agentflow.config.props;

import com.example.agentflow.common.RateLimitGroup;
import jakarta.validation.Valid;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The per-group per-minute budgets (S04-16). The app keys them by {@link
 * com.example.agentflow.common.RateLimitGroup}; {@code @Min(1)} rejects a nonsensical budget at
 * startup. Defaults match {@code docs/architecture/api-conventions.md}.
 */
@Validated
public record RateLimitLimitsProps(
    /**
     * {@code create-run} budget. Bounded from {@code
     * agentflow.ratelimit.limits.create-run.max-per-minute} (default {@code 60}).
     */
    @Valid @DefaultValue CreateRunProps createRun,

    /**
     * {@code upload} budget. Bounded from {@code agentflow.ratelimit.limits.upload.max-per-minute}
     * (default {@code 30}).
     */
    @Valid @DefaultValue UploadBudgetProps upload,

    /**
     * {@code search/debug} budget. Bounded from {@code
     * agentflow.ratelimit.limits.search-debug.max-per-minute} (default {@code 120}).
     */
    @Valid @DefaultValue SearchDebugProps searchDebug,

    /**
     * {@code ops} budget. Bounded from {@code agentflow.ratelimit.limits.ops.max-per-minute}
     * (default {@code 300}).
     */
    @Valid @DefaultValue OpsProps ops) {

  /**
   * @return the {@code create-run} budget
   */
  public CreateRunProps getCreateRun() {
    return createRun();
  }

  /**
   * @return the {@code upload} budget
   */
  public UploadBudgetProps getUpload() {
    return upload();
  }

  /**
   * @return the {@code search/debug} budget
   */
  public SearchDebugProps getSearchDebug() {
    return searchDebug();
  }

  /**
   * @return the {@code ops} budget
   */
  public OpsProps getOps() {
    return ops();
  }

  /**
   * @param group the group
   * @return the per-minute budget for the group
   */
  public int maxPerMinute(RateLimitGroup group) {
    return switch (group) {
      case CREATE_RUN -> createRun().getMaxPerMinute();
      case UPLOAD -> upload().getMaxPerMinute();
      case SEARCH_DEBUG -> searchDebug().getMaxPerMinute();
      case OPS -> ops().getMaxPerMinute();
    };
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static RateLimitLimitsProps defaults() {
    return new RateLimitLimitsProps(
        CreateRunProps.defaults(),
        UploadBudgetProps.defaults(),
        SearchDebugProps.defaults(),
        OpsProps.defaults());
  }

  /**
   * @return a copy of this instance with createRun replaced by the given value
   */
  public RateLimitLimitsProps withCreateRun(CreateRunProps createRun) {
    return new RateLimitLimitsProps(createRun, upload, searchDebug, ops);
  }

  /**
   * @return a copy of this instance with upload replaced by the given value
   */
  public RateLimitLimitsProps withUpload(UploadBudgetProps upload) {
    return new RateLimitLimitsProps(createRun, upload, searchDebug, ops);
  }

  /**
   * @return a copy of this instance with searchDebug replaced by the given value
   */
  public RateLimitLimitsProps withSearchDebug(SearchDebugProps searchDebug) {
    return new RateLimitLimitsProps(createRun, upload, searchDebug, ops);
  }

  /**
   * @return a copy of this instance with ops replaced by the given value
   */
  public RateLimitLimitsProps withOps(OpsProps ops) {
    return new RateLimitLimitsProps(createRun, upload, searchDebug, ops);
  }
}
