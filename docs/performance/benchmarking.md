# Benchmarking methodology — AgentFlow

- **Status:** Accepted
- **Owner:** engineering
- **Task:** `S14-17` (P0) — benchmark methodology: the k6 profile, the environment, warm-up, duration, metrics, and the comparison method. This document is the *how* — the reproducible measurement rules. The recorded numbers live in the frozen reports, not here.
- **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (§12 *Observability and SLOs*, §13, Sprint 14 `S14-17`; §12.3 *Базовые SLO для локальной демо-системы*) · [`../load-tests/README.md`](../load-tests/README.md) (the k6 scenario) · [`../load-tests/s14-13-baseline-environment.md`](../load-tests/s14-13-baseline-environment.md) (frozen baseline environment) · [`../load-tests/s14-14-saturation-report.md`](../load-tests/s14-14-saturation-report.md) (p50/p95/p99 + saturation) · [`../load-tests/s14-15-create-run-burst.md`](../load-tests/s14-15-create-run-burst.md) (before/after bottleneck fix) · [`../load-tests/s14-16-slo-assessment.md`](../load-tests/s14-16-slo-assessment.md) (SLO check) · [`../testing/README.md`](../testing/README.md) (test strategy)
- **Purpose:** the reproducible methodology shared by every load/perf task — how the scenario is parameterized, what environment is frozen, how warm-up is treated, what is measured, and how results are compared. It does not re-derive numbers; it points at the reports that carry them.

**Honesty contract.** A benchmark is only reproducible from a stated environment and a recorded export. Two rules are enforced here and in every report: (1) **targets are never presented as achieved without a measurement in the same document** — the section 12.3 targets are SLO targets, not measurements; (2) **raw output is referenced, never paraphrased away** — every number traces to a k6 `--summary-export` file or a prometheus scrape, and the reports name the exact files.

---

## The scenario (the k6 profile)

Every measurement in the sprint family (`S14-12` … `S14-16`) uses **one** scenario — [`create-run-status.k6.js`](../load-tests/create-run-status.k6.js) — never a bespoke one-off. The scenario is deliberately minimal:

| Parameter | Default | Meaning |
|---|---|---|
| Executor | `constant-vus` | a fixed number of concurrent VUs, no growth curve |
| `VUS` | `5` | constant VU count (swept 5 → 60 for the baseline/saturation measurements) |
| `DURATION` | `60s` | per-run duration |
| `POLL_INTERVAL_SEC` | `0.5` | status-poll tick |
| `MAX_POLLS` | `120` | polling horizon in ticks (~60 s at the default tick) |
| Dataset | fixed payload `{"workflowId": "<UUID>"}`, pinned to one active workflow id | the "dataset" — the only per-iteration value is the idempotency key |
| `Idempotency-Key` | a fresh RFC 4122 v4 UUID per iteration (in-script) | **never collides** — a colliding key would replay the original run |
| LLM | none | the default scenario is workerless — every run stays `QUEUED` and ends at the horizon; no model is ever called |

Configuration is **env vars** (`-e KEY=VALUE`, plus `TOKEN` through the environment). The token is never in argv, never echoed, never stored — it is minted fresh per run (`scripts/get-user-token.py tenant-a-member`, PKCE) and passed through the environment (`TOKEN=$TOKEN k6 run …`). `WORKFLOW_ID` is required — the script throws without it.

The scenario measures **the HTTP path** — `POST /api/v1/runs` (`202`) and `GET /api/v1/runs/{id}` (`200`) — not workflow duration. The machine-readable export (`--summary-export=<file>.json`) carries every `agentflow_load_*` metric: two latency trends (create, poll), the create/rejected-create/polls counters, the terminal-outcome counters (succeeded/failed/cancelled) and the horizon counter. Built-in k6 metrics (`http_req_failed`, `iterations`, `checks`, `vus`) are in the export too.

**k6 mechanics to know before reading any export:**

- `--summary-trend-stats avg,p(95),p(99)` is required — the default export omits the percentiles.
- `--summary-export` **omits zero-valued counters** — a counter absent from the JSON is a 0, not "unknown".
- There are **no `thresholds:` in the script's `options`** — failed checks do not fail the run. Always read the `checks` line and the rejected-creates counter, never the exit code.
- `vus` dips at end-of-run drain (in-flight occupancy) — the create/check counts are unaffected; do not read the dip as a missed target.

---

## Environment (frozen, per release of a report)

A measurement is meaningless without its environment. The baseline that every report in the sprint family compares against ([`s14-13-baseline-environment.md`](../load-tests/s14-13-baseline-environment.md)) is frozen as:

| | |
|---|---|
| Host | Windows 11 (`10.0.26300`), 12 threads, ≈32 GiB RAM (≈5.2 GiB free at measurement time) |
| k6 | `v2.2.0` (windows/amd64), run on the host |
| App | `api` only — no `workflow-worker` attached (`local` profile, `./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'`), single `java.exe` started from the Gradle daemon, no Docker image for the app |
| JVM | Temurin JDK `25.0.4.1+1` (`25.0.4.1+1-LTS`), G1GC, 8 GiB max heap, ~200 MB committed |
| Spring Boot | `4.1.1` · Spring AI `2.0.1` (BOM-managed) |
| Working tree | `HEAD` at measurement time + uncommitted files (the report records the exact commit and the dirty count — a measured build is not a release artifact) |
| PostgreSQL + pgvector | `pgvector/pgvector:0.8.6-pg18` |
| Redis | `redis:8.10.2` (up, healthy, **0 keys**, cache group UP — `GET /runs/{id}` is **uncached**; the cache decision is `S14-18`, decided: not needed — see [`../load-tests/s14-18-cache-decision.md`](../load-tests/s14-18-cache-decision.md)) |
| Kafka | `apache/kafka:4.3.1` — up, healthy, **0 topics** (expected: the `api` role wires no outbox-publisher trigger) |
| Keycloak | `quay.io/keycloak/keycloak:26.8.2` (up, healthy) |
| Garage | `dxflrs/garage:v2.4.1` (up, healthy) |
| DB pool | HikariCP, Boot default **10**, **runtime-verified** via `GET /actuator/prometheus` (Bearer) — `hikaricp_connections_*` series; mid-run: active 0.0, idle 10.0, pending 0.0, timeout 0.0 |
| Workers | **0** workflow-worker replicas |
| Actor | local `tenant-a-member`, PKCE, fresh token per run |

**Deltas are recorded, not assumed.** Each report freezes its own delta from the baseline — e.g. S14-15/S14-16 ran against a clean tree at `HEAD` `c2c0d96`/`4080b73`, a ~38-minute-old instance, no code change. A report that does not state its starting point is not a report.

---

## Warm-up

- **Exclude the cold start from steady-state variability.** The first-ever run on a freshly-started app pays JIT/connection-pool warm-up — a cold create outlier (`162.6 ms` in the baseline's run-1, ~4.2× the steady-state mean of 38.9 ms) is kept visible in the table but **excluded** from the steady-state statistics, and the exclusion is stated in the report.
- **Round 2 (fresh instance) is not a cold run.** When the app has been up ~4 minutes and the r2 run-1 create (39.3 ms) sits inside the steady-state range (35.3–43.5 ms), the exclusion is not applied — the r2 batch reports honestly without one.
- **Uptime is stated.** A 38-minute-old instance (~2 300 s, per S14-14) is the measured starting point; a freshly-started instance is its own measurement context. Neither is "the environment" — both are recorded.
- **Cold-start warm-up is an app artifact, not a defect.** The ~0.9–1.1 s first-create cost on a fresh process is unchanged by any bottleneck fix and is never claimed as fixed.

---

## Duration and shape

- **60 s per run** (`DURATION=60s`), constant VUs, `POLL_INTERVAL_SEC=0.5`, `MAX_POLLS=120` (~62 s horizon) — the default scenario shape. The shape is fixed across the baseline (S14-13), the sweep (S14-14) and the bottleneck fix (S14-15); only the VU count changes for a sweep.
- **The sweep:** 5 VUs ×2 (`baseline-3`, `baseline-4`), 10 ×1, 20 ×1, 40 ×2, 60 ×2 — 8 runs, 60 s each (S14-14, the 8 tabled runs). Post-fix runs used the same shape at 5/40/60 VUs (S14-15). (The historical S14-14 record says "All 9 runs" while its table and its exports carry 8 — the listed tags are 8; the 8 are the reported runs. The legacy count is not re-written.)
- **Batches:** 5 consecutive runs (the baseline's run-1…run-5, then the round-2 batch) — enough to state variability honestly, not enough to claim a distribution. The S14-13 reports say exactly this.
- **A 6-second prometheus sampler** runs in the background during a measurement (`GET /actuator/prometheus`, Bearer token per scrape session, never the token) to capture HikariCP active/idle/pending/timeout, `jvm_memory_used_bytes`, GC overhead/pause, threads, `process_cpu_usage`, and the outbox gauges (`agentflow_messaging_outbox_pending_events`, `agentflow_messaging_outbox_oldest_age_seconds`). The sampler is **sampled, not continuous** — pool `active` is read at scrape instants, never mid-request.

---

## Metrics — what is measured and where

| Layer | Series | Source |
|---|---|---|
| HTTP acceptance path | `agentflow_load_create_latency_ms` (Trend), `agentflow_load_poll_latency_ms` (Trend), `agentflow_load_creates_total` / `agentflow_load_creates_rejected` / `agentflow_load_polls_total` / `agentflow_load_runs_horizon` (Counters) | k6 `--summary-export` |
| Structural load outcome | `http_req_failed`, `iterations`, `checks` (k6 built-ins) | k6 `--summary-export` |
| Resource evidence | HikariCP active/idle/pending/timeout, heap, GC overhead/pause, threads live/peak, `process_cpu_usage` | 6-second prometheus sampler |
| Outbox (structural) | `agentflow_messaging_outbox_pending_events`, `agentflow_messaging_outbox_oldest_age_seconds` | 6-second prometheus sampler — **not drained** by the `api` profile |
| Full workflow duration | — | **not measured** (see below) |
| Kafka lag | — | **not measurable** — 0 topics in the `api`-only profile (no consumers) |

**These are load-test metrics, not app telemetry.** They are not part of the `agentflow.*` catalogue ([`../observability/metrics.md`](../observability/metrics.md)) and must never be read as one.

---

## Comparison method — how numbers are compared

1. **Same scenario, same host, same dataset, same k6 version.** A before/after (or baseline/sweep) is only comparable under a frozen shape. Any drift (a new workflow id, a different VU count, a new k6 version) is recorded as a delta, not smuggled in.
2. **Before / after is reported as a delta, not a single number.** S14-15's 40-VU before/after: med 128.8 → 108.6 ms (−16 %), avg 130.8 → 97.9 ms (−25 %); 60-VU med 236.8 → 137.6 ms (−42 %). Both sides carry the same frozen environment.
3. **Steady-state variability is stated as a coefficient of variation** (S14-13: sample CV ≈ 15 %, population CV ≈ 13 % over runs 2–5, excl. the cold-start outlier). A single run is not a result.
4. **Bracket the target, never stitch it.** When the target band (e.g. 50 concurrent clients) is not itself a measured VU count, it is **bracketed** — S14-16's 50-VU target is bracketed by 40-VU (p95 140.1 ms) and 60-VU (p95 244.5 ms), with the interpolation stated as interpolation, not as a measured point. No threshold is tuned to turn a gap green.
5. **The outlier is kept visible, not deleted.** The cold-start run is in the table, excluded from the steady-state statistics and stated as such.
6. **Every report ends with a "What was NOT claimed" section** — full workflow duration, Kafka lag, terminal-status distribution, production claims, cache warmth — each named as absent or out of scope, never assumed.

---

## What this is NOT

- **Not a production SLO verdict.** The section 12.3 targets (`POST /runs` p95 ≤ 500 ms; `GET /runs/{id}` p95 ≤ 250 ms; 20 events/sec commit→publish p95 ≤ 2 s; worker-kill recovery ≤ 60 s; 100-duplicate → 1 transition + 1 record) are **targets**. Each is recorded PASS/not-PASS in the [`s14-16-slo-assessment.md`](../load-tests/s14-16-slo-assessment.md) with the exact evidence and scoping — never quoted here as achieved. The local `api`-only fixture proves the HTTP acceptance path only.
- **Not a workflow-duration measurement.** The scenario's `api`-only profile never runs an outbox publisher and never executes a worker; every run stays `QUEUED` and ends at the horizon. Full duration requires the operator path (attach the `workflow-worker` role, `agentflow.worker.loop-enabled=true`, a worker-capable workflow, a provider) — one extra measurement, not a gap in the report.
- **Not a terminal-status distribution.** `SUCCEEDED`/`FAILED`/`CANCELLED` counters exist in the export and stay absent (zero counters are omitted) in the workerless run — the horizon counter is the one that carries the count.
- **Not a Kafka lag or outbox-drain measurement.** The `api` profile wires no publisher (0 topics on the broker) — both are documented as absent, not faked. Outbox pending/oldest-age is reported as a structural gauge (rows accumulate by design), never as a per-request latency.
- **Not a warm-cache claim.** The cache is not live (`GET /runs/{id}` is uncached, 0 keys; decision is `S14-18`: **not needed** — the uncached path meets the §12.3 target with ~6.3× headroom; see [`../load-tests/s14-18-cache-decision.md`](../load-tests/s14-18-cache-decision.md)) — the uncached numbers are the only evidence, and the section 12.3 target now reads without a "warm cache" condition.
- **Not a performance baseline for production.** Every number is a local-host `api`-only measurement on a dev machine, not a production claim.

---

## Artifacts and raw output

- **Exports** (git-ignored, by tag): `docs/load-tests/results/*.summary.json` — S14-13 baseline (`run-{1..5}.summary.json`, `run-{1..5}-r2.summary.json`), S14-14 sweep (`s14-14-{baseline-3,baseline-4,sweep-10,sweep-20,sweep-40,sweep-40-2,sweep-60,sweep-60-2}.summary.json`), S14-15 before/after (`s14-15-before-{5,5b,40,60}.summary.json`, `s14-15-final-{5,40,60}.summary.json`). Read them directly, not the console line.
- **Sampler logs** (scratch, not committed): `pool-<tag>.log` — 6-second prometheus scrapes.
- **Reports** (committed): `s14-13-baseline-environment.md`, `s14-14-saturation-report.md`, `s14-15-create-run-burst.md`, `s14-16-slo-assessment.md`, `s14-18-cache-decision.md`.
- **The scenario and config reference:** [`../load-tests/README.md`](../load-tests/README.md) (fixed dataset, env vars, metric catalogue, honest limits).

## The method in one paragraph

Freeze the environment → run the fixed scenario (fresh token, unique idempotency key, no LLM) → exclude the cold start → report steady-state variability and the sweep → compare before/after with the same frozen shape → record every number against a specific export → state what the fixture cannot prove. No threshold is moved to turn a gap green; gaps are reported as gaps.
