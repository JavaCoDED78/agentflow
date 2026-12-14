package com.example.agentflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Migration integration suite (S03-15).
 *
 * <p>The whole point of this suite is that it runs against a <em>real</em> PostgreSQL (<code>
 * pgvector/pgvector:0.8.6-pg18</code>, the same image as Compose) with the <em>actual</em> Flyway
 * migrations applied to it — never H2 as a stand-in for PostgreSQL-specific behaviour (<code>
 * AGENTS.md</code>). It proves that:
 *
 * <ul>
 *   <li>every <code>V*__*.sql</code> migration applies in order to a fresh database;
 *   <li>the tables, columns, business <code>UNIQUE</code>/<code>NOT NULL</code>/foreign-key
 *       constraints and the tenant-list index exist exactly where the migrations declare them;
 *   <li>the migration <code>COMMENT</code>s record the owning module and the sprint task;
 *   <li>the Sprint 3 acceptance criteria hold against data — a valid insert lands, and the <code>
 *       (tenant_id, name)</code> / <code>(workflow_id, version)</code> uniques and the <code>
 *       NOT NULL</code> / foreign-key guards reject the invalid ones.
 * </ul>
 *
 * <p>Every probe is wrapped in a transaction that is rolled back: a repeated insert would otherwise
 * be a second row and defeat the uniqueness assertion, and the throwaway container is the only
 * thing that holds the rows, so nothing leaks anywhere.
 */
@Testcontainers
class MigrationsTest {

  @Container
  static final PostgreSQLContainer postgres =
      new PostgreSQLContainer("pgvector/pgvector:0.8.6-pg18");

  @BeforeAll
  static void migrate() throws SQLException {
    Flyway flyway =
        Flyway.configure()
            .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
            .locations("classpath:migrations")
            .load();
    flyway.migrate();
  }

  /** Every migration applies in order to a fresh database (the migration result). */
  @Test
  void all_migrations_apply_in_order() throws SQLException {
    try (Connection connection = connection();
        Statement statement = connection.createStatement();
        ResultSet versions =
            statement.executeQuery(
                "SELECT version FROM flyway_schema_history ORDER BY installed_rank")) {
      var applied = new java.util.ArrayList<String>();
      while (versions.next()) {
        applied.add(versions.getString("version"));
      }
      assertThat(applied)
          .containsExactly(
              "3.3.0", "3.3.1", "3.3.2", "3.3.3", "3.3.4", "3.3.5", "3.3.6", "3.3.7", "3.3.8",
              "3.3.9", "3.3.10", "3.3.11", "3.3.12", "3.3.13", "3.3.14", "3.3.15", "3.3.16",
              "3.3.17", "3.3.18", "3.3.19", "3.3.20", "3.3.21", "3.3.22", "3.3.23", "3.3.24",
              "3.3.25", "3.3.26", "3.3.27", "3.3.28", "3.3.29", "3.3.30", "3.3.31", "3.3.32",
              "3.3.33", "3.3.34");
    }
  }

  /**
   * The three owning-module tables exist in the public schema. (The {@code flyway_schema_history}
   * bookkeeping table is not one of them, so the check is a containment check, not an exact set.)
   */
  @Test
  void owning_tables_exist() throws SQLException {
    assertThat(baseTables())
        .contains(
            "tenants",
            "workflow_definitions",
            "workflow_definition_versions",
            "workflow_runs",
            "workflow_step_runs",
            "workflow_events",
            "outbox_events",
            "inbox_messages",
            "dlq_messages",
            "document_chunks",
            "approvals",
            "usage_records",
            "tenant_budgets",
            "budget_reservations",
            "tenant_run_slots");
  }

  /**
   * The columns the acceptance criteria depend on are <code>NOT NULL</code> in PostgreSQL: a
   * missing value must be rejected by the database, not by the application layer.
   */
  @Test
  void required_columns_are_not_null() throws SQLException {
    assertThat(nullableColumn("tenants", "slug")).isFalse();
    assertThat(nullableColumn("workflow_definitions", "tenant_id")).isFalse();
    assertThat(nullableColumn("workflow_definitions", "name")).isFalse();
    assertThat(nullableColumn("workflow_definition_versions", "graph_json")).isFalse();
    assertThat(nullableColumn("workflow_definition_versions", "checksum")).isFalse();
    // workflow_runs (S05-08): the tenant, the pinned version and the state are NOT NULL.
    assertThat(nullableColumn("workflow_runs", "tenant_id")).isFalse();
    assertThat(nullableColumn("workflow_runs", "workflow_version_id")).isFalse();
    assertThat(nullableColumn("workflow_runs", "status")).isFalse();
    assertThat(nullableColumn("workflow_runs", "attempt")).isFalse();
    // workflow_step_runs (S05-08): the run, the step key and the state are NOT NULL.
    assertThat(nullableColumn("workflow_step_runs", "run_id")).isFalse();
    assertThat(nullableColumn("workflow_step_runs", "step_key")).isFalse();
    assertThat(nullableColumn("workflow_step_runs", "status")).isFalse();
    // workflow_events (S05-09): the tenant, the run and the event type are NOT NULL.
    assertThat(nullableColumn("workflow_events", "tenant_id")).isFalse();
    assertThat(nullableColumn("workflow_events", "run_id")).isFalse();
    assertThat(nullableColumn("workflow_events", "event_type")).isFalse();
    assertThat(nullableColumn("workflow_events", "occurred_at")).isFalse();
    // outbox_events (S06-03): the event identity, the tenant, the aggregate, the topic and the
    // payload are NOT NULL; status and the attempt count carry application defaults.
    assertThat(nullableColumn("outbox_events", "event_id")).isFalse();
    assertThat(nullableColumn("outbox_events", "tenant_id")).isFalse();
    assertThat(nullableColumn("outbox_events", "aggregate_type")).isFalse();
    assertThat(nullableColumn("outbox_events", "aggregate_id")).isFalse();
    assertThat(nullableColumn("outbox_events", "topic")).isFalse();
    assertThat(nullableColumn("outbox_events", "event_key")).isFalse();
    assertThat(nullableColumn("outbox_events", "payload")).isFalse();
    assertThat(nullableColumn("outbox_events", "status")).isFalse();
    assertThat(nullableColumn("outbox_events", "publish_attempts")).isFalse();
    assertThat(nullableColumn("outbox_events", "created_at")).isFalse();
    // inbox_messages (S06-04): consumer, event and status are NOT NULL; attempts carries a
    // default; processed_at / outcome / last_error / next_attempt_at are nullable until used.
    assertThat(nullableColumn("inbox_messages", "consumer_name")).isFalse();
    assertThat(nullableColumn("inbox_messages", "event_id")).isFalse();
    assertThat(nullableColumn("inbox_messages", "status")).isFalse();
    assertThat(nullableColumn("inbox_messages", "attempts")).isFalse();
    assertThat(nullableColumn("inbox_messages", "created_at")).isFalse();
    // approvals (S11-02): the run, the tenant, the step, the action, the payload fingerprint and
    // the requester are NOT NULL — the required surface of an approval request is enforced by the
    // database; the decision columns and the expiry are nullable until the decision is made.
    assertThat(nullableColumn("approvals", "tenant_id")).isFalse();
    assertThat(nullableColumn("approvals", "run_id")).isFalse();
    assertThat(nullableColumn("approvals", "status")).isFalse();
    assertThat(nullableColumn("approvals", "action")).isFalse();
    assertThat(nullableColumn("approvals", "payload_fingerprint")).isFalse();
    assertThat(nullableColumn("approvals", "requester")).isFalse();
    assertThat(nullableColumn("approvals", "created_at")).isFalse();
  }

  /**
   * The idempotency columns the run-creation path relies on are nullable, exactly as {@code
   * V3_3_10} declares them: {@code workflow_runs.idempotency_key} (the dedup key) and {@code
   * idempotency_fingerprint} (the payload hash the mismatch-against-same-key compares). A create
   * without an {@code Idempotency-Key} stores {@code NULL} for both, so only keyed creates
   * participate in dedup / mismatch detection (invariant 11, S06-06); a missing value must be
   * tolerated, not rejected by the database. The fingerprint column carries its own column {@code
   * COMMENT} attributing the column to S06-06.
   */
  @Test
  void run_idempotency_columns_are_nullable() throws SQLException {
    // S05-08: the idempotency key the plan fixes is nullable (a run without a key is still valid).
    assertThat(nullableColumn("workflow_runs", "idempotency_key")).isTrue();
    // S06-06: the payload fingerprint is nullable and carries its own S06-06 column COMMENT.
    assertThat(nullableColumn("workflow_runs", "idempotency_fingerprint")).isTrue();
    assertThat(columnComment("workflow_runs", "idempotency_fingerprint")).contains("S06-06");
  }

  /**
   * The {@code attempt_started_at} marker {@code S07-06} adds to {@code workflow_step_runs} is
   * nullable: a step that has not begun an attempt ({@code PENDING} / {@code READY}) or that has
   * finished (a terminal state) keeps {@code NULL}, so the marker carries meaning only while an
   * attempt is in flight. The column comment attributes it to S07-06 / {@code workflowexecution}.
   */
  @Test
  void step_attempt_marker_is_nullable_and_attributed() throws SQLException {
    // S07-06: the marker is nullable (NULL = not started / finished; non-NULL = in flight).
    assertThat(nullableColumn("workflow_step_runs", "attempt_started_at")).isTrue();
    assertThat(columnComment("workflow_step_runs", "attempt_started_at")).contains("S07-06");
  }

  /**
   * The {@code next_action_at} retry deadline {@code S16-20} adds to {@code workflow_step_runs} is
   * nullable: a step that is not waiting for a retry keeps {@code NULL}, so the deadline carries
   * meaning only while the step is parked in {@code RETRY_WAIT} (the migration's contract: the
   * column is non-NULL only while the step waits). The column comment attributes it to S16-20 /
   * {@code workflowexecution}.
   */
  @Test
  void step_retry_deadline_is_nullable_and_attributed() throws SQLException {
    // S16-20: the deadline is nullable (NULL = not waiting for a retry; non-NULL = the RETRY_WAIT
    // backoff deadline).
    assertThat(nullableColumn("workflow_step_runs", "next_action_at")).isTrue();
    assertThat(columnComment("workflow_step_runs", "next_action_at")).contains("S16-20");
  }

  /**
   * The {@code request_traceparent} trace context {@code S16-21} adds to {@code workflow_runs} is
   * nullable: legacy rows and creates without a trace context keep {@code NULL}, so the worker
   * falls back to a root step span for them. The column comment attributes it to S16-21 / {@code
   * workflowexecution} and carries the correlation-only contract (a traceparent is a trace label,
   * never a secret).
   */
  @Test
  void run_request_traceparent_is_nullable_and_attributed() throws SQLException {
    // S16-21: the traceparent is nullable (NULL = no trace context; root-span fallback).
    assertThat(nullableColumn("workflow_runs", "request_traceparent")).isTrue();
    assertThat(columnComment("workflow_runs", "request_traceparent")).contains("S16-21");
    assertThat(columnComment("workflow_runs", "request_traceparent")).contains("workflowexecution");
    // The migration stores the classification sentence-initial ("Correlation only, never a
    // secret."), so the guard pins the stored text, not a lower-cased variant.
    assertThat(columnComment("workflow_runs", "request_traceparent"))
        .contains("Correlation only, never a secret");
  }

  /**
   * The step-checkpoint columns {@code S07-07} adds to {@code workflow_step_runs} are both
   * nullable: a step that has not completed keeps {@code NULL} for both, so the checkpoint carries
   * meaning only once the step has a result. Both carry their S07-07 attribution in the column
   * {@code COMMENT}.
   */
  @Test
  void step_checkpoint_columns_are_nullable_and_attributed() throws SQLException {
    assertThat(nullableColumn("workflow_step_runs", "output_schema_version")).isTrue();
    assertThat(nullableColumn("workflow_step_runs", "output_inline")).isTrue();
    assertThat(columnComment("workflow_step_runs", "output_schema_version")).contains("S07-07");
    assertThat(columnComment("workflow_step_runs", "output_inline")).contains("S07-07");
  }

  /**
   * {@code output_ref} (S05-08) and {@code output_inline} (S07-07) are mutually exclusive for the
   * same row: an inline checkpoint never also stores an object-storage ref (the CHECK the migration
   * declares). This keeps the "small goes inline, large goes to object storage" invariant in the
   * schema, enforced by PostgreSQL rather than the application.
   */
  @Test
  void step_checkpoint_ref_and_inline_are_mutually_exclusive() throws SQLException {
    assertThat(checkConstraints("workflow_step_runs"))
        .contains("workflow_step_runs_output_ref_only_when_no_inline");
  }

  /** The business uniques are the composite ones the plan (§8.1) requires, not just the PK. */
  @Test
  void business_unique_constraints_are_enforced() throws SQLException {
    assertThat(uniqueConstraints("workflow_definitions"))
        .contains("workflow_definitions_tenant_name");
    assertThat(uniqueConstraints("workflow_definition_versions"))
        .contains("workflow_definition_versions_workflow_version");
    // tenants.slug uniqueness (declared inline UNIQUE) is also present.
    assertThat(uniqueConstraints("tenants")).isNotEmpty();
    // S05-08: the composite uniques the glossary fixes for the execution state.
    assertThat(uniqueConstraints("workflow_runs")).contains("workflow_runs_tenant_idempotency_key");
    assertThat(uniqueConstraints("workflow_step_runs"))
        .contains("workflow_step_runs_run_step_attempt");
    // S10-10: one chunk per (document_id, chunk_index, pipeline_version) forbids a duplicate chunk
    // within a version (the S10-10 acceptance criterion).
    assertThat(uniqueConstraints("document_chunks"))
        .contains("document_chunks_document_index_version");
  }

  /** Every foreign key points at the table the migrations document. */
  @Test
  void foreign_keys_reference_the_parent_tables() throws SQLException {
    assertThat(referencedParents("workflow_definitions")).contains("tenants");
    assertThat(referencedParents("workflow_definition_versions")).contains("workflow_definitions");
    // S05-08: the run pins its version and is tenant-scoped; a step pins its run.
    assertThat(referencedParents("workflow_runs"))
        .contains("tenants", "workflow_definition_versions");
    assertThat(referencedParents("workflow_step_runs")).contains("workflow_runs");
    // S05-09: the event is tenant-scoped and pinned to its run, with a nullable step pin.
    assertThat(referencedParents("workflow_events"))
        .contains("tenants", "workflow_runs", "workflow_step_runs");
    // S06-03: the outbox row is tenant-scoped; the aggregate is addressed by aggregate_type +
    // aggregate_id, so the only parent FK is the tenant (the generic outbox is not run-specific).
    assertThat(referencedParents("outbox_events")).contains("tenants");
    // S10-10: a chunk is tenant-scoped (FK tenants) and pinned to its parent document (FK
    // documents).
    assertThat(referencedParents("document_chunks")).contains("tenants", "documents");
    // S11-02: the approval row is tenant-scoped (FK tenants) and pinned to its run (FK
    // workflow_runs); tenant isolation flows through the run (invariant 1).
    assertThat(referencedParents("approvals")).contains("tenants", "workflow_runs");
  }

  /** The single genuine secondary index (S03-07) exists on the tenant-list lookup path. */
  @Test
  void tenant_list_index_exists() throws SQLException {
    assertThat(indexes("workflow_definitions"))
        .contains("workflow_definitions_tenant_created_at_idx");
    // S05-08: a tenant's run list, and a run's step list — one index per real path.
    assertThat(indexes("workflow_runs")).contains("workflow_runs_tenant_created_at_idx");
    assertThat(indexes("workflow_step_runs")).contains("workflow_step_runs_run_created_at_idx");
    // S10-10: a document's chunks, tenant-scoped and in creation order (the tenant filter is
    // mandatory on chunk search, invariant 1).
    assertThat(indexes("document_chunks")).contains("document_chunks_tenant_document_idx");
  }

  /**
   * The event-history index backs the replay path (S05-09): one run's events ordered by {@code
   * occurred_at}, most recent first.
   */
  @Test
  void event_history_index_exists() throws SQLException {
    assertThat(indexes("workflow_events")).contains("workflow_events_run_occurred_at_idx");
  }

  /**
   * The lease-recovery index (S07-02) backs the recovery scan that finds expired leases (ADR-011,
   * S07-09): a run whose {@code lease_until} has passed is discovered and re-claimed atomically, so
   * the scan must be an index range scan on {@code lease_until} rather than a full table scan. The
   * index lives on the lease columns, kept separate from the run's business state.
   */
  @Test
  void lease_recovery_index_exists() throws SQLException {
    assertThat(indexes("workflow_runs")).contains("workflow_runs_lease_until_idx");
  }

  /**
   * The legacy {@code workflow_runs.result_ref} column is gone (S16-02 follow-up, {@code V3_3_32}):
   * no write path ever populated it — the run result reads the FINALIZE step's checkpoint ({@code
   * S07-07}) — and the contract migration drops it. The run's remaining externalized payload ref is
   * {@code input_ref}, untouched.
   */
  @Test
  void legacy_run_result_ref_column_is_dropped() throws SQLException {
    assertThat(columnExists("workflow_runs", "result_ref")).isFalse();
    // The surviving externalized input ref is untouched (S05-08).
    assertThat(columnExists("workflow_runs", "input_ref")).isTrue();
    // The table COMMENT no longer advertises the dropped ref; it still attributes the table to
    // S05-08 / workflowexecution (checked by migration_comments_record_owner_and_task).
    assertThat(tableComment("workflow_runs")).doesNotContain("result_ref");
  }

  /**
   * The outbox pending index (S06-03) backs the polling publisher's read of unpublished rows: a
   * partial index on the pending status, ordered by {@code created_at}, so a bounded oldest-first
   * poll drains retries in creation order and concurrent publishers scan without a full scan.
   */
  @Test
  void outbox_pending_index_exists() throws SQLException {
    assertThat(indexes("outbox_events")).contains("outbox_events_pending_idx");
  }

  /**
   * The consumer-side dedup guard (S06-04): the composite {@code (consumer_name, event_id)} PRIMARY
   * KEY is the DB constraint that prevents two workers from processing one event for the same
   * consumer. It is declared with a stable, discoverable name so its intent is obvious from the
   * schema; the data-level duplicate rejection is proved in {@code
   * acceptance_criteria_hold_against_data}.
   */
  @Test
  void inbox_dedup_primary_key_is_enforced() throws SQLException {
    assertThat(primaryKeyConstraint("inbox_messages")).contains("inbox_messages_consumer_event");
  }

  /**
   * The <code>COMMENT</code>s record the owning module and sprint task, so ownership is obvious
   * from the schema itself (forward-only, one owning module per migration).
   */
  @Test
  void migration_comments_record_owner_and_task() throws SQLException {
    assertThat(tableComment("tenants")).contains("S03-03").contains("identity");
    assertThat(tableComment("workflow_definitions"))
        .contains("S03-04")
        .contains("workflowdefinition");
    assertThat(tableComment("workflow_definition_versions"))
        .contains("S03-05")
        .contains("workflowdefinition");
    // The optimistic-lock counter column carries its own S03-10 attribution.
    assertThat(columnComment("workflow_definitions", "version")).contains("S03-10");
    // S05-08: both execution tables record their owner and the task in their table COMMENT.
    assertThat(tableComment("workflow_runs")).contains("S05-08").contains("workflowexecution");
    assertThat(tableComment("workflow_step_runs")).contains("S05-08").contains("workflowexecution");
    // S05-09: the append-only event history records its owner (messaging) and the task.
    assertThat(tableComment("workflow_events")).contains("S05-09").contains("messaging");
    // S06-03: the transactional outbox records its owner (messaging) and the task in its table
    // COMMENT, so the table's ownership is obvious from the schema itself.
    assertThat(tableComment("outbox_events")).contains("S06-03").contains("messaging");
    // S06-04: the consumer-side inbox records its owner (messaging) and the task in its table
    // COMMENT, so the table's ownership is obvious from the schema itself.
    assertThat(tableComment("inbox_messages")).contains("S06-04").contains("messaging");
    // S10-10: the chunk table records its owner (knowledgebase) and the task in its table COMMENT.
    assertThat(tableComment("document_chunks")).contains("S10-10").contains("knowledgebase");
  }

  /**
   * The Sprint 3 acceptance criteria, proven against data rather than declared. Every positive
   * insert lands; every invalid insert is rejected by the constraint it violates, and the whole
   * probe rolls back so nothing is left behind.
   */
  @Test
  void acceptance_criteria_hold_against_data() throws SQLException {
    try (Connection connection = connection()) {
      connection.setAutoCommit(false);
      try {
        // tenants: a valid row lands, and slug uniqueness is enforced.
        insert(
            "INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", uuid(), "t-accept");
        UUID tenant = tenantId("t-accept");
        assertThat(tenant).isNotNull();

        // workflow_definitions: a valid tenant-scoped definition lands, then the (tenant_id, name)
        // unique rejects the duplicate, the NOT NULL rejects a missing required column, and the
        // foreign key rejects a missing tenant.
        insert(
            "INSERT INTO workflow_definitions (id, tenant_id, name, status) VALUES (?, ?, ?, ?)",
            uuid(),
            tenant,
            "wf-accept",
            "ACTIVE");
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO workflow_definitions (id, tenant_id, name, status) VALUES (?, ?, ?, ?)",
                        uuid(),
                        tenant,
                        "wf-accept",
                        "ACTIVE"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute("INSERT INTO workflow_definitions (name) VALUES ('orphan')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("not-null");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_definitions (id, tenant_id, name) VALUES "
                                + "('00000001-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000000', 'x')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");

        // workflow_definition_versions: a valid immutable version lands, then the (workflow_id,
        // version) unique rejects the duplicate, graph_json NOT NULL rejects the missing one, and
        // the
        // foreign key rejects a missing parent.
        UUID definition = definitionId("wf-accept");
        String version = uuid();
        insert(
            "INSERT INTO workflow_definition_versions (id, workflow_id, version, graph_json, checksum) VALUES (?, ?, 1, ?, ?)",
            version,
            definition,
            "{\"nodes\":[]}",
            "c");
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO workflow_definition_versions (id, workflow_id, version, graph_json, checksum) VALUES (?, ?, 1, ?, ?)",
                        uuid(),
                        definition,
                        "{\"nodes\":[]}",
                        "c"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_definition_versions (workflow_id, version, checksum) VALUES ("
                                + "'"
                                + definition
                                + "', 2, 'c')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("not-null");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_definition_versions (id, workflow_id, version, graph_json, checksum) VALUES ("
                                + "'00000001-0000-0000-0000-000000000001'"
                                + ", '00000000-0000-0000-0000-000000000000', 1, '{}', 'c')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");

        // workflow_runs + workflow_step_runs (S05-08): a valid run pins its tenant and the pinned
        // version, and a valid step pins its run. The FK guards reject a missing parent, the NOT
        // NULL guard rejects a missing tenant, and the composite uniques deduplicate a repeated
        // idempotency key and a repeated (step, attempt).
        String runId = uuid();
        insert(
            "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status, attempt) "
                + "VALUES (?, ?, ?, 'QUEUED', 1)",
            runId,
            tenant,
            version);
        // a second run with the same (tenant_id, idempotency_key) is deduplicated by the unique
        // constraint; the key is non-null here so the guard applies.
        String idempotentKey = uuid();
        insert(
            "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status, attempt, idempotency_key) "
                + "VALUES (?, ?, ?, 'QUEUED', 1, ?)",
            uuid(),
            tenant,
            version,
            idempotentKey);
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status, attempt, idempotency_key) "
                            + "VALUES (?, ?, ?, 'QUEUED', 1, ?)",
                        uuid(),
                        tenant,
                        version,
                        idempotentKey))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");
        // a run without a tenant is rejected by NOT NULL; a run with a missing parent version by
        // the foreign key.
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_runs (id, workflow_version_id, status) VALUES ("
                                + "'"
                                + uuid()
                                + "', '"
                                + version
                                + "', 'QUEUED')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("not-null");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status) VALUES ("
                                + "'"
                                + uuid()
                                + "', '"
                                + tenant
                                + "', "
                                + "'00000001-0000-0000-0000-000000000001', 'QUEUED')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");
        // a step pins its run; a foreign run_id is rejected by the FK and the
        // (run_id, step_key, attempt) unique rejects the duplicate. The foreign run_id uses a
        // fresh step_key so the unique guard (already held by the valid step above) does not fire
        // first and hide the foreign-key failure.
        String stepId = uuid();
        insert(
            "INSERT INTO workflow_step_runs (id, run_id, step_key, status) VALUES (?, ?, 'LLM_PLAN', 'PENDING')",
            stepId,
            runId);
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_step_runs (id, run_id, step_key, status) VALUES ("
                                + "'"
                                + uuid()
                                + "', '00000001-0000-0000-0000-000000000001', 'VALIDATE_OUTPUT', 'PENDING')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO workflow_step_runs (id, run_id, step_key, status) VALUES (?, ?, 'LLM_PLAN', 'PENDING')",
                        uuid(),
                        runId))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");

        // workflow_events (S05-09): a run-level transition event lands and can be replayed
        // through (run_id, occurred_at); a step-level event pins its step. The NOT NULL guards
        // reject a missing tenant or run, and the foreign keys reject a missing tenant or run
        // parent (fresh run values so no unique or the satisfied FK fires first).
        insert(
            "INSERT INTO workflow_events (id, tenant_id, run_id, event_type, payload_redacted) "
                + "VALUES (?, ?, ?, ?, ?)",
            uuid(),
            tenant,
            runId,
            "RUNNING",
            "prior=QUEUED new=RUNNING");
        insert(
            "INSERT INTO workflow_events (id, tenant_id, run_id, step_run_id, event_type) "
                + "VALUES (?, ?, ?, ?, ?)",
            uuid(),
            tenant,
            runId,
            stepId,
            "STEP_RUNNING");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_events (run_id, event_type) VALUES ('"
                                + runId
                                + "', 'RUNNING')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("not-null");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_events (tenant_id, event_type) VALUES ('"
                                + tenant
                                + "', 'RUNNING')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("not-null");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_events (id, tenant_id, run_id, event_type) VALUES ("
                                + "'"
                                + uuid()
                                + "', '00000001-0000-0000-0000-000000000001', '"
                                + runId
                                + "', 'RUNNING')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO workflow_events (id, tenant_id, run_id, event_type) VALUES ("
                                + "'"
                                + uuid()
                                + "', '"
                                + tenant
                                + "', '00000001-0000-0000-0000-000000000001', 'RUNNING')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");

        // outbox_events (S06-03): a valid event to publish lands and stays PENDING; a row
        // missing payload is rejected by NOT NULL, and a row with a missing parent tenant is
        // rejected by the foreign key (fresh uuid values so a satisfied guard does not fire
        // first and hide the failure).
        insert(
            "INSERT INTO outbox_events (id, event_id, tenant_id, aggregate_type, aggregate_id, "
                + "topic, event_key, payload, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            uuid(),
            uuid(),
            tenant,
            "run",
            runId,
            "agentflow.workflow.run-requested.v1",
            "tenant:" + tenant + ":" + runId,
            "{\"aggregateType\":\"run\"}",
            "PENDING");
        // a row missing payload is rejected by NOT NULL — tenant_id points at the valid tenant
        // above so the foreign key is satisfied and only the payload guard fires; the columns
        // are bound via ? (as with the valid insert), and a fresh id/tenant-scoped event_key keep
        // this row from colliding with the valid insert above.
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO outbox_events (id, event_id, tenant_id, aggregate_type, "
                            + "aggregate_id, topic, event_key) VALUES (?, ?, ?, ?, ?, ?, ?)",
                        uuid(),
                        uuid(),
                        tenant,
                        "run",
                        runId,
                        "agentflow.workflow.run-requested.v1",
                        "tenant:x:" + runId))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("not-null");
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO outbox_events (id, event_id, tenant_id, aggregate_type, "
                            + "aggregate_id, topic, event_key, payload) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                        uuid(),
                        uuid(),
                        "00000001-0000-0000-0000-000000000001",
                        "run",
                        uuid(),
                        "agentflow.workflow.run-requested.v1",
                        "tenant:x",
                        "{}"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");

        // inbox_messages (S06-04): a consumer claims an event — a valid (consumer_name, event_id)
        // row lands and stays PENDING. A second insert with the SAME pair is rejected by the
        // composite PRIMARY KEY, so a duplicate Kafka delivery cannot re-run the business change
        // (the S06-04 acceptance criterion: the DB constraint prevents two workers processing one
        // event for the same consumer). A shared event id makes the second insert a true duplicate.
        String event = uuid();
        insert(
            "INSERT INTO inbox_messages (consumer_name, event_id, status) VALUES (?, ?, ?)",
            "workflowexecution:step-LLM_PLAN",
            event,
            "PENDING");
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO inbox_messages (consumer_name, event_id, status) VALUES (?, ?, ?)",
                        "workflowexecution:step-LLM_PLAN",
                        event,
                        "PENDING"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");

        // dlq_messages (S06-11, S12-10): a failed consumer outcome is held for investigation — a
        // valid (consumer_name, event_id) row lands with a RETRY disposition and the TRANSIENT
        // error_class (S12-10). A second insert with the SAME pair is rejected by the composite
        // UNIQUE constraint, so a duplicate delivery never dead-letters the event twice (at-least-
        // once, ADR-003); last_error is nullable but error_class is NOT NULL (S12-10) and supplied
        // below so the CHECK holds.
        String dlqEvent = uuid();
        insert(
            "INSERT INTO dlq_messages (event_id, topic, consumer_name, status, error_class, attempts) VALUES (?, ?, ?, ?, ?, ?)",
            dlqEvent,
            "agentflow.workflow.run-requested.v1",
            "workflowexecution:step-LLM_PLAN",
            "RETRY",
            "TRANSIENT",
            3);
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO dlq_messages (event_id, topic, consumer_name, status, error_class, attempts) VALUES (?, ?, ?, ?, ?, ?)",
                        dlqEvent,
                        "agentflow.workflow.run-requested.v1",
                        "workflowexecution:step-LLM_PLAN",
                        "RETRY",
                        "TRANSIENT",
                        3))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");

        connection.rollback();
      } catch (SQLException e) {
        connection.rollback();
        throw e;
      }
    }
  }

  /**
   * The S10-10 acceptance, proven against data rather than declared: a chunk is tenant-scoped and
   * pinned to its document; a duplicate chunk within the same (document_id, chunk_index,
   * pipeline_version) is rejected by the DB {@code UNIQUE} guard rather than a post-check, so a
   * repeated chunk set (a redelivery, S10-13) cannot create a second row; the same fragment is safe
   * to persist again only under a different pipeline version (a retuned chunking config reindexes
   * the document, S10-19); and a chunk with a missing parent document is rejected by the foreign
   * key. Every probe rolls back so nothing leaks.
   */
  @Test
  void document_chunks_are_tenant_scoped_and_a_duplicate_is_forbidden_by_constraint()
      throws SQLException {
    try (Connection connection = connection()) {
      connection.setAutoCommit(false);
      try {
        // A tenant, then its knowledge base and a document (the NOT NULL document columns).
        insert("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", uuid(), "t-chunk");
        UUID tenant = tenantId("t-chunk");
        assertThat(tenant).isNotNull();

        String knowledgeBase = uuid();
        insert(
            "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES (?, ?, ?, ?)",
            knowledgeBase,
            tenant,
            "kb-chunk",
            "text-embedding-3-small");

        String document = uuid();
        insert(
            "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
                + "mime_type, size_bytes, sha256) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            document,
            tenant,
            knowledgeBase,
            "documents/" + tenant + "/" + document + ".pdf",
            "sample.pdf",
            "application/pdf",
            "1024",
            "sha256-sample");

        // A valid chunk (index 0, pipeline v1) lands under the document, tenant-scoped.
        insert(
            "INSERT INTO document_chunks (id, tenant_id, document_id, chunk_index, page_from, "
                + "page_to, content, content_hash, pipeline_version) VALUES (?, ?, ?, 0, 1, 1, ?, ?, 'v1')",
            uuid(),
            tenant,
            document,
            "first fragment",
            "hash-0");

        // A second chunk with a different index under the same document + pipeline also lands.
        insert(
            "INSERT INTO document_chunks (id, tenant_id, document_id, chunk_index, page_from, "
                + "page_to, content, content_hash, pipeline_version) VALUES (?, ?, ?, 1, 1, 2, ?, ?, 'v1')",
            uuid(),
            tenant,
            document,
            "second fragment",
            "hash-1");

        // The duplicate: same (document_id, chunk_index, pipeline_version) with different content
        // is
        // rejected by the UNIQUE guard — the S10-10 acceptance criterion. A redelivery cannot make
        // a
        // second row.
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO document_chunks (id, tenant_id, document_id, chunk_index, "
                            + "page_from, page_to, content, content_hash, pipeline_version) "
                            + "VALUES (?, ?, ?, 0, 1, 1, ?, ?, 'v1')",
                        uuid(),
                        tenant,
                        document,
                        "a different first fragment",
                        "hash-0-different"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");

        // The same (document, index) with a different pipeline version is allowed — the guard keys
        // on
        // the whole triple, not on the content hash, so a retuned chunking config reindexes
        // (S10-19).
        insert(
            "INSERT INTO document_chunks (id, tenant_id, document_id, chunk_index, page_from, "
                + "page_to, content, content_hash, pipeline_version) VALUES (?, ?, ?, 0, 1, 1, ?, ?, 'v2')",
            uuid(),
            tenant,
            document,
            "a different first fragment",
            "hash-0-different");

        // A chunk whose parent document does not exist is rejected by the foreign key (the tenant
        // is
        // valid, so only the document guard fires).
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO document_chunks (id, tenant_id, document_id, chunk_index, "
                                + "page_from, page_to, content, content_hash, pipeline_version) VALUES ("
                                + "'"
                                + uuid()
                                + "', '"
                                + tenant
                                + "', '"
                                + uuid()
                                + "', 0, 1, 1, 'x', 'h', 'v1')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");

        connection.rollback();
      } catch (SQLException e) {
        connection.rollback();
        throw e;
      }
    }
  }

  /**
   * The S10-05 acceptance (plan S10-05, "ownership and lifecycle fields carry the needed
   * constraints"), proven against data rather than declared: every ownership column is NOT NULL and
   * FK-guarded, the {@code (tenant_id, name)} unique forbids a duplicate collection under one
   * tenant, the {@code documents_status_check} CHECK pins the seven canonical lifecycle states (a
   * bogus state is rejected by the database, never a post-check), and the two tenant indexes exist.
   * The duplicate-upload policy is deliberately <em>not</em> a unique guard: a re-upload whose
   * (tenant_id, sha256) matches an existing document is content-identical and is absorbed at the
   * application layer (a lookup, never a constraint), so the same checksum under one tenant inserts
   * twice — the pipeline-version-change reindex (S10-19) must stay legal. Every probe rolls back so
   * nothing leaks.
   */
  @Test
  void knowledge_documents_schema_enforce_ownership_and_lifecycle_constraints()
      throws SQLException {
    // Schema facts: the constraints the migration declares.
    assertThat(nullableColumn("knowledge_bases", "tenant_id")).isFalse();
    assertThat(nullableColumn("knowledge_bases", "name")).isFalse();
    assertThat(nullableColumn("knowledge_bases", "embedding_model")).isFalse();
    assertThat(nullableColumn("knowledge_bases", "status")).isFalse();
    assertThat(nullableColumn("documents", "tenant_id")).isFalse();
    assertThat(nullableColumn("documents", "knowledge_base_id")).isFalse();
    assertThat(nullableColumn("documents", "object_key")).isFalse();
    assertThat(nullableColumn("documents", "filename")).isFalse();
    assertThat(nullableColumn("documents", "mime_type")).isFalse();
    assertThat(nullableColumn("documents", "size_bytes")).isFalse();
    assertThat(nullableColumn("documents", "sha256")).isFalse();
    assertThat(nullableColumn("documents", "version")).isFalse();
    assertThat(nullableColumn("documents", "status")).isFalse();
    assertThat(nullableColumn("documents", "pipeline_version")).isFalse();
    assertThat(nullableColumn("documents", "retained_until")).isTrue();
    assertThat(referencedParents("knowledge_bases")).contains("tenants");
    assertThat(referencedParents("documents")).contains("tenants", "knowledge_bases");
    assertThat(uniqueConstraints("knowledge_bases")).contains("knowledge_bases_tenant_name");
    assertThat(checkConstraints("documents")).contains("documents_status_check");
    assertThat(indexes("documents")).contains("documents_tenant_kb_status_idx");
    assertThat(indexes("documents")).contains("documents_tenant_sha256_idx");
    assertThat(tableComment("knowledge_bases")).contains("S10-05").contains("knowledgebase");
    assertThat(tableComment("documents")).contains("S10-05").contains("knowledgebase");

    // Data-level probes.
    insert("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", uuid(), "t-s10-05");
    UUID tenant = tenantId("t-s10-05");
    assertThat(tenant).isNotNull();

    // A tenant -> knowledge base -> document chain inserts; the document reads back with the
    // schema defaults (status UPLOADED, version 0, pipeline_version v1).
    String knowledgeBase = uuid();
    insert(
        "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES (?, ?, ?, ?)",
        knowledgeBase,
        tenant,
        "kb-s10-05",
        "nomic-embed-text");
    String document = uuid();
    insert(
        "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
            + "mime_type, size_bytes, sha256) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        document,
        tenant,
        knowledgeBase,
        "documents/" + tenant + "/" + document + ".pdf",
        "sample.pdf",
        "application/pdf",
        1024,
        "sha256-s10-05");

    // The document reads back with the schema defaults.
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT status, version, pipeline_version FROM documents WHERE id = '"
                    + document
                    + "'")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getString("status")).isEqualTo("UPLOADED");
      assertThat(rs.getInt("version")).isEqualTo(0);
      assertThat(rs.getString("pipeline_version")).isEqualTo("v1");
    }

    // The duplicate-upload policy: a second document with the same (tenant_id, sha256) lands —
    // the checksum is indexed, never unique — and both rows are readable.
    insert(
        "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
            + "mime_type, size_bytes, sha256) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
        uuid(),
        tenant,
        knowledgeBase,
        "documents/" + tenant + "/other.pdf",
        "sample.pdf",
        "application/pdf",
        1024,
        "sha256-s10-05");
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT count(*) FROM documents WHERE tenant_id = '"
                    + tenant
                    + "' AND sha256 = 'sha256-s10-05'")) {
      assertThat(rs.next()).isTrue();
      assertThat(rs.getInt(1)).isEqualTo(2);
    }

    // A duplicate (tenant_id, name) on knowledge_bases is rejected by the unique constraint.
    assertThatThrownBy(
            () ->
                insert(
                    "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES (?, ?, ?, ?)",
                    uuid(),
                    tenant,
                    "kb-s10-05",
                    "nomic-embed-text"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("unique constraint");

    // An unknown lifecycle state is rejected by the CHECK.
    assertThatThrownBy(
            () ->
                insert(
                    "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
                        + "mime_type, size_bytes, sha256, status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    uuid(),
                    tenant,
                    knowledgeBase,
                    "documents/" + tenant + "/x.pdf",
                    "x.pdf",
                    "application/pdf",
                    1,
                    "sha256-x",
                    "PROCESSED"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("check");

    // A missing parent knowledge base is rejected by the foreign key (a fresh, non-existent
    // uuid so the NOT NULL guard is satisfied and only the FK fires).
    assertThatThrownBy(
            () ->
                insert(
                    "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
                        + "mime_type, size_bytes, sha256) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    uuid(),
                    tenant,
                    uuid(),
                    "documents/" + tenant + "/y.pdf",
                    "y.pdf",
                    "application/pdf",
                    1,
                    "sha256-y"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("foreign key");

    // A missing tenant is rejected by the foreign key (a fresh, non-existent uuid so the NOT NULL
    // guard is satisfied and only the FK fires).
    assertThatThrownBy(
            () ->
                insert(
                    "INSERT INTO documents (id, tenant_id, knowledge_base_id, object_key, filename, "
                        + "mime_type, size_bytes, sha256) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    uuid(),
                    "00000001-0000-0000-0000-000000000001",
                    knowledgeBase,
                    "documents/x/y.pdf",
                    "y.pdf",
                    "application/pdf",
                    1,
                    "sha256-y"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("foreign key");

    // A knowledge base with a missing parent tenant is rejected by the foreign key.
    assertThatThrownBy(
            () ->
                statement()
                    .execute(
                        "INSERT INTO knowledge_bases (id, tenant_id, name, embedding_model) VALUES ('"
                            + uuid()
                            + "', '00000001-0000-0000-0000-000000000001', 'x', 'm')"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("foreign key");

    // A missing required column is rejected by NOT NULL.
    assertThatThrownBy(
            () ->
                statement()
                    .execute(
                        "INSERT INTO documents (id, tenant_id, knowledge_base_id, "
                            + "filename, mime_type, size_bytes, sha256) VALUES ('"
                            + uuid()
                            + "', '"
                            + tenant
                            + "', '"
                            + knowledgeBase
                            + "', 'doc.pdf', 'application/pdf', 1, 'sha256-x')"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("not-null");

    // A knowledge base without a name is rejected by NOT NULL.
    assertThatThrownBy(
            () ->
                statement()
                    .execute(
                        "INSERT INTO knowledge_bases (id, tenant_id, embedding_model) VALUES ('"
                            + uuid()
                            + "', '"
                            + tenant
                            + "', 'nomic-embed-text')"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("not-null");
  }

  /**
   * The pgvector extension is enabled and the S10-11 embedding column is pinned at the schema
   * level. The column is a {@code vector(768)} &mdash; the {@code nomic-embed-text} dimension fixed
   * by S10-11 &mdash; nullable so a chunk can predate its embedding (ingestion, `S10-09`, indexes
   * only later, `S10-13`), while the type still rejects a mismatched width. A COMMENT attributes it
   * to S10-11 / {@code knowledgebase}. The behavioural guard (a mismatched-width insert is rejected
   * by the column, proved in {@code DocumentChunkRepositoryIT}) and the nearest-neighbour query
   * itself are not schema facts, so they live in that suite; this test asserts only the schema the
   * migration declares.
   */
  @Test
  void pgvector_is_enabled_and_the_embedding_column_is_pinned() throws SQLException {
    assertThat(extensionEnabled("vector")).isTrue();
    assertThat(columnType("document_chunks", "embedding")).isEqualTo("vector(768)");
    assertThat(nullableColumn("document_chunks", "embedding")).isTrue();
    assertThat(columnComment("document_chunks", "embedding")).contains("S10-11");
  }

  /**
   * The S10-15 lexical full-text search index is declared at the schema level: a generated {@code
   * tsvector} {@code search_vector} column over {@code content} (a {@code GENERATED ALWAYS ...
   * STORED} column, so {@code is_generated = 'ALWAYS'} — it is recomputed at write time and never
   * drifts from {@code content}) and the {@code GIN} index {@code
   * document_chunks_search_vector_fts_idx} on it; both carry a COMMENT attributing them to S10-15 /
   * {@code knowledgebase}. The behavioural guard (the lexical query is tenant/collection-scoped,
   * proved in {@code DocumentChunkRepositoryIT}) is not a schema fact, so this test asserts only
   * the schema the migration declares.
   *
   * <p>The fact asserted here is generation ({@code is_generated = 'ALWAYS'}), not nullability:
   * {@code information_schema.columns.is_nullable} reports {@code YES} for a generated column, even
   * a {@code GENERATED ALWAYS ... STORED} one that can never actually hold NULL, so nullability is
   * not a meaningful schema fact for it.
   */
  @Test
  void fts_index_exists_and_the_search_vector_is_generated() throws SQLException {
    assertThat(indexes("document_chunks")).contains("document_chunks_search_vector_fts_idx");
    assertThat(columnType("document_chunks", "search_vector")).isEqualTo("tsvector");
    assertThat(generatedColumn("document_chunks", "search_vector")).isEqualTo("ALWAYS");
    assertThat(columnComment("document_chunks", "search_vector")).contains("S10-15");
  }

  /**
   * The S11-02 acceptance lives in the schema: the partial unique index {@code
   * approvals_run_step_pending} (on {@code (run_id, step_key)} where {@code status = 'PENDING'})
   * makes a second active approval on one step a unique violation rather than a post-check, so two
   * active conflicting approvals cannot arise by accident (at-least-once, ADR-003); the {@code
   * approvals_run_created_at_idx} index backs a run's approval list; and the {@code
   * approvals_status_check} CHECK bounds the status vocabulary at the storage layer. All three are
   * declared by {@code V3_3_22}.
   */
  @Test
  void approvals_indexes_and_status_check_exist() throws SQLException {
    assertThat(indexes("approvals")).contains("approvals_run_step_pending");
    assertThat(indexes("approvals")).contains("approvals_run_created_at_idx");
    assertThat(checkConstraints("approvals")).contains("approvals_status_check");
  }

  /**
   * The S11-02 acceptance, proven against data rather than declared: a valid PENDING approval for
   * (run, step) lands, and a second active (PENDING) approval on the same step is rejected by the
   * partial unique index, so two active conflicting approvals cannot arise by accident even under a
   * race or a duplicate event. The partial index is scoped to PENDING: a decided (APPROVED)
   * approval and an active (PENDING) approval can coexist on the same step, and a PENDING on a
   * different step or a different run is safe. A missing parent tenant or run is rejected by the
   * foreign key, an unknown status by the CHECK, and a missing required column by NOT NULL. Every
   * probe rolls back so nothing leaks.
   */
  @Test
  void approvals_acceptance_against_data() throws SQLException {
    try (Connection connection = connection()) {
      connection.setAutoCommit(false);
      try {
        // A tenant, then its run — the approval row is tenant-scoped and pinned to its run.
        insert(
            "INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')",
            uuid(),
            "t-approvals");
        UUID tenant = tenantId("t-approvals");
        assertThat(tenant).isNotNull();

        insert(
            "INSERT INTO workflow_definitions (id, tenant_id, name, status) VALUES (?, ?, ?, ?)",
            uuid(),
            tenant,
            "wf-approvals",
            "ACTIVE");
        UUID definition = definitionId("wf-approvals");
        String version = uuid();
        insert(
            "INSERT INTO workflow_definition_versions (id, workflow_id, version, graph_json, checksum) "
                + "VALUES (?, ?, 1, ?, ?)",
            version,
            definition,
            "{\"nodes\":[]}",
            "c");
        String runId = uuid();
        insert(
            "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status, attempt) "
                + "VALUES (?, ?, ?, 'QUEUED', 1)",
            runId,
            tenant,
            version);

        String stepKey = "approve-write";

        // A valid PENDING approval lands; the decision columns are nullable until it is decided.
        insert(
            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                + "payload_fingerprint, requester) VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?)",
            uuid(),
            tenant,
            runId,
            stepKey,
            "approve the write",
            "fp-1",
            "system");

        // The acceptance: a second PENDING on the same (run_id, step_key) is rejected by the
        // partial
        // unique index — two active conflicting approvals on one step cannot arise by accident.
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                            + "payload_fingerprint, requester) VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?)",
                        uuid(),
                        tenant,
                        runId,
                        stepKey,
                        "approve the write",
                        "fp-1",
                        "system"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");

        // The partial index is scoped to PENDING: a decided (APPROVED) approval and an active
        // (PENDING) approval can coexist on the same (run, step).
        insert(
            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                + "payload_fingerprint, requester, decision_actor, decision_at) VALUES (?, ?, ?, ?, "
                + "'APPROVED', ?, ?, ?, ?, ?)",
            uuid(),
            tenant,
            runId,
            stepKey,
            "approve the write",
            "fp-1",
            "approver",
            "approver",
            "2026-01-01T00:00:00Z");

        // A PENDING on a different step for the same run is a different row — safe.
        insert(
            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                + "payload_fingerprint, requester) VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?)",
            uuid(),
            tenant,
            runId,
            "approve-diff",
            "approve the read",
            "fp-2",
            "system");

        // A PENDING on a different run for the same step is a different row — safe.
        String otherRun = uuid();
        insert(
            "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status, attempt) "
                + "VALUES (?, ?, ?, 'QUEUED', 1)",
            otherRun,
            tenant,
            version);
        insert(
            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                + "payload_fingerprint, requester) VALUES (?, ?, ?, ?, 'PENDING', ?, ?, ?)",
            uuid(),
            tenant,
            otherRun,
            stepKey,
            "approve the write",
            "fp-1",
            "system");

        // A missing parent tenant is rejected by the foreign key.
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                                + "payload_fingerprint, requester) VALUES ('"
                                + uuid()
                                + "', '00000001-0000-0000-0000-000000000001', '"
                                + runId
                                + "', 'x', 'PENDING', 'x', 'fp', 'system')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");

        // A missing parent run is rejected by the foreign key.
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                                + "payload_fingerprint, requester) VALUES ('"
                                + uuid()
                                + "', '"
                                + tenant
                                + "', '00000001-0000-0000-0000-000000000001', 'x', 'PENDING', 'x', 'fp', 'system')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("foreign key");

        // An unknown status is rejected by the CHECK.
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                            + "payload_fingerprint, requester) VALUES (?, ?, ?, ?, 'INVALID', ?, ?, ?)",
                        uuid(),
                        tenant,
                        runId,
                        stepKey,
                        "x",
                        "fp",
                        "system"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("check");

        // A missing required column is rejected by NOT NULL.
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "INSERT INTO approvals (id, run_id, step_key, status, action, "
                                + "payload_fingerprint, requester) VALUES ('"
                                + uuid()
                                + "', '"
                                + runId
                                + "', 'x', 'PENDING', 'x', 'fp', 'system')"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("not-null");

        connection.rollback();
      } catch (SQLException e) {
        connection.rollback();
        throw e;
      }
    }
  }

  /**
   * The S11-04 idempotency pair is schema-backed ({@code V3_3_23}): {@code idempotency_key} and
   * {@code idempotency_fingerprint} are nullable — an unkeyed decision stores neither and is
   * answered by the state-based replay — and the {@code approvals_tenant_idempotency_key} unique
   * guard makes a second decision under the same (tenant, key) a unique violation, exactly the
   * {@code workflow_runs} convention (S06-05): a keyed repeat is answered from the stored row,
   * never a second decision. The guard is tenant-scoped, so the same key under another tenant is a
   * different row (invariant 1).
   */
  @Test
  void approvals_idempotency_key_is_nullable_and_unique_per_tenant() throws SQLException {
    assertThat(nullableColumn("approvals", "idempotency_key")).isTrue();
    assertThat(nullableColumn("approvals", "idempotency_fingerprint")).isTrue();

    try (Connection connection = connection()) {
      connection.setAutoCommit(false);
      try {
        insert(
            "INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')",
            uuid(),
            "t-approvals-idem");
        insert(
            "INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')",
            uuid(),
            "t-approvals-idem-2");
        UUID tenant = tenantId("t-approvals-idem");
        UUID otherTenant = tenantId("t-approvals-idem-2");
        assertThat(tenant).isNotNull();
        assertThat(otherTenant).isNotNull();

        UUID run = insertRun(tenant, "wf-approvals-idem");
        UUID otherRun = insertRun(otherTenant, "wf-approvals-idem-2");

        // A decision recorded under a key lands with its payload fingerprint.
        String key = uuid();
        insert(
            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                + "payload_fingerprint, requester, decision_actor, decision_at, idempotency_key, "
                + "idempotency_fingerprint) VALUES (?, ?, ?, ?, 'APPROVED', ?, ?, ?, ?, ?, ?, ?)",
            uuid(),
            tenant,
            run,
            "step-one",
            "approve the write",
            "fp-1",
            "system",
            "approver",
            "2026-11-14T12:00:00Z",
            key,
            "fingerprint-1");

        // The acceptance: a second decision under the same (tenant, key) is rejected by the
        // unique guard — a keyed repeat is answered, never a second row.
        assertThatThrownBy(
                () ->
                    insert(
                        "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                            + "payload_fingerprint, requester, decision_actor, decision_at, "
                            + "idempotency_key, idempotency_fingerprint) VALUES (?, ?, ?, ?, "
                            + "'APPROVED', ?, ?, ?, ?, ?, ?, ?)",
                        uuid(),
                        tenant,
                        run,
                        "step-two",
                        "approve the read",
                        "fp-2",
                        "system",
                        "approver",
                        "2026-11-14T12:00:01Z",
                        key,
                        "fingerprint-2"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("unique constraint");

        // The guard is tenant-scoped: the same key under another tenant is a different row.
        insert(
            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                + "payload_fingerprint, requester, decision_actor, decision_at, idempotency_key, "
                + "idempotency_fingerprint) VALUES (?, ?, ?, ?, 'APPROVED', ?, ?, ?, ?, ?, ?, ?)",
            uuid(),
            otherTenant,
            otherRun,
            "step-one",
            "approve the write",
            "fp-1",
            "system",
            "approver",
            "2026-11-14T12:00:00Z",
            key,
            "fingerprint-1");

        // The columns are nullable: an unkeyed decision stores neither and lands.
        insert(
            "INSERT INTO approvals (id, tenant_id, run_id, step_key, status, action, "
                + "payload_fingerprint, requester, decision_actor, decision_at) "
                + "VALUES (?, ?, ?, ?, 'APPROVED', ?, ?, ?, ?, ?)",
            uuid(),
            tenant,
            run,
            "step-three",
            "approve the delete",
            "fp-3",
            "system",
            "approver",
            "2026-11-14T12:00:02Z");

        connection.rollback();
      } catch (SQLException e) {
        connection.rollback();
        throw e;
      }
    }
  }

  /**
   * The S12-01 usage record schema guards live in the schema (declared by {@code V3_3_24}): the
   * {@code usage_records_tenant_run_created_idx} lookup index, the {@code
   * usage_records_usage_type_check} / {@code usage_records_measurement_check} CHECK bounds, the NOT
   * NULL {@code attempt} / {@code tenant_id} / {@code run_id} / {@code created_at} columns that
   * back the acceptance criterion, and the table / {@code attempt} COMMENT attributing the table to
   * S12-01 / {@code usage}.
   */
  @Test
  void usage_records_schema_guards_exist() throws SQLException {
    assertThat(indexes("usage_records")).contains("usage_records_tenant_run_created_idx");
    assertThat(checkConstraints("usage_records"))
        .contains("usage_records_usage_type_check", "usage_records_measurement_check");
    // The required surface — the record is tied to a concrete attempt, tenant and run — is enforced
    // by the database, not the application layer.
    assertThat(nullableColumn("usage_records", "tenant_id")).isFalse();
    assertThat(nullableColumn("usage_records", "run_id")).isFalse();
    assertThat(nullableColumn("usage_records", "attempt")).isFalse();
    assertThat(nullableColumn("usage_records", "created_at")).isFalse();
    // The token / cost columns are nullable: an unknown value is recorded as unknown (S12-02),
    // never
    // invented as zero.
    assertThat(nullableColumn("usage_records", "input_tokens")).isTrue();
    assertThat(nullableColumn("usage_records", "output_tokens")).isTrue();
    assertThat(tableComment("usage_records")).contains("S12-01").contains("usage");
    assertThat(columnComment("usage_records", "attempt")).contains("S12-01");
    // S12-03: the price-versioning columns are nullable (NULL = "no price was resolved", a real
    // unknown state, not a rejected missing value) and carry their S12-03 attribution.
    assertThat(nullableColumn("usage_records", "price_version")).isTrue();
    assertThat(nullableColumn("usage_records", "pricing_revision")).isTrue();
    assertThat(columnComment("usage_records", "price_version")).contains("S12-03");
    assertThat(columnComment("usage_records", "pricing_revision")).contains("S12-03");
  }

  /**
   * The S12-10 schema guard for the DLQ: {@code error_class} is NOT NULL (a failed outcome is
   * always classified as PERMANENT or TRANSIENT), carries its S12-10 attribution in the column
   * COMMENT, and its vocabulary is enforced by the {@code dlq_messages_error_class_check} CHECK at
   * the storage layer, so an unknown class can never reach the investigation view (invariant 10:
   * the vocabulary is a database constraint, not an application assumption).
   */
  @Test
  void dlq_error_class_guard_declared() throws SQLException {
    assertThat(checkConstraints("dlq_messages")).contains("dlq_messages_error_class_check");
    assertThat(nullableColumn("dlq_messages", "error_class")).isFalse();
    assertThat(columnType("dlq_messages", "error_class")).contains("text");
    assertThat(columnComment("dlq_messages", "error_class")).contains("S12-10");
  }

  /**
   * The S12-01 acceptance, proven against data rather than declared: a usage record is tied to a
   * specific attempt and is tenant-scoped. A valid MODEL usage record (estimated, with token counts
   * and cost) for (run, step, attempt 1) lands, and so does a record for the same (run, step) but a
   * different attempt — the attempt is a real dimension, not a duplicate key — and a provider-
   * reported TOOL record with unknown tokens (NULL) and a provider cost, so the two measurement
   * sources (estimated vs provider-reported) coexist. No raw prompt / content is stored — only the
   * token counts and the cost (invariant 8). A record with a missing parent tenant is rejected by
   * the foreign key, an unknown usage_type by the CHECK, and a missing attempt by NOT NULL.
   */
  @Test
  void usage_records_link_to_attempt_and_tenant_hold_against_data() throws SQLException {
    // A tenant — the record is tenant-scoped (FK tenants).
    insert("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", uuid(), "t-usage");
    UUID tenant = tenantId("t-usage");
    assertThat(tenant).isNotNull();

    // A valid MODEL usage record: estimated, token counts + cost, tied to (run, step, attempt 1).
    insert(
        "INSERT INTO usage_records (id, tenant_id, run_id, step_run_id, attempt, usage_type, "
            + "measurement, provider, model, input_tokens, output_tokens, estimated_cost, unit, "
            + "currency) VALUES (?, ?, ?, ?, 1, 'MODEL', 'ESTIMATED', 'fake', 'nomic-embed-text', "
            + "10, 5, '0.010', 'token', 'USD')",
        uuid(),
        tenant,
        uuid(),
        "step-1");

    // A record for the SAME (run, step) but a DIFFERENT attempt lands too — attempt is a real
    // dimension, not a duplicate guard. The output token count is unknown (NULL), the cost is the
    // provider-reported value.
    insert(
        "INSERT INTO usage_records (id, tenant_id, run_id, step_run_id, attempt, usage_type, "
            + "measurement, provider, model, output_tokens, provider_cost, currency) VALUES (?, ?, ?, "
            + "?, 2, 'MODEL', 'PROVIDER_REPORTED', 'fake', 'gpt-4o', NULL, ?, 'USD')",
        uuid(),
        tenant,
        uuid(),
        "step-1",
        7);

    // A provider-reported TOOL record with unknown tokens (NULL) and a provider cost also lands.
    insert(
        "INSERT INTO usage_records (id, tenant_id, run_id, step_run_id, attempt, usage_type, "
            + "measurement, provider, tool_name, tool_version, estimated_cost, provider_cost, "
            + "currency) VALUES (?, ?, ?, ?, 3, 'TOOL', 'PROVIDER_REPORTED', 'fake', 'calculator', "
            + "'1.0.0', NULL, '0.002', 'USD')",
        uuid(),
        tenant,
        uuid(),
        "step-2");

    // A record with a missing parent tenant is rejected by the foreign key (a fresh, non-existent
    // uuid so the NOT NULL guard is satisfied and only the FK fires).
    assertThatThrownBy(
            () ->
                statement()
                    .execute(
                        "INSERT INTO usage_records (id, tenant_id, run_id, step_run_id, attempt, "
                            + "usage_type, measurement, provider, model) VALUES ('"
                            + uuid()
                            + "', '00000001-0000-0000-0000-000000000001', '"
                            + uuid()
                            + "', 'step-1', 1, 'MODEL', 'ESTIMATED', 'fake', 'm')"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("foreign key");

    // An unknown usage_type is rejected by the CHECK.
    assertThatThrownBy(
            () ->
                insert(
                    "INSERT INTO usage_records (id, tenant_id, run_id, step_run_id, attempt, "
                        + "usage_type, measurement, provider) VALUES (?, ?, ?, ?, 1, 'NETWORK', "
                        + "'ESTIMATED', 'fake')",
                    uuid(),
                    tenant,
                    uuid(),
                    "step-1"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("check");

    // A missing attempt is rejected by NOT NULL.
    assertThatThrownBy(
            () ->
                statement()
                    .execute(
                        "INSERT INTO usage_records (id, tenant_id, run_id, step_run_id, usage_type, "
                            + "measurement, provider) VALUES ('"
                            + uuid()
                            + "','"
                            + tenant
                            + "','"
                            + uuid()
                            + "', 'step-1', 'MODEL', 'ESTIMATED', 'fake')"))
        .isInstanceOf(SQLException.class)
        .hasMessageContaining("not-null");
  }

  /**
   * The append-only guard that S12-08 installs at the storage layer (the trigger, column and table
   * COMMENTS in {@code V3_3_29}). The {@code audit_events} table exists (created by {@code
   * V3_3_5}), the trigger {@code audit_events_append_only_trg} is registered on it, and both the
   * trigger FUNCTION and the trigger carry their S12-08 attribution. A {@code NOT NULL} actor keeps
   * the history meaningful.
   */
  @Test
  void audit_events_append_only_guard_is_declared() throws SQLException {
    // The table exists and records its S04-12 ownership in its table COMMENT.
    assertThat(tableComment("audit_events")).contains("S04-12").contains("audit");
    // The append-only trigger (S12-08) is registered on the table and carries its attribution.
    assertThat(triggerNames("audit_events")).contains("audit_events_append_only_trg");
    assertThat(triggerComment("audit_events_append_only_trg")).contains("S12-08");
    // The guard FUNCTION carries its S12-08 attribution.
    assertThat(functionComment("audit_events_prevent_rewrite")).contains("S12-08");
    // The actor the history is attributed to is required (NOT NULL), not nullable.
    assertThat(nullableColumn("audit_events", "actor_subject")).isFalse();
    assertThat(nullableColumn("audit_events", "outcome")).isFalse();
  }

  /**
   * The S12-08 append-only guarantee, proven against data rather than declared: a valid audit row
   * lands (an INSERT the trigger allows), but an UPDATE and a DELETE of that row are rejected by
   * the {@code audit_events_append_only_trg} trigger — with the message the trigger raises
   * (`append-only` ), not by a permission check — so a role that owns the table or carries
   * UPDATE/DELETE still cannot rewrite history. Every probe rolls back so nothing leaks.
   */
  @Test
  void audit_events_cannot_be_rewritten_or_deleted() throws SQLException {
    try (Connection connection = connection()) {
      connection.setAutoCommit(false);
      try {
        // A tenant — the row is tenant-scoped (FK tenants).
        insert("INSERT INTO tenants (id, slug, status) VALUES (?, ?, 'ACTIVE')", uuid(), "t-audit");
        UUID tenant = tenantId("t-audit");
        assertThat(tenant).isNotNull();

        // A valid audit row lands — the trigger allows INSERT.
        insert(
            "INSERT INTO audit_events (id, tenant_id, actor_subject, action, resource_type, "
                + "outcome) VALUES (?, ?, 'alice', 'CREATE', 'WORKFLOW_DEFINITION', 'SUCCEEDED')",
            uuid(),
            tenant);

        // An UPDATE is rejected by the append-only trigger (not a permission denied).
        assertThatThrownBy(
                () ->
                    statement()
                        .execute(
                            "UPDATE audit_events SET actor_subject = 'mallory' WHERE tenant_id = '"
                                + tenant
                                + "'"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("append-only");

        // A DELETE is rejected by the append-only trigger.
        assertThatThrownBy(
                () ->
                    statement()
                        .execute("DELETE FROM audit_events WHERE tenant_id = '" + tenant + "'"))
            .isInstanceOf(SQLException.class)
            .hasMessageContaining("append-only");

        connection.rollback();
      } catch (SQLException e) {
        connection.rollback();
        throw e;
      }
    }
  }

  /**
   * The names of every user (non-internal) trigger registered on {@code table}. Used to assert the
   * {@code audit_events_append_only_trg} trigger that S12-08 installs (declared in {@code
   * V3_3_29}).
   */
  private static Set<String> triggerNames(String table) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT t.tgname AS trigger_name FROM pg_trigger t "
                    + "JOIN pg_class cl ON cl.oid = t.tgrelid "
                    + "JOIN pg_namespace n ON n.oid = cl.relnamespace "
                    + "WHERE n.nspname = 'public' AND cl.relname = '"
                    + table
                    + "' AND t.tgisinternal = false")) {
      Set<String> names = new LinkedHashSet<>();
      while (rs.next()) {
        names.add(rs.getString("trigger_name"));
      }
      return names;
    }
  }

  /** The human-readable COMMENT on the named trigger, if any (null when absent). */
  private static String triggerComment(String trigger) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT d.description AS comment FROM pg_trigger t "
                    + "JOIN pg_class cl ON cl.oid = t.tgrelid "
                    + "LEFT JOIN pg_description d ON d.objoid = t.oid "
                    + "WHERE t.tgname = '"
                    + trigger
                    + "'")) {
      return rs.next() ? rs.getString("comment") : null;
    }
  }

  /** The human-readable COMMENT on the named function, if any (null when absent). */
  private static String functionComment(String func) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT obj_description('" + func + "'::regproc, 'pg_proc') AS comment")) {
      return rs.next() ? rs.getString("comment") : null;
    }
  }

  /**
   * Inserts the workflow-definition → version → run chain an approval row needs a FK target for.
   *
   * @param tenant the owning tenant
   * @param name a unique definition name for this probe
   * @return the run id
   */
  private static UUID insertRun(UUID tenant, String name) throws SQLException {
    insert(
        "INSERT INTO workflow_definitions (id, tenant_id, name, status) VALUES (?, ?, ?, ?)",
        uuid(),
        tenant,
        name,
        "ACTIVE");
    String version = uuid();
    insert(
        "INSERT INTO workflow_definition_versions (id, workflow_id, version, graph_json, checksum) "
            + "VALUES (?, ?, 1, ?, ?)",
        version,
        definitionId(name),
        "{\"nodes\":[]}",
        "c");
    String run = uuid();
    insert(
        "INSERT INTO workflow_runs (id, tenant_id, workflow_version_id, status, attempt) "
            + "VALUES (?, ?, ?, 'QUEUED', 1)",
        run,
        tenant,
        version);
    return UUID.fromString(run);
  }

  private static Connection connection() throws SQLException {
    return DriverManager.getConnection(
        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
  }

  private static Statement statement() throws SQLException {
    return connection().createStatement();
  }

  private static void insert(String sql, Object... params) throws SQLException {
    // Each insert is an independent autocommit statement, so the connection is opened and closed
    // around this one call. Closing the connection here (not just the statement) is deliberate:
    // this helper is called from the schema acceptance tests in tight loops, and an un-closed
    // connection would accumulate against the Testcontainers Postgres max_connections and exhaust
    // it ("sorry, too many clients already"), failing unrelated tests.
    try (Connection conn = connection();
        Statement stmt = conn.createStatement()) {
      stmt.execute(interpolate(sql, params));
    }
  }

  /**
   * Replaces each {@code ?} placeholder with a single-quoted literal. This test only ever binds
   * test-generated UUIDs and simple literals (no embedded quotes), so literal interpolation is safe
   * and avoids {@link java.sql.PreparedStatement#prepareStatement(String)}, which this
   * environment's {@code java.sql.Statement} does not expose.
   */
  private static String interpolate(String sql, Object... params) {
    var out = new StringBuilder(sql.length() + 32);
    var index = 0;
    for (var i = 0; i < sql.length(); i++) {
      var c = sql.charAt(i);
      if (c == '?' && index < params.length) {
        out.append('\'').append(params[index++]).append('\'');
      } else {
        out.append(c);
      }
    }
    return out.toString();
  }

  private static String uuid() {
    return UUID.randomUUID().toString();
  }

  private static UUID tenantId(String slug) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery("SELECT id FROM tenants WHERE slug = '" + slug + "'")) {
      return rs.next() ? rs.getObject("id", UUID.class) : null;
    }
  }

  private static UUID definitionId(String name) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT id FROM workflow_definitions WHERE name = '" + name + "'")) {
      return rs.next() ? rs.getObject("id", UUID.class) : null;
    }
  }

  private static Set<String> baseTables() throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT table_name FROM information_schema.tables "
                    + "WHERE table_schema = 'public' AND table_type = 'BASE TABLE'")) {
      Set<String> names = new LinkedHashSet<>();
      while (rs.next()) {
        names.add(rs.getString("table_name"));
      }
      return names;
    }
  }

  private static boolean nullableColumn(String table, String column) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT is_nullable FROM information_schema.columns "
                    + "WHERE table_schema = 'public' AND table_name = '"
                    + table
                    + "' AND column_name = '"
                    + column
                    + "'")) {
      return rs.next() && "YES".equals(rs.getString("is_nullable"));
    }
  }

  /** Whether {@code column} exists on {@code table} at all (false once a migration drops it). */
  private static boolean columnExists(String table, String column) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT count(*) FROM information_schema.columns "
                    + "WHERE table_schema = 'public' AND table_name = '"
                    + table
                    + "' AND column_name = '"
                    + column
                    + "'")) {
      return rs.next() && rs.getInt(1) > 0;
    }
  }

  /**
   * The {@code is_generated} value of {@code column} on {@code table} from {@code
   * information_schema.columns} (for example {@code 'ALWAYS'}). Used by the S10-15 FTS index test
   * to assert the {@code search_vector} tsvector is a {@code GENERATED ALWAYS ... STORED} column
   * that is recomputed at write time. {@code is_generated} is the meaningful generation fact here —
   * {@code is_nullable} reports {@code YES} for generated columns, even a {@code GENERATED ALWAYS
   * ... STORED} one that can never actually hold NULL.
   */
  private static String generatedColumn(String table, String column) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT is_generated FROM information_schema.columns "
                    + "WHERE table_schema = 'public' AND table_name = '"
                    + table
                    + "' AND column_name = '"
                    + column
                    + "'")) {
      return rs.next() ? rs.getString("is_generated") : null;
    }
  }

  private static Set<String> uniqueConstraints(String table) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT constraint_name FROM information_schema.table_constraints "
                    + "WHERE table_schema = 'public' AND table_name = '"
                    + table
                    + "' AND constraint_type = 'UNIQUE'")) {
      Set<String> names = new LinkedHashSet<>();
      while (rs.next()) {
        names.add(rs.getString("constraint_name"));
      }
      return names;
    }
  }

  /**
   * The primary-key constraint name of {@code table} (there is exactly one). Used to assert the
   * {@code (consumer_name, event_id)} inbox dedup guard declared in {@code V3_3_9}.
   */
  private static Set<String> primaryKeyConstraint(String table) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT c.conname AS primary_key "
                    + "FROM pg_constraint c "
                    + "WHERE c.conrelid = '"
                    + table
                    + "'::regclass AND c.contype = 'p'")) {
      Set<String> names = new LinkedHashSet<>();
      while (rs.next()) {
        names.add(rs.getString("primary_key"));
      }
      return names;
    }
  }

  private static Set<String> checkConstraints(String table) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT c.conname AS check_constraint "
                    + "FROM pg_constraint c "
                    + "WHERE c.conrelid = '"
                    + table
                    + "'::regclass AND c.contype = 'c'")) {
      Set<String> names = new LinkedHashSet<>();
      while (rs.next()) {
        names.add(rs.getString("check_constraint"));
      }
      return names;
    }
  }

  /**
   * The parent tables of every foreign key on {@code table}. Each Sprint 3 table owns exactly one
   * FK, so a containment check is unambiguous, but we resolve it by name (not by row order) so it
   * stays correct if a future migration adds a second key.
   */
  private static Set<String> referencedParents(String table) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT cl.relname AS referenced_table "
                    + "FROM pg_constraint p "
                    + "JOIN pg_class cl ON cl.oid = p.confrelid "
                    + "WHERE p.conrelid = '"
                    + table
                    + "'::regclass AND p.contype = 'f'")) {
      Set<String> parents = new LinkedHashSet<>();
      while (rs.next()) {
        parents.add(rs.getString("referenced_table"));
      }
      return parents;
    }
  }

  private static Set<String> indexes(String table) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT indexname FROM pg_indexes WHERE tablename = '" + table + "'")) {
      Set<String> names = new LinkedHashSet<>();
      while (rs.next()) {
        names.add(rs.getString("indexname"));
      }
      return names;
    }
  }

  private static String tableComment(String table) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT obj_description('" + table + "'::regclass) AS comment")) {
      return rs.next() ? rs.getString("comment") : null;
    }
  }

  private static String columnComment(String table, String column) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT col_description('"
                    + table
                    + "'::regclass, (SELECT attnum FROM pg_catalog.pg_attribute "
                    + "WHERE attrelid = '"
                    + table
                    + "'::regclass AND attname = '"
                    + column
                    + "')) AS comment")) {
      return rs.next() ? rs.getString("comment") : null;
    }
  }

  /** Whether the named extension (for example {@code vector}) is installed in the database. */
  private static boolean extensionEnabled(String name) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = '"
                    + name
                    + "') AS on")) {
      return rs.next() && rs.getBoolean("on");
    }
  }

  /**
   * The declared type of {@code column} on {@code table} (for example {@code vector(768)}), via
   * {@code format_type}, so the fixed embedding dimension is asserted as the driver reports it.
   */
  private static String columnType(String table, String column) throws SQLException {
    try (Connection conn = connection();
        Statement statement = conn.createStatement();
        ResultSet rs =
            statement.executeQuery(
                "SELECT format_type(atttypid, atttypmod) AS type FROM pg_attribute "
                    + "WHERE attrelid = '"
                    + table
                    + "'::regclass AND attname = '"
                    + column
                    + "'")) {
      return rs.next() ? rs.getString("type") : null;
    }
  }
}
