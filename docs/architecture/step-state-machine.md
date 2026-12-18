# Step State Machine — AgentFlow

> **Status:** Accepted
> **Owner:** `workflowexecution`
> **Task:** `S05-02`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 5, `S05-02`; §8.1 data model) ·
> `docs/domain-glossary.md` §5 (canonical run/step states and shapes) ·
> `docs/architecture/run-state-machine.md` (run machine, `S05-01`, reconciled against this) ·
> `docs/architecture/error-taxonomy.md` (retryable vs permanent → `RETRY_WAIT` vs `FAILED`) ·
> `docs/architecture/module-map.md` (state machine ownership, `ADR-002`…`ADR-004`)
> **Purpose:** the step-level state machine of `workflowexecution` — the set of step states,
> which of them are terminal, the transitions between them, and the event or command that
> triggers each one with its guard condition. This is the design that `S05-02` formalizes; it
> also defines the rules that aggregate step states into the run state (the acceptance
> criterion). The Java `WorkflowStepState` enum (`workflowexecution.domain`, `S05-10`) is the
> downstream implementation.

---

## 1. Step states

A step is a single node execution within a run (`workflow_step_runs`, glossary §5). Its
lifecycle is `PENDING → READY → RUNNING → SUCCEEDED`, with `RETRY_WAIT`, `WAITING_FOR_APPROVAL`,
`SKIPPED` and `CANCELLED` as the alternative/terminal paths.

| State | Terminal | Meaning |
|---|---|---|
| `PENDING` | No | The step exists but has not been scheduled — it is waiting on its upstream dependencies (a parallel fan-out) or, for a root node, it is not yet released to the scheduler. |
| `READY` | No | All dependencies completed and the step is scheduled; it awaits a worker claiming it. |
| `RUNNING` | No | A worker holds the lease and is executing the step. |
| `WAITING_FOR_APPROVAL` | No | A `HUMAN_APPROVAL` node stopped the step; the run's lease is released while it awaits a human decision. Mirrors the run-level pause (`S05-01`). |
| `RETRY_WAIT` | No | The step failed with a retryable error; it is in backoff before a re-claim — the deadline is the step-level `next_action_at` column (migration `V3_3_33`), set by the faulting transition and cleared by any transition leaving the state. |
| `SUCCEEDED` | **Yes** | The step completed successfully and its output reference was persisted. |
| `FAILED` | **Yes** | The step failed permanently, its retry budget was exhausted, or a policy check rejected it. |
| `SKIPPED` | **Yes** | The step will not execute — either a failed predecessor cascades the skip, or a conditional edge predicate was false (see §3). |
| `CANCELLED` | **Yes** | The step was cancelled while draining. |

Four terminal states for a step: `SUCCEEDED`, `FAILED`, `SKIPPED`, `CANCELLED`. A step never
leaves a terminal state (the transition table has no outgoing edge from any of them). The five
working states are `PENDING`, `READY`, `RUNNING`, `RETRY_WAIT`, `WAITING_FOR_APPROVAL`.

## 2. State diagram

```mermaid
stateDiagram-v2
    direction LR
    [*] --> PENDING
    PENDING --> READY: step.ready (dependencies satisfied)
    READY --> RUNNING: step.running (the run's worker starts the step)
    RUNNING --> SUCCEEDED: step.succeeded / step.approved
    RUNNING --> RETRY_WAIT: step.retry_wait (retryable fault; per-run retry budget)
    RUNNING --> WAITING_FOR_APPROVAL: step.approval-needed (human-approval node)
    WAITING_FOR_APPROVAL --> RUNNING: run.approved (approved, idempotent)
    WAITING_FOR_APPROVAL --> FAILED: run.rejected (rejected/expired)
    RETRY_WAIT --> RUNNING: step.retry-due (backoff elapsed; worker re-drive)
    RUNNING --> FAILED: step.failed (permanent; or per-run retry budget exhausted)
    PENDING --> SKIPPED: step.skipped (failed predecessor cascades)
    READY --> SKIPPED: step.skipped (failed predecessor cascades)
    PENDING --> CANCELLED: step.cancelled (drain / cancel propagation)
    READY --> CANCELLED: step.cancelled (drain / cancel propagation)
    READY --> PENDING: step.requeued (re-claim reconciliation of orphaned steps)
    RUNNING --> PENDING: step.requeued (re-claim reconciliation of orphaned steps)
    SUCCEEDED --> [*]
    FAILED --> [*]
    SKIPPED --> [*]
    CANCELLED --> [*]
```

A plain-language caption: *a new step starts `PENDING`; once its upstream dependencies
`SUCCEEDED` it becomes `READY` (`step.ready`) and the run's worker moves it to `RUNNING`
(`step.running`) and executes it. `RUNNING` ends in `SUCCEEDED` (a normal completion —
`step.succeeded` — or an approved gate, `step.approved`), or in `RETRY_WAIT` on a retryable
error (`step.retry_wait`, its backoff deadline written in the same transition) and back to
`RUNNING` when the worker re-drives it after the backoff elapsed (`step.retry-due`), or in
`FAILED` on a permanent failure, or — at a `HUMAN_APPROVAL` node — in
`WAITING_FOR_APPROVAL`, where the run's lease is released while a human decides and the
step resumes (`run.approved`, then immediately `SUCCEEDED`) or fails (`run.rejected`). A
step whose predecessor failed is `SKIPPED`; a not-yet-started step (`PENDING`/`READY`/
`RETRY_WAIT`) is cancelled by the drain or by cancel propagation (`step.cancelled`), while
a started step is left to conclude on its own (cooperative cancel). A worker that dies
mid-step leaves its step orphaned in flight (`RUNNING`/`READY`); the worker that re-claims
the run re-queues such an orphan back to `PENDING` (`step.requeued`, fenced on its claimed
lease epoch — `ADR-031`) so the resolver re-drives it and the run completes instead of
hanging.*

> **Two enum edges, no producer.** The `WorkflowStepState` enum also allows
> `RUNNING → CANCELLED` and `WAITING_FOR_APPROVAL → CANCELLED`, but **no production code
> path produces them**: the S07-12 drain (`WorkflowWorker.drainForCancellation`) cancels
> only `PENDING`/`READY`/`RETRY_WAIT` steps, cancel propagation (`DagReadinessResolver`)
> only cancels `PENDING` steps whose predecessor is `CANCELLED`, and a running step
> concludes `SUCCEEDED`/`FAILED`/`RETRY_WAIT` on its own (cooperative cancel — the design
> note below). Guards 9 and 13 in the table carry the marking; the diagram omits the
> edges.

## 3. Transition table

Each transition below names the triggering **event/command** and the **condition** (guard) that
permits it.

| # | From | To | Triggering event / command | Condition (guard) |
|---|---|---|---|---|
| 1 | `PENDING` | `READY` | `step.ready` (event; the readiness resolver observes dependencies) | All upstream steps are `SUCCEEDED` (for a root node, immediately when the run starts). A parallel fan-out node becomes `READY` only when every parent is `SUCCEEDED` (`DagReadinessResolver`). |
| 2 | `READY` | `RUNNING` | `step.running` (event; the run's worker starts the step) | The run's lease-holding worker transitions the step through the single transition service, fenced on the claimed run `lease_epoch` (the claim stamps the step rows' `lease_epoch` from the run's claimed epoch; there is no separate per-step claim). |
| 3 | `RUNNING` | `SUCCEEDED` | `step.succeeded` (event; the step completed) / `step.approved` (event; an approved `HUMAN_APPROVAL` gate — the human decision is the gate step's whole execution) | The step completed. Its result is persisted as a checkpoint through the single `workflowexecution.application.CheckpointAdapter` (`S07-07`): the redacted output is size-bounded inline (or externalized to object storage); the step's `output_ref` is not the reuse key — the checkpoint's `output_schema_version` is. |
| 4 | `RUNNING` | `RETRY_WAIT` | `step.retry_wait` (event; a retryable transient error) | The step failed with a retryable error (`error-taxonomy.md`, transient class). There is no per-step attempt cap — the park is bounded by the per-run retry budget (`ADR-032` D3). The transition writes the step's backoff deadline `next_action_at` in the same conditional update (migration `V3_3_33`). |
| 5 | `RETRY_WAIT` | `RUNNING` | `step.retry-due` (event; the worker's retry re-drive pass) | The step's backoff deadline elapsed: the deadline is the step-level `workflow_step_runs.next_action_at` column (migration `V3_3_33`, `ADR-032`), set by the faulting transition into `RETRY_WAIT` and cleared by any transition leaving it. On poll / re-claim the worker's `reconcileDueRetries` pass — right after the `S16-04` orphan reconciliation (`ADR-031`) — re-drives exactly the due steps (`next_action_at <= now()`, tenant-scoped through the run) through the single transition service, fenced on the claimed `lease_epoch` (invariant 5); a repeat is an idempotent no-op. |
| 6 | `RUNNING` | `FAILED` | `step.failed` (event; permanent) / `run.failed` | The step failed permanently — a non-retryable error occurred (`error-taxonomy.md`, permanent class) — or a retryable fault found the run's retry budget exhausted (a per-run budget, not a per-step cap; `ADR-032` D3). |
| 7 | `PENDING` / `READY` | `SKIPPED` | `step.skipped` (event; a failed predecessor) | A step this one depends on reached `FAILED` (cascade) so it cannot run. See design note below. |
| 8 | `PENDING` / `READY` / `RETRY_WAIT` | `CANCELLED` | `run.cancel` (command; `POST /api/v1/runs/{runId}/cancel`) → recorded as `step.cancelled` | Two producers. (a) The S07-12 drain (`WorkflowWorker.drainForCancellation`) cancels every not-yet-started step: `PENDING`/`READY` (the step never ran) and `RETRY_WAIT` (cancel precedence over a pending retry — the parked attempt is not re-driven). (b) Cancel propagation — a `PENDING` step whose predecessor is `CANCELLED` (`DagReadinessResolver`). A `RUNNING` step is not cancelled (guard 9 marking); an approval-paused step has no cancel producer (guard 13 marking). |
| 9 | `RUNNING` | `CANCELLED` | `run.cancelled` (event; cancellation completes) | **No producer in the current code** — the enum edge exists, but a `RUNNING` step is never torn down: cooperative cancel (S07-12) leaves it to finish or fail on its own and keeps its result if it succeeded (design note below); the drain and cancel propagation do not target `RUNNING` steps. |
| 10 | `RUNNING` | `WAITING_FOR_APPROVAL` | `step.approval-needed` (event; a `HUMAN_APPROVAL` node reached) | A step reached a human-approval boundary; the run also pauses (`S05-01`) and its lease is released. |
| 11 | `WAITING_FOR_APPROVAL` | `RUNNING` | `run.approved` (event; approval decision, scope `run:approve`) | The pending approval was **approved** — idempotent, keyed by `Idempotency-Key`; the step resumes and immediately concludes `SUCCEEDED` (the human decision is the gate step's whole execution — `step.approved`, guard 3; `ApprovalService.resumeAfterApproval`). |
| 12 | `WAITING_FOR_APPROVAL` | `FAILED` | `run.rejected` (event; approval decision *reject* or *expired*) | The pending approval was rejected or expired. The blocked side effect must not execute, so the step fails. |
| 13 | `WAITING_FOR_APPROVAL` | `CANCELLED` | `run.cancelled` (event) | **No producer in the current code** — the enum edge exists, but the S07-12 drain does not cancel approval-paused steps (it targets `PENDING`/`READY`/`RETRY_WAIT`) and cancel propagation targets `PENDING` steps only. A run cancelled mid-approval-pause keeps the paused step in `WAITING_FOR_APPROVAL` (and a later decision on a `CANCEL_REQUESTED` run is refused as a forbidden edge — `400`, transition service — never a silent decision on a stale pause), so the run stays `CANCEL_REQUESTED` until the pause is resolved out-of-band. |
| 14 | `RUNNING` / `READY` | `PENDING` | `step.requeued` (event; the re-claim reconciliation, `ADR-031`) | The worker that re-claims the run found the step still in flight (`RUNNING` with its crash-window marker set, or `READY`) — an orphan of a dead owner. The re-queue is fenced on the re-claiming owner's claimed `lease_epoch` (invariant 5), idempotent (an already-`PENDING` step is a no-op), and for a `RUNNING` orphan concludes the killed attempt in the history as `INCOMPLETE` in the same transaction (invariant 6 — never a fabricated success). It fires only on re-drive, never for a step actively owned by a live lease holder. |

### Design notes on the transitions

- **Cancellation is two-phase for a step too.** A cancel marks the run
  `CANCEL_REQUESTED`; the S07-12 drain (`WorkflowWorker.drainForCancellation`) then cancels
  every not-yet-started step — `PENDING`/`READY` (never ran) and `RETRY_WAIT` (cancel
  precedence over a pending retry) — directly to `CANCELLED`, and cancel propagation
  cancels downstream `PENDING` steps (`DagReadinessResolver`). There is **no producer**
  for the enum's `RUNNING → CANCELLED` edge (guard 9 marking): a started step is left to
  conclude on its own. `CANCELLED` is terminal; there is no un-cancel in the
  MVP, so a cancelled step is final.
- **Cancel is cooperative, not a mid-flight interruption.** A step that is already `RUNNING`
  (holding its lease and executing its `StepHandler`) is **not** torn down when a cancel arrives:
  the worker leaves it to finish or fail on its own and keeps its result if it succeeded. The
  run stays `CANCEL_REQUESTED` until that step reaches a terminal outcome, so the drain is a
  boundary-level stop, not a signal to abort a running side effect. This is the S07-12 behaviour:
  cancellation coordinates a stop at the next safe boundary rather than killing the in-progress
  work.
- **`SKIPPED` has two causes.** (a) **Cascade** — a failed predecessor means a dependent step
  cannot run, so it is `SKIPPED` and the run is `FAILED`. This is the cause modelled here.
  (b) **Conditional guard** — a predecessor `SUCCEEDED` but the step's edge predicate was false,
  so the step is skipped without failing the run. Guard/conditional skips that do not fail the
  run are handled at scheduling; in this spec they are flagged as a refinement (see §5's
  aggregation, where a `SKIPPED` from a cascade drives `FAILED`).
- **Terminal states are absorbing.** Guards 1–14 list no transition *out of*
  `SUCCEEDED`, `FAILED`, `SKIPPED` or `CANCELLED`; the Java enum models them as terminal so a
  second transition on the same step is a domain error (`S05-10`).
- **The attempt lifecycle is persisted so the crash window is diagnosable** (`S07-06`, invariant
    6 / `ADR-011`). `workflow_step_runs.attempt_started_at` is set to `now()` when the step enters
    `RUNNING` (recorded before the external side effect) and cleared to `NULL` when the attempt
    reaches a terminal outcome (`SUCCEEDED`/`FAILED`/`CANCELLED`) or is re-queued by the re-claim
    reconciliation (`RUNNING → PENDING`, `ADR-031`). It is left unchanged across a non-terminal
    working transition (`RUNNING → RETRY_WAIT`, `RUNNING → WAITING_FOR_APPROVAL`), both of which
    return to `RUNNING`. A step row that is still `RUNNING` with a non-null marker but no terminal
    `workflow_events` row after the `RUNNING` transition is the crash window: the worker died
    mid-attempt, so the outcome is ambiguous and the attempt is re-claimed, never assumed to have
    failed. The re-claim is implemented (`ADR-031`, `S16-04`): the worker that re-claims the run
    re-queues such an orphan (and a `READY` orphan) back to `PENDING`, concludes the killed
    attempt in the history as `INCOMPLETE`, and the resolver re-drives it — the run completes
    instead of hanging. Together with the `attempt` number (the attempt identity, bumped on retry,
    see `ADR-003`) and the append-only `workflow_events` log, the state and history distinguish a
    step not started (`attempt_started_at` NULL) from an in-flight attempt with an unknown outcome.
- **The result is checkpointed for recovery, not the raw reference.** When a step reaches
  `SUCCEEDED`, the `workflowexecution.application.CheckpointAdapter` (`S07-07`) redacts the output
  (invariant 8), bounds it to `agentflow.checkpoint.max-inline-bytes` and persists it — inline for
  the small, hot path, externalized to object storage for the large path (`S07-07`). On recovery the
  seam answers "is this step's result still valid?": it reuses the checkpoint only when the stored
  `output_schema_version` matches the step's current output-schema version (invariant 13), so a step
  whose output contract changed is re-executed rather than served a stale value. Reuse is a
  recovery-time decision, independent of the transition itself.

### Ambiguous external outcomes

An **external call** (an `LLM_*` node, a `TOOL_CALL`, or a `RETRIEVE_CONTEXT` retrieval) is a *side effect on a system outside the engine*: a model may run and bill, a tool may write, an upstream API may change state. The engine can only ever *observe* the response — it cannot control or fully trust that the side effect completed. A call whose **side effect may have completed but whose response was lost** therefore has an **ambiguous outcome**: the step is neither a clean `SUCCEEDED` nor a decided `FAILED`. The engine does **not** treat such a call as exactly-once (`ADR-003`, invariant 6); it **marks the attempt, keeps it visible in history, and re-claims it** rather than assuming it failed.

Two distinct causes produce the ambiguity; both are recorded in the attempt history:

1. **Handler-observed timeout (the "the action ran, the answer was lost" case).** The step handler ran the external call, the call exceeded its timeout before returning a response, and the handler surfaced a timeout (`ErrorClass#PROVIDER_TIMEOUT`). The side effect *may have completed*. The classifier (`S07-11`) treats a provider timeout as a **transient, retryable** fault, so the worker concludes the attempt `RUNNING → RETRY_WAIT` and records it in `workflow_step_attempt_history` with `outcome = RETRY_WAIT` and `error_class = provider_timeout`. That recorded row *is* the ambiguous attempt made visible: the operator sees, from the safe category alone, that the response was lost and the step is scheduled to be re-claimed — never the secret payload.
2. **Worker crash mid-attempt (the crash window, `S07-06`).** The worker dies after the side effect began but before the outcome was recorded. The step stays `RUNNING` with `attempt_started_at` set and no terminal `workflow_events` row after the `RUNNING` transition; the attempt-history row for that attempt has `outcome = NULL` (in flight, outcome unknown). The stale-run recovery scheduler re-claims the run (`ADR-011`), a fresh attempt begins (its `attempt` number is `MAX + 1`, monotonic), and the run is driven forward again.

**What the history shows (acceptance, `S07-16`).** Every attempt a step makes is one row in `workflow_step_attempt_history` (`S07-14`): the `attempt` number, the `worker_instance`, the `outcome`, the `started_at`/`finished_at` and the safe `error_class`. An ambiguous attempt is diagnosable there:

- an **in-flight** attempt (entered `RUNNING`, not yet concluded) has `outcome = NULL` — ambiguous, unknown — and is queryable tenant-scoped;
- a **concluded** ambiguous attempt (`RETRY_WAIT` / `provider_timeout`, or `FAILED` once the budget is exhausted) carries its safe `error_class` and a redacted reason;
- the `attempt` counter (bumped on every re-run) plus `workflow_step_runs.attempt_started_at` and the append-only `workflow_events` let an operator see *how many times* and *when* the step ran — so a retry that re-executed the side effect is visible, and nothing is asserted to have run exactly once.

**No exactly-once for external side effects.** Per `ADR-003` and invariant 6 the engine **does not promise** that an external side effect ran once. A re-run after an ambiguous outcome **may re-execute** the side effect; that is honest and visible, not hidden — the cost budget and the audit reflect what actually happened. The durable model makes ownership (the lease) and recovery explicit precisely so the ambiguity can be resolved, not so it can be pretended away.

**Retry is defined per the tool's idempotency (policy — resolved by the tool layer, `S08`).** Whether re-running an ambiguous attempt is *safe* depends on the tool, which the `workflowexecution` worker cannot know in isolation:

- **Idempotent external call** (a read, or a write deduped by a stable `Idempotency-Key` / unique key): re-running is benign even if the first attempt already completed, so the worker retries it with bounded backoff per `RetryPolicy` (`S07-10`) like any transient fault.
- **Non-idempotent external call** (a debit, an approve, any state-changing action without a dedup key): the ambiguous outcome must be **resolved, not blindly retried** — via the tool's own idempotency key / checkpoint, an operator decision, or a bounded hold — or the side effect could apply twice. Until the tool registry carries per-tool idempotency metadata (`TOOL_CALL`, `ToolDescriptor.retryPolicy` / idempotency, risk class `EXTERNAL_SIDE_EFFECT`, `S08`), the worker marks the attempt and surfaces it in history; the tool-specific resolution is a follow-up, and the operator inspects the attempt before deciding.

This is a policy statement about the boundary the `workflowexecution` worker owns; the tool-level idempotency it defers to is the `toolexecution` tool registry's concern, and no blind retry of a non-idempotent side effect is introduced here.

## 4. Run-state aggregation

The run state is the primary driver, but its terminal states are **derived** from step
aggregation — a run cannot be `SUCCEEDED` while a step is `RUNNING`, and cannot be `FAILED` while
a step can still be retried. The single transition service makes both consistent (`S05-11`).

Aggregation is a **fold over the step-state multiset** of the run:

```
runState = aggregate( { step.status : step ∈ run.steps } )
```

The rules:

- **`RUNNING → SUCCEEDED`** is permitted **iff** every step is `SUCCEEDED` and no step is in a
  working state (`PENDING`/`READY`/`RUNNING`/`RETRY_WAIT`/`WAITING_FOR_APPROVAL`) and no step is
  `CANCELLED`. I.e. every step reached `SUCCEEDED`.
- **`RUNNING → FAILED`** is permitted when any step reached a terminal failure: a step `FAILED`
  (permanent/attempts exhausted), or a step `SKIPPED` via a failed-predecessor cascade (which
  implies an upstream permanent failure).
- **`CANCEL_REQUESTED → CANCELLED`** (run guard 13) is permitted once every step is terminal
  (`WorkflowWorker.reconcileRun`): the drain cancelled the not-yet-started steps, the completed
  ones were kept, and a running step concluded on its own. A step still in a working state keeps
  the run `CANCEL_REQUESTED` — and an approval-paused step (`WAITING_FOR_APPROVAL`) has **no
  cancel producer** (step guard 13 marking), so it must be resolved out-of-band.
- **Cancellation precedence.** A safe-boundary `cancel` wins over a pending retry: a step in
  `RETRY_WAIT` moves to `CANCELLED`, not back to `RUNNING` (`error-taxonomy.md`: `cancellation`
  short-circuits retries).

Concretely (reconciled with the run transition table, `run-state-machine.md` §3):

- Guard 7 (`RUNNING → SUCCEEDED: run.finished`) — "*every step reached `SUCCEEDED`*" is the step
  aggregation.
- Guard 8 (`RUNNING → FAILED: run.failed`) — "*a step failed permanently / attempts exhausted*"
  is the step aggregation.
- Guard 13 (`CANCEL_REQUESTED → CANCELLED: run.cancelled`) — "*every step is terminal when the
  worker reconciles the run — the drain cancels the not-yet-started steps, a running step
  concludes on its own, completed steps keep their result; the lease is released*" is the step
  aggregation (`WorkflowWorker.reconcileRun`).

## 5. Determinism of aggregation (acceptance criterion)

**Acceptance:** *the order of duplicate events does not change the final aggregation result.*

Aggregation is an **idempotent, order-independent fold** over the step-state multiset, where the
multiset is read from PostgreSQL (the source of truth, `ADR-002`). Two properties make the
acceptance criterion hold by construction:

1. **Order-independence.** The fold reads a *set* of step states, not an event log. Whether the
   events arrive as A→B or B→A, the resulting step-state multiset is identical, so `aggregate`
   yields the same run state.
2. **Idempotency.** Re-delivery of an event does not change the multiset:
   - Events are deduplicated by `event_id` in the outbox/inbox (`ADR-003`, at-least-once +
     idempotency); the business change and its inbox record write in the same transaction.
   - A step transition is applied through the single transition service (`S05-11`): a conditional
     update — fenced on `status` **and the claimed run `lease_epoch`** (the step row carries no
     version column; the run write is the one fenced on `version`, → `409 Conflict`) — plus one
     `workflow_events` row, in the same transaction. A transition out of a terminal state is
     rejected by the state machine (`S05-10`), so a duplicate `step.succeeded` on an
     already-`SUCCEEDED` step is a no-op — the multiset is unchanged.
   - The `attempt` is persisted **before** the external call (`ADR-003`); an ambiguous outcome
     marks the attempt and never flips a terminal state. The `attempt_started_at` marker (`S07-06`)
     records when the attempt began so the crash window — `RUNNING` with a set marker and no
     terminal event after — is diagnosable and the attempt is re-claimed, never assumed failed.

Therefore the final aggregated run state is a function of the *committed* step states only, never
of how many times or in what order their events were observed. We make **no exactly-once claim**:
an event may be delivered more than once, but idempotency plus terminal-state guards make the
aggregation invariant.

## 6. Reconciliation — the eight-state enumeration vs the glossary

This spec models **nine** step states — the eight enumerated in the `S05-02` task text plus a
step-level `WAITING_FOR_APPROVAL`. That extra state is **required** for the step machine to stay
consistent with the run machine (`S05-01`):

- The run-level `WAITING_FOR_APPROVAL` (`RUNNING → WAITING_FOR_APPROVAL: step.approval-needed`)
  **releases the run's lease** while a human decides. A step cannot stay `RUNNING` there — a
  worker holding a step would contradict the released lease and be fenced — so the approval-
  paused step must leave `RUNNING`. Parking it in `WAITING_FOR_APPROVAL` is the only consistent
  choice.
- The domain glossary §5 and the plan's §8.1 data model both list this step-level state, so the
  nine-state set is the one already fixed by the authoritative sources; the `S05-02` task text
  omits it in a condensed enumeration, but the acceptance criterion (aggregation determinism) is
  unaffected by the state count.
- Adopting it is a state-set decision already made by the glossary/§8.1, not a new contract or
  invariant change, so no ADR is required. The approval pause is modelled once, at the step
  level, and synchronized with the run level (`S05-01`).

## 7. Interaction with the wider system

- **Bounded by the per-run execution monitor.** A run's budget (steps, tool calls, retries,
  wall-clock, output size and concurrent calls) is tracked by `RunExecutionMonitor`
  (`S11-13`). When the handler reports an over-budget attempt — or a budget is already exhausted
  *before* the handler runs (a pre-step check) — the step's `RUNNING → FAILED` is followed by the
  run machine's `RUNNING → FAILED: run.limit-exceeded` transition
  ([`run-state-machine.md`](run-state-machine.md), transition 14); the run is stopped in a
  controlled state. The breach is permanent for the run and is never retried (a fresh run resets
  the counters), per [`error-taxonomy.md`](error-taxonomy.md) `limit_exceeded`.
- **Reconciled with the run machine.** This spec is the step-level counterpart of
  [`run-state-machine.md`](run-state-machine.md) (`S05-01`); run terminal states are derived from
  step aggregation (§4) so the two never disagree. The single transition service enforces
  consistency (`S05-11`).
- **State changes through one service.** Every step transition goes through the single
  transition service — a conditional update fenced on `status` **and `lease_epoch`** (the step
  row carries no version column; the run write is the one fenced on `version`, → `409 Conflict`)
  plus one `workflow_events` row, in the same transaction (`ADR-002`…`ADR-004`). A
  controller or Kafka listener never sets the status directly (`S05-11`).
- **Lease and fencing govern the working transitions.** Only the run's current lease owner may
  move a step: every step write is fenced on `lease_epoch` — the step row's `lease_epoch`,
  stamped from the run's claimed epoch at claim time (`WorkflowRunRepository#claim`). A stale
  worker's `RUNNING → SUCCEEDED`/`FAILED`/`RETRY_WAIT` is fenced. Lease/fencing/recovery are
  covered by durable-execution.md.
- **Retry vs permanent.** Only transient classes route through `RETRY_WAIT` (guards 4–5);
  permanent classes go straight to `FAILED` (guard 6), per [`error-taxonomy.md`](error-taxonomy.md).
  A parked step is re-driven when its backoff deadline (`next_action_at`) elapsed: the worker's
  `reconcileDueRetries` pass on poll / re-claim moves it back to `RUNNING` (`step.retry-due`,
  guard 5; fenced, idempotent — [`ADR-032`](../adr/ADR-032-step-retry-redrive.md)).
- **The enum is the single definition.** The Java `WorkflowStepState` enum (`workflowexecution.domain`,
  `S05-10`) holds exactly these constants and classifies the four terminal states; the transition
  table is its documentation. If the enum and this table drift, the enum is wrong.

## 8. Related

- **Run states** — the run-level machine this reconciles with ([`run-state-machine.md`](run-state-machine.md), `S05-01`).
- **Lease, fencing and recovery** — `durable-execution.md`.
- **The step result as a checkpoint** — how `SUCCEEDED` persists a redacted, size-bounded, schema-versioned result for recovery (`S07-07`, `workflowexecution.application.CheckpointAdapter`).
- **The pure state machine** — the enum and its `canTransitionTo` logic (`workflowexecution.domain`, DB-free, unit tested) in `S05-10`.
- **Transition service** — the single point where transitions are applied with the optimistic lock and the append-only event (`S05-11`).
- **Retry vs permanent** — [`error-taxonomy.md`](error-taxonomy.md).
- **Retry re-drive** — the elapsed-backoff trigger, the deadline column and the lease release
  ([`ADR-032`](../adr/ADR-032-step-retry-redrive.md), `S16-20`); the backoff math is `RetryPolicy`
  (`S07-10`).
- **Per-run execution limits** — the run/step budget the monitor enforces and the `limit_exceeded`
  stop (`S11-13`), [`docs/architecture/run-state-machine.md`](run-state-machine.md) transition 14.
- **Canonical names** — [`docs/domain-glossary.md`](../domain-glossary.md) §5.
