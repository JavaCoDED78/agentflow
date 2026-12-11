package com.example.agentflow.knowledgebase.persistence;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * The tenant-scoped status projection of a {@code documents} row the {@code GET
 * /api/v1/documents/{documentId}} ingestion-status read (S16-02 WS1b, plan §9.3) needs: the
 * identity, the safe display metadata, the lifecycle state and its timestamps.
 *
 * <p>It deliberately omits the object-storage locator ({@code object_key}), the content fingerprint
 * ({@code sha256}), the failure diagnostics ({@code error_code} / {@code error_summary}), the
 * retention deadline ({@code retained_until}), the actor ({@code created_by}) and the pipeline
 * internals ({@code pipeline_version}) — the HTTP status read must never expose a storage reference
 * or a digest (the upload contract's "no bytes, digest or key" rule, {@link
 * com.example.agentflow.knowledgebase.application.DocumentDto}). It lives in {@code persistence}
 * (the mapping side); the {@code knowledgebase} application service builds the public {@link
 * com.example.agentflow.knowledgebase.application.DocumentStatusDto} from it, never the other way
 * round.
 *
 * @param documentId the document id
 * @param knowledgeBaseId the parent collection
 * @param filename the server-sanitised, path-free display name
 * @param mimeType the canonical, allowlisted content type
 * @param sizeBytes the payload size in bytes
 * @param status the lifecycle state
 * @param pageCount the extracted page count, or {@code null} until extraction fills it
 * @param version the optimistic-lock counter (bumped by every working transition)
 * @param createdAt the creation instant (the column is NOT NULL)
 * @param updatedAt the last-transition instant, or {@code null} while no transition has run
 */
public record DocumentStatusRow(
    UUID documentId,
    UUID knowledgeBaseId,
    String filename,
    String mimeType,
    long sizeBytes,
    DocumentUploadStatus status,
    Integer pageCount,
    int version,
    Instant createdAt,
    Instant updatedAt) {

  /**
   * @return the document id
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
   * @return the current lifecycle state (the persisted name)
   */
  public DocumentUploadStatus status() {
    return status;
  }

  /**
   * @return the extracted page count, or {@code null} until extraction fills it
   */
  public Integer pageCount() {
    return pageCount;
  }

  /**
   * @return the optimistic-lock counter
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
