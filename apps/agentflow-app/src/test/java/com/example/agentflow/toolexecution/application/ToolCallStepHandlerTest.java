package com.example.agentflow.toolexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.agentcatalog.domain.ToolRiskClass;
import com.example.agentflow.toolexecution.domain.CalculationException;
import com.example.agentflow.toolexecution.domain.JsonSchema;
import com.example.agentflow.toolexecution.domain.RetryPolicy;
import com.example.agentflow.toolexecution.domain.ToolDescriptor;
import com.example.agentflow.workflowexecution.domain.RunExecutionLimits;
import com.example.agentflow.workflowexecution.domain.RunExecutionMonitor;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code TOOL_CALL} step handler (S16-02) driven through the real tool pipeline — registry
 * resolution, the {@link ToolInvocationPolicy} guard, the built-in seam and the bounded executor —
 * with the pipeline order the tool error matrix defines. Every failure branch asserts a safe error
 * that never echoes the untrusted node config.
 */
class ToolCallStepHandlerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();

  private final ToolRegistry registry = new ToolRegistry();
  private ExecutorService pool;
  private ToolCallStepHandler handler;
  private RunExecutionMonitor monitor;

  @BeforeEach
  void wireTheRealPipeline() {
    BuiltInTools.builtinDescriptors().forEach(registry::register);
    pool = Executors.newFixedThreadPool(2);
    handler =
        new ToolCallStepHandler(
            registry,
            new ToolInvocationPolicy(registry),
            new BoundedToolExecutor(pool, 2, 1, ToolInvocationListener.NONE),
            new BuiltInToolInvocations());
    monitor =
        new RunExecutionMonitor(
            RunExecutionLimits.defaults(), Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
  }

  @AfterEach
  void stopThePool() {
    pool.shutdownNow();
  }

  @Test
  void supports_only_the_tool_call_node_type() {
    assertThat(handler.supports("TOOL_CALL")).isTrue();
    assertThat(handler.supports("RETRIEVE_CONTEXT")).isFalse();
    assertThat(handler.supports("NOOP")).isFalse();
    assertThat(handler.supports(null)).isFalse();
  }

  @Test
  void a_calculator_call_runs_through_the_real_pipeline_and_emits_the_output_contract() {
    StepResult result =
        handler.handle(
            context(Map.of("tool", "calculator", "args", Map.of("expression", "6 * 7"))));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    // The fixed output contract (WS3/WS4/E2E depend on it): stable key order, compact JSON.
    assertThat(result.output())
        .isEqualTo("{\"tool\":\"calculator\",\"version\":\"1\",\"result\":42}");
  }

  @Test
  void a_ticket_call_emits_the_output_contract_with_a_schema_valid_result() {
    StepResult result =
        handler.handle(context(Map.of("tool", "ticket", "args", Map.of("ticketId", "TKT-1001"))));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    ObjectMapper mapper = new ObjectMapper();
    JsonNode output = mapper.readTree(result.output());
    assertThat(output.get("tool").asString()).isEqualTo("ticket");
    assertThat(output.get("version").asString()).isEqualTo("1");
    assertThat(output.get("result").get("found").isBoolean()).isTrue();
    assertThat(output.get("result").get("attempts").isNumber()).isTrue();
  }

  @Test
  void an_unknown_tool_is_denied_by_the_policy_guard_before_any_call() {
    assertThatThrownBy(
            () -> handler.handle(context(Map.of("tool", "no_such_tool", "args", Map.of()))))
        .isInstanceOf(ToolPolicyDenialException.class)
        .satisfies(
            failure -> {
              ToolPolicyDenialException denial = (ToolPolicyDenialException) failure;
              assertThat(denial.decision().reason())
                  .isEqualTo(ToolInvocationPolicy.REASON_UNKNOWN_TOOL);
              assertThat(denial.decision().outcome()).isEqualTo(ToolExecutionOutcome.DENIED);
            });
    // A denied call was never made: the budget counts attempted calls only.
    assertThat(monitor.toolCallsUsed()).isZero();
  }

  @Test
  void a_version_pinned_unknown_tool_is_denied_as_unknown_tool() {
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("tool", "calculator", "version", "99", "args", Map.of()))))
        .isInstanceOf(ToolPolicyDenialException.class)
        .satisfies(
            failure ->
                assertThat(((ToolPolicyDenialException) failure).decision().reason())
                    .isEqualTo(ToolInvocationPolicy.REASON_UNKNOWN_TOOL));
  }

  @Test
  void a_scope_requiring_tool_is_denied_with_the_workers_empty_capabilities() {
    registry.register(descriptor("scoped", "1", Set.of("tool:write"), ToolRiskClass.WRITE, false));

    assertThatThrownBy(() -> handler.handle(context(Map.of("tool", "scoped", "args", Map.of()))))
        .isInstanceOf(ToolPolicyDenialException.class)
        .satisfies(
            failure -> {
              ToolPolicyDenialException denial = (ToolPolicyDenialException) failure;
              assertThat(denial.decision().reason())
                  .isEqualTo(ToolInvocationPolicy.REASON_MISSING_SCOPE);
              assertThat(denial.decision().missingScopes()).containsExactly("tool:write");
            });
  }

  @Test
  void an_approval_gated_tool_is_denied_on_the_automatic_path() {
    // The three-argument decide attests no grant, so a gated tool is always denied here — the
    // four-argument grant seam is the future S11 approval lifecycle (S16-03), not this path.
    registry.register(descriptor("gated", "1", Set.of(), ToolRiskClass.READ_ONLY, true));

    assertThatThrownBy(() -> handler.handle(context(Map.of("tool", "gated", "args", Map.of()))))
        .isInstanceOf(ToolPolicyDenialException.class)
        .satisfies(
            failure ->
                assertThat(((ToolPolicyDenialException) failure).decision().reason())
                    .isEqualTo(ToolInvocationPolicy.REASON_MISSING_APPROVAL));
  }

  @Test
  void malformed_config_is_a_permanent_validation_failure_that_never_echoes_values() {
    assertThatThrownBy(() -> handler.handle(context(Map.of("args", Map.of()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'tool'");
    assertThatThrownBy(() -> handler.handle(context(Map.of("tool", 42, "args", Map.of()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'tool'");
    assertThatThrownBy(
            () -> handler.handle(context(Map.of("tool", "calculator", "args", "not-an-object"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'args'")
        .hasMessageNotContaining("not-an-object");
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("tool", "calculator", "version", "", "args", Map.of()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'version'");
  }

  @Test
  void an_unpinned_name_registered_in_several_versions_must_be_pinned() {
    registry.register(
        descriptor(
            "calculator",
            "2",
            Set.of(),
            ToolRiskClass.READ_ONLY,
            false,
            JsonSchema.of(
                Map.of(
                    "$schema", "https://json-schema.org/draft/2020-12/schema",
                    "type", "number"))));

    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("tool", "calculator", "args", Map.of("expression", "6 * 7")))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("multiple versions")
        .hasMessageContaining("calculator");

    // Pinned, the second version resolves and its version is reported on the output contract. The
    // v2 descriptor declares the number output the built-in calculator seam actually returns.
    StepResult result =
        handler.handle(
            context(
                Map.of(
                    "tool", "calculator",
                    "version", "2",
                    "args", Map.of("expression", "6 * 7"))));
    assertThat(result.output()).contains("\"version\":\"2\"");
  }

  @Test
  void a_registered_tool_without_a_builtin_capability_fails_permanently() {
    // The seam is keyed by name: a descriptor the seam has no capability for is a platform gap,
    // surfaced as a permanent, safe failure — never a silent success.
    registry.register(descriptor("calc", "1", Set.of(), ToolRiskClass.READ_ONLY, false));

    assertThatThrownBy(() -> handler.handle(context(Map.of("tool", "calc", "args", Map.of()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("no built-in tool execution")
        .hasMessageContaining("calc");
  }

  @Test
  void a_calculator_contract_fault_keeps_its_own_type() {
    // The tool's own permanent fault is rethrown unchanged (the classifier maps it); the handler
    // does not wrap or soften it.
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("tool", "calculator", "args", Map.of("expression", "")))))
        .isInstanceOf(CalculationException.class);
  }

  @Test
  void the_tool_call_budget_is_reported_for_an_attempted_call_only() {
    StepExecutionContext withBudget =
        new StepExecutionContext(
            TENANT,
            RUN,
            "tool-1",
            "TOOL_CALL",
            Map.of("tool", "calculator", "args", Map.of("expression", "1 + 1")),
            Map.of(),
            Map.of(),
            monitor);

    assertThat(handler.handle(withBudget).outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(monitor.toolCallsUsed()).isEqualTo(1);

    // A denied call is never reported — the budget counts attempted calls only.
    assertThatThrownBy(
            () ->
                handler.handle(
                    new StepExecutionContext(
                        TENANT,
                        RUN,
                        "tool-2",
                        "TOOL_CALL",
                        Map.of("tool", "nope", "args", Map.of()),
                        Map.of(),
                        Map.of(),
                        monitor)))
        .isInstanceOf(ToolPolicyDenialException.class);
    assertThat(monitor.toolCallsUsed()).isEqualTo(1);
  }

  // --- helpers -----------------------------------------------------------------------------------

  private StepExecutionContext context(Map<String, Object> config) {
    return new StepExecutionContext(TENANT, RUN, "tool-1", "TOOL_CALL", config, Map.of());
  }

  private static ToolDescriptor descriptor(
      String name, String version, Set<String> scopes, ToolRiskClass risk, boolean approval) {
    return descriptor(name, version, scopes, risk, approval, objectSchema());
  }

  private static ToolDescriptor descriptor(
      String name,
      String version,
      Set<String> scopes,
      ToolRiskClass risk,
      boolean approval,
      JsonSchema outputSchema) {
    return ToolDescriptor.of(
        "tool-" + name + "-" + version,
        name,
        version,
        "a test descriptor",
        objectSchema(),
        outputSchema,
        scopes,
        risk,
        Duration.ofSeconds(5),
        RetryPolicy.ofDefaults(),
        approval);
  }

  private static JsonSchema objectSchema() {
    return JsonSchema.of(
        Map.of(
            "$schema", "https://json-schema.org/draft/2020-12/schema",
            "type", "object"));
  }
}
