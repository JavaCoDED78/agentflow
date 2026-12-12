package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.application.WorkflowEventService;
import com.example.agentflow.messaging.persistence.OutboxEventRepository;
import com.example.agentflow.messaging.persistence.WorkflowEventRepository;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import com.example.agentflow.workflowdefinition.persistence.WorkflowDefinitionRepository;
import com.example.agentflow.workflowdefinition.persistence.WorkflowVersionRepository;
import com.example.agentflow.workflowexecution.domain.ApprovalStatus;
import com.example.agentflow.workflowexecution.domain.ConflictException;
import com.example.agentflow.workflowexecution.domain.StepExecutionContext;
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.StepResult;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import com.example.agentflow.workflowexecution.persistence.ApprovalRepository;
import com.example.agentflow.workflowexecution.persistence.ApprovalRow;
import com.example.agentflow.workflowexecution.persistence.StepStatusRow;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import com.example.agentflow.workflowexecution.worker.ApprovalExpiryScheduler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
 * The full S11 approval lifecycle on real PostgreSQL (S16-03 acceptance): a run pauses at a {@code
 * HUMAN_APPROVAL} gate, a human decision resumes or refuses it, the deadline sweep expires a stale
 * approval, and an expired approval can no longer be decided. Every scenario drives a real {@link
 * WorkflowWorker} and the real {@link ApprovalService} against the project migrations — no mocked
 * repositories, no H2 (invariant: integration tests use Testcontainers on the same images as
 * Compose/CI).
 *
 * <p>This is a <strong>controlled standalone</strong> test in the same style as {@link
 * WorkflowWorkerCrashRecoveryIT} and {@link WorkflowWorkerEndToEndIT}: one Testcontainers
 * PostgreSQL, the migrations applied, and the handful of beans the lifecycle touches wired against
 * real SQL. No Kafka, Keycloak or Spring context is booted; publication is outbox-only
 * (at-least-once, ADR-003), so the outbox <em>row</em> is the assertion, not a delivery.
 *
 * <h2>The scenarios</h2>
 *
 * <ol>
 *   <li><b>approve-resumes</b> — the decision edge moves the run to {@code RUNNING}, completes the
 *       gated step, and the next poll executes the gated continuation (side effect runs only after
 *       a correct approval).
 *   <li><b>reject-fails</b> — the run and the gated step move to {@code FAILED} and the
 *       continuation is never invoked.
 *   <li><b>sweep-expires</b> — a {@code PENDING} approval whose deadline has passed is failed by
 *       the expiry sweep under the system actor; the approvals row carries no human decision.
 *   <li><b>decide-after-expiry</b> — once the row is {@code EXPIRED}, a human decision is a
 *       conflict: the service refuses with 409 and the guarded write touches zero rows.
 * </ol>
 *
 * <p>The graph is two nodes ({@code gate} &rarr; {@code notify}); the {@code notify} node's handler
 * records every invocation, which is how "the gated continuation executed / never executed" is
 * observed. Time-dependent assertions run on a fixed {@link Clock} (invariant 10): decisions stamp
 * the exact fixed instant, and the seeded stale deadline is strictly before the sweep cutoff
 * derived from that same clock.
 *
 * @see ApprovalDecisionWriteIT the repository-level guarded-write precedent (raw-SQL seeding)
 * @see WorkflowWorkerCrashRecoveryIT the worker-driving precedent
 */
class ApprovalLifecycleIT {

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
  private static RunStateMachineService transitionService;
  private static CheckpointAdapter checkpointAdapter;
  private static WorkflowVersionService versionService;
  private static ApprovalRepository approvalRepository;
  private static OutboxService outboxService;
  private static ApprovalService approvalService;

  /**
   * The fixed decision instant (invariant 10): every decision stamped through the wired clock lands
   * on this exact second, so {@code decision_at} round-trips through TIMESTAMPTZ without
   * microsecond drift. The stale-deadline seed sits strictly before it.
   */
  private static final OffsetDateTime DECISION_INSTANT =
      OffsetDateTime.of(2026, 12, 12, 12, 0, 0, 0, ZoneOffset.UTC);

  private static final Clock DECISION_CLOCK =
      Clock.fixed(DECISION_INSTANT.toInstant(), ZoneOffset.UTC);

  /** The seeded stale deadline: strictly before the fixed clock's sweep cutoff. */
  private static final OffsetDateTime PAST_EXPIRY =
      OffsetDateTime.of(2026, 12, 12, 11, 0, 0, 0, ZoneOffset.UTC);

  /**
   * The two-node lifecycle graph: the approval gate, then the gated continuation. The gate carries
   * an {@code action} summary and no {@code expirySeconds} (the production pause writes a NULL
   * expiry; the sweep scenarios seed a past deadline directly, the {@link
   * com.example.agentflow.workflowexecution.persistence.ApprovalDecisionWriteIT} precedent).
   */
  private static final String LIFECYCLE_GRAPH_JSON =
      "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
          + "{\"id\":\"gate\",\"type\":\"HUMAN_APPROVAL\",\"config\":{\"action\":\"send-report\"}},"
          + "{\"id\":\"notify\",\"type\":\"NOOP\",\"config\":{}}],"
          + "\"edges\":[{\"from\":\"gate\",\"to\":\"notify\"}]}";

  private static final String RESUMED_TOPIC = "agentflow.workflow.run-resumed.v1";
  private static final String REJECTED_TOPIC = "agentflow.workflow.run-rejected.v1";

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

    properties = AgentFlowProperties.defaults("agentflow-app");

    jdbc = new JdbcTemplate(dataSource());

    WorkflowDefinitionRepository definitionRepo = new WorkflowDefinitionRepository(jdbc);
    WorkflowVersionRepository versionRepo = new WorkflowVersionRepository(jdbc);
    WorkflowRunRepository runRepo = new WorkflowRunRepository(jdbc);
    WorkflowStepRunRepository stepRepo = new WorkflowStepRunRepository(jdbc);
    WorkflowEventRepository eventRepo = new WorkflowEventRepository(jdbc);
    AuditRepository auditRepo = new AuditRepository(jdbc);
    OutboxEventRepository outboxRepo = new OutboxEventRepository(jdbc);

    definitionRepository = definitionRepo;
    versionRepository = versionRepo;
    runRepository = runRepo;
    stepRepository = stepRepo;

    AuditService auditService = new AuditService(auditRepo);
    WorkflowEventService eventService = new WorkflowEventService(eventRepo);
    versionService =
        new WorkflowVersionService(definitionRepo, versionRepo, auditService, properties);

    transitionService = new RunStateMachineService(runRepo, stepRepo, null, eventService, null);
    checkpointAdapter = new CheckpointAdapter(stepRepo, properties);
    approvalRepository = new ApprovalRepository(jdbc);
    outboxService = new OutboxService(outboxRepo);

    // The decision service on the fixed clock: decisions, the atomic audit append and the outbox
    // refusal/continuation events all commit in the service's transaction.
    approvalService =
        new ApprovalService(
            approvalRepository,
            stepRepository,
            runRepository,
            versionService,
            auditService,
            transitionService,
            outboxService,
            DECISION_CLOCK);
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
   * Builds a worker wired to the shared real beans — including the approval repository the pause
   * writes through (the crash-recovery precedent passes {@code null} because its graphs carry no
   * gate). The handler list is supplied per call so each test controls its own recording handler.
   */
  private static WorkflowWorker buildWorker(List<StepHandler> handlers) {
    AgentFlowProperties cfg = AgentFlowProperties.defaults("agentflow-app");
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
        approvalRepository,
        handlers,
        cfg);
  }

  /**
   * Seeds a tenant, the two-node lifecycle graph and a {@code QUEUED} run pinned to it. Every
   * scenario owns its own tenant/run so the rows never collide (invariant 1: every read below is
   * tenant-scoped).
   */
  private static Seeded seedApprovalGraph(String definitionName) {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();

    // Register the tenant — workflow_definitions.tenant_id references it (invariant 1). Bound as
    // text and cast to uuid so the insert is independent of the driver's UUID parameter binding.
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        tenant.toString(),
        tenant.toString(),
        "ACTIVE");

    WorkflowDefinition definition =
        definitionRepository.insert(
            WorkflowDefinition.draft(
                tenant, definitionName, "approval lifecycle", "e2e@agentflow"));
    String checksum = sha256Hex(LIFECYCLE_GRAPH_JSON);
    UUID versionId =
        versionRepository
            .create(tenant, definition.id(), 1, LIFECYCLE_GRAPH_JSON, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);

    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");
    return new Seeded(tenant, runId);
  }

  /**
   * Drives one worker poll and asserts the run paused at the gate: the run and the gated step are
   * {@code WAITING_FOR_APPROVAL}, the continuation step is {@code PENDING}, a {@code PENDING}
   * approval with no expiry exists, and the gated handler has not been invoked. Returns the
   * approval id.
   */
  private static UUID driveToPause(Seeded seeded, RecordingStepHandler notifyHandler) {
    WorkflowWorker worker = buildWorker(List.of(notifyHandler));
    try {
      assertThat(worker.pollOnce(seeded.tenant()))
          .as("the first poll claims and drives the run to the gate")
          .isEqualTo(1);
    } finally {
      worker.destroy();
    }

    assertThat(runState(seeded)).isEqualTo(WorkflowRunState.WAITING_FOR_APPROVAL);
    assertThat(stepState(seeded, "gate")).isEqualTo(WorkflowStepState.WAITING_FOR_APPROVAL);
    assertThat(stepState(seeded, "notify")).isEqualTo(WorkflowStepState.PENDING);
    assertThat(notifyHandler.invocations()).as("the gate never reaches a StepHandler").isZero();

    UUID approvalId = pendingApprovalId(seeded);
    ApprovalRow row = approvalRow(seeded, approvalId);
    assertThat(row.status()).isEqualTo(ApprovalStatus.PENDING.name());
    assertThat(row.expiry())
        .as("the graph carries no expirySeconds, so the production pause writes no expiry")
        .isNull();
    return approvalId;
  }

  /**
   * The approve half of the lifecycle: the decision resumes the run, the gated step completes, the
   * next poll executes the gated continuation, and the decision is audited and published through
   * the outbox (S16-03 acceptance: the side effect runs only after a correct approval).
   */
  @Test
  void approve_resumes_the_run_and_executes_the_gated_continuation() {
    Seeded seeded = seedApprovalGraph("lifecycle-approve");
    RecordingStepHandler notifyHandler = new RecordingStepHandler();

    // 1. Drive the worker to the pause.
    UUID approvalId = driveToPause(seeded, notifyHandler);

    // 2. Approve through the application service — the decision actor is the human approver.
    ApprovalDecisionDto decision =
        approvalService.approve(
            seeded.tenant(),
            "approver@acme.example",
            seeded.runId(),
            approvalId,
            "approved in the lifecycle IT",
            null,
            null);
    assertThat(decision.status()).isEqualTo(ApprovalStatus.APPROVED);
    assertThat(decision.decisionActor()).isEqualTo("approver@acme.example");

    // 3. The decision edge moved the run to RUNNING and completed the gated step; the continuation
    //    has not executed yet (the worker has not polled again).
    assertThat(runState(seeded)).isEqualTo(WorkflowRunState.RUNNING);
    assertThat(stepState(seeded, "gate")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(notifyHandler.invocations()).isZero();

    // 4. The approvals row carries the decision; one APPROVE audit row; one resumed outbox row.
    ApprovalRow row = approvalRow(seeded, approvalId);
    assertThat(row.status()).isEqualTo(ApprovalStatus.APPROVED.name());
    assertThat(row.decisionActor()).isEqualTo("approver@acme.example");
    assertThat(row.decisionAt()).isEqualTo(DECISION_INSTANT);

    List<AuditRowRead> approveAudit = auditRows(seeded.tenant(), "APPROVE");
    assertThat(approveAudit).hasSize(1);
    assertThat(approveAudit.getFirst().actorSubject()).isEqualTo("approver@acme.example");
    assertThat(approveAudit.getFirst().resourceType()).isEqualTo("APPROVAL");
    assertThat(approveAudit.getFirst().resourceId()).isEqualTo(approvalId);

    List<OutboxRowRead> resumed = outboxRows(seeded.tenant(), seeded.runId(), RESUMED_TOPIC);
    assertThat(resumed).hasSize(1);
    assertThat(resumed.getFirst().payload())
        .contains(seeded.runId().toString())
        .contains(approvalId.toString());
    assertThat(resumed.getFirst().status()).isEqualTo("PENDING");
    assertThat(outboxRows(seeded.tenant(), seeded.runId(), REJECTED_TOPIC)).isEmpty();

    // 5. The next poll executes the gated continuation: the handler runs once, the step and the
    //    run succeed.
    WorkflowWorker worker = buildWorker(List.of(notifyHandler));
    try {
      assertThat(worker.pollOnce(seeded.tenant()))
          .as("the resumed run is claimable and driven to completion")
          .isEqualTo(1);
    } finally {
      worker.destroy();
    }
    assertThat(notifyHandler.invocations()).isEqualTo(1);
    assertThat(stepState(seeded, "notify")).isEqualTo(WorkflowStepState.SUCCEEDED);
    assertThat(runState(seeded)).isEqualTo(WorkflowRunState.SUCCEEDED);
  }

  /**
   * The reject half: the run and the gated step move to {@code FAILED}, the gated continuation is
   * never invoked (the acceptance: a rejected request never launches a side effect), and the
   * refusal — not a continuation — is audited and published.
   */
  @Test
  void reject_fails_the_run_without_executing_the_gated_continuation() {
    Seeded seeded = seedApprovalGraph("lifecycle-reject");
    RecordingStepHandler notifyHandler = new RecordingStepHandler();
    UUID approvalId = driveToPause(seeded, notifyHandler);

    ApprovalDecisionDto decision =
        approvalService.reject(
            seeded.tenant(),
            "rejector@acme.example",
            seeded.runId(),
            approvalId,
            "the side effect is not wanted",
            null,
            null);
    assertThat(decision.status()).isEqualTo(ApprovalStatus.REJECTED);
    assertThat(decision.decisionActor()).isEqualTo("rejector@acme.example");

    // 1. The run and the gated step are FAILED; the continuation never executed.
    assertThat(runState(seeded)).isEqualTo(WorkflowRunState.FAILED);
    assertThat(stepState(seeded, "gate")).isEqualTo(WorkflowStepState.FAILED);
    assertThat(notifyHandler.invocations()).isZero();

    // 2. The approvals row carries the human decision.
    ApprovalRow row = approvalRow(seeded, approvalId);
    assertThat(row.status()).isEqualTo(ApprovalStatus.REJECTED.name());
    assertThat(row.decisionActor()).isEqualTo("rejector@acme.example");

    // 3. One REJECT audit row; one refused outbox row with cause REJECTED — never a resume.
    List<AuditRowRead> rejectAudit = auditRows(seeded.tenant(), "REJECT");
    assertThat(rejectAudit).hasSize(1);
    assertThat(rejectAudit.getFirst().actorSubject()).isEqualTo("rejector@acme.example");
    assertThat(rejectAudit.getFirst().resourceId()).isEqualTo(approvalId);

    List<OutboxRowRead> rejected = outboxRows(seeded.tenant(), seeded.runId(), REJECTED_TOPIC);
    assertThat(rejected).hasSize(1);
    assertThat(rejected.getFirst().payload()).contains("\"cause\":\"REJECTED\"");
    assertThat(outboxRows(seeded.tenant(), seeded.runId(), RESUMED_TOPIC)).isEmpty();

    // 4. A later poll cannot resurrect the run: FAILED is not claimable, and the continuation
    //    stays unexecuted.
    WorkflowWorker worker = buildWorker(List.of(notifyHandler));
    try {
      assertThat(worker.pollOnce(seeded.tenant())).isZero();
    } finally {
      worker.destroy();
    }
    assertThat(notifyHandler.invocations()).isZero();
    assertThat(runState(seeded)).isEqualTo(WorkflowRunState.FAILED);
  }

  /**
   * The deadline sweep: a {@code PENDING} approval whose expiry has passed is expired by the
   * scheduler's pass on the fixed clock — the run fails with cause {@code EXPIRED}, the audit row
   * carries the system actor (no human decided), and the approvals row keeps no decision actor.
   */
  @Test
  void the_sweep_fails_a_stale_approval_and_records_the_expire_audit() {
    Seeded seeded = seedApprovalGraph("lifecycle-expiry");
    RecordingStepHandler notifyHandler = new RecordingStepHandler();
    UUID approvalId = driveToPause(seeded, notifyHandler);

    // Seed the stale deadline (the ApprovalDecisionWriteIT precedent — the production write path
    // only populates expiry for graphs carrying expirySeconds; the sweep observes a deadline
    // already passed without sleeping on one). Tenant-scoped and status-guarded.
    int pushed =
        jdbc.update(
            "UPDATE approvals SET expiry = ? "
                + "WHERE tenant_id = ? AND run_id = ? AND status = 'PENDING'",
            PAST_EXPIRY,
            seeded.tenant(),
            seeded.runId());
    assertThat(pushed).isEqualTo(1);

    // Run the sweep entry point — the scheduler's pass, on the fixed decision clock.
    ApprovalExpiryScheduler scheduler =
        new ApprovalExpiryScheduler(
            approvalRepository,
            runRepository,
            approvalService,
            properties,
            DECISION_CLOCK,
            new SimpleMeterRegistry());
    assertThat(scheduler.expirePass()).isEqualTo(1);

    // 1. The run and the gated step are FAILED (cause EXPIRED on the refusal event).
    assertThat(runState(seeded)).isEqualTo(WorkflowRunState.FAILED);
    assertThat(stepState(seeded, "gate")).isEqualTo(WorkflowStepState.FAILED);
    assertThat(notifyHandler.invocations()).isZero();

    // 2. The approvals row is EXPIRED: no human decision actor, only decision_at marks the
    //    observed deadline (the fixed clock's instant).
    ApprovalRow row = approvalRow(seeded, approvalId);
    assertThat(row.status()).isEqualTo(ApprovalStatus.EXPIRED.name());
    assertThat(row.decisionActor())
        .as("an expiry is a system decision, never a human one")
        .isNull();
    assertThat(row.decisionAt()).isEqualTo(DECISION_INSTANT);

    // 3. One EXPIRE audit row under the system actor (S07-18: the sweep runs under the stable
    //    worker service identity, not a per-scheduler actor).
    List<AuditRowRead> expireAudit = auditRows(seeded.tenant(), "EXPIRE");
    assertThat(expireAudit).hasSize(1);
    assertThat(expireAudit.getFirst().actorSubject()).isEqualTo(ApprovalService.EXPIRY_ACTOR);
    assertThat(expireAudit.getFirst().resourceId()).isEqualTo(approvalId);
    assertThat(expireAudit.getFirst().metadataRedacted()).contains("step=gate");

    // 4. One refused outbox row with cause EXPIRED — never a resume.
    List<OutboxRowRead> rejected = outboxRows(seeded.tenant(), seeded.runId(), REJECTED_TOPIC);
    assertThat(rejected).hasSize(1);
    assertThat(rejected.getFirst().payload()).contains("\"cause\":\"EXPIRED\"");
    assertThat(outboxRows(seeded.tenant(), seeded.runId(), RESUMED_TOPIC)).isEmpty();
  }

  /**
   * Once the sweep has expired the row, a human decision is a conflict: the service refuses with
   * 409 before any write, the guarded repository writes touch zero rows on the {@code EXPIRED} row,
   * and no state moves.
   */
  @Test
  void an_expired_approval_cannot_be_decided() {
    Seeded seeded = seedApprovalGraph("lifecycle-late-decision");
    RecordingStepHandler notifyHandler = new RecordingStepHandler();
    UUID approvalId = driveToPause(seeded, notifyHandler);

    // Expire the row through the sweep (the same stale-deadline seed as the scenario above).
    int pushed =
        jdbc.update(
            "UPDATE approvals SET expiry = ? "
                + "WHERE tenant_id = ? AND run_id = ? AND status = 'PENDING'",
            PAST_EXPIRY,
            seeded.tenant(),
            seeded.runId());
    assertThat(pushed).isEqualTo(1);
    ApprovalExpiryScheduler scheduler =
        new ApprovalExpiryScheduler(
            approvalRepository,
            runRepository,
            approvalService,
            properties,
            DECISION_CLOCK,
            new SimpleMeterRegistry());
    assertThat(scheduler.expirePass()).isEqualTo(1);
    int versionAfterExpiry = approvalRow(seeded, approvalId).version();

    // 1. A human approve after the expiry is a conflict at the service level (409): the row is no
    //    longer PENDING, so the decision is refused before any write.
    assertThatThrownBy(
            () ->
                approvalService.approve(
                    seeded.tenant(),
                    "late@acme.example",
                    seeded.runId(),
                    approvalId,
                    "too late",
                    null,
                    null))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e ->
                assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT));
    assertThatThrownBy(
            () ->
                approvalService.reject(
                    seeded.tenant(),
                    "late@acme.example",
                    seeded.runId(),
                    approvalId,
                    "too late",
                    null,
                    null))
        .isInstanceOf(ResponseStatusException.class)
        .satisfies(
            e ->
                assertThat(((ResponseStatusException) e).getStatusCode())
                    .isEqualTo(HttpStatus.CONFLICT));

    // 2. The guarded writes themselves touch zero rows on the EXPIRED row: the conditional UPDATE
    //    is guarded on status = 'PENDING' and the observed version (the guarded-write precedent).
    assertThatThrownBy(
            () ->
                approvalRepository.recordApprove(
                    seeded.tenant(),
                    seeded.runId(),
                    approvalId,
                    "late@acme.example",
                    DECISION_INSTANT,
                    null,
                    null,
                    null,
                    versionAfterExpiry))
        .isInstanceOf(ConflictException.class);
    assertThatThrownBy(
            () ->
                approvalRepository.recordReject(
                    seeded.tenant(),
                    seeded.runId(),
                    approvalId,
                    "late@acme.example",
                    DECISION_INSTANT,
                    null,
                    null,
                    null,
                    versionAfterExpiry))
        .isInstanceOf(ConflictException.class);

    // 3. No state moved: the row is still EXPIRED with no human actor and the same version, the
    //    run and the gated step are still FAILED, the audit still carries exactly one EXPIRE row
    //    (no human APPROVE/REJECT audit), the refusal outbox row is unchanged, and the
    //    continuation never executed.
    ApprovalRow row = approvalRow(seeded, approvalId);
    assertThat(row.status()).isEqualTo(ApprovalStatus.EXPIRED.name());
    assertThat(row.decisionActor()).isNull();
    assertThat(row.version()).isEqualTo(versionAfterExpiry);
    assertThat(runState(seeded)).isEqualTo(WorkflowRunState.FAILED);
    assertThat(stepState(seeded, "gate")).isEqualTo(WorkflowStepState.FAILED);
    assertThat(auditRows(seeded.tenant(), "EXPIRE")).hasSize(1);
    assertThat(auditRows(seeded.tenant(), "APPROVE")).isEmpty();
    assertThat(auditRows(seeded.tenant(), "REJECT")).isEmpty();
    assertThat(outboxRows(seeded.tenant(), seeded.runId(), REJECTED_TOPIC)).hasSize(1);
    assertThat(notifyHandler.invocations()).isZero();
  }

  /** The ids one seeded lifecycle scenario owns. */
  private record Seeded(UUID tenant, UUID runId) {}

  /** One read of an {@code audit_events} row (observation; the table is append-only). */
  private record AuditRowRead(
      String actorSubject, String resourceType, UUID resourceId, String metadataRedacted) {}

  /** One read of an {@code outbox_events} row (observation; publication is ADR-003's job). */
  private record OutboxRowRead(String payload, String status) {}

  /**
   * A {@code NOOP} handler that records every invocation — the gated continuation's observable side
   * effect. A correct approval authorizes it; reject and expiry must prevent it.
   */
  private static final class RecordingStepHandler implements StepHandler {

    private static final String NODE_TYPE = "NOOP";

    private final AtomicInteger invocations = new AtomicInteger();

    @Override
    public boolean supports(String nodeType) {
      return NODE_TYPE.equals(nodeType);
    }

    @Override
    public StepResult handle(StepExecutionContext context) {
      invocations.incrementAndGet();
      return StepResult.succeeded("notify-done:" + context.stepKey());
    }

    int invocations() {
      return invocations.get();
    }
  }

  /** The run's current state (tenant-scoped read). */
  private static WorkflowRunState runState(Seeded seeded) {
    return runRepository.findRun(seeded.tenant(), seeded.runId()).orElseThrow().status();
  }

  /** One step's current state (tenant-scoped read). */
  private static WorkflowStepState stepState(Seeded seeded, String stepKey) {
    return stepRepository.findStepStatuses(seeded.tenant(), seeded.runId()).stream()
        .filter(r -> r.stepKey().equals(stepKey))
        .map(StepStatusRow::status)
        .findFirst()
        .orElseThrow(() -> new IllegalStateException("no step row for '" + stepKey + "'"));
  }

  /** The run's single {@code PENDING} approval id (tenant-scoped read). */
  private static UUID pendingApprovalId(Seeded seeded) {
    return jdbc.queryForObject(
        "SELECT id FROM approvals WHERE tenant_id = ? AND run_id = ? AND status = 'PENDING'",
        (rs, rowNum) -> (UUID) rs.getObject("id"),
        seeded.tenant(),
        seeded.runId());
  }

  /** The approvals row (tenant-scoped read through the repository). */
  private static ApprovalRow approvalRow(Seeded seeded, UUID approvalId) {
    return approvalRepository.find(seeded.tenant(), seeded.runId(), approvalId).orElseThrow();
  }

  /** Reads the tenant-scoped audit rows for one action, oldest first (observation). */
  private static List<AuditRowRead> auditRows(UUID tenant, String action) {
    return jdbc.query(
        "SELECT actor_subject, resource_type, resource_id, metadata_redacted "
            + "FROM audit_events WHERE tenant_id = ? AND action = ? ORDER BY created_at",
        (rs, rowNum) ->
            new AuditRowRead(
                rs.getString("actor_subject"),
                rs.getString("resource_type"),
                (UUID) rs.getObject("resource_id"),
                rs.getString("metadata_redacted")),
        tenant,
        action);
  }

  /**
   * Reads the tenant-scoped outbox rows for one topic on this run, oldest first (observation; the
   * publisher's delivery is at-least-once, ADR-003 — the row itself is the assertion).
   */
  private static List<OutboxRowRead> outboxRows(UUID tenant, UUID runId, String topic) {
    return jdbc.query(
        "SELECT payload, status FROM outbox_events "
            + "WHERE tenant_id = ? AND aggregate_id = ? AND topic = ? ORDER BY created_at",
        (rs, rowNum) -> new OutboxRowRead(rs.getString("payload"), rs.getString("status")),
        tenant,
        runId,
        topic);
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
