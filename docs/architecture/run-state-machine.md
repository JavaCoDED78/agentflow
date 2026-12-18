# Run State Machine — AgentFlow

> **Status:** Accepted
> **Owner:** `workflowexecution`
> **Task:** `S05-01`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 5) ·
> `docs/domain-glossary.md` §5 (canonical run/step states and shapes) ·
> `docs/architecture/module-map.md` (state machine ownership, `ADR-002`…`ADR-004`) ·
> `docs/architecture/error-taxonomy.md` (retryable vs permanent, `cancellation` = 202)
> **Purpose:** the run-level state machine of `workflowexecution` — the set of run
> states, which of them are terminal, the transitions between them, and the event
> or command that triggers each one with its guard condition. This is the design
> that S05-01 formalizes; the Java enum and its `canTransitionTo` logic are the
> downstream implementation (`S05-10`).

---

## 1. Run states

A run is one execution of a pinned workflow version against an input. Its lifecycle
is `QUEUED → RUNNING → SUCCEEDED`/`FAILED`/`CANCELLED`, with
`WAITING_FOR_APPROVAL`, `RETRY_WAIT` and `CANCEL_REQUESTED` as intermediate states
(`docs/domain-glossary.md` §5).

| State | Terminal | Meaning |
|---|---|---|
| `QUEUED` | No | The run was created and awaits a worker to claim it. |
| `RUNNING` | No | A worker holds the lease and is executing steps. |
| `WAITING_FOR_APPROVAL` | No | A `HUMAN_APPROVAL` node stopped the run; the worker lease is released while it waits. |
| `RETRY_WAIT` | No | Enum-defined intermediate state — **no producer in the current code**. Retry backoff is step-level since `S16-20`/`ADR-032`: a retryable fault parks the **step** in `RETRY_WAIT` (with its `next_action_at` deadline) while the run stays `RUNNING`. See the marking under §2 and guards 5–6. |
| `SUCCEEDED` | **Yes** | Every step completed successfully. |
| `FAILED` | **Yes** | A step failed permanently, or a retry budget was exhausted, or an approval was rejected. |
| `CANCEL_REQUESTED` | No | Cancellation was requested; the run will move to `CANCELLED` once draining completes. |
| `CANCELLED` | **Yes** | The run was cancelled. |

Three terminal states: `SUCCEEDED`, `FAILED`, `CANCELLED`. A run never leaves a
terminal state (the transition table has no outgoing edge from any of them).

## 2. State diagram

```mermaid
stateDiagram-v2
    direction LR
    [*] --> QUEUED
    QUEUED --> RUNNING: run.started (lease acquired)
    RUNNING --> WAITING_FOR_APPROVAL: run.approval-needed
    WAITING_FOR_APPROVAL --> RUNNING: run.approved
    WAITING_FOR_APPROVAL --> FAILED: run.rejected (rejected/expired)
    RUNNING --> SUCCEEDED: run.finished
    RUNNING --> FAILED: run.failed (fatal/attempts exhausted)
    RUNNING --> FAILED: run.limit-exceeded (guard 14)
    QUEUED --> CANCEL_REQUESTED: run.cancel
    RUNNING --> CANCEL_REQUESTED: run.cancel
    WAITING_FOR_APPROVAL --> CANCEL_REQUESTED: run.cancel
    CANCEL_REQUESTED --> CANCELLED: run.cancelled
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

A plain-language caption: *a new run starts `QUEUED`; a worker claims it (`run.started`)
and moves it to `RUNNING`. `RUNNING` branches into the human-approval pause
(`WAITING_FOR_APPROVAL`) and into the terminal outcomes — `SUCCEEDED` when every step
completes, `FAILED` on a permanent failure or a per-run limit breach — and into
`CANCEL_REQUESTED` from any of the three reachable non-terminal states, which then
completes to the terminal `CANCELLED`. Retry backoff is **not** a run state: a
retryable fault parks the step, not the run (marking below).*

> **`RETRY_WAIT` — enum edge, no producer (`S16-20`/`ADR-032`).** The `WorkflowRunState`
> enum also defines `RETRY_WAIT` with the edges `RUNNING → RETRY_WAIT`,
> `RETRY_WAIT → RUNNING` and `RETRY_WAIT → CANCEL_REQUESTED`, but **no production code
> path transitions a run into `RETRY_WAIT`**: retry backoff is step-level — the faulting
> step parks in `RETRY_WAIT` with its `next_action_at` deadline while the run stays
> `RUNNING`, and `WorkflowWorker.reconcileDueRetries` re-drives the due steps on poll /
> re-claim (`step-state-machine.md` guards 4–5). The diagram above therefore omits the
> state; guards 5, 6 and 12 in the table carry the marking. A run cancelled while a step
> parks in retry-backoff cancels through `RUNNING → CANCEL_REQUESTED` (guard 10).

## 3. Transition table

Each transition below names the triggering **event/command** and the **condition**
(guard) that permits it. This is the S05-01 acceptance criterion — every transition
is driven by an explicit event or command, never by an assignment.

| # | From | To | Triggering event / command | Condition (guard) |
|---|---|---|---|---|
| 1 | `QUEUED` | `RUNNING` | `run.started` (event; the executor claims the run and acquires the lease) | A worker atomically claims a `QUEUED` run and receives a lease (`lease_owner`, `lease_until`, incremented `lease_epoch`). |
| 2 | `RUNNING` | `WAITING_FOR_APPROVAL` | `run.approval-needed` (event; a `HUMAN_APPROVAL` node reached) | A step reached a human-approval boundary. The worker lease is released while the run waits. |
| 3 | `WAITING_FOR_APPROVAL` | `RUNNING` | `run.approved` (event; approval decision, scope `run:approve`) | The pending approval was **approved** — idempotent, keyed by `Idempotency-Key`. |
| 4 | `WAITING_FOR_APPROVAL` | `FAILED` | `run.rejected` (event; approval decision *reject* or *expired*) | The pending approval was rejected or expired. Rejecting blocks the side effect, so the run fails rather than completes. |
| 5 | `RUNNING` | `RETRY_WAIT` | `step.failed` (event; a retryable transient error) | **No producer in the current code** — the enum edge exists, but a retryable fault parks the *step* in `RETRY_WAIT` (with its `next_action_at` deadline) while the run stays `RUNNING`; the run never enters this state (`step-state-machine.md` guard 4, `ADR-032`/`S16-20`). |
| 6 | `RETRY_WAIT` | `RUNNING` | `run.retry-due` (event; the scheduler fires on `next_action_at`) | **No producer in the current code** — the enum edge exists, but no run ever sits in `RETRY_WAIT` to be re-driven: the retry re-drive is step-level (`WorkflowWorker.reconcileDueRetries` moves the due *step* back to `RUNNING` on poll / re-claim, `step-state-machine.md` guard 5, `ADR-032`/`S16-20`). |
| 7 | `RUNNING` | `SUCCEEDED` | `run.finished` (event; all steps completed) | Every step in the run reached `SUCCEEDED` (reconciled with step-state aggregation, `S05-02`). |
| 8 | `RUNNING` | `FAILED` | `run.failed` (event; fatal / attempts exhausted) | A step failed permanently, `attempt >= maxAttempts`, or a non-retryable error occurred (`error-taxonomy.md`, permanent class). |
| 9 | `QUEUED` | `CANCEL_REQUESTED` | `run.cancel` (command; `POST /api/v1/runs/{runId}/cancel`) | The caller cancels a `QUEUED` run that has not yet started. |
| 10 | `RUNNING` | `CANCEL_REQUESTED` | `run.cancel` (command) | The caller cancels a `RUNNING` run; the worker drains/interrupts pending work. |
| 11 | `WAITING_FOR_APPROVAL` | `CANCEL_REQUESTED` | `run.cancel` (command) | The caller cancels an approval-paused run. |
| 12 | `RETRY_WAIT` | `CANCEL_REQUESTED` | `run.cancel` (command) | **No producer in the current code** — the enum edge exists, but a run never sits in `RETRY_WAIT` (guard 5 marking): a run cancelled while a step parks in retry-backoff cancels through guard 10 (`RUNNING → CANCEL_REQUESTED`), and the drain then cancels the parked step. |
| 13 | `CANCEL_REQUESTED` | `CANCELLED` | `run.cancelled` (event; cancellation completes) | Every step is terminal when the worker reconciles the run (`WorkflowWorker.reconcileRun`): the drain cancels the not-yet-started steps (`PENDING`/`READY`/`RETRY_WAIT`), a running step concludes on its own (S07-12 cooperative cancel), completed steps keep their result; the lease is released. An approval-paused step has **no cancel producer in the current code** (`step-state-machine.md` guard 13 marking). |
| 14 | `RUNNING` | `FAILED` | `run.limit-exceeded` (event; a per-run hard execution limit was reached) | The `RunExecutionMonitor` reported an over-budget limit — a step at `maxSteps`, a step whose tool-call counter, retries, output size, wall-clock or concurrent-call budget was exceeded, or a pre-step budget already exhausted (`error-taxonomy.md`, `S11-13`). The worker stops the run in a controlled state; the breach is permanent for the run and is never retried. |

### Design notes on the transitions

- **Cancellation is two-phase and one-way.** A cancel never completes the run
  instantly; it first moves to `CANCEL_REQUESTED` (a visible "cancellation in
  flight" signal for the worker and recovery job) and then to the terminal
  `CANCELLED`. `CANCEL_REQUESTED` has a single outgoing edge (`→ CANCELLED`); there
  is no un-cancel in the MVP, so a cancelled run is final.
- **`WAITING_FOR_APPROVAL` can end in two ways.** An approved gate resumes the run
  (`run.approved`); a rejected or expired gate fails it (`run.rejected`, guard 4),
  because the blocked side effect must not execute.
- **Draining is cooperative, and a completed result is preserved.** When `CANCEL_REQUESTED`
  completes to `CANCELLED` (guard 13), the worker drains the run rather than interrupting
  mid-flight: it cancels only the not-yet-started steps (`PENDING`/`READY`/`RETRY_WAIT` →
  `CANCELLED`, including the `RETRY_WAIT → CANCELLED` edge so a run parked in retry-backoff
  can still be cancelled) and **leaves every already-completed step untouched** — a completed
  step is terminal and its result/output is never overwritten (invariant 4). The run closes to
  `CANCELLED` once every step is terminal. This backs the S07-12 acceptance criterion:
  cancellation never erases a completed result. One honest gap: a step parked in
  `WAITING_FOR_APPROVAL` has **no cancel producer in the current code** (the drain does not
  touch it — `step-state-machine.md` guard 13), so a run cancelled mid-approval-pause stays
  `CANCEL_REQUESTED` until the pause is resolved out-of-band.
- **Terminal states are absorbing.** Guards 1–14 list no transition *out of*
  `SUCCEEDED`, `FAILED` or `CANCELLED`; the Java enum models them as terminal so a
  second transition on the same run is a domain error (`S05-10`).

## 4. Interaction with the wider system

- **Run state is also reconciled against steps.** The transitions above are the
  primary driver, but the run terminal states (`SUCCEEDED`/`FAILED`) are also
  derived from step aggregation (`S05-02`): a run cannot be `SUCCEEDED` while a step
  is `RUNNING`, and cannot be `FAILED` while a step can still be retried. The single
  transition service makes both consistent (`S05-11`).
- **State changes through one service.** Every transition goes through the single
  transition service — a conditional update (`AND status = :expectedState AND version =
  :expectedVersion AND lease_epoch = :expectedLeaseEpoch` on the run write since `S07-05`,
  `AND status = :expectedState AND lease_epoch = :expectedLeaseEpoch` on the step write) whose
  zero-row outcome is a `409 Conflict` (optimistic lock / stale owner) plus one
  `workflow_events` row, in the same transaction (`ADR-002`…`ADR-004`, `ADR-011`). A
  controller or Kafka listener never sets the status directly (`S05-11`).
- **Each transition is a durable fact.** A run/step transition appends a
  `workflow_events` row (append-only, `messaging`) and publishes through the outbox
  port (`ADR-004`). The transition history lets a run's state be replayed
  (`S05-09`), and the retry/cancel transitions are observable for recovery.
- **Lease and fencing govern the working transitions.** Only the current lease owner
  may move a run (`lease_epoch` check on every write). A `RUNNING → WAITING_FOR_APPROVAL`
  or `RUNNING → SUCCEEDED/FAILED` issued by a stale worker is fenced
  (`workflowexecution` lease/fencing).
- **Retry and retry classification** follow the error taxonomy: only transient
  classes route through the step-level `RETRY_WAIT` park (`step-state-machine.md`
  guards 4–5 — the run-level guards 5–6 have no producer); permanent classes go
  straight to `FAILED` (guard 8).
- **The enum is the single definition.** The Java `WorkflowRunState` enum
  (`workflowexecution.domain`, `S05-10`) holds exactly these constants and classifies
  the three terminal states; the transition table is its documentation. The state
  diagram and table here are the source the enum implements — if they drift, the
  enum is wrong.

## 5. Related

- **Step states** — the analogous step-level state machine is documented in the
  step-state specification ([`step-state-machine.md`](step-state-machine.md), `S05-02`);
  run states are reconciled against it (§4).
- **Lease, fencing and recovery** — covered by `durable-execution.md`.
- **Workflow DSL and graph validation** — the node types, IDs, edges and DAG
  constraints a run executes are in `docs/workflows/dsl-v1.md` (`S05-17`).
- **The pure state machine** — the enum and its `canTransitionTo` logic
  (`workflowexecution.domain`, DB-free, unit tested) are implemented in `S05-10`.
- **Transition service** — the single point where transitions are applied with the
  optimistic lock and the append-only event in `S05-11`.
