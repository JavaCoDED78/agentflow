package com.example.agentflow.config.props;

import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Producer client reliability tuning (S06-09). All values have safe defaults so a profile only
 * needs to set {@code enabled} and {@code bootstrap-servers} to start forwarding events.
 */
@Validated
public record KafkaProducerProps(
    /**
     * Whether the outbound producer adapter is active. {@code false} by default so the skeleton
     * boots without Kafka (S01-02); set {@code true} in a profile once a reachable {@code
     * bootstrap-servers} is supplied (local / kubernetes). When false the outbox publisher's {@link
     * com.example.agentflow.messaging.application.MessageDeliverer} stays un-wired and rows stay
     * {@code PENDING}, never lost.
     */
    @DefaultValue("false") boolean enabled,

    /**
     * The broker contact point, bound from {@code agentflow.kafka.producer.bootstrap-servers}
     * (typically {@code ${AGENTFLOW_KAFKA_BOOTSTRAP:...}} from the environment). The value here is
     * only a local development placeholder and must be overridden for any real deployment; it is
     * only read when {@code enabled} is {@code true}.
     */
    @DefaultValue("localhost:9092") String bootstrapServers,

    /**
     * Number of replicas that must acknowledge a write before it is considered successful (Kafka
     * {@code acks}). {@code all} is the safest: the broker confirms only once every in-sync replica
     * holds the record, so a delivered envelope is durable before the publisher marks it {@code
     * SENT}.
     */
    @DefaultValue("all") String acks,

    /**
     * Maximum time, in seconds, the producer waits for a send to complete before the outcome is
     * treated as <b>ambiguous</b> (Kafka {@code delivery.timeout.ms}, converted to milliseconds).
     * An ambiguous outcome is never marked delivered: the row is re-published at a bounded-backoff
     * instant (S06-08 / S06-11). The value must be at least {@code linger.ms + request.timeout.ms}
     * (Kafka rejects a smaller {@code delivery.timeout.ms}); 60 s leaves comfortable margin over
     * the Kafka defaults (linger 5 ms + request.timeout 30 s).
     */
    @DefaultValue("60")
        @Min(
            value = 1,
            message = "agentflow.kafka.producer.delivery-timeout-seconds must be at least 1")
        long deliveryTimeoutSeconds,

    /**
     * Number of times a request-failed fault is retried internally by the producer (Kafka {@code
     * retries}). Combined with the publisher's own bounded retry (S06-07); not a promise of
     * exactly-once delivery.
     */
    @DefaultValue("3")
        @Min(value = 0, message = "agentflow.kafka.producer.retries must be non-negative")
        int retries,

    /** Pause, in milliseconds, between internal retries (Kafka {@code retry.backoff.ms}). */
    @DefaultValue("100")
        @Min(value = 0, message = "agentflow.kafka.producer.retry-backoff-ms must be non-negative")
        long retryBackoffMs,

    /**
     * Size, in bytes, of the batch of records sent in one request (Kafka {@code batch.size}). Small
     * batches keep poll latency low; larger batches improve throughput.
     */
    @DefaultValue("16384")
        @Min(value = 1, message = "agentflow.kafka.producer.batch-size must be at least 1")
        int batchSize,

    /**
     * Time, in milliseconds, the producer waits before sending a batch (Kafka {@code linger.ms}). A
     * small value keeps envelopes on the move; a larger value batches more per request.
     */
    @DefaultValue("5")
        @Min(value = 0, message = "agentflow.kafka.producer.linger-ms must be non-negative")
        long lingerMs,

    /**
     * Total bytes the producer buffers for in-flight requests (Kafka {@code buffer.memory}).
     * Bounded so a slow broker cannot grow the buffer without limit.
     */
    @DefaultValue("33554432")
        @Min(value = 1, message = "agentflow.kafka.producer.buffer-memory must be at least 1")
        int bufferMemory,

    /**
     * Compression codec for produced records (Kafka {@code compression.type}). {@code none} by
     * default; enable {@code gzip}/{@code snappy}/{@code lz4} to reduce network volume.
     */
    @DefaultValue("none") String compressionType) {

  /**
   * @return whether the outbound producer adapter is active (default {@code false})
   */
  public boolean isEnabled() {
    return enabled();
  }

  /**
   * @return the broker contact point (default {@code "localhost:9092"})
   */
  public String getBootstrapServers() {
    return bootstrapServers();
  }

  /**
   * @return the acks mode (default {@code "all"})
   */
  public String getAcks() {
    return acks();
  }

  /**
   * @return the delivery timeout in seconds (default {@code 60})
   */
  public long getDeliveryTimeoutSeconds() {
    return deliveryTimeoutSeconds();
  }

  /**
   * @return the number of internal retries (default {@code 3})
   */
  public int getRetries() {
    return retries();
  }

  /**
   * @return the retry backoff pause in milliseconds (default {@code 100})
   */
  public long getRetryBackoffMs() {
    return retryBackoffMs();
  }

  /**
   * @return the batch size in bytes (default {@code 16384})
   */
  public int getBatchSize() {
    return batchSize();
  }

  /**
   * @return the linger time in milliseconds (default {@code 5})
   */
  public long getLingerMs() {
    return lingerMs();
  }

  /**
   * @return the buffer memory bound in bytes (default {@code 33554432}, 32 MiB)
   */
  public int getBufferMemory() {
    return bufferMemory();
  }

  /**
   * @return the compression codec (default {@code "none"})
   */
  public String getCompressionType() {
    return compressionType();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static KafkaProducerProps defaults() {
    return new KafkaProducerProps(
        false, "localhost:9092", "all", 60, 3, 100, 16_384, 5, 33_554_432, "none");
  }

  /**
   * @return a copy of this instance with enabled replaced by the given value
   */
  public KafkaProducerProps withEnabled(boolean enabled) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with bootstrapServers replaced by the given value
   */
  public KafkaProducerProps withBootstrapServers(String bootstrapServers) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with acks replaced by the given value
   */
  public KafkaProducerProps withAcks(String acks) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with deliveryTimeoutSeconds replaced by the given value
   */
  public KafkaProducerProps withDeliveryTimeoutSeconds(long deliveryTimeoutSeconds) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with retries replaced by the given value
   */
  public KafkaProducerProps withRetries(int retries) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with retryBackoffMs replaced by the given value
   */
  public KafkaProducerProps withRetryBackoffMs(long retryBackoffMs) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with batchSize replaced by the given value
   */
  public KafkaProducerProps withBatchSize(int batchSize) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with lingerMs replaced by the given value
   */
  public KafkaProducerProps withLingerMs(long lingerMs) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with bufferMemory replaced by the given value
   */
  public KafkaProducerProps withBufferMemory(int bufferMemory) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }

  /**
   * @return a copy of this instance with compressionType replaced by the given value
   */
  public KafkaProducerProps withCompressionType(String compressionType) {
    return new KafkaProducerProps(
        enabled,
        bootstrapServers,
        acks,
        deliveryTimeoutSeconds,
        retries,
        retryBackoffMs,
        batchSize,
        lingerMs,
        bufferMemory,
        compressionType);
  }
}
