package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.knowledgebase.domain.DocumentContentType;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.example.agentflow.messaging.persistence.OutboxEventRepository;
import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectListPage;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import com.example.agentflow.storage.OpenedObject;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * The {@code S10-02C} document-originals upload orchestration against a <em>real</em> PostgreSQL —
 * {@code pgvector/pgvector:0.8.6-pg18}, the exact image Compose pins (never {@code H2}) — with the
 * real {@link DocumentRepository}, the real {@link OutboxService}/{@link OutboxEventRepository} and
 * the real {@link DocumentUploadCommitter}. The object-storage port is replaced by an in-test fake
 * (a real Garage is not part of this slice — no {@code GarageS3Adapter} is wired), and the upload's
 * {@code DocumentObjectStorageService} contract is pinned against that port, not against a wire.
 *
 * <p>Three facts are proven here, none of which the DB-free unit suite can:
 *
 * <ol>
 *   <li>the {@code documents} row, the {@code ingestion-requested} event and the {@code UPLOAD}
 *       audit row commit in one transaction — the happy path writes all three (real SQL against the
 *       real schema, tenant-scoped, exact values asserted), and a rollback probe (an event whose
 *       {@code id} collides with a pre-inserted row) proves that a commit failure rolls back <b>all
 *       three</b> writes: no row, no event, no audit row — invariant 3 / ADR-004 / ADR-024 rule 2;
 *   <li>the duplicate-upload path is tenant-scoped and content-addressed ({@code (tenant_id,
 *       sha256)}): a second upload of the same payload from the same tenant is absorbed — no new
 *       row, no new event, no store — while another tenant's identical payload is a fresh upload;
 *   <li>a storage failure <em>before</em> the commit leaves no durable state and rethrows the
 *       port's own error (the upload is never silently reported as done).
 * </ol>
 *
 * <p>One honesty note: the committer is constructed as a plain instance (no Spring proxy), so its
 * {@code @Transactional} annotation is inert here — the commit runs inside a {@link
 * TransactionTemplate}, which is exactly the transaction the application's {@code @Transactional}
 * proxy provides. The template wraps the commit only, never the object-storage call: the network
 * call must never hold a pooled connection ({@code ADR-024} rule 2).
 *
 * <p>The audit row is written by the real {@link AuditService}/{@link AuditRepository} pair against
 * the real {@code audit_events} table — no fake audit writer — so the three-write atomicity is
 * proven against the same schema the application uses.
 */
@Testcontainers
class DocumentServiceIT {

  private static final String CHECKSUM =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final byte[] PAYLOAD =
      "document-original-bytes-v10-02c".getBytes(StandardCharsets.UTF_8);

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static DataSource dataSource;
  private static JdbcTemplate jdbc;
  private static DocumentRepository documentRepository;
  private static OutboxEventRepository outboxRepository;
  private static AuditRepository auditRepository;
  private static DocumentUploadCommitter committer;

  private static AtomicInteger fakePuts;
  private static AtomicInteger fakeDeletes;
  private static ObjectStorageException putFailure;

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
    outboxRepository = new OutboxEventRepository(jdbc);
    auditRepository = new AuditRepository(jdbc);
    committer =
        new DocumentUploadCommitter(
            documentRepository,
            new OutboxService(outboxRepository),
            new AuditService(auditRepository));
  }

  @BeforeEach
  void cleanTables() {
    // Rows from earlier probes must not be visible to later ones — the shared container holds
    // them otherwise. Each probe creates its own tenant/knowledge base/document chain.
    // audit_events is append-only (a trigger forbids DELETE), so it is never cleaned — each probe
    // creates its own tenant chain, and every audit assertion is tenant-scoped.
    // tenants are never deleted: an audit row whose tenant_id references the tenant is append-only
    // and cannot be removed, so every test creates a fresh tenant chain and all counts are
    // tenant-scoped.
    jdbc.update("DELETE FROM outbox_events");
    jdbc.update("DELETE FROM documents");
    jdbc.update("DELETE FROM knowledge_bases");
    fakePuts = new AtomicInteger();
    fakeDeletes = new AtomicInteger();
    putFailure = null;
  }

  /** A tenant + knowledge base chain (the S10-05 shape) — never shared across probes. */
  private record Fixture(UUID tenantId, UUID knowledgeBaseId) {}

  private Fixture insertTenantAndKb(String slug) {
    UUID tenant = UUID.randomUUID();
    UUID kb = UUID.randomUUID();
    jdbc.update("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", tenant, slug);
    jdbc.update(
        "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES (?, ?, ?, ?)",
        kb,
        tenant,
        slug + "-kb",
        "nomic-embed-text");
    return new Fixture(tenant, kb);
  }

  /** The real {@link DocumentService} wired with the real repositories and a fake storage port. */
  private DocumentService realService(ObjectStoragePort port) {
    DocumentObjectStorageService storageService = new DocumentObjectStorageService(port);
    return new DocumentService(
        documentRepository,
        new OutboxService(outboxRepository),
        null,
        storageService,
        committer,
        new KnowledgeBaseRepository(jdbc));
  }

  /**
   * An in-test object-storage port: honestly counts its calls, fails when asked, and otherwise
   * returns a reference the same shape the real adapter would (bucket, key, content type, size,
   * declared checksum). The {@code get}/{@code head}/{@code list} legs are not exercised by this
   * slice and throw, exactly as the {@code DocumentObjectStorageService} contract describes.
   */
  private ObjectStoragePort fakePort() {
    return new ObjectStoragePort() {
      @Override
      public ObjectReference put(CreateObjectRequest request) throws ObjectStorageException {
        fakePuts.incrementAndGet();
        if (putFailure != null) {
          throw putFailure;
        }
        // Own the stream: the contract says the adapter closes/releases it (ownership transfer).
        try (InputStream in = request.stream()) {
          in.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (Exception e) {
          throw new ObjectStorageException(
              ObjectStorageErrorCode.UNAVAILABLE, "fake port failed to read the stream");
        }
        return new ObjectReference(
            "agentflow",
            request.key(),
            request.contentType(),
            request.contentLength(),
            request.sha256());
      }

      @Override
      public OpenedObject get(String key) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.UNAVAILABLE, "get is not exercised by DocumentServiceIT");
      }

      @Override
      public Optional<ObjectMetadata> head(String key) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.UNAVAILABLE, "head is not exercised by DocumentServiceIT");
      }

      @Override
      public ObjectListPage list(String prefix, String cursor, int limit) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.UNAVAILABLE, "list is not exercised by DocumentServiceIT");
      }

      @Override
      public DeleteResult delete(String key) throws ObjectStorageException {
        fakeDeletes.incrementAndGet();
        return DeleteResult.ALREADY_ABSENT;
      }
    };
  }

  private ValidatedUpload validatedUpload() {
    return new ValidatedUpload(
        "report.pdf",
        DocumentContentType.from("application/pdf"),
        PAYLOAD.length,
        CHECKSUM,
        false,
        Optional.empty());
  }

  // --- happy path: row + event, tenant-scoped, exact values ---

  @Test
  void happy_path_commits_the_row_and_the_event_with_exact_values() {
    Fixture fixture = insertTenantAndKb("happy-" + UUID.randomUUID());
    DocumentService service = realService(fakePort());

    DocumentDto result =
        service.upload(
            fixture.tenantId,
            fixture.knowledgeBaseId,
            validatedUpload(),
            new ByteArrayInputStream(PAYLOAD),
            "actor@example.com");

    assertThat(result.documentId()).isNotNull();
    assertThat(result.status())
        .isEqualTo(com.example.agentflow.knowledgebase.domain.DocumentUploadStatus.UPLOADED);

    String row =
        jdbc.queryForObject(
            "SELECT id::text || '|' || tenant_id::text || '|' || knowledge_base_id::text || '|' "
                + "|| object_key || '|' || filename || '|' || mime_type || '|' || size_bytes"
                + " || '|' || sha256 || '|' || status || '|' || created_by FROM documents WHERE id = ?",
            String.class,
            result.documentId());
    String[] parts = row.split("\\|");
    assertThat(parts[0]).isEqualTo(result.documentId().toString());
    assertThat(parts[1]).isEqualTo(fixture.tenantId.toString());
    assertThat(parts[2]).isEqualTo(fixture.knowledgeBaseId.toString());
    assertThat(parts[3]).startsWith("documents/" + fixture.tenantId + "/");
    assertThat(parts[3]).endsWith(result.documentId().toString());
    assertThat(parts[4]).isEqualTo("report.pdf");
    assertThat(parts[5]).isEqualTo("application/pdf");
    assertThat(parts[6]).isEqualTo(String.valueOf(PAYLOAD.length));
    assertThat(parts[7]).isEqualTo(CHECKSUM);
    assertThat(parts[8]).isEqualTo("UPLOADED");
    assertThat(parts[9]).isEqualTo("actor@example.com");

    String event =
        jdbc.queryForObject(
            "SELECT event_id::text || '|' || aggregate_id::text || '|' || tenant_id::text || '|' "
                + "|| topic || '|' || status FROM outbox_events WHERE id = ?",
            String.class,
            result.documentId());
    String[] eventParts = event.split("\\|");
    assertThat(eventParts[0]).isEqualTo(result.documentId().toString());
    assertThat(eventParts[1]).isEqualTo(result.documentId().toString());
    assertThat(eventParts[2]).isEqualTo(fixture.tenantId.toString());
    assertThat(eventParts[3]).isEqualTo("agentflow.document.ingestion-requested.v1");
    assertThat(eventParts[4]).isEqualTo("PENDING");

    String payload =
        jdbc.queryForObject(
            "SELECT payload FROM outbox_events WHERE id = ?", String.class, result.documentId());
    assertThat(payload).contains(result.documentId().toString());
    assertThat(payload).contains(fixture.knowledgeBaseId.toString());

    // The row was stored exactly once and the event exactly once — no double-write.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM documents WHERE id = ?", Integer.class, result.documentId()))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE id = ?",
                Integer.class,
                result.documentId()))
        .isEqualTo(1);
    assertThat(fakePuts.get()).isEqualTo(1);

    // The UPLOAD audit row is written in the same transaction — one row, tenant-scoped, carrying
    // the actor and a bounded size marker (never the filename, checksum, key or content).
    String audit =
        jdbc.queryForObject(
            "SELECT tenant_id::text || '|' || actor_subject || '|' || action || '|' || resource_type"
                + " || '|' || resource_id::text || '|' || metadata_redacted FROM audit_events WHERE resource_id = ? AND action = 'UPLOAD'",
            String.class,
            result.documentId());
    String[] auditParts = audit.split("\\|");
    assertThat(auditParts[0]).isEqualTo(fixture.tenantId.toString());
    assertThat(auditParts[1]).isEqualTo("actor@example.com");
    assertThat(auditParts[2]).isEqualTo("UPLOAD");
    assertThat(auditParts[3]).isEqualTo("DOCUMENT");
    assertThat(auditParts[4]).isEqualTo(result.documentId().toString());
    assertThat(auditParts[5]).isEqualTo("sizeBytes=" + PAYLOAD.length);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM audit_events WHERE resource_id = ? AND action = 'UPLOAD'",
                Integer.class,
                result.documentId()))
        .isEqualTo(1);
  }

  // --- atomicity: a commit failure rolls back both writes ---

  @Test
  void atomicity_commit_failure_rolls_back_row_and_event_together() {
    Fixture fixture = insertTenantAndKb("rollback-" + UUID.randomUUID());
    UUID documentId = UUID.randomUUID();
    UUID eventId = UUID.randomUUID();

    // Pre-insert an outbox row whose id is the event's id — the commit's event insert then hits a
    // primary-key violation, exactly as a duplicate delivery would.
    jdbc.update(
        "INSERT INTO outbox_events (id, event_id, tenant_id, aggregate_type, aggregate_id, topic, "
            + "event_key, payload, headers, status, publish_attempts, next_attempt_at, last_error, created_at) "
            + "VALUES (?, ?, ?, 'document', ?, 'agentflow.document.ingestion-requested.v1', ?, '{}', '{}', 'PENDING', 0, NULL, NULL, now())",
        eventId,
        eventId,
        fixture.tenantId,
        eventId,
        fixture.tenantId + ":" + eventId);

    OutboxEvent event =
        OutboxEvent.pending(
            eventId,
            eventId,
            "document.ingestion-requested.v1",
            "agentflow.document.ingestion-requested.v1",
            "document",
            eventId,
            fixture.tenantId,
            "{\"documentId\":\"" + documentId + "\"}",
            null);

    TransactionTemplate transactionTemplate =
        new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    assertThrows(
        Exception.class,
        () ->
            transactionTemplate.execute(
                status -> {
                  committer.commit(
                      documentId,
                      fixture.tenantId,
                      fixture.knowledgeBaseId,
                      "documents/" + fixture.tenantId + "/" + documentId,
                      "report.pdf",
                      "application/pdf",
                      PAYLOAD.length,
                      CHECKSUM,
                      "actor@example.com",
                      event);
                  return null;
                }));

    // The rollback probe proves the three writes are atomic (invariant 3): the row insert
    // happened, the event insert failed — and NEITHER row survived, nor the audit record. The
    // pre-existing outbox row is the only one.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM documents WHERE id = ?", Integer.class, documentId))
        .isEqualTo(0);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM outbox_events WHERE id = ?", Integer.class, eventId))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM audit_events WHERE resource_id = ?",
                Integer.class,
                documentId))
        .isEqualTo(0);
  }

  // --- duplicate upload: tenant-scoped and content-addressed ---

  @Test
  void duplicate_upload_is_absorbed_and_does_not_store_or_commit_anything() {
    Fixture fixture = insertTenantAndKb("duplicate-" + UUID.randomUUID());
    DocumentService service = realService(fakePort());

    DocumentDto first =
        service.upload(
            fixture.tenantId,
            fixture.knowledgeBaseId,
            validatedUpload(),
            new ByteArrayInputStream(PAYLOAD),
            null);
    DocumentDto second =
        service.upload(
            fixture.tenantId,
            fixture.knowledgeBaseId,
            validatedUpload(),
            new ByteArrayInputStream(PAYLOAD),
            null);

    assertThat(second.documentId()).isEqualTo(first.documentId());
    assertThat(second.status())
        .isEqualTo(com.example.agentflow.knowledgebase.domain.DocumentUploadStatus.UPLOADED);

    // One row, one event, one store, one audit row — the absorbed re-upload writes nothing.
    assertThat(fakePuts.get()).isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM documents WHERE tenant_id = ?",
                Integer.class,
                fixture.tenantId))
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM audit_events WHERE tenant_id = ?",
                Integer.class,
                fixture.tenantId))
        .isEqualTo(1);
  }

  @Test
  void upload_from_another_tenant_is_a_fresh_upload_not_a_hit() {
    Fixture alice = insertTenantAndKb("fresh-alice-" + UUID.randomUUID());
    Fixture bob = insertTenantAndKb("fresh-bob-" + UUID.randomUUID());
    DocumentService aliceService = realService(fakePort());
    DocumentService bobService = realService(fakePort());

    DocumentDto aliceUpload =
        aliceService.upload(
            alice.tenantId,
            alice.knowledgeBaseId,
            validatedUpload(),
            new ByteArrayInputStream(PAYLOAD),
            null);
    DocumentDto bobUpload =
        bobService.upload(
            bob.tenantId,
            bob.knowledgeBaseId,
            validatedUpload(),
            new ByteArrayInputStream(PAYLOAD),
            null);

    // The same payload from a different tenant is indistinguishable from a missing one (invariant
    // 1):
    assertThat(bobUpload.documentId()).isNotEqualTo(aliceUpload.documentId());
    assertThat(bobUpload.knowledgeBaseId()).isEqualTo(bob.knowledgeBaseId);
    // Two rows, two events, two stores, two audit rows — never a cross-tenant hit, never a
    // shared audit record.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM documents WHERE tenant_id IN (?, ?)",
                Integer.class,
                alice.tenantId,
                bob.tenantId))
        .isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
        .isEqualTo(2);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM audit_events WHERE tenant_id IN (?, ?)",
                Integer.class,
                alice.tenantId,
                bob.tenantId))
        .isEqualTo(2);
    assertThat(fakePuts.get()).isEqualTo(2);
  }

  // --- fail-before-store: no durable state, the port's error propagates ---

  @Test
  void storage_failure_before_the_commit_leaves_no_state_and_propagates_the_error() {
    Fixture fixture = insertTenantAndKb("fail-" + UUID.randomUUID());
    putFailure =
        new ObjectStorageException(ObjectStorageErrorCode.UNAVAILABLE, "garage unreachable");
    DocumentService service = realService(fakePort());

    ObjectStorageException ex =
        assertThrows(
            ObjectStorageException.class,
            () ->
                service.upload(
                    fixture.tenantId,
                    fixture.knowledgeBaseId,
                    validatedUpload(),
                    new ByteArrayInputStream(PAYLOAD),
                    null));

    assertThat(ex).isEqualTo(putFailure);
    // The failure happened before any durable write: no row, no event, no audit row, no delete.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM documents WHERE tenant_id = ?",
                Integer.class,
                fixture.tenantId))
        .isEqualTo(0);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class))
        .isEqualTo(0);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM audit_events WHERE tenant_id = ?",
                Integer.class,
                fixture.tenantId))
        .isEqualTo(0);
    assertThat(fakeDeletes.get()).isEqualTo(0);
  }
}
