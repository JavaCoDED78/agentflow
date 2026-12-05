package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Object-storage (Garage) connection and access settings (S07-06A, S10-02). Bound from {@code
 * agentflow.storage.*}. This group describes <b>which</b> bucket the document payloads live in,
 * <b>where</b> the S3-compatible API is, the <b>access policy</b>, and the bounded client transport
 * settings consumed by the S3 client (built in {@code S10-03}); payloads are read and written
 * through the app only, never through a public or anonymous URL (see the {@code S10-02}
 * acceptance). The credentials themselves come from the environment ({@code
 * AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY} / {@code AGENTFLOW_OBJECT_STORAGE_SECRET_KEY}), never from
 * configuration or source (invariant 8) — this class has no credential field.
 *
 * <p>The client is <b>opt-in</b>: {@link #isEnabled()} defaults to {@code false}, so the app boots
 * and passes readiness with no endpoint and no credentials; a profile or storage consumer sets it
 * to {@code true} and the {@code agentflow.storage.*} typed config above is the only thing it can
 * bind. The bucket is <b>private</b>: there is no public-access knob in this config — public /
 * anonymous access is not configurable and is never permitted (invariant 8; ADR-024 rule 4).
 * Objects are read and written only through the app, which owns the credentials and re-checks the
 * tenant (invariant 1) on every access; the object-key convention that namespaces every key by
 * {@code tenantId} ({@link com.example.agentflow.knowledgebase.domain.DocumentObjectKey}) is a
 * defence-in-depth on top of that app-layer decision.
 */
@Validated
public record StorageProps(
    /**
     * Whether the S3 client is wired (default {@code false}). When {@code false} no S3 client bean
     * exists and the app boots and passes readiness with no object-storage endpoint and no
     * credentials — the same opt-in shape as Redis (S12-16). A profile or a storage-role consumer
     * sets it to {@code true}; the {@code agentflow.storage.*} typed config below is the only thing
     * it can bind, and the credentials it needs stay in the environment, never here.
     */
    @DefaultValue("false") boolean enabled,

    /**
     * Whether the S3 client uses path-style addressing (default {@code true}). Garage serves
     * path-style SigV4 on {@code :3900}; virtual-hosted style is not the default and can be opted
     * in explicitly. Never hardcoded here beyond the safe default.
     */
    @DefaultValue("true") boolean pathStyleAddressing,

    /**
     * The S3 endpoint (Garage, path-style SigV4). No default in the base profile: the endpoint is
     * environment-specific and is supplied by the local / kubernetes profiles (and the local {@code
     * .env}, via {@code AGENTFLOW_OBJECT_STORAGE_ENDPOINT}). The S3 client requires it when the
     * storage profile/role is enabled; a {@code null} endpoint fails clearly when the client is
     * built, never silently.
     */
    String endpoint,

    /**
     * Connection timeout, in seconds, before a connection is established. Bounded below so the
     * client cannot hang a thread indefinitely waiting for the storage endpoint; a value below 1
     * fails startup. Bound from {@code agentflow.storage.connection-timeout-seconds}.
     */
    @DefaultValue("5")
        @Min(value = 1, message = "agentflow.storage.connection-timeout-seconds must be at least 1")
        long connectionTimeoutSeconds,

    /**
     * Request timeout, in seconds, for a single object request. Bounded below so a request cannot
     * hang a thread indefinitely; a value below 1 fails startup. Bound from {@code
     * agentflow.storage.request-timeout-seconds}.
     */
    @DefaultValue("30")
        @Min(value = 1, message = "agentflow.storage.request-timeout-seconds must be at least 1")
        long requestTimeoutSeconds,

    /**
     * Maximum number of retry attempts the SDK makes for a single request (default {@code 3}).
     * Bounded below at 0 (a fully disabled retry policy) so a negative value fails startup. Bound
     * from {@code agentflow.storage.max-retry-attempts}.
     */
    @DefaultValue("3")
        @Min(value = 0, message = "agentflow.storage.max-retry-attempts must be at least 0")
        long maxRetryAttempts,

    /** The bucket object payloads live in. Default {@code agentflow} (S01-15 / ADR-013). */
    @DefaultValue("agentflow") String bucket,

    /**
     * The S3 region. Garage serves on region {@code garage}; kept configurable for the S3 contract.
     */
    @DefaultValue("garage") String region) {

  /**
   * @return the S3 endpoint (nullable; supplied by a profile, required by the S3 client)
   */
  public String getEndpoint() {
    return endpoint();
  }

  /**
   * @return whether the S3 client is wired (default {@code false})
   */
  public boolean isEnabled() {
    return enabled();
  }

  /**
   * @return whether the S3 client uses path-style addressing (default {@code true})
   */
  public boolean isPathStyleAddressing() {
    return pathStyleAddressing();
  }

  /**
   * @return the connection timeout in seconds (default {@code 5})
   */
  public long getConnectionTimeoutSeconds() {
    return connectionTimeoutSeconds();
  }

  /**
   * @return the request timeout in seconds (default {@code 30})
   */
  public long getRequestTimeoutSeconds() {
    return requestTimeoutSeconds();
  }

  /**
   * @return the maximum number of retry attempts (default {@code 3})
   */
  public long getMaxRetryAttempts() {
    return maxRetryAttempts();
  }

  /**
   * @return the bucket name (default {@code agentflow})
   */
  public String getBucket() {
    return bucket();
  }

  /**
   * @return the S3 region (default {@code garage})
   */
  public String getRegion() {
    return region();
  }

  /**
   * @return a ready-to-bind instance with every default applied; the required endpoint stays {@code
   *     null} (a profile must supply it)
   */
  public static StorageProps defaults() {
    return new StorageProps(false, true, null, 5, 30, 3, "agentflow", "garage");
  }

  /**
   * @return a copy of this instance with enabled replaced by the given value
   */
  public StorageProps withEnabled(boolean enabled) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }

  /**
   * @return a copy of this instance with pathStyleAddressing replaced by the given value
   */
  public StorageProps withPathStyleAddressing(boolean pathStyleAddressing) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }

  /**
   * @return a copy of this instance with endpoint replaced by the given value
   */
  public StorageProps withEndpoint(String endpoint) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }

  /**
   * @return a copy of this instance with connectionTimeoutSeconds replaced by the given value
   */
  public StorageProps withConnectionTimeoutSeconds(long connectionTimeoutSeconds) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }

  /**
   * @return a copy of this instance with requestTimeoutSeconds replaced by the given value
   */
  public StorageProps withRequestTimeoutSeconds(long requestTimeoutSeconds) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }

  /**
   * @return a copy of this instance with maxRetryAttempts replaced by the given value
   */
  public StorageProps withMaxRetryAttempts(long maxRetryAttempts) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }

  /**
   * @return a copy of this instance with bucket replaced by the given value
   */
  public StorageProps withBucket(String bucket) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }

  /**
   * @return a copy of this instance with region replaced by the given value
   */
  public StorageProps withRegion(String region) {
    return new StorageProps(
        enabled,
        pathStyleAddressing,
        endpoint,
        connectionTimeoutSeconds,
        requestTimeoutSeconds,
        maxRetryAttempts,
        bucket,
        region);
  }
}
