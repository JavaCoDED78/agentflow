package com.example.agentflow.knowledgebase.persistence;

import com.example.agentflow.knowledgebase.domain.DocumentUploadStatus;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/**
 * The single write path for a {@code documents} metadata row, owned by the {@code knowledgebase}
 * module.
 *
 * <p>Backed by a plain {@link JdbcTemplate} (Spring Data JDBC is the single persistence approach,
 * <code>ADR-009</code>; the row is a small, tenant-scoped insert, not an aggregate with a rich read
 * model). The bean is registered only when a {@link DataSource} exists (<code>
 * @ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
 * </code>), so the application boots without a database (<code>
 * S01-02</code>) and the transition service fails loudly (reports <code>503</code>) when the
 * repository is absent — exactly as {@code workflowexecution} does for its repositories.
 *
 * <p>Every write is tenant-scoped through the <code>tenant_id</code> column (invariant 1): the
 * <code>documents</code> row is created under the tenant taken from the verified security context,
 * and every later read of it is by the pair <code>(tenant_id, id)</code>, so a cross-tenant id is
 * indistinguishable from a missing one. The insert does not attempt to read the parent <code>
 * knowledge_bases</code> row (that belongs to the follow-up upload controller / a FK that the
 * <code>S10-06</code> enqueue flow leaves to the database); the <code>knowledge_base_id</code> FK
 * is enforced by PostgreSQL, not by a pre-check that would need a second read.
 */
@Repository
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class DocumentRepository {

  private static final String TABLE = "documents";

  private final JdbcTemplate jdbc;

  /**
   * @param jdbc the JDBC template for the application data source
   */
  public DocumentRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Insert one {@code documents} metadata row in status <code>UPLOADED</code>, the lifecycle state
   * the {@code S10-03} upload returns and the state the {@code S10-06} enqueue flow starts from.
   * The <code>status</code> column carries the <code>UPLOADED</code> default, but it is bound
   * explicitly so the intent of this creation path is visible in one place. The <code>page_count
   * </code> column is left to its database default (NULL): the upload has not parsed the object,
   * and a <code>S10-08</code> diagnostic fills it later.
   *
   * <p>The <code>tenant_id</code> predicate is never part of this insert (an insert creates a row;
   * it does not read one), but the row is written <em>under</em> the tenant passed here — the same
   * tenant the verified security context supplied, never a body/header value (invariant 1). The
   * <code>version</code> optimistic-lock counter starts at <code>0</code> and is bumped by the
   * transition service on every later status change (the <code>documents_status_check</code> in the
   * migration pins the vocabulary).
   *
   * @param documentId the server-issued id of the row (also the identity returned to the caller)
   * @param tenantId the owning tenant (from the verified security context)
   * @param knowledgeBaseId the parent collection this document is uploaded into
   * @param objectKey the server-generated object-storage key the object is stored under
   * @param fileName the server-sanitised, path-free filename
   * @param mimeType the canonical, allowlisted content type
   * @param sizeBytes the payload size in bytes
   * @param checksumSha256 the SHA-256 of the payload, hex-encoded (the ingestion idempotency key
   *     seed, plan §8.2)
   * @param createdBy the actor recorded for the audit trail, or {@code null} for a system actor
   */
  public void insert(
      UUID documentId,
      UUID tenantId,
      UUID knowledgeBaseId,
      String objectKey,
      String fileName,
      String mimeType,
      long sizeBytes,
      String checksumSha256,
      String createdBy) {
    jdbc.update(
        "INSERT INTO "
            + TABLE
            + " (id, tenant_id, knowledge_base_id, object_key, filename, mime_type, "
            + "size_bytes, sha256, version, status, pipeline_version, created_by) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 'UPLOADED', 'v1', ?)",
        ps -> {
          bindNullableUuid(ps, 1, documentId);
          bindNullableUuid(ps, 2, tenantId);
          bindNullableUuid(ps, 3, knowledgeBaseId);
          bindString(ps, 4, objectKey);
          bindString(ps, 5, fileName);
          bindString(ps, 6, mimeType);
          ps.setLong(7, sizeBytes);
          bindString(ps, 8, checksumSha256);
          bindString(ps, 9, createdBy);
        });
  }

  /**
   * Read one document by the {@code (tenant_id, id)} pair, joined with the embedding model pinned
   * on its parent knowledge base (S10-13). The tenant predicate is part of the query itself
   * (invariant 1): another tenant's document is indistinguishable from a missing one, so a forged
   * or cross-tenant id yields {@link Optional#empty()}.
   *
   * @param tenantId the owning tenant (from the stored event, re-checked here against PostgreSQL)
   * @param documentId the document id
   * @return the indexing read model, or empty when no such tenant-owned document exists
   */
  public Optional<DocumentIndexRow> findIndexRowByIdAndTenant(UUID tenantId, UUID documentId) {
    List<DocumentIndexRow> rows =
        jdbc.query(
            "SELECT d.id, d.tenant_id, d.knowledge_base_id, d.object_key, d.filename, "
                + "d.mime_type, d.size_bytes, d.sha256, d.status, d.pipeline_version, "
                + "k.embedding_model "
                + "FROM "
                + TABLE
                + " d JOIN knowledge_bases k ON k.id = d.knowledge_base_id "
                + "WHERE d.tenant_id = ? AND d.id = ?",
            indexRowMapper,
            tenantId,
            documentId);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  /**
   * Atomically claim a document for indexing (S10-13): a conditional {@code QUEUED/UPLOADED ->
   * PROCESSING} update guarded by the {@code status} column and the optimistic {@code version}
   * counter. The guard is the single-writer fence: exactly one worker can move the row out of a
   * claimable state, so a concurrent duplicate delivery (at-least-once, ADR-003) or a second worker
   * finds zero rows and skips. The status vocabulary is pinned by the {@code
   * documents_status_check} constraint; the allowed from-states are bound as enum names (never
   * caller-typed SQL).
   *
   * <p>This is the {@code worker.claim} transition of {@code document-lifecycle.md}. The lease
   * columns the lifecycle document describes ({@code lease_owner}/{@code lease_until}/{@code
   * lease_epoch}) are a recorded follow-up: the claim today is the conditional status update, which
   * is sufficient for the inbox-transactional indexing (a crashed worker's transaction rolls back,
   * releasing the claim).
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @param fromStates the states the claim may move out of (never empty)
   * @return {@code true} when this call claimed the document (exactly one row transitioned)
   */
  public boolean claimForIndexing(
      UUID tenantId, UUID documentId, Set<DocumentUploadStatus> fromStates) {
    if (fromStates.isEmpty()) {
      throw new IllegalArgumentException("fromStates must not be empty");
    }
    String placeholders = fromStates.stream().map(s -> "?").collect(Collectors.joining(", "));
    List<String> stateNames = fromStates.stream().map(Enum::name).collect(Collectors.toList());
    Object[] args = new Object[2 + stateNames.size()];
    args[0] = tenantId;
    args[1] = documentId;
    for (int i = 0; i < stateNames.size(); i++) {
      args[2 + i] = stateNames.get(i);
    }
    int updated =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'PROCESSING', version = version + 1, updated_at = now() "
                + "WHERE tenant_id = ? AND id = ? AND status IN ("
                + placeholders
                + ")",
            args);
    return updated > 0;
  }

  /**
   * Move a claimed document {@code PROCESSING -> INDEXED} (the {@code document.indexed} transition
   * applied by the worker's transaction), recording the extraction diagnostic (S10-08) and the
   * pipeline version that produced the index.
   *
   * <p>The {@code pipeline_version} column is the reindex trigger the schema declares ({@code
   * S10-19}): it records the deterministic chunking/embedding pipeline version the just-completed
   * pass indexed under, so the document always reflects the version currently backing it and a
   * retuned pipeline (a new {@code pipeline_version} label) is detectable as the reason to reindex.
   * Guarded by {@code status = 'PROCESSING'} so only the claiming worker completes it; zero rows
   * means the document is no longer in the claimed state and the caller treats the completion as a
   * no-op.
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @param pageCount the extracted page count, or {@code null} to leave the column untouched
   * @param pipelineVersion the pipeline version that indexed the document (recorded as the current
   *     version; never {@code null} or blank)
   * @return {@code true} when the transition applied
   */
  public boolean markIndexed(
      UUID tenantId, UUID documentId, Integer pageCount, String pipelineVersion) {
    int updated =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'INDEXED', version = version + 1, updated_at = now(), "
                + "page_count = COALESCE(?, page_count), pipeline_version = ? "
                + "WHERE tenant_id = ? AND id = ? AND status = 'PROCESSING'",
            pageCount,
            pipelineVersion,
            tenantId,
            documentId);
    return updated > 0;
  }

  /**
   * Find a document by the {@code (tenant_id, sha256)} pair — the content-fingerprint lookup the
   * duplicate-upload flow of {@code S10-19} keys on: a re-upload whose payload SHA-256 matches an
   * existing row is content-identical and returns that existing document (no new row, no new
   * event). The {@code tenant_id} predicate is part of the query itself (invariant 1): another
   * tenant's content-identical document is indistinguishable from a missing one, so a cross-tenant
   * lookup yields {@link Optional#empty()}. This is backed by the {@code
   * documents_tenant_sha256_idx} index declared with the {@code documents} table (the column is
   * indexed, not unique — a {@code pipeline_version} change reindexes as a new document, which a
   * unique constraint would wrongly forbid).
   *
   * @param tenantId the owning tenant
   * @param sha256 the payload SHA-256 hex fingerprint
   * @return the matching document projection, or empty when no such tenant-owned document exists
   */
  public Optional<DocumentLookupRow> findByTenantAndSha256(UUID tenantId, String sha256) {
    List<DocumentLookupRow> rows =
        jdbc.query(
            "SELECT id, tenant_id, knowledge_base_id, sha256, status FROM "
                + TABLE
                + " WHERE tenant_id = ? AND sha256 = ?",
            lookupRowMapper,
            tenantId,
            sha256);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  /**
   * Read one document by the {@code (tenant_id, id)} pair without the parent join — the minimal
   * tenant-scoped existence check the {@code S10-19} manual retry runs before it releases a {@code
   * FAILED} document (a cross-tenant or forged id yields {@link Optional#empty()}, so the retry
   * reports {@code 404}). The tenant predicate is part of the query itself (invariant 1).
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @return the matching document projection, or empty when no such tenant-owned document exists
   */
  public Optional<DocumentLookupRow> findByTenantAndId(UUID tenantId, UUID documentId) {
    List<DocumentLookupRow> rows =
        jdbc.query(
            "SELECT id, tenant_id, knowledge_base_id, status FROM "
                + TABLE
                + " WHERE tenant_id = ? AND id = ?",
            lookupRowMapper,
            tenantId,
            documentId);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  /**
   * Read one document by the {@code (tenant_id, id)} pair for the HTTP ingestion-status read
   * ({@code GET /api/v1/documents/{documentId}}, S16-02 WS1b, plan §9.3): the safe display
   * metadata, the lifecycle state with its timestamps and the optimistic counter — never the object
   * key, the fingerprint, the failure diagnostics or the retention deadline. The tenant predicate
   * is part of the query itself (invariant 1): another tenant's document is indistinguishable from
   * a missing one, so a forged or cross-tenant id yields {@link Optional#empty()} and the caller
   * renders the one, masked 404.
   *
   * @param tenantId the owning tenant (resolved from the verified security context)
   * @param documentId the document id
   * @return the status projection, or empty when no such tenant-owned document exists
   */
  public Optional<DocumentStatusRow> findStatusRowByIdAndTenant(UUID tenantId, UUID documentId) {
    List<DocumentStatusRow> rows =
        jdbc.query(
            "SELECT id, knowledge_base_id, filename, mime_type, size_bytes, status, "
                + "page_count, version, created_at, updated_at FROM "
                + TABLE
                + " WHERE tenant_id = ? AND id = ?",
            documentStatusRowMapper,
            tenantId,
            documentId);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  /**
   * Release a {@code FAILED} document back to {@code QUEUED} for a manual re-drive (the {@code
   * S10-19} retry edge). Guarded by {@code status = 'FAILED'}: only a document in the terminal
   * failed state is released, so a call on an {@code INDEXED} / {@code PROCESSING} / other document
   * affects zero rows and reports {@code false} (nothing to retry). The {@code error_code} / {@code
   * error_summary} diagnostic is cleared on the re-queue, so the next failed pass records a fresh
   * one rather than the stale one; the optimistic {@code version} is bumped like every working
   * transition.
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @return {@code true} when the release applied; {@code false} when the document was not {@code
   *     FAILED}
   */
  public boolean requeueFailedToQueued(UUID tenantId, UUID documentId) {
    int updated =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'QUEUED', version = version + 1, updated_at = now(), "
                + "error_code = NULL, error_summary = NULL "
                + "WHERE tenant_id = ? AND id = ? AND status = 'FAILED'",
            tenantId,
            documentId);
    return updated > 0;
  }

  /**
   * Move a claimed document {@code PROCESSING -> FAILED} with the safe, machine-readable error code
   * and redacted summary (S10-08: never the raw exception text or a document fragment). Guarded by
   * {@code status = 'PROCESSING'} like every working transition.
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @param errorCode the safe machine-readable failure token (never {@code null})
   * @param errorSummary the short redacted failure summary (never {@code null})
   * @return {@code true} when the transition applied
   */
  public boolean markFailed(UUID tenantId, UUID documentId, String errorCode, String errorSummary) {
    int updated =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'FAILED', version = version + 1, updated_at = now(), "
                + "error_code = ?, error_summary = ? "
                + "WHERE tenant_id = ? AND id = ? AND status = 'PROCESSING'",
            errorCode,
            errorSummary,
            tenantId,
            documentId);
    return updated > 0;
  }

  /**
   * Release a claimed document back {@code PROCESSING -> QUEUED} after a transient failure (the
   * retry edge of {@code document-lifecycle.md}), so a later delivery re-drives it. Guarded by
   * {@code status = 'PROCESSING'}.
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @return {@code true} when the release applied
   */
  public boolean releaseToQueued(UUID tenantId, UUID documentId) {
    int updated =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'QUEUED', version = version + 1, updated_at = now() "
                + "WHERE tenant_id = ? AND id = ? AND status = 'PROCESSING'",
            tenantId,
            documentId);
    return updated > 0;
  }

  /**
   * Request a deletion: move a document out of any of the given states into {@code
   * DELETE_REQUESTED} ({@code S10-02E}, {@code document-lifecycle.md} transition 8 / {@code
   * ADR-024} rule 3). The guard is the single-writer fence: exactly one caller can move the row out
   * of a claimable state, so a concurrent duplicate delete is a no-op. The optimistic {@code
   * version} is bumped like every working transition. The allowed from-states are bound as enum
   * names (never caller-typed SQL).
   *
   * <p>A document already in {@code DELETE_REQUESTED} or {@code DELETED} is not claimable — the
   * caller treats the no-op as the idempotent repeated-delete case.
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @param fromStates the states the request may move out of (never empty); the states {@code
   *     DELETE_REQUESTED} and {@code DELETED} are never claimable
   * @return {@code true} when this call claimed the document (exactly one row transitioned)
   */
  public boolean requestDeletion(
      UUID tenantId, UUID documentId, Set<DocumentUploadStatus> fromStates) {
    if (fromStates == null || fromStates.isEmpty()) {
      throw new IllegalArgumentException("fromStates must not be empty");
    }
    if (fromStates.contains(DocumentUploadStatus.DELETE_REQUESTED)
        || fromStates.contains(DocumentUploadStatus.DELETED)) {
      throw new IllegalArgumentException("fromStates must not include the deletion states");
    }
    String placeholders = fromStates.stream().map(s -> "?").collect(Collectors.joining(", "));
    List<String> stateNames = fromStates.stream().map(Enum::name).collect(Collectors.toList());
    Object[] args = new Object[2 + stateNames.size()];
    args[0] = tenantId;
    args[1] = documentId;
    for (int i = 0; i < stateNames.size(); i++) {
      args[2 + i] = stateNames.get(i);
    }
    int updated =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'DELETE_REQUESTED', version = version + 1, updated_at = now() "
                + "WHERE tenant_id = ? AND id = ? AND status IN ("
                + placeholders
                + ")",
            args);
    return updated > 0;
  }

  /**
   * Complete a deletion ({@code DELETE_REQUESTED -> DELETED}, the terminal edge of {@code
   * document-lifecycle.md}): the object has been removed and the chunks are gone, so the row is
   * tombstoned. Guarded by {@code status = 'DELETE_REQUESTED'} — a document in any other state
   * affects zero rows and reports {@code false}, so a concurrent double-delete or a late retry is a
   * no-op. The optimistic {@code version} is bumped like every working transition.
   *
   * @param tenantId the owning tenant
   * @param documentId the document id
   * @return {@code true} when the transition applied
   */
  public boolean markDeleted(UUID tenantId, UUID documentId) {
    int updated =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'DELETED', version = version + 1, updated_at = now() "
                + "WHERE tenant_id = ? AND id = ? AND status = 'DELETE_REQUESTED'",
            tenantId,
            documentId);
    return updated > 0;
  }

  /**
   * Read the earliest-queued {@code DELETE_REQUESTED} rows for the automatic cleanup sweep ({@code
   * S10-02E}): a document whose object delete failed transiently stays in {@code DELETE_REQUESTED}
   * — the retryable cleanup state — and this query re-drives the pending ones, bounded by {@code
   * limit}, so a restart or a Garage outage never leaves a stuck deletion.
   *
   * <p>The tenant comes from the stored row — never from the caller — exactly like the worker path:
   * the sweep is an internal maintenance flow, and the row's tenant is what the tenant-scoped
   * re-read re-checks against PostgreSQL before any cleanup work. The order is deterministic
   * (oldest {@code updated_at} first) so a repeatedly-failing row is not starved by fresh rows.
   *
   * @param limit the maximum number of rows to return (a bounded page, never unbounded)
   * @return the pending rows, never {@code null}; empty when no clean-up is pending
   */
  public List<PendingDeleteCleanupRow> findPendingDeleteCleanups(int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive");
    }
    return jdbc.query(
        "SELECT id, tenant_id, knowledge_base_id, status FROM "
            + TABLE
            + " WHERE status = 'DELETE_REQUESTED' ORDER BY updated_at ASC LIMIT ?",
        pendingCleanupRowMapper,
        limit);
  }

  /**
   * The bounded tenant-discovery read the orphan-sweep ({@code S10-02F}) runs to find the
   * documents-bearing tenants it is allowed to scan: {@code SELECT DISTINCT tenant_id} ordered by
   * the tenant's most recent activity (oldest activity first), capped by {@code limit} so one pass
   * owns a bounded tenant window instead of scanning every tenant. The {@code ORDER BY
   * MAX(updated_at) ASC NULLS FIRST} is a rotation, not a ranking: over successive passes the
   * most-active tenants sink to the end, so no tenant is scanned forever while others are never
   * scanned.
   *
   * <p>Note the tenant set is <b>not</b> exhaustive by design — orphan objects whose tenant holds
   * no rows at all are discovered by the object-side list scan inside the service, never by this
   * read (the documents table has no row to enumerate).
   *
   * @param limit the maximum number of tenants to return (a bounded page, never unbounded)
   * @return the tenants, never {@code null}; empty when no document row exists
   */
  public List<UUID> findDistinctTenantIds(int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive");
    }
    return jdbc.query(
        "SELECT tenant_id FROM "
            + TABLE
            + " GROUP BY tenant_id ORDER BY MAX(updated_at) ASC NULLS FIRST, tenant_id ASC LIMIT ?",
        (rs, rowNum) -> rs.getObject("tenant_id", UUID.class),
        limit);
  }

  /**
   * The bounded batch status read the orphan-sweep makes per object batch: the {@code (tenant_id,
   * id)} pair predicate is part of the query itself (invariant 1) — a forged id yields no row, so
   * an object whose key smuggles another tenant's document is indistinguishable from a missing one.
   * The result is keyed by {@code id}; the sweep matches every listed object to its current state
   * in one query.
   *
   * @param tenantId the owning tenant
   * @param documentIds the ids to look up (never empty, never null)
   * @return the {@code (id, status)} projections, never {@code null}; an id with no tenant-owned
   *     row is simply absent
   */
  public List<StatusRow> findStatusesByTenantAndIds(UUID tenantId, List<UUID> documentIds) {
    if (tenantId == null) {
      throw new IllegalArgumentException("tenantId must not be null");
    }
    if (documentIds == null || documentIds.isEmpty()) {
      throw new IllegalArgumentException("documentIds must not be null or empty");
    }
    String placeholders = documentIds.stream().map(id -> "?").collect(Collectors.joining(", "));
    String sql =
        "SELECT id, status FROM " + TABLE + " WHERE tenant_id = ? AND id IN (" + placeholders + ")";
    List<Object> args = new ArrayList<>(documentIds.size() + 1);
    args.add(tenantId);
    args.addAll(documentIds);
    return jdbc.query(sql, statusRowMapper, args.toArray());
  }

  /**
   * The bounded stale-{@code FAILED} scan the orphan-sweep runs on the row side ({@code S10-02F}):
   * tenant-owned rows in the {@code FAILED} state whose {@code updated_at} is older than the {@code
   * cutoff}, oldest first. The sweep reports these records for the operator; it never deletes
   * anything for them — the {@code FAILED} row is the retention/retry edge (the object is
   * preserved, see {@code document-lifecycle.md} transition 9).
   *
   * @param tenantId the owning tenant (from the stored row / the bounded tenant window)
   * @param cutoff the {@code updated_at} threshold — rows at or after this instant are not stale
   * @param limit the maximum number of rows to return (a bounded page)
   * @return the stale {@code FAILED} rows, never {@code null}; empty when none are stale
   */
  public List<OrphanSweepRow> findStaleFailedRows(UUID tenantId, Instant cutoff, int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive");
    }
    return jdbc.query(
        "SELECT id, tenant_id, object_key, status, updated_at FROM "
            + TABLE
            + " WHERE tenant_id = ? AND status = 'FAILED' AND updated_at < ?::timestamptz "
            + "ORDER BY updated_at ASC LIMIT ?",
        orphanSweepRowMapper,
        tenantId,
        java.sql.Timestamp.from(cutoff),
        limit);
  }

  /**
   * The bounded most-recent-rows scan the orphan-sweep runs on the row side to detect dangling rows
   * (a row whose object is absent from storage). Ordered by {@code updated_at DESC} (the most
   * recent activity first), capped by {@code limit} — the same pattern as the other bounded reads.
   * The {@code (tenant_id, id)} scope is enforced by the query predicate (invariant 1).
   *
   * @param tenantId the owning tenant
   * @param limit the maximum number of rows to return (a bounded page)
   * @return the most recent rows, never {@code null}; empty when the tenant holds no rows
   */
  public List<OrphanSweepRow> findMostRecentRows(UUID tenantId, int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("limit must be positive");
    }
    return jdbc.query(
        "SELECT id, tenant_id, object_key, status, updated_at FROM "
            + TABLE
            + " WHERE tenant_id = ? ORDER BY updated_at DESC NULLS LAST, id DESC LIMIT ?",
        orphanSweepRowMapper,
        tenantId,
        limit);
  }

  /** Maps a {@code documents} row to the minimal {@link StatusRow} projection the sweep reads. */
  private final RowMapper<StatusRow> statusRowMapper =
      (rs, rowNum) ->
          new StatusRow(
              rs.getObject("id", UUID.class), DocumentUploadStatus.valueOf(rs.getString("status")));

  /** Maps a {@code documents} row to the {@link OrphanSweepRow} projection the sweep reads. */
  private final RowMapper<OrphanSweepRow> orphanSweepRowMapper =
      (rs, rowNum) ->
          new OrphanSweepRow(
              rs.getObject("tenant_id", UUID.class),
              rs.getObject("id", UUID.class),
              rs.getString("object_key"),
              DocumentUploadStatus.valueOf(rs.getString("status")),
              rs.getTimestamp("updated_at") == null
                  ? null
                  : rs.getTimestamp("updated_at").toInstant());

  /** Maps a {@code documents} row in {@code DELETE_REQUESTED} to the sweep projection. */
  private final RowMapper<PendingDeleteCleanupRow> pendingCleanupRowMapper =
      (rs, rowNum) ->
          new PendingDeleteCleanupRow(
              rs.getObject("tenant_id", UUID.class),
              rs.getObject("id", UUID.class),
              rs.getObject("knowledge_base_id", UUID.class),
              DocumentUploadStatus.valueOf(rs.getString("status")));

  /**
   * Maps the joined {@code documents} + {@code knowledge_bases} read to {@link DocumentIndexRow}.
   */
  private final RowMapper<DocumentIndexRow> indexRowMapper =
      (rs, rowNum) ->
          new DocumentIndexRow(
              rs.getObject("id", UUID.class),
              rs.getObject("tenant_id", UUID.class),
              rs.getObject("knowledge_base_id", UUID.class),
              rs.getString("object_key"),
              rs.getString("filename"),
              rs.getString("mime_type"),
              rs.getLong("size_bytes"),
              rs.getString("sha256"),
              DocumentUploadStatus.valueOf(rs.getString("status")),
              rs.getString("pipeline_version"),
              rs.getString("embedding_model"));

  /**
   * Maps a {@code documents} row to the minimal tenant-scoped {@link DocumentLookupRow} the
   * duplicate-upload and manual-retry flows ({@code S10-19}) need: identity, parent collection and
   * lifecycle state. The {@code tenant_id} / {@code sha256} columns are selected for the duplicate
   * lookup but not carried (the caller keys on them); the retry lookup selects the identity columns
   * it needs.
   */
  private final RowMapper<DocumentLookupRow> lookupRowMapper =
      (rs, rowNum) ->
          new DocumentLookupRow(
              rs.getObject("id", UUID.class),
              rs.getObject("knowledge_base_id", UUID.class),
              DocumentUploadStatus.valueOf(rs.getString("status")));

  /**
   * Maps a {@code documents} row to the {@link DocumentStatusRow} projection the HTTP
   * ingestion-status read ({@code S16-02 WS1b}) carries: the safe display metadata, the lifecycle
   * state and its timestamps. {@code page_count} is nullable (extraction metadata); {@code
   * updated_at} is nullable until the first transition runs; {@code created_at} is NOT NULL.
   */
  private final RowMapper<DocumentStatusRow> documentStatusRowMapper =
      (rs, rowNum) ->
          new DocumentStatusRow(
              rs.getObject("id", UUID.class),
              rs.getObject("knowledge_base_id", UUID.class),
              rs.getString("filename"),
              rs.getString("mime_type"),
              rs.getLong("size_bytes"),
              DocumentUploadStatus.valueOf(rs.getString("status")),
              rs.getObject("page_count", Integer.class),
              rs.getInt("version"),
              rs.getTimestamp("created_at").toInstant(),
              rs.getTimestamp("updated_at") == null
                  ? null
                  : rs.getTimestamp("updated_at").toInstant());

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
