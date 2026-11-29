package com.example.agentflow.knowledgebase.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.example.agentflow.audit.application.AuditService;
import com.example.agentflow.audit.persistence.AuditRepository;
import com.example.agentflow.knowledgebase.domain.DocumentContentType;
import com.example.agentflow.knowledgebase.domain.DocumentObjectKey;
import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import com.example.agentflow.knowledgebase.persistence.DocumentChunkRepository;
import com.example.agentflow.knowledgebase.persistence.DocumentRepository;
import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import com.example.agentflow.messaging.application.OutboxService;
import com.example.agentflow.messaging.persistence.OutboxEventRepository;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.adapter.GarageS3Adapter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.BindMode;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Object;

/**
 * {@code S10-02G} — the Garage outage / recovery / tenant-isolation / checksum-integrity proof for
 * the document-storage contract, against the real pinned images: {@code dxflrs/garage:v2.4.1} and
 * {@code pgvector/pgvector:0.8.6-pg18} — never {@code H2}, never an externally reachable host.
 *
 * <p>The {@link DocumentService} (upload), {@link ObjectStorageDocumentPayloadStore} (read) and
 * {@link DocumentDeleteService} (delete, including its bounded sweep) are wired exactly as the app
 * wires them — the same {@code GarageS3Adapter}, the same tenant-scoped repositories, the same
 * outbox appender, the same audit writer — driven against a Garage that is actually stopped and
 * restarted mid-test, and against a stall-server that accepts and never answers.
 *
 * <p>Four facts are proven here — none of which the DB-free unit suite can:
 *
 * <ol>
 *   <li>an outage during the upload, the read or the delete leaves the document in a state it can
 *       be retried from: nothing is committed while the object is unreachable, and after recovery
 *       the retry completes <b>exactly once</b> — no duplicate row, event, object or audit row;
 *   <li>a document never reaches {@code INDEXED} while its original is unreachable — the read
 *       before the terminal state is what guarantees this;
 *   <li>the same document id under two different tenants is an independent pair — never confused,
 *       never read cross-tenant, and a hand-forged object key is refused before any read;
 *   <li>a checksum mismatch is detected <b>explicitly</b> at store time (the adapter's declared
 *       checksum) and at read time (the trusted row's digest vs the actual bytes), never silently
 *       accepted.
 * </ol>
 *
 * <p>One Garage and one PostgreSQL are shared by the class (a fresh Garage per test would cost more
 * than the suite saves); the tables are cleaned between tests and the object prefix is swept after
 * the run.
 */
@Testcontainers
@DisplayName(
    "Garage document-storage outage / recovery / tenant isolation (integration, real Garage + real PostgreSQL)")
class GarageDocumentStorageOutageIT {

  private static final String BUCKET = "agentflow-it-outage";
  private static final String ACCESS_KEY = "agentflowoutageaccesskey0123456789";
  private static final String SECRET_KEY =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String RPC_SECRET =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static final byte[] PAYLOAD =
      "the durable object body — S10-02G outage proof".getBytes(StandardCharsets.UTF_8);
  private static final String CHECKSUM = sha256Hex(PAYLOAD);

  /**
   * A same-length, different-bytes tampered payload — the size must pass, only the digest rejects.
   */
  private static final byte[] TAMPERED_BYTES = flipFirstByte(PAYLOAD);

  private static byte[] flipFirstByte(byte[] input) {
    byte[] out = input.clone();
    out[0] = (byte) (out[0] ^ 0x01);
    return out;
  }

  private static final String GARAGE_TOML =
      "metadata_dir = \"/var/lib/garage/meta\"\n"
          + "data_dir = \"/var/lib/garage/data\"\n"
          + "db_engine = \"sqlite\"\n"
          + "replication_factor = 1\n"
          + "rpc_bind_addr = \"[::]:3901\"\n"
          + "[s3_api]\n"
          + "s3_region = \"garage\"\n"
          + "api_bind_addr = \"[::]:3900\"\n"
          + "root_domain = \".s3.garage.localhost\"\n";

  private static final Path tomlFile;

  /**
   * The Garage data dir, bind-mounted from a host temp directory so the container can be stopped
   * and re-created (testcontainers 2.x {@code stop()} <b>removes</b> the container) while the
   * objects — and the auto-bootstrapped bucket — survive across the restart. This is the honest
   * "the container is re-created and the data outlives it" recovery shape: a Kubernetes or compose
   * pod restart against a persistent volume, never an ephemeral container-local directory.
   */
  private static final Path dataDir;

  static {
    try {
      Path file = Files.createTempFile("agentflow-it-garage-outage", ".toml");
      Files.writeString(file, GARAGE_TOML, StandardCharsets.UTF_8);
      tomlFile = file;
      dataDir = Files.createTempDirectory("agentflow-it-garage-outage-data");
    } catch (IOException exception) {
      throw new IllegalStateException(
          "cannot generate the Garage config for the integration test", exception);
    }
  }

  @Container
  static GenericContainer<?> garage =
      new GenericContainer<>("dxflrs/garage:v2.4.1")
          .withCommand("/garage", "server", "--single-node", "--default-bucket")
          .withEnv("GARAGE_DEFAULT_BUCKET", BUCKET)
          .withEnv("GARAGE_DEFAULT_ACCESS_KEY", ACCESS_KEY)
          .withEnv("GARAGE_DEFAULT_SECRET_KEY", SECRET_KEY)
          .withEnv("GARAGE_RPC_SECRET", RPC_SECRET)
          .withFileSystemBind(
              tomlFile.toAbsolutePath().toString(), "/etc/garage.toml", BindMode.READ_ONLY)
          .withFileSystemBind(
              dataDir.toAbsolutePath().toString(), "/var/lib/garage", BindMode.READ_WRITE)
          .withExposedPorts(3900);

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static JdbcTemplate jdbc;
  private static DocumentRepository documents;
  private static DocumentChunkRepository chunks;
  private static OutboxEventRepository outbox;
  private static AuditRepository audit;

  @BeforeAll
  static void migrateAndEnsureGarageUp() {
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
    outbox = new OutboxEventRepository(jdbc);
    audit = new AuditRepository(jdbc);
    assureGarageUp();
  }

  @BeforeEach
  void cleanTables() {
    // audit_events is an append-only table and the tenants it references can never be deleted (the
    // FK is NOT NULL — the per-test documents/outbox rows reference their tenant, and the tenant
    // row is left in place). The mutable tables are cleaned so each test starts from an empty
    // corpus; tenant ids are fresh UUIDs per test, so a leftover tenant row cannot
    // cross-contaminate
    // any assertion.
    jdbc.update("DELETE FROM document_chunks");
    jdbc.update("DELETE FROM outbox_events");
    jdbc.update("DELETE FROM documents");
    jdbc.update("DELETE FROM knowledge_bases");
  }

  @AfterEach
  void garageAlwaysBackUp() {
    // A test that left the Garage stopped must not poison the next test or the @AfterAll sweep.
    if (!garage.isRunning()) {
      garage.start();
    }
  }

  @AfterAll
  static void sweepObjects() throws InterruptedException {
    if (!garage.isRunning()) {
      garage.start();
    }
    awaitBucket();
    for (String key : listKeys("documents/")) {
      rawClient().deleteObject(DeleteObjectRequest.builder().bucket(BUCKET).key(key).build());
    }
  }

  // -------------------------------------------------------------------------------------------

  @Test
  @DisplayName(
      "outage during upload leaves no durable state; the retry after recovery completes exactly once")
  void outageDuringUploadLeavesNoStateAndRecoveryCompletesOnce() throws InterruptedException {
    UUID tenant = freshTenant();
    UUID kb = insertKnowledgeBase(tenant);

    // --- Garage down; the upload fails with a retryable fault and no state is written.
    // The endpoint is captured before the stop: testcontainers 2.x getMappedPort() throws while the
    // container is stopped, and the outage is exactly what leaves the port dead — the honest shape
    // is a client pointed at a refused port, not a client built against a valid endpoint.
    String deadEndpoint = currentEndpoint();
    garage.stop();
    try {
      Fixtures fixtures = wireFixtures(deadEndpoint);
      ObjectStorageException failure =
          assertThrows(
              ObjectStorageException.class,
              () ->
                  fixtures.upload.upload(
                      tenant, kb, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null));
      assertThat(failure.code().retryable()).as("an outage is a retryable fault").isTrue();
      assertThat(rowCount()).as("the failed attempt commits nothing").isZero();
      assertThat(eventCount()).as("no ingestion event is enqueued").isZero();
      // The failed attempt writes no audit row — the committer is never reached.
      assertThat(uploadAuditCount(tenant)).as("no UPLOAD audit row is written").isZero();
    } finally {
      garageUp();
    }

    // --- Garage back; the retry commits exactly once.
    Fixtures fixtures = wireFixtures();
    DocumentDto retry =
        fixtures.upload.upload(
            tenant, kb, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null);

    assertThat(retry.status()).isEqualTo(DocumentUploadStatus.UPLOADED);
    assertThat(rowCount()).isEqualTo(1);
    assertThat(eventCount()).isEqualTo(1);
    assertThat(objectCount(tenant)).isEqualTo(1);
    String key = DocumentObjectKey.of(tenant, retry.documentId()).value();
    Optional<HeadObjectResponse> head = rawHeadObject(key);
    assertThat(head).as("the object landed in Garage").isPresent();
    assertThat(head.orElseThrow().metadata().get("checksum-sha256"))
        .as("the stored metadata digest matches the declared checksum")
        .isEqualTo(CHECKSUM);
    assertThat(uploadAuditCount(tenant)).as("exactly one UPLOAD audit row is written").isEqualTo(1);

    // --- The idempotent re-upload is a safe no-op: no new row, event or object.
    DocumentDto duplicate =
        fixtures.upload.upload(
            tenant, kb, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null);
    assertThat(duplicate.documentId()).isEqualTo(retry.documentId());
    assertThat(rowCount()).isEqualTo(1);
    assertThat(eventCount()).isEqualTo(1);
    assertThat(objectCount(tenant)).isEqualTo(1);
    assertThat(uploadAuditCount(tenant))
        .as("the idempotent re-upload writes no second audit row")
        .isEqualTo(1);
  }

  @Test
  @DisplayName("an outage during the read never produces an INDEXED document without its original")
  void outageDuringReadNeverProducesIndexedWithoutOriginal() throws InterruptedException {
    UUID tenant = freshTenant();
    UUID kb = insertKnowledgeBase(tenant);

    Fixtures fixtures = wireFixtures();
    DocumentDto dto =
        fixtures.upload.upload(
            tenant, kb, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null);
    assertThat(fixtures.transitions.claimForIndexing(tenant, dto.documentId(), false))
        .as("the document is claimed for indexing")
        .isTrue();

    // --- Garage down; the read fails and the document is NOT marked INDEXED.
    garage.stop();
    try {
      ObjectStorageException failure =
          assertThrows(
              ObjectStorageException.class,
              () -> fixtures.payloadStore.fetch(tenant, dto.documentId()));
      assertThat(failure.code().retryable())
          .as("an unreachable original is a retryable fault")
          .isTrue();
      assertThat(statusOf(dto.documentId()))
          .as("a document with no reachable original is never indexed")
          .isEqualTo("PROCESSING");
    } finally {
      garageUp();
    }

    // --- Garage back; the read verifies against the trusted row, then the document is indexed.
    Fixtures healed = wireFixtures();
    byte[] verified = healed.payloadStore.fetch(tenant, dto.documentId());
    assertThat(verified).isEqualTo(PAYLOAD);
    assertThat(
            healed.transitions.markIndexed(tenant, dto.documentId(), 1, "rag-ingest-pipeline-v1"))
        .as("the document completes indexing once the original is reachable")
        .isTrue();
    assertThat(statusOf(dto.documentId())).isEqualTo("INDEXED");

    // The original is present and matches the row.
    String key = DocumentObjectKey.of(tenant, dto.documentId()).value();
    Optional<HeadObjectResponse> head = rawHeadObject(key);
    assertThat(head).isPresent();
    assertThat(head.orElseThrow().metadata().get("checksum-sha256")).isEqualTo(CHECKSUM);
    assertThat(head.orElseThrow().contentLength()).isEqualTo((long) PAYLOAD.length);
  }

  @Test
  @DisplayName(
      "outage during the delete leaves the row retryable; the sweep completes it after recovery")
  void outageDuringDeleteLeavesRetryableRowAndSweepCompletesAfterRecovery()
      throws InterruptedException {
    UUID tenant = freshTenant();
    UUID kb = insertKnowledgeBase(tenant);

    Fixtures fixtures = wireFixtures();
    DocumentDto dto =
        fixtures.upload.upload(
            tenant, kb, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null);

    // --- Garage down; the delete fails retryably and the row stays DELETE_REQUESTED for the sweep.
    garage.stop();
    try {
      DocumentDeleteResult outcome =
          fixtures.delete.delete(tenant, dto.documentId(), "agentflow-operator");
      assertThat(outcome.outcome())
          .as("a transient delete failure is retryable")
          .isEqualTo(DocumentDeleteOutcome.RETRYABLE_FAILURE);
      assertThat(statusOf(dto.documentId()))
          .as("the row is still retryably pending cleanup")
          .isEqualTo("DELETE_REQUESTED");
      assertThat(auditCount(dto.documentId()))
          .as("no audit row is written while the object is unreachable")
          .isZero();
    } finally {
      garageUp();
    }

    // --- Garage back; the bounded sweep drives the row to a safe terminal state.
    Fixtures healed = wireFixtures();
    int completed = healed.delete.sweepPendingCleanup(10);
    assertThat(completed).as("the sweep completes the pending row exactly once").isEqualTo(1);
    assertThat(statusOf(dto.documentId())).isEqualTo("DELETED");
    String key = DocumentObjectKey.of(tenant, dto.documentId()).value();
    assertThat(rawHeadObject(key).isPresent()).as("the object is gone").isFalse();
    assertThat(auditCount(dto.documentId())).as("exactly one audit row is written").isEqualTo(1);

    // --- Idempotent: a repeated delete is ALREADY_ABSENT, no second audit row, and the sweep is a
    // no-op.
    DocumentDeleteResult repeated =
        healed.delete.delete(tenant, dto.documentId(), "agentflow-operator");
    assertThat(repeated.outcome()).isEqualTo(DocumentDeleteOutcome.ALREADY_ABSENT);
    assertThat(auditCount(dto.documentId())).isEqualTo(1);
    assertThat(healed.delete.sweepPendingCleanup(10)).as("the sweep is now a no-op").isZero();
  }

  @Test
  @DisplayName(
      "the same document id under two tenants is isolated; a forged key is refused before any read")
  void sameDocumentIdAcrossTenantsIsIsolatedAndAForgedKeyIsRefused() throws InterruptedException {
    UUID tenantA = freshTenant();
    UUID kbA = insertKnowledgeBase(tenantA);

    Fixtures fixtures = wireFixtures();
    // The real lifecycle: tenant A owns a document with id D under key documents/<tenantA>/<D>.
    DocumentDto dto =
        fixtures.upload.upload(
            tenantA, kbA, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null);
    UUID sharedId = dto.documentId();

    // The same id VALUE can live under a different tenant's key namespace — the namespace is
    // tenant-scoped at the object level (documents/<tenantId>/<documentId>), and no row exists for
    // it
    // (the documents PK is on document id alone — structurally impossible for two rows to share an
    // id).
    UUID tenantB = freshTenant();
    byte[] otherBytes = "tenant-b bytes".getBytes(StandardCharsets.UTF_8);
    fixtures.storage.storeOriginal(
        tenantB,
        sharedId,
        0,
        new ByteArrayInputStream(otherBytes),
        "application/pdf",
        otherBytes.length,
        sha256Hex(otherBytes));

    String keyA = DocumentObjectKey.of(tenantA, sharedId).value();
    String keyB = DocumentObjectKey.of(tenantB, sharedId).value();
    assertThat(keyA).isNotEqualTo(keyB);
    assertThat(rawHeadObject(keyA)).as("tenant A's object exists").isPresent();
    assertThat(rawHeadObject(keyB))
        .as("tenant B's object exists — the same id, another namespace")
        .isPresent();

    // tenant B has no row with the id — the pair is indistinguishable from a missing document.
    assertThrows(
        IllegalArgumentException.class,
        () -> fixtures.payloadStore.fetch(tenantB, sharedId),
        "the shared id cannot leak across tenants — the row is tenant-scoped");

    // tenant A reads its own payload, unaffected by tenant B's same-id object.
    assertThat(fixtures.payloadStore.fetch(tenantA, sharedId))
        .as("tenant A reads its own object")
        .isEqualTo(PAYLOAD);

    // The object-key substitution attempt: tenant B has its OWN row (a different id) whose stored
    // object_key points at tenant A's object. The read must refuse fail-closed before any port
    // call.
    UUID tenantBDocument = UUID.randomUUID();
    String keyBOwn = DocumentObjectKey.of(tenantB, tenantBDocument).value();
    fixtures.storage.storeOriginal(
        tenantB,
        tenantBDocument,
        0,
        new ByteArrayInputStream(otherBytes),
        "application/pdf",
        otherBytes.length,
        sha256Hex(otherBytes));
    jdbc.update(
        "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, mime_type, size_bytes, sha256, status) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'UPLOADED')",
        tenantBDocument,
        tenantB,
        insertKnowledgeBase(tenantB),
        keyA, // forged — points at tenant A's object
        "report.pdf",
        "application/pdf",
        otherBytes.length,
        sha256Hex(otherBytes));
    DocumentPayloadIntegrityException forged =
        assertThrows(
            DocumentPayloadIntegrityException.class,
            () -> fixtures.payloadStore.fetch(tenantB, tenantBDocument),
            "a forged key is refused fail-closed");
    assertThat(forged.errorCode()).isEqualTo(DocumentPayloadIntegrityException.KEY_MISMATCH);

    // Tenant A's own row is untouched by any of the above.
    assertThat(fixtures.payloadStore.fetch(tenantA, sharedId)).isEqualTo(PAYLOAD);
  }

  @Test
  @DisplayName("a checksum mismatch is detected explicitly at store time and at read time")
  void checksumMismatchIsDetectedAtStoreAndReadTime() throws InterruptedException {
    UUID tenant = freshTenant();
    UUID kb = insertKnowledgeBase(tenant);

    // --- Store time: the adapter refuses the declared checksum that contradicts the bytes.
    Fixtures fixtures = wireFixtures();
    ObjectStorageException mismatch =
        assertThrows(
            ObjectStorageException.class,
            () ->
                fixtures.upload.upload(
                    tenant,
                    kb,
                    validUpload("deadbeef" + "0".repeat(56)),
                    new ByteArrayInputStream(PAYLOAD),
                    null));
    assertThat(mismatch.code())
        .as("the adapter rejects the inconsistent declaration")
        .isEqualTo(ObjectStorageErrorCode.INVALID_REQUEST);
    assertThat(rowCount()).as("a failed store leaves no row").isZero();
    assertThat(eventCount()).as("a failed store leaves no event").isZero();
    assertThat(objectCount(tenant)).as("a failed store leaves no object").isZero();

    // --- Read time: the trusted row carries the declared digest; the bytes on disk differ.
    DocumentDto dto =
        fixtures.upload.upload(
            tenant, kb, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null);
    String key = DocumentObjectKey.of(tenant, dto.documentId()).value();
    // Tamper the object bytes without touching the stored metadata (as an out-of-band write would).
    rawClient()
        .putObject(
            PutObjectRequest.builder()
                .bucket(BUCKET)
                .key(key)
                .contentType("application/pdf")
                .metadata(Map.of("checksum-sha256", CHECKSUM)) // the ORIGINAL digest, not a new one
                .build(),
            RequestBody.fromBytes(TAMPERED_BYTES));
    DocumentPayloadIntegrityException integrity =
        assertThrows(
            DocumentPayloadIntegrityException.class,
            () -> fixtures.payloadStore.fetch(tenant, dto.documentId()));
    assertThat(integrity.errorCode())
        .isEqualTo(DocumentPayloadIntegrityException.CHECKSUM_MISMATCH);
    assertThat(integrity.errorSummary())
        .as("the summary never carries the digest or the key")
        .doesNotContain(CHECKSUM)
        .doesNotContain(key);
    assertThat(rowSha256(dto.documentId()))
        .as("the row still carries the declared digest — the failure is surfaced, not accepted")
        .isEqualTo(CHECKSUM);
  }

  @Test
  @DisplayName(
      "a network timeout during upload/download/delete is transient, never a terminal failure")
  void networkTimeoutDuringUploadDownloadAndDeleteIsTransient()
      throws InterruptedException, IOException {
    UUID tenant = freshTenant();
    UUID kb = insertKnowledgeBase(tenant);

    // A live row to read and delete through the stall path.
    Fixtures fixtures = wireFixtures();
    DocumentDto dto =
        fixtures.upload.upload(
            tenant, kb, validUpload(CHECKSUM), new ByteArrayInputStream(PAYLOAD), null);

    // A distinct payload+checksum for the upload leg — the duplicate lookup must not hit the
    // live row above, or the upload would be absorbed as a no-op and never reach the port.
    byte[] distinctPayload =
        "a distinct payload for the timeout leg".getBytes(StandardCharsets.UTF_8);
    String distinctChecksum = sha256Hex(distinctPayload);

    try (StallServer stall = new StallServer()) {
      int port = stall.port();
      S3Client stallClient = stallClient(port);
      GarageS3Adapter stallAdapter = new GarageS3Adapter(stallClient, BUCKET);

      // --- Upload: the port never answers; the failure is transient and no state is committed.
      DocumentObjectStorageService stallStorage = new DocumentObjectStorageService(stallAdapter);
      DocumentService stallDocumentService =
          new DocumentService(
              documents,
              new OutboxService(outbox),
              null,
              stallStorage,
              new DocumentUploadCommitter(
                  documents, new OutboxService(outbox), new AuditService(audit)),
              new KnowledgeBaseRepository(jdbc));
      byte[] distinctBytes = distinctPayload;
      ObjectStorageException uploadFailure =
          assertThrows(
              ObjectStorageException.class,
              () ->
                  stallDocumentService.upload(
                      tenant,
                      kb,
                      new ValidatedUpload(
                          "report.pdf",
                          DocumentContentType.from("application/pdf"),
                          distinctBytes.length,
                          distinctChecksum,
                          false,
                          Optional.empty()),
                      new ByteArrayInputStream(distinctBytes),
                      null));
      assertThat(uploadFailure.code().retryable())
          .as("a stalled connection is a transient fault")
          .isTrue();
      assertThat(rowCount())
          .as("the stalled upload commits nothing extra (the live row is untouched)")
          .isEqualTo(1);

      // --- Download: the port never answers; the failure is transient and the row is untouched.
      ObjectStorageDocumentPayloadStore stallPayloadStore =
          new ObjectStorageDocumentPayloadStore(documents, stallAdapter);
      ObjectStorageException downloadFailure =
          assertThrows(
              ObjectStorageException.class,
              () -> stallPayloadStore.fetch(tenant, dto.documentId()));
      assertThat(downloadFailure.code().retryable())
          .as("a stalled read is a transient fault")
          .isTrue();

      // --- Delete: the object delete never answers; the row stays DELETE_REQUESTED, retryable.
      DocumentTransitionService stallTransitions = new DocumentTransitionService(documents);
      DocumentDeleteCommitter stallCommitter =
          new DocumentDeleteCommitter(stallTransitions, chunks, new AuditService(audit));
      DocumentDeleteService stallDelete =
          new DocumentDeleteService(documents, stallTransitions, stallStorage, stallCommitter);
      DocumentDeleteResult deleteOutcome =
          stallDelete.delete(tenant, dto.documentId(), "agentflow-operator");
      assertThat(deleteOutcome.outcome())
          .as("the stalled delete is retryable, never terminal")
          .isEqualTo(DocumentDeleteOutcome.RETRYABLE_FAILURE);
      assertThat(statusOf(dto.documentId()))
          .as("the row is retryably pending")
          .isEqualTo("DELETE_REQUESTED");
    }

    // --- Garage reachable: the bounded sweep completes the pending row exactly once.
    Fixtures healed = wireFixtures();
    int completed = healed.delete.sweepPendingCleanup(10);
    assertThat(completed)
        .as("the sweep completes the pending row after the transient outage")
        .isEqualTo(1);
    assertThat(statusOf(dto.documentId())).isEqualTo("DELETED");
  }

  // -------------------------------------------------------------------------------------------

  /** A fresh tenant recorded in the {@code tenants} table (real schema, tenant-scoped). */
  private UUID freshTenant() {
    UUID tenant = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')",
        tenant,
        "tenant-" + tenant.toString().substring(0, 8));
    return tenant;
  }

  /** A real knowledge base row for the tenant (the FK the documents reference). */
  private UUID insertKnowledgeBase(UUID tenant) {
    UUID kb = UUID.randomUUID();
    jdbc.update(
        "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES (?, ?, ?, ?)",
        kb,
        tenant,
        "Integration knowledge base",
        "nomic-embed-text");
    return kb;
  }

  /** A valid upload descriptor for the fixed payload (declared checksum matching the bytes). */
  private ValidatedUpload validUpload(String declaredChecksum) {
    return new ValidatedUpload(
        "report.pdf",
        DocumentContentType.from("application/pdf"),
        PAYLOAD.length,
        declaredChecksum,
        false,
        Optional.empty());
  }

  private int rowCount() {
    Integer count = jdbc.queryForObject("SELECT count(*) FROM documents", Integer.class);
    return count == null ? 0 : count;
  }

  private int eventCount() {
    Integer count = jdbc.queryForObject("SELECT count(*) FROM outbox_events", Integer.class);
    return count == null ? 0 : count;
  }

  private int objectCount(UUID tenant) {
    return listKeys("documents/" + tenant.toString() + "/").size();
  }

  private String statusOf(UUID documentId) {
    return jdbc.queryForObject(
        "SELECT status FROM documents WHERE id = ?", String.class, documentId);
  }

  private String rowSha256(UUID documentId) {
    return jdbc.queryForObject(
        "SELECT sha256 FROM documents WHERE id = ?", String.class, documentId);
  }

  private int uploadAuditCount(UUID tenantId) {
    Integer count =
        jdbc.queryForObject(
            "SELECT count(*) FROM audit_events WHERE tenant_id = ? AND action = 'UPLOAD'",
            Integer.class,
            tenantId);
    return count == null ? 0 : count;
  }

  private int auditCount(UUID documentId) {
    Integer count =
        jdbc.queryForObject(
            "SELECT count(*) FROM audit_events WHERE resource_id = ? AND action = 'DELETE'",
            Integer.class,
            documentId);
    return count == null ? 0 : count;
  }

  private static void garageUp() throws InterruptedException {
    if (!garage.isRunning()) {
      garage.start();
    }
    awaitBucket();
  }

  private static void assureGarageUp() {
    if (!garage.isRunning()) {
      garage.start();
    }
    awaitBucket();
  }

  /** Bounded {@code headBucket} — the pre-check that the bucket is up (S10-02A). */
  private static void awaitBucket() {
    S3Client client = buildClient(currentEndpoint(), 5_000, 30_000, 3);
    long deadline = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(60);
    while (true) {
      try {
        client.headBucket(
            software.amazon.awssdk.services.s3.model.HeadBucketRequest.builder()
                .bucket(BUCKET)
                .build());
        return;
      } catch (Exception exception) {
        if (System.currentTimeMillis() > deadline) {
          throw new IllegalStateException(
              "Garage did not become ready after the restart", exception);
        }
        try {
          Thread.sleep(500);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          throw new IllegalStateException("awaitBucket interrupted", interrupted);
        }
      }
    }
  }

  private static List<String> listKeys(String prefix) {
    S3Client client = buildClient(currentEndpoint(), 5_000, 30_000, 3);
    List<String> keys = new ArrayList<>();
    String token = null;
    do {
      ListObjectsV2Request.Builder builder =
          ListObjectsV2Request.builder().bucket(BUCKET).prefix(prefix).maxKeys(100);
      if (token != null) {
        builder.continuationToken(token);
      }
      ListObjectsV2Response response = client.listObjectsV2(builder.build());
      for (S3Object object : response.contents()) {
        if (object != null && object.key() != null && !object.key().isBlank()) {
          keys.add(object.key());
        }
      }
      token = response.isTruncated() ? response.nextContinuationToken() : null;
    } while (token != null);
    return keys;
  }

  private static Optional<HeadObjectResponse> rawHeadObject(String key) {
    S3Client client = buildClient(currentEndpoint(), 5_000, 30_000, 3);
    try {
      HeadObjectResponse response =
          client.headObject(HeadObjectRequest.builder().bucket(BUCKET).key(key).build());
      return Optional.of(response);
    } catch (Exception exception) {
      // A missing object is a legitimate outcome — never an error here; anything else is loud.
      String message = exception.getMessage() == null ? "" : exception.getMessage();
      if (exception instanceof software.amazon.awssdk.services.s3.model.NoSuchKeyException
          || message.contains("NoSuchKey")
          || message.contains("NotFound")) {
        return Optional.empty();
      }
      throw new IllegalStateException(
          "raw head on " + key + " failed (not a missing object)", exception);
    }
  }

  private static S3Client rawClient() {
    return buildClient(currentEndpoint(), 5_000, 30_000, 3);
  }

  /** The current endpoint — only readable while the container is started. */
  private static String currentEndpoint() {
    return "http://" + garage.getHost() + ":" + garage.getMappedPort(3900);
  }

  /**
   * The production singleton wiring ({@code StorageClientConfiguration}) with bounded timeouts —
   * the exact shape the adapter runs in the app.
   */
  private static S3Client buildClient(
      String endpoint, int connectTimeoutMs, int socketTimeoutMs, int maxAttempts) {
    return S3Client.builder()
        .endpointOverride(URI.create(endpoint))
        .region(Region.of("garage"))
        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
        .credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
        .httpClientBuilder(
            Apache5HttpClient.builder()
                .connectionTimeout(java.time.Duration.ofMillis(connectTimeoutMs))
                .socketTimeout(java.time.Duration.ofMillis(socketTimeoutMs)))
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .overrideConfiguration(
            ClientOverrideConfiguration.builder()
                .retryStrategy(StandardRetryStrategy.builder().maxAttempts(maxAttempts).build())
                .build())
        .build();
  }

  private static S3Client stallClient(int port) {
    return S3Client.builder()
        .endpointOverride(URI.create("http://127.0.0.1:" + port))
        .region(Region.of("garage"))
        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
        .credentialsProvider(
            StaticCredentialsProvider.create(AwsBasicCredentials.create(ACCESS_KEY, SECRET_KEY)))
        .httpClientBuilder(
            Apache5HttpClient.builder()
                .connectionTimeout(java.time.Duration.ofMillis(5_000))
                .socketTimeout(java.time.Duration.ofMillis(2_000)))
        .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
        .overrideConfiguration(
            ClientOverrideConfiguration.builder()
                .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build())
                .build())
        .build();
  }

  private Fixtures wireFixtures() {
    return wireFixtures(currentEndpoint());
  }

  private Fixtures wireFixtures(String endpoint) {
    // Wired exactly like production (StorageClientConfiguration / StorageAdapterConfiguration): a
    // bounded-retry client for the non-streaming operations and a single-attempt client for the
    // streaming put — the SDK cannot re-read the caller's non-re-readable stream, and a retried
    // put would re-send an empty body and report a terminal failure for a transient condition.
    S3Client client = buildClient(endpoint, 5_000, 30_000, 3);
    S3Client putClient = buildClient(endpoint, 5_000, 30_000, 1);
    GarageS3Adapter adapter = new GarageS3Adapter(client, putClient, BUCKET);
    DocumentObjectStorageService storage = new DocumentObjectStorageService(adapter);
    OutboxService outboxService = new OutboxService(outbox);
    AuditService auditService = new AuditService(audit);
    DocumentUploadCommitter uploadCommitter =
        new DocumentUploadCommitter(documents, outboxService, auditService);
    DocumentService upload =
        new DocumentService(
            documents,
            outboxService,
            null,
            storage,
            uploadCommitter,
            new KnowledgeBaseRepository(jdbc));
    DocumentTransitionService transitions = new DocumentTransitionService(documents);
    DocumentDeleteCommitter deleteCommitter =
        new DocumentDeleteCommitter(transitions, chunks, auditService);
    DocumentDeleteService delete =
        new DocumentDeleteService(documents, transitions, storage, deleteCommitter);
    ObjectStorageDocumentPayloadStore payloadStore =
        new ObjectStorageDocumentPayloadStore(documents, adapter);
    return new Fixtures(adapter, storage, upload, delete, payloadStore, transitions);
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(bytes));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is required", exception);
    }
  }

  /**
   * A local socket that accepts and never answers — the S07-06H network-timeout shape. Each test
   * that uses it closes it.
   */
  private static final class StallServer implements AutoCloseable {
    private final ServerSocket server;
    private final Thread acceptThread;

    StallServer() throws IOException {
      server = new ServerSocket(0);
      acceptThread =
          new Thread(
              () -> {
                try (Socket ignored = server.accept()) {
                  // Hold the connection open forever — never answer, never close.
                  while (true) {
                    Thread.sleep(60_000);
                  }
                } catch (InterruptedException ignored) {
                  // The server is closed — exit the thread.
                } catch (IOException exception) {
                  // The server is closed — exit the thread.
                }
              },
              "stall-server");
      acceptThread.setDaemon(true);
      acceptThread.start();
    }

    int port() {
      return server.getLocalPort();
    }

    @Override
    public void close() throws IOException {
      try {
        server.close();
      } catch (IOException ignored) {
        // The thread exits on its own.
      }
      acceptThread.interrupt();
    }
  }

  /** The wired services for one test — built fresh after each Garage restart. */
  private record Fixtures(
      GarageS3Adapter adapter,
      DocumentObjectStorageService storage,
      DocumentService upload,
      DocumentDeleteService delete,
      ObjectStorageDocumentPayloadStore payloadStore,
      DocumentTransitionService transitions) {}
}
