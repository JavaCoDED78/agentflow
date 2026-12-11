package com.example.agentflow.ai.provider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.agentflow.ai.application.EmbeddingRequest;
import com.example.agentflow.ai.application.EmbeddingResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.DefaultEmbeddingOptions;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;

/**
 * S16-02 unit tests for {@link OpenAiEmbeddingModelAdapter} (DB-free).
 *
 * <p>The adapter depends on the provider-neutral {@link EmbeddingModel} interface, so the mapping
 * logic is exercised against a {@link FakeEmbeddingModel} — a minimal {@link EmbeddingModel} that
 * captures the Spring AI request the adapter builds and returns a canned Spring AI response. This
 * keeps the test deterministic and free of any network, API key or model dependency, while still
 * driving the real mapping code: the per-request model rendering, the vector ordering, and the
 * {@link org.springframework.ai.embedding.EmbeddingResponse} -> {@link EmbeddingResponse} contract
 * mapping.
 */
class OpenAiEmbeddingModelAdapterTest {

  @Test
  void maps_a_batch_into_the_contract() {
    FakeEmbeddingModel model =
        new FakeEmbeddingModel(
            List.of(new float[] {1f, 2f}, new float[] {3f, 4f}, new float[] {5f, 6f}),
            List.of(0, 1, 2),
            "nomic-embed-text",
            15,
            true);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    EmbeddingResponse response =
        adapter.embed(new EmbeddingRequest("nomic-embed-text", List.of("a", "b", "c")));

    assertThat(response.model()).isEqualTo("nomic-embed-text");
    assertThat(response.embeddings()).hasSize(3);
    assertThat(response.embeddings().get(0)).containsExactly(1f, 2f);
    assertThat(response.embeddings().get(1)).containsExactly(3f, 4f);
    assertThat(response.embeddings().get(2)).containsExactly(5f, 6f);
    assertThat(response.usage()).isNotNull();
    assertThat(response.usage().tokens()).isEqualTo(15L);
    assertThat(response.usage().dimensions()).isEqualTo(2);
  }

  @Test
  void passes_the_request_model_and_the_texts_to_the_provider() {
    FakeEmbeddingModel model =
        new FakeEmbeddingModel(List.of(new float[] {1f}), List.of(0), "m", 3, true);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    adapter.embed(new EmbeddingRequest("nomic-embed-text", List.of("first", "second")));

    org.springframework.ai.embedding.EmbeddingRequest captured = model.captured();
    assertThat(captured.getInstructions()).containsExactly("first", "second");
    // The KB-pinned model rides on the per-request options, so it wins over the configured default.
    DefaultEmbeddingOptions options = (DefaultEmbeddingOptions) captured.getOptions();
    assertThat(options.getModel()).isEqualTo("nomic-embed-text");
  }

  @Test
  void orders_the_vectors_by_the_provider_index() {
    // The provider returns the vectors out of order (index 2, 0, 1): the adapter re-orders them so
    // result position i always belongs to input position i (the ingestion pairing invariant).
    FakeEmbeddingModel model =
        new FakeEmbeddingModel(
            List.of(new float[] {3f}, new float[] {1f}, new float[] {2f}),
            List.of(2, 0, 1),
            "m",
            3,
            false);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    EmbeddingResponse response = adapter.embed(new EmbeddingRequest("m", List.of("a", "b", "c")));

    assertThat(response.embeddings().get(0)).containsExactly(1f);
    assertThat(response.embeddings().get(1)).containsExactly(2f);
    assertThat(response.embeddings().get(2)).containsExactly(3f);
  }

  @Test
  void keeps_the_provider_order_when_an_index_is_missing() {
    FakeEmbeddingModel model =
        new FakeEmbeddingModel(
            List.of(new float[] {1f}, new float[] {2f}), Arrays.asList(null, 1), "m", 2, false);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    EmbeddingResponse response = adapter.embed(new EmbeddingRequest("m", List.of("a", "b")));

    // Nothing to re-order by: the provider order is kept verbatim.
    assertThat(response.embeddings().get(0)).containsExactly(1f);
    assertThat(response.embeddings().get(1)).containsExactly(2f);
  }

  @Test
  void usage_is_null_when_the_provider_reports_none() {
    FakeEmbeddingModel model =
        new FakeEmbeddingModel(List.of(new float[] {1f}), List.of(0), "m", 0, false);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    EmbeddingResponse response = adapter.embed(new EmbeddingRequest("m", List.of("a")));

    assertThat(response.usage()).isNull();
  }

  @Test
  void model_defaults_to_the_request_when_the_metadata_has_no_model() {
    FakeEmbeddingModel model =
        new FakeEmbeddingModel(List.of(new float[] {1f}), List.of(0), null, 1, false);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    EmbeddingResponse response =
        adapter.embed(new EmbeddingRequest("nomic-embed-text", List.of("a")));

    assertThat(response.model()).isEqualTo("nomic-embed-text");
  }

  @Test
  void empty_provider_results_fail_loudly() {
    FakeEmbeddingModel model = new FakeEmbeddingModel(List.of(), List.of(), "m", 0, false);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    assertThatThrownBy(() -> adapter.embed(new EmbeddingRequest("m", List.of("a", "b"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no embeddings")
        .hasMessageContaining("2-text");
  }

  @Test
  void a_null_or_empty_vector_fails_loudly() {
    FakeEmbeddingModel empty =
        new FakeEmbeddingModel(List.of(new float[0]), List.of(0), "m", 1, false);
    OpenAiEmbeddingModelAdapter emptyAdapter = new OpenAiEmbeddingModelAdapter(empty);
    assertThatThrownBy(() -> emptyAdapter.embed(new EmbeddingRequest("m", List.of("a"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("null or empty embedding");

    FakeEmbeddingModel nullVector =
        new FakeEmbeddingModel(Arrays.asList((float[]) null), List.of(0), "m", 1, false);
    OpenAiEmbeddingModelAdapter nullAdapter = new OpenAiEmbeddingModelAdapter(nullVector);
    assertThatThrownBy(() -> nullAdapter.embed(new EmbeddingRequest("m", List.of("a"))))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("null or empty embedding");
  }

  @Test
  void provider_errors_propagate_unchanged() {
    // The adapter never catches or wraps: the resilience layer (ResilientEmbeddingModel) sees the
    // original fault and classifies it.
    RuntimeException boom = new RuntimeException("provider boom");
    FakeEmbeddingModel model =
        new FakeEmbeddingModel(List.of(new float[] {1f}), List.of(0), "m", 1, false);
    model.withFailure(boom);
    OpenAiEmbeddingModelAdapter adapter = new OpenAiEmbeddingModelAdapter(model);

    assertThatThrownBy(() -> adapter.embed(new EmbeddingRequest("m", List.of("a")))).isSameAs(boom);
  }

  @Test
  void constructor_rejects_a_null_model() {
    assertThatThrownBy(() -> new OpenAiEmbeddingModelAdapter(null))
        .isInstanceOf(NullPointerException.class);
  }

  /**
   * A minimal {@link EmbeddingModel} the adapter drives: it captures the Spring AI request it is
   * called with and returns a canned Spring AI response built from the fixture values.
   */
  private static final class FakeEmbeddingModel implements EmbeddingModel {

    private org.springframework.ai.embedding.EmbeddingRequest captured;
    private final List<float[]> vectors;
    private final List<Integer> indices;
    private final String metadataModel;
    private final Integer promptTokens;
    private final boolean includeUsage;
    private RuntimeException failure;

    FakeEmbeddingModel(
        List<float[]> vectors,
        List<Integer> indices,
        String metadataModel,
        Integer promptTokens,
        boolean includeUsage) {
      this.vectors = vectors;
      this.indices = indices;
      this.metadataModel = metadataModel;
      this.promptTokens = promptTokens;
      this.includeUsage = includeUsage;
    }

    void withFailure(RuntimeException failure) {
      this.failure = failure;
    }

    org.springframework.ai.embedding.EmbeddingRequest captured() {
      return captured;
    }

    @Override
    public org.springframework.ai.embedding.EmbeddingResponse call(
        org.springframework.ai.embedding.EmbeddingRequest request) {
      this.captured = request;
      if (failure != null) {
        throw failure;
      }
      List<Embedding> results = new ArrayList<>(vectors.size());
      for (int i = 0; i < vectors.size(); i++) {
        results.add(new Embedding(vectors.get(i), indices.get(i)));
      }
      EmbeddingResponseMetadata metadata = new EmbeddingResponseMetadata();
      metadata.setModel(metadataModel);
      if (includeUsage) {
        metadata.setUsage(new DefaultUsage(promptTokens, 0, promptTokens));
      }
      return new org.springframework.ai.embedding.EmbeddingResponse(results, metadata);
    }

    @Override
    public float[] embed(Document document) {
      // Not exercised by the adapter; never called in these tests.
      throw new UnsupportedOperationException("embed(Document) is not exercised by the adapter");
    }
  }
}
