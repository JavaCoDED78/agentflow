# PostgreSQL monitoring — operational runbook

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Task:** `S13-23`
> **Upstream reference:** the `postgres-exporter` service and the `postgres-exporter` job in [`infra/compose/docker-compose.yml`](../../infra/compose/docker-compose.yml) and [`infra/observability/prometheus/prometheus.yml`](../../infra/observability/prometheus/prometheus.yml) ·
> the metric set in [`docs/observability/metrics.md`](../observability/metrics.md) ("PostgreSQL server metrics") ·
> the dashboard [`infra/observability/grafana/dashboards/agentflow-postgresql.json`](../../infra/observability/grafana/dashboards/agentflow-postgresql.json) ·
> the alert rules [`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml) (the five S13-23 rules) ·
> the CNPG path in [`docs/architecture/postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md)
> **Purpose:** a focused procedure for the PostgreSQL server metrics surface: what the panels and
> exporter report, what each signal means, how to confirm the failure, what is safe to do and when
> you are done.

---

## Symptoms

The `postgres-exporter` service is the local-stack twin of the CloudNativePG built-in metrics
endpoint (`:9187`, the Kubernetes path). Server problems surface as:

- The `agentflow-postgresql` dashboard panels go stale — `pg_up` drops to **0**, or the scrape
  target `postgres-exporter` shows **down**. Both cases are covered by the `agentflow-db-primary-unreachable`
  rule (`pg_up < 1` for 1m, `noDataState: Alerting`): a dead server and a dead exporter are
  indistinguishable by design (a missing series is as alertable as a false one), and both are
  server-side failures. (The `agentflow-scrape-target-down` rule covers the `agentflow-api` /
  `otel-collector` jobs only.)
- `pg_postmaster_start_time_seconds` jumps (the server restarts — an unplanned restart is visible
  as a second start time).
- The connections panel grows toward `max_connections` (connections by state, the utilization
  ratio and the longest active transaction), or `pg_stat_activity_max_tx_duration` stays high.
- `pg_stat_database_deadlocks{datname="agentflow"}` climbs; `pg_locks_count` stays high.
- `pg_database_size_bytes{datname="agentflow"}` grows; `pg_stat_archiver_failed_count` or
  `pg_stat_archiver_archived_count` moves (only with an HA/test profile — the local stack disables
  archiving, so both stay at 0 — that is the honest local state).
- `pg_replication_lag_seconds` / `pg_replication_is_replica` move (only with replicas — the local
  single-node stack stays at 0 / 0, the honest local state).

What you must **not** see: the app itself crashing because the exporter is down — the exporter is a
separate service, never a dependency of the app; if the app goes down with the exporter, that is a
regression to escalate, not a restart of the exporter.

## Diagnosis

All commands run from the repo root against the local stack (default ports).

1. **Is the exporter up?**

   ```bash
   docker ps --filter name=agentflow-postgres-exporter --format '{{.Names}}\t{{.Status}}'
   docker exec agentflow-postgres-exporter wget -qO- http://localhost:9187/metrics | head -5
   ```

   A container that is not `healthy`, or a refusing port — the exporter is unhealthy; restart it
   (see Safe actions).

2. **Is the scrape target green?**

   ```bash
   curl -s http://localhost:9090/api/v1/targets | python3 -c "import json,sys; d=json.load(sys.stdin); [print(t['labels']['job'], t['health'], t['lastError'][:100]) for t in d['data']['activeTargets']]"
   ```

   `postgres-exporter` must be `up`. A `down` target is a self-explaining failure of the exporter,
   not a PostgreSQL problem.

3. **Server-side reality via Prometheus** (the bounded queries — same series as the dashboard):

   ```bash
   curl -sG --data-urlencode 'query=pg_up' http://localhost:9090/api/v1/query
   curl -sG --data-urlencode 'query=pg_stat_activity_count{datname="agentflow"}' http://localhost:9090/api/v1/query
   curl -sG --data-urlencode 'query=sum(pg_locks_count{datname="agentflow"})' http://localhost:9090/api/v1/query
   curl -sG --data-urlencode 'query=pg_stat_database_deadlocks{datname="agentflow"}' http://localhost:9090/api/v1/query
   ```

   For the pool surface, the app-side alert (`agentflow-db-saturation`, `hikaricp_connections_active / hikaricp_connections_max`)
   stays the request-path saturation signal — the exporter panels are the server-side diagnosis.

4. **Is PostgreSQL itself unhealthy?** `docker exec agentflow-postgres pg_isready -U agentflow` and
   the `agentflow-postgres` container health; a dead server is an infrastructure incident — see the
   deployment runbook (`deployment.md`) and the Garage/PostgreSQL operational notes, never a
   manual fix.

## Alert rules (the five S13-23 rules)

All five rules live in `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`,
are provisioned from Git, and point at this runbook. The `agentflow-db-saturation` app-side pool
rule (S13-17, `hikaricp_connections_active / hikaricp_connections_max > 0.8`, `critical`) is a
separate, request-path rule with its own runbook — do not confuse the two.

| UID | Severity | Expression | `for` | `noDataState` | Honest local-dev state |
|---|---|---|---|---|---|
| `agentflow-db-primary-unreachable` | critical | `pg_up < 1` | 1m | Alerting | fires when the server or the exporter is unreachable (any missing series counts) — the one P0-style rule of this surface |
| `agentflow-db-connection-saturation` | warning | `sum(pg_stat_activity_count{datname="agentflow"}) / sum(pg_settings_max_connections) > 0.8` | 5m | OK | silent below 80% (the local stack sits at 0%) |
| `agentflow-db-database-size` | warning | `pg_database_size_bytes{datname="agentflow"} > 1 GiB` | 10m | OK | silent — the local database is < 1 GiB |
| `agentflow-db-backup-archive-failure` | warning | `increase(pg_stat_archiver_failed_count[5m]) > 0` | 5m | OK | silent — archiving is disabled locally (both counters read 0); arms with the HA/test profile |
| `agentflow-db-replication-lag` | warning | `pg_replication_lag_seconds > 60` | 5m | OK | silent — a single-node stack has lag 0 |

The untracked pieces a live HA/backup profile will add: disk/PVC capacity (owned by the CNPG
path in the Kubernetes deployment sprint — the exporter carries no storage-capacity series by
design) and backup/restore status (the CNPG backup plugin, `barman-cloud`, not the local
exporter).

## Safe actions

- Restart the exporter (`docker restart agentflow-postgres-exporter`) — the scrape-target-down
  and `agentflow-db-primary-unreachable` rules clear within one scrape cycle (15 s). Do **not**
  edit or restart the exporter's own configuration by hand; it is provisioned from Git.
- Do **not** restart PostgreSQL to clear the exporter's alert — a server restart is an
  infrastructure action with real user impact, and the Kubernetes-side volume is the source of
  truth for workloads, not the local compose container.
- Do **not** clear or reset any PostgreSQL counter or metric by hand (no `pg_stat_reset_*`, no manual
  metric edits) — there is nothing to "clear": a dead exporter is re-pointed at a healthy server.
- Do **not** loosen the exporter's bounded-collector set to chase a missing series — the disabled
  collectors (`stat_user_tables`, `roles`, `stat_statements`, …) are deliberately off; see the metrics catalogue (S13-23) before adding anything back.

## Recovery criterion

- `agentflow-postgres-exporter` container is `healthy` and `pg_up` returns `1`.
- The `postgres-exporter` scrape target is green (`up`) in Prometheus.
- The `agentflow-db-primary-unreachable` rule is `inactive`.
- The dashboard panels return non-empty series for the last 6h window (a stale/empty panel is the
  failure mode, not the healthy state).

## Verification evidence

- Live local bring-up (2026-12-03): the `postgres-exporter` service healthy, `postgres-exporter`
  scrape target `up`, all 12 dashboard panels with non-empty series verified via the Prometheus
  API (15/15 series, 0 empty); all 14 alert rules provisioned from Git, the five S13-23 rules in
  the live evaluation endpoint with `provenance: file`.
- Controlled firing test (2026-12-03): `docker stop agentflow-postgres` → `pg_up` flips to `0` →
  `agentflow-db-primary-unreachable` goes `inactive → pending → firing` (~90 s, the `for: 1m`
  guard) → `docker start agentflow-postgres` → `pg_up` back to `1` → the rule returns to
  `inactive`.
- Clean-start re-run (2026-12-03): `bash scripts/observability-clean-start-test.sh` — PASS —
  5 dashboards (incl. `agentflow-postgresql`), 5 datasources, 14 alert rules, all read-only /
  `provenance: file`, UI-edit refusal on a provisioned dashboard.
- The exporter image is pinned by digest (`prometheuscommunity/postgres-exporter@sha256:3b8e…`,
  v0.21.1) and its bounded-collector set is enumerated in the compose file and
  [`docs/observability/metrics.md`](../observability/metrics.md).

## Related

- [`docs/observability/metrics.md`](../observability/metrics.md) — the machine-checked catalogue and the S13-23 section.
- [`docs/observability/standards.md`](../observability/standards.md) — telemetry rules (bounded labels, no identifiers).
- [`docs/architecture/postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md) — the CNPG path (built-in metrics endpoint, optional CNPG-I monitoring plugin for advanced metrics).
- [`docs/runbooks/README.md`](README.md) — the runbook index.
