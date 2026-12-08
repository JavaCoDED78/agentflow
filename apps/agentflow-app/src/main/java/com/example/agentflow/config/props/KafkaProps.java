package com.example.agentflow.config.props;

import jakarta.validation.Valid;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Kafka client settings (S06-09, S15-44). Bound from {@code agentflow.kafka.*}.
 *
 * <p>Three surfaces, one cluster:
 *
 * <ul>
 *   <li>{@link KafkaProducerProps} — the outbound producer that forwards a claimed {@code
 *       outbox_events} envelope to the broker ({@link
 *       com.example.agentflow.messaging.worker.KafkaMessageDeliverer}).
 *   <li>{@link KafkaConsumerProps} — the group-protocol tuning of the Kafka consumers (today the
 *       ingestion indexing worker; a consumer joins the cluster of {@code
 *       agentflow.kafka.producer.bootstrap-servers} — the broker is one cluster).
 *   <li>{@link KafkaSecurityProps} — the TLS/SCRAM contract every client shares (S15-44, ADR-030
 *       §7); the credentials arrive from Secret references, never from configuration.
 * </ul>
 *
 * <p>{@code client-id} is the per-runtime-role Kafka client identity (S15-44): the chart renders
 * {@code agentflow-<role>} per role, so broker-side attribution (request metrics, connection lists)
 * matches the SCRAM identity and the audit trail. The consumer <b>groups</b> are fixed per role by
 * the topic catalogue (docs/architecture/kafka-topics.md) — e.g. {@code agentflow.ingestion-worker}
 * — and are never configuration.
 */
@Validated
public record KafkaProps(
    /**
     * @return the validated Kafka producer settings
     */
    @Valid @DefaultValue KafkaProducerProps producer,

    /**
     * @return the validated Kafka consumer group-protocol tuning
     */
    @Valid @DefaultValue KafkaConsumerProps consumer,

    /**
     * @return the validated Kafka client security contract (TLS/SCRAM, S15-44)
     */
    @Valid @DefaultValue KafkaSecurityProps security,

    /**
     * The per-runtime-role Kafka client identity (Kafka {@code client.id}), bound from {@code
     * agentflow.kafka.client-id} — the chart renders {@code agentflow-<role>} per role (S15-44).
     * Empty by default: the client runs without an explicit id (the broker assigns one).
     */
    @DefaultValue("") String clientId) {

  /**
   * @return the validated Kafka producer settings
   */
  public KafkaProducerProps getProducer() {
    return producer();
  }

  /**
   * @return the validated Kafka consumer group-protocol tuning
   */
  public KafkaConsumerProps getConsumer() {
    return consumer();
  }

  /**
   * @return the validated Kafka client security contract
   */
  public KafkaSecurityProps getSecurity() {
    return security();
  }

  /**
   * @return the per-runtime-role Kafka client identity (possibly empty)
   */
  public String getClientId() {
    return clientId();
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static KafkaProps defaults() {
    return new KafkaProps(
        KafkaProducerProps.defaults(),
        KafkaConsumerProps.defaults(),
        KafkaSecurityProps.defaults(),
        "");
  }

  /**
   * @return a copy of this instance with producer replaced by the given value
   */
  public KafkaProps withProducer(KafkaProducerProps producer) {
    return new KafkaProps(producer, consumer, security, clientId);
  }

  /**
   * @return a copy of this instance with consumer replaced by the given value
   */
  public KafkaProps withConsumer(KafkaConsumerProps consumer) {
    return new KafkaProps(producer, consumer, security, clientId);
  }

  /**
   * @return a copy of this instance with security replaced by the given value
   */
  public KafkaProps withSecurity(KafkaSecurityProps security) {
    return new KafkaProps(producer, consumer, security, clientId);
  }

  /**
   * @return a copy of this instance with clientId replaced by the given value
   */
  public KafkaProps withClientId(String clientId) {
    return new KafkaProps(producer, consumer, security, clientId);
  }
}
