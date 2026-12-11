package com.example.agentflow.messaging.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.config.props.KafkaProps;
import com.example.agentflow.config.props.KafkaSecurityProps;
import com.example.agentflow.messaging.application.CorrelationHeaders;
import com.example.agentflow.messaging.application.MessageDeliverer.DeliverResult;
import com.example.agentflow.messaging.domain.OutboxEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.NotEnoughReplicasException;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the S15-44 client wiring: the producer client-property mapping (the reliability
 * settings, the per-runtime-role client id and the shared TLS/SCRAM security contract) and the
 * failure classification contract — in particular that a rejected credential is a permanent fault
 * held terminal for the DLQ, never a transient one retried with the same secret.
 */
class KafkaMessageDelivererTest {

  private static final String JAAS =
      "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"u\" password=\"p\"";

  // ---- propsFrom ----

  @Test
  void defaults_map_the_reliability_contract_without_credentials() {
    Map<String, Object> props = KafkaMessageDeliverer.propsFrom(KafkaProps.defaults());

    assertThat(props)
        .containsEntry(ProducerConfig.ACKS_CONFIG, "all")
        // kafka-clients 4.x defaults idempotence on; S15-44 makes it explicit (invariant 3).
        .containsEntry(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true)
        .containsEntry(ProducerConfig.RETRIES_CONFIG, 3)
        // The development posture carries no client id and no security wiring.
        .doesNotContainKey(ProducerConfig.CLIENT_ID_CONFIG)
        .doesNotContainKey("security.protocol")
        .doesNotContainKey("sasl.jaas.config")
        .doesNotContainKey("ssl.truststore.location");
  }

  @Test
  void the_per_role_client_id_is_carried_when_set() {
    Map<String, Object> props =
        KafkaMessageDeliverer.propsFrom(KafkaProps.defaults().withClientId("agentflow-api"));

    assertThat(props).containsEntry(ProducerConfig.CLIENT_ID_CONFIG, "agentflow-api");
  }

  @Test
  void the_secure_contract_maps_tls_scram_and_the_truststore() {
    KafkaProps kafka =
        KafkaProps.defaults()
            .withClientId("agentflow-workflow-worker")
            .withSecurity(
                new KafkaSecurityProps(
                    "SASL_SSL", "SCRAM-SHA-512", JAAS, "/certs/ca.p12", "PKCS12", ""));

    Map<String, Object> props = KafkaMessageDeliverer.propsFrom(kafka);

    assertThat(props)
        .containsEntry("security.protocol", "SASL_SSL")
        .containsEntry("sasl.mechanism", "SCRAM-SHA-512")
        .containsEntry("sasl.jaas.config", JAAS)
        .containsEntry("ssl.truststore.location", "/certs/ca.p12")
        .containsEntry("ssl.truststore.type", "PKCS12")
        // An empty truststore password is not carried: Kafka's optional integrity password.
        .doesNotContainKey("ssl.truststore.password")
        .containsEntry(ProducerConfig.CLIENT_ID_CONFIG, "agentflow-workflow-worker");
  }

  @Test
  void a_half_wired_secure_contract_fails_the_startup_loudly() {
    // SASL_SSL without the JAAS config: the gap must surface at construction, not at the first
    // send — and the failure names the property, never a value.
    KafkaProps kafka =
        KafkaProps.defaults()
            .withSecurity(
                new KafkaSecurityProps(
                    "SASL_SSL", "SCRAM-SHA-512", "", "/certs/ca.p12", "PKCS12", ""));

    assertThatThrownBy(() -> KafkaMessageDeliverer.propsFrom(kafka))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sasl-jaas-config");
  }

  // ---- classifyFailure ----

  @Test
  void a_rejected_credential_is_permanent_never_transient() {
    // The same secret is rejected the same way on every retry until the mirrored Secret is
    // corrected and the pod restarted: retrying only burns the publisher's bounded retries.
    // The event is held terminal for the DLQ (visible, never dropped).
    assertThat(
            KafkaMessageDeliverer.classifyFailure(
                "event-1",
                new AuthenticationException("Authentication failed: credentials rejected")))
        .isEqualTo(DeliverResult.PERMANENT_FAILURE);
  }

  @Test
  void a_timeout_is_ambiguous_and_retried() {
    // The broker may or may not hold the envelope: never mark delivered (at-least-once, S06-08).
    assertThat(KafkaMessageDeliverer.classifyFailure("event-1", new TimeoutException()))
        .isEqualTo(DeliverResult.AMBIGUOUS);
  }

  @Test
  void broker_and_network_faults_are_transient() {
    assertThat(
            KafkaMessageDeliverer.classifyFailure(
                "event-1", new NotEnoughReplicasException("Not enough in-sync replicas")))
        .isEqualTo(DeliverResult.TRANSIENT_FAILURE);
    assertThat(
            KafkaMessageDeliverer.classifyFailure(
                "event-1", new RuntimeException("connection reset")))
        .isEqualTo(DeliverResult.TRANSIENT_FAILURE);
  }

  @Test
  void a_malformed_record_is_permanent_and_an_unknown_cause_is_ambiguous() {
    assertThat(
            KafkaMessageDeliverer.classifyFailure(
                "event-1", new IllegalArgumentException("null key")))
        .isEqualTo(DeliverResult.PERMANENT_FAILURE);
    assertThat(KafkaMessageDeliverer.classifyFailure("event-1", null))
        .isEqualTo(DeliverResult.AMBIGUOUS);
  }

  // ---- envelopeJson (the envelope-v1 wire contract, S16-02 WS6) ----

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static OutboxEvent row(String topic, String payloadJson, String headersJson) {
    return OutboxEvent.pending(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "workflow.run.requested.v1",
        topic,
        "workflow_run",
        UUID.randomUUID(),
        UUID.randomUUID(),
        payloadJson,
        headersJson);
  }

  @Test
  void the_envelope_carries_the_row_fields_and_the_nested_payload() throws Exception {
    OutboxEvent event =
        row(
            "agentflow.workflow.run-requested.v1",
            "{\"runId\":\"run-42\"}",
            "{\"correlationId\":\"corr-1\",\"causationId\":\"cau-1\"}");

    var root =
        MAPPER.readTree(
            KafkaMessageDeliverer.envelopeJson(
                event, CorrelationHeaders.parse(event.headersJson())));

    assertThat(root.path("eventId").asText()).isEqualTo(event.eventId().toString());
    // The catalogue convention: topic = "agentflow." + eventType.
    assertThat(root.path("eventType").asText()).isEqualTo("workflow.run-requested.v1");
    assertThat(root.path("schemaVersion").asText()).isEqualTo("1.0.0");
    assertThat(root.path("occurredAt").asText())
        .isEqualTo(event.createdAt().toInstant().toString());
    assertThat(root.path("tenantId").asText()).isEqualTo(event.tenantId().toString());
    assertThat(root.path("aggregateType").asText()).isEqualTo("workflow_run");
    assertThat(root.path("aggregateId").asText()).isEqualTo(event.aggregateId().toString());
    assertThat(root.path("correlationId").asText()).isEqualTo("corr-1");
    assertThat(root.path("causationId").asText()).isEqualTo("cau-1");
    // The business payload is the envelope's payload object — the bare payload never reaches the
    // broker, so consumers parse one wire contract (envelope-v1).
    assertThat(root.path("payload").path("runId").asText()).isEqualTo("run-42");
  }

  @Test
  void the_correlation_id_falls_back_to_the_event_id_when_no_header_supplies_it() throws Exception {
    OutboxEvent event = row("agentflow.document.ingestion-requested.v1", "{}", null);

    var root =
        MAPPER.readTree(
            KafkaMessageDeliverer.envelopeJson(
                event, CorrelationHeaders.parse(event.headersJson())));

    // The schema requires correlationId: the event id roots its own correlation chain.
    assertThat(root.path("correlationId").asText()).isEqualTo(event.eventId().toString());
    assertThat(root.path("causationId").isNull()).isTrue();
    assertThat(root.path("eventType").asText()).isEqualTo("document.ingestion-requested.v1");
  }

  @Test
  void an_unprefixed_topic_passes_through_as_the_event_type() {
    assertThat(KafkaMessageDeliverer.eventTypeOf("agentflow.document.indexed.v1"))
        .isEqualTo("document.indexed.v1");
    assertThat(KafkaMessageDeliverer.eventTypeOf("outbox-events.workflow.run.v1"))
        .isEqualTo("outbox-events.workflow.run.v1");
  }

  @Test
  void a_non_json_payload_is_embedded_verbatim_never_dropped() throws Exception {
    OutboxEvent event = row("agentflow.document.ingestion-requested.v1", "not-json", null);

    var root =
        MAPPER.readTree(
            KafkaMessageDeliverer.envelopeJson(
                event, CorrelationHeaders.parse(event.headersJson())));

    // A producer contract violation is visible (warned + carried verbatim), never silent.
    assertThat(root.path("payload").asText()).isEqualTo("not-json");
  }
}
