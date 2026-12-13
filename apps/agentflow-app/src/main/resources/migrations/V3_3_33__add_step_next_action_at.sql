-- S16-20 · workflow_step_runs.next_action_at · owner: workflowexecution
--
-- Backs the bounded retry backoff of S16-20: when a step's attempt fails with a retryable fault
-- the worker parks the step in RETRY_WAIT and records here the instant its backoff elapsed — the
-- deadline of the next attempt, computed from the attempt history's MAX(attempt) and the injected
-- clock + retry policy (exponential backoff with jitter, S07-10). On a re-claim the worker
-- re-drives exactly the steps whose deadline elapsed (next_action_at <= now()), so a run whose
-- step failed with a retryable error finishes after the backoff expires instead of waiting for an
-- external trigger.
--
-- Contract: the column is non-NULL only while the step is in RETRY_WAIT. It is SET on the faulting
-- transition into RETRY_WAIT and cleared to NULL by any transition leaving RETRY_WAIT (the re-drive
-- to RUNNING or a terminal outcome) — both in the same conditional UPDATE that changes the status
-- (invariants 3/4). Nullable so it carries no meaning for a step that is not waiting for a retry.
--
-- No index is added on purpose: the per-run step cardinality is small (a run's steps are
-- materialized from its pinned graph), and the existing (run_id, created_at) index covers the
-- due-steps join.
--
-- IF NOT EXISTS keeps Testcontainers rebuilds and the controlled apply step quiet (database-migrations.md,
-- rule 5). Forward-only (ADR-008).
ALTER TABLE workflow_step_runs
    ADD COLUMN IF NOT EXISTS next_action_at TIMESTAMPTZ;

COMMENT ON COLUMN workflow_step_runs.next_action_at IS
    'S16-20 · workflowexecution · the retry backoff deadline: set when a retryable fault parks the step in RETRY_WAIT (the instant the next attempt may start, from the attempt history and the retry policy), cleared to NULL when the step leaves RETRY_WAIT (re-driven to RUNNING or a terminal outcome); non-NULL only while the step waits for a retry. Enables re-driving due retries on re-claim (invariant 3 / at-least-once).';