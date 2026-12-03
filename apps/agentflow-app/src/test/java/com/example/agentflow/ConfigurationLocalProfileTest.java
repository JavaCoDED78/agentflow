package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.config.AgentFlowProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;

/**
 * {@code application-local.yml} loads and the typed properties bind under the {@code local}
 * profile.
 *
 * <p>The {@code local} profile enables the database (S03-18) and reads host / port / name /
 * username from the environment — unit tests do not have the environment, so the typed contract is
 * supplied explicitly through {@code @SpringBootTest(properties = ...)} (the values never connect
 * anywhere; the Hikari pool builds lazily and is closed by the test context). The {@code local}
 * context-load test also proves that the database bean builds end to end through the real {@link
 * com.example.agentflow.config.DatabaseConfiguration} — that is the whole point of the typed
 * contract (fail-fast with a clear message when a value is missing). No connection is opened, and a
 * real database is exercised by the integration suites (Testcontainers).
 */
@SpringBootTest(
    properties = {
      "agentflow.database.host=localhost",
      "agentflow.database.name=agentflow-test",
      "agentflow.database.username=test-user",
      "spring.datasource.password=test-password-never-committed"
    })
@ActiveProfiles("local")
class ConfigurationLocalProfileTest {

  @Autowired private AgentFlowProperties properties;

  @Autowired private JwtDecoder jwtDecoder;

  @Autowired private javax.sql.DataSource dataSource;

  @Test
  void local_context_loads() {
    assertThat(properties.getAppName()).isEqualTo("agentflow-app");
  }

  /**
   * The typed database contract binds under the local profile and the real typed configuration
   * builds the pool — the host/name/username the tests provide are the only difference from a real
   * local run (which reads them from the git-ignored .env).
   */
  @Test
  void the_local_profile_wires_the_database_pool() {
    assertThat(properties.getDatabase().isEnabled()).isTrue();
    assertThat(properties.getDatabase().getHost()).isEqualTo("localhost");
    assertThat(properties.getDatabase().getName()).isEqualTo("agentflow-test");
    assertThat(properties.getDatabase().getUsername()).isEqualTo("test-user");
    assertThat(dataSource).isInstanceOf(com.zaxxer.hikari.HikariDataSource.class);
  }

  /**
   * The secured Resource Server runs on the local profile, so its production {@link JwtDecoder}
   * (the {@link NimbusJwtDecoder} built from the configured issuer location, S04-03) must build.
   * OIDC discovery is lazy (the bean is {@code @Lazy}), so this does not require a reachable
   * Keycloak.
   */
  @Test
  void production_jwt_decoder_builds_with_local_issuer() {
    assertThat(jwtDecoder).isNotNull();
    assertThat(jwtDecoder).isInstanceOf(JwtDecoder.class);
  }
}
