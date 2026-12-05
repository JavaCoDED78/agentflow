package com.example.agentflow.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.config.props.DatabasePoolProps;
import com.example.agentflow.config.props.DatabaseProps;
import com.example.agentflow.config.props.SecurityProps;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Field;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

/**
 * Unit tests for {@link DatabaseConfiguration} (S03-18): the typed PostgreSQL contract, the
 * fail-fast contract and the pool wiring.
 *
 * <p>The class is the sole {@link javax.sql.DataSource} creator when {@code
 * agentflow.database.enabled=true} (default {@code false}). These tests exercise the same
 * production bean-building path as the application — a {@link ApplicationContextRunner} for the
 * enabled/disabled lifecycle and a direct bean call for the validation and pooling details.
 *
 * <p>The tests never connect to a real database: the Hikari pool builds lazily and only connects on
 * the first borrow (verified empirically by HikariCP — the pool starts on the first connection
 * request, not at bean creation). The runtime proof of a live connection is the Testcontainers
 * integration suite (S03-18 / S03-15), not this unit test.
 */
class DatabaseConfigurationTest {

  private static final String CANARY_PASSWORD = "canary-database-password-never-committed";

  private static final String[] REQUIRED_PROPS = {
    "agentflow.app-name=agentflow-app",
    "agentflow.security.issuer-uri=https://keycloak.test/realms/agentflow",
    "agentflow.security.audience=agentflow-api",
  };

  // --- the guard ─────────────────────────────────────────────────────────────

  @Test
  void the_class_is_guarded_by_the_agentflow_database_enabled_property() {
    ConditionalOnProperty guard =
        DatabaseConfiguration.class.getAnnotation(ConditionalOnProperty.class);

    assertThat(guard).as("the guard must be present").isNotNull();
    assertThat(guard.prefix())
        .as("the guard must key off agentflow.database")
        .isEqualTo("agentflow.database");
    assertThat(guard.name())
        .as("the guard must key off the enabled flag")
        .containsExactly("enabled");
    assertThat(guard.havingValue()).as("the guard must require enabled=true").isEqualTo("true");
  }

  // --- disabled by default ─────────────────────────────────────────────────

  @Test
  void disabled_by_default_starts_with_no_data_source_bean() {
    runner()
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              assertThat(context.getBeanNamesForType(javax.sql.DataSource.class)).isEmpty();
            });
  }

  // --- the fail-fast contract ───────────────────────────────────────────────

  @Test
  void enabled_without_host_fails_startup_with_a_clear_message() {
    runner(
            "agentflow.database.enabled=true",
            "agentflow.database.name=agentflow",
            "agentflow.database.username=test-user",
            "spring.datasource.password=" + CANARY_PASSWORD)
        .run(
            context ->
                assertThat(context.getStartupFailure())
                    .as("missing host must fail startup")
                    .hasMessageContaining("agentflow.database.host"));
  }

  @Test
  void enabled_without_name_fails_startup_with_a_clear_message() {
    runner(
            "agentflow.database.enabled=true",
            "agentflow.database.host=db.test",
            "agentflow.database.username=test-user",
            "spring.datasource.password=" + CANARY_PASSWORD)
        .run(
            context ->
                assertThat(context.getStartupFailure())
                    .as("missing name must fail startup")
                    .hasMessageContaining("agentflow.database.name"));
  }

  @Test
  void enabled_without_username_fails_startup_with_a_clear_message() {
    runner(
            "agentflow.database.enabled=true",
            "agentflow.database.host=db.test",
            "agentflow.database.name=agentflow",
            "spring.datasource.password=" + CANARY_PASSWORD)
        .run(
            context ->
                assertThat(context.getStartupFailure())
                    .as("missing username must fail startup")
                    .hasMessageContaining("agentflow.database.username"));
  }

  @Test
  void enabled_without_password_fails_startup_with_a_clear_message() {
    runner(
            "agentflow.database.enabled=true",
            "agentflow.database.host=db.test",
            "agentflow.database.name=agentflow",
            "agentflow.database.username=test-user")
        .run(
            context ->
                assertThat(context.getStartupFailure())
                    .as("missing password must fail startup")
                    .hasMessageContaining("spring.datasource.password"));
  }

  // --- cross-field validation ─────────────────────────────────────────────

  @Test
  void min_idle_above_max_size_fails_startup_with_a_clear_message() {
    AgentFlowProperties properties = validProperties();
    properties =
        properties.withDatabase(
            properties.getDatabase().withPool(properties.getDatabase().getPool().withMaxSize(2)));
    properties =
        properties.withDatabase(
            properties.getDatabase().withPool(properties.getDatabase().getPool().withMinIdle(5)));

    final AgentFlowProperties captured = properties;
    assertThatThrownBy(() -> new DatabaseConfiguration().dataSource(captured, envWithPassword()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("min-idle")
        .hasMessageContaining("max-size");
  }

  @Test
  void max_lifetime_must_exceed_the_validation_timeout() {
    AgentFlowProperties properties = validProperties();
    properties =
        properties.withDatabase(
            properties
                .getDatabase()
                .withPool(properties.getDatabase().getPool().withMaxLifetimeSeconds(2)));
    properties =
        properties.withDatabase(
            properties
                .getDatabase()
                .withPool(properties.getDatabase().getPool().withValidationTimeoutSeconds(2)));

    final AgentFlowProperties captured = properties;
    assertThatThrownBy(() -> new DatabaseConfiguration().dataSource(captured, envWithPassword()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("max-lifetime-seconds")
        .hasMessageContaining("validation-timeout-seconds");
  }

  // --- the real bean construction ─────────────────────────────────────────────

  @Test
  void valid_config_creates_a_configured_hikaridatasource() {
    AgentFlowProperties properties = validProperties();

    HikariDataSource pool = barePool(properties);

    assertThat(pool.getJdbcUrl())
        .as("the URL is composed from the typed host/port/name")
        .startsWith("jdbc:postgresql://db.test:5432/agentflow")
        .endsWith("?connectTimeout=10");
    assertThat(pool.getUsername()).isEqualTo("test-user");
    assertThat(pool.getMaximumPoolSize()).isEqualTo(7);
    assertThat(pool.getMinimumIdle()).isEqualTo(2);
    assertThat(pool.getMaxLifetime()).isEqualTo(60_000L);
    assertThat(pool.getConnectionTimeout()).isEqualTo(30_000L);
    assertThat(pool.getValidationTimeout()).isEqualTo(5_000L);
    assertThat(pool.getPoolName()).isEqualTo("agentflow");
    assertThat(pool.getDriverClassName()).isEqualTo("org.postgresql.Driver");
    // The password is never carried by the URL and never appears in the toString (Hikari masks it).
    assertThat(pool.getJdbcUrl()).doesNotContain(CANARY_PASSWORD);
    assertThat(pool.toString())
        .as("the pool toString must never echo the canary password")
        .doesNotContain(CANARY_PASSWORD);
  }

  @Test
  void the_startup_log_line_never_carries_the_password() {
    // A canary-as-password through the production bean-building path must never appear in any
    // emitted log line.
    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DatabaseConfiguration.class);
    ch.qos.logback.classic.Level originalLevel = logger.getLevel();
    logger.setLevel(ch.qos.logback.classic.Level.INFO);
    ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
        new ch.qos.logback.core.read.ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      DatabaseConfiguration config = new DatabaseConfiguration();
      javax.sql.DataSource pool = config.dataSource(validProperties(), envWithPassword());
      try {
        java.util.List<String> messages =
            appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(messages).as("the startup log must emit at least one line").isNotEmpty();
        assertThat(messages)
            .as("no startup log line may carry the canary password")
            .noneMatch(message -> message.contains(CANARY_PASSWORD));
      } finally {
        ((HikariDataSource) pool).close();
      }
    } finally {
      logger.detachAppender(appender);
      if (originalLevel != null) {
        logger.setLevel(originalLevel);
      } else {
        logger.setLevel(null);
      }
    }
  }

  @Test
  void the_typed_config_hierarchy_carries_no_credential_field() {
    // Structural guarantee: no field named password / credential / key anywhere in the typed
    // config hierarchy, so a configured credential can never be a bound value, an actuator entry
    // or an echoed toString value.
    Class<?> type = DatabaseProps.class;
    while (type != null && type != Object.class) {
      for (Field field : type.getDeclaredFields()) {
        String name = field.getName().toLowerCase().replace("-", "").replace("_", "");
        assertThat(name)
            .as("agentflow.database typed config must not carry a credential field")
            .doesNotContain("password")
            .doesNotContain("secret")
            .doesNotContain("credential")
            .doesNotContain("key");
      }
      type = type.getSuperclass();
    }
  }

  // --- the explicit transaction manager (S03-20) ─────────────────────────

  @Test
  void enabled_context_exposes_one_transaction_manager_over_the_shared_pool() {
    runner(
            "agentflow.database.enabled=true",
            "agentflow.database.host=db.test",
            "agentflow.database.name=agentflow",
            "agentflow.database.username=test-user",
            "spring.datasource.password=" + CANARY_PASSWORD)
        .run(
            context -> {
              String[] names =
                  context.getBeanNamesForType(
                      org.springframework.transaction.PlatformTransactionManager.class);
              assertThat(names)
                  .as("exactly one explicit transaction manager bean")
                  .containsExactly("transactionManager");
              javax.sql.DataSource dataSource = context.getBean(javax.sql.DataSource.class);
              org.springframework.transaction.PlatformTransactionManager manager =
                  context.getBean(org.springframework.transaction.PlatformTransactionManager.class);
              assertThat(manager)
                  .isInstanceOf(
                      org.springframework.jdbc.datasource.DataSourceTransactionManager.class);
              assertThat(
                      ((org.springframework.jdbc.datasource.DataSourceTransactionManager) manager)
                          .getDataSource())
                  .as("the manager wraps the same shared pool")
                  .isSameAs(dataSource);
            });
  }

  @Test
  void disabled_by_default_starts_with_no_transaction_manager_bean() {
    runner()
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              assertThat(
                      context.getBeanNamesForType(
                          org.springframework.transaction.PlatformTransactionManager.class))
                  .isEmpty();
            });
  }

  @Test
  void the_explicit_manager_is_a_data_source_transaction_manager_over_the_pool() {
    DatabaseConfiguration config = new DatabaseConfiguration();
    javax.sql.DataSource pool = config.dataSource(validProperties(), envWithPassword());
    try {
      org.springframework.transaction.PlatformTransactionManager manager =
          config.transactionManager(pool);
      assertThat(manager)
          .isInstanceOf(org.springframework.jdbc.datasource.DataSourceTransactionManager.class);
      assertThat(
              ((org.springframework.jdbc.datasource.DataSourceTransactionManager) manager)
                  .getDataSource())
          .isSameAs(pool);
    } finally {
      ((HikariDataSource) pool).close();
    }
  }

  // --- TLS (S15-30) ──────────────────────────────────────────────────────────

  @Test
  void tls_enabled_without_ca_cert_path_fails_startup_with_a_clear_message() {
    AgentFlowProperties properties = validProperties();
    properties =
        properties.withDatabase(
            properties.getDatabase().withTls(properties.getDatabase().getTls().withEnabled(true)));
    properties =
        properties.withDatabase(
            properties.getDatabase().withTls(properties.getDatabase().getTls().withCaCertPath("")));

    final AgentFlowProperties captured = properties;
    assertThatThrownBy(() -> barePool(captured))
        .as("enabled TLS with a blank CA path must fail fast with a clear message")
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ca-cert-path")
        .hasMessageContaining("agentflow.database.tls.enabled");
  }

  @Test
  void tls_enabled_with_a_missing_ca_file_fails_startup_with_a_clear_message(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
    AgentFlowProperties properties = validProperties();
    java.nio.file.Path missing = tempDir.resolve("no-such-ca.crt");
    properties =
        properties.withDatabase(
            properties.getDatabase().withTls(properties.getDatabase().getTls().withEnabled(true)));
    properties =
        properties.withDatabase(
            properties
                .getDatabase()
                .withTls(properties.getDatabase().getTls().withCaCertPath(missing.toString())));

    final AgentFlowProperties captured = properties;
    assertThatThrownBy(() -> barePool(captured))
        .as("enabled TLS pointing at a missing CA file must fail fast with the path")
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining(missing.toString());
  }

  @Test
  void valid_tls_config_builds_a_verify_full_url_with_the_ca_path(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
    java.nio.file.Path ca = tempDir.resolve("ca.crt");
    try {
      java.nio.file.Files.writeString(
          ca, "-----BEGIN CERTIFICATE-----\nfake\n" + "-----END CERTIFICATE-----\n");
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
    AgentFlowProperties properties = validProperties();
    properties =
        properties.withDatabase(
            properties.getDatabase().withTls(properties.getDatabase().getTls().withEnabled(true)));
    properties =
        properties.withDatabase(
            properties
                .getDatabase()
                .withTls(properties.getDatabase().getTls().withCaCertPath(ca.toString())));

    HikariDataSource pool = barePool(properties);
    try {
      assertThat(pool.getJdbcUrl())
          .as("the URL is composed with sslmode=verify-full and the CA root path")
          .contains("sslmode=verify-full")
          .contains("sslrootcert=" + ca.toString())
          .contains("connectTimeout=10");
      // The URL must never carry the password.
      assertThat(pool.getJdbcUrl()).doesNotContain(CANARY_PASSWORD);
    } finally {
      pool.close();
    }
  }

  @Test
  void the_startup_log_line_reports_the_tls_mode(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
    java.nio.file.Path ca = tempDir.resolve("ca.crt");
    try {
      java.nio.file.Files.writeString(
          ca, "-----BEGIN CERTIFICATE-----\nfake\n" + "-----END CERTIFICATE-----\n");
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
    AgentFlowProperties properties = validProperties();
    properties =
        properties.withDatabase(
            properties.getDatabase().withTls(properties.getDatabase().getTls().withEnabled(true)));
    properties =
        properties.withDatabase(
            properties
                .getDatabase()
                .withTls(properties.getDatabase().getTls().withCaCertPath(ca.toString())));

    ch.qos.logback.classic.Logger logger =
        (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(DatabaseConfiguration.class);
    ch.qos.logback.classic.Level originalLevel = logger.getLevel();
    logger.setLevel(ch.qos.logback.classic.Level.INFO);
    ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
        new ch.qos.logback.core.read.ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      DatabaseConfiguration config = new DatabaseConfiguration();
      javax.sql.DataSource pool = config.dataSource(properties, envWithPassword());
      try {
        java.util.List<String> messages =
            appender.list.stream()
                .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .toList();
        assertThat(messages)
            .as("the startup log must carry the TLS mode")
            .anyMatch(message -> message.contains("verify-full"));
        // And the TLS path must not be accompanied by the password.
        assertThat(messages).noneMatch(message -> message.contains(CANARY_PASSWORD));
      } finally {
        ((HikariDataSource) pool).close();
      }
    } finally {
      logger.detachAppender(appender);
      if (originalLevel != null) {
        logger.setLevel(originalLevel);
      } else {
        logger.setLevel(null);
      }
    }
  }

  // --- the database health indicator (S15-30) ────────────────────────────────────

  @Test
  void enabled_context_exposes_the_database_health_indicator() {
    runner(
            "agentflow.database.enabled=true",
            "agentflow.database.host=db.test",
            "agentflow.database.name=agentflow",
            "agentflow.database.username=test-user",
            "spring.datasource.password=" + CANARY_PASSWORD)
        .run(
            context -> {
              String[] names =
                  context.getBeanNamesForType(
                      org.springframework.boot.health.contributor.HealthIndicator.class);
              assertThat(names)
                  .as("the database health indicator is created with the pool")
                  .containsExactly("databaseHealthIndicator");
            });
  }

  @Test
  void disabled_by_default_starts_with_no_database_health_indicator() {
    runner()
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              assertThat(
                      context.getBeanNamesForType(
                          org.springframework.boot.health.contributor.HealthIndicator.class))
                  .isEmpty();
            });
  }

  // --- helpers ────────────────────────────────────────────────────────────────

  /**
   * Minimal typed-properties startup config, inlined so the config package never imports the root.
   */
  @org.springframework.boot.context.properties.EnableConfigurationProperties(
      AgentFlowProperties.class)
  @org.springframework.context.annotation.Configuration
  static class StartupConfig {}

  private ApplicationContextRunner runner(String... extraProperties) {
    return new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ConfigurationPropertiesAutoConfiguration.class, ValidationAutoConfiguration.class))
        .withUserConfiguration(StartupConfig.class, DatabaseConfiguration.class)
        .withPropertyValues(REQUIRED_PROPS)
        .withPropertyValues(extraProperties);
  }

  /** A complete, valid typed config — the direct bean call bypasses the context binding. */
  private static AgentFlowProperties validProperties() {
    return AgentFlowProperties.defaults("agentflow-app")
        .withSecurity(
            SecurityProps.defaults()
                .withIssuerUri("https://keycloak.test/realms/agentflow")
                .withAudience("agentflow-api"))
        .withDatabase(
            DatabaseProps.defaults()
                .withEnabled(true)
                .withHost("db.test")
                .withPort(5432)
                .withName("agentflow")
                .withUsername("test-user")
                .withConnectTimeoutSeconds(10)
                .withPool(
                    DatabasePoolProps.defaults()
                        .withMaxSize(7)
                        .withMinIdle(2)
                        .withMaxLifetimeSeconds(60)
                        .withConnectionTimeoutSeconds(30)
                        .withValidationTimeoutSeconds(5)));
  }

  private HikariDataSource barePool(AgentFlowProperties properties) {
    javax.sql.DataSource pool =
        new DatabaseConfiguration().dataSource(properties, envWithPassword());
    assertThat(pool).isInstanceOf(HikariDataSource.class);
    return (HikariDataSource) pool;
  }

  private static StandardEnvironment envWithPassword() {
    StandardEnvironment env = new StandardEnvironment();
    env.getPropertySources()
        .addFirst(
            new MapPropertySource(
                "database-test", Map.of("spring.datasource.password", CANARY_PASSWORD)));
    return env;
  }
}
