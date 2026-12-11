package com.example.agentflow.toolexecution.application;

import com.example.agentflow.toolexecution.domain.SchemaValidator;
import com.example.agentflow.toolexecution.domain.ToolDescriptor;
import com.example.agentflow.toolexecution.domain.ToolExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.StepResult;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code TOOL_CALL} step handler (S16-02): executes one tool call of a workflow run through the
 * real tool pipeline — registry resolution, the {@link ToolInvocationPolicy} guard, the built-in
 * invocation seam ({@link BuiltInToolInvocations}) and the bounded {@link BoundedToolExecutor} —
 * and emits the fixed {@code TOOL_CALL} output contract {@code {"tool", "version", "result"}}
 * (WS3/WS4/E2E depend on that shape; stable key order).
 *
 * <p><b>Pipeline order</b> (the tool error matrix): resolve the descriptor → policy decision →
 * budget report → input-schema validation → invocation → {@code execute} → output-schema
 * validation. The schema validations are the descriptor's contract gates owned by the handler's
 * pipeline (S08-03); {@code BoundedToolExecutor} owns timeout, concurrency, attempt history and the
 * audit record, so this handler does not duplicate any of them.
 *
 * <p><b>The node config is untrusted content</b> (invariant 7): a missing or wrongly typed {@code
 * tool} / {@code version} / {@code args} key is a permanent validation failure whose message names
 * the field but never echoes the untrusted value.
 *
 * <p><b>Capabilities.</b> The worker-built {@link ToolExecutionContext} carries an <em>empty</em>
 * capability set: every built-in tool is {@code READ_ONLY} with no required scope ({@link
 * BuiltInTools}), which the policy guard always allows; a scope-requiring tool fails safe through
 * the guard (invariant 7 — an empty capability set grants no side effect). The three-argument
 * {@code decide} attests no grant, so an approval-gated tool is always denied on this automatic
 * path (the four-argument grant seam is the future S11 approval lifecycle, S16-03).
 *
 * <p><b>Actor.</b> The context's {@code actor} is {@code null}: a worker-built context has no human
 * subject ({@link ToolExecutionContext} permits null "only where the trusted context carried
 * none"), and the audit actor is fixed to the platform by {@link ToolInvocationHistoryService}
 * ("tool calls are executed by the platform on behalf of a run").
 */
@Service
public class ToolCallStepHandler implements StepHandler {

  /** The node type this handler executes. */
  public static final String NODE_TYPE = "TOOL_CALL";

  private final ToolRegistry registry;
  private final ToolInvocationPolicy policy;
  private final BoundedToolExecutor executor;
  private final BuiltInToolInvocations invocations;
  private final ObjectMapper objectMapper = new ObjectMapper();

  /**
   * @param registry the tool registry seeded with the built-in descriptors ({@link
   *     com.example.agentflow.config.ToolRegistryConfiguration})
   * @param policy the invocation permission guard (S08-09)
   * @param executor the bounded tool executor (S08-10), built by {@link
   *     com.example.agentflow.config.ToolExecutionConfiguration}
   * @param invocations the built-in name → capability seam (S08-12)
   */
  public ToolCallStepHandler(
      ToolRegistry registry,
      ToolInvocationPolicy policy,
      BoundedToolExecutor executor,
      BuiltInToolInvocations invocations) {
    this.registry = registry;
    this.policy = policy;
    this.executor = executor;
    this.invocations = invocations;
  }

  @Override
  public boolean supports(String nodeType) {
    return NODE_TYPE.equals(nodeType);
  }

  @Override
  public StepResult handle(StepExecutionContext context) {
    Map<String, Object> config = context.config() == null ? Map.of() : context.config();
    String toolName = requiredText(config, "tool");
    String version = optionalText(config, "version");
    Map<String, Object> args = arguments(config);

    ToolDescriptor descriptor = resolve(toolName, version);

    // The worker-side call context: the tenant flows from the verified run (invariant 1), never
    // from the node config; the correlation label defaults to the run (the wiring-layer default);
    // the step key doubles as the step-run reference the attempt history records.
    ToolExecutionContext toolContext =
        ToolExecutionContext.of(
            context.tenantId(),
            null,
            context.runId(),
            context.stepKey(),
            context.runId().toString(),
            Set.of());

    // The policy guard is the single authority on whether this run may call at all (S08-09): an
    // unknown tool, a missing scope, an unknown risk class or an approval-gated action on the
    // automatic path is a permanent tool_policy_denial — the call is never made.
    String decisionVersion =
        version != null ? version : descriptor == null ? null : descriptor.version();
    PermissionDecision decision = policy.decide(toolContext, toolName, decisionVersion);
    if (decision.outcome() != ToolExecutionOutcome.ALLOWED) {
      throw new ToolPolicyDenialException(decision);
    }
    if (descriptor == null) {
      // Unreachable: the guard resolved the same (name, version) pair it would resolve here, and
      // an unresolved pair is always denied above. Kept as a fail-safe so the call path can
      // never run without a descriptor.
      throw new ToolPolicyDenialException(
          PermissionDecision.denied(
              ToolInvocationPolicy.REASON_UNKNOWN_TOOL, toolName, decisionVersion, null));
    }

    // Input validation is the pipeline's contract gate (S08-03): the descriptor's declared input
    // schema rejects malformed arguments before the tool body runs.
    SchemaValidator.of(descriptor.inputSchema()).validate(args);

    // Budget: report the call before it is made (S11-13); the worker stops the run when the
    // per-run tool-call budget is reached. A call rejected by the guard or by input validation was
    // never made, so it is never reported — the budget counts attempted calls only.
    if (context.budget() != null) {
      context.budget().recordToolCall();
    }

    ToolInvocation<Object> call =
        invocations
            .invocationFor(toolName, args)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "no built-in tool execution is registered for tool '" + toolName + "'"));

    // The bounded executor owns the per-tool timeout, the concurrency caps, the attempt history
    // and the audit record (S08-10); the descriptor carries the timeout and retry policy.
    Object result = executor.execute(toolContext, descriptor, call);

    // The output contract gate: the result must satisfy the descriptor's declared output schema.
    SchemaValidator.of(descriptor.outputSchema()).validate(result);

    // The fixed output contract (WS3/WS4/E2E depend on it), stable key order.
    Map<String, Object> output = new LinkedHashMap<>();
    output.put("tool", toolName);
    output.put("version", descriptor.version());
    output.put("result", result);
    return StepResult.succeeded(writeJson(output));
  }

  /**
   * Resolves the descriptor for the config's reference. A pinned {@code version} resolves
   * version-strictly ({@link ToolRegistry#resolve}); an unpinned reference must resolve to exactly
   * one registered version — the registry has no implicit "latest" ({@link ToolRegistry} javadoc),
   * so a name registered in several versions has to be pinned by the node config.
   */
  private ToolDescriptor resolve(String toolName, String version) {
    if (version != null) {
      return registry.resolve(toolName, version).orElse(null);
    }
    List<ToolDescriptor> matches =
        registry.all().stream()
            .filter(descriptor -> descriptor.name().equals(toolName))
            .sorted(Comparator.comparing(ToolDescriptor::version))
            .toList();
    if (matches.isEmpty()) {
      // The policy guard denies it as unknown_tool (the call is never made).
      return null;
    }
    if (matches.size() > 1) {
      throw new IllegalArgumentException(
          "tool '"
              + toolName
              + "' is registered in multiple versions; pin one with the node config 'version'");
    }
    return matches.get(0);
  }

  private static String requiredText(Map<String, Object> config, String key) {
    Object value = config.get(key);
    if (!(value instanceof String text) || text.isBlank()) {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config must carry a non-blank '" + key + "' string");
    }
    return text;
  }

  private static String optionalText(Map<String, Object> config, String key) {
    Object value = config.get(key);
    if (value == null) {
      return null;
    }
    if (!(value instanceof String text) || text.isBlank()) {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config '" + key + "' must be a non-blank string");
    }
    return text;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> arguments(Map<String, Object> config) {
    Object value = config.get("args");
    if (value == null) {
      return Map.of();
    }
    if (!(value instanceof Map<?, ?> map)) {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config 'args' must be an object");
    }
    // JSON object keys are always strings (the config is parsed from the graph JSON).
    return (Map<String, Object>) map;
  }

  private String writeJson(Map<String, Object> output) {
    try {
      return objectMapper.writeValueAsString(output);
    } catch (RuntimeException serializationFailure) {
      // Unreachable for the fixed contract shapes; a safe, non-echoing failure regardless.
      throw new IllegalStateException("the " + NODE_TYPE + " step output could not be serialized");
    }
  }
}
