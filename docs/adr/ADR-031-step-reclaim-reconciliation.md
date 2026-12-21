# ADR-031. Re-claim reconciliation of orphaned in-flight steps (step transitions `RUNNING → PENDING` / `READY → PENDING`)

- **Status:** Accepted
- **Date:** 2026-12-13
- **Task:** S16-04 (Sprint 16 — E2E, documentation and release candidate: prove crash recovery end-to-end)
- **Supersedes:** none. Implements the re-claim that [`ADR-011`](ADR-011-workflow-run-lease.md)
  already promises at the run level ("a dead owner is reclaimed, never waited on forever") and that
  [`step-state-machine.md`](../architecture/step-state-machine.md) already anticipates at the step
  level ("the attempt is re-claimed, never assumed to have failed").
- **Superseded by:** none

## Context

`S16-04` (prove crash recovery end-to-end) exposed a real gap, confirmed empirically by a spike and
at code level: **a worker that dies mid-step orphans its step forever, and the run hangs in
`RUNNING`.** The lease model (`ADR-011`) re-claims the *run* — the recovery scan finds the expired
lease, a new worker claims it and drives it — but the *steps* the dead worker left in flight are
never re-driven:

- `DagReadinessResolver.resolve()` only ever considers `PENDING` steps. A step left `RUNNING`
  (owner died mid-attempt) or `READY` (owner died between the `PENDING → READY` commit and the
  `READY → RUNNING` commit) is invisible to the resolver, so the re-claiming worker drives
  nothing and the run never reaches a terminal state.
- `attempt_started_at` (the crash-window marker, `V3_3_14`) is write-only: no reader uses it to
  re-claim.
- The step transition table has **no edge back to `PENDING`** (`WorkflowStepState`): the only ways
  out of `RUNNING` are `SUCCEEDED`, `RETRY_WAIT`, `WAITING_FOR_APPROVAL`, `FAILED`, `CANCELLED`.
  There is no `RUNNING → RUNNING` either.
- The `RETRY_WAIT` re-drive path is itself unimplemented (nothing re-drives an elapsed backoff),
  so the fix must not depend on it.

The acceptance of `S16-04` requires that steps in flight at the crash have their attempts visible
in history, that the run **completes or fails cleanly**, and that the old owner's writes are
rejected. With orphaned steps hanging, the run neither completes nor fails cleanly — a
survival-only fix (the run is re-claimed, invariants 2/5 hold) cannot pass.

Forces the decision must respect:

1. **Invariant 4** — state changes only through the single transition service
   (`RunStateMachineService`): conditional update + optimistic epoch fence + one `workflow_events`
   row in one transaction. The reconciliation may not become a back door around the state machine.
2. **Invariant 5 / `ADR-011`** — every worker write checks `lease_epoch`; only the current lease
   holder may persist progress. A stale owner must be refused, and the reconciliation may never
   touch a step actively owned by a live holder.
3. **Invariant 3 / `ADR-003`** — at-least-once + idempotency: a re-claim may happen more than
   once; re-queuing must be a no-op the second time, and a repeated step side effect stays
   possible and visible.
4. **Invariant 6** — an external call is not exactly-once: a crashed attempt's outcome is
   ambiguous. The history must show that fact, never a fabricated success.
5. **Invariant 1 / `ADR-007`** — tenant scoping: the pass is scoped by `(tenantId, runId)` from
   the verified context; a foreign tenant's step is indistinguishable from a missing one.
6. **Invariant 2 / `ADR-002`** — PostgreSQL is the source of truth: the reconciliation state lives
   in the existing tables; no new store, no new column, no migration.

## Decision

**Add exactly two guarded edges to the step transition table — `RUNNING → PENDING` and
`READY → PENDING` — used solely by a re-claim reconciliation pass that re-queues genuinely
orphaned in-flight steps, and run that pass from the worker that re-claims a run, before driving
it.**

The pass (`WorkflowWorker.reconcileOrphanedSteps`, invoked from `processRun` right after the claim
and materialization, before `executeUntilQuiesced`):

1. **Detect.** For the re-claimed run's steps (`(tenantId, runId)`-scoped read), a step that is
   `RUNNING` or `READY` is an orphan of the dead owner: the claim fenced this worker as the run's
   owner (`ADR-011`), a live holder's steps are concluded by its own drive and keep the lease from
   expiring, and a `RUNNING` step always carries its crash-window marker (the entry transition
   sets `attempt_started_at`), so the state check is the equivalent of "in flight with the marker
   set". Every other state — `PENDING`, terminal, `WAITING_FOR_APPROVAL`, `RETRY_WAIT` — is owned
   by the state machine, not by a dead worker, and is left untouched.
2. **Re-queue.** The orphan moves back to `PENDING` through the single transition service
   (`RunStateMachineService.reconcileOrphanedStep`): the same conditional update every other
   transition uses (invariant 4), fenced on the re-claiming owner's claimed `lease_epoch`
   (invariant 5 — a stale owner is refused with `409` **before any write**), and the same
   transaction appends one `workflow_events` row (`step.requeued`, prior → new, actor). The
   conditional update also clears `attempt_started_at`, so the marker does not survive the re-queue.
3. **Conclude the killed attempt.** For a `RUNNING` orphan, the open attempt-history row
   (`workflow_step_attempt_history`, `S07-14`) is concluded in the same transaction with outcome
   `INCOMPLETE` (`AttemptRecord.OUTCOME_INCOMPLETE`): the attempt is visible-but-unfinished,
   never a fabricated success (invariant 6). A `READY` orphan never started an attempt, so no
   history row is touched. A history conflict maps to `409` and the whole transaction rolls back —
   no re-queue without a concluded attempt.
4. **Re-drive normally.** Back in `PENDING`, the resolver re-judges the step like any other and
   the run completes (or fails on a genuine fault). The fix never depends on the `RETRY_WAIT`
   path.

**Idempotency (invariant 3).** A repeat pass — or a duplicate re-claim — finds the step `PENDING`
and is a no-op: no transition, no history write, no event. Reconciliation never opens a new
attempt; the re-drive begins it through the normal `READY → RUNNING` path.

**Fencing and liveness.** The pass fires only on re-drive, i.e. only after a successful claim
fenced this worker as owner. A step actively owned by a live lease holder is never reconciled:
its owner holds the lease (heartbeats keep `lease_until` in the future), so no other worker can
claim the run; and if a partitioned-but-alive old owner wakes up, its writes (step transitions,
checkpoints, heartbeats) all fail the epoch fence (`ADR-011`). A refused re-queue (stale epoch,
lost race) is contained per step: it does not kill the drive of the rest of the run, and the next
re-claim retries it (at-least-once).

**No schema change.** `workflow_events.event_type` is unconstrained `TEXT` (`V3_3_7`), the attempt
history has no `outcome` CHECK (`V3_3_16`), and `attempt_started_at` already exists (`V3_3_14`):
the transition-table change is code-only, forward-only-migration-safe, and needs no new column.

## Alternatives considered

1. **Re-claim reconciliation edges `RUNNING → PENDING` / `READY → PENDING` (chosen).** Pro: the
   orphan re-enters the one path the resolver already drives; the state machine stays the single
   gate (invariant 4); fencing, idempotency and tenant scoping reuse the existing primitives; no
   migration. Con: the transition table grows two edges — pinned by the exhaustive pair-check in
   `WorkflowStateMachineTest`, so any future edge change must update it deliberately.
2. **A dedicated `RECONCILING` step state.** Pro: the orphan is explicitly named. Con: a new state
   means new edges in every direction, a state-vocabulary migration of the docs and the enum, and
   the resolver would still have to treat it as re-drivable — the same outcome as `PENDING` with a
   larger blast radius. Rejected.
3. **Re-drive `RUNNING` steps in place (resolver accepts `RUNNING`).** Pro: no table change. Con:
   it bypasses the transition table (invariant 4) — a silent `RUNNING → RUNNING` would record no
   event, and the attempt identity (the `attempt` number, the open history row) would never be
   concluded before a new attempt starts, corrupting the attempt history. Rejected.
4. **Fail the run on orphan detection (`RUNNING → FAILED`).** Pro: simplest terminal story. Con:
   it turns a *worker* crash into a *business* failure. The lease model exists so a run is "paused,
   never lost" across a worker outage (`ADR-011`, invariant 2); the `S16-04` acceptance wants the
   run to complete or fail cleanly *on its own merits*, and an orphaned step is recoverable work,
   not a fault. Rejected.
5. **A periodic sweeper that scans for orphans independently of re-claim.** Pro: recovers orphans
   even without a re-claim. Con: without the run-lease context a sweeper cannot distinguish an
   orphan from a live holder's in-flight step, so it would need its own fencing story and would
   race the owner's drive; the re-claim is the only moment ownership is provably transferred.
   Rejected in favour of the re-claim-driven pass (a sweeper remains a possible future addition,
   not needed for the acceptance).
6. **Reuse the retry path (`RUNNING → RETRY_WAIT → RUNNING`).** Pro: reuses existing edges. Con:
   `RETRY_WAIT` means "the step failed with a *retryable error*" — a crash is not a classified
   fault and must not be recorded as one; the open attempt would stay open instead of being
   concluded `INCOMPLETE`; and the `RETRY_WAIT` re-drive is itself unimplemented (nothing
   re-drives an elapsed backoff), so the fix would depend on a broken path. Rejected — the task
   explicitly requires the fix not to depend on it.

## Consequences

- **Positive:**
  - A run whose worker died mid-step **completes** after re-claim: the orphan is re-queued, the
    resolver re-drives it, the run reaches `SUCCEEDED` (or a genuine fault) — the `S16-04`
    acceptance holds end to end, proven by `WorkflowWorkerCrashRecoveryIT` on real PostgreSQL
    (mid-step kill → re-claim → completion; `READY` orphan → completion; fencing + idempotency).
  - The killed attempt stays visible in the history as `INCOMPLETE` (invariant 6): the ambiguous
    external outcome is diagnosable, never silently rewritten as success, and the `attempt` number
    keeps the re-run traceable.
  - Fencing is preserved (invariant 5): the reconciliation write is fenced on the claimed epoch;
    a stale owner is refused before any write, and the old owner's ordinary writes (step
    transitions, checkpoints, heartbeats) keep failing the epoch fence.
  - Idempotent and tenant-scoped (invariants 3, 1): duplicate re-claims and repeat passes are
    no-ops; a foreign tenant's step is a `404` indistinguishable from missing.
  - No migration, no new column, no new dependency, no new module edge — the change lives inside
    `workflowexecution` and reuses the existing tables (`workflow_step_runs`,
    `workflow_step_attempt_history`, `workflow_events`).
- **Negative / operational:**
  - The step transition table grows two edges. They are guarded by the exhaustive pair-check test
    (`WorkflowStateMachineTest.step_state_machine_matches_the_transition_table`) and by the
    reconciliation's own state guard (only `RUNNING`/`READY` are ever re-queued), but future
    transition-table work must keep both in sync — the table is now documented in
    `WorkflowStepState`'s javadoc and `step-state-machine.md`.
  - A step with a side effect may execute **twice** after a crash (the first attempt's outcome was
    ambiguous). This is inherent to at-least-once (invariant 6, `ADR-003`): the lease model never
    promised exactly-once. The `INCOMPLETE` history row plus the attempt number make the repeat
    visible; tools with side effects must remain idempotent or accept the duplicate (the existing
    tool-contract rule).
  - The reconciliation pass adds one step-status read per re-claimed run (bounded by the run's
    step count) and one conditional update + event per orphan. Negligible against the drive it
    precedes; no new metric is added (the existing `agentflow.workflow.recoveries` counter and the
    `step.requeued` event already make the recovery observable; invariant 9 forbids id labels).
  - `RETRY_WAIT` steps whose backoff elapsed are still not re-driven — a separate pre-existing
    gap, deliberately out of scope here (the task requires the fix not to depend on that path).
    Registered as a follow-up, not fixed silently. Corrected (2026-12, S16-12): the registered
    follow-up has since landed — `S16-20` implemented the re-drive
    ([`ADR-032`](ADR-032-step-retry-redrive.md), the `reconcileDueRetries` drive-loop pass), so
    elapsed-backoff steps ARE re-driven now; this ADR's fix never depended on that path
    (unchanged). Evidence: `WorkflowWorker.reconcileDueRetries`, migration `V3_3_33`.
- **Follow-ups:**
  - The `RETRY_WAIT` elapsed-backoff re-drive (separate gap; needs its own decision on where the
    re-drive is triggered) — tracked as plan task `S16-20`. Corrected (2026-12, S16-12): done —
    `S16-20` landed; the trigger decision (drive-loop trigger) and the implementation are
    [`ADR-032`](ADR-032-step-retry-redrive.md); evidence: `WorkflowWorker.reconcileDueRetries`
    + migration `V3_3_33`.
  - The live recovery demo (`scripts/e2e-recovery.sh`) — **done 2026-12-13**: the live green run
    was observed against the local stack (two valid passes — kill mid-step, re-claim, the
    `INCOMPLETE` history row, the run reaching `SUCCEEDED`); the `S16-04` devlog section records it.

## When the reconciliation fires

| Situation | Step state at re-claim | Result |
|---|---|---|
| Owner died mid-attempt (`attempt_started_at` set, attempt history open) | `RUNNING` | Re-queued to `PENDING`; killed attempt concluded `INCOMPLETE`; `step.requeued` event; marker cleared |
| Owner died after the resolver scheduled it, before the attempt started | `READY` | Re-queued to `PENDING`; no history row (no attempt began); `step.requeued` event |
| Duplicate re-claim / repeat pass | `PENDING` | No-op (idempotent) |
| Step owned by the state machine (terminal, approval-paused, retry-waiting) | any other | Untouched — not an orphan |
| Stale owner attempts to reconcile | `RUNNING`/`READY` | `409` refused **before any write** (epoch fence, invariant 5) |
| Live owner drives its own `RUNNING` step | `RUNNING` | Never touched — the claim fenced ownership; the live holder keeps the lease from expiring |
| Foreign tenant's step | any | `404` indistinguishable from missing (invariant 1) |

## Related

- [`ADR-002`](ADR-002-postgresql-source-of-truth.md) (PostgreSQL is the source of truth),
  [`ADR-003`](ADR-003-at-least-once-idempotency.md) (at-least-once + idempotency, never
  exactly-once), [`ADR-007`](ADR-007-tenant-isolation.md) (tenant scope flows through the run),
  [`ADR-009`](ADR-009-single-persistence-spring-data-jdbc.md) (a moved fence / lost race maps to
  `409`), [`ADR-011`](ADR-011-workflow-run-lease.md) (the lease + epoch fence this reconciliation
  rides on), [`ADR-023`](ADR-023-service-identity-worker-actor.md) (the `agentflow-worker` actor
  recorded on the `step.requeued` event).
- [`step-state-machine.md`](../architecture/step-state-machine.md) — the machine whose table gains
  the two edges (and whose crash-window design note this implements).
- [`durable-execution.md`](../architecture/durable-execution.md) — the recovery guide; the
  reconciliation pass is the step-level half of its re-claim.
- [`docs/runbooks/workflow-recovery.md`](../runbooks/workflow-recovery.md) — the operator runbook
  for a run stuck in `RUNNING`.
- Migrations [`V3_3_6__create_workflow_runs_and_steps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_6__create_workflow_runs_and_steps.sql)
  (step rows + lease columns), [`V3_3_14__add_step_attempt_timestamps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_14__add_step_attempt_timestamps.sql)
  (the crash-window marker), [`V3_3_16__create_step_attempt_history.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_16__create_step_attempt_history.sql)
  (the attempt history; no `outcome` CHECK constraint).
- Code: `WorkflowStepState` (the table), `RunStateMachineService.reconcileOrphanedStep` (the
  single-transaction re-queue), `WorkflowWorker.reconcileOrphanedSteps` (the pass),
  `WorkflowStepRunRepository.transition` (the conditional update + marker clearing).