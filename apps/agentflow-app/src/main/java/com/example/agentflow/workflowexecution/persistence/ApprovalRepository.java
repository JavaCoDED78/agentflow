package com.example.agentflow.workflowexecution.persistence;

import com.example.agentflow.workflowexecution.domain.ConflictException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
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
 * The insert path for the {@code approvals} table (S11-02 / S11-03), owned by the {@code
 * workflowexecution} module.
 *
 * <p>A row is created at a {@code HUMAN_APPROVAL} pause (S11-03): it records <em>what</em> needs
 * approving (a short, redacted {@code action} summary), the payload it pins ({@code
 * payload_fingerprint}, the digest the decision is bound to), and <em>who</em> requested it — never
 * the secret payload itself (invariant 8). At most one {@code PENDING} row per {@code (run_id,
 * step_key)} is allowed (the partial unique index in {@code V3_3_22__create_approvals.sql},
 * S11-02), so a duplicate pause on the same step is a unique violation rather than a conflicting
 * active approval (at-least-once, ADR-003).
 *
 * <p>Every write is tenant-scoped: {@code tenant_id} is written with the row and matched by the
 * parent run's tenant in every lookup, so another tenant's approval is indistinguishable from a
 * missing one (invariant 1).
 *
 * <p>The bean is only registered when a {@link DataSource} exists
 * ({@code @ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue =
 * "true")}), so the application still boots without a database (S01-02).
 *
 * <p>The decision path (S11-04) is the approve endpoint's half of the table: a tenant-scoped read
 * ({@link #find}), the conditional decision write guarded on {@code status = 'PENDING'} and the
 * optimistic-lock {@code version} ({@link #recordApprove} / {@link #recordReject} — a zero-rows
 * outcome is a {@link ConflictException}, so two competing decisions never silently overwrite each
 * other, invariant 4), and the keyed lookup ({@link #findByIdempotencyKey}) the idempotent replay
 * answers from. The idempotency columns are {@code V3_3_23} (S11-04).
 *
 * <p>The lifecycle completion (S11-05) adds the reject write ({@link #recordReject}), the expiry
 * sweep's guarded {@code EXPIRED} write ({@link #expirePending} — no human actor, only the observed
 * deadline) and the overdue scan it drives ({@link #findOverduePending}).
 *
 * <p>The discovery read (the S16-03 follow-up) adds the tenant-filtered page query ({@link
 * #findPage} / {@link #count}) behind the run's approvals-list endpoint: the client-visible rows
 * only ({@link ApprovalSummaryRow}) — the internal columns never leave the persistence layer.
 */
@Repository
@ConditionalOnProperty(prefix = "agentflow.database", name = "enabled", havingValue = "true")
public class ApprovalRepository {

  private static final String TABLE = "approvals";

  private static final String COLUMNS =
      "id, run_id, step_key, payload_fingerprint, status, expiry, version, decision_actor,"
          + " decision_at, decision_comment, idempotency_key, idempotency_fingerprint";

  private final JdbcTemplate jdbc;

  public ApprovalRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  /**
   * Insert a new {@code PENDING} approval (S11-03) and return its identity.
   *
   * @param tenantId the owning tenant (the run it gates is already verified to belong to it)
   * @param runId the run the approval gates (its tenant isolation flows through the parent run)
   * @param stepKey the graph node / step the request is gating (matches {@code
   *     workflow_step_runs.step_key})
   * @param action a short, human-readable summary of the gated side effect (never a secret —
   *     invariant 8)
   * @param payloadFingerprint the lowercase-hex SHA-256 digest the decision binds to (S11-06:
   *     {@link com.example.agentflow.workflowexecution.domain.ApprovalPayloadFingerprint} over the
   *     step plus the node's exact config — the tool / arguments / version it carries; a digest,
   *     never the arguments)
   * @param expiry the optional expiry deadline (S16-03): the instant the approval expires when no
   *     decision arrives — measured from the injectable {@code Clock} (invariant 10) — or {@code
   *     null} when the node carries no usable {@code expirySeconds} TTL; {@code null} is stored as
   *     SQL {@code NULL}, which the expiry sweep ({@link #findOverduePending}) never matches, so
   *     the approval simply does not expire on its own
   * @param requester the actor who triggered the gated side effect (nullable when begun without
   *     one)
   * @param createdBy the actor that created the request (nullable when begun without one)
   * @return the created {@link ApprovalRecord} (its id, run and step key)
   */
  public ApprovalRecord create(
      UUID tenantId,
      UUID runId,
      String stepKey,
      String action,
      String payloadFingerprint,
      Instant expiry,
      String requester,
      String createdBy) {
    UUID id = java.util.UUID.randomUUID();
    jdbc.update(
        "INSERT INTO "
            + TABLE
            + " (id, tenant_id, run_id, step_key, status, action, payload_fingerprint, expiry,"
            + " requester, created_by)"
            + " VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?)",
        ps -> {
          ps.setObject(1, id);
          ps.setObject(2, tenantId);
          ps.setObject(3, runId);
          ps.setString(4, stepKey);
          ps.setString(5, action);
          ps.setString(6, payloadFingerprint);
          bindNullableInstant(ps, 7, expiry);
          bindNullableString(ps, 8, requester);
          bindNullableString(ps, 9, createdBy);
        });
    return new ApprovalRecord(id, runId, stepKey);
  }

  /**
   * The tenant-scoped read behind the approve endpoint (S11-04).
   *
   * <p>Scoped on the full triple {@code (tenant_id, run_id, id)}: an approval of another tenant —
   * or of another run under a guessed id — is indistinguishable from a missing one and answers
   * {@link Optional#empty()} (invariant 1), so the caller renders a {@code 404}, never a leak.
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run named in the endpoint path
   * @param approvalId the approval record named in the endpoint path
   * @return the decision-relevant row, or {@link Optional#empty()} when no row matches the triple
   */
  public Optional<ApprovalRow> find(UUID tenantId, UUID runId, UUID approvalId) {
    return queryOne(
        "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE tenant_id = ? AND run_id = ? AND id = ?",
        tenantId,
        runId,
        approvalId);
  }

  /**
   * The keyed lookup the idempotent replay answers from (S11-04, {@code V3_3_23}): the row already
   * decided under {@code idempotencyKey} for this tenant, if any.
   *
   * <p>Tenant-scoped exactly like the create-run idempotency lookup (S06-06): another tenant's row
   * under the same key is indistinguishable from absent, so a key can never replay a decision
   * across tenants (invariant 1).
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param idempotencyKey the client key to resolve
   * @return the row decided under the key, or {@link Optional#empty()} when none exists for this
   *     tenant
   */
  public Optional<ApprovalRow> findByIdempotencyKey(UUID tenantId, UUID idempotencyKey) {
    return queryOne(
        "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE tenant_id = ? AND idempotency_key = ?",
        tenantId,
        idempotencyKey);
  }

  /**
   * Record an {@code APPROVED} decision on a {@code PENDING} approval (S11-04), the conditional
   * write half of the single decision path.
   *
   * <p>The update is guarded on {@code status = 'PENDING'} and the optimistic-lock {@code version};
   * a zero-rows outcome — the row moved (another decision won the race), the version bumped, or the
   * row is gone — is a {@link ConflictException}, so two competing decisions never silently
   * overwrite each other (invariant 4, at-least-once ADR-003). The idempotency pair is stored with
   * the decision when the caller chose a key; the {@code approvals_tenant_idempotency_key} unique
   * guard ({@code V3_3_23}) makes a concurrent decision under the same key a duplicate-key error
   * the service answers as a replay/conflict rather than a second row.
   *
   * @param tenantId the owning tenant
   * @param runId the run the approval gates
   * @param approvalId the approval record to decide
   * @param decisionActor the deciding actor (never a token)
   * @param decisionAt the decision instant from the injectable {@code Clock} (invariant 10)
   * @param decisionComment the free-text note, or {@code null}
   * @param idempotencyKey the client key, or {@code null} for an unkeyed decision
   * @param idempotencyFingerprint the digest of the canonical decision payload, or {@code null}
   * @param expectedVersion the version the read-path observed (optimistic lock)
   * @throws ConflictException if zero rows match (the decision raced or the row moved)
   */
  public void recordApprove(
      UUID tenantId,
      UUID runId,
      UUID approvalId,
      String decisionActor,
      OffsetDateTime decisionAt,
      String decisionComment,
      UUID idempotencyKey,
      String idempotencyFingerprint,
      int expectedVersion) {
    recordDecision(
        tenantId,
        runId,
        approvalId,
        "APPROVED",
        decisionActor,
        decisionAt,
        decisionComment,
        idempotencyKey,
        idempotencyFingerprint,
        expectedVersion);
  }

  /**
   * Record a {@code REJECTED} decision on a {@code PENDING} approval (S11-05) — the guarded write
   * of the reject half of the lifecycle, byte-for-byte the {@link #recordApprove} contract with the
   * {@code REJECTED} status: conditional on {@code status = 'PENDING'} and the optimistic-lock
   * {@code version}, a zero-rows outcome a {@link ConflictException} (invariant 4), the idempotency
   * pair stored with the decision under the {@code approvals_tenant_idempotency_key} guard when the
   * caller chose a key.
   *
   * @param tenantId the owning tenant
   * @param runId the run the approval gates
   * @param approvalId the approval record to decide
   * @param decisionActor the deciding actor (never a token)
   * @param decisionAt the decision instant from the injectable {@code Clock} (invariant 10)
   * @param decisionComment the free-text note, or {@code null}
   * @param idempotencyKey the client key, or {@code null} for an unkeyed decision
   * @param idempotencyFingerprint the digest of the canonical decision payload, or {@code null}
   * @param expectedVersion the version the read-path observed (optimistic lock)
   * @throws ConflictException if zero rows match (the decision raced or the row moved)
   */
  public void recordReject(
      UUID tenantId,
      UUID runId,
      UUID approvalId,
      String decisionActor,
      OffsetDateTime decisionAt,
      String decisionComment,
      UUID idempotencyKey,
      String idempotencyFingerprint,
      int expectedVersion) {
    recordDecision(
        tenantId,
        runId,
        approvalId,
        "REJECTED",
        decisionActor,
        decisionAt,
        decisionComment,
        idempotencyKey,
        idempotencyFingerprint,
        expectedVersion);
  }

  /**
   * The shared conditional decision write behind {@link #recordApprove} / {@link #recordReject}: a
   * single guarded {@code UPDATE} setting the terminal {@code status}, the decision metadata and
   * the idempotency pair, fenced on {@code status = 'PENDING'} and the optimistic-lock {@code
   * version}. The {@code targetStatus} is an internal literal (one of the two callers above), never
   * caller input — the status vocabulary is closed (the {@code approvals_status_check} bound).
   */
  private void recordDecision(
      UUID tenantId,
      UUID runId,
      UUID approvalId,
      String targetStatus,
      String decisionActor,
      OffsetDateTime decisionAt,
      String decisionComment,
      UUID idempotencyKey,
      String idempotencyFingerprint,
      int expectedVersion) {
    int affected =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = ?, decision_actor = ?, decision_at = ?,"
                + " decision_comment = ?, idempotency_key = ?, idempotency_fingerprint = ?,"
                + " version = version + 1, updated_at = ?"
                + " WHERE id = ? AND tenant_id = ? AND run_id = ? AND status = 'PENDING'"
                + " AND version = ?",
            ps -> {
              ps.setString(1, targetStatus);
              ps.setString(2, decisionActor);
              ps.setObject(3, decisionAt);
              bindNullableString(ps, 4, decisionComment);
              if (idempotencyKey == null) {
                ps.setNull(5, Types.OTHER);
              } else {
                ps.setObject(5, idempotencyKey);
              }
              bindNullableString(ps, 6, idempotencyFingerprint);
              ps.setObject(7, decisionAt);
              ps.setObject(8, approvalId);
              ps.setObject(9, tenantId);
              ps.setObject(10, runId);
              ps.setInt(11, expectedVersion);
            });
    if (affected == 0) {
      throw new ConflictException(
          "approval "
              + approvalId
              + " on run "
              + runId
              + " is out of date (version "
              + expectedVersion
              + ") or no longer PENDING — another decision won the race");
    }
  }

  /**
   * Record an {@code EXPIRED} terminal status on a {@code PENDING} approval whose {@code expiry}
   * has passed (S11-05, the expiry sweep), the guarded write half of the refusal path.
   *
   * <p>An expiry has no human behind it: {@code decision_actor} / {@code decision_comment} stay
   * {@code NULL} and only {@code decision_at} marks when the sweep observed the deadline, so the
   * row can never be read back as a human decision. The update is guarded on {@code status =
   * 'PENDING'} and the optimistic-lock {@code version}, so an expiry racing a concurrent human
   * decision (or a second sweeper) affects at most one row — the loser sees a {@link
   * ConflictException} and skips (at-least-once, ADR-003).
   *
   * @param tenantId the owning tenant
   * @param runId the run the approval gates
   * @param approvalId the approval record to expire
   * @param expiredAt the instant the sweep observed the deadline, from the injectable {@code Clock}
   *     (invariant 10)
   * @param expectedVersion the version the scan observed (optimistic lock)
   * @throws ConflictException if zero rows match (a decision raced or the row moved)
   */
  public void expirePending(
      UUID tenantId, UUID runId, UUID approvalId, OffsetDateTime expiredAt, int expectedVersion) {
    int affected =
        jdbc.update(
            "UPDATE "
                + TABLE
                + " SET status = 'EXPIRED', decision_at = ?,"
                + " version = version + 1, updated_at = ?"
                + " WHERE id = ? AND tenant_id = ? AND run_id = ? AND status = 'PENDING'"
                + " AND version = ?",
            ps -> {
              ps.setObject(1, expiredAt);
              ps.setObject(2, expiredAt);
              ps.setObject(3, approvalId);
              ps.setObject(4, tenantId);
              ps.setObject(5, runId);
              ps.setInt(6, expectedVersion);
            });
    if (affected == 0) {
      throw new ConflictException(
          "approval "
              + approvalId
              + " on run "
              + runId
              + " is out of date (version "
              + expectedVersion
              + ") or no longer PENDING — a decision won the race");
    }
  }

  /**
   * The expiry-sweep scan (S11-05): the {@code PENDING} approvals whose {@code expiry} is already
   * past the given cutoff, oldest-expiry-first, bounded by {@code limit} so one sweep fails a
   * limited batch rather than table-scanning every approval. The cutoff comes from the injectable
   * {@code Clock} (invariant 10), so the sweep is deterministic under a fixed clock in tests.
   *
   * @param cutoff the instant an {@code expiry} must be strictly before to count as overdue
   * @param limit the per-pass bound
   * @return the overdue approvals with the fields the refusal completion needs, ordered oldest
   *     first
   */
  public List<OverdueApprovalRow> findOverduePending(OffsetDateTime cutoff, int limit) {
    return jdbc.query(
        "SELECT a.id, a.tenant_id, a.run_id, a.step_key, a.version, r.created_by AS requester"
            + " FROM "
            + TABLE
            + " a"
            + " LEFT JOIN workflow_runs r ON r.id = a.run_id AND r.tenant_id = a.tenant_id"
            + " WHERE a.status = 'PENDING' AND a.expiry IS NOT NULL AND a.expiry < ?"
            + " ORDER BY a.expiry ASC LIMIT ?",
        (rs, rowNum) ->
            new OverdueApprovalRow(
                rs.getObject("id", UUID.class),
                rs.getObject("tenant_id", UUID.class),
                rs.getObject("run_id", UUID.class),
                rs.getString("step_key"),
                rs.getInt("version"),
                rs.getString("requester")),
        cutoff,
        limit);
  }

  /**
   * One page of a run's approvals, oldest-first — the discovery read behind the run's
   * approvals-list endpoint: the tenant-filtered window of {@code approvals} rows for {@code
   * (tenant_id, run_id)}, ordered by {@code created_at ASC, id ASC} — the same timeline order as
   * the run's steps list, with the deterministic {@code id} tie-break so paging is stable across
   * requests (the {@code approvals_run_created_at_idx} index backs the window).
   *
   * <p>The tenant filter is part of the query itself (invariant 1): another tenant's rows never
   * enter the window, and the returned {@link ApprovalSummaryRow} carries only the client-visible
   * columns — the internal ones (the fingerprint, the version, the idempotency pair) are never
   * selected, so they can never leak (invariant 8).
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run named in the endpoint path
   * @param offset the zero-based row offset ({@code page * size}, the service clamps the size
   *     before the call)
   * @param limit the page size bound
   * @return the rows of this page, oldest first — possibly empty when the run has no approvals
   */
  public List<ApprovalSummaryRow> findPage(UUID tenantId, UUID runId, int offset, int limit) {
    return jdbc.query(
        "SELECT id, step_key, status, action, requester, expiry, created_at,"
            + " decision_actor, decision_at, decision_comment"
            + " FROM "
            + TABLE
            + " WHERE tenant_id = ? AND run_id = ?"
            + " ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?",
        (rs, rowNum) ->
            new ApprovalSummaryRow(
                rs.getObject("id", UUID.class),
                rs.getString("step_key"),
                rs.getString("status"),
                rs.getString("action"),
                rs.getString("requester"),
                rs.getObject("expiry", OffsetDateTime.class),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getString("decision_actor"),
                rs.getObject("decision_at", OffsetDateTime.class),
                rs.getString("decision_comment")),
        tenantId,
        runId,
        limit,
        offset);
  }

  /**
   * The total number of a run's approvals for the page envelope ({@code totalElements}): the same
   * tenant-filtered count behind {@link #findPage}, so the metadata never counts another tenant's
   * rows (invariant 1).
   *
   * @param tenantId the owning tenant (from the verified security context)
   * @param runId the run named in the endpoint path
   * @return the tenant-scoped row count, {@code 0} when the run has no approvals
   */
  public long count(UUID tenantId, UUID runId) {
    Long total =
        jdbc.queryForObject(
            "SELECT count(*) FROM " + TABLE + " WHERE tenant_id = ? AND run_id = ?",
            Long.class,
            tenantId,
            runId);
    return total == null ? 0L : total;
  }

  /**
   * Runs a lookup expected to return at most one row and maps it to {@link ApprovalRow}.
   *
   * @param sql the parameterized lookup (tenant-scoped by every caller)
   * @param args the bind arguments
   * @return the single row, or {@link Optional#empty()} when none matches
   */
  private Optional<ApprovalRow> queryOne(String sql, Object... args) {
    List<ApprovalRow> results =
        jdbc.query(
            sql,
            (rs, rowNum) ->
                new ApprovalRow(
                    rs.getObject("id", UUID.class),
                    rs.getObject("run_id", UUID.class),
                    rs.getString("step_key"),
                    rs.getString("payload_fingerprint"),
                    rs.getString("status"),
                    rs.getObject("expiry", OffsetDateTime.class),
                    rs.getInt("version"),
                    rs.getString("decision_actor"),
                    rs.getObject("decision_at", OffsetDateTime.class),
                    rs.getString("decision_comment"),
                    rs.getObject("idempotency_key", UUID.class),
                    rs.getString("idempotency_fingerprint")),
            args);
    return results.isEmpty() ? Optional.empty() : Optional.of(results.get(0));
  }

  /** Binds a nullable {@code String} so an absent value is stored as SQL {@code NULL}. */
  private static void bindNullableString(PreparedStatement ps, int index, String value)
      throws SQLException {
    if (value == null) {
      ps.setNull(index, Types.VARCHAR);
    } else {
      ps.setString(index, value);
    }
  }

  /**
   * Binds a nullable {@code Instant} deadline so an absent expiry is stored as SQL {@code NULL}:
   * the deadline is written as the UTC {@link OffsetDateTime} of the instant — the same temporal
   * binding the decision writes use — and {@code NULL} means "no deadline", so the row simply never
   * matches the expiry sweep ({@link #findOverduePending}).
   */
  private static void bindNullableInstant(PreparedStatement ps, int index, Instant expiry)
      throws SQLException {
    if (expiry == null) {
      ps.setNull(index, Types.TIMESTAMP);
    } else {
      ps.setObject(index, OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC));
    }
  }
}
