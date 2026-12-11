package com.example.agentflow.messaging.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.messaging.application.OutboxPublisherService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/**
 * DB-free tests for the outbox publisher poll-loop driver ({@link OutboxPublisherLifecycle},
 * S06-07): the property guards, the start/stop lifecycle, the swallow-and-continue resilience and
 * the bounded pass counters. The publisher itself is mocked — the loop contract (what the driver
 * owns) is asserted here; the poll mechanics are covered by {@code OutboxPublisherServiceTest} and
 * the real PostgreSQL/Kafka end-to-end by {@code OutboxPublisherLifecycleIT}.
 *
 * <p>Timing: the loop cadence is set far below the production floor (the {@code
 * WorkerLifecycleTest} precedent) so the loop takes several passes inside a short sleep; the
 * assertions are bounded (at-least / after-stop stability), never exact counts.
 */
class OutboxPublisherLifecycleTest {

  /**
   * A cadence far below the 100 ms production floor — the record does not validate, the binder
   * does.
   */
  private static final long TEST_CADENCE_MS = 50L;

  private final OutboxPublisherService publisher = mock(OutboxPublisherService.class);

  // ---- the guards ───────────────────────────────────────────────────────────

  @Test
  void the_class_is_guarded_by_the_kafka_producer_and_database_properties() {
    ConditionalOnProperty[] guards =
        OutboxPublisherLifecycle.class.getAnnotationsByType(ConditionalOnProperty.class);

    assertThat(guards).as("both role guards must be present").hasSize(2);
    // The loop runs only where the deliverer exists: the same gate that wires
    // KafkaMessageDeliverer.
    assertThat(guards)
        .anyMatch(
            guard ->
                "agentflow.kafka.producer".equals(guard.prefix())
                    && guard.name().length == 1
                    && "enabled".equals(guard.name()[0])
                    && "true".equals(guard.havingValue()));
    // And only where the outbox table is reachable (the loop claims and writes rows).
    assertThat(guards)
        .anyMatch(
            guard ->
                "agentflow.database".equals(guard.prefix())
                    && guard.name().length == 1
                    && "enabled".equals(guard.name()[0])
                    && "true".equals(guard.havingValue()));
  }

  // ---- the loop lifecycle ───────────────────────────────────────────────────

  @Test
  void start_then_stop_drives_the_poll_loop_and_stops_it() throws Exception {
    AtomicInteger passes = new AtomicInteger();
    when(publisher.pollOnce())
        .thenAnswer(
            invocation -> {
              passes.incrementAndGet();
              return 0;
            });
    OutboxPublisherLifecycle lifecycle = lifecycle(properties(), new SimpleMeterRegistry());

    assertThat(lifecycle.isRunning()).isFalse();

    lifecycle.start();
    assertThat(lifecycle.isRunning()).isTrue();
    Thread.sleep(350L);
    // several passes happened at the 50 ms test cadence (bounded: at least two)
    assertThat(passes.get()).isGreaterThanOrEqualTo(2);

    lifecycle.stop();
    assertThat(lifecycle.isRunning()).isFalse();

    // the loop stopped: no further passes after the stop
    int callsAfterStop = passes.get();
    Thread.sleep(250L);
    assertThat(passes.get()).isEqualTo(callsAfterStop);
  }

  @Test
  void stop_without_start_is_a_no_op() {
    OutboxPublisherLifecycle lifecycle = lifecycle(properties(), new SimpleMeterRegistry());

    lifecycle.stop(); // must not throw when never started

    assertThat(lifecycle.isRunning()).isFalse();
  }

  @Test
  void start_is_idempotent_a_running_loop_is_left_untouched() throws Exception {
    OutboxPublisherLifecycle lifecycle = lifecycle(properties(), new SimpleMeterRegistry());

    lifecycle.start();
    lifecycle.start(); // second start must not spawn a second loop or throw

    assertThat(lifecycle.isRunning()).isTrue();
    Thread.sleep(150L);
    verify(publisher, atLeast(1)).pollOnce();
    lifecycle.stop();
    assertThat(lifecycle.isRunning()).isFalse();
  }

  // ---- resilience ───────────────────────────────────────────────────────────

  @Test
  void a_failing_pass_is_swallowed_and_the_loop_survives() throws Exception {
    // the first pass fails (a busy database, a broker blip); every later pass succeeds
    when(publisher.pollOnce())
        .thenThrow(new RuntimeException("transient poll failure"))
        .thenReturn(0);
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    OutboxPublisherLifecycle lifecycle = lifecycle(properties(), meterRegistry);

    lifecycle.start();
    Thread.sleep(400L);

    // the loop survived the failing pass and kept polling
    verify(publisher, atLeast(3)).pollOnce();
    lifecycle.stop();

    assertThat(meterRegistry.find(OutboxPublisherLifecycle.PASS_FAILURES_METRIC).counter().count())
        .isOne();
    assertThat(meterRegistry.find(OutboxPublisherLifecycle.PASSES_METRIC).counter().count())
        .isGreaterThanOrEqualTo(1L);
  }

  // ---- the counters ─────────────────────────────────────────────────────────

  @Test
  void the_pass_counters_carry_no_labels() throws Exception {
    SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    OutboxPublisherLifecycle lifecycle = lifecycle(properties(), meterRegistry);

    lifecycle.start();
    Thread.sleep(150L);
    lifecycle.stop();

    assertThat(
            meterRegistry.find(OutboxPublisherLifecycle.PASSES_METRIC).counter().getId().getTags())
        .isEmpty();
    assertThat(
            meterRegistry
                .find(OutboxPublisherLifecycle.PASS_FAILURES_METRIC)
                .counter()
                .getId()
                .getTags())
        .isEmpty();
  }

  @Test
  void the_counters_are_skipped_when_no_registry_is_wired() throws Exception {
    // a null registry is valid (the DocumentOrphanSweepScheduler shape): no NPE, the loop runs
    OutboxPublisherLifecycle lifecycle = lifecycle(properties(), null);

    lifecycle.start();
    Thread.sleep(150L);
    lifecycle.stop();

    assertThat(lifecycle.isRunning()).isFalse();
    verify(publisher, atLeast(1)).pollOnce();
  }

  @Test
  void the_constructor_fails_loudly_without_the_publisher_service() {
    assertThatThrownBy(() -> new OutboxPublisherLifecycle(null, properties(), null))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("OutboxPublisherService");
  }

  // ---- fixtures ─────────────────────────────────────────────────────────────

  private OutboxPublisherLifecycle lifecycle(
      AgentFlowProperties properties, MeterRegistry meterRegistry) {
    return new OutboxPublisherLifecycle(publisher, properties, meterRegistry);
  }

  private static AgentFlowProperties properties() {
    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");
    properties =
        properties.withOutbox(
            properties
                .getOutbox()
                .withPublisher(
                    properties.getOutbox().getPublisher().withPollIntervalMs(TEST_CADENCE_MS)));
    // a 1 s drain ceiling keeps a hypothetical stuck pass from stalling the test
    properties = properties.withWorker(properties.getWorker().withShutdownTimeoutSeconds(1L));
    return properties;
  }
}
