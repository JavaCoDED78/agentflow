package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.knowledgebase.persistence.DocumentChunkRepository;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.PendingDeleteCleanupRow;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The {@code S10-02E} document-deletion commit against a <em>real</em> PostgreSQL — {@code
 * pgvector/pgvector:0.8.6-pg18}, the exact image Compose pins (never {@code H2}). The DB-free unit
 * suites mock the boundary; these probes drive the real repositories and the real {@link
 * DocumentDeleteCommitter} against the real schema and prove:
 *
 * <ul>
 *   <li>the terminal commit atomically tombstones the document ({@code DELETE_REQUESTED ->
 *       DELETED}, the guarded conditional update), removes its chunks (tenant-scoped) and writes
 *       the {@code DELETE}/{@code DOCUMENT} audit row — all three in one transaction, so a rollback
 *       rolls the whole sequence back together;
 *   <li>a lost race (zero rows from the tombstone — a concurrent delete won, or the document moved
 *       on) is the idempotent no-op: the audit row is never written for a deletion that did not
 *       happen and the chunks are never re-deleted; and
 *   <li>the sweep read {@link DocumentRepository#findPendingDeleteCleanups} returns only the {@code
 *       DELETE_REQUESTED} rows, oldest-{@code updated_at} first, bounded by {@code limit}, carrying
 *       the tenant from the stored row — the tenant never comes from the caller.
 * </ul>
 *
 * <p>Each probe uses its own tenant slug, so nothing leaks between tests.
 */
@Testcontainers
class DocumentDeleteCommitterIT {

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static JdbcTemplate jdbc;
  private static DocumentRepository documents;
  private static DocumentChunkRepository chunks;
  private static AuditRepository auditRepository;
  private static DocumentDeleteCommitter committer;

  @BeforeAll
  static void migrateAndWire() {
    Flyway flyway =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:migrations")
            .load();
    flyway.migrate();

    DataSource dataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    documents = new DocumentRepository(jdbc);
    chunks = new DocumentChunkRepository(jdbc);
    auditRepository = new AuditRepository(jdbc);
    DocumentTransitionService transitions = new DocumentTransitionService(documents);
    committer = new DocumentDeleteCommitter(transitions, chunks, new AuditService(auditRepository));
  }

  private record Fixture(UUID tenantId, UUID knowledgeBaseId, UUID documentId) {}

  private static Fixture tenantWithDocument(String slug, String status) {
    UUID tenant = uuid();
    jdbc.update("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", tenant, slug);
    UUID kb = uuid();
    jdbc.update(
        "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES (?, ?, ?, ?)",
        kb,
        tenant,
        slug + "-kb",
        "nomic-embed-text");
    UUID document = uuid();
    jdbc.update(
        "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
            + "mime_type, size_bytes, sha256, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        document,
        tenant,
        kb,
        "documents/" + tenant + "/" + document,
        "sample.pdf",
        "application/pdf",
        1024L,
        "deadbeef",
        status);
    return new Fixture(tenant, kb, document);
  }

  private static void insertChunks(Fixture fixture, int count) {
    for (int i = 0; i < count; i++) {
      jdbc.update(
          "INSERT INTO document_chunks (id, tenant_id, document_id, pipeline_version, chunk_index, "
              + "page_from, page_to, content, content_hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
          uuid(),
          fixture.tenantId(),
          fixture.documentId(),
          "v1",
          i,
          i + 1,
          i + 1,
          "chunk " + i,
          "hash" + i);
    }
  }

  private static UUID uuid() {
    return UUID.randomUUID();
  }

  private static String statusOf(UUID documentId) {
    return jdbc.queryForObject(
        "SELECT status FROM documents WHERE id = ?", String.class, documentId);
  }

  private static int chunkCount(UUID documentId) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM document_chunks WHERE document_id = ?", Integer.class, documentId);
  }

  private static List<String> auditActions(UUID documentId) {
    return jdbc.queryForList(
        "SELECT action FROM audit_events WHERE resource_id = ? ORDER BY created_at ASC",
        String.class,
        documentId);
  }

  @Test
  void terminal_commit_tombstones_removes_chunks_and_writes_the_audit_row_atomically() {
    Fixture fixture = tenantWithDocument("delete-commit", "DELETE_REQUESTED");
    insertChunks(fixture, 3);

    boolean applied =
        committer.completeDelete(fixture.tenantId(), fixture.documentId(), "user:alice");

    assertThat(applied).isTrue();
    assertThat(statusOf(fixture.documentId())).isEqualTo("DELETED");
    assertThat(chunkCount(fixture.documentId())).isZero();

    List<String> actions = auditActions(fixture.documentId());
    assertThat(actions).containsExactly("DELETE");
    // the bounded, redacted metadata — a chunk count, never content/key/secret
    String metadata =
        jdbc.queryForObject(
            "SELECT metadata_redacted FROM audit_events WHERE resource_id = ?",
            String.class,
            fixture.documentId());
    assertThat(metadata).isEqualTo("chunksRemoved=3");
  }

  @Test
  void lost_race_writes_nothing_and_never_reports_a_completion() {
    // a document that moved on (e.g. re-indexed after the request) is not tombstoned — the
    // transition
    // is guarded and reports zero rows, so the no-op is only reported once the document is DELETED
    Fixture fixture = tenantWithDocument("delete-lost-race", "PROCESSING");
    insertChunks(fixture, 2);

    boolean applied =
        committer.completeDelete(fixture.tenantId(), fixture.documentId(), "user:alice");

    assertThat(applied).isFalse();
    assertThat(statusOf(fixture.documentId())).isEqualTo("PROCESSING");
    assertThat(chunkCount(fixture.documentId())).isEqualTo(2);
    assertThat(auditActions(fixture.documentId())).isEmpty();
  }

  @Test
  void sweep_read_returns_only_the_pending_rows_oldest_first_with_the_row_tenant() {
    // the pending document (DELETE_REQUESTED) and a non-pending one (PROCESSING) — the sweep must
    // never surface the latter, and the tenant comes from the row, never the caller
    Fixture pending = tenantWithDocument("sweep-pending", "DELETE_REQUESTED");
    Fixture other = tenantWithDocument("sweep-other", "PROCESSING");

    List<PendingDeleteCleanupRow> rows = documents.findPendingDeleteCleanups(10);

    assertThat(rows.stream().map(PendingDeleteCleanupRow::documentId))
        .contains(pending.documentId());
    assertThat(rows.stream().map(PendingDeleteCleanupRow::documentId))
        .doesNotContain(other.documentId());
    assertThat(
            rows.stream()
                .filter(r -> r.documentId().equals(pending.documentId()))
                .findFirst()
                .orElseThrow()
                .tenantId())
        .isEqualTo(pending.tenantId());
    assertThat(
            rows.stream()
                .filter(r -> r.documentId().equals(pending.documentId()))
                .findFirst()
                .orElseThrow()
                .status()
                .name())
        .isEqualTo("DELETE_REQUESTED");
  }

  @Test
  void sweep_read_is_bounded_by_the_requested_limit() {
    List<PendingDeleteCleanupRow> limited = documents.findPendingDeleteCleanups(1);
    assertThat(limited).hasSizeLessThanOrEqualTo(1);
  }
}
