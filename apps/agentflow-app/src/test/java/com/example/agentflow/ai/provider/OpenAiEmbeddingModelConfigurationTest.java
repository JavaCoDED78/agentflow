package com.example.agentflow.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.agentflow.ai.application.EmbeddingPort;
import com.example.agentflow.config.AgentFlowProperties;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * S16-02 / S10-12 configuration test for {@link OpenAiEmbeddingModelConfiguration}.
 *
 * <p>Proves two contracts together:
 *
 * <ul>
 *   <li>S16-02 opt-in: the OpenAI embedding beans exist only when {@code
 *       agentflow.ai.provider.openai.embedding.enabled=true}, and are absent otherwise — so the
 *       core app boots without an embedding provider and the consumers' {@code
 *       ObjectProvider<EmbeddingPort>} seam stays empty (the ADR-014 loud-at-call-time idiom).
 *       {@link ApplicationContextRunner} starts a bare context (no Boot auto-configuration), so the
 *       real bean definitions and the {@code @ConditionalOnProperty} gate are exercised, and
 *       constructing the {@link OpenAiEmbeddingModel} is offline (no network, no reachable
 *       provider).
 *   <li>S10-12 resilience wiring: {@code embeddingPort} is the resilient wrapper ({@link
 *       ResilientEmbeddingModel}) that wraps the OpenAI adapter ({@link
 *       OpenAiEmbeddingModelAdapter}), so the domain sees only the resilient port.
 * </ul>
 */
class OpenAiEmbeddingModelConfigurationTest {

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withPropertyValues(
              "agentflow.app-name=agentflow-app",
              "agentflow.security.issuer-uri=https://keycloak.test/realms/agentflow",
              "agentflow.security.audience=agentflow-api")
          .withUserConfiguration(
              OpenAiEmbeddingModelConfiguration.class,
              ProviderExceptionClassifier.class,
              TestPropertiesConfig.class);

  @Test
  void embedding_port_is_wired_only_when_the_embedding_provider_is_enabled() {
    withEmbeddingProperties()
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(context).hasBean("openAiEmbeddingModel");
              assertThat(context.getType("openAiEmbeddingModel"))
                  .isEqualTo(OpenAiEmbeddingModel.class);
              assertThat(context).hasBean("openAiEmbeddingModelAdapter");
              assertThat(context.getType("openAiEmbeddingModelAdapter"))
                  .isEqualTo(OpenAiEmbeddingModelAdapter.class);
              assertThat(context).hasBean("embeddingPort");
              // S10-12: the port is the resilient wrapper, not the raw adapter.
              assertThat(context.getType("embeddingPort")).isEqualTo(ResilientEmbeddingModel.class);
            });
  }

  @Test
  void no_embedding_port_is_created_by_default() {
    // No property set: the conditional is not satisfied, so the port (and the model) are absent.
    runner.run(
        context -> {
          assertThat(context).hasNotFailed();
          assertThat(context).doesNotHaveBean(EmbeddingPort.class);
        });
  }

  @Test
  void the_wired_port_wraps_the_openai_adapter() {
    withEmbeddingProperties()
        .run(
            context -> {
              EmbeddingPort port = context.getBean(EmbeddingPort.class);
              // S10-12: the resilient wrapper is the port, and it delegates to the OpenAI adapter.
              assertThat(port).isInstanceOf(ResilientEmbeddingModel.class);
              assertThat(((ResilientEmbeddingModel) port).delegate())
                  .isInstanceOf(OpenAiEmbeddingModelAdapter.class);
            });
  }

  @Test
  void the_bound_values_reach_the_model_options() {
    withEmbeddingProperties()
        .run(
            context -> {
              OpenAiEmbeddingModel model =
                  (OpenAiEmbeddingModel) context.getBean("openAiEmbeddingModel");
              assertThat(model.getOptions().getModel()).isEqualTo("nomic-embed-text");
              assertThat(model.getOptions().getBaseUrl()).isEqualTo("http://localhost:11434/v1");
              assertThat(model.getOptions().getApiKey()).isEqualTo("ollama-test-key");
            });
  }

  @Test
  void an_empty_api_key_leaves_the_model_option_key_null() {
    // Mirrors the chat idiom: an absent / empty secret leaves the option key null (the client
    // resolves OPENAI_API_KEY from the environment at call time; Ollama ignores auth entirely), so
    // a misconfigured deployment fails at the provider, never at boot.
    runner
        .withPropertyValues(
            "agentflow.ai.provider.openai.embedding.enabled=true",
            "agentflow.ai.provider.openai.embedding.api-key=",
            "agentflow.ai.provider.openai.embedding.base-url=http://localhost:11434/v1",
            "agentflow.ai.provider.openai.embedding.model=nomic-embed-text")
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              OpenAiEmbeddingModel model =
                  (OpenAiEmbeddingModel) context.getBean("openAiEmbeddingModel");
              assertThat(model.getOptions().getApiKey()).isNull();
            });
  }

  private ApplicationContextRunner withEmbeddingProperties() {
    return runner.withPropertyValues(
        "agentflow.ai.provider.openai.embedding.enabled=true",
        "agentflow.ai.provider.openai.embedding.api-key=ollama-test-key",
        "agentflow.ai.provider.openai.embedding.base-url=http://localhost:11434/v1",
        "agentflow.ai.provider.openai.embedding.model=nomic-embed-text");
  }

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(AgentFlowProperties.class)
  static class TestPropertiesConfig {}
}
