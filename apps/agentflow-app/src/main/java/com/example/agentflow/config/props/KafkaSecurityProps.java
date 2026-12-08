package com.example.agentflow.config.props;

import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.config.SslConfigs;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/**
 * Kafka client security settings (S15-44). Bound from {@code agentflow.kafka.security.*}.
 *
 * <p>The Kubernetes Kafka cluster offers exactly one client surface (ADR-030 §7): TLS with
 * SCRAM-SHA-512 authentication ({@code SASL_SSL}). These settings carry that contract as typed
 * configuration; the credentials themselves are <b>never</b> values — the SCRAM JAAS config arrives
 * from the mirrored KafkaUser Secret (env {@code AGENTFLOW_KAFKA_SASL_JAAS_CONFIG}) and the
 * truststore is mounted from the mirrored cluster CA Secret (invariant 8: no secrets in
 * configuration, values or logs).
 *
 * <p>The default protocol is {@code PLAINTEXT} — the development posture (a local broker, no
 * credentials). A cluster deployment renders {@code SASL_SSL} from the Helm {@code kafka} block;
 * {@link #validate()} then fails the startup loudly when the credential or trust wiring is
 * incomplete, instead of letting a half-wired client discover the gap at the first send.
 *
 * <p>Validation messages name the offending property and the remedy — never a value (the JAAS
 * config carries the SCRAM password; it is never logged or echoed).
 */
@Validated
public record KafkaSecurityProps(
    /**
     * The transport security protocol (Kafka {@code security.protocol}). {@code PLAINTEXT} by
     * default (the development posture); {@code SASL_SSL} is the cluster's only secure surface
     * (ADR-030 §7 — no published plaintext listener). Any other value fails {@link #validate()}.
     */
    @DefaultValue("PLAINTEXT") String securityProtocol,

    /**
     * The SASL mechanism (Kafka {@code sasl.mechanism}). {@code SCRAM-SHA-512} — the mechanism the
     * cluster's KafkaUsers are generated with (S15-42, ADR-030 §7). Required (and the only accepted
     * value) when {@code securityProtocol} is {@code SASL_SSL}.
     */
    @DefaultValue("SCRAM-SHA-512") String saslMechanism,

    /**
     * The ready-made SCRAM JAAS configuration (Kafka {@code sasl.jaas.config}), bound from {@code
     * ${AGENTFLOW_KAFKA_SASL_JAAS_CONFIG:}} — the mirrored KafkaUser Secret carries it (envFrom
     * secretRef, never a value). Required when {@code securityProtocol} is {@code SASL_SSL}; never
     * logged.
     */
    @DefaultValue("") String saslJaasConfig,

    /**
     * The truststore location (Kafka {@code ssl.truststore.location}), bound from {@code
     * ${AGENTFLOW_KAFKA_SSL_TRUSTSTORE_LOCATION:/etc/agentflow/kafka-ca/ca.p12}} — the PKCS12
     * truststore the chart mounts from the mirrored cluster CA Secret. Required when {@code
     * securityProtocol} is {@code SASL_SSL}.
     */
    @DefaultValue("/etc/agentflow/kafka-ca/ca.p12") String sslTruststoreLocation,

    /**
     * The truststore type (Kafka {@code ssl.truststore.type}). {@code PKCS12} — the format the
     * Strimzi-generated {@code ca.p12} truststore carries.
     */
    @DefaultValue("PKCS12") String sslTruststoreType,

    /**
     * The truststore integrity password (Kafka {@code ssl.truststore.password}), bound from {@code
     * ${AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD:}} — the mirrored Secret carries it (the integrity
     * password of PUBLIC CA material, not a Kafka credential; S15-43). Never logged.
     */
    @DefaultValue("") String sslTruststorePassword) {

  private static final String PROTOCOL_PLAINTEXT = "PLAINTEXT";
  private static final String PROTOCOL_SASL_SSL = "SASL_SSL";
  private static final String MECHANISM_SCRAM_SHA_512 = "SCRAM-SHA-512";

  /**
   * @return whether the secure transport surface ({@code SASL_SSL}) is configured
   */
  public boolean isSecureTransport() {
    return PROTOCOL_SASL_SSL.equals(securityProtocol);
  }

  /**
   * Fail the startup loudly on an incomplete or unsupported security contract (S15-44: a persistent
   * config error is never masked). The messages name the property and the remedy — never a value
   * (the JAAS config carries the SCRAM password; invariant 8).
   *
   * @throws IllegalStateException when the protocol is unsupported, or {@code SASL_SSL} is
   *     configured without the mechanism, the JAAS config or the truststore location
   */
  public void validate() {
    if (!PROTOCOL_PLAINTEXT.equals(securityProtocol) && !isSecureTransport()) {
      throw new IllegalStateException(
          "agentflow.kafka.security.security-protocol must be PLAINTEXT or SASL_SSL — SASL_SSL "
              + "is the cluster's only secure surface (ADR-030 §7); no other protocol is wired");
    }
    if (isSecureTransport()) {
      if (!MECHANISM_SCRAM_SHA_512.equals(saslMechanism)) {
        throw new IllegalStateException(
            "agentflow.kafka.security.sasl-mechanism must be SCRAM-SHA-512 — the mechanism the "
                + "cluster's KafkaUsers are generated with (S15-42, ADR-030 §7)");
      }
      if (saslJaasConfig == null || saslJaasConfig.isBlank()) {
        throw new IllegalStateException(
            "agentflow.kafka.security.sasl-jaas-config is required when security-protocol is "
                + "SASL_SSL — the SCRAM credentials arrive from the mirrored KafkaUser Secret "
                + "(scripts/kafka-provision-k8s.sh; the value is never logged)");
      }
      if (sslTruststoreLocation == null || sslTruststoreLocation.isBlank()) {
        throw new IllegalStateException(
            "agentflow.kafka.security.ssl-truststore-location is required when "
                + "security-protocol is SASL_SSL — the cluster CA truststore (ca.p12) is mounted "
                + "from the mirrored CA Secret (scripts/kafka-provision-k8s.sh)");
      }
    }
  }

  /**
   * @return the Kafka client properties for the security contract — empty for {@code PLAINTEXT};
   *     for {@code SASL_SSL} the protocol, mechanism, JAAS config and truststore wiring. The caller
   *     must {@link #validate()} first; the truststore password is carried only when set.
   */
  public Map<String, Object> clientProperties() {
    Map<String, Object> props = new HashMap<>();
    if (!isSecureTransport()) {
      return props;
    }
    props.put(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, securityProtocol);
    props.put(SaslConfigs.SASL_MECHANISM, saslMechanism);
    props.put(SaslConfigs.SASL_JAAS_CONFIG, saslJaasConfig);
    props.put(SslConfigs.SSL_TRUSTSTORE_LOCATION_CONFIG, sslTruststoreLocation);
    props.put(SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG, sslTruststoreType);
    if (sslTruststorePassword != null && !sslTruststorePassword.isBlank()) {
      props.put(SslConfigs.SSL_TRUSTSTORE_PASSWORD_CONFIG, sslTruststorePassword);
    }
    return props;
  }

  /**
   * @return a ready-to-bind instance with every default applied
   */
  public static KafkaSecurityProps defaults() {
    return new KafkaSecurityProps(
        PROTOCOL_PLAINTEXT,
        MECHANISM_SCRAM_SHA_512,
        "",
        "/etc/agentflow/kafka-ca/ca.p12",
        "PKCS12",
        "");
  }
}
