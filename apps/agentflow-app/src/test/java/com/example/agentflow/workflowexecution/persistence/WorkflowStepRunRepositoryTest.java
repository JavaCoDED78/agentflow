package com.example.agentflow.workflowexecution.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.workflowexecution.domain.Checkpoint;
import com.example.agentflow.workflowexecution.domain.ConflictException;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import tools.jackson.databind.ObjectMapper;

/**
 * DB-free tests for the {@code workflow_step_runs} read / conditional-write path (S05-11). A step
 * stores no {@code tenant_id}: tenant isolation flows through the parent run, so every read and
 * write joins {@code workflow_runs} and filters by the parent's {@code tenant_id} in the SQL
 * (invariant 1 — a cross-tenant step is indistinguishable from a missing one). The step fence is
 * {@code lease_epoch} rather than an optimistic-lock version, so the conditional update guards by
 * status + lease_epoch and a zero-rows update becomes a {@link ConflictException} (invariant 4 /
 * fencing). DB-free: the {@link JdbcTemplate} is a mock, so the SQL and the bound arguments are
 * asserted directly.
 */
class WorkflowStepRunRepositoryTest {

  private static final ObjectMapper REF_MAPPER = new ObjectMapper();

  @Test
  @SuppressWarnings("unchecked")
  void find_state_joins_the_parent_run_and_scopes_by_tenant() throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "llm_plan";
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    when(jdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(Collections.emptyList());

    repo.findState(tenant, runId, stepKey);

    verify(jdbc).query(sql.capture(), any(RowMapper.class), args.capture());
    // tenant isolation is a JOIN + WHERE predicate, not a post-filter (invariant 1)
    assertThat(sql.getValue())
        .contains("JOIN workflow_runs r ON s.run_id = r.id")
        .contains("WHERE s.run_id = ? AND s.step_key = ? AND r.tenant_id = ?");
    assertThat(args.getValue()[0]).isEqualTo(runId);
    assertThat(args.getValue()[1]).isEqualTo(stepKey);
    assertThat(args.getValue()[2]).isEqualTo(tenant);
  }

  @Test
  void find_state_returns_empty_for_a_cross_tenant_step() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(Collections.emptyList());

    assertThat(repo.findState(UUID.randomUUID(), UUID.randomUUID(), "tool_call")).isEmpty();
  }

  @Test
  void transition_zero_rows_becomes_a_conflict() {
    // The lease fence moved (another worker renewed) or the parent run is a different tenant: the
    // guarded UPDATE affects no row and must not silently overwrite the current owner's state.
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(0);

    assertThatThrownBy(
            () ->
                repo.transition(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "tool_call",
                    WorkflowStepState.RUNNING,
                    5,
                    WorkflowStepState.SUCCEEDED))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining("lease epoch");
  }

  @Test
  @SuppressWarnings("unchecked")
  void transition_joins_the_parent_and_binds_status_lease_and_tenant() throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "tool_call";
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.transition(
        runId, tenant, stepKey, WorkflowStepState.RUNNING, 5, WorkflowStepState.SUCCEEDED);

    verify(jdbc).update(sql.capture(), setter.capture());
    assertThat(sql.getValue())
        .contains("FROM workflow_runs r")
        .contains("AND r.tenant_id = ? AND s.run_id = ? AND s.step_key = ?")
        .contains("AND s.status = ? AND s.lease_epoch = ?")
        // the attempt_started_at marker is managed in the same guarded write (invariant 6 /
        // ADR-011)
        .contains("attempt_started_at = CASE")
        // the S16-20 retry deadline follows the same CASE pattern in the same guarded write
        .contains("next_action_at = CASE WHEN ? THEN CAST(? AS timestamptz) ELSE NULL END");
    // drive the mocked setter so the bound arguments are recorded on the mock, then assert the
    // order
    setter.getValue().setValues(ps);
    // SET next | begin attempt | complete attempt | error class | error summary | retry deadline
    // (park flag + value) | WHERE parent tenant | WHERE run | WHERE step_key | WHERE expected
    // status | WHERE lease
    verify(ps).setString(1, WorkflowStepState.SUCCEEDED.name());
    verify(ps).setBoolean(2, false);
    verify(ps).setBoolean(3, true);
    // binds 4 and 5 are the (null here) error metadata from the 6-arg overload; bind 6 is the
    // RETRY_WAIT park flag (false here) and bind 7 the deadline value (null here);
    // tenant/run/step_key/expected status / lease follow at 8..12
    verify(ps).setBoolean(6, false);
    verify(ps).setNull(7, Types.TIMESTAMP_WITH_TIMEZONE);
    verify(ps).setObject(8, tenant);
    verify(ps).setObject(9, runId);
    verify(ps).setString(10, stepKey);
    verify(ps).setString(11, WorkflowStepState.RUNNING.name());
    verify(ps).setInt(12, 5);
  }

  @Test
  @SuppressWarnings("unchecked")
  void transition_records_the_error_class_and_safe_reason_with_a_coalesce_guard()
      throws SQLException {
    // Recording a fault binds the ErrorClass token (bind 4) and the redacted reason (bind 5); the
    // COALESCE writes them only when non-null so a later retry or success never clobbers the stored
    // error (invariant 4 / recovery — the error is set on the faulting transition, not the retry).
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID runId = UUID.randomUUID();
    UUID tenant = UUID.randomUUID();
    String stepKey = "tool_call";
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.transition(
        runId,
        tenant,
        stepKey,
        WorkflowStepState.RUNNING,
        5,
        WorkflowStepState.FAILED,
        "transient_infra",
        "java.net.ConnectException: connection refused");

    verify(jdbc).update(sql.capture(), setter.capture());
    assertThat(sql.getValue())
        .contains("error_code = COALESCE(?, error_code)")
        .contains("error_summary = COALESCE(?, error_summary)");
    // bind 4 is the ErrorClass token, bind 5 the redacted reason; the run is still scoped by
    // tenant,
    // run and step and guarded by the expected status + lease epoch (invariants 1 and 4)
    setter.getValue().setValues(ps);
    verify(ps).setString(1, WorkflowStepState.FAILED.name());
    verify(ps).setString(4, "transient_infra");
    verify(ps).setString(5, "java.net.ConnectException: connection refused");
    verify(ps).setInt(12, 5);
  }

  @Test
  @SuppressWarnings("unchecked")
  void transition_with_no_error_leaves_the_binds_null_so_a_prior_error_survives()
      throws SQLException {
    // A retry (RUNNING -> RETRY_WAIT) carries no error: binds 4 and 5 are null, so the COALESCE
    // keeps
    // the fault the previous failed attempt recorded instead of writing a bogus empty value.
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.transition(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "tool_call",
        WorkflowStepState.RUNNING,
        5,
        WorkflowStepState.RETRY_WAIT,
        null,
        null);

    verify(jdbc).update(anyString(), setter.capture());
    setter.getValue().setValues(ps);
    // binds 4 and 5 (error class / error summary) are null on a retry, so the COALESCE leaves the
    // fault the previous failed attempt recorded untouched
    verify(ps).setString(eq(4), isNull());
    verify(ps).setString(eq(5), isNull());
    // S16-20: entering RETRY_WAIT sets the park flag (bind 6); with no deadline value the CASE
    // still binds NULL (bind 7)
    verify(ps).setBoolean(eq(6), eq(true));
    verify(ps).setNull(eq(7), eq(Types.TIMESTAMP_WITH_TIMEZONE));
    // the run is still scoped and guarded exactly like any other step write (invariants 1 and 4)
    verify(ps).setObject(eq(8), any());
    verify(ps).setObject(eq(9), any());
    verify(ps).setString(eq(10), eq("tool_call"));
    verify(ps).setString(eq(11), eq(WorkflowStepState.RUNNING.name()));
    verify(ps).setInt(eq(12), eq(5));
  }

  @Test
  @SuppressWarnings("unchecked")
  void transition_into_retry_wait_binds_the_backoff_deadline() throws SQLException {
    // S16-20: a retryable fault parks the step in RETRY_WAIT with its backoff deadline — the
    // deadline rides the same conditional update as the state (one durable fact, invariants 3/4).
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);
    Instant deadline = Instant.parse("2026-12-13T00:00:02Z");

    repo.transition(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "tool_call",
        WorkflowStepState.RUNNING,
        5,
        WorkflowStepState.RETRY_WAIT,
        "transient_infra",
        "connection refused",
        deadline);

    verify(jdbc).update(sql.capture(), setter.capture());
    // the deadline column follows the attempt_started_at CASE pattern in the same guarded write
    assertThat(sql.getValue())
        .contains("next_action_at = CASE WHEN ? THEN CAST(? AS timestamptz) ELSE NULL END");
    setter.getValue().setValues(ps);
    // bind 6 is the park flag (true: the step enters RETRY_WAIT), bind 7 the deadline value
    verify(ps).setBoolean(6, true);
    verify(ps).setObject(7, OffsetDateTime.ofInstant(deadline, ZoneOffset.UTC));
  }

  @Test
  @SuppressWarnings("unchecked")
  void transition_leaving_retry_wait_clears_the_deadline() throws SQLException {
    // S16-20: leaving RETRY_WAIT (the re-drive to RUNNING, or a terminal outcome) clears the
    // deadline back to NULL — the column is non-NULL only while the step waits.
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.transition(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "tool_call",
        WorkflowStepState.RETRY_WAIT,
        5,
        WorkflowStepState.RUNNING,
        null,
        null,
        null);

    verify(jdbc).update(anyString(), setter.capture());
    setter.getValue().setValues(ps);
    // bind 6 is the park flag (false: the step leaves RETRY_WAIT), so the CASE clears the column;
    // bind 7 binds NULL (the value is unused when the flag is false)
    verify(ps).setBoolean(6, false);
    verify(ps).setNull(7, Types.TIMESTAMP_WITH_TIMEZONE);
  }

  @Test
  @SuppressWarnings("unchecked")
  void find_due_retry_wait_steps_selects_elapsed_deadlines_of_the_run() throws SQLException {
    // S16-20: the re-drive read — the run's RETRY_WAIT steps whose backoff deadline has elapsed
    // (SQL now(), the repository convention), scoped to the tenant through the run join
    // (invariant 1: the step row carries no tenant_id of its own) and ordered deterministically.
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    // drive the row mapper through a fake result set, so the query's mapping is asserted too
    when(jdbc.query(anyString(), any(RowMapper.class), any(), any()))
        .thenAnswer(
            inv -> {
              RowMapper<String> mapper = inv.getArgument(1);
              ResultSet rs = mock(ResultSet.class);
              when(rs.getString("step_key")).thenReturn("tool_call");
              return List.of(mapper.mapRow(rs, 0));
            });

    List<String> due = repo.findDueRetryWaitSteps(tenant, runId);

    assertThat(due).containsExactly("tool_call");
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(runId), eq(tenant));
    assertThat(sql.getValue())
        .contains("JOIN workflow_runs r")
        .contains("r.tenant_id = ?")
        .contains("status = 'RETRY_WAIT'")
        .contains("next_action_at IS NOT NULL")
        .contains("next_action_at <= now()")
        .contains("ORDER BY s.step_key");
  }

  /**
   * Asserts that {@code transition} binds the {@code attempt_started_at} marker for the {@code from
   * &rarr; to} pair. Bind 2 is {@code beginAttempt} (set when the step enters {@code RUNNING}),
   * bind 3 is {@code completeAttempt} (set when a {@code RUNNING} attempt reaches a terminal
   * outcome); the marker is otherwise left unchanged.
   */
  @SuppressWarnings("unchecked")
  private void assertMarker(
      WorkflowStepState from, WorkflowStepState to, boolean beginAttempt, boolean completeAttempt)
      throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.transition(UUID.randomUUID(), UUID.randomUUID(), "tool_call", from, 1, to);
    verify(jdbc).update(anyString(), setter.capture());
    setter.getValue().setValues(ps);
    verify(ps).setBoolean(2, beginAttempt);
    verify(ps).setBoolean(3, completeAttempt);
  }

  @Test
  void transition_into_running_records_the_attempt_begin_marker() throws SQLException {
    // PENDING -> READY -> RUNNING: the attempt begins at READY -> RUNNING, before the side effect
    assertMarker(WorkflowStepState.READY, WorkflowStepState.RUNNING, true, false);
  }

  @Test
  void transition_from_retry_wait_to_running_restarts_the_attempt_marker() throws SQLException {
    // RETRY_WAIT -> RUNNING starts a fresh attempt (the attempt number is bumped, S07-14 history)
    assertMarker(WorkflowStepState.RETRY_WAIT, WorkflowStepState.RUNNING, true, false);
  }

  @Test
  void transition_to_success_clears_the_attempt_marker() throws SQLException {
    assertMarker(WorkflowStepState.RUNNING, WorkflowStepState.SUCCEEDED, false, true);
  }

  @Test
  void transition_to_failed_clears_the_attempt_marker() throws SQLException {
    assertMarker(WorkflowStepState.RUNNING, WorkflowStepState.FAILED, false, true);
  }

  @Test
  void transition_to_cancelled_clears_the_attempt_marker() throws SQLException {
    assertMarker(WorkflowStepState.RUNNING, WorkflowStepState.CANCELLED, false, true);
  }

  @Test
  void transition_running_to_retry_wait_keeps_the_attempt_marker() throws SQLException {
    // RUNNING -> RETRY_WAIT is not a terminal outcome: the marker stays, so recovery still sees the
    // attempt as begun until it returns to RUNNING or reaches a terminal state
    assertMarker(WorkflowStepState.RUNNING, WorkflowStepState.RETRY_WAIT, false, false);
  }

  @Test
  void transition_running_to_waiting_for_approval_keeps_the_attempt_marker() throws SQLException {
    assertMarker(WorkflowStepState.RUNNING, WorkflowStepState.WAITING_FOR_APPROVAL, false, false);
  }

  @Test
  void transition_from_pending_never_sets_the_attempt_marker() throws SQLException {
    // not started: the marker must stay NULL on the PENDING -> READY edge
    assertMarker(WorkflowStepState.PENDING, WorkflowStepState.READY, false, false);
  }

  @Test
  @SuppressWarnings("unchecked")
  void save_checkpoint_joins_the_parent_and_guards_by_status_lease_and_tenant()
      throws SQLException {
    // A checkpoint write is guarded exactly like any other step write: the parent's tenant_id is
    // part of the JOIN WHERE (invariant 1), and the step must still be SUCCEEDED and still hold the
    // lease_epoch fence (invariant 5) before the redacted output is stored (S07-07).
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "calculator";
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(1);

    repo.saveCheckpoint(tenant, runId, stepKey, 3, Checkpoint.of("v7", "42"));

    verify(jdbc).update(sql.capture(), setter.capture());
    assertThat(sql.getValue())
        .contains("SET output_schema_version = ?, output_inline = ?")
        .contains("FROM workflow_runs r")
        .contains("AND r.tenant_id = ? AND s.run_id = ? AND s.step_key = ?")
        .contains("AND s.status = 'SUCCEEDED' AND s.lease_epoch = ?");
    setter.getValue().setValues(ps);
    verify(ps).setString(1, "v7");
    verify(ps).setString(2, "42");
    verify(ps).setObject(3, tenant);
    verify(ps).setObject(4, runId);
    verify(ps).setString(5, stepKey);
    verify(ps).setInt(6, 3);
  }

  @Test
  void save_checkpoint_zero_rows_becomes_a_conflict() {
    // The step is not SUCCEEDED, is gone, is a different tenant, or the lease fence moved: the
    // guarded UPDATE affects no row and must not silently write a bogus checkpoint (invariant 4).
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    when(jdbc.update(anyString(), any(PreparedStatementSetter.class))).thenReturn(0);

    assertThatThrownBy(
            () ->
                repo.saveCheckpoint(
                    UUID.randomUUID(), UUID.randomUUID(), "x", 1, Checkpoint.of("v", "y")))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining("SUCCEEDED");
  }

  @Test
  @SuppressWarnings("unchecked")
  void find_checkpoint_joins_the_parent_run_and_scopes_by_tenant() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "calculator";
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    when(jdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(Collections.emptyList());

    repo.findCheckpoint(tenant, runId, stepKey);

    verify(jdbc).query(sql.capture(), any(RowMapper.class), args.capture());
    // tenant isolation is a JOIN + WHERE predicate, not a post-filter (invariant 1)
    assertThat(sql.getValue())
        .contains("SELECT s.step_key, s.output_schema_version, s.output_inline, s.output_ref")
        .contains("JOIN workflow_runs r ON s.run_id = r.id")
        .contains("WHERE s.run_id = ? AND s.step_key = ? AND r.tenant_id = ?");
    assertThat(args.getValue()[0]).isEqualTo(runId);
    assertThat(args.getValue()[1]).isEqualTo(stepKey);
    assertThat(args.getValue()[2]).isEqualTo(tenant);
  }

  @Test
  void find_checkpoint_returns_empty_for_a_cross_tenant_step() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), any())).thenReturn(Collections.emptyList());

    assertThat(repo.findCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "tool_call")).isEmpty();
  }

  @Test
  void find_checkpoint_reads_the_stored_output_and_schema_version() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    List<CheckpointSnapshot> row =
        new ArrayList<>(Collections.singletonList(new CheckpointSnapshot("v3", "42")));
    doReturn(row).when(jdbc).query(sql.capture(), any(RowMapper.class), args.capture());

    assertThat(repo.findCheckpoint(UUID.randomUUID(), UUID.randomUUID(), "calculator"))
        .contains(new CheckpointSnapshot("v3", "42"));

    // The join reads only the checkpoint columns and is scoped to the step and its parent run's
    // tenant; the args are the step's run, the step key and the tenant (in that order).
    assertThat(sql.getValue())
        .contains("output_schema_version")
        .contains("output_inline")
        .contains("workflow_runs")
        .contains("tenant_id");
    assertThat(args.getValue()).hasSize(3);
  }

  @Test
  void save_external_checkpoint_persists_the_json_reference_and_fences_the_write()
      throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "calculator";
    PreparedStatement ps = mock(PreparedStatement.class);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<PreparedStatementSetter> setter =
        ArgumentCaptor.forClass(PreparedStatementSetter.class);
    doReturn(1).when(jdbc).update(anyString(), any(PreparedStatementSetter.class));
    ObjectReference reference =
        new ObjectReference(
            "agentflow-checkpoints",
            "checkpoints/" + tenant + "/" + runId + "/" + UUID.randomUUID(),
            "application/octet-stream",
            42,
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");

    repo.saveExternalCheckpoint(tenant, runId, stepKey, 3, "v7", reference);

    verify(jdbc).update(sql.capture(), setter.capture());
    assertThat(sql.getValue())
        .contains("output_ref = ?")
        .contains("output_inline = NULL")
        .contains("FROM workflow_runs r")
        .contains("AND s.status = 'SUCCEEDED' AND s.lease_epoch = ?");
    setter.getValue().setValues(ps);
    verify(ps).setString(1, "v7");
    ArgumentCaptor<String> refArg = ArgumentCaptor.forClass(String.class);
    verify(ps).setString(eq(2), refArg.capture());
    // the stored JSON decodes back to the same reference (the value the loader reads back)
    ObjectReference decoded = REF_MAPPER.readValue(refArg.getValue(), ObjectReference.class);
    assertThat(decoded).isEqualTo(reference);
    verify(ps).setObject(3, tenant);
    verify(ps).setObject(4, runId);
    verify(ps).setString(5, stepKey);
    verify(ps).setInt(6, 3);
  }

  @Test
  void save_external_checkpoint_zero_rows_becomes_a_conflict() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    doReturn(0).when(jdbc).update(anyString(), any(PreparedStatementSetter.class));

    assertThatThrownBy(
            () ->
                repo.saveExternalCheckpoint(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "x",
                    1,
                    "v",
                    new ObjectReference(
                        "agentflow-checkpoints",
                        "checkpoints/"
                            + UUID.randomUUID()
                            + "/"
                            + UUID.randomUUID()
                            + "/"
                            + UUID.randomUUID(),
                        "application/octet-stream",
                        0,
                        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")))
        .isInstanceOf(ConflictException.class)
        .hasMessageContaining("SUCCEEDED");
  }

  @Test
  @SuppressWarnings("unchecked")
  void find_step_id_joins_the_parent_run_and_scopes_by_tenant() throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "calculator";
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    doReturn(Collections.emptyList())
        .when(jdbc)
        .query(sql.capture(), any(RowMapper.class), args.capture());

    assertThat(repo.findStepId(tenant, runId, stepKey)).isEmpty();

    assertThat(sql.getValue())
        .contains("SELECT s.id")
        .contains("JOIN workflow_runs r ON s.run_id = r.id")
        .contains("AND s.step_key = ? AND r.tenant_id = ?");
    assertThat(args.getValue()[0]).isEqualTo(runId);
    assertThat(args.getValue()[1]).isEqualTo(stepKey);
    assertThat(args.getValue()[2]).isEqualTo(tenant);
  }

  @Test
  @SuppressWarnings("unchecked")
  void find_external_checkpoints_reads_the_stored_reference_and_scopes_by_tenant()
      throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    String key = "checkpoints/" + tenant + "/" + runId + "/" + stepRunId;
    ObjectReference reference =
        new ObjectReference(
            "agentflow-checkpoints",
            key,
            "application/octet-stream",
            42,
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    ResultSet rs = mock(ResultSet.class);
    when(rs.getString("step_key")).thenReturn("calculator");
    when(rs.getString("output_schema_version")).thenReturn("v3");
    when(rs.getString("output_ref")).thenReturn(REF_MAPPER.writeValueAsString(reference));
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    doAnswer(
            inv -> {
              RowMapper<Object> mapper = (RowMapper<Object>) inv.getArgument(1);
              return new ArrayList<>(Collections.singletonList(mapper.mapRow(rs, 1)));
            })
        .when(jdbc)
        .query(sql.capture(), any(RowMapper.class), args.capture());

    Map<String, CheckpointSnapshot> external = repo.findExternalCheckpoints(tenant, runId);

    assertThat(external).containsKey("calculator");
    CheckpointSnapshot snapshot = external.get("calculator");
    assertThat(snapshot.schemaVersion()).isEqualTo("v3");
    assertThat(snapshot.outputInline()).isNull();
    assertThat(snapshot.ref()).isPresent();
    assertThat(snapshot.ref().get()).isEqualTo(reference);
    assertThat(sql.getValue())
        .contains("output_ref")
        .contains("output_schema_version")
        .contains("JOIN workflow_runs r")
        .contains("tenant_id");
    assertThat(args.getValue()[0]).isEqualTo(runId);
    assertThat(args.getValue()[1]).isEqualTo(tenant);
  }

  @Test
  @SuppressWarnings("unchecked")
  void find_external_checkpoints_fails_loudly_on_an_undecodable_stored_reference()
      throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    ResultSet rs = mock(ResultSet.class);
    when(rs.getString("step_key")).thenReturn("calculator");
    when(rs.getString("output_schema_version")).thenReturn("v3");
    when(rs.getString("output_ref")).thenReturn("{not-json");
    doAnswer(
            inv -> {
              RowMapper<Object> mapper = (RowMapper<Object>) inv.getArgument(1);
              return new ArrayList<>(Collections.singletonList(mapper.mapRow(rs, 1)));
            })
        .when(jdbc)
        .query(anyString(), any(RowMapper.class), any(Object[].class));

    assertThatThrownBy(() -> repo.findExternalCheckpoints(UUID.randomUUID(), UUID.randomUUID()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("could not be decoded");
  }

  @Test
  @SuppressWarnings("unchecked")
  void find_checkpoint_decodes_a_stored_external_reference() throws SQLException {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    WorkflowStepRunRepository repo = new WorkflowStepRunRepository(jdbc);
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepRunId = UUID.randomUUID();
    ObjectReference reference =
        new ObjectReference(
            "agentflow-checkpoints",
            "checkpoints/" + tenant + "/" + runId + "/" + stepRunId,
            "application/octet-stream",
            42,
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    ResultSet rs = mock(ResultSet.class);
    when(rs.getString("step_key")).thenReturn("calculator");
    when(rs.getString("output_schema_version")).thenReturn("v3");
    when(rs.getString("output_inline")).thenReturn(null);
    when(rs.getString("output_ref")).thenReturn(REF_MAPPER.writeValueAsString(reference));
    doAnswer(
            inv -> {
              RowMapper<Object> mapper = (RowMapper<Object>) inv.getArgument(1);
              return new ArrayList<>(Collections.singletonList(mapper.mapRow(rs, 1)));
            })
        .when(jdbc)
        .query(anyString(), any(RowMapper.class), any(Object[].class));

    Optional<CheckpointSnapshot> found = repo.findCheckpoint(tenant, runId, "calculator");
    assertThat(found).isPresent();
    assertThat(found.get().ref()).contains(reference);
  }
}
