package com.example.agentflow.knowledgebase.web;

import com.example.agentflow.common.ProblemDetails;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.knowledgebase.application.DocumentStatusDto;
import com.example.agentflow.knowledgebase.application.DocumentStatusService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The {@code GET /api/v1/documents/{documentId}} ingestion-status endpoint (S16-02 WS1b, plan
 * §9.3): the one HTTP-boundary path that reads a single document's lifecycle state — the E2E demo
 * consumer polls it until the document reaches {@code INDEXED}.
 *
 * <p>This controller is the HTTP edge only — it holds no business logic of its own. It resolves the
 * tenant from the verified security context per request ({@link TenantContextResolver} — invariant
 * 1, never from input, never from configuration) and hands the id pair to the read-only {@link
 * DocumentStatusService}, which owns the tenant-scoped read and the 404 masking.
 *
 * <p>Rejections, in order: a non-UUID path value ({@code 400} — the global handler's validation
 * class); an absent or unresolvable tenant ({@code 401} — the resolver's single answer, invariant
 * 1); an unknown or cross-tenant document ({@code 404} — invariant 1, a foreign document is
 * indistinguishable from a missing one); an unavailable read path ({@code 503} — a skeleton boot
 * with no database).
 */
@RestController
@RequestMapping("/api/v1/documents")
public class DocumentStatusController {

  private static final Logger log = LoggerFactory.getLogger(DocumentStatusController.class);

  private final DocumentStatusService documentStatusService;
  private final TenantContextResolver tenantContextResolver;

  public DocumentStatusController(
      DocumentStatusService documentStatusService, TenantContextResolver tenantContextResolver) {
    this.documentStatusService = documentStatusService;
    this.tenantContextResolver = tenantContextResolver;
  }

  /**
   * Resolves the verified tenant of the current request (invariant 1). Called per request inside
   * every handler — the tenant is resolved on every invocation, never cached, never defaulted.
   */
  private TenantContext tenant() {
    return tenantContextResolver.resolveFromAuthentication(
        SecurityContextHolder.getContext().getAuthentication());
  }

  /**
   * Reads one document's ingestion status: the lifecycle state the ingestion pipeline moves {@code
   * UPLOADED → QUEUED → PROCESSING → INDEXED} through, plus the honest, non-sensitive metadata
   * (display name, content type, size, page count, version, timestamps). The response never carries
   * the object key or the digest (invariant 8); a cross-tenant id answers exactly like a missing
   * one.
   *
   * @param documentId the server-issued document id from the upload response
   * @return {@code 200 OK} with the {@link DocumentStatusDto}
   */
  @GetMapping("/{documentId}")
  @Operation(
      summary = "Read a document's ingestion status",
      description =
          "Returns the lifecycle state and the honest, non-sensitive metadata of one document: "
              + "the status the ingestion pipeline moves UPLOADED -> QUEUED -> PROCESSING -> "
              + "INDEXED through, plus display fields. The tenant is never derived from the "
              + "request; a cross-tenant id answers exactly like a missing one (404).")
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description =
            "the document was found for this tenant; the body carries the server-issued id, the "
                + "parent knowledge base, the status and the safe display fields — never a key "
                + "or a digest"),
    @ApiResponse(
        responseCode = "400",
        description = "the path value is not a UUID",
        content =
            @Content(
                mediaType = "application/problem+json",
                schema = @Schema(implementation = ProblemDetails.class))),
    @ApiResponse(
        responseCode = "401",
        description = "the request carries no verifiable tenant context (invariant 1)",
        content =
            @Content(
                mediaType = "application/problem+json",
                schema = @Schema(implementation = ProblemDetails.class))),
    @ApiResponse(
        responseCode = "404",
        description =
            "no document for this tenant (invariant 1 — a cross-tenant id is indistinguishable "
                + "from a missing one)",
        content =
            @Content(
                mediaType = "application/problem+json",
                schema = @Schema(implementation = ProblemDetails.class))),
    @ApiResponse(
        responseCode = "503",
        description = "no database connection is configured",
        content =
            @Content(
                mediaType = "application/problem+json",
                schema = @Schema(implementation = ProblemDetails.class)))
  })
  public ResponseEntity<DocumentStatusDto> status(@PathVariable UUID documentId) {
    TenantContext tenant = tenant();
    DocumentStatusDto dto = documentStatusService.findStatus(tenant.tenantId(), documentId);
    log.info("document status read: documentId={} status={}", dto.documentId(), dto.status());
    return ResponseEntity.ok(dto);
  }
}
