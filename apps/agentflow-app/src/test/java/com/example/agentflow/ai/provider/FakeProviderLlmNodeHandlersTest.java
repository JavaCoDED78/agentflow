package com.example.agentflow.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.ai.application.ChatModelPort;
import com.example.agentflow.ai.application.LlmEvaluateStepHandler;
import com.example.agentflow.ai.application.LlmPlanStepHandler;
import com.example.agentflow.toolexecution.application.ToolRegistry;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code LLM_PLAN} / {@code LLM_EVALUATE} step handlers (S16-02 follow-up) driven through the
 * real production wiring on the fake provider (the S09-11 convention — the same gate as {@link
 * FakeProviderPlannerEndToEndTest}): the application context boots with {@code
 * agentflow.ai.provider=fake}, the handlers are the {@code @Service} beans the worker discovers,
 * the planner runs through the real {@code PlannerService} + prompt catalogue + tool registry, and
 * CI never depends on a real model or the network.
 *
 * <p>A live provider is deliberately not exercised here: the fake provider is the CI gate, and
 * live-model verification belongs to a coordinated run (see {@code docs/ai/}).
 */
@SpringBootTest(properties = "agentflow.ai.provider=fake")
public class FakeProviderLlmNodeHandlersTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();

  private final LlmPlanStepHandler planHandler;
  private final LlmEvaluateStepHandler evaluateHandler;
  private final ToolRegistry toolRegistry;
  private final ChatModelPort chatModelPort;
  private final ObjectMapper objectMapper = new ObjectMapper();

  @Autowired
  public FakeProviderLlmNodeHandlersTest(
      LlmPlanStepHandler planHandler,
      LlmEvaluateStepHandler evaluateHandler,
      ToolRegistry toolRegistry,
      ChatModelPort chatModelPort) {
    this.planHandler = planHandler;
    this.evaluateHandler = evaluateHandler;
    this.toolRegistry = toolRegistry;
    this.chatModelPort = chatModelPort;
  }

  // The wired fake-provider bean is a context singleton shared with every @SpringBootTest on the
  // same configuration (FakeProviderPlannerEndToEndTest asserts an exact call count on it), so
  // this class resets the counter before and after each method: its model calls never leak into
  // another class, in either execution order.
  @BeforeEach
  void resetFakeProviderCallCount() {
    ((FakeModelProvider) chatModelPort).resetCalls();
  }

  @AfterEach
  void restoreFakeProviderCallCount() {
    ((FakeModelProvider) chatModelPort).resetCalls();
  }

  @Test
  void both_llm_node_handlers_are_discovered_as_step_handler_beans() {
    // The worker resolves a handler by node type from the injected bean list; both LLM node
    // types must be claimed by their handlers in the real context.
    assertThat(planHandler.supports("LLM_PLAN")).isTrue();
    assertThat(evaluateHandler.supports("LLM_EVALUATE")).isTrue();
    assertThat(planHandler.supports("LLM_EVALUATE")).isFalse();
    assertThat(evaluateHandler.supports("LLM_PLAN")).isFalse();
    // The boot-seeded registry the plan allowlist comes from carries the built-in tools.
    assertThat(toolRegistry.size()).isGreaterThan(0);
  }

  @Test
  void the_llm_plan_node_runs_end_to_end_on_the_fake_provider() {
    StepResult result =
        planHandler.handle(
            new StepExecutionContext(
                TENANT,
                RUN,
                "plan-1",
                "LLM_PLAN",
                Map.of("prompt", "plan from retrieved context"),
                Map.of(),
                Map.of(),
                null));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    JsonNode output = objectMapper.readTree(result.output());
    // The fake provider's VALID_PLAN fixture: a TOOL_CALL on the registered calculator built-in
    // plus a FINALIZE on it — both node types are in the closed vocabulary, the tool is in the
    // boot-seeded allowlist, so the gate passes and the output contract is emitted.
    assertThat(output.path("plan").path("steps")).hasSize(2);
    assertThat(output.path("plan").path("steps").get(0).path("type").asString())
        .isEqualTo("TOOL_CALL");
    assertThat(output.path("plan").path("steps").get(0).path("toolId").asString())
        .isEqualTo("calculator");
    assertThat(output.path("model").asString()).isEqualTo(FakeModelProvider.MODEL);
    assertThat(output.path("promptVersion").path("name").asString()).isEqualTo("planner");
    assertThat(output.path("promptVersion").path("hash").asString()).hasSize(64);
  }

  @Test
  void the_llm_evaluate_node_fails_loudly_on_a_completion_that_is_not_a_verdict() {
    // The fake provider answers plan JSON in every mode; a grading node must reject it through
    // the typed-verdict contract (a plan document is not a verdict), never pass it through.
    assertThatThrownBy(
            () ->
                evaluateHandler.handle(
                    new StepExecutionContext(
                        TENANT,
                        RUN,
                        "eval-1",
                        "LLM_EVALUATE",
                        Map.of("rubric", "correctness against the rubric"),
                        Map.of("result", "the computed answer"),
                        Map.of(),
                        null)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'passed'");
  }
}
