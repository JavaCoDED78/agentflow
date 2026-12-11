package com.example.agentflow.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.example.agentflow.common.ErrorClass;
import com.example.agentflow.toolexecution.application.BuiltInTools;
import com.example.agentflow.toolexecution.application.ToolRegistry;
import com.example.agentflow.toolexecution.domain.ToolDescriptor;
import com.example.agentflow.workflowexecution.application.StepFailure;
import com.example.agentflow.workflowexecution.application.StepFailureClassifier;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code LLM_PLAN} step handler (S16-02 follow-up): config validation, the server-side gate
 * over the model's proposal (allowlist, node vocabulary, limits, scope / approval re-check), the
 * bounded repair and budget conventions inherited from {@link PlannerService}, and the failure
 * classification the worker applies (transient vs permanent).
 */
class LlmPlanStepHandlerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();

  /** The model label the fake ports below answer with; a test label, never a real model id. */
  private static final String MODEL = "unit-test-model";

  /**
   * A valid two-step plan mirroring the fake provider's {@code VALID_PLAN} fixture: a {@code
   * TOOL_CALL} on the registered {@code calculator} built-in plus a {@code FINALIZE} on it.
   */
  private static final String VALID_PLAN_JSON =
      "{\"steps\":[{\"id\":\"s1\",\"type\":\"TOOL_CALL\",\"toolId\":\"calculator\","
          + "\"arguments\":{\"expression\":\"2+2\"}},{\"id\":\"s2\",\"type\":\"FINALIZE\","
          + "\"dependsOn\":[\"s1\"]}]}";

  private final ToolRegistry registry = new ToolRegistry();
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final StepFailureClassifier classifier = StepFailureClassifier.defaults();

  @BeforeEach
  void seedTheRegistry() {
    BuiltInTools.builtinDescriptors().forEach(registry::register);
  }

  @Test
  void supports_only_the_llm_plan_node_type() {
    LlmPlanStepHandler handler = handler(portReturning(VALID_PLAN_JSON));

    assertThat(handler.supports("LLM_PLAN")).isTrue();
    assertThat(handler.supports("TOOL_CALL")).isFalse();
    assertThat(handler.supports("FINALIZE")).isFalse();
    assertThat(handler.supports(null)).isFalse();
  }

  @Test
  void a_valid_plan_passes_the_gate_and_emits_the_output_contract() {
    StepResult result =
        handler(portReturning(VALID_PLAN_JSON))
            .handle(context(Map.of("prompt", "plan from context")));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    JsonNode output = parse(result.output());
    // The fixed output contract, stable key order: plan, model, promptVersion.
    assertThat(result.output().indexOf("\"plan\""))
        .isLessThan(result.output().indexOf("\"model\""));
    assertThat(result.output().indexOf("\"model\""))
        .isLessThan(result.output().indexOf("\"promptVersion\""));

    JsonNode plan = output.path("plan");
    assertThat(plan.path("steps")).hasSize(2);
    assertThat(plan.path("steps").get(0).path("id").asString()).isEqualTo("s1");
    assertThat(plan.path("steps").get(0).path("type").asString()).isEqualTo("TOOL_CALL");
    assertThat(plan.path("steps").get(0).path("toolId").asString()).isEqualTo("calculator");
    assertThat(plan.path("steps").get(1).path("type").asString()).isEqualTo("FINALIZE");

    assertThat(output.path("model").asString()).isEqualTo(MODEL);
    // The prompt version records which planner policy produced the plan (name, version, hash).
    assertThat(output.path("promptVersion").path("name").asString()).isEqualTo("planner");
    assertThat(output.path("promptVersion").path("version").asString()).isEqualTo("1");
    assertThat(output.path("promptVersion").path("hash").asString()).hasSize(64);
  }

  @Test
  void the_task_carries_the_prompt_and_the_inputs_labelled_untrusted() {
    List<ChatRequest> captured = new ArrayList<>();
    ChatModelPort port =
        request -> {
          captured.add(request);
          return new ChatResponse(MODEL, VALID_PLAN_JSON, "stop", null);
        };

    handler(port)
        .handle(
            context(
                Map.of("prompt", "plan from the retrieved context"),
                Map.of("ctx", "the retrieved document text")));

    assertThat(captured).hasSize(1);
    List<ChatMessage> messages = captured.get(0).messages();
    // The policy is the fixed SYSTEM message; the task (prompt + wiring) is the untrusted USER
    // content — the injection surface never reaches the policy message.
    assertThat(messages.get(0).role()).isEqualTo(MessageRole.SYSTEM);
    assertThat(messages.get(0).content()).contains("You are the planning model of AgentFlow");
    assertThat(messages.get(1).role()).isEqualTo(MessageRole.USER);
    assertThat(messages.get(1).content())
        .contains("plan from the retrieved context")
        .contains("the retrieved document text")
        .contains("untrusted");
  }

  @Test
  void missing_prompt_config_fails_loudly_without_echoing_values() {
    LlmPlanStepHandler handler = handler(portReturning(VALID_PLAN_JSON));

    assertThatThrownBy(() -> handler.handle(context(Map.of())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'prompt'");
    assertThatThrownBy(() -> handler.handle(context(Map.of("prompt", "   "))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'prompt'");
    assertThatThrownBy(() -> handler.handle(context(Map.of("prompt", 42))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'prompt'")
        .hasMessageNotContaining("42");
  }

  @Test
  void budget_max_steps_narrows_the_step_limit() {
    // A three-step plan: valid under the system limit, refused when the node narrows to two.
    String threeStepPlan =
        "{\"steps\":[{\"id\":\"s1\",\"type\":\"FINALIZE\"},{\"id\":\"s2\",\"type\":\"FINALIZE\","
            + "\"dependsOn\":[\"s1\"]},{\"id\":\"s3\",\"type\":\"FINALIZE\",\"dependsOn\":[\"s2\"]}]}";

    LlmPlanStepHandler handler = handler(portReturning(threeStepPlan));
    Map<String, Object> narrowed = Map.of("prompt", "p", "budget", Map.of("max_steps", 2));
    Map<String, Object> widened = Map.of("prompt", "p", "budget", Map.of("max_steps", 5));

    assertThatThrownBy(() -> handler.handle(context(narrowed)))
        .isInstanceOf(PlanValidationException.class)
        .hasMessageContaining("exceeds the maximum of 2");
    // The same plan passes when the node config only narrows within the system limit.
    assertThat(handler.handle(context(widened)).outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
  }

  @Test
  void wrongly_typed_budget_config_fails_loudly() {
    LlmPlanStepHandler handler = handler(portReturning(VALID_PLAN_JSON));

    assertThatThrownBy(() -> handler.handle(context(Map.of("prompt", "p", "budget", "10"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'budget'");
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("prompt", "p", "budget", Map.of("max_steps", "abc")))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'budget.max_steps'");
    assertThatThrownBy(
            () -> handler.handle(context(Map.of("prompt", "p", "budget", Map.of("max_steps", 0)))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'budget.max_steps'");
  }

  @Test
  void a_plan_referencing_an_unregistered_tool_is_rejected() {
    String smugglingPlan =
        "{\"steps\":[{\"id\":\"s1\",\"type\":\"TOOL_CALL\",\"toolId\":\"delete_everything\"}]}";

    assertThatThrownBy(
            () -> handler(portReturning(smugglingPlan)).handle(context(Map.of("prompt", "p"))))
        .isInstanceOf(PlanValidationException.class)
        .hasMessageContaining("delete_everything");
  }

  @Test
  void a_plan_with_an_unknown_node_type_is_rejected() {
    String scriptPlan = "{\"steps\":[{\"id\":\"s1\",\"type\":\"SCRIPT\"}]}";

    assertThatThrownBy(
            () -> handler(portReturning(scriptPlan)).handle(context(Map.of("prompt", "p"))))
        .isInstanceOf(PlanValidationException.class)
        .hasMessageContaining("unknown node type");
  }

  @Test
  void a_scope_requiring_tool_is_denied_on_the_worker_path() {
    // A run has no human subject: the caller's scope set is empty, so a tool requiring scopes is
    // refused by the re-check even though it is in the structural allowlist (fail-closed).
    registry.register(descriptorWithName("scoped-tool", Set.of("documents:read"), false));
    String scopedPlan =
        "{\"steps\":[{\"id\":\"s1\",\"type\":\"TOOL_CALL\",\"toolId\":\"scoped-tool\"}]}";

    assertThatThrownBy(
            () -> handler(portReturning(scopedPlan)).handle(context(Map.of("prompt", "p"))))
        .isInstanceOf(PlanValidationException.class)
        .hasMessageContaining("documents:read");
  }

  @Test
  void an_approval_gated_tool_is_denied_on_the_automatic_path() {
    // A model-proposed plan can never attest a human grant: the HUMAN_APPROVAL lifecycle is the
    // only path for an approval-gated action.
    registry.register(descriptorWithName("gated-tool", Set.of(), true));
    String gatedPlan =
        "{\"steps\":[{\"id\":\"s1\",\"type\":\"TOOL_CALL\",\"toolId\":\"gated-tool\"}]}";

    assertThatThrownBy(
            () -> handler(portReturning(gatedPlan)).handle(context(Map.of("prompt", "p"))))
        .isInstanceOf(PlanValidationException.class)
        .hasMessageContaining("human approval");
  }

  @Test
  void malformed_model_output_fails_after_the_bounded_repair() {
    AtomicInteger calls = new AtomicInteger();
    ChatModelPort port =
        request -> {
          calls.incrementAndGet();
          return new ChatResponse(MODEL, "{ not valid json", null, null);
        };

    assertThatThrownBy(() -> handler(port).handle(context(Map.of("prompt", "p"))))
        .isInstanceOf(PlannerPlanParseException.class)
        .satisfies(
            failure ->
                assertThat(((PlannerPlanParseException) failure).classification())
                    .isEqualTo(PlannerFailure.MALFORMED_JSON));
    // The bounded repair (S09-08): the initial call plus exactly one corrective retry.
    assertThat(calls.get()).isEqualTo(2);
  }

  @Test
  void provider_refusal_fails_without_a_corrective_retry() {
    AtomicInteger calls = new AtomicInteger();
    ChatModelPort port =
        request -> {
          calls.incrementAndGet();
          return new ChatResponse(MODEL, null, "content_filter", null);
        };

    assertThatThrownBy(() -> handler(port).handle(context(Map.of("prompt", "p"))))
        .isInstanceOf(PlannerPlanParseException.class)
        .satisfies(
            failure ->
                assertThat(((PlannerPlanParseException) failure).classification())
                    .isEqualTo(PlannerFailure.PROVIDER_REFUSAL));
    // A refusal is not repairable: one call, no retry.
    assertThat(calls.get()).isEqualTo(1);
  }

  @Test
  void transport_failures_keep_the_transient_signal_for_the_worker_classifier() {
    // A read timeout: the provider's own signal reaches the classifier, which maps it to the
    // transient provider_timeout class — the step is retried (invariant 6: ambiguous outcome).
    PlannerPlanParseException timeoutFailure =
        catchThrowableOfType(
            () ->
                handler(portThrowing(new RuntimeException("fake provider read timeout")))
                    .handle(context(Map.of("prompt", "p"))),
            PlannerPlanParseException.class);
    StepFailure classifiedTimeout = classifier.classify(timeoutFailure);

    assertThat(classifiedTimeout.errorClass()).isEqualTo(ErrorClass.PROVIDER_TIMEOUT);
    assertThat(classifiedTimeout.isRetryable()).isTrue();

    // An HTTP 429 maps to the transient rate-limit class the same way.
    PlannerPlanParseException rateLimitFailure =
        catchThrowableOfType(
            () ->
                handler(portThrowing(new RuntimeException("fake provider 429")))
                    .handle(context(Map.of("prompt", "p"))),
            PlannerPlanParseException.class);
    StepFailure classifiedRateLimit = classifier.classify(rateLimitFailure);

    assertThat(classifiedRateLimit.errorClass()).isEqualTo(ErrorClass.PROVIDER_RATE_LIMIT);
    assertThat(classifiedRateLimit.isRetryable()).isTrue();
  }

  @Test
  void no_provider_configured_fails_loudly_as_a_permanent_validation_failure() {
    LlmPlanStepHandler handler =
        new LlmPlanStepHandler(new PlannerService(plannerCatalogue(), MODEL, null, null), registry);

    IllegalStateException failure =
        catchThrowableOfType(
            () -> handler.handle(context(Map.of("prompt", "p"))), IllegalStateException.class);
    assertThat(failure).hasMessageContaining("no ChatModelPort configured");
    StepFailure classified = classifier.classify(failure);
    assertThat(classified.errorClass()).isEqualTo(ErrorClass.VALIDATION);
    assertThat(classified.isRetryable()).isFalse();
  }

  @Test
  void an_exhausted_model_budget_stops_the_call_before_the_request_is_sent() {
    // The budget guard (S09-10): the reservation is evaluated before every attempt, so an
    // exhausted budget stops the call before the request is sent — and the failure is permanent
    // (retrying with the same spent budget changes nothing).
    List<ChatRequest> captured = new ArrayList<>();
    ChatModelPort port =
        request -> {
          captured.add(request);
          return new ChatResponse(MODEL, VALID_PLAN_JSON, "stop", null);
        };
    ModelBudget budget =
        new ModelBudget(new BigDecimal("1"), Currency.getInstance("EUR"), new BigDecimal("2"));
    LlmPlanStepHandler handler =
        new LlmPlanStepHandler(
            new PlannerService(plannerCatalogue(), MODEL, port, budget), registry);

    InsufficientBudgetException budgetFailure =
        catchThrowableOfType(
            () -> handler.handle(context(Map.of("prompt", "p"))),
            InsufficientBudgetException.class);
    assertThat(budgetFailure).isNotNull();
    assertThat(captured).isEmpty();
    StepFailure classified = classifier.classify(budgetFailure);
    assertThat(classified.errorClass()).isEqualTo(ErrorClass.INTERNAL);
    assertThat(classified.isRetryable()).isFalse();
  }

  @Test
  void a_gate_violation_is_a_permanent_failure() {
    String smugglingPlan =
        "{\"steps\":[{\"id\":\"s1\",\"type\":\"TOOL_CALL\",\"toolId\":\"delete_everything\"}]}";

    PlanValidationException violation =
        catchThrowableOfType(
            () -> handler(portReturning(smugglingPlan)).handle(context(Map.of("prompt", "p"))),
            PlanValidationException.class);
    assertThat(violation.violations()).isNotEmpty();
    StepFailure classified = classifier.classify(violation);
    assertThat(classified.isRetryable()).isFalse();
  }

  // --- helpers -----------------------------------------------------------------------------------

  private LlmPlanStepHandler handler(ChatModelPort port) {
    return new LlmPlanStepHandler(
        new PlannerService(plannerCatalogue(), MODEL, port, null), registry);
  }

  /**
   * A same-package fake {@link PromptCataloguePort} — importing {@code ai.prompt} in this package
   * would reintroduce the {@code ai.application -> ai.prompt} cycle the S02-09 acyclicity gate
   * guards against (the same rule as {@code PlannerServiceTest} and {@code DoublePolicyGateTest}):
   * a fixed planner policy and a version whose hash satisfies {@link PromptVersion}'s SHA-256
   * validation.
   */
  private static PromptCataloguePort plannerCatalogue() {
    PromptVersion version = new PromptVersion("planner", "1", hex64('0'));
    return new PromptCataloguePort() {
      @Override
      public PromptVersion versionOf(String name) {
        return version;
      }

      @Override
      public List<ChatMessage> build(String name, String userContent) {
        return List.of(
            new ChatMessage(
                MessageRole.SYSTEM, "You are the planning model of AgentFlow. You PROPOSE."),
            new ChatMessage(MessageRole.USER, userContent));
      }
    };
  }

  private static String hex64(char digit) {
    return new String(new char[64]).replace('\0', digit);
  }

  private static ChatModelPort portReturning(String content) {
    return request -> new ChatResponse(MODEL, content, "stop", null);
  }

  private static ChatModelPort portThrowing(RuntimeException failure) {
    return request -> {
      throw failure;
    };
  }

  private static StepExecutionContext context(Map<String, Object> config) {
    return new StepExecutionContext(
        TENANT, RUN, "plan-1", "LLM_PLAN", config, Map.of(), Map.of(), null);
  }

  private static StepExecutionContext context(
      Map<String, Object> config, Map<String, Object> inputs) {
    return new StepExecutionContext(
        TENANT, RUN, "plan-1", "LLM_PLAN", config, inputs, Map.of(), null);
  }

  /**
   * A descriptor derived from a built-in (valid schemas, timeout and retry policy) with the given
   * name, required scopes and approval requirement — the policy facts the handler re-checks.
   */
  private ToolDescriptor descriptorWithName(
      String name, Set<String> requiredScopes, boolean requiresHumanApproval) {
    ToolDescriptor builtIn =
        registry.all().stream()
            .filter(descriptor -> descriptor.name().equals("calculator"))
            .findFirst()
            .orElseThrow();
    return new ToolDescriptor(
        builtIn.id() + "-" + name,
        name,
        builtIn.version(),
        builtIn.description(),
        builtIn.inputSchema(),
        builtIn.outputSchema(),
        requiredScopes,
        builtIn.riskClass(),
        builtIn.timeout(),
        builtIn.retryPolicy(),
        requiresHumanApproval);
  }

  private JsonNode parse(String json) {
    return objectMapper.readTree(json);
  }
}
