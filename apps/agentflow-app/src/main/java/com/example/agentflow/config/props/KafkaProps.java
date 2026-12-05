package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Kafka producer settings (S06-09). Bound from {@code agentflow.kafka.*}.
 *
 * <p>These configure the outbound producer that forwards a claimed {@code outbox_events} envelope
 * to the broker ({@link com.example.agentflow.messaging.worker.KafkaMessageDeliverer}). They are
 * the standard Kafka producer client settings, documented by Spring Kafka, tuned for
 * <b>reliability</b> rather than throughput:
 *
 * <ul>
 *   <li><b>acks=all</b> &mdash; the broker only confirms once every in-sync replica has the record,
 *       so a delivered envelope is durable before the publisher marks it {@code SENT}.
 *   <li><b>delivery-timeout</b> &mdash; the total time a send waits for the broker to confirm
 *       before the outcome is treated as <b>ambiguous</b> (the broker may or may not hold it) and
 *       the row is re-published at a bounded-backoff instant &mdash; a duplicate, never a loss
 *       (at-least-once, ADR-003).
 *   <li><b>retries + retry-backoff</b> &mdash; the producer retries a request-failed fault
 *       internally; the publisher applies its own <i>bounded</i> retry on top, so a stuck broker
 *       drains slowly instead of forever (S06-07).
 *   <li><b>batching</b> ({@code batch-size}, {@code linger-ms}, {@code buffer-memory}) &mdash;
 *       records are grouped for efficiency; the values are generous but bounded so a poll never
 *       buffers unbounded work.
 * </ul>
 *
 * <p><b>Not a substitute for the overall PostgreSQL/Kafka transaction (invariant 3).</b> Kafka
 * transactions or {@code enable.idempotence} are <b>not</b> used as the end-to-end safety net:
 * delivery is at-least-once, and correctness comes from the transactional outbox (ADR-004) plus the
 * consumer-side inbox dedup (S06-10), never from exactly-once Kafka processing.
 *
 * <p>The producer is disabled by default (the skeleton boots without Kafka, S01-02); enable it with
 * {@code agentflow.kafka.producer.enabled=true} and a reachable {@code bootstrap-servers} in a
 * profile (local / kubernetes). The bootstrap servers carry a local placeholder default only for
 * development; it must be overridden from the environment for any real deployment.
 */
@Validated
public record KafkaProps(
    /**
     * @return the validated Kafka producer settings
     */
    @Valid @DefaultValue KafkaProducerProps producer) {

  /**
   * @return the validated Kafka producer settings
   */
  public KafkaProducerProps getProducer() {
    return producer();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static KafkaProps defaults() {
    return new KafkaProps(KafkaProducerProps.defaults());
  }

  /**
   * @return a copy of this instance with producer replaced by the given value
   */
  public KafkaProps withProducer(KafkaProducerProps producer) {
    return new KafkaProps(producer);
  }
}
