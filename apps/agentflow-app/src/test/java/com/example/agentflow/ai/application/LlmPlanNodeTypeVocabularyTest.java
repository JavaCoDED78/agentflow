package com.example.agentflow.ai.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.workflowdefinition.domain.WorkflowNodeTypeRegistry;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The sync gate for the closed node-type vocabulary the {@code LLM_PLAN} handler re-checks a
 * proposed plan against: {@link LlmPlanStepHandler#ALLOWED_NODE_TYPES} must stay identical to
 * {@link WorkflowNodeTypeRegistry#knownTypes()} — the DSL's single fixed set of node types. If
 * either side ever drifts, this test fails the build: a proposed plan must never be validated
 * against a stale vocabulary (invariant 7 — the vocabulary is a server-side fact, not a model
 * fact).
 *
 * <p>The acyclicity gate (S02-09) scans the test tree too; this import adds an {@code
 * ai.application -> workflowdefinition} edge that is safe because {@code workflowdefinition} has no
 * dependency path back into {@code ai} — the gate stays green.
 */
class LlmPlanNodeTypeVocabularyTest {

  @Test
  void the_allowed_node_vocabulary_mirrors_the_workflow_node_type_registry() {
    assertThat(LlmPlanStepHandler.ALLOWED_NODE_TYPES)
        .isEqualTo(Set.copyOf(WorkflowNodeTypeRegistry.knownTypes()));
  }

  @Test
  void the_vocabulary_is_the_closed_dsl_node_set() {
    assertThat(LlmPlanStepHandler.ALLOWED_NODE_TYPES)
        .containsExactlyInAnyOrder(
            "RETRIEVE_CONTEXT",
            "LLM_PLAN",
            "TOOL_CALL",
            "HUMAN_APPROVAL",
            "LLM_EVALUATE",
            "FINALIZE");
  }
}
