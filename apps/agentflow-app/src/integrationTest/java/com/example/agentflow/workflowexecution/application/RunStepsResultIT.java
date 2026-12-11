package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.workflowdefinition.application.WorkflowVersionService;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import com.example.agentflow.workflowdefinition.persistence.WorkflowDefinitionRepository;
import com.example.agentflow.workflowdefinition.persistence.WorkflowVersionRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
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
 * Real-PostgreSQL verification of the run's read endpoints' service layer (S16-02 WS3, plan
 * §9.2/§9.3): {@code RunService#getSteps} (the paginated step list) and {@code
 * RunService#getResult} (the final result of a succeeded run) over the tenant-scoped read SQL of
 * {@link WorkflowStepRunRepository#findStepPage}, {@link WorkflowStepRunRepository#countSteps} and
 * {@link WorkflowStepRunRepository#findCheckpoint}.
 *
 * <p>Same controlled standalone style as {@link WorkflowCancelEndToEndIT}: one Testcontainers
 * PostgreSQL with the project's own Flyway migrations, the real repositories and {@link RunService}
 * wired by hand, no Kafka/Keycloak/Spring context. The rows are seeded directly (this IT verifies
 * the READ path; the write paths are verified by the worker E2E suite).
 *
 * <p>Proven here: a run's own steps come back in the stable {@code created_at ASC, step_key ASC}
 * order with their redacted inline outputs (the exact payloads the S16-02 E2E consumer verifies:
 * the TOOL_CALL {@code {"tool":"calculator",...,"result":4200}} and the FINALIZE {@code
 * {"summary":...,"citations":[...]}}); pagination walks a run with more steps than one page without
 * duplication or omission; another tenant's run is a masked {@code 404} identical to a missing one
 * (the tenant predicate lives in the {@code JOIN ... WHERE} of both the page query and the count,
 * invariant 1); the failed-step error fields and the externalized-output marker surface as
 * designed; the result of a succeeded run is the FINALIZE step's checkpoint; a run that has not
 * succeeded is a {@code 409} (the repo's wrong-state vocabulary).
 */
class RunStepsResultIT {

  /** The Testcontainers image matches the integration-suite convention (pgvector on PG 18). */
  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static JdbcTemplate jdbc;
  private static RunService runService;

  @BeforeAll
  static void startDatabaseAndWireBeans() {
    POSTGRES.start();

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
    AuditRepository auditRepo = new AuditRepository(jdbc);

    WorkflowVersionService versionService =
        new WorkflowVersionService(
            definitionRepo, versionRepo, new AuditService(auditRepo), properties);

    // The read endpoints need only the run + step repositories and the version service (the
    // result path loads the pinned version's graph to find its FINALIZE node); the write-path
    // collaborators are unused here and stay null, like the no-database skeleton boot.
    runService =
        new RunService(
            runRepo,
            new IdempotencyKeyService(null),
            new OutboxService(null),
            versionService,
            null,
            null,
            stepRepo,
            null,
            null);
  }

  @AfterAll
  static void stopDatabase() {
    POSTGRES.stop();
  }

  // ---------------------------------------------------------------------------
  // GET /api/v1/runs/{runId}/steps (plan §9.2)
  // ---------------------------------------------------------------------------

  @Test
  void steps_of_the_own_run_come_back_in_order_with_the_inline_outputs() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);

    // Seeded in reverse execution order with increasing created_at (retrieve-1 oldest): the read
    // SQL must order by created_at ASC (the stable execution order), not by insertion order.
    seedStep(
        runId,
        "finalize-1",
        "SUCCEEDED",
        1,
        "{\"summary\":\"the answer\",\"citations\":[\"doc-1\"]}",
        "1",
        null,
        null,
        null,
        1);
    seedStep(
        runId,
        "tool-1",
        "SUCCEEDED",
        1,
        "{\"tool\":\"calculator\",\"version\":1,\"result\":4200}",
        "1",
        null,
        null,
        null,
        2);
    seedStep(runId, "retrieve-1", "SUCCEEDED", 1, "{\"chunks\":3}", "1", null, null, null, 3);

    StepPageDto page = runService.getSteps(tenant, runId, 0, 20);

    assertThat(page.items())
        .extracting(StepRecord::stepKey)
        .containsExactly("retrieve-1", "tool-1", "finalize-1");
    assertThat(page.items()).extracting(StepRecord::status).containsOnly("SUCCEEDED");
    // The exact payloads the S16-02 E2E consumer verifies after polling the run to SUCCEEDED.
    assertThat(page.items().get(1).outputInline())
        .isEqualTo("{\"tool\":\"calculator\",\"version\":1,\"result\":4200}");
    assertThat(page.items().get(2).outputInline())
        .isEqualTo("{\"summary\":\"the answer\",\"citations\":[\"doc-1\"]}");
    assertThat(page.items())
        .allSatisfy(
            step -> {
              assertThat(step.outputExternalized()).isFalse();
              assertThat(step.outputSchemaVersion()).isEqualTo("1");
              assertThat(step.attempt()).isEqualTo(1);
              assertThat(step.errorCode()).isNull();
              assertThat(step.createdAt()).isNotNull();
            });
    assertThat(page.page()).isEqualTo(0);
    assertThat(page.size()).isEqualTo(20);
    assertThat(page.totalElements()).isEqualTo(3);
    assertThat(page.totalPages()).isEqualTo(1);
    assertThat(page.hasNext()).isFalse();
    assertThat(page.hasPrevious()).isFalse();
  }

  @Test
  void pagination_walks_a_run_with_more_steps_than_one_page() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);
    for (int i = 1; i <= 5; i++) {
      seedStep(
          runId,
          "step-" + i,
          "SUCCEEDED",
          1,
          "{\"n\":" + i + "}",
          "1",
          null,
          null,
          null,
          6 - i); // step-1 oldest, step-5 newest: created_at ASC is the execution order.
    }

    StepPageDto first = runService.getSteps(tenant, runId, 0, 2);
    assertThat(first.items()).extracting(StepRecord::stepKey).containsExactly("step-1", "step-2");
    assertThat(first.totalElements()).isEqualTo(5);
    assertThat(first.totalPages()).isEqualTo(3);
    assertThat(first.hasNext()).isTrue();
    assertThat(first.hasPrevious()).isFalse();

    StepPageDto second = runService.getSteps(tenant, runId, 1, 2);
    assertThat(second.items()).extracting(StepRecord::stepKey).containsExactly("step-3", "step-4");
    assertThat(second.hasNext()).isTrue();
    assertThat(second.hasPrevious()).isTrue();

    StepPageDto last = runService.getSteps(tenant, runId, 2, 2);
    assertThat(last.items()).extracting(StepRecord::stepKey).containsExactly("step-5");
    assertThat(last.hasNext()).isFalse();
    assertThat(last.hasPrevious()).isTrue();

    // No duplication and no omission across the pages: the walk covers exactly the run's steps,
    // in the stable order.
    List<String> walked = new ArrayList<>();
    for (int pageIndex = 0; pageIndex < last.totalPages(); pageIndex++) {
      runService
          .getSteps(tenant, runId, pageIndex, 2)
          .items()
          .forEach(step -> walked.add(step.stepKey()));
    }
    assertThat(walked).containsExactly("step-1", "step-2", "step-3", "step-4", "step-5");
  }

  @Test
  void steps_of_another_tenant_are_masked_as_not_found_exactly_like_missing() {
    UUID tenantA = UUID.randomUUID();
    UUID tenantB = UUID.randomUUID();
    UUID runA = UUID.randomUUID();
    UUID runB = UUID.randomUUID();
    registerWorkflow(tenantA, runA);
    registerWorkflow(tenantB, runB);
    seedStep(runA, "tool-1", "SUCCEEDED", 1, "{\"tool\":\"calculator\"}", "1", null, null, null, 1);
    seedStep(runB, "tool-1", "SUCCEEDED", 1, "{\"tool\":\"secret\"}", "1", null, null, null, 1);

    // Reading A's run as B is a 404 — the tenant predicate is in the JOIN ... WHERE of both the
    // page query and the count (invariant 1), so B's view is exactly the view of a missing run.
    UUID missingRun = UUID.randomUUID();
    ResponseStatusException crossTenant =
        (ResponseStatusException)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> runService.getSteps(tenantB, runA, 0, 20));
    ResponseStatusException missing =
        (ResponseStatusException)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> runService.getSteps(tenantA, missingRun, 0, 20));

    assertThat(crossTenant.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(crossTenant.getReason()).isEqualTo("no run with id " + runA + " for this tenant");
    assertThat(missing.getReason()).isEqualTo("no run with id " + missingRun + " for this tenant");
    // Not a blanket denial: B reads its own run's steps (200) — the 404 is the tenant scoping,
    // never a disabled read path.
    assertThat(runService.getSteps(tenantB, runB, 0, 20).items())
        .extracting(StepRecord::stepKey)
        .containsExactly("tool-1");
  }

  @Test
  void failed_steps_surface_the_safe_error_fields() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);
    seedStep(
        runId, "tool-1", "FAILED", 2, null, null, "tool_error", "calculator unavailable", null, 1);

    StepRecord failed = runService.getSteps(tenant, runId, 0, 20).items().get(0);

    assertThat(failed.status()).isEqualTo("FAILED");
    assertThat(failed.attempt()).isEqualTo(2);
    assertThat(failed.errorCode()).isEqualTo("tool_error");
    assertThat(failed.errorSummary()).isEqualTo("calculator unavailable");
    assertThat(failed.outputInline()).isNull();
    assertThat(failed.outputExternalized()).isFalse();
  }

  @Test
  void externalized_step_outputs_are_marked_without_the_storage_reference() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);
    // A large-payload checkpoint: the row carries only the object-storage reference (output_ref
    // and output_inline are mutually exclusive by the V3_3_15 CHECK). The read path exposes the
    // marker, never the reference value.
    seedStep(
        runId,
        "retrieve-1",
        "SUCCEEDED",
        1,
        null,
        "1",
        null,
        null,
        "{\"bucket\":\"agentflow-checkpoints\",\"key\":\"tenants/x/checkpoints/y.json\","
            + "\"contentType\":\"application/octet-stream\",\"size\":1048576,"
            + "\"sha256\":\"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef\"}",
        1);

    StepRecord externalized = runService.getSteps(tenant, runId, 0, 20).items().get(0);

    assertThat(externalized.outputExternalized()).isTrue();
    assertThat(externalized.outputInline()).isNull();
    // The marker is the whole story at this boundary: StepRecord has no field to carry a ref.
    assertThat(StepRecord.class.getDeclaredFields())
        .extracting(java.lang.reflect.Field::getName)
        .doesNotContain("outputRef", "ref", "bucket");
  }

  // ---------------------------------------------------------------------------
  // GET /api/v1/runs/{runId}/result (plan §9.3)
  // ---------------------------------------------------------------------------

  @Test
  void result_of_the_own_succeeded_run_is_the_finalize_step_output() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    Setup setup = registerWorkflow(tenant, runId);
    markRunSucceeded(runId);
    seedStep(
        runId,
        "finalize-1",
        "SUCCEEDED",
        1,
        "{\"summary\":\"the answer\",\"citations\":[\"doc-1\"]}",
        "1",
        null,
        null,
        null,
        1);

    RunResultDto result = runService.getResult(tenant, runId);

    assertThat(result.runId()).isEqualTo(runId);
    assertThat(result.status()).isEqualTo("SUCCEEDED");
    assertThat(result.stepKey()).isEqualTo("finalize-1");
    assertThat(result.output()).isEqualTo("{\"summary\":\"the answer\",\"citations\":[\"doc-1\"]}");
    assertThat(result.outputExternalized()).isFalse();
    assertThat(result.outputSchemaVersion()).isEqualTo("1");
    // Sanity: the version the result was read through is the seeded one.
    assertThat(setup.versionId()).isNotNull();
  }

  @Test
  void result_of_another_tenant_is_masked_as_not_found_exactly_like_missing() {
    UUID tenantA = UUID.randomUUID();
    UUID tenantB = UUID.randomUUID();
    UUID runA = UUID.randomUUID();
    registerWorkflow(tenantA, runA);
    markRunSucceeded(runA);
    seedStep(
        runA,
        "finalize-1",
        "SUCCEEDED",
        1,
        "{\"summary\":\"secret answer\"}",
        "1",
        null,
        null,
        null,
        1);

    ResponseStatusException crossTenant =
        (ResponseStatusException)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> runService.getResult(tenantB, runA));
    ResponseStatusException missing =
        (ResponseStatusException)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> runService.getResult(tenantA, UUID.randomUUID()));

    // The tenant-scoped findRun is empty for both: the same 404, the same reason shape — a
    // foreign run is indistinguishable from a missing one (invariant 1).
    assertThat(crossTenant.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(crossTenant.getReason()).isEqualTo("no run with id " + runA + " for this tenant");
    assertThat(missing.getReason()).startsWith("no run with id ").endsWith(" for this tenant");
  }

  @Test
  void result_of_a_run_that_has_not_succeeded_is_a_conflict() {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId); // QUEUED — the run has not reached SUCCEEDED.

    ResponseStatusException conflict =
        (ResponseStatusException)
            org.assertj.core.api.Assertions.catchThrowable(
                () -> runService.getResult(tenant, runId));

    // The wrong-state gate: the run exists and the caller owns it, but no result exists yet —
    // the repo's wrong-state vocabulary (409), never a masked 404 and never an empty 200.
    assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    assertThat(conflict.getReason()).contains("QUEUED").contains("SUCCEEDED");
  }

  // --- helpers -----------------------------------------------------------------------------------

  private static DataSource dataSource() {
    DriverManagerDataSource ds = new DriverManagerDataSource();
    ds.setUrl(POSTGRES.getJdbcUrl());
    ds.setUsername(POSTGRES.getUsername());
    ds.setPassword(POSTGRES.getPassword());
    return ds;
  }

  /** Registers a tenant, the three-node graph and a QUEUED run pinned to it. */
  private static Setup registerWorkflow(UUID tenant, UUID runId) {
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        tenant.toString(),
        tenant.toString(),
        "ACTIVE");

    UUID workflowId =
        new WorkflowDefinitionRepository(jdbc)
            .insert(
                WorkflowDefinition.draft(
                    tenant, "ws3-read-" + runId, "WS3 run read workflow", "e2e@agentflow"))
            .id();

    String graphJson =
        "{\"schemaVersion\":\"1.0.0\",\"nodes\":["
            + "{\"id\":\"retrieve-1\",\"type\":\"RETRIEVE_CONTEXT\",\"config\":{}},"
            + "{\"id\":\"tool-1\",\"type\":\"TOOL_CALL\",\"config\":{}},"
            + "{\"id\":\"finalize-1\",\"type\":\"FINALIZE\",\"config\":{}}],"
            + "\"edges\":[{\"from\":\"retrieve-1\",\"to\":\"tool-1\"},"
            + "{\"from\":\"tool-1\",\"to\":\"finalize-1\"}]}";
    String checksum = sha256Hex(graphJson);
    UUID versionId =
        new WorkflowVersionRepository(jdbc)
            .create(tenant, workflowId, 1, graphJson, checksum, "e2e@agentflow")
            .orElseThrow()
            .id();
    new WorkflowVersionRepository(jdbc).activate(tenant, versionId, checksum);

    new WorkflowRunRepository(jdbc).create(runId, tenant, versionId, null, null, "e2e@agentflow");
    return new Setup(tenant, workflowId, versionId, runId);
  }

  /** Moves the run to SUCCEEDED (the read path's wrong-state gate needs a succeeded run). */
  private static void markRunSucceeded(UUID runId) {
    int updated =
        jdbc.update(
            "UPDATE workflow_runs SET status = 'SUCCEEDED', updated_at = now() WHERE id = (?)::uuid",
            runId.toString());
    if (updated != 1) {
      throw new IllegalStateException("the seeded run " + runId + " was not found to succeed");
    }
  }

  /**
   * Seeds one step row. {@code createdAtOffsetSeconds} spaces the rows along the created_at axis
   * (the read SQL's primary ordering key); the step's status/attempt/output/error/ref are as given.
   */
  private static void seedStep(
      UUID runId,
      String stepKey,
      String status,
      int attempt,
      String outputInline,
      String outputSchemaVersion,
      String errorCode,
      String errorSummary,
      String outputRef,
      int createdAtOffsetSeconds) {
    jdbc.update(
        "INSERT INTO workflow_step_runs (id, run_id, step_key, status, attempt, created_by,"
            + " created_at, output_inline, output_schema_version, output_ref, error_code,"
            + " error_summary)"
            + " VALUES ((?)::uuid, (?)::uuid, ?, ?, ?, 'e2e@agentflow',"
            + " now() - (? * interval '1 second'), ?, ?, ?, ?, ?)",
        UUID.randomUUID().toString(),
        runId.toString(),
        stepKey,
        status,
        attempt,
        createdAtOffsetSeconds,
        outputInline,
        outputSchemaVersion,
        outputRef,
        errorCode,
        errorSummary);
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

  private record Setup(UUID tenant, UUID workflowId, UUID versionId, UUID runId) {}
}
