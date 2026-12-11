package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowEdge;
import com.example.agentflow.workflowdefinition.domain.WorkflowGraph;
import com.example.agentflow.workflowdefinition.domain.WorkflowNode;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import com.example.agentflow.workflowexecution.persistence.CheckpointSnapshot;
import com.example.agentflow.workflowexecution.persistence.RunView;
import com.example.agentflow.workflowexecution.persistence.StepReadRow;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.lang.reflect.Field;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Unit tests for the run's read endpoints' application service ({@code GET
 * /api/v1/runs/{runId}/steps} and {@code GET /api/v1/runs/{runId}/result}, S16-02 WS3, plan
 * §9.2/§9.3), DB-free — the {@code RunServiceTest} convention (mocked repositories at the
 * application boundary).
 *
 * <p>Proven here: the tenant-scoped masked {@code 404} for a cross-tenant or missing run (the same
 * body for both, invariant 1); the step records in the stable {@code created_at ASC, step_key ASC}
 * order with the safe fields only; the pagination bounds (size clamped to the maximum, malformed
 * pagination a {@code 400} validated before any run lookup, so the run's existence is never
 * distinguishable through the error code); the result read path (the {@code FINALIZE} node's
 * checkpoint, the externalized marker without the storage reference, the {@code 409} wrong-state
 * gate, the {@code 404} for a succeeded run without a result); the loud {@code 503} skeleton-boot
 * gate with a read-specific reason; and the null-argument guards. The real SQL (tenant scoping,
 * ordering, the externalized boolean) is proven by {@code RunStepsResultIT} against a real
 * PostgreSQL.
 */
class RunServiceStepsResultTest {

  private final WorkflowRunRepository runRepository = mock(WorkflowRunRepository.class);
  private final WorkflowStepRunRepository stepRepository = mock(WorkflowStepRunRepository.class);
  private final IdempotencyKeyService idempotencyKeyService =
      new IdempotencyKeyService(runRepository);
  private final OutboxService outboxService = mock(OutboxService.class);
  private final WorkflowVersionService versionService = mock(WorkflowVersionService.class);
  private final RunStateMachineService transitionService = mock(RunStateMachineService.class);

  private RunService service;

  private final UUID tenant = UUID.randomUUID();
  private final UUID otherTenant = UUID.randomUUID();
  private final UUID versionId = UUID.randomUUID();
  private final UUID runId = UUID.randomUUID();
  private final OffsetDateTime created = OffsetDateTime.now();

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
            stepRepository,
            null,
            null);
  }

  // ---------------------------------------------------------------------------
  // getSteps: the run's step list (plan §9.2)
  // ---------------------------------------------------------------------------

  @Test
  void get_steps_returns_the_tenant_scoped_step_records_in_a_stable_order() {
    RunView run = new RunView(runId, versionId, WorkflowRunState.SUCCEEDED, 1, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(run));
    when(stepRepository.findStepPage(tenant, runId, 20, 0))
        .thenReturn(
            List.of(
                stepRow("retrieve-1", WorkflowStepState.SUCCEEDED, "{\"query\":\"q\"}"),
                stepRow(
                    "tool-1",
                    WorkflowStepState.SUCCEEDED,
                    "{\"tool\":\"calculator\",\"result\":4200}"),
                stepRow("finalize-1", WorkflowStepState.SUCCEEDED, "{\"summary\":\"done\"}")));
    when(stepRepository.countSteps(tenant, runId)).thenReturn(3L);

    StepPageDto page = service.getSteps(tenant, runId, 0, 20);

    // The records come back in the repository's stable order, with the safe fields only.
    assertThat(page.items())
        .extracting(StepRecord::stepKey)
        .containsExactly("retrieve-1", "tool-1", "finalize-1");
    StepRecord finalize = page.items().get(2);
    assertThat(finalize.status()).isEqualTo("SUCCEEDED");
    assertThat(finalize.attempt()).isEqualTo(1);
    assertThat(finalize.outputInline()).isEqualTo("{\"summary\":\"done\"}");
    assertThat(finalize.outputSchemaVersion()).isEqualTo("1");
    assertThat(finalize.outputExternalized()).isFalse();
    assertThat(finalize.errorCode()).isNull();
    assertThat(finalize.errorSummary()).isNull();
    assertThat(finalize.createdAt()).isNotNull();
    // The pagination metadata follows the repo convention.
    assertThat(page.page()).isEqualTo(0);
    assertThat(page.size()).isEqualTo(20);
    assertThat(page.totalElements()).isEqualTo(3);
    assertThat(page.totalPages()).isEqualTo(1);
    assertThat(page.hasNext()).isFalse();
    assertThat(page.hasPrevious()).isFalse();
    // The read is tenant-scoped end to end (invariant 1): the run lookup and the step query both
    // carry the tenant, and the step query carries the bounded page window.
    verify(runRepository).findRun(tenant, runId);
    verify(stepRepository).findStepPage(tenant, runId, 20, 0);
    verify(stepRepository).countSteps(tenant, runId);
  }

  @Test
  void get_steps_of_another_tenant_is_not_found() {
    // A run id of another tenant is indistinguishable from a missing run: the tenant-scoped
    // findRun is empty, so the read is a 404, never a step list (invariant 1).
    when(runRepository.findRun(otherTenant, runId)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getSteps(otherTenant, runId, 0, 20))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
    // No step rows are read for a run the tenant does not own.
    verify(stepRepository, never()).findStepPage(any(), any(), anyInt(), anyInt());
    verify(stepRepository, never()).countSteps(any(), any());
  }

  @Test
  void get_steps_of_a_missing_run_is_the_same_not_found_as_a_cross_tenant_one() {
    // The two cases take the identical code path (the tenant-scoped findRun is empty for both),
    // so they answer with the same status and reason shape.
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.empty());

    ResponseStatusException missing =
        (ResponseStatusException) catchThrowable(() -> service.getSteps(tenant, runId, 0, 20));

    assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(missing.getReason()).isEqualTo("no run with id " + runId + " for this tenant");
  }

  @Test
  void get_steps_clamps_the_requested_page_size_to_the_maximum() {
    RunView run = new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(run));
    when(stepRepository.findStepPage(tenant, runId, 100, 0)).thenReturn(List.of());
    when(stepRepository.countSteps(tenant, runId)).thenReturn(0L);

    StepPageDto page = service.getSteps(tenant, runId, 0, 500);

    // The effective size is the maximum (100), and the query window is the clamped one.
    assertThat(page.size()).isEqualTo(100);
    verify(stepRepository).findStepPage(tenant, runId, 100, 0);
  }

  @Test
  void get_steps_rejects_malformed_pagination_before_touching_the_run() {
    // A malformed pagination request is a 400 — and it is validated before any run lookup, so
    // the run's existence is never distinguishable through the error code (a cross-tenant run
    // answers the same 400 as an owned one).
    assertThatThrownBy(() -> service.getSteps(tenant, runId, -1, 20))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    assertThatThrownBy(() -> service.getSteps(tenant, runId, 0, 0))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.BAD_REQUEST);
    verify(runRepository, never()).findRun(any(), any());
  }

  @Test
  void get_steps_without_a_database_reports_unavailable() {
    RunService noDb =
        new RunService(
            null,
            idempotencyKeyService,
            outboxService,
            versionService,
            transitionService,
            null,
            null,
            null,
            null);

    assertThatThrownBy(() -> noDb.getSteps(tenant, runId, 0, 20))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    // The reason names the operation, not the create path.
    assertThatThrownBy(() -> noDb.getSteps(tenant, runId, 0, 20))
        .hasMessageContaining("reading a run's steps is unavailable");
    verify(runRepository, never()).findRun(any(), any());
  }

  @Test
  void get_steps_guards_null_arguments() {
    // The HTTP layer never produces these (the path variable binds as a UUID or is rejected as a
    // 400); they are programming errors, the DocumentStatusService convention.
    assertThatThrownBy(() -> service.getSteps(null, runId, 0, 20))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.getSteps(tenant, null, 0, 20))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ---------------------------------------------------------------------------
  // getResult: the run's final result (plan §9.3)
  // ---------------------------------------------------------------------------

  @Test
  void get_result_returns_the_finalize_step_output_for_a_succeeded_run() {
    RunView run = new RunView(runId, versionId, WorkflowRunState.SUCCEEDED, 1, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(run));
    when(versionService.loadGraph(tenant, versionId))
        .thenReturn(
            new WorkflowGraph(
                List.of(
                    new WorkflowNode("retrieve-1", "RETRIEVE_CONTEXT", Map.of()),
                    new WorkflowNode("tool-1", "TOOL_CALL", Map.of()),
                    new WorkflowNode("finalize-1", "FINALIZE", Map.of())),
                List.of(new WorkflowEdge("retrieve-1", "tool-1"))));
    when(stepRepository.findCheckpoint(tenant, runId, "finalize-1"))
        .thenReturn(Optional.of(new CheckpointSnapshot("1", "{\"summary\":\"the answer\"}")));

    RunResultDto result = service.getResult(tenant, runId);

    assertThat(result.runId()).isEqualTo(runId);
    assertThat(result.status()).isEqualTo("SUCCEEDED");
    assertThat(result.stepKey()).isEqualTo("finalize-1");
    assertThat(result.output()).isEqualTo("{\"summary\":\"the answer\"}");
    assertThat(result.outputExternalized()).isFalse();
    assertThat(result.outputSchemaVersion()).isEqualTo("1");
    // The result is read through the tenant-scoped checkpoint lookup of the FINALIZE node only.
    verify(versionService).loadGraph(tenant, versionId);
    verify(stepRepository).findCheckpoint(tenant, runId, "finalize-1");
  }

  @Test
  void get_result_marks_an_externalized_output_without_the_storage_reference() {
    RunView run = new RunView(runId, versionId, WorkflowRunState.SUCCEEDED, 1, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(run));
    when(versionService.loadGraph(tenant, versionId))
        .thenReturn(
            new WorkflowGraph(
                List.of(new WorkflowNode("finalize-1", "FINALIZE", Map.of())), List.of()));
    ObjectReference ref =
        new ObjectReference(
            "bucket",
            "checkpoints/run/step.json",
            "application/json",
            4096L,
            "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
    when(stepRepository.findCheckpoint(tenant, runId, "finalize-1"))
        .thenReturn(Optional.of(new CheckpointSnapshot("1", null, Optional.of(ref))));

    RunResultDto result = service.getResult(tenant, runId);

    // The marker travels, the internal storage reference does not (no-internal-keys convention):
    // RunResultDto declares no such field at all, so it can never leak into the JSON.
    assertThat(result.output()).isNull();
    assertThat(result.outputExternalized()).isTrue();
    assertThat(result.stepKey()).isEqualTo("finalize-1");
    assertThat(result.outputSchemaVersion()).isEqualTo("1");
    assertThat(RunResultDto.class.getDeclaredFields())
        .extracting(Field::getName)
        .doesNotContain("outputRef", "ref", "bucket", "key");
  }

  @Test
  void get_result_of_a_run_that_has_not_succeeded_is_a_conflict() {
    // The wrong-state gate: a run still running (or any other non-SUCCEEDED state) carries no
    // result yet — the repo's wrong-state vocabulary (the approval and redrive gates).
    RunView running = new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(running));

    assertThatThrownBy(() -> service.getResult(tenant, runId))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.CONFLICT);
    assertThatThrownBy(() -> service.getResult(tenant, runId))
        .hasMessageContaining("RUNNING")
        .hasMessageContaining("SUCCEEDED");
    // The graph is never loaded for a run that has not finished.
    verify(versionService, never()).loadGraph(any(), any());
  }

  @Test
  void get_result_of_another_tenant_is_not_found() {
    when(runRepository.findRun(otherTenant, runId)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getResult(otherTenant, runId))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
    verify(stepRepository, never()).findCheckpoint(any(), any(), any(String.class));
  }

  @Test
  void get_result_of_a_succeeded_run_without_a_finalize_node_is_not_found() {
    RunView run = new RunView(runId, versionId, WorkflowRunState.SUCCEEDED, 1, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(run));
    when(versionService.loadGraph(tenant, versionId))
        .thenReturn(
            new WorkflowGraph(
                List.of(new WorkflowNode("retrieve-1", "RETRIEVE_CONTEXT", Map.of())), List.of()));

    assertThatThrownBy(() -> service.getResult(tenant, runId))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void get_result_of_a_succeeded_run_whose_finalize_step_has_no_output_is_not_found() {
    RunView run = new RunView(runId, versionId, WorkflowRunState.SUCCEEDED, 1, created);
    when(runRepository.findRun(tenant, runId)).thenReturn(Optional.of(run));
    when(versionService.loadGraph(tenant, versionId))
        .thenReturn(
            new WorkflowGraph(
                List.of(new WorkflowNode("finalize-1", "FINALIZE", Map.of())), List.of()));
    when(stepRepository.findCheckpoint(tenant, runId, "finalize-1")).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getResult(tenant, runId))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.NOT_FOUND);
  }

  @Test
  void get_result_without_a_database_reports_unavailable() {
    RunService noDb =
        new RunService(
            null,
            idempotencyKeyService,
            outboxService,
            versionService,
            transitionService,
            null,
            null,
            null,
            null);

    assertThatThrownBy(() -> noDb.getResult(tenant, runId))
        .isInstanceOf(ResponseStatusException.class)
        .extracting(e -> ((ResponseStatusException) e).getStatusCode())
        .isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThatThrownBy(() -> noDb.getResult(tenant, runId))
        .hasMessageContaining("reading a run's result is unavailable");
  }

  @Test
  void get_result_guards_null_arguments() {
    assertThatThrownBy(() -> service.getResult(null, runId))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.getResult(tenant, null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // --- helpers -----------------------------------------------------------------------------------

  /** A tenant-scoped step read row: succeeded, inline output, schema version "1". */
  private static StepReadRow stepRow(String stepKey, WorkflowStepState status, String output) {
    return new StepReadRow(
        stepKey,
        status,
        1,
        null,
        null,
        output,
        false,
        output == null ? null : "1",
        OffsetDateTime.now(),
        null);
  }
}
