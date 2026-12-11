package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Kafka consumer group-protocol tuning (S15-44). Bound from {@code agentflow.kafka.consumer.*}.
 *
 * <p>The three settings that decide whether a slow processing batch keeps the group membership or
 * loses it: {@code max.poll.interval.ms} is the bound on one poll pass (the worker's long-poll
 * timeout must stay under it — the worker validates the pair at construction), {@code
 * session.timeout.ms} is how long the group waits for a heartbeat before declaring the member dead,
 * and {@code heartbeat.interval.ms} is how often the member proves liveness. The defaults are the
 * Kafka client defaults; {@link #validate()} enforces the client's own liveness contract (the
 * heartbeat must be a third of the session timeout or less), so a misaligned trio fails the startup
 * loudly instead of surfacing as spurious rebalances under load.
 *
 * <p>The three settings are Kafka INT configurations: 32-bit values the client parses strictly — a
 * {@code Long} in the client properties throws {@code ConfigException} at consumer construction, so
 * the contract is typed {@code int} end to end (no cast at the put site, no silent narrowing).
 *
 * <p>{@code auto.offset.reset} is deliberately NOT a property here: the reset policy is a per-group
 * decision (docs/architecture/kafka-topics.md), made by each consumer in code with its reasoning
 * recorded — a generic property would invite {@code earliest} on a group that cannot safely replay.
 */
@Validated
public record KafkaConsumerProps(
    /**
     * Maximum time, in milliseconds, between two {@code poll} calls before the group protocol
     * considers the member failed (Kafka {@code max.poll.interval.ms}). The ingestion worker's
     * long-poll timeout ({@code agentflow.worker.ingestion-poll-timeout-ms}) must stay under this
     * bound — the worker fails the startup when the pair is misaligned.
     */
    @DefaultValue("300000")
        @Min(
            value = 1000,
            message = "agentflow.kafka.consumer.max-poll-interval-ms must be at least 1000")
        int maxPollIntervalMs,

    /**
     * The group-protocol session timeout, in milliseconds (Kafka {@code session.timeout.ms}): how
     * long the coordinator waits for a heartbeat before reassigning the member's partitions.
     */
    @DefaultValue("45000")
        @Min(
            value = 1000,
            message = "agentflow.kafka.consumer.session-timeout-ms must be at least 1000")
        int sessionTimeoutMs,

    /**
     * The heartbeat interval, in milliseconds (Kafka {@code heartbeat.interval.ms}): how often the
     * member proves liveness. Must be a third of the session timeout or less — the client's own
     * liveness contract, enforced by {@link #validate()}.
     */
    @DefaultValue("3000")
        @Min(
            value = 100,
            message = "agentflow.kafka.consumer.heartbeat-interval-ms must be at least 100")
        int heartbeatIntervalMs) {

  /**
   * Fail the startup loudly on a misaligned heartbeat/session pair (S15-44: a persistent config
   * error is never masked). A heartbeat of a third of the session timeout or less is the client's
   * liveness contract; a larger heartbeat delays failure detection past the session bound.
   *
   * @throws IllegalStateException when {@code heartbeat.interval.ms * 3 > session.timeout.ms}
   */
  public void validate() {
    if (heartbeatIntervalMs * 3 > sessionTimeoutMs) {
      throw new IllegalStateException(
          "agentflow.kafka.consumer.heartbeat-interval-ms must be a third of "
              + "agentflow.kafka.consumer.session-timeout-ms or less (the group-protocol liveness "
              + "contract) — a larger heartbeat delays failure detection past the session bound");
    }
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static KafkaConsumerProps defaults() {
    return new KafkaConsumerProps(300_000, 45_000, 3_000);
  }
}
