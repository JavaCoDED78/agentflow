package com.example.agentflow.workflowdefinition.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.ContainerDiagnostics;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PostgreSQL integration suite for the connection-pool lifecycle (S03-21).
 *
 * <p>The production pool ({@code DatabaseConfiguration}, S03-18) is a HikariDataSource built from
 * the typed {@code agentflow.database.pool.*} knobs. This suite proves what a real container shows
 * that unit tests cannot, on the same pinned {@code pgvector/pgvector:0.8.6-pg18} image as Compose:
 *
 * <ul>
 *   <li>the pool acquires and releases connections against the container;
 *   <li>after a connection is released, the pool reports {@code activeConnections = 0} — no
 *       connection leaks across the close of the {@link Connection};
 *   <li>closing the pool shuts it down cleanly — every subsequent {@code getConnection()} is
 *       rejected with an {@link java.sql.SQLException}, and the pool reports {@code isClosed()} —
 *       which is exactly the production shutdown path: a worker that exits closes the pool through
 *       the bean lifecycle;
 *   <li>closing a pool more than once is a no-op, the idempotent shutdown a lifecycle callback that
 *       runs twice would rely on.
 * </ul>
 *
 * <p>The pool is built with the same knobs and defaults the production bean uses (S03-18) — a
 * test-sized maximum size of 4 — and is never shared between tests. Pools are closed in
 * {@code @AfterEach} so a failing test never leaks a connection into the next one.
 */
@Testcontainers
class PoolShutdownIT {

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private HikariDataSource pool;

  private HikariDataSource buildPool() {
    HikariDataSource pool = new HikariDataSource();
    pool.setDriverClassName("org.postgresql.Driver");
    pool.setJdbcUrl(postgres.getJdbcUrl() + "?connectTimeout=10");
    pool.setUsername(postgres.getUsername());
    pool.setPassword(postgres.getPassword());
    pool.setPoolName("agentflow-pool-shutdown-test");
    // Same knobs as the production defaults (S03-18), at a test-sized pool.
    pool.setMaximumPoolSize(4);
    pool.setMinimumIdle(2);
    pool.setMaxLifetime(1_800_000L);
    pool.setConnectionTimeout(30_000L);
    pool.setValidationTimeout(5_000L);
    return pool;
  }

  @AfterEach
  void tearDownPool() {
    if (pool != null) {
      pool.close();
      pool = null;
    }
  }

  /**
   * The pool acquires a connection and, once the connection is closed, reports {@code
   * activeConnections = 0} — the connection is returned to the pool, not leaked.
   */
  @Test
  void pool_acquires_releases_and_reports_no_active_connections_after_release() {
    try {
      pool = buildPool();
      HikariPoolMXBean mxBean = null;
      // Acquire first: Hikari creates the pool lazily on the first getConnection().
      try (Connection connection = pool.getConnection();
          Statement statement = connection.createStatement()) {
        mxBean = pool.getHikariPoolMXBean();
        assertThat(mxBean).isNotNull();
        ResultSet rs = statement.executeQuery("SELECT 1");
        assertThat(rs.next()).isTrue();
        assertThat(mxBean.getActiveConnections()).isEqualTo(1);
        rs.close();
      }

      assertThat(mxBean.getActiveConnections()).isZero();
    } catch (Throwable t) {
      throw ContainerDiagnostics.withDiagnostics("pool acquire/release", t, postgres);
    }
  }

  /**
   * A closed pool rejects every subsequent connection, and the rejection is an {@link
   * java.sql.SQLException} — the failure mode a production caller sees when the pool has been shut
   * down under it.
   */
  @Test
  void a_closed_pool_rejects_every_subsequent_connection() {
    try {
      HikariDataSource closed = buildPool();
      closed.close();

      assertThat(closed.isClosed()).isTrue();
      assertThatThrownBy(closed::getConnection).isInstanceOf(java.sql.SQLException.class);
    } catch (Throwable t) {
      throw ContainerDiagnostics.withDiagnostics("pool shutdown", t, postgres);
    }
  }

  /**
   * Closing a pool more than once is a no-op — the shutdown path is idempotent, so a lifecycle
   * callback that runs twice does not throw.
   */
  @Test
  void closing_a_pool_twice_is_a_no_op() {
    try {
      HikariDataSource doubleClose = buildPool();
      doubleClose.close();
      doubleClose.close();

      assertThat(doubleClose.isClosed()).isTrue();
    } catch (Throwable t) {
      throw ContainerDiagnostics.withDiagnostics("double-close", t, postgres);
    }
  }
}
