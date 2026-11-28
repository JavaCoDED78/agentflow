package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.domain.DocumentObjectKey;
import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStoragePort;
import java.io.InputStream;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * The document-originals storage service ({@code S10-02B}) — the {@code knowledgebase} application
 * boundary that turns an internal document identity into a stored object.
 *
 * <p>It sits between the upload orchestration ({@code S10-02C}) and the provider-neutral {@link
 * ObjectStoragePort} contract: the caller hands in the verified tenant, the server-issued document
 * id and the optimistic-lock {@code version} of the {@code documents} row, plus the streamed
 * payload — <b>never</b> a bucket or a key (a client-supplied key is a contract violation, {@code
 * ADR-024} rule 6). The key is generated <b>server-side</b> by the separate key builder {@link
 * DocumentObjectKey} ({@code documents/<tenantId>/<documentId>}) — the same convention the rest of
 * the module uses and the one {@code ADR-024} rule 6 fixes — never by the caller, never from the
 * client filename; so the path can never be a hostile or prompt-injected value and the same
 * document always maps to the same key (a retried or re-written upload deterministically replaces
 * the same object, never a second one).
 *
 * <p>The stream is transferred to the port at call time and is never read, buffered or copied here
 * — the adapter streams it through a bounded, checksum-verified reader, verifies the declared
 * length (and the declared checksum, when one is passed) against the actual bytes, and returns the
 * reference carrying the computed digest and actual size. The result is exactly that
 * provider-neutral {@link ObjectReference} — bucket, key, content type, size and the verified
 * SHA-256 of the stored bytes — and nothing else (invariant 4/8: metadata is bounded, flat, never
 * secret-shaped, never the document content).
 *
 * <p>{@code version} is the optimistic-lock counter of the {@code documents} row the caller pins —
 * it is <b>not</b> part of the key (the key is stable in identity, {@code ADR-024} rule 6) but is
 * stamped on the object as the bounded metadata marker {@value #VERSION_METADATA_KEY}: the one
 * piece of the document identity the key does not carry, so the S10-02F orphan sweep and the
 * retry/compensation path can read it back to recognize which row version an object was written
 * under. It is never a secret, a filename or document text.
 *
 * <p>No {@code DataSource}, no {@code Kafka}, no Garage/AWS type: the consuming application layer
 * authorizes against its own {@code documents} row (invariant 1) and this service only stores
 * bytes, exactly like the {@code workflowexecution} checkpoint path. A missing port (a DB-less
 * skeleton, or a deploy with storage disabled — the {@code S01-02} / {@code ADR-014} opt-in shape)
 * fails loudly at call time instead of the application failing to boot.
 */
@Service
public class DocumentObjectStorageService {

  /**
   * The bounded metadata key the document's optimistic-lock version is stamped under. Structurally
   * bounded (the contract rejects anything over 128 characters, secret-shaped, or with a control
   * character) and carries only a decimal counter — never a secret, a filename or document text.
   */
  public static final String VERSION_METADATA_KEY = "document.version";

  /** Bounded structural pattern for a declared SHA-256 digest (exactly 64 lowercase-hex chars). */
  private static final String SHA256_PATTERN = "[0-9a-f]{64}";

  private final ObjectStoragePort storagePort;

  /**
   * @param storagePortProvider the opt-in storage port ({@code S07-06A}); empty when no adapter is
   *     wired — the service then fails loudly at call time
   */
  @org.springframework.beans.factory.annotation.Autowired
  public DocumentObjectStorageService(ObjectProvider<ObjectStoragePort> storagePortProvider) {
    this.storagePort = storagePortProvider == null ? null : storagePortProvider.getIfAvailable();
  }

  /**
   * Test/seam constructor taking the port directly ({@code null} is valid — the call then fails
   * loudly, exactly as the wired {@code ADR-014} path does). The {@code ObjectProvider} constructor
   * above is the one Spring auto-wires.
   *
   * @param storagePort the object-storage port; may be {@code null}
   */
  public DocumentObjectStorageService(ObjectStoragePort storagePort) {
    this.storagePort = storagePort;
  }

  /**
   * Store the original object of a document through the storage port.
   *
   * <p>The stream is transferred to the port when this call starts — the caller must not reuse it —
   * and on failure the error propagates unmodified (never wrapped, never swallowed) so the caller
   * can classify it. The object is always written under the server-generated key {@code
   * documents/&lt;tenantId&gt;/&lt;documentId&gt;} — the caller can never choose the bucket, the
   * key or any path segment.
   *
   * @param tenantId the verified tenant the document belongs to (invariant 1) — a namespacing
   *     prefix only; the caller must pass the tenant taken from the verified security context / the
   *     {@code documents} row re-checked against PostgreSQL, never from the request body
   * @param documentId the server-issued id of the {@code documents} row; part of the key, never the
   *     client-supplied filename
   * @param version the optimistic-lock counter of the {@code documents} row the caller pins ({@code
   *     >= 0}); stamped on the object as {@code document.version} metadata — never part of the key
   * @param stream the payload stream; never {@code null}; ownership transfers to the port at call
   *     time — it is never read or buffered here
   * @param contentType the canonical media type of the payload; non-blank
   * @param contentLength the declared payload size in bytes ({@code >= 0}); required — the
   *     streaming adapter upload cannot send an unknown-length body without buffering the whole
   *     object in heap, and the contract forbids heap-loading the object
   * @param sha256 the declared SHA-256 of the payload (exactly 64 lowercase-hex characters), or
   *     {@code null} when the caller declares no checksum; {@code null} is honest — the adapter has
   *     no other digest to anchor on and verifies only the length
   * @return the provider-neutral reference for the stored object (bucket, key, content type, size,
   *     verified SHA-256)
   * @throws IllegalArgumentException when any argument is structurally invalid ({@code tenantId},
   *     {@code documentId}, {@code stream}, {@code contentType}, {@code contentLength}, {@code
   *     sha256}, {@code version})
   * @throws IllegalStateException when no object-storage port is wired — the service cannot store
   *     bytes without one
   * @throws com.example.agentflow.storage.ObjectStorageException the port's own failure, unmodified
   */
  public ObjectReference storeOriginal(
      UUID tenantId,
      UUID documentId,
      int version,
      InputStream stream,
      String contentType,
      long contentLength,
      String sha256) {
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    if (documentId == null) {
      throw new IllegalArgumentException("documentId must not be null");
    }
    if (version < 0) {
      throw new IllegalArgumentException("version must be at least 0, was " + version);
    }
    if (stream == null) {
      throw new IllegalArgumentException("stream must not be null");
    }
    if (contentType == null || contentType.isBlank()) {
      throw new IllegalArgumentException("contentType must not be null or blank");
    }
    if (contentLength < 0) {
      throw new IllegalArgumentException("contentLength must be at least 0, was " + contentLength);
    }
    if (sha256 != null && !sha256.matches(SHA256_PATTERN)) {
      throw new IllegalArgumentException(
          "sha256 must be exactly 64 lowercase hex characters, or null to declare no checksum");
    }
    if (storagePort == null) {
      throw new IllegalStateException(
          "no object-storage port is wired — the document original cannot be stored (ADR-014)");
    }
    String key = DocumentObjectKey.of(tenantId, documentId).value();
    Map<String, String> metadata = Map.of(VERSION_METADATA_KEY, String.valueOf(version));
    return storagePort.put(
        new CreateObjectRequest(key, stream, contentType, contentLength, sha256, metadata));
  }

  /**
   * Delete the original object of a document through the storage port ({@code S10-02C}
   * compensation).
   *
   * <p>Idempotent — a missing object is an idempotent success ({@link
   * DeleteResult#ALREADY_ABSENT}), never a failure. The key is generated server-side from the
   * tenant and the document id, exactly like {@link #storeOriginal}; the caller transfers no key,
   * never a path.
   *
   * @param tenantId the verified tenant the document belongs to (invariant 1)
   * @param documentId the server-issued id of the {@code documents} row; part of the key
   * @return the delete outcome ({@link DeleteResult#DELETED} or {@link
   *     DeleteResult#ALREADY_ABSENT})
   * @throws IllegalArgumentException when {@code tenantId} or {@code documentId} is {@code null}
   * @throws IllegalStateException when no object-storage port is wired — the service cannot delete
   *     without one
   * @throws com.example.agentflow.storage.ObjectStorageException the port's own failure, unmodified
   */
  public DeleteResult deleteOriginal(UUID tenantId, UUID documentId) {
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    if (documentId == null) {
      throw new IllegalArgumentException("documentId must not be null");
    }
    if (storagePort == null) {
      throw new IllegalStateException(
          "no object-storage port is wired — the document original cannot be deleted (ADR-014)");
    }
    return storagePort.delete(DocumentObjectKey.of(tenantId, documentId).value());
  }
}
