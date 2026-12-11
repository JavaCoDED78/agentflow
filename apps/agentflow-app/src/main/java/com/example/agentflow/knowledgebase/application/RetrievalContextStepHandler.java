package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.ai.application.EmbeddingPort;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.StepResult;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code RETRIEVE_CONTEXT} step handler (S16-02): the RAG retrieval step of a workflow run. It
 * runs the tenant-scoped {@link RetrievalService} over the knowledge base the node config selects
 * and emits the fixed {@code RETRIEVE_CONTEXT} output contract {@code {"query", "topK", "grounded",
 * "citations"}} (WS3/WS4/E2E depend on that shape; stable key order).
 *
 * <p><b>Tenant isolation (invariant 1).</b> The tenant flows from the verified run context, never
 * from the node config; the {@code knowledgeBaseId} is untrusted config data, but it is not an
 * authorization source: {@link RetrievalService} filters by the {@code (tenantId, knowledgeBaseId)}
 * pair inside every query, so another tenant's knowledge base — or a missing one — yields an
 * <em>empty</em> grounded result ({@code grounded=false}, no citations), indistinguishable from a
 * knowledge base that does not exist. No content is ever invented to fill the gap.
 *
 * <p><b>Config keys</b> (the DSL's node config is free-form; {@code dsl-v1.md} shows {@code query}
 * and {@code top_k} for this node type): {@code query} (required, non-blank string), {@code
 * knowledgeBaseId} (required, UUID string — the knowledge base the step retrieves from; the DSL
 * node config is free-form, so the knowledge base is selected by config rather than input wiring),
 * and {@code top_k} (optional integer ≥ 1, clamped to the service's configured maximum like every
 * other retrieval path).
 *
 * <p><b>The embedding provider is opt-in (ADR-014).</b> {@link RetrievalService} degrades a hybrid
 * search to lexical-only when no {@link EmbeddingPort} is configured — acceptable for its own API,
 * but this step's contract is vector-grounded retrieval, so a skeleton boot without a provider must
 * fail <em>loud and permanent</em> here (the same ADR-014 message the service uses for its own
 * unavailable search), never silently succeed with lexical-only or empty results.
 *
 * <p>Malformed config (missing / blank / wrongly typed {@code query} or {@code knowledgeBaseId}, a
 * non-integer or sub-unit {@code top_k}) is a permanent validation failure whose message names the
 * field but never echoes the untrusted value.
 */
@Service
public class RetrievalContextStepHandler implements StepHandler {

  /** The node type this handler executes. */
  public static final String NODE_TYPE = "RETRIEVE_CONTEXT";

  private final RetrievalService retrievalService;
  private final ObjectProvider<EmbeddingPort> embeddingPort;
  private final ObjectMapper objectMapper = new ObjectMapper();

  /**
   * @param retrievalService the tenant/ACL-filtered retrieval service (always present — built by
   *     {@link com.example.agentflow.knowledgebase.application.config.RetrievalConfiguration})
   * @param embeddingPort the opt-in embedding provider (ADR-014); absent on a skeleton boot, which
   *     this handler turns into a loud, permanent failure instead of a silent degradation
   */
  public RetrievalContextStepHandler(
      RetrievalService retrievalService, ObjectProvider<EmbeddingPort> embeddingPort) {
    this.retrievalService = retrievalService;
    this.embeddingPort = embeddingPort;
  }

  @Override
  public boolean supports(String nodeType) {
    return NODE_TYPE.equals(nodeType);
  }

  @Override
  public StepResult handle(StepExecutionContext context) {
    Map<String, Object> config = context.config() == null ? Map.of() : context.config();
    String query = requiredText(config, "query");
    UUID knowledgeBaseId = requiredUuid(config, "knowledgeBaseId");
    Integer topK = optionalTopK(config);

    if (embeddingPort.getIfAvailable() == null) {
      // ADR-014: fail loud and permanent — the vector half of retrieval is this step's contract.
      throw new IllegalStateException(
          "retrieval is unavailable: no EmbeddingPort provider is configured (ADR-014)");
    }

    SearchRequest request = new SearchRequest(query, topK);
    // The search id correlates the retrieval for tracing only; it is not part of the output
    // contract and never reaches a citation.
    GroundedAnswer answer =
        retrievalService.groundedAnswer(
            context.tenantId(), knowledgeBaseId, request, UUID.randomUUID());

    boolean grounded = answer instanceof GroundedAnswer.Grounded;
    List<CitationDto> citations =
        grounded ? ((GroundedAnswer.Grounded) answer).citations() : List.of();
    // The effective top-K the retrieval actually used — the same clamping every retrieval path
    // applies — so the output reports what ran, not what was asked for.
    int effectiveTopK =
        topK == null ? retrievalService.defaultTopK() : Math.min(topK, retrievalService.maxTopK());

    // The fixed output contract (WS3/WS4/E2E depend on it), stable key order.
    Map<String, Object> output = new LinkedHashMap<>();
    output.put("query", query);
    output.put("topK", effectiveTopK);
    output.put("grounded", grounded);
    output.put("citations", citations);
    return StepResult.succeeded(writeJson(output));
  }

  private static String requiredText(Map<String, Object> config, String key) {
    Object value = config.get(key);
    if (!(value instanceof String text) || text.isBlank()) {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config must carry a non-blank '" + key + "' string");
    }
    return text;
  }

  private static UUID requiredUuid(Map<String, Object> config, String key) {
    Object value = config.get(key);
    if (!(value instanceof String text) || text.isBlank()) {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config must carry a non-blank '" + key + "' string");
    }
    try {
      return UUID.fromString(text);
    } catch (IllegalArgumentException malformed) {
      // The rethrow must not echo the untrusted value (UUID.fromString names it).
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config '" + key + "' must be a UUID");
    }
  }

  private static Integer optionalTopK(Map<String, Object> config) {
    Object value = config.get("top_k");
    if (value == null) {
      return null;
    }
    long topK;
    if (value instanceof Integer integer) {
      topK = integer;
    } else if (value instanceof Long longNumber) {
      topK = longNumber;
    } else {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config 'top_k' must be an integer");
    }
    if (topK < 1 || topK > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
          "the " + NODE_TYPE + " node config 'top_k' must be between 1 and 2147483647");
    }
    return (int) topK;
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
