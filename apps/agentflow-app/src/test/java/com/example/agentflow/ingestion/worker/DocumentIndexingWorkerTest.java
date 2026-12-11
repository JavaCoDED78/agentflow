package com.example.agentflow.ingestion.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.KafkaConsumerProps;
import com.example.agentflow.config.props.KafkaProps;
import com.example.agentflow.config.props.KafkaSecurityProps;
import com.example.agentflow.config.props.WorkerProps;
import com.example.agentflow.ingestion.application.IngestionEventKey;
import com.example.agentflow.ingestion.application.IngestionService;
import com.example.agentflow.ingestion.application.IngestionStatusDto;
import com.example.agentflow.messaging.application.InboxConsumeResult;
import com.example.agentflow.messaging.application.InboxConsumerAction;
import com.example.agentflow.messaging.application.InboxConsumerService;
import com.example.agentflow.messaging.application.RecordingSpanExporter;
import com.example.agentflow.messaging.domain.InboxMessage;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Unit tests for the Kafka consumer loop of the indexing worker (S10-13) with a mocked consumer and
 * inbox boundary: the ack/hold contract — a durable outcome ({@code PROCESSED} / {@code
 * OTHER_CLAIMED}) commits the offset, a failed one ({@code RETRY} / {@code DEAD_LETTER}) is held
 * uncommitted and skipped in-session, an identity-less record is committed past, and records after
 * a held one are re-read, never dropped.
 */
class DocumentIndexingWorkerTest {

  private static final UUID EVENT = UUID.randomUUID();
  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID DOCUMENT = UUID.randomUUID();

  private KafkaConsumer<String, String> consumer;
  private IngestionService ingestionService;
  private InboxConsumerService inboxConsumerService;
  private DocumentIndexingWorker worker;

  @BeforeEach
  void setUp() {
    consumer = mock(KafkaConsumer.class);
    ingestionService = mock(IngestionService.class);
    inboxConsumerService = mock(InboxConsumerService.class);
    worker =
        new DocumentIndexingWorker(
            consumer, ingestionService, inboxConsumerService, Duration.ofMillis(1));
  }

  private static String envelopeJson() {
    return "{\"eventId\":\""
        + EVENT
        + "\",\"tenantId\":\""
        + TENANT
        + "\",\"payload\":{\"documentId\":\""
        + DOCUMENT
        + "\"}}";
  }

  private static ConsumerRecords<String, String> batch(ConsumerRecord<String, String>... records) {
    Map<TopicPartition, List<ConsumerRecord<String, String>>> byPartition = new HashMap<>();
    for (ConsumerRecord<String, String> record : records) {
      byPartition
          .computeIfAbsent(
              new TopicPartition(record.topic(), record.partition()), tp -> new ArrayList<>())
          .add(record);
    }
    return new ConsumerRecords<>(byPartition);
  }

  private static ConsumerRecord<String, String> record(long offset, String value) {
    return new ConsumerRecord<>(DocumentIndexingWorker.TOPIC, 0, offset, "key", value);
  }

  @Test
  @SuppressWarnings("unchecked")
  void a_processed_record_is_acknowledged_after_the_durable_outcome() {
    when(consumer.poll(any(Duration.class))).thenReturn(batch(record(0, envelopeJson())));
    when(inboxConsumerService.apply(anyString(), any(), any()))
        .thenAnswer(
            invocation -> {
              InboxConsumerAction action = invocation.getArgument(2);
              action.execute();
              return InboxConsumeResult.PROCESSED;
            });
    when(ingestionService.index(any(), eq(EVENT)))
        .thenReturn(new IngestionStatusDto(DOCUMENT, "INDEXED", "v1"));

    worker.pollOnce();

    // The pass ran with the event's identity and the outcome was the recorded status.
    verify(ingestionService).index(new IngestionEventKey(TENANT, DOCUMENT), EVENT);
    ArgumentCaptor<InboxMessage> claim = ArgumentCaptor.forClass(InboxMessage.class);
    verify(inboxConsumerService).apply(eq(DocumentIndexingWorker.TOPIC), claim.capture(), any());
    assertThat(claim.getValue().consumerName()).isEqualTo(DocumentIndexingWorker.CONSUMER_NAME);
    assertThat(claim.getValue().eventId()).isEqualTo(EVENT);
    // The durable outcome is acknowledged: the offset after the record is committed.
    verify(consumer)
        .commitSync(
            Map.of(new TopicPartition(DocumentIndexingWorker.TOPIC, 0), new OffsetAndMetadata(1)));
  }

  @Test
  void a_held_record_is_not_committed_and_is_skipped_in_session_only() {
    when(consumer.poll(any(Duration.class))).thenReturn(batch(record(5, envelopeJson())));
    when(inboxConsumerService.apply(anyString(), any(), any()))
        .thenReturn(InboxConsumeResult.RETRY);

    worker.pollOnce();

    verify(consumer, never()).commitSync(any(Map.class));
    // Skipped in-session (a restart redelivers: the inbox row exists, so it acks as a duplicate).
    verify(consumer).seek(new TopicPartition(DocumentIndexingWorker.TOPIC, 0), 6L);
    verifyNoInteractions(ingestionService);
  }

  @Test
  void a_dead_lettered_record_is_held_like_a_retried_one() {
    when(consumer.poll(any(Duration.class))).thenReturn(batch(record(0, envelopeJson())));
    when(inboxConsumerService.apply(anyString(), any(), any()))
        .thenReturn(InboxConsumeResult.DEAD_LETTER);

    worker.pollOnce();

    verify(consumer, never()).commitSync(any(Map.class));
    verify(consumer).seek(new TopicPartition(DocumentIndexingWorker.TOPIC, 0), 1L);
  }

  @Test
  void an_identity_less_record_is_committed_past() {
    when(consumer.poll(any(Duration.class))).thenReturn(batch(record(0, "not json")));

    worker.pollOnce();

    verify(consumer)
        .commitSync(
            Map.of(new TopicPartition(DocumentIndexingWorker.TOPIC, 0), new OffsetAndMetadata(1)));
    verifyNoInteractions(inboxConsumerService, ingestionService);
  }

  @Test
  void records_after_a_held_one_are_re_read_never_dropped() {
    when(consumer.poll(any(Duration.class)))
        .thenReturn(batch(record(0, envelopeJson()), record(1, envelopeJson())));
    when(inboxConsumerService.apply(anyString(), any(), any()))
        .thenReturn(InboxConsumeResult.RETRY);

    worker.pollOnce();

    // The first record is held (in-session skip to offset 1, uncommitted); the second was never
    // processed, so the partition is left positioned at it for the next poll.
    verify(consumer).seek(new TopicPartition(DocumentIndexingWorker.TOPIC, 0), 1L);
    verify(consumer, never()).commitSync(any(Map.class));
  }

  @Test
  void an_empty_poll_commits_nothing() {
    when(consumer.poll(any(Duration.class))).thenReturn(batch());

    worker.pollOnce();

    verify(consumer, never()).commitSync(any(Map.class));
    verify(consumer, never()).seek(any(TopicPartition.class), anyLong());
  }

  @Test
  @SuppressWarnings("unchecked")
  void a_record_with_trace_headers_is_processed_inside_a_span_parented_on_them() {
    String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
    ConsumerRecord<String, String> record = record(0, envelopeJson());
    record
        .headers()
        .add(new RecordHeader("traceparent", traceparent.getBytes(StandardCharsets.UTF_8)));
    record
        .headers()
        .add(new RecordHeader("correlationId", "correlation-1".getBytes(StandardCharsets.UTF_8)));
    record
        .headers()
        .add(new RecordHeader("causationId", "causation-1".getBytes(StandardCharsets.UTF_8)));

    try (RecordingSpanExporter.Fixture fixture = RecordingSpanExporter.fixture()) {
      worker =
          new DocumentIndexingWorker(
              consumer,
              ingestionService,
              inboxConsumerService,
              Duration.ofMillis(1),
              fixture.provider);
      when(consumer.poll(any(Duration.class))).thenReturn(batch(record));
      when(inboxConsumerService.apply(anyString(), any(), any()))
          .thenAnswer(
              invocation -> {
                InboxConsumerAction action = invocation.getArgument(2);
                action.execute();
                return InboxConsumeResult.PROCESSED;
              });
      when(ingestionService.index(any(), eq(EVENT)))
          .thenReturn(new IngestionStatusDto(DOCUMENT, "INDEXED", "v1"));

      worker.pollOnce();

      List<SpanData> spans = fixture.spans();
      assertThat(spans).hasSize(1);
      SpanData span = spans.get(0);
      assertThat(span.getName()).isEqualTo("DocumentIndexingWorker#handle");
      assertThat(span.getParentSpanContext().isValid()).isTrue();
      assertThat(span.getParentSpanContext().getTraceId())
          .isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
      assertThat(span.getParentSpanContext().getSpanId()).isEqualTo("00f067aa0ba902b7");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("correlation_id")))
          .isEqualTo("correlation-1");
      assertThat(span.getAttributes().get(AttributeKey.stringKey("causation_id")))
          .isEqualTo("causation-1");
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void a_record_without_trace_headers_produces_a_root_span_without_attributes() {
    try (RecordingSpanExporter.Fixture fixture = RecordingSpanExporter.fixture()) {
      worker =
          new DocumentIndexingWorker(
              consumer,
              ingestionService,
              inboxConsumerService,
              Duration.ofMillis(1),
              fixture.provider);
      when(consumer.poll(any(Duration.class))).thenReturn(batch(record(0, envelopeJson())));
      when(inboxConsumerService.apply(anyString(), any(), any()))
          .thenAnswer(
              invocation -> {
                InboxConsumerAction action = invocation.getArgument(2);
                action.execute();
                return InboxConsumeResult.PROCESSED;
              });
      when(ingestionService.index(any(), eq(EVENT)))
          .thenReturn(new IngestionStatusDto(DOCUMENT, "INDEXED", "v1"));

      worker.pollOnce();

      List<SpanData> spans = fixture.spans();
      assertThat(spans).hasSize(1);
      SpanData span = spans.get(0);
      assertThat(span.getName()).isEqualTo("DocumentIndexingWorker#handle");
      assertThat(span.getParentSpanContext().isValid()).isFalse();
      assertThat(span.getAttributes().get(AttributeKey.stringKey("correlation_id"))).isNull();
      assertThat(span.getAttributes().get(AttributeKey.stringKey("causation_id"))).isNull();
    }
  }

  // ---- S15-44 client wiring (consumerProps) ----

  @Test
  void consumer_props_carry_the_group_protocol_tuning_and_no_credentials_by_default() {
    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");

    Properties props = DocumentIndexingWorker.consumerProps(properties);

    assertThat(props)
        .containsEntry(ConsumerConfig.GROUP_ID_CONFIG, DocumentIndexingWorker.CONSUMER_NAME)
        .containsEntry(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false")
        .containsEntry(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest")
        // Group-protocol tuning (S15-44): the poll-pass bound and the liveness pair. The Kafka
        // client parses INT configs strictly, so the values must be Integer, not Long.
        .containsEntry(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 300_000)
        .containsEntry(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 45_000)
        .containsEntry(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 3_000)
        // The development posture: no client id, no security wiring.
        .doesNotContainKey(ConsumerConfig.CLIENT_ID_CONFIG)
        .doesNotContainKey("security.protocol")
        .doesNotContainKey("sasl.jaas.config");
  }

  @Test
  void the_tuning_values_are_of_a_type_the_kafka_client_constructor_accepts() {
    // Regression (S16-02 E2E startup failure): the Kafka client parses INT configurations
    // strictly — a Long value throws ConfigException ("Expected value to be a 32-bit integer,
    // but it was a java.lang.Long") and the worker bean fails to start. Constructing the
    // client is offline (it connects only on the first poll), so the unit level guards the
    // typed contract end to end.
    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");

    try (KafkaConsumer<String, String> client =
        new KafkaConsumer<>(DocumentIndexingWorker.consumerProps(properties))) {
      // Construction alone is the assertion: every config value's type was accepted.
      assertThat(client).isNotNull();
    }
  }

  @Test
  void the_spring_wired_consumer_subscribes_to_the_ingestion_topic() {
    // Regression (S16-02 E2E): the production wiring must subscribe the consumer to TOPIC — an
    // unsubscribed KafkaConsumer throws IllegalStateException on the first poll, so the ingestion
    // loop could never receive a record and documents would never reach INDEXED. Construction and
    // subscription are local operations (the broker is contacted on the first poll), so the
    // contract is guardable at unit level without a broker.
    AgentFlowProperties properties = AgentFlowProperties.defaults("agentflow-app");

    try (KafkaConsumer<String, String> consumer =
        DocumentIndexingWorker.newSubscribedConsumer(properties)) {
      assertThat(consumer.subscription()).containsExactly(DocumentIndexingWorker.TOPIC);
    }
  }

  @Test
  void the_secure_contract_and_the_per_role_client_id_are_carried_on_the_consumer() {
    AgentFlowProperties properties =
        AgentFlowProperties.defaults("agentflow-app")
            .withKafka(
                KafkaProps.defaults()
                    .withClientId("agentflow-ingestion-worker")
                    .withSecurity(
                        new KafkaSecurityProps(
                            "SASL_SSL",
                            "SCRAM-SHA-512",
                            "jaas-config",
                            "/certs/ca.p12",
                            "PKCS12",
                            "ts-pass")));

    Properties props = DocumentIndexingWorker.consumerProps(properties);

    assertThat(props)
        .containsEntry(ConsumerConfig.CLIENT_ID_CONFIG, "agentflow-ingestion-worker")
        .containsEntry("security.protocol", "SASL_SSL")
        .containsEntry("sasl.mechanism", "SCRAM-SHA-512")
        .containsEntry("sasl.jaas.config", "jaas-config")
        .containsEntry("ssl.truststore.location", "/certs/ca.p12")
        .containsEntry("ssl.truststore.type", "PKCS12")
        .containsEntry("ssl.truststore.password", "ts-pass");
  }

  @Test
  void a_poll_timeout_at_or_above_the_max_poll_interval_fails_the_startup_loudly() {
    // One poll pass must fit the group-protocol budget, else the member is evicted mid-pass
    // (S15-44). The pair is checked at construction, naming both properties.
    AgentFlowProperties properties =
        AgentFlowProperties.defaults("agentflow-app")
            .withWorker(WorkerProps.defaults().withIngestionPollTimeoutMs(300_000L));

    assertThatThrownBy(() -> DocumentIndexingWorker.consumerProps(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ingestion-poll-timeout-ms")
        .hasMessageContaining("max-poll-interval-ms");
  }

  @Test
  void a_misaligned_heartbeat_session_pair_fails_the_startup_loudly() {
    // The liveness contract: heartbeat must stay within a third of the session timeout
    // (5000 * 3 = 15000 > 9000).
    AgentFlowProperties properties =
        AgentFlowProperties.defaults("agentflow-app")
            .withKafka(
                KafkaProps.defaults().withConsumer(new KafkaConsumerProps(300_000, 9_000, 5_000)));

    assertThatThrownBy(() -> DocumentIndexingWorker.consumerProps(properties))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("heartbeat-interval-ms");
  }
}
