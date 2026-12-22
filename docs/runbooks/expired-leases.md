# Runbook — AgentFlow expired leases (stuck runs)

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Alert:** `AgentFlow expired leases (stuck runs)` (`agentflow-expired-leases`, severity `warning`)
> **Task:** `S13-18`
> **Upstream reference:** the rule in [`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml) (`agentflow-expired-leases`), the workflow family in [`docs/observability/metrics.md`](../observability/metrics.md), the durable-execution model in [`docs/architecture/durable-execution.md`](../architecture/durable-execution.md), and [`docs/runbooks/workflow-recovery.md`](workflow-recovery.md).

This runbook is for the operator who receives this page. It says what the alert
means, what is affected, how to confirm the signal, what is safe to do, and when
the incident is over. It never suggests a manual run-state edit — the state
machine is the authority, and recovery is automatic.

Fires when `rate(agentflow_workflowexecution_lease_expired_total[5m]) > 0` — the
recovery scheduler keeps scanning expired-lease candidates — sustained for **5
minutes** (`for: 5m`).

## Symptoms and impact

- Runs are stuck/crashed — the recovery scheduler keeps finding expired leases
  (a stale worker, a wedged step, a crashed recovery).
- The **AgentFlow / Workflow & Kafka** dashboard retries/lease-recovery panels
  rise.
- Running workflows make no progress until a worker re-claims them; no run is
  lost.

## Expected local-dev state

The counter is emitted only by the workflow-worker (`WorkflowRecoveryScheduler`). A local API boot emits no metric series for this family — this rule is deliberately silent there (`noDataState: OK`).

## Diagnostics

All commands run from the repo root against the local stack (default ports).

1. The scan load (the counter measures the **scan load** — every expired-lease candidate the scheduler scanned — not only re-claims):

   ```bash
   curl -s 'http://localhost:9090/api/v1/query?query=rate%28agentflow_workflowexecution_lease_expired_total%5B5m%5D%29'
   ```

2. Re-claims: `curl -s 'http://localhost:9090/api/v1/query?query=rate%28agentflow_workflow_recoveries%5B5m%5D%29'` — a high scan rate and a flat recoveries rate is the signature of crashed workers (candidates not re-claimed).

   Note: the raw metric name `agentflow_workflow_recoveries` is kept verbatim from the instrumentation — check the catalogue if it does not render on the dashboard.
3. The worker: is the workflow-worker healthy — check the worker logs (`service_name="agentflow-app"`), the recoveries rate and the runs-by-state panels.

## Likely causes and safe mitigations

| Cause | Action |
|---|---|
| Crashed/wedged worker | Restart the workflow-worker role; the recovery scheduler re-claims expired leases automatically once the worker is healthy. |
| Lease recovery looping (stuck run) | Inspect the run's history (API/DB) — the state machine is the authority; escalate per `docs/runbooks/workflow-recovery.md`, which owns cancel/retry/force-lease procedures. |
| Recovery disabled on a deploy | Check the `agentflow.worker.recovery-enabled` config; if deliberately off, silence is expected and this alert is the signal — do not enable a stopped worker by hand. |

## Rollback — and idempotency

Lease recovery is automatic and idempotent by design: every worker write checks
the `lease_epoch` fence, and the state machine transitions run state in one
transaction with the `workflow_events` record. Re-claiming a run is therefore
safe and must **not** be done by hand — the scheduler does it within ~35 s of a
worker leaving the lease. Do not force a run to a state by hand, do not edit
`lease_until`, and do not re-run an already-recovered step; cancel/retry/force
lease go through the workflow-recovery runbook and the state machine.

## Recovery criterion

`rate(agentflow_workflowexecution_lease_expired_total[5m])` returns to 0 for the
`for: 5m` guard; the `recoveries` rate rises back to match healthy re-claims (the
live state is visible via `GET /api/prometheus/grafana/api/v1/rules`).

## Escalation

Escalate to the platform/on-call owner when the scan load does not clear after a
worker restart, when a run loops through recovery repeatedly, or when the worker
is healthy but candidates are not being re-claimed — do not force-claim by hand.

---

## Verification

Statically verified claim-by-claim against code, configuration and provisioning
(task `S16-13`, decision D1 — no live drills; Docker off). Pointers are `file:line`
anchors resolved on 2026-12-21 on branch `feat/s16-13-runbooks-verification`.

| Step / claim | Status | Evidence / reason |
|---|---|---|
| Alert identity — uid `agentflow-expired-leases`, title "AgentFlow expired leases (stuck runs)", severity `warning` | verified — `agentflow-alerts.yaml:382-383,446` | The header matches the provisioned rule exactly. |
| Fire condition — `rate(agentflow_workflowexecution_lease_expired_total[5m]) > 0`, sustained `for: 5m` | verified — `agentflow-alerts.yaml:394` (expr), `:417-420` (evaluator `gt`, params `[0]`), `:440` (`for: 5m`), `:443` (description) | Threshold and guard match. |
| Scan-load semantics — the counter measures candidates scanned, not only re-claims | verified — `agentflow-alerts.yaml:443`; `WorkflowRecoveryScheduler.java:75,106-111` ("one increment per candidate"), `:137` | The instrumentation description matches the runbook. |
| Metric names — `agentflow_workflowexecution_lease_expired_total`, `agentflow_workflow_recoveries` | verified — `WorkflowRecoveryScheduler.java:69,75` (Micrometer names `agentflow.workflow.recoveries`, `agentflow.workflowexecution.lease.expired.total`); `TelemetryCatalogue.java:101` | Dots map to underscores; the runbook's verbatim-name note (Diagnostics 2) covers the rendering hedge. |
| Worker-only emission — a local API boot is silent (`noDataState: OK`) | verified — `WorkflowRecoveryScheduler.java:64-65` (`@ConditionalOnProperty agentflow.worker.recovery-enabled=true`); `WorkerProps.java:53` (default false); `agentflow-alerts.yaml:438` | The scheduler exists only in the worker role with recovery enabled. |
| Dashboard panels rise — "AgentFlow / Workflow & Kafka" retries / lease-recovery panels | verified — `agentflow-workflow-kafka.json` (title "AgentFlow / Workflow & Kafka (S13-15)"; panels "Lease recovery: expired leases scanned (rate/s)", "Lease recovery: re-claims (rate/s)", "Step retries (rate/s)") | Panel titles match the symptom description. |
| Diagnostics — localhost:9090 Prometheus HTTP API, URL-encoded queries | verified — `docker-compose.yml:662` (`PROMETHEUS_PORT:-9090`); metric names per the row above | The curl commands are consistent with the provisioned stack. |
| `agentflow.worker.recovery-enabled` config key | verified — `WorkerProps.java:53`; `WorkflowRecoveryScheduler.java:64` | Key exists, default false. |
| "~35 s" automatic re-claim bound | verified — `WorkerLeaseProps.java:21-23` (lease 30 s); `WorkerProps.java:72-74` (scan 5 s) | Lease + scan interval; same model as `workflow-recovery.md` §1. |
| Idempotency — `lease_epoch` fence; state transition in one transaction with `workflow_events` | verified — `durable-execution.md`; `RunStateMachineService.java:642,692` (the event rides the same transaction); `WorkflowRunRepository.java:152-157` (fenced release) | Invariants 3–5. |
| Recovery criterion — live rule state via `GET /api/prometheus/grafana/api/v1/rules` | verified — devlog sprint-13 `:350,383,395` | The endpoint and its usage are recorded. |
| Worker logs — `service_name="agentflow-app"` | verified — `application.yml:19` (`spring.application.name: agentflow-app`), `:340-341` (the OTel resource maps service.name from the application name) | Matches. |
| Live firing of this alert (stuck-worker scenario) | unverified — the scenario was never exercised live | devlog sprint-13 `:262` (honest acceptance note: the injected stuck-worker scenario requires the role-enabled profile — out of scope there), `:266` (drill deferred). The underlying recovery procedure is covered by `WorkflowWorkerCrashRecoveryIT` + `scripts/e2e-recovery.sh` (devlog sprint-16 `:586` — live green run, two valid passes), but the alert itself has no recorded firing. |
