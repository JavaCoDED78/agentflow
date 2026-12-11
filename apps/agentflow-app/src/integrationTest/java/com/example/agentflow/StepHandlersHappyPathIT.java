package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.agentflow.ai.application.EmbeddingPort;
import com.example.agentflow.ai.application.EmbeddingResponse;
import com.example.agentflow.ai.application.FinalizeStepHandler;
import com.example.agentflow.knowledgebase.application.RetrievalContextStepHandler;
import com.example.agentflow.knowledgebase.application.RetrievalService;
import com.example.agentflow.knowledgebase.persistence.DocumentChunkRepository;
import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import com.example.agentflow.toolexecution.application.BoundedToolExecutor;
import com.example.agentflow.toolexecution.application.BuiltInToolInvocations;
import com.example.agentflow.toolexecution.application.BuiltInTools;
import com.example.agentflow.toolexecution.application.ToolCallStepHandler;
import com.example.agentflow.toolexecution.application.ToolInvocationListener;
import com.example.agentflow.toolexecution.application.ToolInvocationPolicy;
import com.example.agentflow.toolexecution.application.ToolRegistry;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The S16-02 happy-path acceptance: the three executable workflow step handlers — {@code
 * TOOL_CALL}, {@code RETRIEVE_CONTEXT} and {@code FINALIZE} — driven in sequence over a seeded
 * knowledge base on real PostgreSQL ({@code pgvector/pgvector:0.8.6-pg18}, the exact image Compose
 * pins; never {@code H2}, per {@code AGENTS.md}).
 *
 * <p><b>The choice this IT makes.</b> It drives the three handlers directly with the real
 * repositories, the real {@link RetrievalService} and the real tool pipeline (registry → policy
 * guard → built-in seam → bounded executor), rather than a full worker graph: the worker's
 * run/step/lease machinery is proven by its own suite ({@code WorkflowWorkerEndToEndIT} and
 * friends), and what this task adds is the handlers and their wiring. The tool executor runs with
 * {@link ToolInvocationListener#NONE} — audit persistence is covered by {@code
 * ToolInvocationRepositoryIT} — while the policy decision, the schema gates and the output
 * contracts are the real production path.
 *
 * <p>Proven: a calculator call through the real pipeline emits the fixed output contract; a
 * retrieval grounds in the calling tenant's own evidence and reports an evidence gap for another
 * tenant's (or a missing) knowledge base — empty, never invented, indistinguishable from a missing
 * one (invariant 1); the requested {@code top_k} caps the result; and {@code FINALIZE} assembles
 * the retrieval's citations verbatim while skipping upstream documents that are not
 * retrieval-shaped.
 */
@Testcontainers
class StepHandlersHappyPathIT {

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID RUN = UUID.randomUUID();
  private static final ObjectMapper JSON = new ObjectMapper();

  private static JdbcTemplate jdbc;
  private static ExecutorService pool;

  private static ToolCallStepHandler toolCallHandler;
  private static RetrievalContextStepHandler retrievalHandler;
  private static FinalizeStepHandler finalizeHandler;

  @BeforeAll
  static void migrateAndWire() {
    Flyway flyway =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:migrations")
            .load();
    flyway.migrate();

    DataSource dataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(dataSource);

    // The deterministic stand-in the retrieval fixtures use: every query answers the +x unit
    // vector, so the query vector (and thus every distance) is fully controlled by the fixture
    // embeddings ("x" is identical to the query, distance 0).
    EmbeddingPort queryEmbedding =
        request -> {
          float[] query = new float[768];
          query[0] = 1f;
          return new EmbeddingResponse(request.model(), List.of(query), null);
        };
    RetrievalService retrievalService =
        new RetrievalService(
            new DocumentChunkRepository(jdbc),
            new KnowledgeBaseRepository(jdbc),
            queryEmbedding,
            10,
            50,
            0.5,
            new SimpleMeterRegistry(),
            null);
    retrievalHandler =
        new RetrievalContextStepHandler(retrievalService, providerReturning(queryEmbedding));

    // The real tool pipeline: registry seeded with the built-in descriptors, the pure policy
    // guard, the bounded executor and the built-in invocation seam.
    ToolRegistry registry = new ToolRegistry();
    BuiltInTools.builtinDescriptors().forEach(registry::register);
    pool = Executors.newFixedThreadPool(2);
    toolCallHandler =
        new ToolCallStepHandler(
            registry,
            new ToolInvocationPolicy(registry),
            new BoundedToolExecutor(pool, 2, 2, ToolInvocationListener.NONE),
            new BuiltInToolInvocations());

    finalizeHandler = new FinalizeStepHandler();
  }

  @AfterAll
  static void stopThePool() {
    if (pool != null) {
      pool.shutdownNow();
    }
  }

  /**
   * The full happy path in sequence: a calculator call through the real registry → policy → seam →
   * executor path, a grounded retrieval over the tenant's own seeded chunk, and a final assembly
   * that re-emits the retrieval's citations verbatim while skipping upstream documents that are not
   * retrieval-shaped.
   */
  @Test
  void the_three_handlers_run_in_sequence_over_a_seeded_knowledge_base() throws Exception {
    Fixture fixture = tenantWithKnowledgeBaseAndDocument("step-happy");
    UUID chunk = insertChunk(fixture.tenantId(), fixture.documentId(), 0, "x");

    // 1. TOOL_CALL: the built-in calculator through the real pipeline.
    StepResult toolStep =
        toolCallHandler.handle(
            new StepExecutionContext(
                TENANT,
                RUN,
                "tool-step",
                "TOOL_CALL",
                Map.of("tool", "calculator", "args", Map.of("expression", "6 * 7")),
                Map.of()));
    assertThat(toolStep.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    JsonNode toolOutput = JSON.readTree(toolStep.output());
    assertThat(toolOutput.get("tool").asString()).isEqualTo("calculator");
    assertThat(toolOutput.get("version").asString()).isEqualTo("1");
    assertThat(toolOutput.get("result").isNumber()).isTrue();
    assertThat(toolOutput.get("result").asDouble()).isEqualTo(42.0);

    // 2. RETRIEVE_CONTEXT: grounded in the tenant's own evidence, the fixed output contract.
    StepResult retrievalStep =
        retrievalHandler.handle(
            retrievalContext(fixture.tenantId(), fixture.knowledgeBaseId(), "q", null));
    assertThat(retrievalStep.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    JsonNode retrievalOutput = JSON.readTree(retrievalStep.output());
    assertThat(retrievalOutput.get("query").asString()).isEqualTo("q");
    assertThat(retrievalOutput.get("topK").asInt()).isEqualTo(10);
    assertThat(retrievalOutput.get("grounded").isBoolean()).isTrue();
    assertThat(retrievalOutput.get("grounded").asBoolean()).isTrue();
    JsonNode citation = retrievalOutput.get("citations").get(0);
    assertThat(parseUuid(citation.get("chunkId").asString())).isEqualTo(chunk);
    assertThat(citation.get("documentName").asString()).isEqualTo("sample.pdf");
    assertThat(citation.get("snippet").asString()).isNotBlank();

    // 3. FINALIZE: assembles the retrieval's citations verbatim; upstream documents that are not
    // retrieval-shaped (plain text, a tool result) contribute nothing.
    Map<String, String> upstreamOutputs = new LinkedHashMap<>();
    upstreamOutputs.put("retrieve-1", retrievalStep.output());
    upstreamOutputs.put("noop-1", "plain text, not JSON");
    upstreamOutputs.put("tool-1", toolStep.output());
    StepResult finalStep =
        finalizeHandler.handle(
            new StepExecutionContext(
                TENANT,
                RUN,
                "finalize-step",
                "FINALIZE",
                Map.of("summary", "the final answer"),
                upstreamOutputs));
    assertThat(finalStep.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    JsonNode finalOutput = JSON.readTree(finalStep.output());
    assertThat(finalOutput.get("summary").asString()).isEqualTo("the final answer");
    // Exactly the retrieval's citation, re-emitted verbatim; the non-retrieval upstream
    // documents (plain text, a tool result) contributed nothing.
    assertThat(finalOutput.get("citations").get(0)).isNotNull();
    assertThat(parseUuid(finalOutput.get("citations").get(0).get("chunkId").asString()))
        .isEqualTo(chunk);
    assertThat(finalOutput.get("citations").get(0).get("documentName").asString())
        .isEqualTo("sample.pdf");
    assertThat(finalOutput.get("citations").get(1)).isNull();
  }

  /**
   * Invariant 1 at the handler level over real data: another tenant's knowledge-base id — or a
   * completely missing one — yields an empty grounded result ({@code grounded=false}, no
   * citations), indistinguishable from a knowledge base that does not exist. No content is ever
   * invented to fill the gap.
   */
  @Test
  void a_cross_tenant_or_missing_knowledge_base_is_an_empty_grounded_result() throws Exception {
    Fixture tenantA = tenantWithKnowledgeBaseAndDocument("step-xkb-a");
    Fixture tenantB = tenantWithKnowledgeBaseAndDocument("step-xkb-b");
    insertChunk(tenantA.tenantId(), tenantA.documentId(), 0, "x");
    insertChunk(tenantB.tenantId(), tenantB.documentId(), 0, "x");

    StepResult crossTenant =
        retrievalHandler.handle(
            retrievalContext(tenantA.tenantId(), tenantB.knowledgeBaseId(), "q", null));
    StepResult missing =
        retrievalHandler.handle(retrievalContext(tenantA.tenantId(), uuid(), "q", null));

    // Both answers carry the same shape: an evidence gap, never a fabricated citation.
    for (StepResult answer : List.of(crossTenant, missing)) {
      assertThat(answer.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
      JsonNode output = JSON.readTree(answer.output());
      assertThat(output.get("grounded").isBoolean()).isTrue();
      assertThat(output.get("grounded").asBoolean()).isFalse();
      assertThat(output.get("citations").get(0)).isNull();
    }
    // Indistinguishable: the two answers are byte-identical — another tenant's knowledge base
    // leaks nothing that a missing one would not also reveal.
    assertThat(crossTenant.output()).isEqualTo(missing.output());
  }

  /** The requested {@code top_k} caps the retrieval on real data, and the output reports it. */
  @Test
  void the_requested_top_k_caps_the_retrieval() throws Exception {
    Fixture fixture = tenantWithKnowledgeBaseAndDocument("step-topk");
    UUID nearest = insertChunk(fixture.tenantId(), fixture.documentId(), 0, "x"); // distance 0
    UUID close = insertChunk(fixture.tenantId(), fixture.documentId(), 1, "tilt"); // ~0.011
    insertChunk(fixture.tenantId(), fixture.documentId(), 2, "tilt2"); // ~0.042 — capped out

    StepResult result =
        retrievalHandler.handle(
            retrievalContext(fixture.tenantId(), fixture.knowledgeBaseId(), "q", 2));

    assertThat(result.outcome()).isEqualTo(WorkflowStepState.SUCCEEDED);
    JsonNode output = JSON.readTree(result.output());
    assertThat(output.get("topK").asInt()).isEqualTo(2);
    assertThat(output.get("grounded").asBoolean()).isTrue();
    // The cap keeps the two closest chunks, in nearest-first order.
    assertThat(output.get("citations")).hasSize(2);
    assertThat(parseUuid(output.get("citations").get(0).get("chunkId").asString()))
        .isEqualTo(nearest);
    assertThat(parseUuid(output.get("citations").get(1).get("chunkId").asString()))
        .isEqualTo(close);
    assertThat(output.get("citations").get(2)).isNull();
  }

  // --- helpers -----------------------------------------------------------------------------------

  @SuppressWarnings("unchecked")
  private static ObjectProvider<EmbeddingPort> providerReturning(EmbeddingPort port) {
    ObjectProvider<EmbeddingPort> provider = mock(ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(port);
    return provider;
  }

  private static StepExecutionContext retrievalContext(
      UUID tenantId, UUID knowledgeBaseId, String query, Integer topK) {
    Map<String, Object> config = new LinkedHashMap<>();
    config.put("query", query);
    config.put("knowledgeBaseId", knowledgeBaseId.toString());
    if (topK != null) {
      config.put("top_k", topK);
    }
    return new StepExecutionContext(
        tenantId, RUN, "retrieve-1", "RETRIEVE_CONTEXT", config, Map.of());
  }

  private static UUID parseUuid(String value) {
    return UUID.fromString(value);
  }

  /** The tenant/knowledge-base/document chain a chunk fixture needs. */
  private record Fixture(UUID tenantId, UUID knowledgeBaseId, UUID documentId) {}

  private static Fixture tenantWithKnowledgeBaseAndDocument(String slug) {
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", UUID.randomUUID(), slug);
    UUID tenant = lookup("SELECT id FROM tenants WHERE slug = '" + slug + "'");
    UUID kb = uuid();
    jdbc.update(
        "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES (?, ?, ?, ?)",
        kb,
        tenant,
        slug + "-kb",
        "nomic-embed-text");
    UUID document = insertDocument(tenant, kb, slug);
    return new Fixture(tenant, kb, document);
  }

  private static UUID insertDocument(UUID tenant, UUID kb, String slug) {
    UUID document = uuid();
    jdbc.update(
        "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
            + "mime_type, size_bytes, sha256) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        document,
        tenant,
        kb,
        "documents/" + tenant + ".pdf",
        "sample.pdf",
        "application/pdf",
        1024L,
        "sha256-" + slug);
    return document;
  }

  private static UUID insertChunk(UUID tenant, UUID document, int index, String content) {
    UUID chunk = uuid();
    jdbc.update(
        "INSERT INTO document_chunks (id, tenant_id, document_id, pipeline_version, chunk_index, "
            + "page_from, page_to, content, content_hash, embedding) VALUES (?, ?, ?, 'v1', ?, 1, 1, "
            + "?, ?, ?::vector)",
        chunk,
        tenant,
        document,
        index,
        content,
        "hash-" + index,
        vectorLiteral(embeddingFor(content)));
    return chunk;
  }

  /**
   * The fixture embedding vocabulary: every content maps to a deterministic 768-d unit vector on
   * the +x/+y plane, so the cosine distance to the query vector (+x) is known exactly — "x" is
   * identical to the query (distance 0), "tilt" is close (~0.011), "tilt2" (~0.042), "y" is
   * orthogonal (distance 1).
   */
  private static float[] embeddingFor(String content) {
    return switch (content) {
      case "x" -> unit768(1f, 0f, 0f);
      case "tilt" -> unit768(1f, 0.15f, 0f);
      case "tilt2" -> unit768(1f, 0.3f, 0f);
      case "y" -> unit768(0f, 1f, 0f);
      default -> throw new IllegalArgumentException("no fixture embedding for " + content);
    };
  }

  private static float[] unit768(float a, float b, float c) {
    float[] v = new float[768];
    double norm = Math.sqrt(a * a + b * b + c * c);
    v[0] = a / (float) norm;
    v[1] = b / (float) norm;
    v[2] = c / (float) norm;
    return v;
  }

  private static String vectorLiteral(float[] values) {
    StringBuilder sb = new StringBuilder(values.length * 8 + 2);
    sb.append('[');
    for (int i = 0; i < values.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(Float.toString(values[i]));
    }
    sb.append(']');
    return sb.toString();
  }

  private static UUID uuid() {
    return UUID.randomUUID();
  }

  private static UUID lookup(String sql) {
    try (Statement st = connection().createStatement();
        java.sql.ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getObject(1, UUID.class) : null;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Connection connection() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }
}
