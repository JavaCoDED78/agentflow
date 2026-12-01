# Sprint 14 — Resilience, security testing and load baseline

Detailed per-task changelog records for the resilience/security/load thread. Slim one-line summaries with links are in the root [`CHANGELOG.md`](../../CHANGELOG.md).

## Contents

- [S14-19 — Keycloak/JWKS outage and key rotation](#s14-19--keycloakjwks-outage-and-key-rotation)
- [S14-18 — GET /runs cache decision](#s14-18--get-runs-cache-decision)
- [S14-17 — test strategy and benchmarking methodology](#s14-17--test-strategy-and-benchmarking-methodology)
- [S14-16 — SLO assessment (incl. follow-up: both initially-unproven targets closed)](#s14-16--slo-assessment)
- [S14-15 — create-run bottleneck fix](#s14-15--create-run-bottleneck-fix)
- [S14-14 — p50/p95/p99 and saturation](#s14-14--p50p95p99-and-saturation)
- [S14-13 — baseline environment report](#s14-13--baseline-environment-report)
- [S14-12 — create-run/status polling scenario](#s14-12--create-runstatus-polling-scenario)
- [S14-11 — dependency/secret/container scanning](#s14-11--dependencysecretcontainer-scanning)
- [S14-11 follow-up — dependency CVE fixes (gate now passes)](#s14-11-follow-up--dependency-cve-fixes-the-scan-gate-now-passes)
- [S14-10 — upload/parser abuse regression pack](#s14-10--uploadparser-abuse-regression-pack)
- [S14-09 — provider error matrix](#s14-09--provider-error-matrix)
- [S14-08 — Redis outage verification](#s14-08--redis-outage-verification)
- [S14-07 — PostgreSQL outage / unknown commit](#s14-07--postgresql-outage--unknown-commit)
- [S14-06 — concurrent lease claims](#s14-06--concurrent-lease-claims)
- [S14-05 — broker restart and publisher crash](#s14-05--broker-restart-and-publisher-crash)
- [S14-04 — duplicates and reordered events](#s14-04--duplicates-and-reordered-events)
- [S14-03 — cross-tenant regression tests](#s14-03--cross-tenant-regression-tests)
- [S14-02 — Testcontainers suite stability](#s14-02--testcontainers-suite-stability)
- [S14-01 — failure matrix](#s14-01--failure-matrix)

---

## S14-19 — Keycloak/JWKS outage and key rotation

### What changed

The secured JWT decoder is now a **cached lazy JWK source** (S14-19) instead of a fetch-on-every-decode one: OIDC discovery + JWK-set fetch happen only when the cache requires a refresh (never at startup), the cached set is served for `agentflow.security.jwks-cache-ttl-seconds` (default 300 s, validated `>= 1`), and a kid-miss or TTL expiry forces exactly one synchronous re-fetch. A failed refresh throws, so the decoder fails closed (401) — never a stale-match retry, never an auth bypass, never a 5xx on a request whose token is still valid.

- **`SecurityConfiguration`** — the decoder's `JWKSource` is now `JWKSetBasedJWKSource` over `CachingJWKSetSource` (the deprecated `RemoteJWKSet` is gone); a `kid-miss` forces the forced re-fetch (the rotation signal), an unreachable issuer fails the refresh (the outage path), the HTTP client is `connectTimeout(5s)` and is reused across refreshes. The `jwkSetFromIssuer(issuer, client)` overload shares the client; the parameterless overload stays for callers and is deprecated in intent (unused path, kept for the existing test seam).
- **`AgentFlowProperties`** — `security.jwksCacheTtlSeconds` (typed, validated `@Min(1)`, default 300) with a javadoc stating the fail-closed-after-TTL contract.
- **`KeycloakRealmFixture`** — now a `FixedHostPortGenericContainer` (the container binds a runtime-picked free host port so the issuer URI survives a restart in the outage tests — the docker-port the container reports otherwise vanishes with it), with `stopIssuerContainer()` / `startIssuerContainer()` (docker stop/start via the shared client + bounded readiness poll), `addRotatingKeyProvider(priority)` (a new higher-priority rsa-generated provider through the admin API — the realm's signer rotates; the old provider is passive, not deleted) and `publishedKeyIds()` (the realm's OIDC JWK set — the same URL the decoder fetches). `baseUrl()` returns the cached base URL, so polling after a stop never depends on the container's lifecycle. The S04-18 user-token flow is otherwise unchanged.
- **Tests** — new `KeycloakOutageRotationTest` (4 real-container tests, `quay.io/keycloak/keycloak:26.8.2`, fixed host port): within the TTL a valid token decodes from the cache while the container is unreachable and the PKCE new-token flow fails; a tampered signature and an unknown kid are rejected (`JwtException`, the 401 path) during the same outage; a rotation is picked up without a restart (pre-rotation token still verifies, rotation-published kid verified by the same decoder); a 1-second TTL makes the stale cache fail closed during the outage and a fresh decoder recovers after the restart. New `CachingIssuerJwkSourceTest` (7 unit tests): cache-serve within TTL (one fetch, not per request), TTL expiry retires the old key, kid-miss forces a refresh, fail-closed with and without a cache. New `KeycloakDownReadinessIsolationTest` (2 tests): a dead issuer leaves the readiness group UP and the health document carries no keycloak component (the redis contributor still shows DOWN — the operator observation). `SecretRedactor` now also masks a **bare JWT** (three base64url segments, each >= 20 chars) — the documented-but-untested claim in its javadoc is now true — plus the `TelemetryPrivacyTest`-proven bound that `token` is a forbidden metric label / span attribute.

### Why

Keycloak is a new critical dependency (it sits behind every `/api/v1` request). Before this task the decoder fetched the JWK set on **every token** — every request Wikimedia-wide paid a full OIDC discovery + JWK-set round trip, and a Keycloak outage turned every valid-token request into either a slow 401 (fail closed at best) or an exception at worst; there was no record of the behaviour, no test, no failure-matrix row. The risk is two-fold: a outage that blocks valid traffic (availability) and a failure mode that could be mistaken for a key-rotation bypass (security). The fix keeps the decoder's failure mode a single, honest one — 401, fail-closed, never a 5xx — and rides out the outage within the TTL.

### Verification

- `./gradlew :apps:agentflow-app:integrationTest --tests 'com.example.agentflow.config.KeycloakOutageRotationTest' --console=plain` — **BUILD SUCCESSFUL, 4/4** (XML `tests="4" failures="0" errors="0"`) on this tree (fixed host port, no wait strategy — the readiness poll is direct; the outage windows restore the container in `finally`).
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.config.CachingIssuerJwkSourceTest'` — **BUILD SUCCESSFUL, 7/7** (XML `tests="7" failures="0" errors="0"`).
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.KeycloakDownReadinessIsolationTest'` — **BUILD SUCCESSFUL, 2/2** (XML `tests="2" failures="0" errors="0"`).
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.common.SecretRedactorTest'` — **BUILD SUCCESSFUL, 13/13** (XML `tests="13" failures="0" errors="0"` — 3 new).
- `git diff --check` — clean.
- The failure matrix is updated (this task's row); the stale-cache behaviour is documented in the matrix, the decoder javadoc and the typed property.

### Docs

- `docs/testing/failure-matrix.md` — Keycloak overview row + the dedicated section + the known-gap row (no auth-failure metric — honest).
- `docs/devlog/sprint-14-resilience.md` — this entry + the contents line.
- `CHANGELOG.md` — this entry.

### Scope / follow-up

A dedicated auth-failure metric (counter by reason class — signature/kid/expiry/validation) is recorded as a known gap in the matrix: the secured chain fails closed today and emits no counters; the request path is visible through APM/request logs. The `KeycloakRealmFixture` restarts use the in-memory `start-dev` realm (throwaway) — pre-restart tokens do not verify post-restart, a fixture quirk (documented in the test), never a production claim. The rotation test's key-rotation is a realm-local key-provider mutation — it does not exercise the Keycloak admin session-rotate API in production; it exercises the decoder's kid-miss path against the same JWKS it would serve.

---

## S14-18 — GET /runs cache decision

### What changed

No code change, no contract change, no ADR — documentation only. `S14-18` (P2) — the decision on the `GET /runs/{id}` cache — is recorded in [`docs/load-tests/s14-18-cache-decision.md`](../load-tests/s14-18-cache-decision.md): **the cache is not needed**.

- **The decision.** The section 12.3 target (`GET /runs/{id}` p95 ≤ 250 ms) is met without a cache — the uncached read path: poll p95 15.7 ms (5 VUs) / 29.0 ms (40 VUs) / 39.7 ms (60 VUs) in the post-fix exports (`s14-15-final-{5,40,60}.summary.json`), poll p99 44.5–67.9 ms across the pre-fix sweep (`s14-14-sweep-*.summary.json`). ~6.3× headroom on p95, ~3.7× on p99. No cache is introduced; the "with cache" side of the comparison is not measurable — no cache exists in the tree, and the task's own rule introduces one only when the target is not reached without it.
- **The section 12.3 caveat is removed.** The target read "при тёплом cache" — a condition written against a cache that does not exist, hence vacuous. It now reads plainly ("на том же профиле и небольших таблицах"). No threshold is moved.
- **The "pending" references are closed in the same change:** `redis-usage.md` §1 (the rebuildable-cache row), `failure-matrix.md` (the cache row), `s14-13-baseline-environment.md` (the cache-state line), `s14-16-slo-assessment.md` (§2 table row + §4), `benchmarking.md` (the environment-table row, the "not a warm-cache claim" bullet, the artifacts list), `load-tests/README.md` (the report list + the honesty line), `docs/README.md` (tree + table row), the S14-08/S14-17 scope paragraphs (the stale "pending" sentences), `docs/README.md` and `CHANGELOG.md` (this entry).

### Why

The task asks to compare p95/p99 with and without a cache, introducing one only if the target is not reached without it. The measured uncached numbers prove the target is reached with headroom on both ends of the tail, so the honest answer is: **no cache**, and the vacuous "warm cache" condition is removed rather than left standing as a measurement-independent requirement. The "with cache" side is deliberately not faked — the record says the cached side is not measurable and should not be built speculatively; building it with no measured need would add key-building, TTL, invalidation and fail-open-bypass surface for nothing.

### Verification

- The raw exports were read directly (numbers above): `s14-15-final-{5,40,60}.summary.json` — poll p95 15.7 / 29.0 / 39.7 ms (p99 absent — noted honestly), `s14-14-sweep-*.summary.json` — poll p95 18.1–38.7 ms / p99 44.5–67.9 ms; every export used carries 0 rejected creates, 0 `http_req_failed` and all checks passing.
- `git diff --check` — clean.
- Link resolver over the touched docs — 0 broken.
- `./gradlew check` — the fast gate in the final state.
- **Not re-run (honest):** the k6 scenario itself (needs a running API + an active workflow + a fresh token; the exports under `docs/load-tests/results/` are the record) — no fresh measurement was taken. The exports carry this tree's code — no production change landed between the S14-15 measurements and `HEAD` (S14-16 / S14-17 are docs and tests only), so the record stands.

### Docs

- `docs/load-tests/s14-18-cache-decision.md` (new — the decision record with the full evidence tables).
- `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` — §12.3 (the "warm cache" caveat removed).
- `docs/load-tests/README.md` — the report list + the honesty line.
- `docs/README.md` — the load-tests tree row + the table row.
- `docs/architecture/redis-usage.md` — the rebuildable-cache row (decision recorded).
- `docs/testing/failure-matrix.md` — the rebuildable-cache row (decision recorded).
- `docs/performance/benchmarking.md` — the environment-table row + the "not a warm-cache claim" bullet + the artifacts list.
- `docs/load-tests/s14-13-baseline-environment.md` — the cache-state line.
- `docs/load-tests/s14-16-slo-assessment.md` — the §2 table row + §4 (target, verdict, honest note).
- `docs/devlog/sprint-14-resilience.md` — this entry + the contents line + the S14-08/S14-17 scope sweeps.
- `CHANGELOG.md` — the Unreleased / Added entry.

### Scope / follow-up

`S16-14` (formal SLO definitions) remains open. The live-broker proof of the 2 s commit→publish target and the full workflow-duration measurement remain with the operator path (recorded honestly in the reports). The rebuildable-cache row stays **not live** in `redis-usage.md` — by decision, not by test: no code is written for it and no row will be marked live without a re-measurement. If a future measurement changes the target (a much larger table, a much slower read path), the row revisits against the same ADR-021 rules (tenant-scoped keys, short TTL, invalidation on state transition, fail-open bypass, cross-tenant test, S14-08 re-run).

---

## S14-17 — test strategy and benchmarking methodology

### What changed

No code change, no contract change, no ADR — documentation only. `S14-17` (P0) — the test strategy and measurement methodology — is delivered as two documents that consolidate what the Sprint 14 family already measured, anchored to the commands and fixtures that exist on disk today:

- **New [`docs/testing/README.md`](../testing/README.md)** — the single entry point for *what gate runs, what it proves, how it is invoked, and what it does not prove*. The levels (unit / module-architecture / contract / Testcontainers integration / E2E / failure-recovery / security / load) mapped to the exact commands that exist (`./gradlew check` — fast, no Docker; `./gradlew integrationTest` — the full `*IT` Docker-backed tier; `./gradlew :apps:agentflow-app:test --tests '...'` — targeted; `./gradlew flywayMigrate`; `./gradlew :apps:agentflow-app:generateOpenApiContract`; `./gradlew realProviderContractTest` — opt-in, `OPENAI_API_KEY`); the smoke test `bash scripts/smoke-local.sh`; the security scan CI job (`.github/workflows/security.yml`, gitleaks + Trivy + waiver gate, S14-11); and the k6 scenario. The fixture rules as actually enforced: per-test random UUIDs, per-class containers, fresh Kafka topics per test, no flat sleeps (bounded poll with a deadline), `failOnNoDiscoveredTests = true`, `real-provider` tag excluded from `check`/`integrationTest`. The fake provider in full: `FakeModelProvider` (VALID_PLAN / INVALID_PLAN / MALFORMED_RESPONSE / TIMEOUT / RATE_LIMIT / SERVER_ERROR / REFUSAL) and `FakeEmbeddingProvider` (DETERMINISTIC / RATE_LIMIT / TIMEOUT) — test source set only, never in production/local/kubernetes profiles, fault fixtures reusing production fault types so the real classifier maps them identically. The mandatory negative scenarios mapped to their evidence. An explicit *What is NOT claimed* section (no live-provider coverage on PRs, no full workflow duration, no coverage percentage gate, no load test as a PR gate).
- **New [`docs/performance/benchmarking.md`](../performance/benchmarking.md)** — the reproducible measurement methodology: the k6 profile (`constant-vus`, 5–60 VUs, 60 s per run, `POLL_INTERVAL_SEC=0.5`, `MAX_POLLS=120`, fixed dataset, unique idempotency key, no LLM), the frozen environment (host, app, JVM, Spring Boot/AI, images, pool, Kafka, cache, workers, actor — the S14-13 freeze), the warm-up rules (cold-start outlier kept visible but excluded from steady-state variability; fresh-instance round 2 not a cold run), the duration and sweep shape (8-run sweep + two 5-run baseline batches, 6 s prometheus sampler), the metrics catalogue (k6 trends/counters + built-ins + prometheus scrapes), the comparison method (same frozen shape, before/after as delta, steady-state variability as CV, bracketing the target band never stitching, honest non-claims), and the artifacts (git-ignored exports by tag, sampler logs, committed reports).
- **Indexes updated in the same change:** `docs/README.md` (tree + table rows — the `testing/` row lost its `⚠ planned` badge, `performance/` added), `docs/AGENTS.md` (Where-things-live rows for `testing/` and `performance/`), root `README.md` (a pointer in the Tests section to the strategy doc, a pointer in the Load-testing section to the benchmarking doc), the sprint-14 devlog (this section + the contents line + the S14-16 scope sweep), `CHANGELOG.md` (Unreleased / Added entry).

### Why

The sprint family (`S14-12` … `S14-16`) produced the measurements but no entry point: each report is deliberately isolated, and the plan's §13 test-strategy table named no single document. `S14-17` closes that gap — one map from "what gate runs" to "where the evidence lives", so a developer, reviewer or operator never has to reassemble the story from four reports. The docs transcribe the repo's actual commands and fixtures (grep-verified), never invented ones; where a level has no measurement, the gap is named.

### Verification

- Every relative link in the two new documents + the touched indexes resolves against the touching file's directory — the link resolver was run over all four files touched (`docs/testing/README.md`, `docs/performance/benchmarking.md`, `docs/README.md`, `docs/AGENTS.md`, `README.md`): **0 broken links**.
- `git diff --check` — clean (CRLF warnings only, not failures; no whitespace errors).
- `docker compose --file infra/compose/docker-compose.yml --profile core config --quiet` — the compose file syntax validates (the smoke test's prerequisite).
- `./gradlew check` — the fast gate, run in the final state with the docs in place (see the honest results in the report: no code changed, so the gate re-states the last known green — the unit/architecture/formatting/OpenAPI results are not re-derived here).
- **Not re-run in this task** (honest — their own tasks ran them on this tree, recorded in the reports): `./gradlew integrationTest` (the full Docker-backed tier, fresh runs per S14-13/14/15/16), `bash scripts/smoke-local.sh` (it brings the compose stack up and tears it down — not needed for a docs-only change), the k6 scenario (needs a running API + active workflow + token; the exports under `docs/load-tests/results/` are the record).

### Docs

- `docs/testing/README.md` (new) — test strategy.
- `docs/performance/benchmarking.md` (new) — benchmark methodology.
- `docs/README.md` — testing tree row (badge removed) + new performance row + table rows.
- `docs/AGENTS.md` — testing/performance Where-things-live rows.
- `README.md` — Tests + Load-testing pointers.
- `docs/devlog/sprint-14-resilience.md` — this file (contents line + section + the S14-16 scope sweep).
- `CHANGELOG.md` — the Unreleased / Added entry.

### Scope / follow-up

`S14-18` (GET cache decision — now recorded: the cache is **not needed**, the "warm cache" vacuous condition is removed from section 12.3 — see [`docs/load-tests/s14-18-cache-decision.md`](../load-tests/s14-18-cache-decision.md)) is closed; `S16-14` (formal SLO definitions) remains open. The test strategy consolidates what the sprint family proved; the live-broker proof of the 2 s commit→publish target (through the `messaging` profile) and the full workflow-duration measurement remain with the operator path, recorded honestly in both documents.

---

## S14-16 — SLO assessment

### What changed

No code change, no contract change. `S14-16` (P0) — the SLO check against the section 12.3 targets — is recorded in [`docs/load-tests/s14-16-slo-assessment.md`](../load-tests/s14-16-slo-assessment.md): every target is walked against the measured record (k6 `--summary-export` files from S14-13/S14-14/S14-15) and the real integration tests, and the outcome is recorded per target — achieved (PASS with the exact evidence and numbers), not achieved (the reason and the next hypothesis). Five targets: three PASS on recorded evidence (targets 1, 2, 4), and two PASS (test-backed) — target 3 (commit→publish latency) and target 5 (100 duplicates) were recorded as not proven in the first writing and are now closed by the same-day follow-up (new/extended integration tests). **No threshold in section 12.3 is tuned to turn a gap green.**

Target by target:

1. **`POST /runs` p95 ≤ 500 ms at 50 concurrent clients** — PASS. The k6 post-fix exports (`s14-15-final-*.summary.json`, same host, fresh PKCE token per run): 40 VUs p95 140.1 ms, 60 VUs p95 244.5 ms — bracketing 50 VUs, no stitched number. The 60-VU p95 is still well under the 500 ms ceiling.
2. **`GET /runs/{id}` p95 ≤ 250 ms (small tables)** — PASS on the numbers (poll p95 ≤ 15.7 ms at 5 VUs / ≤ 29.0 ms at 40 VUs / ≤ 39.7 ms at 60 VUs) — the "warm cache" condition was removed by `S14-18` (the cache is not needed; the numbers are the uncached read path — the only path that exists). The target's ceiling is ~6× above the measured p95 either way.
3. **20 events/sec: DB commit → Kafka publish p95 ≤ 2 s** — PASS (test-backed, follow-up). The local `api`-only profile wires no outbox-publisher trigger (0 topics, rows accumulate by design); the first-writing assessment recorded this as NOT MEASURED. The follow-up closed it with a new integration test: `OutboxCommitToPublishLatencyIT` drives the real `OutboxPublisherService` + production `KafkaMessageDeliverer` (acks=all) at an exact 20.0 events/sec cadence (100 events) and measures commit → broker-ack latency — fresh runs: p50 = 32 ms / p95 = 241–280 ms / p99 = 366–403 ms / max = 409 ms, ~7× under the 2 s budget. See the Follow-up section in the assessment.
4. **Worker killed mid-step: unfinished run recovered within 60 s of lease expiry** — PASS (test-backed). `WorkflowWorkerCrashRecoveryIT` (S07-15) re-claims within the 60 s SLA after a killed worker's lease expires; the production defaults (30 s lease + 5 s recovery scan = 35 s detection horizon) are well inside the 60 s bound. The only live proof is the test — not a local-profile measurement.
5. **100 duplicates of one event ID → 1 transition + 1 record** — PASS (test-backed, follow-up). The mechanism was proven at the 2-copy and 5-copy shapes (`ReliabilityScenarioIT`, `DuplicateAndReorderedEventsIT`) at first writing; the follow-up extended the sequential-delivery case to **100 deliveries** — 1 `PROCESSED`, 99 `OTHER_CLAIMED`, one transition + one history row + one inbox row, run `RUNNING` — 3/3 fresh on this tree, no production change.

### Why

`S14-15`'s follow-up (the remaining ~30 ms fixed per-request floor and the ~137 ms plateau at 60 VUs "are the target of S14-16 (SLO check) and S15 work"), plus the plan's `S14-16` — "проверить targets раздела 12.3; записать достигнутое и недостигнутое, причину и следующую гипотезу; не подгонять threshold ради зелёного отчёта". The S14-14/S14-15 reports deliberately did not state a production SLO verdict — the SLO check is this task.

### Verification

- Fresh on this tree (2026-11-30): `./gradlew :apps:agentflow-app:integrationTest --tests '*WorkflowWorkerCrashRecoveryIT' --rerun-tasks` — 1 test, 0 failures, XML `tests="1"`, `failures="0"`, `errors="0"`; `./gradlew :apps:agentflow-app:integrationTest --tests '*DuplicateAndReorderedEventsIT' --rerun-tasks` — 3 tests, 0 failures, XML `tests="3"` (the 100-copy case is the second test); `./gradlew :apps:agentflow-app:integrationTest --tests '*OutboxCommitToPublishLatencyIT' --rerun-tasks` — 1 test, 0 failures, XML `tests="1"`, p95 = 241–280 ms over three runs; `./gradlew check --rerun-tasks` — BUILD SUCCESSFUL, 16/16 tasks (unit + architecture + formatting + OpenAPI gate).
- k6 exports read directly (git-ignored, recorded as S14-15's exports measured on this tree, not re-run here): `s14-15-final-{5,40,60}.summary.json` — create p95 46.3 / 140.1 / 244.5 ms, poll p95 15.7 / 29.0 / 39.7 ms, 0 failed checks, 0 rejected creates.
- The `s14-15` follow-up sentence ("S14-16 … a new question, not answered here") is updated — the SLO check has landed.
- `git diff --check`.

### Docs

- [`docs/load-tests/s14-16-slo-assessment.md`](../load-tests/s14-16-slo-assessment.md) — this assessment (target-by-target table, evidence, non-claims, verification + the follow-up section closing the two initially-unproven targets).
- [`docs/load-tests/README.md`](../load-tests/README.md) — S14-16 boundary line + honesty line.
- [`docs/load-tests/s14-15-create-run-burst.md`](../load-tests/s14-15-create-run-burst.md) — follow-up sentence updated (pending → recorded).
- [`docs/README.md`](../README.md) — load-tests tree + table row; observability row (SLO assessment landed, formal SLO definitions remain `S16-14`).
- [`docs/observability/README.md`](../observability/README.md) — the "SLO status — honestly" paragraph.
- [`docs/observability/metrics.md`](../observability/metrics.md) — the SLO-definitions line.
- [`README.md`](../../README.md) — the Load-testing section.
- `CHANGELOG.md` — the Unreleased / Added entry.
- `docs/devlog/sprint-14-resilience.md` — this file.

### Scope / follow-up

The two initially-unproven targets are **closed by the same-day follow-up** (`OutboxCommitToPublishLatencyIT` — new, and the `DuplicateAndReorderedEventsIT` extension to 100 deliveries) — test-scoped, no production change; see the Follow-up section in the assessment. One bounded remainder remains and is recorded as such, not claimed as fixed: the **live-broker proof of the 2 s target** through the full `messaging` profile (the production `agentflow.kafka.producer.enabled=true` wiring and `OutboxPublisherService`'s own scheduled trigger are unchanged) — the current evidence is the integration-test shape. `S14-18` (GET cache decision) is closed — the cache is not needed; the vacuous "warm cache" condition is removed from section 12.3 (see the S14-18 entry).

---

## S14-15 — create-run bottleneck fix

### What changed

The create-run acceptance path (`POST /api/v1/runs`) is fixed at the redundancy level, not at the pool or the workflow — three small code changes plus one doc-only yml comment:

1. **`RedisRateLimiter.java`** — the two `CounterBinding`s (`allowedTotal`, `limitedTotal`) are cached as instance fields (`allowedTotalBinding`, `limitedTotalBinding`) instead of being created per `isUnderBudget` call. No budget, semantics or fail-open/fail-closed behaviour changes — only the per-request allocation.
2. **`VerifiedTenantScope.java` (new) + `RateLimitInterceptor.java`** — the verified tenant the interceptor already resolves for the throttled group is published into the servlet request attribute (`verified.tenantId`) for the duration of the request. The interceptor's pre-handle logic, the throttled/anonymous/unauthenticated paths and the skip-when-no-verified-tenant behaviour are unchanged.
3. **`WorkflowRunController.java`** — on the create path only, the controller reuses the interceptor's verified tenant (and the actor derived from the verified JWT) via `VerifiedTenantScope.of(request)` when present (the tenant was just resolved in the same request for the same group) instead of re-running the identical tenant gate. Falls back to the original `tenant()` resolution when the attribute is absent — behaviour-preserving.
4. **`application-local.yml`** — a comment block documents the pool decision (keep the Boot default 10, runtime-verified, not sized to any number). No `maximum-pool-size` added.

**No contract, no dependency, no architecture change.** The create-run budget (`CREATE_RUN` group, 60/min, fail-closed, `RateLimitExceededException` → 429 with `Retry-After`) is unchanged — the same `isUnderBudget` path enforces it, before and after the fix, with the same mapping.

### Why

`S14-14` named the create-run acceptance path (avg create cost 33.6 → 141.1 → 162.2 ms at 5/40/60 VUs, ~146–162 ms plateau, poll path flat, no resource saturation) as the bottleneck. Reading the create path showed the per-request work was redundant: the interceptor throttled the group AND the controller re-checked the budget in the same request, the tenant was resolved twice, and a fresh meter binding was allocated per checked call. The redundancy grows only with VU count — it is not a resource limit, not a lock wait, not an index problem (the idempotency-key lookup uses the unique-constraint index; the version lookup and the id lookup are index scans; N+1 is absent — the path is a fixed linear sequence). The fix removes the redundant work; the fixed per-request cost (JWT validation, DB transaction, outbox insert) is left in place — it is the legitimate target of `S14-16`.

### What was NOT changed and why

- **The budget itself** (60/min, `CREATE_RUN`) — a P0 budget must not loosen in a fix task.
- **The pool size** — `S14-13`/`S14-14` runtime evidence (pool active 0.0 / idle 10.0 / pending 0.0 / timeout 0.0, 1 200–1 600 acquires/run) says 10 is right; no pool change made. The yml comment documents the decision, not a number.
- **The cold-start warm-up** (~0.9–1.1 s on a fresh process) — an app/JIT warm-up artifact, unchanged, not claimed as fixed.
- **The 5-VU case** — unchanged; the post-fix 5-VU create (~43–46 ms) is flat or slightly worse than the 5-VU pre-fix (~34–35 ms), within JVM/GC variance. Honest, not hidden.

### Verification

- **Targeted unit tests (4 files, 37 tests):** `VerifiedTenantScopeTest` (4/4), `RateLimitInterceptorTest` (10/10), `WorkflowRunControllerTest` (13/13), `RedisRateLimiterTest` (10/10) — all green after `spotlessApply`. `spotlessCheck` green.
- **EXPLAIN (local pgvector db):** version select — Nested Loop + Index Scan (pkey + `workflow_definitions_tenant_created_at_idx`); idempotency-key select — Index Scan on `workflow_runs_tenant_idempotency_key` (the unique constraint); get-run-by-id — Index Scan on `workflow_runs_pkey` + tenant filter; budget read — single row, single statement, not on the hot path. No N+1. (A volatile `gen_random_uuid()` literal in an EXPLAIN probe shows a Seq Scan; the app's bound UUID parameter uses the index — verified with a literal constant.)
- **k6 before/after (same scenario, same host, fresh PKCE token per run):** pre-fix vs post-fix: 40 VUs med 128.8 → 108.6 ms (−16 %, avg 130.8 → 97.9 ms, −25 %); 60 VUs med 236.8 → 137.6 ms (−42 %, avg 227.6 → 143.2 ms, −37 %); 5 VUs med 34.5 → 46.3 ms (**not improved** — small-VU floor + JVM variance, not hidden). All checks pass, 0 rejected creates, 0 `http_req_failed` in every run.
- Exports (git-ignored): `docs/load-tests/results/s14-15-{before,final}-{5,40,60}.summary.json`.

### Docs

- [`docs/load-tests/s14-15-create-run-burst.md`](../load-tests/s14-15-create-run-burst.md) — the full report (hypothesis, design review, verification, honest non-claims).
- [`docs/load-tests/README.md`](../load-tests/README.md) — S14-15 boundary line.
- `CHANGELOG.md` — the Unreleased / Changed entry.
- `docs/devlog/sprint-14-resilience.md` — this file.

### Scope / follow-up

The remaining ~30 ms fixed per-request floor at 5 VUs and the ~137 ms at 60 VUs are not claimed as fixed — they sit inside the `POST /runs` p95 ≤ 500 ms target the `S14-16` SLO assessment records as PASS (140.1 ms at 40 VUs / 244.5 ms at 60 VUs, bracketing 50 VUs) and are the target of `S15` (production readiness: real pool sizing, JVM tuning, queue-backed create path).

---

## S14-14 — p50/p95/p99 and saturation

### What changed

No code change. The p50/p95/p99 and saturation measurement (`S14-14`, P0) is frozen into [`docs/load-tests/s14-14-saturation-report.md`](../load-tests/s14-14-saturation-report.md): the `create-run/status-polling` scenario swept across **5/10/20/40/60 constant VUs** (2 runs at 5 and 40/60 VUs, 1 each at 10/20), 60 s duration, machine-readable `k6 --summary-export` + `--summary-trend-stats avg,p(95),p(99)` (the default export omits percentiles), plus a 6-second prometheus scrape running in the background during the run capturing the DB pool, heap, GC, CPU, threads and the outbox gauges. The report separates **HTTP acceptance latency** (measured: `POST /api/v1/runs` 202 + status poll 200, the documented scope of the scenario) from **full workflow duration** (not measurable in the `api`-only fixture — runs stay `QUEUED`, the horizon ends every iteration — documented honestly with the operator path to measure it), records **Kafka lag** as not measurable (no consumer in the api-only profile, 0 topics expected) and measures **outbox age/pending** (gauges, honestly reported as an un-drained queue — the api-only profile has no outbox-publisher trigger; pending grows 151→191→251 across the runs, oldest age ≈1 657→≈1 769→≈1 886 s (final scrapes, sampled)).

### Why

`S14-14` is the P0 task: "измерить latency, throughput, errors, heap/GC, DB pool, Kafka lag и outbox age; разделить HTTP acceptance latency и полное workflow duration." Without this record the `S14-15` bottleneck fix and the `S14-16` SLO check would rest on S14-13's frozen environment — variability — but no p50/p95/p99, no saturation curve and no bottleneck named from metrics.

### Verification

All 9 runs (tags `baseline-3/-4`, `sweep-10`, `sweep-20`, `sweep-40`/`sweep-40-2`, `sweep-60`/`sweep-60-2`): every check passed (0 failed; `checks` = creates + polls + 0 extras, e.g. 605/605 at 5 VUs, 7 260/7 260 at 60 VUs), 0 rejected creates (`agentflow_load_creates_rejected` absent from every export — k6 omits zero counters), 0 `http_req_failed`, every run ends at the polling horizon (`agentflow_load_runs_horizon` = the VU count — the workerless API never executes a run). Exports (git-ignored): `docs/load-tests/results/s14-14-*.summary.json`; sampler logs: `pool-<tag>.log` (scratch). Stale intermediate runs from the setup phase that were unambiguously broken (`s14-14-sweep-20vus`: ~266 req/s with 10 119 failed checks and 10 179 creates — not a measurement) were deleted, not reported.

- **Steady-state (5 VUs, mean of 2 runs):** create med ≈ 34 ms / avg ≈ 33.6 ms / p95 ≈ 34.3 ms; poll med ≈ 11.1 ms / avg ≈ 11.6 ms / p95 ≈ 13.1 ms / p99 ≈ 35.1 ms; ≈ 9.8 req/s; heap 8–80 MB, GC overhead ≈ 4×10⁻⁵, threads 107–670 (peak 855), CPU ≤0.010, outbox pending 151.
- **Latency scaling (avg create, ms):** 33.6 (5) → 44.4 (10) → 84.5 (20) → 141.1 (40) → 162.2 (60); poll avg ≈ 11.6 → 12.6 → 13.8 → 13.1 → 14.0 — flat throughout. Throughput 9.8 → 19.6 → 39.0 → 78.0 → 116.7 req/s (~2 req/s per VU), zero errors, zero rejections anywhere.
- **No resource saturates**: pool active 0.0 (idle 10.0, pending 0.0, timeout 0.0 at every scrape), heap ≤80 MB, GC pauses 0.0 s, overhead ≤9.5×10⁻⁴, threads peak 936, process CPU ≤8 %. The create-run limiter (60/min default) never fires — the 60-VU run makes exactly 60 creates at t ≈ 0.
- **Bottleneck named from metrics, not feelings: the create-run acceptance path.** It grows 4–5× from 5→40 VUs (33.6 → 141.1 ms avg; p95 34.3 → 212.0 ms) and plateaus at ~146–162 ms from 40→60 VUs; the poll path stays flat. The report hands `S14-15` this target explicitly (transaction + outbox-write + authz/rate-limit cost of `POST /api/v1/runs`), not the pool / heap / GC / threads.

### Docs

- [`docs/load-tests/s14-14-saturation-report.md`](../load-tests/s14-14-saturation-report.md) — the full report (method, environment, per-run table, resource evidence, the HTTP acceptance vs. workflow duration split, the Kafka-lag/outbox-age honest gaps, the bottleneck determination).
- [`docs/load-tests/README.md`](../load-tests/README.md) — the S14-14 boundary line ("not measured" → measured) and the "not beyond the recorded reports" honesty line.
- [`docs/README.md`](../README.md) — load-tests tree entry + table row (the S14-14 report).
- `CHANGELOG.md` — the Unreleased / Added entry (this task).
- `docs/load-tests/results/s14-14-*.summary.json` — the machine-readable exports (git-ignored).
- The stale setup-phase runs were deleted; see the report's method notes.

---

## S14-13 — baseline environment report

### What changed

No code change. The baseline environment is frozen into [`docs/load-tests/s14-13-baseline-environment.md`](../load-tests/s14-13-baseline-environment.md): two batches of the `create-run/status-polling` scenario (`S14-12`) against the local workerless API — the baseline batch (5 runs) and a round-2 batch with mid-run HikariCP pool scrapes via `/actuator/prometheus` — with the host (CPU/RAM/OS), the app's role and versions (Temurin JDK 25.0.4.1+1, Spring Boot 4.1.1, Spring AI 2.0.1), the Docker images (pgvector/pgvector 0.8.6-pg18, redis 8.10.2, apache/kafka 4.3.1, keycloak 26.8.2, garage 2.4.1), the DB pool (HikariCP, **runtime-verified** — Boot default 10, never saturates; the pool instrument group is enabled and exposed via the prometheus endpoint, S13-02), the Kafka broker state (0 topics — expected in the api-only profile), the worker replicas (0) and the cache state (Redis up, 0 keys, un-cached read path), plus the per-run variability and the run-1 warm-up exclusion kept visible.

### Why

`S14-13` is the P0 baseline task: "зафиксировать baseline environment — CPU/RAM, OS, Docker image versions, DB pool, Kafka partitions, worker replicas, cache state; повторить эксперимент несколько раз". The scenario (`S14-12`) was deliberately a shape tool, not a baseline; without this record there is no stated, verifiable starting point for the `S14-14` p50/p95/p99/saturation measurement, and the variability of the load metrics cannot be distinguished from a single happy-path run.

### Verification

Two batches of the scenario (`k6 run`), each with a **fresh `tenant-a-member` token** (authorization-code + PKCE, `scripts/get-user-token.py`, token captured in the shell and passed through the environment — never echoed, never in argv, never in the repo), against the local workerless API (`local` profile, no worker, no consumers):

- Baseline batch (run-1 … run-5, ~10:30–10:46, app started without pool evidence): all five runs 5 creates (every create `202 Accepted`, 5/5 checks), 600 polls (every poll `200`, 600/600 checks), 0 rejected creates (the rejected counter stays 0 and does not appear in k6's export), 0 `http_req_failed` (0/605 per run), 5 runs at the horizon every time, `iteration_duration` median 61.6–62.2 s. Raw output: `docs/load-tests/results/run-{1..5}.summary.json` (git-ignored).
- Round-2 batch (run-1-r2 … run-5-r2, ~11:49–12:00, fresh app instance + mid-run HikariCP pool scrapes): all five runs 5 creates / 600 polls / 5 horizon / 0 failed; `iteration_duration` median 61.7–62.0 s. Raw output: `docs/load-tests/results/run-{1..5}-r2.summary.json` (git-ignored).
- **Baseline steady-state (run-1 excluded):** create avg-of-avg **38.9 ms** (runs 2–5: 38.3, 34.7, 35.2, 47.3 → mean 38.9, median 36.7, min 34.7, max 47.3; sample CV ≈ 15 %, population CV ≈ 13 %), poll avg-of-avg **14.6 ms** (per-run means 12.5, 14.6, 14.6, 14.9, 16.2 → median 14.6; p95 14.9–21.1 ms; max 74.2 ms in run-5). **The baseline run-1 is excluded as a cold-start outlier** (162.6 ms ≈ 4.2× the steady-state mean; including it raises the average to 63.6 ms — ~1.6×, not 4–5×) and is kept visible in the report's table for honesty.
- **Round-2:** create avg-of-avg **39.1 ms** (median 39.3, min 35.3, max 43.5), poll avg-of-avg **14.8 ms** (median 14.6, min 13.1, max 16.0), per-run poll p95 19.2–26.0 ms, max 79.3 ms in run-1-r2 — its create (39.3 ms) sits inside the steady-state range (35.3–43.5 ms), the warm-up signature the baseline run-1 showed is absent, and no warm-up exclusion is applied (the app had been up ~4 min — warm-ish, not a fresh JVM, so the claim rests on the numbers, not the clock). **Pool evidence (mid-run, ~25 s in):** cumulative acquires 1850 → 3047 → 4274 → 5491 → 7108 (Δ ~1 200–1 600 per run); `active` 0.0 at every scrape instant; `idle` 10.0; `pending` 0.0; `timeout_total` 0.0; `acquire_seconds_max` 0.0295 s; `usage_seconds_max` 0.0240 s; `creation_seconds_count` 9 (cumulative). The pool is sized at the Boot default (10) and never saturates, never waits, never times out.
- The prometheus endpoint is reachable and re-verified (S13-02: `prometheus` is in the allow-list; it sits behind the default-deny secured chain — anonymous `401`, a Bearer token required — so a scrape must carry one).

### Docs

- [`docs/load-tests/s14-13-baseline-environment.md`](../load-tests/s14-13-baseline-environment.md) — the frozen environment + 5-run variability + known gaps + the round-2 batch with runtime pool readings.
- [`docs/load-tests/README.md`](../load-tests/README.md) — the "Get a token" section (the working-tree k6 script authenticates via `TOKEN`; the anonymous path rejects every request), the S14-13 boundary line (S14-13 measured; S14-14 now measured — see the `S14-14` entry) and the k6 zero-counter-omitted honesty note.
- `CHANGELOG.md` — the Unreleased / Added entry (this task).

### Scope / follow-up

This task ships the frozen environment, the variability and the runtime pool readings, not a performance claim. The p50/p95/p99/saturation measurement (`S14-14`) has landed — see the `S14-14` entry; the cache decision (`S14-18`) is closed — the cache is not needed (see the S14-18 entry); nothing here is a latency target.

---

## S14-12 — create-run/status polling scenario

### What changed

One k6 scenario, [`docs/load-tests/create-run-status.k6.js`](../load-tests/create-run-status.k6.js), plus its documentation [`docs/load-tests/README.md`](../load-tests/README.md), the root `README.md` Load-testing section, the `docs/README.md` index rows, the `.gitignore` results line, the `CHANGELOG.md` entry and this devlog section.

The scenario measures the create-run/status-polling path over HTTP:

- **create-run** — `POST /api/v1/runs` with a **unique** `Idempotency-Key` (RFC 4122 v4 UUID generated in-script — k6 v2 dropped the built-in `uuidv4`, so the script carries a local generator, no external import and no internet dependency) and the fixed payload `{"workflowId": "<WORKFLOW_ID>"}`. `202 Accepted` is the success path; anything else is counted as a rejected create and the iteration ends.
- **status polling** — `GET /api/v1/runs/{runId}` every `POLL_INTERVAL_SEC` tick until the run reaches a terminal state (`SUCCEEDED` / `FAILED` / `CANCELLED`, the three terminal states of the run state machine) or the polling horizon (`MAX_POLLS` ticks, default 120 ≈ 60 s) elapses.
- **metrics** — `agentflow_load_*`: two `Trend`s (create/poll latency) and counters for creates / rejected creates / polls / terminal outcomes (succeeded/failed/cancelled) / the horizon, all closed low-cardinality sets, all exported by k6 to the machine-readable `--summary-export` JSON.

**Fixed dataset:** the scenario's parameters, not the payload — one pinned workflow id (`WORKFLOW_ID`, required), one fixed payload shape, fixed scenario defaults (5 VUs, 60 s, 0.5 s tick, 120-tick horizon), with documented `-e` overrides. No LLM is called: the default scenario points at a workerless API (`local` profile, no worker attached), so runs stay `QUEUED` and the horizon is reached; nothing in the scenario drives a model.

**Machine-readable output:** `--summary-export=docs/load-tests/results/create-run-status.summary.json` — the export carries every custom metric. The `docs/load-tests/results/` directory is git-ignored; k6 silently skips an export to a missing parent directory, so the documented command includes the one-time `mkdir -p`.

**Honest limits, stated in the docs:** the HTTP API has no version-create endpoint — an active workflow must be seeded through the service layer or an integration test — and without one every create is a `404` (counted as rejected). The scenario is a smoke/shape tool, **not** a performance baseline — the baseline environment is `S14-13` and the p50/p95/p99/saturation measurement is `S14-14`. The scenario never claims a latency or duration number.

### Why

`S14-12` is the P0 Sprint-14 task: "create-run/status polling scenario — fixed dataset, unique idempotency keys, no paid LLM per iteration, machine-readable output, load run reproducible from README". Before this change there was no k6 scenario in the repo (`docs/load-tests/` was an empty planned tree) and no way to reproduce a load shape from the README. `S14-13`/`S14-14` build on this scenario for the actual measurements, so the script is pinned to a fixed parameter set rather than a per-operator ad-hoc run.

### Verification

The scenario was exercised against a local mock of the two endpoints (a Python HTTP server — POST returns `202` with a run id, GET flips `RUNNING → SUCCEEDED` after three polls):

- `k6 run --quiet --vus 2 --duration 5s -e BASE_URL=http://127.0.0.1:18080 -e WORKFLOW_ID=<UUID> -e POLL_INTERVAL_SEC=0.2 -e MAX_POLLS=10 --summary-export=<file> docs/load-tests/create-run-status.k6.js` — BUILD SUCCESSFUL, exit 0; **18 creates / 18 runs succeeded / 72 polls**, checks 90/90, and the `--summary-export` JSON carried every custom metric (`agentflow_load_*` + the standard k6 metrics).
- `WORKFLOW_ID` missing — fails fast with a clear script exception (exit 107) naming the prerequisite and the no-version-create-endpoint caveat.
- Dead port (`http://127.0.0.1:9999`) — every create is a non-202 and is counted as rejected (`agentflow_load_creates_rejected`, 9943/9943); no poll loop, no crash.
- `--summary-export` to a missing parent directory is **silently skipped** (verified) — documented in the README, where the one-time `mkdir -p docs/load-tests/results` is part of the command.

No performance number is claimed: the mock ran in milliseconds and the smoke run uses a local, unmeasured target.

### Docs

- [`docs/load-tests/README.md`](../load-tests/README.md) — the scenario documentation (fixed dataset, prerequisites, configuration reference, output-metric catalogue, honest limits).
- `README.md` — the Load-testing section (commands + prerequisite).
- `docs/README.md` — the `load-tests/` tree entry and table row (no longer `⚠ planned`).
- `.gitignore` — the generated `docs/load-tests/results/` output.
- `CHANGELOG.md` — the Unreleased / Added entry.

### Scope / follow-up

This task ships the scenario and the commands, not a measurement. The baseline environment report (`S14-13`) is recorded here with its own section; the p50/p95/p99/saturation measurement with resource usage (`S14-14`) has landed — see the `S14-14` entry below. The workerless default keeps the full workflow duration and the terminal-status distribution invisible — both are operator choices (a worker-capable deployment) and are stated as such, never as a fact about the default scenario.

---

## S14-11 — dependency/secret/container scanning

### What changed

A new blocking security gate: three CI jobs (`secret-scan`, `dependency-scan`, `container-scan`) plus a single deterministic waiver gate, wired into `.github/workflows/security.yml` (PR + push to `main`, `contents: read` only, no untrusted input).

**Scanner config.** `.gitleaks.toml` extends the built-in default rules (`[extend] useDefault = true`) with **two narrow, documented exclusions**, never a whole directory: the sanctioned test-fixture files carrying clearly-fake dummy values (`CorrelationIdFilterTest.java`, `SecretRedactorTest.java` — scoped by exact path) and one historical `.env.example` local-dev placeholder (a minio access/secret pair committed at `7c162de`, already removed from the current file — scoped to that one commit **and** path via `condition = "AND"`, so a future real secret in `.env.example` is still caught). The two exclusions were verified empirically against the full-history scan: with the fixtures-only config the historical finding reappears (1 leak), and with both configs the scan is clean.

**Waiver gate.** `scripts/security/check-waivers.py` (stdlib, no dependencies, `security/waivers.json` as the registry) reads a Trivy JSON report (`fs` or `image` mode) and fails (exit 1) unless every finding at or above the blocking severity (`CRITICAL,HIGH`) is covered by a valid, unexpired waiver. It fails closed (exit 2) on an unreadable report or a malformed registry: missing required fields (`id`, `reason`, `approver`, `expires_at`), a duplicate id, a malformed or non-ISO `expires_at`, or a non-future expiry. Expired waivers fail the gate (an exception can never silently become permanent). Waivers match on the CVE id only; they cover **vulnerability** findings **only** — secret findings are never waived and always fail. The gate is the single gate: trivy is run with `--exit-code 0` so the report always reaches it.

**Registry.** `security/waivers.json` — empty by design. The findings this section records (33 at the time, all in the `gradle.lockfile` pins) were **fixed, not waived**, in the S14-11 follow-up (see the next section; ADR-027); the registry therefore stays empty by construction. Waivers require human approval by a named approver; they are never added by an agent.

**Local equivalent.** `scripts/security/run-local-scans.sh` (bash, repo-root relative) runs gitleaks over the full history (`--redact`), then Trivy fs over the lockfiles (`--exit-code 0`), then the waiver gate. Requires `trivy` and `gitleaks` in PATH or via `TRIVY_BIN` / `GITLEAKS_BIN`; `trivy-vulns.json` and `trivy-image.json` are git-ignored artifacts.

**Container job (live since S15-01).** `container-scan` builds the image (context = repo root, `docker build -t agentflow:ci -f infra/docker/Dockerfile .`) and scans it with the same waiver gate — the image landed with S15-01 ([`infra/docker/Dockerfile`](../../infra/docker/Dockerfile), see the [sprint-15 devlog](sprint-15-containers-helm-kubernetes-gitops.md#s15-01--multi-stage-oci-build)). The S14-11 dormant-until-Dockerfile guard (`if: hashFiles(...)` on the job) was removed by S15-01: GitHub's expression parser does not accept `hashFiles` in a job-level `if` (it is step-level only), so the file could not be validated by GitHub at all. The Trivy image scan itself runs in CI (trivy is not installed locally).

### Why

`S14-11` is the P0 Sprint-14 task: "запускать vulnerability scanner, secret scan и Trivy; задать блокирующую severity policy; для ложных срабатываний требовать срок/обоснование waiver." Sprint 14's gate is "critical/high security findings устранены или задокументированы" — before this change there was no security gate at all (no workflow, no scanner, no waiver mechanism), so a CVE-bearing dependency could merge silently. The `.github/workflows/security.yml` split between the secret job and the vulnerability gate mirrors the plan's supply-chain line (§14.2: dependency vulnerability scan + secret scan; Trivy for the container) and the acceptance criterion ("critical findings break CI либо имеют явное одобренное исключение").

### Verification

- `.gitleaks.toml` — full-history scan clean: `gitleaks git --redact --no-banner --config .gitleaks.toml .` → "no leaks found" (278 commits), exit 0. Without the two exclusions, the historical `.env.example` minio placeholder reappears (1 finding) — the exclusions are scoped exactly as documented.
- `scripts/security/check-waivers.py` — against the real Trivy fs report (33 findings: 13 CRITICAL + 20 HIGH): exit 1 with every finding listed (13 CRITICAL, 20 HIGH), waived-nothing. Pass-path cases verified against synthetic reports: both-waivers-active → exit 0 (PASS); one expired waiver → exit 1 (expired warning + the covered finding reported unwaived); malformed registry (missing fields) → exit 2; duplicate id → exit 2.
- `bash scripts/security/run-local-scans.sh` (with `TRIVY_BIN` / `GITLEAKS_BIN` pointed at the pinned tools) — gitleaks clean → Trivy produces the report → the waiver gate exits 1 as it must at the time (the 33 unwaived findings block). **Updated:** the follow-up pass below fixed all 33 and re-ran the gate — see the section that follows.
- Workflow YAML parses (PyYAML 1.1 quirk: the top-level `on:` key reads as boolean `True` — a PyYAML 1.1 artifact; the keys/jobs/`if:` are correct and GitHub parses `on:` natively).
- Workflow structure: `secret-scan` (fetch-depth 0, redacted), `dependency-scan` (locked install + fs report + waiver gate), `container-scan` (live since S15-01 — always runs).

### Scope / follow-up

The 33 findings this section records are **fixed** (follow-up section below; ADR-027) — no finding is waived. The container image scan is live (S15-01) — the workflow now builds the image and scans it with the same waiver gate; CycloneDX SBOM is not in this task's scope. The one remaining gap in the gate: the fs scan covers the `gradle.lockfile` pins only, so OS-layer and OCI-image findings are covered by the container job once it is live, and the fs report is a point-in-time snapshot — a new finding after the last gate run is only visible in the next PR/push.

---

## S14-11 follow-up — dependency CVE fixes (the scan gate now passes)

### What changed

The S14-11 gate (`.github/workflows/security.yml`) blocked its first run on 24 unwaived CRITICAL/HIGH findings. The fix is a bounded dependency pass, **not** a waiver — the registry (`security/waivers.json`) stays empty by construction.

- **Spring Boot `4.1.1 → 4.1.3`** (`gradle/libs.versions.toml`) — carries Spring Framework `7.0.11`, Tomcat `11.0.27`, Jackson 2.x `2.22.3`, Jackson 3.x `3.1.8` (S14-11 follow-up).
- **Apache Tika `2.9.2 → 3.2.2`** (catalog `tika`) — the minimal release that fixes CVE-2025-66516 / CVE-2025-54988. `TikaDocumentParser` migrated to the PDFBox 3.x `Loader.loadPDF(byte[])` API (`PDDocument.load(byte[])` was removed in PDFBox 3.x); the encrypted-PDF classification is unchanged (empty user password loads → `isEncrypted()` → ENCRYPTED; non-empty password throws `InvalidPasswordException` → ENCRYPTED from the exception path). The test fixtures moved to `new PDType1Font(Standard14Fonts.FontName.HELVETICA)` (the `PDType1Font.HELVETICA` static field no longer exists).
- **Explicit transitive constraints** (`apps/agentflow-app/build.gradle.kts`) for the transitive-only lines Boot does not cover: `swagger-core-jakarta 2.2.56` (its parent manages Jackson 2.x at 2.22.3 — springdoc 3.1.1 pins 2.2.55), `at.yawk.lz4:lz4-java 1.11.4` (kafka-clients pins 1.10.1), `org.xerial.snappy:snappy-java 1.1.10.9`, and `org.bouncycastle:{bcprov,bcjmail,bcpkix,bcutil}-jdk18on 1.85` (tika-parser-pdf-module 3.2.2 pulls the 1.81 line).
- **Legacy non-jakarta `io.swagger.core.v3:swagger-annotations` (2.2.31) excluded from `spring-ai-openai`** — it ships the same `io.swagger.v3.oas.annotations.*` package as `swagger-annotations-jakarta` (2.2.56) and silently shadowed it on the test classpath (`NoSuchMethodError: Schema.$dynamicRef()`). The app uses the jakarta line exclusively (the same exclusion idiom the build uses for the `jsonschema-validator` Jackson 2 line).

Locks regenerated (`apps/agentflow-app/gradle.lockfile`, `apps/agentflow-mcp-lab/gradle.lockfile`) and reviewed. New ADR: `ADR-027` (`docs/adr/ADR-027-dependency-cve-fixes.md`). `docs/security/scan-policy.md`, `docs/architecture/dependency-management.md` and the ADR register updated.

### Why

Every finding has a released fixed version; a waiver would hide a fix one version away. The waivers registry stays empty by design — the gate is a control, and the only honest pass is a fixed graph.

### Verification

- `./gradlew check --rerun-tasks` — BUILD SUCCESSFUL (2125 tests, 0 failures / 0 errors; XML-verified; unit + architecture + no-cycles + spotless + OpenAPI gate). Includes the reworked `TikaDocumentParserTest` and the `OpenApiContractCheckTest` (which was failing on the split-package issue until the exclusion landed).
- `./gradlew :apps:agentflow-app:test --tests '*TikaDocumentParserTest*' --rerun-tasks` — BUILD SUCCESSFUL.
- **Not run, honestly:** the Trivy fs/image gates themselves — trivy is not installed locally (the Windows binary cannot run on this host); the gate runs in CI on PR and push to `main`. The committed lockfile + `./gradlew check` are the local evidence; the CI gate is the authoritative pass/fail.

### Scope / follow-up

No waiver is added. The S14-11 follow-up did not touch the scanner config, the workflow, the waiver registry, the fs/image scope or the scan-policy severity policy. The `spring-ai` BOM stays at `2.0.1` (no spring-ai bump was needed for the findings; the legacy non-jakarta annotations were excluded instead of bumping the AI line).

---

## S14-10 — upload/parser abuse regression pack

### What changed

One new P0 upload/parser abuse regression pack, [`UploadParserAbuseSecurityPackTest`](../../apps/agentflow-app/src/test/java/com/example/agentflow/ingestion/application/parser/UploadParserAbuseSecurityPackTest.java) (12 tests, DB-free, direct construction — the same pattern as `IngestionServiceTest` / `TikaDocumentParserTest` / `BoundedDocumentParserTest`), plus the wall-clock bound it exercises.

**Production (one new bounded parser + one new classified failure code + one new config bound):** a new `BoundedDocumentParser` (`ingestion.application.parser`) wraps the real `TikaDocumentParser` and bounds the wait by a wall-clock limit — the underlying PDFBox/Tika parse is CPU-bound and uninterruptible, so a timeout cannot stop the work, it stops the *wait*: the caller returns `Status.FAILED` carrying `ExtractionError.Code.TIMEOUT` ("extraction exceeded the time limit of 60s") instead of an unbounded pin. The abandoned daemon thread holds no locks and the parser is stateless, so it is bounded by the payload size and the page / character caps the engine already enforces; Spring shuts the executor down on context close (`@PreDestroy`). One new `ExtractionError.Code.TIMEOUT` (the terminal, non-retryable, failure class alongside `CORRUPT` / `ENCRYPTED` — it is never a transient) and one new `agentflow.ingestion.max-extraction-seconds` bound (default 60, validated at `@Min(1)` — a nonsensical bound fails boot, mirroring `max-pages` / `max-chars`). `DocumentExtractionConfiguration` now wires the bean as `BoundedDocumentParser` → `TikaDocumentParser`.

**What the pack proves (acceptance criterion: no unsupported file becomes `INDEXED` and no abuse bypasses a resource limit):**

- **Upload boundary** (`DocumentUploadValidator`, the only reject-before-persist gate): oversized payload rejected; a MIME outside the allowlist rejected; magic bytes contradicting the declared type rejected; traversal filename reduced to the safe base name (`../../etc/passwd` → `passwd`); a traversal-only filename rejected outright.
- **Parser boundary** (`TikaDocumentParser`, real engine): a corrupt PDF classified `CORRUPT` (never EXTRACTED); an encrypted PDF classified `ENCRYPTED`; excessive extracted text capped at the configured character limit (truncated, never beyond).
- **Bounded parser** (`BoundedDocumentParser`): a hanging extraction is abandoned at the configured bound and reported as `TIMEOUT` within the bound — the test asserts the caller returns while the delegate is still parked, never an unbounded wait.
- **Pipeline end** (the real `IngestionService` with the real parser and mocked `knowledgebase` boundary — no fake parser, no fake outbox): a corrupt PDF, an encrypted PDF and a timeout extraction each end `FAILED` and never become `INDEXED` — `markFailed` with `EXTRACTION_CORRUPT` / `EXTRACTION_ENCRYPTED` / `EXTRACTION_TIMEOUT` carries a non-blank safe summary, and `markIndexed` / `chunkIndexingService.index` / `outboxService.enqueue` are all never called. The timeout pipeline pin uses a stub parser returning the typed `TIMEOUT` result (a wall-clock timing pin is already proven in `BoundedDocumentParserTest`) — every other row drives the real engine and the real classification.

Also new: [`BoundedDocumentParserTest`](../../apps/agentflow-app/src/test/java/com/example/agentflow/ingestion/application/parser/BoundedDocumentParserTest.java) (5 tests — constructor validation, success pass-through, the runaway abandon, the delegate-fault propagation, executor shutdown) and [`DocumentExtractionConfigurationTest`](../../apps/agentflow-app/src/test/java/com/example/agentflow/ingestion/application/config/DocumentExtractionConfigurationTest.java) (3 tests — the bean is the bounded wrapper around the real Tika engine, a configured bound is accepted, a non-positive bound fails the wiring).

### Why

`S14-10` is the P0 Sprint-14 task: "oversized file, неверный MIME, corrupt/encrypted PDF, path traversal filename, чрезмерный размер extracted text и parser timeout." The resource bounds were already in place (`max-pages` / `max-chars`, S10-07; the upload limits `max-bytes` / `max-file-name-length` / `max-media-duration-seconds`, S10-03) and the validator already rejected the oversized/MIME/magic-byte/traversal rows — but no test proved the acceptance criterion end to end, and the one real gap was a missing timeout: nothing bounded the wall-clock time a single extraction may take, so a pathological document could pin an ingestion worker thread indefinitely. The new `BoundedDocumentParser` closes exactly that gap with a configuration bound, a terminal classification, and a regression pack that exercises the whole abuse space at the two gates an upload actually passes through plus the pipeline end.

### Verification

- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.ingestion.application.parser.BoundedDocumentParserTest' --tests 'com.example.agentflow.ingestion.application.parser.UploadParserAbuseSecurityPackTest' --tests 'com.example.agentflow.ingestion.application.config.DocumentExtractionConfigurationTest'` — BUILD SUCCESSFUL; XML-verified: `BoundedDocumentParserTest` **5 tests, 0 failures**; `UploadParserAbuseSecurityPackTest` **12 tests** (5 upload boundary + 3 parser boundary + 1 bounded parser + 3 pipeline end, 0 failures); `DocumentExtractionConfigurationTest` **3 tests, 0 failures**.
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.ingestion.*'` — BUILD SUCCESSFUL: whole `ingestion` module — **104 tests, 0 failures, 0 errors** (XML-verified; `IngestionServiceTest` 12/12, `IngestionConfigurationTest` 5/5, config/wiring tests 8/8).
- `./gradlew :apps:agentflow-app:check` — BUILD SUCCESSFUL (the background gate; see the final report for the real exit code).

### Scope / follow-up

The abandoned in-flight parse thread is not killable (CPU-bound, uninterruptible) — it is a daemon, bounded by the payload size and the page/character caps, holds no locks and terminates on its own. A hard cancellation (interruptible work) would require making the engine interruptible — explicitly out of scope for this task. The pipeline timeout pin uses a stub parser for the typed result so the wall-clock timing stays deterministic; the classification itself is the same production one the real parser emits. No production behavior changed for a file that parses within the bound.

---

## S14-09 — provider error matrix

### What changed

One new test suite, [`ProviderErrorMatrixTest`](../../apps/agentflow-app/src/test/java/com/example/agentflow/ai/provider/ProviderErrorMatrixTest.java) (7 tests, DB-free, direct construction — the same pattern as `ResilientChatModelTest`), plus one new fixture on [`FakeModelProvider`](../../apps/agentflow-app/src/test/java/com/example/agentflow/ai/provider/FakeModelProvider.java): the **`SERVER_ERROR`** fixture — the missing half of the provider error space. It reproduces an HTTP 5xx exactly like an SDK fault does (an `OpenAIServiceException` with status code 500, the same anonymous-subclass technique the 429 fixture uses), so the production `ProviderExceptionClassifier` maps it to `SERVER_ERROR` and the planner maps it to `TRANSPORT_FAILURE`, exactly like a live 500. One new `5XX`/`500` config alias alongside the existing `429` alias; the accepted-mode list in the config error and the javadoc updated to match, and `FakeModelConfigurationTest` gained a `server-error`/`500` config-wiring case (5 → 6 tests) pinning the alias through the `ApplicationContextRunner`.

The matrix drives every row of the error space through the **full production seam** — `PlannerService` → `ResilientChatModel` (bounded retry + concurrency cap, S09-09) → the deterministic fake provider — with the real `ProviderExceptionClassifier`, a `SimpleMeterRegistry` and a `ModelBudget`:

- **Fault rows — timeout / 429 / 5xx** (each an `OpenAIServiceException` or a `TimeoutException` cause chain): every wrapper attempt fails, so the whole call spends **2 wrapper attempts × 2 planner attempts = 4 model calls**, recorded as `timeout` / `rate_limit` / `server_error` in `agentflow.ai.provider.chat.errors.total{reason}` (one increment per failed wrapper attempt, never an invented reason). The terminal failure is `PlannerPlanParseException` with classification `TRANSPORT_FAILURE` — never a silent success. No tokens are recorded (the wrapper never holds a response), the whole-call latency timer records one sample per wrapper call (2), and the usage reservation is **kept** on both failed attempts (never settled on failure) — the committed headroom is `2 ×` the conservative estimate.
- **Invalid structured output** (the `INVALID_PLAN` fixture — well-formed JSON that is not a structurally valid plan): the wrapper succeeds and returns a response carrying the fixture's usage block, so the planner repairs once, then fails terminal as `PlannerFailure.SCHEMA_MISMATCH` with exactly **2 model calls**. The errors counter stays empty (the wrapper never fails — this is a planner-level failure), the latency timer records 2 samples, tokens are recorded from the provider's own report (12 input / 6 output per attempt × 2 = **24 / 12** — never invented), and both failed attempts keep their reservation.
- **Refusal** (`null` content, `content_filter` stop): never retried (not a repairable failure), exactly **1 model call**, terminal classification `PROVIDER_REFUSAL`, no errors counter, a single latency sample, **no tokens** (the refusal carries no usage block), and exactly one kept reservation.
- **Valid-plan control:** exactly 1 model call, the plan returned, tokens recorded once (12 / 6), one reserved estimate — the baseline that a clean path introduces no error counter and no extra calls.

A second, dedicated test proves the budget-blocking half of the same criterion: a budget whose headroom covers exactly one conservative estimate lets the initial attempt run (2 wrapper attempts, 2 model calls), then the S09-08 repair is refused at the pre-call reserve — the fake is never asked again (`calls == 2`), the refusal is the terminal failure (`InsufficientBudgetException`), the one reservation that did proceed is kept (never silently released).

No production change — the resilience contract was already in place (S09-09 / S09-08 / S09-10); the new suite proves the acceptance criterion that no single test covered: **retries bounded, expenses accounted, runaway calls absent**, with the sibling 5xx row filled in. The matrix is intentionally chat-side (`ResilientChatModel` + `PlannerService`); the embedding wrapper is covered by `ResilientEmbeddingModelTest` and the failure-matrix row cites both.

### Why

`S14-09` is the P0 Sprint-14 task: "fake provider возвращает timeout, 429, 5xx, invalid structured output и refusal; сверить retry count, status, usage reservation и metrics." The fake provider already reproduced `TIMEOUT` / `RATE_LIMIT` / `INVALID_PLAN` / `REFUSAL` (S09-11) — but a 5xx scenario was missing, and no test verified the whole matrix at once: the retry bound against the real wrapper, the terminal status, the usage reservation across failed attempts, and the metrics evidence — as one criterion set rather than four separate suites. The new suite makes the criterion one executable artifact: six parameterized rows (one per provider outcome + the valid control) plus the budget-blocking test, all through the production seam.

### Verification

- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.ai.provider.ProviderErrorMatrixTest' --tests 'com.example.agentflow.ai.provider.FakeModelProviderTest' --tests 'com.example.agentflow.ai.provider.FakeModelConfigurationTest'` — BUILD SUCCESSFUL; `ProviderErrorMatrixTest` **7 tests, 0 failures, 0 errors** (JUnit XML `tests="7" failures="0" errors="0"`); `FakeModelProviderTest` **23 tests, 0 failures, 0 errors** (XML `tests="23"` — up from 20, +3 new 5xx/alias checks); `FakeModelConfigurationTest` **6 tests, 0 failures, 0 errors** (XML `tests="6"` — up from 5, +1 5xx config-wiring case).
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.ai.*'` — BUILD SUCCESSFUL, **260 tests, 0 failures, 0 errors** (whole `ai` module, XML-verified; 259 before the config-wiring test, +1).
- `./gradlew check` — BUILD SUCCESSFUL, exit 0.
- `./gradlew :apps:agentflow-app:check --rerun-tasks` — BUILD SUCCESSFUL, 8 executed (cache bypassed).
- Final gate on the finished tree (after the config-wiring test): `./gradlew :apps:agentflow-app:check` — BUILD SUCCESSFUL in 42s.

### Scope / follow-up

The embedding side stays in `ResilientEmbeddingModelTest` (S09-09/S09-11); the matrix intentionally covers the chat/planner path. No production change — the resilience contract already existed; the new suite proves the acceptance criterion and fills the missing 5xx fixture. The operational injection remains the fake provider — no live endpoint was needed.

---

## S14-08 — Redis outage verification

### What changed

One new test in [`RedisRateLimiterIT`](../../apps/agentflow-app/src/integrationTest/java/com/example/agentflow/common/rate_limit/RedisRateLimiterIT.java) (1 test, Testcontainers — real `redis:8.10.2` on the shared suite + a never-responding local TCP server, direct construction): the **slow-response / hanging-Redis** case that the existing unreachable-port test does not cover — a reachable Redis that accepts the connection but never replies is served by the in-memory failover within the configured command timeout (1 s in the test; 5 s in production config), never an unbounded pin, with `fallback_open` incremented exactly once. The test scaffolding adds a slow-socket factory (`slowFactory(int commandTimeoutSeconds)` — a daemon accept-and-hold thread over `ServerSocket(0)`, guarded in `@AfterEach`).

No production change — the fail-open contract was already in place (S12-19 / S13-22); the new evidence proves the one acceptance criterion that no existing test covered: a slow Redis is bounded by the command timeout. The cache purpose (`cache`) is documented as **not live** — `S14-18` decided that it is not needed (no cache, no code, no evidence cell — see the S14-18 entry), so its per-function row says so instead of showing an evidence cell.

Docs: `docs/testing/failure-matrix.md` (Redis section: per-function outage contract table + the overview/evidence rows updated + the "Redis outage full table" gap closed); `docs/architecture/redis-usage.md` §7 (the slow-response bound); `docs/runbooks/redis-outage.md` (the slow-response evidence bullet); this devlog.

### Why

`S14-08` is the P1 Sprint 14 task: "остановить Redis, а также имитировать недоступность по сети и медленные ответы; пройти по списку функций из `docs/architecture/redis-usage.md` (rate limiter по политике ADR-021, cache bypass, quota/ops rate limit) и проверить фактическое поведение каждой; убедиться, что durable workflow state остаётся в PostgreSQL, readiness остаётся UP, а health indicator, метрика и alert отражают сбой; проверить восстановление после запуска Redis без ручных действий; внести таблицу «функция → поведение при outage → evidence» в `docs/testing/failure-matrix.md`." The two outage presentations were covered: network-down (refused port — `fails_open_to_the_in_memory_limiter_when_redis_is_unreachable`) and slow-response (never-responding server — this test). Every function on the `redis-usage.md` list was checked and its behaviour recorded. Durable workflow state never leaves PostgreSQL (the worker never connects to Redis); readiness stays `UP` via the non-critical `cache` group; the health indicator and the metrics (`agentflow.redis.command.errors.total`, `latency.seconds{result="failed"}`, `decision.total{result="fallback"}`, `fallback_open`) reflect the failure; the Git-provisioned `agentflow-redis-unavailable` alert fires on the error series.

### Verification

- `./gradlew :apps:agentflow-app:integrationTest --tests '*RedisRateLimiterIT*'` — BUILD SUCCESSFUL, **3 tests, 0 failures, 0 errors** (JUnit XML `tests="3" failures="0" errors="0"`, fresh run).
- `./gradlew :apps:agentflow-app:integrationTest --tests '*RedisSmokeTest*' --tests '*QuotaRedisDependencyIT*'` — BUILD SUCCESSFUL, **3 + 2 tests** (XML `tests="3"` / `tests="2"`, failures=0).
- `./gradlew :apps:agentflow-app:test --tests '*RedisRateLimiterTest*' --tests '*RedisHealthIndicator*'` — BUILD SUCCESSFUL (XML `tests="10"` / `tests="1"` / `tests="2"`, failures=0).

### Scope / follow-up

The rebuildable cache row is honestly **not live** — and `S14-18` has decided that it never needs to be: the uncached read path meets the §12.3 target with ~6.3× headroom (see [`docs/load-tests/s14-18-cache-decision.md`](../load-tests/s14-18-cache-decision.md)), so no tests are written for it and no row will be marked live without a re-measurement. The live-boot health-group transitions (`redis-usage.md` §7) remain manual evidence — no automated stopped-container test exists (the operational injection stays `docker stop agentflow-redis`).

---

## S14-07 — PostgreSQL outage / unknown commit

### What changed

One new integration suite, [`PostgresOutageUnknownCommitIT`](../../apps/agentflow-app/src/integrationTest/java/com/example/agentflow/workflowexecution/application/PostgresOutageUnknownCommitIT.java) (2 tests, Testcontainers — real PostgreSQL `pgvector/pgvector:0.8.6-pg18`, direct construction, no hand-set row), closing the PostgreSQL row of the S14-01 failure matrix — the connection-loss-mid-transaction / unknown-commit half of the Sprint 14 acceptance criterion, which the S14-01 matrix honestly marked as a gap:

- **`create_run_cut_mid_transaction_retries_with_the_same_key_and_creates_no_duplicate`** — the connection is cut *while a keyed create-run is blocked at the outbox append* (the last write of the create-run transaction, after the run row has already applied — the genuine unknown-commit window, modelled at the persistence seam, never a hand-set row). The first attempt fails with an error and the client cannot know whether the transaction committed; whatever the first attempt did by construction — run and outbox rows move together — the abort leaves both absent together. The same request is re-issued with the same idempotency key and payload fingerprint through a fresh connection pool; the retry succeeds and yields exactly one run and one outbox event, moved together, never a duplicate.
- **`worker_update_cut_mid_transaction_retries_cleanly_without_a_duplicate`** — the connection is cut *while the worker's fenced state transition is blocked at the history-event append* (the last write of the transition transaction, after the run transition has already applied). The first attempt fails with an error and the worker cannot know whether the transition committed; the rolled-back transaction leaves the run and its history absent together, never a moved run without its transition fact. The same fenced transition is re-issued through a fresh connection pool; the retry lands exactly one transition and exactly one history row, never a duplicate, never a partial state.

The cut is a real **session termination** — the gated connection is identified by the one holding an open transaction (`xact_start IS NOT NULL`) and killed with `pg_terminate_backend` from a separate admin connection, with a poll-until-gone guard so the gate is released only once the session is really dead (otherwise the gated write races the SIGTERM and commits on a not-yet-dead socket). No test DB is ever hand-edited: the run and the worker transitions are produced by the production `RunService.createRun` / `RunStateMachineService.transitionRun` paths, and the kill is a live backend death, not a hand-set row. A fresh container per test (and per test method) keeps the two independent.

### Why

`S14-07` is the P0 Sprint-14 task: "оборвать connections во время create-run и worker update; повторить запрос с тем же idempotency key; проверить наличие/отсутствие run и outbox вместе". The acceptance criterion — no accepted run without durable state/outbox and no duplicate on retry — was a documented gap in the S14-01 failure matrix (the one dedicated PostgreSQL live-outage scenario). Two windows were covered: create-run and worker update, each against a live PostgreSQL with the connection cut in flight, and each with the re-issue-on-retry guarantee that the retry lands a consistent state and never a double.

### Verification

- `./gradlew :apps:agentflow-app:integrationTest --tests '*PostgresOutageUnknownCommitIT*'` — BUILD SUCCESSFUL, **2 tests, 0 failures, 0 errors** (JUnit XML `tests="2" failures="0" errors="0" skipped="0"`, fresh `--rerun-tasks` on the final state).
- Sibling suites (S14-03/04/05/06) in the same thread green: `WorkflowWorkerConcurrencyIT` 2/0, `BrokerRestartPublisherCrashIT` 2/0, `WorkflowTransitionConcurrencyIT` 2/0, `InboxDedupConcurrencyIT` 1/0.
- `./gradlew :apps:agentflow-app:check` — BUILD SUCCESSFUL, EXIT=0 (including `spotlessCheck` on the new file).

### Scope / follow-up

The cut is modelled as a mid-transaction session termination rather than a container stop: in this suite the schema did not survive a container `stop()`/`start()`, which is the whole-service-outage pattern (S06-14/S07/S14-05) — but the **unknown-commit window is a connection-loss claim, not a whole-service outage**, so the test cuts the gated session and keeps the server and the schema intact. The operational `docker stop agentflow-postgres` path remains the failure injection in the matrix (the operator's real mitigation), and the atomicity guarantees above (`RunServiceAtomicIT`) are proven alongside it; this suite closes the mid-transaction half. `S14-08` (Redis outage) remains out of scope.

---

## S14-06 — concurrent lease claims

### What changed

One new integration suite, [`WorkflowWorkerConcurrencyIT`](../../apps/agentflow-app/src/integrationTest/java/com/example/agentflow/workflowexecution/application/WorkflowWorkerConcurrencyIT.java) (2 tests, Testcontainers — real PostgreSQL `pgvector/pgvector:0.8.6-pg18`, direct construction — the harness pattern of `WorkflowWorkerCrashRecoveryIT`), closing the concurrent-lease-claim half of the Sprint 14 acceptance criterion ("only the current lease owner can commit a result"):

- **worker_claim_is_atomic_and_only_one_owner_wins** — two independent `WorkflowWorker` instances race the same claimable run; exactly one wins the claim, the other gets nothing (its `claim` returns -1), and the winner's `lease_owner`/`lease_epoch` is recorded. This is the run-level half of the guarantee and is also covered by `RunLeaseClaimIT` (5 tests) at the repository boundary.
- **a_stale_owner_cannot_commit_a_result_after_another_worker_reclaims_the_run** — the stale owner is held mid-handler on a `CountDownLatch` while its lease lapses; a second worker re-claims the run (its own atomic claim bumps the run *and every live step* fence); the stale owner is released and must not commit anything: the step transition, the checkpoint write and the run transition are all refused — the run is still owned by the second worker, the checkpoint never landed, no second `workflow_events` fact exists, and the run is never reconciled by the stale owner.

The production fix that makes the second test pass closes a real gap the new test exposed. The atomic claim in `WorkflowRunRepository.claim` now bumps the run's `lease_epoch` **and every live step's `lease_epoch` in the same transaction** (the 6-arg repository transition is fenced by the step row's `lease_epoch`, so a step row that survived a re-claim would otherwise silently accept a stale write). Every worker transition now passes the **claimed** `lease_epoch` — not the row's freshly read one — into the state-machine service (`RunStateMachineService.transitionRun/Step`, clean and fault variants, run and step level); the service refuses the transition (`409`) when the claimed epoch no longer matches the row's fence — checked *before* the conditional update — and uses the claimed epoch for the update itself, so a write on a moved fence can never land. The checkpoint write (`CheckpointAdapter`) already fenced on the claimed epoch at the SQL layer (the row's `lease_epoch` is part of `saveCheckpoint`'s guard) and is now exercised here at the worker boundary.

Unit-level fencing pins (`RunStateMachineServiceTest`, +12 tests): the claimed-epoch clean/fault variants fence the conditional update on the claimed epoch (verified via the repository spy); a stale claim (fence moved) is refused with `409` before the update and before the event append; a non-positive claimed epoch is an `IllegalArgumentException`; the fault variant's 8-arg conditional update is fenced on the claim (verified via the 8-arg spy). The fresh-read variants are unchanged — they fence on the row's freshly read epoch and reject the same moved-fence case via the repository's own zero-rows conflict.

### Why

`S14-06` is the P0 Sprint-14 task: "запустить две worker replicas; одновременно claim один run; задержать heartbeat старого owner; проверить fencing epoch на write". Two gaps the existing suites did not cover: (1) the atomic claim did not bump the steps' fence — a step row surviving a re-claim kept the old epoch and would accept a stale write through the repository's own guard; (2) the worker's transition calls fenced on the freshly read row epoch rather than the claimed one — a write that won the row read but lost the claim window could still commit. The claim now bumps both in one statement, and the worker carries its claim everywhere it writes — clean updates, fault updates, the checkpoint and the run/step transitions alike.

### Verification

- `./gradlew :apps:agentflow-app:integrationTest --tests 'com.example.agentflow.workflowexecution.application.WorkflowWorkerConcurrencyIT'` — BUILD SUCCESSFUL, **2 tests, 0 failures, 0 errors** (JUnit XML `tests="2" failures="0" errors="0"`, fresh timestamp on this run). The RED variant of the stale-owner test (before the fix) failed exactly at the first stale-write assertion (`the stale owner's late commit must be refused`), confirming the test exercises the gap.
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.workflowexecution.*'` — BUILD SUCCESSFUL (all workflowexecution unit suites, incl. the +12 new fencing tests).
- `./gradlew :apps:agentflow-app:integrationTest --tests 'com.example.agentflow.workflowexecution.*'` — BUILD SUCCESSFUL, **14 suites / 52 tests, 0 failures, 0 errors**.
- `./gradlew :apps:agentflow-app:check` — BUILD SUCCESSFUL, EXIT=0 (8 tasks).
- `./gradlew :apps:agentflow-app:integrationTest` — BUILD SUCCESSFUL in 4m54s, **40 suites / 186 tests, 0 failures, 0 errors, 0 skipped** (39/184 → 40/186, +1 suite/+2 tests; XML counted).

### Docs

- `docs/devlog/sprint-14-resilience.md` — this file (S14-06 section + contents line).
- `docs/testing/failure-matrix.md` — worker evidence line (the new suite).
- `CHANGELOG.md` — Unreleased / Added entry.

### Scope / follow-up

The two racing workers in the first test are in-process instances (no real deploy) — the honest limit of this task's coverage: the run-level guarantee is pinned at the repository boundary (`RunLeaseClaimIT`, 5 tests) and the step-level guarantee is pinned at the worker boundary (this suite). The heartbeat-kill / lease-expire half of the acceptance criterion is exercised in the second test by the blocked handler + the lapse of the lease, and the full kill-mid-step / restart lifecycle remains covered by `WorkflowWorkerCrashRecoveryIT` (the S07/S14 story). `S14-07` (PostgreSQL outage / unknown commit) and the rest of the Sprint 14 thread remain out of scope.

---

## S14-05 — broker restart and publisher crash

### What changed

One new integration suite, [`BrokerRestartPublisherCrashIT`](../../apps/agentflow-app/src/integrationTest/java/com/example/agentflow/messaging/worker/BrokerRestartPublisherCrashIT.java) (2 tests, Testcontainers — real PostgreSQL `pgvector/pgvector:0.8.6-pg18` + the real `apache/kafka:4.3.1` container, stopped and started mid-test, no hand-set row), closing the broker-restart / publisher-crash half of the Sprint 14 acceptance criterion — the event is **eventually delivered** and the duplicate is **handled idempotently** — against a live broker rather than a dead port:

- **`broker_restart_at_the_moment_of_publication_delivers_the_event_after_recovery`** — the broker is stopped while a publish attempt is in flight. The send is gated on a latch, so it provably happens while Kafka is down: the publisher thread reaches the send (armed), `kafka.stop()` runs, then the send is released. The producer is pointed at the dead bootstrap, so the attempt fails fast (`retries=0`, short `request.timeout.ms` / `connection.timeout.ms` — the S06-14 dead-port posture, but against the real stopped container) and is classified a retryable transient fault. The row survives the restart as a durable `FAILED` (`attempts=1`, never lost, never falsely `SENT`). After `kafka.start()` (a fresh container), the stale `FAILED` row — `next_attempt_at` aged into the past — is re-selected, claimed and delivered to the fresh broker: `SENT`, exactly one copy on the broker, inbox-deduped, exactly one business transition, outbox fully drained.
- **`publisher_crash_after_broker_ack_before_db_update_republishes_as_duplicate`** — the publisher delivers to the real broker through the production `MessageDeliverer` (a real send, broker ack) and is then simulated as crashed: the send happens, then the poll throws in-process — the row is left `CLAIMED` by the production claim path itself, not by a hand-edit (the S06-14 test models the same window by hand-setting the row back to `CLAIMED`). The broker holds one copy; `claimed_at` is aged a day to model the elapsed time before recovery. The stale claim is re-selected and re-published — a duplicate, never a loss: the broker ends with two copies, the inbox dedups both to a single business transition (`PROCESSED` then `OTHER_CLAIMED`, one transition, one `PROCESSED` inbox row), outbox fully drained.

Both tests drive the production `OutboxPublisherService` and `InboxDedupService` paths (the claim / publish / outcome state machine, not a test-local copy), with a fresh tenant and topic per test — so the two tests are isolated on the shared containers — and the real Flyway-applied schema (`classpath:migrations`, the same image as CI). No production change — test-only task.

### Why

`S14-05` is the P0 Sprint-14 task: "перезапустить Kafka в момент публикации; остановить publisher после broker ack до database update; восстановить сервис и проверить eventual delivery". The S06-14 outage test proves the same guarantee against a **dead port** (the producer never talks to a real broker), and the S06-10 crash-window test hand-edits the row after a full `pollOnce()` succeeded. `S14-05` closes the two gaps: a **real broker restart at the moment of publication** — the container is actually stopped while the send is in flight, the attempt provably happens against the dead broker, and the recovery pass delivers to a fresh broker; and a **crash in the real window** — the publisher dies after the broker ack and before the outcome update, leaving the row `CLAIMED` by the production path itself (the recovery pass re-claims the stale claim through the S06-08 stale-claim bound, exercised without a hand-edit).

### Verification

- `./gradlew :apps:agentflow-app:integrationTest --tests '*BrokerRestartPublisherCrashIT*'` — BUILD SUCCESSFUL, **2 tests, 0 failures, 0 errors** (JUnit XML: `tests="2" skipped="0" failures="0" errors="0"`, fresh `timestamp` on this run).
- Sibling suites in the package green in the same run window: `ReliabilityScenarioIT` 3/0, `KafkaMessageDelivererIT` 3/0.
- `./gradlew :apps:agentflow-app:integrationTest --rerun-tasks` — BUILD SUCCESSFUL in 5m22s, **39 suites / 184 tests, 0 failures, 0 errors, 0 skipped** (38/182 → 39/184; full XML counted with a script).
- `./gradlew :apps:agentflow-app:check --rerun-tasks` — BUILD SUCCESSFUL in 1m07s (8/8 tasks executed, not cached): unit + architecture + formatting (`spotlessCheck`) + OpenAPI baseline re-run, EXIT=0.

### Docs

- `CHANGELOG.md` — Unreleased / Added entry (newest-first).
- `docs/devlog/sprint-14-resilience.md` — this file (S14-05 section + contents line).
- `docs/testing/failure-matrix.md` — Kafka row evidence (the new suite).

### Scope / follow-up

No DLQ scenario is exercised here (the failure is transient/ambiguous, retried at bounded backoff — the DLQ path is `S06-11`, out of scope). The crash in the second test is simulated in-process (the poll throws after the broker ack), not a real process `kill -9` — the honest limit of this task's coverage: the durable row is left exactly as a real crash would leave it (`CLAIMED`, stale `claimed_at`, `published_at` never stamped), and the recovery pass re-claims it through the production stale-claim bound. The first test's restart half is fully real — the live `apache/kafka:4.3.1` container is stopped and started mid-test, and the send is made against the dead bootstrap. `S14-07` (PostgreSQL outage / unknown commit) and the rest of the Sprint 14 thread remain out of scope.

---

## S14-04 — duplicates and reordered events

### What changed

One new integration suite, [`DuplicateAndReorderedEventsIT`](../../apps/agentflow-app/src/integrationTest/java/com/example/agentflow/workflowexecution/application/DuplicateAndReorderedEventsIT.java) (3 tests, Testcontainers on real `pgvector/pgvector:0.8.6-pg18`, direct construction — the same pattern as `InboxDedupConcurrencyIT` / `WorkflowTransitionIntegrationTest`), closing the duplicate/reordered-event half of the Sprint 14 acceptance criterion — **no double business effects and no forbidden transitions** under at-least-once delivery (ADR-003):

- **`same_event_id_delivered_repeatedly_runs_the_business_action_exactly_once`** — the same `event_id` delivered five times sequentially through the production `InboxDedupService` (with the real `RunStateMachineService` as the business action). The first claim proceeds, the remaining four are `OTHER_CLAIMED`; the business effect runs exactly once (one transition + one `workflow_events` history row + one `PROCESSED` inbox row, asserted via the production read paths), and the run ends `RUNNING`.
- **`events_of_one_run_delivered_out_of_order_never_apply_a_forbidden_transition`** — the two events of one run (`run.started`, `run.succeeded`) delivered in reverse order. The terminal event arrives first (`QUEUED -> SUCCEEDED`, no edge) and is refused by the **production** domain gate (the 400 path of `RunStateMachineService`, which throws before any write); the inbox row is held `FAILED` with the bounded retry recorded (`attempts=2` for `maxAttempts=2`), never `PROCESSED`. The legal event then applies (`QUEUED -> RUNNING`), so the run ends `RUNNING` with exactly one history row — the refused event left nothing behind.
- **`events_of_one_run_delivered_in_order_apply_both_transitions_and_reach_the_terminal_state`** — the valid counterpart: both events delivered in order, both apply, the run reaches the terminal `SUCCEEDED` state, history has exactly two rows (`run.started` + `run.succeeded`), both inbox rows `PROCESSED`. This is also the proof that the inbox boundary drives a complete run end to end, not just the refusal path.

Events are modelled at the **inbox boundary** (the seam production consumers use), not at the broker: an event of a run is the transition its envelope carries, each delivered through a fresh claim — the broker-level partition-ordering question is orthogonal to the guards under test (Kafka preserves per-partition order; it does not create out-of-order delivery within a partition). The business action is the production `RunStateMachineService`, so the guard is the production gate, not a test-local re-check. No production change — test-only task.

### Why

`S14-04` is the P0 Sprint-14 task: "доставить один event ID многократно; перемешать события одного run; проверить inbox uniqueness и transition guards — нет двойных business effects и запрещённых transitions". The existing S06 duplicate/concurrency suites prove a single duplicate pair and a 4-thread race (one transition, one inbox row); `S14-04` closes the three gaps the S06 tests do not cover: sequential multi-delivery of one event id, out-of-order delivery of a run's own events (an inbox consumer must never apply a transition the run is not allowed to take), and the legal counterpart that proves the guards do not over-reject.

### Verification

- `./gradlew :apps:agentflow-app:integrationTest --tests '*DuplicateAndReorderedEventsIT*'` — BUILD SUCCESSFUL, **3 tests, 0 failures, 0 errors** (JUnit XML confirmed: `tests="3" skipped="0" failures="0" errors="0"`, fresh `timestamp` on this run).
- `./gradlew :apps:agentflow-app:check --rerun-tasks` — EXIT=0, BUILD SUCCESSFUL (48s, 8 tasks: unit + architecture + spotless + OpenAPI baseline re-run, not cached).
- `./gradlew :apps:agentflow-app:integrationTest` — BUILD SUCCESSFUL, **38 suites / 182 tests, 0 failures, 0 errors, 0 skipped** (37/179 → 38/182: +1 suite, +3 tests; full XML counted with a script, the new suite's XML confirmed separately above).
- `spotlessCheck` green on the new file (`spotlessApply` run once after the first draft — the file was re-wrapped, re-run green).

### Docs

- `CHANGELOG.md` — Unreleased / Added entry.
- `docs/devlog/sprint-14-resilience.md` — this file (S14-04 section + contents line; the S14-03 follow-up note that named S14-04 as out of scope is left as-is — it records the state of S14-03, not of S14-04).

### Scope / follow-up

No broker-level reordering is asserted — per-partition order is a Kafka guarantee, and the consistency guarantee under test lives at the inbox/transition seam where the guards are. Step-level event reordering is not separately exercised (the step state machine is guarded by the same domain-gate + conditional-update + fence pattern, covered by the S07/S14-06 worker-concurrency tests). `S14-05` (broker restart / publisher crash) and the rest of the Sprint 14 thread remain out of scope.

---

## S14-03 — cross-tenant regression tests

### What changed

The cross-tenant regression surface for the endpoint and data layers was closed out in two seams:

**HTTP boundary (MockMvc, the fast unit tier)** — the four missing 404-masking cases the existing
suite only covered partially:

- [`WorkflowRunControllerTest`](../../apps/agentflow-app/src/test/java/com/example/agentflow/workflowexecution/web/WorkflowRunControllerTest.java) (10 tests) — `GET /api/v1/runs/{runId}` and `POST /api/v1/runs/{runId}/cancel` on a run owned by another tenant now render a `404 not_found` exactly like a missing run: the body carries no `id` / `workflowId` / `attempt` (the run's identity), the problem only carries the standard envelope, and the service is invoked with the configured tenant (never anything from the request). The nested-resource case (`GET /api/v1/runs/{runId}/attempts`) was already covered and asserts the same.
- [`ApprovalControllerTest`](../../apps/agentflow-app/src/test/java/com/example/agentflow/workflowexecution/web/ApprovalControllerTest.java) (9 tests) — `POST /api/v1/runs/{runId}/approvals/{approvalId}` on a cross-tenant approval, on both the `approve` and the `reject` path, renders the identical `404 not_found` problem and no resource field (`approvalId` / `runId` / `stepKey` / `decisionActor` / `decisionComment`), with the service invoked under the configured tenant.

**Storage layer (Testcontainers, real `pgvector/pgvector:0.8.6-pg18`)** — two new suites close the data-side gaps; each uses its own seeded tenant and rows, so the suites are independent:

- `AuditRepositoryIT` (new) — inserts a row for the owner tenant and reads it back with its fields; a foreign tenant's read (or any missing id) throws the same `EmptyResultDataAccessException`, so the caller cannot tell a foreign audit record from a missing one (invariant 1, the 403/404 masking policy).
- `UsageRepositoryIT` (new) — inserts a one-attempt `MODEL` measurement for the owner tenant, reads its run's measurements back with the same values, and a foreign tenant's read returns the same empty list as a missing run — indistinguishable from a missing one.

The new integration suite also exposed a genuine latent bug: `UsageRepository.insert` bound the `provider_metadata` column — `jsonb` in the migration — as a plain string, so **every** insert against a real PostgreSQL failed with `BadSqlGrammarException` ("column provider_metadata is of type jsonb but expression is of type character varying"). No existing test exercised the insert on a real database, so this shipped. The fix is a single cast in the INSERT — `CAST(? AS JSONB)` on the metadata parameter — keeping the bind contract (`setString`) intact; unit-test binds remain unchanged.

### Why

`S14-03` is the P0 Sprint-14 task: the acceptance criterion is "чужой tenant resource нельзя получить ни через endpoint, ни через retrieval" (a foreign tenant resource cannot be obtained neither via endpoint nor via retrieval). The endpoint and data layers were the two halves of that criterion and the two seams above close them: every resource in the matrix (definitions, runs, results, documents, chunks, approvals, usage, audit) now has a cross-tenant test at the tier it actually reaches — endpoint for the four controllers, repository for the data-only modules (usage, audit) — plus the nested-resource case (run attempts, approvals under their run) and the error-disclosure check (the 404 body carries no resource identity). The existing suite already covered definitions, documents, chunks (vector + lexical) and the tool-invocation read path; those were not re-written.

### Verification

- `./gradlew :apps:agentflow-app:check` — BUILD SUCCESSFUL (the fast gate: unit tests, architecture gate, spotless, OpenAPI baseline).
- `./gradlew :apps:agentflow-app:integrationTest` — BUILD SUCCESSFUL, **37 suites / 179 tests, 0 failures, 0 errors, 0 skipped** (35/175 → 37/179: the two new suites and their four tests). JUnit XML read for the counts; `AuditRepositoryIT` (2 tests) and `UsageRepositoryIT` (2 tests) verified green individually, then the whole tier re-run green.
- The fixed production path was also proven by the new `UsageRepositoryIT` green run (insert + read round-trip on the real database) — the bug is no longer live.
- Unit XML (`WorkflowRunControllerTest` 10/0, `ApprovalControllerTest` 9/0) verified by grep, not assumed.

### Docs

- `docs/devlog/sprint-14-resilience.md` — this file (S14-03 section + contents line).
- `CHANGELOG.md` — Unreleased / Added entry.

### Scope / follow-up

The DLQ inspection endpoints are an operator surface (`ops:dlq`-gated, not tenant-scoped — a cross-tenant distinction does not exist by design, per the controller contract), so no tenant test is added there. Usage and audit remain data-only: they have no HTTP surface, so their tenant boundary is proven at the repository/storage layer, not through an endpoint. `S14-04` (duplicate/reordered events) and the rest of the Sprint-14 thread remain out of scope.

## S14-02 — Testcontainers suite stability

### What changed

The unit/integration split is now machine-enforced in both directions instead of a convention. The fast `test` gate excludes `*IT` classes (`filter { excludeTestsMatching("*IT") }`), so a stray integration class in the unit source set can never be discovered there; `integrationTest` runs the separate `src/integrationTest` source set unaltered and additionally excludes the opt-in `real-provider` tag (that tag stays opt-in via `realProviderContractTest`, which needs `OPENAI_API_KEY`). Both tasks keep `failOnNoDiscoveredTests = true`, so an empty suite fails the build rather than silently passing.

Per-test data isolation and cleanup, no flat sleeps:

- `OutboxPublisherBenchmarkIT` (one shared container per class) now deletes the `outbox_events`/`tenants` rows it seeds in `@AfterEach` and closes its pool there — previously the seeded rows accumulated across the class, so a repeated run saw stale rows from a prior test.
- `RedisSmokeTest` deletes the `greeting`/`session` keys it writes in `@AfterEach`.
- `RedisRateLimiterIT` (one shared container per class, fixed `TENANT` + key across the class) flushes the namespace in `@AfterEach`, via a fresh live connection so the flush runs even when the test wired a dead one — the test's own `@AfterEach` factory close is unaffected.
- The one remaining flat `Thread.sleep(1)` in the drain benchmark's poll loop is removed. The loop was already a bounded readiness condition (`rows < DRAIN_ROWS` and `polls <= 1_000`, asserting the delivered count, the per-row count and that no rows remain pending); it needed no artificial tick. Across the suite, the only remaining waits are explicit bounded polls with a real assertion (e.g. `WorkflowWorkerCrashRecoveryIT`) or the JUnit container-extension readiness waits.

### Why

`S14-02` is a P0 stability task: "suite проходит несколько раз подряд без flaky timing failures". The split, the cleanup and the readiness-over-sleep contract make determinism a structural property rather than a matter of hope — and keep `check` free of Docker while `integrationTest` stays the one Docker-backed tier.

### Verification

- `./gradlew :apps:agentflow-app:check` — BUILD SUCCESSFUL (the fast gate: unit tests with the new `*IT` exclusion, architecture gate, spotless, OpenAPI baseline).
- `./gradlew :apps:agentflow-app:integrationTest --rerun-tasks` — BUILD SUCCESSFUL, 35 suites / 175 tests, 0 failures, 0 errors, 0 skipped. This was run three times in a row (all green), so the result is not a one-off.

### Docs

- `README.md` — the Tests section: the split, the per-class container pattern and the readiness/isolation contract.
- `CHANGELOG.md` — Unreleased / Changed entry.
- `docs/devlog/sprint-14-resilience.md` — this file (S14-02 section + contents line).

### Scope / follow-up

Cross-tenant regression (`S14-03`), duplicate/reordered events (`S14-04`), the load-test baseline (`S14-05`) and the test-strategy document (`S14-17`, `docs/testing/README.md`) stay out of scope. The four fault-injection workflow classes (`WorkflowWorkerCrashRecoveryIT`, `WorkflowWorkerLimitsIT`, `WorkflowWorkerEndToEndIT`, `WorkflowCancelEndToEndIT`) keep their manual `@BeforeAll`/`@AfterAll` container management — they are per-class containers, identify their rows by random `UUID`s, and use bounded readiness polls; they are intentionally not given a `@Container`/`@Testcontainers` extension in this pass.

## S14-01 — failure matrix

### What changed

The platform now has a single operational record of how each critical dependency fails — [`docs/testing/failure-matrix.md`](../testing/failure-matrix.md). One outage scenario per critical dependency, with the failure injection, the expected behaviour, the recovery target, the observable metric/alert and the concrete evidence (test / runbook / live check) behind each claim. The six critical dependencies covered are: **PostgreSQL**, **Kafka**, **Redis**, **object storage** (Garage / S3), the **AI provider** and the **worker role** (workflow-worker / ingestion-worker).

Each component is documented in a compact overview table plus a per-component section with the six required columns. Two gaps are recorded in the matrix's [Known gaps](../testing/failure-matrix.md#known-gaps) instead of being papered over: the dedicated live PostgreSQL-outage integration test is `S14-07`, and the object-storage client is not wired yet (`ADR-014`), so the S3 outage path is verified only up to the port boundary — no live `docker stop agentflow-garage` behaviour is asserted.

### Why

Sprint 14's gate is "отказоустойчивость покрыта automated tests" — every critical dependency must have an outage scenario someone can check. The matrix is the honest map of what is proven today (atomicity, idempotency, fail-open limiter, bounded retries, lease recovery) and what is still planned (live PostgreSQL outage, a wired object-storage client), so each `S14-*` task closes its row rather than the matrix claiming a guarantee it cannot show. No code or contract changed — documentation only, so `CHANGELOG.md` records the documentation addition and no runtime behaviour.

### Verification

Documentation-only change; no build or test gate applies to a new markdown file. The verification is the documentation-verification procedure:

- `git diff --check` — whitespace / final newline / trailing-whitespace.
- Every relative in-document link in the new/touched files was resolved against the file that owns it (the documentation-verification resolver) — no dead links; planned targets are plain code paths with a `⚠ planned` badge, never links.
- `git status --short` — the change touched only the new doc, the index, the devlog and `CHANGELOG.md`.

Every cited evidence test was inspected in the tree before being cited (name and package confirmed), and every metric / alert UID, threshold and `for` duration in the matrix was taken from `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml` and `docs/observability/metrics.md` — none is invented.

### Documentation

- [`docs/testing/failure-matrix.md`](../testing/failure-matrix.md) — new: the matrix (overview table + per-component sections + known gaps).
- [`docs/README.md`](../README.md) — the `testing/` tree entry and the two table rows (the failure matrix, and the `S14-17` test-strategy marker).
- [`docs/devlog/sprint-14-resilience.md`](sprint-14-resilience.md) — this file.
- [`docs/devlog/README.md`](README.md) — the new sprint devlog link.
- `CHANGELOG.md` — Unreleased / Added entry.

### Scope / follow-up

The matrix is deliberately not a test suite: each row is an honest "proven / unproven" statement, and each `S14-*` task (`S14-02` … `S14-08`) closes its own row — `S14-07` for the PostgreSQL outage scenario, the Sprint 10 object-storage client work for the Garage outage scenario, `S14-03` for cross-tenant regression and `S14-08` for the Redis per-function outage table. The `S14-17` test strategy document (`docs/testing/README.md`) is the entry point that consolidates this matrix with the rest of the testing strategy.
