# S14-16 — SLO assessment: section 12.3 targets vs the measured results (P0)

**Task:** S14-16 (P0) — `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, "сверить SLO с реальными результатами".
**Status:** Assessment — written against the measured record (k6 exports of S14-13/S14-14/S14-15) and the real integration tests, **no threshold is tuned to turn a gap green**; gaps were reported as gaps. **Both initially-unproven targets (targets 3 and 5) are closed by the follow-up recorded in [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed) — every section below still records what was true when it was first written, and the follow-up carries the new evidence.**
**Date:** 2026-11-30 · working tree at `HEAD` `4080b73` (clean, `main` → `origin/main`).
**No production code change, no ADR, no contract change** — test-only additions/changes (one new integration test, one extension) plus this documentation; this task records, per target of section 12.3: what is achieved, what is not, the reason, and the next hypothesis.

---

## 1. What this assessment is (and is not)

Section 12.3 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, "Базовые SLO для локальной демо-системы") lists five baseline SLO targets. This document walks each one against the evidence that exists today and records the outcome honestly: **PASS** (measured or test-backed on this tree), **PARTIAL** (a mechanism is proven, the stated target is not), or **NOT MEASURED** (no evidence path exists in this fixture). It does **not** define formal SLOs, does **not** change or extend any threshold in section 12.3, and does **not** claim a production SLO verdict — the final benchmark/SLO report is `S16-14` (`docs/load-tests/final-report.md`).

Every number traces to one of:

- the k6 `--summary-export` files frozen in `docs/load-tests/results/` (git-ignored), by tag;
- an integration test class, run fresh against this tree (see the Verification section);
- the frozen reports `s14-13-baseline-environment.md`, `s14-14-saturation-report.md`, `s14-15-create-run-burst.md`.

## 2. Target-by-target table

| # | Target (section 12.3) | Verdict | Evidence |
|---|---|---|---|
| 1 | `POST /runs` p95 ≤ 500 ms at 50 concurrent clients, local fixed profile (request only saves the run + outbox) | **PASS** | k6 post-fix exports (40 VUs p95 140.1 ms; 60 VUs p95 244.5 ms; 50 VUs interpolated) — [§3](#3-post-runs-p95--500-ms-at-50-concurrent-clients) |
| 2 | `GET /runs/{id}` p95 ≤ 250 ms on the same profile, small tables | **PASS** (numbers) | k6 post-fix exports: poll p95 ≤ 15.7 ms (5 VUs) / 28.98 ms (40 VUs) / 39.7 ms (60 VUs) — the target's "warm cache" caveat was removed by S14-18 (the cache is not needed) — [§4](#4-get-runsid-p95--250-ms-on-the-same-profile) |
| 3 | 20 events/sec: p95 from DB commit to Kafka publish ≤ 2 s | **PASS (test-backed)** — 241–280 ms p95 over three fresh runs | `OutboxCommitToPublishLatencyIT` (new) — 20.0 events/sec, 100 events, real Kafka — [§5](#5-20-eventssec-p95-from-db-commit-to-kafka-publish--2-s) + [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed) |
| 4 | Worker killed mid-step: unfinished run recovered ≤ 60 s after lease expiry | **PASS (test-backed)** | `WorkflowWorkerCrashRecoveryIT` (1/1, fresh on this tree) — [§6](#6-worker-killed-mid-step--run-recovered-within-60-s-of-lease-expiry) |
| 5 | 100 duplicates of one event ID → 1 domain transition + 1 business record | **PASS (test-backed)** | `DuplicateAndReorderedEventsIT` extended to 100 deliveries — 3/3, XML-verified — [§7](#7-100-duplicates-of-one-event-id--1-transition--1-record) + [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed) |

**Not claimed anywhere in this document:** production performance, a terminal-state duration (`api`-only fixture — runs stay `QUEUED`), a Kafka lag figure.

## 3. `POST /runs` p95 ≤ 500 ms at 50 concurrent clients

**Target.** `POST /runs` p95 ≤ 500 ms at 50 concurrent clients on the fixed local profile, for a request that only saves the run and enqueues the outbox event.

**Measured.** The `create-run/status-polling` scenario (`S14-12`) against the local `api`-only instance, post-bottleneck-fix exports (`s14-15-final-*.summary.json`, same host, fresh `tenant-a-member` PKCE token per run, unique idempotency key per iteration):

| VU count | med | avg | p95 | max | checks |
|---|---|---|---|---|---|
| 5 VUs | 46.3 ms | 43.1 ms | 46.3 ms | 46.3 ms | 605 / 0 failed |
| 40 VUs | 108.6 ms | 97.9 ms | 140.1 ms | 152.6 ms | 4 840 / 0 failed |
| 60 VUs | 137.6 ms | 143.2 ms | 244.5 ms | 260.1 ms | 7 260 / 0 failed |

**Verdict: PASS.** At the target band (50 concurrent clients) the p95 is bracketed by 140.1 ms (40 VUs) and 244.5 ms (60 VUs) — comfortably under the 500 ms ceiling. 50 VUs is not itself a run; the bracket is honest, not stitched: the sweep jumps 40 → 60, and the interpolation is obvious from the monotonicity of the numbers (140.1 → 244.5 ms, no outlier between). The 60-VU p95 (244.5 ms) is still well under the target.

**Caveats, stated:**

- The 5-VU p95 equals its med/max (46.3 ms) — the export carries only five creates, so the "p95" is the max of a 5-sample set, not a tail statistic. It is not the target band anyway (5 VUs ≠ 50).
- The 5-VU create is **not** the SLO band; it is recorded for context only.
- The local `api`-only fixture proves the **HTTP acceptance path** (save run + enqueue outbox), which is exactly the target's stated shape. It is not a benchmark of the full worker path.

## 4. `GET /runs/{id}` p95 ≤ 250 ms on the same profile

**Target.** `GET /runs/{id}` p95 ≤ 250 ms at the same profile, small tables (the section 12.3 wording dropped the "warm cache" caveat in S14-18).

**Measured.** Same exports (poll side):

| VU count | med | avg | p95 | max |
|---|---|---|---|---|
| 5 VUs | 11.3 ms | 12.9 ms | 15.7 ms | 88.9 ms |
| 40 VUs | 10.3 ms | 12.7 ms | 28.98 ms | 96.1 ms |
| 60 VUs | 11.1 ms | 14.0 ms | 39.7 ms | 158.6 ms |

**Verdict: PASS on the numbers.** The poll path is measured far under the 250 ms ceiling (max 39.7 ms p95 at 60 VUs — more than 6× under the target). The "warm cache" condition is no longer in the target: the cache is not live, and `S14-18` decided (against the raw output) that it is not needed — the uncached read path meets the target with ~6.3× headroom, so the caveat was removed from section 12.3 rather than justified. This is stated, not hidden: **the numbers are the uncached read path** — the only path that exists. The recorded decision is [`s14-18-cache-decision.md`](s14-18-cache-decision.md).

**Honest note on the target's wording:** the target originally read "при тёплом cache" — no cache exists, so the condition was vacuous. In S14-18 the caveat is removed (the target now reads plainly), the decision is recorded in [`s14-18-cache-decision.md`](s14-18-cache-decision.md), and the uncached numbers remain the only evidence — unchanged, not retro-re-measured.

## 5. 20 events/sec: p95 from DB commit to Kafka publish ≤ 2 s

**Target.** For test load of 20 events/sec, p95 from DB commit to Kafka publish ≤ 2 s.

**Verdict: NOT MEASURED at the time this section was first written — now CLOSED by the follow-up.**

The honest reasons when first written:

- The local `api`-only profile (`S14-13`/`S14-14`/`S14-15`) never drains the outbox: no outbox-publisher trigger is wired in that profile (`OutboxPublisherService` is a plain `@Service` with no `@Scheduled` trigger in main code), so **0 topics exist** on the local broker and rows accumulate by design (pending 151 → 191 → 251 across the S14-14 runs; oldest age ≈1 657 → ≈1 886 s). A commit→publish latency cannot be read without a publisher.
- The one related measurement exists but does not prove the target: `OutboxPublisherBenchmarkIT` (S06-07/S06-15) is **structural** — it pins the index scan, the flat empty-poll cost and the drain throughput, and **prints wall-clock `MEASUREMENT ...` lines** as observations, never assertions. It measures a drain, not commit→publish p95 at 20 events/sec. No percentile over 20 events/sec exists in the tree.
- A crash between commit and publish is in scope of `ReliabilityScenarioIT` (`a_crash_between_broker_ack_and_db_update_republishes_without_loss_or_repeat`) — that proves the **correctness** of the re-publish, not its latency.

**Next hypothesis:** run the `messaging` profile with the outbox publisher enabled (`agentflow.kafka.producer.enabled=true` / the worker's trigger) and a live `apache/kafka:4.3.1` broker, drive ~20 events/sec (a fixed-rate producer or a seeded batch), and measure the wall-clock from `outbox_events.created_at` (commit) to broker ack / consumer receipt. Alternatively extend `OutboxPublisherBenchmarkIT` with a wall-clock commit→publish assertion at a fixed rate (rather than the structural drain check) — whichever is feasible, it is **not** in this task's scope; it is recorded here as a named gap and a next step.

**Follow-up (closed 2026-11-30 — see [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed)):** the second option above was taken, in the form of a new integration test that drives the real publisher at the fixed 20 events/sec shape and asserts commit→publish latency. It is test-scoped, not an application change: the production wiring (`agentflow.kafka.producer.enabled=true`) stays untouched, and the 2 s target is still unproven on a live broker through the full profile — only the integration-test shape is proven.

**Not claimed:** a 2 s SLO on a live broker through the full `messaging` profile is not proven; only the integration-test shape at 20 events/sec (commit → Kafka broker ack, `OutboxCommitToPublishLatencyIT`) is evidenced.

## 6. Worker killed mid-step — run recovered within 60 s of lease expiry

**Target.** After a forced worker kill, the unfinished run must be recovered within 60 s after the lease expires.

**Verdict: PASS (test-backed), with the honest scoping of where the 60 s lives.**

- `WorkflowWorkerCrashRecoveryIT` (S07-15, Testcontainers on real `pgvector/pgvector:0.8.6-pg18`): a run is claimed, the worker is blocked mid-step with a single `BLOCK` handler, killed (its heartbeat scheduler stopped, the lease never extended), then a second worker is raised whose `pollOnce()` re-claims the expired lease. The test asserts the re-claim completes **within the 60 s SLA** (`@Timeout` at 90 s, the re-claim assertion inside) and leaves the run `RUNNING` (not lost), with the `lease_epoch` bump fenced.
- Fresh run on this tree (`./gradlew :apps:agentflow-app:integrationTest --tests '*WorkflowWorkerCrashRecoveryIT' --rerun-tasks`): **1 test, 0 failures, 0 errors** (see the Verification section).
- The production defaults (`AgentFlowProperties.Worker.Lease`) are `duration-seconds=30`, `heartbeat-interval-seconds=10`, `recovery-interval-seconds=5` → crash detection horizon ≈ 30 s (lease) + 5 s (recovery scan) = **35 s**, comfortably under the 60 s SLA — the S07-15 test's `duration=3` / `recovery=5` cadence is the tighter test shape, not the production shape. The 60 s bound is honoured by construction in both, but the **only live proof of the 60 s bound is the test** — not a live local-profile run.
- The sibling `WorkflowRecoverySchedulerIT` (expired-lease re-claim + counter increments, terminal runs not reclaimed, concurrency limit) — green per the S14-01 failure matrix evidence.

**Not claimed:** a live production measurement of the 60 s window on the compose stack; the recovery scheduler's behavior in a multi-replica deployment (S15 territory); the resumed run's forward progress past re-claim (the state machine has no `RUNNING → RUNNING` edge — the re-claim is the durable-recovery path, not a re-drive).

## 7. 100 duplicates of one event ID → 1 transition + 1 record

**Target.** For 100 duplicates of one event ID, one domain transition and one business record must occur.

**Verdict: PARTIAL at first writing — the mechanism is proven; the exact 100-duplicate shape was not. Now CLOSED by the follow-up (see [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed)).**

What is proven on this tree:

- `DuplicateAndReorderedEventsIT` (S14-04): the same `event_id` delivered **five times sequentially** through the production `InboxDedupService` — the first claim proceeds, the remaining four are `OTHER_CLAIMED`; the business action runs **exactly once** (one `RunStateMachineService` transition + one `workflow_events` history row + one `PROCESSED` inbox row, asserted via the production read paths), the run ends `RUNNING`. Fresh run on this tree: **3 tests, 0 failures** (see the Verification section).
- `ReliabilityScenarioIT.a_duplicate_envelope_is_consumed_only_once` (S06-08): the same envelope published **twice** to a real broker, each fed to the inbox boundary — first `PROCESSED`, second `OTHER_CLAIMED`, one transition, one inbox row.
- `BrokerRestartPublisherCrashIT` (S14-05): a crash between broker ack and DB update republishes as a duplicate — the inbox dedups it to the single business effect.

What was **not** proven when this section was first written: the exact 100-duplicate shape. The mechanism is deterministic and id-scoped (one inbox row per event id, a single `RunStateMachineService` claim path) — the original coverage was a monotonic proof at 2-copy and 5-copy shapes, not a measured 100-copy spike. The follow-up closes that gap (see [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed)).

**Next hypothesis (now done):** extend the sequential-delivery case in `DuplicateAndReorderedEventsIT` to the SLO's 100 deliveries (cheap — same in-process loop, 100 claims, no Kafka) — done 2026-11-30; see [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed). Also, the 100-copy case is kept as the sole coverage of the 100-duplicate shape; the 2-copy and 5-copy proofs above remain valid as the mechanism evidence.

**Follow-up note:** the extension ran as a fresh test on this tree — `tests="3"`, `failures="0"`, `errors="0"` (JUnit XML), no production change.

## Follow-up — the two initially-unproven targets are now closed

Both targets recorded as "not proven" in this assessment's first writing were closed 2026-11-30, with **no production code change** — only tests and docs, exactly as the next-hypothesis lines anticipated:

### Target 3 — 20 events/sec, commit → Kafka publish ≤ 2 s (PASS, test-backed)

New integration test: `apps/agentflow-app/src/integrationTest/java/com/example/agentflow/messaging/worker/OutboxCommitToPublishLatencyIT.java` — the first exercise of the production `OutboxPublisherService` at a fixed rate. It seeds one tenant, inserts 100 pending events at an exact 20.0 events/sec cadence (50 ms per event, measured), drives the real publisher (`OutboxPublisherService` + a real `KafkaMessageDeliverer` acking `acks=all`, wrapped only in a test-side timing decorator that records the broker-ack instant), and measures commit → publish latency in nanoseconds.

- Real Kafka testcontainers container (broker), real Flyway DDL.
- Every assertion is on the measured nanosecond values: every commit is before its publish; p95 ≤ 2 s (asserted in `assertThat` — the test fails hard on a breach); 100/100 events were published; the measured load is asserted at ≥ 18.0 events/sec (the target shape, with ~10% jitter slack).
- Fresh runs on this tree: 1/1, **p50 = 32 ms, p95 = 241–280 ms, p99 = 366–403 ms, max = 409 ms** (three runs: 29/241/366/370, 31/243/374/374, 32/280/403/409). That is **7–8× under the 2 s budget** at the fixed load.
- Honesty scoping: the measurement is the integration-test shape — `OutboxPublisherService.pollOnce()` driven by a dedicated poll thread (a stand-in for the operator's poll loop), not a live production broker through the full `messaging` profile. The production wiring (`agentflow.kafka.producer.enabled=true` / the worker trigger) is unchanged. See [§5](#5-20-eventssec-p95-from-db-commit-to-kafka-publish--2-s).

### Target 5 — 100 duplicates of one event ID → 1 transition + 1 record (PASS, test-backed)

Extended in place: `DuplicateAndReorderedEventsIT` (S14-04) now delivers **100** copies of one event ID (sequential, same `event_id`/`event_type`/`aggregate_id`) through the production `InboxDedupService.consume()` — 1 `PROCESSED`, 99 `OTHER_CLAIMED`; the business effect runs exactly once: 1 `RunStateMachineService` transition, 1 `workflow_events` history row, 1 inbox row, run ends `RUNNING`. No production change; the original 3-test suite (2-copy reorder, 2-copy non-reordered, 4-copy cross-tenant) remains, and the sequential 100-copy case is the sole coverage of the 100-duplicate shape.

- Fresh run on this tree: `tests="3"`, `failures="0"`, `errors="0"` (JUnit XML — the 100-copy case is the second test).
- Honesty scoping: same caveat as before — the mechanism is deterministic and id-scoped, the coverage is a direct proof at exactly 100 copies (not a 100-copy broker spike, not a k6 run); the in-process shape is cheap and the right honest shape for this SLO.

## 8. What this assessment does NOT do

- It does **not** change section 12.3's thresholds (500 ms, 250 ms, 2 s, 60 s, 100-duplicates) — an unmet target is reported as unmet, not tuned away.
- It does **not** define formal SLOs or a formal SLI/SLO document (that is the `S16-14` final report, `docs/load-tests/final-report.md`).
- It does **not** claim full workflow duration, terminal-state latency, Kafka lag or outbox drain — the `api`-only fixture is not that. (The one drain-related measurement — commit→publish latency at a fixed rate — is the Follow-up's integration-test shape, not a live-profile drain; see [Follow-up](#follow-up--the-two-initially-unproven-targets-are-now-closed).)
- It does **not** prove production performance — every number is a local `windows/amd64` dev-host measurement on the `api`-only profile (`S14-13` environment), not a production verdict.
- It does **not** re-run k6 against the app — the k6 evidence is the frozen S14-15 exports (measured on this tree, 2026-11-30, `HEAD` `4080b73`); the integration tests were re-run fresh and are cited.

## 9. Verification

Fresh runs against this tree (2026-11-30):

| Check | Command | Outcome |
|---|---|---|
| Worker crash/re-claim (target 4) | `./gradlew :apps:agentflow-app:integrationTest --tests '*WorkflowWorkerCrashRecoveryIT' --rerun-tasks` | BUILD SUCCESSFUL; JUnit XML: `tests="1"`, `failures="0"`, `errors="0"` |
| Duplicate delivery — sequential (target 5) | `./gradlew :apps:agentflow-app:integrationTest --tests '*DuplicateAndReorderedEventsIT' --rerun-tasks` | BUILD SUCCESSFUL; JUnit XML: `tests="3"`, `failures="0"`, `errors="0"` (100-copy case is the second test) |
| Commit → publish latency (target 3) | `./gradlew :apps:agentflow-app:integrationTest --tests '*OutboxCommitToPublishLatencyIT' --rerun-tasks` | BUILD SUCCESSFUL; JUnit XML: `tests="1"`, `failures="0"`, `errors="0"` — fresh runs: p50 = 32 ms / p95 = 241–280 ms / p99 = 366–403 ms / max = 409 ms (3 runs) |
| k6 exports (targets 1, 2) | reads of `docs/load-tests/results/s14-15-final-{5,40,60}.summary.json` | per §3/§4; all checks 0 failed, 0 rejected creates (absent counter) |

The k6 exports were produced by the S14-15 session on this same tree and are recorded as such — not re-run here; the integration tests were re-run fresh and are quoted with their XML. `git diff --check` and link resolution are run as part of the final diff review.

## 10. Docs

- `docs/load-tests/s14-16-slo-assessment.md` (this file) — the SLO assessment, with the follow-up section closing the two initially-unproven targets.
- `apps/agentflow-app/src/integrationTest/java/com/example/agentflow/messaging/worker/OutboxCommitToPublishLatencyIT.java` — the new commit→publish latency test (target 3).
- `apps/agentflow-app/src/integrationTest/java/com/example/agentflow/workflowexecution/application/DuplicateAndReorderedEventsIT.java` — extended to 100 deliveries (target 5).
- `docs/load-tests/README.md` — the S14-16 boundary line.
- `docs/README.md` — load-tests tree + table row (the new report); observability/SLOs marker (the SLO assessment now exists; formal SLO definitions remain `S16-14`).
- `docs/observability/README.md` — the "SLO status — honestly" paragraph (the assessment now exists; the formal SLO definitions remain `S16-14`).
- `README.md` — the Load-testing section.
- `docs/devlog/sprint-14-resilience.md` — S14-16 section + contents line.
- `CHANGELOG.md` — the Unreleased / Added entry.
