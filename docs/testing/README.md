# Test strategy — AgentFlow

- **Status:** Accepted
- **Owner:** engineering
- **Task:** `S14-17` (P0) — test strategy and measurement methodology. Consolidates the plan's §13 test-strategy table (unit / module / contract / Testcontainers / E2E / failure / security / load) into one entry point, anchored to the commands and fixtures that exist on disk today.
- **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (§13 *Test strategy* and the Sprint 14 gate) · root [`README.md`](../README.md) ("Tests", "Load testing") · [`failure-matrix.md`](failure-matrix.md) (outage scenarios for every critical dependency) · [`../load-tests/README.md`](../load-tests/README.md) (k6 scenario) · [`../performance/benchmarking.md`](../performance/benchmarking.md) (measurement methodology) · [`../security/scan-policy.md`](../security/scan-policy.md) (security scan gate)
- **Purpose:** the one place a developer or reviewer looks to answer *"what gate runs, what it proves, how it is invoked, what it does not prove"* — without re-reading each layer's detail. It links to the layer documents rather than copying them.

The strategy is **evidence-first**: every gate below is a real Gradle task, a real script or a real CI job; no number in this document is invented. Where a level has no measurement yet, the gap is named, not papered over. No test strategy here is a substitute for the plan's §13 target state — where the two differ, the plan is the target and this document is the current truth.

---

## Levels and what each level proves

| Level | What it proves | Where it lives | Command / gate |
|---|---|---|---|
| Unit | state machine, retry/backoff math, schema validation, cost budgets, permissions — DB-free, fast | `src/test/java` (`*Test`) | `./gradlew check` (fast, no Docker) |
| Module / architecture | package boundaries, forbidden dependency edges, no import cycles | `src/test/java` (Modulith + ArchUnit, `ArchitectureBoundaryTest`) | `./gradlew check` |
| Contract | OpenAPI spec matches the checked-in baseline; event-envelope schema matches the checked-in schema; workflow-graph fixtures validate | `src/test/java` (contract tests) · `contracts/openapi/openapi.json` · `contracts/events/json-schema/` · `contracts/workflow-graph/` | `./gradlew check` (OpenAPI gate) · `./gradlew :apps:agentflow-app:generateOpenApiContract` (regenerate the baseline deliberately) |
| Integration (Testcontainers) | migrations, outbox/inbox, repository queries, pgvector/FTS, Kafka headers, Redis, Keycloak, Garage — on the real images Compose pins | `src/integrationTest/java` (`*IT`) | `./gradlew integrationTest` (Docker required) |
| E2E | a run driven to a terminal state through the production worker path; the base stack booting from a clean checkout | `src/integrationTest/java` (`WorkflowWorkerEndToEndIT`, `WorkflowCancelEndToEndIT`) · `scripts/smoke-local.sh` (`core` profile) | `./gradlew :apps:agentflow-app:integrationTest --tests '*EndToEndIT'` · `bash scripts/smoke-local.sh` |
| Failure / recovery | worker kill, broker restart, duplicate event, DB outage, stale lease, model timeout — bounded retries and recovery, never lost state | `src/integrationTest/java` (fault-injection suites) · [`failure-matrix.md`](failure-matrix.md) | `./gradlew :apps:agentflow-app:integrationTest --tests '*CrashRecoveryIT' --tests '*OutageIT' …` · the failure matrix |
| Infra recovery drills | PostgreSQL restart / HA failover / PVC-loss restore on the CloudNativePG profile — measured RTO/RPO on the kind cluster, fail-closed negative path, fencing, RW-service reconnect with the app credential | [`postgresql-kubernetes-recovery.md`](postgresql-kubernetes-recovery.md) · `scripts/recovery-*.sh` | `bash scripts/recovery-restart.sh` (single-instance restart) · `bash scripts/recovery-failover.sh` (scratch 3-instance failover) · `bash scripts/recovery-restore.sh` (backup/PITR restore) |
| Kafka failure drills | broker restart / controller-leader loss / two-of-three quorum loss / single-node contrast on the Strimzi `ha-test` profile — measured RTO, zero acknowledged loss, fail-closed quorum window, lag drain on real group offsets | [`kafka-kubernetes-failure-tests.md`](kafka-kubernetes-failure-tests.md) · `scripts/k8s/kafka-failure-drill.sh` | `bash scripts/k8s/kafka-failure-drill.sh` (needs the committed ha-test stack; `kafka-smoke.sh` green as the pre-flight gate) |
| Security | cross-tenant isolation, privilege escalation, prompt injection, upload abuse, SSRF, scanner gates | `src/test/java` (security unit tests) · `src/integrationTest/java` (real-Keycloak identity tests, upload/parser abuse) · `.github/workflows/security.yml` | `./gradlew check` (unit + security unit tests) · `./gradlew integrationTest` (identity, abuse) · `.github/workflows/security.yml` (CI, `S14-11`) |
| Load | throughput, p50/p95/p99, resource evidence — measured, not assumed | `docs/load-tests/` · [`../performance/benchmarking.md`](../performance/benchmarking.md) | `k6 run … docs/load-tests/create-run-status.k6.js` (needs a running API + active workflow + token — see the load-tests README) |

**What this table does not prove:** none of these levels measures *full workflow duration* (create → terminal state) with a live provider — the load scenario is workerless by design (see [`../performance/benchmarking.md`](../performance/benchmarking.md), *What this is not*). Full delivery is a different measurement and is deliberately not claimed.

---

## Gates and their commands

These are the gates a change must satisfy, with the exact command that runs them. A gate is only green when the command actually ran and the output was inspected — never from memory or a cached result.

| Gate | Command | What it runs | Docker? |
|---|---|---|---|
| Fast unit + architecture + formatting + OpenAPI | `./gradlew check` | `test` (unit, `*Test`) + Spring Modulith/ArchUnit boundary + no-cycles + `spotlessCheck` + OpenAPI contract gate (against the checked-in `contracts/openapi/openapi.json`) | No |
| One module, unit | `./gradlew :apps:agentflow-app:test --tests '*workflowexecution*'` | one module's unit tests, with `--rerun-tasks` to defeat the cache | No |
| Full integration tier | `./gradlew integrationTest` | the whole `*IT` Testcontainers suite (PostgreSQL/pgvector, Kafka, Redis, Keycloak, Garage — the same images Compose pins) | Yes |
| One integration class | `./gradlew :apps:agentflow-app:integrationTest --tests '*WorkflowWorkerCrashRecoveryIT'` | one integration class, with `--rerun-tasks` | Yes |
| Migrations | `./gradlew flywayMigrate` | apply `classpath:migrations` to the configured database (forward-only) | Yes (configured DB) |
| OpenAPI baseline regeneration | `./gradlew :apps:agentflow-app:generateOpenApiContract` | regenerate + re-commit `contracts/openapi/openapi.json` — only when an API change deliberately moves the contract | No |
| Opt-in live-provider contract test | `./gradlew realProviderContractTest` | `RealProviderContractTest` (tag `real-provider`) against the real provider — needs `OPENAI_API_KEY`, never part of `check`, never on PRs | No |
| Compose smoke test | `bash scripts/smoke-local.sh` (default `core`; `messaging`/`full` need the git-ignored `infra/compose/.env`) | bring up the base stack, wait for healthchecks, probe the Garage endpoint, tear down | Yes |
| Security scan (CI) | `.github/workflows/security.yml` — every PR and push to `main` | gitleaks secret scan (never waived) + Trivy dependency scan (unwaived CRITICAL/HIGH fails the build; `security/waivers.json` covers justified exceptions) + Trivy OCI image scan over the `S15-01` image (live since S15-01; runs on the next PR/push to `main`) | Yes (CI) |
| Load / benchmark | `k6 run -e … docs/load-tests/create-run-status.k6.js` | the fixed-dataset create-run/status-polling scenario; machine-readable `--summary-export` | Host-side k6 + a running API |

**Mandatory order for a PR:** `./gradlew check` first (fast, offline) → `./gradlew integrationTest` for any DB/Kafka/Redis/security change → `bash scripts/smoke-local.sh` for compose/infra changes → the security scan (CI, `S14-11`) → the k6 scenario only for load-related changes, with the environment recorded per [`../performance/benchmarking.md`](../performance/benchmarking.md). The full `check` gate is a green runner's claim, not a promise — re-run it fresh (`--rerun-tasks`) when the tree has changed, and read the JUnit XML/results rather than the console line.

**Fast vs. full.** `./gradlew check` is the fast gate: unit tests, architecture, formatting, OpenAPI — no Docker, no network, no keys. `./gradlew integrationTest` is the full Docker-backed tier. `bash scripts/smoke-local.sh` is the end-of-day smoke. k6 is a per-task measurement, not a per-PR gate.

**Targeted runs are for debugging.** `--tests` narrows the run to a pattern; a green targeted run does **not** prove the full gate — the full `check` and the full `integrationTest` are the gate. (A targeted unit run can pass while the full suite fails on an unrelated context-loading test.)

---

## Fixture rules

These are the repo's actual conventions, enforced by the tests themselves, not aspirational:

- **Unit tier (`src/test`).** DB-free, container-free, deterministic. No `Clock` reads, no randomness, no I/O — anything time- or random-dependent is injected (`Clock`, a seeded source). Fixtures live in the test source set; the fake provider (below) is test-only and never ships in the `main` jar.
- **Integration tier (`src/integrationTest`).** One container per test class (`@Container` + `@Testcontainers`, or a manual `@BeforeAll`/`@AfterAll` pair) — no class shares a container lifecycle with another. A failure carries the container's captured log (via `ContainerDiagnostics`), never a bare stack trace. Per-test isolation: rows tagged by per-test random UUIDs; Kafka topics are freshly created per test (or per class); Redis keys are deleted or flushed in `@AfterEach`/`@AfterAll`. Pool connections are closed in `@AfterEach`, never steered through a key-scoped reset. No flat sleeps — waiting for an async condition is a bounded poll with a deadline and a real assertion, never a hopeful `sleep()`.
- **Data isolation.** Assertions are made against freshly seeded identifiers (per-test random UUIDs), never against shared broker/DB state — this is what keeps the suite deterministic on a shared `@Container`.
- **Opt-in tags are excluded by default.** `real-provider` is excluded from `check` and `integrationTest`; it runs only via `./gradlew realProviderContractTest` with `OPENAI_API_KEY` present.
- **Zero-wall.** `failOnNoDiscoveredTests = true` in both `test` and `integrationTest` — a silently emptied suite fails the build, never passes.
- **Migrations.** Forward-only, never edit an applied migration; a new version is appended to `MigrationsTest`'s ordered pin and rolled back in the same change (`references/migration-verification.md`).

## Fake provider (test-only, offline)

The AI layer is exercised by deterministic fakes — the standard `./gradlew check` gate proves the Planner, Resilient models and embedding services **without an API key, network or clock**. The fakes live in the **test source set** (`src/test/java/com/example/agentflow/ai/provider/`) and are compiled into no production jar; a misconfigured profile can never point a real deployment at them.

| Fake | Fixtures | Behaviour |
|---|---|---|
| `FakeModelProvider` (`ChatModelPort`) | `VALID_PLAN` · `INVALID_PLAN` (duplicated step id → `SCHEMA_MISMATCH`) · `MALFORMED_RESPONSE` (not JSON → `MALFORMED_JSON`) · `TIMEOUT` (cause chain carries `TimeoutException` → `TIMEOUT`) · `RATE_LIMIT` (429 `OpenAIServiceException` → `RATE_LIMIT`) · `SERVER_ERROR` (500 `OpenAIServiceException` → `SERVER_ERROR`) · `REFUSAL` (null content + `content_filter` finish reason) | one fixture per provider outcome; fully deterministic — same request, same response/fault/refusal; every call counted (`calls()`) so bounded-repair tests can assert the exact number of model calls |
| `FakeEmbeddingProvider` (`EmbeddingPort`) | `DETERMINISTIC` (SHA-256 of the text → a 768-dim vector, order-stable) · `RATE_LIMIT` · `TIMEOUT` | same shape — no key, no network, no clock; every call counted |
| `FakeModelConfiguration` | — | opt-in wiring behind `agentflow.ai.provider=fake` (test-only; never set by the default, local or kubernetes profiles) |

The fault fixtures deliberately reuse the production fault **types** (`TimeoutException` on the cause chain, a 429/500 `OpenAIServiceException`) rather than inventing parallel fakes — so a fixture that flows through `ResilientChatModel` is classified by the real `ProviderExceptionClassifier` exactly as a live fault would be. This is the acceptance of `S09-11`/`S10-12`: the Planner and the embedding pipeline are verified without a real model.

**Hard rules:** the fake provider is never set in `production`/`kubernetes`/`local` profiles (it is compiled into no production jar); CI never requires a real model, key or network (the every-PR gate stays free, offline and deterministic); a change that needs the real provider must say so via the opt-in `./gradlew realProviderContractTest`, never by pointing `check` at it.

## Security and failure scenarios (mandatory negatives)

The plan's mandatory negative scenarios are covered by the suites below (each named test exists and is green where cited — not all are in one suite):

| Scenario | Evidence |
|---|---|
| Cross-tenant read/write (tenant A → tenant B) → uniform 404/403, no data leak | `SecurityFilterChainTest` + integration assertions (`S04-09`/`S14-03`), cross-tenant in `DuplicateAndReorderedEventsIT`, upload-abuse pack (`S14-10`) |
| Two workers on one run — only one lease owner can write | `WorkflowWorkerCrashRecoveryIT`, `WorkflowRecoverySchedulerIT`, lease/fencing paths |
| Duplicate Kafka event — one business effect | `DuplicateAndReorderedEventsIT` (incl. 100-copy), `ReliabilityScenarioIT`, `BrokerRestartPublisherCrashIT` |
| Worker killed after a model call — ambiguous attempt recorded | `WorkflowWorkerCrashRecoveryIT` (assertion on the re-claim + `lease_epoch` fencing), `ProviderErrorMatrixTest` (reservation kept on failure) |
| Prompt injection in a document — tool permissions unchanged | `S14-10`/`S11-14` suites + `ProviderErrorMatrixTest` (tool allowlist enforcement) |
| SSRF / private/metadata IP — connection blocked | upload/parser abuse pack (`S14-10`), tool-allowlist tests |
| Empty retrieval — no invented citations | `docs/rag/pipeline.md` + retrieval/grounding tests (`S10-11`) |
| Redis down — durable state in PostgreSQL, readiness UP | [`failure-matrix.md`](failure-matrix.md) (Redis section) · `RedisRateLimiterIT`, `RedisHealthIndicatorReadinessIsolationTest` |
| Kafka down at create-run — no silent success | [`failure-matrix.md`](failure-matrix.md) (Kafka section) · `ReliabilityScenarioIT` (durability across broker outage) |
| Cancel mid-step — safe boundary, checkpoints kept | `WorkflowCancelEndToEndIT`, worker-limits suites |

The single source of truth for outage scenarios is [`failure-matrix.md`](failure-matrix.md) — every critical dependency has an injected outage, an expected behaviour and the evidence that proves it.

---

## What is NOT claimed (honest limits)

- **No full workflow duration with a live provider.** The load scenario is workerless by design; every run stays `QUEUED` and the horizon is reached. Full duration is an operator measurement (attach the `workflow-worker` role), not a suite. See [`../performance/benchmarking.md`](../performance/benchmarking.md).
- **No production SLO verdict.** The section 12.3 targets are recorded per target in [`../load-tests/s14-16-slo-assessment.md`](../load-tests/s14-16-slo-assessment.md) — PASS or not, with the evidence and the honest scoping.
- **No real-provider coverage on PRs.** `real-provider` is opt-in; the default gates exercise the fake provider.
- **No full E2E against a live compose stack.** The smoke test proves the base stack boots and healthy (`core` profile); the E2E suites prove the worker path against real PostgreSQL, not a deployed compose environment.
- **No coverage percentage gate.** Target ≥80 % line coverage in domain modules as an engineering goal — the plan says the coverage number is not a substitute for scenario tests; no enforcement gate exists today (a gap, stated honestly).
- **No load test as a PR gate.** Load is a per-task measurement with recorded environment and raw output (k6 `--summary-export`), not a per-PR gate.

---

## How to read this document

- A developer: use the *Gates and their commands* table to decide which gate to run for a change, and the *Fixture rules* to write a test the suite will keep green.
- A reviewer: every gate in the *Gates* table must have been run and inspected before a PR is merged; the failure matrix records how each dependency fails and what proves it.
- An operator: the load/benchmark docs and the failure matrix record what is proven and what is not — never present a target as achieved without the measurement.
