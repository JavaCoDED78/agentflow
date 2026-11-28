package com.example.agentflow.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;

/**
 * Unit tests for {@link StorageHealthIndicator} (S07-06I).
 *
 * <p>These exercise the indicator's decision logic directly against a mocked {@link S3Client}, so
 * they run without a storage server: the reachable path (a bounded list request succeeds → {@link
 * Status#UP}) and the unreachable path (the list request fails → {@link Status#DOWN}). The bounded
 * call is also pinned — the probe is exactly one list request with {@code maxKeys=1}, no prefix and
 * no content read, so an outage is observable without ever scanning tenant data.
 */
class StorageHealthIndicatorTest {

  private static final String BUCKET = "agentflow-test";

  private final S3Client s3Client = mock(S3Client.class);

  private StorageHealthIndicator indicator() {
    return new StorageHealthIndicator(s3Client, BUCKET);
  }

  @Test
  void a_reachable_storage_reports_UP_with_a_fixed_safe_message() {
    when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenReturn(ListObjectsV2Response.builder().build());

    var health = indicator().health();

    assertThat(health.getStatus()).isEqualTo(Status.UP);
    assertThat(health.getDetails().get("message")).isEqualTo("object-storage reachable");
  }

  @Test
  void an_unreachable_storage_reports_DOWN_with_the_same_fixed_safe_message() {
    when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenThrow(new RuntimeException("connection refused: http://garage.test:3900"));

    var health = indicator().health();

    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    assertThat(health.getDetails().get("message")).isEqualTo("object-storage unavailable");
    // The endpoint, the bucket and the provider exception never leak into the details.
    assertThat(health.getDetails().toString())
        .doesNotContain("garage.test")
        .doesNotContain(BUCKET)
        .doesNotContain("connection refused");
  }

  @Test
  void the_probe_is_a_bounded_single_key_list_with_no_prefix() {
    when(s3Client.listObjectsV2(any(ListObjectsV2Request.class)))
        .thenReturn(ListObjectsV2Response.builder().build());

    indicator().health();

    org.mockito.ArgumentCaptor<ListObjectsV2Request> captor =
        org.mockito.ArgumentCaptor.forClass(ListObjectsV2Request.class);
    verify(s3Client).listObjectsV2(captor.capture());
    assertThat(captor.getValue().bucket()).isEqualTo(BUCKET);
    assertThat(captor.getValue().maxKeys()).isEqualTo(1);
    assertThat(captor.getValue().prefix()).isNull();
    assertThat(captor.getValue().continuationToken()).isNull();
  }

  @Test
  void a_blank_bucket_fails_construction_with_a_clear_message() {
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> new StorageHealthIndicator(s3Client, "   "))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("agentflow.storage.bucket");
  }

  @Test
  void a_real_client_pointing_at_an_unreachable_endpoint_reports_DOWN() {
    // The integration-style path: a real S3Client carrying the same bounded transport settings as
    // the opt-in storage profile/role, pointed at a closed loopback port. The request is refused
    // immediately (no timeout), which is exactly the outage shape the health probe exists to catch.
    S3Client deadClient =
        S3Client.builder()
            .endpointOverride(java.net.URI.create("http://127.0.0.1:1"))
            .region(Region.of("garage"))
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create("stand-in-access-key", "stand-in-secret-key")))
            .build();

    StorageHealthIndicator deadIndicator = new StorageHealthIndicator(deadClient, BUCKET);
    var health = deadIndicator.health();

    assertThat(health.getStatus()).isEqualTo(Status.DOWN);
    deadClient.close();
  }
}
