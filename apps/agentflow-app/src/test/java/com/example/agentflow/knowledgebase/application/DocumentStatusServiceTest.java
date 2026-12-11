package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.DocumentStatusRow;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * DB-free unit tests for the document ingestion-status read (S16-02 WS1b): the row-to-DTO mapping,
 * the tenant scoping of the read, the 404 masking (a cross-tenant id answers exactly like a missing
 * one) and the skeleton-boot refusal are pinned here without a database; the real PostgreSQL
 * behaviour (the tenant predicate inside the query, the timestamp round-trip through {@code
 * timestamptz}) is pinned by {@code DocumentStatusServiceIT}.
 */
class DocumentStatusServiceTest {

  private static final UUID TENANT = UUID.fromString("11111111-2222-4333-8444-555555555555");
  private static final UUID DOCUMENT = UUID.fromString("aaaaaaaa-1111-2222-3333-bbbbbbbbbbbb");
  private static final UUID KNOWLEDGE_BASE =
      UUID.fromString("cccccccc-1111-2222-3333-dddddddddddd");
  private static final Instant CREATED_AT = Instant.parse("2026-01-02T03:04:05Z");
  private static final Instant UPDATED_AT = Instant.parse("2026-01-02T03:09:08Z");

  private DocumentRepository documentRepository;
  private DocumentStatusService service;

  @BeforeEach
  void setUp() {
    documentRepository = mock(DocumentRepository.class);
    service = new DocumentStatusService(documentRepository);
  }

  private DocumentStatusRow indexedRow() {
    return new DocumentStatusRow(
        DOCUMENT,
        KNOWLEDGE_BASE,
        "report.pdf",
        "application/pdf",
        2048L,
        DocumentUploadStatus.INDEXED,
        3,
        2,
        CREATED_AT,
        UPDATED_AT);
  }

  @Test
  void the_happy_path_maps_the_tenant_scoped_row_to_the_dto() {
    when(documentRepository.findStatusRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(Optional.of(indexedRow()));

    DocumentStatusDto dto = service.findStatus(TENANT, DOCUMENT);

    assertThat(dto.documentId()).isEqualTo(DOCUMENT);
    assertThat(dto.knowledgeBaseId()).isEqualTo(KNOWLEDGE_BASE);
    assertThat(dto.filename()).isEqualTo("report.pdf");
    assertThat(dto.status()).isEqualTo(DocumentUploadStatus.INDEXED);
    assertThat(dto.mimeType()).isEqualTo("application/pdf");
    assertThat(dto.sizeBytes()).isEqualTo(2048L);
    assertThat(dto.pageCount()).isEqualTo(3);
    assertThat(dto.version()).isEqualTo(2);
    assertThat(dto.createdAt()).isEqualTo(CREATED_AT);
    assertThat(dto.updatedAt()).isEqualTo(UPDATED_AT);
    // The read runs under the verified tenant (invariant 1) — the (tenant_id, id) pair is the
    // query's scope, never a default or a request value.
    verify(documentRepository).findStatusRowByIdAndTenant(TENANT, DOCUMENT);
  }

  @Test
  void a_missing_document_is_a_404() {
    when(documentRepository.findStatusRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.findStatus(TENANT, DOCUMENT))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            ex -> {
              ResponseStatusException notFound = (ResponseStatusException) ex;
              assertThat(notFound.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
              assertThat(notFound.getReason()).isEqualTo("document not found");
            });
  }

  @Test
  void a_cross_tenant_id_is_indistinguishable_from_a_missing_one() {
    // The repository's tenant predicate is inside the query: another tenant's document answers
    // empty exactly like a missing one (invariant 1), so both render the identical 404 — the
    // same status and the same reason, so existence never leaks.
    when(documentRepository.findStatusRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(Optional.empty());

    ResponseStatusException crossTenant = catchNotFound(() -> service.findStatus(TENANT, DOCUMENT));
    ResponseStatusException missing =
        catchNotFound(() -> service.findStatus(TENANT, UUID.randomUUID()));

    assertThat(crossTenant.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(crossTenant.getReason()).isEqualTo(missing.getReason());
  }

  @Test
  void a_skeleton_boot_without_a_database_is_a_loud_503() {
    DocumentStatusService skeleton = new DocumentStatusService(null);

    assertThatThrownBy(() -> skeleton.findStatus(TENANT, DOCUMENT))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            ex -> {
              ResponseStatusException unavailable = (ResponseStatusException) ex;
              assertThat(unavailable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            });
  }

  @Test
  void a_null_tenant_is_rejected_as_an_argument_error_and_never_read() {
    assertThatThrownBy(() -> service.findStatus(null, DOCUMENT))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tenantId");

    verifyNoInteractions(documentRepository);
  }

  @Test
  void a_null_document_id_is_rejected_as_an_argument_error_and_never_read() {
    assertThatThrownBy(() -> service.findStatus(TENANT, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("documentId");

    verifyNoInteractions(documentRepository);
  }

  private ResponseStatusException catchNotFound(Runnable call) {
    try {
      call.run();
      throw new AssertionError("expected a 404 ResponseStatusException");
    } catch (ResponseStatusException ex) {
      return ex;
    }
  }
}
