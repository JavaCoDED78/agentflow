package com.example.agentflow.ai.application;

import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.StepResult;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * The {@code FINALIZE} step handler (S16-02): the pipeline's final assembly step. It is
 * deterministic by design — no LLM call, no external side effect — so a run's final answer is
 * repeatable and CI/E2E never depends on a real model (the {@link
 * com.example.agentflow.workflowexecution.application.DeterministicStepHandler} philosophy,
 * extended to the end of the graph).
 *
 * <p><b>Config.</b> The node config carries the final answer text under {@code summary} (required,
 * non-blank string, per {@code dsl-v1.md}'s {@code FINALIZE} example). A missing or wrongly typed
 * value is a permanent validation failure whose message names the field but never echoes the
 * untrusted value.
 *
 * <p><b>Citations.</b> The step re-emits the citations of every upstream {@code RETRIEVE_CONTEXT}
 * step: the worker hands the completed predecessors' raw persisted output documents keyed by step
 * key (untrusted content), and this handler parses each one, keeps the documents that match the
 * fixed {@code RETRIEVE_CONTEXT} output contract shape (a {@code grounded} boolean plus a {@code
 * citations} array), and re-emits their citation objects verbatim in step-key order, so the summary
 * is stable regardless of map iteration order. An upstream output that is not a retrieval-shaped
 * JSON document (a {@code NOOP} step's plain text, a {@code TOOL_CALL} result) contributes nothing
 * — skipping it is the correct interpretation, not a silent failure.
 *
 * <p><b>Output contract</b> (WS3/WS4/E2E depend on it): {@code {"summary", "citations"}} with
 * stable key order. The {@code LLM_PLAN} / {@code LLM_EVALUATE} node types are handled by {@link
 * LlmPlanStepHandler} / {@link LlmEvaluateStepHandler} (the S16-02 follow-up).
 */
@Service
public class FinalizeStepHandler implements StepHandler {

  /** The node type this handler executes. */
  public static final String NODE_TYPE = "FINALIZE";

  private final ObjectMapper objectMapper = new ObjectMapper();

  @Override
  public boolean supports(String nodeType) {
    return NODE_TYPE.equals(nodeType);
  }

  @Override
  public StepResult handle(StepExecutionContext context) {
    Map<String, Object> config = context.config() == null ? Map.of() : context.config();
    Object summaryValue = config.get("summary");
    if (!(summaryValue instanceof String summary) || summary.isBlank()) {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config must carry a non-blank 'summary' string");
    }

    ArrayNode citations = objectMapper.createArrayNode();
    if (context.upstreamOutputs() != null) {
      context.upstreamOutputs().entrySet().stream()
          .sorted(Map.Entry.comparingByKey())
          .forEach(entry -> collectRetrievalCitations(entry.getValue(), citations));
    }

    // The fixed output contract (WS3/WS4/E2E depend on it), stable key order.
    Map<String, Object> output = new LinkedHashMap<>();
    output.put("summary", summary);
    output.put("citations", citations);
    return StepResult.succeeded(writeJson(output));
  }

  /**
   * Parses one upstream output document and appends its citations when it matches the {@code
   * RETRIEVE_CONTEXT} output contract shape. Non-JSON or non-matching documents are skipped —
   * upstream outputs are heterogeneous (plain-text {@code NOOP} results, tool results), and only
   * retrieval-shaped documents contribute citations.
   */
  private void collectRetrievalCitations(String rawOutput, ArrayNode target) {
    if (rawOutput == null || rawOutput.isBlank()) {
      return;
    }
    JsonNode node;
    try {
      node = objectMapper.readTree(rawOutput);
    } catch (JacksonException malformed) {
      // Not JSON: an upstream output this handler cannot interpret. Skipping is correct.
      return;
    }
    if (node == null
        || !node.isObject()
        || !node.path("grounded").isBoolean()
        || !node.path("citations").isArray()) {
      return;
    }
    node.path("citations").forEach(target::add);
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
