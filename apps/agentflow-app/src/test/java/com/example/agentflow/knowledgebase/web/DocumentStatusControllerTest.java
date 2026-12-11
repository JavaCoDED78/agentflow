package com.example.agentflow.knowledgebase.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.agentflow.common.error.GlobalExceptionHandler;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.knowledgebase.application.DocumentStatusDto;
import com.example.agentflow.knowledgebase.application.DocumentStatusService;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import org.springframework.web.server.ResponseStatusException;

/**
 * DB-free contract tests for the {@code GET /api/v1/documents/{documentId}} ingestion-status
 * endpoint (S16-02 WS1b): the controller is the HTTP edge, so the tests pin the response shape
 * (including the {@code status} field the E2E consumer polls), the 404 masking rendering, the
 * malformed-UUID boundary and the tenant-resolution contract without touching the database.
 *
 * <p>{@link DocumentStatusService} is mocked — its own tenant-scoping / 503 semantics are pinned by
 * {@code DocumentStatusServiceTest} and {@code DocumentStatusServiceIT}, not re-tested here. The
 * real {@link GlobalExceptionHandler} renders the Problem Details exactly as in production.
 */
class DocumentStatusControllerTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final UUID DOCUMENT = UUID.fromString("aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb");
  private static final UUID KNOWLEDGE_BASE =
      UUID.fromString("cccccccc-1111-2222-3333-dddddddddddd");
  private static final Instant CREATED_AT = Instant.parse("2026-01-02T03:04:05Z");
  private static final Instant UPDATED_AT = Instant.parse("2026-01-02T03:09:08Z");

  private DocumentStatusService documentStatusService;
  private TenantContextResolver tenantContextResolver;
  private DocumentStatusController controller;
  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    documentStatusService = mock(DocumentStatusService.class);
    // The controller must resolve the tenant per request from the verified security context
    // (ADR-026), never from a configured or default value. The stubbed resolver is the single
    // tenant authority: every service call must carry its tenant id.
    tenantContextResolver = mock(TenantContextResolver.class);
    lenient()
        .when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenReturn(new TenantContext(TENANT, "test-actor"));
    controller = new DocumentStatusController(documentStatusService, tenantContextResolver);
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .setValidator(new LocalValidatorFactoryBean())
            .build();
  }

  private void expectIndexedDocument() {
    when(documentStatusService.findStatus(TENANT, DOCUMENT))
        .thenReturn(
            new DocumentStatusDto(
                DOCUMENT,
                KNOWLEDGE_BASE,
                "report.pdf",
                DocumentUploadStatus.INDEXED,
                "application/pdf",
                2048L,
                3,
                2,
                CREATED_AT,
                UPDATED_AT));
  }

  @Test
  void a_known_document_returns_200_with_the_status_and_the_safe_metadata() throws Exception {
    expectIndexedDocument();

    mockMvc
        .perform(get("/api/v1/documents/" + DOCUMENT))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.documentId").value(DOCUMENT.toString()))
        .andExpect(jsonPath("$.knowledgeBaseId").value(KNOWLEDGE_BASE.toString()))
        .andExpect(jsonPath("$.filename").value("report.pdf"))
        .andExpect(jsonPath("$.status").value("INDEXED"))
        .andExpect(jsonPath("$.mimeType").value("application/pdf"))
        .andExpect(jsonPath("$.sizeBytes").value(2048))
        .andExpect(jsonPath("$.pageCount").value(3))
        .andExpect(jsonPath("$.version").value(2))
        .andExpect(jsonPath("$.createdAt").exists())
        .andExpect(jsonPath("$.updatedAt").exists());

    verify(documentStatusService).findStatus(TENANT, DOCUMENT);
  }

  @Test
  void an_unknown_document_id_is_a_404_not_found_problem() throws Exception {
    UUID unknown = UUID.fromString("99999999-8888-7777-6666-555555555555");
    when(documentStatusService.findStatus(TENANT, unknown))
        .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "document not found"));

    mockMvc
        .perform(get("/api/v1/documents/" + unknown))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value(404))
        .andExpect(jsonPath("$.error_class").value("not_found"));
  }

  @Test
  void a_cross_tenant_document_id_is_masked_exactly_like_a_missing_one() throws Exception {
    // Invariant 1: a document of another tenant is indistinguishable from a missing one — the
    // same status code and the same Problem Details shape (the single 403/404 masking policy).
    // The service answers both identically (its tenant predicate is inside the query); this pins
    // the rendering.
    UUID foreign = UUID.fromString("88888888-7777-6666-5555-444444444444");
    when(documentStatusService.findStatus(TENANT, foreign))
        .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "document not found"));

    mockMvc
        .perform(get("/api/v1/documents/" + foreign))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value(404))
        .andExpect(jsonPath("$.error_class").value("not_found"));
  }

  @Test
  void a_malformed_document_id_is_a_400_validation_problem() throws Exception {
    // A non-UUID path value is a client error, not a 404 (the WorkflowDefinitionControllerTest
    // precedent): the global handler classifies the conversion failure as validation.
    mockMvc
        .perform(get("/api/v1/documents/not-a-uuid"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.error_class").value("validation"));

    verify(documentStatusService, never()).findStatus(any(), any());
  }

  /**
   * The resolver is the single tenant authority: when it refuses the request (no verifiable
   * context), the endpoint must fail with a {@code 401} rather than fall back to a configured or
   * default tenant. A fallback here would let a request read another tenant's document.
   */
  @Test
  void resolver_refusal_yields_unauthorized_not_a_fallback_tenant() throws Exception {
    when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));

    mockMvc.perform(get("/api/v1/documents/" + DOCUMENT)).andExpect(status().isUnauthorized());

    verify(documentStatusService, never()).findStatus(any(), any());
  }
}
