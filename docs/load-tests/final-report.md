# S16-14 — Final benchmark / SLO report (P0)

**Task:** S16-14 (P0) — `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, "завершить benchmark/SLO report". Actions: preserve the k6 config, the environment, p50/p95/p99, throughput/error rate, resource usage and bottleneck notes; state the achieved/unachieved goals. Result: this file. Acceptance: the results are reproducible from the commands recorded in [§10](#10-reproducibility--the-exact-command-set).
**Status:** done — fresh confirmation run (2026-12-22) on the current tree plus the frozen S14 dataset integrated as labeled history (decision D1 = Hybrid); formal SLO definitions included with no threshold changes (decision D2 = Option 1). No §12.3 threshold was tuned, moved or re-interpreted.
**Dates:** fresh runs measured 2026-12-22; the frozen baseline dataset was measured 2026-11-30.
**Tree:** `HEAD` `e52d23f5682fb799e2a1d5cd8434bac4182c8897`, branch `feat/s16-14-final-benchmark-slo-report`, 0 commits ahead of `main` — environment delta frozen at 2026-12-22T07:18:22Z (10:18:22 +0300), see [§2.2](#22-fresh-confirmation-environment-2026-12-22).
**Build gate:** this is a docs-only change — no Gradle/build gate applies to this file, and none was run for it. The integration-test re-runs recorded in [§9](#9-integration-test-re-runs-targets-35-on-the-current-tree) were executed by the orchestrator workstream earlier the same day, before this report was authored.
**Secrets:** no token, password or secret value appears anywhere in this document.

---

## 1. What this report is (and is not)

This is the release-candidate benchmark record for the local `api`-only stand: the final confirmation measurement of the create-run + status-polling HTTP path, the frozen S14 measurement dataset presented as labeled history, the §12.3 SLO verdicts, and the reproduction command set. It follows the family precedents — [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md) (frozen environment), [`s14-14-saturation-report.md`](s14-14-saturation-report.md) (latency/saturation/bottleneck), [`s14-15-create-run-burst.md`](s14-15-create-run-burst.md) (bottleneck fix, before/after), [`s14-16-slo-assessment.md`](s14-16-slo-assessment.md) (target-by-target assessment) — and the methodology rules in [`../performance/benchmarking.md`](../performance/benchmarking.md).

It is **not**:

- a production performance claim — every number is a local-host `api`-only measurement on a dev machine;
- a workflow-duration measurement — the fixture is workerless, runs stay `QUEUED` and end at the poll horizon ([§7](#7-workerless-fixture-semantics));
- a terminal-state distribution, a Kafka-lag figure or an outbox-drain measurement;
- a controlled A/B between the frozen and the fresh dataset — the two sessions ran under different host state, and the deltas are presented as drift, not as a tree effect ([§4.4](#44-frozen-vs-fresh--honest-drift-reading)).

## 2. Environment

### 2.1 Frozen baseline (S14, measured 2026-11-30)

The baseline environment is frozen in [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md): Windows 11 host (12 threads, ~32 GiB RAM), k6 v2.2.0, Temurin JDK 25.0.4.1+1, Spring Boot 4.1.1, the `api`-only `local` profile (no worker), PostgreSQL 18 + pgvector 0.8.6, Redis 8.10.2, Kafka 4.3.1 (KRaft), Keycloak 26.8.2, Garage v2.4.1, working tree at `HEAD` `4080b73` era. The fixed dataset there was workflow `6f563820-ee1a-4147-9b1f-b1135c0631fb` (active, tenant-a). That workflow no longer exists on the current DB volume (it returned `404` during the 2026-12-22 stand-up) — the dataset delta between the two sessions is recorded in [§2.2](#22-fresh-confirmation-environment-2026-12-22), not smuggled in (comparison rule 1 in [`../performance/benchmarking.md`](../performance/benchmarking.md)).

### 2.2 Fresh confirmation environment (2026-12-22)

The stand was brought up and torn down the same way, with no volume wipe:

| Element | Value |
|---|---|
| Compose | [`infra/compose/docker-compose.yml`](../../infra/compose/docker-compose.yml), profiles `core` + `messaging` + `identity` |
| Migrations | explicit `./gradlew flywayMigrate` step — "Schema public is up to date" (the app defaults `spring.flyway.enabled=false`) |
| Test users | 5 users updated, tenants `tenant-a`/`tenant-b` ACTIVE ([`scripts/create-test-users.py`](../../scripts/create-test-users.py)) |
| App | `./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'` — `api` role, **NO worker**; started in ~20 s; the unauthenticated `/actuator/health` chain verified |
| Fixture workflow | `fa05ccca-bee4-42c9-96d2-b2665b3a2540`, version `0567e544-cf0d-4079-aa9d-ad762aaa93a8` (v1, ACTIVATED) — freshly seeded via the API pattern (see [§10](#10-reproducibility--the-exact-command-set)) |
| Fixture KB | `ce6410bc-896e-49df-ada0-2da407f3f704` (ACTIVE, embedding model `nomic-embed-text`) |
| k6 | v2.2.0 (`commit/00a9a1b7f5`, `go1.26.5`, `windows/amd64`) — the same version the S14 measurements used |
| Actor | local `tenant-a-member`, fresh PKCE token per run |
| Instance uptime at the mid-run scrape | 1525.747 s (bootRun started ~09:53 local) |

Environment delta frozen at 2026-12-22T07:18:22Z (10:18:22 +0300) — `HEAD` `e52d23f5682fb799e2a1d5cd8434bac4182c8897` on branch `feat/s16-14-final-benchmark-slo-report`, 0 commits ahead of `main`. Image digests (`docker inspect`, 7 containers):

| Container | Image | Digest |
|---|---|---|
| agentflow-postgres | `pgvector/pgvector:0.8.6-pg18` | `sha256:b551e63a5606bdd3127b12a8120c6df8d71c812b29a7faf944b034cb9beb644a` |
| agentflow-redis | `redis:8.10.2` | `sha256:992eb34c6118138585e0d651b256e0085d1b6aaecf39dc16df5ba50cfbe1609e` |
| agentflow-garage | `dxflrs/garage:v2.4.1` | `sha256:c7746d213b6809acdd57ab4b7c48f9e2636e4382a3a63e3ee845a1e82df40209` |
| agentflow-kafka | `apache/kafka:4.3.1` | `sha256:47dccc76b32761bc57462b8753144cdbb73a16b123b1d13d3eedb92bb7952b11` |
| agentflow-keycloak | `quay.io/keycloak/keycloak:26.8.2` | `sha256:4938c322f47d3736c580fc57bb335d35c784489bc7e6d8fbbd52dbdd1b27e72e` |
| agentflow-kafka-exporter | `danielqsj/kafka-exporter` | `sha256:c3e9a1ee6bdaea3f912e59d6faf2acde71264fa6182823bdd4626dd67fbc3451` |
| agentflow-kafka-jmx-exporter | `bitnami/jmx-exporter` | `sha256:8b9e025bce25ddfe5214e97226b7e2a8fddee9e39e6ece296957efd26ff70e67` |

## 3. k6 configuration (the scenario)

One scenario, never a bespoke one-off: [`create-run-status.k6.js`](create-run-status.k6.js), documented in [`README.md`](README.md) and governed by [`../performance/benchmarking.md`](../performance/benchmarking.md). The parameter shapes below match the script and the README; this section does not duplicate their content.

| Parameter | Value used in the fresh runs |
|---|---|
| Executor | `constant-vus` |
| `VUS` | `40` (run `final-confirm-40`), `60` (run `final-confirm-60`) — the same bracket precedent `s14-16` used for the 50-client band |
| `DURATION` | `60s` |
| `POLL_INTERVAL_SEC` / `MAX_POLLS` | `0.5` / `120` (defaults; ~60 s horizon) |
| Dataset | fixed payload `{"workflowId": "<WORKFLOW_ID>"}`, `WORKFLOW_ID=fa05ccca-bee4-42c9-96d2-b2665b3a2540`; a fresh RFC 4122 v4 `Idempotency-Key` per iteration |
| Summary flags | `--summary-trend-stats='med,p(90),p(95),p(99),avg,max'` and `--summary-export=docs/load-tests/results/<tag>.summary.json` |
| Export tags | fresh: `final-confirm-40.summary.json`, `final-confirm-60.summary.json`; frozen baseline: `s14-15-final-40.summary.json`, `s14-15-final-60.summary.json` |

Export-location honesty: `docs/load-tests/results/` is git-ignored (`.gitignore`) and the exports were never tracked — **every number in this report is embedded inline here**; the export files stay local evidence, referenced by tag only, never linked as repo artifacts. The frozen exports predate the p(99) requirement and carry no `p(99)` column; the fresh runs add it via the trend-stats flag above. k6 mechanics applied when reading the exports (per [`../performance/benchmarking.md`](../performance/benchmarking.md)): a counter absent from the JSON is a 0, not "unknown"; there are no script thresholds, so the `checks` line and the rejected-creates counter — never the exit code — decide pass/fail.

## 4. Results

### 4.1 Fresh confirmation runs (2026-12-22) — structural counters

Both runs healthy: 0 rejected creates, 0 failed checks, 0 interrupted iterations, `http_req_failed` 0.00%. `runs_succeeded`/`runs_failed` counters are absent from the exports — 0 by design, the fixture is workerless ([§7](#7-workerless-fixture-semantics)).

| Run | creates | rejected | polls | horizon | checks | iterations | http_req_failed |
|---|---|---|---|---|---|---|---|
| `final-confirm-40` (40 VU × 60 s) | 40 | 0 (counter absent) | 4800 | 40 | 4840 passes / 0 fails | 40 complete / 0 interrupted | 0.00% (0 of 4840) |
| `final-confirm-60` (60 VU × 60 s) | 60 | 0 (counter absent) | 7200 | 60 | 7260 passes / 0 fails | 60 complete / 0 interrupted | 0.00% (0 of 7260) |

### 4.2 Latency — create (`agentflow_load_create_latency_ms`, ms)

`med` is p50. Tables round the export values to 2 decimals; the exports carry full precision.

| Run | med (p50) | avg | p90 | p95 | p99 | max |
|---|---|---|---|---|---|---|
| `final-confirm-40` (fresh, 2026-12-22) | 121.05 | 123.90 | 178.05 | 202.08 | 215.39 | 222.94 |
| `final-confirm-60` (fresh, 2026-12-22) | 104.40 | 108.29 | 157.15 | 158.46 | 167.58 | 179.96 |
| `s14-15-final-40` (frozen, 2026-11-30) | 108.63 | 97.89 | 138.98 | 140.13 | not measured | 152.56 |
| `s14-15-final-60` (frozen, 2026-11-30) | 137.63 | 143.17 | 237.22 | 244.46 | not measured | 260.12 |

### 4.3 Latency — poll (`agentflow_load_poll_latency_ms`, ms)

| Run | med (p50) | avg | p95 | p99 | max |
|---|---|---|---|---|---|
| `final-confirm-40` (fresh, 2026-12-22) | 3.59 | 4.41 | 6.19 | 12.82 | 167.14 |
| `final-confirm-60` (fresh, 2026-12-22) | 3.63 | 4.31 | 6.70 | 12.09 | 111.39 |
| `s14-15-final-40` (frozen, 2026-11-30) | 10.30 | 12.66 | 28.98 | not measured | 96.08 |
| `s14-15-final-60` (frozen, 2026-11-30) | 11.08 | 13.99 | 39.66 | not measured | 158.57 |

### 4.4 Frozen vs fresh — honest drift reading

| Bracket | frozen med (2026-11-30) | fresh med (2026-12-22) | delta |
|---|---|---|---|
| 40 VU | 108.63 ms | 121.05 ms | +11.4% (fresh slower) |
| 60 VU | 137.63 ms | 104.40 ms | −24.1% (fresh faster) |

**This is drift between two sessions, not a controlled A/B — and it must not be read as a tree effect in either direction.** The two datasets were measured 22 days apart under different host state (background load, GC/JIT state, DB volume contents — the frozen dataset's workflow no longer exists and the fresh run used a freshly seeded one, [§2.2](#22-fresh-confirmation-environment-2026-12-22)), and the create path itself changed between the sessions (Sprints 15/16 work, e.g. contract finalization and idempotency-key validation). The two brackets move in **opposite** directions (40 VU slower, 60 VU faster), which is itself the signal that session-level variance dominates at this shape — a single-run comparison cannot separate host state from code state. Per the methodology's comparison rules, both datasets are therefore presented verbatim with their parameters and dates, and neither is cited as evidence that the tree got better or worse. The SLO verdicts in [§8](#8-slo-targets--verdicts-and-formal-definitions-123) rest on each dataset's own numbers against the unchanged thresholds — both datasets pass every measured target, so the drift changes no verdict.

### 4.5 Throughput and error rate

| Run | request throughput | create rate | error rate |
|---|---|---|---|
| `final-confirm-40` | 79.69 req/s (4840 requests) | 0.66 creates/s (40 in 60 s) | 0.00% — `http_req_failed` 0 of 4840; 0 rejected creates; 0 failed checks |
| `final-confirm-60` | 119.60 req/s (7260 requests) | 0.99 creates/s (60 in 60 s) | 0.00% — `http_req_failed` 0 of 7260; 0 rejected creates; 0 failed checks |

The error rate is read from the three honest signals (failed checks, rejected-creates counter, `http_req_failed`), not from the k6 exit code — the script carries no thresholds ([`../performance/benchmarking.md`](../performance/benchmarking.md), k6 mechanics).

## 5. Resource usage

### 5.1 Mid-run scrape (fresh, during the 60 VU run, T+25 s)

Scraped from `GET /actuator/prometheus` with a member Bearer token (http 200) at T+25 s into a 60 VU run; the scrape file is `scrape-60-mid.txt` (scratch). Two other scrape files (`scrape-test.txt`, `scrape-40-mid.txt`) landed post-run/idle and are recorded but **not** cited as mid-run evidence. Values verbatim from the scrape:

| Series | Value | Reading |
|---|---|---|
| `process_uptime_seconds` | 1525.747 | instance ~25 min old at scrape |
| `process_cpu_usage` | 0.005957155585393254 | ~0.6% |
| `system_cpu_usage` | 0.32555129329292043 | ~32.6% (host) |
| G1 Eden | 1.59383552E8 bytes | ~159.4 MB |
| G1 Old Gen | 9.6309784E7 bytes | ~96.3 MB |
| G1 Survivor | 9882704.0 bytes | ~9.9 MB |
| CodeCache (nonheap) | 1.2292736E7 bytes | ~12.3 MB |
| Compressed Class Space (nonheap) | 1.410172E7 bytes | ~14.1 MB |
| Metaspace (nonheap) | 1.05090168E8 bytes | ~105.1 MB |
| `jvm_threads_live_threads` | 87 | — |
| executor `taskScheduler` | size 0, queued 0 | idle under this load |

### 5.2 Honest reading

Process CPU ~0.6% under ~120 req/s: the fixture is **I/O-bound** (DB writes on create + status polls), not CPU-bound — the app is nowhere near a compute ceiling at this shape, which is consistent with `s14-14`'s saturation finding (latency-bounded, not resource-bounded) and with `s14-15`'s resource evidence. Two honesty notes:

- **No HikariCP pool series in this scrape.** The scrape carried no `hikari_*` series at all (only `executor_pool_*` for the taskScheduler executor), so pool readings in this session are config-level information only — the Boot default 10, with no `local`-profile override, as recorded in `s14-15` §2.4 — and are **not** a fresh runtime verification. The S14-era runtime pool evidence (`hikaricp_connections_*`, active 0.0 / idle 10.0 / pending 0.0 / timeout 0.0) lives in [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md) and [`s14-14-saturation-report.md`](s14-14-saturation-report.md); the difference between then and now is recorded as an observed delta, not explained away.
- The scrape is sampled at instants (the methodology's 6-second-sampler pattern in spirit, single instant here) — pool `active` at a scrape instant is never a mid-request reading in any case.

### 5.3 S14 resource evidence (frozen)

The full S14 resource-evidence tables (6 s prometheus sampler across the sweep: pool, heap, GC, threads, outbox gauges) are in [`s14-14-saturation-report.md`](s14-14-saturation-report.md) (resource-evidence section) and [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md) (round-2 pool readings). They are not re-derived here.

## 6. Bottleneck notes

- **Determination (S14, frozen):** the create-run acceptance path was named the bottleneck at 40–60 VUs (create cost scales with VUs, poll path flat; no pool/lock saturation) — [`s14-14-saturation-report.md`](s14-14-saturation-report.md), bottleneck-determination section.
- **Fix (S14, frozen):** redundant per-request work removed from the create path (cached meter bindings, single verified-tenant resolution) — hypothesis, change, before/after measurement and the "what this does NOT establish" list in [`s14-15-create-run-burst.md`](s14-15-create-run-burst.md). Post-fix 60 VU: med 137.63 ms vs 236.8 ms pre-fix (−42%).
- **This session:** the fresh mid-run scrape ([§5](#5-resource-usage)) shows the same shape — process CPU ~0.6% under ~120 req/s, I/O-bound, no resource saturation signal. No new bottleneck was identified by the confirmation run; no bottleneck fix was made for S16-14.

## 7. Workerless fixture semantics

The stand runs the `api` role with **no worker attached**. Consequences, by design:

- every created run stays `QUEUED` and reaches the poll horizon — `runs_horizon` carries the count (40 at 40 VU, 60 at 60 VU);
- `runs_succeeded` / `runs_failed` / `runs_cancelled` counters stay at 0 and are absent from the exports (k6 omits zero counters);
- the benchmark therefore measures the **create path + status polling** (HTTP acceptance latency and error rate), not step execution, workflow duration or terminal-state distribution.

A run that actually executes steps is an operator choice (worker-capable profile + workflow); this scenario never invokes a model. The outbox accumulates undrained rows in this fixture — that is documented behavior of the `api`-only profile, not a defect discovered by the benchmark.

## 8. SLO targets — verdicts and formal definitions (§12.3)

### 8.1 Achieved / unachieved goals

The five baseline SLO targets are in `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §12.3 ("Базовые SLO для локальной демо-системы", [`../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md)). Verdicts against the 2026-12-22 evidence (fresh k6 runs + fresh integration-test re-runs):

| # | Target (§12.3) | Verdict | Evidence |
|---|---|---|---|
| 1 | `POST /runs` p95 ≤ 500 ms at 50 concurrent clients (save + outbox only) | **PASS** | fresh p95 202.08 ms (40 VU) / 158.46 ms (60 VU) — brackets the 50-client band, both under 500 ms; frozen dataset also passes (140.13 / 244.46 ms) — [§4.2](#42-latency--create-agentflow_load_create_latency_ms-ms) |
| 2 | `GET /runs/{id}` p95 ≤ 250 ms, same profile, small tables | **PASS** | fresh poll p95 6.19 ms (40 VU) / 6.70 ms (60 VU); frozen 28.98 / 39.66 ms — [§4.3](#43-latency--poll-agentflow_load_poll_latency_ms-ms) |
| 3 | 20 events/sec: p95 DB commit → Kafka publish ≤ 2 s | **PASS (test-backed)** | `OutboxCommitToPublishLatencyIT`, fresh re-run 2026-12-22 (1 test, 0 failures) — [§9](#9-integration-test-re-runs-targets-35-on-the-current-tree); S14-16 recorded p95 241–280 ms over three runs |
| 4 | Worker killed mid-step: run recovered ≤ 60 s after lease expiry | **PASS (test-backed)** | `WorkflowWorkerCrashRecoveryIT`, fresh re-run 2026-12-22 (3 tests, 0 failures) — [§9](#9-integration-test-re-runs-targets-35-on-the-current-tree) |
| 5 | 100 duplicates of one event ID → 1 domain transition + 1 business record | **PASS (test-backed)** | `DuplicateAndReorderedEventsIT` (100-delivery case), fresh re-run 2026-12-22 (3 tests, 0 failures) — [§9](#9-integration-test-re-runs-targets-35-on-the-current-tree) |

**Achieved: all five targets. Unachieved: none.** No threshold was tuned to turn anything green — the verdicts rest on unchanged §12.3 values, and the honest scoping of each verdict is in the definitions below. The §12.3 closing note is carried verbatim into [§8.2](#82-formal-slo-definitions): these are learning targets for a measurable local stand, not universal performance promises.

### 8.2 Formal SLO definitions

Per decision D2 (Option 1), the five §12.3 targets are formalized here as SLO definitions — each as SLI (measured signal) + target + measurement method/fixture + current verdict + scope statement. **No threshold is changed**; the §12.3 values stand as the local-demo SLO set.

**SLO-1 — run-acceptance latency.**
- SLI: p95 of `POST /api/v1/runs` latency (request saves the run + enqueues the outbox event only).
- Target: ≤ 500 ms at 50 concurrent clients on the fixed local profile.
- Method/fixture: [`create-run-status.k6.js`](create-run-status.k6.js), workerless `api` stand, 40/60 VU × 60 s brackets.
- Verdict (2026-12-22): PASS — fresh p95 202.08 ms (40 VU) / 158.46 ms (60 VU); frozen 140.13 / 244.46 ms.
- Scope: the 50-client band is bracketed by measured 40/60 VU runs, not measured at exactly 50; local stand only, not a production claim.

**SLO-2 — run-status read latency.**
- SLI: p95 of `GET /api/v1/runs/{id}` latency.
- Target: ≤ 250 ms on the same profile, small tables.
- Method/fixture: same scenario, poll side; uncached read path (the cache is not needed — decision recorded in [`s14-18-cache-decision.md`](s14-18-cache-decision.md)).
- Verdict (2026-12-22): PASS — fresh poll p95 6.19 ms (40 VU) / 6.70 ms (60 VU); frozen 28.98 / 39.66 ms.
- Scope: small local tables; the "warm cache" caveat was removed from §12.3 in S14-18 — the uncached numbers are the only evidence.

**SLO-3 — outbox commit-to-publish latency at fixed rate.**
- SLI: p95 wall-clock from DB commit to Kafka broker ack for events at 20 events/sec.
- Target: ≤ 2 s.
- Method/fixture: `OutboxCommitToPublishLatencyIT` — the production publisher driven at the exact 20.0 events/sec cadence against a real Kafka Testcontainers broker; hard assertion on the measured p95.
- Verdict (2026-12-22): PASS (test-backed) — fresh re-run green ([§9](#9-integration-test-re-runs-targets-35-on-the-current-tree)); S14-16 recorded p95 241–280 ms over three runs (7–8× under budget).
- Scope: integration-test shape, not a live-broker drain through the full `messaging` profile; production wiring unchanged.

**SLO-4 — worker-crash recovery horizon.**
- SLI: time from lease expiry (after a forced worker kill mid-step) to the unfinished run being re-claimed by a fresh worker.
- Target: recovery ≤ 60 s after lease expiry.
- Method/fixture: `WorkflowWorkerCrashRecoveryIT` — real PostgreSQL Testcontainers, lease re-claim asserted inside the 60 s SLA with the `lease_epoch` bump fenced.
- Verdict (2026-12-22): PASS (test-backed) — fresh re-run green ([§9](#9-integration-test-re-runs-targets-35-on-the-current-tree)); production defaults put the detection horizon at ~35 s (lease 30 s + recovery scan 5 s).
- Scope: the test cadence is the tighter test shape; the only live proof of the 60 s bound is the test, not a compose-stack kill drill; multi-replica recovery is S15 territory.

**SLO-5 — duplicate-delivery idempotency.**
- SLI: number of domain transitions + business records produced by 100 deliveries of one event ID.
- Target: exactly 1 transition + 1 business record.
- Method/fixture: `DuplicateAndReorderedEventsIT` — 100 sequential deliveries through the production `InboxDedupService`: 1 `PROCESSED`, 99 `OTHER_CLAIMED`, one state-machine transition, one history row, one inbox row.
- Verdict (2026-12-22): PASS (test-backed) — fresh re-run green ([§9](#9-integration-test-re-runs-targets-35-on-the-current-tree)).
- Scope: in-process sequential delivery at exactly 100 copies, not a broker spike; the 2-copy and 5-copy mechanism proofs remain valid as supporting evidence.

**Carried closing note (§12.3, verbatim in intent):** these are learning targets for a measurable local stand, not universal performance promises. CPU/RAM/container versions/partitions are fixed together with the k6 record — see [§2](#2-environment) (frozen baseline + fresh delta) and [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md).

## 9. Integration-test re-runs (targets 3–5 on the current tree)

Fresh re-runs of the three test-backed IT classes, executed by the orchestrator workstream on 2026-12-22 with `--rerun-tasks` (exit 0, BUILD SUCCESSFUL in 49 s):

```bash
./gradlew :apps:agentflow-app:integrationTest \
  --tests '*OutboxCommitToPublishLatencyIT*' \
  --tests '*WorkflowWorkerCrashRecoveryIT*' \
  --tests '*DuplicateAndReorderedEventsIT*' \
  --rerun-tasks
```

JUnit XML verdicts (read from `apps/agentflow-app/build/test-results/integrationTest/TEST-*.xml`, mtime 2026-12-22T10:21:39 +0300 — after the last edit to the tested sources):

| Class | tests | failures | errors | skipped |
|---|---|---|---|---|
| `OutboxCommitToPublishLatencyIT` | 1 | 0 | 0 | 0 |
| `DuplicateAndReorderedEventsIT` | 3 | 0 | 0 | 0 |
| `WorkflowWorkerCrashRecoveryIT` | 3 | 0 | 0 | 0 |
| **TOTAL** | **7** | **0** | **0** | **0** |

This report is docs-only and ran no Gradle itself; the re-runs above are recorded as orchestrator evidence with their XML counts.

## 10. Reproducibility — the exact command set

The acceptance criterion ("результаты можно воспроизвести по указанным командам") is demonstrated, not just documented: this command set was executed end-to-end on 2026-12-22 (the raw k6 logs and scrape files are scratch artifacts of the orchestrator session; the exported numbers are embedded in [§4](#4-results)). Run from the repo root.

```bash
# 1. infrastructure (the same profiles the stand was brought up with)
docker compose --file infra/compose/docker-compose.yml \
  --profile core --profile messaging --profile identity up -d

# 2. migrations (explicit step — the app defaults spring.flyway.enabled=false)
./gradlew flywayMigrate        # observed: "Schema public is up to date"

# 3. test users (5 updated; tenants tenant-a/tenant-b ACTIVE)
python3 scripts/create-test-users.py

# 4. the app — api role, NO worker
./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'

# 5. fixture: verify-or-seed the active workflow (ADMIN token) via the API pattern
#    used by scripts/e2e-happy-path.sh phase 3:
#      POST /api/v1/workflows                       -> create definition
#      POST /api/v1/workflows/{id}/versions         -> create version (201)
#      POST /api/v1/workflows/{id}/versions/{versionId}/activate
#    This session seeded workflow fa05ccca-bee4-42c9-96d2-b2665b3a2540
#    (version 0567e544-cf0d-4079-aa9d-ad762aaa93a8, v1 ACTIVATED) and KB
#    ce6410bc-896e-49df-ada0-2da407f3f704 (ACTIVE, nomic-embed-text).
#    Prerequisite: without an active workflow every create is a 404 (counted
#    as rejected) and the scenario is not evidence. See also the follow-up in
#    §14 about the README prerequisite wording (since fixed).

# 6. fresh member token per run (token rule below), then the k6 runs:
mkdir -p docs/load-tests/results   # k6 silently skips the export otherwise

k6 run \
  -e BASE_URL=http://localhost:8080 \
  -e WORKFLOW_ID=fa05ccca-bee4-42c9-96d2-b2665b3a2540 \
  -e VUS=40 -e DURATION=60s \
  --summary-trend-stats='med,p(90),p(95),p(99),avg,max' \
  --summary-export=docs/load-tests/results/final-confirm-40.summary.json \
  docs/load-tests/create-run-status.k6.js
# repeat with -e VUS=60 and --summary-export=...final-confirm-60.summary.json
```

**Token rule (host-specific, recorded so the next run does not repeat the mistake):** a fresh member token is minted per run (`python3 scripts/get-user-token.py tenant-a-member`, PKCE, ~5 min lifetime), written to a scratch file, and loaded into the k6 process environment through a `printf -v` indirection wrapper — never inline on the command line, never in argv, never via `-e`, never echoed. The literal `TOKEN=<var>` assignment pattern (assigning the shell variable to the `TOKEN` env key directly on the k6 command line) gets mangled by the secret-masking layers on this host, producing an empty token and a 401 storm — the invalidated attempt-1 run in [§12](#12-run-history--invalidated-and-auxiliary-runs) is the evidence. The scenario documents the standard pattern in [`README.md`](README.md); the wrapper indirection is the host-specific fix this session used.

**Mid-run scrape (optional, for the resource evidence):** at ~T+25 s into a run, `GET /actuator/prometheus` with a member Bearer token (http 200) — the scrape values in [§5.1](#51-mid-run-scrape-fresh-during-the-60-vu-run-t25-s) are the record of one such scrape.

## 11. Teardown record

Torn down the way it was brought up — no volume wipe (verified):

- app stopped (`taskkill /F /PID 8284` → "process terminated", port 8080 free);
- `docker compose --file infra/compose/docker-compose.yml --profile core --profile messaging --profile identity down` **without `-v`** — 7 containers + networks removed;
- volumes preserved: `agentflow-pgdata`, `agentflow-kafka`, `agentflow-redis`, `agentflow-garage-data`, `agentflow-garage-meta`, `agentflow-keycloak-data` (plus the loki/observability/ollama/prometheus volumes from other profiles, untouched);
- scratch hygiene: the token file and probe artifacts were removed.

## 12. Run history — invalidated and auxiliary runs

Recorded for honesty; none of these is cited as a result:

- **Attempt-1 (40 VU) — INVALIDATED.** The inline `TOKEN=<var>` assignment pattern was mangled by the secret-masking layers on this host, yielding an empty token and a 401 storm: checks 0 passes / 799926 fails, `creates_rejected` 799926, create med 2 ms. Log: `k6-40-attempt1-token-corrupt.log` (scratch). Export discarded. This run measures the masking layer, not the application.
- **Smoke (1 VU × 10 s)** after the `printf -v` wrapper fix: healthy — checks 80 / 0 fails, 0 rejected creates. It proved the token path; its export was deleted (a smoke run is not a measurement).
- **Scrape-run (60 VU × 60 s)** re-run solely for the genuine mid-run scrape: the first two "background" scrape launches had run synchronously (mtime proof: the first scrape file was written after the k6 log had ended), so the scrape would not have been mid-run. The re-run finished 60 / 0 interrupted; its one-off export was deleted, and the record keeps `final-confirm-60.summary.json` as the 60 VU measurement.

## 13. What is NOT claimed

- **No production performance claim** — every number is a local-host `api`-only measurement on a dev machine.
- **No workflow-duration claim** — the workerless fixture never executes steps; full duration is a different measurement (operator path: worker-capable profile + workflow + provider).
- **No terminal-state distribution** — `SUCCEEDED`/`FAILED`/`CANCELLED` counters stay absent (zero) in the workerless runs; the horizon counter carries the count.
- **No Kafka-lag figure and no outbox-drain measurement** — the `api`-only profile wires no publisher; outbox rows accumulate by design. The S14-era structural gauges (pending/oldest-age, undrained) are historical evidence in [`s14-14-saturation-report.md`](s14-14-saturation-report.md), not a fresh figure, and the accumulation is documented behavior — not a defect discovered by this benchmark.
- **No warm-cache claim** — the cache is not live; the uncached read path is the only evidence (decision: [`s14-18-cache-decision.md`](s14-18-cache-decision.md)).
- **No tree-effect claim from the frozen-vs-fresh deltas** — see [§4.4](#44-frozen-vs-fresh--honest-drift-reading).
- **No live-broker commit→publish proof and no live worker-kill drill** — targets 3 and 4 remain test-scoped (S14-16 precedent); making them live claims would widen scope beyond this task.
- **No new runtime pool verification** — this session's scrape carried no `hikari_*` series ([§5.2](#52-honest-reading)); the S14-era runtime pool readings are the only pool evidence on record.

## 14. Follow-ups

- **Stale prerequisite wording in [`README.md`](README.md) (record, do not fix here).** The load-tests README prerequisite claims the HTTP API has no version-creation endpoint — it lists only the definition-create endpoint (`POST /api/v1/workflows`) and the activate endpoint (`POST /api/v1/workflows/{id}/versions/{versionId}/activate`). That is **stale**: `POST /api/v1/workflows/{id}/versions` exists and works (201) — it is mapped in `AccessMatrix` (`WORKFLOW_WRITE`), implemented in `WorkflowDefinitionController` (`@PostMapping("/{workflowId}/versions")`), exercised by [`scripts/e2e-happy-path.sh`](../../scripts/e2e-happy-path.sh) phase 3 (expects 201), and used by this session's seed. The same stale claim also appears in the k6 script's guard message ([`create-run-status.k6.js`](create-run-status.k6.js), prerequisite error text). Fixing both is outside this task's allowlist — recorded here for the records pass, **which fixed both**: the README prerequisite and the k6 guard message now describe the full API seed path (the S16-14 devlog section records the fix).
- **Marker sweep (orchestrator-owned).** The live docs that defer "formal SLO definitions" to S16-14 (`docs/README.md`, `docs/observability/README.md`, `docs/observability/metrics.md`) are swept to point at [§8.2](#82-formal-slo-definitions) in the records pass — decision D2, Option 1.

## 15. Sources

Every number in this report traces to one of the named sources below — no figure is from memory.

| Element | Source |
|---|---|
| Fresh 40/60 VU counters + latencies ([§4](#4-results)) | k6 exports `final-confirm-40.summary.json`, `final-confirm-60.summary.json` (local, git-ignored; numbers embedded inline) |
| Frozen baseline latencies ([§4](#4-results)) | k6 exports `s14-15-final-40.summary.json`, `s14-15-final-60.summary.json` (local, git-ignored; numbers embedded inline; cross-checked against [`s14-16-slo-assessment.md`](s14-16-slo-assessment.md) §3/§4) |
| Drift deltas ([§4.4](#44-frozen-vs-fresh--honest-drift-reading)) | computed from the two datasets above |
| Throughput ([§4.5](#45-throughput-and-error-rate)) | `http_reqs` / `agentflow_load_creates_total` rates in the fresh exports |
| Mid-run scrape ([§5.1](#51-mid-run-scrape-fresh-during-the-60-vu-run-t25-s)) | `scrape-60-mid.txt` (scratch); values verbatim |
| IT re-run counts ([§9](#9-integration-test-re-runs-targets-35-on-the-current-tree)) | JUnit XML `apps/agentflow-app/build/test-results/integrationTest/TEST-*.xml`, mtime 2026-12-22T10:21:39 +0300 |
| Environment delta ([§2.2](#22-fresh-confirmation-environment-2026-12-22)) | frozen at 2026-12-22T07:18:22Z: `git`, `docker inspect` digests, k6 version |
| S14 frozen evidence (environment, saturation, bottleneck, SLO verdicts) | [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md), [`s14-14-saturation-report.md`](s14-14-saturation-report.md), [`s14-15-create-run-burst.md`](s14-15-create-run-burst.md), [`s14-16-slo-assessment.md`](s14-16-slo-assessment.md), [`s14-18-cache-decision.md`](s14-18-cache-decision.md) |
| Methodology, comparison rules, k6 mechanics | [`../performance/benchmarking.md`](../performance/benchmarking.md) |
| Scenario + parameters + metric catalogue | [`create-run-status.k6.js`](create-run-status.k6.js), [`README.md`](README.md) |
| §12.3 targets | [`../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md) |
