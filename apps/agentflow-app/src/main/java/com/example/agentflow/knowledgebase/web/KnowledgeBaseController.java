package com.example.agentflow.knowledgebase.web;

import com.example.agentflow.common.ProblemDetails;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.knowledgebase.application.KnowledgeBaseDto;
import com.example.agentflow.knowledgebase.application.KnowledgeBaseService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The {@code POST /api/v1/knowledge-bases} creation endpoint (S16-02 WS1, plan §9.3): the one
 * HTTP-boundary path that creates a {@code knowledge_bases} row. The upload endpoint ({@code POST
 * /api/v1/knowledge-bases/{id}/documents}) and the ingestion / retrieval paths all require the row
 * to exist first; before this endpoint there was no way to create one through the API at all.
 *
 * <p>This controller is the HTTP edge only — it holds no business logic of its own. It resolves the
 * tenant from the verified security context per request ({@link TenantContextResolver} — invariant
 * 1, never from input, never from configuration), validates the body through the Jakarta validator
 * ({@code @Valid}), and hands the validated envelope to the transactional {@link
 * KnowledgeBaseService}, which owns the server-issued identity, the unique-name conflict mapping
 * and the pinned {@code embeddingModel} contract.
 *
 * <p>Rejections, in order: a malformed or invalid body ({@code 400} — bean validation); an absent
 * or unresolvable tenant ({@code 401} — the resolver's single answer, invariant 1); a name that
 * already exists for this tenant ({@code 409} — the {@code unique (tenant_id, name)} constraint;
 * the same name under another tenant is allowed); an unavailable creation path ({@code 503} — a
 * skeleton boot with no database).
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases")
public class KnowledgeBaseController {

  private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseController.class);

  private final KnowledgeBaseService knowledgeBaseService;
  private final TenantContextResolver tenantContextResolver;

  public KnowledgeBaseController(
      KnowledgeBaseService knowledgeBaseService, TenantContextResolver tenantContextResolver) {
    this.knowledgeBaseService = knowledgeBaseService;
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
   * Creates a knowledge base owned by the verified tenant, pinning {@code embeddingModel} as the
   * model the collection's chunks are vectorised with.
   *
   * <p>The name is unique per tenant and immutable after creation; a clash inside the tenant is a
   * {@code 409}, the same name under another tenant inserts cleanly. The {@code embeddingModel} is
   * required (the pipeline consumes the pinned value from the row; there is no server-side default
   * to fall back on) and is returned in the response because it is honest, useful configuration
   * metadata — never a secret.
   *
   * @param body the collection name and the pinned embedding model (the tenant is never part of the
   *     body — invariant 1)
   * @return {@code 201 Created} with the {@link KnowledgeBaseDto} (server-issued id, name, status,
   *     creation instant, pinned model)
   */
  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
  @Operation(
      summary = "Create a knowledge base",
      description =
          "Creates a tenant-owned knowledge base with a unique, immutable name and pins the "
              + "embedding model the collection's chunks are vectorised with. The tenant is never "
              + "derived from the request or body.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "201",
        description =
            "the collection was created; the body carries the server-issued id, the name, the "
                + "status, the creation instant and the pinned embedding model"),
    @ApiResponse(
        responseCode = "400",
        description =
            "validation failure (blank or oversized name, blank or oversized embedding model)",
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
        responseCode = "409",
        description =
            "a knowledge base with this name already exists for this tenant (unique "
                + "(tenant_id, name); the same name under another tenant is allowed)",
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
  public ResponseEntity<KnowledgeBaseDto> create(
      @Valid @RequestBody CreateKnowledgeBaseRequest body) {
    TenantContext tenant = tenant();
    KnowledgeBaseDto dto =
        knowledgeBaseService.create(
            tenant.tenantId(), tenant.actor(), body.name(), body.embeddingModel());
    log.info("knowledge base created: knowledgeBaseId={} status={}", dto.id(), dto.status());
    return ResponseEntity.status(HttpStatus.CREATED).body(dto);
  }
}
