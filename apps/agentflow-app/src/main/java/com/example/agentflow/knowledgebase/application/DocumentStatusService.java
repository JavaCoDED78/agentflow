package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.DocumentStatusRow;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * The document ingestion-status read ({@code GET /api/v1/documents/{documentId}}, S16-02 WS1b, plan
 * §9.3): the HTTP-boundary use case the E2E demo consumer polls until a document's ingestion
 * reaches the terminal {@code INDEXED} state.
 *
 * <p>Deliberately a separate, small use case rather than a method on the existing {@link
 * DocumentQueryService}: that service is the <em>worker</em> read path (S10-13) with a different
 * contract — an absent database fails there as {@link IllegalStateException} ("a deployment fault
 * that no retry fixes, which a consumer's error policy classifies as permanent"), and its {@link
 * DocumentView} carries the object key and the SHA-256 the indexing worker needs but the HTTP
 * boundary must never expose. This use case is the <em>HTTP</em> read path: the skeleton boot fails
 * loudly with {@code 503} (the {@link KnowledgeBaseService} / {@code DocumentService} idiom), and
 * the returned {@link DocumentStatusDto} excludes every internal field. The two read paths keep one
 * responsibility each, exactly like the module's other small services.
 *
 * <p>The read is by the {@code (tenant_id, id)} pair with the tenant predicate inside the query
 * itself (invariant 1): another tenant's document is indistinguishable from a missing one — both
 * answer {@code 404} with the identical, id-agnostic body (the single 403/404 masking policy), so a
 * guessed or cross-tenant id leaks neither existence nor content. A UUID is not authorization.
 *
 * <p>The repository is optional (constructor-parameter {@code @Autowired(required = false)}, the
 * {@link KnowledgeBaseService} idiom), so the application still boots without a database (S01-02)
 * and {@link #findStatus} fails loudly with {@code 503} when it is absent. No {@link
 * java.time.Clock} is injected: this is a pure read — it produces no server-side timestamp
 * (invariant 10 governs the times a service creates; the lifecycle timestamps travel from the row
 * verbatim).
 */
@Service
public class DocumentStatusService {

  private final DocumentRepository documentRepository;

  /**
   * @param documentRepository the tenant-scoped {@code documents} read path, or {@code null} when
   *     no database is configured (S01-02); injected as a constructor <em>parameter</em> with
   *     {@code required = false} so Spring null-injects it when no {@code DataSource} exists (the
   *     application still boots without a database; {@link #findStatus} fails loudly with {@code
   *     503} when it is absent — the {@link KnowledgeBaseService} / {@code DocumentService} idiom)
   */
  @Autowired
  public DocumentStatusService(@Autowired(required = false) DocumentRepository documentRepository) {
    this.documentRepository = documentRepository;
  }

  /**
   * Reads one document's ingestion status for {@code tenantId}.
   *
   * <p>The tenant predicate is part of the query itself (invariant 1): a cross-tenant or forged id
   * answers exactly like a missing one — the one, masked {@code 404} — so the read never leaks
   * whether another tenant's document exists.
   *
   * @param tenantId the owning tenant, resolved from the verified security context (never from the
   *     request path, query or headers — invariant 1)
   * @param documentId the document id to read the status of
   * @return the document's ingestion status and its safe metadata
   * @throws ResponseStatusException {@code 503} when no database is configured (S01-02); {@code
   *     404} when no such tenant-owned document exists — a cross-tenant id answers identically
   * @throws IllegalArgumentException when an argument is null (a malformed call the HTTP layer
   *     never produces: the path variable is bound as a {@code UUID} or rejected as a {@code 400})
   */
  public DocumentStatusDto findStatus(UUID tenantId, UUID documentId) {
    requireRepository();
    if (tenantId == null) {
      throw new IllegalArgumentException(
          "tenantId must not be null — there is no tenant to scope to");
    }
    if (documentId == null) {
      throw new IllegalArgumentException("documentId must not be null");
    }
    return documentRepository
        .findStatusRowByIdAndTenant(tenantId, documentId)
        .map(this::toDto)
        .orElseThrow(DocumentStatusService::notFound);
  }

  /**
   * The one, id-agnostic not-found answer: a cross-tenant and a missing id render the identical
   * status and body (the single 403/404 masking policy, invariant 1), so the reason never names the
   * id, the tenant or the existence.
   */
  private static ResponseStatusException notFound() {
    return new ResponseStatusException(HttpStatus.NOT_FOUND, "document not found");
  }

  /**
   * @param row the persistence projection (internal)
   * @return the public status view; the status travels as the domain enum, which the HTTP layer
   *     serialises as its canonical name ({@code INDEXED}) — the same shape the upload response
   *     ({@link DocumentDto}) already uses
   */
  private DocumentStatusDto toDto(DocumentStatusRow row) {
    return new DocumentStatusDto(
        row.documentId(),
        row.knowledgeBaseId(),
        row.filename(),
        row.status(),
        row.mimeType(),
        row.sizeBytes(),
        row.pageCount(),
        row.version(),
        row.createdAt(),
        row.updatedAt());
  }

  /**
   * @return the repository, or a {@code 503} when no database connection is configured (S01-02)
   */
  private DocumentRepository requireRepository() {
    if (documentRepository == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "document status is unavailable: no database connection is configured");
    }
    return documentRepository;
  }
}
