package com.example.agentflow.knowledgebase.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The {@code knowledge_bases} data access owned by the {@code knowledgebase} module: the read path
 * (retrieval, upload pre-check) and the single write path that creates a collection row ({@code
 * KnowledgeBaseService#create}, {@code POST /api/v1/knowledge-bases}, S16-02 WS1).
 *
 * <p>The {@code knowledge_bases} table is owned by this module (S10-05); until the knowledge-base
 * management API lands, the retrieval service is its first read-only consumer. Backed by a plain
 * {@link JdbcTemplate} (Spring Data JDBC is the single persistence approach, {@code ADR-009}); the
 * bean is registered only when a {@link DataSource} exists ({@code @ConditionalOnProperty(prefix =
 * "agentflow.database", name = "enabled", havingValue = "true")}), so the application boots without
 * a database ({@code S01-02}) and the caller fails loudly when the repository is absent — the
 * sibling-repository idiom.
 *
 * <p>Every read is scoped by the {@code (tenant_id, id)} pair (invariant 1): another tenant's
 * knowledge base is indistinguishable from a missing one, so a cross-tenant id yields {@link
 * Optional#empty()} — a retrieval against it simply finds nothing, exactly like a cross-tenant
 * lookup of any other resource. An insert creates a row under the tenant the verified security
 * context supplied (invariant 1); it never reads another tenant's row.
 */
@Repository
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class KnowledgeBaseRepository {

  private static final String TABLE = "knowledge_bases";

  private final JdbcTemplate jdbc;

  /**
   * @param jdbc the JDBC template for the application data source
   */
  public KnowledgeBaseRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Insert one {@code knowledge_bases} row — the single write path that creates a collection (the
   * {@code KnowledgeBaseService#create} use case, {@code POST /api/v1/knowledge-bases}). Every
   * column is bound explicitly (the status and the creation instant included) so the intent of the
   * creation path is visible in one place: {@code status} carries the creation status the caller
   * pins ({@code KnowledgeBaseService.STATUS_ACTIVE}), {@code created_at} carries the injectable
   * clock's instant (invariant 10) rather than the column's {@code now()} default, so the stored
   * value and the value returned to the caller cannot diverge.
   *
   * <p>The {@code tenant_id} predicate is never part of this insert (an insert creates a row; it
   * does not read one), but the row is written <em>under</em> the tenant passed here — the same
   * tenant the verified security context supplied, never a body/header value (invariant 1). A name
   * clash inside the tenant violates {@code unique (tenant_id, name)} and the caller maps it to
   * {@code 409}; the same name under another tenant inserts cleanly (the unique is per-tenant).
   *
   * @param knowledgeBaseId the server-issued id of the row (also the identity returned to the
   *     caller)
   * @param tenantId the owning tenant (from the verified security context)
   * @param name the collection name — unique per tenant, immutable after creation
   * @param embeddingModel the embedding model id the collection's chunks are vectorised with
   * @param status the creation status the caller pins (never {@code null})
   * @param createdAt the creation instant from the injectable clock; bound as an offset date-time
   *     so the stored {@code timestamptz} is the exact instant regardless of the JVM or the
   *     database session time zone
   * @param createdBy the actor recorded for the audit trail, or {@code null} for a token without a
   *     subject (the column is nullable)
   */
  public void insert(
      UUID knowledgeBaseId,
      UUID tenantId,
      String name,
      String embeddingModel,
      String status,
      Instant createdAt,
      String createdBy) {
    jdbc.update(
        "INSERT INTO "
            + TABLE
            + " (id, tenant_id, name, embedding_model, status, created_by, created_at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?)",
        ps -> {
          ps.setObject(1, knowledgeBaseId);
          ps.setObject(2, tenantId);
          ps.setString(3, name);
          ps.setString(4, embeddingModel);
          ps.setString(5, status);
          if (createdBy == null) {
            ps.setNull(6, java.sql.Types.VARCHAR);
          } else {
            ps.setString(6, createdBy);
          }
          ps.setObject(7, OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));
        });
  }

  /**
   * Whether a knowledge base exists for the given tenant (invariant 1). The tenant predicate is
   * part of the query itself: another tenant's id is indistinguishable from a missing one, so a
   * forged or cross-tenant id answers {@code false} exactly like a genuinely absent row. The upload
   * boundary uses this to refuse an upload into a collection the caller does not own — an absent or
   * cross-tenant collection is a {@code 404}, never a silent write into another tenant's scope.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param knowledgeBaseId the knowledge base id
   * @return {@code true} when a tenant-owned row exists for this id
   */
  public boolean existsByTenantAndId(UUID tenantId, UUID knowledgeBaseId) {
    List<?> rows =
        jdbc.queryForList(
            "SELECT 1 FROM " + TABLE + " WHERE tenant_id = ? AND id = ?",
            Integer.class,
            tenantId,
            knowledgeBaseId);
    return !rows.isEmpty();
  }

  /**
   * Read the embedding model pinned on one tenant-owned knowledge base (S10-05). The tenant
   * predicate is part of the query itself (invariant 1); a forged or cross-tenant id yields {@link
   * Optional#empty()}.
   *
   * <p>The retrieval service embeds the query text with exactly this model: the query vector must
   * live in the same space as the stored {@code vector(768)} chunks, and the collection row is the
   * source of truth for which model that is.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param knowledgeBaseId the knowledge base id
   * @return the pinned {@code embedding_model}, or empty when no such tenant-owned knowledge base
   *     exists
   */
  public Optional<String> findEmbeddingModelByIdAndTenant(UUID tenantId, UUID knowledgeBaseId) {
    List<String> models =
        jdbc.queryForList(
            "SELECT embedding_model FROM " + TABLE + " WHERE tenant_id = ? AND id = ?",
            String.class,
            tenantId,
            knowledgeBaseId);
    return models.isEmpty() ? Optional.empty() : Optional.of(models.get(0));
  }
}
