package com.example.agentflow.messaging.worker;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.MessageDeliverer;
import com.example.agentflow.messaging.application.OutboxPublisherService;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.example.agentflow.messaging.persistence.OutboxEventRepository;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.AfterEach;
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
 * Commit-to-publish latency measurement (S14-16 follow-up, target 3 of the section 12.3 SLO check):
 * for a test load of ~20 events/sec the wall-clock from the outbox row's DB commit to the broker
 * acknowledgement (publish) must stay within a p95 budget.
 *
 * <p>This is a <b>measurement</b>, not a structural check: it drives the production polling
 * publisher ({@link OutboxPublisherService#pollOnce()}) over a real {@link KafkaMessageDeliverer}
 * against a real broker (Testcontainers, {@code apache/kafka:4.3.1} — the same pinned image the
 * rest of the messaging ITs use) and a real PostgreSQL. Events are committed at a fixed ~50 ms
 * cadence (20 events/sec); each measurement is the time between the commit of one outbox row and
 * the moment the production deliverer returns {@link MessageDeliverer.DeliverResult#DELIVERED} —
 * i.e. the broker confirmed the envelope. The p95 over all events is asserted against the SLO
 * budget ({@code ≤ 2 s}); the exact numbers (p50 / p95 / p99 / max / average cadence) are printed
 * as {@code MEASUREMENT} lines.
 *
 * <p>Honest scoping:
 *
 * <ul>
 *   <li>The measurement is on the local `api`-only fixture (real PostgreSQL + real Kafka in
 *       Testcontainers on this dev host) — a local, single-node, synchronous poll-loop cadence
 *       standing in for the operator's poll-loop wiring, not a production benchmark.
 *   <li>The budget is the section 12.3 baseline for the local demo system, not a production SLO.
 *   <li>The latency is measured from commit to broker ack (the honest proxy for "publish"); the
 *       publisher's own {@code SENT} mark (one DB write after the ack) is not part of the number.
 * </ul>
 */
@Testcontainers
class OutboxCommitToPublishLatencyIT {

  private static final DockerImageName KAFKA_IMAGE =
      DockerImageName.parse("apache/kafka:4.3.1").asCompatibleSubstituteFor("apache/kafka");

  private static final String EVENT_TYPE = "workflow.run.requested.v1";
  private static final String AGGREGATE_TYPE = "workflow_run";
  private static final long DELIVERY_TIMEOUT_MS = 60_000L;

  /** ~20 events/sec — one commit every {@code INSERT_INTERVAL_MS}. */
  private static final int EVENT_COUNT = 100;

  private static final long INSERT_INTERVAL_MS = 50L;

  /** The section 12.3 baseline budget for this target. */
  private static final long P95_BUDGET_MS = 2_000L;

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  @Container static final KafkaContainer kafka = new KafkaContainer(KAFKA_IMAGE);

  private String topic;
  private JdbcTemplate jdbc;
  private OutboxEventRepository outbox;

  /** eventId → commit instant, captured when the seeding INSERT returns (the commit). */
  private final Map<UUID, Long> commitTimes = new ConcurrentHashMap<>();

  /** eventId → broker-ack instant, captured by the timing wrapper around the real deliverer. */
  private final Map<UUID, Long> publishedTimes = new ConcurrentHashMap<>();

  @BeforeEach
  void bootRealPostgresAndSchema() {
    org.flywaydb.core.Flyway.configure()
        .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
        .locations("classpath:migrations")
        .load()
        .migrate();

    topic = "agentflow.workflow.run-requested.v1-" + UUID.randomUUID();
    DriverManagerDataSource ds =
        new DriverManagerDataSource(
            postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    jdbc = new JdbcTemplate(ds);
    outbox = new OutboxEventRepository(jdbc);

    // A tenant row so outbox_events.tenant_id (FK tenants.id) is satisfiable. ON CONFLICT keeps
    // the fixture re-runnable across tests in the JVM.
    jdbc.update(
        "INSERT INTO tenants (id, slug) VALUES (?, ?) ON CONFLICT (slug) DO NOTHING",
        UUID.randomUUID(),
        "tenant-latency-it");
  }

  @AfterEach
  void cleanup() {
    try {
      if (jdbc != null) {
        // Data isolation: drop the seeded rows (outbox_events first, keeping the tenant FK
        // intact) so the shared container never leaks them into other tests.
        jdbc.update("DELETE FROM outbox_events");
        jdbc.update("DELETE FROM tenants");
      }
    } finally {
      commitTimes.clear();
      publishedTimes.clear();
    }
  }

  /**
   * 100 events committed at ~20 events/sec through the real publisher and the real broker: the p95
   * of the commit-to-broker-ack latency stays within the 2 s budget.
   */
  @Test
  @Timeout(value = 180, unit = TimeUnit.SECONDS)
  void commit_to_publish_p95_stays_under_two_seconds_at_twenty_events_per_second()
      throws Exception {
    UUID tenant =
        jdbc.queryForObject("SELECT id FROM tenants WHERE slug = 'tenant-latency-it'", UUID.class);

    // The real production adapter, wrapped by a test-side timing decorator that records the
    // broker-ack instant for every DELIVERED envelope. The wrapper is the only thing added: the
    // real deliverer (acks=all) is on the publish path, unmodified.
    double averageCadenceMs;
    try (KafkaMessageDeliverer real =
        new KafkaMessageDeliverer(
            producerProps(kafka.getBootstrapServers()), DELIVERY_TIMEOUT_MS)) {
      MessageDeliverer timed =
          event -> {
            MessageDeliverer.DeliverResult result = real.deliver(event);
            if (result == MessageDeliverer.DeliverResult.DELIVERED) {
              publishedTimes.put(event.eventId(), System.nanoTime());
            }
            return result;
          };
      OutboxPublisherService publisher =
          new OutboxPublisherService(
              outbox, timed, null, AgentFlowProperties.defaults("agentflow-app"));

      // A dedicated poll thread drives the publisher at a bounded cadence — a stand-in for the
      // operator's poll-loop wiring. The single publisher instance is touched only here.
      Thread pollThread =
          new Thread(
              () -> {
                long deadline = System.currentTimeMillis() + 60_000L;
                while (publishedTimes.size() < EVENT_COUNT
                    && System.currentTimeMillis() < deadline) {
                  publisher.pollOnce();
                  try {
                    Thread.sleep(10);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                  }
                }
              },
              "outbox-latency-poll");
      pollThread.setDaemon(true);
      pollThread.start();

      // Commit one event every INSERT_INTERVAL_MS (~20 events/sec) — the test load the baseline
      // target names. The insert thread is the only writer; each INSERT commits in its own
      // autocommit transaction, and the commit instant is the moment the INSERT returns.
      long start = System.nanoTime();
      for (int i = 0; i < EVENT_COUNT; i++) {
        long target = start + (i + 1L) * INSERT_INTERVAL_MS * 1_000_000L;

        UUID runId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        UUID rowId =
            outbox.insert(
                OutboxEvent.pending(
                    UUID.randomUUID(),
                    eventId,
                    EVENT_TYPE,
                    topic,
                    AGGREGATE_TYPE,
                    runId,
                    tenant,
                    "{\"runId\":\"" + runId + "\"}",
                    null));
        // the commit instant: the INSERT returned, i.e. its transaction is durable
        commitTimes.put(eventId, System.nanoTime());

        long sleepNanos = target - System.nanoTime();
        if (sleepNanos > 0) {
          Thread.sleep(sleepNanos / 1_000_000L);
        }
      }

      long insertLoopEnd = System.nanoTime();

      // Wait for the tail to publish (bounded by the poll-thread's own deadline).
      long waitDeadline = System.currentTimeMillis() + 60_000L;
      while (publishedTimes.size() < EVENT_COUNT && System.currentTimeMillis() < waitDeadline) {
        Thread.sleep(50);
      }

      pollThread.interrupt();
      long totalNanos = insertLoopEnd - start;
      averageCadenceMs = totalNanos / 1_000_000.0 / EVENT_COUNT;
      System.out.println(
          "MEASUREMENT commit_to_publish: committed "
              + EVENT_COUNT
              + " events at an average ~"
              + Math.round(averageCadenceMs)
              + " ms cadence ("
              + Math.round(1000.0 / averageCadenceMs * 10.0) / 10.0
              + " events/sec).");
    }

    // Assert every event reached the broker (no loss, no stale PENDING row).
    assertThat(publishedTimes.size())
        .as("each seeded event must be broker-acked (published)")
        .isEqualTo(EVENT_COUNT);

    List<Long> latenciesMs = new ArrayList<>();
    for (var entry : commitTimes.entrySet()) {
      Long published = publishedTimes.get(entry.getKey());
      assertThat(published).isNotNull();
      latenciesMs.add((published - entry.getValue()) / 1_000_000L);
    }
    latenciesMs.sort(Long::compareTo);

    long p50 = latenciesMs.get((int) Math.floor(0.50 * (latenciesMs.size() - 1)));
    long p95 = latenciesMs.get((int) Math.ceil(0.95 * latenciesMs.size()) - 1);
    long p99 = latenciesMs.get((int) Math.ceil(0.99 * latenciesMs.size()) - 1);
    long max = latenciesMs.get(latenciesMs.size() - 1);
    System.out.println(
        "MEASUREMENT commit_to_publish: p50 = "
            + p50
            + " ms, p95 = "
            + p95
            + " ms, p99 = "
            + p99
            + " ms, max = "
            + max
            + " ms over "
            + latenciesMs.size()
            + " committed events.");

    assertThat(p95)
        .as("p95 of DB-commit → broker-ack latency must stay within the 2 s budget")
        .isLessThanOrEqualTo(P95_BUDGET_MS);

    // The load must actually BE the target shape (20 events/sec). Printed as a MEASUREMENT line;
    // asserted with slack for scheduling jitter (the floor is 18 events/sec, a ~10% tolerance
    // under the 20.0 target — anything lower means the loop under-loads and the measurement is
    // not the target shape).
    double eventsPerSec = 1000.0 / averageCadenceMs;
    System.out.println(
        "MEASUREMENT commit_to_publish: load = "
            + Math.round(eventsPerSec * 10.0) / 10.0
            + " events/sec (target 20.0).");
    assertThat(eventsPerSec)
        .as("load must be near the 20 events/sec target shape")
        .isGreaterThanOrEqualTo(18.0);
  }

  private static Map<String, Object> producerProps(String bootstrapServers) {
    Map<String, Object> props = new HashMap<>();
    props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
    props.put(ProducerConfig.ACKS_CONFIG, "all");
    props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, (int) DELIVERY_TIMEOUT_MS);
    return props;
  }
}
