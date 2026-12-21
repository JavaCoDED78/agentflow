# ADR-033. Single-trace continuity across the worker boundary (persist the run's request traceparent; the worker step span rejoins the run-create trace)

- **Status:** Accepted (decision gate answered 2026-12-21; the user is the reviewer)
- **Date:** 2026-12-14
- **Task:** S16-21 (Sprint 16 — E2E, documentation and release candidate: true single-trace
  continuity across the worker boundary)
- **Supersedes:** none — no ADR is replaced. This record supersedes the *interim model* that
  S16-06 decision D5 registered as a follow-up (attribute-linked worker leg: a root span per
  handler invocation, cross-leg link via `correlation_id`), and closes the follow-up registered
  from spike G4.
- **Superseded by:** none

## Context

The S16-06 tracing walkthrough
([`tracing-walkthrough.md`](../observability/tracing-walkthrough.md)) documented the trace
surface of a run journey honestly: the API/producer leg and the worker leg were linked **only by
`correlation_id`** — not one continuous trace. Three structural facts made the gap what it was:

- **The run row never carried the request trace context.** `RunService.createAndPin` threaded the
  incoming `traceparent` header (accepted since S06-12) **only into the run-requested outbox
  event headers** (`CorrelationHeaders.of(runId, null, traceparent)`, the S06-12 design);
  `WorkflowRunRepository.create` had no parameter for it; `workflow_runs` had no such column.
  The outbox event carried the context; the durable run row did not.
- **The worker had no restoration seam.** The worker drives runs by **DB polling**
  (`findClaimableRuns` → `claim`) — there is no in-app Kafka consumer for the run topics (spike
  G3; the `kafka-topics.md` consumer-group table divergence is the open follow-up `S16-26`).
  With no event delivery on the worker leg there was nothing to restore a parent from, so
  `WorkflowWorker.startStepSpan` hardcoded `Context.root()`: one **root** span per handler
  invocation (S16-06 decision D5 — attribute-linked continuity, "no schema migration").
- **The acceptance demands one trace.** `S16-21` requires: a run's trace contains the API,
  outbox and worker spans **under one trace ID** (the task text: "под одним trace ID"), and the
  E2E gate (`scripts/e2e-trace.sh` phase 5) finds the worker spans **inside the run-create
  trace**. Attribute linking cannot satisfy either clause — links and attribute correlations
  are not one trace.

The restoration machinery already existed and was proven elsewhere: `MessagingTracing.parentContext`
(W3C parse; null/blank/malformed → `Context.root()` — an honest documented fallback) and
`MessagingTracing.currentTraceparent()` (write-side fold-in) are messaging's public application
API; `OutboxService.threadTraceContext` establishes "the caller's own traceparent always wins";
the ingestion leg is the fully-linked precedent (producers pass `traceparent = null`, the
write-time server span is folded in at enqueue, the consumers restore it —
`DocumentIndexingWorker` / `KafkaMessageDeliverer`).

Forces the decision had to respect:

1. **Invariant 2 / [`ADR-002`](ADR-002-postgresql-source-of-truth.md)** — PostgreSQL is the
   source of truth. Whatever carries the continuity anchor must survive a worker restart; a
   context that lives only in a Kafka delivery does not.
2. **Invariants 3 and 5 / [`ADR-003`](ADR-003-at-least-once-idempotency.md),
   [`ADR-011`](ADR-011-workflow-run-lease.md)** — at-least-once + fencing. The run's truth is the
   DB claim + `lease_epoch` fence regardless of how trace context arrives; a transport change may
   not become a back door around that.
3. **Invariant 8 / [`ADR-020`](ADR-020-shared-redaction-in-common.md)** — the traceparent is
   correlation metadata, never a secret (the same classification the outbox headers carry,
   [`V3_3_8`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_8__create_outbox_events.sql):
   "correlation only, never a secret"). A W3C traceparent is a version-traceid-spanid-flags
   label with no payload.
4. **Invariant 9** — no `runId`/`traceId` in metric labels; the anchor is a column + a span
   parent, never a label.
5. **The documented drive model** — the worker's DB-polling drive is the architecture of record
   (the `kafka-topics.md` divergence stays open as `S16-26`, P2). An answer that silently
   converts it to event-driven pickup is a larger architectural change than the gap requires.
6. **Module edges** — `workflowexecution → messaging` is already an allowed edge
   (`ArchitectureBoundaryTest`); the decision must not need a new one.

## Decision

**Persist the effective request traceparent with the run — `workflow_runs.request_traceparent`
(migration [`V3_3_34`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_34__add_workflow_runs_request_traceparent.sql)) — and
restore it as the parent of the worker's step spans, so ONE run yields ONE continuous trace from
`POST /api/v1/runs` to the worker step/tool spans. The DB-polling drive model is unchanged.**

The mechanism, in four parts (all inside `workflowexecution` + the existing messaging public API):

1. **Migration — `V3_3_34`.** `ALTER TABLE workflow_runs ADD COLUMN IF NOT EXISTS request_traceparent
   TEXT` + `COMMENT ON COLUMN` attributed to S16-21/`workflowexecution`, stating the classification
   ("W3C trace-context correlation metadata of the creating request — correlation only, never a
   secret", mirroring `V3_3_8`). Forward-only
   ([`ADR-008`](ADR-008-database-migrations.md)). **No index on purpose:** the column is read only
   by primary-key-scoped run lookups, never queried by value. Nullable; the contract: **NULL for
   legacy rows and for creates without any trace context** → the worker falls back to a root step
   span (the pre-S16-21 behaviour — honest, documented, never presented as a defect).
2. **Write path — D2 fold-in.** `RunService.createAndPin` computes the **effective** traceparent:
   the incoming `traceparent` header when it is present and non-blank, **else the fold-in of the
   active server span's traceparent** (`MessagingTracing.currentTraceparent()`) — mirroring
   `OutboxService.threadTraceContext` ("the caller's own traceparent always wins") and the
   ingestion precedent, so the run row and the run-requested event carry the **same** effective
   value. Consequence (D2): **every run has a continuity anchor** — the worker leg joins the
   server's run-create trace even for a client that sends no header (curl). A malformed header is
   stored **as-is**: no new validation surface at the API boundary (consistent with the S06-12
   event threading); the defensive parse at read makes such a value inert.
3. **Read path.** `RunView` gains a sixth component `requestTraceparent` (nullable) plus a 5-arg
   convenience constructor delegating `null` — the existing constructor call sites stay untouched.
   `WorkflowRunRepository.findRun` adds the column to its SELECT: **no extra query per poll** (the
   run row is already loaded by the worker). `RunDto` stays built field-by-field — the traceparent
   **never reaches the API**.
4. **Restoration — the single change point.** `WorkflowWorker.processRun` threads the loaded
   run's `requestTraceparent` down through `runHandler` to `startStepSpan`:
   `.setParent(MessagingTracing.parentContext(requestTraceparent))` replaces
   `.setParent(Context.root())`. `parentContext` maps null/blank/malformed input to
   `Context.root()` — the legacy/no-context fallback **is** the previous D5 behaviour. Both step
   paths (the executeStep poll path and the `S16-20` re-drive path) share `runHandler`, so one
   wiring covers poll-claim, re-drive and recovery re-claim alike. Span **names and attributes are
   unchanged** (`WorkflowWorker#executeStep`, `agentflow.step.type`/`status`, `correlation_id`;
   `BoundedToolExecutor#execute` auto-parents under the step span) — the closed vocabulary,
   `TelemetryCatalogue` and `TelemetryPrivacyTest` need no edit.

**No new module edge** (`workflowexecution → messaging` already allowed; `MessagingTracing` is the
same public API the consumers use), **no** new properties, **no** new metric/label (invariant 9),
**no** OpenAPI or event-contract change (the `traceparent` request header exists since S06-12; the
outbox envelope is unchanged), **no** transition-table change, **no** Kafka consumer. The
migration is the only schema change.

**D2 — fold-in, not persist-NULL (sub-decision, confirmed at the 2026-12-14 gate).** When the
client sends no `traceparent` header, the run row stores the active server span's traceparent
rather than NULL. The persist-NULL alternative was rejected: it would give continuity only to runs
whose client happened to send a header, while the fold-in costs nothing and gives **every** run an
anchor.

## Alternatives considered

1. **Option A — persist the request traceparent with the run, restore at step-span start
   (chosen).** Pro: keeps the documented DB-polling drive model; no new consumer infrastructure;
   no new module edge; one change point (`startStepSpan`); uniform across poll/re-drive/recovery;
   the anchor is durable (invariant 2) and rides the run row the worker already loads (zero extra
   query). Con: one migration; the worker leg joins the trace with **later timestamps** (poll
   pickup ~3-4 s + OTLP export lag) — one trace ID, not one instant.
2. **Option B — consume `run-requested` via Kafka.** The worker becomes a real consumer
   (the `DocumentIndexingWorker` precedent) and restores the traceparent from the event headers.
   **Rejected:** it turns the documented DB-polling drive model into an event-driven one
   (consumer group, inbox dedup, ordering, role gating) — a materially larger architecture change
   whose only benefit over Option A is pickup latency, which is not a requirement of this task.
   And the DB claim + `lease_epoch` fence remains the truth regardless (invariants 2/5): Kafka
   would carry **context, not truth**. Worth revisiting only if event-driven pickup latency ever
   becomes a requirement.
3. **Option C — OTel span links from the worker span to the API span.** **Rejected:** fails the
   acceptance ("под одним trace ID") — span links do not make two traces one; the legs would
   remain separate traces correlated by a link, which is what `correlation_id` already provides.
4. **Persist NULL when the client sends no header (the D2 sub-alternative).** **Rejected:**
   continuity only for runs with a client-supplied traceparent; the fold-in gives every run an
   anchor at zero cost.
5. **A dedicated `findRequestTraceparent` read instead of extending `RunView`.** **Rejected:**
   one extra primary-key query per run per poll cycle for zero benefit — the run row is already
   loaded at the point the traceparent is needed.

## Consequences

- **Positive:**
  - **One continuous trace per run:** the API/outbox spans and the worker step/tool spans under a
    single trace ID — the `S16-21` acceptance; the D5 attribute-linking limitation is closed.
  - **Every run has a continuity anchor** (D2 fold-in) — the worker leg joins the run-create
    trace even for a non-exporting (curl) client.
  - **Legacy rows are honest:** runs created before the migration carry NULL
    `request_traceparent` → the worker emits the root step span (the pre-S16-21 behaviour). The
    `correlation_id` tag search remains the discovery path for those runs; stated, never
    presented as a defect.
  - The drive model, the module graph, the span vocabulary, the metric surface and the API/event
    contracts are all unchanged: one nullable column, one write path, one read path, one
    restoration point.
  - The traceparent is correlation metadata, never a secret (the `V3_3_8` classification); it is
    never a metric label (invariant 9) and never reaches the API (`RunDto` is field-by-field).
- **Negative / operational:**
  - One migration (`V3_3_34`, nullable column, no index). Forward-only; the `MigrationsTest`
    version pin and column guard extend with it.
  - A malformed client `traceparent` is stored as-is (no new validation surface, consistent with
    S06-12) and is inert at read (`MessagingTracing.parentContext` → root fallback).
  - The worker leg joins the run-create trace with later timestamps (poll pickup ~3-4 s + export
    lag): one trace ID, not one instant. Tempo renders the joined trace; no promise is made about
    trace duration.
  - The run row gains one TEXT column written at create and read by the worker — negligible
    against the run lifecycle it rides.
- **Honest limits:**
  - **No exactly-once implication** (invariant 3): a re-driven step whose side effect already ran
    may execute twice after a crash; the joined trace **shows** the repeat (two step spans under
    one trace), it does not prevent it.
  - Acceptance clause 2 is an E2E criterion: `scripts/e2e-trace.sh` phase 5 was rewritten to the
    in-trace assertion (worker spans found INSIDE the run-create trace by trace ID); the live
    green run against the stack is the separate, orchestrator-owned verification phase.
    Verified experimentally (S16-21): the live run landed green — `scripts/e2e-trace.sh` exit 0,
    phase 5 found the worker step/tool spans inside the run-create trace (devlog §S16-21 in
    `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`); the seven
    `WorkflowWorkerTraceContinuityIT` scenarios prove the same on real PostgreSQL.
- **Follow-ups:**
  - Flip this ADR's status to `Accepted` after the user's review (the orchestration rule; the
    `ADR-032` precedent) — the register row in [`README.md`](README.md) follows the same flip.
  - `S16-26` (`kafka-topics.md` consumer-group table vs DB-polling code) — Option A deliberately
    does not change the drive model. Corrected (2026-12, S16-12): the original "stays open" note
    is stale — `S16-26` landed; the consumer-groups table now matches the code (the
    `agentflow.workflow-worker` row: "no in-app consumer — the run journey is DB-polling driven"
    in `docs/architecture/kafka-topics.md`; devlog §S16-26).
  - `S16-22` (persistence spans), `S16-23` (scheduler span noise), `S16-24` (`Idempotency-Key` 400)
    and `S16-25` (failure-log identifiers) stayed separate follow-ups — not absorbed here.
    Corrected (2026-12, S16-12): all four have since landed, so the "stay separate follow-ups"
    pending reading is stale — evidence: `docs/observability/standards.md` (the S16-22 JDBC-span
    decision record, the S16-23 scheduler-suppression record, the S16-25 message-body-ids
    sentence) and devlog §§S16-22/S16-23/S16-24/S16-25 in
    `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`.

## Related

- [`ADR-032`](ADR-032-step-retry-redrive.md) — the `S16-20` re-drive: its `runHandler` extraction
  is why one restoration wiring covers both step paths; [`ADR-031`](ADR-031-step-reclaim-reconciliation.md)
  and [`ADR-011`](ADR-011-workflow-run-lease.md) — the claim/fence model that stays the truth
  while the transport of context changes; [`ADR-002`](ADR-002-postgresql-source-of-truth.md) —
  the anchor lives in PostgreSQL; [`ADR-008`](ADR-008-database-migrations.md) — forward-only
  migration; [`ADR-003`](ADR-003-at-least-once-idempotency.md) — the trace shows, never promises,
  at-least-once.
- [`tracing-walkthrough.md`](../observability/tracing-walkthrough.md) — §4 (the worker row), §6
  item 5 (the restoration mechanism) and §8 (the follow-up table) describe the single-trace model
  as the current state.
- [`durable-execution.md`](../architecture/durable-execution.md) — the durable-execution guide the
  run row belongs to.
- Plan of record:
  [`2026-12-14-s16-21-single-trace-continuity.md`](../superpowers/plans/2026-12-14-s16-21-single-trace-continuity.md);
  spike report:
  [`2026-12-14-s16-06-spike-report.md`](../superpowers/plans/2026-12-14-s16-06-spike-report.md)
  (§3 legs, §5 G3/G4, §7 propagation).
- Migrations: [`V3_3_6__create_workflow_runs_and_steps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_6__create_workflow_runs_and_steps.sql)
  (the `workflow_runs` table), [`V3_3_8__create_outbox_events.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_8__create_outbox_events.sql)
  (the "correlation only, never a secret" classification), [`V3_3_34__add_workflow_runs_request_traceparent.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_34__add_workflow_runs_request_traceparent.sql)
  (the new column).
- Code: `RunService.createAndPin` (the effective-traceparent computation + D2 fold-in),
  `WorkflowRunRepository.create` / `findRun` (the write + read), `RunView` (the sixth component),
  `WorkflowWorker.startStepSpan` (the restoration point), `MessagingTracing.parentContext` /
  `currentTraceparent` (the parse + fold-in), `OutboxService.threadTraceContext` (the
  write-time fold-in precedent), `DocumentIndexingWorker` / `KafkaMessageDeliverer` (the
  consumer-side restore precedent).