package com.example.agentflow.messaging.worker;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.KafkaProps;
import com.example.agentflow.config.props.KafkaSecurityProps;
import com.example.agentflow.messaging.application.CorrelationHeaders;
import com.example.agentflow.messaging.application.MessageDeliverer;
import com.example.agentflow.messaging.application.MessagingTracing;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import jakarta.annotation.PreDestroy;
import java.io.Closeable;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.NotEnoughReplicasException;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * Kafka-backed {@link MessageDeliverer} (S06-09): the transport adapter that forwards a claimed
 * outbox envelope to the broker with <b>reliable</b> send semantics.
 *
 * <p>The publisher (S06-07 / S06-08) never holds a database transaction across a network call, so
 * {@link #deliver} performs a single blocking send outside any transaction and classifies the
 * broker outcome so the publisher can apply its own bounded retry. It wires the standard Kafka
 * producer client settings from {@link KafkaProducerProps} (documented by Spring Kafka), tuned for
 * reliability:
 *
 * <ul>
 *   <li><b>acks=all</b> &mdash; the broker confirms only once every in-sync replica holds the
 *       record, so a delivered envelope is durable before the publisher marks it {@code SENT}.
 *   <li><b>delivery-timeout</b> &mdash; the total time a send waits for confirmation; on timeout
 *       the outcome is <b>ambiguous</b> (the broker may or may not hold the envelope), so the row
 *       is re-published at a bounded-backoff instant &mdash; a duplicate, never a loss
 *       (at-least-once, ADR-003).
 *   <li><b>retries + retry-backoff</b> &mdash; the producer retries a request-failed fault
 *       internally; the publisher's own bounded retry (S06-07) sits on top.
 *   <li><b>batching</b> ({@code batch-size}, {@code linger-ms}, {@code buffer-memory}) &mdash;
 *       records are grouped for efficiency, bounded so a poll never buffers unbounded work.
 * </ul>
 *
 * <p>The envelope is sent to {@code outbox_events.topic} with {@code outbox_events.event_key} as
 * the partition key (so all records of one aggregate hit one partition &mdash; per-aggregate
 * ordering, docs/architecture/kafka-topics.md) and {@code outbox_events.headers} as correlation
 * headers. The record value is the {@code envelope-v1} envelope ({@code
 * contracts/events/json-schema/envelope-v1.json}) composed from the row at send time (S16-02 WS6):
 * the business payload is embedded as the envelope's {@code payload} object, so the bare payload
 * never reaches the broker and every consumer parses one wire contract.
 *
 * <p><b>Idempotence is enabled, but it is not the end-to-end safety net (invariant 3).</b> The
 * producer runs with {@code enable.idempotence=true} (the kafka-clients 4.x default, made explicit
 * by S15-44): the broker deduplicates the producer's internal retries, so a retried envelope cannot
 * land twice on one partition. Delivery stays at-least-once — correctness comes from the
 * transactional outbox (ADR-004) plus the consumer-side inbox dedup (S06-10), never from
 * exactly-once Kafka processing; Kafka transactions are not used.
 *
 * <p><b>Security (S15-44, ADR-030 §7).</b> Every client shares the {@code agentflow.kafka.security}
 * contract: the Kubernetes cluster's only client surface is TLS with SCRAM-SHA-512 ({@code
 * SASL_SSL}). The JAAS config and the truststore password arrive from Secret references (never from
 * configuration or logs); an incomplete wiring fails the startup loudly ({@code validate()}), and a
 * rejected credential is classified {@link DeliverResult#PERMANENT_FAILURE} — retrying the same
 * secret never succeeds, so the event is held terminal for the DLQ (visible, never dropped) instead
 * of burning the publisher's bounded retries.
 *
 * <p>The producer is created eagerly (its sender thread starts on construction) but a broker that
 * is unreachable does <i>not</i> fail construction &mdash; the sender retries in the background and
 * the first {@link #deliver} classifies the fault as transient/ambiguous, exactly as the publisher
 * expects. A persistent auth/config fault is never masked as transient (S15-44).
 */
@Service
@ConditionalOnProperty(prefix = "agentflow.kafka.producer", name = "enabled", havingValue = "true")
public class KafkaMessageDeliverer implements MessageDeliverer, Closeable {

  private static final Logger log = LoggerFactory.getLogger(KafkaMessageDeliverer.class);

  private final KafkaProducer<String, String> producer;
  private final long deliveryTimeoutMs;
  private final Tracer tracer;

  /**
   * Spring-managed constructor. Binds the reliability settings from {@code agentflow.kafka.*} and
   * builds the producer from them.
   *
   * @param properties the validated typed configuration, bound from {@code agentflow.*}
   * @param tracerProvider the OTel SDK tracer provider, injected when tracing is wired (the {@code
   *     agentflow.observability} auto-configuration); the deliverer no-ops spans when it is absent
   *     (tracing disabled, S01-19)
   */
  @Autowired
  public KafkaMessageDeliverer(
      AgentFlowProperties properties, ObjectProvider<SdkTracerProvider> tracerProvider) {
    this(
        propsFrom(properties.getKafka()),
        properties.getKafka().getProducer().getDeliveryTimeoutSeconds() * 1000L,
        tracerProvider.getIfAvailable());
  }

  /**
   * Test constructor: build the producer from a raw client-properties map (e.g. pointing at a
   * Testcontainers broker).
   *
   * @param producerProps the Kafka producer client properties
   * @param deliveryTimeoutMs the send confirmation bound in milliseconds
   */
  KafkaMessageDeliverer(Map<String, Object> producerProps, long deliveryTimeoutMs) {
    this(producerProps, deliveryTimeoutMs, null);
  }

  /**
   * Test constructor with an explicit OTel tracer provider (e.g. an in-memory provider recording
   * spans in a unit/integration test).
   *
   * @param producerProps the Kafka producer client properties
   * @param deliveryTimeoutMs the send confirmation bound in milliseconds
   * @param tracerProvider the OTel SDK tracer provider, or {@code null} (no spans)
   */
  KafkaMessageDeliverer(
      Map<String, Object> producerProps, long deliveryTimeoutMs, SdkTracerProvider tracerProvider) {
    this.producer = new KafkaProducer<>(new HashMap<>(producerProps));
    this.deliveryTimeoutMs = deliveryTimeoutMs;
    this.tracer =
        tracerProvider == null ? null : tracerProvider.get("com.example.agentflow.messaging");
  }

  @Override
  public DeliverResult deliver(OutboxEvent event) {
    // Resolve the correlation metadata once: it feeds both the span context (the trace parent and
    // the correlation/causation attributes) and the Kafka record headers (the wire contract), so
    // both always carry the same values.
    Optional<CorrelationHeaders> correlation =
        parseCorrelation(event.headersJson(), event.eventId());
    String traceparent = correlation.map(CorrelationHeaders::traceparent).orElse(null);
    String correlationId = correlation.map(CorrelationHeaders::correlationId).orElse(null);
    String causationId = correlation.map(CorrelationHeaders::causationId).orElse(null);
    Span span =
        MessagingTracing.startSpan(
            tracer,
            "KafkaMessageDeliverer#deliver",
            MessagingTracing.parentContext(traceparent),
            correlationId,
            causationId);
    try {
      ProducerRecord<String, String> record = toRecord(event, correlation);
      log.debug(
          "outbox event {}: forwarding {} to topic {} (key {})",
          event.eventId(),
          event.eventId(),
          record.topic(),
          record.key());

      Future<RecordMetadata> future;
      try {
        future =
            producer.send(
                record,
                (metadata, exception) -> {
                  if (exception != null) {
                    log.warn(
                        "outbox event {}: broker rejected the send: {}",
                        event.eventId(),
                        exception.getMessage());
                  }
                });
      } catch (RuntimeException synchronous) {
        // A malformed envelope can fail synchronously before the record is queued.
        return classifySynchronous(synchronous);
      }

      try {
        future.get(deliveryTimeoutMs, TimeUnit.MILLISECONDS);
        return DeliverResult.DELIVERED;
      } catch (TimeoutException timeout) {
        // Either our bound or the producer's own delivery.timeout.ms fired: the broker may or may
        // not hold the envelope. Never mark delivered &mdash; re-publish at a bounded-backoff
        // instant.
        log.warn(
            "outbox event {}: broker confirmation timed out after {} ms; outcome ambiguous, re-publish (at-least-once, S06-08)",
            event.eventId(),
            deliveryTimeoutMs);
        return DeliverResult.AMBIGUOUS;
      } catch (ExecutionException execution) {
        return classifyFailure(event.eventId(), execution.getCause());
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        // Interrupted while waiting: the send outcome is undetermined.
        log.warn("outbox event {}: delivery interrupted; outcome ambiguous", event.eventId());
        return DeliverResult.AMBIGUOUS;
      }
    } finally {
      if (span != null) {
        span.end();
      }
    }
  }

  /**
   * Parse the stored headers JSON into the correlation metadata, warning (once per corrupt record)
   * when the payload is present but unparseable — the send must still happen, correlation is
   * correlation, not delivery.
   */
  private Optional<CorrelationHeaders> parseCorrelation(String headersJson, Object eventId) {
    Optional<CorrelationHeaders> correlation = CorrelationHeaders.parse(headersJson);
    if (correlation.isEmpty() && headersJson != null && !headersJson.isBlank()) {
      log.warn(
          "outbox event {}: could not parse headers JSON ({}); sending without correlation headers",
          eventId,
          headersJson);
    }
    return correlation;
  }

  /**
   * Classify a failure surfaced when the producer's future completed exceptionally. Package-private
   * for the unit test (the {@code propsFrom} precedent): the classification contract is the
   * publisher's retry/DLQ decision, so it is tested directly, not only through a live broker.
   *
   * <ul>
   *   <li>Kafka's own delivery timeout (or our bound) &mdash; {@link DeliverResult#AMBIGUOUS}.
   *   <li>A clearly malformed record (null/invalid key, payload, or serializer argument) &mdash;
   *       {@link DeliverResult#PERMANENT_FAILURE} &mdash; retrying will never succeed.
   *   <li>A rejected credential (SASL/SCRAM authentication failure) &mdash; {@link
   *       DeliverResult#PERMANENT_FAILURE}: the same secret is rejected the same way on every retry
   *       until the mirrored Secret is corrected and the pod restarted, so retrying only burns the
   *       publisher's bounded retries; the event is held terminal for the DLQ (visible, never
   *       dropped). The credential value is never logged (invariant 8).
   *   <li>A broker-side / network fault (unreachable broker, <i>not enough in-sync replicas</i>,
   *       throttling, connection reset) &mdash; {@link DeliverResult#TRANSIENT_FAILURE} &mdash;
   *       retryable, bounded by the publisher (S06-07 / S06-11).
   * </ul>
   *
   * @param eventId the event id (for logging)
   * @param cause the underlying fault, or {@code null} when undetermined
   */
  static DeliverResult classifyFailure(Object eventId, Throwable cause) {
    if (cause == null) {
      // An execution error with no cause is undetermined.
      log.warn(
          "outbox event {}: delivery failed with an undetermined outcome; re-publish", eventId);
      return DeliverResult.AMBIGUOUS;
    }
    if (cause instanceof TimeoutException) {
      return DeliverResult.AMBIGUOUS;
    }
    if (cause instanceof AuthenticationException) {
      // SASL/SCRAM authentication rejected (S15-44). A persistent credential/config fault —
      // never masked as transient. The exception class is logged; the credential value is
      // never logged (invariant 8).
      log.error(
          "outbox event {}: broker rejected the credentials ({}); persistent auth/config fault —"
              + " held terminal for the DLQ, fix the mirrored KafkaUser Secret and restart (the"
              + " credential value is never logged)",
          eventId,
          cause.getClass().getSimpleName());
      return DeliverResult.PERMANENT_FAILURE;
    }
    if (cause instanceof IllegalArgumentException
        || cause instanceof NullPointerException
        || cause instanceof IllegalStateException) {
      return DeliverResult.PERMANENT_FAILURE;
    }
    if (cause instanceof NotEnoughReplicasException) {
      // The broker could not accept the write right now (e.g. acks=all with fewer in-sync
      // replicas than required); retryable because a replica may return.
      return DeliverResult.TRANSIENT_FAILURE;
    }
    // Any other Kafka / transport fault is treated as retryable.
    return DeliverResult.TRANSIENT_FAILURE;
  }

  /** Classify a fault thrown by {@code send} itself, before the record is handed to the broker. */
  private DeliverResult classifySynchronous(RuntimeException synchronous) {
    if (synchronous instanceof IllegalArgumentException
        || synchronous instanceof NullPointerException
        || synchronous instanceof IllegalStateException) {
      log.warn(
          "outbox event {}: malformed envelope rejected synchronously: {}",
          /* eventId */ null,
          synchronous.getMessage());
      return DeliverResult.PERMANENT_FAILURE;
    }
    return DeliverResult.TRANSIENT_FAILURE;
  }

  /**
   * @return the Kafka producer client properties mapped from the typed configuration (the same keys
   *     Spring Kafka documents): the reliability settings, the per-runtime-role client id (S15-44)
   *     and the shared TLS/SCRAM security contract (S15-44, ADR-030 §7). The security wiring is
   *     validated first — an incomplete credential or truststore fails the startup loudly instead
   *     of surfacing at the first send. Idempotence is explicit: kafka-clients 4.x defaults it on,
   *     and the settings above keep its compatibility contract (acks=all, bounded retries,
   *     delivery.timeout.ms ≥ linger.ms + request.timeout.ms, max.in.flight at its default) — a
   *     duplicate-reducer, never the end-to-end safety net (invariant 3).
   */
  static Map<String, Object> propsFrom(KafkaProps kafka) {
    KafkaSecurityProps security = kafka.getSecurity();
    security.validate();
    Map<String, Object> props = new HashMap<>();
    props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getProducer().getBootstrapServers());
    props.put(ProducerConfig.ACKS_CONFIG, kafka.getProducer().getAcks());
    // Kafka's producer config is strict about value types: the *_ms, *_retries and *_size settings
    // are 32-bit ints (a Long is rejected with a ConfigException), and buffer.memory is a 64-bit
    // long (an Integer is rejected). The typed configuration is adapted here so the producer
    // validates on construction (S06-09).
    props.put(ProducerConfig.RETRIES_CONFIG, kafka.getProducer().getRetries());
    props.put(
        ProducerConfig.RETRY_BACKOFF_MS_CONFIG, (int) kafka.getProducer().getRetryBackoffMs());
    props.put(
        ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG,
        (int) (kafka.getProducer().getDeliveryTimeoutSeconds() * 1000L));
    props.put(ProducerConfig.BATCH_SIZE_CONFIG, kafka.getProducer().getBatchSize());
    props.put(ProducerConfig.LINGER_MS_CONFIG, (int) kafka.getProducer().getLingerMs());
    props.put(ProducerConfig.BUFFER_MEMORY_CONFIG, (long) kafka.getProducer().getBufferMemory());
    props.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, kafka.getProducer().getCompressionType());
    props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
    String clientId = kafka.getClientId();
    if (clientId != null && !clientId.isBlank()) {
      props.put(ProducerConfig.CLIENT_ID_CONFIG, clientId);
    }
    props.putAll(security.clientProperties());
    props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
    return props;
  }

  /**
   * Build the producer record from the outbox row: {@code topic}, {@code event_key} as the key (so
   * the default partitioner routes by aggregate), the {@code envelope-v1} envelope as the value
   * ({@link #envelopeJson}) and the parsed {@code headers} as correlation headers.
   */
  private static ProducerRecord<String, String> toRecord(
      OutboxEvent event, Optional<CorrelationHeaders> correlation) {
    RecordHeaders headers = new RecordHeaders();
    correlation.ifPresent(
        h -> {
          addHeader(headers, "correlationId", h.correlationId());
          addHeader(headers, "causationId", h.causationId());
          addHeader(headers, "traceparent", h.traceparent());
        });
    // partition null &mdash; the key-based default partitioner assigns the partition, giving
    // per-aggregate ordering (docs/architecture/kafka-topics.md).
    return new ProducerRecord<>(
        event.topic(), null, event.eventKey(), envelopeJson(event, correlation), headers);
  }

  /** The {@code envelope-v1} schema version this deliverer composes. */
  static final String ENVELOPE_SCHEMA_VERSION = "1.0.0";

  /** The topic-catalogue prefix: {@code topic = "agentflow." + eventType}. */
  private static final String TOPIC_CATALOGUE_PREFIX = "agentflow.";

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * Compose the {@code envelope-v1} wire value ({@code contracts/events/json-schema/
   * envelope-v1.json}) from the outbox row. The row carries every envelope field except the event
   * type (derived from the topic, the catalogue convention), the envelope schema version (the
   * constant {@code 1.0.0}) and the occurrence instant (the row's {@code created_at}). The business
   * payload is embedded as the envelope's {@code payload} object; a payload that is not JSON is
   * embedded verbatim and warned about once — a producer contract violation is visible, never
   * silently dropped. {@code correlationId} is required by the schema: the parsed header supplies
   * it, falling back to the event id (the root of its own correlation chain). Package-private for
   * the unit test.
   *
   * @param event the claimed outbox row
   * @param correlation the parsed correlation headers (may be absent)
   * @return the envelope JSON sent as the record value
   */
  static String envelopeJson(OutboxEvent event, Optional<CorrelationHeaders> correlation) {
    ObjectNode envelope = MAPPER.createObjectNode();
    envelope.put("eventId", String.valueOf(event.eventId()));
    envelope.put("eventType", eventTypeOf(event.topic()));
    envelope.put("schemaVersion", ENVELOPE_SCHEMA_VERSION);
    envelope.put(
        "occurredAt",
        event.createdAt() == null
            ? Instant.now().toString()
            : event.createdAt().toInstant().toString());
    envelope.put("tenantId", String.valueOf(event.tenantId()));
    envelope.put("aggregateType", event.aggregateType());
    envelope.put("aggregateId", String.valueOf(event.aggregateId()));
    envelope.put(
        "correlationId",
        correlation
            .map(CorrelationHeaders::correlationId)
            .filter(id -> id != null && !id.isBlank())
            .orElseGet(() -> String.valueOf(event.eventId())));
    correlation
        .map(CorrelationHeaders::causationId)
        .filter(id -> id != null && !id.isBlank())
        .ifPresentOrElse(
            causationId -> envelope.put("causationId", causationId),
            () -> envelope.putNull("causationId"));
    envelope.set("payload", payloadNode(event.eventId(), event.payloadJson()));
    return envelope.toString();
  }

  /**
   * @param topic the record topic
   * @return the event type for the envelope: the topic without the {@code agentflow.} catalogue
   *     prefix; an unprefixed topic passes through unchanged
   */
  static String eventTypeOf(String topic) {
    return topic != null && topic.startsWith(TOPIC_CATALOGUE_PREFIX)
        ? topic.substring(TOPIC_CATALOGUE_PREFIX.length())
        : topic;
  }

  /**
   * @param eventId the event id (for the warning log, never the payload content — invariant 8)
   * @param payloadJson the row's business payload JSON
   * @return the payload as a JSON node, or verbatim text when it is not JSON (warned once)
   */
  private static JsonNode payloadNode(Object eventId, String payloadJson) {
    if (payloadJson == null || payloadJson.isBlank()) {
      return MAPPER.createObjectNode();
    }
    try {
      return MAPPER.readTree(payloadJson);
    } catch (Exception notJson) {
      log.warn(
          "outbox event {}: payload is not JSON; embedding it verbatim in the envelope ({})",
          eventId,
          notJson.getMessage());
      return MAPPER.getNodeFactory().textNode(payloadJson);
    }
  }

  private static void addHeader(RecordHeaders headers, String name, String value) {
    if (value != null && !value.isBlank()) {
      headers.add(new RecordHeader(name, value.getBytes(StandardCharsets.UTF_8)));
    }
  }

  /**
   * Close the underlying producer so in-flight records are flushed and the sender thread stops on
   * shutdown.
   */
  @PreDestroy
  @Override
  public void close() {
    producer.close();
  }
}
