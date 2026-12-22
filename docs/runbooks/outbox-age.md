# Runbook — AgentFlow outbox oldest event age

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Alert:** `AgentFlow outbox oldest event age` (`agentflow-outbox-age`, severity `warning`)
> **Task:** `S13-18`
> **Upstream reference:** the rule in [`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml) (`agentflow-outbox-age`), the messaging family in [`docs/observability/metrics.md`](../observability/metrics.md), the outbox/inbox contract in [`docs/architecture/durable-execution.md`](../architecture/durable-execution.md), and [`docs/runbooks/dlq-redrive.md`](dlq-redrive.md) (the redrive path).

This runbook is for the operator who receives this page. It says what the alert
means, what is affected, how to confirm the signal, what is safe to do, and when
the incident is over. It never suggests a manual database edit — the outbox is
durable and the publisher self-heals.

Fires when `agentflow_messaging_outbox_oldest_age_seconds > 300` — the oldest due
outbox row older than 5 minutes — sustained for **5 minutes** (`for: 5m`).

## Symptoms and impact

- Events are delayed in the outbox — the publisher is behind or stuck (attention,
  not pageable loss: the rows are durable in PostgreSQL).
- The **AgentFlow / Workflow & Kafka** dashboard outbox panels (pending events,
  oldest age, publish attempts/retries) rise.
- Consumers see delayed downstream work (ingestion, workflows) — no event is lost.

## Expected local-dev state

The outbox meters come from two classes: `OutboxPublisherService` registers the pending-events and oldest-age gauges (in any process with a database) and counts the publish attempts/retries; `OutboxPublisherLifecycle` drives the publisher loop and emits the pass counters, gated by `agentflow.kafka.producer.enabled` + `agentflow.database.enabled`. In the Kubernetes deployment the api role is the single publisher (S16-27); the worker roles pin the producer off. The `local` profile enables both the database and the producer, so a local API boot emits the outbox series too — the gauges read 0 while the outbox is idle, which keeps this rule silent on the threshold rather than on missing data (`noDataState: OK` covers a boot that emits no series at all). It pages in any deployment where the publisher runs and the backlog ages past the threshold.

## Diagnostics

All commands run from the repo root against the local stack (default ports).

1. The oldest age and the pending count:

   ```bash
   curl -s 'http://localhost:9090/api/v1/query?query=agentflow_messaging_outbox_oldest_age_seconds'
   curl -s 'http://localhost:9090/api/v1/query?query=agentflow_messaging_outbox_pending_events'
   ```

   Both rising is the signature.
2. The publish-attempt mix:

   ```bash
   curl -s 'http://localhost:9090/api/v1/query?query=sum+by+%28outcome%29+%28rate%28agentflow_messaging_outbox_publish_attempts_total%5B5m%5D%29%29'
   ```

   `transient_failure`/`ambiguous`/`permanent_failure` dominating means the publisher is failing, not just behind.
3. Kafka/broker state: `docker ps` (is the messaging profile up?) and the **AgentFlow / Workflow & Kafka** dashboard.

## Likely causes and safe mitigations

| Cause | Action |
|---|---|
| Kafka/broker down | Outbox rows are durable; the publisher will drain once the broker returns — confirm the broker is up and do **not** edit rows by hand; escalate per `docs/runbooks/`. |
| Publisher crashed/wedged | Restart the messaging role; the gauges and the publisher self-heal on success. |
| Outbox rows unpublished permanently | `permanent_failure` rows are terminal by design (see the outbox/inbox contract); inspect via the dashboard trend, not by manual edits. |

## Redrive — and idempotency

The outbox is published at-least-once; the inbox is the dedup boundary, so
re-publishing a row is safe and must **not** be done by hand. If the publisher is
permanently broken and a held message needs to run again, the controlled path is
the DLQ redrive (`docs/runbooks/dlq-redrive.md`): a fresh id, a `409` guard against
an already-processed inbox, and a recorded `dlq_redrive_attempts` row — never a
raw re-publish, never a row edit. The outbox rows themselves are never deleted,
edited or rolled back.

## Recovery criterion

`agentflow_messaging_outbox_oldest_age_seconds` falls below 300s for the
`for: 5m` guard and the pending count returns to its normal low level — the live
state is visible via `GET /api/prometheus/grafana/api/v1/rules`.

## Escalation

Escalate to the platform/on-call owner when the age does not clear after the
broker/publisher fix, or when `permanent_failure` dominates — do not hand-publish
or manually resolve rows.

## Verification

Statically verified claim-by-claim against code/config on 2026-12-21 (task S16-13, decision D1 — no live drills; Docker is off). Recorded live evidence is cited where it exists.

| Step / claim | Status | Evidence / reason |
|---|---|---|
| Alert `agentflow-outbox-age` (severity `warning`) fires when `agentflow_messaging_outbox_oldest_age_seconds > 300` sustained for 5m | verified — rule uid / expr / threshold / `for` / `noDataState` all match the runbook text | `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml:247` (uid), `:259` (expr), `:284` (threshold `300`, `gt`), `:303` (`noDataState: OK`), `:305` (`for: 5m`), `:308` (description) |
| Metrics `outbox.pending.events`, `outbox.oldest.age.seconds`, `outbox.publish.attempts.total`, `outbox.publish.retries.total` exist | verified — catalogue entries; attempts outcome vocabulary {`delivered`, `transient_failure`, `ambiguous`, `permanent_failure`} | `apps/agentflow-app/src/main/java/com/example/agentflow/observability/TelemetryCatalogue.java:104`, `:105`, `:107` (+`:110` labels), `:111` |
| Emitting classes (divergence #5 — corrected in § Expected local-dev state) | verified — `OutboxPublisherService` registers the gauges (in any process with a database) and counts attempts/retries; `OutboxPublisherLifecycle` drives the loop and emits the pass counters | `messaging/application/OutboxPublisherService.java:80` (`@Service`), `:84-96` (metric constants), `:151-152` + `:161-169` (gauge registration), `:237`, `:254` (counters); `messaging/worker/OutboxPublisherLifecycle.java:69-71` (gating), `:75-78` (constants), `:116`, `:122` (counters); `TelemetryCatalogue.java:112` (comment naming the lifecycle as the pass-counter driver) |
| Expected local-dev state (corrected in place): the `local` profile enables the database + producer, so a local API boot emits the outbox series (gauges read 0 while idle); the rule stays silent on the threshold, and `noDataState: OK` covers a series-less boot | verified — the former "emits no messaging series" claim was true at S13-18 but went stale when the `local` profile gained the database (S03-18) | `application-local.yml:64-66` (producer), `:98-100` (database); `messaging/persistence/OutboxEventRepository.java:30-31` (`@ConditionalOnProperty` database); `infra/helm/agentflow/values.yaml:70`, `:86-92` (api role = single publisher, S16-27) |
| Diagnostic curl queries target the dedicated Prometheus on `localhost:9090` | verified — port published by compose; the same command family was executed live in S13-18 (`status: success`) | `infra/compose/docker-compose.yml:662`; `docs/devlog/sprint-13-observability.md:394` |
| Symptoms: Workflow & Kafka dashboard outbox panels rise | verified — panels "Outbox: pending events", "Outbox: oldest pending age (seconds)", "Outbox: publish attempts by outcome (rate/s)", "Outbox: retries scheduled (rate/s)" | `infra/observability/grafana/dashboards/agentflow-workflow-kafka.json` |
| "the rows are durable in PostgreSQL"; the publisher self-heals | verified — outbox schema; reliability ITs (broker-outage recovery via outbox re-publish; crash republish) | migrations `V3_3_8__create_outbox_events.sql:63`, `V3_3_11__add_claimed_at_to_outbox_events.sql:24`; `docs/testing/failure-matrix.md:44`, `:73` |
| "`permanent_failure` rows are terminal by design" | verified — the publisher holds the row terminal for the DLQ on permanent failure | `messaging/application/OutboxPublisherService.java:40`, `:328-336` (S06-11) |
| Redrive: fresh id, `409` guard, recorded `dlq_redrive_attempts` row; outbox rows never deleted/edited by hand | verified — service behaviour + schema | `messaging/application/DlqRedriveService.java:29-47`, `:104-111`; migration `V3_3_31__create_dlq_redrive_attempts.sql` |
| The alert has fired and recovered live | unverified — never observed firing; the S13-18 live verification recorded the operational families as honestly empty (`result: []`, no role emitting those series) on the local API boot, and no firing scenario was staged | `docs/devlog/sprint-13-observability.md:394` (and `:351`); the firing/drain path is covered by `ReliabilityScenarioIT` (`docs/devlog/sprint-15-containers-helm-kubernetes-gitops.md:2852`), but never by this rule firing |
| Recovery criterion observed live (age below 300s for the `for: 5m` guard; live state via `GET /api/prometheus/grafana/api/v1/rules`) | unverified — the rule definition and the evaluation-API endpoint are verified statically, but the live firing/clearing of this rule was never observed | endpoint documented at `agentflow-alerts.yaml:24-25`; same reason as the row above (`sprint-13-observability.md:394`) |
