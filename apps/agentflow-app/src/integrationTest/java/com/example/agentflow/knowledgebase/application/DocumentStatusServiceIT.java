package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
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
 * The document ingestion-status read (S16-02 WS1b) against a <em>real</em> PostgreSQL — {@code
 * pgvector/pgvector:0.8.6-pg18}, the exact image Compose pins (never {@code H2}) — with the real
 * {@link DocumentRepository} and the real {@link DocumentStatusService}. Three facts are proven
 * here, none of which the DB-free unit suite can:
 *
 * <ol>
 *   <li>the owning tenant reads its own document with the exact status and metadata the row holds —
 *       including the {@code created_at} / {@code updated_at} instants round-tripping verbatim
 *       through {@code timestamptz} (the binding is offset-aware, so the JVM and the database
 *       session time zones cannot shift it);
 *   <li>a cross-tenant read is indistinguishable from a missing one: the tenant predicate inside
 *       the query answers exactly like a non-existent row, with the identical masked 404 (invariant
 *       1);
 *   <li>an unknown id is the same one, masked 404 answer.
 * </ol>
 *
 * <p>One honesty note: the service is constructed as a plain instance (no Spring proxy) — the read
 * is a single SELECT, so no transaction boundary is needed anyway (the {@link DocumentQueryService}
 * precedent). The timestamps are fixed, so every timestamp assertion is exact.
 */
@Testcontainers
class DocumentStatusServiceIT {

  private static final Instant CREATED_AT = Instant.parse("2026-01-02T03:04:05Z");
  private static final Instant UPDATED_AT = Instant.parse("2026-01-02T03:09:08Z");

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static DataSource dataSource;
  private static JdbcTemplate jdbc;
  private static DocumentRepository documentRepository;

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
    documentRepository = new DocumentRepository(jdbc);
  }

  @BeforeEach
  void cleanTables() {
    // Rows from earlier probes must not be visible to later ones — the shared container holds
    // them otherwise (documents first: its FK points at knowledge_bases). Each probe creates its
    // own tenant chain. tenants are never deleted (an append-only audit row may reference them),
    // so every test creates a fresh tenant.
    jdbc.update("DELETE FROM documents");
    jdbc.update("DELETE FROM knowledge_bases");
  }

  /** A fresh tenant — never shared across probes. */
  private UUID insertTenant(String slug) {
    UUID tenant = UUID.randomUUID();
    jdbc.update("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", tenant, slug);
    return tenant;
  }

  private UUID insertKnowledgeBase(UUID tenant) {
    UUID knowledgeBase = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model, status) "
            + "VALUES (?, ?, ?, 'nomic-embed-text', 'ACTIVE')",
        knowledgeBase,
        tenant,
        "Demo KB " + knowledgeBase);
    return knowledgeBase;
  }

  /**
   * Seeds one INDEXED document row under the given tenant with fixed, exact timestamps — the state
   * the E2E demo consumer polls for. The timestamp binding is offset-aware (the {@code
   * KnowledgeBaseRepository.insert} convention), so the stored instants are independent of the JVM
   * and the database session time zone.
   */
  private UUID insertIndexedDocument(UUID tenant, UUID knowledgeBase, String filename) {
    UUID document = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
            + "mime_type, size_bytes, sha256, status, page_count, version, created_at, updated_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'INDEXED', 3, 2, ?, ?)",
        ps -> {
          ps.setObject(1, document);
          ps.setObject(2, tenant);
          ps.setObject(3, knowledgeBase);
          ps.setString(4, "documents/" + tenant + "/" + document);
          ps.setString(5, filename);
          ps.setString(6, "application/pdf");
          ps.setLong(7, 2048L);
          ps.setString(8, "a".repeat(64));
          ps.setObject(9, OffsetDateTime.ofInstant(CREATED_AT, ZoneOffset.UTC));
          ps.setObject(10, OffsetDateTime.ofInstant(UPDATED_AT, ZoneOffset.UTC));
        });
    return document;
  }

  private DocumentStatusService realService() {
    return new DocumentStatusService(documentRepository);
  }

  @Test
  void an_owner_reads_its_own_document_with_the_exact_status_and_metadata() {
    UUID tenant = insertTenant("doc-status-owner-" + UUID.randomUUID());
    UUID knowledgeBase = insertKnowledgeBase(tenant);
    UUID document = insertIndexedDocument(tenant, knowledgeBase, "report.pdf");

    DocumentStatusDto dto = realService().findStatus(tenant, document);

    assertThat(dto.documentId()).isEqualTo(document);
    assertThat(dto.knowledgeBaseId()).isEqualTo(knowledgeBase);
    assertThat(dto.filename()).isEqualTo("report.pdf");
    assertThat(dto.status()).isEqualTo(DocumentUploadStatus.INDEXED);
    assertThat(dto.mimeType()).isEqualTo("application/pdf");
    assertThat(dto.sizeBytes()).isEqualTo(2048L);
    assertThat(dto.pageCount()).isEqualTo(3);
    assertThat(dto.version()).isEqualTo(2);
    // The fixed instants round-trip verbatim through timestamptz: the offset-aware binding makes
    // the stored instants independent of the JVM and the database session time zone.
    assertThat(dto.createdAt()).isEqualTo(CREATED_AT);
    assertThat(dto.updatedAt()).isEqualTo(UPDATED_AT);
  }

  @Test
  void a_cross_tenant_document_is_indistinguishable_from_a_missing_one() {
    UUID owner = insertTenant("doc-status-owner-" + UUID.randomUUID());
    UUID other = insertTenant("doc-status-other-" + UUID.randomUUID());
    UUID knowledgeBase = insertKnowledgeBase(owner);
    UUID document = insertIndexedDocument(owner, knowledgeBase, "report.pdf");

    // The other tenant's read answers exactly like a missing row (invariant 1): the tenant
    // predicate is inside the query, so the foreign id leaks neither existence nor content — the
    // identical masked 404.
    ResponseStatusException crossTenant =
        assertThrows(
            ResponseStatusException.class, () -> realService().findStatus(other, document));
    ResponseStatusException missing =
        assertThrows(
            ResponseStatusException.class,
            () -> realService().findStatus(owner, UUID.randomUUID()));

    assertThat(crossTenant.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(crossTenant.getReason()).isEqualTo(missing.getReason());

    // The owning tenant still reads it normally.
    assertThat(realService().findStatus(owner, document).status())
        .isEqualTo(DocumentUploadStatus.INDEXED);
  }

  @Test
  void an_unknown_document_id_is_the_same_masked_404() {
    UUID tenant = insertTenant("doc-status-unknown-" + UUID.randomUUID());

    ResponseStatusException notFound =
        assertThrows(
            ResponseStatusException.class,
            () -> realService().findStatus(tenant, UUID.randomUUID()));

    assertThat(notFound.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    assertThat(notFound.getReason()).isEqualTo("document not found");
  }
}
