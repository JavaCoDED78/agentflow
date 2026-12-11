package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * The API view of one document's ingestion status, returned by {@link DocumentStatusService} for
 * {@code GET /api/v1/documents/{documentId}} (S16-02 WS1b, plan §9.3): the E2E demo consumer polls
 * this view until the document reaches {@link DocumentUploadStatus#INDEXED}.
 *
 * <p>An API DTO, not a persistence object (the {@code documents} row is mapped by {@code
 * knowledgebase.persistence}); it is built from {@code DocumentStatusRow}, never the other way
 * round.
 *
 * <p>Field choice — the honest, non-sensitive metadata a demo operator needs to follow the
 * ingestion, and nothing more:
 *
 * <ul>
 *   <li>{@code documentId} / {@code knowledgeBaseId} — the server-issued identity the caller
 *       already holds (the UUID is an address, never authorization — invariant 1);
 *   <li>{@code filename} — the server-sanitised, path-free display name (the upload validator's
 *       output, never a client-supplied path);
 *   <li>{@code status} — the lifecycle state the poll consumes ({@code UPLOADED → QUEUED →
 *       PROCESSING → INDEXED}, plus the failure and deletion states);
 *   <li>{@code mimeType} / {@code sizeBytes} / {@code pageCount} / {@code version} — the honest
 *       processing facts: the allowlisted content type, the payload size, the extraction metadata
 *       ({@code null} until extraction fills it) and the optimistic-lock counter;
 *   <li>{@code createdAt} / {@code updatedAt} — the lifecycle timestamps ({@code updatedAt} is
 *       {@code null} until the first transition runs).
 * </ul>
 *
 * <p>Deliberately excluded: {@code object_key} (the internal object-storage reference — the upload
 * contract never returns keys), {@code sha256} (the content fingerprint — the upload contract never
 * returns digests), {@code error_code} / {@code error_summary} (failure diagnostics), {@code
 * retained_until} (the retention deadline), {@code created_by} (the actor identity), {@code
 * pipeline_version} (pipeline internals) and {@code tenant_id} (the scope is the verified context,
 * never a response field) — none is needed to follow the ingestion status, and the read stays free
 * of storage references, digests and actor identities (invariant 8).
 */
public record DocumentStatusDto(
    UUID documentId,
    UUID knowledgeBaseId,
    String filename,
    DocumentUploadStatus status,
    String mimeType,
    long sizeBytes,
    Integer pageCount,
    int version,
    Instant createdAt,
    Instant updatedAt) {

  /**
   * @return the server-issued id the caller polls status with
   */
  public UUID documentId() {
    return documentId;
  }

  /**
   * @return the parent collection the document was uploaded into
   */
  public UUID knowledgeBaseId() {
    return knowledgeBaseId;
  }

  /**
   * @return the server-sanitised, path-free display name
   */
  public String filename() {
    return filename;
  }

  /**
   * @return the current lifecycle state — the field the E2E consumer polls for {@code INDEXED}
   */
  public DocumentUploadStatus status() {
    return status;
  }

  /**
   * @return the canonical, allowlisted content type
   */
  public String mimeType() {
    return mimeType;
  }

  /**
   * @return the payload size in bytes
   */
  public long sizeBytes() {
    return sizeBytes;
  }

  /**
   * @return the extracted page count, or {@code null} until extraction fills it
   */
  public Integer pageCount() {
    return pageCount;
  }

  /**
   * @return the optimistic-lock counter (bumped by every working transition)
   */
  public int version() {
    return version;
  }

  /**
   * @return the creation instant
   */
  public Instant createdAt() {
    return createdAt;
  }

  /**
   * @return the last-transition instant, or {@code null} while no transition has run
   */
  public Instant updatedAt() {
    return updatedAt;
  }
}
