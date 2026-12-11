package com.example.agentflow.knowledgebase.application;

import java.time.Instant;
import java.util.UUID;

/**
 * The API view of a created knowledge base returned by the {@link KnowledgeBaseService} creation
 * flow ({@code POST /api/v1/knowledge-bases}, S16-02 / plan §9.3).
 *
 * <p>An API DTO, not a persistence object (the {@code knowledge_bases} row is mapped by {@code
 * knowledgebase.persistence}). It carries only the identity the caller needs to use the collection
 * on: the server-issued {@code id} (every later read addresses it by the {@code (tenantId, id)}
 * pair — the UUID alone is never authorization, invariant 1), the immutable {@code name} (fixed
 * after creation — the collection is guarded by {@code unique (tenant_id, name)}), the collection
 * {@code status} (always {@code ACTIVE} at creation), the creation {@code createdAt} instant and
 * the {@code embeddingModel} the collection's chunks are vectorised with.
 *
 * <p>The {@code embeddingModel} is returned because it is honest and useful: the ingestion worker
 * and the retrieval path both consume exactly this pinned value ({@code knowledge_bases
 * .embedding_model} is their single source of truth — {@code EmbeddingGenerationService#embed}
 * documents the caller as pinning it from the knowledge base). It is configuration metadata, never
 * a secret (invariant 8).
 */
public record KnowledgeBaseDto(
    UUID id, String name, String status, Instant createdAt, String embeddingModel) {

  /**
   * @return the server-issued id the caller uses to address the collection by the {@code (tenantId,
   *     id)} pair
   */
  public UUID id() {
    return id;
  }

  /**
   * @return the collection name, unique per tenant and immutable after creation
   */
  public String name() {
    return name;
  }

  /**
   * @return the collection status — always {@code ACTIVE} at creation (the creation path pins it;
   *     the column is application-managed)
   */
  public String status() {
    return status;
  }

  /**
   * @return the creation instant, taken from the injected {@code Clock} (invariant 10) and stored
   *     verbatim on the row
   */
  public Instant createdAt() {
    return createdAt;
  }

  /**
   * @return the embedding model id the collection's chunks are vectorised with; the ingestion
   *     worker and the retrieval path both pin their provider calls from this value
   */
  public String embeddingModel() {
    return embeddingModel;
  }
}
