package com.example.agentflow.ai.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The {@code FINALIZE} step handler (S16-02): deterministic final assembly — no LLM call — with the
 * citations of every upstream {@code RETRIEVE_CONTEXT} output re-emitted verbatim in step-key
 * order, and the fixed {@code {"summary", "citations"}} output contract.
 */
class FinalizeStepHandlerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();
  private static final String CHUNK_ID = "11111111-1111-1111-1111-111111111111";
  private static final String DOCUMENT_ID = "22222222-2222-2222-2222-222222222222";

  private final FinalizeStepHandler handler = new FinalizeStepHandler();

  @Test
  void supports_only_the_finalize_node_type() {
    assertThat(handler.supports("FINALIZE")).isTrue();
    assertThat(handler.supports("TOOL_CALL")).isFalse();
    assertThat(handler.supports("RETRIEVE_CONTEXT")).isFalse();
    assertThat(handler.supports(null)).isFalse();
  }

  @Test
  void the_summary_is_emitted_verbatim_with_the_upstream_citations() throws Exception {
    String upstream =
        "{\"query\":\"q\",\"topK\":5,\"grounded\":true,\"citations\":[{\"documentId\":\""
            + DOCUMENT_ID
            + "\",\"chunkId\":\""
            + CHUNK_ID
            + "\",\"documentName\":\"sample.pdf\",\"pageFrom\":1,\"pageTo\":2,\"score\":0.97,"
            + "\"snippet\":\"the retrieved snippet\"}]}";

    StepResult result =
        handler.handle(
            context(Map.of("summary", "the final answer"), Map.of("retrieve-1", upstream)));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(result.output())
        .isEqualTo(
            "{\"summary\":\"the final answer\",\"citations\":[{\"documentId\":\""
                + DOCUMENT_ID
                + "\",\"chunkId\":\""
                + CHUNK_ID
                + "\",\"documentName\":\"sample.pdf\",\"pageFrom\":1,\"pageTo\":2,\"score\":0.97,"
                + "\"snippet\":\"the retrieved snippet\"}]}");
  }

  @Test
  void citations_from_several_upstream_steps_merge_in_step_key_order() throws Exception {
    String first = retrievalOutput("chunk-a");
    String second = retrievalOutput("chunk-b");
    Map<String, String> upstream = new LinkedHashMap<>();
    // Insertion order deliberately opposite the step-key order: the handler sorts by key, so the
    // output is stable regardless of map iteration.
    upstream.put("retrieve-b", second);
    upstream.put("retrieve-a", first);

    StepResult result = handler.handle(context(Map.of("summary", "s"), upstream));

    assertThat(result.output())
        .isEqualTo(
            "{\"summary\":\"s\",\"citations\":[{\"documentId\":\""
                + DOCUMENT_ID
                + "\",\"chunkId\":\"chunk-a\",\"documentName\":\"doc\",\"pageFrom\":1,\"pageTo\":1,"
                + "\"score\":0.5,\"snippet\":\"a\"},{\"documentId\":\""
                + DOCUMENT_ID
                + "\",\"chunkId\":\"chunk-b\",\"documentName\":\"doc\",\"pageFrom\":1,\"pageTo\":1,"
                + "\"score\":0.5,\"snippet\":\"b\"}]}");
  }

  @Test
  void an_ungrounded_upstream_step_contributes_no_citations() throws Exception {
    String upstream = "{\"query\":\"q\",\"topK\":5,\"grounded\":false,\"citations\":[]}";

    StepResult result =
        handler.handle(context(Map.of("summary", "s"), Map.of("retrieve-1", upstream)));

    assertThat(result.output()).isEqualTo("{\"summary\":\"s\",\"citations\":[]}");
  }

  @Test
  void non_retrieval_upstream_outputs_are_skipped_not_interpreted() throws Exception {
    Map<String, String> upstream =
        Map.of(
            "noop-1", "done:noop-1", // a NOOP step's plain text — not JSON
            "tool-1", "{\"tool\":\"calculator\",\"version\":\"1\",\"result\":42}", // a tool result
            "broken-1", "{not json at all");

    StepResult result = handler.handle(context(Map.of("summary", "s"), upstream));

    // Only retrieval-shaped documents contribute citations; everything else is skipped, and a
    // malformed document never crashes the assembly.
    assertThat(result.output()).isEqualTo("{\"summary\":\"s\",\"citations\":[]}");
  }

  @Test
  void a_finalize_without_upstream_steps_emits_an_empty_citation_list() {
    StepResult result = handler.handle(context(Map.of("summary", "s"), Map.of()));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(result.output()).isEqualTo("{\"summary\":\"s\",\"citations\":[]}");
  }

  @Test
  void malformed_summary_config_is_a_permanent_validation_failure_that_never_echoes_values() {
    assertThatThrownBy(() -> handler.handle(context(Map.of(), Map.of())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'summary'");
    assertThatThrownBy(() -> handler.handle(context(Map.of("summary", "  "), Map.of())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'summary'");
    assertThatThrownBy(() -> handler.handle(context(Map.of("summary", 42), Map.of())))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'summary'")
        .hasMessageNotContaining("42");
  }

  // --- helpers -----------------------------------------------------------------------------------

  private StepExecutionContext context(
      Map<String, Object> config, Map<String, String> upstreamOutputs) {
    return new StepExecutionContext(
        TENANT, RUN, "finalize-1", "FINALIZE", config, Map.of(), upstreamOutputs, null);
  }

  private static String retrievalOutput(String chunkId) {
    return "{\"query\":\"q\",\"topK\":5,\"grounded\":true,\"citations\":[{\"documentId\":\""
        + DOCUMENT_ID
        + "\",\"chunkId\":\""
        + chunkId
        + "\",\"documentName\":\"doc\",\"pageFrom\":1,\"pageTo\":1,\"score\":0.5,\"snippet\":\""
        + (chunkId.endsWith("a") ? "a" : "b")
        + "\"}]}";
  }
}
