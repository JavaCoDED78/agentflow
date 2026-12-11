package com.example.agentflow.messaging.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.OutboxPublisherService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.example.agentflow.messaging.persistence.OutboxEventRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Integration test for the outbox publisher production driver ({@link OutboxPublisherLifecycle},
 * S06-07 / S06-08) on <b>real services</b>: a real Flyway-migrated PostgreSQL (the compose-pinned
 * {@code pgvector/pgvector:0.8.6-pg18} image) and a real KRaft broker on the same {@code
 * apache/kafka} image as Compose ({@code apache/kafka:4.3.1}, the {@code KafkaMessageDelivererIT}
 * precedent). The whole production path runs: a committed outbox row, the driver's poll loop, the
 * {@link OutboxPublisherService} poll mechanics (claim fence, ack-bound {@code SENT} marking) and
 * the {@link com.example.agentflow.messaging.worker.KafkaMessageDeliverer} send.
 *
 * <p>Proven:
 *
 * <ul>
 *   <li>the driver moves a committed row {@code PENDING -> SENT} (and stamps {@code published_at})
 *       and the record lands on the topic with its per-aggregate key and the {@code envelope-v1}
 *       envelope as its value (the business payload nested inside) — the driver is what makes the
 *       S06-07 poll happen in a running application at all;
 *   <li>event-id idempotence on duplicate publish (the S06-07 contract): a second poll after the
 *       row is {@code SENT} re-publishes nothing — the claim fence keeps a delivered row delivered
 *       exactly once per row, so a duplicate poll is a no-op, never a second envelope.
 * </ul>
 *
 * <p>No Spring context is booted: the lifecycle, the publisher and the deliverer are wired by hand
 * exactly as the container would wire them (the gates are asserted separately in {@code
 * OutboxPublisherLifecycleTest}), so the test proves the runtime path, not the bean graph.
 */
@Testcontainers
class OutboxPublisherLifecycleIT {

  private static final DockerImageName KAFKA_IMAGE =
      DockerImageName.parse("apache/kafka:4.3.1").asCompatibleSubstituteFor("apache/kafka");

  /** The versioned topic the workflow-run envelope is published to (the live backlog's topic). */
  private static final String TOPIC = "agentflow.workflow.run-requested.v1";

  private static final String EVENT_TYPE = "workflow.run.requested.v1";

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  @Container static final KafkaContainer kafka = new KafkaContainer(KAFKA_IMAGE);

  private JdbcTemplate jdbc;
  private OutboxEventRepository repository;
  private UUID tenantId;

  @BeforeEach
  void migrateSchemaAndSeedTenant() {
    // The same programmatic Flyway API + migration location as the app's FlywayMigrate entry
    // point, so the test migrates exactly the schema the running service expects.
    Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("classpath:migrations")
        .load()
        .migrate();
    DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(dataSource);
    repository = new OutboxEventRepository(jdbc);
    // A valid tenant row (outbox_events.tenant_id has a FK to tenants(id)); the insert is
    // idempotent (ON CONFLICT), so the fixture can run once per test method without colliding.
    jdbc.update(
        "INSERT INTO tenants (id, slug) VALUES (?, ?) ON CONFLICT (slug) DO NOTHING",
        UUID.randomUUID(),
        "tenant-publisher-lifecycle-it");
    tenantId =
        jdbc.queryForObject(
            "SELECT id FROM tenants WHERE slug = 'tenant-publisher-lifecycle-it'", UUID.class);
  }

  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void the_driver_publishes_a_committed_event_and_marks_it_sent() throws Exception {
    OutboxEvent event = seedEvent();
    assertThat(statusOf(event.id())).isEqualTo("PENDING");

    try (KafkaMessageDeliverer deliverer = deliverer()) {
      OutboxPublisherService service =
          new OutboxPublisherService(repository, deliverer, null, properties());
      OutboxPublisherLifecycle lifecycle =
          new OutboxPublisherLifecycle(service, properties(), new SimpleMeterRegistry());

      lifecycle.start();
      try {
        assertThat(awaitStatus(event.id(), "SENT", 30))
            .as("the driver published the committed row within the bound")
            .isTrue();
      } finally {
        lifecycle.stop();
      }
      assertThat(lifecycle.isRunning()).isFalse();
    }

    // ack-bound marking (S06-08): the broker confirmed, so the row is SENT and published_at is set
    assertThat(statusOf(event.id())).isEqualTo("SENT");
    assertThat(publishedAtOf(event.id())).isNotNull();

    // the envelope landed on the topic with its per-aggregate key and the envelope-v1 wire
    // contract (the business payload nested as its payload object — S16-02 WS6)
    try (KafkaConsumer<String, String> consumer = consumer()) {
      consumer.subscribe(List.of(TOPIC));
      ConsumerRecord<String, String> record = awaitRecord(consumer, event.payloadJson());
      assertThat(record.topic()).isEqualTo(TOPIC);
      assertThat(record.key()).isEqualTo(event.eventKey());
      var envelope = MAPPER.readTree(record.value());
      assertThat(envelope.path("eventId").asText()).isEqualTo(event.eventId().toString());
      assertThat(envelope.path("eventType").asText()).isEqualTo("workflow.run-requested.v1");
      assertThat(envelope.path("schemaVersion").asText()).isEqualTo("1.0.0");
      assertThat(envelope.path("payload")).isEqualTo(MAPPER.readTree(event.payloadJson()));
    }
  }

  @Test
  @Timeout(value = 120, unit = TimeUnit.SECONDS)
  void a_duplicate_poll_never_republishes_a_sent_event() throws Exception {
    OutboxEvent event = seedEvent();

    try (KafkaMessageDeliverer deliverer = deliverer()) {
      OutboxPublisherService service =
          new OutboxPublisherService(repository, deliverer, null, properties());
      OutboxPublisherLifecycle lifecycle =
          new OutboxPublisherLifecycle(service, properties(), new SimpleMeterRegistry());

      // The driver drains the row (PENDING -> SENT), then the lifecycle stops.
      lifecycle.start();
      try {
        assertThat(awaitStatus(event.id(), "SENT", 30)).isTrue();
      } finally {
        lifecycle.stop();
      }

      // A duplicate poll afterwards (the S06-07 event-id idempotence contract) re-publishes
      // nothing: the row is SENT, the claim fence never matches it again.
      assertThat(service.pollOnce()).isZero();
      assertThat(service.pollOnce()).isZero();
      assertThat(statusOf(event.id())).isEqualTo("SENT");
    }

    // exactly one envelope for this event on the topic — the duplicate polls added nothing
    try (KafkaConsumer<String, String> consumer = consumer()) {
      consumer.subscribe(List.of(TOPIC));
      long delivered = countRecordsFor(consumer, event.payloadJson(), 5);
      assertThat(delivered)
          .as("the event was published exactly once despite the duplicate polls")
          .isEqualTo(1L);
    }
  }

  // ---- fixtures ─────────────────────────────────────────────────────────────

  /** Commits a fresh PENDING envelope through the real outbox write path. */
  private OutboxEvent seedEvent() {
    UUID runId = UUID.randomUUID();
    OutboxEvent event =
        OutboxEvent.pending(
            UUID.randomUUID(),
            UUID.randomUUID(),
            EVENT_TYPE,
            TOPIC,
            "workflow_run",
            runId,
            tenantId,
            "{\"runId\":\"" + runId + "\"}",
            null);
    repository.insert(event);
    return event;
  }

  /** The production wiring, hand-built: the real deliverer over the Testcontainers broker. */
  private KafkaMessageDeliverer deliverer() {
    return new KafkaMessageDeliverer(producerProps(kafka.getBootstrapServers(), 60_000L), 60_000L);
  }

  /** Typed properties with the production-floor cadence (100 ms) so the test drains fast. */
  private static AgentFlowProperties properties() {
    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");
    properties =
        properties.withOutbox(
            properties
                .getOutbox()
                .withPublisher(properties.getOutbox().getPublisher().withPollIntervalMs(100L)));
    return properties.withWorker(properties.getWorker().withShutdownTimeoutSeconds(5L));
  }

  private String statusOf(UUID id) {
    return jdbc.queryForObject("SELECT status FROM outbox_events WHERE id = ?", String.class, id);
  }

  private Object publishedAtOf(UUID id) {
    return jdbc.queryForObject(
        "SELECT published_at FROM outbox_events WHERE id = ?", Object.class, id);
  }

  /** Polls the row status until it reaches {@code expected} or the bound (seconds) elapses. */
  private boolean awaitStatus(UUID id, String expected, long timeoutSeconds)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
    while (System.nanoTime() < deadline) {
      if (expected.equals(statusOf(id))) {
        return true;
      }
      Thread.sleep(100L);
    }
    return false;
  }

  /** Consumes until a record carrying the given payload (nested in the envelope) appears. */
  private ConsumerRecord<String, String> awaitRecord(
      KafkaConsumer<String, String> consumer, String payload) {
    long deadline = System.currentTimeMillis() + 30_000L;
    while (System.currentTimeMillis() < deadline) {
      ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
      for (ConsumerRecord<String, String> record : records.records(TOPIC)) {
        if (carriesPayload(record.value(), payload)) {
          return record;
        }
      }
    }
    throw new AssertionError("no record with payload " + payload + " landed on " + TOPIC);
  }

  /** Counts the records carrying the given payload (nested in the envelope) over {@code polls}. */
  private long countRecordsFor(KafkaConsumer<String, String> consumer, String payload, int polls) {
    long matching = 0;
    for (int i = 0; i < polls; i++) {
      ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(1000));
      for (ConsumerRecord<String, String> record : records.records(TOPIC)) {
        if (carriesPayload(record.value(), payload)) {
          matching++;
        }
      }
    }
    return matching;
  }

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * @param recordValue the wire value (the envelope-v1 envelope composed by the deliverer)
   * @param payloadJson the business payload the envelope must nest
   * @return whether the record's envelope nests exactly the given payload
   */
  private static boolean carriesPayload(String recordValue, String payloadJson) {
    try {
      return MAPPER.readTree(recordValue).path("payload").equals(MAPPER.readTree(payloadJson));
    } catch (Exception notJson) {
      return false;
    }
  }

  /**
   * Producer properties pointing at the Testcontainers broker (the {@code KafkaMessageDelivererIT}
   * shape): acks=all, string serializers, bounded delivery timeout.
   */
  private static Map<String, Object> producerProps(
      String bootstrapServers, long deliveryTimeoutMs) {
    Map<String, Object> props = new HashMap<>();
    props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
    props.put(ProducerConfig.ACKS_CONFIG, "all");
    props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, (int) deliveryTimeoutMs);
    return props;
  }

  /**
   * A consumer that joins a unique group, starts at the earliest offset and never auto-commits, so
   * the poll returns every record on the topic exactly once (the {@code KafkaMessageDelivererIT}
   * shape).
   */
  private KafkaConsumer<String, String> consumer() {
    Properties props = new Properties();
    props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers());
    props.put(ConsumerConfig.GROUP_ID_CONFIG, "outbox-publisher-lifecycle-it-" + UUID.randomUUID());
    props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
    props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
    props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
    return new KafkaConsumer<>(props);
  }
}
