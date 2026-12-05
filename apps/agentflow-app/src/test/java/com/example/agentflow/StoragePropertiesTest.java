package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.StorageProps;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationPropertiesBindException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;

/**
 * Proves the {@code S10-02} storage-config acceptance through the real {@code @Validated} +
 * {@code @ConfigurationProperties} binding path: the {@code agentflow.storage.*} group binds from
 * configuration with its safe defaults, the bucket is <b>private</b> — there is no public-access
 * knob in the config, so public/anonymous access can never be opted in — and an invalid value fails
 * startup. DB-free: no {@code DataSource} / S3 dependency, so an {@link ApplicationContextRunner}
 * exercises the configuration-to-bean path without Testcontainers (the same pattern {@code
 * ToolExecutionConfigurationTest} uses for the tool caps).
 */
class StoragePropertiesTest {

  private static final String[] REQUIRED_PROPS = {
    "agentflow.app-name=agentflow-app",
    "agentflow.security.issuer-uri=https://keycloak.test/realms/agentflow",
    "agentflow.security.audience=agentflow-api"
  };

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  ConfigurationPropertiesAutoConfiguration.class,
                  ValidationAutoConfiguration.class))
          .withUserConfiguration(AgentFlowStartupTestConfig.class)
          .withPropertyValues(REQUIRED_PROPS);

  @Test
  void storage_group_binds_with_the_safe_defaults() {
    runner.run(
        context -> {
          assertThat(context.getStartupFailure()).isNull();
          StorageProps storage = context.getBean(AgentFlowProperties.class).getStorage();
          assertThat(storage.getBucket()).isEqualTo("agentflow");
          assertThat(storage.getRegion()).isEqualTo("garage");
          // The endpoint is environment-specific and supplied by a profile (never defaulted here).
          assertThat(storage.getEndpoint()).isNull();
          // The S07-06A defaults: opt-in client, path-style addressing, bounded transport settings.
          assertThat(storage.isEnabled()).isFalse();
          assertThat(storage.isPathStyleAddressing()).isTrue();
          assertThat(storage.getConnectionTimeoutSeconds()).isEqualTo(5);
          assertThat(storage.getRequestTimeoutSeconds()).isEqualTo(30);
          assertThat(storage.getMaxRetryAttempts()).isEqualTo(3);
        });
  }

  @Test
  void storage_transport_settings_bind_from_agentflow_storage() {
    runner
        .withPropertyValues(
            "agentflow.storage.enabled=true",
            "agentflow.storage.path-style-addressing=false",
            "agentflow.storage.connection-timeout-seconds=10",
            "agentflow.storage.request-timeout-seconds=45",
            "agentflow.storage.max-retry-attempts=7")
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              StorageProps storage = context.getBean(AgentFlowProperties.class).getStorage();
              assertThat(storage.isEnabled()).isTrue();
              assertThat(storage.isPathStyleAddressing()).isFalse();
              assertThat(storage.getConnectionTimeoutSeconds()).isEqualTo(10);
              assertThat(storage.getRequestTimeoutSeconds()).isEqualTo(45);
              assertThat(storage.getMaxRetryAttempts()).isEqualTo(7);
            });
  }

  @Test
  void a_zero_connection_timeout_fails_startup() {
    runner
        .withPropertyValues("agentflow.storage.connection-timeout-seconds=0")
        .run(
            context -> {
              Throwable failure = context.getStartupFailure();
              assertThat(failure).isInstanceOf(ConfigurationPropertiesBindException.class);
              assertThat(failureText(failure))
                  .contains("agentflow.storage.connection-timeout-seconds");
            });
  }

  @Test
  void a_zero_request_timeout_fails_startup() {
    runner
        .withPropertyValues("agentflow.storage.request-timeout-seconds=0")
        .run(
            context -> {
              Throwable failure = context.getStartupFailure();
              assertThat(failure).isInstanceOf(ConfigurationPropertiesBindException.class);
              assertThat(failureText(failure))
                  .contains("agentflow.storage.request-timeout-seconds");
            });
  }

  @Test
  void a_negative_max_retry_attempts_fails_startup() {
    runner
        .withPropertyValues("agentflow.storage.max-retry-attempts=-1")
        .run(
            context -> {
              Throwable failure = context.getStartupFailure();
              assertThat(failure).isInstanceOf(ConfigurationPropertiesBindException.class);
              assertThat(failureText(failure)).contains("agentflow.storage.max-retry-attempts");
            });
  }

  /**
   * Collect the full causal chain into one text blob, so the property name surfaces wherever it
   * appears.
   */
  private static String failureText(Throwable failure) {
    StringBuilder text =
        new StringBuilder(failure.getMessage() == null ? "" : failure.getMessage());
    for (Throwable t = failure.getCause(); t != null; t = t.getCause()) {
      if (t.getMessage() != null) {
        text.append('\n').append(t.getMessage());
      }
    }
    return text.toString();
  }

  @Test
  void no_public_access_knob_exists_in_the_storage_configuration() {
    // S07-06G: public/anonymous access is forbidden — there is no public-access field anywhere in
    // the storage config hierarchy, so an operator cannot opt into it, and any unknown
    // `agentflow.storage.*` key (such as a stale `public-access=public`) is ignored and cannot
    // change the bucket's access policy (fail-closed). The structure is the whole guarantee.
    Class<?> type = StorageProps.class;
    while (type != null && type != Object.class) {
      for (java.lang.reflect.Field field : type.getDeclaredFields()) {
        String name = field.getName().toLowerCase().replace("-", "").replace("_", "");
        assertThat(name)
            .as("the storage config must not carry a public-access knob")
            .doesNotContain("publicaccess")
            .doesNotContain("publicurl")
            .doesNotContain("anonymous");
      }
      type = type.getSuperclass();
    }
  }

  @Test
  void a_stale_public_access_key_cannot_turn_public_access_on() {
    // The documented fail-closed behavior: a config key that no longer exists is ignored, so the
    // bucket stays private no matter what an operator wrote.
    runner
        .withPropertyValues("agentflow.storage.public-access=public")
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              StorageProps storage = context.getBean(AgentFlowProperties.class).getStorage();
              assertThat(storage).as("the typed storage config must bind").isNotNull();
            });
  }

  @Test
  void custom_endpoint_bucket_region_bind_from_agentflow_storage() {
    runner
        .withPropertyValues(
            "agentflow.storage.endpoint=http://garage.internal:3900",
            "agentflow.storage.bucket=other-bucket",
            "agentflow.storage.region=eu-west-1")
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              StorageProps storage = context.getBean(AgentFlowProperties.class).getStorage();
              assertThat(storage.getEndpoint()).isEqualTo("http://garage.internal:3900");
              assertThat(storage.getBucket()).isEqualTo("other-bucket");
              assertThat(storage.getRegion()).isEqualTo("eu-west-1");
            });
  }
}
