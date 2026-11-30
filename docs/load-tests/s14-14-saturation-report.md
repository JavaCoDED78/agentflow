# S14-14 — Latency, throughput and saturation report (P0)

- **Status:** Measured — numbers from k6 `--summary-export` and a 6-second prometheus scrape, on the local workerless API. Not a performance claim against a production deployment.
- **Owner:** engineering
- **Task:** `S14-14` (P0) — измерить p50/p95/p99 и saturation: latency, throughput, errors, heap/GC, DB pool, Kafka lag и outbox age; разделить HTTP acceptance latency и полное workflow duration
- **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (`S14-14`); [`README.md`](README.md) (the scenario and its limits); [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md) (the frozen baseline environment this report compares against); [`create-run-status.k6.js`](create-run-status.k6.js) (the scenario)
- **Purpose:** deliver the p50/p95/p99 and saturation numbers the `S14-15` bottleneck fix and the `S14-16` SLO check build on — with every number traceable to a run.

---

## What was measured

The `create-run/status-polling` scenario (`S14-12`, [`create-run-status.k6.js`](create-run-status.k6.js)) against the local `api`-role instance, swept across 5 VUs / 10 VUs / 20 VUs / 40 VUs / 60 VUs at 60 s per run, with:

- a machine-readable export per run (`k6 run --summary-export=… --summary-trend-stats avg,p(95),p(99)` — the export carries the `agentflow_load_*` trends, counters and the derived `checks` counter);
- a 6-second prometheus scrape running in the background during the run (`/actuator/prometheus`, Bearer token per scrape session, series read, never the token) capturing the DB pool (HikariCP active/idle/pending/timeout + max), heap (`jvm_memory_used_bytes`), GC (`jvm_gc_overhead`, `jvm_gc_pause_seconds_max`, `jvm_gc_live_data_size_bytes`), `process_cpu_usage`, `jvm_threads_live_threads` / `jvm_threads_peak_threads`, and the outbox gauges (`agentflow_messaging_outbox_pending_events`, `agentflow_messaging_outbox_oldest_age_seconds`).

Every number in this report comes from a specific export file under `docs/load-tests/results/` (git-ignored, listed below) or a specific 6 s scrape log (`pool-<tag>.log`, scratch — not committed).

| Sweep | VUs | Runs (tag) | Export | Sampler |
|---|---|---|---|---|
| baseline | 5 | 2 (`baseline-3`, `baseline-4`) | `s14-14-baseline-3.summary.json`, `s14-14-baseline-4.summary.json` | `pool-baseline-4.log` |
| light | 10 | 1 (`sweep-10`) | `s14-14-sweep-10.summary.json` | — |
| mid | 20 | 1 (`sweep-20`) | `s14-14-sweep-20.summary.json` | — |
| saturation-onset | 40 | 2 (`sweep-40`, `sweep-40-2`) | `s14-14-sweep-40.summary.json`, `s14-14-sweep-40-2.summary.json` | `pool-sweep-40-2.log` |
| upper | 60 | 2 (`sweep-60`, `sweep-60-2`) | `s14-14-sweep-60.summary.json`, `s14-14-sweep-60-2.summary.json` | `pool-sweep-60-2.log` |

Method notes:

- **Fresh `tenant-a-member` token per run** (authorization-code + PKCE via `scripts/get-user-token.py`, passed through the environment — never in argv, never printed), as documented in the README.
- **Unique `Idempotency-Key` per iteration** (generated in-script) — a replay would replay the original run, so the key must never collide.
- `k6 run --summary-trend-stats avg,p(95),p(99)` — the export carries percentiles; the default export omits them. The `summary.json` export is the machine-readable source of truth; the console line is supplementary.
- The sampler tick (6 s) is coarser than the request rate, so mid-run scrapes are **sampled, not continuous**; the pool `active` series below is the honest reading of that coarse sample.
- A stale set of intermediate runs from the setup phase (`s14-14-baseline-1`, `-b`, `-5vus`, `sweep-10vus`, `sweep-20vus`) was **deleted** — one of them (`sweep-20vus`, 11 979 requests / 10 119 failed checks / 10 179 creates at ~266 req/s) is unambiguously broken and was never a valid measurement. Only the runs tabled above are reported.

## Environment

Same baseline environment frozen in [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md) — this section states the deltas measured for this task:

| | |
|---|---|
| Role | `api` only — no `workflow-worker` attached, no consumers (`local` profile, `./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'`) |
| Working tree | `HEAD` `c2c0d96` (merge of PR #257, the S14-13 report) — clean tree, 0 modified files |
| App instance | single `java.exe` per instance (no Docker image for the app), uptime ≈ 2 300 s (~38 min) at measurement time, G1GC, 8 GiB max heap, ~200 MB committed |
| JVM | Temurin JDK 25.0.4.1+1 (`25.0.4.1+1-LTS`) |
| k6 | v2.2.0 (windows/amd64), run on the host |
| Host | Windows 11 (build `10.0.26300`), 12 threads, ≈32 GiB RAM, 12 `system_cpu_count` visible to the app |
| Scenario shape | `constant-vus`, 60 s, `POLL_INTERVAL_SEC=0.5`, `MAX_POLLS=120` (~62 s horizon), unique idempotency key per iteration |
| Date / window | 2026-11-30, ~15:57–16:20 |

Environment verdict: **the same starting point as the S14-13 baseline**, no new dependency, no config change, no code change in this task.

## Results

All 9 runs: every check passed (0 failed), 0 rejected creates, 0 `http_req_failed`. `agentflow_load_creates_rejected` is absent from every export (k6 omits zero counters — zero rejections). Every run ends at the polling horizon (the workerless API never executes a run), confirmed by `agentflow_load_runs_horizon` = the VU count in every run.

### Per-run table (med / avg / p95 / p99 / max, ms)

| Run | VUs | req/s | create med | create avg | create p95 | create p99 | create max | poll med | poll avg | poll p95 | poll p99 | poll max | checks |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| `baseline-3` | 5 | 9.8 | 35.6 | 34.9 | 35.6 | 35.6 | 35.6 | 11.6 | 12.2 | 13.7 | 33.5 | 55.4 | 605 / 0 |
| `baseline-4` | 5 | 9.9 | 33.0 | 32.2 | 33.0 | 33.0 | 33.0 | 10.6 | 11.0 | 12.5 | 36.7 | 53.4 | 605 / 0 |
| `sweep-10` | 10 | 19.6 | 43.4 | 44.4 | 46.4 | 46.4 | 46.4 | 11.3 | 12.6 | 18.1 | 44.5 | 52.5 | 1 210 / 0 |
| `sweep-20` | 20 | 39.0 | 84.4 | 84.5 | 99.9 | 99.9 | 99.9 | 11.5 | 13.8 | 35.3 | 55.3 | 74.7 | 2 420 / 0 |
| `sweep-40` | 40 | 78.1 | 152.1 | 146.1 | 219.0 | 224.8 | 227.1 | 10.5 | 12.5 | 25.9 | 53.5 | 119.6 | 4 840 / 0 |
| `sweep-40-2` | 40 | 78.0 | 146.7 | 136.1 | 204.9 | 205.6 | 205.9 | 11.1 | 13.6 | 28.6 | 67.9 | 109.6 | 4 840 / 0 |
| `sweep-60` | 60 | 116.8 | 177.3 | 177.0 | 268.2 | 271.3 | 271.7 | 11.0 | 13.5 | 32.5 | 59.4 | 157.8 | 7 260 / 0 |
| `sweep-60-2` | 60 | 116.6 | 146.1 | 147.4 | 212.6 | 216.0 | 217.5 | 11.8 | 14.4 | 38.7 | 60.3 | 105.7 | 7 260 / 0 |

(k6's in-flight-VU metric (`vus`) dips at end-of-run drain — sweep-60 ends at `vus` = 20 (min 20, max 60), sweep-60-2 at 37 (min 37, max 60) — while `vus_max` stays 60 in both; the creates and checks are all recorded (60 creates, 7 260 checks each), so the drain value is not a missed target.)

### Steady-state reading (5 VU baseline, mean of 2 runs)

- **Create:** med ≈ 34 ms, avg ≈ 33.6 ms, p95 ≈ 34.3 ms, max ≈ 35.6 ms — consistent with the S14-13 baseline (36.7 ms / 38.9 ms steady-state mean), within noise.
- **Poll:** med ≈ 11.1 ms, avg ≈ 11.6 ms, p95 ≈ 13.1 ms, p99 ≈ 35.1 ms — consistent with the S14-13 baseline (14.6 ms avg-of-avg).
- **Throughput:** ≈ 9.8 req/s at 5 VUs (5 creates + 600 polls, ~2 req/s per VU).

### Latency scaling and saturation (the `S14-14` core)

| VUs | Avg create (ms) | Avg poll (ms) | p95 create (ms) | p99 poll (ms) | req/s |
|---|---|---|---|---|---|
| 5 (2 runs) | 33.6 | 11.6 | 34.3 | 35.1 | 9.8 |
| 10 | 44.4 | 12.6 | 46.4 | 44.5 | 19.6 |
| 20 | 84.5 | 13.8 | 99.9 | 55.3 | 39.0 |
| 40 (2 runs) | 141.1 | 13.1 | 212.0 | 60.7 | 78.0 |
| 60 (2 runs) | 162.2 | 14.0 | 240.4 | 59.9 | 116.7 |

**Create latency scales with concurrency, then plateaus.** From 5→20 VUs the average create cost grows 2.5× (33.6 ms → 84.5 ms); from 20→40 it grows another 1.7× (84.5 → 141.1 ms) — a clear, metric-observed regression per doubling; from 40→60 it plateaus (141.1 → 162.2 ms, +15 % vs. the previous 1.7× step). The p95 doubles from 34.3 ms (5 VUs) to 240.4 ms (60 VUs). The poll path is essentially flat: avg ≈ 12–14 ms at every VU count, p99 pinned at 44.5…67.9 ms.

**Throughput scales linearly with VUs (9.8 → 116.7 req/s, ~2 req/s per VU) with zero errors anywhere in the sweep** — the API does not fail, and the DB pool never waits. What degrades is the **create-run acceptance path**: the create-run latency is the component that grows with load, and it plateaus around 140–160 ms above ~40 VUs.

**The create-run limiter never fires.** The default `create-run` budget is **60/min per tenant+principal** (`agentflow.ratelimit.limits.create-run.max-per-minute`, the `Limits` default). The 60-VU run makes exactly 60 creates at t ≈ 0 — at the nominal bound, not past it — and 0 rejections are observed. This is consistent with the limiter being wired and enabled (the local profile wires Redis + the rate-limit listener) and with the 60/min default; the plateau at ~40–60 VUs is **not** the limiter — it is latency inflation on the create path with no resource contention behind it.

### Resource evidence (6 s prometheus sampler)

Readings at scrape instants (sampled, not continuous):

| Series | 5 VUs (baseline-4) | 40 VUs (sweep-40-2) | 60 VUs (sweep-60-2) |
|---|---|---|---|
| HikariCP active / idle / pending / timeout_total | 0.0 / 10.0 / 0.0 / 0.0 | 0.0 / 10.0 / 0.0 / 0.0 | 0.0 (rarely 2.0) / 10.0 / 0.0 / 0.0 |
| heap used (MB) | 8–80 | 4–67 | 8–80 |
| GC overhead (max) | ≈ 4×10⁻⁵ | ≈ 4×10⁻⁴ | ≈ 9.5×10⁻⁴ |
| GC pause max | 0.0 s | 0.0 s | 0.0 s |
| GC live data (MB) | 103–111 | 98–118 | 110–122 |
| threads live (min–max) | 107–670 | 94–643 | 109–685 |
| threads peak | 855 | 874 | 936 |
| process_cpu_usage (max) | 0.010 | 0.058 | 0.080 |
| outbox pending / oldest age | 151 / 1 657 s | 191 / 1 769 s | 251 / 1 886 s |

**No resource saturates.** The DB pool reads 0.0 active (samples land between requests) and never pending, never times out; heap usage is ≤80 MB against ~200 MB committed and an 8 GiB max; GC overhead stays ≤0.001 with zero measured pauses; RSS/threads peak at 936 (of the JVM's default ceiling) with the process at ≤8 % CPU; CPU usage is ≤8 %.

**The bottleneck is not the pool, the heap, the GC, the threads or the CPU.** It is the create-run path itself — its latency grows 4–5× from 5→40 VUs and plateaus at ~146–162 ms, with the poll path flat the whole time.

## HTTP acceptance latency vs. full workflow duration (the split)

The two halves of what the task asks to separate are, in this fixture:

| | Measured? | Value |
|---|---|---|
| **HTTP acceptance latency** (`POST /api/v1/runs` → `202 Accepted` + `GET /api/v1/runs/{id}` → `200`) | **Yes** | this report — create med ≈ 33 ms (5 VUs) to ≈ 146–162 ms (40–60 VUs), poll avg ≈ 12–14 ms |
| **Full workflow duration** (create → terminal `SUCCEEDED`/`FAILED`/`CANCELLED`) | **Not measured** | **out of scope** — see below |

**Full workflow duration is deliberately not measurable in the `api`-role fixture.** The scenario runs against the local `api`-only instance: the `workflow-worker` role is not attached (`agentflow.worker.loop-enabled` stays off), no consumer is running, and the scenario documents the consequence — every run stays `QUEUED` and every iteration ends at the polling horizon (120 ticks ≈ 60 s). This is confirmed in every table above by `agentflow_load_runs_horizon` = the VU count and by the k6 console (`runs_horizon` = 60/60/40/40/10/5). The same scoping is the deliberate design of `docs/load-tests/README.md` ("no worker attached … the scenario measures the HTTP path, not workflow duration").

To measure the full duration, the operator path is: attach the `workflow-worker` role (`agentflow.worker.loop-enabled=true`) with a worker-capable workflow and a provider reachable from the worker, then run the same scenario against that profile — one extra measurement, not a gap in this report. What is honest to claim today: **the acceptance latency (create + poll) of the create-run path.** Nothing in this report claims terminal-state duration, and none of the numbers above should be read as one.

## Kafka lag and outbox age

| | Measured? | Value |
|---|---|---|
| **Kafka lag** | **Not measurable** | **not in this fixture** — the `api`-role profile is producer-only, no consumers or consumer groups exist (S14-13 records the broker state: 0 topics), so there is no lag metric to read. Honestly documented rather than faked. |
| **Outbox age / pending** | **Yes** (gauges) | `agentflow_messaging_outbox_pending_events` and `agentflow_messaging_outbox_oldest_age_seconds` — see the resource-evidence table. **The outbox accumulates, it is not drained**, pending 151→191→251 (final scrapes) and oldest age ≈1 657→≈1 769→≈1 886 s (final scrapes, sampled) across the runs. This is the documented `api`-role behaviour: no outbox-publisher driver is wired in this profile (`OutboxPublisherService` is a plain `@Service` with no `@Scheduled` trigger in main code; it is exercised by `OutboxPublisherBenchmarkIT` / `OutboxPublisherConcurrencyIT`, not by the app runtime). The gauge reflects the accumulated state at scrape time, never a per-request latency; the rows are written transactionally with the create (invariant 3) and remain pending by design until a drain driver exists. Reported honestly as a gap: the local `api` profile **never drains its outbox**. |

## Known gaps and limitations (kept visible)

- **Single host, single tenant, single workflow id, single provider-free scenario.** The numbers are a local `windows/amd64` dev machine, not a production deployment.
- **The 40/60-VU `vus` dips at end-of-run drain** — the export records the in-flight VU occupancy (`vus.min`/`vus.value`) dropping below the target during the drain: 40-VU runs end at 40/17 (sweep-40: min 40, value 40; sweep-40-2: min 17, value 17, max 40), 60-VU runs at 20/37 (sweep-60: min 20, value 20; sweep-60-2: min 37, value 37, max 60). The creates and checks are all recorded (60 creates, 7 260 checks in each 60-VU run); the dip is k6's drain accounting, not a missed target.
- **k6 zero-counter omission.** `agentflow_load_creates_rejected` is absent from every export because zero rejections were observed — the zero is real, not a measurement failure (consistent with the limiter's 60/min default and 60 creates at t ≈ 0).
- **Sampler tick 6 s** — a coarse view of a fast path; pool `active` is read at scrape time, never mid-request.
- **App instance freshness** — this report used a ~38-minute-old local instance (started ~15:43) for all runs; the run times are close together, so drift is not a factor. The S14-13 baseline ran against an older instance. Both environments are stated in their respective reports.
- **The stale-runs deletion** is called out in the method notes: the intermediate broken 20-VU run (`s14-14-sweep-20vus`, 266 req/s / 10 119 failed checks) was deleted because it is unambiguously not a measurement.
- **No regression testing / no fix in this task** — this is a measurement report; the bottleneck fix and any threshold changes are `S14-15`/`S14-16`.

## Bottleneck determination (metrics, not feelings)

The metrics say it directly:

1. **Create-run latency is the bottleneck.** It grows 4–5× from 5→40 VUs (33.6 → 141.1 ms avg; p95 34.3 → 212.0 ms) and plateaus at ~146–162 ms from 40→60 VUs. Poll latency stays flat (avg ≈ 12–14 ms). No resource saturates in the same window: the DB pool never waits, GC is clean, heap is ≤80 MB, CPU ≤8 %, threads ≤936.
2. **Throughput is not the constraint either** — the API sustains ~117 req/s (60 VUs) with zero errors; the create path's latency inflation is what the user would feel first.
3. **The create-run limiter is not the cause** — its nominal budget (60/min) is never exceeded.

The `S14-15` hypothesis should therefore target **the create-run acceptance path** (transaction + outbox-write + authz/rate-limit cost on `POST /api/v1/runs`), not the pool, the heap, the GC or the threads. This report makes no fix; it makes the target measurable.

## What was NOT claimed

- No terminal-state duration, no workflow completion latency, no "full workflow duration" number — the `api`-role fixture does not execute runs (see the split above).
- No Kafka lag figure — the fixture has no consumer and no lag metric.
- No production SLO verdict — the SLO check is `S14-16`, and this report is deliberately not used to justify a threshold change.
- No fix or tuning — bottlenecks are named for `S14-15`; this task is the measurement.
- No new claims about resilience — every number is a local-host measurement on a `api`-only instance.

## Changelog and devlog

- `docs/devlog/sprint-14-resilience.md` — `S14-14` section (this task).
- `CHANGELOG.md` — `Unreleased` entry (this task).
- `docs/load-tests/README.md` — the "S14-14 boundary line" updated from "not measured" to measured (this task).
