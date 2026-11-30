package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.domain.DocumentObjectKey;
import com.example.agentflow.knowledgebase.persistence.DocumentIndexRow;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import com.example.agentflow.storage.OpenedObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * The streaming document-payload read path for the {@code ingestion} worker ({@code S10-02D}) — the
 * read half of the document storage contract, the {@link ObjectStoragePort} adapter's consumer that
 * the {@link IngestionService} drives.
 *
 * <p><b>The trusted record, never the event.</b> Given the {@code (tenant_id, document_id)} pair
 * the ingestion event carries, it re-reads the owning {@code documents} row by that pair — the
 * tenant predicate inside the query itself (invariant 1), so a cross-tenant or forged id is
 * indistinguishable from a missing one. The object key, size and checksum come from <b>that</b>
 * trusted row — never from the Kafka envelope, never from a request body, never re-derived from the
 * filename — so an event that forges a tenant, a document or a key can never read another tenant's
 * object. The trusted key is also cross-checked against the {@code (tenant_id, document_id)} pair
 * it claims to belong to ({@link DocumentObjectKey}): a corrupt or hand-forged row is refused
 * fail-closed rather than used to read an unexpected object.
 *
 * <p><b>Streaming, bounded, verified.</b> The bytes are read through the port's caller-owned stream
 * in bounded chunks (never {@code readAllBytes()} on the port stream), the actual byte count and an
 * incrementally-computed SHA-256 are verified against the trusted row's declared size and digest
 * <b>before</b> the payload is handed to Tika/PDFBox. A short, oversized or digest-mismatched
 * stream is a controlled {@link DocumentPayloadIntegrityException} — never a plausible payload. The
 * declared size is used as the hard buffer bound (plus one chunk for the oversize check) and a row
 * declaring more than {@value #MAX_SAFE_PAYLOAD_BYTES} bytes is refused outright — the real control
 * is the upload-side size bound ({@code S10-03}), this is the fail-safe for a corrupt row.
 *
 * <p>The bytes returned are untrusted content (invariant 7): they are never logged, never put into
 * a prompt and never persisted beyond the chunk pipeline. No {@code Kafka}, no Garage/AWS type
 * crosses this boundary — only the provider-neutral port and the {@code documents} row (invariant
 * 1, {@code ADR-014} / {@code ADR-024}).
 *
 * <p><b>Wiring.</b> The service is gated on the {@link ObjectStoragePort} bean ({@code ADR-014},
 * the {@code RedisConnectionConfiguration} / {@code StorageAdapterConfiguration} precedent): with
 * no Garage client wired the bean simply does not exist, so the {@code
 * ObjectProvider<DocumentPayloadStore>} in {@code IngestionConfiguration} stays empty and {@code
 * IngestionService#index} fails loudly at call time — exactly as the S01-02 skeleton does. When the
 * port IS wired, an empty {@code documents} row path (no database) still fails loudly at call time.
 *
 * <p><b>Failure shape.</b> A missing/cross-tenant document is an {@link IllegalArgumentException}
 * (a permanent malformed-event fault, never a retryable storage fault); an integrity fault (missing
 * object, size/checksum/key mismatch) is a {@link DocumentPayloadIntegrityException} — the {@link
 * IngestionService} marks the document {@code FAILED} with the safe code and summary and returns a
 * normal, durably-handled outcome. Any other port failure (an {@code UNAVAILABLE} or {@code
 * TIMEOUT}, which are transient) propagates unmodified to the caller's error policy.
 */
@Service
@ConditionalOnProperty(prefix = "agentflow.storage", name = "enabled", havingValue = "true")
public class ObjectStorageDocumentPayloadStore implements DocumentPayloadStore {

  /**
   * The bounded chunk size of the stream read — the port's contract forbids buffering the whole
   * object on the port's side, so the caller reads in fixed chunks; the {@code byte[]} is assembled
   * here only after the size/checksum verification, never before the bound is known to be safe.
   */
  static final int BUFFER_BYTES = 8192;

  /**
   * The fail-safe bound on the declared size (bytes): a trusted row declaring more is a corrupt row
   * — refusing it is the fail-closed behaviour, never an attempt to buffer it. The real control is
   * the upload-side size bound ({@code S10-03}); this covers a hand-forged or corrupt row only.
   */
  static final long MAX_SAFE_PAYLOAD_BYTES = 100L * 1024L * 1024L;

  /** Bounded structural pattern for a declared SHA-256 digest (exactly 64 lowercase-hex chars). */
  private static final String SHA256_PATTERN = "[0-9a-f]{64}";

  private final DocumentRepository documents;
  private final ObjectStoragePort storagePort;

  /**
   * @param documents the tenant-scoped {@code documents} read path, or {@code null} when no
   *     database is configured (S01-02) — the store then fails loudly at call time
   * @param storagePortProvider the opt-in storage port ({@code S07-06A}); empty when no adapter is
   *     wired — the store then fails loudly at call time
   */
  @Autowired
  public ObjectStorageDocumentPayloadStore(
      @Autowired(required = false) DocumentRepository documents,
      ObjectProvider<ObjectStoragePort> storagePortProvider) {
    this.documents = documents;
    this.storagePort = storagePortProvider == null ? null : storagePortProvider.getIfAvailable();
  }

  /**
   * Test/seam constructor taking the repository and the port directly ({@code null} is valid — the
   * call then fails loudly, exactly as the wired {@code ADR-014} path does). The {@link
   * ObjectProvider} constructor above is the one Spring auto-wires.
   *
   * @param documents the tenant-scoped {@code documents} read path; may be {@code null}
   * @param storagePort the object-storage port; may be {@code null}
   */
  public ObjectStorageDocumentPayloadStore(
      DocumentRepository documents, ObjectStoragePort storagePort) {
    this.documents = documents;
    this.storagePort = storagePort;
  }

  /**
   * Fetch the payload bytes of a tenant-owned document through the streaming {@link
   * ObjectStoragePort#get} path, verified against the trusted {@code documents} row.
   *
   * @param tenantId the owning tenant (re-checked against the stored document row)
   * @param documentId the document id
   * @return the raw payload bytes (never {@code null}); they pass the size and SHA-256 verification
   *     against the trusted row before they are returned
   * @throws IllegalArgumentException when the ids are invalid, or when no such tenant-owned
   *     document exists (a missing and a cross-tenant id are indistinguishable)
   * @throws IllegalStateException when no database connection or no object-storage port is wired
   * @throws DocumentPayloadIntegrityException when the stored bytes disagree with the trusted row
   *     (missing object, size/checksum/key mismatch) — a controlled, permanent failure
   * @throws ObjectStorageException a transient port fault ({@code UNAVAILABLE} / {@code TIMEOUT}
   *     …), unmodified
   */
  public byte[] fetch(UUID tenantId, UUID documentId) {
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    if (documentId == null) {
      throw new IllegalArgumentException("documentId must not be null");
    }
    if (documents == null) {
      throw new IllegalStateException(
          "reading a document is unavailable: no database connection is configured (S01-02)");
    }
    if (storagePort == null) {
      throw new IllegalStateException(
          "no object-storage port is wired — the document original cannot be read (ADR-014)");
    }

    DocumentIndexRow row =
        documents
            .findIndexRowByIdAndTenant(tenantId, documentId)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "no tenant-owned document matches the trusted pair of the event"));

    // The key is never taken from the event — it is the trusted row's own object_key, cross-checked
    // against the (tenant, document) pair it claims to belong to: a corrupt or hand-forged row is
    // refused fail-closed rather than used to read an unexpected object.
    DocumentObjectKey key = trustedKey(row, tenantId, documentId);

    // The declared size is the buffer bound (plus one chunk for the oversize check below); an
    // absurd declaration is a corrupt row, refused outright — never buffered.
    if (row.sizeBytes() < 0 || row.sizeBytes() > MAX_SAFE_PAYLOAD_BYTES) {
      throw new DocumentPayloadIntegrityException(
          DocumentPayloadIntegrityException.SIZE_MISMATCH,
          "the stored document declares a size outside the fail-safe bound");
    }
    if (row.sha256() == null || !row.sha256().matches(SHA256_PATTERN)) {
      throw new DocumentPayloadIntegrityException(
          DocumentPayloadIntegrityException.CHECKSUM_MISMATCH,
          "the stored document declares a SHA-256 digest that is not a 64-hex fingerprint");
    }

    return readAndVerify(key, row.sizeBytes(), row.sha256());
  }

  /**
   * The trusted row's key, parsed and checked against the claimed {@code (tenant_id, document_id)}
   * pair.
   *
   * @param row the trusted {@code documents} row (never the event, never a caller-supplied key)
   * @param tenantId the claimed tenant
   * @param documentId the claimed document id
   * @return the parsed key (never {@code null})
   * @throws DocumentPayloadIntegrityException when the key is not a valid document key, or it names
   *     another tenant/document — a fail-closed refusal of a corrupt or forged row
   */
  private DocumentObjectKey trustedKey(DocumentIndexRow row, UUID tenantId, UUID documentId) {
    String stored = row.objectKey();
    if (stored == null || stored.isBlank()) {
      throw new DocumentPayloadIntegrityException(
          DocumentPayloadIntegrityException.KEY_MISMATCH,
          "the trusted document declares no object key");
    }
    DocumentObjectKey key;
    try {
      key = new DocumentObjectKey(stored);
    } catch (IllegalArgumentException notADocumentKey) {
      throw new DocumentPayloadIntegrityException(
          DocumentPayloadIntegrityException.KEY_MISMATCH,
          "the trusted document declares a key that is not a document key");
    }
    if (!key.tenantId().equals(tenantId) || !key.documentId().equals(documentId)) {
      throw new DocumentPayloadIntegrityException(
          DocumentPayloadIntegrityException.KEY_MISMATCH,
          "the trusted document declares a key that belongs to another tenant or document");
    }
    return key;
  }

  /**
   * Stream the object under {@code key} through a bounded reader, verify the actual size and the
   * recomputed SHA-256 against the trusted row, and return the verified bytes.
   *
   * <p>Never calls {@code readAllBytes()} on the port stream. The hard buffer bound is the declared
   * size plus one chunk (the oversize check aborts as soon as the stream exceeds the declaration),
   * so an oversized or corrupt stream is refused rather than buffered unboundedly.
   *
   * @param key the parsed trusted key
   * @param declaredSize the declared payload size in bytes (from the trusted row)
   * @param declaredSha256 the declared SHA-256 fingerprint (from the trusted row)
   * @return the verified payload bytes (never {@code null})
   * @throws DocumentPayloadIntegrityException when the object is missing, the stream disagrees with
   *     the declared size or the digest — the summary is redacted, never carries content
   * @throws ObjectStorageException a transient port fault ({@code UNAVAILABLE} / {@code TIMEOUT}
   *     …), unmodified
   */
  private byte[] readAndVerify(DocumentObjectKey key, long declaredSize, String declaredSha256) {
    MessageDigest digest;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(
          "the JDK does not carry a SHA-256 implementation", impossible);
    }
    // Bound the buffer at the declaration (plus one chunk — the early abort below fires as soon as
    // the stream runs past it, so the buffer can never hold more than the declaration).
    ByteArrayOutputStream buffer = new ByteArrayOutputStream((int) declaredSize);
    long counted = 0;
    try (OpenedObject opened = storagePort.get(key.value())) {
      byte[] chunk = new byte[BUFFER_BYTES];
      int read;
      while ((read = opened.stream().read(chunk)) != -1) {
        counted += read;
        if (counted > declaredSize) {
          // The stream runs past the declaration: never buffer past the bound, never accept the
          // excess — the bytes are what they are.
          throw new DocumentPayloadIntegrityException(
              DocumentPayloadIntegrityException.SIZE_MISMATCH,
              "the stored document exceeds its declared size");
        }
        digest.update(chunk, 0, read);
        buffer.write(chunk, 0, read);
      }
    } catch (ObjectStorageException e) {
      if (e.code() == ObjectStorageErrorCode.NOT_FOUND) {
        throw new DocumentPayloadIntegrityException(
            DocumentPayloadIntegrityException.MISSING,
            "the stored document could not be found in storage");
      }
      throw e;
    } catch (IOException readFailure) {
      // The port handed out a stream that cannot be read: a transient connection fault the caller's
      // error policy may retry. Wrap — the interface method declares no checked exceptions — but
      // propagate it unmodified, never a plausible payload.
      throw new UncheckedIOException(readFailure);
    }

    if (counted != declaredSize) {
      throw new DocumentPayloadIntegrityException(
          DocumentPayloadIntegrityException.SIZE_MISMATCH,
          "the stored document size differs from the declared size");
    }
    String actual = HexFormat.of().formatHex(digest.digest());
    if (!actual.equals(declaredSha256)) {
      throw new DocumentPayloadIntegrityException(
          DocumentPayloadIntegrityException.CHECKSUM_MISMATCH,
          "the stored document's recomputed SHA-256 differs from the declared digest");
    }
    return buffer.toByteArray();
  }
}
