package com.example.agentflow.knowledgebase.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.agentflow.common.error.GlobalExceptionHandler;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.knowledgebase.application.DocumentDto;
import com.example.agentflow.knowledgebase.application.DocumentService;
import com.example.agentflow.knowledgebase.application.DocumentUploadValidator;
import com.example.agentflow.knowledgebase.domain.DocumentUploadLimits;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * DB-free contract tests for the {@code POST /api/v1/knowledge-bases/{id}/documents} upload
 * endpoint (S10-03 follow-up): the controller is the HTTP edge, so the tests pin the
 * request/response shape and the reject-before-persist contract without touching the database or
 * the object storage.
 *
 * <p>The {@link DocumentUploadValidator} is real (a tiny limit set keeps the reject-path tests
 * fast); {@link DocumentService} is mocked — its own persistence/failure semantics are pinned by
 * {@code DocumentServiceTest} and {@code DocumentServiceIT}, not re-tested here.
 */
class DocumentUploadControllerTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final UUID KNOWLEDGE_BASE =
      UUID.fromString("aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb");
  private static final UUID DOCUMENT = UUID.fromString("cccccccc-4444-5555-6666-dddddddddddd");

  private DocumentService documentService;
  private DocumentUploadController controller;
  private MockMvc mockMvc;
  private TenantContextResolver tenantContextResolver;

  @BeforeEach
  void setUp() {
    documentService = mock(DocumentService.class);
    // The controller must resolve the tenant per request from the verified security context
    // (ADR-026), never from a configured or default value. The stubbed resolver is the single
    // tenant authority: every service call must carry its (non-skeleton) tenant id and actor.
    tenantContextResolver = mock(TenantContextResolver.class);
    // The stub is lenient: validation-first and non-tenant paths never reach the resolver.
    lenient()
        .when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenReturn(new TenantContext(TENANT, "test-actor"));
    DocumentUploadValidator validator =
        new DocumentUploadValidator(new DocumentUploadLimits(1024, 255, 300));
    controller = new DocumentUploadController(documentService, validator, tenantContextResolver);
    mockMvc =
        MockMvcBuilders.standaloneSetup(controller)
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();
  }

  private MockMultipartFile pdfFile() {
    byte[] pdf = "%PDF-1.7\n% valid".getBytes(StandardCharsets.US_ASCII);
    return new MockMultipartFile("file", "report.pdf", "application/pdf", pdf);
  }

  private void expectUploadResponseDto() {
    when(documentService.upload(eq(TENANT), eq(KNOWLEDGE_BASE), any(), any(), eq("test-actor")))
        .thenReturn(new DocumentDto(DOCUMENT, KNOWLEDGE_BASE, DocumentUploadStatus.UPLOADED));
  }

  @Test
  void a_valid_upload_returns_202_with_the_document_dto() throws Exception {
    expectUploadResponseDto();

    mockMvc
        .perform(
            multipart("/api/v1/knowledge-bases/{kb}/documents", KNOWLEDGE_BASE).file(pdfFile()))
        .andExpect(status().isAccepted())
        .andExpect(jsonPath("$.documentId").value(DOCUMENT.toString()))
        .andExpect(jsonPath("$.knowledgeBaseId").value(KNOWLEDGE_BASE.toString()))
        .andExpect(jsonPath("$.status").value("UPLOADED"));

    verify(documentService).upload(eq(TENANT), eq(KNOWLEDGE_BASE), any(), any(), eq("test-actor"));
  }

  @Test
  void an_unsupported_payload_is_rejected_with_400_and_never_reaches_the_service()
      throws Exception {
    MockMultipartFile bad =
        new MockMultipartFile(
            "file", "evil.exe", "application/x-msdownload", new byte[] {0x4D, 0x5A, 0x50, 0x00});

    mockMvc
        .perform(multipart("/api/v1/knowledge-bases/{kb}/documents", KNOWLEDGE_BASE).file(bad))
        .andExpect(status().isBadRequest());

    verify(documentService, never()).upload(any(), any(), any(), any(), any());
  }

  @Test
  void an_oversized_payload_is_rejected_with_400_by_the_validation_boundary() throws Exception {
    // The validator's real bound is 1024 bytes; 1025 is over it.
    byte[] oversized = new byte[1025];
    System.arraycopy("%PDF-1.7".getBytes(StandardCharsets.US_ASCII), 0, oversized, 0, 8);
    MockMultipartFile bad = new MockMultipartFile("file", "big.pdf", "application/pdf", oversized);

    mockMvc
        .perform(multipart("/api/v1/knowledge-bases/{kb}/documents", KNOWLEDGE_BASE).file(bad))
        .andExpect(status().isBadRequest());

    verify(documentService, never()).upload(any(), any(), any(), any(), any());
  }

  @Test
  void an_unreadable_body_is_a_400_not_a_500() {
    // MockMvc cannot make the servlet parser materialize an IOException out of the file part, so
    // this pins the controller's own catch path directly — the same code the multipart layer would
    // reach (file.getBytes() throwing).
    MultipartFile unreadable = mock(MultipartFile.class);
    try {
      when(unreadable.getBytes()).thenThrow(new IOException("boom"));
    } catch (Exception e) {
      throw new RuntimeException(e);
    }

    ResponseStatusException ex =
        assertThrows(
            ResponseStatusException.class, () -> controller.upload(KNOWLEDGE_BASE, unreadable));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    verify(documentService, never()).upload(any(), any(), any(), any(), any());
  }

  @Test
  void a_missing_or_cross_tenant_knowledge_base_is_a_404() throws Exception {
    when(documentService.upload(any(), any(), any(), any(), any()))
        .thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "knowledge base not found"));

    mockMvc
        .perform(
            multipart("/api/v1/knowledge-bases/{kb}/documents", KNOWLEDGE_BASE).file(pdfFile()))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.status").value(404));
  }

  @Test
  void a_skeleton_boot_is_a_loud_503() throws Exception {
    when(documentService.upload(any(), any(), any(), any(), any()))
        .thenThrow(
            new ResponseStatusException(
                HttpStatus.SERVICE_UNAVAILABLE, "uploading a document is unavailable"));

    mockMvc
        .perform(
            multipart("/api/v1/knowledge-bases/{kb}/documents", KNOWLEDGE_BASE).file(pdfFile()))
        .andExpect(status().isServiceUnavailable());
  }

  @Test
  void the_hard_ceiling_handler_refuses_an_absurd_request_as_400() {
    // The hard ceiling is enforced at the servlet parser, not inside the controller; this pins the
    // controller's own @ExceptionHandler so the parser failure is a 400, never a 500. (The
    // realistic
    // ceiling path is a >100MB request, which no unit test should build.)
    ResponseEntity<String> response =
        controller.handleHardCeiling(new MaxUploadSizeExceededException(10L));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  /**
   * The resolver is the single tenant authority: when it refuses the request (no verifiable
   * context), the endpoint must fail with a {@code 401} rather than fall back to a configured or
   * default tenant. A fallback here would let a request mutate another tenant's data.
   */
  @Test
  void resolver_refusal_yields_unauthorized_not_a_fallback_tenant() throws Exception {
    when(tenantContextResolver.resolveFromAuthentication(any()))
        .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED));

    mockMvc
        .perform(
            multipart("/api/v1/knowledge-bases/{kb}/documents", KNOWLEDGE_BASE).file(pdfFile()))
        .andExpect(status().isUnauthorized());

    verify(documentService, never()).upload(any(), any(), any(), any(), any());
  }
}
