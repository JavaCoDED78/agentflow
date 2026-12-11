package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.agentflow.ai.application.EmbeddingPort;
import com.example.agentflow.ai.application.EmbeddingResponse;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The {@code RETRIEVE_CONTEXT} step handler (S16-02): the config parsing, the grounded/ungrounded
 * mapping and the output contract are the handler's job; the retrieval itself is {@link
 * RetrievalService}'s (its tenant scoping is proven against real PostgreSQL in the integration
 * suite), so the handler tests drive it with a stubbed service plus one real-service loud-failure
 * case.
 */
class RetrievalContextStepHandlerTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();
  private static final UUID KNOWLEDGE_BASE = UUID.randomUUID();
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private RetrievalService service;
  private RetrievalContextStepHandler handler;

  @BeforeEach
  void wireHandlerWithStubbedService() {
    service = mock(RetrievalService.class);
    handler = new RetrievalContextStepHandler(service, providerReturning(deterministicPort()));
    when(service.defaultTopK()).thenReturn(10);
    when(service.maxTopK()).thenReturn(50);
  }

  @Test
  void supports_only_the_retrieve_context_node_type() {
    assertThat(handler.supports("RETRIEVE_CONTEXT")).isTrue();
    assertThat(handler.supports("TOOL_CALL")).isFalse();
    assertThat(handler.supports("FINALIZE")).isFalse();
    assertThat(handler.supports(null)).isFalse();
  }

  @Test
  void a_grounded_retrieval_emits_the_output_contract() throws Exception {
    UUID chunk = UUID.randomUUID();
    UUID document = UUID.randomUUID();
    when(service.groundedAnswer(
            eq(TENANT), eq(KNOWLEDGE_BASE), any(SearchRequest.class), any(UUID.class)))
        .thenReturn(
            new GroundedAnswer.Grounded(
                List.of(
                    new CitationDto(
                        document, chunk, "sample.pdf", 1, 1, 0.97, "the retrieved snippet"))));

    StepResult result =
        handler.handle(
            context(
                Map.of("query", "q", "knowledgeBaseId", KNOWLEDGE_BASE.toString(), "top_k", 3)));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    JsonNode output = MAPPER.readTree(result.output());
    assertThat(output.get("query").asString()).isEqualTo("q");
    assertThat(output.get("topK").asInt()).isEqualTo(3);
    assertThat(output.get("grounded").asBoolean()).isTrue();
    assertThat(output.get("citations").isArray()).isTrue();
    assertThat(output.get("citations").get(0).get("chunkId").asString())
        .isEqualTo(chunk.toString());
    assertThat(output.get("citations").get(0).get("documentName").asString())
        .isEqualTo("sample.pdf");
  }

  @Test
  void the_retrieval_receives_the_query_and_the_configured_top_k() {
    when(service.groundedAnswer(
            any(UUID.class), any(UUID.class), any(SearchRequest.class), any(UUID.class)))
        .thenReturn(new GroundedAnswer.InsufficientEvidence(UUID.randomUUID()));

    handler.handle(
        context(
            Map.of(
                "query",
                "the question",
                "knowledgeBaseId",
                KNOWLEDGE_BASE.toString(),
                "top_k",
                7)));

    ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
    verify(service)
        .groundedAnswer(eq(TENANT), eq(KNOWLEDGE_BASE), request.capture(), any(UUID.class));
    assertThat(request.getValue().query()).isEqualTo("the question");
    assertThat(request.getValue().topK()).isEqualTo(7);
  }

  @Test
  void insufficient_evidence_reports_ungrounded_with_empty_citations_and_never_fabricates()
      throws Exception {
    when(service.groundedAnswer(
            any(UUID.class), any(UUID.class), any(SearchRequest.class), any(UUID.class)))
        .thenReturn(new GroundedAnswer.InsufficientEvidence(UUID.randomUUID()));

    StepResult result =
        handler.handle(context(Map.of("query", "q", "knowledgeBaseId", KNOWLEDGE_BASE.toString())));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(result.output())
        .isEqualTo("{\"query\":\"q\",\"topK\":10,\"grounded\":false,\"citations\":[]}");
  }

  @Test
  void the_reported_top_k_is_clamped_to_the_service_maximum() throws Exception {
    when(service.groundedAnswer(
            any(UUID.class), any(UUID.class), any(SearchRequest.class), any(UUID.class)))
        .thenReturn(new GroundedAnswer.InsufficientEvidence(UUID.randomUUID()));

    StepResult result =
        handler.handle(
            context(
                Map.of("query", "q", "knowledgeBaseId", KNOWLEDGE_BASE.toString(), "top_k", 100)));

    // The service clamps internally; the output reports the effective top-K, not the requested one.
    assertThat(MAPPER.readTree(result.output()).get("topK").asInt()).isEqualTo(50);
  }

  @Test
  void a_missing_top_k_reports_the_service_default() throws Exception {
    when(service.groundedAnswer(
            any(UUID.class), any(UUID.class), any(SearchRequest.class), any(UUID.class)))
        .thenReturn(new GroundedAnswer.InsufficientEvidence(UUID.randomUUID()));

    StepResult result =
        handler.handle(context(Map.of("query", "q", "knowledgeBaseId", KNOWLEDGE_BASE.toString())));

    assertThat(MAPPER.readTree(result.output()).get("topK").asInt()).isEqualTo(10);
    ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);
    verify(service)
        .groundedAnswer(any(UUID.class), any(UUID.class), request.capture(), any(UUID.class));
    assertThat(request.getValue().topK()).isNull();
  }

  @Test
  void an_absent_embedding_provider_fails_loud_and_permanent_without_touching_the_service() {
    RetrievalContextStepHandler withoutProvider =
        new RetrievalContextStepHandler(service, providerReturning(null));

    assertThatThrownBy(
            () ->
                withoutProvider.handle(
                    context(Map.of("query", "q", "knowledgeBaseId", KNOWLEDGE_BASE.toString()))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("EmbeddingPort")
        .hasMessageContaining("ADR-014");
    verifyNoInteractions(service);
  }

  @Test
  void a_missing_database_fails_loud_through_the_service() {
    // The real service with no repositories is the ADR-014 / S01-02 loud shape: the handler must
    // propagate it, never swallow it into an empty success.
    RetrievalService unwired =
        new RetrievalService(
            null, null, deterministicPort(), 10, 50, 0.5, new SimpleMeterRegistry(), null);
    RetrievalContextStepHandler unwiredHandler =
        new RetrievalContextStepHandler(unwired, providerReturning(deterministicPort()));

    assertThatThrownBy(
            () ->
                unwiredHandler.handle(
                    context(Map.of("query", "q", "knowledgeBaseId", KNOWLEDGE_BASE.toString()))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("database");
  }

  @Test
  void malformed_config_is_a_permanent_validation_failure_that_never_echoes_values() {
    assertThatThrownBy(
            () -> handler.handle(context(Map.of("knowledgeBaseId", KNOWLEDGE_BASE.toString()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'query'");
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(Map.of("query", "  ", "knowledgeBaseId", KNOWLEDGE_BASE.toString()))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'query'");
    assertThatThrownBy(() -> handler.handle(context(Map.of("query", "q"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'knowledgeBaseId'");
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(
                        Map.of(
                            "query", "q",
                            "knowledgeBaseId", "not-a-uuid-SECRET-VALUE"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'knowledgeBaseId'")
        .hasMessageNotContaining("SECRET-VALUE");
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(
                        Map.of(
                            "query",
                            "q",
                            "knowledgeBaseId",
                            KNOWLEDGE_BASE.toString(),
                            "top_k",
                            "5"))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'top_k'");
    assertThatThrownBy(
            () ->
                handler.handle(
                    context(
                        Map.of(
                            "query",
                            "q",
                            "knowledgeBaseId",
                            KNOWLEDGE_BASE.toString(),
                            "top_k",
                            0))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'top_k'");
    verifyNoInteractions(service);
  }

  // --- helpers -----------------------------------------------------------------------------------

  private StepExecutionContext context(Map<String, Object> config) {
    return new StepExecutionContext(
        TENANT, RUN, "retrieve-1", "RETRIEVE_CONTEXT", config, Map.of());
  }

  @SuppressWarnings("unchecked")
  private static ObjectProvider<EmbeddingPort> providerReturning(EmbeddingPort port) {
    ObjectProvider<EmbeddingPort> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(port);
    return provider;
  }

  /**
   * The deterministic stand-in the retrieval fixtures use: every query answers the +x unit vector.
   */
  private static EmbeddingPort deterministicPort() {
    return request -> {
      float[] query = new float[768];
      query[0] = 1f;
      return new EmbeddingResponse(request.model(), List.of(query), null);
    };
  }
}
