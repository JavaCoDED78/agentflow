package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Redis client connection settings (S12-16, ADR-021). Bound from {@code agentflow.redis.*}. The
 * client is opt-in: {@link #enabled()} is {@code false} by default, so the skeleton boots without
 * Redis and no connection bean is created (the in-memory implementations stand in — the {@code
 * common} rate limiter, S04-17). When {@code enabled} is {@code true} the {@code
 * RedisConnectionConfiguration} bean builds the connection from these values, and a missing {@link
 * #host()} — the environment-specific connection target, never a hardcoded localhost (invariant 1)
 * — fails startup with a clear message.
 *
 * <p>Credentials never live here: the Redis password is read from the environment ({@code
 * spring.redis.password}, set from {@code AGENTFLOW_REDIS_PASSWORD} in the local / kubernetes
 * profiles) by the connection builder, so the typed object carries no secret and cannot leak it
 * into the {@code configprops} Actuator or its {@code toString} (S12-16 acceptance).
 */
@Validated
public record RedisProps(
    /**
     * Whether the Redis client is wired (default {@code false}). When {@code false} no connection
     * bean exists and the app boots and passes readiness without Redis.
     */
    @DefaultValue("false") boolean enabled,

    /**
     * The Redis host. Nullable on purpose: it is required only when {@code enabled} is {@code true}
     * (validated in {@code RedisConnectionConfiguration}), so a disabled profile keeps its safe
     * defaults. A missing host when enabled fails startup with a clear message; it is the
     * environment-specific connection point and is never a hardcoded default.
     */
    String host,

    /**
     * The Redis port. The Redis default {@code 6379} is used when unset; a profile overrides it.
     */
    @DefaultValue("6379") Integer port,

    /** Whether the connection uses TLS. Default {@code false}. */
    @DefaultValue("false") boolean tls,

    /**
     * Connect timeout, in seconds, before a connection is established. Bounded below so the client
     * cannot hang a thread indefinitely waiting for the broker; a value below 1 fails startup.
     * Bound from {@code agentflow.redis.connect-timeout-seconds}.
     */
    @DefaultValue("5")
        @Min(value = 1, message = "agentflow.redis.connect-timeout-seconds must be at least 1")
        long connectTimeoutSeconds,

    /**
     * Command timeout, in seconds, for a Redis command. Bounded below so a command cannot hang a
     * thread indefinitely; a value below 1 fails startup. Bound from {@code
     * agentflow.redis.command-timeout-seconds}.
     */
    @DefaultValue("5")
        @Min(value = 1, message = "agentflow.redis.command-timeout-seconds must be at least 1")
        long commandTimeoutSeconds) {

  /**
   * @return whether the Redis client is wired (default {@code false})
   */
  public boolean isEnabled() {
    return enabled();
  }

  /**
   * @return the Redis host (nullable; required when enabled)
   */
  public String getHost() {
    return host();
  }

  /**
   * @return the Redis port (default {@code 6379})
   */
  public Integer getPort() {
    return port();
  }

  /**
   * @return whether the connection uses TLS (default {@code false})
   */
  public boolean isTls() {
    return tls();
  }

  /**
   * @return the connect timeout in seconds (default {@code 5}, at least 1)
   */
  public long getConnectTimeoutSeconds() {
    return connectTimeoutSeconds();
  }

  /**
   * @return the command timeout in seconds (default {@code 5}, at least 1)
   */
  public long getCommandTimeoutSeconds() {
    return commandTimeoutSeconds();
  }

  /**
   * @return a ready-to-bind instance with every default applied; the required host stays {@code
   *     null} (a profile must supply it)
   */
  public static RedisProps defaults() {
    return new RedisProps(false, null, 6379, false, 5, 5);
  }

  /**
   * @return a copy of this instance with enabled replaced by the given value
   */
  public RedisProps withEnabled(boolean enabled) {
    return new RedisProps(enabled, host, port, tls, connectTimeoutSeconds, commandTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with host replaced by the given value
   */
  public RedisProps withHost(String host) {
    return new RedisProps(enabled, host, port, tls, connectTimeoutSeconds, commandTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with port replaced by the given value
   */
  public RedisProps withPort(Integer port) {
    return new RedisProps(enabled, host, port, tls, connectTimeoutSeconds, commandTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with tls replaced by the given value
   */
  public RedisProps withTls(boolean tls) {
    return new RedisProps(enabled, host, port, tls, connectTimeoutSeconds, commandTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with connectTimeoutSeconds replaced by the given value
   */
  public RedisProps withConnectTimeoutSeconds(long connectTimeoutSeconds) {
    return new RedisProps(enabled, host, port, tls, connectTimeoutSeconds, commandTimeoutSeconds);
  }

  /**
   * @return a copy of this instance with commandTimeoutSeconds replaced by the given value
   */
  public RedisProps withCommandTimeoutSeconds(long commandTimeoutSeconds) {
    return new RedisProps(enabled, host, port, tls, connectTimeoutSeconds, commandTimeoutSeconds);
  }
}
