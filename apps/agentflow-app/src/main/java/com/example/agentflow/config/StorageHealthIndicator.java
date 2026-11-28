package com.example.agentflow.config;

import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;

/**
 * Storage health indicator (S07-06I, {@link
 * org.springframework.boot.health.contributor.HealthIndicator}).
 *
 * <p>Probes the Garage endpoint through the shared {@link S3Client} with a single bounded list
 * request (a {@code maxKeys=1} headless probe against the configured bucket) — no content, no keys,
 * no prefix scan. The probe is fail-fast and bounded by the client's connect/request timeouts; a
 * failure reports {@link Health.Status#DOWN} so an operator watching {@code /health} sees it, while
 * the availability probes (readiness/liveness) stay green: the indicator lives in a non-critical
 * health group ({@code storage}) and is deliberately NOT part of the default probes. Garage is a
 * storage dependency, not the source of truth (PostgreSQL is, {@code ADR-013}/{@code ADR-024}), so
 * an unavailable storage can never drop the pod or reroute traffic.
 *
 * <p>The check is deliberately <em>not</em> a content read: it never fetches an object, never lists
 * user content, never opens a stream — only the bounded liveness question "is the endpoint
 * reachable and authorizing". The details are fixed safe strings — the endpoint, the bucket and the
 * request id never appear, and the exception class never leaks; only the bounded up/down outcome
 * does.
 */
public class StorageHealthIndicator extends AbstractHealthIndicator {

  private final S3Client s3Client;
  private final String bucket;

  /**
   * Create the indicator over the shared, opt-in S3 client.
   *
   * @param s3Client the shared client the adapter is built from (never per-request)
   * @param bucket the configured bucket the probe targets ({@code agentflow.storage.bucket})
   */
  public StorageHealthIndicator(S3Client s3Client, String bucket) {
    this.s3Client = s3Client;
    if (bucket == null || bucket.isBlank()) {
      throw new IllegalArgumentException(
          "agentflow.storage.bucket must not be blank — the storage health indicator needs the configured bucket");
    }
    this.bucket = bucket;
  }

  @Override
  protected void doHealthCheck(Health.Builder builder) {
    try {
      // Bounded, content-free liveness probe: one list request, one key at most, no prefix.
      // It does NOT read object content, does NOT open a stream, and never lists user data.
      s3Client.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).maxKeys(1).build());
      builder.up().withDetail("message", "object-storage reachable");
    } catch (Exception ignored) {
      // Bounded down: a fixed safe message, never the endpoint / bucket / request id / exception
      // class. The SDK's default exception payloads carry internals; we do not echo them.
      builder.down().withDetail("message", "object-storage unavailable");
    }
  }
}
