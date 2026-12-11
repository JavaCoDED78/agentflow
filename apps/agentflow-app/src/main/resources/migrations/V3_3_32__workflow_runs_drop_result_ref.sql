-- S16-02 · workflow_runs · owner: workflowexecution
--
-- Drops the legacy `workflow_runs.result_ref` column: no write path ever populated it.
--
-- History (reconstructed from the applied migrations — none of them is edited, rule 1):
--   * V3_3_6 (S05-08) created the column as the planned object-storage (Garage) reference
--     for the run's final result, mirroring `input_ref` ("the big inputs and the final
--     result live in Garage, and only the small reference stays in this row").
--   * V3_3_13 (S07-02) mentions it only in prose (the lease-vs-business-state separation).
--   * V3_3_15 (S07-07) introduced the per-step checkpoint (`workflow_step_runs.output_inline`
--     / `output_schema_version`, with `output_ref` for the large-payload path). The checkpoint
--     became the result path; the run-level `result_ref` was never wired up.
-- A repository grep confirms the column has no remaining consumer: no Java, integration test,
-- contract, event schema or script references `result_ref` / `resultRef`. The run result read
-- (`GET /api/v1/runs/{runId}/result`, S16-02 WS3) answers from the FINALIZE step's redacted
-- checkpoint through the tenant-scoped checkpoint read — one source of truth.
--
-- This is the contract step of the expand/contract rule (database-migrations.md, rule 2): the
-- new shape (the step checkpoint) has been the live result path since S07-07 and no consumer of
-- the old column exists, so the single DROP is the contract migration. `IF EXISTS` guards the
-- destructive operation so the migration stays idempotent (rule 5). Forward-only (ADR-008).
--
-- The table comment from V3_3_6 still advertised the dropped ref, so it is restated here with
-- the current shape — a forward fix (rule 3), never an edit of the applied file: the run keeps
-- `input_ref` as its only externalized payload reference; the final result is the FINALIZE step
-- checkpoint (S07-07), not a run column.
ALTER TABLE workflow_runs
    DROP COLUMN IF EXISTS result_ref;

COMMENT ON TABLE workflow_runs IS
    'S05-08 · workflow_runs · owner: workflowexecution · one workflow execution per pinned version; unique (tenant_id, idempotency_key); state set only through the state machine; the externalized input payload ref is input_ref; the final result is the FINALIZE step checkpoint (S07-07), not a run column.';