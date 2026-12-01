package com.example.agentflow.tooling;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;

/**
 * Entry point for the {@code ./gradlew flywayMigrate} task (S03-01) and the Kubernetes migration
 * Job (S15-10).
 *
 * <p>Applies schema migrations with the Flyway Java API using the exact same Flyway version that is
 * on the application runtime classpath (BOM-managed), so the migration step and the running service
 * can never diverge on the Flyway line. The connection comes from the system properties set by the
 * Gradle task ({@code flyway.url}, {@code flyway.username}, {@code flyway.password}); the task
 * resolves them from the {@code FLYWAY_*} environment variables with the Compose {@code local}
 * profile as default, so the task runs against the local Postgres out of the box and the
 * application source stays free of any hardcoded connection. The same three values are read from
 * the environment ({@code FLYWAY_URL}, {@code FLYWAY_USERNAME}, {@code FLYWAY_PASSWORD}) when no
 * system property is set — that is the contract the Kubernetes Job uses (the Job passes the Secret
 * by name only, never a value), so the local task and the Job can never diverge on the contract
 * either.
 *
 * <p>Migrations run as one explicit step (the Gradle task locally, a controlled Helm Job in
 * Kubernetes), never concurrently from several replicas and never on application startup.
 *
 * <p>The default Flyway location is {@code classpath:migration} (singular); the AgentFlow
 * migrations live under {@code classpath:migrations} (plural), matching {@code
 * spring.flyway.locations} in {@code application.yml} and the {@code migrations/} folder, so the
 * location is set explicitly here or the {@code ./gradlew flywayMigrate} task would find zero
 * migrations.
 */
public final class FlywayMigrate {

  private FlywayMigrate() {}

  public static void main(String[] args) {
    String url = property("flyway.url");
    String username = property("flyway.username");
    String password = property("flyway.password");
    if (url == null || username == null || password == null) {
      System.err.println(
          "Missing migration connection. Set -Dflyway.url, -Dflyway.username and -Dflyway.password, "
              + "or the FLYWAY_URL / FLYWAY_USERNAME / FLYWAY_PASSWORD environment variables "
              + "(the flywayMigrate task provides the -D flags from the FLYWAY_* environment variables).");
      System.exit(2);
      return;
    }

    Flyway flyway;
    try {
      flyway =
          Flyway.configure()
              .dataSource(url, username, password)
              .locations("classpath:migrations")
              .load();
      flyway.migrate();
    } catch (FlywayException e) {
      System.err.println("Flyway migration failed: " + e.getMessage());
      System.exit(1);
      return;
    }
    System.out.println("Flyway migration applied successfully.");
  }

  private static String property(String name) {
    String value = System.getProperty(name);
    if (value == null || value.isBlank()) {
      value = System.getenv(envName(name));
    }
    return (value == null || value.isBlank()) ? null : value;
  }

  // The environment-variable contract shared by the local Gradle task and the Kubernetes migration
  // Job: flyway.url -> FLYWAY_URL, flyway.username -> FLYWAY_USERNAME, flyway.password ->
  // FLYWAY_PASSWORD.
  private static String envName(String property) {
    return property.toUpperCase().replace('.', '_');
  }
}
