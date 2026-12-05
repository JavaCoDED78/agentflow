package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Typed PostgreSQL connection and connection-pool settings (S03-18).
 *
 * <p>Bound from {@code agentflow.database.*} and validated at context startup through the {@link
 * jakarta.validation.Validated} parent plus Bean Validation. The password is deliberately NOT a
 * field here: it is read from {@code spring.datasource.password} (the standard Spring Boot key,
 * bound per profile from the environment) so no credential ever travels in typed config, in the
 * {@code configprops} endpoint, in the logs or in any toString. A missing host, database name or
 * username when {@link #enabled()} is {@code true} fails startup in {@code DatabaseConfiguration}
 * with a message naming the missing key — it is never defaulted silently.
 */
@Validated
public record DatabaseProps(
    /**
     * Whether the PostgreSQL DataSource is wired (default {@code false}). When {@code false} no
     * connection bean exists and the app boots and passes readiness without a database.
     */
    @DefaultValue("false") boolean enabled,

    /**
     * The PostgreSQL host. Nullable on purpose: it is required only when {@code enabled} is {@code
     * true} (validated in {@code DatabaseConfiguration}), so a disabled profile keeps a safe
     * default. A missing host when enabled fails startup with a clear message.
     */
    String host,

    /**
     * The PostgreSQL port (default {@code 5432}). A profile may override it; the value is bounded
     * to the TCP port range.
     */
    @DefaultValue("5432")
        @Min(value = 1, message = "agentflow.database.port must be at least 1")
        @Max(value = 65535, message = "agentflow.database.port must not exceed 65535")
        Integer port,

    /**
     * The database (schema) name. Nullable on purpose: required only when {@code enabled} is {@code
     * true}.
     */
    String name,

    /**
     * The database user. Nullable on purpose: required only when {@code enabled} is {@code true}.
     */
    String username,

    /**
     * JDBC-driver connect timeout, in seconds, before a connection is established (passed to the
     * PostgreSQL driver as {@code connectTimeout}). Bounded below so the client cannot hang a
     * thread indefinitely waiting for the server. Bound from {@code
     * agentflow.database.connect-timeout-seconds}.
     */
    @DefaultValue("10")
        @Min(value = 1, message = "agentflow.database.connect-timeout-seconds must be at least 1")
        long connectTimeoutSeconds,

    /**
     * The connection-pool knobs (S03-18). Defaults are the safe starting values — see {@link
     * DatabasePoolProps}.
     */
    @Valid @DefaultValue DatabasePoolProps pool,

    /**
     * The TLS contract (S15-30). Defaults are disabled — the Compose/local profile is plain HTTP;
     * the kubernetes profile enables it against the CloudNativePG operator-generated self-signed CA
     * (ADR-028). See {@link DatabaseTlsProps}.
     */
    @Valid @DefaultValue DatabaseTlsProps tls) {

  /**
   * @return whether the PostgreSQL DataSource is wired (default {@code false})
   */
  public boolean isEnabled() {
    return enabled();
  }

  /**
   * @return the PostgreSQL host (nullable; required when enabled)
   */
  public String getHost() {
    return host();
  }

  /**
   * @return the PostgreSQL port (default {@code 5432})
   */
  public Integer getPort() {
    return port();
  }

  /**
   * @return the database (schema) name (nullable; required when enabled)
   */
  public String getName() {
    return name();
  }

  /**
   * @return the database user (nullable; required when enabled)
   */
  public String getUsername() {
    return username();
  }

  /**
   * @return the JDBC-driver connect timeout in seconds (default {@code 10}, at least 1)
   */
  public long getConnectTimeoutSeconds() {
    return connectTimeoutSeconds();
  }

  /**
   * @return the connection-pool settings
   */
  public DatabasePoolProps getPool() {
    return pool();
  }

  /**
   * @return the TLS contract (defaults: disabled)
   */
  public DatabaseTlsProps getTls() {
    return tls();
  }

  /**
   * @return a ready-to-bind instance with every default applied; the required host, name and
   *     username stay {@code null} (a profile must supply them)
   */
  public static DatabaseProps defaults() {
    return new DatabaseProps(
        false,
        null,
        5432,
        null,
        null,
        10,
        DatabasePoolProps.defaults(),
        DatabaseTlsProps.defaults());
  }

  /**
   * @return a copy of this instance with enabled replaced by the given value
   */
  public DatabaseProps withEnabled(boolean enabled) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }

  /**
   * @return a copy of this instance with host replaced by the given value
   */
  public DatabaseProps withHost(String host) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }

  /**
   * @return a copy of this instance with port replaced by the given value
   */
  public DatabaseProps withPort(Integer port) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }

  /**
   * @return a copy of this instance with name replaced by the given value
   */
  public DatabaseProps withName(String name) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }

  /**
   * @return a copy of this instance with username replaced by the given value
   */
  public DatabaseProps withUsername(String username) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }

  /**
   * @return a copy of this instance with connectTimeoutSeconds replaced by the given value
   */
  public DatabaseProps withConnectTimeoutSeconds(long connectTimeoutSeconds) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }

  /**
   * @return a copy of this instance with pool replaced by the given value
   */
  public DatabaseProps withPool(DatabasePoolProps pool) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }

  /**
   * @return a copy of this instance with tls replaced by the given value
   */
  public DatabaseProps withTls(DatabaseTlsProps tls) {
    return new DatabaseProps(enabled, host, port, name, username, connectTimeoutSeconds, pool, tls);
  }
}
