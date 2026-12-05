package com.example.agentflow.workflowdefinition.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.workflowdefinition.domain.ConflictException;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import com.example.agentflow.workflowdefinition.persistence.WorkflowDefinitionRepository;
import com.example.agentflow.workflowdefinition.persistence.WorkflowVersionRepository;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PostgreSQL integration suite proving the S03-20 transaction-boundary contract of the base
 * workflow definitions layer: one {@code DataSourceTransactionManager} over the shared pool,
 * business writes joined atomically with their audit records and stale-writer convergence.
 *
 * <p>The {@code pgvector/pgvector:0.8.6-pg18} container is the same image as Compose ({@code
 * AGENTS.md}: never {@code H2} as a PostgreSQL stand-in). The services, repositories and audit sink
 * are constructed manually over the shared {@link JdbcTemplate} (exactly as {@code
 * RunServiceAtomicIT} does): the atomicity scenarios run inside a real {@link TransactionTemplate}
 * over that same {@code DriverManagerDataSource}, so a single physical connection is bound for the
 * whole execution and the definition insert / version insert and the audit write commit or roll
 * back together (invariant 3).
 *
 * <p>Every id is test-generated; each test is self-contained with no shared mutable state.
 */
@Testcontainers
class WorkflowDefinitionTransactionIT {

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static JdbcTemplate jdbc;
  private static DataSource liveDataSource;

  @BeforeAll
  static void migrateAndWire() {
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("classpath:migrations")
        .load()
        .migrate();
    liveDataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(liveDataSource);
  }

  // --- commit-side atomicity ───────────────────────────────────────────────

  @Test
  void create_definition_and_its_audit_row_commit_atomically() {
    UUID tenant = seedTenant();
    WorkflowDefinition created =
        transaction()
            .execute(
                status ->
                    new WorkflowDefinitionService(
                            new WorkflowDefinitionRepository(liveJdbc()), auditService())
                        .createDefinition(tenant, "alice", "tx-def-" + UUID.randomUUID(), "desc"));

    assertThat(new WorkflowDefinitionRepository(liveJdbc()).findByTenantAndId(tenant, created.id()))
        .isPresent()
        .hasValueSatisfying(
            found -> {
              assertThat(found.tenantId()).isEqualTo(tenant);
              assertThat(found.status()).isEqualTo(WorkflowDefinition.DRAFT);
              assertThat(found.version()).isZero();
            });
    // the CREATE audit row committed in the same transaction (invariant 3)
    assertThat(auditCount(tenant, created.id())).isEqualTo(1);
  }

  // --- rollback-side atomicity ─────────────────────────────────────────────

  @Test
  void a_failed_audit_write_rolls_back_the_definition_insert() {
    UUID tenant = seedTenant();
    WorkflowDefinitionService service =
        new WorkflowDefinitionService(
            new WorkflowDefinitionRepository(liveJdbc()), new AuditService(null));

    assertThatThrownBy(
            () ->
                transaction()
                    .execute(
                        status ->
                            service.createDefinition(
                                tenant, "alice", "rolled-back-" + UUID.randomUUID(), "desc")))
        .isInstanceOf(IllegalStateException.class);

    // no definition row for the tenant — the insert rolled back with the failed audit write
    assertThat(new WorkflowDefinitionRepository(liveJdbc()).listByTenant(tenant, 50, 0)).isEmpty();
    assertThat(auditCount(tenant, null)).isZero();
  }

  @Test
  void a_failed_audit_write_rolls_back_the_version_insert() {
    UUID tenant = seedTenant();
    UUID definition = seedDefinition(tenant);
    WorkflowVersionService service =
        new WorkflowVersionService(
            new WorkflowDefinitionRepository(liveJdbc()),
            new WorkflowVersionRepository(liveJdbc()),
            new AuditService(null),
            AgentFlowProperties.defaults("agentflow-app"));

    assertThatThrownBy(
            () ->
                transaction()
                    .execute(
                        status -> service.createVersion(tenant, definition, "alice", VALID_GRAPH)))
        .isInstanceOf(IllegalStateException.class);

    // no version row for the definition — the insert rolled back with the failed audit write
    assertThat(versionCount(tenant, definition)).isZero();
    // the seeded definition stays committed (it predates the transaction)
    assertThat(new WorkflowDefinitionRepository(liveJdbc()).findByTenantAndId(tenant, definition))
        .isPresent();
    assertThat(auditCount(tenant, null)).isZero();
  }

  // --- the stale-writer race ────────────────────────────────────────────────

  @Test
  void two_writers_on_a_stale_row_converge_to_one_success_and_one_conflict()
      throws InterruptedException {
    UUID tenant = seedTenant();
    UUID id = seedDefinition(tenant, "DRAFT");
    WorkflowDefinitionRepository repository = new WorkflowDefinitionRepository(liveJdbc());
    // a stale reader holds the row at version 0; both writers retry the update from that snapshot
    WorkflowDefinition stale = repository.findByTenantAndId(tenant, id).orElseThrow();
    assertThat(stale.version()).isZero();

    ExecutorService pool = Executors.newFixedThreadPool(2);
    CountDownLatch gate = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(2);
    AtomicReference<Boolean> firstWon = new AtomicReference<>();
    AtomicReference<Boolean> secondWon = new AtomicReference<>();
    AtomicReference<Throwable> firstError = new AtomicReference<>();
    AtomicReference<Throwable> secondError = new AtomicReference<>();

    pool.submit(
        () -> {
          try {
            gate.await();
            repository.updateMetadata(stale, WorkflowDefinition.DRAFT, "a");
            firstWon.set(true);
          } catch (Throwable t) {
            firstError.set(t);
          } finally {
            done.countDown();
          }
        });
    pool.submit(
        () -> {
          try {
            gate.await();
            repository.updateMetadata(stale, WorkflowDefinition.DRAFT, "b");
            secondWon.set(true);
          } catch (Throwable t) {
            secondError.set(t);
          } finally {
            done.countDown();
          }
        });
    gate.countDown();

    assertThat(done.await(30, TimeUnit.SECONDS)).as("both writers must finish").isTrue();
    pool.shutdown();

    boolean firstWonOk = Boolean.TRUE.equals(firstWon.get());
    boolean secondWonOk = Boolean.TRUE.equals(secondWon.get());
    assertThat(firstWonOk || secondWonOk).as("exactly one writer must win").isTrue();
    assertThat(firstWonOk && secondWonOk)
        .as("the stale version-0 row can only be bumped once")
        .isFalse();
    Throwable lost = firstWonOk ? secondError.get() : firstError.get();
    assertThat(lost).isInstanceOf(ConflictException.class);

    // exactly one winning update committed: the row is at version 1
    WorkflowDefinition finalRow = repository.findByTenantAndId(tenant, id).orElseThrow();
    assertThat(finalRow.version()).isEqualTo(1);
  }

  // --- helpers ─────────────────────────────────────────────────────────────

  private static final String VALID_GRAPH =
      "{\"schemaVersion\":\"1.0.0\",\"nodes\":[{\"id\":\"n1\",\"type\":\"FINALIZE\"}],\"edges\":[]}";

  private static TransactionTemplate transaction() {
    return new TransactionTemplate(new DataSourceTransactionManager(liveDataSource()));
  }

  private static JdbcTemplate liveJdbc() {
    return new JdbcTemplate(liveDataSource());
  }

  private static DataSource liveDataSource() {
    if (liveDataSource == null) {
      liveDataSource =
          new DriverManagerDataSource(
              postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }
    return liveDataSource;
  }

  private static AuditService auditService() {
    return new AuditService(new AuditRepository(liveJdbc()));
  }

  private static long versionCount(UUID tenant, UUID definition) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM workflow_definition_versions v "
            + "JOIN workflow_definitions d ON d.id = v.workflow_id "
            + "WHERE d.tenant_id = ? AND d.id = ?",
        Long.class,
        tenant,
        definition);
  }

  private static long auditCount(UUID tenant, UUID resourceId) {
    if (resourceId == null) {
      return jdbc.queryForObject(
          "SELECT COUNT(*) FROM audit_events WHERE tenant_id = ?", Long.class, tenant);
    }
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_events WHERE tenant_id = ? AND resource_id = ?",
        Long.class,
        tenant,
        resourceId);
  }

  private static UUID seedTenant() {
    UUID tenant = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')",
        ps -> {
          ps.setObject(1, tenant);
          ps.setString(2, "tenant-" + tenant);
        });
    return tenant;
  }

  private static UUID seedDefinition(UUID tenant) {
    return seedDefinition(tenant, "ACTIVE");
  }

  private static UUID seedDefinition(UUID tenant, String status) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO workflow_definitions (id, tenant_id, name, status, created_at) "
            + "VALUES (?, ?, ?, ?, ?)",
        ps -> {
          ps.setObject(1, id);
          ps.setObject(2, tenant);
          ps.setString(3, "wf-" + id);
          ps.setString(4, status);
          ps.setTimestamp(5, java.sql.Timestamp.from(Instant.now()));
        });
    return id;
  }
}
