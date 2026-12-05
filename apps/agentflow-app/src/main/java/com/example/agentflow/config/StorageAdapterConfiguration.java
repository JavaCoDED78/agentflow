package com.example.agentflow.config;

import com.example.agentflow.config.props.StorageProps;
import com.example.agentflow.storage.adapter.GarageS3Adapter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * The Garage object-storage adapter wiring for the opt-in storage profile/role (S07-06C).
 *
 * <p>The {@link GarageS3Adapter} bean exists only when {@code agentflow.storage.enabled=true} — the
 * same condition as the shared {@link S3Client} bean ({@code StorageClientConfiguration}), so the
 * adapter is never created without its clients. The bucket is taken from the validated typed config
 * ({@code agentflow.storage.bucket}, default {@code agentflow}); the adapter is bound to that
 * bucket and never re-chooses it. The adapter owns no lifecycle beyond construction — it holds the
 * shared client, the single-attempt streaming-put client and the bucket — so it is not closed by
 * Spring; both clients are closed through {@code StorageClientConfiguration}'s {@code
 * destroyMethod}.
 *
 * <p>S07-06I wires the bounded storage metering (the {@code agentflow.storage.operation.*} metrics)
 * onto the adapter's shared registry and exposes the {@link StorageHealthIndicator} over the same
 * client, so a down Garage is observable both as a bounded health contributor (the {@code storage}
 * group, deliberately not part of readiness/liveness) and as zero-error latency/error meters. The
 * metering registry is injected through {@code ObjectProvider}: absent in a sliced context or a
 * standby profile, in which case metering is a silent no-op — never a business failure.
 */
@Configuration
@ConditionalOnProperty(prefix = "agentflow.storage", name = "enabled", havingValue = "true")
public class StorageAdapterConfiguration {

  /**
   * Build the adapter from the shared client, the single-attempt streaming-put client and the
   * configured bucket, bound to the shared meter registry (S07-06I).
   *
   * @param s3Client the shared singleton client — every non-streaming operation
   * @param putS3Client the single-attempt streaming-put client — the streaming {@code put} only
   * @param properties the validated {@code agentflow.storage.*} typed config
   * @param meterRegistryProvider the provider of the shared {@link MeterRegistry} the adapter's
   *     meters register on; absent in sliced contexts, in which case metering is a silent no-op
   * @return the adapter bound to its configured bucket
   */
  @Bean
  public GarageS3Adapter garageS3Adapter(
      S3Client s3Client,
      S3Client putS3Client,
      AgentFlowProperties properties,
      ObjectProvider<MeterRegistry> meterRegistryProvider) {
    StorageProps storage = properties.getStorage();
    return new GarageS3Adapter(
        s3Client, putS3Client, storage.getBucket(), meterRegistryProvider.getIfAvailable());
  }

  /**
   * Build the storage health indicator over the shared client (S07-06I). The indicator is a
   * <em>non-critical</em> contributor — it is visible on the bare <code>/health</code> as an
   * operator observation (and, when a profile groups it under its own health group, on that group),
   * and is deliberately excluded from the readiness/liveness probes — those are backed by the
   * process-level availability state (see application.yml) — so an unavailable Garage is never a
   * pod re-routing signal.
   *
   * @param s3Client the shared singleton client
   * @param properties the validated {@code agentflow.storage.*} typed config
   * @return the storage health indicator
   */
  @Bean
  public HealthIndicator storageHealthIndicator(S3Client s3Client, AgentFlowProperties properties) {
    StorageProps storage = properties.getStorage();
    return new StorageHealthIndicator(s3Client, storage.getBucket());
  }
}
