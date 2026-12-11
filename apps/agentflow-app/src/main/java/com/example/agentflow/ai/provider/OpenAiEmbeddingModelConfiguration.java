package com.example.agentflow.ai.provider;

import com.example.agentflow.ai.application.EmbeddingPort;
import com.example.agentflow.ai.application.ProviderResiliencePolicy;
import com.example.agentflow.config.AgentFlowProperties;
import com.example.agentflow.config.props.AiProps;
import com.example.agentflow.config.props.AiTimeoutProps;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.time.Duration;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.util.StringUtils;

/**
 * Opt-in wiring of an OpenAI-compatible {@link EmbeddingPort} behind the neutral port (S16-02).
 *
 * <p>The whole configuration is <em>opt-in</em>: the beans exist only when the application is
 * explicitly told to use the embedding provider, {@code
 * agentflow.ai.provider.openai.embedding.enabled=true}. The default profile (and the integration /
 * smoke runs) never set it, so the core app boots exactly as before — with <b>no</b> {@link
 * EmbeddingModel} bean and <b>no</b> {@link EmbeddingPort} bean, and the consumers' {@code
 * ObjectProvider<EmbeddingPort>} seam stays empty (the ADR-014 loud-at-call-time idiom). The gate
 * is a sibling of the chat gate ({@code agentflow.ai.provider=openai}, see {@link
 * OpenAiChatModelConfiguration}) rather than the same property: an embedding-only run (the local
 * S16-02 E2E against Ollama) enables embeddings without also switching on the chat provider.
 *
 * <p>The endpoint is any OpenAI-compatible embeddings endpoint. The API key and base URL come from
 * the environment / secrets, never hardcoded. The key is read from {@code
 * agentflow.ai.provider.openai.embedding.api-key} or the {@code OPENAI_API_KEY} environment
 * variable; the base URL and model default to the OpenAI public endpoint and {@code
 * text-embedding-3-small} (the default is a documented placeholder, never a real credential). A
 * missing key does not fail boot — the OpenAI client resolves {@code OPENAI_API_KEY} from the
 * environment at call time (Ollama ignores auth entirely) — but a call without a key will be
 * rejected by the provider, which is the correct fail-fast for a missing secret. The local E2E
 * points the base URL at {@code http://localhost:11434/v1} (Ollama). The model property is a
 * documented placeholder default: in production the effective model is the knowledge-base pin
 * carried per request ({@code knowledge_bases.embedding_model}), which the adapter renders into the
 * request options and which always wins over this default.
 *
 * <p>The model bean is the provider-neutral {@link EmbeddingModel} interface; {@link
 * #openAiEmbeddingModelAdapter(EmbeddingModel)} adapts it to the neutral {@link EmbeddingPort} via
 * {@link OpenAiEmbeddingModelAdapter}, and {@link #embeddingPort(OpenAiEmbeddingModelAdapter,
 * ProviderExceptionClassifier, ObjectProvider, ObjectProvider)} wraps that adapter with the S10-12
 * resilience layer ({@link ResilientEmbeddingModel}), so the domain depends only on the port. The
 * adapter itself depends on the {@link EmbeddingModel} interface, which is why it can be
 * unit-tested against a fake model.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "agentflow.ai.provider.openai.embedding",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = false)
public class OpenAiEmbeddingModelConfiguration {

  private final AgentFlowProperties properties;

  public OpenAiEmbeddingModelConfiguration(AgentFlowProperties properties) {
    this.properties = properties;
  }

  /**
   * The OpenAI-compatible {@link EmbeddingModel} used by the adapter.
   *
   * @param apiKey the provider API key, from {@code agentflow.ai.provider.openai.embedding.api-key}
   *     or {@code OPENAI_API_KEY}; {@code null} / empty when the secret is absent (the client falls
   *     back to {@code OPENAI_API_KEY} from the environment)
   * @param baseUrl the provider base URL; {@code null} / empty uses the OpenAI default endpoint
   * @param model the model id the model calls by default; a documented placeholder — the effective
   *     per-call model is the knowledge-base pin carried on the request
   * @return the OpenAI embedding model wired with the secret-bearing options
   */
  @Bean
  public EmbeddingModel openAiEmbeddingModel(
      @Value("${agentflow.ai.provider.openai.embedding.api-key:}") String apiKey,
      @Value("${agentflow.ai.provider.openai.embedding.base-url:}") String baseUrl,
      @Value("${agentflow.ai.provider.openai.embedding.model:text-embedding-3-small}")
          String model) {
    AiTimeoutProps timeout = properties.getAi().getTimeout();
    OpenAiEmbeddingOptions.Builder options =
        OpenAiEmbeddingOptions.builder()
            .apiKey(StringUtils.hasText(apiKey) ? apiKey : null)
            .model(model);
    // Only set an explicit base URL when one is configured; leaving it null keeps the OpenAI
    // default endpoint (so a plain key + no base URL still works against the public API).
    if (StringUtils.hasText(baseUrl)) {
      options.baseUrl(baseUrl);
    }
    return OpenAiEmbeddingModel.builder()
        .openAiClient(
            rawOpenAiClient(apiKey, baseUrl, timeout.getConnectSeconds(), timeout.getReadSeconds()))
        .options(options.build())
        .build();
  }

  /**
   * Builds the underlying OpenAI client with explicit connect / read timeouts (S09-09). This
   * mirrors the chat configuration's client construction ({@link OpenAiChatModelConfiguration}) so
   * the connect/read timeouts are the single source of the provider's HTTP-client bounds for the
   * embedding path as well.
   *
   * @param apiKey the provider API key (a documented placeholder when the secret is absent)
   * @param baseUrl the provider base URL; empty uses the OpenAI default endpoint
   * @param connectSeconds the connect timeout in seconds
   * @param readSeconds the read timeout in seconds
   * @return an OpenAI client bound to the connect/read timeouts
   */
  private static com.openai.client.OpenAIClient rawOpenAiClient(
      String apiKey, String baseUrl, long connectSeconds, long readSeconds) {
    com.openai.core.Timeout sdkTimeout =
        com.openai.core.Timeout.builder()
            .connect(Duration.ofSeconds(connectSeconds))
            .read(Duration.ofSeconds(readSeconds))
            .build();
    com.openai.core.ClientOptions.Builder clientOptions =
        com.openai.core.ClientOptions.builder()
            .apiKey(apiKey)
            .timeout(sdkTimeout)
            .httpClient(SpringAiOpenAiHttpClient.builder().timeout(sdkTimeout).build());
    if (StringUtils.hasText(baseUrl)) {
      clientOptions.baseUrl(baseUrl);
    }
    return new com.openai.client.OpenAIClientImpl(clientOptions.build());
  }

  /**
   * The OpenAI adapter behind the port (S16-02): the single class that renders the neutral
   * embedding contract into the Spring AI shape.
   *
   * @param openAiEmbeddingModel the OpenAI model to wrap (see {@link #openAiEmbeddingModel(...)})
   * @return the OpenAI adapter implementing {@link EmbeddingPort}
   */
  @Bean
  public OpenAiEmbeddingModelAdapter openAiEmbeddingModelAdapter(
      EmbeddingModel openAiEmbeddingModel) {
    return new OpenAiEmbeddingModelAdapter(openAiEmbeddingModel);
  }

  /**
   * The provider-neutral port the ingestion / knowledgebase modules call, wrapped with the S10-12
   * resilience layer (bounded retry, overall timeout, concurrency cap). The domain sees the
   * resilient port only — it never sees a provider SDK type or a timeout.
   *
   * @param adapter the OpenAI adapter to wrap (see {@link
   *     #openAiEmbeddingModelAdapter(EmbeddingModel)})
   * @param classifier the exception-to-failure-reason classifier (S09-09)
   * @param meterRegistryProvider the provider of the {@link MeterRegistry} the S13-13 embedding
   *     meters are registered on; absent in sliced contexts, in which case metering is a silent
   *     no-op
   * @param tracerProvider the provider of the {@link SdkTracerProvider} the provider-call span is
   *     built from; absent when no tracing is wired, in which case no span is created
   * @return the resilient port implementing {@link EmbeddingPort}
   */
  @Primary
  @Bean
  public EmbeddingPort embeddingPort(
      OpenAiEmbeddingModelAdapter adapter,
      ProviderExceptionClassifier classifier,
      ObjectProvider<MeterRegistry> meterRegistryProvider,
      ObjectProvider<SdkTracerProvider> tracerProvider) {
    AiProps ai = properties.getAi();
    ProviderResiliencePolicy policy =
        ProviderResiliencePolicy.of(
            ai.getRetry().getMaxAttempts(),
            Duration.ofSeconds(ai.getRetry().getBaseDelaySeconds()),
            ai.getRetry().getMultiplier(),
            Duration.ofSeconds(ai.getRetry().getMaxDelaySeconds()),
            ai.getRetry().isJitter());
    SdkTracerProvider provider = tracerProvider.getIfAvailable();
    Tracer tracer = provider == null ? null : provider.get("com.example.agentflow.ai.provider");
    MeterRegistry meterRegistry = meterRegistryProvider.getIfAvailable();
    return ResilientEmbeddingModel.of(
        adapter,
        policy,
        classifier::classify,
        Duration.ofSeconds(ai.getTimeout().getOverallSeconds()),
        ai.getMaxParallelCalls(),
        meterRegistry,
        tracer);
  }
}
