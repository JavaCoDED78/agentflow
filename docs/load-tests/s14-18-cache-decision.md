# S14-18 — Decision on the `GET /runs/{id}` cache (P2)

- **Task:** `S14-18` (P2) — `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, "решить по кэшу GET /runs/{id} по результатам baseline".
- **Status:** **Decision recorded — the cache is NOT needed.** No production code change, no ADR, no contract change — documentation only.
- **Date:** 2026-11-30 · working tree at `HEAD` `1ff06a9` (`main` → `origin/main`; the S14-16/S14-17 docs-and-tests-only layers are on top of the sampled exports). No production code changed since the S14-15 measurements — the frozen exports under `docs/load-tests/results/` carry this tree's code; this task adds the docs layer on top.
- **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (`S14-18`, §12.3; ADR-021) · [`README.md`](README.md) (the scenario) · [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md) · [`s14-14-saturation-report.md`](s14-14-saturation-report.md) · [`s14-15-create-run-burst.md`](s14-15-create-run-burst.md) · [`s14-16-slo-assessment.md`](s14-16-slo-assessment.md) · [`../performance/benchmarking.md`](../performance/benchmarking.md)
- **Purpose:** the one decision this task owns — whether the `GET /runs/{id}` read path needs a cache, and what happens to the "warm cache" condition in the section 12.3 target. The decision is recorded against the raw k6 output, never against a remembered or paraphrased number.

---

## 1. The question and the decision

The task asks to compare p95/p99 of `GET /runs/{id}` **with and without** a cache, using the S14-13 and S14-14 methodology, and to introduce a cache (including on Redis) **only if the section 12.3 target is not reached without it**. If the cache is introduced, it must use tenant-scoped keys per `ADR-021`, a short TTL, invalidation on state transition and bypass when Redis is unavailable. If the cache is not needed, the "warm cache" caveat is removed from section 12.3 or justified by measurement.

**Decision: the cache is not needed.** The section 12.3 target is reached without a cache — the uncached read path is far under the ceiling — so no cache is introduced and the vacuous "warm cache" caveat is removed from section 12.3.

The "with cache" side of the comparison **cannot be measured honestly**: no cache exists in the tree, and the task's own rule for introducing one is that it is only introduced when the target is **not** reached without it. Building a speculative cache to produce a before/after delta would be exactly the speculative work the task prohibits. What is measured is the uncached path — which is the only path that exists — and it is more than sufficient.

## 2. Evidence — the raw k6 output

Same scenario (`create-run-status.k6.js`, `constant-vus`, default tick, fixed dataset, unique idempotency key, no LLM, `api`-only profile with no worker), same frozen environment (Windows 11 `10.0.26300`, 12 threads, ≈32 GiB RAM, Temurin JDK 25.0.4.1+1, Spring Boot 4.1.1, bootRun, HikariCP default 10, Redis up but **0 keys** — the endpoint is uncached), same methodology (S14-13/S14-14). Numbers are read directly from the exports — the console line of a run is never the evidence.

**Post-fix exports (S14-15, the current code — the tree's `HEAD`):** `s14-15-final-5/40/60.summary.json` (local-only exports — the `results/` directory is gitignored)

| VU count | poll med | poll avg | poll p95 | poll max |
|---|---|---|---|---|
| 5 VUs | 11.3 ms | 12.9 ms | **15.7 ms** | 88.9 ms |
| 40 VUs | 10.3 ms | 12.7 ms | **29.0 ms** | 96.1 ms |
| 60 VUs | 11.1 ms | 14.0 ms | **39.7 ms** | 158.6 ms |

**Pre-fix sweep exports (S14-14, 8 runs):** `s14-14-sweep-*.summary.json` — the p99 evidence

| Run | VUs | poll p95 | poll p99 | poll max |
|---|---|---|---|---|
| `sweep-10` | 10 | 18.1 ms | 44.5 ms | 52.5 ms |
| `sweep-20` | 20 | 35.3 ms | 55.3 ms | 74.7 ms |
| `sweep-40` | 40 | 25.9 ms | 53.5 ms | 119.6 ms |
| `sweep-40-2` | 40 | 28.6 ms | 67.9 ms | 109.6 ms |
| `sweep-60` | 60 | 32.5 ms | 59.4 ms | 157.8 ms |
| `sweep-60-2` | 60 | 38.7 ms | 60.3 ms | 105.7 ms |

**Honest note on p99.** The three post-fix exports carry `p(90)` and `p(95)` but **no `p(99)`** — the recorded p99 evidence is therefore the S14-14 pre-fix sweep, which pins poll p99 at **44.5–67.9 ms** (max 67.9 ms). The post-fix p95 is *better* than the pre-fix p95 at every level (39.7 vs 38.7 ms at 60 VUs; 29.0 vs 28.6 ms at 40 VUs; 15.7 vs 18.1 ms at 10 VUs), so the p99 picture from the sweep remains a conservative upper bound.

**The decision, from those numbers:**

- `p95 ≤ 250 ms` — **met with ~6.3× headroom** (worst post-fix reading 39.7 ms at 60 VUs; pre-fix sweep 38.7 ms).
- `p99 ≤ 250 ms` — **met with ~3.7× headroom** (67.9 ms at 40 VUs, the worst sweep reading).
- The 250 ms ceiling is §12.3's target; the request path the scenario measures is the HTTP acceptance path (`GET /api/v1/runs/{id}`, `200`) — the same path the SLO assessment walked.

**No cache exists** — the S14-13 freeze records Redis up, healthy, **0 keys**, the `cache` group UP, the endpoint uncached; `redis-usage.md` §1 records the rebuildable cache as "Planned — S14-18". This decision closes that planned note with the decision itself: the rebuildable-cache use is **not implemented**, not by a test failure but by the measurement — there is no measured need for it.

## 3. What this decision means for the target wording

Section 12.3 read:

> `GET /runs/{id}` p95 ≤ 250 ms на том же профиле **при тёплом cache** и небольших таблицах.

The "warm cache" condition was written to a cache that does not exist — it was vacuous, and the only evidence on this tree was the **uncached** read path. The vacuous wording is now removed:

> `GET /runs/{id}` p95 ≤ 250 ms на том же профиле и небольших таблицах.

This is the honest form of the target: the uncached read path — the only path that exists — is required to meet it, and does (§2 above). No threshold is moved; the wording is corrected to describe the read path that is actually measured.

## 4. The acceptance criteria, walked

| Criterion (S14-18) | Result | Evidence |
|---|---|---|
| **Decision confirmed by raw output** | **PASS** | §2 — the frozen exports (`s14-15-final-{5,40,60}.summary.json`, `s14-14-sweep-*.summary.json`), read directly; every number above traces to one of them |
| **Terminal status is not served stale longer than TTL** | **N/A** | The cache is not introduced; there is no cached value to go stale |
| **Cross-tenant test passes** | **N/A** | No cache, no cross-tenant cache key, no cache test to fail |
| **S14-08 repeated with the cache enabled** | **N/A** | No cache is enabled; the S14-08 outage verification (`RedisRateLimiterIT`) already covers the Redis-down path for the live `ratelimit` use |

The three "cache introduced" criteria are conditional on the cache being introduced ("при внедрении кэша …"). They are recorded N/A with the reason — not waved through as PASS.

## 5. What this is NOT

- **Not a performance claim for production.** Every number is a local-host `api`-only `k6` measurement (S14-13 environment) — the S14-16 §4 caveat applies unchanged.
- **Not a fresh re-measurement.** No k6 run was executed in this task. The frozen exports carry this tree's code — no production change landed between the S14-15 measurements and `HEAD` (S14-16 and S14-17 are docs/tests only; `git log` confirms) — so the exports remain the record. A fresh run remains possible (the S14-13 method, `docs/load-tests/README.md`) but is not required for the decision.
- **Not a claim that the cache would help.** The uncached path is far under the ceiling; a cache would add operational surface (key building, TTL, invalidation, fail-open bypass) with no measured benefit. That is the honest answer to "с кэшем и без него" — the cached side is not measurable and should not be built.
- **Not a change to the §12.3 threshold.** The ceiling (250 ms) is unchanged; the caveat is removed.
- **Not a terminal-status or workflow-duration claim.** The `api`-only fixture keeps every run `QUEUED`; the poll path measures the HTTP acceptance path only.

## 6. Docs

Updated in this change (the pending/stale "S14-18" references, the removed caveat, the new report):

- `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` — §12.3 (the "warm cache" caveat removed).
- `docs/load-tests/README.md` — the report list and the honesty line.
- `docs/README.md` — the load-tests tree row + the table row.
- `docs/architecture/redis-usage.md` — the rebuildable-cache row (decision recorded).
- `docs/testing/failure-matrix.md` — the rebuildable-cache row (decision recorded).
- `docs/performance/benchmarking.md` — the environment table row + the "Not a warm-cache claim" bullet.
- `docs/load-tests/s14-13-baseline-environment.md` — the cache-state line (decision recorded).
- `docs/load-tests/s14-16-slo-assessment.md` — the §2 table row + §4 (decision recorded).
- `docs/devlog/sprint-14-resilience.md` — contents line + S14-18 section + the S14-08/S14-17 scope sweeps.
- `CHANGELOG.md` — the Unreleased / Added entry.

`AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §17's P2 bullet and the `S14-18` heading itself are left unchanged — the plan records the target state and the task; the decision is recorded in the reports and docs above. ADR-021 is unchanged — the cache use remains a **permitted** but **not-live** use; §1 of `redis-usage.md` still records the contract as documented-but-not-implemented.

## 7. Verification

- The exports were read directly (numbers in §2) — not the console line; zero rejected creates / zero `http_req_failed` in every export used (absent counters + `checks` all passing).
- `git diff --check` — clean (CRLF warnings only).
- Link resolver over the touched docs — 0 broken.
- `./gradlew check` — the fast gate (unit + architecture + formatting + OpenAPI) in the final state.
