package com.example.agentflow.toolexecution.application;

/**
 * A tool call the {@link ToolInvocationPolicy} guard refused (S08-09), thrown by the {@link
 * ToolCallStepHandler} before the call is made: an unknown tool, a missing scope, an unknown risk
 * class, or an approval-gated action on the automatic path.
 *
 * <p>It extends {@link RuntimeException} directly — <em>not</em> {@link IllegalArgumentException} —
 * on purpose: the workflow step failure classifier maps malformed-input faults to the permanent
 * {@code validation} class, while a policy refusal is the taxonomy's distinct permanent {@code
 * tool_policy_denial} class (a retry with identical input cannot succeed). The classifier
 * recognizes this type by its class name (no compile edge from {@code workflowexecution}).
 *
 * <p>The message is safe to persist and log: it carries only the decision's stable reason code —
 * never the tool arguments, the caller's capabilities or any secret.
 */
public class ToolPolicyDenialException extends RuntimeException {

  private final PermissionDecision decision;

  /**
   * @param decision the guard's denial; never {@code null} and always a {@link PermissionDecision}
   *     with the {@link ToolExecutionOutcome#DENIED} outcome
   */
  public ToolPolicyDenialException(PermissionDecision decision) {
    super("tool call refused by the invocation policy: " + decision.reason());
    this.decision = decision;
  }

  /**
   * @return the guard's denial decision, so a caller can inspect the stable reason code and the
   *     scopes the caller was missing
   */
  public PermissionDecision decision() {
    return decision;
  }
}
