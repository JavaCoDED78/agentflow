package com.example.agentflow.config;

import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;

/**
 * Database health indicator (S15-30).
 *
 * <p>Probes the {@link DataSource} with a cheap round-trip ({@code SELECT 1}) through a direct
 * connection. This is a <em>fail-closed</em> check: a down database reports {@link
 * Health.Builder#down()} so the readiness probe fails — the API is never Ready for DB-dependent
 * operations while the database cannot be reached. The check is bounded by the pool's own borrow
 * timeout (the typed {@code agentflow.database.pool.connection-timeout-seconds}) and by the
 * readiness probe's own timeout; an exception — unreachable host, exhausted pool, slow server —
 * turns the indicator DOWN via {@link AbstractHealthIndicator}.
 *
 * <p>Deliberately NOT part of the liveness group: a short database outage removes the pod from
 * rotation (readiness) without restarting it (liveness stays process-level), which is the
 * documented contract — an unavailable database is never treated as a crash. The indicator is only
 * created when the database is wired ({@code agentflow.database.enabled=true}), so the contributor
 * exists exactly alongside the pool and the readiness group that references it.
 */
public class DatabaseHealthIndicator extends AbstractHealthIndicator {

  private static final Logger log = LoggerFactory.getLogger(DatabaseHealthIndicator.class);

  private final DataSource dataSource;

  /**
   * Create the indicator over the given pool.
   *
   * @param dataSource the shared pool created by {@link DatabaseConfiguration}
   */
  public DatabaseHealthIndicator(DataSource dataSource) {
    this.dataSource = dataSource;
  }

  @Override
  protected void doHealthCheck(Health.Builder builder) throws Exception {
    long started = System.nanoTime();
    try (java.sql.Connection connection = dataSource.getConnection()) {
      // A cheap, bounded round-trip through the pooled connection: acquire a connection, run a
      // single trivial query, close. The exception path (refused, timed out, exhausted pool) is
      // handled by AbstractHealthIndicator as down.
      try (java.sql.Statement statement = connection.createStatement();
          java.sql.ResultSet resultSet = statement.executeQuery("SELECT 1")) {
        resultSet.next();
      }
      long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
      builder.up().withDetail("message", "reachable").withDetail("elapsed-ms", elapsedMs);
    } catch (Exception e) {
      // Never log the connection string / username / password — only the class name.
      log.debug("database health check failed: {}", e.getClass().getSimpleName());
      throw e;
    }
  }
}
