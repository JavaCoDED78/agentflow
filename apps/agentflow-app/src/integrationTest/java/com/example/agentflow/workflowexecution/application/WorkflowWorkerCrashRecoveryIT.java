package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.WorkflowEventService;
import com.example.agentflow.messaging.persistence.WorkflowEventRepository;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import com.example.agentflow.workflowdefinition.persistence.WorkflowDefinitionRepository;
import com.example.agentflow.workflowdefinition.persistence.WorkflowVersionRepository;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import com.example.agentflow.workflowexecution.persistence.AttemptHistoryRow;
import com.example.agentflow.workflowexecution.persistence.RunView;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepAttemptHistoryRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Fault-injection (kill / restart) verification of the S07-15 durable-execution acceptance and the
 * S16-04 crash-recovery E2E: an actively-owned run whose worker dies mid-step is <em>not lost and
 * not left hanging</em> &mdash; once its lease expires a fresh worker re-claims it (ownership
 * transfer fenced by the {@code lease_epoch} counter), re-drives the run to completion and the run
 * resumes no later than 60 seconds after the lease expiry in the test configuration.
 *
 * <p>This is a <strong>controlled standalone</strong> test in the same style as {@link
 * WorkflowWorkerEndToEndIT}: one Testcontainers PostgreSQL, the project migrations applied, and the
 * handful of beans the worker path touches wired against real SQL with real lease / fencing. No
 * Kafka, Keycloak or Spring context is booted.
 *
 * <h2>What the assertion proves: re-claim <em>and</em> re-drive to completion</h2>
 *
 * <p>S07-15 asked for the durable re-claim (ADR-011): {@code WorkflowRunRepository#claim} is one
 * fenced {@code UPDATE ... RETURNING lease_epoch} that transfers {@code lease_owner} and bumps
 * {@code lease_epoch}, so the run's ownership moves to the new worker and the stale worker's later
 * writes are fenced out (invariant 5). S16-04 (G1) closes the gap this test used to leave open: a
 * worker that dies mid-step leaves its step {@code RUNNING} (or {@code READY}) forever, and the
 * readiness resolver only ever considers {@code PENDING} steps &mdash; the run hung in {@code
 * RUNNING}. The re-claiming worker now reconciles the run's orphaned in-flight steps back to {@code
 * PENDING} (ADR-031) before driving, so the run is re-driven to {@code SUCCEEDED} in the same poll,
 * the killed attempt is visible in the attempt history as {@code INCOMPLETE} (S07-14), and the dead
 * worker's post-reclaim write is refused by the terminal-state gate or the epoch fence &mdash;
 * never accepted.
 *
 * <h2>The scenario</h2>
 *
 * <ol>
 *   <li>Worker 1 claims a run with a single {@code BLOCK} step and blocks inside the step handler
 *       (its lease heartbeat thread keeps {@code lease_until} alive); the {@code RUNNING} run and
 *       the {@code RUNNING} step are the persisted crash window.
 *   <li>The worker is "killed" &mdash; its heartbeat scheduler is stopped &mdash; the lease is no
 *       extended and expires {@code duration-seconds} later.
 *   <li>Worker 2 is raised &mdash; its {@link WorkflowWorker#pollOnce} re-claims the expired lease,
 *       transferring ownership and fencing the epoch.
 *   <li>The same poll reconciles the orphaned {@code RUNNING} step back to {@code PENDING} (closing
 *       the killed attempt as {@code INCOMPLETE}), re-drives the run to {@code SUCCEEDED}, and the
 *       dead worker's unblocked post-reclaim write is refused (invariant 5).
 * </ol>
 *
 * @see WorkflowWorkerEndToEndIT the deterministic end-to-end sibling
 * @see RunLeaseService the ADR-011 lease claim
 */
class WorkflowWorkerCrashRecoveryIT {

  /** The Testcontainers image matches the integration-suite convention (pgvector on PG 18). */
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  // --- beans wired once against the real container, in {@link #startDatabaseAndWireBeans()} -----
  private static AgentFlowProperties properties;
  private static JdbcTemplate jdbc;
  private static WorkflowDefinitionRepository definitionRepository;
  private static WorkflowVersionRepository versionRepository;
  private static WorkflowRunRepository runRepository;
  private static WorkflowStepRunRepository stepRepository;
  private static WorkflowStepAttemptHistoryRepository attemptHistoryRepository;
  private static RunStateMachineService transitionService;
  private static CheckpointAdapter checkpointAdapter;
  private static WorkflowVersionService versionService;

  /** Lease / heartbeat / recovery seconds used by every test in the class (bounds the SLA). */
  private static final int LEASE_DURATION_SECONDS = 3;

  private static final int HEARTBEAT_INTERVAL_SECONDS = 1;
  private static final int RECOVERY_INTERVAL_SECONDS = 5;

  private Thread worker1Thread;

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

    // Lease cadence kept small but coherent (heartbeat fires at least three times per lease TTL,
    // duration + recovery <= 60) so the crash / re-claim completes quickly in the test while still
    // exercising the real fenced lease model.
    properties = AgentFlowProperties.defaults("agentflow-app");
    properties =
        properties.withWorker(
            properties
                .getWorker()
                .withLease(
                    properties
                        .getWorker()
                        .getLease()
                        .withDurationSeconds(LEASE_DURATION_SECONDS)
                        .withHeartbeatIntervalSeconds(HEARTBEAT_INTERVAL_SECONDS)
                        .withRecoveryIntervalSeconds(RECOVERY_INTERVAL_SECONDS)));

    jdbc = new JdbcTemplate(dataSource());

    WorkflowDefinitionRepository definitionRepo = new WorkflowDefinitionRepository(jdbc);
    WorkflowVersionRepository versionRepo = new WorkflowVersionRepository(jdbc);
    WorkflowRunRepository runRepo = new WorkflowRunRepository(jdbc);
    WorkflowStepRunRepository stepRepo = new WorkflowStepRunRepository(jdbc);
    WorkflowEventRepository eventRepo = new WorkflowEventRepository(jdbc);
    AuditRepository auditRepo = new AuditRepository(jdbc);

    definitionRepository = definitionRepo;
    versionRepository = versionRepo;
    runRepository = runRepo;
    stepRepository = stepRepo;
    // The attempt history is wired for real: the reconciliation records the killed attempt as
    // INCOMPLETE (S07-14 / S16-04), and the test asserts the history against real SQL.
    attemptHistoryRepository = new WorkflowStepAttemptHistoryRepository(jdbc);

    AuditService auditService = new AuditService(auditRepo);
    WorkflowEventService eventService = new WorkflowEventService(eventRepo);
    versionService =
        new WorkflowVersionService(definitionRepo, versionRepo, auditService, properties);

    transitionService =
        new RunStateMachineService(runRepo, stepRepo, attemptHistoryRepository, eventService, null);
    RunHeartbeatService heartbeat = new RunHeartbeatService(runRepo, Clock.systemUTC(), properties);
    checkpointAdapter = new CheckpointAdapter(stepRepo, properties);
  }

  @AfterAll
  static void stopDatabase() {
    if (POSTGRES != null && POSTGRES.isRunning()) {
      POSTGRES.stop();
    }
  }

  /** Builds a {@link DataSource} bound to the Testcontainers Postgres (started in @BeforeAll). */
  private static DataSource dataSource() {
    DriverManagerDataSource ds = new DriverManagerDataSource();
    ds.setUrl(POSTGRES.getJdbcUrl());
    ds.setUsername(POSTGRES.getUsername());
    ds.setPassword(POSTGRES.getPassword());
    return ds;
  }

  /**
   * Builds a worker instance with a fresh lease + heartbeat (each carrying a distinct instance id,
   * so its {@code lease_owner} is distinguishable) wired to the shared real beans. The handler list
   * is supplied per call so each test controls its own blocking step.
   */
  private static WorkflowWorker buildWorker(UUID instanceId, List<StepHandler> handlers) {
    AgentFlowProperties cfg = AgentFlowProperties.defaults("agentflow-app");
    cfg =
        cfg.withWorker(
            cfg.getWorker()
                .withInstanceId(instanceId.toString())
                .withLease(
                    cfg.getWorker()
                        .getLease()
                        .withDurationSeconds(LEASE_DURATION_SECONDS)
                        .withHeartbeatIntervalSeconds(HEARTBEAT_INTERVAL_SECONDS)
                        .withRecoveryIntervalSeconds(RECOVERY_INTERVAL_SECONDS)));
    RunLeaseService lease = new RunLeaseService(runRepository, Clock.systemUTC(), cfg);
    RunHeartbeatService heartbeat = new RunHeartbeatService(runRepository, Clock.systemUTC(), cfg);
    return new WorkflowWorker(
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
  }

  /**
   * The run survives its owning worker dying mid-step: after the lease expires a second worker
   * re-claims it (ownership transfer fenced by {@code lease_epoch}) within 60s and the run is not
   * lost.
   */
  @Test
  void a_running_run_survives_its_worker_crash_and_is_reclaimed_within_sla() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();

    // 0. Register the tenant — workflow_definitions.tenant_id references it (invariant 1). Bound as
    //    text and cast to uuid so the insert is independent of the driver's UUID parameter binding.
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        tenant.toString(),
        tenant.toString(),
        "ACTIVE");

    // 1. Register the parent definition and activate a single {@code BLOCK} node graph. The block
    //    node is stored directly (the validator set is S05-07's concern, not this fault-injection
    //    test's) and activated by re-checking the pinned checksum and the tenant.
    WorkflowDefinition definition =
        definitionRepository.insert(
            WorkflowDefinition.draft(tenant, "crash-recovery", "crash recovery", "e2e@agentflow"));
    String graphJson =
        "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
            + "{\"id\":\"b\",\"type\":\"BLOCK\",\"config\":{\"result\":\"b-done\"}}],"
            + "\"edges\":[]}";
    String checksum = sha256Hex(graphJson);
    UUID versionId =
        versionRepository
            .create(tenant, definition.id(), 1, graphJson, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);

    // 2. Create a QUEUED run pinned to that version.
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    // 3. A step handler that blocks the owning worker inside the step, until the test releases it.
    //    The entered latch signals handler entry: the kill (step 7) must land strictly inside step
    //    execution, never between the RUNNING commit and the heartbeat scheduling.
    CountDownLatch blockLatch = new CountDownLatch(1);
    CountDownLatch handlerEntered = new CountDownLatch(1);

    // 4. Worker 1 claims and drives the run, then blocks inside step 'b' (its heartbeat keeps the
    //    lease alive while it is blocked). The poll thread captures its outcome: after the
    //    re-claim, its unblocked write is refused (step 12 asserts the refusal).
    UUID worker1 = UUID.randomUUID();
    WorkflowWorker worker1Worker =
        buildWorker(
            worker1, List.<StepHandler>of(new BlockingStepHandler(blockLatch, handlerEntered)));
    AtomicReference<Throwable> worker1Failure = new AtomicReference<>();
    worker1Thread =
        new Thread(
            () -> {
              try {
                worker1Worker.pollOnce(tenant);
              } catch (Throwable failure) {
                worker1Failure.set(failure);
              }
            },
            "crash-test-worker-1");
    worker1Thread.setDaemon(true);
    worker1Thread.start();

    // 5. Crash window: the run is RUNNING, step 'b' is RUNNING (the worker died mid-attempt) and
    //    the handler is demonstrably on the stack — the kill in step 7 lands strictly inside step
    //    execution, never between the RUNNING commit and the heartbeat scheduling.
    awaitCrashWindow(tenant, runId, handlerEntered);
    RunView midRun = runRepository.findRun(tenant, runId).orElseThrow();
    assertThat(midRun.status()).isEqualTo(WorkflowRunState.RUNNING);
    assertThat(stepRepository.findStepStatuses(tenant, runId))
        .anyMatch(r -> "b".equals(r.stepKey()) && r.status() == WorkflowStepState.RUNNING);

    // 6. Snapshot the pre-crash lease: owned by worker 1, epoch 1 (the single claim).
    LeaseSnapshot preCrash = readLease(tenant, runId);
    assertThat(preCrash.owner()).isEqualTo(worker1);
    assertThat(preCrash.epoch()).isEqualTo(1);

    // 7. Kill worker 1: stop its heartbeat scheduler so the lease stops being extended. The poll
    //    thread stays blocked inside the step (the worker is dead; nothing further heartbeats).
    worker1Worker.destroy();

    // 8. Wait for the lease to expire (now that no worker extends it).
    OffsetDateTime leaseUntil = preCrash.leaseUntil();
    awaitLeaseExpired(tenant, runId, leaseUntil);

    // 9. Raise a second worker; its poll re-claims the expired lease (ownership transfer +
    // fencing), reconciles the orphaned step and re-drives the run. The BLOCK node is re-driven by
    // a pre-counted-down latch (the crash window is behind us), so the same handler type works.
    UUID worker2 = UUID.randomUUID();
    WorkflowWorker worker2Worker =
        buildWorker(
            worker2,
            List.<StepHandler>of(
                new BlockingStepHandler(new CountDownLatch(0), new CountDownLatch(0))));
    OffsetDateTime reclaimedAt = pollUntilReclaimed(worker2Worker, tenant, runId, worker2);

    // 10. The fault-injection result: ownership moved to worker 2, the epoch was fenced (bumped),
    //     the lease is renewed by the new owner, and the run is still RUNNING (not lost).
    LeaseSnapshot afterReclaim = readLease(tenant, runId);
    assertThat(afterReclaim.owner())
        .as("ownership transferred to the second worker")
        .isEqualTo(worker2);
    assertThat(afterReclaim.epoch())
        .as("the re-claim fences the epoch (a higher lease_epoch)")
        .isGreaterThan(preCrash.epoch());
    assertThat(afterReclaim.leaseUntil())
        .as("the new owner renewed the lease into the future")
        .isAfter(OffsetDateTime.now(ZoneOffset.UTC));
    assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
        .as("the orphaned step was re-queued and the run re-driven to completion (S16-04)")
        .isEqualTo(WorkflowRunState.SUCCEEDED);

    // 11. Acceptance (S07-15): the re-claim happens within 60s of the lease expiry, and the test
    //     configuration's duration + recovery interval stays within that same 60s SLA.
    long secondsToReclaim = Duration.between(leaseUntil, reclaimedAt).getSeconds();
    assertThat(secondsToReclaim)
        .as("the run resumes within 60 seconds of the lease expiry")
        .isLessThanOrEqualTo(60L);
    assertThat(leaseUntil.isBefore(reclaimedAt))
        .as("the re-claim happens after the lease expired, not before")
        .isTrue();
    assertThat(LEASE_DURATION_SECONDS + RECOVERY_INTERVAL_SECONDS)
        .as("the test-config lease model bounds recovery to <= 60 seconds")
        .isLessThanOrEqualTo(60);
    assertThat(stepRepository.findStepStatuses(tenant, runId))
        .as("the orphaned step was re-driven to success")
        .anyMatch(r -> "b".equals(r.stepKey()) && r.status() == WorkflowStepState.SUCCEEDED);

    // 11b. The steps in-flight at the crash are visible in the attempt history (S07-14 /
    //      S16-04): the killed attempt is recorded as INCOMPLETE and the re-driven attempt as
    //      SUCCEEDED - the history shows what happened, never a fabricated success.
    List<AttemptHistoryRow> history = attemptHistoryRepository.findHistory(tenant, runId);
    assertThat(history)
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "INCOMPLETE"), tuple(2, "SUCCEEDED"));

    // 12. Release the blocked handler and let the dead worker's thread finish cleanly. Its
    //     post-reclaim write is refused, never accepted (invariant 5): the step already moved on
    //     under the new owner, so the stale write hits the terminal-state gate (400) or the epoch
    //     fence (409) - it cannot overwrite the new owner's work.
    blockLatch.countDown();
    try {
      worker1Thread.join(10_000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    assertThat(worker1Failure.get())
        .as("the stale owner's post-reclaim write is refused, never accepted")
        .isInstanceOf(ResponseStatusException.class);
    ResponseStatusException refused = (ResponseStatusException) worker1Failure.get();
    assertThat(refused.getStatusCode())
        .as("the refusal is the terminal-state gate (400) or the epoch fence (409)")
        .isIn(HttpStatus.BAD_REQUEST, HttpStatus.CONFLICT);
  }

  /**
   * The other crash window (S16-04): the resolver committed {@code PENDING -> READY} but the owner
   * died before the {@code READY -> RUNNING} commit — the step is a READY orphan with no attempt
   * started. The re-claiming worker re-queues it to {@code PENDING} (no history row is concluded —
   * no attempt ever began) and re-drives the run to {@code SUCCEEDED}.
   */
  @Test
  void a_ready_orphan_is_requeued_on_re_claim_and_the_run_completes() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID deadOwner = UUID.randomUUID();

    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        tenant.toString(),
        tenant.toString(),
        "ACTIVE");

    WorkflowDefinition definition =
        definitionRepository.insert(
            WorkflowDefinition.draft(
                tenant, "ready-orphan", "ready orphan recovery", "e2e@agentflow"));
    String graphJson =
        "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
            + "{\"id\":\"b\",\"type\":\"NOOP\",\"config\":{}}],"
            + "\"edges\":[]}";
    String checksum = sha256Hex(graphJson);
    UUID versionId =
        versionRepository
            .create(tenant, definition.id(), 1, graphJson, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);

    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    // The persisted crash window: the run is RUNNING under a dead owner (epoch 1, lease expired)
    // and step 'b' is READY — the resolver's commit landed, the READY -> RUNNING commit never did
    // (no attempt_started_at, no attempt-history row).
    stepRepository.createStep(runId, tenant, "b", 1, "e2e@agentflow");
    // The step table carries no tenant_id of its own (isolation flows through the parent run,
    // V3_3_6), so the seed scopes through the same join the repository's own SQL uses.
    jdbc.update(
        "UPDATE workflow_step_runs s SET status = 'READY'"
            + " FROM workflow_runs r"
            + " WHERE s.run_id = r.id AND r.tenant_id = ? AND s.run_id = ? AND s.step_key = ?",
        tenant,
        runId,
        "b");
    jdbc.update(
        "UPDATE workflow_runs SET status = 'RUNNING', lease_owner = (?::uuid), lease_epoch = 1,"
            + " lease_until = ? WHERE id = ? AND tenant_id = ?",
        deadOwner.toString(),
        OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30),
        runId,
        tenant);

    // A fresh worker re-claims: the reconciliation re-queues the READY orphan and drives the run
    // to success.
    UUID worker = UUID.randomUUID();
    WorkflowWorker workerWorker =
        buildWorker(worker, List.<StepHandler>of(new DeterministicStepHandler()));
    OffsetDateTime reclaimedAt = pollUntilReclaimed(workerWorker, tenant, runId, worker);

    assertThat(readLease(tenant, runId).owner()).isEqualTo(worker);
    assertThat(readLease(tenant, runId).epoch())
        .as("the re-claim fenced the epoch")
        .isGreaterThan(1);
    assertThat(reclaimedAt).as("the re-claim was observed").isNotNull();
    assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
        .as("the READY orphan was re-queued and the run re-driven to completion (S16-04)")
        .isEqualTo(WorkflowRunState.SUCCEEDED);
    assertThat(stepRepository.findStepStatuses(tenant, runId))
        .anyMatch(r -> "b".equals(r.stepKey()) && r.status() == WorkflowStepState.SUCCEEDED);
    // A READY orphan never started an attempt: exactly one history row, concluded SUCCEEDED — no
    // INCOMPLETE row exists for an attempt that never began.
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "SUCCEEDED"));
  }

  /**
   * The reconciliation fence and its idempotency against real SQL (S16-04, invariants 1 and 5): a
   * stale epoch holder cannot reconcile (its write is refused), only the current lease holder
   * re-queues the orphan, a duplicate reconcile is a no-op that leaves the history intact, and a
   * foreign tenant cannot even see the step.
   */
  @Test
  void only_the_current_lease_holder_reconciles_and_a_duplicate_reconcile_is_a_noop() {
    UUID tenant = UUID.randomUUID();
    UUID otherTenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    UUID deadOwner = UUID.randomUUID();

    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        tenant.toString(),
        tenant.toString(),
        "ACTIVE");
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        otherTenant.toString(),
        otherTenant.toString(),
        "ACTIVE");

    WorkflowDefinition definition =
        definitionRepository.insert(
            WorkflowDefinition.draft(
                tenant, "reconcile-fence", "reconcile fencing", "e2e@agentflow"));
    String graphJson =
        "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
            + "{\"id\":\"b\",\"type\":\"NOOP\",\"config\":{}}],"
            + "\"edges\":[]}";
    String checksum = sha256Hex(graphJson);
    UUID versionId =
        versionRepository
            .create(tenant, definition.id(), 1, graphJson, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);

    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    // The persisted crash window: the run is RUNNING under a dead owner (epoch 1), step 'b' is
    // RUNNING with its crash marker set, and its killed attempt is open in the history. The
    // step's fence is epoch 2 — a re-claim happened; the stale owner still passes epoch 1.
    stepRepository.createStep(runId, tenant, "b", 1, "e2e@agentflow");
    // The step table carries no tenant_id of its own (isolation flows through the parent run,
    // V3_3_6), so the seed scopes through the same join the repository's own SQL uses.
    jdbc.update(
        "UPDATE workflow_step_runs s SET status = 'RUNNING', lease_epoch = 2,"
            + " attempt_started_at = now()"
            + " FROM workflow_runs r"
            + " WHERE s.run_id = r.id AND r.tenant_id = ? AND s.run_id = ? AND s.step_key = ?",
        tenant,
        runId,
        "b");
    jdbc.update(
        "UPDATE workflow_runs SET status = 'RUNNING', lease_owner = (?::uuid), lease_epoch = 1,"
            + " lease_until = ? WHERE id = ? AND tenant_id = ?",
        deadOwner.toString(),
        OffsetDateTime.now(ZoneOffset.UTC).minusSeconds(30),
        runId,
        tenant);
    attemptHistoryRepository.beginAttempt(tenant, runId, "b", "worker-1");

    // 1. The stale owner's ordinary write is refused by the epoch fence (invariant 5).
    ResponseStatusException staleWrite =
        catchStatus(
            () ->
                transitionService.transitionStep(
                    tenant,
                    runId,
                    "b",
                    WorkflowStepState.SUCCEEDED,
                    "step.succeeded",
                    "stale-worker",
                    1));
    assertThat(staleWrite.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

    // 2. The stale owner cannot reconcile either: refused before any write — the orphan and the
    //    open attempt are untouched.
    ResponseStatusException staleReconcile =
        catchStatus(
            () -> transitionService.reconcileOrphanedStep(tenant, runId, "b", "stale-worker", 1));
    assertThat(staleReconcile.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(stepRepository.findStepStatuses(tenant, runId))
        .as("the refused reconcile left the orphan untouched")
        .anyMatch(r -> "b".equals(r.stepKey()) && r.status() == WorkflowStepState.RUNNING);
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the refused reconcile left the killed attempt open")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, null));

    // 3. The current lease holder reconciles: the orphan is re-queued and the killed attempt is
    //    closed as INCOMPLETE.
    boolean requeued =
        transitionService.reconcileOrphanedStep(tenant, runId, "b", "agentflow-worker", 2);
    assertThat(requeued).isTrue();
    assertThat(stepRepository.findStepStatuses(tenant, runId))
        .anyMatch(r -> "b".equals(r.stepKey()) && r.status() == WorkflowStepState.PENDING);
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "INCOMPLETE"));

    // 4. A duplicate reconcile is a no-op: the step is PENDING again and the history is unchanged.
    boolean duplicate =
        transitionService.reconcileOrphanedStep(tenant, runId, "b", "agentflow-worker", 2);
    assertThat(duplicate).isFalse();
    assertThat(attemptHistoryRepository.findHistory(tenant, runId))
        .as("the duplicate reconcile changed nothing")
        .extracting(AttemptHistoryRow::attempt, AttemptHistoryRow::outcome)
        .containsExactly(tuple(1, "INCOMPLETE"));

    // 5. A foreign tenant cannot even see the step (invariant 1): indistinguishable from missing.
    ResponseStatusException foreign =
        catchStatus(
            () ->
                transitionService.reconcileOrphanedStep(
                    otherTenant, runId, "b", "agentflow-worker", 2));
    assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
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

  /**
   * Blocks the worker inside a {@code BLOCK} step until {@code blockLatch} is counted down, then
   * completes the step successfully. Registered on the worker's {@link StepHandler} list by node
   * type, exactly as the per-module handlers are picked up at runtime (the runtime SPI).
   */
  private static final class BlockingStepHandler implements StepHandler {

    private static final String NODE_TYPE = "BLOCK";

    private final CountDownLatch blockLatch;
    private final CountDownLatch entered;

    BlockingStepHandler(CountDownLatch blockLatch, CountDownLatch entered) {
      this.blockLatch = blockLatch;
      this.entered = entered;
    }

    @Override
    public boolean supports(String nodeType) {
      return NODE_TYPE.equals(nodeType);
    }

    @Override
    public StepResult handle(StepExecutionContext context) {
      // Signal handler entry before blocking: the worker schedules its lease heartbeat right before
      // invoking the handler, so an entered handler proves the heartbeat was scheduled on a live
      // scheduler — the test's kill (destroy) can then land deterministically inside step execution
      // instead of racing the heartbeat scheduling.
      entered.countDown();
      try {
        blockLatch.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return StepResult.succeeded("block-done:" + context.stepKey());
    }
  }

  /** A tenant-scoped snapshot of the run's lease ownership, epoch and expiry (S07-03 / ADR-011). */
  private record LeaseSnapshot(UUID owner, int epoch, OffsetDateTime leaseUntil) {}

  /**
   * Waits until the run is {@code RUNNING}, the {@code b} step is {@code RUNNING} and the step
   * handler is on the stack (the crash window the kill must leave behind), or fails.
   */
  private static void awaitCrashWindow(UUID tenant, UUID runId, CountDownLatch handlerEntered) {
    long deadline = System.currentTimeMillis() + 20_000;
    while (System.currentTimeMillis() < deadline) {
      RunView view = runRepository.findRun(tenant, runId).orElseThrow();
      if (view.status() == WorkflowRunState.RUNNING
          && stepRepository.findStepStatuses(tenant, runId).stream()
              .anyMatch(r -> "b".equals(r.stepKey()) && r.status() == WorkflowStepState.RUNNING)
          && handlerEntered.getCount() == 0) {
        return;
      }
      sleepMs(50L);
    }
    assertThat(stepRepository.findStepStatuses(tenant, runId))
        .as("the run must reach RUNNING with step 'b' executing (the crash window)")
        .anyMatch(r -> "b".equals(r.stepKey()) && r.status() == WorkflowStepState.RUNNING);
    assertThat(handlerEntered.getCount())
        .as("the step handler must be on the stack (the kill lands inside step execution)")
        .isZero();
  }

  /**
   * Waits until the run's {@code lease_until} is in the past (the killed worker stopped
   * heartbeating), or fails.
   */
  private static void awaitLeaseExpired(UUID tenant, UUID runId, OffsetDateTime leaseUntil) {
    long deadline = System.currentTimeMillis() + 30_000;
    while (System.currentTimeMillis() < deadline) {
      OffsetDateTime until = readLease(tenant, runId).leaseUntil();
      if (until != null && until.isBefore(OffsetDateTime.now(ZoneOffset.UTC))) {
        return;
      }
      sleepMs(50L);
    }
    assertThat(leaseUntil)
        .as("the lease must expire after the owning worker is killed")
        .isBefore(OffsetDateTime.now(ZoneOffset.UTC));
  }

  /**
   * Raises {@code worker} by polling until it owns the run (a successful fenced re-claim), or
   * fails. Returns the instant the re-claim was observed.
   */
  private static OffsetDateTime pollUntilReclaimed(
      WorkflowWorker worker, UUID tenant, UUID runId, UUID workerId) {
    long deadline = System.currentTimeMillis() + 30_000;
    OffsetDateTime reclaimedAt = null;
    while (System.currentTimeMillis() < deadline) {
      worker.pollOnce(tenant);
      if (workerId.equals(readLease(tenant, runId).owner())) {
        reclaimedAt = OffsetDateTime.now(ZoneOffset.UTC);
        return reclaimedAt;
      }
      sleepMs(100L);
    }
    assertThat(readLease(tenant, runId).owner())
        .as("a second worker must re-claim the run after the lease expires")
        .isEqualTo(workerId);
    return OffsetDateTime.now(ZoneOffset.UTC);
  }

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

  private static void sleepMs(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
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
