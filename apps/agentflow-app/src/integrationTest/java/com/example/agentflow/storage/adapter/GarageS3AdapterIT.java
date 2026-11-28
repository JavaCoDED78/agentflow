package com.example.agentflow.storage.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectListPage;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.OpenedObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * Integration test for {@code S07-06C/D/E/H} — the {@code GarageS3Adapter} put, get and
 * head/list/delete paths against a real Garage container (the same image the compose stack runs,
 * {@code dxflrs/garage:v2.4.1}).
 *
 * <p>Mirrors the production wiring in {@code StorageClientConfiguration} (endpoint override, region
 * {@code garage}, path-style addressing, static environment credentials, bounded timeouts) so the
 * adapter is exercised exactly as the app runs it. Each test writes to a unique key under a unique
 * prefix — no data is shared between tests and the container is discarded after the suite.
 *
 * <p>The written object's size, content type, metadata and the caller's declared checksum are
 * verified through the SDK's own {@code headObject} — the same operation the {@code head} path
 * exposes through the adapter; it is the honest confirmation that the object landed in Garage as
 * written.
 *
 * <p>No bucket or key is accepted from the test body beyond what the adapter is configured — the
 * adapter is bound to its configured bucket — so every assertion uses the adapter's own reference
 * plus the raw SDK confirmation.
 *
 * <p><b>S07-06H — the §9-equivalent suite.</b> This class is the Garage integration suite for the
 * full §9 contract suite against the real fixture: put/get/head/list/delete, streaming, metadata,
 * missing object, repeat operations, different-content replace, pagination, stream ownership,
 * invalid credentials and network timeout — plus the cleanup sweep of every test prefix after the
 * run. The suite runs against the same pinned image and the same Garage S3 API locally and in CI,
 * never requires an external account or network beyond the pinned local image, and leaves the
 * bucket clean so a repeated run starts from an empty suite.
 *
 * <p><b>S10-02A — bucket existence/configuration pre-check.</b> Before any test runs, the suite
 * proves the auto-bootstrapped bucket exists <em>and</em> is configured correctly: website (public)
 * access disabled, so the bucket stays private. The existence half is {@link #awaitBucket()} (a
 * bounded {@code headBucket}); the configuration half is {@link #verifyBucketPrivacy()}, which
 * shells into the container over the same admin path the provisioning script ({@code
 * scripts/garage-provision-bucket.sh}) uses — the container-local RPC secret, never the app's
 * runtime credential. A public bucket fails the suite fast instead of the tests exercising an
 * unintended configuration.
 */
@Testcontainers
@DisplayName(
    "Garage adapter put/get/head/list/delete (integration, real Garage via Testcontainers)")
class GarageS3AdapterIT {

  private static final String BUCKET = "agentflow-it";
  private static final String ACCESS_KEY = "agentflowitaccesskey0123456789";
  private static final String SECRET_KEY =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String RPC_SECRET =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  /**
   * A canary secret the invalid-credentials test insists never reaches a message, {@code
   * toString()} or the Garage service — the bad credentials in that test are shaped like a real
   * secret so a leak would be observable.
   */
  private static final String CANARY_SECRET =
      "canary-should-never-appear-00000000000000000000000000000000000000000";

  private static final String GARAGE_TOML =
      "metadata_dir = \"/var/lib/garage/meta\"\n"
          + "data_dir = \"/var/lib/garage/data\"\n"
          + "db_engine = \"sqlite\"\n"
          + "replication_factor = 1\n"
          + "rpc_bind_addr = \"[::]:3901\"\n"
          + "[s3_api]\n"
          + "s3_region = \"garage\"\n"
          + "api_bind_addr = \"[::]:3900\"\n"
          + "root_domain = \".s3.garage.localhost\"\n";

  /**
   * Generated once for the suite, before the container field is initialized: Garage requires its
   * {@code [s3_api]} config at startup and there is no flag-based equivalent, so the config is
   * written to a temp file the container is mounted from.
   */
  private static final Path tomlFile;

  static {
    try {
      Path file = Files.createTempFile("agentflow-it-garage", ".toml");
      Files.writeString(file, GARAGE_TOML, StandardCharsets.UTF_8);
      tomlFile = file;
    } catch (IOException exception) {
      throw new IllegalStateException(
          "cannot generate the Garage config for the integration test", exception);
    }
  }

  @Container
  static GenericContainer<?> garage =
      new GenericContainer<>("dxflrs/garage:v2.4.1")
          .withCommand("/garage", "server", "--single-node", "--default-bucket")
          .withEnv("GARAGE_DEFAULT_BUCKET", BUCKET)
          .withEnv("GARAGE_DEFAULT_ACCESS_KEY", ACCESS_KEY)
          .withEnv("GARAGE_DEFAULT_SECRET_KEY", SECRET_KEY)
          .withEnv("GARAGE_RPC_SECRET", RPC_SECRET)
          .withFileSystemBind(
              tomlFile.toAbsolutePath().toString(), "/etc/garage.toml", BindMode.READ_ONLY)
          .withExposedPorts(3900);

  private static String endpoint;
  private static S3Client s3Client;
  private static GarageS3Adapter adapter;

  /**
   * Mirrors the production singleton wiring ({@code StorageClientConfiguration}) with bounded
   * timeouts and path-style addressing — the credentials are the throwaway local test values above,
   * injected through the environment of the container and used for the client only.
   */
  @BeforeAll
  static void wire() {
    endpoint = "http://" + garage.getHost() + ":" + garage.getMappedPort(3900);
    s3Client =
        S3Client.builder()
            .endpointOverride(URI.create(endpoint))
            .region(Region.of("garage"))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
            .httpClientBuilder(
                Apache5HttpClient.builder()
                    .connectionTimeout(java.time.Duration.ofSeconds(5))
                    .socketTimeout(java.time.Duration.ofSeconds(30)))
            // Mirrors StorageClientConfiguration — Garage rejects the SDK's default
            // trailing-checksum chunked body (see the same comment there).
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .build();
    adapter = new GarageS3Adapter(s3Client, BUCKET);
    awaitBucket();
    // S10-02A — existence (headBucket) and configuration (bucket is private) both verified
    // before any test runs.
    verifyBucketPrivacy();
  }

  @AfterAll
  static void close_and_cleanup() {
    // S07-06H — every test writes under a unique prefix of the suite's own "it/" namespace; sweep
    // all of it away so the suite leaves the bucket clean for the next run. Best effort: a
    // cleanup failure must never mask the suite's actual outcome, so it logs and does not throw.
    try {
      cleanupTestPrefixes();
    } catch (Throwable cleanupFailure) {
      System.err.println("GarageS3AdapterIT cleanup sweep failed: " + cleanupFailure);
    } finally {
      if (s3Client != null) {
        s3Client.close();
      }
    }
  }

  private static void cleanupTestPrefixes() {
    if (s3Client == null || adapter == null) {
      return;
    }
    List<String> keys = new ArrayList<>();
    String cursor = null;
    try {
      do {
        ListObjectsV2Request.Builder builder =
            ListObjectsV2Request.builder().bucket(BUCKET).prefix("it/").maxKeys(100);
        if (cursor != null) {
          builder.continuationToken(cursor);
        }
        ListObjectsV2Response response = s3Client.listObjectsV2(builder.build());
        for (S3Object object : response.contents()) {
          if (object != null && object.key() != null && !object.key().isBlank()) {
            keys.add(object.key());
          }
        }
        if (Boolean.TRUE.equals(response.isTruncated())
            && response.nextContinuationToken() != null
            && !response.nextContinuationToken().isBlank()) {
          cursor = response.nextContinuationToken();
        } else {
          cursor = null;
        }
      } while (cursor != null);
    } catch (Throwable listFailure) {
      System.err.println("GarageS3AdapterIT cleanup could not list the it/ prefix: " + listFailure);
      return;
    }
    for (String key : keys) {
      try {
        adapter.delete(key);
      } catch (Throwable deleteFailure) {
        System.err.println(
            "GarageS3AdapterIT cleanup could not delete " + key + ": " + deleteFailure);
      }
    }
  }

  /**
   * Wait until the auto-bootstrapped bucket answers headBucket — bounded, so a wedged container
   * fails fast.
   */
  private static void awaitBucket() {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
    while (true) {
      try {
        s3Client.headBucket(HeadBucketRequest.builder().bucket(BUCKET).build());
        return;
      } catch (RuntimeException exception) {
        if (System.nanoTime() > deadline) {
          throw new IllegalStateException(
              "Garage bucket " + BUCKET + " did not become ready within 60s", exception);
        }
        try {
          Thread.sleep(500);
        } catch (InterruptedException exception2) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("interrupted waiting for bucket readiness", exception2);
        }
      }
    }
  }

  /**
   * S10-02A — verify the bucket is <b>private</b>, before any test runs: the auto-bootstrapped
   * bucket must not expose website (public) access. The existence half is {@link #awaitBucket()};
   * this method is the configuration half. It shells into the container over the same admin path
   * {@code scripts/garage-provision-bucket.sh} uses (the container-local RPC secret — never the
   * app's runtime credential) and reads the Garage CLI's {@code bucket info} output. A bucket that
   * is missing (already proven present by {@link #awaitBucket()}), or that reports website access
   * on, fails the suite loudly: an unintended configuration must never be exercised as a test.
   */
  private static void verifyBucketPrivacy() {
    try {
      org.testcontainers.containers.Container.ExecResult result =
          garage.execInContainer("/garage", "bucket", "info", BUCKET);
      String stdout = result.getStdout() == null ? "" : result.getStdout();
      String stderr = result.getStderr() == null ? "" : result.getStderr();
      if (result.getExitCode() != 0) {
        throw new IllegalStateException(
            "garage bucket info exited "
                + result.getExitCode()
                + " for bucket "
                + BUCKET
                + ": "
                + stderr);
      }
      String websiteLine =
          stdout
              .lines()
              .filter(line -> line.startsWith("Website access:"))
              .findFirst()
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "could not read 'Website access' from 'garage bucket info' output: "
                              + stdout));
      if (websiteLine.contains("true")) {
        throw new IllegalStateException(
            "bucket "
                + BUCKET
                + " has website (public) access enabled — the suite refuses to exercise an"
                + " unintended public bucket");
      }
      if (!websiteLine.contains("false")) {
        throw new IllegalStateException(
            "could not determine website access ('" + websiteLine + "') — failing closed");
      }
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted checking bucket configuration", exception);
    } catch (IllegalStateException exception) {
      throw exception;
    } catch (Exception exception) {
      throw new IllegalStateException(
          "cannot verify bucket " + BUCKET + " configuration (S10-02A)", exception);
    }
  }

  private String uniqueKey(String prefix) {
    return prefix + "/" + UUID.randomUUID() + ".bin";
  }

  private String uniquePrefix(String prefix) {
    return prefix + "/" + UUID.randomUUID() + "/";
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

  /**
   * An InputStream that generates {@code totalBytes} of deterministic bytes lazily — the adapter's
   * streaming contract is exercised against a source that is never heap-loaded.
   */
  private static final class GeneratingInputStream extends InputStream {
    private final long totalBytes;
    private long index;

    GeneratingInputStream(long totalBytes) {
      this.totalBytes = totalBytes;
    }

    @Override
    public int read() throws IOException {
      int n = read(new byte[1], 0, 1);
      return n < 0 ? -1 : n;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (index >= totalBytes) return -1;
      int n = (int) Math.min(len, totalBytes - index);
      for (int i = 0; i < n; i++) b[off + i] = (byte) ((index + i) % 251);
      index += n;
      return n;
    }

    @Override
    public long skip(long n) throws IOException {
      long skipped = Math.min(n, totalBytes - index);
      if (skipped > 0) index += skipped;
      return skipped;
    }

    @Override
    public int available() throws IOException {
      return (int) Math.min(totalBytes - index, 1 << 20);
    }

    @Override
    public void close() {}
  }

  private static String sha256OfGenerated(long totalBytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      GeneratingInputStream stream = new GeneratingInputStream(totalBytes);
      byte[] chunk = new byte[64 * 1024];
      int read;
      while ((read = stream.read(chunk, 0, chunk.length)) != -1) {
        digest.update(chunk, 0, read);
      }
      byte[] out = digest.digest();
      StringBuilder sb = new StringBuilder();
      for (byte b : out) sb.append(String.format("%02x", b & 0xff));
      return sb.toString();
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private HeadObjectResponse head(String key) {
    return s3Client.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(key).build());
  }

  // -------------------------------------------------------------------------------------------
  // The put path — byte array, large stream, repeat-put, empty object, declared-checksum mismatch
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("a byte-array put writes the object and the reference carries the computed bytes")
  void byte_array_put_writes_the_object_and_returns_the_computed_reference() {
    byte[] bytes = "the durable object body — S07-06C integration".getBytes();
    String key = uniqueKey("it/byte-array");
    String declaredSha256 = sha256(bytes);

    ObjectReference reference =
        adapter.put(
            new CreateObjectRequest(
                key,
                new ByteArrayInputStream(bytes),
                "application/octet-stream",
                (long) bytes.length,
                declaredSha256,
                Map.of("pipeline", "extract-v1")));

    assertThat(reference.bucket()).isEqualTo(BUCKET);
    assertThat(reference.key()).isEqualTo(key);
    assertThat(reference.contentType()).isEqualTo("application/octet-stream");
    assertThat(reference.size()).isEqualTo(bytes.length);
    assertThat(reference.sha256()).isEqualTo(declaredSha256);

    HeadObjectResponse head = head(key);
    assertThat(head.contentLength()).isEqualTo(bytes.length);
    assertThat(head.contentType()).isEqualTo("application/octet-stream");
    assertThat(head.metadata())
        .containsEntry("pipeline", "extract-v1")
        .containsEntry("checksum-sha256", declaredSha256);
  }

  @Test
  @DisplayName("a large stream put is streamed end-to-end without heap-loading the object")
  void large_stream_put_is_streamed_end_to_end_without_heap_loading() {
    long size = 2L * 1024 * 1024; // 2 MiB — well past the adapter's 64 KiB bounded read window
    String key = uniqueKey("it/large");

    ObjectReference reference =
        adapter.put(
            new CreateObjectRequest(
                key,
                new GeneratingInputStream(size),
                "application/octet-stream",
                size,
                null,
                Map.of()));

    assertThat(reference.size()).isEqualTo(size);
    assertThat(reference.sha256()).isEqualTo(sha256OfGenerated(size));

    HeadObjectResponse head = head(key);
    assertThat(head.contentLength()).isEqualTo(size);
    assertThat(head.contentType()).isEqualTo("application/octet-stream");
  }

  @Test
  @DisplayName("a repeated put on the same key overwrites the same logical object")
  void repeat_put_on_the_same_key_overwrites_the_same_logical_object() {
    byte[] bytes = "repeat content".getBytes();
    String key = uniqueKey("it/repeat");

    ObjectReference first =
        adapter.put(
            new CreateObjectRequest(
                key,
                new ByteArrayInputStream(bytes),
                "application/octet-stream",
                (long) bytes.length,
                sha256(bytes),
                Map.of()));
    ObjectReference second =
        adapter.put(
            new CreateObjectRequest(
                key,
                new ByteArrayInputStream(bytes),
                "application/octet-stream",
                (long) bytes.length,
                sha256(bytes),
                Map.of()));

    assertThat(second).isEqualTo(first);

    HeadObjectResponse head = head(key);
    assertThat(head.contentLength()).isEqualTo(bytes.length);
    assertThat(head.metadata()).containsEntry("checksum-sha256", sha256(bytes));
  }

  // -------------------------------------------------------------------------------------------
  // The get path — byte array, large stream, empty object, missing key
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("a get round-trips the body byte-for-byte with the stored metadata")
  void get_round_trips_the_body_and_metadata() throws Exception {
    byte[] bytes = "the durable object body — S07-06D integration".getBytes();
    String key = uniqueKey("it/get-byte-array");

    ObjectReference reference =
        adapter.put(
            new CreateObjectRequest(
                key,
                new ByteArrayInputStream(bytes),
                "application/octet-stream",
                (long) bytes.length,
                sha256(bytes),
                Map.of()));

    try (OpenedObject opened = adapter.get(key)) {
      assertThat(opened.metadata().bucket()).isEqualTo(reference.bucket());
      assertThat(opened.metadata().key()).isEqualTo(key);
      assertThat(opened.metadata().contentType()).isEqualTo("application/octet-stream");
      assertThat(opened.metadata().size()).isEqualTo(bytes.length);
      assertThat(opened.metadata().sha256()).isEqualTo(sha256(bytes));

      byte[] read = readAll(opened.stream());
      assertThat(read)
          .as("the get body must be byte-for-byte identical to the put body")
          .isEqualTo(bytes);
    }
  }

  @Test
  @DisplayName("a large stream get reads the object in bounded chunks without heap-loading")
  void get_reads_a_large_object_in_bounded_chunks() throws Exception {
    long size = 2L * 1024 * 1024; // 2 MiB — far beyond a single bounded read window
    String key = uniqueKey("it/get-large");

    String declared = sha256OfGenerated(size);

    adapter.put(
        new CreateObjectRequest(
            key,
            new GeneratingInputStream(size),
            "application/octet-stream",
            size,
            declared,
            Map.of()));

    try (OpenedObject opened = adapter.get(key)) {
      assertThat(opened.metadata().size()).isEqualTo(size);
      assertThat(opened.metadata().sha256()).isEqualTo(declared);

      byte[] buffer = new byte[64 * 1024];
      long total = 0;
      MessageDigest digest = newSha256();
      int read;
      while ((read = opened.stream().read(buffer)) != -1) {
        digest.update(buffer, 0, read);
        total += read;
      }
      assertThat(total).isEqualTo(size);
      assertThat(bytesToHex(digest.digest())).isEqualTo(declared);
    }
  }

  @Test
  @DisplayName("a get on an empty object yields zero bytes and keeps the declared zero size")
  void get_on_an_empty_object_yields_zero_bytes() throws Exception {
    String key = uniqueKey("it/get-empty");
    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(new byte[0]),
            "application/octet-stream",
            0L,
            sha256(new byte[0]),
            Map.of()));

    try (OpenedObject opened = adapter.get(key)) {
      assertThat(opened.metadata().size()).isZero();
      assertThat(opened.stream().read()).isEqualTo(-1);
    }
  }

  @Test
  @DisplayName("a get on a missing key is typed not-found and leaks no provider detail")
  void get_on_a_missing_key_is_not_found() {
    String key = uniqueKey("it/get-missing");

    assertThatThrownBy(() -> adapter.get(key))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e -> {
              ObjectStorageException ise = (ObjectStorageException) e;
              assertThat(ise.code()).isEqualTo(ObjectStorageErrorCode.NOT_FOUND);
              assertThat(ise.getMessage()).isNotBlank();
              assertThat(ise.getMessage()).doesNotContain(key);
              assertThat(ise.getMessage()).doesNotContain("http");
            });
  }

  @Test
  @DisplayName("a get on an object written without a declared checksum is fail-closed")
  void get_on_an_object_written_without_a_declared_checksum_fails_closed() throws Exception {
    String key = uniqueKey("it/get-undeclared");
    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(new byte[] {1}),
            "application/octet-stream",
            1L,
            null,
            Map.of()));

    // No checksum-sha256 metadata exists on the stored object — the get path refuses to invent one.
    assertThatThrownBy(() -> adapter.get(key))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e -> {
              ObjectStorageException ise = (ObjectStorageException) e;
              assertThat(ise.code()).isEqualTo(ObjectStorageErrorCode.PERMANENT_FAILURE);
              assertThat(ise.getMessage()).contains("checksum");
            });
  }

  @Test
  @DisplayName("an empty object put round-trips with a zero size")
  void empty_object_put_round_trips_with_zero_size() {
    String key = uniqueKey("it/empty");

    ObjectReference reference =
        adapter.put(
            new CreateObjectRequest(
                key,
                new ByteArrayInputStream(new byte[0]),
                "application/octet-stream",
                0L,
                sha256(new byte[0]),
                Map.of()));

    assertThat(reference.size()).isZero();

    HeadObjectResponse head = head(key);
    assertThat(head.contentLength()).isZero();
  }

  private static byte[] readAll(InputStream in) throws IOException {
    byte[] buffer = new byte[64 * 1024];
    var out = new java.io.ByteArrayOutputStream();
    int read;
    while ((read = in.read(buffer)) != -1) {
      out.write(buffer, 0, read);
    }
    return out.toByteArray();
  }

  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }

  private static String bytesToHex(byte[] bytes) {
    StringBuilder sb = new StringBuilder();
    for (byte b : bytes) sb.append(String.format("%02x", b & 0xff));
    return sb.toString();
  }

  @Test
  @DisplayName("a declared checksum mismatch is rejected before anything is sent")
  void declared_checksum_mismatch_is_rejected_before_anything_is_sent() {
    byte[] bytes = "mismatch body".getBytes();
    String key = uniqueKey("it/mismatch");

    assertThatThrownBy(
            () ->
                adapter.put(
                    new CreateObjectRequest(
                        key,
                        new ByteArrayInputStream(bytes),
                        "application/octet-stream",
                        (long) bytes.length,
                        sha256("a-completely-different-declared-checksum".getBytes()),
                        Map.of())))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            exception -> {
              ObjectStorageException ise = (ObjectStorageException) exception;
              assertThat(ise.code()).isEqualTo(ObjectStorageErrorCode.INVALID_REQUEST);
              assertThat(ise.getMessage()).contains("sha256");
            });

    // The object was never uploaded — the head call confirms nothing landed.
    assertThatThrownBy(() -> head(key))
        .isInstanceOf(software.amazon.awssdk.services.s3.model.NoSuchKeyException.class);
  }

  // -------------------------------------------------------------------------------------------
  // The head path (S07-06E) — presence, metadata, refuses undeclared objects
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("head on a stored object returns the stored metadata")
  void head_on_a_stored_object_returns_the_stored_metadata() {
    byte[] bytes = "the head object body — S07-06E integration".getBytes();
    String key = uniqueKey("it/head");
    String declaredSha256 = sha256(bytes);

    ObjectReference reference =
        adapter.put(
            new CreateObjectRequest(
                key,
                new ByteArrayInputStream(bytes),
                "application/octet-stream",
                (long) bytes.length,
                declaredSha256,
                Map.of("pipeline", "extract-v1")));

    ObjectMetadata metadata = adapter.head(key).orElseThrow();

    assertThat(metadata.bucket()).isEqualTo(reference.bucket());
    assertThat(metadata.key()).isEqualTo(key);
    assertThat(metadata.contentType()).isEqualTo("application/octet-stream");
    assertThat(metadata.size()).isEqualTo(bytes.length);
    assertThat(metadata.sha256()).isEqualTo(declaredSha256);
    assertThat(metadata.lastModified()).isNotNull();
    assertThat(metadata.etag()).isNotBlank();
  }

  @Test
  @DisplayName("head on a missing key returns empty without throwing")
  void head_on_a_missing_key_returns_empty() {
    String key = uniqueKey("it/head-missing");

    assertThat(adapter.head(key)).isEmpty();
  }

  @Test
  @DisplayName("head on an empty object reports a zero size anchored to the stored digest")
  void head_on_an_empty_object_reports_zero_size() {
    String key = uniqueKey("it/head-empty");

    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(new byte[0]),
            "application/octet-stream",
            0L,
            sha256(new byte[0]),
            Map.of()));

    ObjectMetadata metadata = adapter.head(key).orElseThrow();

    assertThat(metadata.size()).isZero();
    assertThat(metadata.sha256()).isEqualTo(sha256(new byte[0]));
  }

  @Test
  @DisplayName("head on an object written without a declared checksum fails closed")
  void head_on_an_object_written_without_a_declared_checksum_fails_closed() {
    String key = uniqueKey("it/head-undeclared");
    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(new byte[] {1}),
            "application/octet-stream",
            1L,
            null,
            Map.of()));

    assertThatThrownBy(() -> adapter.head(key))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e -> {
              ObjectStorageException ise = (ObjectStorageException) e;
              assertThat(ise.code()).isEqualTo(ObjectStorageErrorCode.PERMANENT_FAILURE);
              assertThat(ise.getMessage()).contains("checksum");
            });
  }

  @Test
  @DisplayName("head refuses a traversal key before hitting the provider")
  void head_rejects_a_traversal_key_before_hitting_the_provider() {
    assertThatThrownBy(() -> adapter.head("../traversal.bin"))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_KEY));
  }

  // -------------------------------------------------------------------------------------------
  // The list path (S07-06E) — pagination, validation, empty prefix
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("list pages a prefix with a cursor and every item carries its stored metadata")
  void list_paginates_a_prefix_with_a_cursor() {
    String prefix = uniquePrefix("it/list");
    int itemCount = 5;
    String[] keys = new String[itemCount];
    String[] sha256s = new String[itemCount];
    for (int i = 0; i < itemCount; i++) {
      byte[] bytes = ("list item " + i + " body").getBytes();
      String key = prefix + String.format("item-%02d.bin", i);
      keys[i] = key;
      sha256s[i] = sha256(bytes);
      adapter.put(
          new CreateObjectRequest(
              key,
              new ByteArrayInputStream(bytes),
              "application/octet-stream",
              (long) bytes.length,
              sha256s[i],
              Map.of()));
    }

    // Page through with a small limit — every page carries a strictly ascending, non-overlapping
    // set of keys, and the cursor chain terminates in an empty terminal page.
    List<com.example.agentflow.storage.ObjectReference> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    String previousKey = null;
    while (true) {
      ObjectListPage page = adapter.list(prefix, cursor, 2);
      pages++;
      assertThat(page.items()).isNotEmpty();
      for (com.example.agentflow.storage.ObjectReference item : page.items()) {
        assertThat(item.key()).startsWith(prefix);
        if (previousKey != null) {
          assertThat(item.key()).isGreaterThan(previousKey);
        }
        previousKey = item.key();
        seen.add(item);
      }
      if (!page.hasMore()) {
        assertThat(page.nextCursor()).isNull();
        break;
      }
      assertThat(page.nextCursor()).isNotBlank();
      cursor = page.nextCursor();
      assertThat(pages).as("the pagination chain must terminate").isLessThan(itemCount);
    }

    assertThat(seen).hasSize(itemCount);
    assertThat(
            seen.stream().map(com.example.agentflow.storage.ObjectReference::key).sorted().toList())
        .isEqualTo(java.util.Arrays.stream(keys).sorted().toList());
    // Every item's metadata must match the put — the reference is built from the stored head, not
    // from the list response.
    for (com.example.agentflow.storage.ObjectReference item : seen) {
      int index =
          Integer.parseInt(
              item.key().substring(prefix.length()).split("\\.")[0].substring("item-".length()));
      assertThat(item.size()).isEqualTo(("list item " + index + " body").getBytes().length);
      assertThat(item.sha256()).isEqualTo(sha256s[index]);
    }
  }

  @Test
  @DisplayName("list on a missing prefix returns an empty page without opening content")
  void list_on_a_missing_prefix_returns_an_empty_page() {
    String prefix = uniquePrefix("it/list-missing");

    ObjectListPage page = adapter.list(prefix, null, 10);

    assertThat(page.items()).isEmpty();
    assertThat(page.hasMore()).isFalse();
    assertThat(page.nextCursor()).isNull();
  }

  @Test
  @DisplayName("list rejects a blank prefix before hitting the provider")
  void list_rejects_a_blank_prefix_before_hitting_the_provider() {
    assertThatThrownBy(() -> adapter.list("   ", null, 10))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_KEY));
  }

  @Test
  @DisplayName("list rejects a traversal prefix before hitting the provider")
  void list_rejects_a_traversal_prefix_before_hitting_the_provider() {
    assertThatThrownBy(() -> adapter.list("../traversal/", null, 10))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_KEY));
  }

  @Test
  @DisplayName("list rejects an out-of-range limit before hitting the provider")
  void list_rejects_an_out_of_range_limit_before_hitting_the_provider() {
    assertThatThrownBy(() -> adapter.list("it/list/", null, 0))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_REQUEST));
  }

  @Test
  @DisplayName("list rejects a blank cursor before hitting the provider")
  void list_rejects_a_blank_cursor_before_hitting_the_provider() {
    assertThatThrownBy(() -> adapter.list("it/list/", "   ", 10))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_REQUEST));
  }

  // -------------------------------------------------------------------------------------------
  // The delete path (S07-06E) — idempotent removal
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("delete removes a stored object and is idempotent on repeat")
  void delete_removes_a_stored_object_and_is_idempotent() {
    byte[] bytes = "the delete object body — S07-06E integration".getBytes();
    String key = uniqueKey("it/delete");

    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(bytes),
            "application/octet-stream",
            (long) bytes.length,
            sha256(bytes),
            Map.of()));

    assertThat(adapter.delete(key)).isEqualTo(DeleteResult.DELETED);
    // The object is gone — head confirms it.
    assertThat(adapter.head(key)).isEmpty();
    // The second delete is an idempotent success — not a failure.
    assertThat(adapter.delete(key)).isEqualTo(DeleteResult.ALREADY_ABSENT);
  }

  @Test
  @DisplayName("delete on a missing object returns already-absent")
  void delete_on_a_missing_object_returns_already_absent() {
    String key = uniqueKey("it/delete-missing");

    assertThat(adapter.delete(key)).isEqualTo(DeleteResult.ALREADY_ABSENT);
  }

  @Test
  @DisplayName("delete on an empty object removes it")
  void delete_on_an_empty_object_removes_it() {
    String key = uniqueKey("it/delete-empty");

    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(new byte[0]),
            "application/octet-stream",
            0L,
            sha256(new byte[0]),
            Map.of()));

    assertThat(adapter.delete(key)).isEqualTo(DeleteResult.DELETED);
    assertThat(adapter.head(key)).isEmpty();
  }

  @Test
  @DisplayName("delete rejects a blank key before hitting the provider")
  void delete_rejects_a_blank_key_before_hitting_the_provider() {
    assertThatThrownBy(() -> adapter.delete("   "))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_KEY));
  }

  @Test
  @DisplayName("delete rejects a traversal key before hitting the provider")
  void delete_rejects_a_traversal_key_before_hitting_the_provider() {
    assertThatThrownBy(() -> adapter.delete("../traversal.bin"))
        .isInstanceOf(ObjectStorageException.class)
        .satisfies(
            e ->
                assertThat(((ObjectStorageException) e).code())
                    .isEqualTo(ObjectStorageErrorCode.INVALID_KEY));
  }

  // -------------------------------------------------------------------------------------------
  // S07-06H — the §9-equivalent suite against the real Garage fixture
  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName("a different-content re-put replaces the object — one logical object, new bytes")
  void different_content_re_put_replaces_the_object() throws Exception {
    byte[] first = "replacing object — first content".getBytes();
    byte[] second = "replacement content — different bytes entirely".getBytes();
    String key = uniqueKey("it/replace");

    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(first),
            "application/octet-stream",
            (long) first.length,
            sha256(first),
            Map.of()));

    ObjectReference replaced =
        adapter.put(
            new CreateObjectRequest(
                key,
                new ByteArrayInputStream(second),
                "application/octet-stream",
                (long) second.length,
                sha256(second),
                Map.of()));

    assertThat(replaced.size()).isEqualTo(second.length);
    assertThat(replaced.sha256()).isEqualTo(sha256(second));

    ObjectMetadata metadata = adapter.head(key).orElseThrow();
    assertThat(metadata.size()).isEqualTo(second.length);
    assertThat(metadata.sha256()).isEqualTo(sha256(second));

    try (OpenedObject opened = adapter.get(key)) {
      assertThat(readAll(opened.stream())).isEqualTo(second);
    }

    HeadObjectResponse head = head(key);
    assertThat(head.contentLength()).isEqualTo(second.length);
  }

  @Test
  @DisplayName("put releases the caller's incoming stream on success")
  void put_releases_the_incoming_stream_on_success() {
    byte[] bytes = "owned-by-adapter".getBytes();
    String key = uniqueKey("it/ownership-put-success");
    boolean[] closed = {false};
    InputStream observable =
        new InputStream() {
          private final ByteArrayInputStream delegate = new ByteArrayInputStream(bytes);

          @Override
          public int read() throws IOException {
            return delegate.read();
          }

          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            return delegate.read(b, off, len);
          }

          @Override
          public void close() throws IOException {
            closed[0] = true;
            delegate.close();
          }
        };

    adapter.put(
        new CreateObjectRequest(
            key,
            observable,
            "application/octet-stream",
            (long) bytes.length,
            sha256(bytes),
            Map.of()));

    assertThat(closed[0]).as("the adapter must release the caller's stream on success").isTrue();
  }

  @Test
  @DisplayName("put releases the caller's incoming stream even when the stream fails midway")
  void put_releases_the_incoming_stream_on_failure() {
    byte[] bytes = new byte[200 * 1024]; // larger than one bounded read window
    String key = uniqueKey("it/ownership-put-failure");
    boolean[] closed = {false};
    int[] position = {0};
    InputStream observable =
        new InputStream() {
          @Override
          public int read() throws IOException {
            return -1;
          }

          @Override
          public int read(byte[] b, int off, int len) throws IOException {
            if (position[0] < bytes.length) {
              int n = Math.min(len, bytes.length - position[0]);
              System.arraycopy(bytes, position[0], b, off, n);
              position[0] += n;
              return n;
            }
            throw new IOException("stream broke midway");
          }

          @Override
          public void close() throws IOException {
            closed[0] = true;
          }
        };

    assertThatThrownBy(
            () ->
                adapter.put(
                    new CreateObjectRequest(
                        key,
                        observable,
                        "application/octet-stream",
                        (long) bytes.length,
                        null,
                        Map.of())))
        .isInstanceOf(ObjectStorageException.class);

    assertThat(closed[0]).as("the adapter must release the caller's stream on failure").isTrue();
  }

  @Test
  @DisplayName("the returned stream is released when the caller closes the object")
  void get_releases_the_returned_stream_on_close() throws Exception {
    byte[] bytes = "stream-release body".getBytes();
    String key = uniqueKey("it/ownership-get");
    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(bytes),
            "application/octet-stream",
            (long) bytes.length,
            sha256(bytes),
            Map.of()));

    OpenedObject opened = adapter.get(key);
    InputStream stream = opened.stream();
    assertThat(stream.read()).isNotEqualTo(-1);

    opened.close();
    assertThatThrownBy(opened::stream).isInstanceOf(IllegalStateException.class);
    // Closing twice is idempotent — never a failure.
    opened.close();
  }

  @Test
  @DisplayName("invalid credentials are rejected as ACCESS_DENIED and leak nothing")
  void invalid_credentials_are_rejected_without_leaking_the_canary() {
    String badKey = "invalid-access-key-0123456789";
    String key = uniqueKey("it/invalid-credentials");
    byte[] bytes = "invalid credential object".getBytes();
    adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(bytes),
            "application/octet-stream",
            (long) bytes.length,
            sha256(bytes),
            Map.of()));

    S3Client badClient =
        S3Client.builder()
            .endpointOverride(URI.create(endpoint))
            .region(Region.of("garage"))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .credentialsProvider(
                StaticCredentialsProvider.create(AwsBasicCredentials.create(badKey, CANARY_SECRET)))
            .httpClientBuilder(
                Apache5HttpClient.builder()
                    .connectionTimeout(Duration.ofSeconds(5))
                    .socketTimeout(Duration.ofSeconds(30)))
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .build();
    try {
      GarageS3Adapter badAdapter = new GarageS3Adapter(badClient, BUCKET);

      assertThatThrownBy(() -> badAdapter.head(key))
          .isInstanceOf(ObjectStorageException.class)
          .satisfies(
              e -> {
                ObjectStorageException ise = (ObjectStorageException) e;
                assertThat(ise.code()).isEqualTo(ObjectStorageErrorCode.ACCESS_DENIED);
                assertThat(ise.getMessage()).doesNotContain(CANARY_SECRET);
                assertThat(ise.getMessage()).doesNotContain(badKey);
                assertThat(ise.toString()).doesNotContain(CANARY_SECRET);
              });

      assertThatThrownBy(
              () ->
                  badAdapter.put(
                      new CreateObjectRequest(
                          uniqueKey("it/invalid-credentials-put"),
                          new ByteArrayInputStream(bytes),
                          "application/octet-stream",
                          (long) bytes.length,
                          sha256(bytes),
                          Map.of())))
          .isInstanceOf(ObjectStorageException.class)
          .satisfies(
              e -> {
                ObjectStorageException ise = (ObjectStorageException) e;
                assertThat(ise.code()).isEqualTo(ObjectStorageErrorCode.ACCESS_DENIED);
                assertThat(ise.getMessage()).doesNotContain(CANARY_SECRET);
              });
    } finally {
      badClient.close();
    }
  }

  @Test
  @DisplayName("a network timeout is classified as transient (UNAVAILABLE or TIMEOUT)")
  void a_network_timeout_is_classified_as_transient() throws IOException {
    try (StallServer stall = new StallServer()) {
      S3Client timeoutClient =
          S3Client.builder()
              .endpointOverride(URI.create("http://127.0.0.1:" + stall.port()))
              .region(Region.of("garage"))
              .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
              .credentialsProvider(
                  StaticCredentialsProvider.create(
                      AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
              .httpClientBuilder(
                  Apache5HttpClient.builder()
                      .connectionTimeout(Duration.ofSeconds(5))
                      .socketTimeout(Duration.ofSeconds(2)))
              .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
              .overrideConfiguration(
                  ClientOverrideConfiguration.builder()
                      .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())
                      .build())
              .build();
      try {
        GarageS3Adapter timeoutAdapter = new GarageS3Adapter(timeoutClient, BUCKET);
        String key = uniqueKey("it/timeout");

        assertThatThrownBy(() -> timeoutAdapter.head(key))
            .isInstanceOf(ObjectStorageException.class)
            .satisfies(
                e -> {
                  ObjectStorageException ise = (ObjectStorageException) e;
                  assertThat(ise.code())
                      .satisfies(
                          c ->
                              assertThat(
                                      c == ObjectStorageErrorCode.UNAVAILABLE
                                          || c == ObjectStorageErrorCode.TIMEOUT)
                                  .as("a stalled endpoint is a transient failure, never terminal")
                                  .isTrue());
                  assertThat(ise.code().retryable()).isTrue();
                  assertThat(ise.getMessage()).doesNotContain(key);
                });
      } finally {
        timeoutClient.close();
      }
    }
  }

  @Test
  @DisplayName("an unreachable endpoint is classified as transient, never terminal")
  void an_unreachable_endpoint_is_classified_as_transient() throws IOException {
    int port;
    try (ServerSocket probe = new ServerSocket(0)) {
      port = probe.getLocalPort();
    }
    S3Client deadClient =
        S3Client.builder()
            .endpointOverride(URI.create("http://127.0.0.1:" + port))
            .region(Region.of("garage"))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
            .httpClientBuilder(
                Apache5HttpClient.builder()
                    .connectionTimeout(Duration.ofSeconds(2))
                    .socketTimeout(Duration.ofSeconds(2)))
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .overrideConfiguration(
                ClientOverrideConfiguration.builder()
                    .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())
                    .build())
            .build();
    try {
      GarageS3Adapter deadAdapter = new GarageS3Adapter(deadClient, BUCKET);

      assertThatThrownBy(() -> deadAdapter.head(uniqueKey("it/unreachable")))
          .isInstanceOf(ObjectStorageException.class)
          .satisfies(
              e -> {
                ObjectStorageException ise = (ObjectStorageException) e;
                assertThat(ise.code().retryable()).isTrue();
                assertThat(ise.code())
                    .satisfies(
                        c ->
                            assertThat(
                                    c == ObjectStorageErrorCode.UNAVAILABLE
                                        || c == ObjectStorageErrorCode.TIMEOUT)
                                .as("an unreachable endpoint is transient, never terminal")
                                .isTrue());
              });
    } finally {
      deadClient.close();
    }
  }

  /**
   * A minimal local TCP server that accepts connections and never answers — the honest stand-in for
   * a network that stalls mid-request. The SDK's socket timeout fires deterministically.
   */
  private static final class StallServer implements AutoCloseable {

    private final ServerSocket server;
    private final List<Socket> sockets =
        java.util.Collections.synchronizedList(new ArrayList<Socket>());
    private final Thread acceptor;
    private volatile boolean running = true;

    StallServer() throws IOException {
      server = new ServerSocket();
      server.setReuseAddress(true);
      server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
      acceptor =
          new Thread(
              () -> {
                while (running) {
                  try {
                    sockets.add(server.accept());
                  } catch (IOException acceptFailure) {
                    break;
                  }
                }
              },
              "stall-server-acceptor");
      acceptor.setDaemon(true);
      acceptor.start();
    }

    int port() {
      return server.getLocalPort();
    }

    @Override
    public void close() {
      running = false;
      for (Socket socket : new ArrayList<>(sockets)) {
        try {
          socket.close();
        } catch (IOException ignored) {
          // best effort
        }
      }
      try {
        server.close();
      } catch (IOException ignored) {
        // best effort
      }
      acceptor.interrupt();
    }
  }
}
