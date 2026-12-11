package com.example.agentflow.knowledgebase.web;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * The request body of {@code POST /api/v1/knowledge-bases} (S16-02 WS1, plan §9.3): the name of the
 * collection to create and the embedding model id to pin on it.
 *
 * <p>The {@code name} is unique per tenant ({@code unique (tenant_id, name)} in the {@code
 * knowledge_bases} migration) and immutable after creation — the collection is identified by that
 * pair, so this body creates the collection, it never renames one. The bound ({@link
 * com.example.agentflow.knowledgebase.application.KnowledgeBaseService#MAX_NAME_LENGTH} characters)
 * is mirrored by the {@code @Size} below — keep the two in step; the service re-checks it as the
 * authoritative guard.
 *
 * <p>The {@code embeddingModel} is required: the pipeline consumes the value pinned on the row
 * ({@code knowledge_bases.embedding_model} is the single source of truth for both the indexing and
 * the retrieval vector), and there is no server-side default to fall back on — the {@code
 * agentflow.ingestion.embedding.*} properties carry only the batch size. The client therefore pins
 * the model at creation (for example {@code nomic-embed-text}); a dimension mismatch with the
 * pinned {@code vector(768)} column is rejected at indexing time by the pipeline's width check,
 * never silently. The bound ({@link
 * com.example.agentflow.knowledgebase.application.KnowledgeBaseService#MAX_EMBEDDING_MODEL_LENGTH}
 * characters) is mirrored by the {@code @Size} below — keep the two in step.
 *
 * <p>The tenant is never part of this body (invariant 1): it is resolved from the verified security
 * context per request.
 */
public record CreateKnowledgeBaseRequest(
    @NotBlank(message = "name is required")
        @Size(max = 200, message = "name must be at most 200 characters")
        String name,
    @NotBlank(message = "embeddingModel is required")
        @Size(max = 100, message = "embeddingModel must be at most 100 characters")
        String embeddingModel) {

  /**
   * @return the collection name — non-blank, bounded, unique per tenant, immutable after creation
   */
  public String name() {
    return name;
  }

  /**
   * @return the embedding model id to pin on the collection — non-blank, bounded; the ingestion
   *     worker and the retrieval path both consume this value from the row
   */
  public String embeddingModel() {
    return embeddingModel;
  }
}
