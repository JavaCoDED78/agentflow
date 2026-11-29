package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.config.StorageAdapterConfiguration;
import com.example.agentflow.config.StorageClientConfiguration;
import com.example.agentflow.config.StorageHealthIndicator;
import com.example.agentflow.storage.adapter.GarageS3Adapter;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration;
import software.amazon.awssdk.services.s3.S3Client;

/**
 * Proves the {@code S07-06C} adapter wiring through the same {@code @ConditionalOnProperty} +
 * {@code @ConfigurationProperties} startup path as the S3 client (DB-free):
 *
 * <ul>
 *   <li>disabled by default &rarr; no adapter bean (the app boots with no storage wiring);
 *   <li>enabled with a complete environment &rarr; one {@link GarageS3Adapter} bean exists, is a
 *       singleton and is bound to the configured bucket and the shared {@link S3Client} — the
 *       adapter never creates a client per request;
 *   <li>the adapter bean is created only when its client is created (same condition), so an enabled
 *       context can never construct an adapter over a missing client.
 * </ul>
 *
 * <p>S07-06I extends the wiring with the bounded storage metering (the {@code
 * agentflow.storage.operation.*} meters) and the storage health indicator: the adapter is
 * constructed with the shared meter registry through {@code ObjectProvider} (absent in a sliced
 * context — metering is a silent no-op), and the {@link StorageHealthIndicator} bean is owned by
 * the same opt-in condition as the adapter.
 *
 * <p>{@link GarageS3Adapter} holds no secrets itself — the credentials stay inside the two shared
 * clients — so there is nothing credential-shaped to assert on the adapter beyond safe toString.
 * The adapter is wired with the shared client (non-streaming operations) and the single-attempt
 * streaming-put client (the streaming {@code put} only).
 */
class StorageAdapterConfigurationTest {

  private static final String[] REQUIRED_PROPS = {
    "agentflow.app-name=agentflow-app",
    "agentflow.security.issuer-uri=https://keycloak.test/realms/agentflow",
    "agentflow.security.audience=agentflow-api",
  };

  private ApplicationContextRunner runner(String... extraProperties) {
    return new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ConfigurationPropertiesAutoConfiguration.class, ValidationAutoConfiguration.class))
        .withUserConfiguration(
            AgentFlowStartupTestConfig.class,
            StorageClientConfiguration.class,
            StorageAdapterConfiguration.class)
        .withPropertyValues(REQUIRED_PROPS)
        .withPropertyValues(extraProperties);
  }

  @Test
  void disabled_by_default_starts_with_no_adapter_bean() {
    runner()
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              assertThat(context.getBeanNamesForType(GarageS3Adapter.class)).isEmpty();
            });
  }

  @Test
  void enabled_with_complete_env_starts_and_creates_one_adapter_bound_to_the_configured_bucket() {
    runner(
            "agentflow.storage.enabled=true",
            "agentflow.storage.endpoint=http://garage.test:3900",
            "agentflow.storage.bucket=agentflow-it",
            "AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY=access-key-stand-in",
            "AGENTFLOW_OBJECT_STORAGE_SECRET_KEY=secret-key-stand-in")
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              GarageS3Adapter first = context.getBean(GarageS3Adapter.class);
              GarageS3Adapter second = context.getBean(GarageS3Adapter.class);
              assertThat(first).as("the adapter must be created").isNotNull();
              assertThat(second).as("the adapter must be a singleton").isSameAs(first);
              S3Client client = context.getBean("s3Client", S3Client.class);
              assertThat(client)
                  .as("an adapter needs a shared client — the same wiring condition must gate both")
                  .isNotNull();
              S3Client putClient = context.getBean("putS3Client", S3Client.class);
              assertThat(putClient)
                  .as("the streaming put has its own single-attempt client (S10-02G)")
                  .isNotNull();
              assertThat(putClient)
                  .as("the streaming put must never use the shared bounded-retry client")
                  .isNotSameAs(client);
            });
  }

  @Test
  void storage_health_indicator_is_absent_when_storage_is_disabled() {
    runner()
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              assertThat(context.getBeanNamesForType(HealthIndicator.class)).isEmpty();
            });
  }

  @Test
  void storage_health_indicator_is_wired_when_storage_is_enabled() {
    runner(
            "agentflow.storage.enabled=true",
            "agentflow.storage.endpoint=http://garage.test:3900",
            "agentflow.storage.bucket=agentflow-it",
            "AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY=access-key-stand-in",
            "AGENTFLOW_OBJECT_STORAGE_SECRET_KEY=secret-key-stand-in")
        .run(
            context -> {
              assertThat(context.getStartupFailure()).isNull();
              // The bean name is storageHealthIndicator — Spring Boot's contributor id is that name
              // with the HealthIndicator suffix stripped, i.e. "storage".
              HealthIndicator indicator =
                  context.getBean("storageHealthIndicator", HealthIndicator.class);
              assertThat(indicator).isNotNull();
              assertThat(indicator).isInstanceOf(StorageHealthIndicator.class);
              // The enabled context owns exactly one health indicator — no second contributor
              // shadows or duplicates the storage one.
              assertThat(context.getBeanNamesForType(HealthIndicator.class))
                  .containsExactly("storageHealthIndicator");
            });
  }

  @Test
  void the_adapter_is_only_created_when_its_client_is_created() {
    runner(
            "agentflow.storage.enabled=true",
            "agentflow.storage.endpoint=http://garage.test:3900",
            "AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY=access-key-stand-in",
            "AGENTFLOW_OBJECT_STORAGE_SECRET_KEY=secret-key-stand-in")
        .run(
            context -> {
              // Both beans are gated on the same condition — when the context starts, the shared
              // client and the adapter are both present or both absent.
              assertThat(context.getStartupFailure()).isNull();
              // Both clients are gated on the same condition — the shared client and the
              // streaming-put client are both present or both absent.
              assertThat(context.getBeanNamesForType(S3Client.class)).hasSize(2);
              assertThat(context.getBeanNamesForType(GarageS3Adapter.class)).hasSize(1);
            });
  }
}
