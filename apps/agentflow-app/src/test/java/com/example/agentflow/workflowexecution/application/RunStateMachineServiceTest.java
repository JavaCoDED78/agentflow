package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.common.ErrorClass;
import com.example.agentflow.messaging.application.WorkflowEventService;
import com.example.agentflow.workflowexecution.domain.ConflictException;
import com.example.agentflow.workflowexecution.domain.RetryPolicy;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import com.example.agentflow.workflowexecution.persistence.RunStateSnapshot;
import com.example.agentflow.workflowexecution.persistence.StepStateSnapshot;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepAttemptHistoryRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the single run/step transition service (S05-11, the {@code
 * RunStateMachineService}).
 *
 * <p>The acceptance criterion for S05-11 is that an ordinary application service cannot bypass the
 * state machine: the only method that changes a run or step status is {@code
 * RunStateMachineService}, and every call runs the domain gate before the conditional update and
 * appends the transition fact only after the update succeeds. These tests exercise that service end
 * to end at the application boundary, DB-free: the two repositories and the {@link
 * WorkflowEventService} are mocked, so the reads, the transition gate, the conditional write and
 * the event append are asserted directly (matching the DB-free {@code messaging} suite convention).
 *
 * <p>The service maps the domain and persistence outcomes to permanent HTTP errors: {@code 404} for
 * a run/step that does not match {@code (tenant, id)}, {@code 400} for a forbidden or {@code null}
 * transition (the state machine gate), {@code 409} for a conditional update that matched no row
 * (another writer won the transition), and {@code 503} when no database is configured.
 */
class RunStateMachineServiceTest {

  private final WorkflowRunRepository runRepository = mock(WorkflowRunRepository.class);
  private final WorkflowStepRunRepository stepRepository = mock(WorkflowStepRunRepository.class);
  private final WorkflowStepAttemptHistoryRepository attemptHistoryRepository =
      mock(WorkflowStepAttemptHistoryRepository.class);
  private final WorkflowEventService eventService = mock(WorkflowEventService.class);

  private RunStateMachineService service;

  @BeforeEach
  void setUp() {
    service = new RunStateMachineService(runRepository, stepRepository, null, eventService, null);
  }

  // ---------------------------------------------------------------------------
  // Run transitions: the run-level half of the single transition service
  // ---------------------------------------------------------------------------

  @Test
  void transition_run_reads_asserts_updates_and_appends_event_in_order() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.QUEUED, 0, 0)));

    WorkflowRunState result =
        service.transitionRun(tenant, runId, WorkflowRunState.RUNNING, "run.running", null);

    assertThat(result).isEqualTo(WorkflowRunState.RUNNING);

    // the gate runs, then the conditional update, then the event append — the event is the
    // durable fact of the transition, appended only after the conditional update is applied
    verify(runRepository).findState(tenant, runId);
    verify(runRepository)
        .transition(runId, tenant, WorkflowRunState.QUEUED, 0, 0, WorkflowRunState.RUNNING);
    verify(eventService).append(tenant, runId, null, "run.running", "prior=QUEUED new=RUNNING");
  }

  @Test
  void transition_run_appends_the_actor_in_the_event_payload_when_supplied() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.RUNNING, 3, 0)));

    service.transitionRun(tenant, runId, WorkflowRunState.SUCCEEDED, "run.succeeded", "alice");

    verify(eventService)
        .append(tenant, runId, null, "run.succeeded", "prior=RUNNING new=SUCCEEDED (actor=alice)");
  }

  @Test
  void transition_run_forbidden_transition_is_a_400_the_state_machine_cannot_be_bypassed() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    // SUCCEEDED is terminal: a re-delivered event must not move it again (the gate holds).
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.SUCCEEDED, 7, 0)));

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionRun(
                    tenant, runId, WorkflowRunState.RUNNING, "run.running", null));

    // the conditional update is never reached: the domain gate refused before any write
    verify(runRepository, never()).transition(any(), any(), any(), anyInt(), anyInt(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  @Test
  void transition_run_null_target_state_is_a_400() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.QUEUED, 0, 0)));

    ResponseStatusException ex =
        expectException(() -> service.transitionRun(tenant, runId, null, "run.running", null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  @Test
  void transition_run_unknown_run_is_a_404_cross_tenant_is_indistinguishable_from_missing() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId)).thenReturn(Optional.empty());

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionRun(
                    tenant, runId, WorkflowRunState.RUNNING, "run.running", null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void transition_run_conditional_update_conflict_is_a_409() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.QUEUED, 0, 0)));
    doThrow(new ConflictException("run " + runId + " is out of date"))
        .when(runRepository)
        .transition(any(), any(), any(), eq(0), eq(0), any());

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionRun(
                    tenant, runId, WorkflowRunState.RUNNING, "run.running", null));

    // the event is not appended when the conditional update is refused — no divergent history
    verify(eventService, never()).append(any(), any(), any(), any(), any());
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
  }

  @Test
  void transition_run_no_database_is_a_503_not_a_silent_no_op() {
    RunStateMachineService noDb =
        new RunStateMachineService(null, stepRepository, null, eventService, null);

    ResponseStatusException ex =
        expectException(
            () ->
                noDb.transitionRun(
                    UUID.randomUUID(), UUID.randomUUID(), WorkflowRunState.RUNNING, "x", null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }

  // ---------------------------------------------------------------------------
  // Step transitions: the step-level half of the single transition service
  // ---------------------------------------------------------------------------

  @Test
  void transition_step_reads_asserts_updates_and_appends_a_scoped_event_in_order() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "llm_plan";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.PENDING, 2)));

    WorkflowStepState result =
        service.transitionStep(
            tenant, runId, stepKey, WorkflowStepState.READY, "step.running", null);

    assertThat(result).isEqualTo(WorkflowStepState.READY);

    verify(stepRepository).findState(tenant, runId, stepKey);
    verify(stepRepository)
        .transition(runId, tenant, stepKey, WorkflowStepState.PENDING, 2, WorkflowStepState.READY);
    // the event is scoped to the step own row (step_run_id set) and names the graph node
    verify(eventService)
        .append(tenant, runId, stepId, "step.running", "step=llm_plan prior=PENDING new=READY");
  }

  @Test
  void transition_step_forbidden_transition_is_a_400() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.SUCCEEDED, 1)));

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionStep(
                    tenant, runId, stepKey, WorkflowStepState.RUNNING, "step.running", null));

    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
  }

  @Test
  void transition_step_missing_step_is_a_404() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey)).thenReturn(Optional.empty());

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionStep(
                    tenant, runId, stepKey, WorkflowStepState.RUNNING, "step.running", null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void transition_step_conditional_update_conflict_is_a_409() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));
    doThrow(new ConflictException("step out of date"))
        .when(stepRepository)
        .transition(any(), any(), any(), any(), anyInt(), any());

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionStep(
                    tenant, runId, stepKey, WorkflowStepState.SUCCEEDED, "step.succeeded", null));

    verify(eventService, never()).append(any(), any(), any(), any(), any());
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
  }

  @Test
  void transition_step_records_the_error_class_and_appends_it_to_the_event_for_a_fault() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    String errorToken = ErrorClass.TRANSIENT_INFRA.errorClass();
    String safeReason = "connection refused";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 5)));

    WorkflowStepState result =
        service.transitionStep(
            tenant,
            runId,
            stepKey,
            WorkflowStepState.FAILED,
            "step.failed",
            errorToken,
            safeReason);

    assertThat(result).isEqualTo(WorkflowStepState.FAILED);
    // the error metadata rides the same conditional update as the step state (one durable fact);
    // a terminal fault carries no retry deadline (S16-20: the column is non-NULL only in
    // RETRY_WAIT)
    verify(stepRepository)
        .transition(
            runId,
            tenant,
            stepKey,
            WorkflowStepState.RUNNING,
            5,
            WorkflowStepState.FAILED,
            errorToken,
            safeReason,
            null);
    // the event names the fault so the history is self-describing (S07-11)
    verify(eventService)
        .append(
            tenant,
            runId,
            stepId,
            "step.failed",
            "step=tool_call prior=RUNNING new=FAILED error=transient_infra");
  }

  @Test
  void transition_step_records_no_error_class_on_a_normal_retry_transition() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RETRY_WAIT, 5)));

    // a retry re-runs the step; no new fault is classified, so no error metadata is written
    service.transitionStep(
        tenant, runId, stepKey, WorkflowStepState.RUNNING, "step.running", null, null);

    verify(stepRepository)
        .transition(
            runId,
            tenant,
            stepKey,
            WorkflowStepState.RETRY_WAIT,
            5,
            WorkflowStepState.RUNNING,
            null,
            null,
            null);
    // no error class: the payload carries no trailing "error=" segment
    verify(eventService)
        .append(
            tenant, runId, stepId, "step.running", "step=tool_call prior=RETRY_WAIT new=RUNNING");
  }

  @Test
  @SuppressWarnings("unchecked")
  void a_retryable_fault_parks_the_step_with_its_backoff_deadline() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    String errorToken = ErrorClass.TRANSIENT_INFRA.errorClass();
    String safeReason = "connection refused";
    Instant now = Instant.parse("2026-12-13T00:00:00Z");
    Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
    // jitter off: the backoff is exactly the policy's delay, so the deadline is deterministic
    RetryPolicy policy =
        RetryPolicy.of(3, Duration.ofSeconds(2), 2.0, Duration.ofSeconds(60), false);
    ObjectProvider<RetryPolicy> retryPolicies = mock(ObjectProvider.class);
    when(retryPolicies.getIfAvailable(any())).thenReturn(policy);
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 5)));
    // the failed attempt is the attempt history's MAX (the step row's attempt column is
    // write-once and never the retry number)
    when(attemptHistoryRepository.findMaxAttempt(runId, stepKey)).thenReturn(1);
    RunStateMachineService svc =
        new RunStateMachineService(
            runRepository,
            stepRepository,
            attemptHistoryRepository,
            eventService,
            null,
            null,
            fixedClock,
            retryPolicies);

    WorkflowStepState result =
        svc.transitionStep(
            tenant,
            runId,
            stepKey,
            WorkflowStepState.RETRY_WAIT,
            "step.retry_wait",
            errorToken,
            safeReason,
            5);

    assertThat(result).isEqualTo(WorkflowStepState.RETRY_WAIT);
    // the deadline rides the same conditional update as the step state (S16-20, invariants 3/4):
    // the fixed clock + the first retry's backoff (2 s, jitter off) give the exact deadline
    verify(attemptHistoryRepository).findMaxAttempt(runId, stepKey);
    verify(stepRepository)
        .transition(
            runId,
            tenant,
            stepKey,
            WorkflowStepState.RUNNING,
            5,
            WorkflowStepState.RETRY_WAIT,
            errorToken,
            safeReason,
            now.plusMillis(2000));
    // the event names the fault so the history is self-describing (S07-11)
    verify(eventService)
        .append(
            tenant,
            runId,
            stepId,
            "step.retry_wait",
            "step=tool_call prior=RUNNING new=RETRY_WAIT error=transient_infra");
  }

  @Test
  @SuppressWarnings("unchecked")
  void a_terminal_fault_writes_no_retry_deadline() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    Instant now = Instant.parse("2026-12-13T00:00:00Z");
    Clock fixedClock = Clock.fixed(now, ZoneOffset.UTC);
    RetryPolicy policy =
        RetryPolicy.of(3, Duration.ofSeconds(2), 2.0, Duration.ofSeconds(60), false);
    ObjectProvider<RetryPolicy> retryPolicies = mock(ObjectProvider.class);
    when(retryPolicies.getIfAvailable(any())).thenReturn(policy);
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 5)));
    RunStateMachineService svc =
        new RunStateMachineService(
            runRepository,
            stepRepository,
            attemptHistoryRepository,
            eventService,
            null,
            null,
            fixedClock,
            retryPolicies);

    svc.transitionStep(
        tenant,
        runId,
        stepKey,
        WorkflowStepState.FAILED,
        "step.failed",
        ErrorClass.TRANSIENT_INFRA.errorClass(),
        "validation error",
        5);

    // a terminal fault leaves no deadline behind (the step will never re-drive) and never
    // consults the attempt history for one
    verify(stepRepository)
        .transition(
            runId,
            tenant,
            stepKey,
            WorkflowStepState.RUNNING,
            5,
            WorkflowStepState.FAILED,
            ErrorClass.TRANSIENT_INFRA.errorClass(),
            "validation error",
            null);
    verify(attemptHistoryRepository, never()).findMaxAttempt(any(), anyString());
  }

  @Test
  void transition_step_no_database_is_a_503() {
    RunStateMachineService noDb =
        new RunStateMachineService(runRepository, null, null, eventService, null);

    ResponseStatusException ex =
        expectException(
            () ->
                noDb.transitionStep(
                    UUID.randomUUID(),
                    UUID.randomUUID(),
                    "k",
                    WorkflowStepState.RUNNING,
                    "x",
                    null));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }

  // ---------------------------------------------------------------------------
  // Claimed-epoch (fencing) variants - the worker's write boundary (S14-06)
  // ---------------------------------------------------------------------------

  @Test
  void transition_run_claimed_epoch_fences_the_conditional_update_on_the_claimed_epoch() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.RUNNING, 3, 4)));

    // the claimed epoch matches the row: the update is fenced on the claim
    service.transitionRun(
        tenant, runId, WorkflowRunState.SUCCEEDED, "run.finished", "agentflow-worker", 4);

    verify(runRepository)
        .transition(runId, tenant, WorkflowRunState.RUNNING, 3, 4, WorkflowRunState.SUCCEEDED);
  }

  @Test
  void transition_run_claimed_epoch_conflict_is_a_409_before_the_conditional_update() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    // a competing worker re-claimed the run and bumped the fence: the stale owner's write must be
    // refused before any update runs - the claim returned 3, the row now fences on 4
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.RUNNING, 3, 4)));

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionRun(
                    tenant,
                    runId,
                    WorkflowRunState.SUCCEEDED,
                    "run.finished",
                    "agentflow-worker",
                    3));

    verify(runRepository, never()).transition(any(), any(), any(), anyInt(), anyInt(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
  }

  @Test
  void transition_run_claimed_epoch_not_positive_is_an_illegal_argument() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.RUNNING, 3, 4)));

    assertThatThrownBy(
            () ->
                service.transitionRun(
                    tenant,
                    runId,
                    WorkflowRunState.SUCCEEDED,
                    "run.finished",
                    "agentflow-worker",
                    0))
        .isInstanceOf(IllegalArgumentException.class);

    verify(runRepository, never()).transition(any(), any(), any(), anyInt(), anyInt(), any());
  }

  @Test
  void
      transition_run_fault_variant_claimed_epoch_conflict_is_a_409_before_the_conditional_update() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    when(runRepository.findState(tenant, runId))
        .thenReturn(Optional.of(new RunStateSnapshot(WorkflowRunState.RUNNING, 3, 4)));

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionRun(
                    tenant,
                    runId,
                    WorkflowRunState.FAILED,
                    "run.limit-exceeded",
                    "agentflow-worker",
                    "limit_exceeded",
                    "run past wall clock",
                    3));

    verify(runRepository, never()).transition(any(), any(), any(), anyInt(), anyInt(), any());
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
  }

  @Test
  void transition_step_claimed_epoch_fences_the_conditional_update_on_the_claimed_epoch() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));

    service.transitionStep(
        tenant,
        runId,
        stepKey,
        WorkflowStepState.SUCCEEDED,
        "step.succeeded",
        "agentflow-worker",
        4);

    verify(stepRepository)
        .transition(
            runId, tenant, stepKey, WorkflowStepState.RUNNING, 4, WorkflowStepState.SUCCEEDED);
  }

  @Test
  void transition_step_claimed_epoch_conflict_is_a_409_before_the_conditional_update_and_event() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // the re-claim bumped the fence: the stale owner's write is refused before any update runs
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));

    ResponseStatusException ex =
        expectException(
            () ->
                service.transitionStep(
                    tenant,
                    runId,
                    stepKey,
                    WorkflowStepState.SUCCEEDED,
                    "step.succeeded",
                    "agentflow-worker",
                    3));

    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
  }

  @Test
  void
      transition_step_fault_variant_claimed_epoch_fences_the_conditional_update_on_the_claimed_epoch() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    String errorToken = ErrorClass.TRANSIENT_INFRA.errorClass();
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));

    service.transitionStep(
        tenant,
        runId,
        stepKey,
        WorkflowStepState.RETRY_WAIT,
        "step.retry_wait",
        errorToken,
        "connection refused",
        4);

    // S16-20: the fault variant rides the 9-arg transition overload — the 9th bind is the retry
    // deadline, non-null when the target is RETRY_WAIT; its exact value depends on the system
    // clock, so it is matched loosely here (the deadline itself is asserted with a fixed clock in
    // a_retryable_fault_parks_the_step_with_its_backoff_deadline)
    verify(stepRepository)
        .transition(
            eq(runId),
            eq(tenant),
            eq(stepKey),
            eq(WorkflowStepState.RUNNING),
            eq(4),
            eq(WorkflowStepState.RETRY_WAIT),
            eq(errorToken),
            eq("connection refused"),
            any());
  }

  @Test
  void transition_step_claimed_epoch_not_positive_is_an_illegal_argument() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(
                new StepStateSnapshot(UUID.randomUUID().toString(), WorkflowStepState.RUNNING, 4)));

    assertThatThrownBy(
            () ->
                service.transitionStep(
                    tenant,
                    runId,
                    stepKey,
                    WorkflowStepState.SUCCEEDED,
                    "step.succeeded",
                    "agentflow-worker",
                    0))
        .isInstanceOf(IllegalArgumentException.class);

    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
  }

  // ---------------------------------------------------------------------------
  // Re-claim reconciliation of orphaned in-flight steps (S16-04, G1 / ADR-031)
  // ---------------------------------------------------------------------------

  @Test
  void reconcile_requeues_an_orphaned_running_step_and_closes_its_attempt_as_incomplete() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // the crash window: the step was RUNNING when its owner died, so its attempt never concluded
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    boolean requeued = svc.reconcileOrphanedStep(tenant, runId, stepKey, "agentflow-worker", 4);

    assertThat(requeued).isTrue();
    // the orphan moves back to PENDING through the conditional update, fenced on the claim
    verify(stepRepository)
        .transition(
            runId, tenant, stepKey, WorkflowStepState.RUNNING, 4, WorkflowStepState.PENDING);
    // the killed attempt is closed as INCOMPLETE in the history - never as a fabricated success
    verify(attemptHistoryRepository)
        .concludeAttempt(tenant, runId, stepKey, "INCOMPLETE", null, null);
    // the re-queue is an auditable fact scoped to the step's own row
    verify(eventService)
        .append(
            tenant,
            runId,
            stepId,
            "step.requeued",
            "step=tool_call prior=RUNNING new=PENDING (actor=agentflow-worker)");
    // reconciliation never opens a new attempt: the re-drive begins it through the normal path
    verify(attemptHistoryRepository, never()).beginAttempt(any(), any(), any(), any());
  }

  @Test
  void reconcile_requeues_an_orphaned_ready_step_without_touching_the_attempt_history() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // the other crash window: the step was READY (the resolver committed PENDING -> READY) when
    // its owner died before the READY -> RUNNING commit, so no attempt ever started
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.READY, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    boolean requeued = svc.reconcileOrphanedStep(tenant, runId, stepKey, "agentflow-worker", 4);

    assertThat(requeued).isTrue();
    verify(stepRepository)
        .transition(runId, tenant, stepKey, WorkflowStepState.READY, 4, WorkflowStepState.PENDING);
    // a READY orphan never started an attempt: no history row is concluded or begun
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    verify(attemptHistoryRepository, never()).beginAttempt(any(), any(), any(), any());
    verify(eventService)
        .append(
            tenant,
            runId,
            stepId,
            "step.requeued",
            "step=tool_call prior=READY new=PENDING (actor=agentflow-worker)");
  }

  @Test
  void reconcile_refuses_a_stale_owner_before_any_write() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // the row fences on epoch 4 (the re-claiming owner's claim); a stale owner passes epoch 3
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    ResponseStatusException ex =
        expectException(() -> svc.reconcileOrphanedStep(tenant, runId, stepKey, "stale-worker", 3));

    // invariant 5: the stale owner is refused before any write - no state change, no history,
    // no event; only the current lease holder reconciles its run's orphans
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void reconcile_is_a_noop_for_an_already_pending_step() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // a repeat pass after a successful reconcile: the orphan is PENDING again, nothing to re-queue
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.PENDING, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    boolean requeued = svc.reconcileOrphanedStep(tenant, runId, stepKey, "agentflow-worker", 4);

    // idempotent: a re-claim may run the pass repeatedly; an already-PENDING step is a no-op
    assertThat(requeued).isFalse();
    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void reconcile_is_a_noop_for_terminal_paused_and_retry_waiting_steps() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    // only a genuinely in-flight step can be orphaned at re-claim: terminal, approval-paused and
    // retry-waiting steps are owned by the state machine, not by a dead worker
    when(stepRepository.findState(tenant, runId, "done"))
        .thenReturn(
            Optional.of(
                new StepStateSnapshot(
                    UUID.randomUUID().toString(), WorkflowStepState.SUCCEEDED, 4)));
    when(stepRepository.findState(tenant, runId, "paused"))
        .thenReturn(
            Optional.of(
                new StepStateSnapshot(
                    UUID.randomUUID().toString(), WorkflowStepState.WAITING_FOR_APPROVAL, 4)));
    when(stepRepository.findState(tenant, runId, "retry"))
        .thenReturn(
            Optional.of(
                new StepStateSnapshot(
                    UUID.randomUUID().toString(), WorkflowStepState.RETRY_WAIT, 4)));
    when(stepRepository.findState(tenant, runId, "cancelled"))
        .thenReturn(
            Optional.of(
                new StepStateSnapshot(
                    UUID.randomUUID().toString(), WorkflowStepState.CANCELLED, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    assertThat(svc.reconcileOrphanedStep(tenant, runId, "done", "agentflow-worker", 4)).isFalse();
    assertThat(svc.reconcileOrphanedStep(tenant, runId, "paused", "agentflow-worker", 4)).isFalse();
    assertThat(svc.reconcileOrphanedStep(tenant, runId, "retry", "agentflow-worker", 4)).isFalse();
    assertThat(svc.reconcileOrphanedStep(tenant, runId, "cancelled", "agentflow-worker", 4))
        .isFalse();
    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void reconcile_a_step_of_another_tenant_is_a_404_indistinguishable_from_missing() {
    UUID runId = UUID.randomUUID();
    UUID otherTenant = UUID.randomUUID();
    String stepKey = "tool_call";
    // invariant 1: the tenant-scoped read finds nothing - a foreign step is indistinguishable
    // from a missing one, and no write is ever attempted for it
    when(stepRepository.findState(otherTenant, runId, stepKey)).thenReturn(Optional.empty());
    RunStateMachineService svc = serviceWithAttemptHistory();

    ResponseStatusException ex =
        expectException(
            () -> svc.reconcileOrphanedStep(otherTenant, runId, stepKey, "agentflow-worker", 4));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void reconcile_without_a_database_is_a_503_not_a_silent_no_op() {
    RunStateMachineService noDb =
        new RunStateMachineService(runRepository, null, null, eventService, null);

    ResponseStatusException ex =
        expectException(
            () ->
                noDb.reconcileOrphanedStep(
                    UUID.randomUUID(), UUID.randomUUID(), "k", "agentflow-worker", 4));

    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
  }

  @Test
  void reconcile_rejects_a_non_positive_claimed_epoch() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    assertThatThrownBy(
            () -> svc.reconcileOrphanedStep(tenant, runId, stepKey, "agentflow-worker", 0))
        .isInstanceOf(IllegalArgumentException.class);

    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
  }

  @Test
  void reconcile_maps_a_repository_conflict_to_a_409() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));
    doThrow(new ConflictException("step out of date"))
        .when(stepRepository)
        .transition(any(), any(), any(), any(), anyInt(), any());
    RunStateMachineService svc = serviceWithAttemptHistory();

    ResponseStatusException ex =
        expectException(
            () -> svc.reconcileOrphanedStep(tenant, runId, stepKey, "agentflow-worker", 4));

    // the conditional update matched no row (another writer moved the step): the history and the
    // event are not written - no divergent record of a re-queue that never landed
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void reconcile_maps_an_attempt_history_conflict_to_a_409() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));
    doThrow(new ConflictException("attempt history out of date"))
        .when(attemptHistoryRepository)
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    RunStateMachineService svc = serviceWithAttemptHistory();

    ResponseStatusException ex =
        expectException(
            () -> svc.reconcileOrphanedStep(tenant, runId, stepKey, "agentflow-worker", 4));

    // the killed attempt could not be concluded (the history row moved): the re-queue is refused
    // with the same transaction, so no step re-queue and no event is recorded
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void re_drive_moves_a_retry_waiting_step_to_running_and_records_the_event() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // the step's backoff has elapsed: the due-retry read (the worker's retry pass) found it
    // parked in RETRY_WAIT
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RETRY_WAIT, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    boolean reDriven = svc.reDriveRetryWaitStep(tenant, runId, stepKey, "agentflow-worker", 4);

    assertThat(reDriven).isTrue();
    // the re-drive is fenced on the claimed epoch (invariant 5) and moves the step back to
    // RUNNING through the same conditional update; leaving RETRY_WAIT clears the deadline (S16-20)
    verify(stepRepository)
        .transition(
            runId, tenant, stepKey, WorkflowStepState.RETRY_WAIT, 4, WorkflowStepState.RUNNING);
    // the restart is a fresh attempt: entering RUNNING begins it (the fault that parked the step
    // already concluded the previous attempt), and no attempt is concluded here
    verify(attemptHistoryRepository).beginAttempt(tenant, runId, stepKey, "agentflow-worker");
    verify(attemptHistoryRepository, never())
        .concludeAttempt(any(), any(), any(), any(), any(), any());
    // the re-drive is a step.* event in the same transaction as the transition (invariants 3/4)
    verify(eventService)
        .append(
            tenant,
            runId,
            stepId,
            "step.retry-due",
            "step=tool_call prior=RETRY_WAIT new=RUNNING (actor=agentflow-worker)");
  }

  @Test
  void re_drive_is_a_noop_for_a_step_not_waiting_for_a_retry() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // a repeat pass (or a step another writer already re-drove): nothing to re-drive
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RUNNING, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    boolean reDriven = svc.reDriveRetryWaitStep(tenant, runId, stepKey, "agentflow-worker", 4);

    // idempotent (invariant 3): a non-RETRY_WAIT step is a no-op — no write, no attempt, no event
    assertThat(reDriven).isFalse();
    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(attemptHistoryRepository, never()).beginAttempt(any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void re_drive_refuses_a_stale_owner_before_any_write() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    // the row fences on epoch 4 (the re-claiming owner's claim); a stale owner passes epoch 3
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RETRY_WAIT, 4)));
    RunStateMachineService svc = serviceWithAttemptHistory();

    ResponseStatusException ex =
        expectException(() -> svc.reDriveRetryWaitStep(tenant, runId, stepKey, "stale-worker", 3));

    // invariant 5: the stale owner is refused before any write - no state change, no attempt,
    // no event; only the current lease holder re-drives its run's retries
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    verify(stepRepository, never()).transition(any(), any(), any(), any(), anyInt(), any());
    verify(attemptHistoryRepository, never()).beginAttempt(any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  @Test
  void re_drive_maps_a_repository_conflict_to_a_409() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID stepId = UUID.randomUUID();
    String stepKey = "tool_call";
    when(stepRepository.findState(tenant, runId, stepKey))
        .thenReturn(
            Optional.of(new StepStateSnapshot(stepId.toString(), WorkflowStepState.RETRY_WAIT, 4)));
    doThrow(new ConflictException("step out of date"))
        .when(stepRepository)
        .transition(
            runId, tenant, stepKey, WorkflowStepState.RETRY_WAIT, 4, WorkflowStepState.RUNNING);
    RunStateMachineService svc = serviceWithAttemptHistory();

    ResponseStatusException ex =
        expectException(
            () -> svc.reDriveRetryWaitStep(tenant, runId, stepKey, "agentflow-worker", 4));

    // the conditional update matched no row (another writer moved the step): no attempt begins
    // and no event is recorded - no divergent record of a re-drive that never landed
    assertThat(ex.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    verify(attemptHistoryRepository, never()).beginAttempt(any(), any(), any(), any());
    verify(eventService, never()).append(any(), any(), any(), any(), any());
  }

  private RunStateMachineService serviceWithAttemptHistory() {
    return new RunStateMachineService(
        runRepository, stepRepository, attemptHistoryRepository, eventService, null);
  }

  // Runs the transition and returns the thrown ResponseStatusException, or fails if none is thrown.
  // A plain try/catch is used instead of AssertJ's extracting/get (which does not resolve on the
  // captured assert type in this AssertJ version) so the HTTP status is asserted on a real value.
  private static ResponseStatusException expectException(Runnable action) {
    try {
      action.run();
    } catch (ResponseStatusException ex) {
      return ex;
    }
    throw new AssertionError("Expected a ResponseStatusException, but none was thrown");
  }
}
