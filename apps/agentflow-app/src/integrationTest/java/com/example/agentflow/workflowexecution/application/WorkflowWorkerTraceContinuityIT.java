package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;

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
import com.example.agentflow.workflowexecution.domain.StepHandler;
import com.example.agentflow.workflowexecution.domain.WorkflowRunState;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * S16-21 single-trace continuity over real PostgreSQL: the run's persisted {@code
 * request_traceparent} (migration {@code V3_3_34}) round-trips through the repository write / read
 * path, the create-run service stores the effective traceparent (the incoming header, else the
 * fold-in) on BOTH the run row and the run-requested event, and the worker restores it as the
 * parent of its step spans — one run yields ONE trace.
 *
 * <p>Acceptance (AGENTFLOW_ARCHITECTURE_AND_PLAN.md, S16-21): «Приёмка: trace одного run содержит
 * API-, outbox- и worker-spans под одним trace ID». The IT-tier proof of that clause is that the
 * worker's {@code WorkflowWorker#executeStep} span lands under the trace id the run's persisted
 * traceparent carries (the API/outbox leg is the run-create request — tests 3 and 4 pin that the
 * run row and the outbox event carry the SAME effective traceparent, the anchor of the trace the
 * worker rejoins); the full live three-leg trace is the E2E script's criterion (a later
 * orchestrator phase). Mapping, 1:1:
 *
 * <ul>
 *   <li>«worker-spans под одним trace ID» &rarr; {@link
 *       #a_run_with_a_persisted_traceparent_drives_its_step_span_inside_that_trace}
 *   <li>«API-, outbox- и worker-spans под одним trace ID» (the create-request leg's anchor: the run
 *       row and the outbox event carry the same effective traceparent) &rarr; {@link
 *       #run_service_persists_the_incoming_traceparent_header_and_the_event_carries_the_same_value}
 *       and {@link #run_service_without_a_header_and_no_active_span_persists_null_on_the_run_row}
 *   <li>persistence round-trip (write &rarr; {@code findRun} read-back) &rarr; {@link
 *       #a_run_created_with_a_request_traceparent_reads_the_value_back_through_find_run} and {@link
 *       #a_run_created_without_a_request_traceparent_reads_back_null}
 * </ul>
 *
 * <p>Supporting scenarios from the migration contract: the legacy / untraced fallback (a NULL
 * traceparent &rarr; the step span roots, the pre-S16-21 behaviour) &rarr; {@link
 * #a_run_without_a_traceparent_falls_back_to_a_root_step_span}; and a malformed persisted value is
 * stored verbatim (no validation surface) yet inert at read (the defensive parse roots the span)
 * &rarr; {@link
 * #a_malformed_persisted_traceparent_is_stored_verbatim_and_leaves_the_step_span_rooted}.
 *
 * <h2>Every test drives the real path</h2>
 *
 * <p>The only test-local seams are the in-memory span exporter (an {@link SdkTracerProvider}
 * fixture — the {@code WorkflowWorkerStepSpanTest} pattern, self-contained here because the
 * package-cycle gate also analyses test classes) and the {@code NOOP} {@link
 * DeterministicStepHandler} graph (the {@code WorkflowWorkerEndToEndIT} seed). Everything else is
 * real: real {@code WorkflowRunRepository} SQL (the 7-arg create + {@code findRun} read), real
 * {@code RunService.createAndPin} (header &rarr; run row + outbox event), real {@link
 * WorkflowWorker#pollOnce} &rarr; claim &rarr; load-graph &rarr; {@code runHandler} &rarr; {@code
 * startStepSpan} &rarr; fenced transitions, real lease / heartbeat and real event records.
 *
 * <h2>Clock and harness conventions (the worker-IT precedent)</h2>
 *
 * <p>The harness is the {@code WorkflowWorkerEndToEndIT} / {@code WorkflowWorkerRetryRedriveIT}
 * shape: one Testcontainers PostgreSQL ({@code pgvector/pgvector:0.8.6-pg18}, the harness image),
 * the project migrations applied, and the handful of beans the worker path touches wired against
 * real SQL. No Kafka, Keycloak or Spring context is booted. The clocks are the system clock (the
 * worker-IT convention: the DB clock reconciles with SQL {@code now()}); these tests assert no time
 * windows, so a fixed-clock seam is not needed here.
 *
 * <p>The 6-arg {@code create} convenience overload is the path the retry / outbox / lease IT call
 * sites use (no trace context &rarr; NULL &rarr; the root-span fallback); the continuity assertions
 * below deliberately use the 7-arg create (or the service) so they exercise the traceparent path,
 * not the overload.
 */
class WorkflowWorkerTraceContinuityIT {

  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  // A W3C Trace-Context trace-parent (the same shape the unit tests thread): trace id + span id +
  // sampled flags. The worker restores it as the step-span parent, so the step span must land in
  // THIS trace (S16-21 single-trace continuity).
  private static final String REQUEST_TRACE_PARENT =
      "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";

  private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
  private static final String PARENT_SPAN_ID = "00f067aa0ba902b7";

  // The migration contract: a malformed value is stored verbatim (no validation surface) and the
  // worker's defensive parse (MessagingTracing.parentContext) makes it inert (root fallback).
  private static final String MALFORMED_TRACE_PARENT = "not-a-valid-traceparent";

  private static final String STEP_SPAN_NAME = "WorkflowWorker#executeStep";

  private static AgentFlowProperties properties;
  private static JdbcTemplate jdbc;
  private static WorkflowDefinitionRepository definitionRepository;
  private static WorkflowVersionRepository versionRepository;
  private static WorkflowRunRepository runRepository;
  private static WorkflowStepRunRepository stepRepository;
  private static WorkflowVersionService versionService;
  private static RunStateMachineService transitionService;
  private static CheckpointAdapter checkpointAdapter;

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

    // Fresh defaults: the worker IT convention (WorkflowWorkerEndToEndIT) — the nested
    // Worker/Lease/Graph settings carry their built-in defaults.
    properties = AgentFlowProperties.defaults("agentflow-app");

    jdbc = new JdbcTemplate(dataSource());

    WorkflowDefinitionRepository definitionRepo = new WorkflowDefinitionRepository(jdbc);
    WorkflowVersionRepository versionRepo = new WorkflowVersionRepository(jdbc);
    WorkflowRunRepository runRepo = new WorkflowRunRepository(jdbc);
    WorkflowStepRunRepository stepRepo = new WorkflowStepRunRepository(jdbc);

    definitionRepository = definitionRepo;
    versionRepository = versionRepo;
    runRepository = runRepo;
    stepRepository = stepRepo;

    AuditService auditService = new AuditService(new AuditRepository(jdbc));
    WorkflowEventService eventService = new WorkflowEventService(new WorkflowEventRepository(jdbc));
    versionService =
        new WorkflowVersionService(definitionRepo, versionRepo, auditService, properties);

    transitionService = new RunStateMachineService(runRepo, stepRepo, null, eventService, null);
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

  // --- the persistence round-trip (write path + findRun read path) ---------------------------

  /**
   * The repository write / read round-trip: a run created WITH a request traceparent (the 7-arg
   * create — the path {@code RunService.createAndPin} takes) persists it on the row, and the
   * tenant-scoped {@code findRun} read returns it verbatim. The raw column read proves the value
   * landed in PostgreSQL, not only in the read mapping.
   */
  @Test
  void a_run_created_with_a_request_traceparent_reads_the_value_back_through_find_run() {
    UUID tenant = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedWorkflow(tenant, "trace-continuity-round-trip", "NOOP").versionId();
    UUID runId = UUID.randomUUID();

    runRepository.create(
        runId, tenant, versionId, null, null, "e2e@agentflow", REQUEST_TRACE_PARENT);

    assertThat(storedTraceparent(runId))
        .as("the column carries the value verbatim")
        .isEqualTo(REQUEST_TRACE_PARENT);
    assertThat(runRepository.findRun(tenant, runId).orElseThrow().requestTraceparent())
        .as("the tenant-scoped read returns the persisted traceparent")
        .isEqualTo(REQUEST_TRACE_PARENT);
  }

  /**
   * The complement: a run created WITHOUT a trace context reads back {@code null} — both via the 6-
   * arg convenience overload (the call sites that predate S16-21: retry / outbox / lease ITs, a
   * create with no header and no active span) and via the 7-arg create with an explicit {@code
   * null}. The worker's root-span fallback keys on exactly this value.
   */
  @Test
  void a_run_created_without_a_request_traceparent_reads_back_null() {
    UUID tenant = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedWorkflow(tenant, "trace-continuity-null", "NOOP").versionId();
    UUID unkeyedRunId = UUID.randomUUID();
    UUID explicitNullRunId = UUID.randomUUID();

    // The 6-arg convenience overload delegates with NULL (the pre-S16-21 create path).
    runRepository.create(unkeyedRunId, tenant, versionId, null, null, "e2e@agentflow");
    // The 7-arg create with an explicit null traceparent — the same stored value.
    runRepository.create(explicitNullRunId, tenant, versionId, null, null, "e2e@agentflow", null);

    assertThat(storedTraceparent(unkeyedRunId)).isNull();
    assertThat(storedTraceparent(explicitNullRunId)).isNull();
    assertThat(runRepository.findRun(tenant, unkeyedRunId).orElseThrow().requestTraceparent())
        .as("the convenience overload stores NULL (the root-span fallback)")
        .isNull();
    assertThat(runRepository.findRun(tenant, explicitNullRunId).orElseThrow().requestTraceparent())
        .as("an explicit null traceparent stores NULL")
        .isNull();
  }

  // --- the service write path (createAndPin: header wins, else the fold-in) -------------------

  /**
   * The create-run service persists the EFFECTIVE traceparent on the run row: the incoming header
   * wins (no active span is needed), and the run-requested outbox event carries the SAME value in
   * its correlation headers — the run row and the event are one trace anchor, so the API/outbox leg
   * and the worker leg (which restores the value) share a single trace id.
   */
  @Test
  void run_service_persists_the_incoming_traceparent_header_and_the_event_carries_the_same_value() {
    UUID tenant = UUID.randomUUID();
    registerTenant(tenant);
    UUID workflowId = seedWorkflow(tenant, "trace-continuity-header", "FINALIZE").workflowId();

    RunService runService = runService();
    RunDto run =
        runService.createRun(
            tenant,
            "e2e@agentflow",
            new CreateRunRequest(workflowId, null),
            null,
            REQUEST_TRACE_PARENT);

    assertThat(storedTraceparent(run.id()))
        .as("the effective traceparent (the incoming header) lands on the run row")
        .isEqualTo(REQUEST_TRACE_PARENT);
    assertThat(runRepository.findRun(tenant, run.id()).orElseThrow().requestTraceparent())
        .as("the read path returns the same value")
        .isEqualTo(REQUEST_TRACE_PARENT);
    assertThat(outboxHeaders(run.id()))
        .as("the run-requested event carries the SAME effective traceparent (one trace anchor)")
        .contains(REQUEST_TRACE_PARENT);
  }

  /**
   * The fold-in branch at the IT tier: a create with NO header and NO active server span stores
   * {@code NULL} (the fold-in of {@code MessagingTracing.currentTraceparent()} is null when no
   * valid span is current), and the outbox event correspondingly carries no traceparent field — row
   * and event stay the SAME value (absent). The unit-level fold-in WITH an active span is {@code
   * RunServiceTest}'s concern; this test pins the no-context branch against real SQL.
   */
  @Test
  void run_service_without_a_header_and_no_active_span_persists_null_on_the_run_row() {
    UUID tenant = UUID.randomUUID();
    registerTenant(tenant);
    UUID workflowId = seedWorkflow(tenant, "trace-continuity-no-context", "FINALIZE").workflowId();

    RunService runService = runService();
    // The 4-arg overload: no incoming header; no active span on the test thread, so the fold-in
    // yields null.
    RunDto run =
        runService.createRun(tenant, "e2e@agentflow", new CreateRunRequest(workflowId, null), null);

    assertThat(storedTraceparent(run.id()))
        .as("no trace context anywhere: the run row carries NULL (the root-span fallback)")
        .isNull();
    assertThat(runRepository.findRun(tenant, run.id()).orElseThrow().requestTraceparent()).isNull();
    assertThat(outboxHeaders(run.id()))
        .as("the event carries no traceparent field either (row and event stay the same value)")
        .doesNotContain("traceparent");
  }

  // --- the worker restoration (the acceptance's IT-tier proof) -------------------------------

  /**
   * The acceptance proof at the IT tier: a run created WITH a known traceparent, driven through the
   * real worker path ({@code pollOnce} &rarr; claim &rarr; load-graph &rarr; {@code runHandler}
   * &rarr; {@code startStepSpan}), emits its {@code WorkflowWorker#executeStep} span UNDER the
   * traceparent's trace: the span's trace id equals the traceparent's trace id and its parent span
   * id is the traceparent's span id. The worker leg therefore rejoins the trace the creating
   * request started — «под одним trace ID».
   */
  @Test
  void a_run_with_a_persisted_traceparent_drives_its_step_span_inside_that_trace() {
    UUID tenant = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedWorkflow(tenant, "trace-continuity-worker", "NOOP").versionId();
    UUID runId = UUID.randomUUID();
    runRepository.create(
        runId, tenant, versionId, null, null, "e2e@agentflow", REQUEST_TRACE_PARENT);

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker =
          buildWorker(List.of(new DeterministicStepHandler()), fixture.provider());

      int processed = worker.pollOnce(tenant);
      assertThat(processed).as("the poll claimed and drove the run").isEqualTo(1);

      assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
          .as("the single NOOP step completed the run")
          .isEqualTo(WorkflowRunState.SUCCEEDED);
      assertThat(runRepository.findRun(tenant, runId).orElseThrow().requestTraceparent())
          .as("the drive did not touch the persisted traceparent")
          .isEqualTo(REQUEST_TRACE_PARENT);

      assertThat(fixture.spans()).as("exactly one step span for the single NOOP step").hasSize(1);
      SpanData stepSpan = fixture.spans().get(0);
      assertThat(stepSpan.getName()).isEqualTo(STEP_SPAN_NAME);
      assertThat(stepSpan.getTraceId())
          .as("the step span joins the ONE trace the creating request started (the acceptance)")
          .isEqualTo(TRACE_ID);
      assertThat(stepSpan.getParentSpanContext().isValid())
          .as("the step span's parent is the run's persisted trace context")
          .isTrue();
      assertThat(stepSpan.getParentSpanContext().getSpanId())
          .as("the step span's parent span id is the traceparent's span id")
          .isEqualTo(PARENT_SPAN_ID);
      // The span vocabulary is unchanged by the continuity (the S16-06 contract).
      assertThat(stepSpan.getAttributes().get(AttributeKey.stringKey("agentflow.step.type")))
          .isEqualTo("NOOP");
      assertThat(stepSpan.getAttributes().get(AttributeKey.stringKey("correlation_id")))
          .isEqualTo(runId.toString());
    }
  }

  /**
   * The legacy / untraced fallback: a run with a NULL persisted traceparent (the 6-arg create — a
   * legacy row, or a create without any trace context) drives unchanged, and its step span is a
   * ROOT — {@code MessagingTracing.parentContext} maps null to {@code Context.root()}, the
   * pre-S16-21 behaviour, kept honest rather than presented as a defect.
   */
  @Test
  void a_run_without_a_traceparent_falls_back_to_a_root_step_span() {
    UUID tenant = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedWorkflow(tenant, "trace-continuity-fallback", "NOOP").versionId();
    UUID runId = UUID.randomUUID();
    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker =
          buildWorker(List.of(new DeterministicStepHandler()), fixture.provider());

      int processed = worker.pollOnce(tenant);
      assertThat(processed).as("the poll claimed and drove the run").isEqualTo(1);
      assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
          .as("the root fallback never changes the drive outcome")
          .isEqualTo(WorkflowRunState.SUCCEEDED);

      assertThat(fixture.spans()).hasSize(1);
      SpanData stepSpan = fixture.spans().get(0);
      assertThat(stepSpan.getName()).isEqualTo(STEP_SPAN_NAME);
      assertThat(stepSpan.getParentSpanContext().isValid())
          .as("a run without a traceparent roots its step span (the D5 fallback)")
          .isFalse();
      assertThat(stepSpan.getAttributes().get(AttributeKey.stringKey("correlation_id")))
          .as("the correlation attribute still carries the association")
          .isEqualTo(runId.toString());
    }
  }

  /**
   * The migration's honesty contract for malformed values: a malformed traceparent is stored
   * VERBATIM (no validation surface at the API boundary, consistent with the S06-12 event
   * threading) yet is inert at read — the worker's defensive parse roots the step span instead of
   * failing the step.
   */
  @Test
  void a_malformed_persisted_traceparent_is_stored_verbatim_and_leaves_the_step_span_rooted() {
    UUID tenant = UUID.randomUUID();
    registerTenant(tenant);
    UUID versionId = seedWorkflow(tenant, "trace-continuity-malformed", "NOOP").versionId();
    UUID runId = UUID.randomUUID();
    runRepository.create(
        runId, tenant, versionId, null, null, "e2e@agentflow", MALFORMED_TRACE_PARENT);

    assertThat(storedTraceparent(runId))
        .as("the malformed value is stored verbatim (no validation surface)")
        .isEqualTo(MALFORMED_TRACE_PARENT);

    try (SpanFixture fixture = SpanFixture.create()) {
      WorkflowWorker worker =
          buildWorker(List.of(new DeterministicStepHandler()), fixture.provider());

      int processed = worker.pollOnce(tenant);
      assertThat(processed).as("the poll claimed and drove the run").isEqualTo(1);
      assertThat(runRepository.findRun(tenant, runId).orElseThrow().status())
          .as("a malformed traceparent never fails the step")
          .isEqualTo(WorkflowRunState.SUCCEEDED);

      assertThat(fixture.spans()).hasSize(1);
      SpanData stepSpan = fixture.spans().get(0);
      assertThat(stepSpan.getName()).isEqualTo(STEP_SPAN_NAME);
      assertThat(stepSpan.getParentSpanContext().isValid())
          .as("the defensive parse makes the malformed value inert: the span roots")
          .isFalse();
    }
  }

  // --- helpers ---------------------------------------------------------------------------------

  /**
   * A real {@link RunService} over the shared real repositories: the run repository, the
   * idempotency service (untouched by an unkeyed create), a real outbox (the run-requested event
   * lands in {@code outbox_events}), and the version service (the pinned active version). The
   * transition / history / guard collaborators are absent — create-run needs none of them.
   */
  private static RunService runService() {
    return new RunService(
        runRepository,
        new IdempotencyKeyService(runRepository),
        new OutboxService(new OutboxEventRepository(jdbc)),
        versionService,
        null,
        null,
        null,
        null,
        null);
  }

  /**
   * Builds a worker wired to the shared real beans with the in-process tracer provider (the {@code
   * WorkflowWorkerStepSpanTest} fixture pattern): real lease + heartbeat, real transition service,
   * real checkpoint adapter, the {@code NOOP} handler list supplied per call.
   */
  private WorkflowWorker buildWorker(List<StepHandler> handlers, SdkTracerProvider tracerProvider) {
    RunLeaseService lease = new RunLeaseService(runRepository, Clock.systemUTC(), properties);
    RunHeartbeatService heartbeat =
        new RunHeartbeatService(runRepository, Clock.systemUTC(), properties);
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
            properties,
            Clock.systemUTC(),
            new SimpleMeterRegistry(),
            tracerProvider);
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
   * Registers the parent definition and activates a single-node graph of the given node type,
   * returning the definition (workflow) id AND the activated version id (the {@code
   * WorkflowWorkerEndToEndIT} seed). {@code NOOP} drives the worker's {@link
   * DeterministicStepHandler}; {@code FINALIZE} is the node type the {@code RunServiceAtomicIT}
   * active-version seed uses (the graph codec parses both — the closed validator set is S05-07's
   * concern, not these tests'). The worker tests pin the run to {@code versionId()}; the RunService
   * tests resolve the active version by {@code workflowId()}.
   */
  private static SeededWorkflow seedWorkflow(UUID tenant, String name, String nodeType) {
    WorkflowDefinition definition =
        definitionRepository.insert(
            WorkflowDefinition.draft(tenant, name, name + " workflow", "e2e@agentflow"));
    String graphJson =
        "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
            + "{\"id\":\"a\",\"type\":\""
            + nodeType
            + "\",\"config\":{}}],"
            + "\"edges\":[]}";
    String checksum = sha256Hex(graphJson);
    UUID versionId =
        versionRepository
            .create(tenant, definition.id(), 1, graphJson, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);
    return new SeededWorkflow(definition.id(), versionId);
  }

  /** The seeded definition (workflow) id and its single activated version id. */
  private record SeededWorkflow(UUID workflowId, UUID versionId) {}

  /** The raw {@code workflow_runs.request_traceparent} column value (the storage-level proof). */
  private static String storedTraceparent(UUID runId) {
    return jdbc.queryForObject(
        "SELECT request_traceparent FROM workflow_runs WHERE id = ?", String.class, runId);
  }

  /** The run-requested outbox event's correlation headers JSON (the event-side trace anchor). */
  private static String outboxHeaders(UUID runId) {
    return jdbc.queryForObject(
        "SELECT headers FROM outbox_events "
            + "WHERE aggregate_id = ? AND topic = 'agentflow.workflow.run-requested.v1'",
        String.class,
        runId);
  }

  /** SHA-256 of the stored graph JSON text, hex-encoded — mirrors the version checksum. */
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

  /**
   * In-memory span fixture: an {@link SdkTracerProvider} plus the finished spans, in finish order
   * (the {@code WorkflowWorkerStepSpanTest} pattern; kept self-contained here because the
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

    SdkTracerProvider provider() {
      return provider;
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

  /** Builds a {@link DataSource} bound to the Testcontainers Postgres (started in @BeforeAll). */
  private static DataSource dataSource() {
    DriverManagerDataSource ds = new DriverManagerDataSource();
    ds.setUrl(POSTGRES.getJdbcUrl());
    ds.setUsername(POSTGRES.getUsername());
    ds.setPassword(POSTGRES.getPassword());
    return ds;
  }
}
