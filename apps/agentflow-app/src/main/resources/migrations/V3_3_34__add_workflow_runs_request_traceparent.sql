-- S16-21 · workflow_runs.request_traceparent · owner: workflowexecution
--
-- Persists the W3C trace-context of the creating create-run request so the worker leg of the run
-- can rejoin the SAME trace (S16-21 single-trace continuity): the worker restores this value as
-- the parent of its step spans (WorkflowWorker#executeStep), so a run yields ONE continuous trace
-- — the API/outbox spans and the worker step/tool spans under a single trace id — instead of the
-- S16-06 (D5) attribute-linked model that only correlated the two legs by correlation_id.
--
-- Contract: the column stores the EFFECTIVE traceparent computed at create time — the incoming
-- traceparent header when it carries one, else the fold-in of the active server span's
-- traceparent (D2) — verbatim: no validation or normalization at the API boundary. A malformed
-- value is stored as-is; the worker's defensive parse (MessagingTracing.parentContext) makes it
-- inert (root-span fallback). NULL for legacy rows and creates without any trace context: the
-- worker then falls back to a root step span (the pre-S16-21 behaviour).
--
-- W3C trace-context correlation metadata of the creating request — correlation only, never a
-- secret (the outbox headers convention): a traceparent is a trace label, never an authorization
-- input (invariant 1).
--
-- No index is added on purpose: the column is read only by the primary-key-scoped run lookups
-- (findRun), never queried by value.
--
-- IF NOT EXISTS keeps Testcontainers rebuilds and the controlled apply step quiet (database-migrations.md,
-- rule 5). Forward-only (ADR-008).
ALTER TABLE workflow_runs
    ADD COLUMN IF NOT EXISTS request_traceparent TEXT;

COMMENT ON COLUMN workflow_runs.request_traceparent IS
    'S16-21 · workflowexecution · W3C trace-context correlation metadata of the creating create-run request (the effective traceparent: the incoming header, else the folded-in active server span), stored verbatim and restored by the worker as the parent of its step spans so one run yields ONE trace; NULL for legacy rows and creates without a trace context (root-span fallback). Correlation only, never a secret.';