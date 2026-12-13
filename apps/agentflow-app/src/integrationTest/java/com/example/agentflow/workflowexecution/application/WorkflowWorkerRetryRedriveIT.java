package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.application.WorkflowEventService;
import com.example.agentflow.messaging.domain.WorkflowEvent;
import com.example.agentflow.messaging.persistence.WorkflowEventRepository;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import com.example.agentflow.workflowdefinition.persistence.WorkflowDefinitionRepository;
import com.example.agentflow.workflowdefinition.persistence.WorkflowVersionRepository;
import com.example.agentflow.workflowexecution.domain.RetryPolicy;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import com.example.agentflow.workflowexecution.persistence.AttemptHistoryRow;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepAttemptHistoryRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Behavior verification of the S16-20 retry / re-drive acceptance over real SQL: a step that fails
 * with a retryable fault is parked in {@code RETRY_WAIT} with its backoff deadline and is re-driven
 * once the deadline elapses; an orphaned {@code RETRY_WAIT} step is re-driven at re-claim; a stale
 * owner's write is refused by the epoch fence; a double re-drive is idempotent; the cancel drain
 * keeps precedence; another tenant's due step is invisible; and a quiescent drive releases the
 * lease for an immediate re-claim (D2).
 *
 * <p>Acceptance (AGENTFLOW_ARCHITECTURE_AND_PLAN.md, S16-20): «Приёмка: run, где шаг падает с
 * retryable-ошибкой, завершается после истечения backoff; осиротевший RETRY_WAIT-шаг
 * перезапускается при re-claim; stale-owner write отклоняется epoch-fence (invariant 5); нет
 * exactly-once обещания (invariant 3).» Mapping, 1:1:
 *
 * <ul>
 *   <li>«run, где шаг падает с retryable-ошибкой, завершается после истечения backoff» &rarr;
 *       {@link
 *       #a_retryable_fault_parks_the_step_with_its_backoff_deadline_and_the_due_re_drive_completes_the_run}
 *       and {@link #an_orphaned_retry_wait_step_is_re_driven_on_re_claim_and_the_run_completes}
 *   <li>«осиротевший RETRY_WAIT-шаг перезапускается при re-claim» &rarr; {@link
 *       #an_orphaned_retry_wait_step_is_re_driven_on_re_claim_and_the_run_completes}
 *   <li>«stale-owner write отклоняется epoch-fence (invariant 5)» &rarr; {@link
 *       #a_stale_owner_write_is_refused_by_the_epoch_fence_and_the_current_owner_is_accepted}
 *   <li>«нет exactly-once обещания (invariant 3)» &rarr; {@link
 *       #a_double_re_drive_is_idempotent_and_the_handler_is_not_re_executed}
 * </ul>
 *
 * <p>Supporting scenarios from the plan's Phase 3: not-due steps stay parked ({@link
 * #a_step_whose_backoff_has_not_elapsed_is_left_untouched_across_poll_cycles}), cancel precedence
 * ({@link #cancel_drain_wins_over_the_re_drive_of_a_due_step}), cross-tenant invisibility ({@link
 * #another_tenants_due_retry_wait_step_is_invisible_to_this_tenants_worker}, invariant 1) and the
 * D2 lease release ({@link #a_quiescent_parked_run_releases_its_lease_for_an_immediate_re_claim}).
 *
 * <h2>Every test drives the real path</h2>
 *
 * <p>The only test-local seam is the {@code FAULT} step-handler stub (the spike-verified injection
 * seam: the worker's real S07-11 catch classifies the exact thrown type). Everything else is real:
 * the real {@code WorkflowWorker.pollOnce} &rarr; claim &rarr; {@code reconcileDueRetries} &rarr;
 * {@code reDriveRetryWaitStep} &rarr; {@code runHandler} chain over real repositories, real SQL,
 * real fenced transitions and the real {@code next_action_at} column (V3_3_33). If the re-drive
 * mechanism were absent, the due re-drive would never happen and these assertions fail.
 *
 * <h2>Clock reconciliation (the CrashRecoveryIT technique, applied to {@code next_action_at})</h2>
 *
 * <p>The worker IT convention (and the spike's correction) is the real system clock: the transition
 * service stamps the deadline from its injectable {@code Clock} (invariant 10), the due-read
 * compares it against the database clock ({@code now()}, the repository convention), and the test
 * waits real milliseconds past the deadline before re-driving &mdash; the same JVM host clock feeds
 * both sides, exactly as {@code WorkflowWorkerCrashRecoveryIT} reconciles {@code lease_until} with
 * SQL {@code now()}. Jitter is off, so the deadline is exactly fault-time + base delay and the
 * assertion windows are generous rather than exact.
 *
 * <h2>Tuned properties (exact keys)</h2>
 *
 * <ul>
 *   <li>{@code agentflow.worker.lease.duration-seconds} = 3, {@code
 *       agentflow.worker.lease.heartbeat-interval-seconds} = 1, {@code
 *       agentflow.worker.lease.recovery-interval-seconds} = 5 (the CrashRecoveryIT cadence)
 *   <li>{@code agentflow.worker.retry.base-delay-seconds} = 1 (5 for the not-due test), {@code
 *       agentflow.worker.retry.multiplier} = 2.0, {@code agentflow.worker.retry.max-delay-seconds}
 *       = 60, {@code agentflow.worker.retry.jitter} = false &mdash; the hand-wired harness passes
 *       the policy to the transition service explicitly (the properties are the Spring-wiring
 *       surface; {@code WorkflowWorkerConfiguration} reads them at runtime)
 *   <li>{@code agentflow.worker.poll-interval-ms} is the {@code WorkerLifecycle} loop cadence only;
 *       these tests drive {@code pollOnce} directly (the CrashRecoveryIT precedent), so the default
 *       is irrelevant here
 * </ul>
 *
 * <p>This is a <strong>controlled standalone</strong> test in the same style as {@link
 * WorkflowWorkerCrashRecoveryIT}: one Testcontainers PostgreSQL ({@code
 * pgvector/pgvector:0.8.6-pg18}, the harness image), the project migrations applied, and the
 * handful of beans the worker path touches wired against real SQL with real lease / fencing. No
 * Kafka, Keycloak or Spring context is booted.
 */
class WorkflowWorkerRetryRedriveIT {

  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static AgentFlowProperties properties;
  private static JdbcTemplate jdbc;
  private static WorkflowDefinitionRepository definitionRepository;
  private static WorkflowVersionRepository versionRepository;
  private static WorkflowRunRepository runRepository;
  private static WorkflowStepRunRepository stepRepository;
  private static WorkflowStepAttemptHistoryRepository attemptHistoryRepository;
  private static WorkflowEventRepository eventRepository;
  private static WorkflowEventService eventService;
  private static WorkflowVersionService versionService;
  private static CheckpointAdapter checkpointAdapter;

  /**
   * Lease / heartbeat / recovery seconds used by every test in the class (CrashRecoveryIT cadence).
   */
  private static final int LEASE_DURATION_SECONDS = 3;

  private static final int HEARTBEAT_INTERVAL_SECONDS = 1;
  private static final int RECOVERY_INTERVAL_SECONDS = 5;

  /** S16-20 retry tuning (jitter off: the backoff deadline is exactly fault-time + base delay). */
  private static final long RETRY_BASE_DELAY_SECONDS = 1;

  private static final long NOT_DUE_BASE_DELAY_SECONDS = 5;
  private static final double RETRY_MULTIPLIER = 2.0;
  private static final long RETRY_MAX_DELAY_SECONDS = 60;
  private static final int RETRY_MAX_ATTEMPTS = 3;

  /** Margin added past the deadline before the re-drive poll (generous waits, per the plan). */
  private static final long DEADLINE_MARGIN_MS = 400;

  /** Workers built by the tests, destroyed in @AfterEach (they own a heartbeat scheduler). */
  private final List<WorkflowWorker> builtWorkers = new ArrayList<>();

  @BeforeAll
  static void startDatabaseAndWireBeans() {
    POSTGRES.start();

    // The skeleton disables startup migration (spring.flyway.enabled=false); apply the project's
    // migrations against the container explicitly, before any bean touches the database.
    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:migrations")
        .load()
        .migrate();

    properties = tunedConfig(null);

    jdbc = new JdbcTemplate(dataSource());

    WorkflowDefinitionRepository definitionRepo = new WorkflowDefinitionRepository(jdbc);
    WorkflowVersionRepository versionRepo = new WorkflowVersionRepository(jdbc);
    WorkflowRunRepository runRepo = new WorkflowRunRepository(jdbc);
    WorkflowStepRunRepository stepRepo = new WorkflowStepRunRepository(jdbc);
    eventRepository = new WorkflowEventRepository(jdbc);
    AuditRepository auditRepo = new AuditRepository(jdbc);

    definitionRepository = definitionRepo;
    versionRepository = versionRepo;
    runRepository = runRepo;
    stepRepository = stepRepo;
    attemptHistoryRepository = new WorkflowStepAttemptHistoryRepository(jdbc);

    AuditService auditService = new AuditService(auditRepo);
    eventService = new WorkflowEventService(eventRepository);
    versionService =
        new WorkflowVersionService(definitionRepo, versionRepo, auditService, properties);
    checkpointAdapter = new CheckpointAdapter(stepRepo, properties);
  }

  @AfterAll
  static void stopDatabase() {
    if (POSTGRES != null && POSTGRES.isRunning()) {
      POSTGRES.stop();
    }
  }

  @AfterEach
  void destroyBuiltWorkers() {
    for (WorkflowWorker worker : builtWorkers) {
      worker.destroy();
    }
    builtWorkers.clear();
  }

  /**
   * The acceptance's first clause, end to end through the real worker path: a retryable fault
   * ({@code ConnectException} — the spike-verified {@code transient_infra} class; {@code
   * IllegalStateException} would land FAILED + {@code validation}, never RETRY_WAIT) parks the step
   * in {@code RETRY_WAIT} with {@code next_action_at} = fault time + the configured backoff, the
   * attempt history and the {@code step.retry_wait} event record it, and once the deadline elapses
   * the re-drive pass re-executes the step and the run completes to {@code SUCCEEDED}.
   */
  @Test
  void
      a_retryable_fault_parks_the_step_with_its_backoff_deadline_and_the_due_re_drive_completes_the_run() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedFaultWorkflow(tenant, "retry-redrive-park");
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    RunStateMachineService transitionService = newTransitionService(RETRY_BASE_DELAY_SECONDS);
    FaultingStepHandler handler = new FaultingStepHandler(1);
    WorkflowWorker worker =
        buildWorker(UUID.randomUUID(), List.<StepHandler>of(handler), transitionService);

    // Poll 1: the real drive parks the step on the retryable fault.
    OffsetDateTime pollStartedAt = OffsetDateTime.now(ZoneOffset.UTC);
    int processed = worker.pollOnce(tenant);
    OffsetDateTime pollFinishedAt = OffsetDateTime.now(ZoneOffset.UTC);
    assertThat(processed).as("the poll claimed and drove the run").isEqualTo(1);

    StepFacts parked = readStepFacts(tenant, runId, "b");
    assertThat(parked.status())
        .as("the retryable fault parks the step in RETRY_WAIT (the real S07-11 classification)")
        .isEqualTo(WorkflowStepState.RETRY_WAIT);
    assertThat(parked.errorCode())
        .as("the fault is classified transient_infra (ConnectException)")
        .isEqualTo("transient_infra");
    assertThat(parked.deadline())
        .as("the deadline is set (S16-20: deadline and state are one durable fact)")
        .isNotNull();
    // Jitter off: the deadline is exactly fault-time + base delay, and the fault happened inside
    // the poll, so the deadline lies in [start + base, end + base]; generous windows, real waits.
    assertThat(parked.deadline())
        .as("the deadline is the fault time plus the configured backoff")
        .isAfter(pollStartedAt.plus(Duration.ofMillis(RETRY_BASE_DELAY_SECONDS * 1000 - 100)))
        .isBefore(pollFinishedAt.plus(Duration.ofMillis(RETRY_BASE_DELAY_SECONDS * 1000 + 100)));
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the faulted attempt is concluded RETRY_WAIT in the history")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"));
    assertThat(eventTypes(tenant, runId))
        .as("the drive and the park are recorded")
        .contains("run.started", "step.ready", "step.running", "step.retry_wait");
    assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
        .as("the run stays RUNNING while the step waits")
        .isEqualTo(WorkflowRunState.RUNNING);
    assertThat(handler.invocations())
        .as("the handler ran exactly once (the faulting attempt)")
        .isEqualTo(1);

    // The deadline elapses (generous wait), then the re-drive poll re-claims and re-drives.
    awaitDeadlineElapsed(parked.deadline());
    int reDriveProcessed = worker.pollOnce(tenant);
    assertThat(reDriveProcessed).as("the re-drive poll claimed and drove the run").isEqualTo(1);

    StepFacts reDriven = readStepFacts(tenant, runId, "b");
    assertThat(reDriven.status())
        .as("the due re-drive re-executed the step to SUCCEEDED")
        .isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(reDriven.deadline())
        .as("leaving RETRY_WAIT cleared the deadline (the CASE binds NULL)")
        .isNull();
    assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
        .as("the run completed after the backoff elapsed (the acceptance's first clause)")
        .isEqualTo(WorkflowRunState.SUCCEEDED);
    assertThat(eventTypes(tenant, runId))
        .as("the re-drive, the step success and the run close are recorded")
        .contains("step.retry-due", "step.succeeded", "run.finished");
    assertThat(countEventType(tenant, runId, "step.retry-due"))
        .as("exactly one re-drive event: the step was re-driven once")
        .isEqualTo(1);
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the history shows both attempts: the parked fault and the successful re-drive")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"), tuple(2, "SUCCEEDED"));
    assertThat(handler.invocations())
        .as("the handler executed exactly once per attempt (fault + one re-drive)")
        .isEqualTo(2);
  }

  /**
   * The complement of the re-drive: while the backoff has NOT elapsed the step is left exactly
   * where it is — the due-read finds nothing, the deadline is not rewritten, no attempt begins and
   * no re-drive event exists, across repeated poll cycles.
   */
  @Test
  void a_step_whose_backoff_has_not_elapsed_is_left_untouched_across_poll_cycles() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedFaultWorkflow(tenant, "retry-redrive-not-due");
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    // A longer base delay keeps the not-due window wide against scheduling jitter.
    RunStateMachineService transitionService = newTransitionService(NOT_DUE_BASE_DELAY_SECONDS);
    FaultingStepHandler handler = new FaultingStepHandler(1);
    WorkflowWorker worker =
        buildWorker(UUID.randomUUID(), List.<StepHandler>of(handler), transitionService);

    assertThat(worker.pollOnce(tenant)).as("the poll claimed and drove the run").isEqualTo(1);

    StepFacts parked = readStepFacts(tenant, runId, "b");
    assertThat(parked.status()).isEqualTo(WorkflowStepState.RETRY_WAIT);
    assertThat(parked.deadline())
        .as("the deadline is in the future: the backoff has not elapsed")
        .isAfter(OffsetDateTime.now(ZoneOffset.UTC));
    OffsetDateTime deadlineBefore = parked.deadline();

    // Repeated polls while the deadline is still ahead: nothing moves.
    for (int cycle = 0; cycle < 2; cycle++) {
      assertThat(worker.pollOnce(tenant))
          .as("poll cycle %d claimed the run", cycle + 2)
          .isEqualTo(1);
      sleepMs(100);
      StepFacts untouched = readStepFacts(tenant, runId, "b");
      assertThat(untouched.status())
          .as("the not-due step stays RETRY_WAIT (poll cycle %d)", cycle + 2)
          .isEqualTo(WorkflowStepState.RETRY_WAIT);
      assertThat(untouched.deadline())
          .as("the deadline is not rewritten (poll cycle %d)", cycle + 2)
          .isEqualTo(deadlineBefore);
    }

    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("no attempt began while the step was not due")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"));
    assertThat(eventTypes(tenant, runId))
        .as("no re-drive event exists while the step is not due")
        .doesNotContain("step.retry-due");
    assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
        .as("the run stays RUNNING while the step waits")
        .isEqualTo(WorkflowRunState.RUNNING);
    assertThat(handler.invocations())
        .as("the handler was not re-invoked while the step was not due")
        .isEqualTo(1);
  }

  /**
   * The acceptance's second clause: a run whose owner died (its lease expired) while step {@code b}
   * waited in {@code RETRY_WAIT} past its deadline is re-claimed by a fresh worker (the epoch fence
   * bumps), the due step is re-driven by the re-claim's reconcile pass and the run completes. The
   * seed mirrors the CrashRecoveryIT crash-window harness.
   */
  @Test
  void an_orphaned_retry_wait_step_is_re_driven_on_re_claim_and_the_run_completes() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID deadOwner = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedFaultWorkflow(tenant, "retry-redrive-orphan");
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    // The persisted crash window: the run is RUNNING under a dead owner (epoch 1, lease expired
    // 30s ago) and step 'b' is RETRY_WAIT with an elapsed deadline and its concluded faulted
    // attempt in the history.
    stepRepository.createStep(runId, tenant, "b", 1, "e2e@agentflow");
    seedRetryWaitStep(tenant, runId, OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30), 1);
    seedDeadOwnedRun(tenant, runId, deadOwner);
    seedFaultedAttempt(tenant, runId);

    RunStateMachineService transitionService = newTransitionService(RETRY_BASE_DELAY_SECONDS);
    FaultingStepHandler handler = new FaultingStepHandler(0);
    UUID workerId = UUID.randomUUID();
    WorkflowWorker worker = buildWorker(workerId, List.<StepHandler>of(handler), transitionService);

    int processed = worker.pollOnce(tenant);
    assertThat(processed).as("the poll claimed and drove the run").isEqualTo(1);

    assertThat(readLease(tenant, runId).owner())
        .as("the re-claim moved ownership to the fresh worker")
        .isEqualTo(workerId);
    assertThat(readLease(tenant, runId).epoch())
        .as("the re-claim fenced the epoch")
        .isGreaterThan(1);
    StepFacts reDriven = readStepFacts(tenant, runId, "b");
    assertThat(reDriven.status())
        .as("the orphaned due step was re-driven to SUCCEEDED (the acceptance's second clause)")
        .isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(reDriven.deadline()).as("leaving RETRY_WAIT cleared the deadline").isNull();
    assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
        .as("the run completed after the re-claim re-drove the orphaned step")
        .isEqualTo(WorkflowRunState.SUCCEEDED);
    assertThat(eventTypes(tenant, runId)).as("the re-drive is recorded").contains("step.retry-due");
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the history shows the parked fault and the re-driven success")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"), tuple(2, "SUCCEEDED"));
    assertThat(handler.invocations())
        .as("the orphaned step was re-driven exactly once")
        .isEqualTo(1);
  }

  /**
   * Invariant 5 at the transition service, mirroring the CrashRecoveryIT fencing technique: a stale
   * owner (the epoch fence has moved — a re-claim happened, so the step's fence is epoch 2 while
   * the stale owner still passes epoch 1) is refused with 409 and leaves the parked step, its
   * deadline and the history untouched; the current holder's re-drive is accepted.
   */
  @Test
  void a_stale_owner_write_is_refused_by_the_epoch_fence_and_the_current_owner_is_accepted() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID deadOwner = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedFaultWorkflow(tenant, "retry-redrive-fence");
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    // The persisted crash window (CrashRecoveryIT test 3's shape): the step's fence is epoch 2 —
    // a re-claim happened; the stale owner still passes epoch 1. The deadline has elapsed.
    stepRepository.createStep(runId, tenant, "b", 1, "e2e@agentflow");
    seedRetryWaitStep(tenant, runId, OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30), 2);
    seedDeadOwnedRun(tenant, runId, deadOwner);
    seedFaultedAttempt(tenant, runId);

    RunStateMachineService transitionService = newTransitionService(RETRY_BASE_DELAY_SECONDS);

    // 1. The stale owner's re-drive is refused by the epoch fence (invariant 5).
    ResponseStatusException staleReDrive =
        catchStatus(
            () -> transitionService.reDriveRetryWaitStep(tenant, runId, "b", "stale-worker", 1));
    assertThat(staleReDrive.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

    // 2. The refusal left the parked step, its deadline and the history untouched.
    StepFacts untouched = readStepFacts(tenant, runId, "b");
    assertThat(untouched.status())
        .as("the refused re-drive left the step parked")
        .isEqualTo(WorkflowStepState.RETRY_WAIT);
    assertThat(untouched.deadline())
        .as("the refused re-drive left the deadline in place")
        .isNotNull();
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the refused re-drive began no attempt")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"));

    // 3. The current lease holder's re-drive is accepted: the step moves to RUNNING, the deadline
    //    is cleared and a fresh attempt begins (still open — the handler would conclude it).
    boolean reDriven =
        transitionService.reDriveRetryWaitStep(tenant, runId, "b", "agentflow-worker", 2);
    assertThat(reDriven).isTrue();
    StepFacts current = readStepFacts(tenant, runId, "b");
    assertThat(current.status()).isEqualTo(WorkflowStepState.RUNNING);
    assertThat(current.deadline()).as("leaving RETRY_WAIT cleared the deadline").isNull();
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the accepted re-drive began attempt 2 (open)")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"), tuple(2, null));
  }

  /**
   * Invariant 3 — no exactly-once promise, and no duplicate execution either: a duplicate re-drive
   * of the same step is a contained no-op at the transition service (the second call matches no
   * row: the step is no longer in RETRY_WAIT, no extra attempt begins, no extra event), and through
   * the worker the handler is not re-executed across two poll cycles after the deadline elapsed —
   * the second pass changes nothing.
   */
  @Test
  void a_double_re_drive_is_idempotent_and_the_handler_is_not_re_executed() {
    UUID tenant = UUID.randomUUID();
    RunStateMachineService transitionService = newTransitionService(RETRY_BASE_DELAY_SECONDS);

    // Part A — the transition service: a duplicate re-drive of a due step is a no-op.
    UUID runId = UUID.randomUUID();
    UUID deadOwner = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedFaultWorkflow(tenant, "retry-redrive-idempotent");
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");
    stepRepository.createStep(runId, tenant, "b", 1, "e2e@agentflow");
    seedRetryWaitStep(tenant, runId, OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30), 1);
    seedDeadOwnedRun(tenant, runId, deadOwner);
    seedFaultedAttempt(tenant, runId);

    boolean first =
        transitionService.reDriveRetryWaitStep(tenant, runId, "b", "agentflow-worker", 1);
    assertThat(first).as("the first re-drive of the due step is accepted").isTrue();
    boolean duplicate =
        transitionService.reDriveRetryWaitStep(tenant, runId, "b", "agentflow-worker", 1);
    assertThat(duplicate)
        .as("the duplicate re-drive is a no-op: the step is no longer in RETRY_WAIT")
        .isFalse();
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the duplicate re-drive began no second attempt")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"), tuple(2, null));
    assertThat(countEventType(tenant, runId, "step.retry-due"))
        .as("the duplicate re-drive recorded no second event")
        .isEqualTo(1);

    // Part B — the worker: two poll cycles after the deadline elapsed re-drive the handler once.
    // A separate tenant keeps Part B isolated: pollOnce claims every claimable run of the tenant,
    // and Part A left its run RUNNING under an expired lease — claimable.
    UUID partBTenant = UUID.randomUUID();
    registerTenant(partBTenant);
    UUID partBVersionId = seedFaultWorkflow(partBTenant, "retry-redrive-idempotent-worker");
    UUID run2Id = UUID.randomUUID();
    runRepository.create(run2Id, partBTenant, partBVersionId, null, null, "e2e@agentflow");
    FaultingStepHandler handler = new FaultingStepHandler(1);
    WorkflowWorker worker =
        buildWorker(UUID.randomUUID(), List.<StepHandler>of(handler), transitionService);

    assertThat(worker.pollOnce(partBTenant))
        .as("the first poll claimed and drove the run")
        .isEqualTo(1);
    StepFacts parked = readStepFacts(partBTenant, run2Id, "b");
    assertThat(parked.status()).isEqualTo(WorkflowStepState.RETRY_WAIT);
    awaitDeadlineElapsed(parked.deadline());

    assertThat(worker.pollOnce(partBTenant))
        .as("the first poll cycle after the deadline re-drove the run to completion")
        .isEqualTo(1);
    assertThat(runRepository.findRun(partBTenant, run2Id).orElseThrow().status())
        .as("the run completed on the re-drive")
        .isEqualTo(WorkflowRunState.SUCCEEDED);

    // The second poll cycle: the run is terminal, nothing is claimable, nothing happens.
    assertThat(worker.pollOnce(partBTenant))
        .as("the second poll cycle is a contained no-op (the run is terminal)")
        .isZero();
    assertThat(handler.invocations())
        .as("the handler executed exactly once for the re-drive (history/invocation evidence)")
        .isEqualTo(2);
    assertThat(countEventType(partBTenant, run2Id, "step.retry-due"))
        .as("the re-drive event exists exactly once across both poll cycles")
        .isEqualTo(1);
    assertThat(attemptHistoryRepository.findHistory(partBTenant, run2Id))
        .as("the history shows exactly one re-drive attempt")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"), tuple(2, "SUCCEEDED"));
  }

  /**
   * Cancel precedence (S07-12 over S16-20): the cooperative drain wins over the re-drive. A run
   * whose due step was parked and then cancel-requested is drained to {@code CANCELLED} — the due
   * step is cancelled, never re-driven.
   */
  @Test
  void cancel_drain_wins_over_the_re_drive_of_a_due_step() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedFaultWorkflow(tenant, "retry-redrive-cancel");
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    RunStateMachineService transitionService = newTransitionService(RETRY_BASE_DELAY_SECONDS);
    FaultingStepHandler handler = new FaultingStepHandler(1);
    WorkflowWorker worker =
        buildWorker(UUID.randomUUID(), List.<StepHandler>of(handler), transitionService);
    // A RunService with no idempotency/outbox repositories (the WorkflowCancelEndToEndIT wiring):
    // the cancellation path needs none, and both collaborators are optional.
    RunService runService =
        new RunService(
            runRepository,
            new IdempotencyKeyService(null),
            new OutboxService(null),
            versionService,
            transitionService,
            null,
            null,
            null,
            null);

    // The fault parks the step; the deadline then elapses (the step is genuinely due when the
    // cancel arrives, so the drain must win over a real re-drive, not arrive before it).
    assertThat(worker.pollOnce(tenant)).as("the first poll claimed and drove the run").isEqualTo(1);
    StepFacts parked = readStepFacts(tenant, runId, "b");
    assertThat(parked.status()).isEqualTo(WorkflowStepState.RETRY_WAIT);
    awaitDeadlineElapsed(parked.deadline());

    runService.requestCancellation(tenant, runId, "e2e@agentflow");
    assertThat(readRunStatus(tenant, runId))
        .as("phase 1 of cancel moved the run to CANCEL_REQUESTED")
        .isEqualTo(WorkflowRunState.CANCEL_REQUESTED);

    assertThat(worker.pollOnce(tenant))
        .as("the drain poll claimed and drained the run")
        .isEqualTo(1);

    assertThat(readRunStatus(tenant, runId))
        .as("the drain closed the run to CANCELLED")
        .isEqualTo(WorkflowRunState.CANCELLED);
    StepFacts drained = readStepFacts(tenant, runId, "b");
    assertThat(drained.status())
        .as("the due step was cancelled by the drain, not re-driven")
        .isEqualTo(WorkflowStepState.CANCELLED);
    assertThat(drained.deadline()).as("leaving RETRY_WAIT cleared the deadline").isNull();
    assertThat(handler.invocations())
        .as("the due step was never re-driven: the handler ran only the faulting attempt")
        .isEqualTo(1);
    assertThat(eventTypes(tenant, runId))
        .as("the cancel path is recorded")
        .contains("run.cancel", "step.cancelled", "run.cancelled");
    assertThat(eventTypes(tenant, runId))
        .as("no re-drive or completion event exists on the cancelled run")
        .doesNotContain("step.retry-due", "step.succeeded", "run.finished");
  }

  /**
   * Invariant 1 at the re-drive pass: {@code workflow_step_runs} carries no {@code tenant_id}, so
   * the due-read isolates through the parent run join. Another tenant's run with an
   * elapsed-deadline RETRY_WAIT step is invisible to this tenant's worker (nothing is re-driven,
   * the due-read returns nothing, the transition service 404s) — while the owning tenant's own
   * worker re-drives it, proving the step was genuinely due.
   */
  @Test
  void another_tenants_due_retry_wait_step_is_invisible_to_this_tenants_worker() {
    UUID tenant = UUID.randomUUID();
    UUID otherTenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID deadOwner = UUID.randomUUID();
    registerTenant(otherTenant);
    UUID versionId = seedFaultWorkflow(otherTenant, "retry-redrive-xtenant");
    runRepository.create(runId, otherTenant, versionId, null, null, "e2e@agentflow");

    // The other tenant's orphaned, genuinely-due RETRY_WAIT step.
    stepRepository.createStep(runId, otherTenant, "b", 1, "e2e@agentflow");
    // PG timestamptz stores microseconds — seed an exactly-representable value so the
    // read-back comparison below is exact.
    OffsetDateTime deadlineBefore =
        OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30).truncatedTo(ChronoUnit.MICROS);
    seedRetryWaitStep(otherTenant, runId, deadlineBefore, 1);
    seedDeadOwnedRun(otherTenant, runId, deadOwner);
    seedFaultedAttempt(otherTenant, runId);

    RunStateMachineService transitionService = newTransitionService(RETRY_BASE_DELAY_SECONDS);

    // 1. This tenant's worker polls (it has no runs of its own): the foreign run is untouched.
    FaultingStepHandler foreignHandler = new FaultingStepHandler(0);
    WorkflowWorker foreignWorker =
        buildWorker(UUID.randomUUID(), List.<StepHandler>of(foreignHandler), transitionService);
    assertThat(foreignWorker.pollOnce(tenant))
        .as("the foreign tenant has no claimable run")
        .isZero();

    StepFacts untouched = readStepFacts(otherTenant, runId, "b");
    assertThat(untouched.status())
        .as("the foreign tenant's due step was not re-driven by this tenant's worker")
        .isEqualTo(WorkflowStepState.RETRY_WAIT);
    assertThat(untouched.deadline())
        .as("the foreign tenant's deadline was not rewritten")
        .isEqualTo(deadlineBefore);
    assertThat(attemptHistoryRepository.findHistory(otherTenant, runId))
        .as("no attempt began on the foreign run")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"));
    assertThat(readRunStatus(otherTenant, runId))
        .as("the foreign run is untouched")
        .isEqualTo(WorkflowRunState.RUNNING);
    assertThat(countEventType(otherTenant, runId, "step.retry-due"))
        .as("no re-drive event exists on the foreign run")
        .isZero();

    // 2. The due-read itself is tenant-scoped (through the run join): the foreign tenant sees the
    //    due step, this tenant sees nothing.
    assertThat(stepRepository.findDueRetryWaitSteps(tenant, runId))
        .as("the due-read is invisible across tenants")
        .isEmpty();
    assertThat(stepRepository.findDueRetryWaitSteps(otherTenant, runId))
        .as("the owning tenant sees the due step")
        .containsExactly("b");

    // 3. The transition service refuses the foreign tenant's re-drive: indistinguishable from a
    //    missing step (the single 403/404 policy).
    ResponseStatusException foreign =
        catchStatus(
            () -> transitionService.reDriveRetryWaitStep(tenant, runId, "b", "foreign-worker", 1));
    assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

    // 4. The contrast: the OWNING tenant's worker re-drives the genuinely-due step.
    FaultingStepHandler ownerHandler = new FaultingStepHandler(0);
    WorkflowWorker ownerWorker =
        buildWorker(UUID.randomUUID(), List.<StepHandler>of(ownerHandler), transitionService);
    assertThat(ownerWorker.pollOnce(otherTenant))
        .as("the owning tenant's poll claimed and drove the run")
        .isEqualTo(1);
    assertThat(readRunStatus(otherTenant, runId))
        .as("the owning tenant's re-drive completed the run")
        .isEqualTo(WorkflowRunState.SUCCEEDED);
    assertThat(readStepFacts(otherTenant, runId, "b").status())
        .as("the owning tenant's re-drive re-executed the due step")
        .isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(ownerHandler.invocations())
        .as("the due step ran exactly once for the owner")
        .isEqualTo(1);
    assertThat(attemptHistoryRepository.findHistory(otherTenant, runId))
        .as("the history shows the parked fault and the owner's re-drive")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "RETRY_WAIT"), tuple(2, "SUCCEEDED"));
  }

  /**
   * D2: a quiescent drive that leaves the run RUNNING (a retry backoff still waiting) releases the
   * lease instead of holding it until it expires, so an immediate re-claim by another worker
   * succeeds through {@code claim()} with a new owner and a bumped epoch. The release is asserted
   * through {@code claim()}, NOT {@code findClaimableRuns} (which has no lease filter — the spike's
   * caveat).
   */
  @Test
  void a_quiescent_parked_run_releases_its_lease_for_an_immediate_re_claim() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedFaultWorkflow(tenant, "retry-redrive-lease-release");
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    RunStateMachineService transitionService = newTransitionService(RETRY_BASE_DELAY_SECONDS);
    FaultingStepHandler handler = new FaultingStepHandler(1);
    WorkflowWorker worker =
        buildWorker(UUID.randomUUID(), List.<StepHandler>of(handler), transitionService);

    long pollStartedAtNanos = System.nanoTime();
    assertThat(worker.pollOnce(tenant)).as("the poll claimed and drove the run").isEqualTo(1);
    long pollElapsedMillis = Duration.ofNanos(System.nanoTime() - pollStartedAtNanos).toMillis();

    // The quiescent drive released the lease: owner and expiry are cleared immediately — well
    // inside the 3-second lease window, so only a release (never an expiry) explains it.
    LeaseSnapshot released = readLease(tenant, runId);
    assertThat(released.owner()).as("the quiescent drive released the run's lease (D2)").isNull();
    assertThat(released.leaseUntil()).as("the lease expiry was cleared with the owner").isNull();
    assertThat(pollElapsedMillis)
        .as("the release happened within the poll, long before the lease could expire")
        .isLessThan(LEASE_DURATION_SECONDS * 1000L);
    assertThat(readRunStatus(tenant, runId))
        .as("the release never moves the run: it stays RUNNING for the next poll")
        .isEqualTo(WorkflowRunState.RUNNING);
    assertThat(readStepFacts(tenant, runId, "b").status())
        .as("the release never touches the parked step")
        .isEqualTo(WorkflowStepState.RETRY_WAIT);

    // An immediate re-claim by a fresh worker succeeds through claim() (the spike caveat:
    // findClaimableRuns has no lease filter, so the claim itself is the assertion).
    UUID secondWorker = UUID.randomUUID();
    RunLeaseService claimer =
        new RunLeaseService(runRepository, Clock.systemUTC(), tunedConfig(secondWorker));
    int epoch = claimer.claim(tenant, runId);
    assertThat(epoch)
        .as("the released run was immediately re-claimable (the epoch was bumped)")
        .isGreaterThan(1);
    LeaseSnapshot reClaimed = readLease(tenant, runId);
    assertThat(reClaimed.owner()).as("the re-claim stamped the new owner").isEqualTo(secondWorker);
    assertThat(reClaimed.leaseUntil())
        .as("the new owner renewed the lease into the future")
        .isAfter(OffsetDateTime.now(ZoneOffset.UTC));
  }

  /**
   * Builds the tenant-tuned configuration (lease + retry keys) with an optional instance id. The
   * retry properties are tuned for documentation parity; the hand-wired harness passes the {@link
   * RetryPolicy} to the transition service explicitly (the properties are the Spring-wiring surface
   * that {@code WorkflowWorkerConfiguration} reads at runtime).
   */
  private static AgentFlowProperties tunedConfig(UUID instanceId) {
    AgentFlowProperties cfg = AgentFlowProperties.defaults("agentflow-app");
    cfg =
        cfg.withWorker(
            cfg.getWorker()
                .withLease(
                    cfg.getWorker()
                        .getLease()
                        .withDurationSeconds(LEASE_DURATION_SECONDS)
                        .withHeartbeatIntervalSeconds(HEARTBEAT_INTERVAL_SECONDS)
                        .withRecoveryIntervalSeconds(RECOVERY_INTERVAL_SECONDS))
                .withRetry(
                    cfg.getWorker()
                        .getRetry()
                        .withBaseDelaySeconds(RETRY_BASE_DELAY_SECONDS)
                        .withMultiplier(RETRY_MULTIPLIER)
                        .withMaxDelaySeconds(RETRY_MAX_DELAY_SECONDS)
                        .withMaxAttempts(RETRY_MAX_ATTEMPTS)
                        .withJitter(false)));
    if (instanceId != null) {
      cfg = cfg.withWorker(cfg.getWorker().withInstanceId(instanceId.toString()));
    }
    return cfg;
  }

  /**
   * A transition service wired against the real repositories with an explicit, jitter-free {@link
   * RetryPolicy} (the base delay in seconds), exactly as the unit tests stub the provider. The
   * clock is the system clock: the worker IT convention (the spike's correction), reconciled with
   * the database clock the way the CrashRecoveryIT reconciles its lease comparisons.
   */
  @SuppressWarnings("unchecked")
  private static RunStateMachineService newTransitionService(long baseDelaySeconds) {
    RetryPolicy policy =
        RetryPolicy.of(
            RETRY_MAX_ATTEMPTS,
            Duration.ofSeconds(baseDelaySeconds),
            RETRY_MULTIPLIER,
            Duration.ofSeconds(RETRY_MAX_DELAY_SECONDS),
            false);
    ObjectProvider<RetryPolicy> retryPolicies = mock(ObjectProvider.class);
    when(retryPolicies.getIfAvailable(any())).thenReturn(policy);
    return new RunStateMachineService(
        runRepository,
        stepRepository,
        attemptHistoryRepository,
        eventService,
        null,
        null,
        Clock.systemUTC(),
        retryPolicies);
  }

  /**
   * Builds a worker instance with a fresh lease + heartbeat (each carrying a distinct instance id,
   * so its {@code lease_owner} is distinguishable) wired to the shared real beans and the test's
   * transition service. The handler list is supplied per call so each test controls its own fault.
   */
  private WorkflowWorker buildWorker(
      UUID instanceId, List<StepHandler> handlers, RunStateMachineService transitionService) {
    AgentFlowProperties cfg = tunedConfig(instanceId);
    RunLeaseService lease = new RunLeaseService(runRepository, Clock.systemUTC(), cfg);
    RunHeartbeatService heartbeat = new RunHeartbeatService(runRepository, Clock.systemUTC(), cfg);
    WorkflowWorker worker =
        new WorkflowWorker(
            runRepository,
            stepRepository,
            versionService,
            lease,
            heartbeat,
            transitionService,
            checkpointAdapter,
            null,
            handlers,
            cfg);
    builtWorkers.add(worker);
    return worker;
  }

  /** Registers the tenant: workflow_definitions.tenant_id references it (invariant 1). */
  private static void registerTenant(UUID tenant) {
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        tenant.toString(),
        tenant.toString(),
        "ACTIVE");
  }

  /**
   * Registers the parent definition and activates a single {@code FAULT} node graph (the node type
   * is stored directly — the validator set is S05-07's concern, not this behavior test's),
   * returning the version id.
   */
  private static UUID seedFaultWorkflow(UUID tenant, String name) {
    WorkflowDefinition definition =
        definitionRepository.insert(
            WorkflowDefinition.draft(tenant, name, name + " workflow", "e2e@agentflow"));
    String graphJson =
        "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
            + "{\"id\":\"b\",\"type\":\"FAULT\",\"config\":{}}],"
            + "\"edges\":[]}";
    String checksum = sha256Hex(graphJson);
    UUID versionId =
        versionRepository
            .create(tenant, definition.id(), 1, graphJson, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);
    return versionId;
  }

  /**
   * Persists step {@code b} as a RETRY_WAIT orphan with the given deadline and step fence. The step
   * table carries no tenant_id of its own (isolation flows through the parent run, V3_3_6), so the
   * seed scopes through the same join the repository's own SQL uses.
   */
  private static void seedRetryWaitStep(
      UUID tenant, UUID runId, OffsetDateTime deadline, int stepEpoch) {
    jdbc.update(
        "UPDATE workflow_step_runs s SET status = 'RETRY_WAIT', lease_epoch = ?,"
            + " next_action_at = ?"
            + " FROM workflow_runs r"
            + " WHERE s.run_id = r.id AND r.tenant_id = ? AND s.run_id = ? AND s.step_key = ?",
        stepEpoch,
        deadline,
        tenant,
        runId,
        "b");
  }

  /** Moves the run to RUNNING under a dead owner whose lease expired 30 seconds ago. */
  private static void seedDeadOwnedRun(UUID tenant, UUID runId, UUID deadOwner) {
    jdbc.update(
        "UPDATE workflow_runs SET status = 'RUNNING', lease_owner = (?::uuid), lease_epoch = 1,"
            + " lease_until = ? WHERE id = ? AND tenant_id = ?",
        deadOwner.toString(),
        OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30),
        runId,
        tenant);
  }

  /** Records the faulted attempt (concluded RETRY_WAIT / transient_infra) in the history. */
  private static void seedFaultedAttempt(UUID tenant, UUID runId) {
    attemptHistoryRepository.beginAttempt(tenant, runId, "b", "dead-worker");
    attemptHistoryRepository.concludeAttempt(
        tenant, runId, "b", "RETRY_WAIT", "transient_infra", "connection refused");
  }

  /** A tenant-scoped snapshot of the step's state, fence, deadline and error class. */
  private record StepFacts(
      WorkflowStepState status, int leaseEpoch, OffsetDateTime deadline, String errorCode) {}

  /**
   * Reads the step's status, lease fence, {@code next_action_at} and error code through the run
   * join.
   */
  private static StepFacts readStepFacts(UUID tenant, UUID runId, String stepKey) {
    return jdbc.queryForObject(
        "SELECT s.status, s.lease_epoch, s.next_action_at, s.error_code"
            + " FROM workflow_step_runs s JOIN workflow_runs r ON s.run_id = r.id"
            + " WHERE s.run_id = ? AND r.tenant_id = ? AND s.step_key = ?",
        (rs, rowNum) ->
            new StepFacts(
                WorkflowStepState.valueOf(rs.getString("status")),
                rs.getInt("lease_epoch"),
                rs.getObject("next_action_at", OffsetDateTime.class),
                rs.getString("error_code")),
        runId,
        tenant,
        stepKey);
  }

  /** Reads the run's current status through the tenant-scoped repository read. */
  private static WorkflowRunState readRunStatus(UUID tenant, UUID runId) {
    return runRepository.findRun(tenant, runId).orElseThrow().status();
  }

  /** The run's event types in order (the tenant-scoped replay read). */
  private static List<String> eventTypes(UUID tenant, UUID runId) {
    return eventRepository.findByTenantAndRunId(tenant, runId).stream()
        .map(WorkflowEvent::eventType)
        .toList();
  }

  /** The number of events of one type (the replay read, counted). */
  private static int countEventType(UUID tenant, UUID runId, String eventType) {
    return (int)
        eventRepository.findByTenantAndRunId(tenant, runId).stream()
            .map(WorkflowEvent::eventType)
            .filter(eventType::equals)
            .count();
  }

  /** A tenant-scoped snapshot of the run's lease ownership, epoch and expiry (S07-03 / ADR-011). */
  private record LeaseSnapshot(UUID owner, int epoch, OffsetDateTime leaseUntil) {}

  /** Reads the run's {@code lease_owner}, {@code lease_epoch} and {@code lease_until}. */
  private static LeaseSnapshot readLease(UUID tenant, UUID runId) {
    return jdbc.queryForObject(
        "SELECT lease_owner, lease_epoch, lease_until FROM workflow_runs "
            + "WHERE id = ? AND tenant_id = ?",
        (rs, rowNum) ->
            new LeaseSnapshot(
                (UUID) rs.getObject("lease_owner"),
                rs.getInt("lease_epoch"),
                rs.getObject("lease_until", OffsetDateTime.class)),
        runId,
        tenant);
  }

  /**
   * Waits generously past the deadline (the plan's "generous waits"): the re-drive poll must find
   * the step due, so the wait always overshoots the deadline by the margin.
   */
  private static void awaitDeadlineElapsed(OffsetDateTime deadline) {
    long waitMillis =
        Duration.between(OffsetDateTime.now(ZoneOffset.UTC), deadline).toMillis()
            + DEADLINE_MARGIN_MS;
    if (waitMillis > 0) {
      sleepMs(waitMillis);
    }
  }

  /**
   * Runs the action and returns the {@link ResponseStatusException} it threw; fails the test if the
   * action completes without being refused.
   */
  private static ResponseStatusException catchStatus(Runnable action) {
    try {
      action.run();
    } catch (ResponseStatusException e) {
      return e;
    }
    throw new AssertionError("the action must be refused with a ResponseStatusException");
  }

  private static void sleepMs(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * The spike-verified fault-injection seam (spike report §4): a {@code FAULT} node-type handler
   * that throws the configured checked exception for its first {@code failFirstInvocations}
   * invocations and succeeds afterwards. The throw goes through the generic sneaky-throw idiom so
   * the EXACT type reaches the worker's real S07-11 catch — the SPI declares no checked exceptions.
   * The spike's classification facts hold: {@code ConnectException} classifies transient_infra and
   * is retryable (RETRY_WAIT); {@code IllegalStateException} would land FAILED + validation and is
   * never used here.
   */
  private static final class FaultingStepHandler implements StepHandler {

    private static final String NODE_TYPE = "FAULT";

    private final int failFirstInvocations;
    private final AtomicInteger invocations = new AtomicInteger();

    FaultingStepHandler(int failFirstInvocations) {
      this.failFirstInvocations = failFirstInvocations;
    }

    int invocations() {
      return invocations.get();
    }

    @Override
    public boolean supports(String nodeType) {
      return NODE_TYPE.equals(nodeType);
    }

    @Override
    public StepResult handle(StepExecutionContext context) {
      if (invocations.getAndIncrement() < failFirstInvocations) {
        sneakyThrow(new ConnectException("connection refused"));
      }
      return StepResult.succeeded("fault-step-done:" + context.stepKey());
    }
  }

  /** The generic sneaky-throw idiom: the exact thrown type survives the SPI's bare call site. */
  @SuppressWarnings("unchecked")
  private static <T extends Throwable> void sneakyThrow(Throwable t) throws T {
    throw (T) t;
  }

  /** Builds a {@link DataSource} bound to the Testcontainers Postgres (started in @BeforeAll). */
  private static DataSource dataSource() {
    DriverManagerDataSource ds = new DriverManagerDataSource();
    ds.setUrl(POSTGRES.getJdbcUrl());
    ds.setUsername(POSTGRES.getUsername());
    ds.setPassword(POSTGRES.getPassword());
    return ds;
  }

  /** SHA-256 of the stored graph JSON text, hex-encoded &mdash; mirrors the version checksum. */
  private static String sha256Hex(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(hash.length * 2);
      for (byte b : hash) {
        hex.append(String.format("%02x", b));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the version checksum", e);
    }
  }
}
