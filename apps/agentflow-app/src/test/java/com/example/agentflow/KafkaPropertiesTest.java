package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.config.props.KafkaConsumerProps;
import com.example.agentflow.config.props.KafkaSecurityProps;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for the Kafka client contract (S15-44): the TLS/SCRAM security wiring and the consumer
 * group-protocol tuning. The contract is fail-loud: an incomplete or mismatched wiring must never
 * start the application with a silently wrong client configuration, and no validation message may
 * echo a credential value (invariant 8 — secrets stay out of logs and error surfaces).
 */
class KafkaPropertiesTest {

  private static final String JAAS =
      "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"u\" password=\"p\"";

  // ---- KafkaSecurityProps ----

  @Test
  void security_defaults_are_the_development_posture() {
    KafkaSecurityProps security = KafkaSecurityProps.defaults();

    assertThat(security.securityProtocol()).isEqualTo("PLAINTEXT");
    assertThatCode(security::validate).doesNotThrowAnyException();
    // PLAINTEXT carries no client properties: no credentials, no truststore, no protocol key.
    assertThat(security.clientProperties()).isEmpty();
  }

  @Test
  void the_secure_contract_maps_the_kafka_client_keys() {
    KafkaSecurityProps security =
        new KafkaSecurityProps(
            "SASL_SSL",
            "SCRAM-SHA-512",
            JAAS,
            "/etc/agentflow/kafka-ca/ca.p12",
            "PKCS12",
            "ts-pass");

    assertThatCode(security::validate).doesNotThrowAnyException();

    Map<String, Object> props = security.clientProperties();
    assertThat(props)
        .containsEntry("security.protocol", "SASL_SSL")
        .containsEntry("sasl.mechanism", "SCRAM-SHA-512")
        .containsEntry("sasl.jaas.config", JAAS)
        .containsEntry("ssl.truststore.location", "/etc/agentflow/kafka-ca/ca.p12")
        .containsEntry("ssl.truststore.type", "PKCS12")
        .containsEntry("ssl.truststore.password", "ts-pass");
  }

  @Test
  void a_truststore_password_is_carried_only_when_set() {
    KafkaSecurityProps security =
        new KafkaSecurityProps("SASL_SSL", "SCRAM-SHA-512", JAAS, "/certs/ca.p12", "PKCS12", "");

    assertThatCode(security::validate).doesNotThrowAnyException();
    // Kafka's SSL trust store password is optional: an empty one means "no integrity password".
    assertThat(security.clientProperties()).doesNotContainKey("ssl.truststore.password");
  }

  @Test
  void a_secure_transport_without_credentials_fails_loudly() {
    KafkaSecurityProps security =
        new KafkaSecurityProps("SASL_SSL", "SCRAM-SHA-512", "", "/certs/ca.p12", "PKCS12", "");

    assertThatThrownBy(security::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sasl-jaas-config");
  }

  @Test
  void a_secure_transport_without_a_truststore_fails_loudly() {
    KafkaSecurityProps security =
        new KafkaSecurityProps("SASL_SSL", "SCRAM-SHA-512", JAAS, "", "PKCS12", "");

    assertThatThrownBy(security::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ssl-truststore-location");
  }

  @Test
  void a_non_scram_mechanism_fails_loudly() {
    // The cluster contract (ADR-030) is SCRAM only; a foreign mechanism is a misconfiguration.
    KafkaSecurityProps security =
        new KafkaSecurityProps("SASL_SSL", "PLAIN", JAAS, "/certs/ca.p12", "PKCS12", "");

    assertThatThrownBy(security::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sasl-mechanism");
  }

  @Test
  void an_unsupported_security_protocol_fails_loudly() {
    KafkaSecurityProps security =
        new KafkaSecurityProps("SSL", "SCRAM-SHA-512", JAAS, "/certs/ca.p12", "PKCS12", "");

    assertThatThrownBy(security::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("security-protocol");
  }

  @Test
  void validation_messages_never_echo_credential_values() {
    // A half-wired secure contract with realistic-looking secret material: every failure message
    // names the offending property and the remedy, never the value (invariant 8).
    String secret = "sup3r-s3cret-value";
    KafkaSecurityProps security =
        new KafkaSecurityProps(
            "SASL_SSL",
            "GSSAPI",
            "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"u\" password=\""
                + secret
                + "\"",
            "/certs/ca.p12",
            "PKCS12",
            secret);

    assertThatThrownBy(security::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("sasl-mechanism")
        .hasMessageNotContaining(secret)
        .hasMessageNotContaining("ScramLoginModule");
  }

  // ---- KafkaConsumerProps ----

  @Test
  void consumer_defaults_satisfy_the_group_protocol_contract() {
    KafkaConsumerProps consumer = KafkaConsumerProps.defaults();

    assertThatCode(consumer::validate).doesNotThrowAnyException();
    assertThat(consumer.maxPollIntervalMs()).isEqualTo(300_000L);
    assertThat(consumer.sessionTimeoutMs()).isEqualTo(45_000L);
    assertThat(consumer.heartbeatIntervalMs()).isEqualTo(3_000L);
  }

  @Test
  void a_heartbeat_beyond_a_third_of_the_session_timeout_fails_loudly() {
    // 5000 * 3 = 15000 > 9000: the heartbeat delays failure detection past the session bound.
    KafkaConsumerProps consumer = new KafkaConsumerProps(300_000L, 9_000L, 5_000L);

    assertThatThrownBy(consumer::validate)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("heartbeat-interval-ms");
  }

  @Test
  void the_heartbeat_boundary_is_inclusive() {
    // Exactly one third of the session timeout is the liveness contract's boundary — accepted.
    assertThatCode(() -> new KafkaConsumerProps(300_000L, 9_000L, 3_000L).validate())
        .doesNotThrowAnyException();
  }
}
