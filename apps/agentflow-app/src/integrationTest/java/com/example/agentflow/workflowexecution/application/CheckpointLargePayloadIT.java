package com.example.agentflow.workflowexecution.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.storage.CreateObjectRequest;
import com.example.agentflow.storage.DeleteResult;
import com.example.agentflow.storage.ObjectListPage;
import com.example.agentflow.storage.ObjectMetadata;
import com.example.agentflow.storage.ObjectReference;
import com.example.agentflow.storage.ObjectStorageErrorCode;
import com.example.agentflow.storage.ObjectStorageException;
import com.example.agentflow.storage.ObjectStoragePort;
import com.example.agentflow.storage.OpenedObject;
import com.example.agentflow.workflowdefinition.domain.WorkflowDefinition;
import com.example.agentflow.workflowdefinition.persistence.WorkflowDefinitionRepository;
import com.example.agentflow.workflowdefinition.persistence.WorkflowVersionRepository;
import com.example.agentflow.workflowexecution.domain.WorkflowStepState;
import com.example.agentflow.workflowexecution.persistence.CheckpointSnapshot;
import com.example.agentflow.workflowexecution.persistence.WorkflowRunRepository;
import com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepository;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * S07-07 large-payload checkpoint path — over real SQL.
 *
 * <p>Runs a real PostgreSQL testcontainer with Flyway and exercises the external-reference path end
 * to end: a step that outgrows the inline bound is written to object storage, only its reference is
 * kept in the row, the stored bytes are verified (size + SHA-256) before they are returned, a stale
 * fence deletes the uploaded object before it is left untracked, and a foreign tenant cannot see
 * the row or the bytes. The port is a small in-memory fake: it implements the full contract,
 * validates the declared length and checksum the same way a real adapter does, and stores the bytes
 * for the round trip.
 */
class CheckpointLargePayloadIT {

  private static final String DEFAULT_BUCKET = "test-bucket";
  private static final int LARGE_BYTES = 5_000;

  static final PostgreSQLContainer POSTGRES =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  private static JdbcTemplate jdbc;
  private static WorkflowDefinitionRepository definitionRepository;
  private static WorkflowVersionRepository versionRepository;
  private static WorkflowRunRepository runRepository;
  private static WorkflowStepRunRepository stepRepository;
  private static AgentFlowProperties properties;
  private static FakeInMemoryPort port;
  private static CheckpointAdapter adapter;

  @BeforeAll
  static void startDatabaseAndWire() {
    POSTGRES.start();

    Flyway.configure()
        .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
        .locations("classpath:migrations")
        .load()
        .migrate();

    properties = AgentFlowProperties.defaults("agentflow-app");
    // A tiny inline bound so a few hundred characters take the external path.
    properties =
        properties
            .withCheckpoint(properties.getCheckpoint().withMaxInlineBytes(64))
            .withExecution(properties.getExecution().withMaxOutputBytes(1_000_000L));

    jdbc = new JdbcTemplate(dataSource());
    definitionRepository = new WorkflowDefinitionRepository(jdbc);
    versionRepository = new WorkflowVersionRepository(jdbc);
    runRepository = new WorkflowRunRepository(jdbc);
    stepRepository = new WorkflowStepRunRepository(jdbc);

    port = new FakeInMemoryPort();
    adapter = new CheckpointAdapter(stepRepository, properties, port);
  }

  @AfterAll
  static void stopDatabase() {
    POSTGRES.stop();
  }

  @BeforeEach
  void resetPort() {
    port.reset();
  }

  private static DataSource dataSource() {
    DriverManagerDataSource ds = new DriverManagerDataSource();
    ds.setUrl(POSTGRES.getJdbcUrl());
    ds.setUsername(POSTGRES.getUsername());
    ds.setPassword(POSTGRES.getPassword());
    return ds;
  }

  @Test
  void large_output_is_externalized_and_verified_on_load_over_real_sql() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);
    stepRepository.createStep(runId, tenant, "a", 1, "it@agentflow");
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.PENDING, 1, WorkflowStepState.RUNNING);
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.RUNNING, 1, WorkflowStepState.SUCCEEDED);

    String payload = payloadOf(LARGE_BYTES, "large-output");
    adapter.saveCheckpoint(tenant, runId, "a", 1, "v1", payload);

    // The row carries the reference, never the content: the CHECK constraint forbids both.
    CheckpointSnapshot snapshot = stepRepository.findCheckpoint(tenant, runId, "a").orElseThrow();
    assertThat(snapshot.outputInline()).isNull();
    assertThat(snapshot.ref()).isPresent();
    assertThat(snapshot.schemaVersion()).isEqualTo("v1");

    // The reference resolves through the real port and the bytes are verified before they land.
    Map<String, String> outputs = adapter.loadExternalOutputs(tenant, runId, "v1");
    assertThat(outputs).containsExactly(Map.entry("a", payload));

    // The object is present under the checkpoint key and canReuse reads it back.
    ObjectReference ref = snapshot.ref().orElseThrow();
    assertThat(ref.key()).startsWith("checkpoints/" + tenant + "/" + runId + "/");
    assertThat(port.has(ref.key())).isTrue();
    assertThat(adapter.canReuseCheckpoint(tenant, runId, "a", "v1")).isTrue();
  }

  @Test
  void a_stale_lease_fence_deletes_the_uploaded_object_and_propagates() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);
    stepRepository.createStep(runId, tenant, "a", 1, "it@agentflow");
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.PENDING, 1, WorkflowStepState.RUNNING);
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.RUNNING, 1, WorkflowStepState.SUCCEEDED);

    String payload = payloadOf(LARGE_BYTES, "orphan-attempt");

    // A stale fence (epoch 99) must not write the row — the fence check swallows the save.
    assertThatThrownBy(() -> adapter.saveCheckpoint(tenant, runId, "a", 99, "v2", payload))
        .isInstanceOf(com.example.agentflow.workflowexecution.domain.ConflictException.class);

    // The byte was uploaded but never written → it must not be left untracked.
    assertThat(port.keys()).isEmpty();

    // The row is unchanged: no reference, no inline, the stale fence propagates.
    CheckpointSnapshot snapshot = stepRepository.findCheckpoint(tenant, runId, "a").orElseThrow();
    assertThat(snapshot.outputInline()).isNull();
    assertThat(snapshot.ref()).isEmpty();
  }

  @Test
  void cross_tenant_read_is_indistinguishable_from_missing() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID other = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);
    stepRepository.createStep(runId, tenant, "a", 1, "it@agentflow");
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.PENDING, 1, WorkflowStepState.RUNNING);
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.RUNNING, 1, WorkflowStepState.SUCCEEDED);

    String payload = payloadOf(LARGE_BYTES, "cross-tenant");
    adapter.saveCheckpoint(tenant, runId, "a", 1, "v1", payload);

    // The foreign tenant sees nothing: neither the snapshot nor the external bytes.
    assertThat(stepRepository.findCheckpoint(other, runId, "a")).isEmpty();
    assertThat(adapter.loadExternalOutputs(other, runId, "v1")).isEmpty();
    assertThat(adapter.canReuseCheckpoint(other, runId, "a", "v1")).isFalse();

    // The foreign tenant's load must not touch the object — the key is not even resolved.
    assertThat(port.keys()).isNotEmpty();
  }

  @Test
  void load_external_outputs_ignores_a_stale_schema_checkpoint() throws Exception {
    UUID tenant = UUID.randomUUID();
    UUID runId = UUID.randomUUID();
    registerWorkflow(tenant, runId);
    stepRepository.createStep(runId, tenant, "a", 1, "it@agentflow");
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.PENDING, 1, WorkflowStepState.RUNNING);
    stepRepository.transition(
        runId, tenant, "a", WorkflowStepState.RUNNING, 1, WorkflowStepState.SUCCEEDED);

    String payload = payloadOf(LARGE_BYTES, "schema-drift");
    adapter.saveCheckpoint(tenant, runId, "a", 1, "v1", payload);

    // The current contract ("v2") does not match the stored schema ("v1") → nothing is offered.
    assertThat(adapter.loadExternalOutputs(tenant, runId, "v2")).isEmpty();
    // A matching contract loads the payload.
    assertThat(adapter.loadExternalOutputs(tenant, runId, "v1"))
        .containsExactly(Map.entry("a", payload));
  }

  // ── helpers ────────────────────────────────────────────────────────────────

  private static String payloadOf(int bytes, String seed) {
    // A deterministic, non-secret-shaped payload: it must survive CheckpointRedactor unchanged
    // (whitespace-free letters/dashes, no digit-dense runs — 13–19 digits matchs the credit-card
    // heuristic and would be redacted, which would break the byte-for-byte round trip). Pure-letter
    // text with a fixed seed keeps the inline-load and the large-payload assertions stable.
    StringBuilder value = new StringBuilder();
    while (value.length() < bytes) {
      value.append(seed).append("-payload-").append("a".repeat(32)).append(" ");
    }
    return value.substring(0, bytes);
  }

  private static UUID registerWorkflow(UUID tenant, UUID runId) {
    jdbc.update(
        "INSERT INTO tenants (id, slug, status) VALUES ((?)::uuid, ?, ?)",
        tenant.toString(),
        tenant.toString(),
        "ACTIVE");

    UUID workflowId =
        definitionRepository
            .insert(
                WorkflowDefinition.draft(tenant, "it-checkpoint", "it checkpoint", "it@agentflow"))
            .id();

    String graphJson =
        "{\"schemaVersion\":\"1.0.0\",\"nodes\":[{\"id\":\"a\",\"type\":\"NOOP\",\"config\":{\"result\":\"ok\"}}],\"edges\":[]}";
    String checksum = sha256Hex(graphJson);
    UUID versionId =
        versionRepository
            .create(tenant, workflowId, 1, graphJson, checksum, "it@agentflow")
            .orElseThrow()
            .id();
    versionRepository.activate(tenant, versionId, checksum);

    runRepository.create(runId, tenant, versionId, null, null, "it@agentflow");
    return runId;
  }

  private static String sha256Hex(String value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder();
      for (byte b : hash) {
        hex.append(String.format("%02x", b));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  // ── in-memory fake port ────────────────────────────────────────────────────

  /**
   * A full-contract, in-memory fake. It consumes the request stream, validates the declared length
   * and SHA-256 exactly like the real adapter does, stores the bytes, and returns the same
   * reference shape a real provider would.
   */
  static final class FakeInMemoryPort implements ObjectStoragePort {

    private final Map<String, byte[]> objects = new HashMap<>();

    void reset() {
      objects.clear();
    }

    boolean has(String key) {
      return objects.containsKey(key);
    }

    List<String> keys() {
      return new ArrayList<>(objects.keySet());
    }

    @Override
    public ObjectReference put(CreateObjectRequest request) throws ObjectStorageException {
      if (request == null) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.INVALID_REQUEST, "request must not be null");
      }
      String key = request.key();
      try (InputStream in = request.stream()) {
        byte[] bytes = in.readAllBytes();
        if (request.contentLength() != bytes.length) {
          throw new ObjectStorageException(
              ObjectStorageErrorCode.INVALID_REQUEST,
              "declared content length ("
                  + request.contentLength()
                  + ") must match the payload ("
                  + bytes.length
                  + ")");
        }
        String sha256 = sha256Hex(bytes);
        if (request.sha256() != null && !request.sha256().equalsIgnoreCase(sha256)) {
          throw new ObjectStorageException(
              ObjectStorageErrorCode.INVALID_REQUEST, "sha256 mismatch");
        }
        objects.put(key, bytes);
        return new ObjectReference(
            DEFAULT_BUCKET, key, request.contentType(), bytes.length, sha256);
      } catch (java.io.IOException e) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.UNAVAILABLE, "fake port read failed", e);
      }
    }

    @Override
    public OpenedObject get(String key) throws ObjectStorageException {
      byte[] bytes = objects.get(key);
      if (bytes == null) {
        throw new ObjectStorageException(
            ObjectStorageErrorCode.NOT_FOUND, "object not found: " + key);
      }
      ObjectMetadata metadata =
          new ObjectMetadata(
              DEFAULT_BUCKET,
              key,
              "application/octet-stream",
              bytes.length,
              sha256Hex(bytes),
              Instant.now(),
              "fake-etag");
      return new OpenedObject(metadata, new java.io.ByteArrayInputStream(bytes));
    }

    @Override
    public Optional<ObjectMetadata> head(String key) throws ObjectStorageException {
      byte[] bytes = objects.get(key);
      if (bytes == null) {
        return Optional.empty();
      }
      return Optional.of(
          new ObjectMetadata(
              DEFAULT_BUCKET,
              key,
              "application/octet-stream",
              bytes.length,
              sha256Hex(bytes),
              Instant.now(),
              "fake-etag"));
    }

    @Override
    public ObjectListPage list(String prefix, String cursor, int limit)
        throws ObjectStorageException {
      List<ObjectReference> items =
          objects.keySet().stream()
              .filter(k -> k.startsWith(prefix))
              .sorted()
              .map(
                  k -> {
                    byte[] bytes = objects.get(k);
                    return new ObjectReference(
                        DEFAULT_BUCKET,
                        k,
                        "application/octet-stream",
                        bytes.length,
                        sha256Hex(bytes));
                  })
              .limit(limit)
              .toList();
      boolean hasMore =
          objects.keySet().stream().filter(k -> k.startsWith(prefix)).count() > items.size();
      return new ObjectListPage(items, null, hasMore);
    }

    @Override
    public DeleteResult delete(String key) throws ObjectStorageException {
      byte[] removed = objects.remove(key);
      if (removed == null) {
        return DeleteResult.ALREADY_ABSENT;
      }
      return DeleteResult.DELETED;
    }

    private static String sha256Hex(byte[] bytes) {
      try {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(bytes);
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) {
          hex.append(String.format("%02x", b));
        }
        return hex.toString();
      } catch (NoSuchAlgorithmException e) {
        throw new IllegalStateException("SHA-256 unavailable", e);
      }
    }
  }
}
