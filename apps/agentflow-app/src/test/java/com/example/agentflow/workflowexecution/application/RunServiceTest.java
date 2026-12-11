package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionDto;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.persistence.IdempotentRunView;
import com.example.agentflow.workflowexecution.persistence.RunView;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the create-run application service (S06-05), DB-free.
 *
 * <p>The acceptance criterion is atomic create + outbox-append and the tenant/version guards. These
 * tests exercise {@link RunService#createRun} at the application boundary with the repositories and
 * services mocked (matching the DB-free {@code messaging} / {@code workflowexecution} suite
 * convention): the pin to the active version, the run insert, the outbox append and the returned
 * {@link RunDto} are asserted directly. They prove the code <em>emits</em> the right calls in the
 * right order, but a mocked transaction never <em>commits</em> — atomicity across the run row and
 * the outbox event is proven by {@code RunServiceAtomicIT} against a real PostgreSQL.
 */
class RunServiceTest {

  private final WorkflowRunRepository runRepository = mock(WorkflowRunRepository.class);
  private final IdempotencyKeyService idempotencyKeyService =
      new IdempotencyKeyService(runRepository);
  private final OutboxService outboxService = mock(OutboxService.class);
  private final WorkflowVersionService versionService = mock(WorkflowVersionService.class);
  private final RunStateMachineService transitionService = mock(RunStateMachineService.class);

  private RunService service;

  private final UUID tenant = UUID.randomUUID();
  private final UUID workflow = UUID.randomUUID();
  private final UUID versionId = UUID.randomUUID();
  private final UUID runId = UUID.randomUUID();
  private final OffsetDateTime created = OffsetDateTime.now();
  private final UUID key = UUID.randomUUID();
  private final String payload = "{\"workflowId\":\"" + workflow + "\"}";
  // A W3C Trace-Context trace-parent, threaded verbatim into the event headers when present.
  private static final String TRACE_PARENT =
      "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  @BeforeEach
  void setUp() {
    service =
        new RunService(
            runRepository,
            idempotencyKeyService,
            outboxService,
            versionService,
            transitionService,
            null,
            null,
            null,
            null);
  }

  @Test
  void create_run_pins_to_the_active_version_creates_a_run_and_enqueues_the_event() {
    when(versionService.getActiveVersion(tenant, workflow))
        .thenReturn(new WorkflowVersionDto(versionId, workflow, 1, "{}", "c", "ACTIVATED"));

    RunDto result = service.createRun(tenant, "alice", new CreateRunRequest(workflow, null), null);

    // Pinned to the active version, QUEUED, attempt 1.
    assertThat(result.workflowVersionId()).isEqualTo(versionId);
    assertThat(result.status()).isEqualTo("QUEUED");
    assertThat(result.attempt()).isEqualTo(1);
    // The run was created against the pinned version and the tenant (no idempotency key, no
    // fingerprint — those columns are written NULL).
    verify(runRepository).create(any(UUID.class), eq(tenant), eq(versionId), any(), any(), any());
    // The request event was appended to the outbox.
    verify(outboxService).enqueue(any(OutboxEvent.class));
  }

  @Test
  void create_run_without_traceparent_keeps_the_run_id_correlation_and_omits_traceparent() {
    when(versionService.getActiveVersion(tenant, workflow))
        .thenReturn(new WorkflowVersionDto(versionId, workflow, 1, "{}", "c", "ACTIVATED"));

    RunDto result = service.createRun(tenant, "alice", new CreateRunRequest(workflow, null), null);

    ArgumentCaptor<OutboxEvent> eventCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
    verify(outboxService).enqueue(eventCaptor.capture());
    OutboxEvent event = eventCaptor.getValue();

    // The run is the whole correlation chain for a request event: correlationId = runId, no
    // causation (there is no predecessor event). The tenant is scoped through the stored FK, never
    // through these correlation headers (invariant 1).
    assertThat(event.eventId()).isEqualTo(result.id());
    assertThat(event.tenantId()).isEqualTo(tenant);
    assertThat(event.headersJson()).contains("\"correlationId\":\"" + result.id() + "\"");
    assertThat(event.headersJson()).doesNotContain("traceparent");
    assertThat(event.headersJson()).doesNotContain("causationId");
    assertThat(event.headersJson()).doesNotContain("tenant");
  }

  @Test
  void create_run_threads_the_request_traceparent_into_the_event_headers() {
    when(versionService.getActiveVersion(tenant, workflow))
        .thenReturn(new WorkflowVersionDto(versionId, workflow, 1, "{}", "c", "ACTIVATED"));

    RunDto result =
        service.createRun(
            tenant, "alice", new CreateRunRequest(workflow, null), null, TRACE_PARENT);

    ArgumentCaptor<OutboxEvent> eventCaptor = ArgumentCaptor.forClass(OutboxEvent.class);
    verify(outboxService).enqueue(eventCaptor.capture());
    OutboxEvent event = eventCaptor.getValue();

    // The trace parent is threaded verbatim (a trace label only, not an authorization input).
    assertThat(event.eventId()).isEqualTo(result.id());
    assertThat(event.headersJson()).contains("\"correlationId\":\"" + result.id() + "\"");
    assertThat(event.headersJson()).contains("\"traceparent\":\"" + TRACE_PARENT + "\"");
  }

  @Test
  void create_run_without_a_database_reports_unavailable() {
    RunService noDb =
        new RunService(
            null,
            new IdempotencyKeyService(null),
            outboxService,
            versionService,
            null,
            null,
            null,
            null,
            null);

    assertThatThrownBy(
            () -> noDb.createRun(tenant, "alice", new CreateRunRequest(workflow, null), null))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    // Nothing is created or appended: the run and its event both fail loudly (invariant 3).
    verify(runRepository, never()).create(any(), any(), any(), any(), any(), any());
    verify(outboxService, never()).enqueue(any());
  }

  @Test
  void create_run_without_an_active_version_is_not_found() {
    // No active version: getActiveVersion reports 404 (a run can never pin to a missing version).
    doThrow(new ResponseStatusException(HttpStatus.NOT_FOUND))
        .when(versionService)
        .getActiveVersion(tenant, workflow);

    assertThatThrownBy(
            () -> service.createRun(tenant, "alice", new CreateRunRequest(workflow, null), null))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
    // No run is created and no event is appended when there is nothing to pin to.
    verify(runRepository, never()).create(any(), any(), any(), any(), any(), any());
    verify(outboxService, never()).enqueue(any());
  }

  @Test
  void a_keyed_create_stores_the_key_and_fingerprint_and_returns_a_run() {
    when(versionService.getActiveVersion(tenant, workflow))
        .thenReturn(new WorkflowVersionDto(versionId, workflow, 1, "{}", "c", "ACTIVATED"));
    // No run yet under the key: the keyed create falls through to the normal create.
    when(runRepository.findByIdempotencyKey(tenant, key)).thenReturn(Optional.empty());

    RunDto result =
        service.createRun(tenant, "alice", new CreateRunRequest(workflow, key), payload);

    // The run row is created with the idempotency key and the payload fingerprint alongside it, and
    // its event is appended — exactly one keyed create path (invariant 6, no silent duplicate).
    verify(runRepository)
        .create(any(UUID.class), eq(tenant), eq(versionId), eq(key), eq(payload), anyString());
    verify(outboxService).enqueue(any(OutboxEvent.class));
    assertThat(result.id()).isNotNull();
  }

  @Test
  void a_keyed_repeat_with_the_same_payload_returns_the_original_run_without_a_second_create() {
    IdempotentRunView existing = existingRun(payload);
    when(runRepository.findByIdempotencyKey(tenant, key)).thenReturn(Optional.of(existing));

    RunDto result =
        service.createRun(tenant, "alice", new CreateRunRequest(workflow, key), payload);

    // The replayed run is returned, and neither a second run nor a second event is produced: the
    // client that retried a lost response succeeds cleanly (idempotent, invariant 6).
    assertThat(result.id()).isEqualTo(existing.runId());
    verify(runRepository, never()).create(any(), any(), any(), any(), any(), any());
    verify(outboxService, never()).enqueue(any());
  }

  @Test
  void a_keyed_repeat_with_a_different_payload_is_a_conflict_not_an_overwrite() {
    // A stored run under the key carries a different payload fingerprint.
    IdempotentRunView existing = existingRun("different");
    when(runRepository.findByIdempotencyKey(tenant, key)).thenReturn(Optional.of(existing));

    assertThatThrownBy(
            () -> service.createRun(tenant, "alice", new CreateRunRequest(workflow, key), payload))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.CONFLICT);
    // Nothing new is created and nothing is appended: a reused key claims the payload too (a
    // different payload under the same key is a permanent conflict, not a silent overwrite).
    verify(runRepository, never()).create(any(), any(), any(), any(), any(), any());
    verify(outboxService, never()).enqueue(any());
  }

  @Test
  void a_concurrent_duplicate_create_resolves_the_winner_instead_of_surfacing_a_database_error() {
    // The first (lost) create collides on the unique (tenant_id, idempotency_key) constraint...
    when(runRepository.findByIdempotencyKey(tenant, key))
        .thenReturn(Optional.empty())
        .thenThrow(new DataIntegrityViolationException("unique violation"))
        .thenReturn(Optional.of(existingRun(payload)));
    when(versionService.getActiveVersion(tenant, workflow))
        .thenReturn(new WorkflowVersionDto(versionId, workflow, 1, "{}", "c", "ACTIVATED"));

    // ...so the service re-resolves the winner: the committed run matches the payload, so it is
    // returned as an idempotent replay rather than the raw constraint error.
    RunDto result =
        service.createRun(tenant, "alice", new CreateRunRequest(workflow, key), payload);

    assertThat(result.id()).isNotNull();
  }

  @Test
  void get_run_returns_the_tenant_scoped_status_snapshot() {
    RunView view = new RunView(runId, versionId, WorkflowRunState.SUCCEEDED, 2, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(view));

    RunDto run = service.getRun(tenant, runId);

    // The status snapshot is returned verbatim: id, pinned version, current state (as its name),
    // attempt and creation time.
    assertThat(run.id()).isEqualTo(runId);
    assertThat(run.workflowVersionId()).isEqualTo(versionId);
    assertThat(run.status()).isEqualTo("SUCCEEDED");
    assertThat(run.attempt()).isEqualTo(2);
    assertThat(run.createdAt()).isEqualTo(created);
    // The read is scoped to the parent tenant: the service passes the tenant down to findRun and
    // never reads the run by id alone (invariant 1).
    verify(runRepository).findRun(tenant, runId);
  }

  @Test
  void get_run_of_another_tenant_is_not_found() {
    // A run id of another tenant is indistinguishable from a missing run: findRun is tenant-scoped
    // and returns empty, so the read is a 404, never a leak (invariant 1).
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getRun(tenant, runId))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void get_run_without_a_database_reports_unavailable() {
    RunService noDb =
        new RunService(
            null,
            idempotencyKeyService,
            outboxService,
            versionService,
            null,
            null,
            null,
            null,
            null);

    assertThatThrownBy(() -> noDb.getRun(tenant, runId))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    // No read is attempted when there is no database to read from (invariant 2).
    verify(runRepository, never()).findRun(any(), any());
  }

  // ---------------------------------------------------------------------------
  // requestCancellation (S07-12): the two-phase cancel's first phase
  // ---------------------------------------------------------------------------

  @Test
  void request_cancellation_moves_a_queued_run_to_cancel_requested_and_returns_the_snapshot() {
    // The initial read sees a QUEUED run; after the transition service commits the
    // CANCEL_REQUESTED transition the service re-reads and sees the new state.
    RunView queued = new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, created);
    RunView cancelled =
        new RunView(runId, versionId, WorkflowRunState.CANCEL_REQUESTED, 1, created);
    when(runRepository.findRun(tenant, runId))
        .thenReturn(Optional.of(queued))
        .thenReturn(Optional.of(cancelled));

    RunDto result = service.requestCancellation(tenant, runId, "alice");

    // phase 1: the run is moved to the cancellation-in-flight state
    assertThat(result.status()).isEqualTo("CANCEL_REQUESTED");
    verify(transitionService)
        .transitionRun(tenant, runId, WorkflowRunState.CANCEL_REQUESTED, "run.cancel", "alice");
    // the returned snapshot reflects the new state (re-read after the transition)
    assertThat(result).extracting("id").isEqualTo(runId);
    assertThat(result).extracting("status").isEqualTo("CANCEL_REQUESTED");
  }

  @Test
  void request_cancellation_is_a_no_op_on_an_already_terminal_run() {
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(new RunView(runId, versionId, WorkflowRunState.SUCCEEDED, 1, created)));

    RunDto result = service.requestCancellation(tenant, runId, "alice");

    // cancel never moves a run out of a terminal state (invariant 4): the snapshot is unchanged and
    // no transition is attempted
    assertThat(result.status()).isEqualTo("SUCCEEDED");
    verify(transitionService, never()).transitionRun(any(), any(), any(), anyString(), any());
  }

  @Test
  void request_cancellation_is_a_no_op_on_an_already_cancelling_run() {
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.CANCEL_REQUESTED, 1, created)));

    RunDto result = service.requestCancellation(tenant, runId, "alice");

    assertThat(result.status()).isEqualTo("CANCEL_REQUESTED");
    // a duplicate request does not re-transition: the run is already cancelling
    verify(transitionService, never()).transitionRun(any(), any(), any(), anyString(), any());
  }

  @Test
  void request_cancellation_is_a_404_for_a_run_the_tenant_does_not_own() {
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.requestCancellation(tenant, runId, "alice"))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
    verify(transitionService, never()).transitionRun(any(), any(), any(), anyString(), any());
  }

  /** Builds the persistence view a keyed replay compares against, over {@code payload}. */
  private IdempotentRunView existingRun(String payload) {
    return new IdempotentRunView(
        UUID.randomUUID(),
        versionId,
        "QUEUED",
        1,
        OffsetDateTime.now(),
        payload == null ? null : payload);
  }
}
