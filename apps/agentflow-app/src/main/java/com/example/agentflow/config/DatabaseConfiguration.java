package com.example.agentflow.config;

import com.example.agentflow.config.props.DatabasePoolProps;
import com.example.agentflow.config.props.DatabaseProps;
import com.example.agentflow.config.props.DatabaseTlsProps;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * PostgreSQL DataSource + connection pool wiring (S03-18).
 *
 * <p>The sole creator of the {@link DataSource} bean when {@code agentflow.database.enabled=true}
 * (the default is {@code false} — the skeleton boots and passes readiness with no database). All
 * connection parameters come from the validated typed {@link DatabaseProps} group and the
 * environment — nothing is hardcoded in code. The JDBC URL is composed from the typed values
 * (host/port/database) at bean creation time, so the connection string never appears in
 * configuration files or code; the password is read from {@code spring.datasource.password} (the
 * standard Spring Boot key, bound per profile from the environment) and is never logged or put in a
 * toString. Boot's {@code DataSourceAutoConfiguration} is excluded in the base profile so no second
 * pool is ever created.
 *
 * <p>The pool (HikariCP, the BOM-managed {@code spring-boot-starter-jdbc} driver) is configured
 * from the typed {@code agentflow.database.pool.*} knobs — max size, minimum idle, max lifetime,
 * borrow (connection) timeout and validation timeout — with the safe defaults recorded in {@link
 * DatabasePoolProps}. The JDBC connect timeout is passed to the PostgreSQL driver as {@code
 * connectTimeout} on the composed URL.
 *
 * <p>Missing host, database name, username or password fails startup with a message naming the
 * missing key — this is the fail-loud contract, never a silent fallback to a local/embedded
 * database (no H2 is on the classpath; the app never invents a local database on its own).
 *
 * <p>Cross-field rules: {@code pool.min-idle} must not exceed {@code pool.max-size}, and the max
 * lifetime must exceed the validation timeout. Both fail startup with a clear message.
 *
 * <p>The sole creator of the {@link PlatformTransactionManager} bean when {@code
 * agentflow.database.enabled=true} (S03-20): one {@link DataSourceTransactionManager} over the pool
 * above, shared by every module. It is declared explicitly next to the pool it wraps rather than
 * left to Boot's auto-configuration, so the transaction manager is pinned in code and visible in
 * the diff.
 */
@Configuration
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class DatabaseConfiguration {

  static final String DEFAULT_POOL_NAME = "agentflow";
  static final String POSTGRES_DRIVER_CLASS = "org.postgresql.Driver";

  private static final Logger log = LoggerFactory.getLogger(DatabaseConfiguration.class);

  @Bean
  public DataSource dataSource(AgentFlowProperties properties, Environment environment) {
    DatabaseProps database = properties.getDatabase();
    DatabasePoolProps pool = database.getPool();

    String host = trimToNull(database.getHost());
    if (host == null) {
      throw new IllegalStateException(
          "agentflow.database.host is required when agentflow.database.enabled=true — set the "
              + "AGENTFLOW_DB_HOST environment variable (or the host in the profile) to a reachable "
              + "PostgreSQL host; nothing is defaulted silently");
    }
    String name = trimToNull(database.getName());
    if (name == null) {
      throw new IllegalStateException(
          "agentflow.database.name is required when agentflow.database.enabled=true — set the "
              + "AGENTFLOW_DB_NAME environment variable (or the name in the profile) to the "
              + "database to connect to");
    }
    String username = trimToNull(database.getUsername());
    if (username == null) {
      throw new IllegalStateException(
          "agentflow.database.username is required when agentflow.database.enabled=true — set the "
              + "AGENTFLOW_DB_USERNAME environment variable (or the username in the profile) to a "
              + "database user");
    }
    String password = environment.getProperty("spring.datasource.password");
    if (password == null || password.isBlank()) {
      throw new IllegalStateException(
          "spring.datasource.password (the AGENTFLOW_DB_PASSWORD environment variable) is required "
              + "when agentflow.database.enabled=true — a database password is never defaulted; "
              + "provide it through the environment/secret reference");
    }

    int maxSize = pool.getMaxSize();
    int minIdle = pool.getMinIdle();
    if (minIdle > maxSize) {
      throw new IllegalStateException(
          "agentflow.database.pool.min-idle ("
              + minIdle
              + ") must not exceed "
              + "agentflow.database.pool.max-size ("
              + maxSize
              + ")");
    }
    if (pool.getMaxLifetimeSeconds() <= pool.getValidationTimeoutSeconds()) {
      throw new IllegalStateException(
          "agentflow.database.pool.max-lifetime-seconds ("
              + pool.getMaxLifetimeSeconds()
              + ") must exceed agentflow.database.pool.validation-timeout-seconds ("
              + pool.getValidationTimeoutSeconds()
              + ")");
    }

    int port = database.getPort() == null ? 5432 : database.getPort();
    long connectTimeoutSeconds = database.getConnectTimeoutSeconds();
    DatabaseTlsProps tls = database.getTls();

    // TLS (S15-30): enabled ⇒ the connection is verified against the CA root in
    // ca-cert-path. sslmode=verify-full makes the driver verify the server certificate
    // against that CA AND verify the server hostname against the certificate SAN — the app
    // never accepts an unverifiable or impostor endpoint. Fail-loud: a missing or blank CA
    // path (or a CA file that is not a regular file) fails startup with a clear message
    // rather than silently connecting unverified or refusing the boot.
    String tlsQuery = "";
    if (tls != null && tls.isEnabled()) {
      String caCertPath = trimToNull(tls.getCaCertPath());
      if (caCertPath == null) {
        throw new IllegalStateException(
            "agentflow.database.tls.ca-cert-path is required when "
                + "agentflow.database.tls.enabled=true — mount the cluster's CA certificate "
                + "into the workload and point the typed contract at it (the kubernetes profile "
                + "renders /etc/agentflow/db-ca/ca.crt from the caSecretRef the chart mounts)");
      }
      if (!java.nio.file.Files.isRegularFile(java.nio.file.Paths.get(caCertPath))) {
        throw new IllegalStateException(
            "agentflow.database.tls.ca-cert-path ("
                + caCertPath
                + ") does not name a regular file — the CA certificate is not mounted into the "
                + "workload or the path is wrong (check the caSecretRef volume in the rendered "
                + "chart and the AGENTFLOW_DB_CA_CERT_PATH value)");
      }
      tlsQuery = "&sslmode=verify-full&sslrootcert=" + caCertPath;
    }

    HikariDataSource poolConnection = new HikariDataSource();
    poolConnection.setDriverClassName(POSTGRES_DRIVER_CLASS);
    poolConnection.setJdbcUrl(
        "jdbc:postgresql://"
            + host
            + ":"
            + port
            + "/"
            + name
            + "?connectTimeout="
            + connectTimeoutSeconds
            + tlsQuery);
    poolConnection.setUsername(username);
    poolConnection.setPassword(password);
    poolConnection.setPoolName(DEFAULT_POOL_NAME);
    poolConnection.setMaximumPoolSize(maxSize);
    poolConnection.setMinimumIdle(minIdle);
    poolConnection.setMaxLifetime(pool.getMaxLifetimeSeconds() * 1000L);
    poolConnection.setConnectionTimeout(pool.getConnectionTimeoutSeconds() * 1000L);
    poolConnection.setValidationTimeout(pool.getValidationTimeoutSeconds() * 1000L);

    log.info(
        "agentflow.database: pool '{}' configured for {}@{}:{}/{} — max-size={}, min-idle={}, "
            + "max-lifetime={}s, connection-timeout={}s, validation-timeout={}s, connect-timeout={}s, "
            + "tls={}",
        DEFAULT_POOL_NAME,
        username,
        host,
        port,
        name,
        maxSize,
        minIdle,
        pool.getMaxLifetimeSeconds(),
        pool.getConnectionTimeoutSeconds(),
        pool.getValidationTimeoutSeconds(),
        connectTimeoutSeconds,
        tls != null && tls.isEnabled()
            ? "verify-full(ca=" + tls.getCaCertPath() + ")"
            : "disabled");

    return poolConnection;
  }

  /**
   * The database health indicator (S15-30), created only when the database is wired ({@code
   * agentflow.database.enabled=true}), so the readiness group can report the database's
   * reachability. The contributor name is the bean name with the {@code HealthIndicator} suffix
   * stripped, i.e. {@code database}, and the readiness group in the local/kubernetes profiles
   * includes it (process-level {@code readinessState} plus {@code database}): the API is Ready only
   * when the database answers. The liveness group is deliberately left process-level — a short
   * database outage removes the pod from rotation (readiness) but never restarts it (no restart
   * loop, and a down database must not be treated as a crash). The check is fail-fast and bounded
   * by the pool's connection timeout; an exception turns the indicator DOWN.
   *
   * @param dataSource the shared pool created by {@link #dataSource}
   * @return the indicator; only exists when the database is wired
   */
  @Bean
  public HealthIndicator databaseHealthIndicator(DataSource dataSource) {
    return new DatabaseHealthIndicator(dataSource);
  }

  /**
   * The single platform transaction manager for the application's persistence approach (S03-20,
   * ADR-009): one {@link DataSourceTransactionManager} over the pool above, shared by every module
   * so a business change and its audit record / outbox row commit together and roll back together
   * (invariant 3). Declared here, next to the pool it wraps, rather than left to Boot's
   * auto-configuration — the selection is pinned in code and visible in the diff; the auto-config
   * stands aside when this bean exists. No second manager, no {@code REQUIRES_NEW}/{@code NESTED} —
   * a nested transaction is only ever introduced with an explicit ADR.
   *
   * <p>The bean is only registered when {@code agentflow.database.enabled=true} (see the class
   * guard), so an application booting without a database has no transaction manager at all.
   *
   * @param dataSource the shared pool created by {@link #dataSource}
   * @return the single {@link PlatformTransactionManager} for the application
   */
  @Bean
  public PlatformTransactionManager transactionManager(DataSource dataSource) {
    return new DataSourceTransactionManager(dataSource);
  }

  private static String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }
}
