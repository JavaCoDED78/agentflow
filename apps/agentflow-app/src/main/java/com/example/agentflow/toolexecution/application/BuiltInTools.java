package com.example.agentflow.toolexecution.application;

import com.example.agentflow.agentcatalog.domain.ToolRiskClass;
import com.example.agentflow.toolexecution.domain.JsonSchema;
import com.example.agentflow.toolexecution.domain.RetryPolicy;
import com.example.agentflow.toolexecution.domain.ToolDescriptor;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The built-in tool descriptors the {@link ToolRegistry} seeds at startup (S08-02).
 *
 * <p>These are the registry's seed descriptors — the <em>metadata</em> (schema, risk class, scopes,
 * timeout, retry policy) of the tools the platform ships, not their executors. The executors are
 * added later, keyed by this same {@code name} (calculator: {@code S08-05}, report formatter:
 * {@code S08-06}, the deterministic ticket lookup: {@code S08-07}, the execution adapter registry:
 * {@code S08-08}), so this factory owns the descriptor and the later tasks register their execution
 * capability by name <em>without</em> re-registering the descriptor (which would be a duplicate and
 * break startup).
 *
 * <p>Every descriptor here is a read-only tool with no side-effect scope ({@link
 * ToolDescriptor#requiredScopes()} empty) and a strictly positive timeout, so a valid, validated
 * {@link ToolDescriptor} is produced. A description is prose the Planner reads to pick a tool; it
 * is not authorization (an untrusted planner, {@code ADR-006}).
 *
 * <p>Every input and output schema is a <em>typed</em> draft 2020-12 document — typed properties,
 * {@code required} where the tool's contract needs it, and {@code additionalProperties: false} at
 * every level — so the invocation gate ({@link
 * com.example.agentflow.toolexecution.domain.SchemaValidator}, applied by the {@code TOOL_CALL}
 * step handler before the tool body runs) validates the argument <em>shape</em>: a bare {@code
 * {"type": "object"}} root accepts anything and checks nothing. The strictness mirrors each tool's
 * seam: {@link BuiltInToolInvocations} reads exactly the declared keys, so an undeclared property
 * is a typo or an injection attempt, never a contract. The seam still re-checks its arguments
 * defensively (the node config is untrusted content); the schemas are the contract the Planner, the
 * node author and the gate see.
 */
public final class BuiltInTools {

  private BuiltInTools() {}

  /**
   * @return the immutable list of built-in descriptors the registry seeds at startup, in a stable
   *     order (the order is only for diagnostics and tests)
   */
  public static List<ToolDescriptor> builtinDescriptors() {
    return List.of(calculator(), reportFormatter(), ticketLookup());
  }

  /**
   * @return the calculator descriptor: a read-only, side-effect-free expression evaluator
   */
  public static ToolDescriptor calculator() {
    return ToolDescriptor.of(
        "tool-calculator-1",
        "calculator",
        "1",
        "Evaluate a safe arithmetic expression like '2 + 3 * 4'. Read-only: it changes no state and returns a number.",
        calculatorInputSchema(),
        numberSchema(),
        Set.of(),
        ToolRiskClass.READ_ONLY,
        Duration.ofSeconds(5),
        RetryPolicy.ofDefaults(),
        false);
  }

  /**
   * @return the report formatter descriptor: a read-only, side-effect-free Markdown/JSON formatter
   */
  public static ToolDescriptor reportFormatter() {
    return ToolDescriptor.of(
        "tool-report-formatter-1",
        "report",
        "1",
        "Format structured facts and citations into a Markdown or JSON report. Read-only: it changes no state.",
        reportInputSchema(),
        reportOutputSchema(),
        Set.of(),
        ToolRiskClass.READ_ONLY,
        Duration.ofSeconds(10),
        RetryPolicy.ofDefaults(),
        false);
  }

  /**
   * @return the {@code calculator} input schema: the typed, strict contract the invocation gate
   *     enforces before the tool body runs — one required {@code expression} string and no other
   *     property, so a wrongly typed, missing or extra argument is rejected instead of silently
   *     reaching the tool. A blank expression is still a valid string here: the tool's own {@code
   *     empty-expression} contract fault answers it, the gate never pre-empts it.
   */
  private static JsonSchema calculatorInputSchema() {
    return JsonSchema.of(
        Map.of(
            "$schema",
            "https://json-schema.org/draft/2020-12/schema",
            "type",
            "object",
            "properties",
            Map.of(
                "expression",
                Map.of(
                    "type",
                    "string",
                    "description",
                    "The arithmetic expression to evaluate: + - * / and parentheses over decimal operands, e.g. '2 + 3 * 4'.")),
            "required",
            List.of("expression"),
            "additionalProperties",
            false));
  }

  /**
   * @return the {@code report} input schema: the typed, strict contract of the formatter — an
   *     optional {@code format} string (the seam resolves it to {@code MARKDOWN} or {@code JSON},
   *     defaulting to {@code MARKDOWN}) and an optional {@code facts} array whose items are fact
   *     objects ({@code text} string, {@code citations} array of citation objects with a required
   *     {@code source} string and an optional {@code url} string). No property is required at the
   *     root — an empty report is a valid, pinned call. {@code additionalProperties: false} at
   *     every level mirrors the seam's defensive argument mapping: the seam reads exactly these
   *     keys, so an undeclared key is a typo or an injection attempt, never a contract.
   */
  private static JsonSchema reportInputSchema() {
    return JsonSchema.of(
        Map.of(
            "$schema",
            "https://json-schema.org/draft/2020-12/schema",
            "type",
            "object",
            "properties",
            Map.of(
                "format",
                Map.of("type", "string", "description", "MARKDOWN (the default) or JSON."),
                "facts",
                Map.of(
                    "type",
                    "array",
                    "description",
                    "The structured facts to render, each with its citations.",
                    "items",
                    Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                            "text",
                            Map.of("type", "string"),
                            "citations",
                            Map.of(
                                "type",
                                "array",
                                "items",
                                Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of(
                                        "source",
                                        Map.of("type", "string"),
                                        "url",
                                        Map.of("type", "string")),
                                    "required",
                                    List.of("source"),
                                    "additionalProperties",
                                    false))),
                        "additionalProperties",
                        false))),
            "additionalProperties",
            false));
  }

  /**
   * @return the calculator output schema: a plain number — the tool answers with a {@link
   *     java.math.BigDecimal}, so the contract gate the executor applies to the result must accept
   *     a {@code number}, not a placeholder object (S16-02)
   */
  private static JsonSchema numberSchema() {
    return JsonSchema.of(
        Map.of("$schema", "https://json-schema.org/draft/2020-12/schema", "type", "number"));
  }

  /**
   * @return the report output schema: the JSON-friendly shape the {@code BuiltInToolInvocations}
   *     seam maps {@link com.example.agentflow.toolexecution.domain.ReportResult} to — a plain
   *     {@code ReportResult} record is not a {@code Map}, so the contract gate would reject it
   *     (S16-02)
   */
  private static JsonSchema reportOutputSchema() {
    return JsonSchema.of(
        Map.of(
            "$schema",
            "https://json-schema.org/draft/2020-12/schema",
            "type",
            "object",
            "properties",
            Map.of(
                "text", Map.of("type", "string"),
                "format", Map.of("type", "string"),
                "charCount", Map.of("type", "integer"),
                "truncated", Map.of("type", "boolean")),
            "required",
            List.of("text", "format", "charCount", "truncated")));
  }

  /**
   * @return the deterministic ticket lookup descriptor (S08-07): a read-only demo lookup of a
   *     ticket id against a fixed fixture dataset, modelling not-found, transient failure and
   *     success without any external network
   */
  public static ToolDescriptor ticketLookup() {
    return ToolDescriptor.of(
        "tool-ticket-lookup-1",
        "ticket",
        "1",
        "Look up a support ticket by ID on a fixed demo dataset - returns its status, customer and total. Read-only: no network, no state change; a missing ticket answers not-found and a flapping backend can report a transient failure a retry recovers.",
        ticketInputSchema(),
        ticketOutputSchema(),
        Set.of(),
        ToolRiskClass.READ_ONLY,
        Duration.ofSeconds(5),
        RetryPolicy.ofDefaults(),
        false);
  }

  /**
   * @return the {@code ticket.lookup} input schema: an object with the required {@code ticketId}
   *     string — typed to the demo dataset's id shape ({@code TKT-} plus four digits, the {@code
   *     pattern} the gate enforces) — and no other properties (a strict contract, so an unknown
   *     argument is rejected). A well-formed but unknown id still answers {@code NOT_FOUND} from
   *     the tool; a malformed id never reaches the tool body.
   */
  private static JsonSchema ticketInputSchema() {
    return JsonSchema.of(
        Map.of(
            "$schema",
            "https://json-schema.org/draft/2020-12/schema",
            "type",
            "object",
            "properties",
            Map.of(
                "ticketId",
                Map.of(
                    "type", "string",
                    "pattern", "^TKT-\\d{4}$",
                    "description", "The demo ticket id to look up, for example 'TKT-1001'.")),
            "required",
            List.of("ticketId"),
            "additionalProperties",
            false));
  }

  /**
   * @return the {@code ticket.lookup} output schema: an object with the answered ticket fields, a
   *     {@code found} flag and the {@code attempts} a known ticket took to answer
   */
  private static JsonSchema ticketOutputSchema() {
    return JsonSchema.of(
        Map.of(
            "$schema",
            "https://json-schema.org/draft/2020-12/schema",
            "type",
            "object",
            "properties",
            Map.of(
                "ticketId", Map.of("type", "string"),
                "customer", Map.of("type", "string"),
                "status", Map.of("type", "string"),
                "amount", Map.of("type", "number"),
                "found", Map.of("type", "boolean"),
                "attempts", Map.of("type", "integer")),
            "required",
            List.of("ticketId", "found"),
            "additionalProperties",
            false));
  }
}
