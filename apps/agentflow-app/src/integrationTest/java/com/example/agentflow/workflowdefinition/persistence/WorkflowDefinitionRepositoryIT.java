package com.example.agentflow.workflowdefinition.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.workflowdefinition.domain.ConflictException;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * PostgreSQL integration suite for the {@link WorkflowDefinitionRepository} (S03-19).
 *
 * <p>The DB-free repository tests ({@code WorkflowDefinitionRepositoryTest}) assert the SQL as
 * <em>text</em> against a mocked {@link JdbcTemplate} — they prove the code <em>emits</em> the
 * tenant / version / status guards, but a mocked template never <em>runs</em> the SQL. This suite
 * runs the real SQL against a real {@code pgvector/pgvector:0.8.6-pg18} (the same image as Compose,
 * per {@code AGENTS.md}: never {@code H2} as a PostgreSQL stand-in), proving that the database
 * itself enforces the contracts:
 *
 * <ul>
 *   <li>every read/write is tenant-filtered in the SQL itself (invariant 1) — a cross-tenant id is
 *       indistinguishable from a missing one for both {@code findByTenantAndId} and {@code
 *       updateMetadata};
 *   <li>the {@code (tenant_id, name)} unique constraint and the {@code tenant_id} → {@code tenants
 *       (id)} foreign key are enforced by PostgreSQL, not by the application layer;
 *   <li>the list endpoint's {@code created_at DESC, id DESC} total order, the {@code LIMIT} /
 *       {@code OFFSET} bounds and the {@code count} metadata are what the database actually returns
 *       for a page;
 *   <li>a stale optimistic version (or a status guard that no long matches) affects zero rows and
 *       surfaces as a {@link ConflictException} (S03-10).
 * </ul>
 *
 * <p>Every id is test-generated; each test is self-contained with no shared mutable state.
 */
@Testcontainers
class WorkflowDefinitionRepositoryIT {

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static JdbcTemplate jdbc;
  private static WorkflowDefinitionRepository repository;

  @BeforeAll
  static void migrateAndWire() {
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("classpath:migrations")
        .load()
        .migrate();
    DataSource dataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    repository = new WorkflowDefinitionRepository(jdbc);
  }

  // --- insert / findByTenantAndId -------------------------------------------

  @Test
  void insert_then_find_by_tenant_and_id_round_trips() {
    UUID tenant = seedTenant();
    UUID id = UUID.randomUUID();
    WorkflowDefinition definition =
        new WorkflowDefinition(
            id,
            tenant,
            "definition-" + id,
            "desc",
            WorkflowDefinition.DRAFT,
            0,
            "alice",
            Instant.now());

    repository.insert(definition);

    Optional<WorkflowDefinition> read = repository.findByTenantAndId(tenant, id);
    assertThat(read)
        .hasValueSatisfying(
            found -> {
              assertThat(found.id()).isEqualTo(id);
              assertThat(found.tenantId()).isEqualTo(tenant);
              assertThat(found.name()).isEqualTo("definition-" + id);
              assertThat(found.description()).isEqualTo("desc");
              assertThat(found.status()).isEqualTo(WorkflowDefinition.DRAFT);
              assertThat(found.version()).isEqualTo(0);
              assertThat(found.createdBy()).isEqualTo("alice");
            });
  }

  @Test
  void find_by_tenant_and_id_cross_tenant_returns_empty() {
    UUID owner = seedTenant();
    UUID foreignTenant = seedTenant();
    UUID id = UUID.randomUUID();
    repository.insert(
        new WorkflowDefinition(
            id, owner, "owned-" + id, null, WorkflowDefinition.DRAFT, 0, "alice", Instant.now()));

    assertThat(repository.findByTenantAndId(owner, id)).isPresent();
    assertThat(repository.findByTenantAndId(foreignTenant, id)).isEmpty();
  }

  // --- list / count ----------------------------------------------------------

  @Test
  void list_by_tenant_returns_a_tenant_scoped_ordered_page_with_bounds() {
    UUID tenant = seedTenant();
    UUID foreignTenant = seedTenant();
    // five definitions for the tenant, dated newest-first in created_at, plus one owned by a
    // foreign tenant (must never leak into this tenant's page)
    for (int i = 0; i < 5; i++) {
      seedDefinition(
          tenant, "tenant-def-" + i, Instant.parse("2026-01-0" + (i + 1) + "T00:00:00Z"));
    }
    seedDefinition(foreignTenant, "foreign-def", Instant.parse("2026-01-06T00:00:00Z"));

    List<WorkflowDefinition> page0 = repository.listByTenant(tenant, 2, 0);
    assertThat(page0).hasSize(2);
    assertThat(page0.get(0).name()).isEqualTo("tenant-def-4");
    assertThat(page0.get(1).name()).isEqualTo("tenant-def-3");

    List<WorkflowDefinition> page1 = repository.listByTenant(tenant, 2, 2);
    assertThat(page1).hasSize(2);
    assertThat(page1.get(0).name()).isEqualTo("tenant-def-2");
    assertThat(page1.get(1).name()).isEqualTo("tenant-def-1");

    List<WorkflowDefinition> page2 = repository.listByTenant(tenant, 2, 4);
    assertThat(page2).hasSize(1);
    assertThat(page2.get(0).name()).isEqualTo("tenant-def-0");

    assertThat(repository.countByTenant(tenant)).isEqualTo(5L);
  }

  @Test
  void list_by_tenant_breaks_created_at_ties_by_id_descending() {
    UUID tenant = seedTenant();
    Instant instant = Instant.parse("2026-02-01T00:00:00Z");
    UUID firstId = seedDefinition(tenant, "first-id-def", instant);
    UUID secondId = seedDefinition(tenant, "second-id-def", instant);
    assertThat(firstId).isNotEqualTo(secondId);
    // the two rows share created_at exactly; the tie-break must be id DESC. NB: the comparison
    // must be unsigned 128-bit (as PostgreSQL compares UUIDs), NOT UUID#compareTo — the latter
    // compares the signed 64-bit most-significant half, so a UUID with the top bit set (e.g. a
    // string starting with "8"-"f") and one without disagree (the test that exposed this used
    // ba7555f5... vs 4c7f2964...).
    BigInteger first = new BigInteger(firstId.toString().replace("-", ""), 16);
    BigInteger second = new BigInteger(secondId.toString().replace("-", ""), 16);
    UUID higherId = first.compareTo(second) > 0 ? firstId : secondId;
    UUID lowerId = first.compareTo(second) > 0 ? secondId : firstId;

    List<WorkflowDefinition> page = repository.listByTenant(tenant, 2, 0);

    assertThat(page).extracting(WorkflowDefinition::id).containsExactly(higherId, lowerId);
  }

  // --- constraints enforced by the database ----------------------------------

  @Test
  void duplicate_name_violates_the_tenant_name_unique_constraint() {
    UUID tenant = seedTenant();
    repository.insert(
        new WorkflowDefinition(
            UUID.randomUUID(),
            tenant,
            "duplicate",
            null,
            WorkflowDefinition.DRAFT,
            0,
            "alice",
            Instant.now()));

    assertThatThrownBy(
            () ->
                repository.insert(
                    new WorkflowDefinition(
                        UUID.randomUUID(),
                        tenant,
                        "duplicate",
                        null,
                        WorkflowDefinition.DRAFT,
                        0,
                        "alice",
                        Instant.now())))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  @Test
  void insert_with_a_bogus_tenant_violates_the_foreign_key() {
    UUID bogusTenant = UUID.randomUUID();

    assertThatThrownBy(
            () ->
                repository.insert(
                    new WorkflowDefinition(
                        UUID.randomUUID(),
                        bogusTenant,
                        "orphan",
                        null,
                        WorkflowDefinition.DRAFT,
                        0,
                        "alice",
                        Instant.now())))
        .isInstanceOf(DataIntegrityViolationException.class);
  }

  // --- updateMetadata ---------------------------------------------------------

  @Test
  void update_metadata_bumps_the_version_and_description() {
    UUID tenant = seedTenant();
    UUID id = UUID.randomUUID();
    WorkflowDefinition definition =
        new WorkflowDefinition(
            id, tenant, "update-me", "before", WorkflowDefinition.DRAFT, 0, "alice", Instant.now());
    repository.insert(definition);

    repository.updateMetadata(definition, WorkflowDefinition.DRAFT, "after");

    WorkflowDefinition updated = repository.findByTenantAndId(tenant, id).orElseThrow();
    assertThat(updated.description()).isEqualTo("after");
    assertThat(updated.version()).isEqualTo(1);
    assertThat(updated.status()).isEqualTo(WorkflowDefinition.DRAFT);
  }

  @Test
  void update_metadata_stale_version_becomes_a_conflict() {
    UUID tenant = seedTenant();
    UUID id = UUID.randomUUID();
    WorkflowDefinition definition =
        new WorkflowDefinition(
            id, tenant, "stale-me", "before", WorkflowDefinition.DRAFT, 0, "alice", Instant.now());
    repository.insert(definition);
    // a competing writer bumps the row (version 1); the stale reader still holds version 0
    jdbc.update(
        "UPDATE workflow_definitions SET version = 1 WHERE id = ?", ps -> ps.setObject(1, id));

    assertThatThrownBy(() -> repository.updateMetadata(definition, WorkflowDefinition.DRAFT, "x"))
        .isInstanceOf(ConflictException.class);
  }

  @Test
  void update_metadata_cross_tenant_affects_zero_rows_and_conflicts() {
    UUID owner = seedTenant();
    UUID foreignTenant = seedTenant();
    UUID id = UUID.randomUUID();
    repository.insert(
        new WorkflowDefinition(
            id, owner, "owned", "before", WorkflowDefinition.DRAFT, 0, "alice", Instant.now()));
    // the impersonator holds the owner's row id but its own tenant id — the write must affect 0
    // rows
    WorkflowDefinition impersonator =
        new WorkflowDefinition(
            id, foreignTenant, "owned", "x", WorkflowDefinition.DRAFT, 0, "bob", Instant.now());

    assertThatThrownBy(() -> repository.updateMetadata(impersonator, WorkflowDefinition.DRAFT, "x"))
        .isInstanceOf(ConflictException.class);

    // the owner's row is untouched
    WorkflowDefinition stillOwned = repository.findByTenantAndId(owner, id).orElseThrow();
    assertThat(stillOwned.description()).isEqualTo("before");
    assertThat(stillOwned.version()).isEqualTo(0);
  }

  @Test
  void update_metadata_status_guard_affects_zero_rows_when_the_status_moved() {
    UUID tenant = seedTenant();
    UUID id = UUID.randomUUID();
    WorkflowDefinition definition =
        new WorkflowDefinition(
            id,
            tenant,
            "status-guard",
            "before",
            WorkflowDefinition.DRAFT,
            0,
            "alice",
            Instant.now());
    repository.insert(definition);
    jdbc.update(
        "UPDATE workflow_definitions SET status = 'ACTIVE' WHERE id = ?",
        ps -> ps.setObject(1, id));

    // the expected status is no longer DRAFT — the conditional update must not apply
    assertThatThrownBy(() -> repository.updateMetadata(definition, WorkflowDefinition.DRAFT, "x"))
        .isInstanceOf(ConflictException.class);
  }

  // --- helpers ---------------------------------------------------------------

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

  /**
   * Seeds a definition with an explicit created_at (bypassing the insert path) and returns its id.
   */
  private static UUID seedDefinition(UUID tenant, String name, Instant createdAt) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO workflow_definitions (id, tenant_id, name, description, status, version, created_by, created_at)"
            + " VALUES (?, ?, ?, NULL, 'ACTIVE', 0, 'alice', ?)",
        ps -> {
          ps.setObject(1, id);
          ps.setObject(2, tenant);
          ps.setString(3, name);
          ps.setTimestamp(4, java.sql.Timestamp.from(createdAt));
        });
    return id;
  }
}
