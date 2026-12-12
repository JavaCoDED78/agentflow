package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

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
import com.example.agentflow.workflowexecution.persistence.ApprovalRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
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
 * The approval discovery read ({@code listApprovals}, the S16-03 follow-up endpoint behind {@code
 * GET /api/v1/runs/{runId}/approvals}) on real PostgreSQL: the unit tests pin the service contract,
 * this suite pins the SQL the service actually runs — the ordering, the tenant filter inside the
 * query itself, the size clamp and the page offsets against real rows (invariant: a test at one
 * layer is not proof at another).
 *
 * <p>Every scenario owns its own tenant/run (fresh UUIDs), so the rows never collide across test
 * methods and every read is tenant-scoped by construction (invariant 1). Approvals are seeded with
 * raw SQL in the {@link
 * com.example.agentflow.workflowexecution.persistence.ApprovalDecisionWriteIT} precedent (UUID
 * objects bound directly, no string casts): the discovery read under test never writes, so the
 * fixtures state the rows directly — status mix, creation order, deadline and decision metadata
 * included. The wiring mirrors {@link ApprovalLifecycleIT}: one Testcontainers Postgres (the same
 * image as Compose/CI), the project migrations applied explicitly, the real {@link ApprovalService}
 * on a fixed {@link Clock} (invariant 10) — no mocked repositories, no H2.
 *
 * <p>What each test proves:
 *
 * <ul>
 *   <li>{@link #list_approvals_orders_mixed_statuses_oldest_first_with_the_safe_fields} — one page,
 *       {@code created_at ASC}, the redacted {@code action} summary, the requester, the deadline
 *       (rows with an expiry set and rows with a NULL one) and the decision metadata on decided
 *       rows (an EXPIRED row carries the sweep's {@code decision_at} with a NULL actor).
 *   <li>{@link #list_approvals_of_another_tenants_run_is_not_found_in_both_directions} — a run of
 *       another tenant is a {@code 404}, indistinguishable from a missing run, symmetrically
 *       (invariant 1); the owner still reads its own run.
 *   <li>{@link #list_approvals_clamps_the_page_size_and_offsets_pages_against_real_sql} — an
 *       oversized {@code size} clamps to the module maximum (100), the page-1 offset lands on the
 *       101st row, and the envelope metadata stays consistent with the seeded count (invariant 11).
 *   <li>{@link #list_approvals_of_a_run_without_approvals_returns_an_empty_page} — a run present
 *       with zero approvals is a {@code 200} empty page, not a {@code 404} (the plan's D4).
 *   <li>{@link #list_approvals_never_returns_another_tenants_row_on_the_same_run} — a defensive
 *       fixture: another tenant's approval row referencing the owner's {@code run_id} never
 *       appears, proving the tenant filter is part of the approvals query itself, not a
 *       post-filter.
 * </ul>
 *
 * @see ApprovalLifecycleIT the worker-driving harness precedent (wiring, seeding, fixed clock)
 * @see ApprovalDecisionWriteIT the repository-level raw-SQL seeding precedent
 */
class ApprovalDiscoveryIT {

  /** The Testcontainers image matches the integration-suite convention (pgvector on PG 18). */
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  // --- beans wired once against the real container, in {@link #startDatabaseAndWireBeans()} -----
  private static JdbcTemplate jdbc;
  private static WorkflowDefinitionRepository definitionRepository;
  private static WorkflowVersionRepository versionRepository;
  private static WorkflowRunRepository runRepository;
  private static ApprovalService approvalService;

  /**
   * The fixed clock (invariant 10): the discovery read stamps nothing itself — every instant comes
   * from the seeded rows — but the service is wired on a fixed clock like the lifecycle suite so a
   * future stamping path cannot introduce drift silently.
   */
  private static final Clock DISCOVERY_CLOCK =
      Clock.fixed(
          OffsetDateTime.of(2026, 12, 12, 12, 0, 0, 0, ZoneOffset.UTC).toInstant(), ZoneOffset.UTC);

  /** The seeded creation base: whole seconds, strictly before the fixed clock's instant. */
  private static final OffsetDateTime BASE =
      OffsetDateTime.of(2026, 12, 12, 11, 0, 0, 0, ZoneOffset.UTC);

  /**
   * The two-node graph of the lifecycle suite, reused verbatim: the discovery read never walks the
   * graph, it only needs the run to exist against a validated, activated version.
   */
  private static final String DISCOVERY_GRAPH_JSON =
      "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
          + "{\"id\":\"gate\",\"type\":\"HUMAN_APPROVAL\",\"config\":{\"action\":\"send-report\"}},"
          + "{\"id\":\"notify\",\"type\":\"NOOP\",\"config\":{}}],"
          + "\"edges\":[{\"from\":\"gate\",\"to\":\"notify\"}]}";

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

    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");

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

    AuditService auditService = new AuditService(auditRepo);
    WorkflowEventService eventService = new WorkflowEventService(eventRepo);
    WorkflowVersionService versionService =
        new WorkflowVersionService(definitionRepo, versionRepo, auditService, properties);
    RunStateMachineService transitionService =
        new RunStateMachineService(runRepo, stepRepo, null, eventService, null);
    ApprovalRepository approvalRepository = new ApprovalRepository(jdbc);
    OutboxService outboxService = new OutboxService(outboxRepo);

    // The discovery read only exercises listApprovals, but the service is the real one, wired with
    // its real collaborators exactly as the lifecycle suite wires it.
    approvalService =
        new ApprovalService(
            approvalRepository,
            stepRepo,
            runRepo,
            versionService,
            auditService,
            transitionService,
            outboxService,
            DISCOVERY_CLOCK);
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
   * Seeds a tenant, the two-node graph and a run pinned to it — the minimum the discovery read
   * needs: an owned run whose approvals the test then seeds. Every scenario owns its own tenant/run
   * so the rows never collide across tests (invariant 1).
   */
  private static Seeded seedTenantRun(String definitionName) {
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
                tenant, definitionName, "approval discovery", "e2e@agentflow"));
    String checksum = sha256Hex(DISCOVERY_GRAPH_JSON);
    UUID versionId =
        versionRepository
            .create(tenant, definition.id(), 1, DISCOVERY_GRAPH_JSON, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);

    runRepository.create(runId, tenant, versionId, null, null, "e2e@agentflow");
    return new Seeded(tenant, runId);
  }

  /**
   * Seeds one approval row directly (the {@code ApprovalDecisionWriteIT} precedent: UUID objects
   * bound directly, no string casts). The explicit {@code created_at} states the ordering the read
   * must reproduce; a decided row also carries {@code updated_at}, a pending one leaves it NULL.
   *
   * @return the seeded approval id
   */
  private static UUID seedApproval(
      UUID tenant,
      UUID runId,
      String stepKey,
      ApprovalStatus status,
      String action,
      String requester,
      OffsetDateTime createdAt,
      OffsetDateTime expiry,
      String decisionActor,
      OffsetDateTime decisionAt,
      String decisionComment) {
    UUID approvalId = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action,"
            + " payload_fingerprint, requester, decision_actor, decision_at, decision_comment,"
            + " expiry, version, created_by, created_at, updated_at)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)",
        approvalId,
        tenant,
        runId,
        stepKey,
        status.name(),
        action,
        "fp-" + stepKey,
        requester,
        decisionActor,
        decisionAt,
        decisionComment,
        expiry,
        "e2e@agentflow",
        createdAt,
        decisionAt);
    return approvalId;
  }

  /**
   * The happy path: one page, oldest-first, the safe fields, the deadline and the decision
   * metadata.
   */
  @Test
  void list_approvals_orders_mixed_statuses_oldest_first_with_the_safe_fields() {
    Seeded seeded = seedTenantRun("discovery-mixed");
    UUID pending =
        seedApproval(
            seeded.tenant(),
            seeded.runId(),
            "gate-1",
            ApprovalStatus.PENDING,
            "Send the quarterly report",
            "test-requester",
            BASE,
            null,
            null,
            null,
            null);
    UUID approved =
        seedApproval(
            seeded.tenant(),
            seeded.runId(),
            "gate-2",
            ApprovalStatus.APPROVED,
            "Notify the audit channel",
            "test-requester",
            BASE.plusSeconds(60),
            BASE.plusSeconds(60).plusDays(30),
            "test-actor",
            BASE.plusSeconds(90),
            "ok");
    UUID expired =
        seedApproval(
            seeded.tenant(),
            seeded.runId(),
            "gate-3",
            ApprovalStatus.EXPIRED,
            "Charge the payment",
            "other-requester",
            BASE.plusSeconds(120),
            BASE.plusSeconds(180),
            // The sweep expires a stale approval: decision_at stamps the deadline, the actor stays
            // NULL (the ApprovalLifecycleIT expiry semantics).
            null,
            BASE.plusSeconds(180),
            null);

    ApprovalPageDto page = approvalService.listApprovals(seeded.tenant(), seeded.runId(), 0, 20);

    // One page, created_at ASC — the seeded order.
    assertThat(page.items()).as("one page, oldest-first (created_at ASC)").hasSize(3);
    assertThat(page.items())
        .extracting(ApprovalSummaryDto::id)
        .containsExactly(pending, approved, expired);
    assertThat(page.items())
        .extracting(ApprovalSummaryDto::status)
        .containsExactly(ApprovalStatus.PENDING, ApprovalStatus.APPROVED, ApprovalStatus.EXPIRED);

    // The PENDING row: the redacted summary, the requester, no deadline, no decision metadata.
    ApprovalSummaryDto pendingItem = page.items().get(0);
    assertThat(pendingItem.stepKey()).isEqualTo("gate-1");
    assertThat(pendingItem.action()).isEqualTo("Send the quarterly report");
    assertThat(pendingItem.requester()).isEqualTo("test-requester");
    assertThat(pendingItem.expiry())
        .as("the production pause writes no expiry, so the row carries NULL")
        .isNull();
    assertThat(pendingItem.createdAt()).isEqualTo(BASE);
    assertThat(pendingItem.decisionActor()).isNull();
    assertThat(pendingItem.decisionAt()).isNull();
    assertThat(pendingItem.decisionComment()).isNull();

    // The APPROVED row: the deadline set, the full decision metadata.
    ApprovalSummaryDto approvedItem = page.items().get(1);
    assertThat(approvedItem.stepKey()).isEqualTo("gate-2");
    assertThat(approvedItem.expiry()).isEqualTo(BASE.plusSeconds(60).plusDays(30));
    assertThat(approvedItem.decisionActor()).isEqualTo("test-actor");
    assertThat(approvedItem.decisionAt()).isEqualTo(BASE.plusSeconds(90));
    assertThat(approvedItem.decisionComment()).isEqualTo("ok");

    // The EXPIRED row: the sweep stamped decision_at, the actor stays NULL.
    ApprovalSummaryDto expiredItem = page.items().get(2);
    assertThat(expiredItem.stepKey()).isEqualTo("gate-3");
    assertThat(expiredItem.expiry()).isEqualTo(BASE.plusSeconds(180));
    assertThat(expiredItem.decisionAt()).isEqualTo(BASE.plusSeconds(180));
    assertThat(expiredItem.decisionActor()).as("the sweep expires without an actor").isNull();

    // The envelope: one page of three, no next page.
    assertThat(page.page()).isZero();
    assertThat(page.size()).isEqualTo(20);
    assertThat(page.totalElements()).isEqualTo(3);
    assertThat(page.totalPages()).isEqualTo(1);
    assertThat(page.hasNext()).isFalse();
  }

  /** Another tenant's run is a 404, indistinguishable from a missing run — symmetrically. */
  @Test
  void list_approvals_of_another_tenants_run_is_not_found_in_both_directions() {
    Seeded owner = seedTenantRun("discovery-owner");
    seedApproval(
        owner.tenant(),
        owner.runId(),
        "gate-1",
        ApprovalStatus.PENDING,
        "Send the quarterly report",
        "test-requester",
        BASE,
        null,
        null,
        null,
        null);
    Seeded other = seedTenantRun("discovery-other");

    // The other tenant asking for the owner's run: 404 — the ownership check renders before any
    // approval row is read (invariant 1).
    ResponseStatusException otherSeesOwner =
        catchThrowableOfType(
            () -> approvalService.listApprovals(other.tenant(), owner.runId(), 0, 20),
            ResponseStatusException.class);
    assertThat(otherSeesOwner.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

    // Symmetrically, the owner asking for the other tenant's run is the same 404.
    ResponseStatusException ownerSeesOther =
        catchThrowableOfType(
            () -> approvalService.listApprovals(owner.tenant(), other.runId(), 0, 20),
            ResponseStatusException.class);
    assertThat(ownerSeesOther.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

    // The owner still reads its own run.
    assertThat(approvalService.listApprovals(owner.tenant(), owner.runId(), 0, 20).items())
        .hasSize(1);
  }

  /** The clamp, the offset and the envelope metadata against 120 real rows. */
  @Test
  void list_approvals_clamps_the_page_size_and_offsets_pages_against_real_sql() {
    Seeded seeded = seedTenantRun("discovery-pagination");
    ApprovalStatus[] cycle = {
      ApprovalStatus.PENDING,
      ApprovalStatus.APPROVED,
      ApprovalStatus.REJECTED,
      ApprovalStatus.EXPIRED
    };
    List<UUID> ids = new ArrayList<>();
    for (int i = 0; i < 120; i++) {
      // Distinct step keys per row: the partial unique index bounds one PENDING per (run, step).
      ids.add(
          seedApproval(
              seeded.tenant(),
              seeded.runId(),
              "step-" + i,
              cycle[i % cycle.length],
              "action-" + i,
              "requester-" + i,
              BASE.plusSeconds(60L * i),
              null,
              null,
              null,
              null));
    }

    // An oversized size clamps to the module maximum (invariant 11): the query is never unbounded.
    ApprovalPageDto firstPage =
        approvalService.listApprovals(seeded.tenant(), seeded.runId(), 0, 500);
    assertThat(firstPage.size()).as("size clamped to the maximum").isEqualTo(100);
    assertThat(firstPage.totalElements()).isEqualTo(120);
    assertThat(firstPage.totalPages()).isEqualTo(2);
    assertThat(firstPage.hasNext()).isTrue();
    assertThat(firstPage.items()).hasSize(100);
    assertThat(firstPage.items().get(0).id()).isEqualTo(ids.get(0));

    // Page 1 offsets past the clamped maximum: the first row is the 101st oldest.
    ApprovalPageDto secondPage =
        approvalService.listApprovals(seeded.tenant(), seeded.runId(), 1, 100);
    assertThat(secondPage.items()).hasSize(20);
    assertThat(secondPage.items().get(0).id()).isEqualTo(ids.get(100));
    assertThat(secondPage.page()).isEqualTo(1);
    assertThat(secondPage.hasNext())
        .as("(page+1)*size = 200 is not < 120, so no next page")
        .isFalse();
    assertThat(secondPage.totalElements()).isEqualTo(120);
    assertThat(secondPage.totalPages()).isEqualTo(2);
  }

  /** A run present with zero approvals is a 200 empty page, not a 404 (the plan's D4). */
  @Test
  void list_approvals_of_a_run_without_approvals_returns_an_empty_page() {
    Seeded seeded = seedTenantRun("discovery-empty");

    ApprovalPageDto page = approvalService.listApprovals(seeded.tenant(), seeded.runId(), 0, 20);

    assertThat(page.items()).isEmpty();
    assertThat(page.page()).isZero();
    assertThat(page.size()).isEqualTo(20);
    assertThat(page.totalElements()).isZero();
    assertThat(page.totalPages()).isZero();
    assertThat(page.hasNext()).isFalse();
  }

  /**
   * The tenant filter is part of the approvals query itself: a defensive fixture plants another
   * tenant's row on the owner's run_id (the FK allows it — both rows exist), and the owner's page
   * must never carry it. A post-filter would pass this fixture too, but the query-level filter is
   * what invariant 1 demands (the filter is part of the query, not a post-filter).
   */
  @Test
  void list_approvals_never_returns_another_tenants_row_on_the_same_run() {
    Seeded owner = seedTenantRun("discovery-filter-owner");
    UUID ownApproval =
        seedApproval(
            owner.tenant(),
            owner.runId(),
            "gate-a",
            ApprovalStatus.PENDING,
            "owner action",
            "owner-requester",
            BASE,
            null,
            null,
            null,
            null);

    // A second tenant exists; its row references the owner's run id (distinct step key, so the
    // partial unique index does not collide).
    UUID foreignTenant = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        foreignTenant.toString(),
        foreignTenant.toString(),
        "ACTIVE");
    seedApproval(
        foreignTenant,
        owner.runId(),
        "gate-b",
        ApprovalStatus.PENDING,
        "foreign action",
        "foreign-requester",
        BASE.plusSeconds(30),
        null,
        null,
        null,
        null);

    // The owner's page carries only its own row — the foreign row on the same run_id never appears.
    ApprovalPageDto page = approvalService.listApprovals(owner.tenant(), owner.runId(), 0, 20);
    assertThat(page.items()).extracting(ApprovalSummaryDto::id).containsExactly(ownApproval);
    assertThat(page.totalElements()).isEqualTo(1);

    // And the foreign tenant cannot read the owner's run at all — the ownership check 404s first.
    ResponseStatusException foreignSeesOwner =
        catchThrowableOfType(
            () -> approvalService.listApprovals(foreignTenant, owner.runId(), 0, 20),
            ResponseStatusException.class);
    assertThat(foreignSeesOwner.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
  }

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

  /** A seeded tenant and its run — the discovery read's subject. */
  private record Seeded(UUID tenant, UUID runId) {}
}
