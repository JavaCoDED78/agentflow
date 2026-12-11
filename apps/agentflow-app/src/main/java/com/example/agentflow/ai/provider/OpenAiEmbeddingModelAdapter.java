package com.example.agentflow.ai.provider;

import com.example.agentflow.ai.application.EmbeddingPort;
import com.example.agentflow.ai.application.EmbeddingRequest;
import com.example.agentflow.ai.application.EmbeddingResponse;
import com.example.agentflow.ai.application.EmbeddingUsage;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.embedding.DefaultEmbeddingOptions;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;

/**
 * The concrete Spring AI (OpenAI-compatible) adapter behind {@link EmbeddingPort} (S16-02).
 *
 * <p>It is the embedding twin of {@link OpenAiChatModelAdapter}: the single class that renders the
 * neutral {@link EmbeddingRequest} contract into the Spring AI embedding request shape and maps the
 * Spring AI response back to the neutral {@link EmbeddingResponse}. The {@code ingestion} and
 * {@code knowledgebase} modules never see a Spring AI type — they only ever build and read the
 * neutral records behind the port (ADR-014).
 *
 * <p>It depends on the provider-neutral {@link EmbeddingModel} <em>interface</em>, never on the
 * concrete {@link org.springframework.ai.openai.OpenAiEmbeddingModel}: the concrete model is wired
 * by {@link OpenAiEmbeddingModelConfiguration}, so the adapter's mapping logic can be exercised
 * against a fake model in a DB-free unit test, and the provider SDK stays behind the configuration
 * boundary.
 *
 * <p><b>Model flow.</b> The neutral contract always carries the embedding model ({@link
 * EmbeddingRequest#model()} is validated non-blank up front) — in production that is the
 * knowledge-base pin ({@code knowledge_bases.embedding_model}) the ingestion and retrieval callers
 * pass. The adapter renders it into the per-request Spring AI options, and the OpenAI model merges
 * the request options over its configured defaults, so the per-request model always wins; the
 * configured default model is the documented fallback, never an override of the pin.
 *
 * <p><b>Ordering.</b> One vector per input text, in the same order: the vectors are re-ordered by
 * the provider-reported index whenever every result carries one, because the ingestion pipeline
 * pairs a vector with its chunk by position, never by content. A provider that returns no vectors,
 * or a null / empty vector, fails the call with {@link IllegalStateException} — a loud, permanent
 * fault, never a silently truncated result.
 *
 * <p><b>Accounting.</b> The token count is derived from the provider's {@link Usage} (an embedding
 * call consumes prompt tokens only) and is {@code null} when the provider reports none; the
 * dimension is the width of the first vector. No content ever reaches a log or a metric — this
 * adapter does not log at all; the resilience layer ({@link ResilientEmbeddingModel}) records only
 * bounded reason / model labels.
 */
public final class OpenAiEmbeddingModelAdapter implements EmbeddingPort {

  private final EmbeddingModel embeddingModel;

  /**
   * @param embeddingModel the Spring AI embedding model the adapter talks to; the provider-neutral
   *     {@link EmbeddingModel} interface, so the concrete {@link
   *     org.springframework.ai.openai.OpenAiEmbeddingModel} is created elsewhere (@link
   *     OpenAiEmbeddingModelConfiguration)
   * @throws NullPointerException if {@code embeddingModel} is {@code null}
   */
  public OpenAiEmbeddingModelAdapter(EmbeddingModel embeddingModel) {
    this.embeddingModel = Objects.requireNonNull(embeddingModel, "embeddingModel must not be null");
  }

  @Override
  public EmbeddingResponse embed(EmbeddingRequest request) {
    List<String> texts = request.texts();
    // The per-request model rides on the request options; the model's own defaults (API key, base
    // URL, default model) come from the adapter's wiring, not from here.
    org.springframework.ai.embedding.EmbeddingRequest aiRequest =
        new org.springframework.ai.embedding.EmbeddingRequest(
            texts, DefaultEmbeddingOptions.builder().model(request.model()).build());
    org.springframework.ai.embedding.EmbeddingResponse aiResponse = embeddingModel.call(aiRequest);
    return toResponse(request, aiResponse);
  }

  private static EmbeddingResponse toResponse(
      EmbeddingRequest request, org.springframework.ai.embedding.EmbeddingResponse aiResponse) {
    List<Embedding> results = aiResponse.getResults();
    if (results == null || results.isEmpty()) {
      // A provider that vectorizes nothing is a permanent contract fault: fail loudly here, never
      // hand an empty result to the caller that pairs vectors with chunks by position.
      throw new IllegalStateException(
          "provider returned no embeddings for a " + request.texts().size() + "-text request");
    }
    List<float[]> vectors = new ArrayList<>(results.size());
    for (Embedding embedding : inInputOrder(results)) {
      float[] vector = embedding.getOutput();
      if (vector == null || vector.length == 0) {
        throw new IllegalStateException(
            "provider returned a null or empty embedding for a text of the request");
      }
      vectors.add(vector);
    }
    EmbeddingResponseMetadata metadata = aiResponse.getMetadata();
    String model =
        (metadata == null || metadata.getModel() == null) ? request.model() : metadata.getModel();
    return new EmbeddingResponse(model, vectors, toUsage(metadata, vectors.get(0).length));
  }

  /**
   * Re-orders the results by the provider-reported index whenever every result carries one, so the
   * vector at result position {@code i} always belongs to the text at input position {@code i}.
   * When any index is missing the provider order is kept — there is nothing to re-order by.
   */
  private static List<Embedding> inInputOrder(List<Embedding> results) {
    for (Embedding embedding : results) {
      if (embedding.getIndex() == null) {
        return results;
      }
    }
    return results.stream().sorted(Comparator.comparingInt(Embedding::getIndex)).toList();
  }

  private static EmbeddingUsage toUsage(EmbeddingResponseMetadata metadata, int dimensions) {
    if (metadata == null) {
      return null;
    }
    Usage usage = metadata.getUsage();
    // EmptyUsage is Spring AI's "the provider reported no usage" sentinel (zero tokens on every
    // field): treat it exactly like a missing usage so the domain sees null rather than a bogus
    // zero-token accounting (which would be read as a free request by cost accounting).
    if (usage == null || usage instanceof EmptyUsage) {
      return null;
    }
    // An embedding call consumes prompt tokens only; the provider reports them as promptTokens.
    Integer promptTokens = usage.getPromptTokens();
    return new EmbeddingUsage(promptTokens == null ? 0L : promptTokens.longValue(), dimensions);
  }
}
