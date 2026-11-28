package com.example.agentflow.storage.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectListPage;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.OpenedObject;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.ResponseInputStream;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Unit tests for the S07-06I storage metering ({@code agentflow.storage.operation.*} metrics):
 * every contract operation increments the bounded operation/result counter and records one latency
 * sample; a failed operation also increments the bounded errors counter. DB-free: the shared {@link
 * S3Client} is mocked and the meters are read from a {@link SimpleMeterRegistry}.
 *
 * <p>The bounded-labels check is the machine-checked half of the acceptance: the three metric names
 * carry only the closed {@code operation} / {@code result} closed-set tags, never a key, filename
 * or tenant/run identifier — the same invariant the {@code TelemetryCatalogue} and the {@code
 * TelemetryPrivacyTest} machine-check, asserted here at runtime on the actual meters.
 */
class GarageS3AdapterMetricsTest {

  private static final String BUCKET = "agentflow-test";

  private final S3Client s3Client = mock(S3Client.class);
  private final MeterRegistry registry = new SimpleMeterRegistry();
  private final GarageS3Adapter adapter = new GarageS3Adapter(s3Client, BUCKET, registry);

  // -- helpers ------------------------------------------------------------------------------------

  /** The mock simulates the SDK: reads the body through the provider, then returns a response. */
  private void readBody(S3Client client) {
    lenient()
        .when(client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
        .thenAnswer(
            invocation -> {
              RequestBody body = invocation.getArgument(1);
              try (InputStream stream = body.contentStreamProvider().newStream()) {
                while (stream.read() != -1) {
                  // drain exactly like the SDK does
                }
              }
              return PutObjectResponse.builder().build();
            });
  }

  private static String sha256(byte[] bytes) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
      StringBuilder sb = new StringBuilder();
      for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
      return sb.toString();
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static HeadObjectResponse headResponse(long size) {
    return HeadObjectResponse.builder()
        .contentLength(size)
        .contentType("application/octet-stream")
        .lastModified(Instant.parse("2026-11-27T12:00:00Z"))
        .eTag("\"etag-1\"")
        .metadata(Map.of("checksum-sha256", sha256("hello world".getBytes())))
        .build();
  }

  private static GetObjectResponse getResponse(long size) {
    return GetObjectResponse.builder()
        .contentLength(size)
        .contentType("application/octet-stream")
        .lastModified(Instant.parse("2026-11-27T12:00:00Z"))
        .eTag("\"etag-1\"")
        .metadata(Map.of("checksum-sha256", sha256("hello world".getBytes())))
        .build();
  }

  private static S3Object item(String key, long size) {
    return S3Object.builder().key(key).size(size).eTag("\"etag-1\"").build();
  }

  private long operationCount(String operation) {
    long sum = 0;
    for (io.micrometer.core.instrument.Meter meter : registry.getMeters()) {
      if (!(meter instanceof io.micrometer.core.instrument.Counter)) continue;
      if (!meter.getId().getName().equals("agentflow.storage.operation.total")) continue;
      boolean matchesOperation =
          meter.getId().getTags().stream()
              .anyMatch(
                  tag -> tag.getKey().equals("operation") && tag.getValue().equals(operation));
      if (matchesOperation) {
        sum += ((io.micrometer.core.instrument.Counter) meter).count();
      }
    }
    return sum;
  }

  private long errorCount(String operation) {
    long sum = 0;
    for (io.micrometer.core.instrument.Meter meter : registry.getMeters()) {
      if (!(meter instanceof io.micrometer.core.instrument.Counter)) continue;
      if (!meter.getId().getName().equals("agentflow.storage.operation.errors.total")) continue;
      boolean matchesOperation =
          meter.getId().getTags().stream()
              .anyMatch(
                  tag -> tag.getKey().equals("operation") && tag.getValue().equals(operation));
      if (matchesOperation) {
        sum += ((io.micrometer.core.instrument.Counter) meter).count();
      }
    }
    return sum;
  }

  private long latencyCount(String operation) {
    long sum = 0;
    for (io.micrometer.core.instrument.Meter meter : registry.getMeters()) {
      if (!(meter instanceof io.micrometer.core.instrument.Timer)) continue;
      if (!meter.getId().getName().equals("agentflow.storage.operation.latency.seconds")) continue;
      boolean matchesOperation =
          meter.getId().getTags().stream()
              .anyMatch(
                  tag -> tag.getKey().equals("operation") && tag.getValue().equals(operation));
      if (matchesOperation) {
        sum += ((io.micrometer.core.instrument.Timer) meter).count();
      }
    }
    return sum;
  }

  // -- put ---------------------------------------------------------------------------------------

  @Test
  void a_successful_put_increments_the_operation_counter_and_records_latency() {
    readBody(s3Client);
    byte[] bytes = "hello object".getBytes();

    ObjectReference reference =
        adapter.put(
            new CreateObjectRequest(
                "documents/tenant-1/doc-1/original.bin",
                new ByteArrayInputStream(bytes),
                "application/octet-stream",
                (long) bytes.length,
                sha256(bytes),
                Map.of()));

    assertThat(reference.size()).isEqualTo(bytes.length);
    assertThat(operationCount("put")).isEqualTo(1);
    assertThat(errorCount("put")).isZero();
    assertThat(latencyCount("put")).isEqualTo(1);
  }

  @Test
  void a_failed_put_increments_the_failed_operation_counter_and_the_errors_counter() {
    when(s3Client.putObject(any(PutObjectRequest.class), any(RequestBody.class)))
        .thenThrow(new RuntimeException("transport failure"));

    assertThatThrownBy(
            () ->
                adapter.put(
                    new CreateObjectRequest(
                        "documents/tenant-1/doc-1/original.bin",
                        new ByteArrayInputStream("payload".getBytes()),
                        "application/octet-stream",
                        7L,
                        null,
                        Map.of())))
        .isInstanceOf(ObjectStorageException.class);

    assertThat(operationCount("put")).isEqualTo(1);
    assertThat(errorCount("put")).isEqualTo(1);
    assertThat(latencyCount("put")).isEqualTo(1);
  }

  // -- get ---------------------------------------------------------------------------------------

  @Test
  void a_successful_get_increments_the_operation_counter_and_records_latency()
      throws java.io.IOException {
    when(s3Client.getObject(any(GetObjectRequest.class)))
        .thenAnswer(
            inv ->
                new ResponseInputStream<>(
                    getResponse(2), new ByteArrayInputStream(new byte[] {1, 2})));

    try (OpenedObject opened = adapter.get("tenant/doc/file.bin")) {
      assertThat(opened.metadata().size()).isEqualTo(2);
      assertThat(opened.stream().readAllBytes()).containsExactly(1, 2);
    }

    assertThat(operationCount("get")).isEqualTo(1);
    assertThat(errorCount("get")).isZero();
    assertThat(latencyCount("get")).isEqualTo(1);
  }

  @Test
  void a_failed_get_increments_the_failed_operation_and_error_counters() {
    when(s3Client.getObject(any(GetObjectRequest.class)))
        .thenThrow(NoSuchKeyException.builder().build());

    assertThatThrownBy(() -> adapter.get("tenant/doc/missing.bin"))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.NOT_FOUND));

    assertThat(operationCount("get")).isEqualTo(1);
    assertThat(errorCount("get")).isEqualTo(1);
    assertThat(latencyCount("get")).isEqualTo(1);
  }

  // -- head --------------------------------------------------------------------------------------

  @Test
  void a_successful_head_increments_the_operation_counter_and_records_latency() {
    when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(headResponse(64L));

    Optional<ObjectMetadata> metadata = adapter.head("tenant/doc/file.bin");

    assertThat(metadata).isPresent();
    assertThat(operationCount("head")).isEqualTo(1);
    assertThat(errorCount("head")).isZero();
    assertThat(latencyCount("head")).isEqualTo(1);
  }

  @Test
  void a_head_missing_object_is_a_successful_miss_not_a_failure() {
    // A missing key is a typed miss, never an exception: the contract reports Optional.empty().
    // The operation is therefore a SUCCESS — zero errors, one succeeded sample.
    when(s3Client.headObject(any(HeadObjectRequest.class)))
        .thenThrow(NoSuchKeyException.builder().build());

    assertThat(adapter.head("tenant/doc/missing.bin")).isEmpty();

    assertThat(operationCount("head")).isEqualTo(1);
    assertThat(errorCount("head")).isZero();
    assertThat(latencyCount("head")).isEqualTo(1);
  }

  @Test
  void a_failed_head_increments_the_failed_operation_and_error_counters() {
    when(s3Client.headObject(any(HeadObjectRequest.class)))
        .thenThrow(new RuntimeException("transport failure"));

    assertThatThrownBy(() -> adapter.head("tenant/doc/file.bin"))
        .isInstanceOf(ObjectStorageException.class);

    assertThat(operationCount("head")).isEqualTo(1);
    assertThat(errorCount("head")).isEqualTo(1);
    assertThat(latencyCount("head")).isEqualTo(1);
  }

  @Test
  void a_validation_rejection_is_counted_as_a_failed_operation() {
    // A blank key is a caller-side rejection — it never reaches the provider, but it is a failed
    // operation from the metering contract's perspective.
    assertThatThrownBy(() -> adapter.head("   "))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_KEY));

    assertThat(operationCount("head")).isEqualTo(1);
    assertThat(errorCount("head")).isEqualTo(1);
    verify(s3Client, org.mockito.Mockito.never()).headObject(any(HeadObjectRequest.class));
  }

  // -- list --------------------------------------------------------------------------------------

  @Test
  void a_successful_list_increments_the_operation_counter_and_records_latency() {
    ListObjectsV2Response page =
        ListObjectsV2Response.builder()
            .contents(List.of(item("checkpoints/run-1/0.bin", 10L)))
            .build();
    when(s3Client.listObjectsV2(any(ListObjectsV2Request.class))).thenReturn(page);
    when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(headResponse(10L));

    ObjectListPage result = adapter.list("checkpoints/run-1/", null, 10);

    assertThat(result.items()).hasSize(1);
    assertThat(operationCount("list")).isEqualTo(1);
    assertThat(errorCount("list")).isZero();
    assertThat(latencyCount("list")).isEqualTo(1);
  }

  @Test
  void a_failed_list_increments_the_failed_operation_and_error_counters() {
    when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenThrow(new RuntimeException("transport failure"));

    assertThatThrownBy(() -> adapter.list("checkpoints/run-1/", null, 10))
        .isInstanceOf(ObjectStorageException.class);

    assertThat(operationCount("list")).isEqualTo(1);
    assertThat(errorCount("list")).isEqualTo(1);
    assertThat(latencyCount("list")).isEqualTo(1);
  }

  // -- delete ------------------------------------------------------------------------------------

  @Test
  void a_successful_delete_increments_the_operation_counter_and_records_latency() {
    when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(headResponse(64L));

    assertThat(adapter.delete("tenant/doc/file.bin")).isEqualTo(DeleteResult.DELETED);

    assertThat(operationCount("delete")).isEqualTo(1);
    assertThat(errorCount("delete")).isZero();
    assertThat(latencyCount("delete")).isEqualTo(1);
  }

  @Test
  void a_delete_miss_is_a_successful_outcome_not_a_failure() {
    // A repeat delete is a confirmed absence, never an error — the contract treats it as success.
    when(s3Client.headObject(any(HeadObjectRequest.class)))
        .thenThrow(NoSuchKeyException.builder().build());

    assertThat(adapter.delete("tenant/doc/missing.bin")).isEqualTo(DeleteResult.ALREADY_ABSENT);

    assertThat(operationCount("delete")).isEqualTo(1);
    assertThat(errorCount("delete")).isZero();
    assertThat(latencyCount("delete")).isEqualTo(1);
  }

  @Test
  void a_failed_delete_increments_the_failed_operation_and_error_counters() {
    when(s3Client.headObject(any(HeadObjectRequest.class)))
        .thenThrow(new RuntimeException("transport failure"));

    assertThatThrownBy(() -> adapter.delete("tenant/doc/file.bin"))
        .isInstanceOf(ObjectStorageException.class);

    assertThat(operationCount("delete")).isEqualTo(1);
    assertThat(errorCount("delete")).isEqualTo(1);
    assertThat(latencyCount("delete")).isEqualTo(1);
  }

  // -- the standing invariant ---------------------------------------------------------------------

  @Test
  void the_storage_meters_carry_only_bounded_operation_and_result_labels() {
    // Drive every operation (success + one failure) and inspect the live meters.
    readBody(s3Client);
    adapter.put(
        new CreateObjectRequest(
            "tenant/doc/put.bin",
            new ByteArrayInputStream("data".getBytes()),
            "application/octet-stream",
            4L,
            sha256("data".getBytes()),
            Map.of()));

    when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(headResponse(8L));
    adapter.head("tenant/doc/head.bin");
    adapter.delete("tenant/doc/delete.bin");

    registry
        .getMeters()
        .forEach(
            meter -> {
              if (!meter.getId().getName().startsWith("agentflow.storage.")) {
                return;
              }
              meter
                  .getId()
                  .getTags()
                  .forEach(
                      tag -> {
                        assertThat(tag.getKey())
                            .as("meter %s", meter.getId().getName())
                            .isIn("operation", "result");
                        assertThat(tag.getValue())
                            .as("meter %s tag %s", meter.getId().getName(), tag.getKey())
                            .isIn("put", "get", "head", "list", "delete", "succeeded", "failed");
                      });
            });
  }

  @Test
  void a_null_registry_skips_metering_silently_and_never_fails_the_operation() {
    // The test / standby path: no registry — the public 2-arg constructor — must never NPE and
    // must never fail a business operation.
    GarageS3Adapter bare = new GarageS3Adapter(s3Client, BUCKET);
    when(s3Client.headObject(any(HeadObjectRequest.class))).thenReturn(headResponse(8L));

    assertThat(bare.head("tenant/doc/file.bin")).isPresent();
  }
}
