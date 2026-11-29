package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.knowledgebase.domain.DocumentObjectKey;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentIndexRow;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import com.example.agentflow.storage.OpenedObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Unit tests for the S10-02D streaming document-payload read path ({@link
 * ObjectStorageDocumentPayloadStore}): DB-free, model-free and clock-free — the {@code documents}
 * row read is a mock, the {@link ObjectStoragePort} is a mock, the {@link OpenedObject} streams are
 * real. Covers the happy path (verified full payload, including a multi-chunk one and an empty
 * one), the trusted-row invariants (a missing/cross-tenant pair is indistinguishable from a missing
 * document), the corruption cases (an unparseable/mismatched key, an absurd declaration, a bad
 * digest pattern), the integrity failure shapes (missing object → controlled failure; size or
 * digest mismatch → controlled failure) and the transient propagation (a reachable port failure
 * propagates unmodified, never converted).
 */
class ObjectStorageDocumentPayloadStoreTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID DOCUMENT = UUID.randomUUID();
  private static final UUID KNOWLEDGE_BASE = UUID.randomUUID();
  private static final UUID OTHER_TENANT = UUID.randomUUID();
  private static final String BUCKET = "agentflow-test";
  private static final String CONTENT_TYPE = "text/plain";
  private static final String PIPELINE_VERSION = "chunking:character_boundary:cs=500:ov=50";
  private static final String EMPTY_SHA_256 =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

  private final DocumentRepository documents = mock(DocumentRepository.class);
  private final ObjectStoragePort storagePort = mock(ObjectStoragePort.class);
  private final ObjectStorageDocumentPayloadStore store =
      new ObjectStorageDocumentPayloadStore(documents, storagePort);

  private static byte[] content(String text) {
    return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  private static String sha256(byte[] bytes) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  private DocumentIndexRow row(byte[] storedBytes, String objectKey) {
    return new DocumentIndexRow(
        DOCUMENT,
        TENANT,
        KNOWLEDGE_BASE,
        objectKey,
        "sample.txt",
        CONTENT_TYPE,
        storedBytes.length,
        sha256(storedBytes),
        DocumentUploadStatus.QUEUED,
        PIPELINE_VERSION,
        "bge-m3");
  }

  private OpenedObject openedFor(byte[] bytes) {
    String key = DocumentObjectKey.of(TENANT, DOCUMENT).value();
    ObjectMetadata metadata =
        new ObjectMetadata(
            BUCKET, key, CONTENT_TYPE, bytes.length, sha256(bytes), Instant.now(), "etag-1");
    return new OpenedObject(metadata, new ByteArrayInputStream(bytes));
  }

  private void stubTrustedRow(byte[] bytes) {
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(bytes, DocumentObjectKey.of(TENANT, DOCUMENT).value())));
  }

  // ---- happy path -------------------------------------------------------------------------------

  @Test
  void returnsTheVerifiedPayloadBytes() {
    byte[] bytes = content("hello document world");
    stubTrustedRow(bytes);
    when(storagePort.get(anyString())).thenReturn(openedFor(bytes));

    byte[] result = store.fetch(TENANT, DOCUMENT);

    assertThat(result).isEqualTo(bytes);
    var captor = ArgumentCaptor.forClass(String.class);
    verify(storagePort).get(captor.capture());
    assertThat(captor.getValue()).isEqualTo(DocumentObjectKey.of(TENANT, DOCUMENT).value());
  }

  @Test
  void readsALargePayloadThroughTheBoundedChunkLoop() {
    // Far beyond BUFFER_BYTES: the read is chunked, never a whole-object buffer on the port side.
    byte[] bytes = new byte[20_000];
    for (int i = 0; i < bytes.length; i++) {
      bytes[i] = (byte) (i * 31 % 251);
    }
    stubTrustedRow(bytes);
    when(storagePort.get(anyString())).thenReturn(openedFor(bytes));

    byte[] result = store.fetch(TENANT, DOCUMENT);

    assertThat(result).isEqualTo(bytes);
  }

  @Test
  void readsAnEmptyPayload() {
    byte[] bytes = new byte[0];
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(
            Optional.of(
                new DocumentIndexRow(
                    DOCUMENT,
                    TENANT,
                    KNOWLEDGE_BASE,
                    DocumentObjectKey.of(TENANT, DOCUMENT).value(),
                    "empty.txt",
                    CONTENT_TYPE,
                    0,
                    EMPTY_SHA_256,
                    DocumentUploadStatus.QUEUED,
                    PIPELINE_VERSION,
                    "bge-m3")));
    when(storagePort.get(anyString())).thenReturn(openedFor(bytes));

    byte[] result = store.fetch(TENANT, DOCUMENT);

    assertThat(result).hasSize(0);
  }

  // ---- argument and wired-state failures
  // ----------------------------------------------------------

  @Test
  void rejectsNullArguments() {
    assertThatThrownBy(() -> store.fetch(null, DOCUMENT))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store.fetch(TENANT, null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void failsLoudlyWhenNoDatabaseIsWired() {
    ObjectStorageDocumentPayloadStore store =
        new ObjectStorageDocumentPayloadStore(null, storagePort);
    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no database");
  }

  @Test
  void failsLoudlyWhenNoStoragePortIsWired() {
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(content("x"), DocumentObjectKey.of(TENANT, DOCUMENT).value())));
    ObjectStorageDocumentPayloadStore store =
        new ObjectStorageDocumentPayloadStore(documents, (ObjectStoragePort) null);
    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no object-storage port");
  }

  // ---- the trusted-row invariants
  // ------------------------------------------------------------------

  @Test
  void treatsAMissingAndACrossTenantDocumentIdentically() {
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining(DOCUMENT.toString()) // non-disclosing: nothing about what exists
        .hasMessageNotContaining(TENANT.toString());
    verify(storagePort, never()).get(anyString());
  }

  @Test
  void neverReadsTheStoragePortForAForgedPair() {
    // A row that exists under the pair's own id but names another tenant's key is refused before
    // any port call — the event never drives a cross-tenant read.
    String forgedKey = DocumentObjectKey.of(OTHER_TENANT, DOCUMENT).value();
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(content("x"), forgedKey)));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue("errorCode", DocumentPayloadIntegrityException.KEY_MISMATCH);
    verify(storagePort, never()).get(anyString());
  }

  @Test
  void refusesACorruptKeyThatDoesNotParse() {
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT))
        .thenReturn(Optional.of(row(content("x"), "not-a-document-key-at-all")));
    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue("errorCode", DocumentPayloadIntegrityException.KEY_MISMATCH);
  }

  // ---- the declared-size and digest sanity checks
  // --------------------------------------------------

  @Test
  void refusesAnAbsurdDeclaredSize() {
    byte[] bytes = content("x");
    DocumentIndexRow corrupt =
        new DocumentIndexRow(
            DOCUMENT,
            TENANT,
            KNOWLEDGE_BASE,
            DocumentObjectKey.of(TENANT, DOCUMENT).value(),
            "sample.txt",
            CONTENT_TYPE,
            ObjectStorageDocumentPayloadStore.MAX_SAFE_PAYLOAD_BYTES + 1,
            sha256(bytes),
            DocumentUploadStatus.QUEUED,
            PIPELINE_VERSION,
            "bge-m3");
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT)).thenReturn(Optional.of(corrupt));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue("errorCode", DocumentPayloadIntegrityException.SIZE_MISMATCH);
  }

  @Test
  void refusesADeclaredDigestThatIsNotA64HexFingerprint() {
    byte[] bytes = content("x");
    DocumentIndexRow corrupt =
        new DocumentIndexRow(
            DOCUMENT,
            TENANT,
            KNOWLEDGE_BASE,
            DocumentObjectKey.of(TENANT, DOCUMENT).value(),
            "sample.txt",
            CONTENT_TYPE,
            bytes.length,
            "not-a-digest",
            DocumentUploadStatus.QUEUED,
            PIPELINE_VERSION,
            "bge-m3");
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT)).thenReturn(Optional.of(corrupt));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue(
            "errorCode", DocumentPayloadIntegrityException.CHECKSUM_MISMATCH);
  }

  // ---- the integrity failure shapes
  // ------------------------------------------------------------------

  @Test
  void convertsAMissingObjectIntoAControlledFailure() {
    byte[] bytes = content("x");
    stubTrustedRow(bytes);
    when(storagePort.get(anyString()))
        .thenThrow(new ObjectStorageException(ObjectStorageErrorCode.NOT_FOUND, "missing"));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue("errorCode", DocumentPayloadIntegrityException.MISSING);
  }

  @Test
  void convertsAShortStreamIntoASizeMismatch() {
    byte[] bytes = content("this is longer than the trusted row declares");
    DocumentIndexRow corrupt =
        new DocumentIndexRow(
            DOCUMENT,
            TENANT,
            KNOWLEDGE_BASE,
            DocumentObjectKey.of(TENANT, DOCUMENT).value(),
            "sample.txt",
            CONTENT_TYPE,
            bytes.length - 3, // shorter than the real object
            sha256(bytes),
            DocumentUploadStatus.QUEUED,
            PIPELINE_VERSION,
            "bge-m3");
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT)).thenReturn(Optional.of(corrupt));
    when(storagePort.get(anyString())).thenReturn(openedFor(bytes));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue("errorCode", DocumentPayloadIntegrityException.SIZE_MISMATCH);
  }

  @Test
  void convertsAnOversizedStreamIntoASizeMismatch() {
    byte[] bytes = content("this is shorter than the trusted row declares");
    DocumentIndexRow corrupt =
        new DocumentIndexRow(
            DOCUMENT,
            TENANT,
            KNOWLEDGE_BASE,
            DocumentObjectKey.of(TENANT, DOCUMENT).value(),
            "sample.txt",
            CONTENT_TYPE,
            bytes.length + 50, // longer than the real object
            sha256(bytes),
            DocumentUploadStatus.QUEUED,
            PIPELINE_VERSION,
            "bge-m3");
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT)).thenReturn(Optional.of(corrupt));
    when(storagePort.get(anyString())).thenReturn(openedFor(bytes));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue("errorCode", DocumentPayloadIntegrityException.SIZE_MISMATCH);
  }

  @Test
  void convertsADigestMismatchIntoAControlledFailure() {
    byte[] bytes = content("the real bytes");
    byte[] stored = content("the real bytes but tampered");
    DocumentIndexRow corrupt =
        new DocumentIndexRow(
            DOCUMENT,
            TENANT,
            KNOWLEDGE_BASE,
            DocumentObjectKey.of(TENANT, DOCUMENT).value(),
            "sample.txt",
            CONTENT_TYPE,
            stored.length,
            sha256(bytes), // declared digest of a different payload
            DocumentUploadStatus.QUEUED,
            PIPELINE_VERSION,
            "bge-m3");
    when(documents.findIndexRowByIdAndTenant(TENANT, DOCUMENT)).thenReturn(Optional.of(corrupt));
    when(storagePort.get(anyString())).thenReturn(openedFor(stored));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(DocumentPayloadIntegrityException.class)
        .hasFieldOrPropertyWithValue(
            "errorCode", DocumentPayloadIntegrityException.CHECKSUM_MISMATCH);
  }

  // ---- propagation
  // ---------------------------------------------------------------------------------------

  @Test
  void propagatesAReachablePortFailureUnmodified() {
    byte[] bytes = content("x");
    stubTrustedRow(bytes);
    ObjectStorageException transientFault =
        new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "down");
    when(storagePort.get(anyString())).thenThrow(transientFault);

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT)).isSameAs(transientFault);
  }

  @Test
  void propagatesAnUnreadableStreamAsAnUncheckedIOException() {
    byte[] bytes = content("x");
    stubTrustedRow(bytes);
    InputStream broken =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("connection lost");
          }
        };
    String key = DocumentObjectKey.of(TENANT, DOCUMENT).value();
    ObjectMetadata metadata =
        new ObjectMetadata(
            BUCKET, key, CONTENT_TYPE, bytes.length, sha256(bytes), Instant.now(), "etag-1");
    when(storagePort.get(anyString())).thenReturn(new OpenedObject(metadata, broken));

    assertThatThrownBy(() -> store.fetch(TENANT, DOCUMENT))
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(IOException.class);
  }
}
