# Durable Execution — AgentFlow

> **Status:** Accepted
> **Owner:** `workflowexecution`
> **Task:** `S07-17`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (S07-01…S07-17) ·
> `docs/domain-glossary.md` §5 (canonical run/step/lease/checkpoint/attempt vocabulary) ·
> `docs/adr/ADR-011-workflow-run-lease.md` (the lease model) ·
> `run-state-machine.md` (`S05-01`) and `step-state-machine.md` (`S05-02`) (the machine the lease guards) ·
> `error-taxonomy.md` (retryable vs permanent) ·
> `docs/runbooks/workflow-recovery.md` (the operator recovery runbook)
> **Purpose:** the durable-execution engineering guide. It ties together the parts Sprint 7 built —
> the run/step state machines, the lease + fencing that owns a run, the heartbeat that keeps the
> lease alive, the recovery scan that re-claims a dead worker's run, the per-step checkpoint, the
> attempt history, the retry policy and classifier, the two-phase cancel, and the ambiguous-external-
> outcome policy — and explains how they cooperate so a run is *paused, never lost* across a worker
> crash. It records the decisions `ADR-011` made and the `S07-02`…`S07-16` work that implements them.

---

## 1. The promise (and the limit)

AgentFlow runs workflows on **ephemeral, restartable workers** (`workflow-worker` role, one process
per run/step, no shared in-memory state). A worker can be killed at any point — an OOM kill, a
`SIGTERM` on graceful shutdown, a node crash, a network partition — **while a step is `RUNNING`**.
Durable execution is the set of mechanisms that make the run survive that: PostgreSQL is the source
of truth (`ADR-002`, invariant 2), so the run's state, its lease, its checkpoint and its attempt
history all live in the database, and a fresh worker can take over exactly where the dead one left
off.

The one thing durable execution does **not** promise is *exactly-once* side effects (`ADR-003`,
invariant 6). An external call (an `LLM_*` node, a `TOOL_CALL`, a `RETRIEVE_CONTEXT` retrieval)
performs a side effect on a system outside the engine; the engine can only *observe* the response,
never fully trust that the side effect completed. A call whose response was lost but whose side
effect *may* have completed therefore has an **ambiguous outcome**. The durable model makes
**ownership** (the lease) and **recovery** explicit precisely so that ambiguity is visible and
resolvable — not so it can be pretended away.

Three invariants drive every mechanism below:

1. **Exactly one live owner.** Only the current lease owner advances a run; a second worker's
   write is fenced to a `409 conflict` (invariant 5). The append-only `workflow_events` log can
   never record two divergent outcomes for one run.
2. **A dead owner is reclaimed, never waited on forever.** A crashed worker's run is `RUNNING`
   until its lease expires, then the recovery scan re-claims it (invariant 2 — the run is paused,
   not lost).
3. **Reclamation is unforgeable.** A monotonic `lease_epoch` fence is bumped on every re-claim, so
   a stale worker's in-flight write matches zero rows and is refused (`ADR-011`).

---

## 2. State: the run and the step

The durable state is a run (top-level aggregate) with a list of steps, both managed by the single
transition service (`S05-11`). This section is a pointer; the full state sets, terminal states,
diagrams and transition tables are authoritative in their own docs.

- **Run states** — `QUEUED → RUNNING → SUCCEEDED`/`FAILED`/`CANCELLED`, with `WAITING_FOR_APPROVAL`
  and `CANCEL_REQUESTED` as intermediate states. The run-level `RETRY_WAIT` is an enum edge with
  **no producer** — retry backoff is step-level since `S16-20`/`ADR-032` (the step parks in
  `RETRY_WAIT` while the run stays `RUNNING`). Terminal: `SUCCEEDED`, `FAILED`,
  `CANCELLED`. See [`run-state-machine.md`](run-state-machine.md) (`S05-01`).
- **Step states** — `PENDING → READY → RUNNING → SUCCEEDED`, with `RETRY_WAIT`,
  `WAITING_FOR_APPROVAL`, `FAILED`, `SKIPPED`, `CANCELLED` as the alternative/terminal paths.
  Terminal: `SUCCEEDED`, `FAILED`, `SKIPPED`, `CANCELLED`. See
  [`step-state-machine.md`](step-state-machine.md) (`S05-02`).

The run's terminal states are also **derived from step aggregation**: a run cannot be `SUCCEEDED`
while a step is `RUNNING`, and cannot be `FAILED` while a step can still be retried. The single
transition service keeps both consistent (`S05-11`).

Every transition goes through the transition service as one conditional update — on the **run**
write fenced on `status`, `version` **and** `lease_epoch`; on the **step** write fenced on
`status` **and** `lease_epoch` (the step row carries no version column) — plus one
`workflow_events` row, in the same transaction (`ADR-002`…`ADR-004`). A
controller or Kafka listener never sets a status directly.

```mermaid
stateDiagram-v2
    direction LR
    [*] --> QUEUED
    QUEUED --> RUNNING: run.started (lease acquired)
    RUNNING --> WAITING_FOR_APPROVAL: run.approval-needed
    WAITING_FOR_APPROVAL --> RUNNING: run.approved
    WAITING_FOR_APPROVAL --> FAILED: run.rejected (rejected/expired)
    RUNNING --> SUCCEEDED: run.finished
    RUNNING --> FAILED: run.failed (fatal) / run.limit-exceeded
    QUEUED --> CANCEL_REQUESTED: run.cancel
    RUNNING --> CANCEL_REQUESTED: run.cancel
    WAITING_FOR_APPROVAL --> CANCEL_REQUESTED: run.cancel
    CANCEL_REQUESTED --> CANCELLED: run.cancelled
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
```

*Plain language: a new run is `QUEUED`; a worker claims it and moves it to `RUNNING`. `RUNNING`
branches into the human-approval gate (`WAITING_FOR_APPROVAL`) and the terminal outcomes, then
into `CANCEL_REQUESTED` from any of the three reachable non-terminal states, which closes to
`CANCELLED` once every step is terminal. Retry backoff is not a run state — a retryable fault
parks the **step** in `RETRY_WAIT` while the run stays `RUNNING` (`S16-20`/`ADR-032`). This
compact diagram folds the run-level limit-exceeded edge into the `FAILED` label and omits the
run-level `RETRY_WAIT` enum edges (no producer); the full table with all 14 guards is
[`run-state-machine.md`](run-state-machine.md).*

---

## 3. The lease — who may run the next step

The lease is the ownership mechanism that answers the crash-recovery question: when two (or more)
workers can act on the same run, who is allowed to advance it *right now*, and how does recovery
recognise that the current owner has stopped heartbeating? `ADR-011` fixes the model; the columns
are declared in migration [`V3_3_6__create_workflow_runs_and_steps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_6__create_workflow_runs_and_steps.sql)
(`S05-08`) and the services are Sprint 7 (`S07-03`…`S07-09`).

The lease is three columns on `workflow_runs`, all owned by `workflowexecution`:

| Column | Type | Meaning | Owner / writer |
|---|---|---|---|
| `lease_owner` | `UUID` (nullable) | The worker **instance** holding the lease. Set on claim, cleared at a terminal state or at a `HUMAN_APPROVAL` pause (the run-level lease is released while it waits). | `RunLeaseService` (S07-03) |
| `lease_until` | `TIMESTAMPTZ` (nullable) | The instant the lease expires without a heartbeat. `clock.instant().plusSeconds(duration-seconds)` on claim; pushed forward by each heartbeat. Never read from the system clock in domain/application code — always through the injected `Clock` (engineering-conventions.md). | `RunLeaseService` / heartbeat (S07-03, S07-04) |
| `lease_epoch` | `INTEGER NOT NULL DEFAULT 0` | A **monotonic fencing counter**. Bumped on every re-claim; every worker write re-checks the expected epoch, and a mismatch is a `409 conflict`. This is what makes reclamation unforgeable. | every write; `RunLeaseService` on claim |

### 3.1 Claim (`RunLeaseService`, S07-03)

A worker claims a run before executing it. `RunLeaseService#claim` computes `lease_until` through
the injected `Clock` and delegates to `WorkflowRunRepository#claim`, one atomic CTE that claims
the run **and** stamps its step rows with the new epoch in the same statement:

```sql
WITH claimed AS (
  UPDATE workflow_runs
  SET lease_owner = ?, lease_until = ?, lease_epoch = lease_epoch + 1
  WHERE id = ? AND tenant_id = ?
    AND status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
    AND (lease_owner IS NULL OR lease_until < now() OR lease_owner = ?)
  RETURNING lease_epoch
), steps_bumped AS (
  UPDATE workflow_step_runs
  SET lease_epoch = (SELECT lease_epoch FROM claimed)
  WHERE run_id = ? AND EXISTS (SELECT 1 FROM claimed)
  RETURNING 1
)
SELECT lease_epoch FROM claimed
```

The `WHERE` makes it atomic and **tenant-scoped** (invariant 1): it only matches a run that is
claimable — not terminal, and whose lease is absent, expired, or owned by this worker. The
`steps_bumped` arm is what
lets every later step write be fenced on the same epoch the claim returned (there is no
per-step claim). Because the conditional update holds the row lock for its duration, two workers
racing on the same run end up with exactly one winner; the loser re-evaluates against the
committed owner/epoch and matches zero rows. A zero-row match
(terminal run, a live lease held by a different worker, or a cross-tenant id) returns
`Optional.empty()` at the repository and `-1` from `RunLeaseService#claim` — indistinguishable
from a missing run. The
caller stores the returned `lease_epoch` as the fence to
send on every subsequent write; a configured `agentflow.worker.instance-id` (a `UUID`) identifies
this worker on `lease_owner`, or a generated UUID is used so `lease_owner` is never blank on the
recovery scan. The lease filter carries a **self-owner fast path** (S16-31): a claim on a run
this worker already holds with a live lease matches too — it bumps `lease_epoch` and refreshes
`lease_until` (relevant to the recovery scheduler's re-claim in §4). The guarantee holds per
process identity: two processes sharing one `agentflow.worker.instance-id` could each treat the
other's live lease as self-owned and steal it — the trade-off the fast path accepts to remove the
bounded re-drive latency (§4).

### 3.2 Heartbeat (`RunHeartbeatService`, S07-04)

A worker heartbeats while actively executing a run, so its `lease_until` stays ahead of the recovery
scan and the run is not mistaken for a crashed owner. `RunHeartbeatService#heartbeat` is a fenced
conditional update that renews `lease_until` only while the run still belongs to the tenant, is still
owned by this worker, and still holds the `lease_epoch` the claim returned:

```sql
UPDATE workflow_runs SET lease_until = ?
WHERE id = ? AND tenant_id = ? AND lease_owner = ? AND lease_epoch = ?
```

A heartbeat never bumps the epoch (only the claim does) and never clears the lease. A `0` matched
rows means the heartbeat was **rejected** (an old owner, a re-claimed run, or a run that released its
lease) — an old owner cannot extend its lease after it is taken (the S07-04 acceptance criterion).
Rejected heartbeats are counted on a per-process counter (`RunHeartbeatService#failedHeartbeats`) so
the worker loop can surface them; the counter carries no tenant/run identifier (invariant 9).

A heartbeat that arrives with a different `lease_owner` or `lease_epoch` (the owner was re-claimed)
is rejected: an old owner cannot extend its lease after it is taken.

### 3.3 Fencing, not JVM state

The fence lives in PostgreSQL (`lease_epoch`), not in in-process state (invariant 5). Both the run
write (`WorkflowRunRepository#transition`, fenced on `lease_epoch` since S07-05) and the step write
(`WorkflowStepRunRepository#transition`, fenced on `lease_epoch` since S05-08) re-check the epoch on
every conditional update, so a stale owner matches zero rows and becomes a `409 conflict`. Two
workers on one run are fenced at the row, so a `synchronized` block or an in-memory counter on a
worker provides **no** protection — a restart loses it. The run-level lease selects *which worker
may run the next step*; the per-write `lease_epoch` fences *the write itself*. These are
complementary, not duplicated.

### 3.4 Configuration (not magic numbers)

The lease tuning is bound through `WorkerProps` (`@ConfigurationProperties`, from
`agentflow.worker.*`) with validated defaults chosen so the relationships hold:

| Parameter (key) | Default | Rule |
|---|---|---|
| `lease.duration-seconds` (`agentflow.worker.lease.duration-seconds`) | `30` | Lease lifetime without a heartbeat. Above a normal step, below the crash-detection horizon. |
| `lease.heartbeat-interval-seconds` (`agentflow.worker.lease.heartbeat-interval-seconds`) | `10` | ≈ `duration / 3`. A live worker extends the lease three times per TTL, so a single lost heartbeat (or a GC pause) never expires a healthy lease. `interval ≤ duration / 3`. |
| `lease.recovery-interval-seconds` (`agentflow.worker.lease.recovery-interval-seconds`) | `5` | Documentation of the recovery cadence; worst-case resume is bounded by `duration + recovery-interval`. |
| `recovery-fixed-rate-ms` (`agentflow.worker.recovery-fixed-rate-ms`) | `5000` | The recovery scheduler's `@Scheduled` cadence (at least 1 s; below 1 fails startup). |
| `max-concurrent-runs` (`agentflow.worker.max-concurrent-runs`) | `8` | Runs re-claimed per recovery pass (at least 1; below 1 fails startup). |
| `recovery-enabled` (`agentflow.worker.recovery-enabled`) | `false` | Whether the recovery scheduler runs. Enabled by the `workflow-worker` role, not "everywhere by default". |
| `approval-expiry-enabled` (`agentflow.worker.approval-expiry-enabled`) | `false` | Whether the approval-expiry sweep (`ApprovalExpiryScheduler`, S11-05) runs. Enabled by the `workflow-worker` role, not "everywhere by default". |
| `approval-expiry-fixed-rate-ms` (`agentflow.worker.approval-expiry-fixed-rate-ms`) | `5000` | The expiry sweep's `@Scheduled` cadence (at least 1; below 1 fails startup). |
| `approval-expiry-batch-size` (`agentflow.worker.approval-expiry-batch-size`) | `16` | Max overdue approvals failed per sweep pass (at least 1; below 1 fails startup). |
| `instance-id` (`agentflow.worker.instance-id`) | *generated UUID* | This worker's identity on `lease_owner`; a configured value must be a valid `UUID`. |
| `loop-enabled` (`agentflow.worker.loop-enabled`) | `false` (explicit opt-in by the `workflow-worker` role; never on by default) | Whether the worker poll loop drives runs. |
| `service-client-enabled` (`agentflow.worker.service-client-enabled`) | `false` | Whether the worker uses the machine-to-machine `agentflow-service` client (`S04-02`) for a future outbound call — validated up front: a missing/blank secret (read from the `AGENTFLOW_SERVICE_CLIENT_SECRET` environment variable, never configuration or source) refuses worker construction with a clear startup failure. No token is issued when the flag is off. |
| `poll-interval-ms` (`agentflow.worker.poll-interval-ms`) | `5000` | The worker poll-loop cadence (at least 100 ms). |
| `shutdown.timeout-seconds` (`agentflow.worker.shutdown.timeout-seconds`) | `30` | Bounded drain on shutdown; a stale run is reclaimed after it. |

---

## 4. Recovery — re-claiming a dead worker's run

When a worker stops (crash / `SIGTERM`), no heartbeat extends its `lease_until`; once
`lease_until < now()` **and** `lease_owner` still names the dead worker, the lease is expired and
the run is recoverable. The recovery scan selects those rows (skipping terminal states, and bounded
by the concurrency limit) and re-claims them atomically — implemented in
`WorkflowRecoveryScheduler` (`workflowexecution.worker`, S07-09):

```sql
SELECT id, tenant_id FROM workflow_runs
WHERE lease_owner IS NOT NULL AND lease_until < now()
  AND status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED')
  ORDER BY lease_until ASC LIMIT ?
```

Each pass:

1. **Scans** expired leases through `WorkflowRunRepository#findExpiredLeaseRuns(limit)`, ordered
   oldest-expiry-first and bounded by `max-concurrent-runs` so one scan owns a limited batch rather
   than table-scanning every run. Every candidate scanned increments the
   `agentflow.workflowexecution.lease.expired.total` counter (S13-11).
2. **Re-claims** each atomically through `RunLeaseService#claim` (bumping `lease_epoch`); a claim
   that matches no row (terminal, just taken by another worker, or a cross-tenant id) returns `-1`
   and is skipped — so a duplicate re-claim is a no-op, not a lost run (invariant 3).
3. **Publishes** the `agentflow.workflow.recoveries` counter once per reclaimed run (invariant 9 —
   the counter carries no tenant/run identifier).

The bean is enabled explicitly by the `workflow-worker` role (`agentflow.worker.recovery-enabled=true`),
is gated by two `@ConditionalOnProperty` conditions (`agentflow.worker.recovery-enabled=true` and
`agentflow.database.enabled=true` — the same gate as the repositories it uses), and needs a
`@Autowired(required = false)` repository
dependency so it fails loudly (`IllegalStateException`) rather than doing nothing silently when no
database is configured (S01-02). A failing pass is logged and swallowed so one transient error (a
busy database, a dead connection) does not break the schedule — the next cadence retries the scan,
and recovery is idempotent, so a re-run after a crash re-claims nothing new.

The scan is backed by the `lease_until` index (`workflow_runs_lease_until_idx`,
[`V3_3_13__add_lease_until_index.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_13__add_lease_until_index.sql),
S07-02). Without it the recovery loop would table-scan every run, which the operational
consequences in `ADR-011` forbid. The index is on `lease_until` alone (the scan is a
`lease_until < now()` range predicate) and keeps the lease columns separate from the run's business
state (`status` / `input_ref` / …) — the S07-02 "do not mix lease state with
business state" rule.

Recovery latency is bounded by `duration-seconds + recovery-fixed-rate-ms` (in test config
`3 s + 5 s`, well under the `S07-15` "resume within 60 s of expiry" SLA). Production widens the TTL;
the relationships still bound the worst case. That bound is the **reclaim** bound: the poll loop
also re-claims an expired lease directly on its next poll (the claim CTE matches
`lease_until < now()`), so the SLA is normally met without the scheduler. When the scheduler wins
the race against the poll loop, its re-claim stamps a fresh, un-heartbeated lease — but the
scheduler and the poll loop share one worker identity (§3.1), so the claim's self-owner arm lets
the live loop re-claim that self-owned lease immediately and drive the next step: the bounded
`duration-seconds` re-drive latency is removed (S16-31). The honest limit is the identity rule
behind it — the guarantee holds per process identity: two processes sharing one
`agentflow.worker.instance-id` could steal each other's live lease (the recovery scan only selects
expired leases, so the scheduler itself never touches a live self-leased run).

A plain-language caption: *worker 1 claims the run and heartbeats it; after it is killed the lease
expires and the recovery scheduler re-claims it — the epoch bump fences the dead owner. The
scheduler and the live poll loop share one worker identity, so the claim's self-owner fast path
lets the live loop re-claim the scheduler's fresh self-owned lease immediately — after which it
drives the next step.*

```mermaid
sequenceDiagram
    participant W1 as Worker 1
    participant DB as PostgreSQL (source of truth)
    participant R as Recovery scheduler
    participant W2 as Worker 2 (live poll loop)
    W1->>DB: claim(run): lease_owner=W1, epoch=1, lease_until=now+30s
    W1->>DB: heartbeat every 10s (lease_until pushed forward)
    Note over W1: worker killed / SIGTERM
    Note over DB: no heartbeat → lease_until < now()
    R->>DB: findExpiredLeaseRuns (lease_until < now, lease_owner set, non-terminal)
    R->>DB: claim(run): lease_owner=R-instance, epoch=2, lease_until reset (fresh, un-heartbeated)
    Note over DB: W1's epoch (1) ≠ bumped epoch (2) → W1 fenced
    Note over DB,W2: self-owner fast path — R and W2 share one worker identity, so the poll loop re-claims the fresh self-owned lease immediately
    W2->>DB: pollOnce: claim matches (epoch bumped again), drives next step
```

---

## 5. Checkpoints — reusing a completed step's result on recovery

When a step reaches `SUCCEEDED`, its result is persisted as a **checkpoint** so recovery can answer
"is this step's result still valid?" without re-executing it (the idempotency-key pattern of
`S07-01` extended to the *output* instead of the input; `S07-07`). Two columns on
`workflow_step_runs` carry it (migration [`V3_3_15__add_step_checkpoint_outputs.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_15__add_step_checkpoint_outputs.sql)):

- `output_schema_version` (nullable `TEXT`) — the version of the step's output schema when the
  output was produced. It is the "is the output still valid?" key.
- `output_inline` (nullable `TEXT`) — the redacted output itself, stored inline when small.

Redaction happens before the write (invariant 8 — secrets never land in a column); the length is
bounded to `agentflow.checkpoint.max-inline-bytes` (256 KiB by default); a value larger than that
is written to object storage and only `output_ref` is kept (the large-payload path, `S07-07`). A
`CHECK (output_inline IS NULL OR output_ref IS NULL)` enforces that the two are mutually exclusive
for a row. On recovery the seam (`workflowexecution.application.CheckpointAdapter`) reuses the
checkpoint only when the stored `output_schema_version` matches the step's current output-schema
version (invariant 13); a mismatch re-executes the step rather than serving a stale value. Reuse is
a recovery-time decision, independent of the transition itself.

### 5.1 Large-payload checkpoints — object storage and artifact cleanup

A large payload never reaches a column. The bytes are externalized through the object-storage port
(`storage`, provider-neutral) under the server-generated, tenant-scoped key
`checkpoints/<tenantId>/<runId>/<stepRunId>` (`CheckpointObjectKey` — the server-issued step-run id,
never a client-supplied filename or key; `ADR-024` rule 6), and the row keeps only the reference —
bucket, key, size, SHA-256 and content type — in `output_ref`. The provider-facing contract — five
operations, the error classification, the bounded retry policy — is
[`docs/storage/garage-s3.md`](../storage/garage-s3.md) (and the contract spec
[`object-storage.md`](object-storage.md)); the PostgreSQL row is authoritative for ownership and
the object is never the authorization source.

The two writes are sequenced **put-then-persist** — the upload is a network call and never holds a
pooled connection. On any failure after the put, the object is deleted **best-effort**
(`ADR-024` §9: no untracked object bytes persist); the cleanup fault is logged and never masks the
original failure, which is always rethrown so the worker can classify it. Neither write is
idempotent on purpose — the row write is the fencing record and the storage write is a
replace-on-repeat upsert. Checkpoint retention is the owner's lifecycle rule (`ADR-024` rule 8:
retained until the run reaches a terminal state and the checkpoint is no longer needed for
recovery — an application-side fix-up that deletes the object and clears `output_ref` is not yet a
shipped code path); the checkpoint is not deleted merely because a step is done, and no code path
in the worker does so today.

**Artifact cleanup rules.** A stray checkpoint object is **never** deleted by hand to "fix" a drift:
the row is authoritative for ownership; an orphan object is reconciled by the operator-visible
orphan sweep (`S10-02F`, landed for the document-originals prefix — `garage-s3.md` §9; the
checkpoint-prefix variant is not yet a shipped path), which reports and lets an operator
decide; and a row whose object is gone is reported honestly (a `get`/`head` miss), never silently
accepted. A checkpoint whose stored reference cannot be decoded, or whose bytes do not re-check
(truncated or hash-mismatched), is a failure, never a reusable checkpoint.

---

## 6. Attempt history — the crash window made diagnosable

An external call is not exactly-once, so the window between "the side effect began" and "the outcome
was recorded" is a zone of ambiguity. Two layers make it diagnosable without viewing the secret
payload (invariant 8):

- **`attempt_started_at` on `workflow_step_runs`** (migration [`V3_3_14__add_step_attempt_timestamps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_14__add_step_attempt_timestamps.sql),
  S07-06): set to `now()` when the step enters `RUNNING` (before the side effect), cleared to
  `NULL` on a terminal outcome, and left unchanged across a non-terminal working transition
  (`RUNNING → RETRY_WAIT`, `RUNNING → WAITING_FOR_APPROVAL`). A step row still `RUNNING` with a
  non-null marker but no terminal `workflow_events` row after the `RUNNING` transition is the
  **crash window**: the worker died mid-attempt, so the outcome is ambiguous and the attempt is
  re-claimed, never assumed to have failed.
- **`workflow_step_attempt_history`** (migration [`V3_3_16__create_step_attempt_history.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_16__create_step_attempt_history.sql),
  S07-14): one durable row per `(run_id, step_key, attempt)` — the `attempt` number (monotonic,
  `MAX + 1` on each retry), the `worker_instance`, the `outcome` (NULL while in flight),
  `started_at`/`finished_at`, the safe `error_class` token and a redacted `error_summary`. The table
  stores no `tenant_id`: tenant isolation flows through the parent run, so every read and write
  joins `workflow_runs` and filters by the parent's `tenant_id` (invariant 1). Writes join the single
  `@Transactional` step-writer (`RunStateMachineService`), so an attempt begins and concludes in the
  same transaction as the state change (invariant 3).

What the history shows (S07-16): an **in-flight** attempt has `outcome = NULL` (ambiguous, unknown);
a **concluded** ambiguous attempt (`RETRY_WAIT` / `provider_timeout`, or `FAILED` once the budget is
exhausted) carries its safe `error_class` and a redacted reason; the `attempt` counter,
`attempt_started_at` and the append-only `workflow_events` let an operator see *how many times* and
*when* the step ran — so a retry that re-executed the side effect is visible, and nothing is asserted
to have run exactly once.

---

## 7. Retryability — when a step is retried

A step failure is routed by the **error classifier** (`S07-11`) against the canonical `ErrorClass`
taxonomy (`common.ErrorClass`; `error-taxonomy.md`), which splits faults into **transient** (retry
with bounded backoff) and **permanent** (terminate):

| `ErrorClass` | HTTP | Retryable | Worker action |
|---|---|---|---|
| `transient_infra` | 503 | **Yes** | retry |
| `provider_rate_limit` | 429 | **Yes** | retry |
| `provider_timeout` | 504 | **Yes** | `RUNNING → RETRY_WAIT`, recorded as an ambiguous attempt |
| `validation` | 400 | No | terminate (`FAILED`) |
| `authentication` | 401 | No | terminate |
| `authorization` | 403 | No | terminate (tool-policy denial, S08) |
| `conflict` | 409 | No | terminate (stale lease / optimistic version) |
| `internal` | 500 | No | terminate (operator attention) |

Only transient classes route through `RETRY_WAIT` (`RUNNING → RETRY_WAIT → RUNNING`); permanent
classes go straight to `FAILED`. The **retry policy** (`workflowexecution.domain.RetryPolicy`,
`S07-10`) computes the capped, optionally-jittered exponential backoff; it never sleeps — the
deadline is materialized on the step row and checked on poll / re-claim instead of busy-looping
(invariant 10: the reference instant and jitter source are injected, so backoff is reproducible in
tests). The classifier decides *whether* to retry against the policy's *how*. The wiring itself —
the deadline write/clear contract and the re-drive trigger — is `S16-20`
([`ADR-032`](../adr/ADR-032-step-retry-redrive.md)), §7.1 below.

Configuration (all validated; an invalid combination fails boot via `RetryPolicy.of`):

| Parameter (key) | Default | Meaning |
|---|---|---|
| `retry.max-attempts` (`agentflow.worker.retry.max-attempts`) | `3` | Policy-level attempt bound. It does **not** cap step retries (`S16-20` D3): the step path is bounded by the per-run retry budget (`agentflow.execution.max-retries`, `S11-13`) + the time budgets. |
| `retry.base-delay-seconds` | `1` | Delay before the first retry (`multiplier^0`). Feeds the step's `RETRY_WAIT` deadline (`S16-20`). |
| `retry.multiplier` | `2.0` | Exponential growth factor (≥ 1.0). Feeds the step's `RETRY_WAIT` deadline (`S16-20`). |
| `retry.max-delay-seconds` | `60` | Every backoff is capped to this (≥ base delay). |
| `retry.jitter` | `true` | Full jitter applied (reduces a thundering herd). |

The backoff parameters (`base-delay-seconds`, `multiplier`, `max-delay-seconds`, `jitter`) now
compute the step's `RETRY_WAIT` deadline (`S16-20`, [`ADR-032`](../adr/ADR-032-step-retry-redrive.md)):
the faulting transition writes
`deadline = clock + delayMillisForAttempt(MAX(attempt))` into
`workflow_step_runs.next_action_at` (migration [`V3_3_33__add_step_next_action_at.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_33__add_step_next_action_at.sql)).
No `agentflow.worker.retry.*` overrides ship in `application*.yml` — the defaults above apply.

### 7.1 The deadline is durable — the re-drive (`S16-20`, [`ADR-032`](../adr/ADR-032-step-retry-redrive.md))

The Sprint-7 intent — "the worker stores the returned instant … and checks
`now >= nextAttemptTime` instead of busy-looping" — never landed: `RetryPolicy` was built for this
wiring, but no step path stored or checked a deadline, so a step parked in `RETRY_WAIT` was
invisible to every drive path and the run stayed `RUNNING` until a budget killed it. `S16-20`
closed the gap:

- **Deadline write/clear contract.** On a retryable fault the single transition service computes
  the deadline — injectable `Clock` + `RetryPolicy.delayMillisForAttempt(MAX(attempt) from the
  attempt history)` — and writes it in the **same conditional UPDATE** as the state:
  `workflow_step_runs.next_action_at` (nullable; non-NULL only while `status = 'RETRY_WAIT'`). Any
  transition leaving `RETRY_WAIT` (re-drive, or terminal) clears it. One transaction (invariants
  3/4). No index: per-run step cardinality is small and the existing `(run_id, created_at)` index
  covers the run join.
- **Trigger.** The worker's `reconcileDueRetries` pass on poll / re-claim — right after the `S16-04`
  orphan reconciliation ([`ADR-031`](../adr/ADR-031-step-reclaim-reconciliation.md)) and before the
  drive — re-drives exactly the due steps (`next_action_at <= now()`, tenant-scoped through the
  run) through the same transition service: `RETRY_WAIT → RUNNING`, fenced on the claimed
  `lease_epoch` (invariant 5; a stale owner is refused `409` before any write, contained + logged),
  event `step.retry-due`, fresh attempt in history, handler executed inline. A repeat is an
  idempotent no-op (invariant 3). There is no per-step attempt cap (D3): the per-run retry budget
  (`agentflow.execution.max-retries`) + time budgets bound the loop.
- **Lease release after a quiescent drive (D2).** When a successful drive ends quiescent with the
  run still `RUNNING` (a backoff still waiting), the worker releases the run lease via the existing
  fenced `releaseLease` (owner + epoch; precedent: the approval pause) — so a parked run is
  immediately claimable and **re-drive latency ≈ poll interval, not lease duration** (spike-measured:
  a parked run held its lease 3172 ms under tuned props; fenced release → immediate re-claim,
  epoch 1→2).
- **At-least-once, never exactly-once.** A re-driven step whose side effect already ran may execute
  twice after a crash (invariant 3, [`ADR-003`](../adr/ADR-003-at-least-once-idempotency.md)): the
  attempt history + the `step.retry-due` event make the repeat visible. No live-stack verification
  seam exists (spike M5) — acceptance is proved at the unit + integration-test tiers only.

---

## 8. Cancel — two-phase, cooperative, one-way

Cancellation is **two-phase and one-way** (invariant 4): a cancel never completes the run instantly.
It first moves the run to `CANCEL_REQUESTED` (a visible "cancellation in flight" signal for the
worker and recovery job) and then to the terminal `CANCELLED`. Any of the three reachable
non-terminal states (`QUEUED`, `RUNNING`, `WAITING_FOR_APPROVAL`) can cancel into
`CANCEL_REQUESTED`, which has a single outgoing edge (`→ CANCELLED`); the enum's
`RETRY_WAIT → CANCEL_REQUESTED` edge has no producer (the run never sits in `RETRY_WAIT` —
retry backoff is step-level, §7.1).

**Draining is cooperative, and a completed result is preserved.** When `CANCEL_REQUESTED` completes
to `CANCELLED`, the worker drains rather than interrupting mid-flight: it cancels only the
not-yet-started steps (`PENDING`/`READY`/`RETRY_WAIT` → `CANCELLED`, including the
`RETRY_WAIT → CANCELLED` edge so a run parked in retry-backoff can still be cancelled) and **leaves
every already-completed step untouched** — a completed step is terminal and its result/output is
never overwritten. The run closes to `CANCELLED` once every step is terminal. This backs the
`S07-12` acceptance: cancellation never erases a completed result.

A `HUMAN_APPROVAL` gate **releases the run's lease** while it waits (run-state-machine.md §3,
step-state-machine.md §3), so a paused run is not a live owner and its lease does not need a
heartbeat; when it resumes (`run.approved`, idempotent, keyed by `Idempotency-Key`) a worker
re-claims it.

---

## 9. Ambiguous external calls — no exactly-once

An **external call** whose side effect *may have completed but whose response was lost* has an
**ambiguous outcome**: neither a clean `SUCCEEDED` nor a decided `FAILED`. `S07-16` makes the policy
explicit — the engine does **not** treat such a call as exactly-once (`ADR-003`, invariant 6); it
**marks the attempt, keeps it visible in `workflow_step_attempt_history`, and re-claims it** rather
than assuming it failed. Two distinct causes, both recorded in history:

1. **Handler-observed timeout** — the side effect *may* have completed, the call exceeded its
   timeout, and the handler surfaced `ErrorClass#PROVIDER_TIMEOUT`. The classifier treats it as
   transient/retryable, so the worker concludes `RUNNING → RETRY_WAIT` with `error_class =
   provider_timeout` — that recorded row *is* the ambiguous attempt made visible (safe category,
   never the secret payload).
2. **Worker crash mid-attempt** (the crash window, S07-06) — the step stays `RUNNING` with
   `attempt_started_at` set and no terminal `workflow_events` row; the attempt-history row has
   `outcome = NULL` (in flight). The stale-run recovery scheduler re-claims the run (`ADR-011`) and
   a fresh, monotonic attempt (`MAX + 1`) begins (`S07-14`).

**Retry is defined per the tool's idempotency** (resolved by the tool layer, `S08`). An idempotent
external call (a read, or a write deduped by a stable `Idempotency-Key`) is safe to re-run; a
non-idempotent external call (a debit, an approve, any state-changing action without a dedup key)
has an ambiguous outcome that must be **resolved, not blindly retried** — via the tool's own
idempotency key / checkpoint / operator decision. Until the tool registry carries per-tool
idempotency metadata (`ToolDescriptor.retryPolicy` / idempotency, risk class `EXTERNAL_SIDE_EFFECT`,
`S08`), the worker marks the attempt and surfaces it in history; the operator inspects the attempt
before deciding.

---

## 10. Verification — the kill/restart test

The whole model is verified by a controlled real-PostgreSQL fault-injection test,
`WorkflowWorkerCrashRecoveryIT` (`integrationTest`, `S07-15`): one Testcontainers
`pgvector/pgvector:0.8.6-pg18` instance, the project migrations applied, and the beans the worker
path touches wired against real SQL with real lease/fencing — no Kafka, Keycloak or Spring context.

The scenario: a run with a single `BLOCK` node; **worker 1** claims it and blocks inside the step
handler (its heartbeat keeps `lease_until` alive); the persisted `RUNNING` run plus the `RUNNING`
step are the crash window; the worker is then **killed** by stopping its heartbeat scheduler
(`WorkflowWorker#destroy`), so `lease_until` stops advancing and expires `duration-seconds` later;
**worker 2** is raised and its `pollOnce` re-claims the expired lease. The test asserts the
fault-injection result — `lease_owner` moved to worker 2, `lease_epoch` fenced (bumped), `lease_until`
renewed into the future, the run still `RUNNING` (not lost) — and the `S07-15` acceptance: the
re-claim happens within 60 s of the lease expiry. The assertion is a **lease re-claim** (ownership
transfer fenced by `lease_epoch`), not a re-drive to completion: the state machine has no
`RUNNING → RUNNING` edge, so the run's ownership — not a second forward transition — is what
recovery proves.

---

## 11. Related

- **Lease model (the decision)** — [`ADR-011-workflow-run-lease.md`](../adr/ADR-011-workflow-run-lease.md)
  (`S07-01`); the `S07-02`…`S07-09` work that implements it.
- **Retry re-drive (the decision)** — [`ADR-032-step-retry-redrive.md`](../adr/ADR-032-step-retry-redrive.md)
  (`S16-20`): the drive-loop trigger, the step-level deadline column and the lease release after a
  quiescent non-terminal drive (§7.1).
- **Run / step state machines** — [`run-state-machine.md`](run-state-machine.md) (`S05-01`),
  [`step-state-machine.md`](step-state-machine.md) (`S05-02`).
- **Single transition service** — [`error-taxonomy.md`](error-taxonomy.md) (retry vs permanent) and
  the `workflowexecution.application` transition service (`S05-11`).
- **Canonical vocabulary** — [`docs/domain-glossary.md`](../domain-glossary.md) §5 (run, step,
  lease, checkpoint, attempt).
- **Operator recovery** — [`docs/runbooks/workflow-recovery.md`](../runbooks/workflow-recovery.md)
  (stuck runs, diagnostics, safe recovery).
- **Large-payload checkpoints (object storage)** — [`docs/storage/garage-s3.md`](../storage/garage-s3.md)
  (the checkpoint key convention, the five-operation contract, the cleanup/orphan rule) and the
  contract spec [`object-storage.md`](object-storage.md).
- **Module public API** — [`module-api.md`](module-api.md); **module ownership** —
  [`module-map.md`](module-map.md).
- **Migration** — [`V3_3_6__create_workflow_runs_and_steps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_6__create_workflow_runs_and_steps.sql),
  [`V3_3_13__add_lease_until_index.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_13__add_lease_until_index.sql),
  [`V3_3_14__add_step_attempt_timestamps.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_14__add_step_attempt_timestamps.sql),
  [`V3_3_15__add_step_checkpoint_outputs.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_15__add_step_checkpoint_outputs.sql),
  [`V3_3_16__create_step_attempt_history.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_16__create_step_attempt_history.sql),
  [`V3_3_33__add_step_next_action_at.sql`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_33__add_step_next_action_at.sql).
