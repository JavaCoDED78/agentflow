# Runbook — Workflow run recovery

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Task:** `S07-17`
> **Upstream reference:** `run-state-machine.md` (statuses + transitions),
> `step-state-machine.md` (`HUMAN_APPROVAL`/`WAITING_FOR_APPROVAL` lease release),
> `error-taxonomy.md` (`error_class` + retry decision),
> `durable-execution.md` (lease + fencing + recovery model),
> `ADR-011-workflow-run-lease.md` (lease ownership + fencing).

This runbook is for on-call engineers diagnosing a run that is stuck, crashed, or
failed. It is **operational**, not architectural: it says what to look for, how to
confirm what happened, and what to do about it. The engineering model behind it is
in [`durable-execution.md`](../architecture/durable-execution.md).

## 1. Before you touch anything: recovery is automatic

A run is designed to recover itself. Three safety nets work together without
operator action:

1. **Worker drain on shutdown** — when a worker stops (deploy, restart, kill), it
   drains its current step and then **stops heartbeating**. The run lease expires.
2. **Lease expiry** — once `lease_until < now()`, no worker will touch that run
   (fencing by `lease_epoch`), so the crash window is closed.
3. **Recovery scheduler** — `WorkflowRecoveryScheduler` re-claims runs whose lease
   expired; the run stays `RUNNING` (a new worker inherits the lease and resumes it).

Because of this, **most runs fix themselves within ~35 s** (lease lifetime
`duration-seconds` = 30 s + recovery scan `recovery-fixed-rate-ms` = 5 s, default
config). Do not intervene on a run that is still `RUNNING`. Check metrics and logs
first (§2–3); only act if it does not move.

The automatic path above is **verified, not aspirational**: the S07-15 kill/restart
fault-injection test (`WorkflowWorkerCrashRecoveryIT`, `integrationTest`) kills a
worker that holds a run mid-step, waits for the lease to expire, raises a second
worker and asserts the re-claim — ownership transfer fenced by `lease_epoch` — within
60 s of the lease expiry (see `durable-execution.md` §10). If a deploy shows the
`recovery pass reclaimed ...` line for a run that was in flight, that IS the verified
path working, not an anomaly.

The one case that does **not** recover on its own is a run parked in
`WAITING_FOR_APPROVAL` — it is waiting for a decision from outside the engine (§6).
A retry backoff is **not** such a case: since `S16-20`/`ADR-032` the backoff is
step-level — the faulted step parks in `RETRY_WAIT` with its `next_action_at`
deadline while the run stays `RUNNING`, and an elapsed deadline is re-driven
automatically at the next poll / re-claim (§6). A run never sits in a run-level
`RETRY_WAIT` — that enum edge exists but has no producer (`run-state-machine.md`,
guards 5–6).

## 2. What an operator sees

### Metrics

| Metric | Type | Meaning | Where to look |
|---|---|---|---|
| `agentflow.workflow.recoveries` | Counter | Increments **once per successful re-claim** by the recovery scheduler. A rising value = the scheduler is healthy and reclaiming stale runs (`S07-09`). | Metrics dashboard (`agentflow.*`, no run/tenant label — invariant 9) |
| Run lease health | Gauge / per-tenant view | `RUNNING` runs whose `lease_until` is approaching `now()` — heartbeats stopped, the worker may be dead | `workflow_runs` table, §4 |
| Failed heartbeats | per-process counter | Rejected run heartbeats (lost lease) surfaced by the worker loop | `RunHeartbeatService#failedHeartbeats()` |

> Metric labels never carry `tenantId`, `runId`, or other high-cardinality values
> (invariant 9). Identify a run by its `runId` in **traces/logs/tables**, not in
> metric labels.

### Logs

| Component | Line you will see | Meaning |
|---|---|---|
| Recovery scheduler | `recovery pass reclaimed N stale run(s)` | Scheduler re-claimed `N` runs. Look here after a deploy/kill — a positive count is the run being recovered. |
| Recovery scheduler | `recovery pass failed; it will be retried on the next cadence` | The recovery pass threw; it retries automatically. If this repeats, the scheduler is unhealthy. |
| Worker lifecycle (start) | `workflow worker poll loop started for N tenant(s)` | Worker is live and polling. |
| Worker lifecycle (shutdown) | `worker poll loop did not drain within X ms; the in-flight run lease is left to expire (heartbeat stopped) so recovery re-claims it` | **Normal** on shutdown. The lease is deliberately left to expire so recovery re-claims. |
| Worker lifecycle (drain) | `workflow worker poll loop drained and stopped; in-flight run lease is not extended (heartbeat stopped) for {tenants}` | **Normal** clean shutdown — no more heartbeats, lease will expire. |
| Worker (heartbeat) | `heartbeat for run X rejected: <reason>` (logged at DEBUG) | A run heartbeat was rejected (lost lease). Transient during restart; if repeated for an active run, investigate. |

If you see the shutdown/drain lines after a deploy, **do not panic** — that is the
run lease being handed off. Look for the `recovery pass reclaimed ...` line on the
next worker that comes up.

---

## 3. Fast triage (do this first)

1. **Look at the run in the API** — `GET /api/v1/runs/{runId}`.
   Note `status`, `attempt`, and `createdAt`.
2. **Is it `RUNNING` with a fresh lease?** Let it run. Watch `agentflow.workflow.recoveries`
   rise — the run is either progressing or about to be recovered.
3. **Has it been `RUNNING` past the lease lifetime (~30 s) with a stale lease?** → §5.
4. **Is it `WAITING_FOR_APPROVAL`?** → §6 (it is parked, not crashed). A `RUNNING` run
   whose step sits in step-level `RETRY_WAIT` is in retry backoff — also §6 (an elapsed
   backoff re-drives on its own).
5. **Is it `FAILED`?** → §7 (retry policy exhausted).

---

## 4. Diagnostic queries (PostgreSQL)

All queries are **tenant-scoped** (`tenant_id = ?`). A run is read by the pair
`(tenantId, runId)`; another tenant's run is indistinguishable from a missing one.

**Run-level lease snapshot** — confirm ownership and how stale it is:

```sql
SELECT id, status, attempt, version,
       lease_owner, lease_epoch, lease_until,
       lease_until < now() AS lease_expired
FROM   workflow_runs
WHERE  tenant_id = ? AND id = ?;
```

(The run-level `next_action_at` column is legacy and always `NULL` — documented drift
since `S16-20`; the live retry deadline is per-step, `workflow_step_runs.next_action_at`,
in the step history below.)

**Has recovery re-claimed this run?** Compare `lease_owner`/`lease_epoch` with the
attempt history (§ below). A bumped `lease_owner`/`lease_epoch` means a worker took
over after a crash (`lease_epoch` fencing, invariant 5).

**Step history** — which step, how many attempts, status, where the attempt began.
Tenant isolation flows through the parent run (`workflow_step_runs` has no
`tenant_id`, so join to `workflow_runs`):

```sql
SELECT s.step_key, s.status, s.attempt, s.attempt_started_at,
       s.next_action_at   -- retry deadline while the step sits in RETRY_WAIT (S16-20)
FROM   workflow_step_runs s
JOIN   workflow_runs r ON r.id = s.run_id
WHERE  r.tenant_id = ? AND s.run_id = ?;
```

**Per-attempt execution history** — start/finish, worker instance, safe error
category (redacted, no secret payload). Duration is `finished_at - started_at`,
computed by the reader, so it is not a column:

```sql
SELECT attempt,
       worker_instance,
       outcome,
       started_at,
       finished_at,
       error_class,       -- taxonomy token (e.g. provider_timeout, transient_infra)
       error_summary      -- redacted, secret-free
FROM   workflow_step_attempt_history h
JOIN   workflow_runs r ON r.id = h.run_id
WHERE  r.tenant_id = ? AND h.run_id = ?
ORDER BY attempt;
```

**Event log** — the ordered history of run/step events (created by `S05-09`):

```sql
SELECT event_type, occurred_at
FROM   workflow_events
WHERE  tenant_id = ? AND run_id = ?
ORDER BY occurred_at;
```

**Checkpoint payload state** — a step's output larger than the inline bound lives in object
storage, never in a column; the row keeps only the reference. Check which steps hold an external
checkpoint and verify the reference decodes before assuming the checkpoint is reusable:

```sql
SELECT s.step_key,
       s.output_schema_version,
       CASE WHEN s.output_inline IS NOT NULL THEN 'inline'
            WHEN s.output_ref    IS NOT NULL THEN 'external'
            ELSE 'none' END AS checkpoint_kind,
       s.output_ref
FROM   workflow_step_runs s
JOIN   workflow_runs r ON r.id = s.run_id
WHERE  r.tenant_id = ? AND s.run_id = ?;
```

An `external` row points at `checkpoints/<tenantId>/<runId>/<stepRunId>` in Garage — the key is
server-generated from the step-run id (`CheckpointObjectKey`, never a client value), and the
stored `output_ref` decodes to bucket/key/size/SHA-256/content-type. A row whose reference cannot
be decoded, or whose bytes fail the checksum re-verification, is **not** a reusable checkpoint —
recovery re-executes the step rather than trusting it. If the object is gone while the row is live,
the consumer reports the loss honestly (a `get`/`head` miss); this is not a reason to hand-delete
anything — see the cleanup rules below.

**Artifact cleanup rules (checkpoints).** Two facts, both enforced in code:

1. **Never delete a checkpoint object by hand** to "fix" a drift. The PostgreSQL row is authoritative
   for ownership; an orphaned object is reconciled by the operator-visible orphan sweep
   (`S10-02F` — landed for the document-originals prefix, see `docs/storage/garage-s3.md` §9;
   the checkpoint-prefix variant is not yet a shipped path), which reports and lets an
   operator decide. Deleting objects by hand is not a supported recovery action.
2. **Retention is the owner's lifecycle rule** (`ADR-024` rule 8): a checkpoint is retained until
   the run reaches a terminal state and the checkpoint is no longer needed for recovery — the
   application-side fix-up that deletes the object and clears `output_ref` is **not yet a shipped
   code path**. Today the worker deletes an object only in the best-effort compensation path after
   a failed put-then-persist (`CheckpointAdapter`, `ADR-024` rule 9), never as a terminal-state sweep.
   If a checkpoint object is stale or orphaned, report it — do not delete it.

---

## 5. Diagnose: run stuck in `RUNNING`

A run in `RUNNING` past the lease lifetime (~30 s) with no recovery usually means one
of:

- **Worker was mid-step when it died.** The step attempt did not finish, the lease
  expired, and recovery has not yet re-claimed it. Confirm with §4: if
  `lease_expired = true` and no fresh `lease_owner`/`lease_epoch`, recovery is
  pending — it arrives on the next scheduler pass (~35 s default; ≤60 s in the test config). Watch
  `agentflow.workflow.recoveries` rise. When the re-claim happens, the re-claiming worker
  **reconciles the orphaned in-flight steps** (`ADR-031`): each `RUNNING`/`READY` step of the run
  is re-queued to `PENDING` (`step.requeued` rows in `workflow_events`; the killed attempt is
  concluded `INCOMPLETE` in the attempt history) and the resolver re-drives it — the run resumes
  to `SUCCEEDED` instead of hanging. A `RUNNING` step still in flight *after* a re-claim was
  observed (fresh `lease_owner`) points at a refused re-queue (stale epoch / lost race): the next
  re-claim retries it.
- **Recovery scheduler is down.** If `agentflow.workflow.recoveries` is flat and you
  repeatedly see `recovery pass failed; it will be retried on the next cadence`, the
  scheduler is unhealthy. Restart the worker/scheduler process; it re-claims on the
  next pass.
- **A step is genuinely hanging** (slow external tool, provider stall). If
  `attempt_started_at` is far older than `lease_until` and the worker is alive, the
  step call has no timeout configured or exceeded it. Confirm the step is real
  (`workflow_step_runs`) and the worker process is up (see §2 logs).

**Action:**

1. Watch for ~35 s — most recover automatically: the run stays `RUNNING` (re-claimed
   by a new worker), the orphaned in-flight steps are re-queued (`step.requeued`)
   and the run resumes to `SUCCEEDED`. Verify with `workflow_events`
   (`step.requeued` rows) and the attempt history (the killed attempt shows
   `INCOMPLETE` — the ambiguous outcome is recorded, never assumed successful).
2. If still stuck after recovery should have fired and the worker is up → check the
   step's external dependency (provider/tool latency), not the run itself.
3. If the run has no worker alive and the lease is stale and it will not recover →
   force re-claim (§8). **Do not** edit the run row directly.

---

## 6. Diagnose: run parked in `WAITING_FOR_APPROVAL` — or a step in retry backoff

This is **not a crash** — the engine is intentionally waiting: for an approval decision,
or for a step's retry backoff to elapse.

- **`WAITING_FOR_APPROVAL`** — a `HUMAN_APPROVAL` step is waiting for a decision from
  an external approval system (identity provider / approval UI). The run lease is
  released (`lease_owner` cleared, heartbeat stopped). It resumes **only** when an
  approval event arrives; the run re-enters `RUNNING` and resumes. Until then it will
  look "stuck" — that is the expected state. **Fix the approval, not the run.**
- **Retry backoff (step-level `RETRY_WAIT`, `S16-20`/`ADR-032`)** — a step failed with
  a retryable error (the error taxonomy decides retryable vs permanent) and parked in
  `RETRY_WAIT` with its backoff deadline in `workflow_step_runs.next_action_at`. The
  **run stays `RUNNING`** — a run never sits in a run-level `RETRY_WAIT` (the enum edge
  exists but has no producer, `run-state-machine.md` guards 5–6). After a quiescent
  drive the worker releases the run lease, so a parked run is claimable again promptly;
  the worker re-drives exactly the steps whose deadline elapsed (`next_action_at <=
  now()`, a `step.retry-due` event). A step whose deadline is still in the future is
  **not yet due** — it stays parked until a poll after `next_action_at`. Transient;
  no action.

**Check:** for a paused approval the lease is **released** — `lease_owner`/`lease_until`
are `NULL`, so `lease_expired` reads `NULL` rather than `true` — and
`status = WAITING_FOR_APPROVAL` is fine. A retry backoff shows the run as `RUNNING`
with a step in `RETRY_WAIT` (§4 step history). If the approval was already given but
the run never resumed, the approval event may have been dropped — check the
inbox/outbox (the events catalog, `../architecture/events/README.md`), then §9.

---

## 7. Diagnose: run in `FAILED` (retry policy exhausted)

A run reaches `FAILED` when every step attempt failed and the retry policy ran out
of attempts. **Retry decision comes from the `error_class`** (`error-taxonomy.md`):
only transient faults (`transient_infra`, `provider_rate_limit`, `provider_timeout` — the
retryable `ErrorClass` tokens) retry;
others terminate immediately.

1. Look at `workflow_step_attempt_history` (§4). Read `outcome`, `error_class`,
   `finished_at`, `started_at` for the last attempt. `error_summary` is redacted — the secret
   payload is never in the history. `finished_at` − `started_at` is the attempt duration.
2. Classify:
   - **Transient** (`transient_infra`, `provider_rate_limit`, `provider_timeout`): the run already
     exhausted its retries. A new run or a manual retry (below) will likely succeed
     if the underlying fault cleared.
   - **Terminal** (bad input, validation, non-5xx provider error): retrying will not
     help. Fix the input/step, then resubmit.
3. **Ambiguous external outcome** (`provider_timeout` where the side effect *may*
   have completed): per `ADR-003` / invariant 6, this is **not** exactly-once. The
   attempt is recorded with its safe category; its retry follows the tool's
   idempotency (the tool registry's risk class + retry metadata). Idempotent tools may be
   re-run; non-idempotent ones are resolved, never blindly retried.

**Action:** retry manually only for transient faults and only if idempotency allows
(§8). For terminal failures, correct the input and resubmit.

---

## 8. Acting: cancel, retry, or force a lease

### Cancel a run (operator request)

```
POST /api/v1/runs/{runId}/cancel
```

Returns **`202 CANCEL_REQUESTED`**. Cancellation is cooperative: the run moves to
`CANCEL_REQUESTED` (a visible "cancellation in flight") and then drains to `CANCELLED`
as a running worker checks the signal and exits at the next safe point
(`run-state-machine.md`). No direct row edit.

### Retry a failed run (transient faults only)

- **Preferred:** submit a **new run** (idempotent create under `Idempotency-Key`,
  `S06-06`) with the corrected input.
- **In place:** only if the failed step was idempotent (see the tool's idempotency
  contract — the registry risk class + retry metadata) and the fault looks cleared. Do not
  blind-retry a non-idempotent step.

### Force a lease re-claim (last resort — scheduler down)

> Do this **only** when the run is not terminal (`SUCCEEDED`/`FAILED`/`CANCELLED`)
> and the recovery scheduler is confirmed down. Prefer restarting the worker; a
> live scheduler will re-claim on its next pass. This also makes the scheduler pick
> the run up again automatically.

```sql
UPDATE workflow_runs
SET    lease_owner  = 'operator-<initials>-manual-reclaim',
       lease_epoch  = lease_epoch + 1,   -- fence any dead worker (invariant 5)
       lease_until  = now() + interval '60 seconds'
WHERE  tenant_id = ?
  AND  id = ?
  AND  status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED');
```

Rows affected `= 1` means the lease was taken over; a worker re-claims the run
(`RUNNING`) and resumes it. Rows affected `= 0` means the run is terminal, already
owned by a live worker, or a concurrent claim won — stop.

### Force a terminal state (absolute last resort)

If a run is permanently wedged (no worker, scheduler down, lease already stale) and
you have confirmed no worker will recover it, an operator may mark it terminal so the
system stops tracking it. Prefer the cancel API (§8) first. Only as a last resort:

```sql
UPDATE workflow_runs
SET    status = 'FAILED',
       version = version + 1
WHERE  tenant_id = ?
  AND  id = ?
  AND  status IN ('RUNNING', 'WAITING_FOR_APPROVAL', 'CANCEL_REQUESTED');
```

Manual row edits are a **runbook action, not a code path** — record why in the
incident, and confirm the change with the `workflow_events` log. Never edit the row
to bypass the state machine in normal operation. (The list above excludes
`RETRY_WAIT`: a run never holds it — the enum edge has no producer,
`run-state-machine.md`.)

---

## 9. Acting: run did not resume after an approval

If an approval was granted but the run stays `WAITING_FOR_APPROVAL`:

1. Confirm the approval actually reached the system — check the inbox/outbox and the
   event log (`workflow_events`, §4; the events catalog).
2. If the approval decision is recorded but the run did not transition, the resume did
   not fire. The resume is driven by the decision itself — `run.approved` moves the run
   and the step back to `RUNNING` (`ApprovalService`; `step-state-machine.md` guard 11)
   — **not** by a worker re-poll: a worker that claims a `WAITING_FOR_APPROVAL` run
   deliberately skips it and releases the lease (`WorkflowWorker`). Restarting the
   worker will not resume the run — escalate (§10): the decision path or the
   transition failed.
3. If the approval event is missing, coordinate with the approval system — the event
   was never delivered (at-least-once, not exactly-once; a duplicate is safe, a gap
   is not — the events catalog).

---

## 10. When to escalate

| Signal | Likely cause | Action |
|---|---|---|
| `agentflow.workflow.recoveries` flat, no recovery after ~35 s on a `RUNNING` run with a stale lease | Recovery scheduler down | Restart the worker/scheduler process; re-claim (§8) |
| `recovery pass failed; ... retried on the next cadence` repeats | Scheduler loop error | Restart; open an incident if it persists |
| Heartbeats rejected for a long-lived active run (not during a deploy) | Lease lost unexpectedly / worker stuck | Check worker process + the step's external dependency |
| Run stuck `WAITING_FOR_APPROVAL` with no approval decision | Waiting on external approver | Fix the approval; not an engine fault |
| Repeated `FAILED` across many runs on the same step | Systemic transient fault (provider/dependency) | Triage the dependency, not individual runs |

---

## 11. Reference: identifiers used in this runbook

| Concept | Identifier / where it lives |
|---|---|
| Run statuses | `QUEUED, RUNNING, WAITING_FOR_APPROVAL, RETRY_WAIT, SUCCEEDED, FAILED, CANCEL_REQUESTED, CANCELLED` — `run-state-machine.md`. The run-level `RETRY_WAIT` edge is enum-defined with **no producer** (`S16-20`/`ADR-032`) — retry backoff is step-level |
| Step statuses | `PENDING, READY, RUNNING, WAITING_FOR_APPROVAL, RETRY_WAIT, SUCCEEDED, FAILED, SKIPPED, CANCELLED` — `step-state-machine.md` |
| Lease fields | `workflow_runs.lease_owner, lease_epoch, lease_until, version` — `ADR-011`, `durable-execution.md`. The run-level `next_action_at` column is legacy and always `NULL` (documented drift, `S16-20`); the live retry deadline is `workflow_step_runs.next_action_at` (`V3_3_33`) |
| Run lease lifetime | `agentflow.worker.lease.duration-seconds` (default 30); heartbeat `agentflow.worker.lease.heartbeat-interval-seconds` (default 10, rule `interval <= duration / 3`); test-config bound `duration + recovery-interval <= 60` (S07-15 criterion, `WorkerLeaseProps`) |
| Retry policy | `agentflow.worker.retry.*` — `max-attempts` (default 3), `base-delay-seconds` (default 1), `multiplier` (default 2.0), `max-delay-seconds` (default 60), `jitter` (default true); `WorkerRetryProps` feeds the `RetryPolicy` bean (`WorkflowWorkerConfiguration`, S07-10), which drives the step backoff deadline (`workflow_step_runs.next_action_at`, S16-20). Distinct from the `agentflow.outbox.publisher.*` block in `application.yml` (the S06-07 polling publisher) |
| Recovery cadence | `agentflow.worker.recovery-fixed-rate-ms` (default 5000 ms = 5 s) — the `@Scheduled` binding on `WorkflowRecoveryScheduler` (`WorkerProps`); typed twin `agentflow.worker.lease.recovery-interval-seconds` (default 5 s, `WorkerLeaseProps`) documents the same interval and is what the lease integration tests tune |
| Recoveries metric | `agentflow.workflow.recoveries` (Counter, no run/tenant label) |
| Run snapshot API | `GET /api/v1/runs/{runId}` → `200 RunDto {id, workflowVersionId, status, attempt, createdAt}` |
| Step attempts API | `GET /api/v1/runs/{runId}/attempts` → `200 AttemptRecord[] {attempt, stepKey, workerInstance, outcome, startedAt, finishedAt, durationSeconds, errorClass, errorSummary}` |
| Cancel API | `POST /api/v1/runs/{runId}/cancel` → `202 CANCEL_REQUESTED` |
| Retry decision | `error_class` token (transient → retry, else terminate) — `error-taxonomy.md` |
| Exactly-once policy | `ADR-003`, invariant 6 — tool idempotency (registry risk class + retry metadata) |
| Large checkpoint payload | `checkpoints/<tenantId>/<runId>/<stepRunId>` in Garage (not in the row — ref in `workflow_step_runs.output_ref`); key = `CheckpointObjectKey`; `S10-02F` orphan sweep covers the document-originals prefix only (not yet built for checkpoints), `docs/storage/garage-s3.md` §9 |
| Kill/restart verification | `WorkflowWorkerCrashRecoveryIT` (`integrationTest`, S07-15) — re-claim within 60 s of lease expiry |
| Retry re-drive verification | `WorkflowWorkerRetryRedriveIT` (`integrationTest`, S16-20) — a not-yet-elapsed backoff is left untouched; an orphaned `RETRY_WAIT` step is re-driven on re-claim and the run completes; a stale-epoch write is refused; a double re-drive is idempotent |

---

## Verification

Statically verified claim-by-claim against code, configuration, migrations and tests
(task `S16-13`, decision D1 — no live drills; Docker off). Pointers are `file:line`
anchors resolved on 2026-12-21 on branch `feat/s16-13-runbooks-verification`.

| Step / claim | Status | Evidence / reason |
|---|---|---|
| §1 recovery model — drain stops heartbeats, the lease expires, the scheduler re-claims; the run stays `RUNNING` | verified — `WorkerLifecycle.java:91,140,145`; `WorkflowRecoveryScheduler.java:167-175` | The drain/shutdown lines release the lease path; the scheduled pass re-claims expired-lease runs and logs the reclaimed count. |
| §1 "~35 s" self-heal bound (lease 30 s + scan 5 s, defaults) | verified — `WorkerLeaseProps.java:21-23` (duration-seconds default 30); `WorkerProps.java:72-74` (recovery-fixed-rate-ms default 5000) | 30 s + 5 s = ~35 s under default config. |
| §1/§11 kill/restart verification — re-claim within 60 s of lease expiry | verified — `WorkflowWorkerCrashRecoveryIT.java:52,223,336-340`; `durable-execution.md:522` (§10) | The IT kills the lease holder mid-step, raises a second worker, asserts the fenced re-claim ≤ 60 s (S07-15 criterion). |
| §1/§3/§6/§8 run-level `RETRY_WAIT` narrative (divergence #4 — fixed in place) | verified — `run-state-machine.md:30,69-72`; `V3_3_33`; `WorkflowWorker.java:568,655,688`; `WorkflowStepRunRepository.java:248-254`; `RunStateMachineService.java:661,702,806,992`; `ADR-032` | Retry backoff is step-level since `S16-20`: an elapsed `next_action_at` is re-driven at poll/re-claim (`step.retry-due`); a future deadline is not yet due; a run never sits in run-level `RETRY_WAIT` (enum edge, no producer). |
| §2 metrics — `agentflow.workflow.recoveries` (one increment per re-claim), failed heartbeats | verified — `TelemetryCatalogue.java:101`; `WorkflowRecoveryScheduler.java:69,100-105`; `RunHeartbeatService.java:49,87` | Counter + per-process failedHeartbeats; no run/tenant labels (invariant 9). |
| §2 log lines (all six) | verified — `WorkflowRecoveryScheduler.java:172,175`; `WorkerLifecycle.java:91,140,145`; `WorkflowWorker.java:1612` | The heartbeat-rejected line is emitted at DEBUG (noted in the table). |
| §3/§8/§11 API paths + DTO shapes | verified — `WorkflowRunController.java:63,275,335,549`; `RunDto.java:20-21`; `AttemptRecord.java:18-25` | `GET /api/v1/runs/{runId}`, `GET .../attempts`, `POST .../cancel` (202); the DTO field lists match the records exactly. |
| §4 run-snapshot SQL columns | verified — `V3_3_6:36-39` (lease_owner, lease_until, lease_epoch, next_action_at) | The run-level `next_action_at` exists but is dead (always NULL — documented drift, devlog sprint-16 §S16-20 honest limits); removed from the query in place, with a note. |
| §4 step-history SQL | verified — `V3_3_6` (workflow_step_runs, no tenant_id — join via parent); `V3_3_14:20` (attempt_started_at); `V3_3_33:23` (step next_action_at) | The step-level deadline column was added to the query in place. |
| §4 attempt-history SQL | verified — `V3_3_16:38-42` (worker_instance, outcome, error_class; started_at/finished_at/error_summary) | Duration is reader-computed (no column) — matches the runbook. |
| §4 event-log SQL | verified — `V3_3_7` (workflow_events: tenant_id, run_id, event_type, occurred_at) | Columns exist. |
| §4 checkpoint payload SQL + key format | verified — `V3_3_15` (output_schema_version, output_inline); `V3_3_6:95` (output_ref); `CheckpointObjectKey` | Key `checkpoints/<tenantId>/<runId>/<stepRunId>` is server-generated. |
| §4 cleanup rules | verified — `garage-s3.md:469,486-489` (§9, S10-02F orphan sweep — document-originals prefix); `ADR-024:155` (rule 8), `:171` (rule 9) | The terminal-state checkpoint fix-up is not a shipped code path (rule 8); best-effort compensation delete is rule 9 (citation aligned in place). |
| §5 re-claim reconciliation | verified — `ADR-031`; `RunStateMachineService.java:616` (step.requeued); `AttemptRecord` (INCOMPLETE outcome); devlog sprint-16 §S16-04 (`:560,586`) | The re-claiming worker re-queues orphaned RUNNING/READY steps; the killed attempt concludes INCOMPLETE. |
| §6 approval pause — lease released; resumes only on the decision | verified — `WorkflowRunRepository.java:152-157` (releaseLease NULLs lease_owner/lease_until); `WorkflowWorker.java:538-539`; `ApprovalService.java:89,490,499-501` | Check line fixed in place: a released lease reads `lease_expired = NULL`, not `true`. |
| §7 retry-decision tokens | verified — `ErrorClass.java:58,61-62,65` (retryable transient set); `StepFailureClassifier.java:14-20` | The token `rate_limited` does not exist; the step-failure transient set is `transient_infra`, `provider_rate_limit`, `provider_timeout` — fixed in place (§4 comment, §7). |
| §8 force re-claim / force-terminal SQL procedures | unverified — no drill or test exercises the manual UPDATEs | Columns verified against `V3_3_6`; the operational effect is last-resort operator behavior never exercised (D1: no live drills). |
| §9 approval-resume path | verified — `ApprovalService.java:490-501` (run.approved → RUNNING, guard 11); `WorkflowWorker.java:535-539` (a claimed paused run is skipped) | Fixed in place: the resume is decision-driven; restarting the worker does not re-drive a paused run. |
| §11 config keys (divergences #2/#3 — enriched in place) | verified — `WorkerLeaseProps.java:21-45`; `WorkerProps.java:23,72-74`; `WorkerRetryProps.java:21-53`; `WorkflowWorkerConfiguration.java:31-33`; `WorkflowRecoveryScheduler.java:167` | `agentflow.worker.recovery-fixed-rate-ms` IS the `@Scheduled` binding (default 5000); the typed twin `agentflow.worker.lease.recovery-interval-seconds` (default 5) is consumed by the lease ITs only (e.g. `WorkflowWorkerCrashRecoveryIT.java:143`). `agentflow.worker.retry.*` exists (defaults 3 / 1 / 2.0 / 60 / jitter true). The `application.yml:103-108` block is `agentflow.outbox.publisher` (S06-07) — distinct, not conflated. |
| §11 run-statuses / lease-fields rows | verified — `run-state-machine.md:30,69-72`; `V3_3_33` | Run-level `RETRY_WAIT`: no producer; run-level `next_action_at`: dead column (documented drift) — both fixed in place. |
| Recorded evidence — crash-recovery E2E | verified — `scripts/e2e-recovery.sh` (exists; S16-04 header); devlog sprint-16 `:586` | Live green run observed 2026-12-13: exit 0, two valid passes (attempts 4/10 and 7/10), full re-claim reconciliation observed over read-only psql/API. |
| Recorded evidence — recovery drills | verified — `scripts/recovery-restart.sh`, `scripts/recovery-failover.sh`, `scripts/recovery-restore.sh` (exist; drill 1-3 headers, S15-34); devlog sprint-15 `:1585,1708` | Drills landed 2026-12-04; cluster-level contracts (restart, failover, restore, RW reconnect) verified live. Scope note: they cover PostgreSQL/Helm recovery, not the run-level procedures above. |
| Script pointers (plan recon anchor "§12") | unverified — no §12 exists in this runbook | The file ends at §11 and cites no scripts; the recon anchor is stale. The four scripts themselves exist and match their drill descriptions (rows above). |
