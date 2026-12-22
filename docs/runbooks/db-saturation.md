# Runbook — AgentFlow DB pool saturation

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Alert:** `AgentFlow DB pool saturating` (`agentflow-db-saturation`, severity `critical`)
> **Task:** `S13-18`
> **Upstream reference:** the rule in [`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml) (`agentflow-db-saturation`), the DB-pool family in [`docs/observability/metrics.md`](../observability/metrics.md), and the telemetry rules in [`docs/observability/standards.md`](../observability/standards.md).

This runbook is for the operator who receives this page. It says what the alert
means, what is affected, how to confirm the signal, what is safe to do, and when
the incident is over. It never suggests killing connections by hand or a manual
PostgreSQL edit — the pool self-heals when the leaking code is fixed.

Fires when `hikaricp_connections_active / hikaricp_connections_max` exceeds 0.8
sustained for **5 minutes** (`for: 5m`). The pool is the shared connection budget
for the API/worker roles; a saturated pool blocks every request.

## Symptoms and impact

- API requests queue, time out, or fail while the pool is saturated.
- The **AgentFlow / API/JVM/DB** dashboard DB-pool panels (utilization, active/max,
  pending, timeouts) rise.
- Downstream callers see latency and 5xx; no data is lost or changed.

## Expected local-dev state

The pool meters exist only while the app is scraped (`agentflow-api` target). A local `bootRun` with the repo-configured scrape target DOWN is silenced by this rule (`noDataState: OK`) and carried by the scrape-target-down rule; this rule pages on a real saturated pool.

## Diagnostics

All commands run from the repo root against the local stack (default ports).

1. Current saturation:

   ```bash
   curl -s 'http://localhost:9090/api/v1/query?query=(sum+%28hikaricp_connections_active%29)+%2F+(sum+%28hikaricp_connections_max%29%29'
   ```

2. Idle vs active: `curl -s 'http://localhost:9090/api/v1/query?query=sum+%28hikaricp_connections_active%29'` and the dashboard's active/max, pending and timeout panels.
3. Where connections go: the **AgentFlow / API/JVM/DB** dashboard DB-pool panels, plus the application logs (`service_name="agentflow-app"` in Loki) for long-running queries — **no manual DB edits**; a query storm is a code/deployment problem, not a manual fix.

## Likely causes and safe mitigations

| Cause | Action |
|---|---|
| Hung query / connection leak | Reproduce, then fix the leak (deploy fix); never kill connections by hand — the pool recovers once the leaking code is fixed and the app restarts. |
| Legitimate load spike | Check the API error-rate and latency panels; if the spike is real, raise the pool per the deployment guide and let the change land with the change, not by UI edit. |
| PostgreSQL unhealthy | Check `docker ps` / the `agentflow-postgres` container health; act per the deployment runbook; never fail over by hand. |

## Redrive / rollback — and idempotency

No data redrive exists for a saturated pool — the pool is a runtime resource, not a
store. A deploy rollback or forward-fix of the offender restores the pre-incident
behaviour and changes **no** workflow state, no outbox row, no tenant data; it
never has to re-create a run or a record. Do **not** restart the pool or the app
to "clear" the alert — a pending request inside the pool is the signal to fix the
leak, and a restart alone does not fix the leak.

## Recovery criterion

The active/max ratio falls below 0.8 and stays there for the `for: 5m` guard —
the rule clears within one evaluation interval after the last breach (the live
state is visible via `GET /api/prometheus/grafana/api/v1/rules`).

## Escalation

Escalate to the platform/on-call owner when the pool saturates again after the
fix, when the active/max ratio stays above 0.8 despite a healthy Postgres or when
the leak is not yet identified — do not mask the symptom by raising the pool
without fixing the cause.

## Verification

Statically verified claim-by-claim on 2026-12-21 (S16-13, workstream WS-D) against the
provisioned alert rules, the dashboards, the repo configuration and the recorded drills
— docs-only pass, no new drill was run. The server-side PostgreSQL path is
cross-referenced below so the full DB-outage procedure stays traceable; that path is
owned by [`postgresql-monitoring.md`](postgresql-monitoring.md), not this runbook.

| Step / claim | Status | Evidence / reason |
|---|---|---|
| Alert identity — `agentflow-db-saturation`, title "AgentFlow DB pool saturating", severity `critical`, `runbook_url` → this file | verified — `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`, the `agentflow-db-saturation` rule block | The uid is at line 180, severity `critical` at line 244; the `runbook_url` annotation points at this runbook; the same rule is listed in `docs/testing/failure-matrix.md` (~line 61). |
| Firing condition — `hikaricp_connections_active / hikaricp_connections_max` above 0.8 sustained for 5 minutes (`for: 5m`) | verified — the same rule block: `expr` at line 192, threshold `gt 0.8`, `for: 5m` at line 238 | The prose matches the rule exactly; the `sum()` aggregation forms under Diagnostics are operator queries, not rule claims. The failure-matrix (~line 61) states the same expr/threshold/duration. |
| Silence with a DOWN scrape target (`noDataState: OK`), outage carried by the scrape-target-down rule | verified — the same rule block (`noDataState: OK` + the rule description) | The `agentflow-scrape-target-down` rule in the same file covers the `agentflow-api` target (`noDataState: Alerting`); the alerting file's header comment documents this division of labour. |
| Dashboard panels — utilization, active, pending, timeouts on "AgentFlow / API/JVM/DB" | verified — `infra/observability/grafana/dashboards/agentflow-api-jvm-db.json` | Title "AgentFlow / API/JVM/DB (S13-14)"; panels "DB pool utilization (percent)", "DB active connections", "DB pool pending + timeouts". The metric family is catalogued in `docs/observability/metrics.md` (the HTTP/JVM/DB-pool section, S13-14). |
| Log filter `service_name="agentflow-app"` in Loki | verified — `apps/agentflow-app/src/main/resources/application.yml` | `spring.application.name: agentflow-app` and `agentflow.app-name: agentflow-app`; Loki exposes only the bounded labels `service_name` / `deployment_environment` (`docs/observability/README.md`; `infra/observability/grafana/provisioning/datasources/agentflow.yaml`). |
| "Check `docker ps` / the `agentflow-postgres` container health" | verified — `infra/compose/docker-compose.yml` | `container_name: agentflow-postgres` at line 48; the container is part of the repo-owned compose stack. |
| Remediation "raise the pool per the deployment guide" | verified — `docs/deployment/postgresql.md` §4 "The connection-pool budget" | Line 107: `agentflow.database.pool.max-size`, default 10, reconciled with the server's `max_connections`, not raised in isolation. The pool is built by `apps/agentflow-app/src/main/java/com/example/agentflow/config/DatabaseConfiguration.java` (`setMaximumPoolSize`). Note: the repo sets the pool through that property, not through a raw `spring.datasource.hikari.*` key; the runbook correctly defers to the guide instead of naming a property. |
| Server-side DB-outage path — the twin alert `agentflow-db-primary-unreachable` | verified — recorded LIVE controlled firing test (S13-23) | `docker stop agentflow-postgres` → `pg_up` 0 → the rule goes `inactive → pending → firing` (~90 s, the `for: 1m` guard) → `docker start` → `inactive` (`docs/runbooks/postgresql-monitoring.md` §Verification evidence, lines 129–134; `docs/devlog/sprint-13-observability.md` S13-23 section, line 908). Cross-reference: the server-side path is owned by `postgresql-monitoring.md` (read-only here). |
| Outage behaviour claims — requests fail, no partial commit, pool self-heals | verified — `docs/testing/failure-matrix.md` PostgreSQL row | Line 43: injection `docker stop agentflow-postgres`; expected "Requests fail; run+outbox never committed partially"; the saturation rule listed as the expected alert. Backed by `RunServiceAtomicIT` (`apps/agentflow-app/src/integrationTest/java/com/example/agentflow/workflowexecution/persistence/`), `PostgresOutageUnknownCommitIT` (`…/workflowexecution/application/`) and `MigrationsTest` (`…/com/example/agentflow/`). |
| This rule's own live firing — pool actually saturating above 0.8 for 5+ minutes | unverified — no recorded drill has driven the app-side pool past the threshold | The recorded controlled firing test exercised the server-side twin `agentflow-db-primary-unreachable` (S13-23). What would verify it: a live load drill against the local stack that sustains `hikaricp_connections_active/max` above 0.8 for 5+ minutes and observes the rule fire and clear. |
| Recovery criterion — ratio below 0.8 held for the `for: 5m` guard; live state via `GET /api/prometheus/grafana/api/v1/rules` | verified — the endpoint is the documented source of truth for alert state | The alerting file's header comment; the same pointer appears in `docs/runbooks/api-error-rate.md`, `expired-leases.md`, `ingestion-failures.md`, `kafka-lag.md`. The clear-on-recovery leg was observed live only for the twin rule (S13-23) — see the rows above. |
| "No data redrive exists for a saturated pool" / no manual DB edits, pool self-heals | verified — consistent with the failure-matrix and the forward-only migration contract | `docs/testing/failure-matrix.md` (the pool self-heals after `docker start agentflow-postgres`; no manual DB edit); AGENTS.md invariant 10. No manual DB edit is sanctioned anywhere in the runbook set. |
