package com.example.agentflow.toolexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.toolexecution.domain.CalculationException;
import com.example.agentflow.toolexecution.domain.SchemaValidator;
import com.example.agentflow.toolexecution.domain.TicketRecord;
import com.example.agentflow.toolexecution.domain.TicketResult;
import com.example.agentflow.toolexecution.domain.TicketStatus;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The built-in invocation seam (S08-12): every registered built-in name maps to a real capability,
 * the argument mapping is defensive (the node config is untrusted content), and the ticket outcome
 * mapping matches the descriptor's declared output shape on every branch.
 */
class BuiltInToolInvocationsTest {

  private final BuiltInToolInvocations seam = new BuiltInToolInvocations();

  @Test
  void every_builtin_descriptor_name_has_an_execution_capability() {
    // The seam and the registry seed must stay in lockstep: a descriptor without a capability
    // would be a registered tool that can never run. The sample arguments satisfy each tool's
    // own defensive argument check (calculator/ticket require them).
    for (var descriptor : BuiltInTools.builtinDescriptors()) {
      Map<String, Object> sampleArgs =
          switch (descriptor.name()) {
            case "calculator" -> Map.of("expression", "1 + 1");
            case "ticket" -> Map.of("ticketId", "TKT-1001");
            default -> Map.of();
          };
      assertThat(seam.invocationFor(descriptor.name(), sampleArgs))
          .as("built-in '%s' must have an execution capability", descriptor.name())
          .isNotEmpty();
    }
  }

  @Test
  void an_unknown_name_has_no_capability() {
    assertThat(seam.invocationFor("no_such_tool", Map.of())).isEqualTo(Optional.empty());
    assertThat(seam.invocationFor(null, Map.of())).isEqualTo(Optional.empty());
  }

  @Test
  void the_calculator_invocation_evaluates_a_deterministic_expression() throws Exception {
    ToolInvocation<Object> call =
        seam.invocationFor("calculator", Map.of("expression", "2 + 3 * 4")).orElseThrow();

    assertThat(call.invoke()).isEqualTo(new BigDecimal("14"));
  }

  @Test
  void the_calculator_invocation_rejects_a_missing_or_wrongly_typed_expression() {
    assertThatThrownBy(() -> seam.invocationFor("calculator", Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'expression'");
    assertThatThrownBy(() -> seam.invocationFor("calculator", Map.of("expression", 42)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'expression'");
  }

  @Test
  void a_blank_expression_is_the_calculators_own_contract_fault() {
    // The seam does not second-guess the tool: a blank expression reaches Calculator.evaluate,
    // which raises its own permanent contract fault.
    ToolInvocation<Object> call =
        seam.invocationFor("calculator", Map.of("expression", "  ")).orElseThrow();

    assertThatThrownBy(call::invoke).isInstanceOf(CalculationException.class);
  }

  @Test
  void the_report_invocation_formats_facts_and_citations_deterministically() throws Exception {
    ToolInvocation<Object> call =
        seam.invocationFor(
                "report",
                Map.of(
                    "format",
                    "json",
                    "facts",
                    List.of(
                        Map.of(
                            "text",
                            "a fact",
                            "citations",
                            List.of(
                                Map.of("source", "sample.pdf", "url", "https://example.com"))))))
            .orElseThrow();

    Object result = call.invoke();
    assertThat(result).isNotNull();
    assertThat(result.toString()).contains("a fact");
  }

  @Test
  void the_report_invocation_produces_a_result_that_satisfies_its_output_schema() throws Exception {
    // The seam maps the formatter's record onto the descriptor's declared output shape (a plain
    // record is not a Map), so the executor's output contract gate accepts it.
    ToolInvocation<Object> call =
        seam.invocationFor(
                "report",
                Map.of(
                    "facts",
                    List.of(
                        Map.of(
                            "text",
                            "a fact",
                            "citations",
                            List.of(
                                Map.of("source", "sample.pdf", "url", "https://example.com"))))))
            .orElseThrow();

    Object result = call.invoke();
    assertThat(result).isInstanceOf(Map.class);
    assertThat(((Map<?, ?>) result).get("format")).isEqualTo("MARKDOWN");
    SchemaValidator.of(BuiltInTools.reportFormatter().outputSchema()).validate(result);
  }

  @Test
  void the_report_invocation_defaults_to_markdown_and_tolerates_empty_facts() throws Exception {
    ToolInvocation<Object> call = seam.invocationFor("report", Map.of()).orElseThrow();

    assertThat(call.invoke()).isNotNull();
  }

  @Test
  void the_report_invocation_rejects_malformed_arguments_without_echoing_them() {
    assertThatThrownBy(() -> seam.invocationFor("report", Map.of("format", "PDF-EXFILTRATED")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("the report tool requires 'format' to be MARKDOWN or JSON")
        .hasMessageNotContaining("PDF-EXFILTRATED");
    assertThatThrownBy(() -> seam.invocationFor("report", Map.of("facts", "not-a-list")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'facts'");
    assertThatThrownBy(
            () ->
                seam.invocationFor(
                    "report",
                    Map.of(
                        "facts",
                        List.of(
                            Map.of("citations", List.of(Map.of("url", "https://example.com")))))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'source'");
  }

  @Test
  void the_ticket_invocation_requires_a_string_ticket_id() {
    assertThatThrownBy(() -> seam.invocationFor("ticket", Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'ticketId'");
    assertThatThrownBy(() -> seam.invocationFor("ticket", Map.of("ticketId", 42)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'ticketId'");
  }

  @Test
  void the_ticket_invocation_produces_a_result_that_satisfies_its_output_schema() throws Exception {
    // The demo lookup flaps by design, but every outcome maps onto the declared output shape —
    // the result validates against the descriptor's output schema whichever branch it takes.
    ToolInvocation<Object> call =
        seam.invocationFor("ticket", Map.of("ticketId", "TKT-1001")).orElseThrow();

    Object result = call.invoke();
    SchemaValidator.of(BuiltInTools.ticketLookup().outputSchema()).validate(result);
  }

  @Test
  void the_ticket_outcome_mapping_covers_every_branch() {
    Map<String, Object> success =
        BuiltInToolInvocations.ticketResult(
            TicketResult.success(
                "TKT-1001",
                new TicketRecord("TKT-1001", "Acme", TicketStatus.OPEN, new BigDecimal("42.50")),
                2));
    assertThat(success)
        .containsEntry("ticketId", "TKT-1001")
        .containsEntry("found", true)
        .containsEntry("attempts", 2)
        .containsEntry("customer", "Acme")
        .containsEntry("status", "OPEN")
        .containsEntry("amount", new BigDecimal("42.50"));

    Map<String, Object> notFound =
        BuiltInToolInvocations.ticketResult(TicketResult.notFound("TKT-9999", 0));
    assertThat(notFound)
        .containsEntry("ticketId", "TKT-9999")
        .containsEntry("found", false)
        .containsEntry("attempts", 0)
        .doesNotContainKey("customer")
        .doesNotContainKey("status")
        .doesNotContainKey("amount");

    Map<String, Object> flapped =
        BuiltInToolInvocations.ticketResult(TicketResult.transientFailure("TKT-1001", 3));
    assertThat(flapped)
        .containsEntry("found", false)
        .containsEntry("attempts", 3)
        .doesNotContainKey("customer");
  }
}
