package com.example.agentflow.config;

import com.example.agentflow.config.AgentFlowProperties.Database;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
 * connection parameters come from the validated typed {@link AgentFlowProperties.Database} group
 * and the environment — nothing is hardcoded in code. The JDBC URL is composed from the typed
 * values (host/port/database) at bean creation time, so the connection string never appears in
 * configuration files or code; the password is read from {@code spring.datasource.password} (the
 * standard Spring Boot key, bound per profile from the environment) and is never logged or put in a
 * toString. Boot's {@code DataSourceAutoConfiguration} is excluded in the base profile so no second
 * pool is ever created.
 *
 * <p>The pool (HikariCP, the BOM-managed {@code spring-boot-starter-jdbc} driver) is configured
 * from the typed {@code agentflow.database.pool.*} knobs — max size, minimum idle, max lifetime,
 * borrow (connection) timeout and validation timeout — with the safe defaults recorded in {@link
 * AgentFlowProperties.Database.Pool}. The JDBC connect timeout is passed to the PostgreSQL driver
 * as {@code connectTimeout} on the composed URL.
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
    Database database = properties.getDatabase();
    Database.Pool pool = database.getPool();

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
            + connectTimeoutSeconds);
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
            + "max-lifetime={}s, connection-timeout={}s, validation-timeout={}s, connect-timeout={}s",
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
        connectTimeoutSeconds);

    return poolConnection;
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
