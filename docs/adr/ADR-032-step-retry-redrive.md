# ADR-032. Re-drive of elapsed retry backoffs (step transition `RETRY_WAIT → RUNNING`, drive-loop trigger `step.retry-due`)

- **Status:** Accepted (decision gate answered 2026-12-13; the user is the reviewer)
- **Date:** 2026-12-13
- **Task:** S16-20 (Sprint 16 — E2E, documentation and release candidate: re-drive `RETRY_WAIT` steps whose backoff elapsed)
- **Supersedes:** none. Implements the follow-up [`ADR-031`](ADR-031-step-reclaim-reconciliation.md)
  registered ("the `RETRY_WAIT` elapsed-backoff re-drive … tracked as plan task `S16-20`"), and
  wires the bounded backoff that `RetryPolicy` (`S07-10`) computes — built for exactly this
  purpose, never connected to the step path — into durable execution.
- **Superseded by:** none

## Context

`S16-04` (`ADR-031`) fixed the orphaned in-flight steps but explicitly left the other parked
state alone: **a step that failed with a retryable error parks in `RETRY_WAIT` forever, and the
run parks in `RUNNING` until a budget kills it.** The spike confirmed the gap empirically (five
poll cycles against a run with one retryably-failing step: the step stays `RETRY_WAIT`, the run
stays `RUNNING`, `processed=1` then `0` forever). Four facts make the gap structural:

- **No step-level deadline column existed.** `workflow_step_runs` had no deadline column (CREATE
  TABLE at [`V3_3_6`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_6__create_workflow_runs_and_steps.sql),
  `information_schema` probe: zero deadline-ish columns). The only `next_action_at` is the
  **run-level** `workflow_runs` column (same migration) — and it is **dead**: zero Java writers,
  zero Java readers. It could not express per-step deadlines anyway: multiple concurrent
  `RETRY_WAIT` steps retry on independent schedules.
- **No trigger existed.** The `RETRY_WAIT → RUNNING` edge is in the step transition table
  (`WorkflowStepState`, original — the edge was never missing), but nothing ever fired it: the
  readiness resolver (`DagReadinessResolver`) considers `PENDING` steps only, so a parked step is
  invisible to every drive path. The task text and the devlog named the missing column
  `next_retry_at`; no such column exists anywhere (the naming drift is recorded here, not silently
  corrected).
- **The backoff policy was built for this wiring and never connected.** `RetryPolicy` (`S07-10`)
  computes the capped, optionally-jittered exponential backoff (its `nextAttemptTime` javadoc says
  so); the Sprint-7 devlog documented the intent — "the worker stores the returned instant … and
  checks `now >= nextAttemptTime` instead of busy-looping" — but no step path ever stored or
  checked a deadline.
- **Lease semantics dominate the latency.** A parked run holds its lease until expiry:
  spike-measured **3172 ms** under tuned props (`duration-seconds=3`,
  `heartbeat-interval-seconds=1`, `recovery-interval-seconds=5`; drift 0 — the heartbeat stops
  when the step concludes, via `WorkflowWorker.executeStep`'s `finally`). Without a release,
  re-drive latency would be the lease duration (default 30 s), swallowing short backoffs.

Forces the decision must respect:

1. **Invariant 1 / [`ADR-007`](ADR-007-tenant-isolation.md)** — tenant scoping: the pass is
   scoped by `(tenantId, runId)` from the verified context; a foreign tenant's step is
   indistinguishable from a missing one.
2. **Invariant 3 / [`ADR-003`](ADR-003-at-least-once-idempotency.md)** — at-least-once +
   idempotency: a re-drive may be attempted more than once; the second attempt must be a no-op,
   and a repeated step side effect stays possible and visible — never a silently deduplicated one.
3. **Invariant 4** — state changes only through the single transition service
   (`RunStateMachineService`): conditional update + epoch fence + one `workflow_events` row in one
   transaction. The re-drive may not become a back door around the state machine.
4. **Invariant 5 / [`ADR-011`](ADR-011-workflow-run-lease.md)** — every worker write checks
   `lease_epoch`; only the current lease holder may persist progress. A stale owner is refused
   **before any write**.
5. **Invariant 2 / [`ADR-002`](ADR-002-postgresql-source-of-truth.md)** — PostgreSQL is the
   source of truth: the deadline lives in the existing tables (one new column), not in an
   in-memory scheduler that dies with the worker.
6. **Invariant 10** — time and randomness via injectable `Clock`/source: the deadline is computed
   from the injected `Clock` plus the policy's jitter seam, reproducible in tests; never
   `Instant.now()` inline.

## Decision

**Re-drive a `RETRY_WAIT` step whose backoff elapsed from the worker's drive loop — the pass that
already re-claimed the run — through the single transition service, with the deadline materialized
on the step row (`workflow_step_runs.next_action_at`, migration `V3_3_33`), and release the run
lease when a quiescent drive leaves the run non-terminal.**

The mechanism mirrors the `S16-04` reconciliation shape (`ADR-031`):

1. **Deadline write (fault path).** When a retryable fault parks the step
   (`RUNNING → RETRY_WAIT`), the single transition service computes the deadline —
   `clock.instant().plusMillis(policy.delayMillisForAttempt(failedAttempt))`, with
   `failedAttempt = MAX(attempt)` from the attempt history (new public read
   `WorkflowStepAttemptHistoryRepository.findMaxAttempt`; the step row's own `attempt` column is
   write-once and cannot be used) — and writes it **in the same conditional UPDATE** as the state
   (`WorkflowStepRunRepository.transition`, the `attempt_started_at` CASE pattern: set when
   entering `RETRY_WAIT`, cleared (`NULL`) by any transition leaving it — re-drive to `RUNNING`,
   or terminal). One transaction (invariants 3/4). The column is nullable; contract: **non-NULL
   only while `status = 'RETRY_WAIT'`**.
2. **D1 — trigger in the drive loop.** New worker pass `WorkflowWorker.reconcileDueRetries` in
   `processRun`, right after the `S16-04` `reconcileOrphanedSteps` and before
   `executeUntilQuiesced`; it fires on poll-claim and post-recovery re-claim alike — the run is
   already owned and epoch-fenced at that point. Per due step
   (`WorkflowStepRunRepository.findDueRetryWaitSteps`: `status = 'RETRY_WAIT' AND
   next_action_at IS NOT NULL AND next_action_at <= now()`, tenant-scoped through the run join,
   deterministic `step_key` order): `RunStateMachineService.reDriveRetryWaitStep` — tenant-scoped
   read (`404`), `RETRY_WAIT`-only gate (idempotent no-op otherwise), claimed-epoch fence (`409`
   **before any write**), the same conditional update (clears the deadline), `beginAttempt`
   history, and one **`step.retry-due`** event in the same transaction — then the extracted
   `runHandler` executes the step inline. Contained rejects (stale epoch → skip + log, mirroring
   `S16-04`), never fatal to the drive of the rest of the run. The cancel drain keeps precedence
   (it runs earlier in the drive; the `RETRY_WAIT → CANCELLED` edge and the expected-state guard
   make a drained step a no-op for re-drive).
   **Rejected:** a recovery-scheduler trigger (breaks its lease-only design — it re-claims but
   never drives); a dedicated poller (fencing without ownership — the `ADR-031` alternative-5
   rejection).
3. **D2 — fenced lease release on a quiescent non-terminal drive.** At the end of a successful
   quiescent drive whose run is still `RUNNING`, the worker releases the run lease via the
   existing fenced `releaseLease` (owner + epoch; precedent: the approval pause). A parked run
   becomes immediately claimable → **re-drive latency ≈ poll interval instead of the lease
   duration**. Spike-verified feasible with the existing SQL: fenced release → immediate re-claim
   succeeds (epoch 1→2); stale-epoch release is refused with `ConflictException`.
   **Rejected:** hold-to-expiry — re-drive latency would be the lease duration (default 30 s;
   spike-measured 3172 ms hold under tuned props), swallowing short backoffs.
4. **D3 — no per-step attempt cap.** A retryable fault always parks in `RETRY_WAIT`; the bound is
   the **per-run** retry budget (`S11-13`, `monitor.recordRetry()`) plus the time budgets —
   `WorkflowWorker` documents this as intentional ("a per-run budget, not a per-step one").
   `RetryPolicy.maxAttempts` stays a policy/tool-level setting; it does not cap step retries.
5. **Budget accounting.** `monitor.recordRetry()` is unchanged (it counts `RETRY_WAIT`
   transitions); the re-drive transition consumes no budget; a re-driven attempt that faults
   again consumes again. The pre-step limit check runs per attempt (honest accounting).
6. **Migration — [`V3_3_33__add_step_next_action_at.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_33__add_step_next_action_at.sql).**
   `ALTER TABLE workflow_step_runs ADD COLUMN IF NOT EXISTS next_action_at TIMESTAMPTZ` +
   `COMMENT ON COLUMN` (the `V3_3_14` shape; forward-only, [`ADR-008`](ADR-008-database-migrations.md)).
   **No new index:** per-run step cardinality is small and the existing
   `(run_id, created_at)` index (`V3_3_6`) covers the run join.
   **Rejected storage alternatives:** (a) reuse the run-level `workflow_runs.next_action_at` —
   it cannot express per-step deadlines (multiple concurrent `RETRY_WAIT` steps retry on
   independent schedules) and conflates run-level wake-up with step-level retry scheduling; it
   stays dead and untouched (forward-only; dropping it is out of scope — the drift is documented
   here, not "fixed"). (b) derive the deadline at query time from
   `workflow_step_attempt_history` (`finished_at + backoff(attempt)`) — it duplicates the
   `RetryPolicy` domain logic in SQL, the jitter is not reproducible in SQL, and the deadline
   would not be materialized (no inspection).

**Idempotency (invariant 3).** A repeat pass — or a duplicate re-claim — finds the step not in
`RETRY_WAIT` (or not due) and is a no-op: no transition, no history write, no event. A re-driven
step that crashes mid-attempt leaves a `RUNNING` orphan, which the `S16-04` reconciliation
re-queues on the next re-claim (`ADR-031`) — the two mechanisms compose without overlap.

**Fencing and liveness.** The pass fires only after a successful claim fenced this worker as
owner. A refused re-drive (stale epoch, lost race) is contained per step: it does not kill the
drive of the rest of the run, and the next re-claim retries it (at-least-once). The D2 release is
itself fenced (owner + epoch) — a concurrent owner's lease is never touched, and a release racing
a re-claim is refused with `ConflictException`.

**No contract change.** The event name is `step.retry-due` (the step-transition event convention
is `step.*` — `step.requeued`, `step.retry_wait`); `workflow_events.event_type` is unconstrained
`TEXT`, so no event-contract regeneration. No new properties (the existing
`agentflow.worker.retry.*` backoff parameters + the lease/poll properties), no new metric
(observable via `workflow_events` + the existing logs; invariant 9 forbids id labels), no new
module edge — everything lives inside `workflowexecution` plus the existing `config` bean. The
migration is the only schema change.

## Alternatives considered

1. **Drive-loop trigger — `reconcileDueRetries` in `processRun` (chosen, D1).** Pro: the run is
   already owned + epoch-fenced at that point; the same shape as the `S16-04` reconciliation
   (contained rejects, idempotent no-op); fires on poll-claim and post-recovery re-claim alike;
   no new component. Con: a due retry waits for the next claim of the run — bounded by the poll
   interval plus the D2 release (latency ≈ poll interval, not lease duration).
2. **A recovery-scheduler trigger.** Con: the recovery scheduler is lease-only by design (it
   re-claims, never drives — `ADR-011`, `ADR-031`); making it re-drive steps would break that
   separation and duplicate the drive path. Rejected.
3. **A dedicated poller scanning for due deadlines.** Con: without the run-lease context a poller
   cannot distinguish an abandoned step from a live holder's step — fencing without ownership —
   and it would race the owner's drive. The same rejection `ADR-031` alternative 5 records for an
   orphan sweeper. Rejected.
4. **Hold the lease until expiry (no D2 release).** Con: re-drive latency would be the lease
   duration (default 30 s; spike-measured 3172 ms hold under tuned props), swallowing short
   backoffs — a 1 s backoff would wait ~30 s. Rejected.
5. **Reuse the run-level `workflow_runs.next_action_at`.** Con: cannot express per-step deadlines
   (multiple concurrent `RETRY_WAIT` steps retry on independent schedules); conflates run-level
   wake-up with step-level retry scheduling. Rejected.
6. **Derive the deadline at query time from the attempt history.** Con: duplicates the
   `RetryPolicy` domain logic in SQL; the jitter is not reproducible in SQL; the deadline would
   not be materialized (no inspection). Rejected.
7. **A per-step attempt cap (`RetryPolicy.isRetryAllowed`).** Con: changes the confirmed
   semantics — the bound is the per-run retry budget + time budgets, documented as intentional in
   `WorkflowWorker`; a per-step cap would need its own budget story. Rejected (D3 — out of
   scope).

## Consequences

- **Positive:**
  - A run whose step failed with a retryable error **completes after the backoff**: the step is
    re-driven when its deadline elapsed, the handler runs inline, the run reaches `SUCCEEDED` (or
    a genuine fault) — the run no longer parks in `RUNNING` forever.
  - Re-drive latency ≈ poll interval under D2 (not the lease duration): a parked run is
    immediately claimable after a quiescent drive.
  - Fencing is preserved (invariant 5): the re-drive write is fenced on the claimed epoch; a
    stale owner is refused with `409` **before any write**, contained per step (skip + log,
    retried at the next re-claim).
  - Idempotent and tenant-scoped (invariants 3, 1): duplicate re-claims and repeat passes are
    no-ops; a foreign tenant's step is a `404` indistinguishable from missing.
  - The two reconciliation mechanisms compose: a crash between the re-drive transition and
    handler completion leaves a `RUNNING` orphan that the `S16-04` pass re-queues on re-claim
    (`ADR-031`).
  - One migration (one nullable column, no index), no new properties, no new metric, no
    OpenAPI/event-contract change, no new module edge.
- **Negative / operational:**
  - **At-least-once, never exactly-once (invariant 3 / invariant 6, `ADR-003`):** a re-driven
    step whose side effect already ran **may execute twice** after a crash (the first attempt's
    outcome was ambiguous). The attempt history (`workflow_step_attempt_history`) plus the
    `step.retry-due` event make the repeat visible; tools with side effects must remain
    idempotent or accept the duplicate (the existing tool-contract rule).
  - The re-drive pass adds one due-step read per re-claimed run (bounded by the run's step count)
    and one conditional update + event per due step. Negligible against the drive it precedes.
    There is no index on `next_action_at` — per-run step cardinality is small and the
    `(run_id, created_at)` index covers the join.
  - Under D2 a parked run is claimable by any worker on the next poll, so the re-drive may happen
    on a different worker than the one that parked the step. That is fine by construction (the
    deadline is durable, the transition is fenced), but the attempt history's `worker_instance`
    can change across a retry.
  - The run-level `workflow_runs.next_action_at` column stays **dead** (zero writers/readers):
    documented drift, not "fixed" — dropping it is out of scope (forward-only, `ADR-008`).
- **Honest limits:**
  - **No live-stack verification seam exists** (spike M5): the `FakeModelProvider`
    timeout/rate-limit/server-error fixtures are test-source only (not on the boot artifact's
    classpath), `ticket_lookup`'s transient flap is absorbed by the adapter (the step succeeds),
    `calculator` is deterministic, and `scripts/e2e-recovery.sh` is a crash seam, not a
    retryable fault. Acceptance is proved at the **unit + integration-test tiers only** —
    recorded honestly, not papered over.
- **Follow-ups:**
  - None registered beyond this task; an eventual drop of the dead run-level column (if ever)
    would be a future migration decision, not part of `S16-20`.

## When the re-drive fires

| Situation | Step state at re-claim | Result |
|---|---|---|
| Retryable fault, backoff elapsed, worker re-claims | `RETRY_WAIT` (due) | Re-driven to `RUNNING` through the transition service; deadline cleared; `beginAttempt` history; `step.retry-due` event; handler runs inline |
| Backoff not yet elapsed | `RETRY_WAIT` (not due) | Untouched — stays parked; a later poll (or the D2-released claim) re-drives it when due |
| Duplicate re-drive / repeat pass | `RETRY_WAIT` | No-op (idempotent — the expected-state guard matches no row) |
| Step drained by a cancel racing the re-drive | `CANCELLED` | Never re-driven — the cancel drain keeps precedence; the expected-state guard makes a repeat a no-op |
| Stale owner attempts to re-drive | `RETRY_WAIT` | `409` refused **before any write** (epoch fence, invariant 5); contained (skip + log), retried at the next re-claim |
| Foreign tenant's step | any | `404` indistinguishable from missing (invariant 1) |
| Crash between the re-drive transition and handler completion | `RUNNING` | The `S16-04` reconciliation re-queues the orphan on the next re-claim (`ADR-031`) |

## Related

- [`ADR-031`](ADR-031-step-reclaim-reconciliation.md) (the `S16-04` re-claim reconciliation this
  composes with; registered this follow-up), [`ADR-011`](ADR-011-workflow-run-lease.md) (the lease
  + epoch fence the re-drive and the D2 release ride on), [`ADR-003`](ADR-003-at-least-once-idempotency.md)
  (at-least-once + idempotency, never exactly-once), [`ADR-007`](ADR-007-tenant-isolation.md)
  (tenant scope flows through the run), [`ADR-002`](ADR-002-postgresql-source-of-truth.md) (the
  deadline lives in PostgreSQL), [`ADR-008`](ADR-008-database-migrations.md) (forward-only
  migration), [`ADR-023`](ADR-023-service-identity-worker-actor.md) (the worker actor recorded on
  the `step.retry-due` event).
- [`step-state-machine.md`](../architecture/step-state-machine.md) — the machine whose
  `RETRY_WAIT → RUNNING` edge this implements (transition 5, event `step.retry-due`).
- [`durable-execution.md`](../architecture/durable-execution.md) — §7 (retryability): the deadline
  write/clear contract and the re-drive paragraph.
- [`docs/runbooks/workflow-recovery.md`](../runbooks/workflow-recovery.md) — the operator runbook
  for a run stuck in `RUNNING`.
- Migrations [`V3_3_6__create_workflow_runs_and_steps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_6__create_workflow_runs_and_steps.sql)
  (step rows, the `(run_id, created_at)` index, the dead run-level `next_action_at`),
  [`V3_3_14__add_step_attempt_timestamps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_14__add_step_attempt_timestamps.sql)
  (the CASE-pattern precedent), [`V3_3_16__create_step_attempt_history.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_16__create_step_attempt_history.sql)
  (the attempt history — the backoff input), [`V3_3_33__add_step_next_action_at.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_33__add_step_next_action_at.sql)
  (the step-level deadline column).
- Code: `WorkflowWorker.reconcileDueRetries` (the pass), `WorkflowWorker.runHandler` (the
  extracted handler execution), `RunStateMachineService.reDriveRetryWaitStep` (the
  single-transaction re-drive), `WorkflowStepRunRepository.findDueRetryWaitSteps` / `transition`
  (the due read + the deadline write/clear), `WorkflowStepAttemptHistoryRepository.findMaxAttempt`
  (the backoff input), `RetryPolicy` (`S07-10`; `delayMillisForAttempt`),
  `WorkflowWorkerConfiguration` (the `RetryPolicy` bean).
