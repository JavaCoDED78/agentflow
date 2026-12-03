package com.example.agentflow.knowledgebase.persistence;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * The pgvector persistence adapter for {@code document_chunks} (S10-11), owned by the {@code
 * knowledgebase} module.
 *
 * <p>It does two things the plan fixes here: it <em>persists</em> a chunk's {@code
 * nomic-embed-text} embedding (a fixed 768-dimension {@code vector}, the column {@code S10-11}
 * added to {@code document_chunks}) and it runs the two <em>retrieval</em> searches the glossary
 * "Retrieval" names — the <em>nearest-neighbour</em> search (S10-14, embedding similarity) and the
 * <em>lexical</em> full-text search (S10-15, {@link #findByKeyword}, exact text). Both are plain
 * {@link JdbcTemplate} calls on Spring Data JDBC (the single persistence approach, {@code
 * ADR-009}); the row is a small, tenant-scoped write/read, not an aggregate with a rich read model.
 * The bean is registered only when a {@link DataSource} exists
 * ({@code @ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue =
 * "true")}), so the application boots without a database ({@code S01-02}) and the caller fails loud
 * (reports {@code 503}) when the repository is absent — exactly as the sibling {@code
 * workflowexecution} / {@code knowledgebase} repositories do.
 *
 * <h2>Binding a {@code vector} without pgvector-jdbc</h2>
 *
 * <p>This task does not add the {@code pgvector-jdbc} dependency, so the vector is bound as a
 * pgvector text literal (for example {@code '[0.1,-0.5,1.0]'} for {@code float[]}) cast to {@code
 * vector} in SQL. The cast makes the bind driver-independent: the literal parses to a {@code
 * vector(768)} and PostgreSQL rejects any other width at the insert (the dimension guard {@code
 * S10-13} / {@code S10-14} rely on). The query vector is bound the same way. The stored vector is
 * never read back: the query orders by distance to the in-memory query vector, so the {@code
 * RowMapper} maps only plain columns (UUID / text / int / timestamptz), which the plain driver
 * reads without a pgvector type adapter.
 *
 * <h2>Tenant and collection scope (invariant 1)</h2>
 *
 * <p>Every read and every write is scoped by the {@code tenant_id} column. {@link #findNearest}
 * puts the access predicate <em>inside the query</em> — {@code WHERE c.tenant_id = ?} plus the
 * {@code documents} join on {@code d.knowledge_base_id = ?} — before the nearest-neighbour ordering
 * and limit: a post-filter is not permitted, so another tenant's or another collection's chunk can
 * never surface as a "close" match, no matter how close its embedding is. A cross-tenant or
 * cross-collection nearest-neighbour result set is empty, just as a cross-tenant lookup of any
 * other resource is. Rows with a {@code NULL} embedding (not yet indexed) are excluded, so an
 * unindexed chunk never appears with a bogus zero distance.
 *
 * <h2>Reliability</h2>
 *
 * <p>Neither method is a Kafka/transactional boundary. The insert is a single tenant-scoped row;
 * the nearest-neighbour query is a read. The indexing worker (S10-13) owns idempotency (the {@code
 * (document_id, chunk_index, pipeline_version)} unique forbids a duplicate chunk); this adapter
 * only persists and reads what it is handed.
 */
@Repository
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class DocumentChunkRepository {

  private static final String TABLE = "document_chunks";

  private static final String INSERT_SQL =
      "INSERT INTO "
          + TABLE
          + " (id, tenant_id, document_id, pipeline_version, chunk_index, page_from, page_to, "
          + "content, content_hash, embedding, created_by) "
          + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::vector, ?)";

  private static final String FIND_NEAREST_SQL =
      "SELECT c.id, c.tenant_id, c.document_id, d.filename AS filename, c.pipeline_version, c.chunk_index, c.page_from, "
          + "c.page_to, c.content, c.content_hash, c.created_by, c.created_at, "
          + "c.embedding <=> ?::vector AS distance "
          + "FROM "
          + TABLE
          + " c JOIN documents d ON d.id = c.document_id "
          + "WHERE c.tenant_id = ? AND d.knowledge_base_id = ? AND c.embedding IS NOT NULL AND d.status NOT IN ('DELETE_REQUESTED', 'DELETED') "
          + "ORDER BY c.embedding <=> ?::vector "
          + "LIMIT ?";

  /**
   * The tenant-scoped lexical full-text search (S10-15). {@code plainto_tsquery('english', ?)}
   * tokenises the incoming keyword as natural language, so an untrusted search string can never
   * break the query with a malformed operator (invariant 7). {@code search_vector} is the generated
   * {@code tsvector} the {@code S10-15} migration built over {@code content}; the {@code GIN} index
   * backs the {@code @@} match. The tenant and the collection scope are part of the query itself
   * (invariant 1), never a post-filter.
   */
  private static final String FIND_KEYWORD_SQL =
      "WITH matched AS ("
          + "SELECT c.id, c.tenant_id, c.document_id, d.filename AS filename, c.pipeline_version, c.chunk_index, c.page_from, "
          + "c.page_to, c.content, c.content_hash, c.created_by, c.created_at, "
          + "ts_rank(c.search_vector, plainto_tsquery('english', ?)) AS rank "
          + "FROM "
          + TABLE
          + " c JOIN documents d ON d.id = c.document_id "
          + "WHERE c.tenant_id = ? AND d.knowledge_base_id = ? AND d.status NOT IN ('DELETE_REQUESTED', 'DELETED') "
          + "AND c.search_vector @@ plainto_tsquery('english', ?)"
          + ") "
          + "SELECT id, tenant_id, document_id, filename, pipeline_version, chunk_index, page_from, page_to, "
          + "content, content_hash, created_by, created_at, rank FROM matched "
          + "ORDER BY rank DESC LIMIT ?";

  private final JdbcTemplate jdbc;

  /**
   * @param jdbc the JDBC template for the application data source
   */
  public DocumentChunkRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Insert one {@code document_chunks} row together with its {@code nomic-embed-text} embedding.
   *
   * <p>Embeddings are produced by the {@code S10-13} indexing path, which writes the chunk and its
   * vector in one step, so this {@code insert} always binds one. The {@code embedding} column is
   * {@code nullable} (a chunk is created during ingestion {@code S10-09} and indexed only later,
   * {@code S10-13}, so a row can predate its vector): {@code vector(768)} still fixes the width of
   * anything stored, and no {@code DEFAULT} is needed. The row is written under {@code tenantId}
   * (the tenant from the verified security context, never a caller-supplied value, invariant 1);
   * the {@code (document_id, chunk_index, pipeline_version)} unique — a guard declared by {@code
   * S10-10} — rejects a duplicate chunk, so a redelivered indexing event (S10-13) cannot create a
   * second row.
   *
   * @param chunkId the server-issued id of the row
   * @param tenantId the owning tenant (from the verified security context)
   * @param documentId the parent document
   * @param pipelineVersion the chunking pipeline version that produced the chunk
   * @param chunkIndex the zero-based position within the document's chunk set
   * @param pageFrom the first page the fragment spans (>= 1)
   * @param pageTo the last page the fragment spans (>= {@code pageFrom})
   * @param content the fragment text
   * @param contentHash the SHA-256 hex fingerprint of {@code content}
   * @param embedding the 768-dimension {@code nomic-embed-text} vector of {@code content}; the
   *     fixed {@code vector(768)} column rejects any other width
   * @param createdBy the actor recorded for the audit trail, or {@code null} for a system actor
   */
  public void insert(
      UUID chunkId,
      UUID tenantId,
      UUID documentId,
      String pipelineVersion,
      int chunkIndex,
      int pageFrom,
      int pageTo,
      String content,
      String contentHash,
      float[] embedding,
      String createdBy) {
    if (embedding.length != 768) {
      // The column is vector(768); refuse the wrong width in Java too, so the failure is explicit
      // and dependency-free rather than a driver-side "invalid vector length".
      throw new IllegalArgumentException(
          "embedding must be 768 dimensions (nomic-embed-text), was " + embedding.length);
    }
    jdbc.update(
        INSERT_SQL,
        ps -> {
          bindNullableUuid(ps, 1, chunkId);
          bindNullableUuid(ps, 2, tenantId);
          bindNullableUuid(ps, 3, documentId);
          bindString(ps, 4, pipelineVersion);
          ps.setInt(5, chunkIndex);
          ps.setInt(6, pageFrom);
          ps.setInt(7, pageTo);
          bindString(ps, 8, content);
          bindString(ps, 9, contentHash);
          bindVector(ps, 10, embedding);
          bindString(ps, 11, createdBy);
        });
  }

  /**
   * Return the closest chunks to {@code query} for one tenant inside one knowledge base, in
   * ascending distance order.
   *
   * <p>The access predicate is part of the query itself (invariant 1), not a post-filter: {@code
   * c.tenant_id = ?} isolates the tenant and the join to {@code documents} adds the collection
   * scope ({@code d.knowledge_base_id = ?}), so the nearest-neighbour search never sees another
   * tenant's — or another collection's — rows even when their embeddings are maximally close to the
   * query; both a cross-tenant and a cross-collection query return an empty list, exactly as a
   * cross-tenant lookup of any other resource does. Rows whose {@code embedding} is {@code NULL} (a
   * chunk created by ingestion that indexing has not vectorised yet, or whose embedding failed) are
   * excluded: a {@code NULL} distance would order unpredictably and map to a bogus {@code 0.0}, so
   * an unindexed chunk can never surface as a false "closest" hit. A document in {@code
   * DELETE_REQUESTED} or {@code DELETED} is excluded as well ({@code S10-02E}): a requested or
   * completed deletion never yields its chunks — the deletion is the authority over what remains
   * retrievable, so an in-flight delete cannot leak a half-deleted document.
   *
   * <p>The cosine distance to {@code query} orders the rows and is also selected as the plain
   * {@code float8} {@code distance} column, so the caller receives the score without reading the
   * stored {@code vector} back; {@code limit} caps the candidate set (the {@code S10-14} retrieval
   * layer applies its own relevance threshold on top).
   *
   * <p>The {@code documents} join resolves the parent document's {@code filename} ({@code
   * d.filename AS filename}) as {@link DocumentChunkRow#documentName()}, so the future citation
   * layer can build a citation from each row without a second lookup.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param knowledgeBaseId the knowledge base to search (a cross-tenant id yields an empty list —
   *     another tenant's collection is indistinguishable from a missing one)
   * @param query the 768-dimension query vector; the same {@code nomic-embed-text} space as the
   *     stored vectors
   * @param limit the maximum number of chunks to return (>= 1)
   * @return the nearest chunks with their cosine distances, closest first; empty when the tenant's
   *     collection has no indexed chunks
   */
  public List<DocumentChunkRow> findNearest(
      UUID tenantId, UUID knowledgeBaseId, float[] query, int limit) {
    if (query.length != 768) {
      throw new IllegalArgumentException(
          "query vector must be 768 dimensions (nomic-embed-text), was " + query.length);
    }
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be >= 1, was " + limit);
    }
    String queryLiteral = toVectorLiteral(query);
    return jdbc.query(
        FIND_NEAREST_SQL,
        new ChunkRowMapper(),
        queryLiteral,
        tenantId,
        knowledgeBaseId,
        queryLiteral,
        limit);
  }

  /**
   * Return the chunks whose {@code content} matches {@code keyword} for one tenant inside one
   * knowledge base, ordered by FTS relevance descending.
   *
   * <p>This is the lexical half of the hybrid retrieval (S10-15): it matches chunks by their exact
   * text, the complement of {@link #findNearest} which matches by embedding similarity. The access
   * predicate is part of the query itself (invariant 1), not a post-filter — {@code c.tenant_id =
   * ?} isolates the tenant and the join to {@code documents} adds the collection scope ({@code
   * d.knowledge_base_id = ?}), before the {@code @@} match and the limit — so the nearest-neighbour
   * search never sees another tenant's — or another collection's — rows even when their content is
   * a closer match to the keyword; both a cross-tenant and a cross-collection query return an empty
   * list, exactly as a cross-tenant lookup of any other resource does.
   *
   * <p>The keyword is tokenised with {@code plainto_tsquery('english', ?)} (not {@code
   * to_tsquery}), so an untrusted search string is read as natural language and can never throw on
   * a malformed operator: an odd or hostile keyword is simply a no-match, never an error (invariant
   * 7 — the caller / model is never an authority over query construction). A document in {@code
   * DELETE_REQUESTED} or {@code DELETED} is excluded as well ({@code S10-02E}): a requested or
   * completed deletion never yields its chunks. The relevance is {@code ts_rank(search_vector,
   * ...)}; the lexical half (S10-15) returns it as {@code rank} for {@link DocumentChunkRow};
   * {@link RetrievalService#lexicalSearch} maps it to the candidate score. The {@code
   * search_vector} is the generated {@code tsvector} the {@code S10-15} migration built over {@code
   * content}, so the index recomputes when {@code content} changes.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param knowledgeBaseId the knowledge base to search (a cross-tenant id yields an empty list —
   *     another tenant's collection is indistinguishable from a missing one)
   * @param keyword the keyword / term to find in the chunk text; tokenised as natural language
   * @param limit the maximum number of chunks to return (>= 1)
   * @return the matching chunks by descending relevance; empty when the tenant's collection matches
   *     nothing (or is missing)
   * @throws IllegalArgumentException if an argument is {@code null} or {@code limit} is {@code < 1}
   */
  public List<DocumentChunkRow> findByKeyword(
      UUID tenantId, UUID knowledgeBaseId, String keyword, int limit) {
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    if (knowledgeBaseId == null) {
      throw new IllegalArgumentException("knowledgeBaseId must not be null");
    }
    if (keyword == null) {
      throw new IllegalArgumentException("keyword must not be null");
    }
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be >= 1, was " + limit);
    }
    return jdbc.query(
        FIND_KEYWORD_SQL,
        new KeywordRowMapper(),
        keyword,
        tenantId,
        knowledgeBaseId,
        keyword,
        limit);
  }

  /**
   * Insert one {@code document_chunks} row unless the {@code (document_id, chunk_index,
   * pipeline_version)} unique key already holds it (S10-13, the redelivery {@code SKIP} policy).
   * The conflict target is the unique constraint {@code S10-10} declared, so a redelivered indexing
   * event can never create a duplicate logical chunk — the database guard, not a post-check.
   *
   * @param chunkId the server-issued id of the row
   * @param tenantId the owning tenant
   * @param documentId the parent document
   * @param pipelineVersion the chunking pipeline version that produced the chunk
   * @param chunkIndex the zero-based position within the document's chunk set
   * @param pageFrom the first page the fragment spans
   * @param pageTo the last page the fragment spans
   * @param content the fragment text
   * @param contentHash the SHA-256 hex fingerprint of {@code content}
   * @param embedding the 768-dimension vector of {@code content}
   * @param createdBy the actor recorded for the audit trail, or {@code null} for a system actor
   * @return {@code true} when the row was inserted; {@code false} when the key already existed (the
   *     redelivery was skipped)
   */
  public boolean insertSkippingConflicts(
      UUID chunkId,
      UUID tenantId,
      UUID documentId,
      String pipelineVersion,
      int chunkIndex,
      int pageFrom,
      int pageTo,
      String content,
      String contentHash,
      float[] embedding,
      String createdBy) {
    requireEmbeddingWidth(embedding);
    int updated =
        jdbc.update(
            INSERT_SQL + " ON CONFLICT (document_id, chunk_index, pipeline_version) DO NOTHING",
            ps -> {
              bindChunk(
                  ps,
                  chunkId,
                  tenantId,
                  documentId,
                  pipelineVersion,
                  chunkIndex,
                  pageFrom,
                  pageTo,
                  content,
                  contentHash,
                  embedding,
                  createdBy);
            });
    return updated > 0;
  }

  /**
   * Insert one {@code document_chunks} row or overwrite the existing one in place (S10-13, the
   * redelivery {@code UPDATE} policy): on a {@code (document_id, chunk_index, pipeline_version)}
   * conflict the fragment and its vector are replaced by the new values, so a reindex refreshes the
   * index without duplicating or deleting rows. The key (and the row id) is stable across the
   * update; only the payload columns move.
   *
   * @param chunkId the server-issued id of the row
   * @param tenantId the owning tenant
   * @param documentId the parent document
   * @param pipelineVersion the chunking pipeline version that produced the chunk
   * @param chunkIndex the zero-based position within the document's chunk set
   * @param pageFrom the first page the fragment spans
   * @param pageTo the last page the fragment spans
   * @param content the fragment text
   * @param contentHash the SHA-256 hex fingerprint of {@code content}
   * @param embedding the 768-dimension vector of {@code content}
   * @param createdBy the actor recorded for the audit trail, or {@code null} for a system actor
   */
  public void upsertUpdating(
      UUID chunkId,
      UUID tenantId,
      UUID documentId,
      String pipelineVersion,
      int chunkIndex,
      int pageFrom,
      int pageTo,
      String content,
      String contentHash,
      float[] embedding,
      String createdBy) {
    requireEmbeddingWidth(embedding);
    jdbc.update(
        INSERT_SQL
            + " ON CONFLICT (document_id, chunk_index, pipeline_version) DO UPDATE SET "
            + "page_from = EXCLUDED.page_from, page_to = EXCLUDED.page_to, "
            + "content = EXCLUDED.content, content_hash = EXCLUDED.content_hash, "
            + "embedding = EXCLUDED.embedding",
        ps -> {
          bindChunk(
              ps,
              chunkId,
              tenantId,
              documentId,
              pipelineVersion,
              chunkIndex,
              pageFrom,
              pageTo,
              content,
              contentHash,
              embedding,
              createdBy);
        });
  }

  /**
   * Binds one chunk row for {@link #insertSkippingConflicts} / {@link #upsertUpdating} (the same
   * column order as {@link #INSERT_SQL}).
   */
  private static void bindChunk(
      PreparedStatement ps,
      UUID chunkId,
      UUID tenantId,
      UUID documentId,
      String pipelineVersion,
      int chunkIndex,
      int pageFrom,
      int pageTo,
      String content,
      String contentHash,
      float[] embedding,
      String createdBy)
      throws SQLException {
    bindNullableUuid(ps, 1, chunkId);
    bindNullableUuid(ps, 2, tenantId);
    bindNullableUuid(ps, 3, documentId);
    bindString(ps, 4, pipelineVersion);
    ps.setInt(5, chunkIndex);
    ps.setInt(6, pageFrom);
    ps.setInt(7, pageTo);
    bindString(ps, 8, content);
    bindString(ps, 9, contentHash);
    bindVector(ps, 10, embedding);
    bindString(ps, 11, createdBy);
  }

  /**
   * Delete every {@code document_chunks} row of a tenant-owned document ({@code S10-02E}).
   *
   * <p>The tenant predicate is part of the query itself (invariant 1): a cross-tenant or missing
   * document affects zero rows and is a no-op — the caller re-reads the trusted row first, so this
   * is the last-mile cleanup, not an authorization check. The delete is idempotent by construction
   * (a missing chunk is not an error) and runs inside the same transaction as the tombstone and the
   * audit record, so a retry after a partial failure re-cleans cleanly. Deleting the rows leaves no
   * orphaned vector to retrieve after the document is marked deleted.
   *
   * @param tenantId the owning tenant (never null)
   * @param documentId the document id (never null)
   * @return the number of chunk rows deleted (zero is a valid, idempotent outcome)
   */
  public int deleteByDocument(UUID tenantId, UUID documentId) {
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    if (documentId == null) {
      throw new IllegalArgumentException("documentId must not be null");
    }
    return jdbc.update(
        "DELETE FROM " + TABLE + " WHERE tenant_id = ? AND document_id = ?", tenantId, documentId);
  }

  /**
   * Refuse a wrong embedding width in Java, so the failure is explicit and dependency-free rather
   * than a driver-side {@code invalid vector length} (the {@code vector(768)} column is the
   * database guard, this is the application one).
   */
  private static void requireEmbeddingWidth(float[] embedding) {
    if (embedding == null || embedding.length != 768) {
      throw new IllegalArgumentException(
          "embedding must be 768 dimensions (nomic-embed-text), was "
              + (embedding == null ? "null" : embedding.length));
    }
  }

  /**
   * Maps one {@code document_chunks} row to a {@link DocumentChunkRow} — the plain columns plus the
   * {@code float8} {@code distance} the query computes; no {@code vector} column is mapped.
   */
  private static final class ChunkRowMapper implements RowMapper<DocumentChunkRow> {

    @Override
    public DocumentChunkRow mapRow(ResultSet rs, int rowNum) throws SQLException {
      return new DocumentChunkRow(
          rs.getObject("id", UUID.class),
          rs.getObject("tenant_id", UUID.class),
          rs.getObject("document_id", UUID.class),
          rs.getString("filename"),
          rs.getString("pipeline_version"),
          rs.getInt("chunk_index"),
          rs.getInt("page_from"),
          rs.getInt("page_to"),
          rs.getString("content"),
          rs.getString("content_hash"),
          rs.getString("created_by"),
          rs.getObject("created_at", OffsetDateTime.class),
          rs.getDouble("distance"),
          0.0);
    }
  }

  /**
   * Maps one {@code document_chunks} row to a {@link DocumentChunkRow} for the lexical full-text
   * search (S10-15): the plain columns plus the {@code float8} {@code rank} the query computed as
   * {@code ts_rank}; {@code distance} is left at {@code 0} because the lexical half has no cosine
   * distance. The {@code documents} join also resolves the parent document's {@code filename}
   * ({@code filename AS filename}) into {@link DocumentChunkRow#documentName()}, so the future
   * citation layer can build a citation from this row without a second lookup. No {@code vector}
   * column is mapped.
   */
  private static final class KeywordRowMapper implements RowMapper<DocumentChunkRow> {

    @Override
    public DocumentChunkRow mapRow(ResultSet rs, int rowNum) throws SQLException {
      return new DocumentChunkRow(
          rs.getObject("id", UUID.class),
          rs.getObject("tenant_id", UUID.class),
          rs.getObject("document_id", UUID.class),
          rs.getString("filename"),
          rs.getString("pipeline_version"),
          rs.getInt("chunk_index"),
          rs.getInt("page_from"),
          rs.getInt("page_to"),
          rs.getString("content"),
          rs.getString("content_hash"),
          rs.getString("created_by"),
          rs.getObject("created_at", OffsetDateTime.class),
          0.0,
          rs.getDouble("rank"));
    }
  }

  /** Binds a {@code float[]} as a pgvector text literal cast to {@code vector} in SQL. */
  private static void bindVector(PreparedStatement ps, int index, float[] values)
      throws SQLException {
    ps.setString(index, toVectorLiteral(values));
  }

  /**
   * Formats a {@code float[]} as a pgvector literal, {@code [v1,v2,...,vN]}. pgvector 0.8.x uses
   * the PostgreSQL-array syntax (square brackets), so the same format the database parses here.
   */
  private static String toVectorLiteral(float[] values) {
    StringBuilder sb = new StringBuilder(values.length * 8 + 2);
    sb.append('[');
    for (int i = 0; i < values.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(Float.toString(values[i]));
    }
    sb.append(']');
    return sb.toString();
  }

  /** Binds a nullable {@code UUID} so an absent value is stored as SQL {@code NULL}. */
  private static void bindNullableUuid(PreparedStatement ps, int index, UUID value)
      throws SQLException {
    if (value == null) {
      ps.setNull(index, Types.OTHER);
    } else {
      ps.setObject(index, value);
    }
  }

  /** Binds a {@code String} column so an absent value is stored as SQL {@code NULL}. */
  private static void bindString(PreparedStatement ps, int index, String value)
      throws SQLException {
    if (value == null) {
      ps.setNull(index, Types.VARCHAR);
    } else {
      ps.setString(index, value);
    }
  }
}
