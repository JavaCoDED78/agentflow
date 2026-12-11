package com.example.agentflow.toolexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.agentcatalog.domain.ToolRiskClass;
import com.example.agentflow.toolexecution.domain.SchemaValidationException;
import com.example.agentflow.toolexecution.domain.SchemaValidator;
import com.example.agentflow.toolexecution.domain.ToolDescriptor;
import com.example.agentflow.workflowexecution.domain.RunExecutionLimits;
import com.example.agentflow.workflowexecution.domain.RunExecutionMonitor;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Pins the typed input schemas the built-in tool descriptors declare (an S16-02 follow-up): the
 * {@code TOOL_CALL} input gate ({@link SchemaValidator}, applied by {@link ToolCallStepHandler}
 * before the tool body runs) actually checks the argument <em>shape</em> of every built-in tool —
 * the generic bare-object roots it replaces accepted anything and checked nothing.
 *
 * <p>Both directions per tool: every argument set pinned in S16-01 (the authoring-guide examples,
 * the {@code docs/demo/tool-fixtures.md} demo ids, the E2E workflow's calculator expression) passes
 * the gate, and malformed arguments (wrong type, missing required property, extra property under
 * {@code additionalProperties: false}, a ticket id outside the declared pattern) are rejected with
 * a stable reason <em>before</em> the call is made. Descriptors are referenced by their own {@code
 * name()}/{@code version()} — never by a hardcoded spelling.
 *
 * <p>DB-free, no model/Kafka/system-clock dependency: everything here is a pure value.
 */
class BuiltInToolInputSchemasTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();

  /**
   * The S16-01 pinned argument sets, keyed by the tool's own registry name. Every built-in
   * descriptor must be covered: a built-in without a pinned set fails this suite, so a future
   * built-in cannot ship without pinning its contract.
   */
  private static final Map<String, List<Map<String, Object>>> PINNED_ARGUMENT_SETS =
      Map.of(
          "calculator",
          List.of(
              // The authoring-guide example (docs/tools/README.md) and the E2E workflow's
              // expression (scripts/e2e-happy-path.sh).
              Map.of("expression", "2 + 3 * 4"),
              Map.of("expression", "3400 + 800"),
              // A blank expression is still a valid string: the tool's own empty-expression
              // contract fault answers it — the gate must never pre-empt that.
              Map.of("expression", "")),
          "report",
          List.of(
              // The pinned default call: no facts (docs/demo/tool-fixtures.md).
              Map.of(),
              // The authoring-guide example (docs/tools/README.md).
              Map.of(
                  "format",
                  "MARKDOWN",
                  "facts",
                  List.of(
                      Map.of(
                          "text",
                          "Revenue grew 12% year over year",
                          "citations",
                          List.of(
                              Map.of(
                                  "source",
                                  "Q3 earnings report",
                                  "url",
                                  "https://example.com/q3")))))),
          "ticket",
          List.of(
              // The demo fixture ids of docs/demo/tool-fixtures.md.
              Map.of("ticketId", "TKT-1001"),
              Map.of("ticketId", "TKT-1002"),
              Map.of("ticketId", "TKT-1003")));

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
  void every_pinned_builtin_argument_set_passes_the_input_gate() {
    BuiltInTools.builtinDescriptors()
        .forEach(
            descriptor -> {
              List<Map<String, Object>> pinned = PINNED_ARGUMENT_SETS.get(descriptor.name());
              assertThat(pinned)
                  .as("built-in tool '%s' must have pinned argument sets", descriptor.name())
                  .isNotNull();
              for (Map<String, Object> arguments : pinned) {
                assertThatCode(
                        () -> SchemaValidator.of(descriptor.inputSchema()).validate(arguments))
                    .as("pinned args %s of tool '%s'", arguments, descriptor.name())
                    .doesNotThrowAnyException();
              }
            });
    // The pinned map must not drift from the registry: every pinned name is a registered
    // built-in, and every built-in is pinned.
    Set<String> registeredNames =
        BuiltInTools.builtinDescriptors().stream()
            .map(ToolDescriptor::name)
            .collect(Collectors.toSet());
    assertThat(PINNED_ARGUMENT_SETS.keySet()).isEqualTo(registeredNames);
  }

  @Test
  void the_calculator_gate_rejects_wrongly_typed_missing_and_extra_arguments() {
    // Wrong type: the expression must be a string.
    assertRejected("calculator", Map.of("expression", 42), "type-mismatch");
    // Missing required: the seam needs an expression, the gate names it.
    assertRejected("calculator", Map.of(), "missing-required");
    // Extra property: additionalProperties is false — a typo or injection never reaches the tool.
    assertRejected("calculator", Map.of("expression", "1 + 1", "operand", 2), "unknown-property");
  }

  @Test
  void the_report_gate_rejects_malformed_facts_and_citations() {
    // Wrong type at the root property.
    assertRejected("report", Map.of("facts", "not-a-list"), "type-mismatch");
    // Wrong type inside a fact, and inside a fact's citations.
    assertRejected("report", Map.of("facts", List.of(Map.of("text", 42))), "type-mismatch");
    assertRejected(
        "report", Map.of("facts", List.of(Map.of("citations", "not-a-list"))), "type-mismatch");
    // A citation requires its source — the seam rejects a source-less citation too.
    assertRejected(
        "report",
        Map.of(
            "facts", List.of(Map.of("citations", List.of(Map.of("url", "https://example.com"))))),
        "missing-required");
    // Extra properties are rejected at every level (additionalProperties: false throughout).
    assertRejected("report", Map.of("format", "MARKDOWN", "extra", true), "unknown-property");
    assertRejected(
        "report", Map.of("facts", List.of(Map.of("text", "x", "notes", "y"))), "unknown-property");
  }

  @Test
  void the_ticket_gate_enforces_the_typed_ticket_id_pattern() {
    // The structural reasons keep their stable codes.
    assertRejected("ticket", Map.of(), "missing-required");
    assertRejected("ticket", Map.of("ticketId", 42), "type-mismatch");
    assertRejected("ticket", Map.of("ticketId", "TKT-1001", "surprise", "x"), "unknown-property");
    // The declared pattern: 'TKT-' plus exactly four digits, anchored.
    assertRejected("ticket", Map.of("ticketId", "TKT-12"), "pattern-mismatch");
    assertRejected("ticket", Map.of("ticketId", "tkt-1001"), "pattern-mismatch");
    assertRejected("ticket", Map.of("ticketId", "TKT-10012"), "pattern-mismatch");
    assertRejected("ticket", Map.of("ticketId", "PROJ-1"), "pattern-mismatch");
  }

  @Test
  void the_handler_gate_blocks_malformed_arguments_before_the_tool_body_runs() {
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("tool", "calculator", "args", Map.of("expression", 42)))))
        .isInstanceOf(SchemaValidationException.class)
        .extracting(e -> ((SchemaValidationException) e).reason())
        .isEqualTo("type-mismatch");
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("tool", "ticket", "args", Map.of("ticketId", "PROJ-1")))))
        .isInstanceOf(SchemaValidationException.class)
        .extracting(e -> ((SchemaValidationException) e).reason())
        .isEqualTo("pattern-mismatch");
    // The gate rejected both calls before they were made: the budget counts attempted calls only.
    assertThat(monitor.toolCallsUsed()).isZero();
  }

  @Test
  void every_builtin_descriptor_resolves_by_its_own_name_and_version_with_a_known_risk_class() {
    BuiltInTools.builtinDescriptors()
        .forEach(
            descriptor -> {
              // Resolve by the descriptor's own name()/version() — never a hardcoded spelling.
              ToolDescriptor resolved =
                  registry
                      .resolve(descriptor.name(), descriptor.version())
                      .orElseThrow(
                          () ->
                              new AssertionError(
                                  "tool '"
                                      + descriptor.name()
                                      + "' v"
                                      + descriptor.version()
                                      + " did not resolve"));
              assertThat(resolved.riskClass()).isEqualTo(ToolRiskClass.READ_ONLY);
              assertThat(resolved.requiredScopes()).isEmpty();
              assertThat(resolved.requiresHumanApproval()).isFalse();
            });
  }

  // --- helpers -----------------------------------------------------------------------------------

  private static void assertRejected(
      String toolName, Map<String, Object> arguments, String expectedReason) {
    assertThatThrownBy(
            () -> SchemaValidator.of(descriptorOf(toolName).inputSchema()).validate(arguments))
        .isInstanceOf(SchemaValidationException.class)
        .extracting(e -> ((SchemaValidationException) e).reason())
        .isEqualTo(expectedReason);
  }

  /**
   * Resolves a built-in descriptor by its own registry name — the descriptor's {@code name()} is
   * the contract, never a hardcoded spelling variant.
   */
  private static ToolDescriptor descriptorOf(String toolName) {
    return BuiltInTools.builtinDescriptors().stream()
        .filter(descriptor -> descriptor.name().equals(toolName))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no built-in descriptor named '" + toolName + "'"));
  }

  private StepExecutionContext context(Map<String, Object> config) {
    return new StepExecutionContext(
        TENANT, RUN, "tool-1", "TOOL_CALL", config, Map.of(), Map.of(), monitor);
  }
}
