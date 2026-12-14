package com.example.agentflow.workflowexecution.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.workflowexecution.domain.ConflictException;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;

/**
 * DB-free tests for the {@code workflow_runs} read / conditional-write path (S05-11, the single
 * write path the run state travels through). They prove the two persistence-layer claims the
 * transition service depends on: the {@code tenant_id} filter is in the SQL itself (invariant 1 — a
 * cross-tenant id is indistinguishable from a missing row), and a zero-rows conditional update
 * becomes a {@link ConflictException} (invariant 4 — optimistic lock, one of two competing updates
 * never silently overwrites the other). DB-free: the {@link JdbcTemplate} is a mock, so the SQL and
 * the bound arguments are asserted directly, matching the {@code workflowdefinition} repository
 * test convention (a stubbed {@code JdbcTemplate} never runs the binds it is passed, so the setter
 * is driven against a real {@link PreparedStatement}).
 */
class WorkflowRunRepositoryTest {

  @Test
  @SuppressWarnings("unchecked")
  void find_state_binds_the_tenant_in_the_where_clause() throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowRunRepository repo = new WorkflowRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    when(jdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(Collections.emptyList());

    repo.findState(tenant, runId);

    verify(jdbc).query(sql.capture(), any(RowMapper.class), args.capture());
    // the tenant filter is part of the WHERE clause, so a cross-tenant id returns no row (invariant
    // 1)
    assertThat(sql.getValue()).contains("WHERE id = ? AND tenant_id = ?");
    // the id is bound first (the aggregate id), the tenant second (the scope)
    assertThat(args.getValue()[0]).isEqualTo(runId);
    assertThat(args.getValue()[1]).isEqualTo(tenant);
  }

  @Test
  void find_state_returns_empty_for_a_cross_tenant_run() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowRunRepository repo = new WorkflowRunRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(Collections.emptyList());

    assertThat(repo.findState(UUID.randomUUID(), UUID.randomUUID())).isEmpty();
  }

  @Test
  void transition_zero_rows_becomes_a_conflict() {
    // Another writer already moved the run (stale optimistic version): the guarded UPDATE affects
    // no
    // row and must not silently overwrite the current state (invariant 4).
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowRunRepository repo = new WorkflowRunRepository(jdbc);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(0);

    assertThatThrownBy(
            () ->
                repo.transition(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    WorkflowRunState.QUEUED,
                    0,
                    0,
                    WorkflowRunState.RUNNING))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining("out of date");
  }

  @Test
  @SuppressWarnings("unchecked")
  void transition_is_a_tenant_status_and_version_conditional_update() throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowRunRepository repo = new WorkflowRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.transition(runId, tenant, WorkflowRunState.QUEUED, 0, 0, WorkflowRunState.RUNNING);

    verify(jdbc).update(sql.capture(), setter.capture());
    // SET status + optimistic-version bump, WHERE id + tenant + status + version + lease_epoch
    // (conditional update fenced on the optimistic version AND the run lease_epoch, S07-05)
    assertThat(sql.getValue())
        .contains("SET status = ?, version = version + 1, updated_at = now()")
        .contains("WHERE id = ? AND tenant_id = ? AND status = ? AND version = ?")
        .contains("AND lease_epoch = ?");
    // SET next | WHERE id | WHERE tenant | WHERE expected status | WHERE expected version | WHERE
    // expected lease_epoch (the stale-owner guard)
    // drive the mocked setter so the bound arguments are recorded on the mock, then assert the
    // order
    setter.getValue().setValues(ps);
    verify(ps).setString(1, WorkflowRunState.RUNNING.name());
    verify(ps).setObject(2, runId);
    verify(ps).setObject(3, tenant);
    verify(ps).setString(4, WorkflowRunState.QUEUED.name());
    verify(ps).setInt(5, 0);
    verify(ps).setInt(6, 0);
  }

  @Test
  @SuppressWarnings("unchecked")
  void create_inserts_a_queued_run_against_the_pinned_version() throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowRunRepository repo = new WorkflowRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID version = UUID.randomUUID();
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    UUID key = UUID.randomUUID();
    String fingerprint = "abcdef0123";
    String actor = "alice";
    // S16-21: the effective request traceparent is stored with the row (verbatim, correlation
    // only).
    String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    UUID created = repo.create(runId, tenant, version, key, fingerprint, actor, traceparent);

    verify(jdbc).update(sql.capture(), setter.capture());
    // one creation path: a single INSERT of a QUEUED run with attempt 1 (S06-05), carrying the
    // idempotency key, its payload fingerprint, the actor (S06-06) and the request traceparent
    // (S16-21); status/attempt are literals
    assertThat(sql.getValue())
        .contains(
            "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status, attempt, "
                + "idempotency_key, idempotency_fingerprint, created_by, request_traceparent)")
        .contains("VALUES (?, ?, ?, 'QUEUED', 1, ?, ?, ?, ?)");
    setter.getValue().setValues(ps);
    verify(ps).setObject(1, runId);
    verify(ps).setObject(2, tenant);
    verify(ps).setObject(3, version);
    verify(ps).setObject(4, key);
    verify(ps).setString(5, fingerprint);
    verify(ps).setString(6, actor);
    verify(ps).setString(7, traceparent);
    assertThat(created).isEqualTo(runId);
  }

  @Test
  @SuppressWarnings("unchecked")
  void create_without_a_traceparent_binds_the_column_to_null() throws SQLException {
    // The convenience overload (the call sites that predate the S16-21 single-trace continuity):
    // a NULL request_traceparent — the worker's root-span fallback for legacy/untraced runs.
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowRunRepository repo = new WorkflowRunRepository(jdbc);
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.create(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), null, null, "alice");

    verify(jdbc).update(anyString(), setter.capture());
    setter.getValue().setValues(ps);
    verify(ps).setNull(7, Types.VARCHAR);
  }

  @Test
  @SuppressWarnings("unchecked")
  void find_run_maps_the_request_traceparent_into_the_view() throws SQLException {
    // S16-21: the worker's run load (findRun) carries the persisted request traceparent so it can
    // restore the step-span parent (one trace per run).
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowRunRepository repo = new WorkflowRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID version = UUID.randomUUID();
    OffsetDateTime createdAt = OffsetDateTime.now();
    String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    // The query takes two varargs (runId, tenantId): one matcher per vararg element.
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any()))
        .thenAnswer(
            inv -> {
              RowMapper<RunView> mapper = inv.getArgument(1);
              ResultSet rs = mock(ResultSet.class);
              when(rs.getObject("id")).thenReturn(runId);
              when(rs.getObject("workflow_version_id")).thenReturn(version);
              when(rs.getString("status")).thenReturn(WorkflowRunState.QUEUED.name());
              when(rs.getInt("attempt")).thenReturn(1);
              when(rs.getObject("created_at", OffsetDateTime.class)).thenReturn(createdAt);
              when(rs.getString("request_traceparent")).thenReturn(traceparent);
              return List.of(mapper.mapRow(rs, 0));
            });

    RunView view = repo.findRun(tenant, runId).orElseThrow();

    // The traceparent column is part of the SELECT and mapped into the view.
    verify(jdbc).query(sql.capture(), any(RowMapper.class), any(), any());
    assertThat(sql.getValue()).contains("request_traceparent");
    assertThat(view.runId()).isEqualTo(runId);
    assertThat(view.workflowVersionId()).isEqualTo(version);
    assertThat(view.status()).isEqualTo(WorkflowRunState.QUEUED);
    assertThat(view.attempt()).isEqualTo(1);
    assertThat(view.createdAt()).isEqualTo(createdAt);
    assertThat(view.requestTraceparent()).isEqualTo(traceparent);
  }
}
