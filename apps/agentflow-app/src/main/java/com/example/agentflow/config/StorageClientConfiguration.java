package com.example.agentflow.config;

import com.example.agentflow.config.props.StorageProps;
import com.example.agentflow.storage.ObjectStoragePort;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

/**
 * Singleton S3 client wiring for the opt-in storage profile/role (S07-06A, ADR-013, ADR-024,
 * S10-02G).
 *
 * <p>The {@link S3Client} bean exists only when {@code agentflow.storage.enabled=true}; otherwise
 * no client is created and the app boots and passes readiness with no endpoint and no credentials —
 * the same opt-in shape as RedisProps ({@code S12-16}). The endpoint and the bounded transport
 * settings come from the validated typed config ({@code agentflow.storage.*}), which is the only
 * storage-typed state this bean reads. The access key and secret key are read from the environment
 * ({@code AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY} / {@code AGENTFLOW_OBJECT_STORAGE_SECRET_KEY}) and
 * never from configuration or source (invariant 8) — this class has no credential fields, the typed
 * config has no credential fields, and neither is logged.
 *
 * <p>The clients are Spring singletons — the application never creates a client per request (the
 * S07-06A acceptance):
 *
 * <p>Two singleton clients exist when the profile is enabled:
 *
 * <ul>
 *   <li>the <b>shared client</b> ({@link #s3Client}) — every non-streaming operation ({@code get},
 *       {@code head}, {@code list}, {@code delete}) — bounded by {@code max-retry-attempts} (the
 *       typed config, default 3); and
 *   <li>the <b>streaming-put client</b> ({@link #putS3Client}) — exactly one attempt, for the
 *       streaming {@code put} only: the caller's non-re-readable {@code InputStream} cannot be
 *       re-sent by the SDK (the contract forbids heap-buffering it), so the bounded retry belongs
 *       to the caller (the document upload path owns the bounded backoff with a fresh stream). The
 *       adapter issues exactly one request per streaming put and never swallows the typed failure.
 * </ul>
 *
 * <p>Both clients carry the bounded transport settings:
 *
 * <ul>
 *   <li><b>connection / request timeouts</b> — {@code connection-timeout-seconds} / {@code
 *       request-timeout-seconds} bound a connection establishment and a single object request, so
 *       the client can never hang a thread indefinitely;
 *   <li><b>path-style addressing</b> — the Garage default ({@code path-style-addressing: true});
 *   <li><b>credentials</b> — static, read from the environment; no default and no placeholder.
 * </ul>
 *
 * <p>Missing required values fail startup with a clear message that names the offending setting —
 * only for the enabled storage profile/role. Both clients are {@link AutoCloseable} and are shut
 * down through Spring's bean destruction, never via a manual {@code close()}.
 */
@Configuration
@ConditionalOnProperty(prefix = "agentflow.storage", name = "enabled", havingValue = "true")
public class StorageClientConfiguration {

  private static final Logger log = LoggerFactory.getLogger(StorageClientConfiguration.class);

  private static final String ACCESS_KEY_ENV = "AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY";
  private static final String SECRET_KEY_ENV = "AGENTFLOW_OBJECT_STORAGE_SECRET_KEY";

  /**
   * Build the singleton {@link S3Client} from the validated typed config and the environment.
   *
   * @param properties the validated {@code agentflow.storage.*} typed config
   * @param env the environment, from which the access key and secret key are read
   * @return the singleton client wired with the bounded transport settings
   * @throws IllegalStateException when the endpoint or either credential is missing — each failure
   *     names the offending setting
   */
  @Bean(destroyMethod = "close")
  public S3Client s3Client(AgentFlowProperties properties, Environment env) {
    StorageProps storage = properties.getStorage();

    String endpoint = requireEndpoint(storage);
    String accessKey = requireCredential(env, ACCESS_KEY_ENV);
    String secretKey = requireCredential(env, SECRET_KEY_ENV);

    // Bounded retry for the non-streaming operations.
    S3Client client =
        buildClient(
            storage, endpoint, accessKey, secretKey, (int) storage.getMaxRetryAttempts() + 1);

    log.info(
        "agentflow.storage: S3 client created (endpoint={}, bucket={}, region={}, path-style={}, "
            + "connection-timeout={}s, request-timeout={}s, max-retries={})",
        sanitizedEndpoint(endpoint),
        storage.getBucket(),
        storage.getRegion(),
        storage.isPathStyleAddressing(),
        storage.getConnectionTimeoutSeconds(),
        storage.getRequestTimeoutSeconds(),
        storage.getMaxRetryAttempts());

    return client;
  }

  /**
   * The single-attempt streaming-PUT client (S10-02G). The {@link ObjectStoragePort} {@code put}
   * path sends a caller-owned, non-re-readable {@code InputStream} to the SDK; the SDK's retry loop
   * cannot re-read it (the contract forbids heap-buffering the stream), so a retried put would
   * re-send an empty body and report a terminal failure for a transient condition. The streaming
   * {@code put} is therefore wired to a client that issues exactly one attempt — the bounded retry
   * belongs to the caller (the document upload path owns the bounded backoff with a fresh stream).
   * The shared {@link #s3Client} stays the client for every non-streaming operation, which the SDK
   * retries safely.
   *
   * @return the singleton client used solely for the streaming {@code put}
   */
  @Bean(destroyMethod = "close")
  public S3Client putS3Client(AgentFlowProperties properties, Environment env) {
    StorageProps storage = properties.getStorage();

    String endpoint = requireEndpoint(storage);
    String accessKey = requireCredential(env, ACCESS_KEY_ENV);
    String secretKey = requireCredential(env, SECRET_KEY_ENV);

    S3Client client = buildClient(storage, endpoint, accessKey, secretKey, 1);

    log.info(
        "agentflow.storage: streaming-put S3 client created (endpoint={}, bucket={}, region={}, "
            + "connection-timeout={}s, request-timeout={}s, max-attempts=1)",
        sanitizedEndpoint(endpoint),
        storage.getBucket(),
        storage.getRegion(),
        storage.getConnectionTimeoutSeconds(),
        storage.getRequestTimeoutSeconds());

    return client;
  }

  private static String requireEndpoint(StorageProps storage) {
    String endpoint = storage.getEndpoint();
    if (endpoint == null || endpoint.isBlank()) {
      throw new IllegalStateException(
          "agentflow.storage.endpoint is required when agentflow.storage.enabled=true "
              + "(supply AGENTFLOW_OBJECT_STORAGE_ENDPOINT or agentflow.storage.endpoint) — the endpoint is "
              + "environment-specific and is never a hardcoded default");
    }
    return endpoint;
  }

  private static String requireCredential(Environment env, String name) {
    String value = env.getProperty(name);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException(
          name
              + " is required when agentflow.storage.enabled=true — "
              + "credentials are read from the environment, never from configuration or source");
    }
    return value;
  }

  /**
   * Build one bounded client from the validated {@link Storage} settings, the endpoint and the
   * credentials (S07-06A, S15-25).
   *
   * <p>Public so the operational entry points (the storage smoke runner, S15-25) construct exactly
   * the same bounded clients the app wires — the same endpoint, region, path-style, timeouts,
   * checksum mode and retry budget — with no second, drifting copy of the builder. The retry budget
   * is the same shape as the bean wiring: the shared client gets {@code maxRetryAttempts + 1}
   * attempts, the single-attempt streaming-put client gets {@code 1}.
   *
   * @param storage the validated {@code agentflow.storage.*} typed config (region, path-style,
   *     timeouts)
   * @param endpoint the endpoint to override (never null/blank — the caller enforces it)
   * @param accessKey the runtime access key (never logged)
   * @param secretKey the runtime secret key (never logged)
   * @param maxAttempts the maximum number of total attempts (1 = a fully disabled retry policy, one
   *     attempt per operation)
   * @return the bounded client
   */
  public static S3Client buildClient(
      StorageProps storage, String endpoint, String accessKey, String secretKey, int maxAttempts) {
    return S3Client.builder()
        .endpointOverride(URI.create(endpoint))
        .region(Region.of(storage.getRegion()))
        .serviceConfiguration(
            S3Configuration.builder()
                .pathStyleAccessEnabled(storage.isPathStyleAddressing())
                .build())
        .credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
        .httpClientBuilder(
            Apache5HttpClient.builder()
                .connectionTimeout(Duration.ofSeconds(storage.getConnectionTimeoutSeconds()))
                .socketTimeout(Duration.ofSeconds(storage.getRequestTimeoutSeconds())))
        // Garage rejects the SDK's default trailing-checksum chunked body
        // (requestChecksumCalculation
        // DEFAULT since ~2.27) with "Invalid payload signature". Only send a checksum when the
        // operation explicitly requires one — the object's own checksum is computed and carried
        // by the adapter as the `checksum-sha256` object metadata, independent of the wire
        // encoding.
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .overrideConfiguration(
            ClientOverrideConfiguration.builder()
                // The retry strategy API configures the maximum number of total attempts, so a
                // value of 1 is a fully disabled retry policy — one attempt per operation — which
                // is the honest budget for the streaming put (see the class javadoc).
                .retryStrategy(StandardRetryStrategy.builder().maxAttempts(maxAttempts).build())
                .build())
        .build();
  }

  /**
   * Strip any user-info from the endpoint before it is logged, so a credential smuggled into the
   * URL's {@code userinfo} component can never appear in a log line. Never place the credentials
   * here — they are read from the environment and never logged.
   */
  private static String sanitizedEndpoint(String endpoint) {
    try {
      URI uri = new URI(endpoint);
      String scheme = uri.getScheme();
      String host = uri.getHost();
      int port = uri.getPort();
      String path = uri.getPath();
      return (scheme == null ? "" : scheme + "://")
          + (host == null ? "<unparseable>" : host + (port >= 0 ? ":" + port : ""))
          + (path == null ? "" : path);
    } catch (URISyntaxException exception) {
      return "<unparseable endpoint>";
    }
  }
}
