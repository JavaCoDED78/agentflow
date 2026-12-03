package com.example.agentflow.tooling;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.StorageClientConfiguration;
import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.OpenedObject;
import com.example.agentflow.storage.adapter.GarageS3Adapter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Entry point for the Kubernetes storage smoke test (S15-25, ADR-024).
 *
 * <p>Drives the exact same {@link GarageS3Adapter} the application uses — the same bounded clients
 * (the same endpoint, region, path-style addressing, timeouts, checksum mode and retry budget), the
 * same adapter class, the same typed storage config — against the in-cluster Garage, and verifies
 * the full {@code put → head → get → delete} lifecycle of a deterministic test object. It runs as a
 * one-shot inside a storage-role pod ({@code kubectl exec}), never a second implementation stack:
 * the smoke is the same code path the app exercises, which is the point of the test.
 *
 * <p>The contract is fixed and deliberately small — a bounded, one-shot, non-Spring main that never
 * boots the application:
 *
 * <ul>
 *   <li>{@code verify} (default) — a fresh, timestamped test key; put the fixed payload (declared
 *       length + checksum), {@code head} (size + checksum match), {@code get} (bytes + checksum
 *       match), {@code delete} (DELETED), {@code head} again (absent), then exit. A failure at any
 *       step is reported with the step and the typed error code — never the payload, the key list
 *       content or any credential — and the object is best-effort cleaned up.
 *   <li>{@code put <key>} — put the fixed payload under an explicit key and KEEP it (for the
 *       restart-persistence probe — the final object is deleted by the operator).
 *   <li>{@code get <key>} — read the named object and verify the bytes + declared checksum.
 *   <li>{@code delete <key>} — idempotently delete the named object.
 * </ul>
 *
 * <p>Exit codes: {@code 0} — the mode passed; {@code 1} — a mode failed (the step and the typed
 * error code are printed); {@code 2} — a usage or configuration error (the missing setting or the
 * bad argument is named). No credentials are ever printed: the only output is the bounded step line
 * ({@code STEP}/{@code RESULT}) plus, for the persistence probe, the key and its checksum. The
 * payload is a fixed, letter-only fixture — no digit-heavy runs — so it is a stable, redactable
 * fixture that can never look like a credential.
 */
public final class StorageSmokeRunner {

  /**
   * Fixed, deterministic smoke payload — letter-only, no digit-heavy runs (a redactable fixture).
   */
  private static final String PAYLOAD = "agentflow storage smoke payload";

  private static final int CHUNK_SIZE = 64 * 1024;

  private static final String ACCESS_KEY_ENV = "AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY";
  private static final String SECRET_KEY_ENV = "AGENTFLOW_OBJECT_STORAGE_SECRET_KEY";
  private static final String ENDPOINT_ENV = "AGENTFLOW_OBJECT_STORAGE_ENDPOINT";
  private static final String BUCKET_ENV = "AGENTFLOW_OBJECT_STORAGE_BUCKET";
  private static final String REGION_ENV = "AGENTFLOW_OBJECT_STORAGE_REGION";

  private StorageSmokeRunner() {}

  public static void main(String[] args) {
    int code;
    try {
      code = run(args);
    } catch (IllegalArgumentException exception) {
      System.err.println("SMOKE-FAIL usage: " + exception.getMessage());
      code = 2;
    } catch (ObjectStorageException exception) {
      System.err.println("SMOKE-FAIL step=unhandled code=" + exception.code());
      code = 1;
    } catch (Throwable throwable) {
      System.err.println("SMOKE-FAIL step=unhandled code=" + throwable.getClass().getSimpleName());
      code = 1;
    }
    if (code != 0) {
      System.exit(code);
    }
  }

  private static int run(String[] args) throws Exception {
    String mode = (args == null || args.length == 0) ? "verify" : args[0];
    if (!mode.equals("verify")
        && !mode.equals("put")
        && !mode.equals("get")
        && !mode.equals("delete")) {
      throw new IllegalArgumentException(
          "unknown mode '" + mode + "' (expected verify|put|get|delete)");
    }
    String key = null;
    if (mode.equals("verify")) {
      if (args.length != 0 && args.length != 1) {
        throw new IllegalArgumentException("verify takes zero arguments or the mode word 'verify'");
      }
      key =
          "smoke/verify-"
              + Instant.now().toEpochMilli()
              + "-"
              + new Random().nextLong(0x100000000L)
              + ".txt";
    } else {
      if (args.length != 2) {
        throw new IllegalArgumentException("mode '" + mode + "' takes exactly one argument: <key>");
      }
      key = args[1];
      if (key == null || key.isBlank()) {
        throw new IllegalArgumentException("<key> must not be blank");
      }
    }

    AgentFlowProperties.Storage storage = new AgentFlowProperties.Storage();
    storage.setEnabled(true);
    storage.setEndpoint(endpointEnv());
    storage.setBucket(bucketEnv());
    storage.setRegion(regionEnv());
    storage.setPathStyleAddressing(true);

    String endpoint = storage.getEndpoint();
    if (endpoint == null || endpoint.isBlank()) {
      System.err.println("SMOKE-FAIL config: missing " + ENDPOINT_ENV);
      return 2;
    }
    String accessKey = credentialEnv(ACCESS_KEY_ENV);
    String secretKey = credentialEnv(SECRET_KEY_ENV);
    if (accessKey == null) {
      System.err.println("SMOKE-FAIL config: missing " + ACCESS_KEY_ENV);
      return 2;
    }
    if (secretKey == null) {
      System.err.println("SMOKE-FAIL config: missing " + SECRET_KEY_ENV);
      return 2;
    }

    // The exact same bounded clients the app wires — one shared (bounded retry) and one
    // single-attempt streaming-put client. The timeouts/retries match the app's effective
    // kubernetes config (the typed-config defaults — the kubernetes profile pins neither).
    S3Client shared =
        StorageClientConfiguration.buildClient(
            storage, endpoint, accessKey, secretKey, (int) storage.getMaxRetryAttempts() + 1);
    S3Client put =
        StorageClientConfiguration.buildClient(storage, endpoint, accessKey, secretKey, 1);
    GarageS3Adapter adapter = new GarageS3Adapter(shared, put, storage.getBucket());

    try {
      switch (mode) {
        case "verify":
          return verify(adapter, key);
        case "put":
          return put(adapter, key);
        case "get":
          return get(adapter, key);
        case "delete":
          return delete(adapter, key);
      }
      throw new IllegalStateException("unreachable mode " + mode);
    } finally {
      shared.close();
      put.close();
    }
  }

  // -- modes -------------------------------------------------------------------

  private static int verify(GarageS3Adapter adapter, String key) {
    byte[] payload = PAYLOAD.getBytes(StandardCharsets.UTF_8);
    String declaredSha = sha256Hex(payload);
    PrintStep step = new PrintStep("verify", key);
    try {
      ObjectReference reference = putObject(adapter, key, payload, declaredSha);
      step.ok("put", "size=" + reference.size() + " sha256=" + reference.sha256());

      Optional<ObjectMetadata> head = adapter.head(key);
      if (head.isEmpty()) {
        step.fail("head", "MISSING");
        return cleanupAndExit(adapter, key, 1);
      }
      ObjectMetadata metadata = head.get();
      if (metadata.size() != payload.length || !metadata.sha256().equals(declaredSha)) {
        step.fail("head", "MISMATCH");
        return cleanupAndExit(adapter, key, 1);
      }
      step.ok("head", "size=" + metadata.size() + " sha256=" + metadata.sha256());

      try (OpenedObject opened = adapter.get(key)) {
        byte[] read = readBounded(opened.stream());
        if (!Arrays.equals(read, payload)) {
          step.fail("get", "BYTES_MISMATCH");
          return cleanupAndExit(adapter, key, 1);
        }
        if (!sha256Hex(read).equals(declaredSha)) {
          step.fail("get", "SHA256_MISMATCH");
          return cleanupAndExit(adapter, key, 1);
        }
        step.ok("get", "bytes=" + read.length + " sha256=" + sha256Hex(read));
      }

      DeleteResult result = adapter.delete(key);
      if (result != DeleteResult.DELETED) {
        step.fail("delete", "RESULT=" + result);
        return cleanupAndExit(adapter, key, 1);
      }
      step.ok("delete", "result=" + result);

      Optional<ObjectMetadata> absent = adapter.head(key);
      if (absent.isPresent()) {
        step.fail("delete", "STILL_PRESENT");
        return cleanupAndExit(adapter, key, 1);
      }
      step.ok("delete-verify", "absent");
      System.err.println("SMOKE-OK verify key=" + key);
      return 0;
    } catch (ObjectStorageException exception) {
      step.fail("unhandled", "code=" + exception.code());
      return cleanupAndExit(adapter, key, 1);
    } catch (IOException | UncheckedIOException exception) {
      step.fail("unhandled", "io=" + exception.getClass().getSimpleName());
      return cleanupAndExit(adapter, key, 1);
    }
  }

  private static int put(GarageS3Adapter adapter, String key) throws Exception {
    byte[] payload = PAYLOAD.getBytes(StandardCharsets.UTF_8);
    String declaredSha = sha256Hex(payload);
    try {
      ObjectReference reference = putObject(adapter, key, payload, declaredSha);
      System.err.println(
          "SMOKE-OK put key="
              + key
              + " size="
              + reference.size()
              + " sha256="
              + reference.sha256());
      return 0;
    } catch (ObjectStorageException exception) {
      System.err.println("SMOKE-FAIL put key=" + key + " code=" + exception.code());
      return 1;
    }
  }

  private static int get(GarageS3Adapter adapter, String key) throws Exception {
    byte[] payload = PAYLOAD.getBytes(StandardCharsets.UTF_8);
    String declaredSha = sha256Hex(payload);
    try {
      try (OpenedObject opened = adapter.get(key)) {
        byte[] read = readBounded(opened.stream());
        if (!Arrays.equals(read, payload)) {
          System.err.println("SMOKE-FAIL get key=" + key + " code=BYTES_MISMATCH");
          return 1;
        }
        if (!sha256Hex(read).equals(declaredSha)) {
          System.err.println("SMOKE-FAIL get key=" + key + " code=SHA256_MISMATCH");
          return 1;
        }
        System.err.println(
            "SMOKE-OK get key=" + key + " size=" + read.length + " sha256=" + sha256Hex(read));
        return 0;
      }
    } catch (ObjectStorageException exception) {
      System.err.println("SMOKE-FAIL get key=" + key + " code=" + exception.code());
      return 1;
    }
  }

  private static int delete(GarageS3Adapter adapter, String key) {
    try {
      DeleteResult result = adapter.delete(key);
      System.err.println("SMOKE-OK delete key=" + key + " result=" + result);
      return 0;
    } catch (ObjectStorageException exception) {
      System.err.println("SMOKE-FAIL delete key=" + key + " code=" + exception.code());
      return 1;
    }
  }

  /** Put the fixed payload under {@code key} — the shared put path for the verify mode. */
  private static ObjectReference putObject(
      GarageS3Adapter adapter, String key, byte[] payload, String declaredSha)
      throws ObjectStorageException {
    return adapter.put(
        new CreateObjectRequest(
            key,
            new ByteArrayInputStream(payload),
            "text/plain",
            (long) payload.length,
            declaredSha,
            Map.of()));
  }

  /** Read the caller-owned stream in bounded chunks and report the bytes. */
  private static byte[] readBounded(InputStream stream) throws IOException {
    // Bounded memory: the payload is tiny, but the stream is read in chunks either way —
    // never readAllBytes on an arbitrary object.
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    byte[] chunk = new byte[CHUNK_SIZE];
    int read;
    while ((read = stream.read(chunk)) != -1) {
      out.write(chunk, 0, read);
      if (out.size() > 1024 * 1024) {
        throw new IOException("read more than 1 MiB — smoke payload must stay bounded");
      }
    }
    return out.toByteArray();
  }

  /** Best-effort cleanup of a failed verify — a leftover test object is the only risk. */
  private static int cleanupAndExit(GarageS3Adapter adapter, String key, int code) {
    try {
      adapter.delete(key);
    } catch (Throwable ignored) {
      // The cleanup is best-effort; the failure code is the signal that matters.
    }
    return code;
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(bytes));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  private static String endpointEnv() {
    return trimmedOrNull(System.getenv(ENDPOINT_ENV));
  }

  private static String bucketEnv() {
    String bucket = trimmedOrNull(System.getenv(BUCKET_ENV));
    return bucket == null ? "agentflow" : bucket;
  }

  private static String regionEnv() {
    String region = trimmedOrNull(System.getenv(REGION_ENV));
    return region == null ? "garage" : region;
  }

  private static String credentialEnv(String name) {
    return trimmedOrNull(System.getenv(name));
  }

  private static String trimmedOrNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  /** Bounded step reporter — prints only the step name and a safe, bounded detail. */
  private static final class PrintStep {
    private final String mode;
    private final String key;

    PrintStep(String mode, String key) {
      this.mode = mode;
      this.key = key;
    }

    void ok(String step, String detail) {
      System.err.println("SMOKE-STEP " + mode + " " + step + " OK " + detail);
    }

    void fail(String step, String detail) {
      System.err.println("SMOKE-STEP " + mode + " " + step + " FAIL " + detail);
    }
  }
}
