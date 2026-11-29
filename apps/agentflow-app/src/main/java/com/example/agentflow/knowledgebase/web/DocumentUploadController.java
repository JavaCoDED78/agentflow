package com.example.agentflow.knowledgebase.web;

import com.example.agentflow.knowledgebase.application.DocumentDto;
import com.example.agentflow.knowledgebase.application.DocumentService;
import com.example.agentflow.knowledgebase.application.DocumentUploadValidator;
import com.example.agentflow.knowledgebase.application.ValidatedUpload;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
 * business logic of its own. It resolves the tenant (the verified security context in the real
 * deployment; the local-skeleton {@code agentflow.local.tenant-id} bypass today), reads the
 * multipart body, runs the S10-03 accept/bound checks through {@link DocumentUploadValidator} — the
 * single reject-before-persist boundary — and hands the bytes and the validated envelope to the
 * transactional {@link DocumentService} (store → row + outbox commit). The service owns the
 * duplicate-absorb, the server-issued identity and the failure compensation, so nothing in this
 * class decides what is stored or committed.
 *
 * <p>The {@code tenantId} is read from application configuration, not from the request body or
 * headers (invariant 1 — the tenant is never derived from input). The default is a temporary
 * local-skeleton tenant-isolation bypass (the {@code agentflow.local.*} group), the same temporary
 * state recorded for the sibling controllers — threading the tenant from the verified security
 * context needs a {@code knowledgebase → identity} edge (an ADR) and is tracked separately
 * (S04-10).
 */
@RestController
@RequestMapping("/api/v1/knowledge-bases")
public class DocumentUploadController {

  private static final Logger log = LoggerFactory.getLogger(DocumentUploadController.class);

  private final DocumentService documentService;
  private final DocumentUploadValidator uploadValidator;
  private final UUID tenantId;
  private final String actor;

  public DocumentUploadController(
      DocumentService documentService,
      DocumentUploadValidator uploadValidator,
      @Value("${agentflow.local.tenant-id:00000000-0000-0000-0000-000000000000}")
          String tenantIdRaw,
      @Value("${agentflow.local.actor:local}") String actor) {
    this.documentService = documentService;
    this.uploadValidator = uploadValidator;
    this.tenantId = UUID.fromString(tenantIdRaw);
    this.actor = actor;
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
        description =
            "validation failure (oversized, unsupported, tampered or unreadable payload)"),
    @ApiResponse(
        responseCode = "404",
        description =
            "no knowledge base for this tenant (invariant 1 — a cross-tenant id is indistinguishable from a missing one)"),
    @ApiResponse(responseCode = "503", description = "no database connection is configured")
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
    DocumentDto dto =
        documentService.upload(
            tenantId, knowledgeBaseId, validated, new ByteArrayInputStream(payload), actor);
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
