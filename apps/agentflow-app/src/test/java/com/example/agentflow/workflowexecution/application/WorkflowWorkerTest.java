package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.WorkerProps;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowEdge;
import com.example.agentflow.workflowdefinition.domain.WorkflowGraph;
import com.example.agentflow.workflowdefinition.domain.WorkflowNode;
import com.example.agentflow.workflowexecution.domain.ApprovalPayloadFingerprint;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import com.example.agentflow.workflowexecution.persistence.ApprovalRepository;
import com.example.agentflow.workflowexecution.persistence.RunView;
import com.example.agentflow.workflowexecution.persistence.StepStatusRow;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * DB-free tests for the worker event loop ({@link WorkflowWorker}, S07-08). The persistence,
 * transition, lease, checkpoint and graph-loader collaborators are mocks, so the loop's own control
 * flow is asserted in isolation: claiming, ready-step selection, predecessor cascade, checkpoint on
 * success and run reconciliation. The SQL these mocks stand in for is covered by the repository and
 * integration suites.
 *
 * <p>The step state the worker sees is backed by a mutable {@code stepKey -> state} map that the
 * mocked transition service mutates and the mocked status repository reads, so each pass of the
 * event loop observes the state left by the previous one (exactly as a real transaction would
 * persist and re-read it). A {@code NOOP} {@link StepHandler} succeeds every step; a second handler
 * fails a {@code FAIL} node so the cascade-skip path is exercised.
 */
class WorkflowWorkerTest {

  private static final int LEASE_EPOCH = 3;

  // the fixed instant the S16-03 expiry tests measure the configured expirySeconds TTL from
  private static final Instant FIXED_INSTANT = Instant.parse("2026-12-12T00:00:00Z");

  private final WorkflowRunRepository runRepository = mock(WorkflowRunRepository.class);
  private final WorkflowStepRunRepository stepRepository = mock(WorkflowStepRunRepository.class);
  private final WorkflowVersionService versionService = mock(WorkflowVersionService.class);
  private final RunLeaseService leaseService = mock(RunLeaseService.class);
  private final RunStateMachineService transitionService = mock(RunStateMachineService.class);
  private final CheckpointAdapter checkpointAdapter = mock(CheckpointAdapter.class);
  private final ApprovalRepository approvalRepository = mock(ApprovalRepository.class);

  // S16-25: the failure-path log lines are captured per test (attached here, detached in
  // teardown — never leaked across tests) so the run/step identifier contract can be asserted.
  private Logger workerLogger;
  private ListAppender<ILoggingEvent> logEvents;
  private Level originalWorkerLogLevel;

  @BeforeEach
  void setUp() {
    workerLogger = (Logger) LoggerFactory.getLogger(WorkflowWorker.class);
    originalWorkerLogLevel = workerLogger.getLevel();
    workerLogger.setLevel(Level.INFO);
    logEvents = new ListAppender<>();
    logEvents.start();
    workerLogger.addAppender(logEvents);
  }

  @AfterEach
  void tearDown() {
    workerLogger.detachAppender(logEvents);
    logEvents.stop();
    workerLogger.setLevel(originalWorkerLogLevel);
  }

  @Test
  void run_a_two_step_chain_to_success_and_reaches_every_node() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "NOOP"), node("b", "NOOP")), List.of(edge("a", "b")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // NOOP handler: succeeds every step
    StepHandler noop = new DeterministicStepHandler();
    WorkflowWorker worker = buildWorker(List.of(noop));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // both nodes reached SUCCEEDED through the state machine
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SUCCEEDED);
    // a checkpoint was persisted for each completed step
    ArgumentCaptor<String> stepKey = ArgumentCaptor.forClass(String.class);
    verify(checkpointAdapter, org.mockito.Mockito.times(2))
        .saveCheckpoint(any(), any(), stepKey.capture(), anyInt(), any(), any());
    assertThat(stepKey.getAllValues()).containsExactly("a", "b");
    // the run is reconciled to SUCCEEDED once every step is terminal and successful
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    // transitionRun is called twice: the start of the lease (RUNNING) and the final reconcile
    verify(transitionService, times(2))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    List<WorkflowRunState> runStates = runState.getAllValues();
    assertThat(runStates).contains(WorkflowRunState.RUNNING);
    // the final reconcile moves the run to SUCCEEDED once every step succeeded
    assertThat(runStates.get(runStates.size() - 1)).isEqualTo(WorkflowRunState.SUCCEEDED);
  }

  @Test
  void cascades_skip_to_a_failed_predecessor_and_fails_the_run() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "FAIL"), node("b", "NOOP")), List.of(edge("a", "b")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // FAIL node fails immediately; NOOP node succeeds
    StepHandler fail =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "FAIL".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            return StepResult.failed();
          }
        };
    StepHandler noop = new DeterministicStepHandler();
    WorkflowWorker worker = buildWorker(List.of(fail, noop));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the failed predecessor cascades a skip to its dependent step
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.FAILED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SKIPPED);
    // the run fails because not every step succeeded (a failed predecessor is a decided outcome)
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    // transitionRun is called twice: the start of the lease (RUNNING) and the final reconcile
    verify(transitionService, times(2))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    List<WorkflowRunState> runStates = runState.getAllValues();
    assertThat(runStates).contains(WorkflowRunState.RUNNING);
    // the run fails because a step permanently failed and its dependent was skipped
    assertThat(runStates.get(runStates.size() - 1)).isEqualTo(WorkflowRunState.FAILED);
  }

  @Test
  void completes_a_diamond_of_dependent_steps() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    for (String n : List.of("a", "b", "c", "d")) {
      stepState.put(n, WorkflowStepState.PENDING);
    }
    // a -> b, a -> c, b -> d, c -> d : d has two predecessors and must wait for both
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(node("a", "NOOP"), node("b", "NOOP"), node("c", "NOOP"), node("d", "NOOP")),
            List.of(edge("a", "b"), edge("a", "c"), edge("b", "d"), edge("c", "d")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    StepHandler noop = new DeterministicStepHandler();
    WorkflowWorker worker = buildWorker(List.of(noop));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState).containsEntry("a", WorkflowStepState.SUCCEEDED);
    assertThat(stepState).containsEntry("b", WorkflowStepState.SUCCEEDED);
    assertThat(stepState).containsEntry("c", WorkflowStepState.SUCCEEDED);
    assertThat(stepState).containsEntry("d", WorkflowStepState.SUCCEEDED);
    // d only ran after both b and c succeeded
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    // transitionRun is called twice: the start of the lease (RUNNING) and the final reconcile
    verify(transitionService, times(2))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    List<WorkflowRunState> runStates = runState.getAllValues();
    assertThat(runStates).contains(WorkflowRunState.RUNNING);
    // the final reconcile moves the run to SUCCEEDED once every step succeeded
    assertThat(runStates.get(runStates.size() - 1)).isEqualTo(WorkflowRunState.SUCCEEDED);
  }

  @Test
  void executes_ready_steps_in_topological_order_regardless_of_declaration_order() {
    // S08-11: the graph declares its nodes in an order that violates the topology; the worker must
    // still execute a -> b, a -> c, (b, c) -> d with every edge respected and the free-choice
    // tie broken by declaration order — never by the incidental ordering of a collection.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    for (String n : List.of("d", "b", "c", "a")) {
      stepState.put(n, WorkflowStepState.PENDING);
    }
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(node("d", "NOOP"), node("b", "NOOP"), node("c", "NOOP"), node("a", "NOOP")),
            List.of(edge("a", "b"), edge("a", "c"), edge("b", "d"), edge("c", "d")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    List<String> executionOrder = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            executionOrder.add(context.stepKey());
            return StepResult.succeeded("done:" + context.stepKey());
          }
        };
    WorkflowWorker worker = buildWorker(List.of(recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the execution order follows the graph edges exactly, independent of the scrambled
    // declaration order: a before b and c, and b and c before d
    assertThat(executionOrder).containsExactly("a", "b", "c", "d");
    assertThat(stepState)
        .containsEntry("a", WorkflowStepState.SUCCEEDED)
        .containsEntry("b", WorkflowStepState.SUCCEEDED)
        .containsEntry("c", WorkflowStepState.SUCCEEDED)
        .containsEntry("d", WorkflowStepState.SUCCEEDED);
  }

  @Test
  void does_nothing_when_the_tenant_has_no_claimable_run() {
    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(any())).thenReturn(Collections.emptyList());
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()));

    int processed = worker.pollOnce(UUID.randomUUID());

    assertThat(processed).isEqualTo(0);
    verify(transitionService, never()).transitionRun(any(), any(), any(), any(), any(), anyInt());
    verify(runRepository, never()).findRun(any(), any());
  }

  @Test
  void does_nothing_when_the_run_could_not_be_claimed() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    // another worker holds the lease / the run is terminal / a cross-tenant id: claim returns -1
    when(leaseService.claim(tenant, runId)).thenReturn(-1);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(0);
    verify(runRepository, never()).findRun(any(), any());
    verify(transitionService, never()).transitionRun(any(), any(), any(), any(), any(), anyInt());
  }

  // ---------------------------------------------------------------------------
  // S07-11: a handler that throws is classified; transient faults retry, others are terminal
  // ---------------------------------------------------------------------------

  @Test
  void a_transient_fault_is_classified_and_parks_the_step_for_a_retry() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    String stepKey = "a";

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put(stepKey, WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node(stepKey, "THROW")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    // the 8-arg (fault) overload mutates the observed state like the 6-arg one does
    when(transitionService.transitionStep(
            any(), any(), anyString(), any(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the fault handler throws a transient infra fault (a connection the retry can re-establish)
    StepHandler throwing =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "THROW".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            // The handler SPI declares no checked throws, so a connection fault is surfaced as an
            // unchecked fault whose message the classifier recognises (transient_infra).
            throw new RuntimeException("connection refused");
          }
        };
    WorkflowWorker worker = buildWorker(List.of(throwing));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // a transient fault is not terminal: the step is parked in RETRY_WAIT for a bounded retry
    assertThat(stepState.get(stepKey)).isEqualTo(WorkflowStepState.RETRY_WAIT);
    // the run is left RUNNING for the next poll: reconcileRun sees a non-terminal step and does not
    // conclude the run, so a retry can pick it up (this poll's only transitionRun is the lease
    // start)
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    verify(transitionService, times(1))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    assertThat(runState.getAllValues()).containsExactly(WorkflowRunState.RUNNING);
    // the classifier produced the transient class and the worker recorded it on the fault
    // transition
    ArgumentCaptor<String> errorClass = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
    verify(transitionService)
        .transitionStep(
            any(),
            any(),
            anyString(),
            any(),
            eq("step.retry_wait"),
            errorClass.capture(),
            reason.capture(),
            anyInt());
    assertThat(errorClass.getValue()).isEqualTo("transient_infra");
    assertThat(reason.getValue()).contains("connection refused");
  }

  @Test
  void a_permanent_fault_is_classified_and_moves_the_step_to_failed_and_fails_the_run() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    String stepKey = "a";

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put(stepKey, WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node(stepKey, "THROW")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(
            any(), any(), anyString(), any(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the fault handler throws an unrecognised exception: a permanent fault (INTERNAL)
    StepHandler throwing =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "THROW".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            throw new RuntimeException("something unexpected happened");
          }
        };
    WorkflowWorker worker = buildWorker(List.of(throwing));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // a permanent fault is terminal: the step is FAILED
    assertThat(stepState.get(stepKey)).isEqualTo(WorkflowStepState.FAILED);
    // the run is reconciled to FAILED because a step permanently failed
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    verify(transitionService, times(2))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    assertThat(runState.getAllValues().get(runState.getAllValues().size() - 1))
        .isEqualTo(WorkflowRunState.FAILED);
    // the classifier produced a permanent class and the worker recorded it on the fault transition
    ArgumentCaptor<String> errorClass = ArgumentCaptor.forClass(String.class);
    verify(transitionService)
        .transitionStep(
            any(),
            any(),
            anyString(),
            any(),
            eq("step.failed"),
            errorClass.capture(),
            any(),
            anyInt());
    assertThat(errorClass.getValue()).isEqualTo("internal");
  }

  // ---------------------------------------------------------------------------
  // S16-25: the failure-path log lines carry the run/step identifiers in the message body (the
  // worker's convention; the MDC whitelist stays exactly five keys). The tenant id never rides
  // on them.
  // ---------------------------------------------------------------------------

  @Test
  void a_permanent_fault_logs_a_warn_line_carrying_the_ids_and_a_redacted_reason() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    String stepKey = "a";

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put(stepKey, WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node(stepKey, "THROW")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(
            any(), any(), anyString(), any(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the fault carries a secret-shaped token: the logged safeReason is redacted before it is
    // logged (invariant 8), so the line shows [REDACTED] and never the raw secret
    StepHandler throwing =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "THROW".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            throw new RuntimeException("provider call failed: \"api_key\": \"***\"");
          }
        };
    WorkflowWorker worker = buildWorker(List.of(throwing));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get(stepKey)).isEqualTo(WorkflowStepState.FAILED);
    // L1: one WARN line carries the run/step ids, the errorClass token and the redacted reason
    assertThat(messagesAt(Level.WARN))
        .anyMatch(
            message ->
                message.contains(runId.toString())
                    && message.contains("step " + stepKey)
                    && message.contains("internal")
                    && message.contains(CheckpointRedactor.REDACTED));
    // the raw secret never reaches the line (the safeReason is redacted before it is logged)
    assertThat(capturedMessages()).noneMatch(message -> message.contains("***"));
    // convention pin: the tenant id never rides on a failure-path line
    assertThat(capturedMessages()).noneMatch(message -> message.contains(tenant.toString()));
  }

  @Test
  void a_transient_fault_logs_an_info_line_carrying_the_run_and_step_ids() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    String stepKey = "a";

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put(stepKey, WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node(stepKey, "THROW")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(
            any(), any(), anyString(), any(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // a transient infra fault: the step parks for a retry and the run stays RUNNING
    StepHandler throwing =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "THROW".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            throw new RuntimeException("connection refused");
          }
        };
    WorkflowWorker worker = buildWorker(List.of(throwing));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get(stepKey)).isEqualTo(WorkflowStepState.RETRY_WAIT);
    // L2: one INFO line carries the run/step ids and the errorClass token
    assertThat(messagesAt(Level.INFO))
        .anyMatch(
            message ->
                message.contains(runId.toString())
                    && message.contains("step " + stepKey)
                    && message.contains("transient_infra"));
    // convention pin: the tenant id never rides on a failure-path line
    assertThat(capturedMessages()).noneMatch(message -> message.contains(tenant.toString()));
  }

  @Test
  void a_decided_domain_failure_logs_a_warn_line_carrying_the_run_and_step_ids() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    String stepKey = "a";

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put(stepKey, WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node(stepKey, "FAIL")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    // the clean (non-fault) step transition mutates the observed state (the cascade template)
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // a handler that returns FAILED is a decided domain outcome: no fault to classify
    StepHandler failing =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "FAIL".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            return StepResult.failed();
          }
        };
    WorkflowWorker worker = buildWorker(List.of(failing));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get(stepKey)).isEqualTo(WorkflowStepState.FAILED);
    // L3: the decided-outcome WARN line carries the run/step ids (no errorClass: a StepResult
    // carries only outcome+output — there is no fault to classify)
    assertThat(messagesAt(Level.WARN))
        .anyMatch(
            message ->
                message.contains(runId.toString())
                    && message.contains("step " + stepKey)
                    && message.contains("decided domain outcome"));
    // convention pin: the tenant id never rides on a failure-path line
    assertThat(capturedMessages()).noneMatch(message -> message.contains(tenant.toString()));
  }

  @Test
  void a_run_reaching_terminal_failed_logs_a_warn_line_carrying_the_run_id() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "FAIL"), node("b", "NOOP")), List.of(edge("a", "b")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the FAIL node fails; the dependent NOOP node is cascade-skipped; the run reaches FAILED
    StepHandler fail =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "FAIL".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            return StepResult.failed();
          }
        };
    StepHandler noop = new DeterministicStepHandler();
    WorkflowWorker worker = buildWorker(List.of(fail, noop));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.FAILED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SKIPPED);
    // L5: the run-level failure line carries the runId, logged once the run transition applied
    assertThat(messagesAt(Level.WARN))
        .anyMatch(
            message ->
                message.contains(runId.toString())
                    && message.contains("at least one step did not succeed"));
    // convention pin: the tenant id never rides on a failure-path line
    assertThat(capturedMessages()).noneMatch(message -> message.contains(tenant.toString()));
  }

  @Test
  void cancel_a_queued_run_cancels_the_not_started_steps_and_closes_the_run() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "NOOP"), node("b", "NOOP")), List.of(edge("a", "b")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(
                    runId, versionId, WorkflowRunState.CANCEL_REQUESTED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });

    int processed = buildWorker(List.of(new DeterministicStepHandler())).pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the not-yet-started steps are cancelled, nothing is executed
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.CANCELLED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.CANCELLED);
    // a cancelled run never starts: the only run transition is the drain closing it to CANCELLED
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    verify(transitionService, times(1))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    assertThat(runState.getAllValues()).containsExactly(WorkflowRunState.CANCELLED);
  }

  @Test
  void cancel_preserves_a_completed_step_and_cancels_only_the_pending_one() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    // step "a" already completed successfully; "b" is a dependent step that has not started.
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.SUCCEEDED);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "NOOP"), node("b", "NOOP")), List.of(edge("a", "b")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(
                    runId, versionId, WorkflowRunState.CANCEL_REQUESTED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any()))
        .thenReturn(Collections.singletonMap("a", "a-done"));
    assertThat(stepRepository.findStepOutputs(tenant, runId)).containsEntry("a", "a-done");
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });

    int processed = buildWorker(List.of(new DeterministicStepHandler())).pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the completed step keeps its result: cancel never erases a completed result (invariant 4)
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepRepository.findStepOutputs(tenant, runId)).containsEntry("a", "a-done");
    // the not-yet-started dependent step is cancelled
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.CANCELLED);
    // the run closes to CANCELLED once every step is terminal
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    verify(transitionService, times(1))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    assertThat(runState.getAllValues()).containsExactly(WorkflowRunState.CANCELLED);
  }

  @Test
  void resolves_step_inputs_from_predecessor_outputs_before_the_handler_runs() {
    // S08-12: the downstream node's {node, output} wiring resolves against the upstream step's
    // persisted output document, and the handler receives the resolved values in its context.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(
                new WorkflowNode(
                    "a",
                    "NOOP",
                    new LinkedHashMap<>(),
                    Map.of(),
                    Map.of("summary", "the produced summary")),
                new WorkflowNode(
                    "b",
                    "RECORD",
                    new LinkedHashMap<>(),
                    Map.of("doc", Map.of("node", "a", "output", "summary"), "tone", "terse"),
                    Map.of())),
            List.of(edge("a", "b")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(tenant, runId))
        .thenReturn(Map.of("a", "{\"summary\":\"the produced summary\"}"));
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    List<Map<String, Object>> recorded = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "RECORD".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            recorded.add(context.inputs());
            return StepResult.succeeded("b-done");
          }
        };
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler(), recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SUCCEEDED);
    // the handler saw the resolved wiring: the reference replaced with the upstream value, the
    // literal passed through
    assertThat(recorded).hasSize(1);
    assertThat(recorded.get(0))
        .containsEntry("doc", "the produced summary")
        .containsEntry("tone", "terse");
  }

  @Test
  void an_unknown_output_path_fails_the_step_before_the_handler_and_any_tool() {
    // S08-12: a wiring that points at an output the upstream node does not declare is rejected
    // with a classified contract failure (validation, permanent — never retried) before the
    // handler is invoked.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(
                new WorkflowNode(
                    "a",
                    "NOOP",
                    new LinkedHashMap<>(),
                    Map.of(),
                    Map.of("summary", "the produced summary")),
                new WorkflowNode(
                    "b",
                    "RECORD",
                    new LinkedHashMap<>(),
                    Map.of("doc", Map.of("node", "a", "output", "secret")),
                    Map.of())),
            List.of(edge("a", "b")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(tenant, runId))
        .thenReturn(Map.of("a", "{\"summary\":\"the produced summary\"}"));
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    when(transitionService.transitionStep(
            any(), any(), anyString(), any(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    List<Map<String, Object>> recorded = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "RECORD".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            recorded.add(context.inputs());
            return StepResult.succeeded("b-done");
          }
        };
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler(), recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the upstream step completed; the downstream step failed as a contract violation
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.FAILED);
    // the handler was never invoked: the wiring was rejected before any call
    assertThat(recorded).isEmpty();
    // the classifier produced the permanent `validation` class and the worker recorded it
    ArgumentCaptor<String> errorClass = ArgumentCaptor.forClass(String.class);
    verify(transitionService)
        .transitionStep(
            any(),
            any(),
            anyString(),
            any(),
            eq("step.failed"),
            errorClass.capture(),
            any(),
            anyInt());
    assertThat(errorClass.getValue()).isEqualTo("validation");
    // the run is reconciled to FAILED because a step permanently failed
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    verify(transitionService, times(2))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    assertThat(runState.getAllValues().get(runState.getAllValues().size() - 1))
        .isEqualTo(WorkflowRunState.FAILED);
  }

  @Test
  void a_human_approval_pause_survives_a_restart_without_skipping_the_side_effect() {
    // S11-03 acceptance: a restart neither skips the approval nor leaves a worker thread occupied.
    // The graph gates a side effect ("send-email") behind a HUMAN_APPROVAL step ("send-report").
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("send-report", WorkflowStepState.PENDING);
    stepState.put("send-email", WorkflowStepState.PENDING);
    // the gate node carries the redacted "action" the decision binds to (never the secret payload)
    Map<String, Object> gateConfig = new LinkedHashMap<>();
    gateConfig.put("action", "Send the monthly financial report to finance@acme.example");
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(
                new WorkflowNode("send-report", "HUMAN_APPROVAL", gateConfig),
                node("send-email", "NOOP")),
            List.of(edge("send-report", "send-email")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // a recording handler proves the gated downstream side effect never runs while paused
    List<String> downstreamRuns = new ArrayList<>();
    StepHandler noop =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            downstreamRuns.add(context.stepKey());
            return StepResult.succeeded("email sent");
          }
        };

    // worker 1 drives the run until it pauses at the approval boundary
    WorkflowWorker worker = buildWorker(List.of(noop));
    worker.pollOnce(tenant);
    // the gate parked in WAITING_FOR_APPROVAL and never reached SUCCEEDED; the downstream is still
    // PENDING (its predecessor did not succeed), and the gated side effect never ran (invariant 7)
    assertThat(stepState.get("send-report")).isEqualTo(WorkflowStepState.WAITING_FOR_APPROVAL);
    assertThat(stepState.get("send-email")).isEqualTo(WorkflowStepState.PENDING);
    assertThat(downstreamRuns).isEmpty();
    // the durable approval was recorded at the pause (the checkpoint of where execution stopped),
    // and the payload fingerprint it pins is the exact digest the decision re-validates (S11-06) —
    // both halves share one algorithm, so a drifted binding can never pass the decision
    ArgumentCaptor<String> pinnedFingerprint = ArgumentCaptor.forClass(String.class);
    verify(approvalRepository)
        .create(
            eq(tenant),
            eq(runId),
            eq("send-report"),
            anyString(),
            pinnedFingerprint.capture(),
            isNull(),
            any(),
            any());
    assertThat(pinnedFingerprint.getValue())
        .isEqualTo(ApprovalPayloadFingerprint.compute("send-report", gateConfig));
    // the run is parked in WAITING_FOR_APPROVAL (the higher-level pause), not concluded; the step
    // ran READY -> RUNNING -> WAITING_FOR_APPROVAL
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    verify(transitionService, times(2))
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    assertThat(runState.getAllValues())
        .containsExactly(WorkflowRunState.RUNNING, WorkflowRunState.WAITING_FOR_APPROVAL);
    ArgumentCaptor<WorkflowStepState> stepTo = ArgumentCaptor.forClass(WorkflowStepState.class);
    verify(transitionService, times(3))
        .transitionStep(
            any(), any(), eq("send-report"), stepTo.capture(), anyString(), any(), anyInt());
    assertThat(stepTo.getAllValues())
        .containsExactly(
            WorkflowStepState.READY,
            WorkflowStepState.RUNNING,
            WorkflowStepState.WAITING_FOR_APPROVAL);
    // the run's lease is released: a paused run is not a live owner while it waits (S11-03)
    verify(runRepository).releaseLease(tenant, runId, LEASE_EPOCH);

    // a restart: a fresh worker claims the run again and drives it (same persisted stepState)
    worker = buildWorker(List.of(noop));
    worker.pollOnce(tenant);
    // the approval still holds: the gate is still waiting, the downstream still did not run — the
    // restart neither skipped the approval nor executed the gated side effect
    assertThat(stepState.get("send-report")).isEqualTo(WorkflowStepState.WAITING_FOR_APPROVAL);
    assertThat(stepState.get("send-email")).isEqualTo(WorkflowStepState.PENDING);
    assertThat(downstreamRuns).isEmpty();
    // no duplicate approval on the restart (at-least-once: one pause, one approval)
    verify(approvalRepository, times(1))
        .create(
            eq(tenant),
            eq(runId),
            eq("send-report"),
            anyString(),
            anyString(),
            isNull(),
            any(),
            any());
    // the lease was released once and never re-held: the paused run held no worker thread (S11-03)
    verify(runRepository, times(1)).releaseLease(tenant, runId, LEASE_EPOCH);
  }

  @Test
  void a_pause_records_the_configured_expiry_deadline() {
    // S16-03 (D3): the optional per-node expirySeconds TTL becomes the approval's expiry deadline,
    // measured from the injectable clock (invariant 10) — the expiry sweep only ever matches rows
    // that carry a deadline, so without this the sweep could never fire in production.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("send-report", WorkflowStepState.PENDING);
    stepState.put("send-email", WorkflowStepState.PENDING);
    // the gate node carries the redacted action summary plus the TTL in seconds
    Map<String, Object> gateConfig = new LinkedHashMap<>();
    gateConfig.put("action", "send-report");
    gateConfig.put("expirySeconds", 30);
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(
                new WorkflowNode("send-report", "HUMAN_APPROVAL", gateConfig),
                node("send-email", "NOOP")),
            List.of(edge("send-report", "send-email")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the fixed clock is the only source of "now" the deadline is measured from (invariant 10)
    Clock fixedClock = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()), fixedClock);

    worker.pollOnce(tenant);

    // the pause recorded the deadline: the fixed clock's instant plus the configured 30 seconds
    ArgumentCaptor<Instant> expiry = ArgumentCaptor.forClass(Instant.class);
    verify(approvalRepository)
        .create(
            eq(tenant),
            eq(runId),
            eq("send-report"),
            anyString(),
            anyString(),
            expiry.capture(),
            any(),
            any());
    assertThat(expiry.getValue()).isEqualTo(FIXED_INSTANT.plusSeconds(30));
    // the pause itself still holds: the gate is parked and the gated side effect never ran
    assertThat(stepState.get("send-report")).isEqualTo(WorkflowStepState.WAITING_FOR_APPROVAL);
    assertThat(stepState.get("send-email")).isEqualTo(WorkflowStepState.PENDING);
  }

  @Test
  void a_pause_records_no_expiry_when_the_node_omits_expiry_seconds() {
    // S16-03 (D3): a node without the optional expirySeconds carries no deadline — the row's
    // expiry stays SQL NULL, which the expiry sweep never matches, so the approval simply does
    // not expire on its own (the pre-TTL behavior, unchanged).
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("send-report", WorkflowStepState.PENDING);
    stepState.put("send-email", WorkflowStepState.PENDING);
    // the gate node carries the redacted action summary but no TTL
    Map<String, Object> gateConfig = new LinkedHashMap<>();
    gateConfig.put("action", "send-report");
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(
                new WorkflowNode("send-report", "HUMAN_APPROVAL", gateConfig),
                node("send-email", "NOOP")),
            List.of(edge("send-report", "send-email")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()));

    worker.pollOnce(tenant);

    // the pause recorded the approval without a deadline (no expirySeconds on the node) ...
    verify(approvalRepository)
        .create(
            eq(tenant),
            eq(runId),
            eq("send-report"),
            anyString(),
            anyString(),
            isNull(),
            any(),
            any());
    // ... and the pause still holds: the gate is parked and the gated side effect never ran
    assertThat(stepState.get("send-report")).isEqualTo(WorkflowStepState.WAITING_FOR_APPROVAL);
    assertThat(stepState.get("send-email")).isEqualTo(WorkflowStepState.PENDING);
  }

  @Test
  void a_pause_ignores_an_invalid_expiry_seconds_value() {
    // S16-03 (D3): the node config is untrusted data — a non-number and a non-positive
    // expirySeconds are both ignored (the row carries no deadline) and the pause still succeeds.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("gate-a", WorkflowStepState.PENDING);
    stepState.put("gate-b", WorkflowStepState.PENDING);
    // two gates, two unusable TTLs: a non-number value and a non-positive one
    Map<String, Object> nonNumberConfig = new LinkedHashMap<>();
    nonNumberConfig.put("action", "gate-a");
    nonNumberConfig.put("expirySeconds", "thirty");
    Map<String, Object> nonPositiveConfig = new LinkedHashMap<>();
    nonPositiveConfig.put("action", "gate-b");
    nonPositiveConfig.put("expirySeconds", 0);
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(
                new WorkflowNode("gate-a", "HUMAN_APPROVAL", nonNumberConfig),
                new WorkflowNode("gate-b", "HUMAN_APPROVAL", nonPositiveConfig)),
            List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()));

    worker.pollOnce(tenant);

    // both unusable TTLs were ignored: each pause recorded the approval without a deadline ...
    verify(approvalRepository)
        .create(
            eq(tenant), eq(runId), eq("gate-a"), anyString(), anyString(), isNull(), any(), any());
    verify(approvalRepository)
        .create(
            eq(tenant), eq(runId), eq("gate-b"), anyString(), anyString(), isNull(), any(), any());
    // ... and the pauses still hold: both gates are parked, nothing was executed
    assertThat(stepState.get("gate-a")).isEqualTo(WorkflowStepState.WAITING_FOR_APPROVAL);
    assertThat(stepState.get("gate-b")).isEqualTo(WorkflowStepState.WAITING_FOR_APPROVAL);
  }

  @Test
  void a_paused_run_waiting_for_approval_is_not_stolen_back_to_running_by_the_poll() {
    // S11-05 acceptance: the pause released the lease, so the poll CAN claim the run again — but a
    // paused run is moved only by the approval decision. The claim must be released again and no
    // run.started transition may fire, otherwise the poll would both lie about the run state
    // (WAITING_FOR_APPROVAL -> RUNNING without a decision) and race the decision's own resume edge.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(
                    runId,
                    versionId,
                    WorkflowRunState.WAITING_FOR_APPROVAL,
                    1,
                    OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId))
        .thenReturn(
            new WorkflowGraph(
                List.of(node("send-report", "HUMAN_APPROVAL"), node("send-email", "NOOP")),
                List.of(edge("send-report", "send-email"))));
    List<String> downstreamRuns = new ArrayList<>();
    StepHandler noop =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            downstreamRuns.add(context.stepKey());
            return StepResult.succeeded("email sent");
          }
        };

    WorkflowWorker worker = buildWorker(List.of(noop));
    int processed = worker.pollOnce(tenant);

    // no progress, no state machine moves, no gated side effect — the pause is left durable
    assertThat(processed).isZero();
    verify(transitionService, never()).transitionRun(any(), any(), any(), any(), any(), anyInt());
    verify(transitionService, never())
        .transitionStep(any(), any(), any(), any(), any(), any(), anyInt());
    verify(stepRepository, never()).createStep(any(), any(), anyString(), anyInt(), any());
    assertThat(downstreamRuns).isEmpty();
    // the accidental claim is released again, so the run stays claimable for the resume (S11-04)
    verify(runRepository, times(1)).releaseLease(tenant, runId, LEASE_EPOCH);
  }

  @Test
  void a_run_already_running_when_claimed_is_driven_without_a_second_run_started() {
    // S11-05 acceptance: a run already RUNNING when claimed — resumed by an approval decision, or
    // re-claimed after its owner's lease expired — is driven without the run.started transition
    // (the state machine forbids RUNNING -> RUNNING). The re-drive picks up the persisted step
    // states and concludes the run; a second run.started would be a lie about the run's history.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("extract", WorkflowStepState.PENDING);

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId))
        .thenReturn(new WorkflowGraph(List.of(node("extract", "NOOP")), List.of()));
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    StepHandler noop =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            return StepResult.succeeded("extracted");
          }
        };

    WorkflowWorker worker = buildWorker(List.of(noop));
    int processed = worker.pollOnce(tenant);

    assertThat(processed).isOne();
    // the parked step was driven to its conclusion ...
    assertThat(stepState.get("extract")).isEqualTo(WorkflowStepState.SUCCEEDED);
    // ... WITHOUT a run.started: the run never paused, so the re-drive is invisible on the run's
    // transition history; the only run-level moves are the resume's own SUCCEEDED conclusion
    verify(transitionService, never())
        .transitionRun(any(), any(), eq(WorkflowRunState.RUNNING), anyString(), any(), anyInt());
    verify(transitionService)
        .transitionRun(
            eq(tenant),
            eq(runId),
            eq(WorkflowRunState.SUCCEEDED),
            eq("run.finished"),
            eq("agentflow-worker"),
            anyInt());
    // the step ran READY -> RUNNING -> SUCCEEDED under its own step.* events
    ArgumentCaptor<String> stepEvents = ArgumentCaptor.forClass(String.class);
    verify(transitionService, times(3))
        .transitionStep(
            eq(tenant), eq(runId), eq("extract"), any(), stepEvents.capture(), any(), anyInt());
    assertThat(stepEvents.getAllValues())
        .containsExactly("step.ready", "step.running", "step.succeeded");
  }

  // ---------------------------------------------------------------------------
  // S07-18: service identity — the stable service subject, never the instance id
  // ---------------------------------------------------------------------------

  @Test
  void the_worker_runs_under_the_stable_service_subject_even_when_an_instance_id_is_configured() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("extract", WorkflowStepState.PENDING);

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId))
        .thenReturn(new WorkflowGraph(List.of(node("extract", "NOOP")), List.of()));
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    StepHandler noop =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            return StepResult.succeeded("extracted");
          }
        };

    // A per-instance lease id configured on the worker: the run still runs under the stable
    // service principal subject (S07-18), never the per-instance identity.
    WorkerProps workerProps = WorkerProps.defaults();
    workerProps = workerProps.withInstanceId("a-per-instance-lease-id");
    AgentFlowProperties properties = mock(AgentFlowProperties.class);
    when(properties.getWorker()).thenReturn(workerProps);
    WorkflowWorker worker = buildWorker(List.of(noop), properties);

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isOne();
    // the only run-level move is the resume's own SUCCEEDED conclusion — and the actor is the
    // stable service subject, not the configured lease identity
    verify(transitionService)
        .transitionRun(
            eq(tenant),
            eq(runId),
            eq(WorkflowRunState.SUCCEEDED),
            eq("run.finished"),
            eq("agentflow-worker"),
            anyInt());
  }

  // ---------------------------------------------------------------------------
  // S13-11: step-duration timer and step-retry counter
  // ---------------------------------------------------------------------------

  @Test
  void a_successful_step_records_a_step_duration_sample() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "NOOP")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });

    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()), registry);

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    Timer duration = registry.find(WorkflowWorker.STEP_DURATION_METRIC).timer();
    assertThat(duration).isNotNull();
    assertThat(duration.count()).isEqualTo(1);
  }

  @Test
  void a_transient_fault_increments_the_step_retry_counter() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    String stepKey = "a";

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put(stepKey, WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node(stepKey, "THROW")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.QUEUED, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(
            any(), any(), anyString(), any(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    StepHandler throwing =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "THROW".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            throw new RuntimeException("connection refused");
          }
        };

    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    WorkflowWorker worker = buildWorker(List.of(throwing), registry);

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get(stepKey)).isEqualTo(WorkflowStepState.RETRY_WAIT);
    io.micrometer.core.instrument.Counter retries =
        registry.find(WorkflowWorker.STEP_RETRY_METRIC).counter();
    assertThat(retries).isNotNull();
    assertThat(retries.count()).isEqualTo(1.0);
  }

  // ---------------------------------------------------------------------------
  // Re-claim reconciliation of orphaned in-flight steps (S16-04, G1 / ADR-031)
  // ---------------------------------------------------------------------------

  @Test
  void a_reclaimed_run_reconciles_its_orphaned_in_flight_steps_before_re_driving_them() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    // a chain re-claimed after its owner died: 'a' had completed before the crash, 'b' was
    // RUNNING mid-attempt and 'c' was READY (the resolver had committed PENDING -> READY) when
    // the owner died; 'd' never started. Both orphans must be re-queued so the resolver re-drives
    // them and the run completes.
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.SUCCEEDED);
    stepState.put("b", WorkflowStepState.RUNNING);
    stepState.put("c", WorkflowStepState.READY);
    stepState.put("d", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(
            List.of(node("a", "NOOP"), node("b", "NOOP"), node("c", "NOOP"), node("d", "NOOP")),
            List.of(edge("a", "b"), edge("b", "c"), edge("c", "d")));

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    // the run was already RUNNING when claimed (the dead owner's lease expired): the claim skips
    // the run.started transition (RUNNING -> RUNNING is forbidden) and drives the run
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the reconciliation re-queues an orphan (RUNNING / READY -> PENDING) through the single
    // transition service; every other step is a no-op
    when(transitionService.reconcileOrphanedStep(any(), any(), anyString(), anyString(), anyInt()))
        .thenAnswer(
            inv -> {
              String key = inv.getArgument(2);
              WorkflowStepState current = stepState.get(key);
              if (current == WorkflowStepState.RUNNING || current == WorkflowStepState.READY) {
                stepState.put(key, WorkflowStepState.PENDING);
                return true;
              }
              return false;
            });
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the run completes: both orphans were re-queued and re-driven to success alongside 'd'
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("c")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("d")).isEqualTo(WorkflowStepState.SUCCEEDED);
    // the reconciliation pass fenced on this claim's epoch and touched only the two orphans
    ArgumentCaptor<String> reconciled = ArgumentCaptor.forClass(String.class);
    verify(transitionService, times(2))
        .reconcileOrphanedStep(
            eq(tenant), eq(runId), reconciled.capture(), eq("agentflow-worker"), eq(LEASE_EPOCH));
    assertThat(reconciled.getAllValues()).containsExactly("b", "c");
    // the run is reconciled to SUCCEEDED once every step is terminal and successful (the run was
    // already RUNNING at the claim, so run.started is not re-transitioned)
    ArgumentCaptor<WorkflowRunState> runState = ArgumentCaptor.forClass(WorkflowRunState.class);
    verify(transitionService)
        .transitionRun(any(), any(), runState.capture(), anyString(), any(), anyInt());
    assertThat(runState.getValue()).isEqualTo(WorkflowRunState.SUCCEEDED);
  }

  @Test
  void a_reconciliation_denial_does_not_kill_the_drive_of_the_rest_of_the_run() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    // two independent nodes: 'b' is a RUNNING orphan whose re-queue is refused (a lost race or a
    // stale epoch), 'a' is a fresh PENDING step the same claim must still drive
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.RUNNING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "NOOP"), node("b", "NOOP")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the reconciliation of the orphan 'b' is refused: the step is not this owner's to re-queue
    when(transitionService.reconcileOrphanedStep(any(), any(), anyString(), anyString(), anyInt()))
        .thenAnswer(
            inv -> {
              if ("b".equals(inv.getArgument(2))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT);
              }
              return false;
            });
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()));

    int processed = worker.pollOnce(tenant);

    // the denial is contained: the rest of the run is still driven, and the orphan is left
    // untouched - its re-queue is retried by the next re-claim (at-least-once, invariant 3)
    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.RUNNING);
    // a mixed terminal / in-flight step set must not close the run: it stays RUNNING
    verify(transitionService, never())
        .transitionRun(any(), any(), any(), anyString(), any(), anyInt());
  }

  @Test
  void a_due_retry_is_re_driven_and_executed_inline_on_re_claim() {
    // S16-20 acceptance: an orphaned RETRY_WAIT step re-starts at re-claim once its backoff
    // elapsed. The retry pass re-drives it through the fenced transition service, then runs its
    // handler inline in this poll (the resolver only ever considers PENDING steps).
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.RETRY_WAIT);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "NOOP")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the step's backoff elapsed: the due-retry read returns it
    when(stepRepository.findDueRetryWaitSteps(tenant, runId)).thenReturn(List.of("a"));
    // the fenced re-drive moves the step back to RUNNING (the service's conditional update)
    when(transitionService.reDriveRetryWaitStep(any(), any(), anyString(), anyString(), anyInt()))
        .thenAnswer(
            inv -> {
              if (stepState.get(inv.getArgument(2)) == WorkflowStepState.RETRY_WAIT) {
                stepState.put(inv.getArgument(2), WorkflowStepState.RUNNING);
                return true;
              }
              return false;
            });
    // a recording handler proves the re-driven step's handler ran inline in this poll
    List<String> executed = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            executed.add(context.stepKey());
            return StepResult.succeeded("done");
          }
        };

    WorkflowWorker worker = buildWorker(List.of(recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(executed).containsExactly("a");
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
    // the re-drive is fenced on this claim's epoch and runs under the worker principal
    verify(transitionService)
        .reDriveRetryWaitStep(tenant, runId, "a", "agentflow-worker", LEASE_EPOCH);
    // the run closes once the re-driven step succeeded (every step terminal)
    verify(transitionService)
        .transitionRun(
            eq(tenant), eq(runId), eq(WorkflowRunState.SUCCEEDED), anyString(), any(), anyInt());
  }

  @Test
  void a_re_drive_denial_is_contained_and_the_rest_of_the_run_is_still_driven() {
    // S16-04 convention: a refused re-drive (stale epoch, lost race) never kills the drive of
    // the rest of the run - the step is left untouched and retried by the next poll.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.RETRY_WAIT);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "NOOP"), node("b", "NOOP")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    when(stepRepository.findDueRetryWaitSteps(tenant, runId)).thenReturn(List.of("a"));
    // the re-drive is refused: the fence moved or another writer won the race
    when(transitionService.reDriveRetryWaitStep(any(), any(), anyString(), anyString(), anyInt()))
        .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT));
    List<String> executed = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            executed.add(context.stepKey());
            return StepResult.succeeded("done");
          }
        };

    WorkflowWorker worker = buildWorker(List.of(recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the denied step is left in RETRY_WAIT; the rest of the run is still driven to completion
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.RETRY_WAIT);
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(executed).containsExactly("b");
    // the retry pass did attempt the re-drive (the denial itself is contained above)
    verify(transitionService)
        .reDriveRetryWaitStep(tenant, runId, "a", "agentflow-worker", LEASE_EPOCH);
  }

  @Test
  void a_re_drive_noop_skips_a_step_another_writer_already_re_drove() {
    // Idempotency (invariant 3): the fenced re-drive is a conditional update - when another
    // writer (or an earlier pass) already re-drove the step, it matches no row and the worker
    // skips it: the handler must not run twice.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.RETRY_WAIT);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "NOOP")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    when(stepRepository.findDueRetryWaitSteps(tenant, runId)).thenReturn(List.of("a"));
    // the re-drive matched no row: the step was already re-driven (it stays RETRY_WAIT in this
    // harness because only the service moves it)
    when(transitionService.reDriveRetryWaitStep(any(), any(), anyString(), anyString(), anyInt()))
        .thenReturn(false);
    List<String> executed = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            executed.add(context.stepKey());
            return StepResult.succeeded("done");
          }
        };

    WorkflowWorker worker = buildWorker(List.of(recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the step is skipped: its handler never ran, and it stays where it was
    assertThat(executed).isEmpty();
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.RETRY_WAIT);
    verify(transitionService)
        .reDriveRetryWaitStep(tenant, runId, "a", "agentflow-worker", LEASE_EPOCH);
  }

  @Test
  void a_quiescent_drive_of_a_still_running_run_releases_the_lease() {
    // S16-20 (D2): the drive went quiescent with a step parked in its retry backoff - no worker
    // thread is working the run, so the lease is released (fenced on this claim's epoch) instead
    // of being held until it expires: the next poll re-claims the run and re-drives the due
    // retry (precedent: the approval pause releases the lease the same way, S11-03).
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.RETRY_WAIT);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "NOOP")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    // no retry is due yet: the due-retry read returns nothing
    when(stepRepository.findDueRetryWaitSteps(tenant, runId)).thenReturn(List.of());
    List<String> executed = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            executed.add(context.stepKey());
            return StepResult.succeeded("done");
          }
        };

    WorkflowWorker worker = buildWorker(List.of(recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // the parked step is untouched and its handler never ran
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.RETRY_WAIT);
    assertThat(executed).isEmpty();
    // the run is not concluded (it stays RUNNING for the next poll) and its lease is released
    verify(transitionService, never())
        .transitionRun(any(), any(), any(), anyString(), any(), anyInt());
    verify(runRepository).releaseLease(tenant, runId, LEASE_EPOCH);
  }

  @Test
  void the_retry_pass_runs_after_the_orphan_reconciliation_pass() {
    // Both passes run at re-claim, in order: the orphan reconciliation (S16-04) first, then the
    // due-retry re-drive (S16-20) - the cancel drain keeps precedence over both.
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();

    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("b", WorkflowStepState.RUNNING);
    stepState.put("c", WorkflowStepState.RETRY_WAIT);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("b", "NOOP"), node("c", "NOOP")), List.of());

    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(runId, versionId, WorkflowRunState.RUNNING, 1, OffsetDateTime.now())));
    when(versionService.loadGraph(tenant, versionId)).thenReturn(graph);
    when(stepRepository.findStepStatuses(tenant, runId))
        .thenAnswer(
            inv ->
                stepState.entrySet().stream()
                    .map(e -> new StepStatusRow(e.getKey(), e.getValue(), LEASE_EPOCH))
                    .collect(Collectors.toList()));
    when(stepRepository.findStepOutputs(any(), any())).thenReturn(Collections.emptyMap());
    doNothing().when(stepRepository).createStep(any(), any(), anyString(), anyInt(), any());
    when(transitionService.transitionStep(any(), any(), anyString(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
    // the orphan pass re-queues the in-flight step; the retry pass re-drives the due retry
    when(transitionService.reconcileOrphanedStep(any(), any(), anyString(), anyString(), anyInt()))
        .thenAnswer(
            inv -> {
              if ("b".equals(inv.getArgument(2))) {
                stepState.put(inv.getArgument(2), WorkflowStepState.PENDING);
                return true;
              }
              return false;
            });
    when(stepRepository.findDueRetryWaitSteps(tenant, runId)).thenReturn(List.of("c"));
    when(transitionService.reDriveRetryWaitStep(any(), any(), anyString(), anyString(), anyInt()))
        .thenAnswer(
            inv -> {
              if (stepState.get(inv.getArgument(2)) == WorkflowStepState.RETRY_WAIT) {
                stepState.put(inv.getArgument(2), WorkflowStepState.RUNNING);
                return true;
              }
              return false;
            });
    List<String> executed = new ArrayList<>();
    StepHandler recording =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "NOOP".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            executed.add(context.stepKey());
            return StepResult.succeeded("done");
          }
        };

    WorkflowWorker worker = buildWorker(List.of(recording));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    // both steps conclude: the orphan is re-queued and driven, the due retry is re-driven inline
    assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(stepState.get("c")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(executed).containsExactlyInAnyOrder("b", "c");
    // the orphan pass runs before the retry pass
    InOrder inOrder = inOrder(transitionService);
    inOrder
        .verify(transitionService)
        .reconcileOrphanedStep(eq(tenant), eq(runId), eq("b"), anyString(), anyInt());
    inOrder
        .verify(transitionService)
        .reDriveRetryWaitStep(eq(tenant), eq(runId), eq("c"), anyString(), anyInt());
  }

  private List<String> messagesAt(Level level) {
    return logEvents.list.stream()
        .filter(event -> event.getLevel() == level)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private List<String> capturedMessages() {
    return logEvents.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  private static WorkflowNode node(String id, String type) {
    return new WorkflowNode(id, type, new LinkedHashMap<>());
  }

  private static WorkflowEdge edge(String from, String to) {
    return new WorkflowEdge(from, to);
  }

  private WorkflowWorker buildWorker(List<StepHandler> handlers) {
    AgentFlowProperties properties = mock(AgentFlowProperties.class);
    when(properties.getWorker()).thenReturn(WorkerProps.defaults());
    return new WorkflowWorker(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        null,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties);
  }

  private WorkflowWorker buildWorker(List<StepHandler> handlers, Clock clock) {
    AgentFlowProperties properties = mock(AgentFlowProperties.class);
    when(properties.getWorker()).thenReturn(WorkerProps.defaults());
    return new WorkflowWorker(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        null,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties,
        clock);
  }

  private WorkflowWorker buildWorker(List<StepHandler> handlers, AgentFlowProperties properties) {
    return new WorkflowWorker(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        null,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties);
  }

  private WorkflowWorker buildWorker(List<StepHandler> handlers, SimpleMeterRegistry registry) {
    AgentFlowProperties properties = mock(AgentFlowProperties.class);
    when(properties.getWorker()).thenReturn(WorkerProps.defaults());
    return new WorkflowWorker(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        null,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties,
        Clock.systemUTC(),
        registry);
  }
}
