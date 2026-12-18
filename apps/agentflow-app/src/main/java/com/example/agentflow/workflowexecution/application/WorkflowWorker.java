package com.example.agentflow.workflowexecution.application;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.ExecutionProps;
import com.example.agentflow.messaging.application.MessagingTracing;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowGraph;
import com.example.agentflow.workflowdefinition.domain.WorkflowNode;
import com.example.agentflow.workflowexecution.domain.ApprovalPayloadFingerprint;
import com.example.agentflow.workflowexecution.domain.DagReadinessResolver;
import com.example.agentflow.workflowexecution.domain.RunExecutionLimitExceeded;
import com.example.agentflow.workflowexecution.domain.RunExecutionLimits;
import com.example.agentflow.workflowexecution.domain.RunExecutionMonitor;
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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Durable workflow worker (S07-08): a tenant-scoped event loop that claims runs, materializes the
 * pinned graph's steps, executes the ready ones through the {@link StepHandler} SPI, and reconciles
 * the run state. Every state change goes through the single transition service ({@link
 * RunStateMachineService}) with the tenant-scoped conditional update and the {@code lease_epoch}
 * fence (invariants 4 and 5); the worker holds no in-flight state of its own, so a restart leaves
 * each run at its last persisted state for recovery.
 *
 * <p>The blocking {@link StepHandler#handle} runs <em>outside</em> any transaction: the claim and
 * each step/run transition commit through their own {@code @Transactional} service method, so no
 * transaction holds the {@code workflow_runs} row lock across the handler. That is deliberate — the
 * run-level lease heartbeat ({@link RunHeartbeatService}, S07-04) extends {@code lease_until} from
 * a dedicated thread <em>during</em> a long-running step, and a fenced lease {@code UPDATE} cannot
 * run while this worker's poll transaction still locks the row (the gap-b fix). {@link #pollOnce}
 * is therefore not itself {@code @Transactional}.
 *
 * <p><b>Production wiring:</b> the bean is created only in the {@code workflow-worker} role ({@code
 * agentflow.worker.loop-enabled=true} with a database configured), mirroring the ingestion worker's
 * gating. The {@code api} role and the DB-less skeleton never create a worker — the {@code
 * WorkerLifecycle} that drives the loop is gated identically and fails loudly if the two ever drift
 * apart.
 *
 * @see RunStateMachineService
 * @see RunHeartbeatService
 */
@Component
@ConditionalOnProperty(prefix = "agentflow.worker", name = "loop-enabled", havingValue = "true")
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class WorkflowWorker implements DisposableBean {

  /** The output-schema version carried on every step checkpoint this worker persists (S07-07). */
  public static final String STEP_OUTPUT_SCHEMA_VERSION = "1";

  /**
   * The {@code HUMAN_APPROVAL} node type (a side-effect boundary, {@code workflowdefinition}). At
   * this boundary a step pauses the run for a human decision instead of running a handler (S11-03).
   */
  private static final String HUMAN_APPROVAL = "HUMAN_APPROVAL";

  /**
   * The step-duration timer (S13-11): one sample per handler invocation, in seconds. No labels —
   * high-cardinality ids never live in metric labels (invariant 9).
   */
  static final String STEP_DURATION_METRIC = "agentflow.workflowexecution.step.duration.seconds";

  /**
   * The step-retry counter (S13-11): one increment per step actually moved to RETRY_WAIT. No
   * labels.
   */
  static final String STEP_RETRY_METRIC = "agentflow.workflowexecution.step.retry.total";

  private static final Logger log = LoggerFactory.getLogger(WorkflowWorker.class);

  private final WorkflowRunRepository runRepository;
  private final WorkflowStepRunRepository stepRepository;
  private final WorkflowVersionService versionService;
  private final RunLeaseService leaseService;
  private final RunHeartbeatService heartbeat;
  private final RunStateMachineService transitionService;
  private final CheckpointAdapter checkpointAdapter;

  /** The approvals owner: the durable pause at a {@code HUMAN_APPROVAL} boundary (S11-03). */
  private final ApprovalRepository approvalRepository;

  private final List<StepHandler> handlers;

  /**
   * The stable service-principal actor the worker runs under (S07-18, {@link ServiceIdentity}):
   * every transition, row and audit record it writes goes out under this subject, so the run
   * history is uniformly attributable to the platform service rather than to a per-instance id.
   */
  private final String actor;

  private final AgentFlowProperties properties;

  /**
   * The injectable clock (invariant 10): the only source of "now" for the per-run wall-clock bound
   * (S11-13). The poll loop is driven by {@link WorkerLifecycle}, so tests inject a clock whose
   * instant advances to exercise the wall-clock breach deterministically.
   */
  private final Clock clock;

  /** The meter registry the S13-11 step meters register on (throwaway when unwired). */
  private final MeterRegistry meterRegistry;

  /** The tracer the S16-06 step span starts on; {@code null} when tracing is disabled. */
  private final Tracer tracer;

  /** The S13-11 step-duration timer; no labels. */
  private final Timer stepDuration;

  /** The S13-11 step-retry counter; no labels. */
  private final Counter stepRetries;

  /**
   * The per-run hard execution limits (S11-13), read once from the configuration (or the defaults
   * when no database-less skeleton leaves {@code AgentFlowProperties#getExecution()} unset): the
   * bounds the per-run {@link RunExecutionMonitor} checks the loop against.
   */
  private final RunExecutionLimits executionLimits;

  /**
   * The DAG readiness resolver (S08-11): the pure gate that turns the pinned graph plus the
   * persisted step states into this pass's ready / skipped / cancelled step lists. Stateless, so a
   * single instance serves the worker's whole lifetime.
   */
  private final DagReadinessResolver readinessResolver = new DagReadinessResolver();

  /**
   * The step input mapping seam (S08-12): resolves the node's {@code input} wiring against the
   * completed predecessors' persisted outputs <em>before</em> the handler (and any tool) is
   * invoked, so an unknown path, a type violation or a null value fails the step as a classified
   * contract failure instead of reaching a call. Stateless, so a single instance serves the
   * worker's whole lifetime.
   */
  private final StepInputResolver stepInputResolver = new StepInputResolver();

  /**
   * The heartbeat scheduler: a single daemon thread that extends the run's lease while a step is
   * executing (S07-04, the gap-b fix). {@code null} when no {@link RunHeartbeatService} is wired —
   * a DB-less skeleton has no lease to extend — so the loop never starts a thread that writes
   * nothing.
   */
  private final ScheduledExecutorService heartbeatScheduler;

  /**
   * @param runRepository the tenant-scoped run repository
   * @param stepRepository the tenant-scoped step repository
   * @param versionService the pinned graph loader (the {@code workflowdefinition} public API)
   * @param leaseService the run claim service (S07-03)
   * @param heartbeat the run lease heartbeat (S07-04); {@code null} when no database is configured
   *     (a DB-less skeleton has no lease to extend), so the loop starts no heartbeat thread
   * @param transitionService the single step / run transition service (invariant 4)
   * @param checkpointAdapter the redacting, size-bounding checkpoint seam (S07-07)
   * @param approvalRepository the approvals owner (the durable pause at a {@code HUMAN_APPROVAL}
   *     boundary — S11-03)
   * @param handlers the {@link StepHandler} beans, resolved by node type at runtime
   * @param properties the validated application configuration (the service-client decision is read
   *     from it; the stable service subject is derived from {@link ServiceIdentity}, not from the
   *     instance id)
   */
  public WorkflowWorker(
      WorkflowRunRepository runRepository,
      WorkflowStepRunRepository stepRepository,
      WorkflowVersionService versionService,
      RunLeaseService leaseService,
      RunHeartbeatService heartbeat,
      RunStateMachineService transitionService,
      CheckpointAdapter checkpointAdapter,
      ApprovalRepository approvalRepository,
      List<StepHandler> handlers,
      AgentFlowProperties properties) {
    this(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        heartbeat,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties,
        Clock.systemUTC());
  }

  /**
   * Full constructor: also injects the {@link Clock} the per-run wall-clock bound is measured
   * against (S11-13, invariant 10). The lifecycle drives the loop, so production wiring passes the
   * application clock and only tests inject a controllable one.
   *
   * @param clock the injectable clock (invariant 10)
   */
  public WorkflowWorker(
      WorkflowRunRepository runRepository,
      WorkflowStepRunRepository stepRepository,
      WorkflowVersionService versionService,
      RunLeaseService leaseService,
      RunHeartbeatService heartbeat,
      RunStateMachineService transitionService,
      CheckpointAdapter checkpointAdapter,
      ApprovalRepository approvalRepository,
      List<StepHandler> handlers,
      AgentFlowProperties properties,
      Clock clock) {
    this(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        heartbeat,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties,
        clock,
        null);
  }

  /**
   * Full constructor without a tracer provider: tracing is disabled and no step span is started
   * (S16-06). A {@code null} meter registry means "no shared registry" and the meters live on a
   * throwaway one (no observability surface).
   *
   * @param meterRegistry the registry the step meters register on; may be {@code null}
   */
  public WorkflowWorker(
      WorkflowRunRepository runRepository,
      WorkflowStepRunRepository stepRepository,
      WorkflowVersionService versionService,
      RunLeaseService leaseService,
      RunHeartbeatService heartbeat,
      RunStateMachineService transitionService,
      CheckpointAdapter checkpointAdapter,
      ApprovalRepository approvalRepository,
      List<StepHandler> handlers,
      AgentFlowProperties properties,
      Clock clock,
      MeterRegistry meterRegistry) {
    this(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        heartbeat,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties,
        clock,
        meterRegistry,
        (SdkTracerProvider) null);
  }

  /**
   * Spring wiring (S16-06): also injects the {@link SdkTracerProvider} the step span's tracer is
   * obtained from; absent when tracing is disabled, in which case no span is started and the worker
   * runs unchanged. A {@code null} clock / meter registry likewise keeps the DB-less skeleton and
   * the sliced contexts booting.
   *
   * @param tracerProvider the provider of the tracer the S16-06 step span starts on; absent in
   *     sliced contexts and when tracing is disabled
   */
  @Autowired
  public WorkflowWorker(
      WorkflowRunRepository runRepository,
      WorkflowStepRunRepository stepRepository,
      WorkflowVersionService versionService,
      RunLeaseService leaseService,
      RunHeartbeatService heartbeat,
      RunStateMachineService transitionService,
      CheckpointAdapter checkpointAdapter,
      ApprovalRepository approvalRepository,
      List<StepHandler> handlers,
      AgentFlowProperties properties,
      @Autowired(required = false) Clock clock,
      @Autowired(required = false) MeterRegistry meterRegistry,
      ObjectProvider<SdkTracerProvider> tracerProvider) {
    this(
        runRepository,
        stepRepository,
        versionService,
        leaseService,
        heartbeat,
        transitionService,
        checkpointAdapter,
        approvalRepository,
        handlers,
        properties,
        clock,
        meterRegistry,
        tracerProvider == null ? null : tracerProvider.getIfAvailable());
  }

  /**
   * Full constructor: also injects the {@link MeterRegistry} the S13-11 step meters register on and
   * the {@link SdkTracerProvider} the S16-06 step span's tracer comes from. A {@code null} registry
   * means "no shared registry" and the meters live on a throwaway one; a {@code null} tracer
   * provider means tracing is disabled and no step span is started — observability never changes
   * the worker's behaviour.
   *
   * @param meterRegistry the registry the step meters register on; may be {@code null}
   * @param tracerProvider the provider of the tracer the step span starts on; may be {@code null}
   */
  public WorkflowWorker(
      WorkflowRunRepository runRepository,
      WorkflowStepRunRepository stepRepository,
      WorkflowVersionService versionService,
      RunLeaseService leaseService,
      RunHeartbeatService heartbeat,
      RunStateMachineService transitionService,
      CheckpointAdapter checkpointAdapter,
      ApprovalRepository approvalRepository,
      List<StepHandler> handlers,
      AgentFlowProperties properties,
      Clock clock,
      MeterRegistry meterRegistry,
      SdkTracerProvider tracerProvider) {
    this.runRepository = runRepository;
    this.stepRepository = stepRepository;
    this.versionService = versionService;
    this.leaseService = leaseService;
    this.heartbeat = heartbeat;
    this.transitionService = transitionService;
    this.checkpointAdapter = checkpointAdapter;
    this.approvalRepository = approvalRepository;
    this.handlers = handlers;
    // S07-18: the worker runs under a single, stable service-principal actor (the
    // {@code agentflow-worker} subject), never the per-instance lease identity — the instanceId
    // stays on the lease ({@code lease_owner}) and never doubles as an actor. The M2M client
    // decision is validated up front: when the operator asks the worker to call protected APIs
    // or external services, a missing or blank secret refuses construction (a clear startup
    // failure); when it is not needed, the worker issues no token and holds none.
    boolean serviceClientEnabled = properties.getWorker().isServiceClientEnabled();
    ServiceIdentity identity =
        ServiceIdentity.worker(
            serviceClientEnabled,
            serviceClientEnabled ? System.getenv(ServiceIdentity.M2M_CLIENT_SECRET_ENV) : null);
    this.actor = identity.subject();
    this.properties = properties;
    this.clock = clock == null ? Clock.systemUTC() : clock;
    // A DB-less skeleton may leave the execution config unset; the defaults keep the loop stopping
    // the run on a limit, never silently ignoring one (S11-13).
    ExecutionProps execution = properties.getExecution();
    this.executionLimits = execution == null ? RunExecutionLimits.defaults() : toLimits(execution);
    // A heartbeat thread only helps when there is a lease to extend. Guard on the same
    // {@code null} the {@link #executeStep} heartbeat path guards, so a DB-less skeleton builds no
    // scheduler at all.
    this.heartbeatScheduler =
        heartbeat == null
            ? null
            : Executors.newSingleThreadScheduledExecutor(heartbeatThreadFactory());
    this.meterRegistry = meterRegistry == null ? new SimpleMeterRegistry() : meterRegistry;
    this.tracer =
        tracerProvider == null
            ? null
            : tracerProvider.get("com.example.agentflow.workflowexecution");
    this.stepDuration =
        Timer.builder(STEP_DURATION_METRIC)
            .description("Step handler duration in seconds (S13-11); no labels")
            .register(this.meterRegistry);
    this.stepRetries =
        Counter.builder(STEP_RETRY_METRIC)
            .description("Steps moved to RETRY_WAIT (S13-11); no labels")
            .register(this.meterRegistry);
  }

  private static RunExecutionLimits toLimits(ExecutionProps execution) {
    return new RunExecutionLimits(
        execution.getMaxSteps(),
        execution.getMaxToolCalls(),
        execution.getMaxRetries(),
        execution.getMaxWallClockSeconds(),
        execution.getMaxOutputBytes(),
        execution.getMaxParallelCalls());
  }

  /**
   * Graceful shutdown of the heartbeat scheduler (S07-13). The loop is driven by {@link
   * WorkerLifecycle}, which stops the loop thread and the in-flight step; this releases the
   * scheduler's daemon thread when the worker bean itself is destroyed. A heartbeat task already
   * stopped cancelling the run's lease once its step concluded (see {@link #stopHeartbeat}).
   */
  @Override
  public void destroy() {
    ScheduledExecutorService scheduler = heartbeatScheduler;
    if (scheduler != null) {
      scheduler.shutdownNow();
    }
  }

  /**
   * Shutdown flag (S07-13, graceful-shutdown lifecycle). When set the poll loop stops claiming new
   * runs and lets the in-flight run/step finish before it returns (bounded drain is the {@link
   * WorkerLifecycle}'s job). It is {@code volatile} so a {@link #stop()} issued from the lifecycle
   * thread is visible to the loop thread without a lock.
   */
  private volatile boolean shuttingDown;

  /**
   * @return {@code true} once {@link #stop()} has been called (the worker is shutting down)
   */
  public boolean isShuttingDown() {
    return shuttingDown;
  }

  /**
   * Begin a graceful shutdown (S07-13). Sets the shutdown flag so {@link #pollOnce} stops claiming
   * new runs; an already in-flight run is allowed to finish its current step sequence (bounded
   * drain), then the loop returns control to the caller. This is the worker's half of the shutdown
   * contract the {@link WorkerLifecycle} drives on {@code SIGTERM}.
   */
  public void stop() {
    shuttingDown = true;
  }

  /**
   * Poll the tenant's claimable runs once (S07-08): claim each, drive it through one lease, execute
   * its ready steps, and reconcile its state.
   *
   * @param tenantId the owning tenant (invariant 1 — the candidate list is tenant-scoped)
   * @return the number of runs the worker made progress on this poll (claimed and scheduled or
   *     finished at least one step, or moved to a terminal state)
   */
  public int pollOnce(UUID tenantId) {
    // Graceful shutdown (S07-13): once shutting down, stop claiming new runs. An already in-flight
    // run/step finishes on its own; the lifecycle bounds how long it is given. Returning zero here
    // (rather than processing) is what lets termination stop making progress without losing runs —
    // the lease expires and the stale-run recovery scheduler re-claims them.
    if (shuttingDown) {
      return 0;
    }
    List<UUID> claimable = runRepository.findClaimableRuns(tenantId);
    int processed = 0;
    for (UUID runId : claimable) {
      // Graceful shutdown (S07-13): stop starting new runs once shutting down; the run we are
      // already processing finishes its current step sequence, then the loop returns.
      if (shuttingDown) {
        break;
      }
      if (processRun(tenantId, runId)) {
        processed++;
      }
    }
    return processed;
  }

  /**
   * Drive one run through one lease: claim it, transition it to {@code RUNNING}, materialize the
   * pinned graph's steps, execute the ready ones through their {@link StepHandler}, and reconcile
   * the run state.
   *
   * <p>Two states are special-cased around the {@code run.started} transition (S11-05): an
   * approval-paused run ({@code WAITING_FOR_APPROVAL}, its lease released at the pause) answers a
   * claim by releasing it again — only the approval decision moves a paused run, so a poll neither
   * steals it back to {@code RUNNING} nor races the decision's own resume edge; and a run already
   * {@code RUNNING} when claimed (resumed by an approval decision, re-claimed after its owner's
   * lease expired, or re-claimed under the self-owner fast path — S16-31) is driven without the
   * transition, which the state machine forbids from {@code RUNNING}.
   *
   * @return {@code true} when the worker made progress on the run this poll; {@code false} when the
   *     run could not be made to progress this poll — it could not be claimed (terminal, owned by
   *     ANOTHER worker with a live lease, a cross-tenant id, or the lease lost to another writer),
   *     it is approval-paused (released back to the decision), or the run or its pinned graph is
   *     missing, or a run transition was denied ({@code 404}/{@code 409})
   */
  private boolean processRun(UUID tenantId, UUID runId) {
    int epoch = leaseService.claim(tenantId, runId);
    if (epoch == -1) {
      return false;
    }
    // The stable lease owner the claim stamped on {@code lease_owner} (memoized by
    // RunLeaseService),
    // echoed on the heartbeat fence below — a freshly generated id per call would never match the
    // fenced heartbeat and every extension would be rejected.
    UUID owner = leaseService.workerId();
    RunView run = runRepository.findRun(tenantId, runId).orElse(null);
    if (run == null) {
      return false;
    }
    WorkflowGraph graph = versionService.loadGraph(tenantId, run.workflowVersionId());
    if (graph == null) {
      return false;
    }
    // Cooperative cancellation (S07-12): a run cancelled while not owned by this worker is
    // re-claimed (CANCEL_REQUESTED is not terminal, so findClaimableRuns still returns it) and
    // drained — not-yet-started steps are cancelled, completed steps keep their result, and the
    // run closes to CANCELLED once every step is terminal (run-state-machine.md section 3).
    if (WorkflowRunState.CANCEL_REQUESTED.equals(run.status())) {
      drainForCancellation(tenantId, runId, graph, epoch);
      return true;
    }
    // S11-05 — an approval-paused run is moved only by the approval decision. The pause released
    // the lease, so this claim is possible even though no worker may drive the run: a poll must
    // not re-drive it (that would both lie about the run state — WAITING_FOR_APPROVAL -> RUNNING
    // without a decision — and race the decision's own WAITING_FOR_APPROVAL -> RUNNING edge).
    // Release the accidental claim and leave the pause durable for the decision.
    if (WorkflowRunState.WAITING_FOR_APPROVAL.equals(run.status())) {
      releaseRunLease(tenantId, runId, epoch);
      return false;
    }
    // A run already RUNNING when claimed — resumed by an approval decision (run.approved), or
    // re-claimed after its owner's lease expired — is driven without the run.started transition:
    // the state machine forbids RUNNING -> RUNNING, and the run is genuinely owned and executable.
    if (!WorkflowRunState.RUNNING.equals(run.status())
        && !transitionRun(tenantId, runId, WorkflowRunState.RUNNING, "run.started", epoch)) {
      return false;
    }
    materializeSteps(tenantId, runId, graph, epoch);
    // S16-04 (G1): a worker that dies mid-step leaves its steps in-flight forever — the resolver
    // only ever considers PENDING steps, so a RUNNING or READY orphan is never re-driven and the
    // run hangs in RUNNING. This claim owns the run again: reconcile its orphaned in-flight steps
    // back to PENDING (through the single transition service, fenced on this claim's epoch) so the
    // resolver below re-judges and re-drives them and the run completes.
    reconcileOrphanedSteps(tenantId, runId, epoch);
    // S11-13: a fresh per-run execution-limits monitor for this drive. The step handlers report
    // tool calls and concurrent-call slots into it (through the step context) so the loop can stop
    // the run the moment a per-run hard limit is reached.
    RunExecutionMonitor monitor = new RunExecutionMonitor(executionLimits, clock);
    try {
      // S16-20: a step parked in RETRY_WAIT whose backoff has elapsed is re-driven at this re-claim
      // (the readiness resolver only ever considers PENDING steps). The pass runs after the
      // orphan reconciliation — both are re-claim reconciliation — and before the drive, so a due
      // retry executes in the same poll that re-claimed the run.
      // S16-21: the run's persisted request traceparent is threaded through both passes into the
      // step spans, so the worker leg rejoins the trace the creating request started (a run
      // without one falls back to a root step span).
      reconcileDueRetries(tenantId, runId, graph, owner, epoch, monitor, run.requestTraceparent());
      executeUntilQuiesced(tenantId, runId, graph, owner, epoch, monitor, run.requestTraceparent());
      boolean runClosed = reconcileRun(tenantId, runId, epoch);
      // S16-20 (D2): a quiescent drive that left the run non-terminal (a retry backoff still
      // waiting) must not hold the lease until it expires — the approval-pause precedent above
      // releases it; release it here too, fenced on this claim's epoch, so the next poll (or
      // another worker) picks the run up immediately.
      if (!runClosed && runIsStillRunning(tenantId, runId)) {
        releaseRunLease(tenantId, runId, epoch);
      }
    } catch (RunExecutionLimitExceeded limitEx) {
      // The worker already failed the current step and closed the run to a documented, controlled
      // {@code FAILED} in {@link #failRunDueToLimit}: count the run as progressed this poll and do
      // not let the breach escape the poll loop to the next run.
      log.info(
          "run {} stopped at the {} execution limit: {} > {}",
          runId,
          limitEx.limit(),
          limitEx.used(),
          limitEx.limitValue());
    }
    return true;
  }

  /**
   * Re-claim reconciliation of orphaned in-flight steps (S16-04, G1 / ADR-031): for every step of
   * the run that is still in-flight ({@code RUNNING} or {@code READY}) after this worker claimed
   * the run, re-queue it to {@code PENDING} through the single transition service so the readiness
   * resolver re-judges and re-drives it.
   *
   * <p>Only genuinely orphaned steps are touched: the claim fences this worker as the run's owner,
   * so a {@code RUNNING} / {@code READY} step at this point can only be an orphan of a dead owner —
   * a live holder's steps are concluded by its own drive, and a live holder keeps the lease from
   * expiring in the first place. (A {@code RUNNING} step always carries its crash-window marker:
   * the entry transition sets {@code attempt_started_at}, so the state check is the equivalent of
   * "RUNNING with the marker set" and needs no extra column read.) Terminal, approval-paused and
   * retry-waiting steps are left to the state machine. A refused re-queue (a stale epoch, a lost
   * race) is contained: it does not kill the drive of the rest of the run, and the next re-claim
   * retries it (at-least-once, invariant 3).
   */
  private void reconcileOrphanedSteps(UUID tenantId, UUID runId, int leaseEpoch) {
    for (StepStatusRow row : stepRepository.findStepStatuses(tenantId, runId)) {
      WorkflowStepState state = row.status();
      if (state != WorkflowStepState.RUNNING && state != WorkflowStepState.READY) {
        continue;
      }
      try {
        boolean requeued =
            transitionService.reconcileOrphanedStep(
                tenantId, runId, row.stepKey(), actor, leaseEpoch);
        if (requeued) {
          log.info(
              "run {} step {} was orphaned in-flight at re-claim: re-queued to PENDING for re-drive",
              runId,
              row.stepKey());
        }
      } catch (ResponseStatusException refused) {
        // The re-queue was refused (stale epoch, lost race): the step is not this owner's to
        // reconcile. Never let one step's denial kill the drive of the rest of the run.
        log.warn(
            "run {} step {} re-queue refused ({}): the step is not this owner's to reconcile",
            runId,
            row.stepKey(),
            refused.getStatusCode());
      }
    }
  }

  /**
   * Re-drive pass for due retries (S16-20): every step of the run parked in {@code RETRY_WAIT}
   * whose backoff deadline has elapsed is moved back to {@code RUNNING} through the single
   * transition service (fenced on this claim's epoch) and its handler runs inline in this poll. The
   * readiness resolver only ever considers {@code PENDING} steps, so without this pass a parked
   * step is never re-driven until some other event wakes the run — the run would hang in RUNNING
   * until its lease expired.
   *
   * <p>The pass runs at this re-claim right after the orphan reconciliation (S16-04): both are
   * re-claim reconciliation, and the cooperative cancellation drain keeps precedence over both. A
   * refused re-drive (a stale epoch, a lost race) is contained exactly like a refused re-queue: it
   * does not kill the drive of the rest of the run, and the next poll retries it (at-least-once,
   * invariant 3). A re-drive that matches no row is an idempotent no-op: the step was already
   * re-driven or moved by another writer, and its handler does not run twice (invariant 3 — the
   * transition service decides; the worker never promises exactly-once).
   *
   * <p>The run's persisted request traceparent (S16-21) is threaded through to each re-driven
   * step's span parent, so a re-drive rejoins the run's trace like any other step.
   */
  private void reconcileDueRetries(
      UUID tenantId,
      UUID runId,
      WorkflowGraph graph,
      UUID owner,
      int leaseEpoch,
      RunExecutionMonitor monitor,
      String requestTraceparent) {
    List<String> dueSteps = stepRepository.findDueRetryWaitSteps(tenantId, runId);
    if (dueSteps.isEmpty()) {
      return;
    }
    Map<String, WorkflowNode> nodes = byId(graph);
    Map<String, String> outputs =
        new LinkedHashMap<>(stepRepository.findStepOutputs(tenantId, runId));
    // Same containment as the drive pass: a storage fault leaves the re-drives for the next poll
    // (a transient outage must never close the run).
    try {
      outputs.putAll(
          checkpointAdapter.loadExternalOutputs(tenantId, runId, STEP_OUTPUT_SCHEMA_VERSION));
    } catch (ObjectStorageException e) {
      log.warn(
          "external checkpoints unavailable this pass ({}); leaving run {} retries for the next poll",
          e.code(),
          runId);
      return;
    }
    for (String stepKey : dueSteps) {
      try {
        boolean reDriven =
            transitionService.reDriveRetryWaitStep(tenantId, runId, stepKey, actor, leaseEpoch);
        if (reDriven) {
          log.info(
              "run {} step {} retry backoff elapsed: re-driven to RUNNING for re-execution",
              runId,
              stepKey);
          // The step is RUNNING (the fenced re-drive moved it): its handler runs inline, exactly
          // as in the drive pass — a fault is contained by runHandler itself (S07-11).
          runHandler(
              tenantId,
              runId,
              stepKey,
              nodes,
              outputs,
              owner,
              leaseEpoch,
              monitor,
              requestTraceparent);
        }
      } catch (ResponseStatusException refused) {
        // Contained exactly like the orphan reconciliation's refusals (S16-04): the step is left
        // where it is and retried by the next poll; the rest of the run is still driven.
        log.warn(
            "run {} step {} re-drive refused ({}): left for the next poll",
            runId,
            stepKey,
            refused.getStatusCode());
      }
    }
  }

  /**
   * Cooperatively drain a run whose cancellation was requested (S07-12): cancel every
   * not-yet-started step ({@code PENDING}, {@code READY}, {@code RETRY_WAIT}) to {@code CANCELLED},
   * while the result and output of any already-completed step is preserved — a completed step is a
   * terminal state and is never overwritten (invariant 4). The run closes to {@code CANCELLED} once
   * every step is terminal (handled by {@link #reconcileRun}).
   *
   * <p>Cancellation is a cooperative, boundary-level stop, not a mid-flight interruption: a step
   * that is already executing its {@link StepHandler} is not torn down mid-call — it finishes or
   * fails and its result is kept; the drain then cancels the remaining not-yet-started steps. The
   * worker re-reads the run status each pass, so a cancel that arrives while the previous pass was
   * running is honoured before the next step starts.
   */
  private void drainForCancellation(
      UUID tenantId, UUID runId, WorkflowGraph graph, int leaseEpoch) {
    // Ensure every graph node has a step row before the drain inspects the step states.
    materializeSteps(tenantId, runId, graph, leaseEpoch);
    for (StepStatusRow row : stepRepository.findStepStatuses(tenantId, runId)) {
      WorkflowStepState state = row.status();
      // Cancel every not-yet-started step. RETRY_WAIT drains to CANCELLED (cancel precedence
      // over a pending retry); a RUNNING step is left to reconcile — it is not torn down
      // mid-flight (in-flight external calls are documented as incomplete, S07-12).
      if (state == WorkflowStepState.PENDING
          || state == WorkflowStepState.READY
          || state == WorkflowStepState.RETRY_WAIT) {
        transitionStep(
            tenantId,
            runId,
            row.stepKey(),
            WorkflowStepState.CANCELLED,
            "step.cancelled",
            leaseEpoch);
      }
    }
    reconcileRun(tenantId, runId, leaseEpoch);
  }

  /**
   * Materialize a PENDING step row for every graph node the run does not already hold (idempotent:
   * the step row is created at most once per run, keyed by {@code node.id} / {@code step_key}).
   */
  private void materializeSteps(UUID tenantId, UUID runId, WorkflowGraph graph, int leaseEpoch) {
    Set<String> existing =
        stepRepository.findStepStatuses(tenantId, runId).stream()
            .map(StepStatusRow::stepKey)
            .collect(Collectors.toSet());
    for (WorkflowNode node : graph.nodes()) {
      if (existing.add(node.id())) {
        stepRepository.createStep(runId, tenantId, node.id(), leaseEpoch, actor);
      }
    }
  }

  /**
   * Execute ready steps until no more are ready or a step fails permanently (S07-08); the per-pass
   * readiness decisions, the failure/skip/cancel propagation and the deterministic execution order
   * are the {@link DagReadinessResolver}'s contract (S08-11). Each executed step is checkpointed
   * through {@link CheckpointAdapter} so its output can be reused on recovery (S07-07).
   */
  private void executeUntilQuiesced(
      UUID tenantId,
      UUID runId,
      WorkflowGraph graph,
      UUID owner,
      int leaseEpoch,
      RunExecutionMonitor monitor,
      String requestTraceparent) {
    Map<String, WorkflowNode> nodes = byId(graph);
    for (; ; ) {
      Map<String, WorkflowStepState> statusByKey =
          stepRepository.findStepStatuses(tenantId, runId).stream()
              .collect(
                  Collectors.toMap(
                      StepStatusRow::stepKey,
                      StepStatusRow::status,
                      (a, b) -> a,
                      LinkedHashMap::new));
      Map<String, String> outputs =
          new LinkedHashMap<>(stepRepository.findStepOutputs(tenantId, runId));
      // S07-07: a SUCCEEDED step whose output was too large to store inline lives in object storage
      // —
      // the inline map above misses it. Merge the external outputs in so the input wiring sees
      // large
      // payloads too. A storage fault (unavailable / timeout) leaves the run untouched: the steps
      // stay
      // non-terminal, the run stays RUNNING and the next poll re-drives it once the fault clears —
      // a
      // transient outage must never close the run into a controlled FAILED. A corrupt reference or
      // integrity failure propagates (the row/payload is a data-integrity fault and must fail
      // loudly).
      try {
        outputs.putAll(
            checkpointAdapter.loadExternalOutputs(tenantId, runId, STEP_OUTPUT_SCHEMA_VERSION));
      } catch (ObjectStorageException e) {
        log.warn(
            "external checkpoints unavailable this pass ({}); leaving run {} for the next poll",
            e.code(),
            runId);
        return;
      }
      // The readiness gate is pure and reads only the persisted states: a PENDING step is ready
      // only when every predecessor has SUCCEEDED, is cascade-skipped by a FAILED / SKIPPED
      // predecessor, and is cancelled by a CANCELLED predecessor (invariant 7 — the graph is
      // data). A still-running, retrying or approval-paused predecessor leaves the step waiting
      // for the next pass.
      DagReadinessResolver.Resolution resolution = readinessResolver.resolve(graph, statusByKey);
      boolean progressed =
          applyResolution(
              tenantId,
              runId,
              resolution,
              nodes,
              outputs,
              owner,
              leaseEpoch,
              monitor,
              requestTraceparent);
      if (!progressed) {
        break;
      }
    }
  }

  /**
   * Apply one pass of the {@link DagReadinessResolver}'s resolution (see {@link
   * #executeUntilQuiesced}).
   *
   * @return {@code true} when at least one step was executed, skipped or cancelled this pass
   */
  private boolean applyResolution(
      UUID tenantId,
      UUID runId,
      DagReadinessResolver.Resolution resolution,
      Map<String, WorkflowNode> nodes,
      Map<String, String> outputs,
      UUID owner,
      int leaseEpoch,
      RunExecutionMonitor monitor,
      String requestTraceparent) {
    boolean progressed = false;
    // Cancel propagation and the failure cascade are decided outcomes: record them through the
    // state machine before any new step starts, so this pass's executions never outrun a
    // downstream cancellation (invariant 4 — every change through the single transition service).
    for (String stepKey : resolution.cancelled()) {
      transitionStep(
          tenantId, runId, stepKey, WorkflowStepState.CANCELLED, "step.cancelled", leaseEpoch);
      progressed = true;
    }
    for (String stepKey : resolution.skipped()) {
      transitionStep(
          tenantId, runId, stepKey, WorkflowStepState.SKIPPED, "step.skipped", leaseEpoch);
      progressed = true;
    }
    // Ready steps run sequentially, in the resolver's deterministic topological order (S08-11) —
    // a parallel executor is a later, measured change.
    for (String stepKey : resolution.ready()) {
      executeStep(
          tenantId, runId, stepKey, nodes, outputs, owner, leaseEpoch, monitor, requestTraceparent);
      progressed = true;
    }
    return progressed;
  }

  /**
   * Schedule, execute and conclude one step through the state machine (PENDING → READY → RUNNING →
   * SUCCEEDED / RETRY_WAIT / FAILED), then checkpoint its output on success.
   *
   * <p>A {@code HUMAN_APPROVAL} node stops the step and the run at the side-effect boundary instead
   * of running a handler: it records the durable approval, parks the step and the run in {@code
   * WAITING_FOR_APPROVAL}, and releases the run's lease (S11-03).
   *
   * <p>A handler that <em>returns</em> {@code FAILED} is a decided domain outcome: the step ends
   * {@code FAILED}. A handler that <em>throws</em> is a fault the {@link StepFailureClassifier}
   * (S07-11) classifies: a transient fault (infra / provider rate-limit / provider timeout) ends
   * the step {@code RETRY_WAIT} so it is retried with bounded backoff; every other fault ends it
   * {@code FAILED}. The fault's {@code ErrorClass} token and a short redacted reason are recorded
   * (the safe reason never carries a secret, full prompt or document — invariant 8). Previously the
   * exception propagated out of the {@code @Transactional} poll and rolled the whole run back; now
   * it is contained to the step and persisted.
   */
  private void executeStep(
      UUID tenantId,
      UUID runId,
      String stepKey,
      Map<String, WorkflowNode> nodes,
      Map<String, String> outputs,
      UUID owner,
      int leaseEpoch,
      RunExecutionMonitor monitor,
      String requestTraceparent) {
    transitionStep(tenantId, runId, stepKey, WorkflowStepState.READY, "step.ready", leaseEpoch);
    transitionStep(tenantId, runId, stepKey, WorkflowStepState.RUNNING, "step.running", leaseEpoch);
    runHandler(
        tenantId, runId, stepKey, nodes, outputs, owner, leaseEpoch, monitor, requestTraceparent);
  }

  /**
   * Executes and concludes one {@code RUNNING} step through the state machine (SUCCEEDED /
   * RETRY_WAIT / FAILED), then checkpoints its output on success. The retry pass (S16-20) calls
   * this directly for a re-driven step: the fenced re-drive already moved it to {@code RUNNING}, so
   * there is no PENDING → READY → RUNNING scheduling here.
   *
   * <p>The run's persisted request traceparent (S16-21) is the parent of the step span this method
   * opens: the worker leg of one run lands in the trace the creating request started.
   */
  private void runHandler(
      UUID tenantId,
      UUID runId,
      String stepKey,
      Map<String, WorkflowNode> nodes,
      Map<String, String> outputs,
      UUID owner,
      int leaseEpoch,
      RunExecutionMonitor monitor,
      String requestTraceparent) {
    WorkflowNode node = nodes.get(stepKey);
    // S11-03 — the HUMAN_APPROVAL boundary: a HUMAN_APPROVAL node stops the step and the run at a
    // side-effect boundary. It records the durable approval (the checkpoint of where execution
    // paused), parks the step and the run in WAITING_FOR_APPROVAL, and releases the run's lease
    // without starting a heartbeat or running a handler — so the blocked side effect never executes
    // and no worker thread is held while the run waits (the acceptance: a restart neither skips the
    // approval nor leaves a thread occupied). The step never reaches a StepHandler; the resume is a
    // separate decision (S11-04). A boundary step does not consume the execution budgets below.
    if (HUMAN_APPROVAL.equals(node.type())) {
      pauseForApproval(tenantId, runId, stepKey, node, leaseEpoch);
      return;
    }
    // S11-13 — per-run hard limits checked before the handler runs. A run already at its step,
    // wall-clock or tool-call budget stops here, before any call, into a documented, controlled
    // FAILED (invariant: the stop is a controlled state, not an unhandled fault).
    // S11-13 — a per-run hard limit reached before the handler still closes the run: the breach is
    // contained here so the current step and the run are failed into a documented, controlled
    // {@code FAILED} (the step was just marked RUNNING), matching the in-handler breach path.
    try {
      enforcePreStepLimits(monitor);
    } catch (RunExecutionLimitExceeded limitEx) {
      failRunDueToLimit(tenantId, runId, stepKey, limitEx, leaseEpoch);
      throw limitEx;
    }
    // Heartbeat (S07-04, the gap-b fix): while this step's handler runs — it may outlive the lease
    // lifetime — extend the run's lease so the stale-run recovery scan (S07-09) does not mistake an
    // actively-owned run for a crashed owner and re-claim it. The heartbeat runs on its own thread
    // (the poll thread is blocked in the blocking {@link StepHandler#handle}) and outside the poll
    // transaction (see the class Javadoc); the step's own fenced writes still fence through this
    // worker's {@code lease_epoch}. The task is cancelled the instant the step concludes.
    ScheduledFuture<?> leaseHeartbeat = startHeartbeat(tenantId, runId, owner, leaseEpoch);
    Instant stepStartedAt = clock.instant();
    // S16-06 / S16-21: one step span per handler invocation, parented under the run's persisted
    // request traceparent so the API leg and the worker leg of one run land in ONE trace (S16-21
    // single-trace continuity). A run without one (a legacy row, a create without a trace context)
    // falls back to a ROOT span — MessagingTracing.parentContext maps null/blank/malformed input
    // to Context.root() — and the correlation_id attribute (= the run id, the convention the
    // run-requested events already use) still carries the association. The span is made current
    // around the handler call so nested instrumentation (the tool span, provider calls)
    // auto-parents under it. Observability never fails the step: a disabled tracer yields no span,
    // and every span call is null-safe.
    Span stepSpan = startStepSpan(node.type(), runId, requestTraceparent);
    String stepStatus = null;
    String stepFault = null;
    Scope stepScope = stepSpan == null ? null : stepSpan.makeCurrent();
    try {
      // S08-12: resolve the node's input wiring against the completed predecessors' persisted
      // outputs BEFORE the handler (and any tool) is invoked. An unresolvable wiring — an unknown
      // output path, a type violation, a null value — throws InputMappingException (an
      // IllegalArgumentException, classified `validation`: permanent, never retried), so a broken
      // wiring is rejected before any call, not mid-call.
      StepResult result =
          resolve(node.type())
              .handle(stepContext(tenantId, runId, stepKey, node, nodes, outputs, monitor));
      // S11-13: a step handler that overran the parallel bound reports it on the monitor even if it
      // did not throw; the worker closes the run.
      if (monitor.isParallelBudgetExceeded()) {
        throw new RunExecutionLimitExceeded(
            RunExecutionLimits.Limit.PARALLEL_CALLS,
            executionLimits.maxParallelCalls(),
            monitor.parallelCallsAttempted());
      }
      if (WorkflowStepState.SUCCEEDED.equals(result.outcome())) {
        // S11-13: a step whose output exceeds the step-output size bound rejects the step and
        // closes
        // the run into a documented, controlled FAILED (independent of the storage-only checkpoint
        // inline bound).
        enforceOutputSize(monitor, result.output());
        transitionStep(
            tenantId, runId, stepKey, WorkflowStepState.SUCCEEDED, "step.succeeded", leaseEpoch);
        stepStatus = WorkflowStepState.SUCCEEDED.name().toLowerCase(Locale.ROOT);
        // S07-07: persist the checkpoint best-effort. The checkpoint is a reuse optimization, never
        // a gate: a save fault (object-storage outage, a rejected write, a corrupt reference) must
        // not roll a step that already transitioned to SUCCEEDED back to RETRY_WAIT — that would
        // re-run a side-effect-bearing step. Log and continue: the step is done, and recovery
        // re-executes the step only if it was never persisted.
        try {
          checkpointAdapter.saveCheckpoint(
              tenantId, runId, stepKey, leaseEpoch, STEP_OUTPUT_SCHEMA_VERSION, result.output());
        } catch (Throwable checkpointFailure) {
          log.warn(
              "step '{}' checkpoint save failed (non-fatal, the step is already SUCCEEDED): {}",
              stepKey,
              CheckpointRedactor.redact(checkpointFailure.toString()));
        }
      } else {
        // A non-throwing FAILED is a decided domain outcome: permanent, no fault to classify.
        transitionStep(
            tenantId, runId, stepKey, WorkflowStepState.FAILED, "step.failed", leaseEpoch);
        stepStatus = WorkflowStepState.FAILED.name().toLowerCase(Locale.ROOT);
        // S16-25 (L3): the decided-failure WARN line carries the run/step ids in the message
        // body (the worker's convention; the MDC whitelist stays exactly five keys). No
        // errorClass/safeReason: a StepResult carries only outcome+output — there is no fault
        // to classify. Logged AFTER the transition committed, mirroring the L1/L2 rule.
        log.warn(
            "run {} step {} failed permanently: decided domain outcome (no fault to classify)",
            runId,
            stepKey);
      }
    } catch (RunExecutionLimitExceeded limitEx) {
      // A per-run limit was exceeded: close the run and the current step to a documented,
      // controlled
      // FAILED (S11-13), then unwind so the poll loop starts no further step for this run this
      // poll.
      failRunDueToLimit(tenantId, runId, stepKey, limitEx, leaseEpoch);
      stepStatus = WorkflowStepState.FAILED.name().toLowerCase(Locale.ROOT);
      stepFault = limitEx.errorClass() + ": " + limitEx.safeReason();
      throw limitEx;
    } catch (Throwable failure) {
      // S07-11: classify the fault the handler threw. Retry transient infra / provider faults;
      // every other fault is terminal. The transition is contained to this step, so a fault never
      // rolls the run back — it is persisted for the next poll / recovery.
      StepFailure failureInfo = StepFailureClassifier.defaults().classify(failure);
      WorkflowStepState next =
          failureInfo.isRetryable() ? WorkflowStepState.RETRY_WAIT : WorkflowStepState.FAILED;
      if (next == WorkflowStepState.RETRY_WAIT && !monitor.recordRetry()) {
        // S11-13: the run's retry budget is exhausted — close the run into a documented, controlled
        // FAILED instead of retrying a step that would keep failing (a per-run budget, not a
        // per-step
        // one). The step ends FAILED with the breach recorded.
        RunExecutionLimitExceeded limitEx =
            new RunExecutionLimitExceeded(
                RunExecutionLimits.Limit.RETRIES,
                executionLimits.maxRetries(),
                monitor.retriesUsed());
        failRunDueToLimit(tenantId, runId, stepKey, limitEx, leaseEpoch);
        stepStatus = WorkflowStepState.FAILED.name().toLowerCase(Locale.ROOT);
        stepFault = limitEx.errorClass() + ": " + limitEx.safeReason();
        throw limitEx;
      }
      if (next == WorkflowStepState.RETRY_WAIT) {
        // S13-11: one increment per step actually moved to RETRY_WAIT.
        stepRetries.increment();
      }
      transitionStepError(
          tenantId,
          runId,
          stepKey,
          next,
          failureInfo.errorClass().errorClass(),
          failureInfo.safeReason(),
          "step." + next.name().toLowerCase(Locale.ROOT),
          leaseEpoch);
      // S16-25 (L1/L2): the failure line carries the run/step identifiers in the message body (the
      // worker's convention; the MDC whitelist stays exactly five keys). Logged AFTER the
      // transition committed: if the transition throws (lost lease / 404 / 409) the exception
      // propagates and this line is not logged. The errorClass token and safeReason are the
      // classifier's redacted, bounded values (invariant 8) — never raw exception text.
      if (next == WorkflowStepState.RETRY_WAIT) {
        log.info(
            "run {} step {} parked for retry ({}): {}",
            runId,
            stepKey,
            failureInfo.errorClass().errorClass(),
            failureInfo.safeReason());
      } else {
        log.warn(
            "run {} step {} failed permanently ({}): {}",
            runId,
            stepKey,
            failureInfo.errorClass().errorClass(),
            failureInfo.safeReason());
      }
      stepStatus = next.name().toLowerCase(Locale.ROOT);
      stepFault = failureInfo.errorClass().errorClass() + ": " + failureInfo.safeReason();
    } finally {
      // S13-11: record the step-handler duration (one sample per handler invocation).
      stepDuration.record(Duration.between(stepStartedAt, clock.instant()));
      // The step has concluded: stop extending the lease. A run that released it (terminal,
      // approval
      // pause, cancelled) matches zero rows on the next heartbeat anyway; reconcile (pollOnce)
      // releases the lease when the run reaches a lease-releasing state.
      stopHeartbeat(leaseHeartbeat);
      // S16-06: conclude the step span (status + the classified fault) and restore the context
      // stack the handler call ran under.
      endStepSpan(stepSpan, stepStatus, stepFault);
      if (stepScope != null) {
        stepScope.close();
      }
    }
  }

  /**
   * Start the S16-06 step span around one step-handler invocation: parented under the run's
   * persisted request traceparent (S16-21 single-trace continuity — the worker leg of one run joins
   * the trace the creating request started), or a ROOT span when the run carries none (a legacy row
   * or a create without a trace context; {@link MessagingTracing#parentContext(String)} maps
   * null/blank/malformed input to {@code Context.root()} — the honest fallback), tagged with the
   * closed-vocabulary attributes {@code agentflow.step.type} (the node type) and {@code
   * correlation_id} (= the run id, the convention {@code RunService} already uses for the
   * run-requested events). The caller makes the span current around the handler call so nested
   * instrumentation (the tool span, provider calls) auto-parents under it. Never fails the step:
   * observability is not business state.
   *
   * @param nodeType the node type the handler runs for (the closed {@code agentflow.step.type}
   *     value)
   * @param runId the run the step belongs to (the {@code correlation_id} value)
   * @param requestTraceparent the run's persisted request traceparent (S16-21), or {@code null} for
   *     a legacy row / a create without a trace context (the root-span fallback)
   * @return the started span, or {@code null} when tracing is disabled
   */
  private Span startStepSpan(String nodeType, UUID runId, String requestTraceparent) {
    if (tracer == null) {
      return null;
    }
    try {
      return tracer
          .spanBuilder("WorkflowWorker#executeStep")
          .setParent(MessagingTracing.parentContext(requestTraceparent))
          .setAttribute(AttributeKey.stringKey("agentflow.step.type"), nodeType)
          .setAttribute(AttributeKey.stringKey("correlation_id"), runId.toString())
          .startSpan();
    } catch (RuntimeException | Error ignored) {
      return null;
    }
  }

  /**
   * Conclude the S16-06 step span: the final step status (the closed {@code agentflow.step.status}
   * vocabulary — {@code succeeded} / {@code failed} / {@code retry_wait}), and on a fault path
   * {@code ERROR} status with the classified error as the exception event. The fault is the
   * classified taxonomy value (error class + redacted safe reason), never the raw exception message
   * (invariant 8). Never fails the step.
   *
   * @param span the step span, or {@code null} when tracing is disabled
   * @param status the final step status token, or {@code null} when the step never concluded
   * @param faultMessage the classified safe fault message, or {@code null} on the success and
   *     decided-failed paths
   */
  private void endStepSpan(Span span, String status, String faultMessage) {
    if (span == null) {
      return;
    }
    try {
      if (status != null) {
        span.setAttribute(AttributeKey.stringKey("agentflow.step.status"), status);
      }
      if (faultMessage != null) {
        span.setStatus(StatusCode.ERROR);
        span.recordException(new RuntimeException(faultMessage));
      }
      span.end();
    } catch (RuntimeException | Error ignored) {
      // Span finalisation must never fail the step (observability, not business state).
    }
  }

  /**
   * Enforce the per-run budgets checked <em>before</em> a step's handler runs (S11-13): the step
   * budget, the wall-clock duration and the tool-call budget. The first breached bound throws a
   * {@link RunExecutionLimitExceeded} the worker maps to a controlled {@code FAILED} run. A bound
   * of {@code 0} permits nothing of that kind (the first step / the first tool call stops the run).
   */
  private void enforcePreStepLimits(RunExecutionMonitor monitor) {
    if (!monitor.beginStep()) {
      throw new RunExecutionLimitExceeded(
          RunExecutionLimits.Limit.STEPS, executionLimits.maxSteps(), monitor.stepsUsed());
    }
    Instant now = clock.instant();
    if (!monitor.withinWallClock(now)) {
      throw new RunExecutionLimitExceeded(
          RunExecutionLimits.Limit.WALL_CLOCK,
          executionLimits.maxWallClockSeconds(),
          monitor.elapsedSeconds(now));
    }
    if (monitor.toolCallsUsed() > executionLimits.maxToolCalls()) {
      throw new RunExecutionLimitExceeded(
          RunExecutionLimits.Limit.TOOL_CALLS,
          executionLimits.maxToolCalls(),
          monitor.toolCallsUsed());
    }
  }

  /**
   * Enforce the per-run step-output size bound (S11-13): a step whose output is larger than {@code
   * maxOutputBytes} rejects the step. Called only for a {@code SUCCEEDED} result, so the step
   * output (the persisted document) is never larger than the bound. {@code null} output counts as
   * empty.
   */
  private void enforceOutputSize(RunExecutionMonitor monitor, String output) {
    long size =
        output == null ? 0L : output.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    if (size > executionLimits.maxOutputBytes()) {
      throw new RunExecutionLimitExceeded(
          RunExecutionLimits.Limit.OUTPUT_SIZE, executionLimits.maxOutputBytes(), size);
    }
  }

  /**
   * Close a run and the current step into the documented, controlled {@code FAILED} state that a
   * per-run hard execution limit breach requires (S11-13). The current step goes {@code RUNNING ->
   * FAILED} and the run goes {@code RUNNING -> FAILED}, each recording the breach's {@code
   * limit_exceeded} {@link com.example.agentflow.common.ErrorClass} and a short, safe (redacted)
   * reason that carries no secret, prompt, document or high-cardinality id (invariant 8 / rule 9).
   * A lost-lease {@code 409} on the run transition is contained: the step already committed FAILED,
   * so the next poll reconciles the run to {@code FAILED}.
   */
  private void failRunDueToLimit(
      UUID tenantId,
      UUID runId,
      String stepKey,
      RunExecutionLimitExceeded limitEx,
      int leaseEpoch) {
    transitionStepError(
        tenantId,
        runId,
        stepKey,
        WorkflowStepState.FAILED,
        limitEx.errorClass(),
        limitEx.safeReason(),
        "step.failed",
        leaseEpoch);
    transitionRunError(
        tenantId, runId, WorkflowRunState.FAILED, "run.limit-exceeded", limitEx, leaseEpoch);
    // S16-25 (L4): one WARN site covers every limit breach (the poll loop's INFO at the breach
    // catch stays as-is). The run/step ids + the breach's errorClass token and safeReason (both
    // redacted, invariant 8). A step-transition rejection propagates before this line, matching
    // the L1/L2 placement rule.
    log.warn(
        "run {} step {} failed at the execution limit ({}): {}",
        runId,
        stepKey,
        limitEx.errorClass(),
        limitEx.safeReason());
  }

  /**
   * Pause a step at a {@code HUMAN_APPROVAL} boundary (S11-03): record the durable approval, park
   * the step and the run in {@code WAITING_FOR_APPROVAL}, and release the run's lease so a paused
   * run is not a live owner while it waits (durable-execution §3).
   *
   * <p>The pause is the checkpoint of where execution stopped. The run's {@code
   * WAITING_FOR_APPROVAL} transition is applied first (the run-level pause is the higher-level
   * fact): if the run's lease moved, the run is not ours and the pause changes nothing — the next
   * poll recovers. The step's transition then parks the step, and the transition service concludes
   * its in-flight attempt, so no attempt lifecycle marker is left dangling (invariant 4). Finally
   * the run's lease is released (the step transition fences through this worker's {@code
   * lease_epoch}, so it cannot race the release): the run is claimable again and is resumed by the
   * approval decision (S11-04), not by a re-claimed run re-running its gated step. No heartbeat
   * starts and no handler runs, so the blocked side effect never executes and no worker thread is
   * held — the acceptance of S11-03: a restart neither skips the approval nor leaves a thread
   * occupied.
   *
   * @param tenantId the run's tenant (its tenant isolation flows through the run)
   * @param runId the run to pause
   * @param stepKey the graph node / step the request is gating (matches {@code
   *     workflow_step_runs.step_key})
   * @param node the {@code HUMAN_APPROVAL} node (its {@code action} + payload are the request)
   * @param leaseEpoch the run lease_epoch this worker claims to hold (invariant 5)
   */
  private void pauseForApproval(
      UUID tenantId, UUID runId, String stepKey, WorkflowNode node, int leaseEpoch) {
    String action = approvalAction(node);
    String fingerprint = approvalFingerprint(node, stepKey);
    Instant expiry = approvalExpiry(node);
    // Record the pause before anything else: this is the durable checkpoint of where execution
    // stopped, so a restart re-pauses rather than skipping the approval (S11-03 acceptance).
    approvalRepository.create(tenantId, runId, stepKey, action, fingerprint, expiry, actor, actor);
    // Park the run first (the higher-level pause); if the run's lease moved, the run is not ours
    // and the pause changes nothing — the next poll recovers (invariant 5).
    if (!transitionRun(
        tenantId,
        runId,
        WorkflowRunState.WAITING_FOR_APPROVAL,
        "run.approval-needed",
        leaseEpoch)) {
      return;
    }
    // Park the step; the transition service concludes the step's in-flight attempt (leaving
    // RUNNING), so no attempt lifecycle marker is left dangling (invariant 4).
    transitionStep(
        tenantId,
        runId,
        stepKey,
        WorkflowStepState.WAITING_FOR_APPROVAL,
        "step.approval-needed",
        leaseEpoch);
    log.info(
        "run {} paused at the human-approval boundary: step={} action={}", runId, stepKey, action);
    // Release the run's lease (best-effort): the run is paused, not owned by a live worker, so
    // clearing the lease makes it claimable again for the resume (S11-04) without a re-run of the
    // gated step. A concurrent re-claim in the gap leaves the lease it set intact.
    releaseRunLease(tenantId, runId, leaseEpoch);
  }

  /**
   * The short, human-readable summary of the gated side effect the decision binds to. It is a
   * redacted instruction, never a secret (invariant 8): the node's {@code action} is a display
   * summary, so a human can approve without seeing the payload the fingerprint pins.
   */
  private String approvalAction(WorkflowNode node) {
    Object action = node.config().get("action");
    return action == null ? node.type() : action.toString();
  }

  /**
   * The payload fingerprint the decision binds to (S11-06): the canonical-JSON SHA-256 of the step
   * plus the node's exact config — the tool / arguments / version it carries — so the same request
   * fingerprints identically on every pause, and the decision is bound to that digest, never the
   * raw payload (invariant 8: a fingerprint is a digest, not the payload). {@link ApprovalService}
   * recomputes the same digest from the run's pinned graph at the decision and refuses to approve a
   * request whose stored fingerprint no longer matches — the approve path can never authorize a
   * different argument set than the one pinned here.
   */
  private String approvalFingerprint(WorkflowNode node, String stepKey) {
    return ApprovalPayloadFingerprint.compute(stepKey, node.config());
  }

  /**
   * The approval's expiry deadline (S16-03, D3): the optional per-node {@code expirySeconds} TTL
   * from the {@code HUMAN_APPROVAL} config — a positive number of seconds measured from the
   * injectable clock (invariant 10) — so the expiry sweep can ever match the row (it only ever
   * matches rows that carry a deadline). The config is untrusted data: anything that is not a
   * positive number — absent, non-number, non-positive, or too large to compute a deadline from —
   * is ignored with a debug log and never fails the pause: an unusable TTL simply means the
   * approval carries no deadline, exactly as before the option existed.
   */
  private Instant approvalExpiry(WorkflowNode node) {
    Object configured = node.config().get("expirySeconds");
    if (configured instanceof Number number && number.doubleValue() > 0) {
      try {
        long seconds = number.longValue();
        if (seconds > 0) {
          return clock.instant().plusSeconds(seconds);
        }
      } catch (ArithmeticException overflowing) {
        // A saturating value (Double.POSITIVE_INFINITY, 1e19, ...) maps to Long.MAX_VALUE and
        // overflows the deadline arithmetic; fall through to the ignored-value path below.
      }
    }
    if (configured != null) {
      log.debug("ignoring the unusable expirySeconds '{}' on node {}", configured, node.id());
    }
    return null;
  }

  /**
   * Release the run's lease best-effort (S11-03 approval pause; S16-20 quiescent drive of a still
   * RUNNING run). A {@link com.example.agentflow.workflowexecution.domain.ConflictException} means
   * the lease moved (the run was re-claimed by another writer in the gap between the step and the
   * release — a race the fenced update refuses) or the run is already leaseless; in either case the
   * run is not ours to release. It is never treated as a failure — releasing the lease is
   * idempotent: releasing an already-released lease is a no-op (invariant 3: the state is recorded
   * once and observed; the lease release is a best-effort cleanup).
   */
  private void releaseRunLease(UUID tenantId, UUID runId, int leaseEpoch) {
    try {
      runRepository.releaseLease(tenantId, runId, leaseEpoch);
    } catch (com.example.agentflow.workflowexecution.domain.ConflictException e) {
      log.debug("run {} lease release denied: {}", runId, e.getMessage());
    }
  }

  /**
   * Reconcile the run state once its steps are quiescent (S07-08).
   *
   * @return {@code true} when the run was closed to a terminal state by this reconciliation, {@code
   *     false} when work is still pending (an approval pause, a retry backoff, or simply not yet
   *     ready) and the run is left {@code RUNNING} for the next poll
   */
  private boolean reconcileRun(UUID tenantId, UUID runId, int leaseEpoch) {
    List<StepStatusRow> statuses = stepRepository.findStepStatuses(tenantId, runId);
    if (statuses.stream().anyMatch(s -> !s.status().isTerminal())) {
      // Work still pending (an approval pause, a retry backoff, or simply not yet ready): leave the
      // run RUNNING for the next poll rather than concluding it prematurely.
      return false;
    }
    boolean allSucceeded =
        statuses.stream().allMatch(s -> WorkflowStepState.SUCCEEDED.equals(s.status()));
    // A run cancelled while not yet drained closes to CANCELLED once every step is terminal
    // (S07-12): the drain cancelled the not-yet-started steps, the completed ones were kept.
    boolean cancelling =
        runRepository
            .findRun(tenantId, runId)
            .map(RunView::status)
            .map(status -> WorkflowRunState.CANCEL_REQUESTED.equals(status))
            .orElse(false);
    if (cancelling) {
      transitionRun(tenantId, runId, WorkflowRunState.CANCELLED, "run.cancelled", leaseEpoch);
      return true;
    }
    if (allSucceeded) {
      transitionRun(tenantId, runId, WorkflowRunState.SUCCEEDED, "run.finished", leaseEpoch);
    } else {
      // S16-25 (L5): the run-level failure line carries the runId in the message body. Logged
      // ONLY when the transition applied — transitionRun returns false on a contained denial
      // (cross-tenant / missing run 404, lost lease 409), mirroring its contained-denial
      // semantics: a run this worker does not own produces no line.
      if (transitionRun(tenantId, runId, WorkflowRunState.FAILED, "run.failed", leaseEpoch)) {
        log.warn("run {} failed: at least one step did not succeed", runId);
      }
    }
    return true;
  }

  /**
   * @return {@code true} when the run is still {@code RUNNING} — a fresh read: the drive (or a
   *     concurrent writer) may have moved it since the claim.
   */
  private boolean runIsStillRunning(UUID tenantId, UUID runId) {
    return runRepository
        .findRun(tenantId, runId)
        .map(view -> WorkflowRunState.RUNNING.equals(view.status()))
        .orElse(false);
  }

  /**
   * Build the step execution context for one executed node (tenant-scoped; config is data). The
   * node's {@code input} wiring is resolved against the completed predecessors' persisted outputs
   * here, before the handler sees the context (S08-12).
   *
   * @return the immutable {@link StepExecutionContext} the {@link StepHandler} receives
   */
  private StepExecutionContext stepContext(
      UUID tenantId,
      UUID runId,
      String stepKey,
      WorkflowNode node,
      Map<String, WorkflowNode> nodes,
      Map<String, String> upstreamOutputs,
      RunExecutionMonitor monitor) {
    return new StepExecutionContext(
        tenantId,
        runId,
        stepKey,
        node.type(),
        node.config(),
        stepInputResolver.resolve(node, nodes, upstreamOutputs),
        upstreamOutputs,
        monitor);
  }

  /**
   * Resolve the {@link StepHandler} registered for a node type (a missing handler is a misconfig).
   */
  private StepHandler resolve(String nodeType) {
    return handlers.stream()
        .filter(handler -> handler.supports(nodeType))
        .findFirst()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "no StepHandler registered for node type '" + nodeType + "'"));
  }

  /**
   * @return the graph nodes keyed by their {@code id} (the step key).
   */
  private Map<String, WorkflowNode> byId(WorkflowGraph graph) {
    Map<String, WorkflowNode> byId = new LinkedHashMap<>();
    for (WorkflowNode node : graph.nodes()) {
      byId.put(node.id(), node);
    }
    return byId;
  }

  /**
   * Transition a step. A lost-claim / missing step {@code 404} or a transition lost to another
   * writer {@code 409} propagates as a {@link ResponseStatusException} and rolls back this run's
   * progress in the outer transaction (invariant 4), so the run is retried on the next poll.
   */
  private void transitionStep(
      UUID tenantId,
      UUID runId,
      String stepKey,
      WorkflowStepState to,
      String eventType,
      int leaseEpoch) {
    transitionService.transitionStep(tenantId, runId, stepKey, to, eventType, actor, leaseEpoch);
  }

  /**
   * Transition a step that failed, recording the fault's {@link
   * com.example.agentflow.common.ErrorClass} token and short safe reason (S07-11). A lost-claim /
   * missing step {@code 404} or a transition lost to another writer {@code 409} still propagates as
   * a {@link ResponseStatusException} and rolls this run's progress back (invariant 4), so the run
   * is retried on the next poll.
   */
  private void transitionStepError(
      UUID tenantId,
      UUID runId,
      String stepKey,
      WorkflowStepState to,
      String errorClass,
      String safeReason,
      String eventType,
      int leaseEpoch) {
    transitionService.transitionStep(
        tenantId, runId, stepKey, to, eventType, errorClass, safeReason, leaseEpoch);
  }

  /**
   * Transition a run, returning {@code false} when the transition could not be applied — a cross
   * tenant / missing run ({@code 404}) or a lost lease fence ({@code 409}), in which case the run
   * is not ours this poll.
   */
  private boolean transitionRun(
      UUID tenantId, UUID runId, WorkflowRunState to, String eventType, int leaseEpoch) {
    try {
      transitionService.transitionRun(tenantId, runId, to, eventType, actor, leaseEpoch);
      return true;
    } catch (ResponseStatusException e) {
      return false;
    }
  }

  /**
   * Transition a run into the documented, controlled {@code FAILED} state of a per-run execution
   * limit breach (S11-13), recording the breach's {@code limit_exceeded} error class and safe
   * reason. A lost-lease / cross-tenant {@code 404}/{@code 409} is contained (returns {@code
   * false}) rather than propagating: the current step already committed {@code FAILED} in an
   * earlier transaction, so the next poll reconciles the run to {@code FAILED}.
   */
  private boolean transitionRunError(
      UUID tenantId,
      UUID runId,
      WorkflowRunState to,
      String eventType,
      RunExecutionLimitExceeded limitEx,
      int leaseEpoch) {
    try {
      transitionService.transitionRun(
          tenantId,
          runId,
          to,
          eventType,
          actor,
          limitEx.errorClass(),
          limitEx.safeReason(),
          leaseEpoch);
      return true;
    } catch (ResponseStatusException e) {
      log.debug(
          "run {} failed at execution limit: transition to {} denied ({})",
          runId,
          to,
          e.getStatusCode());
      return false;
    }
  }

  /**
   * @return a daemon thread factory so the heartbeat thread never blocks JVM shutdown and carries a
   *     recognizable name in the thread dump.
   */
  private static ThreadFactory heartbeatThreadFactory() {
    return runnable -> {
      Thread thread = new Thread(runnable, "agentflow-worker-heartbeat");
      thread.setDaemon(true);
      return thread;
    };
  }

  /**
   * Extend the run's lease once per {@code heartbeat-interval-seconds} until the returned task is
   * cancelled (see {@link #executeStep}). Runs on the dedicated single-thread scheduler — never on
   * the poll thread (whose blocking {@link StepHandler#handle} would starve it) and never inside
   * the poll transaction (whose row lock would block the fenced lease update).
   *
   * @return the cancellable task, or {@code null} when no {@link RunHeartbeatService} is wired (a
   *     DB-less skeleton has no lease to extend)
   */
  private ScheduledFuture<?> startHeartbeat(UUID tenantId, UUID runId, UUID owner, int epoch) {
    if (heartbeat == null || heartbeatScheduler == null) {
      return null;
    }
    long periodMs =
        TimeUnit.SECONDS.toMillis(properties.getWorker().getLease().getHeartbeatIntervalSeconds());
    if (periodMs <= 0) {
      // Defensive: the lease config is @Min(1) in production; clamp a misconfigured zero so the
      // scheduler never spins without yielding.
      periodMs = 1L;
    }
    return heartbeatScheduler.scheduleAtFixedRate(
        () -> {
          try {
            heartbeat.heartbeat(tenantId, runId, owner, epoch);
          } catch (RuntimeException failure) {
            // A rejected heartbeat (an old owner, a re-claimed run) or a DB hiccup is counted by
            // RunHeartbeatService and surfaced as a metric (S07-09); never let one tick kill the
            // scheduler's next beat.
            log.debug("heartbeat for run {} rejected: {}", runId, failure.getMessage());
          }
        },
        periodMs,
        periodMs,
        TimeUnit.MILLISECONDS);
  }

  /**
   * Stop extending the lease once the step concluded. Cancelling the task leaves the lease to its
   * {@code lease_until}; a run that released its lease matches zero rows on the next heartbeat
   * anyway. A {@code null} task (no heartbeat wired) is a no-op.
   */
  private void stopHeartbeat(ScheduledFuture<?> heartbeat) {
    if (heartbeat != null) {
      heartbeat.cancel(false);
    }
  }
}
