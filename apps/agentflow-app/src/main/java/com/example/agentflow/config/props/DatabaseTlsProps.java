package com.example.agentflow.config.props;

import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * The TLS contract for the PostgreSQL connection (S15-30). Defaults are disabled — the
 * Compose/local profile is plain HTTP and the typed contract stays credential-free.
 *
 * <p>When {@code enabled} is {@code true}, {@code caCertPath} is required (validated in {@code
 * DatabaseConfiguration}): the PostgreSQL driver is given {@code sslmode=verify-full}, which both
 * verifies the server certificate against the CA root in {@code caCertPath} and verifies the server
 * hostname against the certificate SAN — the app never accepts an unverifiable or impostor
 * endpoint. The CA is the operator-generated self-signed CA of the CloudNativePG cluster (ADR-028):
 * the local kubernetes profile mounts the cluster's `ca.crt` into the workload and points this
 * contract at it. A missing or blank {@code caCertPath} with {@code enabled=true} fails startup
 * with a clear message.
 */
@Validated
public record DatabaseTlsProps(
    /**
     * Whether the connection is encrypted and verified with TLS (default {@code false}). Bound from
     * {@code agentflow.database.tls.enabled}.
     */
    @DefaultValue("false") boolean enabled,

    /**
     * Path to the CA certificate (PEM) the server certificate is verified against. Required when
     * {@code enabled} is {@code true} (validated in {@code DatabaseConfiguration}); the path is a
     * plain filesystem location inside the workload, never a credential. Bound from {@code
     * agentflow.database.tls.ca-cert-path}.
     */
    @DefaultValue("") String caCertPath) {

  /**
   * @return whether the connection is encrypted and verified with TLS (default {@code false})
   */
  public boolean isEnabled() {
    return enabled();
  }

  /**
   * @return the path to the CA certificate (required when {@code enabled} is {@code true})
   */
  public String getCaCertPath() {
    return caCertPath();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static DatabaseTlsProps defaults() {
    return new DatabaseTlsProps(false, "");
  }

  /**
   * @return a copy of this instance with enabled replaced by the given value
   */
  public DatabaseTlsProps withEnabled(boolean enabled) {
    return new DatabaseTlsProps(enabled, caCertPath);
  }

  /**
   * @return a copy of this instance with caCertPath replaced by the given value
   */
  public DatabaseTlsProps withCaCertPath(String caCertPath) {
    return new DatabaseTlsProps(enabled, caCertPath);
  }
}
