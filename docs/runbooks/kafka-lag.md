# Runbook — AgentFlow Kafka consumer lag

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Alert:** `AgentFlow Kafka consumer lag` (`agentflow-kafka-lag`, severity `warning`)
> **Task:** `S13-18`
> **Upstream reference:** the rule in [`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml) (`agentflow-kafka-lag`), the messaging family in [`docs/observability/metrics.md`](../observability/metrics.md), the outbox/inbox contract in [`docs/architecture/durable-execution.md`](../architecture/durable-execution.md), and [`docs/runbooks/ingestion-failures.md`](ingestion-failures.md).

This runbook is for the operator who receives this page. It says what the alert
means, what is affected, how to confirm the signal, what is safe to do, and when
the incident is over. It never suggests a manual database edit or a raw replay.

Fires when `agentflow_messaging_consumer_lag_count > 1000` — the ingester is more
than 1000 records behind across assigned partitions — sustained for **10 minutes**
(`for: 10m`).

## Symptoms and impact

- Ingestion is backing up — documents take longer to index.
- Consumers process later than the broker produces.
- The **AgentFlow / Workflow & Kafka** dashboard consumer-lag panel and the
  Kafka Cluster dashboard lag panels show the backlog.

## Expected local-dev state

The lag gauge is emitted only by the ingester (`DocumentIndexingWorker`), which runs only when `agentflow.worker.ingestion-loop-enabled=true` (default `false`). A local API boot does not start that loop, so the lag gauge is absent and this rule is deliberately silent there (`noDataState: OK`).

## Diagnostics

All commands run from the repo root against the local stack (default ports).

1. The backlog: `curl -s 'http://localhost:9090/api/v1/query?query=agentflow_messaging_consumer_lag_count'`.
2. Failures vs. lag: `curl -s 'http://localhost:9090/api/v1/query?query=sum+by+%28outcome%29+%28rate%28agentflow_messaging_consumer_processing_failures_total%5B5m%5D%29%29'` — `dead_letter` dominating means processing failures drive the lag, not a broker shortfall.
3. Broker state: is the `messaging` profile (Kafka) healthy — `docker ps` / the ingestion-worker logs in Grafana/Loki; check whether the ingester keeps polling (worker healthyness + the lag gauge moving).

## Likely causes and safe mitigations

| Cause | Action |
|---|---|
| Ingester down/wedged | Restart the ingestion-worker; the gauge reads the broker position after every poll pass — it will drain as the worker catches up. |
| Broker down | Outbox/inbox are durable and idempotent; let the broker recover and the ingester will catch up — never replay or edit records by hand. |
| Processing errors | Look at the `dead_letter`/`retry` mix and the ingestion run logs; fix the cause (extraction, provider, dimension mismatch) — see `ingestion-failures.md`. |

## Redrive — and idempotency

Re-processing is idempotent by design: the inbox dedups every event by id in the
same transaction as the business change (no double business effect, ever), so
re-delivery after a crash is safe. The controlled re-delivery path is the DLQ
redrive (`docs/runbooks/dlq-redrive.md`) — a fresh id, a `409` guard against an
already-processed inbox, a recorded `dlq_redrive_attempts` row — never a raw
replay. Kafka partition-level re-assignment by hand is **not** a supported action
in this runbook.

## Recovery criterion

`agentflow_messaging_consumer_lag_count` falls below 1000 for the `for: 10m`
guard, and the lag gauge stays at its normal low level as the ingester catches up
(the live state is visible via `GET /api/prometheus/grafana/api/v1/rules`).

## Escalation

Escalate to the platform/on-call owner when the lag does not drain after a worker
restart, or when `dead_letter` dominates — do not replay by hand; fix the cause.

## Verification

Statically verified claim-by-claim against code/config on 2026-12-21 (task S16-13, decision D1 — no live drills; Docker is off). Recorded live evidence is cited where it exists.

| Step / claim | Status | Evidence / reason |
|---|---|---|
| Alert `agentflow-kafka-lag` (severity `warning`) fires when `agentflow_messaging_consumer_lag_count > 1000` sustained for 10m | verified — rule uid / expr / threshold / `for` / `noDataState` all match the runbook text | `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml:314` (uid), `:326` (expr), `:351` (threshold `1000`, `gt`), `:370` (`noDataState: OK`), `:372` (`for: 10m`), `:375` (description) |
| Metric `agentflow.messaging.consumer.lag.count` exists (rendered `agentflow_messaging_consumer_lag_count`) | verified — catalogue entry (GAUGE) | `apps/agentflow-app/src/main/java/com/example/agentflow/observability/TelemetryCatalogue.java:120` |
| Diagnostic 2: `agentflow.messaging.consumer.processing.failures.total` with `outcome` in {`retry`, `dead_letter`} | verified — catalogue entry + bounded label vocabulary | `TelemetryCatalogue.java:122` (name), `:125` (outcome labels) |
| "The lag gauge is emitted only by the ingester (`DocumentIndexingWorker`)" | verified — sole emitter in the main tree; gated by `agentflow.worker.ingestion-loop-enabled` (default `false`) + `agentflow.database.enabled` | `ingestion/worker/DocumentIndexingWorker.java:103-107` (`@ConditionalOnProperty`), `:123` (metric const), `:303-304` (gauge registration); `config/props/WorkerProps.java:239` (`@DefaultValue("false")`) |
| Expected local-dev state: a local API boot has no lag gauge, so this rule is silent | verified — no profile enables the ingestion loop (only the k8s ingestion-worker does, via env); the sentence was scoped to the lag gauge in place — the blanket "emits no messaging series" was stale | `ingestion-loop` absent from `apps/agentflow-app/src/main/resources/`; `infra/helm/agentflow/values.yaml:103`; see § Expected local-dev state |
| Diagnostic curl queries target the dedicated Prometheus on `localhost:9090` | verified — port published by compose; the same command family was executed live in S13-18 (`status: success`) | `infra/compose/docker-compose.yml:662` (`${PROMETHEUS_PORT:-9090}:9090`); `docs/devlog/sprint-13-observability.md:394` |
| Symptoms: Workflow & Kafka dashboard consumer-lag panel shows the backlog | verified — panel "Consumer: lag (records)"; the Kafka Cluster dashboard adds "Lag by consumer group (records)" / "Lag by group / topic / partition". The former "ingestion dashboard panels" reference was corrected in place — no ingestion dashboard exists; the ingestion panel ("Ingestion failures (rate/s)", AI/RAG/Cost dashboard) shows failures, not backlog | `infra/observability/grafana/dashboards/agentflow-workflow-kafka.json`; `infra/observability/grafana/dashboards/agentflow-kafka-cluster.json`; `infra/observability/grafana/dashboards/agentflow-ai-rag-cost.json` |
| Redrive: fresh id, `409` guard against an already-processed inbox, recorded `dlq_redrive_attempts` row | verified — service behaviour + schema | `messaging/application/DlqRedriveService.java:29-47`, `:104-111`; migration `V3_3_31__create_dlq_redrive_attempts.sql` |
| "The inbox dedups every event by id in the same transaction as the business change" | verified — reliability ITs cover duplicate delivery and crash-between-ack-and-DB-update | `docs/testing/failure-matrix.md:44` (Kafka row), `:73` (evidence row: `ReliabilityScenarioIT`, `BrokerRestartPublisherCrashIT`) |
| The alert has fired and recovered live | unverified — never observed firing; the S13-18 live verification recorded the operational families as honestly empty (`result: []`, no role emitting those series) on the local API boot, and no firing scenario was staged. The drain path is covered by `ReliabilityScenarioIT` and the S15-49/S15-50 Kafka drills (measured lag drain, broker recovery), but never by this rule firing | `docs/devlog/sprint-13-observability.md:394` (and `:351` — rule expressions evaluated, 0 series); `docs/devlog/sprint-15-containers-helm-kubernetes-gitops.md:2874`, `:2876` (S15-49: LAG 10 → 0 in a 23.6 s window), `:2852` (ReliabilityScenarioIT fresh run 2026-12-09) |
| Recovery criterion observed live (lag below 1000 for the `for: 10m` guard; live state via `GET /api/prometheus/grafana/api/v1/rules`) | unverified — the rule definition and the evaluation-API endpoint are verified statically, but the live firing/clearing of this rule was never observed | endpoint documented at `agentflow-alerts.yaml:24-25`; same reason as the row above (`sprint-13-observability.md:394`) |
