package com.example.agentflow.toolexecution.application;

import com.example.agentflow.toolexecution.domain.CalculationException;
import com.example.agentflow.toolexecution.domain.Calculator;
import com.example.agentflow.toolexecution.domain.Citation;
import com.example.agentflow.toolexecution.domain.ReportFormat;
import com.example.agentflow.toolexecution.domain.ReportFormatter;
import com.example.agentflow.toolexecution.domain.ReportRequest;
import com.example.agentflow.toolexecution.domain.ReportResult;
import com.example.agentflow.toolexecution.domain.StructuredFact;
import com.example.agentflow.toolexecution.domain.TicketLookup;
import com.example.agentflow.toolexecution.domain.TicketOutcome;
import com.example.agentflow.toolexecution.domain.TicketRecord;
import com.example.agentflow.toolexecution.domain.TicketResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * The built-in tool execution seam (S08-12): the <em>name → capability</em> mapping the {@link
 * BuiltInTools} seed descriptors were designed for. {@code BuiltInTools} owns the descriptors'
 * metadata and this class owns the executor, keyed by the same tool {@code name} — "the later tasks
 * register their execution capability by name <em>without</em> re-registering the descriptor"
 * ({@link BuiltInTools} javadoc). It closes the seam S16-02 was missing: {@code Calculator}, {@code
 * ReportFormatter} and {@code TicketLookup} existed as domain values, but nothing in main code
 * could turn a registered descriptor into an actual call.
 *
 * <p>It is a pure factory: no database, no Kafka, no time, no randomness of its own (the ticket
 * demo tool's flapping randomness lives inside {@link TicketLookup}, not here). The argument
 * mapping is defensive by construction — the {@code args} come from the node config, which is
 * untrusted content (invariant 7): a malformed value is rejected with a permanent {@link
 * IllegalArgumentException} whose message names the field but never echoes the untrusted value.
 *
 * <p>The handler composes this seam with the rest of the pipeline in the order the tool error
 * matrix defines: registry resolution → policy guard → input-schema validation → this invocation →
 * {@link BoundedToolExecutor#execute} → output-schema validation.
 */
@Service
public class BuiltInToolInvocations {

  /** The tool names this seam executes — exactly the {@link BuiltInTools} registry keys. */
  private static final Set<String> EXECUTABLE_NAMES = Set.of("calculator", "report", "ticket");

  /**
   * Resolves the built-in execution capability for a tool name and maps its arguments onto a {@link
   * ToolInvocation}.
   *
   * @param toolName the tool name from the resolved descriptor; {@code null} yields empty
   * @param args the node config's {@code args} map (never {@code null} — the caller defaults it)
   * @return the invocation, or {@link Optional#empty()} when no built-in executor exists for the
   *     name. A descriptor without an executor can only be a platform gap (the registry seeds the
   *     descriptors and this seam from the same built-in set), which the caller turns into a
   *     permanent, safe failure — never a silent success.
   * @throws IllegalArgumentException if the arguments do not match the tool's contract; the message
   *     never echoes an untrusted argument value
   * @throws CalculationException if the calculator rejects the expression (the tool's own contract
   *     — e.g. a blank or unknown-token expression); the executor unwraps and rethrows it
   */
  public Optional<ToolInvocation<Object>> invocationFor(String toolName, Map<String, Object> args) {
    if (toolName == null || !EXECUTABLE_NAMES.contains(toolName)) {
      return Optional.empty();
    }
    return switch (toolName) {
      case "calculator" -> Optional.of(calculatorInvocation(args));
      case "report" -> Optional.of(reportInvocation(args));
      case "ticket" -> Optional.of(ticketInvocation(args));
      default -> Optional.empty(); // unreachable: EXECUTABLE_NAMES guards the switch
    };
  }

  private ToolInvocation<Object> calculatorInvocation(Map<String, Object> args) {
    Object expression = args.get("expression");
    if (!(expression instanceof String text)) {
      throw new IllegalArgumentException(
          "the calculator tool requires an 'expression' string argument");
    }
    // A blank / malformed expression is the tool's own contract fault (CalculationException),
    // surfaced by the tool itself — this seam does not second-guess it.
    return () -> Calculator.evaluate(text);
  }

  private ToolInvocation<Object> reportInvocation(Map<String, Object> args) {
    ReportFormat format = parseReportFormat(args.get("format"));
    List<StructuredFact> facts = parseFacts(args.get("facts"));
    return () -> reportResult(ReportFormatter.format(new ReportRequest(format, facts)));
  }

  /**
   * Maps the formatted report onto the descriptor's declared output shape ({@code
   * BuiltInTools.reportOutputSchema()}): a plain {@link ReportResult} record is not a {@code Map},
   * so the seam hands the executor the JSON-friendly view the contract gate checks — the same
   * adapter idiom {@link #ticketResult(TicketResult)} applies.
   *
   * <p>Package-private and deterministic so the mapping is testable without the formatter's
   * truncation bounds.
   */
  static Map<String, Object> reportResult(ReportResult result) {
    Map<String, Object> mapped = new LinkedHashMap<>();
    mapped.put("text", result.text());
    mapped.put("format", result.format().name());
    mapped.put("charCount", result.charCount());
    mapped.put("truncated", result.truncated());
    return mapped;
  }

  private ReportFormat parseReportFormat(Object value) {
    if (value == null) {
      return ReportFormat.MARKDOWN;
    }
    if (value instanceof String name && !name.isBlank()) {
      try {
        return ReportFormat.valueOf(name.toUpperCase(Locale.ROOT));
      } catch (IllegalArgumentException notADesignatedFormat) {
        // The rethrow must not echo the untrusted value (valueOf names it).
        throw new IllegalArgumentException(
            "the report tool requires 'format' to be MARKDOWN or JSON");
      }
    }
    throw new IllegalArgumentException("the report tool requires 'format' to be a string");
  }

  private List<StructuredFact> parseFacts(Object value) {
    if (value == null) {
      return List.of();
    }
    if (!(value instanceof List<?> list)) {
      throw new IllegalArgumentException("the report tool requires 'facts' to be a list");
    }
    return list.stream().map(this::parseFact).toList();
  }

  private StructuredFact parseFact(Object value) {
    if (!(value instanceof Map<?, ?> fact)) {
      throw new IllegalArgumentException("each report fact must be an object");
    }
    Object text = fact.get("text");
    if (text != null && !(text instanceof String)) {
      throw new IllegalArgumentException("a report fact 'text' must be a string");
    }
    return new StructuredFact((String) text, parseCitations(fact.get("citations")));
  }

  private List<Citation> parseCitations(Object value) {
    if (value == null) {
      return List.of();
    }
    if (!(value instanceof List<?> list)) {
      throw new IllegalArgumentException("a report fact 'citations' must be a list");
    }
    return list.stream().map(this::parseCitation).toList();
  }

  private Citation parseCitation(Object value) {
    if (!(value instanceof Map<?, ?> citation)) {
      throw new IllegalArgumentException("each report citation must be an object");
    }
    Object source = citation.get("source");
    if (!(source instanceof String sourceText) || sourceText.isBlank()) {
      throw new IllegalArgumentException("a report citation requires a non-blank 'source'");
    }
    Object url = citation.get("url");
    if (url != null && !(url instanceof String)) {
      throw new IllegalArgumentException("a report citation 'url' must be a string");
    }
    return new Citation(sourceText, (String) url);
  }

  private ToolInvocation<Object> ticketInvocation(Map<String, Object> args) {
    Object ticketId = args.get("ticketId");
    // The descriptor's strict input schema already enforces this before the call; the seam
    // re-checks defensively because it is the component that builds the domain call.
    if (!(ticketId instanceof String id) || id.isBlank()) {
      throw new IllegalArgumentException("the ticket tool requires a 'ticketId' string argument");
    }
    return () -> ticketResult(TicketLookup.lookup(id));
  }

  /**
   * Maps a lookup outcome onto the descriptor's declared output shape ({@code
   * BuiltInTools.ticketOutputSchema()}): {@code ticketId} + {@code found} + {@code attempts}
   * always; the answered ticket's {@code customer} / {@code status} / {@code amount} only on
   * success (the schema's {@code additionalProperties: false} rejects anything else).
   *
   * <p>Package-private and deterministic so every outcome is testable without the demo tool's
   * flapping randomness.
   */
  static Map<String, Object> ticketResult(TicketResult result) {
    Map<String, Object> mapped = new LinkedHashMap<>();
    mapped.put("ticketId", result.ticketId());
    mapped.put("found", result.outcome() == TicketOutcome.SUCCESS);
    mapped.put("attempts", result.attemptsUsed());
    if (result.outcome() == TicketOutcome.SUCCESS) {
      TicketRecord record = result.record();
      mapped.put("customer", record.customer());
      mapped.put("status", record.status().name());
      mapped.put("amount", record.amount());
    }
    return mapped;
  }
}
