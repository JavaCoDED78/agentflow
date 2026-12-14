package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.WorkerProps;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowEdge;
import com.example.agentflow.workflowdefinition.domain.WorkflowGraph;
import com.example.agentflow.workflowdefinition.domain.WorkflowNode;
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
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * DB-free tests for the S16-06 step span ({@link WorkflowWorker}): one {@code
 * WorkflowWorker#executeStep} span per step-handler invocation, parented under the run's persisted
 * request traceparent (S16-21 single-trace continuity: the API/outbox leg and the worker leg land
 * in ONE trace) — a run without one (legacy row, create without a trace context) falls back to a
 * ROOT span — made current around the handler call so nested instrumentation auto-parents under it,
 * with the closed-vocabulary attributes {@code agentflow.step.type} / {@code agentflow.step.status}
 * and the classified fault recorded on the failure paths (never the raw exception message —
 * invariant 8). The worker harness mirrors {@code WorkflowWorkerTest}: mocked persistence /
 * transition / lease collaborators and a mutable step-state map, so each pass of the event loop
 * observes the state left by the previous one.
 */
class WorkflowWorkerStepSpanTest {

  private static final int LEASE_EPOCH = 3;

  // A W3C Trace-Context trace-parent (the same shape the RunService tests thread): the run's
  // persisted request traceparent the worker restores as the step-span parent (S16-21).
  private static final String REQUEST_TRACE_PARENT =
      "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  private final WorkflowRunRepository runRepository = mock(WorkflowRunRepository.class);
  private final WorkflowStepRunRepository stepRepository = mock(WorkflowStepRunRepository.class);
  private final WorkflowVersionService versionService = mock(WorkflowVersionService.class);
  private final RunLeaseService leaseService = mock(RunLeaseService.class);
  private final RunStateMachineService transitionService = mock(RunStateMachineService.class);
  private final CheckpointAdapter checkpointAdapter = mock(CheckpointAdapter.class);
  private final ApprovalRepository approvalRepository = mock(ApprovalRepository.class);

  @Test
  void a_run_without_a_request_traceparent_still_emits_a_root_step_span() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "NOOP")), List.of());
    stubLoop(tenant, runId, versionId, stepState, graph);

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker =
          buildWorker(List.of(new DeterministicStepHandler()), fixture.provider);

      int processed = worker.pollOnce(tenant);

      assertThat(processed).isEqualTo(1);
      assertThat(fixture.spans()).hasSize(1);
      SpanData span = fixture.spans().get(0);
      assertThat(span.getName()).isEqualTo("WorkflowWorker#executeStep");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.step.type")))
          .isEqualTo("NOOP");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.step.status")))
          .isEqualTo("succeeded");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("correlation_id")))
          .isEqualTo(runId.toString());
      // S16-21 fallback: the run carries no request traceparent (a legacy row, or a create without
      // a trace context), so the step span roots — the pre-S16-21 behaviour, kept for the NULL
      // path (MessagingTracing.parentContext maps null to Context.root()).
      assertThat(span.getParentSpanContext().isValid()).isFalse();
      // A successful step leaves the OTel status UNSET (ERROR is reserved for fault paths).
      assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    }
  }

  @Test
  void a_run_with_a_request_traceparent_parents_the_step_span_under_that_trace() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "NOOP")), List.of());
    // S16-21: the run carries the creating request's traceparent; the step span rejoins that
    // trace instead of rooting — one run = one trace.
    stubLoop(tenant, runId, versionId, stepState, graph, REQUEST_TRACE_PARENT);

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker =
          buildWorker(List.of(new DeterministicStepHandler()), fixture.provider);

      int processed = worker.pollOnce(tenant);

      assertThat(processed).isEqualTo(1);
      assertThat(fixture.spans()).hasSize(1);
      SpanData span = fixture.spans().get(0);
      // The parent is the run's persisted trace context: VALID, carrying the traceparent's
      // trace id and span id — the worker leg joins the ONE trace the run started in.
      assertThat(span.getParentSpanContext().isValid()).isTrue();
      assertThat(span.getTraceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
      assertThat(span.getParentSpanContext().getSpanId()).isEqualTo("00f067aa0ba902b7");
      // The span name and attributes are unchanged by the trace continuity (the S16-06 contract).
      assertThat(span.getName()).isEqualTo("WorkflowWorker#executeStep");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.step.type")))
          .isEqualTo("NOOP");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("correlation_id")))
          .isEqualTo(runId.toString());
      assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.UNSET);
    }
  }

  @Test
  void a_two_step_chain_emits_one_step_span_per_handler_invocation() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    stepState.put("b", WorkflowStepState.PENDING);
    WorkflowGraph graph =
        new WorkflowGraph(List.of(node("a", "NOOP"), node("b", "NOOP")), List.of(edge("a", "b")));
    stubLoop(tenant, runId, versionId, stepState, graph);

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker =
          buildWorker(List.of(new DeterministicStepHandler()), fixture.provider);

      int processed = worker.pollOnce(tenant);

      assertThat(processed).isEqualTo(1);
      assertThat(fixture.spans()).hasSize(2);
      assertThat(fixture.spans())
          .extracting(SpanData::getName)
          .containsOnly("WorkflowWorker#executeStep");
      assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
      assertThat(stepState.get("b")).isEqualTo(WorkflowStepState.SUCCEEDED);
    }
  }

  @Test
  void a_throwing_step_marks_the_span_error_with_the_classified_token() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "THROW")), List.of());
    stubLoop(tenant, runId, versionId, stepState, graph);
    // The fault handler throws a transient infra fault (a connection the retry can re-establish),
    // exactly as the retry-classifier tests do.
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

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker = buildWorker(List.of(throwing), fixture.provider);

      int processed = worker.pollOnce(tenant);

      assertThat(processed).isEqualTo(1);
      assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.RETRY_WAIT);
      assertThat(fixture.spans()).hasSize(1);
      SpanData span = fixture.spans().get(0);
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.step.status")))
          .isEqualTo("retry_wait");
      assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
      // The recorded exception carries the classified taxonomy value, never the raw message.
      assertThat(span.getEvents()).hasSize(1);
      EventData event = span.getEvents().get(0);
      assertThat(event.getName()).isEqualTo("exception");
      assertThat(event.getAttributes().get(AttributeKey.stringKey("exception.message")))
          .contains("transient_infra");
    }
  }

  @Test
  void the_step_span_is_current_around_the_handler_call() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "CAPTURE")), List.of());
    stubLoop(tenant, runId, versionId, stepState, graph);
    // The handler observes the current span: it must be the step span, so nested instrumentation
    // (the tool span, provider calls) auto-parents under it (S16-21 single-trace continuity).
    List<String> currentSpanIds = new ArrayList<>();
    StepHandler capturing =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "CAPTURE".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            currentSpanIds.add(Span.current().getSpanContext().getSpanId());
            return StepResult.succeeded("{\"ok\":true}");
          }
        };

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker = buildWorker(List.of(capturing), fixture.provider);

      int processed = worker.pollOnce(tenant);

      assertThat(processed).isEqualTo(1);
      assertThat(currentSpanIds).hasSize(1);
      assertThat(fixture.spans()).hasSize(1);
      assertThat(currentSpanIds.get(0))
          .isEqualTo(fixture.spans().get(0).getSpanContext().getSpanId());
    }
  }

  @Test
  void a_denied_step_marks_the_span_failed_without_reaching_a_tool_span() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "DENIED")), List.of());
    stubLoop(tenant, runId, versionId, stepState, graph);
    // A tool-policy refusal is thrown by the TOOL_CALL handler before the executor runs (S16-06
    // spike finding); the worker sees it as a permanent authorization fault. The classifier maps
    // the real ToolPolicyDenialException by class-name prefix (no compile edge), so this test
    // exercises the same visibility mechanism with the taxonomy's authorization class.
    StepHandler denied =
        new StepHandler() {
          @Override
          public boolean supports(String nodeType) {
            return "DENIED".equals(nodeType);
          }

          @Override
          public StepResult handle(StepExecutionContext context) {
            throw new SecurityException("scope tool:x is not allowed");
          }
        };

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker = buildWorker(List.of(denied), fixture.provider);

      int processed = worker.pollOnce(tenant);

      assertThat(processed).isEqualTo(1);
      assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.FAILED);
      // Exactly one span: the step span. A denial never reaches the executor, so no tool span
      // exists — the denial is visible through the failed step span only.
      assertThat(fixture.spans()).hasSize(1);
      SpanData span = fixture.spans().get(0);
      assertThat(span.getName()).isEqualTo("WorkflowWorker#executeStep");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("agentflow.step.status")))
          .isEqualTo("failed");
      assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
      assertThat(span.getEvents()).hasSize(1);
      assertThat(
              span.getEvents()
                  .get(0)
                  .getAttributes()
                  .get(AttributeKey.stringKey("exception.message")))
          .contains("authorization");
    }
  }

  @Test
  void a_worker_without_a_tracer_provider_runs_unchanged() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID versionId = UUID.randomUUID();
    Map<String, WorkflowStepState> stepState = new LinkedHashMap<>();
    stepState.put("a", WorkflowStepState.PENDING);
    WorkflowGraph graph = new WorkflowGraph(List.of(node("a", "NOOP")), List.of());
    stubLoop(tenant, runId, versionId, stepState, graph);

    // The tracer-absent constructor path (tests + the DB-less skeleton): no tracer provider, so
    // no span is started and the step behaves exactly as before S16-06.
    WorkflowWorker worker = buildWorker(List.of(new DeterministicStepHandler()));

    int processed = worker.pollOnce(tenant);

    assertThat(processed).isEqualTo(1);
    assertThat(stepState.get("a")).isEqualTo(WorkflowStepState.SUCCEEDED);
  }

  /** The mocked event-loop collaborators' shared stubbing (mirrors {@code WorkflowWorkerTest}). */
  private void stubLoop(
      UUID tenant,
      UUID runId,
      UUID versionId,
      Map<String, WorkflowStepState> stepState,
      WorkflowGraph graph) {
    stubLoop(tenant, runId, versionId, stepState, graph, null);
  }

  /**
   * The shared stubbing with the run's persisted request traceparent (S16-21): {@code null} keeps
   * the root-span fallback (legacy/untraced run), a value makes the step span rejoin that trace.
   */
  private void stubLoop(
      UUID tenant,
      UUID runId,
      UUID versionId,
      Map<String, WorkflowStepState> stepState,
      WorkflowGraph graph,
      String requestTraceparent) {
    when(leaseService.claim(any(), any())).thenReturn(LEASE_EPOCH);
    when(runRepository.findClaimableRuns(tenant)).thenReturn(List.of(runId));
    when(runRepository.findRun(tenant, runId))
        .thenReturn(
            Optional.of(
                new RunView(
                    runId,
                    versionId,
                    WorkflowRunState.QUEUED,
                    1,
                    OffsetDateTime.now(),
                    requestTraceparent)));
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
    // The 8-arg (fault) overload mutates the observed state like the 6-arg one does.
    when(transitionService.transitionStep(
            any(), any(), anyString(), any(), any(), any(), any(), anyInt()))
        .thenAnswer(
            inv -> {
              stepState.put(inv.getArgument(2), inv.getArgument(3));
              return inv.getArgument(3);
            });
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

  private WorkflowWorker buildWorker(List<StepHandler> handlers, SdkTracerProvider tracerProvider) {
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
        new SimpleMeterRegistry(),
        tracerProvider);
  }

  private static WorkflowNode node(String id, String type) {
    return new WorkflowNode(id, type, new LinkedHashMap<>());
  }

  private static WorkflowEdge edge(String from, String to) {
    return new WorkflowEdge(from, to);
  }

  /**
   * In-memory span fixture: an {@link SdkTracerProvider} plus the finished spans, in finish order
   * (the same pattern the messaging boundary tests use; kept self-contained here because the
   * package-cycle gate also analyses test classes).
   */
  private static final class SpanFixture implements AutoCloseable {
    private final List<SpanData> spans = new CopyOnWriteArrayList<>();
    private final SdkTracerProvider provider =
        SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(new RecordingExporter(spans)))
            .build();

    static SpanFixture create() {
      return new SpanFixture();
    }

    List<SpanData> spans() {
      return List.copyOf(spans);
    }

    @Override
    public void close() {
      provider.close();
    }
  }

  /** The exporter half of {@link SpanFixture}: retains every finished span. */
  private static final class RecordingExporter implements SpanExporter {
    private final List<SpanData> spans;

    RecordingExporter(List<SpanData> spans) {
      this.spans = spans;
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> batch) {
      spans.addAll(batch);
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode flush() {
      return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
      return CompletableResultCode.ofSuccess();
    }
  }
}
