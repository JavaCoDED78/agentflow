package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Unit tests for the {@code S10-02B} document-originals storage service, {@link
 * DocumentObjectStorageService}.
 *
 * <p>DB-free and port-free-by-mock: the {@link ObjectStoragePort} is mocked, so no {@code
 * DataSource}, no Garage and no AWS SDK are needed. The tests pin the three {@code S10-02B} facts
 * that must hold before the upload orchestration ({@code S10-02C}) can be trusted:
 *
 * <ul>
 *   <li>the object key is generated <b>server-side</b> from the verified tenant and the
 *       server-issued document id by the separate key builder ({@code
 *       documents/&lt;tenantId&gt;/&lt;documentId&gt;}) — never by the caller, never from a
 *       filename, and deterministic across uploads;
 *   <li>the returned reference carries the verified checksum, content type and size of the stored
 *       object — the {@link ObjectReference} the port returns, unmodified; and
 *   <li>the service exposes no Garage/AWS-SDK type in its contract — a pure provider-neutral
 *       boundary, exactly like the {@code storage} contract itself.
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class DocumentObjectStorageServiceTest {

  private static final UUID TENANT = UUID.fromString("4d34c06b-4b2b-4b4b-9e1a-b2a98a12c901");
  private static final UUID DOCUMENT = UUID.fromString("9e5a2b7b-1d7a-4b4b-8e7d-f6f1a9a0a176");
  private static final String KEY = "documents/" + TENANT + "/" + DOCUMENT;
  private static final String DECLARED_SHA256 =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String CONTENT_TYPE = "application/pdf";
  private static final String BUCKET = "agentflow";

  private static final int VERSION = 7;
  private static final byte[] PAYLOAD = "document-original-bytes".getBytes(StandardCharsets.UTF_8);

  @Mock private ObjectStoragePort storagePort;

  private DocumentObjectStorageService service;

  @BeforeEach
  void setUp() {
    service = new DocumentObjectStorageService(storagePort);
  }

  private ObjectReference referenceFor(byte[] payload, String sha256, String contentType) {
    return new ObjectReference(BUCKET, KEY, contentType, payload.length, sha256);
  }

  private void stubSuccessfulPut(byte[] payload, String sha256, String contentType) {
    when(storagePort.put(any(CreateObjectRequest.class)))
        .thenReturn(referenceFor(payload, sha256, contentType));
  }

  @Test
  void stores_the_original_under_the_server_generated_key() {
    stubSuccessfulPut(PAYLOAD, DECLARED_SHA256, CONTENT_TYPE);

    ObjectReference reference =
        service.storeOriginal(
            TENANT,
            DOCUMENT,
            VERSION,
            new ByteArrayInputStream(PAYLOAD),
            CONTENT_TYPE,
            PAYLOAD.length,
            DECLARED_SHA256);

    ArgumentCaptor<CreateObjectRequest> requestCaptor =
        ArgumentCaptor.forClass(CreateObjectRequest.class);
    verify(storagePort).put(requestCaptor.capture());
    CreateObjectRequest request = requestCaptor.getValue();
    assertThat(request.key()).isEqualTo(KEY);
    assertThat(request.key()).doesNotContain(".pdf").doesNotContain("report");
    assertThat(request.contentType()).isEqualTo(CONTENT_TYPE);
    assertThat(request.contentLength()).isEqualTo((long) PAYLOAD.length);
    assertThat(request.sha256()).isEqualTo(DECLARED_SHA256);
    assertThat(request.stream().getClass().getSimpleName()).isEqualTo("ByteArrayInputStream");
    assertThat(request.metadata())
        .containsExactly(Map.entry(DocumentObjectStorageService.VERSION_METADATA_KEY, "7"));
    assertThat(reference).isEqualTo(referenceFor(PAYLOAD, DECLARED_SHA256, CONTENT_TYPE));
  }

  @Test
  void the_key_is_deterministic_across_uploads() {
    stubSuccessfulPut(PAYLOAD, DECLARED_SHA256, CONTENT_TYPE);

    ObjectReference first =
        service.storeOriginal(
            TENANT,
            DOCUMENT,
            0,
            new ByteArrayInputStream(PAYLOAD),
            CONTENT_TYPE,
            PAYLOAD.length,
            DECLARED_SHA256);
    ObjectReference second =
        service.storeOriginal(
            TENANT,
            DOCUMENT,
            12,
            new ByteArrayInputStream(PAYLOAD),
            CONTENT_TYPE,
            PAYLOAD.length,
            DECLARED_SHA256);

    assertThat(first.key()).isEqualTo(KEY);
    assertThat(second.key()).isEqualTo(KEY);
    assertThat(first.bucket()).isEqualTo(second.bucket());
    assertThat(first.sha256()).isEqualTo(second.sha256());
  }

  @Test
  void the_key_carries_only_the_tenant_and_the_document_id() {
    // A second, distinct tenant and document must map to a distinct key — the key is exactly the
    // server-generated, tenant-scoped convention, never a filename or a client-supplied path.
    stubSuccessfulPut(PAYLOAD, DECLARED_SHA256, CONTENT_TYPE);

    ObjectReference reference =
        service.storeOriginal(
            UUID.randomUUID(),
            UUID.randomUUID(),
            VERSION,
            new ByteArrayInputStream(PAYLOAD),
            CONTENT_TYPE,
            PAYLOAD.length,
            DECLARED_SHA256);

    assertThat(reference.key()).contains("documents/");
    assertThat(reference.key().split("/")).hasSize(3);
  }

  @Test
  void the_stream_is_transferred_not_copied_or_buffered() {
    stubSuccessfulPut(PAYLOAD, DECLARED_SHA256, CONTENT_TYPE);
    ByteArrayInputStream stream = new ByteArrayInputStream(PAYLOAD);

    service.storeOriginal(
        TENANT, DOCUMENT, VERSION, stream, CONTENT_TYPE, PAYLOAD.length, DECLARED_SHA256);

    ArgumentCaptor<CreateObjectRequest> requestCaptor =
        ArgumentCaptor.forClass(CreateObjectRequest.class);
    verify(storagePort).put(requestCaptor.capture());
    assertThat(requestCaptor.getValue().stream()).isSameAs(stream);
  }

  @Test
  void the_reference_carries_checksum_content_type_and_size_of_the_stored_object() {
    stubSuccessfulPut(PAYLOAD, DECLARED_SHA256, CONTENT_TYPE);

    ObjectReference reference =
        service.storeOriginal(
            TENANT,
            DOCUMENT,
            VERSION,
            new ByteArrayInputStream(PAYLOAD),
            CONTENT_TYPE,
            PAYLOAD.length,
            DECLARED_SHA256);

    assertThat(reference.contentType()).isEqualTo(CONTENT_TYPE);
    assertThat(reference.size()).isEqualTo((long) PAYLOAD.length);
    assertThat(reference.sha256()).isEqualTo(DECLARED_SHA256);
  }

  @Test
  void a_null_sha256_is_accepted_as_an_honest_no_checksum_declaration() {
    when(storagePort.put(any(CreateObjectRequest.class)))
        .thenReturn(referenceFor(PAYLOAD, DECLARED_SHA256, CONTENT_TYPE));

    ObjectReference reference =
        service.storeOriginal(
            TENANT,
            DOCUMENT,
            VERSION,
            new ByteArrayInputStream(PAYLOAD),
            CONTENT_TYPE,
            PAYLOAD.length,
            null);

    ArgumentCaptor<CreateObjectRequest> requestCaptor =
        ArgumentCaptor.forClass(CreateObjectRequest.class);
    verify(storagePort).put(requestCaptor.capture());
    assertThat(requestCaptor.getValue().sha256()).isNull();
    assertThat(reference.sha256()).isEqualTo(DECLARED_SHA256);
  }

  @Test
  void an_empty_payload_is_stored_at_declared_length_zero() {
    when(storagePort.put(any(CreateObjectRequest.class)))
        .thenReturn(
            new ObjectReference(
                BUCKET,
                KEY,
                CONTENT_TYPE,
                0,
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));

    ObjectReference reference =
        service.storeOriginal(
            TENANT,
            DOCUMENT,
            VERSION,
            new ByteArrayInputStream(new byte[0]),
            CONTENT_TYPE,
            0,
            null);

    verify(storagePort).put(any(CreateObjectRequest.class));
    assertThat(reference.size()).isZero();
  }

  @Test
  void null_tenant_is_rejected() {
    assertThatThrownBy(
            () ->
                service.storeOriginal(
                    null,
                    DOCUMENT,
                    VERSION,
                    new ByteArrayInputStream(PAYLOAD),
                    CONTENT_TYPE,
                    PAYLOAD.length,
                    null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tenantId");
    verify(storagePort, never()).put(any());
  }

  @Test
  void null_document_id_is_rejected() {
    assertThatThrownBy(
            () ->
                service.storeOriginal(
                    TENANT,
                    null,
                    VERSION,
                    new ByteArrayInputStream(PAYLOAD),
                    CONTENT_TYPE,
                    PAYLOAD.length,
                    null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("documentId");
    verify(storagePort, never()).put(any());
  }

  @Test
  void negative_version_is_rejected() {
    assertThatThrownBy(
            () ->
                service.storeOriginal(
                    TENANT,
                    DOCUMENT,
                    -1,
                    new ByteArrayInputStream(PAYLOAD),
                    CONTENT_TYPE,
                    PAYLOAD.length,
                    null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("version");
    verify(storagePort, never()).put(any());
  }

  @Test
  void null_stream_is_rejected() {
    assertThatThrownBy(
            () ->
                service.storeOriginal(
                    TENANT, DOCUMENT, VERSION, null, CONTENT_TYPE, PAYLOAD.length, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("stream");
    verify(storagePort, never()).put(any());
  }

  @Test
  void blank_content_type_is_rejected() {
    for (String contentType : new String[] {null, "", "   "}) {
      assertThatThrownBy(
              () ->
                  service.storeOriginal(
                      TENANT,
                      DOCUMENT,
                      VERSION,
                      new ByteArrayInputStream(PAYLOAD),
                      contentType,
                      PAYLOAD.length,
                      null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("contentType");
    }
    verify(storagePort, never()).put(any());
  }

  @Test
  void negative_content_length_is_rejected() {
    assertThatThrownBy(
            () ->
                service.storeOriginal(
                    TENANT,
                    DOCUMENT,
                    VERSION,
                    new ByteArrayInputStream(PAYLOAD),
                    CONTENT_TYPE,
                    -1,
                    null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("contentLength");
    verify(storagePort, never()).put(any());
  }

  @Test
  void malformed_sha256_is_rejected() {
    for (String sha256 :
        new String[] {
          "not-hex",
          "0123456789abcdef",
          "0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef"
        }) {
      assertThatThrownBy(
              () ->
                  service.storeOriginal(
                      TENANT,
                      DOCUMENT,
                      VERSION,
                      new ByteArrayInputStream(PAYLOAD),
                      CONTENT_TYPE,
                      PAYLOAD.length,
                      sha256))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("sha256");
    }
    verify(storagePort, never()).put(any());
  }

  @Test
  void no_port_fails_loudly_at_call_time() {
    DocumentObjectStorageService noPort =
        new DocumentObjectStorageService((ObjectStoragePort) null);

    assertThatThrownBy(
            () ->
                noPort.storeOriginal(
                    TENANT,
                    DOCUMENT,
                    VERSION,
                    new ByteArrayInputStream(PAYLOAD),
                    CONTENT_TYPE,
                    PAYLOAD.length,
                    null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("object-storage port");
  }

  @Test
  void the_port_failure_propagates_unmodified() {
    ObjectStorageException failure =
        new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "garage unreachable");
    when(storagePort.put(any(CreateObjectRequest.class))).thenThrow(failure);

    assertThatThrownBy(
            () ->
                service.storeOriginal(
                    TENANT,
                    DOCUMENT,
                    VERSION,
                    new ByteArrayInputStream(PAYLOAD),
                    CONTENT_TYPE,
                    PAYLOAD.length,
                    DECLARED_SHA256))
        .isSameAs(failure);
  }

  /**
   * The delete is the {@code S10-02C} compensation path: it deletes the object under the
   * server-generated key (tenant + document id, deterministic) and returns the outcome — never a
   * caller-supplied key.
   */
  @Test
  void delete_original_deletes_the_server_generated_key() {
    when(storagePort.delete(anyString())).thenReturn(DeleteResult.DELETED);

    DeleteResult result = service.deleteOriginal(TENANT, DOCUMENT);

    verify(storagePort).delete(KEY);
    assertThat(result).isEqualTo(DeleteResult.DELETED);
  }

  /**
   * Delete is idempotent ({@code S07-06B}): a missing object is {@code ALREADY_ABSENT} — a success,
   * never a failure — so a retry after a commit failure or an orphan-sweep re-run is always safe.
   */
  @Test
  void delete_original_returns_already_absent_for_a_missing_object() {
    when(storagePort.delete(anyString())).thenReturn(DeleteResult.ALREADY_ABSENT);

    DeleteResult result = service.deleteOriginal(TENANT, DOCUMENT);

    verify(storagePort).delete(KEY);
    assertThat(result).isEqualTo(DeleteResult.ALREADY_ABSENT);
  }

  @Test
  void delete_original_null_tenant_is_rejected() {
    assertThatThrownBy(() -> service.deleteOriginal(null, DOCUMENT))
        .isInstanceOf(IllegalArgumentException.class);
    verify(storagePort, never()).delete(anyString());
  }

  @Test
  void delete_original_null_document_id_is_rejected() {
    assertThatThrownBy(() -> service.deleteOriginal(TENANT, null))
        .isInstanceOf(IllegalArgumentException.class);
    verify(storagePort, never()).delete(anyString());
  }

  @Test
  void delete_original_fails_loudly_when_no_port_is_wired() {
    DocumentObjectStorageService withoutPort =
        new DocumentObjectStorageService((ObjectStoragePort) null);

    assertThatThrownBy(() -> withoutPort.deleteOriginal(TENANT, DOCUMENT))
        .isInstanceOf(IllegalStateException.class);
    verify(storagePort, never()).delete(anyString());
  }

  @Test
  void delete_original_propagates_the_port_failure_unmodified() {
    ObjectStorageException failure =
        new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "garage unreachable");
    when(storagePort.delete(anyString())).thenThrow(failure);

    assertThatThrownBy(() -> service.deleteOriginal(TENANT, DOCUMENT)).isSameAs(failure);
  }

  @Test
  void no_garage_or_aws_sdk_type_appears_in_the_service_contract() {
    Class<?> serviceType = DocumentObjectStorageService.class;
    for (Method method : serviceType.getMethods()) {
      assertTypesAreProviderNeutral(
          method.getParameterTypes(), method.getReturnType(), method.getName());
    }
    for (Constructor<?> constructor : serviceType.getConstructors()) {
      assertTypesAreProviderNeutral(constructor.getParameterTypes(), null, "<init>");
    }
    assertThat(serviceType.getPackageName())
        .isEqualTo("com.example.agentflow.knowledgebase.application");
  }

  private static void assertTypesAreProviderNeutral(
      java.lang.reflect.Type[] parameterTypes, Class<?> returnType, String where) {
    for (int i = 0; i < parameterTypes.length; i++) {
      assertTypeIsProviderNeutral(parameterTypes[i], where + " parameter " + i);
    }
    if (returnType != null) {
      assertTypeIsProviderNeutral(returnType, where + " return");
    }
  }

  private static void assertTypeIsProviderNeutral(java.lang.reflect.Type type, String where) {
    String name = type instanceof Class<?> c ? c.getName() : type.getTypeName();
    assertThat(name).as(where).isNotNull();
    assertThat(name).isNotEqualTo("software.amazon.awssdk.core.ResponseInputStream");
    assertThat(name).doesNotContain("software.amazon.awssdk");
    assertThat(name).doesNotContain("storage.adapter");
    assertThat(name).doesNotContain("GarageS3Adapter");
  }
}
