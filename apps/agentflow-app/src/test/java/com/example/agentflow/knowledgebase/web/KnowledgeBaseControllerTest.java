package com.example.agentflow.knowledgebase.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.agentflow.common.error.GlobalExceptionHandler;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.knowledgebase.application.KnowledgeBaseDto;
import com.example.agentflow.knowledgebase.application.KnowledgeBaseService;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.server.ResponseStatusException;

/**
 * DB-free contract tests for the {@code POST /api/v1/knowledge-bases} creation endpoint (S16-02
 * WS1): the controller is the HTTP edge, so the tests pin the request/response shape, the bean
 * validation boundary and the tenant-resolution contract without touching the database.
 *
 * <p>{@link KnowledgeBaseService} is mocked — its own validation/conflict/persistence semantics are
 * pinned by {@code KnowledgeBaseServiceTest} and {@code KnowledgeBaseServiceIT}, not re-tested
 * here. The real {@link GlobalExceptionHandler} renders the Problem Details and the real Jakarta
 * validator enforces the body constraints, exactly as in production.
 */
class KnowledgeBaseControllerTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final UUID KNOWLEDGE_BASE =
      UUID.fromString("aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb");
  private static final Instant CREATED_AT = Instant.parse("2026-01-02T03:04:05Z");
  private static final String VALID_BODY =
      "{\"name\":\"Demo KB\",\"embeddingModel\":\"nomic-embed-text\"}";

  private KnowledgeBaseService knowledgeBaseService;
  private TenantContextResolver tenantContextResolver;
  private KnowledgeBaseController controller;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    knowledgeBaseService = mock(KnowledgeBaseService.class);
    // The controller must resolve the tenant per request from the verified security context
    // (ADR-026), never from a configured or default value. The stubbed resolver is the single
    // tenant authority: every service call must carry its (non-skeleton) tenant id and actor.
    tenantContextResolver = mock(TenantContextResolver.class);
    // The stub is lenient: validation-first and non-tenant paths never reach the resolver.
    lenient()
        .when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenReturn(new TenantContext(TENANT, "test-actor"));
    controller = new KnowledgeBaseController(knowledgeBaseService, tenantContextResolver);
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .setValidator(new LocalValidatorFactoryBean())
            .build();
  }

  private void expectCreateResponse() {
    when(knowledgeBaseService.create(TENANT, "test-actor", "Demo KB", "nomic-embed-text"))
        .thenReturn(
            new KnowledgeBaseDto(
                KNOWLEDGE_BASE,
                "Demo KB",
                KnowledgeBaseService.STATUS_ACTIVE,
                CREATED_AT,
                "nomic-embed-text"));
  }

  @Test
  void a_valid_request_returns_201_with_the_knowledge_base_dto() throws Exception {
    expectCreateResponse();

    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").value(KNOWLEDGE_BASE.toString()))
        .andExpect(jsonPath("$.name").value("Demo KB"))
        .andExpect(jsonPath("$.status").value("ACTIVE"))
        .andExpect(jsonPath("$.createdAt").exists())
        .andExpect(jsonPath("$.embeddingModel").value("nomic-embed-text"));

    verify(knowledgeBaseService).create(TENANT, "test-actor", "Demo KB", "nomic-embed-text");
  }

  @Test
  void a_blank_name_is_a_400_validation_problem_and_never_reaches_the_service() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"\",\"embeddingModel\":\"nomic-embed-text\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));

    verify(knowledgeBaseService, never()).create(any(), any(), any(), any());
  }

  @Test
  void a_missing_name_is_a_400_validation_problem() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"embeddingModel\":\"nomic-embed-text\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));

    verify(knowledgeBaseService, never()).create(any(), any(), any(), any());
  }

  @Test
  void an_oversized_name_is_a_400_validation_problem() throws Exception {
    String oversized = "n".repeat(201);
    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"name\":\"" + oversized + "\",\"embeddingModel\":\"nomic-embed-text\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));

    verify(knowledgeBaseService, never()).create(any(), any(), any(), any());
  }

  @Test
  void a_blank_embedding_model_is_a_400_validation_problem() throws Exception {
    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Demo KB\",\"embeddingModel\":\"\"}"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));

    verify(knowledgeBaseService, never()).create(any(), any(), any(), any());
  }

  @Test
  void a_duplicate_name_for_the_tenant_is_a_409_conflict_problem() throws Exception {
    when(knowledgeBaseService.create(any(), any(), any(), any()))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.CONFLICT, "a knowledge base named 'Demo KB' already exists"));

    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.error_class").value("conflict"));
  }

  @Test
  void a_skeleton_boot_is_a_loud_503() throws Exception {
    when(knowledgeBaseService.create(any(), any(), any(), any()))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE,
                "knowledge bases are unavailable: no database connection is configured"));

    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
        .andExpect(status().isServiceUnavailable());
  }

  /**
   * The resolver is the single tenant authority: when it refuses the request (no verifiable
   * context), the endpoint must fail with a {@code 401} rather than fall back to a configured or
   * default tenant. A fallback here would let a request create another tenant's collection.
   */
  @Test
  void resolver_refusal_yields_unauthorized_not_a_fallback_tenant() throws Exception {
    when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));

    mockMvc
        .perform(
            post("/api/v1/knowledge-bases")
                .contentType(MediaType.APPLICATION_JSON)
                .content(VALID_BODY))
        .andExpect(status().isUnauthorized());

    verify(knowledgeBaseService, never()).create(any(), any(), any(), any());
  }
}
