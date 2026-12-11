package com.example.agentflow.knowledgebase.application;

import com.example.agentflow.knowledgebase.persistence.KnowledgeBaseRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/**
 * The knowledge-base creation application use case ({@code POST /api/v1/knowledge-bases}, S16-02
 * WS1, plan §9.3). It owns the one write path that creates a {@code knowledge_bases} row: the
 * upload endpoint ({@code POST /api/v1/knowledge-bases/{id}/documents}) and the ingestion /
 * retrieval paths all require the row to exist first, and no other code may create it.
 *
 * <p>The flow of {@link #create}, in order:
 *
 * <ol>
 *   <li>fails loudly with {@code 503} when no database is configured (S01-02 skeleton-boot idiom,
 *       exactly like {@code DocumentService} / {@code WorkflowDefinitionService});
 *   <li>validates the arguments (non-blank name and embedding model, bounded lengths) — an argument
 *       guard throws {@link IllegalArgumentException}, never a silent fallback;
 *   <li>generates the server-issued {@code knowledgeBaseId} and takes {@code createdAt} from the
 *       injected {@link Clock} (invariant 10 — time is injectable, never {@code Instant.now()}
 *       inline);
 *   <li>inserts the row under the verified tenant (invariant 1 — the tenant is the argument the
 *       boundary resolved from the security context, never a body/header value);
 *   <li>maps the {@code unique (tenant_id, name)} violation to {@code 409 Conflict} (RFC 9457
 *       Problem Details via the global error handler) — the same name under a <em>different</em>
 *       tenant is allowed, the unique is per-tenant.
 * </ol>
 *
 * <p>The {@code embeddingModel} is required in the request: the pipeline consumes the value pinned
 * on the row ({@code EmbeddingGenerationService#embed} — "the caller — the indexing worker — pins
 * it from the knowledge base, {@code knowledge_bases.embedding_model}"; {@code RetrievalService}
 * resolves the same column for the query vector), and there is no server-side default to fall back
 * on ({@code agentflow.ingestion.embedding.*} carries only the batch size). The client therefore
 * pins the model at creation; a dimension mismatch with the pinned {@code vector(768)} column is
 * rejected at indexing time by the pipeline's width check, never silently.
 *
 * <p>The {@code name} is immutable after creation (the migration guards the collection with {@code
 * unique (tenant_id, name)} rather than an optimistic-lock counter): this use case creates, it
 * never renames.
 */
@Service
public class KnowledgeBaseService {

  /**
   * The status a knowledge base is created with. The column is application-managed (the migration
   * pins no CHECK); the creation path binds this value explicitly so the intent is visible in one
   * place, and the returned {@link KnowledgeBaseDto} carries the very same value — no re-read, no
   * second source of truth.
   */
  public static final String STATUS_ACTIVE = "ACTIVE";

  /**
   * Hard bound on the collection name (characters). The column is unbounded {@code TEXT}; the API
   * caps the display name at a sane length so a caller cannot smuggle an absurd string through a
   * unique-keyed column. Mirrored by {@code @Size} on {@code
   * knowledgebase.web.CreateKnowledgeBaseRequest} — keep the two in step.
   */
  public static final int MAX_NAME_LENGTH = 200;

  /**
   * Hard bound on the pinned embedding-model id (characters). Model ids are short tokens (for
   * example {@code nomic-embed-text}); the bound keeps the column free of absurd values. Mirrored
   * by {@code @Size} on {@code knowledgebase.web.CreateKnowledgeBaseRequest} — keep the two in
   * step.
   */
  public static final int MAX_EMBEDDING_MODEL_LENGTH = 100;

  private final KnowledgeBaseRepository knowledgeBaseRepository;
  private final Clock clock;

  /**
   * @param knowledgeBaseRepository the tenant-scoped {@code knowledge_bases} writer, or {@code
   *     null} when no database is configured (S01-02); injected as a constructor <em>parameter</em>
   *     with {@code required = false} so Spring null-injects it when no {@code DataSource} exists
   *     (the application still boots without a database; {@link #create} fails loudly with {@code
   *     503} when it is absent — the {@code DocumentService} / {@code WorkflowDefinitionService}
   *     idiom)
   * @param clock the injectable clock the creation instant is taken from (invariant 10), or {@code
   *     null} for the system UTC clock — the {@code ApprovalService} idiom
   */
  @Autowired
  public KnowledgeBaseService(
      @Autowired(required = false) KnowledgeBaseRepository knowledgeBaseRepository,
      @Autowired(required = false) Clock clock) {
    this.knowledgeBaseRepository = knowledgeBaseRepository;
    this.clock = clock != null ? clock : Clock.systemUTC();
  }

  /**
   * Creates a knowledge base owned by {@code tenantId}, pinning {@code embeddingModel} as the model
   * the collection's chunks are vectorised with.
   *
   * <p>The insert and the returned view agree by construction: the row is written with the exact
   * values this method generated or received, and the {@link KnowledgeBaseDto} carries the same
   * values back — no re-read, no divergence.
   *
   * @param tenantId the owning tenant, resolved from the verified security context (never from the
   *     request body, query or headers — invariant 1)
   * @param actor the verified subject recorded as {@code created_by}, or {@code null} when the
   *     token carried no subject (the column is nullable)
   * @param name the collection name — non-blank, at most {@link #MAX_NAME_LENGTH} characters;
   *     unique per tenant, immutable after creation
   * @param embeddingModel the embedding model id to pin — non-blank, at most {@link
   *     #MAX_EMBEDDING_MODEL_LENGTH} characters; the ingestion worker and the retrieval path both
   *     consume this value from the row
   * @return the created collection: server-issued id, name, {@link #STATUS_ACTIVE}, the creation
   *     instant and the pinned model
   * @throws ResponseStatusException {@code 503} when no database is configured (S01-02); {@code
   *     409} when a knowledge base with this name already exists for this tenant (the {@code unique
   *     (tenant_id, name)} constraint — the same name under another tenant is allowed)
   * @throws IllegalArgumentException when an argument violates its bound (a malformed request the
   *     HTTP layer's bean validation normally rejects first as a {@code 400})
   */
  @Transactional
  public KnowledgeBaseDto create(UUID tenantId, String actor, String name, String embeddingModel) {
    requireRepository();
    if (tenantId == null) {
      throw new IllegalArgumentException(
          "tenantId must not be null — there is no tenant to scope to");
    }
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("name must not be blank");
    }
    if (name.length() > MAX_NAME_LENGTH) {
      throw new IllegalArgumentException(
          "name must be at most " + MAX_NAME_LENGTH + " characters but was " + name.length());
    }
    if (embeddingModel == null || embeddingModel.isBlank()) {
      throw new IllegalArgumentException("embeddingModel must not be blank");
    }
    if (embeddingModel.length() > MAX_EMBEDDING_MODEL_LENGTH) {
      throw new IllegalArgumentException(
          "embeddingModel must be at most "
              + MAX_EMBEDDING_MODEL_LENGTH
              + " characters but was "
              + embeddingModel.length());
    }

    UUID knowledgeBaseId = UUID.randomUUID();
    Instant createdAt = clock.instant();
    try {
      knowledgeBaseRepository.insert(
          knowledgeBaseId, tenantId, name, embeddingModel, STATUS_ACTIVE, createdAt, actor);
    } catch (DataIntegrityViolationException e) {
      // The unique (tenant_id, name) constraint is the one write-side failure this maps to a
      // 409 — nothing else about a failed insert is a "name conflict" (the
      // WorkflowDefinitionService
      // precedent). The tenant is scoped by the verified context, so a cross-tenant name clash
      // never reaches this branch: the same name under another tenant inserts cleanly.
      throw new ResponseStatusException(
          HttpStatus.CONFLICT,
          "a knowledge base named '" + name + "' already exists for this tenant");
    }
    return new KnowledgeBaseDto(knowledgeBaseId, name, STATUS_ACTIVE, createdAt, embeddingModel);
  }

  /**
   * @return the repository, or a {@code 503} when no database connection is configured (S01-02)
   */
  private KnowledgeBaseRepository requireRepository() {
    if (knowledgeBaseRepository == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE,
          "knowledge bases are unavailable: no database connection is configured");
    }
    return knowledgeBaseRepository;
  }
}
