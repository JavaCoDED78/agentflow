package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The knowledge-base creation use case (S16-02 WS1) against a <em>real</em> PostgreSQL — {@code
 * pgvector/pgvector:0.8.6-pg18}, the exact image Compose pins (never {@code H2}) — with the real
 * {@link KnowledgeBaseRepository} and the real {@link KnowledgeBaseService}. Four facts are proven
 * here, none of which the DB-free unit suite can:
 *
 * <ol>
 *   <li>the created row is readable by the {@code (tenant_id, id)} pair with the exact values the
 *       creation path wrote — including the {@code created_at} instant round-tripping verbatim
 *       through {@code timestamptz} (the binding is offset-aware, so the JVM and the database
 *       session time zones cannot shift it) and the repository's own read methods (the existence
 *       check and the pinned embedding model the retrieval / upload paths consume);
 *   <li>the same name under the same tenant violates {@code knowledge_bases_tenant_name} and the
 *       service maps it to {@code 409} — the row count stays one;
 *   <li>the same name under a <em>different</em> tenant inserts cleanly (the unique is per-tenant,
 *       invariant 1);
 *   <li>a cross-tenant read is indistinguishable from a missing one: the repository's tenant-scoped
 *       reads answer as if the row does not exist for another tenant.
 * </ol>
 *
 * <p>One honesty note: the service is constructed as a plain instance (no Spring proxy), so its
 * {@code @Transactional} annotation is inert here — the insert runs on its own connection, exactly
 * as the application's committed transaction would present it to a later reader. The clock is
 * fixed, so every timestamp assertion is exact.
 */
@Testcontainers
class KnowledgeBaseServiceIT {

  private static final Instant FIXED_INSTANT = Instant.parse("2026-01-02T03:04:05Z");
  private static final Clock FIXED_CLOCK = Clock.fixed(FIXED_INSTANT, ZoneOffset.UTC);
  private static final String EMBEDDING_MODEL = "nomic-embed-text";

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static DataSource dataSource;
  private static JdbcTemplate jdbc;
  private static KnowledgeBaseRepository knowledgeBaseRepository;

  @BeforeAll
  static void migrateAndWire() {
    Flyway flyway =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:migrations")
            .load();
    flyway.migrate();

    dataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    knowledgeBaseRepository = new KnowledgeBaseRepository(jdbc);
  }

  @BeforeEach
  void cleanTables() {
    // Rows from earlier probes must not be visible to later ones — the shared container holds
    // them otherwise. Each probe creates its own tenant chain. tenants are never deleted (an
    // append-only audit row may reference them), so every test creates a fresh tenant.
    jdbc.update("DELETE FROM knowledge_bases");
  }

  /** A fresh tenant — never shared across probes. */
  private UUID insertTenant(String slug) {
    UUID tenant = UUID.randomUUID();
    jdbc.update("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", tenant, slug);
    return tenant;
  }

  private KnowledgeBaseService realService() {
    return new KnowledgeBaseService(knowledgeBaseRepository, FIXED_CLOCK);
  }

  @Test
  void create_writes_the_row_readable_by_the_tenant_and_id_pair() {
    UUID tenant = insertTenant("kb-create-" + UUID.randomUUID());

    KnowledgeBaseDto dto =
        realService().create(tenant, "actor@example.com", "Demo KB", EMBEDDING_MODEL);

    // The returned view carries exactly what the creation path generated...
    assertThat(dto.id()).isNotNull();
    assertThat(dto.name()).isEqualTo("Demo KB");
    assertThat(dto.status()).isEqualTo(KnowledgeBaseService.STATUS_ACTIVE);
    assertThat(dto.createdAt()).isEqualTo(FIXED_INSTANT);
    assertThat(dto.embeddingModel()).isEqualTo(EMBEDDING_MODEL);

    // ...and the real row holds the same values, readable by the (tenant_id, id) pair.
    java.util.Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT id, tenant_id, name, embedding_model, status, created_by, created_at "
                + "FROM knowledge_bases WHERE id = ? AND tenant_id = ?",
            dto.id(),
            tenant);
    assertThat(row.get("id")).isEqualTo(dto.id());
    assertThat(row.get("name")).isEqualTo("Demo KB");
    assertThat(row.get("embedding_model")).isEqualTo(EMBEDDING_MODEL);
    assertThat(row.get("status")).isEqualTo("ACTIVE");
    assertThat(row.get("created_by")).isEqualTo("actor@example.com");
    // The fixed-clock instant round-trips verbatim through timestamptz: the offset-aware binding
    // makes the stored instant independent of the JVM and the database session time zone.
    OffsetDateTime storedCreatedAt =
        jdbc.queryForObject(
            "SELECT created_at FROM knowledge_bases WHERE id = ?",
            (rs, rowNum) -> rs.getObject("created_at", OffsetDateTime.class),
            dto.id());
    assertThat(storedCreatedAt).isNotNull();
    assertThat(storedCreatedAt.toInstant()).isEqualTo(FIXED_INSTANT);

    // The repository's read methods — the existence check and the pinned model the retrieval /
    // upload paths consume — answer for the owning tenant.
    assertThat(knowledgeBaseRepository.existsByTenantAndId(tenant, dto.id())).isTrue();
    assertThat(knowledgeBaseRepository.findEmbeddingModelByIdAndTenant(tenant, dto.id()))
        .contains(EMBEDDING_MODEL);
  }

  @Test
  void a_duplicate_name_for_the_same_tenant_is_a_409_conflict() {
    UUID tenant = insertTenant("kb-duplicate-" + UUID.randomUUID());

    KnowledgeBaseDto first =
        realService().create(tenant, "actor@example.com", "Demo KB", EMBEDDING_MODEL);
    ResponseStatusException conflict =
        assertThrows(
            ResponseStatusException.class,
            () -> realService().create(tenant, "actor@example.com", "Demo KB", EMBEDDING_MODEL));

    assertThat(conflict.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    // The failed insert rolled back cleanly: exactly one row exists for the tenant.
    Integer rows =
        jdbc.queryForObject(
            "SELECT count(*) FROM knowledge_bases WHERE tenant_id = ?", Integer.class, tenant);
    assertThat(rows).isEqualTo(1);
    assertThat(first.id()).isNotNull();
  }

  @Test
  void the_same_name_under_another_tenant_is_allowed() {
    UUID tenantA = insertTenant("kb-name-a-" + UUID.randomUUID());
    UUID tenantB = insertTenant("kb-name-b-" + UUID.randomUUID());

    KnowledgeBaseDto a =
        realService().create(tenantA, "actor-a@example.com", "Shared Name", EMBEDDING_MODEL);
    KnowledgeBaseDto b =
        realService().create(tenantB, "actor-b@example.com", "Shared Name", EMBEDDING_MODEL);

    // The unique is per-tenant: two tenants may each hold a collection with the same name.
    assertThat(a.id()).isNotEqualTo(b.id());
    Integer rows =
        jdbc.queryForObject(
            "SELECT count(*) FROM knowledge_bases WHERE name = 'Shared Name'", Integer.class);
    assertThat(rows).isEqualTo(2);
  }

  @Test
  void a_cross_tenant_kb_is_indistinguishable_from_a_missing_one() {
    UUID owner = insertTenant("kb-owner-" + UUID.randomUUID());
    UUID other = insertTenant("kb-other-" + UUID.randomUUID());
    KnowledgeBaseDto created =
        realService().create(owner, "actor@example.com", "Demo KB", EMBEDDING_MODEL);

    // The tenant-scoped reads answer exactly as if the row did not exist for the other tenant
    // (invariant 1): no existence, no pinned model — a forged or cross-tenant id leaks nothing.
    assertThat(knowledgeBaseRepository.existsByTenantAndId(other, created.id())).isFalse();
    assertThat(knowledgeBaseRepository.findEmbeddingModelByIdAndTenant(other, created.id()))
        .isEmpty();
    // The owning tenant still reads it normally.
    assertThat(knowledgeBaseRepository.existsByTenantAndId(owner, created.id())).isTrue();
  }
}
