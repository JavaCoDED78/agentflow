# S14-13 — Baseline environment report (P0)

- **Status:** Observation — a frozen description of the environment the measurements ran on, not a performance claim
- **Owner:** engineering
- **Task:** `S14-13` (P0) — зафиксировать baseline environment: CPU/RAM, OS, Docker image versions, DB pool, Kafka partitions, worker replicas, cache state, repeated several times
- **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (`S14-13`); [`../load-tests/README.md`](README.md) (the scenario and its honest limits); `./gradlew :apps:agentflow-app:bootRun` (the API this report measures)
- **Purpose:** freeze the baseline environment so the `S14-14` measurement (p50/p95/p99, saturation) can be compared against a stated, reproducible starting point — and so the variability of the `agentflow_load_*` metrics is visible instead of a single happy-path run.

---

## What was measured

Two batches of five consecutive runs of the `create-run/status-polling` scenario (`docs/load-tests/create-run-status.k6.js`) against the local workerless API, with **fresh `tenant-a-member` user tokens** (authorization-code + PKCE, minted per run, passed through the environment — never stored, never printed, never in argv). Raw output is the machine-readable export (`docs/load-tests/results/run-N.summary.json` and `run-N-r2.summary.json`, git-ignored).

| | |
|---|---|
| Workflow id (fixed dataset) | `6f563820-ee1a-4147-9b1f-b1135c0631fb` (active, tenant-a) |
| k6 version | `v2.2.0 (commit/00a9a1b7f5, go1.26.5, windows/amd64)` |
| Scenario shape | 5 constant VUs, 60 s duration, `POLL_INTERVAL_SEC=0.5`, `MAX_POLLS=120` (~62 s horizon), unique `Idempotency-Key` per iteration |
| Runs | two batches: `run-1` … `run-5` (baseline, 2026-11-30 ~10:30–10:46, app instance started without pool evidence) and `run-1-r2` … `run-5-r2` (round 2, ~11:49–12:00, fresh app instance + mid-run HikariCP pool scrapes — see the Round 2 section) |
| Date | 2026-11-30 |
| Results | `docs/load-tests/results/run-{1..5}.summary.json` and `docs/load-tests/results/run-{1..5}-r2.summary.json` (git-ignored) |

## Environment description

### Host

| | |
|---|---|
| OS | Windows 11 (build `10.0.26300`) |
| CPU | 12 threads (`os.cpu_count()` = 12) |
| RAM | ≈32 GiB total (`Win32_ComputerSystem.TotalPhysicalMemory` = 34 265 440 256 B); ≈5.2 GiB free during the measurement window |
| k6 | v2.2.0 (windows/amd64), run on the host |

### Application runtime

| | |
|---|---|
| Role | `api` only — **no workflow-worker attached**. `./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'` |
| Process | single `java.exe` per instance, started from the Gradle daemon's javaexec; no Docker image for the app. The baseline batch ran on the instance with PID 14320; the round-2 batch ran on a fresher instance started at 11:45:26 (Spring context) |
| Build | working tree at `HEAD` `610f6cf` (merge of PR #255) with **39 modified files** uncommitted (review pending) — the app is built from this tree, not from a release tag |
| JVM | Temurin JDK 25.0.4.1+1 (`25.0.4.1+1-LTS`) |
| Spring Boot | 4.1.1 · Spring AI 2.0.1 (BOM-managed) |
| Heap | G1GC — 8 GiB reserved, ~200 MB committed, ~166 MB used at measurement time; app uptime ≈ 2 350 s (~39 min) when sampled |
| Actuator | exposes `health` + `info` (permitAll) **and `prometheus`** (allow-list: `health`, `info`, `prometheus`; S13-02); the prometheus endpoint sits behind the default-deny secured chain — anonymous gets `401`, a Bearer token is required (see the DB pool section); health groups `cache`, `liveness`, `readiness` → **UP** |
| API profile | `local` (no workers, no consumers): `agentflow.worker.loop-enabled` / `recovery-enabled` / ingestion loop all default off — the API is workerless by design, so runs never leave `QUEUED` and the horizon is reached every iteration |

### Infrastructure (Docker Compose — `infra/compose/docker-compose.yml`, `core` profile, plus `messaging`)

| Component | Image | State (2026-11-30) |
|---|---|---|
| PostgreSQL + pgvector | `pgvector/pgvector:0.8.6-pg18` | up ~1 h, healthy |
| Redis | `redis:8.10.2` | up ~2 h, healthy |
| Kafka (KRaft) | `apache/kafka:4.3.1` | up ~2 h, healthy |
| Keycloak | `quay.io/keycloak/keycloak:26.8.2` | up ~2 h, healthy |
| Garage (S3) | `dxflrs/garage:v2.4.1` | up ~2 h, healthy |

### DB pool

The app wires a HikariCP `DataSource` via `spring-boot-starter-jdbc` (S03-08). The `local` profile does **not** override the pool settings, so the Boot default applies. **Runtime-verified** via `GET /actuator/prometheus` (Bearer-token-authenticated; anonymous gets `401`) — the `hikaricp_connections_*` series are exposed (S13-02 enables the DB-pool instrument group):

| Metric | Value (mid-run, round 2) |
|---|---|
| `hikaricp_connections_max` | 10.0 |
| `hikaricp_connections_min` | 10.0 |
| `hikaricp_connections_idle` | 10.0 |
| `hikaricp_connections_active` | 0.0 (instant at each scrape) |
| `hikaricp_connections_pending` | 0.0 |
| `hikaricp_connections_timeout_total` | 0.0 (cumulative) |
| `hikaricp_connections_creation_seconds_count` | 9 (cumulative, ~0.2 s total) |
| `hikaricp_connections_acquire_seconds_count` | 7108 (cumulative across the session; ~1 200–1 600 per run) |
| `hikaricp_connections_acquire_seconds_max` | 0.0295 s |
| `hikaricp_connections_usage_seconds_count` | 7107 — same order as acquires |
| `hikaricp_connections_usage_seconds_max` | 0.0240 s |

So: the pool is sized at the Boot default (10), never saturates, produces no pending waits and never times out even under 5 VUs of create-run + status polling. `active` reads 0.0 at each scrape instant because a scrape lands between requests (requests hold a connection for ~20–40 ms); the honest throughput signal is the cumulative acquire counter, which keeps rising across the runs. The pool is **not** a limit of the measured path — the request latency is a function of the app and the database, not of Hikari.

### Kafka

Verified at measurement time: `kafka-topics.sh --list` and `--describe` both return **empty** — the broker has **0 topics, 0 partitions, 0 messages in flight**. It is up and healthy (the compose healthcheck reports ready), but the `api` role never publishes: the outbox publisher has no scheduled trigger in this profile (its `pollOnce()` is driven by the worker loop, which is off), so the empty broker is expected, not an anomaly. **No Kafka lag or outbox age is observable from the local stack** — and the scenario never exercises it anyway (no workflow executes).

### Workers

**0 workflow-worker replicas.** No worker loop, no recovery scheduler, no ingestion loop, no Kafka consumers in this profile. The only Java process is the API. (The Gradle daemon and the k6 runner are on the host, not workers.)

### Cache

- Redis is **enabled** (`local` profile: `agentflow.redis.enabled=true`, Redis connection creator wired from `spring.redis.password` / `AGENTFLOW_REDIS_PASSWORD`, never in Git).
- Health: `cache` group → **UP** (the Redis indicator is grouped outside liveness/readiness so a down Redis can never drop the app).
- Keyspace at measurement time: **0 keys** (`redis-cli` scan empty). The `GET /api/v1/runs/{id}` path is **not cached** — the cache decision for that endpoint is `S14-18`: **not needed** (measured: uncached read path, 6.3× headroom under the target) — recorded in [`s14-18-cache-decision.md`](s14-18-cache-decision.md).
- Cache state is therefore: reachable, healthy, **empty**, and irrelevant to the measured path.

### Test users

Local-only Keycloak test users (`tenant-a-member`, `tenant-a-admin`, `tenant-b-member`, `tenant-b-admin`, `no-tenant-member`), realm `agentflow`. The scenario authenticates as `tenant-a-member` (PKCE, no password grant) — the local `get-user-token.py` helper is the only sanctioned acquisition path. The token is minted per run and never persisted.

## Measurement results (runs 1–5)

All five runs: 5 creates (every create `202 Accepted`, 5/5 checks), 600 polls (every poll `200`, 600/600 checks), 0 rejected creates (the rejected counter is absent from the export — it stays at 0), 0 `http_req_failed` (0/605 per run), **5 runs ended at the horizon every time** (0 terminal — workerless, expected), `iteration_duration` median ≈ 61.6–62.2 s (5 iterations per run).

| Metric | run-1 | run-2 | run-3 | run-4 | run-5 |
|---|---|---|---|---|---|
| create latency avg (ms) | 162.6 | 38.3 | 34.7 | 35.2 | 47.3 |
| poll latency avg (ms) | 16.2 | 14.7 | 12.5 | 14.9 | 14.6 |
| poll latency med (ms) | 15.3 | 13.7 | 12.1 | 13.6 | 13.5 |
| poll p90 (ms) | 19.6 | 15.3 | 13.9 | 16.0 | 15.4 |
| poll p95 (ms) | 21.1 | 16.7 | 14.9 | 18.1 | 18.9 |
| poll max (ms) | 48.1 | 53.2 | 62.9 | 57.0 | 74.2 |
| iterations | 5 | 5 | 5 | 5 | 5 |
| create checks | 5/5 | 5/5 | 5/5 | 5/5 | 5/5 |
| poll checks | 600/600 | 600/600 | 600/600 | 600/600 | 600/600 |
| horizon outcomes | 5 | 5 | 5 | 5 | 5 |

## Variability across runs

**Create latency (steady-state, run-1 excluded — see note):** avg of means **38.9 ms** across runs 2–5 (34.7, 35.2, 38.3, 47.3 → mean 38.9, median 36.7, min 34.7, max 47.3), sample coefficient of variation ≈ **15 %** (population CV ≈ 13 %). **Run-1 is excluded**: 162.6 ms is a cold-start outlier (first run on a fresh JVM — JIT warm-up, pool warm-up). Note the correct inflation factor: run-1's 162.6 ms is **~4.2× the steady-state mean**, but including run-1 in the mean raises the average to 63.6 ms — **~1.6×** the steady-state mean — not 4–5×.

**Poll latency:** avg-of-avg **14.6 ms** (mean of per-run means), median across runs 14.6 ms (sorted per-run means: 12.5, 14.6, 14.6, 14.9, 16.2 → median 14.6), min 12.5, max 16.2 (spread ≈ ±11–15 % around the median); per-run p95 14.9–21.1 ms. Tail latency is the visible outlier: run-5's max is **74.2 ms** (~5× its mean), and every run's max exceeds ~48 ms — the distribution is not tail-free at this 5-VU/60 s shape. No erratic collapse or failure is present; this is a tight, stable path.

**Counters are rock-solid:** creates 5/5/5/5/5, polls 600/600/600/600/600, horizon outcomes 5/5/5/5/5 — the exact constant dataset, always.

## Round 2 — fresh instance, runtime pool readings (2026-11-30, ~11:49–12:00)

The batch above (`run-1` … `run-5`) was measured on an app instance that was started without any pooling evidence. The second batch re-ran the same scenario against a **freshly started app instance**, scrapes the HikariCP pool mid-run via `GET /actuator/prometheus` (Bearer-token-authenticated; anonymous `401`), and exports to `docs/load-tests/results/run-N-r2.summary.json` (git-ignored). All five runs: 5 creates (every create `202 Accepted`), 600 polls (every poll `200`), 0 rejected creates, 0 `http_req_failed` (0/605 per run), **5 runs ended at the horizon every time**, `iteration_duration` median ≈ 61.7–62.0 s.

| Metric | run-1-r2 | run-2-r2 | run-3-r2 | run-4-r2 | run-5-r2 |
|---|---|---|---|---|---|
| create latency avg (ms) | 39.3 | 41.0 | 35.3 | 43.5 | 36.2 |
| poll latency avg (ms) | 16.0 | 15.6 | 13.1 | 14.6 | 14.6 |
| poll latency med (ms) | 13.6 | 13.2 | 11.4 | 12.6 | 12.8 |
| poll p95 (ms) | 26.0 | 25.4 | 19.2 | 22.8 | 21.4 |
| poll max (ms) | 79.3 | 64.4 | 73.8 | 60.7 | 54.1 |
| iterations | 5 | 5 | 5 | 5 | 5 |
| horizon outcomes | 5 | 5 | 5 | 5 | 5 |

Aggregates across the five r2 runs: create avg-of-avg **39.1 ms** (median 39.3, min 35.3, max 43.5); poll avg-of-avg **14.8 ms** (median 14.6, min 13.1, max 16.0); per-run poll p95 19.2–26.0 ms; poll max 79.3 ms in run-1-r2 (~5.2× its mean) — run-1-r2 is **not** a cold-start outlier here (its create, 39.3 ms, is inside the steady-state range 35.3–43.5 ms; the app had been up ~4 min — warm-ish, not a fresh JVM); the tail is the same as the baseline batch. The r2 batch carries **no run-1 warm-up exclusion** — the numbers speak for themselves (no run-1-sized outlier anywhere in the batch).

**Pool readings (mid-run, ~25 s into each run):** cumulative acquires 1850 → 3047 → 4274 → 5491 → 7108 across the batch (Δ ~1 200–1 600 per run); `active` 0.0 at every scrape instant; `idle` 10.0; `pending` 0.0; `timeout_total` 0.0; `acquire_seconds_max` 0.0295 s; `usage_seconds_max` 0.0240 s; `creation_seconds_count` 9 (cumulative since 11:45). The pool never saturates, never waits, never times out — the request latency is an HTTP/DB function, not a Hikari function.

## Limits and known gaps (stated, not hidden)

- **The scenario is workerless.** Every run reaches the horizon; no `SUCCEEDED`/`FAILED`/`CANCELLED` outcome is observable, no workflow duration is measured, and this is an HTTP-path measurement (create + status-read latency), not a workflow-duration or terminal-status measurement.
- **No performance claims** — this is an environment/variability description. p50/p95/p99 latency targets, throughput and saturation are `S14-14`, which is now measured — [`s14-14-saturation-report.md`](s14-14-saturation-report.md) (the same scenario, swept 5–60 VUs, with a 6 s prometheus sampler).
- **Run-1 is excluded from steady-state variability** (stated in the table and above). The 162.6 ms create outlier is kept visible in the table for honesty.
- **CPU/memory utilization is not sampled during the S14-13 baseline runs** — no k6 `--no-summary` memory/CPU capture or host-side sampler was attached. The environment is described, not load-profiled.
- **No cross-instance sampling** — the r2 batch re-ran on the same host/instance class as the baseline; no independent hardware was used.
- **The broker is empty**, so there is no Kafka lag/outbox age to report (see Kafka above).
- **The working tree is dirty** (39 modified files, uncommitted) — the measured build includes uncommitted changes; the app is not a release artifact.
