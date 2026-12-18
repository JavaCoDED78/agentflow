package com.example.agentflow.knowledgebase.web;

import com.example.agentflow.common.ProblemDetails;
import com.example.agentflow.identity.application.TenantContext;
import com.example.agentflow.identity.application.TenantContextResolver;
import com.example.agentflow.knowledgebase.application.DocumentDto;
import com.example.agentflow.knowledgebase.application.DocumentService;
import com.example.agentflow.knowledgebase.application.DocumentUploadValidator;
import com.example.agentflow.knowledgebase.application.ValidatedUpload;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

/**
 * The {@code POST /api/v1/knowledge-bases/{id}/documents} upload endpoint (S10-03, plan result
 * {@code POST /v1/documents}).
 *
 * <p>This controller is the HTTP edge of the document upload path; it deliberately holds no
 * business logic of its own. It resolves the tenant from the verified security context (the one
 * HTTP-boundary source, invariant 1), reads the multipart body, runs the S10-03 accept/bound checks
 * through {@link DocumentUploadValidator} — the single reject-before-persist boundary — and hands
 * the bytes and the validated envelope to the transactional {@link DocumentService} (store → row +
 * outbox commit). The service owns the duplicate-absorb, the server-issued identity and the failure
 * compensation, so nothing in this class decides what is stored or committed.
 *
 * <p>The {@code tenantId} is resolved from the verified security context per request ({@link
 * TenantContextResolver} — invariant 1, never from input, never from configuration). The
 * local-skeleton config default was removed (ADR-012 → ADR-026).
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases")
public class DocumentUploadController {

  private static final Logger log = LoggerFactory.getLogger(DocumentUploadController.class);

  private final DocumentService documentService;
  private final DocumentUploadValidator uploadValidator;
  private final TenantContextResolver tenantContextResolver;

  public DocumentUploadController(
      DocumentService documentService,
      DocumentUploadValidator uploadValidator,
      TenantContextResolver tenantContextResolver) {
    this.documentService = documentService;
    this.uploadValidator = uploadValidator;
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
   * Creates a document in the given knowledge base: validates the upload (reject-before-persist),
   * stores the original, commits the metadata row and enqueues the ingestion event atomically and
   * returns {@code 202 Accepted} with the {@link DocumentDto} — the upload is async by design
   * ({@code UPLOADED}), the pipeline runs later by the ingestion worker.
   *
   * <p>Rejections, in order: an unreadable multipart body or a non-UUID knowledge-base id ({@code
   * 400}); an oversized hard ceiling ({@code 400} — the validator's own bound is the authoritative
   * rejection); an oversized/unsupported/tampered/unreadable payload ({@code 400} — the S10-03
   * validation); an unknown or cross-tenant knowledge base ({@code 404} — invariant 1); a duplicate
   * content-identical upload (absorbed — the existing document is returned, nothing is stored or
   * committed); an unavailable upload path ({@code 503} — a skeleton boot with no database).
   *
   * @param knowledgeBaseId the knowledge base the document is uploaded into
   * @param file the multipart file part (raw bytes, never trusted; the filename and content type
   *     from the client are validated, never trusted)
   * @return {@code 202 Accepted} with the {@link DocumentDto} (server-issued id, parent knowledge
   *     base, current status); no bytes, digest or key are returned
   */
  @PostMapping(
      value = "/{knowledgeBaseId}/documents",
      consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @Operation(
      summary = "Upload a document into a knowledge base",
      description =
          "Multipart upload with the S10-03 accept/bound checks (size, closed content-type allowlist + magic bytes, sanitised filename, bounded media duration), the S10-02C server-issued identity and the transactional row + ingestion-requested event commit. The tenant is never derived from the request or body.")
  @ApiResponses({
    @ApiResponse(
        responseCode = "202",
        description =
            "the upload is accepted and processed asynchronously; the body carries the server-issued id, the parent knowledge base and the current status"),
    @ApiResponse(
        responseCode = "400",
        description = "validation failure (oversized, unsupported, tampered or unreadable payload)",
        content =
            @Content(
                mediaType = "application/problem+json",
                schema = @Schema(implementation = ProblemDetails.class))),
    @ApiResponse(
        responseCode = "404",
        description =
            "no knowledge base for this tenant (invariant 1 — a cross-tenant id is indistinguishable from a missing one)",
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
  public ResponseEntity<DocumentDto> upload(
      @PathVariable UUID knowledgeBaseId, @RequestPart("file") MultipartFile file) {
    byte[] payload;
    try {
      payload = file.getBytes();
    } catch (IOException e) {
      log.warn("upload body could not be read: {}", e.getMessage());
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "could not read the uploaded file");
    }
    ValidatedUpload validated;
    try {
      validated =
          uploadValidator.validateUpload(
              file.getOriginalFilename(), file.getContentType(), payload);
    } catch (com.example.agentflow.knowledgebase.application.DocumentUploadValidationException ex) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, ex.getMessage());
    }
    TenantContext tenant = tenant();
    DocumentDto dto =
        documentService.upload(
            tenant.tenantId(),
            knowledgeBaseId,
            validated,
            new ByteArrayInputStream(payload),
            tenant.actor());
    log.info(
        "document uploaded: documentId={} knowledgeBaseId={} status={}",
        dto.documentId(),
        dto.knowledgeBaseId(),
        dto.status());
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(dto);
  }

  /**
   * The hard multipart ceiling (configured in {@code spring.servlet.multipart.max-file-size},
   * deliberately above the application bound): an absurdly large request is refused before it
   * reaches the service, as a {@code 400} — never a {@code 500}.
   */
  @ExceptionHandler(MaxUploadSizeExceededException.class)
  ResponseEntity<String> handleHardCeiling(MaxUploadSizeExceededException ex) {
    log.warn("upload refused by the hard multipart ceiling: {}", ex.getMessage());
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body("upload exceeds the hard size limit");
  }
}
