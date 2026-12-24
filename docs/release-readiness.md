# Release Readiness Review — S16-18

| | |
|---|---|
| **Task** | S16-18 — выполнить Release Readiness review (P0) (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2657-2660`) |
| **Review date** | 2026-12-23 |
| **Tree state** | branch `feat/s16-18-release-readiness`, based on `main` @ `662bb1e` (merge PR #375, S16-17); the branch carries no commits of its own yet, so ancestor-vs-HEAD == ancestor-vs-`main` |
| **RC tag** | `v0.9.4-rc.1` @ `0a09df7` (merge PR #373, S16-16) — ancestor of HEAD (`git merge-base --is-ancestor` OK) |
| **Toolchain pins** | Java 25 — `build.gradle.kts:44-45` (`toolchain { languageVersion.set(JavaLanguageVersion.of(25)) }`); Spring Boot **4.1.3** — `gradle/libs.versions.toml:15` (BOM `:43`); Spring AI **2.0.1** — `gradle/libs.versions.toml:16` (BOM `:51`) |
| **Overall verdict** | **CONDITIONAL** (derived in §6; driven by accepted gap G-1 — sibling S16-19 unlanded — and by the recorded-evidence posture for the live rows) |

This document is the S16-18 deliverable. It walks the §20 final-readiness matrix row by row, gives a command/evidence with an evidence label for every claim item, lists the accepted gaps, and derives the overall verdict. **Every verdict traces to a command output, an artifact citation, or a reachability-proven recorded run — no verdict rests on opinion** (the task's Приёмка).

---

## 1. Purpose and scope

**Purpose.** Decide whether the repository is ready to be presented as a release candidate / promoted release, on evidence rather than on self-report. The task text (plan:2657-2660) requires: walk the final matrix from §20; give a command/evidence for each item; list the accepted gaps; produce `docs/release-readiness.md`. Acceptance: *"готовность опирается на доказательства, а не субъективное мнение"* — readiness rests on evidence, not subjective opinion.

**Scope.**
- The walk covers all **13 rows** of the §20 matrix (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2883-2895`, table header at `:2881`) plus the three summary statements: the **итоговый критерий** (plan:2897), the **Sprint-16 release gate** (plan:2742), and **gate G16** (plan:2765).
- **In scope:** static verification (fresh gates), artifact/existence checks, reachability proofs for recorded live runs, and the live external-CI check.
- **Out of scope (by the confirmed decisions and the task text):** the promotion to a final `v0.9.4` tag (a separate user-commanded step — §6); a fresh live cycle (Compose/k8s/E2E/IT re-run) — the confirmed evidence strategy D1=1 accepts recorded live evidence with reachability proofs instead (§2); the sibling task S16-19 (recorded as accepted gap G-1, §5).
- **Not a feature task.** This is a verdict document: an audit of sibling evidence. No production code, configuration, or CI was changed to produce it.

**Confirmed decisions inherited (NOT renegotiated here):**
- **D1=1** — fresh static gates + recorded live evidence with reachability proofs; the IT tier is out of confirmed scope (recorded `not run (daemon down)` per the plan's D1 text). The Docker daemon was DOWN at plan-analysis time and is UP at execution (probe `server=29.10.2`) — a premise shift the orchestrator recorded; D1=1 stands and the IT tier stays out of confirmed scope. **No fresh IT run happened.**
- **D2=1** — S16-19 (documentation-verification gate) is unlanded → recorded as a non-blocking accepted gap (G-1); the overall verdict is CONDITIONAL while it is unlanded.
- **D3=1** — the S16-09 deferred follow-up candidates are registered as plan follow-up tasks (ids assigned by the orchestrator: S16-32 / S16-33 / S16-34); the S16-09 known limitation (MCP lab) carries into the accepted gaps (G-2).

---

## 2. Evidence method and vocabulary

Parent-owned vocabularies (plan:125-127), applied uniformly below:

- **Row verdicts:** `PASS` / `PARTIAL` / `BLOCKED` / `N/A` (N/A only with a short reason).
- **Overall verdict:** `READY` / `CONDITIONAL` / `NOT READY`, derived from the row verdicts and the summary-section statements (§6).
- **Evidence labels:**
  - `fresh` — re-run/re-derived for this review (the WS-B static gates, static artifact inspection, the live `gh` CI check).
  - `recorded` — a drill-time artifact whose landing commit is **reachability-proven**: `git log --all --grep '<task-id>'` finds the implementation commit, and `git merge-base --is-ancestor <sha> HEAD` proves it is contained in `main`. A recorded live claim is accepted ONLY with this proof and is labelled **drill-time** — a past green run is not a current-state claim.
  - `not run` — with a reason (applies to the fresh IT-tier re-run, out of confirmed scope per D1=1).
- **Reachability proofs:** 45/45 task ids resolve to a commit that is an ancestor of HEAD (Appendix A). No recorded green exists only on an unmerged branch.
- **Counts come only from machine output** (JUnit XML, gate exit codes, `gh`), never from devlog self-reports. The fresh unit-test counts are the WS-B JUnit-XML sums (Appendix B); the recorded integrationTest numbers are a separate drill-time record (row 11).
- **Citations are real.** Every path/line cited below was re-derived against the tree for this review (WS-A recon + WS-B gates + the author's spot re-derivations). A citation that did not reproduce is reported in Appendix C, never silently dropped.

A Mermaid diagram of the verdict derivation is given in §6 (flowchart, per `docs/AGENTS.md`).

---

## 3. Matrix walk — §20 final-readiness matrix

Row text is verbatim from `AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2883-2895` ("Как доказать готовность" column). Each claim item carries the command/evidence, the evidence label, and the artifact path (with line where feasible). Recorded items cite their reachability proof (task-id → commit → ancestor verdict; full table in Appendix A).

### Row 1 — Java/Spring (plan:2883)

> Java 25 toolchain, стабильные Spring Boot 4.1.x и Spring AI 2.0.x, воспроизводимый Gradle build

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| Java 25 toolchain | static inspection | `fresh` | `build.gradle.kts:44-45` |
| Spring Boot 4.1.x stable | version pin + BOM | `fresh` | `gradle/libs.versions.toml:15` (`spring-boot = "4.1.3"`), BOM `:43` |
| Spring AI 2.0.x stable | version pin + BOM | `fresh` | `gradle/libs.versions.toml:16` (`spring-ai = "2.0.1"`), BOM `:51` |
| Reproducible Gradle build | `./gradlew :apps:agentflow-app:check --rerun-tasks` → exit 0, `BUILD SUCCESSFUL in 1m 59s`, `8 actionable tasks: 8 executed` (no cache hits) | `fresh` | WS-B log `s16-18-ws-b-check.log` (Appendix B) |

**Verdict: PASS.** All four claim items are pinned in the tree and the full gate re-ran clean from scratch.

### Row 2 — System design (plan:2884)

> C4/context diagram, ADR, module boundaries, state machine, API/event contracts

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| C4/context diagram | artifact exists; diagram refresh landed | `fresh` + `recorded` (S16-11 → `0d300f7` ANCESTOR-YES) | `docs/architecture/system-context.md`; devlog `docs/devlog/sprint-16-e2e-documentation-release-candidate.md:204` |
| ADR set | 35 ADR files incl. accepted 033/034/035; set closed | `fresh` + `recorded` (S16-12 → `8d2a9e6` ANCESTOR-YES) | `docs/adr/` (`ADR-033-single-trace-continuity.md`, `ADR-034-event-aggregate-type-vocabulary.md`, `ADR-035-problem-details-compile-edges.md`); devlog `:226` |
| Module boundaries | boundary test ran green in the fresh gate (1 test, 0 failures) | `fresh` | `docs/architecture/module-map.md`; `apps/agentflow-app/src/test/java/com/example/agentflow/ArchitectureBoundaryTest.java` |
| State machine | artifacts exist | `fresh` | `docs/architecture/run-state-machine.md`, `docs/architecture/step-state-machine.md` |
| API/event contracts | OpenAPI + 18 event-schema files + AsyncAPI; contract test ran green (50 tests, 0 failures) | `fresh` + `recorded` (S16-10 → `a3fad29`, S16-29 → `b457c96`, S16-30 → `3d032f4`, all ANCESTOR-YES) | `contracts/openapi/openapi.json`; `contracts/events/json-schema/` (envelope + 8 event payload schemas + 8 examples); `contracts/asyncapi/asyncapi.json`; `apps/agentflow-app/src/test/java/com/example/agentflow/eventcontract/EventContractTest.java` (javadoc `:42-55` covers the 8 declared events) |

**Verdict: PASS.** Every design artifact exists and the contract/boundary tests executed green in the fresh gate.

### Row 3 — Durable execution (plan:2885)

> kill/restart worker, stale lease fencing, retry, cancel, checkpoints, duplicate-event tests

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| kill/restart worker | scripts exist and parse (`bash -n` green, Appendix B); recorded live green | `fresh` (scripts) + `recorded` (S16-04 → `7794735` ANCESTOR-YES, drill-time 2026-12-22/23) | `scripts/e2e-recovery.sh`, `scripts/recovery-restart.sh`, `scripts/recovery-failover.sh`; devlog `:686` |
| stale lease fencing | IT classes exist; invariant 5 (`lease_epoch`) | `recorded` (IT tier out of confirmed scope per D1=1; fresh re-run `not run`) | `RunLeaseClaimIT`, `RunLeaseHeartbeatIT`, `WorkflowTransitionConcurrencyIT`; `docs/architecture/durable-execution.md` |
| retry | IT class exists; re-drive for elapsed RETRY_WAIT backoff landed | `recorded` (IT) + `recorded` (S16-20 → `ee92546` ANCESTOR-YES) | `WorkflowWorkerRetryRedriveIT`; devlog `:647` |
| cancel | IT class exists | `recorded` (IT tier out of scope per D1=1) | `WorkflowCancelEndToEndIT` |
| checkpoints | IT class exists | `recorded` (IT tier out of scope per D1=1) | `CheckpointLargePayloadIT`; `docs/architecture/durable-execution.md` |
| duplicate-event tests | IT classes exist; dedup unit test ran green (6 tests, 0 failures) | `recorded` (IT) + `fresh` (unit) | `DuplicateAndReorderedEventsIT`, `InboxDedupConcurrencyIT`; `InboxDedupServiceTest` (WS-B XML) |

**Verdict: PASS.** Every mechanism has a landed test/script; the live E2E green is reachability-proven. The IT-tier items are recorded drill-time evidence (the fresh IT re-run is `not run`, out of confirmed scope per D1=1 — see the scope note under row 11). Delivery is **at-least-once with idempotent dedup**, never exactly-once (invariant 3).

### Row 4 — Event-driven (plan:2886)

> transactional outbox, inbox deduplication, versioned events, Kafka lag dashboard

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| transactional outbox | outbox ITs exist; design ADR | `recorded` (IT tier out of scope per D1=1) + `fresh` (ADR/code) | `OutboxPublisherConcurrencyIT`, `OutboxCommitToPublishLatencyIT`, `OutboxPublisherBenchmarkIT`; `docs/adr/ADR-004-transactional-outbox.md` |
| inbox deduplication | dedup unit test ran green (6 tests); IT class exists | `fresh` (unit) + `recorded` (IT) | `InboxDedupService`, `InboxDedupServiceTest`, `InboxDedupConcurrencyIT` |
| versioned events | 8 v1 event schemas + envelope formalized | `fresh` + `recorded` (S16-30 → `3d032f4` ANCESTOR-YES) | `contracts/events/json-schema/`; devlog `:400` |
| Kafka lag dashboard | lag alert rule + dashboards exist as provisioned code | `fresh` (as code) | alert rule `agentflow-kafka-lag` at `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml:313-374` (uid `:314`, expr `agentflow_messaging_consumer_lag_count` `:326`); dashboards `infra/observability/grafana/dashboards/agentflow-kafka-cluster.json`, `agentflow-workflow-kafka.json` |

**Verdict: PASS**, with one honest caveat: the **live firing** of the lag alert rule is explicitly `unverified` (`docs/runbooks/kafka-lag.md:80-81` — never observed firing; the drain path is covered by `ReliabilityScenarioIT` and the S15-49/S15-50 Kafka drills, which measured lag drain, but never by this rule firing). This is accepted gap **G-5** (non-blocking). The dashboard/rule/metric artifacts themselves are present and provisioned.

### Row 5 — Data engineering (plan:2887)

> PostgreSQL migrations, repositories/transactions, indexes, pgvector/FTS, object storage, ingestion pipeline

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| PostgreSQL migrations | 35 .sql migration files; forward-only Flyway | `fresh` (files) + `recorded` (IT) | `apps/agentflow-app/src/main/resources/migrations/` (35 .sql + the README); `docs/adr/ADR-009-single-persistence-spring-data-jdbc.md`; `MigrationsTest`, `MigrationsStartupTest` |
| repositories/transactions | Spring Data JDBC + explicit tenant-filtered SQL | `recorded` (IT) + `fresh` (code) | per-module `persistence` packages; `RunServiceAtomicIT`, `DocumentRepositoryIT` |
| indexes | tenant-query index migration exists | `fresh` | `V3_3_3__index_tenant_queries.sql` + tenant indexes across migrations |
| pgvector/FTS | pgvector + FTS migrations exist; retrieval commits landed | `fresh` (code/migrations) + `recorded` (S10-14 → `1887e10`, S10-15 → `474f322`, S10-16 → `74290d8`, all ANCESTOR-YES) | `V3_3_20__enable_pgvector.sql`, `V3_3_21__add_document_chunks_full_text_search.sql`; `RetrievalServiceIT`, `DocumentChunkRepositoryIT` |
| object storage | storage module + Garage adapter; outage IT exists | `recorded` (IT) + `fresh` (module/doc) | `storage` module; `GarageDocumentStorageOutageIT`; `docs/architecture/object-storage.md` |
| ingestion pipeline | ingestion module + indexing IT + pipeline doc | `recorded` (IT) + `fresh` (existence) | `ingestion` module; `IngestionIndexingIT`; `docs/rag/pipeline.md` |

**Verdict: PASS.** Migrations/code/docs are present; the persistence and retrieval tiers are recorded (reachability-proven) with the IT re-run out of confirmed scope.

### Row 6 — Database operations (plan:2888)

> CloudNativePG Operator, PostgreSQL Cluster, PVC/StorageClass, internal Services/TLS, migration Job, backup/WAL/PITR, recovery/upgrade runbooks

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| CloudNativePG Operator | gate script + CI job exist | `fresh` (script/CI) + `recorded` (S15 gate runs) | `scripts/check-cnpg-operator.sh`; CI job `cnpg-operator-gate` (`.github/workflows/security.yml:280`) |
| PostgreSQL Cluster / PVC / StorageClass / internal Services/TLS | gate scripts + infra manifests; bootstrap drill landed | `recorded` (drill-time S15; S15-29 → `4a3de6a` ANCESTOR-YES) + `fresh` (gates) | `scripts/check-cnpg-bootstrap.sh`, `scripts/check-cnpg-network-policy.sh`; `infra/` manifests; sprint-15 devlog `:1942` |
| migration Job | gate script + CI job; Helm-4 fix landed | `recorded` + `fresh` (S15-31 → `d1a5a09` ANCESTOR-YES) | `scripts/check-cnpg-migration.sh`; CI job `cnpg-migration-gate` (`security.yml:328`) |
| backup/WAL/PITR | restore script + PITR drill record | `recorded` (drill-time; S15-32 → `cc3550b` ANCESTOR-YES) | `scripts/recovery-restore.sh`; sprint-15 devlog `:1785` |
| recovery/upgrade runbooks | runbooks exist | `fresh` (docs) + `recorded` drills | `docs/runbooks/postgresql-upgrade.md` (the single `unverified` hit at `:272` is a hyphenated prose line-wrap, **not** a step marking), `docs/runbooks/deployment.md` (Rollback section `:170-179`) |

**Verdict: PASS**, with a staleness note: the cluster/backup/PITR drills are **S15-era** (older than the S16 landings) and are labelled drill-time; the gate scripts, CI jobs, infra manifests and runbooks are fresh in the tree. The drills are reachability-proven.

### Row 7 — Kafka Operations (plan:2889)

> Strimzi Operator, KRaft controller/broker topology, KafkaNodePool, persistent broker storage, internal TLS/SASL listeners, KafkaTopic/KafkaUser/ACL, Prometheus/exporter, GitOps, failover/recovery/upgrade runbooks

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| Strimzi Operator | gate script + CI job | `fresh` + `recorded` (S15) | `scripts/check-strimzi-operator.sh`; CI job `strimzi-operator-gate` (`security.yml:380`) |
| KRaft topology / KafkaNodePool / broker storage / TLS-SASL / topics / users / ACL / monitoring | 11 `check-kafka-*.sh` gates + CI jobs | `fresh` (scripts/CI) + `recorded` (S15 drills) | `scripts/check-kafka-*.sh` (cluster, node-pools, storage, auth, topics, users, monitoring, gitops, network-policy, durability, smoke); CI job e.g. `kafka-node-pools-gate` (`security.yml:411`) |
| KafkaUser/ACL least-privilege | 5 identity CRs + README; ACL trim landed | `fresh` + `recorded` (S16-28 → `b2657c5` ANCESTOR-YES) | `infra/kafka/users/` (agentflow-api / ingestion-worker / operations / smoke / workflow-worker); devlog `:436` |
| Prometheus/exporter | Prometheus config + disk-pressure source landed | `fresh` + `recorded` (S15-55 → `2f95bce` ANCESTOR-YES) | `infra/observability/prometheus/` |
| GitOps | Argo-CD manifests + CI gate exist as code | `fresh` (as code) | `infra/argocd/` (agentflow-local.yaml, agentflow-project.yaml, kafka-cluster-app.yaml, kafka-cluster-project.yaml, kafka-operator-app.yaml, …); CI job `argocd-gitops-gate` (`security.yml:254`) |
| failover/recovery/upgrade runbooks | failover script + failure/recovery drills + corrected docs | `recorded` (drill-time S15; S15-49 → `9e67f62`, S15-50 → `5adac0e`, S16-26 → `929360e`, all ANCESTOR-YES) + `fresh` (docs/scripts) | `scripts/recovery-failover.sh`; `docs/architecture/kafka-kubernetes.md`, `docs/architecture/kafka-topics.md`; sprint-15 devlog `:2868`, `:2836` |

**Verdict: PASS**, with two caveats: (1) the **live Argo-CD sync path was never exercised** (`docs/runbooks/deployment.md:260` — `unverified`; an S16-08 registered follow-up) — context for gap **G-4**, not a gap of this task; (2) the failover/recovery drills are **S15-era** (drill-time, reachability-proven). The GitOps *manifests and CI gate* are present; only the live sync pass is un-exercised.

### Row 8 — AI (plan:2890)

> structured planning, tool allowlist, RAG citations, evaluation dataset, budget cap

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| structured planning | planner service + prompt catalogue + prompt files + tests; eval baseline landed | `fresh` (existence) + `recorded` (S09-14 → `34afec6` ANCESTOR-YES, eval baseline) | `ai` module: `PlannerService.java`, `ai/prompt/PromptCatalogue.java`; `src/main/resources/ai/planner.txt`, `evaluator.txt`; `PlannerServiceTest`, `LlmPlanStepHandlerTest`, `LlmEvaluateStepHandlerTest`, `ResilientChatModelTest`, `OpenAiChatModelAdapterTest` |
| tool allowlist | typed registry + deny-by-default; registry tests ran green | `fresh` (existence; gate execution in WS-B) | `toolexecution` module: `ToolRegistry.java`, `ToolPolicyDenialException.java`, `mcp/McpAllowlist.java`; `ToolRegistryTest`, `ToolRegistryStartupTest` (WS-B XML) |
| RAG citations | citation/grounding tests exist and ran green | `fresh` (existence) + `recorded` (ITs) | `knowledgebase` module: `CitationBuilderTest`, `CitationDtoTest`, `GroundedAnswerTest`, `GroundingPolicyTest`, `RetrievalContextStepHandlerTest`; `docs/rag/pipeline.md`; S10-14/15/16 retrieval commits ANCESTOR-YES |
| evaluation dataset | curated corpus + red-team cases + eval runner | `fresh` (existence) | `docs/evaluation/rag/corpus.md` + README; `ai/evaluation/redteam/RedTeamCase.java`, `RedTeamInjection.java`; `PlannerEvalRunnerTest` (WS-B XML) |
| budget cap | budget/quota ITs + unit tests + cost doc | `recorded` (IT) + `fresh` (unit/doc existence) | `usage` module: `BudgetServiceIT`, `QuotaServiceIT`, `QuotaRedisDependencyIT`; `BudgetServiceTest`, `QuotaServiceTest`, `ModelBudgetTest` (WS-B XML); `docs/usage-and-costs.md` |

**Verdict: PASS.** The AI planner is an untrusted planner gated server-side (invariant 7); allowlist, citations, eval corpus and budget controls all have landed artifacts and tests.

### Row 9 — Security (plan:2891)

> OIDC, tenant isolation, authorization tests, prompt-injection tests, SSRF defense, secret scan

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| OIDC | realm-contract / decoder / outage-rotation tests exist; realm JSONs byte-identity gate-verified | `recorded` (IT) + `fresh` (existence) | `KeycloakRealmContractTest`, `RealJwtDecoderTest`, `KeycloakOutageRotationTest` (integrationTest); realm JSONs in compose + helm (S16-08 devlog `:143`); `docs/security/authentication-authorization.md` |
| tenant isolation | E2E script + recorded live green; unit tests ran green | `recorded` (live run; S16-05 → `6381351` main, merge `53416e2`, follow-up `235d5f4`, all ANCESTOR-YES) + `fresh` (script/tests) | `scripts/e2e-tenant-isolation.sh`; `TenantContextResolverTest` (12 tests), `AccessMatrixTest` (13 tests) (WS-B XML); cross-tenant coverage in `DocumentServiceTest`, `IngestionServiceTest`; devlog `:41` |
| authorization tests | security config + access-matrix tests ran green | `fresh` (existence) | `ProductionProfileSecurityTest.java` (3 tests), `AccessMatrixTest` (13 tests), `SecurityConfiguration` AccessMatrix (WS-B XML) |
| prompt-injection tests | red-team + double-policy-gate tests ran green | `fresh` (existence) + `recorded` (red-team eval runs) | `ai/evaluation/redteam/RedTeamInjection.java`, `RedTeamCase.java`; `DoublePolicyGateTest`, `LlmEvaluateStepHandlerTest`, `LlmPlanStepHandlerTest` (untrusted-content handling per invariant 7) |
| SSRF defense | outbound-destination policy + tests ran green | `fresh` (existence) | `toolexecution/mcp/OutboundDestinationPolicy.java` + `OutboundDestinationPolicyTest.java` (Host/Protocol/ValueContract cases, WS-B XML) |
| secret scan | gitleaks job + dev-bypass gate; gate re-ran green; audit verdict MET | `fresh` (CI config + WS-B gate) + `fresh` (live `gh` check) | `.github/workflows/security.yml` — `secret-scan` job `:122-138` (gitleaks, "Fails on any leak… Never waived"), `helm-secret-gate` `:140`; `scripts/check-dev-bypasses.sh` + `dev-bypass-gate` job `:744`; `SecretRedactorTest`; `docs/security/dev-bypass-audit.md` (S16-09 → `d6fb4e1` ANCESTOR-YES; verdict MET + the CI gate); devlog `:151` |

**Verdict: PASS**, with one registered nuance: `GET /api/v1/documents/{documentId}` (`DocumentStatusController`) has **no AccessMatrix rule** and falls through to `anyRequest().authenticated()` — still fully authenticated + tenant-scoped at the repository layer, **not a bypass**; a matrix-coverage nuance registered as **S16-32** (accepted gap G-3a, §5). Correction (S16-32, 2026-12-23): the rule already existed since S16-02 (AccessMatrix.java:106); premise was false — see devlog S16-32. Tenant isolation is enforced from the verified SecurityContext / stored run re-checked against PostgreSQL, never from body/query/header (invariant 1).

### Row 10 — Observability (plan:2892)

> traces across API/Kafka/worker/model calls; metrics, logs, dashboards, alert rules as code

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| traces across API/Kafka/worker/model calls | tracing walkthrough + single-trace continuity landed; trace ITs exist | `recorded` (live green runs 2026-12-22/23; S16-06 → `a3f22d0`, S16-21 → `f68a79c`, both ANCESTOR-YES) + `fresh` (scripts/tests) | `scripts/e2e-trace.sh`; `docs/observability/tracing-walkthrough.md`; ADR-033; `WorkflowWorkerTraceContinuityIT`, `KafkaTraceContextIT`; devlog `:75`, `:594` |
| metrics | telemetry catalogue + metrics/standards docs | `fresh` (existence) | `TelemetryCatalogue.java`; `docs/observability/metrics.md`, `docs/observability/standards.md` |
| logs | JSON logging + MDC whitelist + failure-path identifiers | `fresh` (existence) + `recorded` (S16-25 → `c07c87c` ANCESTOR-YES) | `docs/observability/standards.md` (§Logs, MDC whitelist); devlog `:477` |
| dashboards | 6 JSON dashboards + provisioning | `fresh` (as code) | `infra/observability/grafana/dashboards/` (ai-rag-cost, api-jvm-db, kafka-cluster, overview, postgresql, workflow-kafka) + provisioning YAMLs |
| alert rules as code | alert-rule YAMLs + span-suppression/persistence decisions landed | `fresh` (as code) + `recorded` (S16-23 → `416882e`, S16-22 → `c11f932` + `8603711`, all ANCESTOR-YES) | `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`, `kafka-alerts.yaml`; devlog `:523`, `:599` |

**Verdict: PASS**, with one honest caveat: the **live firing of 4 alert families is unverified** (runbook markings — e.g. `docs/runbooks/provider-failures.md:94`, `docs/runbooks/kafka-lag.md:80-81`). This is accepted gap **G-5** (non-blocking). The rules exist as code and are provisioned from Git (no manual dashboard edits); the unverified part is only the live firing observation. Metrics carry no high-cardinality identifiers (invariant 9).

### Row 11 — Testing (plan:2893)

> unit, module, Testcontainers integration, contract, E2E, fault injection, k6 baseline

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| unit + module tests | fresh JUnit XML: **296 files, tests=2486, skipped=0, failures=0, errors=0**, zero zero-test classes; architecture boundary test green | `fresh` | WS-B XML parse of `apps/agentflow-app/build/test-results/test/TEST-*.xml` (Appendix B); `ArchitectureBoundaryTest` |
| Testcontainers integration | 66 integrationTest files (57 *IT.java + 9 helpers); recorded live run (drill-time) | `recorded` (drill-time; S16-15 → `1fc43b1` ANCESTOR-YES) + fresh re-run `not run` (out of confirmed scope per D1=1) | `src/integrationTest/` (66 files); devlog `:316` — "IntegrationTest (#28): IT_EXIT=0 … 64 test-class files, 339 tests, 0 failures, 0 errors, 0 skipped" (12m44s) |
| contract tests | contract test ran green (50 tests); OpenAPI/AsyncAPI schemas | `fresh` (existence) | `EventContractTest.java` (8 declared events, javadoc `:42-55`); `OpenApiContractTest`, `OpenApiCompatibilityTest` (WS-B XML); schemas (row 2) |
| E2E | five E2E scripts parse clean; recorded live greens | `fresh` (scripts; `bash -n` 51/51) + `recorded` (all reachability-proven) | `scripts/e2e-approval.sh`, `e2e-happy-path.sh`, `e2e-recovery.sh`, `e2e-tenant-isolation.sh`, `e2e-trace.sh`; S16-02 → `6b0568d`, S16-03 → `0467128`, S16-04 → `7794735`, S16-05 → `6381351`, S16-06 → `a3f22d0` (all ANCESTOR-YES); clean-room chains S16-07 → `fbc9eae` (compose), S16-08 → `cb67779` (k8s); `clean-room-compose.sh`, `clean-room-k8s.sh` |
| fault injection | crash-recovery / reliability / broker-restart / postgres-outage ITs exist | `recorded` (IT tier out of scope per D1=1) + `fresh` (classes exist) | `WorkflowWorkerCrashRecoveryIT`, `ReliabilityScenarioIT`, `BrokerRestartPublisherCrashIT`, `PostgresOutageUnknownCommitIT`; S15-49 broker failure drill (ANCESTOR-YES) |
| k6 baseline | final benchmark/SLO report + k6 script + results | `recorded` (fresh confirmation runs 2026-12-22; S16-14 → `2c4b875` ANCESTOR-YES) | `docs/load-tests/final-report.md`; `docs/load-tests/create-run-status.k6.js` + `results/`; S14 reports (s14-13…s14-18); devlog `:285` |

**Verdict: PASS**, with two explicit scope notes:
1. **IT tier — fresh re-run `not run` (out of confirmed scope per D1=1).** The Docker daemon was down at plan-analysis time; it is up at execution (probe `server=29.10.2` — premise shift recorded by the orchestrator), but the confirmed D1=1 decision was priced with the daemon-down premise and the IT tier stays out of confirmed scope. The recorded IT evidence (drill-time, 339 tests, reachability-proven) is accepted in its place. **No fresh IT run happened; none is claimed.**
2. **E2E honest limit.** The k8s clean-room leg's retries ran with `--reuse-cluster` (devlog `:318` — recorded honestly); the **compose** leg is the strict wipe-first one. The E2E wording here must not be read as a claim that the k8s leg was a strict clean-room run.

### Row 12 — Delivery (plan:2894)

> CI pipeline, SBOM, image scan, Helm manifests, Kubernetes deployment and rollback

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| CI pipeline | the repo's only workflow; live `gh` check — latest 10 runs all `completed`/`success` | `fresh` (live `gh` check) | `.github/workflows/security.yml` (814 lines; jobs incl. secret-scan `:122`, helm gates `:140-254`, argocd-gitops-gate `:254`, cnpg gates `:280-360`, strimzi `:380`, kafka gates `:411+`, dev-bypass-gate `:744`); latest on `main`: run `51297989698`, push, "Merge pull request #375 …", 2026-12-23T09:28:09Z, success |
| SBOM | CycloneDX SBOMs (fs + image) recorded | `fresh` (existence) | `release/v0.9.4-rc.1/sbom-fs.cdx.json`, `release/v0.9.4-rc.1/sbom-image.cdx.json` (trivy 0.76.2 per S16-16 devlog `:364`) |
| image scan | OCI image scan (Trivy + gitleaks) with a blocking severity policy | `fresh` (CI config) + `fresh` (live) | `security.yml` header `:2`; trivy job in the workflow |
| Helm manifests | 4 charts + 8 helm gate scripts | `fresh` (existence) | `infra/helm/` (agentflow, garage, keycloak, redis + README); 8 `check-helm-*.sh` gates (garage, ingress, kafka, keycloak, network-policies, redis, secrets, service-accounts) |
| Kubernetes deployment and rollback | recorded clean-room K8s + rollout/rollback + smoke drills; rollback runbook; RC tag reachable | `recorded` (drill-time; S16-08 → `cb67779`, S15-15 → `602f179`, S15-17 → `1bfc13d`, S15-18 → `dd8f76e`, all ANCESTOR-YES) + `fresh` (tag/records/runbook) | `docs/runbooks/deployment.md` Rollback section `:170-179` (`helm rollback` path); tag `v0.9.4-rc.1` @ `0a09df7` ancestor-verified; `release/v0.9.4-rc.1/manifest.json` |

**Verdict: PASS**, with three caveats: (1) the Helm **default render carries `image.tag: "local"`** against its "pinned at the release tag / digest" comment (`infra/helm/agentflow/values.yaml:26-30`, tag at `:30`) — deployment hygiene, registered as **S16-33** (accepted gap G-3b) — Correction (S16-33, 2026-12-24): resolved via D1=1 — the values.yaml comment and the two doc surfaces now describe the local-dev default tag and deploy-time pinning; the tag value and the rendered output are unchanged — see devlog S16-33; (2) the **live Argo-CD sync path is unverified** (`docs/runbooks/deployment.md:260`) — context for **G-4**; (3) **no registry push + single-arch build host** (`docs/deployment/release.md:114-122`) — accepted gap **G-6**. External CI is GREEN and live-verified.

### Row 13 — Documentation (plan:2895)

> README quickstart, API docs, ADR, threat model, runbooks, benchmark report

| Claim item | Command / evidence | Label | Artifact |
|---|---|---|---|
| README quickstart | README structure present; recorded FULL LIVE CYCLE exercising every command | `recorded` (live cycle; S16-15 → `1fc43b1` ANCESTOR-YES, devlog `:316`) + `fresh` (README structure) | `README.md` (Stack `:25`, Diagrams `:47`, Prerequisites `:75`, Build `:109`, Setup `:141`, Demo `:256`, Tests `:339`, API `:357`, Observability `:366`, Troubleshooting `:390`); devlog `:304` |
| API docs | OpenAPI + API-conventions doc | `fresh` (existence) | `contracts/openapi/`; `docs/architecture/api-conventions.md`; README API section |
| ADR | 35 ADR files; set closed | `fresh` | `docs/adr/` |
| threat model | threat-model docs exist | `fresh` (existence) | `docs/threat-model/` (`agent-execution.md` + `README.md`) |
| runbooks | `docs/runbooks/` holds **26** Markdown files; S16-13 verified the six critical procedures; `unverified` markings: **18 lines across 10 files** | `fresh` (docs exist) + `recorded` (S16-13 verification pass → `086cfd3` ANCESTOR-YES) | `docs/runbooks/`; devlog `:254`; markings composition: 13 step-markings + 5 convention/prose lines (Appendix C, D-1) |
| benchmark report | final benchmark/SLO report | `fresh` (existence) | `docs/load-tests/final-report.md` (S16-14) |

**Verdict: PASS**, with two cross-references: the **18 `unverified` runbook markings** are accepted gap **G-5** (S16-13 marked every never-exercised live step explicitly and honestly — that IS the acceptance); and the **documentation-verification gate (S16-19) is unlanded** — accepted gap **G-1**, the driver of the overall CONDITIONAL verdict.

---

## 4. Summary sections

### 4.1 Итоговый критерий (plan:2897)

> за 16 недель должен получиться небольшой, но связный production-like backend, в котором можно показать не только happy path, но и доказать тестами, что повторные Kafka-события, отказ worker'а, недоступность provider и tenant boundary обрабатываются предсказуемо.

Four proof items, all with landed evidence:

| Proof item | Evidence | Label |
|---|---|---|
| repeated Kafka events | `DuplicateAndReorderedEventsIT` + `InboxDedupConcurrencyIT` + outbox/inbox design (ADR-004); at-least-once honesty per invariant 3 | `recorded` (IT) |
| worker failure | `WorkflowWorkerCrashRecoveryIT` + `scripts/e2e-recovery.sh` recorded live green S16-04 (`7794735` ANCESTOR-YES) + S16-20 re-drive (`ee92546`) | `recorded` (live, reachability proven) |
| provider unavailability | `ResilientChatModelTest` + `PlannerServiceTest` + `ProviderFailureReason` (error taxonomy, retry only transient — invariant 12); `docs/runbooks/provider-failures.md` exists | `fresh` (code/tests) + `recorded`; **caveat:** the provider-failures alert firing is unverified (`:94`) → G-5 |
| tenant boundary | `scripts/e2e-tenant-isolation.sh` recorded live green S16-05 (`6381351` ANCESTOR-YES) + `AccessMatrixTest` + `ProductionProfileSecurityTest` + cross-tenant ITs | `recorded` (live, reachability proven) |

**Verdict: PASS (criterion evidenced).** All four "prove-by-tests" items have landed tests; the unit layer re-ran fresh (2486 tests), the IT/E2E layer is recorded drill-time with reachability proofs (D1=1).

### 4.2 Sprint-16 release gate (plan:2742)

> другой разработчик запускает проект с чистого состояния, воспроизводит сценарий, проверяет security/recovery и видит end-to-end trace.

- **Clean-state reproduction:** `clean-room-compose.sh` + `clean-room-k8s.sh` + the five `e2e-*.sh` + README quickstart (S16-15 full live cycle, devlog `:316`).
- **Security:** S16-05 E2E + S16-09 audit (verdict MET + CI gate).
- **Recovery:** S16-04 E2E + S16-20.
- **End-to-end trace:** `e2e-trace.sh` + S16-06 + S16-21.

All recorded greens are 2026-12-22/23 landings and all are reachability-proven (Appendix A). **Honest-limit context:** the k8s clean-room leg's retries ran `--reuse-cluster` (devlog `:318` — recorded honestly); the compose leg is the strict wipe-first one.

**Verdict: PASS (met per recorded evidence)**, subject to the honest limit above and to the promotion precondition in §6 (a fresh live cycle is the precondition for a current-state live claim).

### 4.3 Gate G16 (plan:2765)

> G16 — release | clean-room E2E и evidence | blocking: основной сценарий невоспроизводим

S16-07 compose clean-room (recorded green, `fbc9eae`) + S16-08 k8s clean-room (recorded green round-6, `cb67779`) + the run/report/docs sets. The **blocking condition (main scenario not reproducible) is NOT triggered** — the scripts are in the tree and the recorded greens are reachable.

**Verdict: PASS (blocking condition not triggered)**, with the promotion-precondition note: a fresh live re-cycle is the promotion precondition per `docs/deployment/release.md:26-27` (out of this task's scope).

---

## 5. Accepted gaps

Shape per the parent-owned contract (plan:127): id, matrix row, what is missing, why accepted, follow-up task id (or an explicit "no follow-up needed" rationale), blocking?. Registration ids S16-32/S16-33/S16-34 are the orchestrator-registered plan follow-up tasks for the S16-09 deferred candidates (D3=1), placed after S16-31 and before the release gate.

| id | matrix row | what is missing | why accepted | follow-up task id | blocking? |
|---|---|---|---|---|---|
| **G-1** | 13 (Documentation) + release gate | S16-19 (documentation-verification gate, plan:2662-2665) is unlanded — no `## S16-19` devlog section exists | D2=1: a sibling task that lands separately; the manual verification bar (link resolver, anchor derivation, placement greps) holds until the CI gate lands; non-blocking for S16-18 | **S16-19** itself — Closed (S16-19, 2026-12-24): the gate landed (`scripts/check-docs.sh` + `scripts/check-links.py`, the `docs-gate` CI job, `docs/documentation-checklist.md`) — see devlog S16-19 | **NO** (non-blocking per D2=1 — but it is the driver of the overall CONDITIONAL verdict, §6) |
| **G-2** | 9 (Security) / context | `agentflow-mcp-lab` serves `/mcp` without authentication by design | ADR-019 isolated demo: read-only fixture tool (`ticket_lookup`), zero credentials, absent from every Helm/infra surface (`git ls-files infra/helm \| grep -iE "mcp\|lab"` = zero hits); not part of the prod-like deployment. Limitation: if ever deployed beyond local/demo surfaces it must carry authentication or an explicit limitation note | no follow-up task — known limitation by design (carried into accepted gaps per D3=1); the conditional requirement is recorded here | NO |
| **G-3a** | 9 (Security) | `GET /api/v1/documents/{documentId}` (`DocumentStatusController.java:39-40,73`) has no AccessMatrix rule — falls through to `anyRequest().authenticated()` (`SecurityConfiguration.java:329`) | still fully authenticated + tenant-scoped at the repository layer — **not a bypass**; a matrix-coverage nuance (audit `docs/security/dev-bypass-audit.md:326-332`) | **S16-32** — add the endpoint to the AccessMatrix — Correction (S16-32, 2026-12-23): the rule already existed since S16-02 (AccessMatrix.java:106); premise was false — see devlog S16-32. | NO |
| **G-3b** | 12 (Delivery) | Helm default render carries `image.tag: "local"` against its "pinned at the release tag / digest" comment (`infra/helm/agentflow/values.yaml:26-30`, tag at `:30`) | deployment hygiene, **not a security bypass**; the local render fixture is `values-local.yaml`; the comment already states "Never floats on `latest`" (audit `:333-337`) | **S16-33** — pin the default tag at release time — Correction (S16-33, 2026-12-24): resolved via D1=1 — the values.yaml comment and the two doc surfaces now describe the local-dev default tag and deploy-time pinning; the tag value and the rendered output are unchanged — see devlog S16-33. | NO |
| **G-3c** | 9 / gate tooling | `scripts/check-dev-bypasses.sh` rules 1/2/4 never assert a non-empty checked-file scope (a broken pathspec could silently zero a rule while the explicit-path self-test passes) | today's mitigation: every run prints the per-rule file counts (WS-B fresh run: files=1103/549/1/5) and rule 3 dies on a missing compose file (audit `:338-345`) | **S16-34** — assert a non-empty scope per rule (or a minimum expected count) — Correction (S16-34, 2026-12-24): resolved via D1=1 — rules 1, 2 and 4 now assert a non-empty scope (a zero-file enumeration fails the gate with exit 1); the self-test plants one empty-pathspec probe per rule and the audit citations were re-pointed in the same change — see devlog S16-34. | NO |
| **G-4** | 7 (Kafka ops) / 12 (Delivery) — context | S16-08 registered limitations: the live Argo-CD pass, the in-cluster embedding provider, the GitOps pin bumps | **context only** per the audit's own classification (`docs/security/dev-bypass-audit.md:365-367` — "Context only (named, never absorbed, never re-registered)"); they stay registered at S16-08 (devlog `:144-148`), not accepted gaps of this task | no new follow-up — stays registered at S16-08 | NO (context, not a gap of this task) |
| **G-5** | 4 / 10 / 13 (runbook markings) | 18 `unverified` lines across 10 runbook files (13 step-markings + 5 convention/prose lines) — never-exercised live steps (alert firing, Argo-CD sync, DLQ-API drill, migration-failure drill, forced re-claim SQL) | S16-13 marked every never-exercised live step explicitly and honestly — that IS the acceptance; non-blocking | a future drill task could close the alert-firing + Argo-CD + DLQ-API-drill markings; **no plan id exists today** | NO |
| **G-6** | 12 (Delivery) | no registry push (image identity is the local config digest; no registry manifest digest) + single-arch build host (no multi-arch manifest) + trivy vuln-DB cache dependency | honest limits recorded at S16-16 (`docs/deployment/release.md:114-122`); "GHCR publish is a registered follow-up, not this task's scope" | the GHCR-publish mention at devlog `:372` — **no plan id yet** (root-plan id registration is a separate user-commanded act) | NO |
| **G-7** | n/a (context) | nothing — a supporting statement, not a gap | `docs/roadmap-v2.md` exists (S16-17 → `037e2f6` ANCESTOR-YES); purpose `:6` "so it never blocks the MVP and never re-enters scope silently"; every entry carries a P0-impact statement. This **supports** the overall verdict (optional work does not block the P0 MVP) | n/a (context) | NO (context) |

**Context note (not a gap):** the IT tier is out of confirmed scope per D1=1 (recorded `not run (daemon down)` per the plan's D1 text; the daemon is up at execution — premise shift recorded — but the IT tier stays out of scope and recorded IT evidence is accepted with reachability proofs).

---

## 6. Overall verdict

### Derivation

```mermaid
flowchart TD
    A["13 matrix rows: all PASS<br/>fresh static gates + recorded live evidence (reachability-proven)"] --> B{"G16 blocking condition —<br/>main scenario not reproducible?"}
    B -->|"No — scripts in tree, greens reachable"| C{"S16-19 landed?<br/>(accepted gap G-1)"}
    C -->|"No — unlanded"| D["Overall: CONDITIONAL"]
    C -->|"Yes (future)"| E{"Fresh live cycle run?<br/>(promotion precondition, derived in section 6)"}
    E -->|"No — recorded greens are drill-time, not current-state"| D
    E -->|"Yes"| F["Overall: READY"]
```

- **No row is `BLOCKED` or `PARTIAL`** — every claim item is backed by fresh evidence or by a reachability-proven recorded run. This rules out **NOT READY**.
- **The summary sections are met per recorded evidence** — the итоговый критерий is evidenced, the Sprint-16 release gate is reproduced per recorded greens, and the G16 blocking condition (main scenario not reproducible) is **not triggered**.
- **But two conditions keep this from READY:**
  1. **G-1 — S16-19 (documentation-verification gate) is unlanded.** Per D2=1 this is a non-blocking accepted gap, but the overall verdict is CONDITIONAL while it is unlanded.
  2. **Recorded-evidence posture for the live rows.** Rows 3/4/6/7/11/12 carry recorded (drill-time) live evidence with reachability proofs, not a fresh live cycle (D1=1). A past green run is not a current-state claim; a fresh live cycle (compose + k8s + E2E) is the **promotion precondition** (this review's derivation from the recorded-evidence posture above; `docs/deployment/release.md:26-27` states the promotion path, not the cycle) and is out of this review's scope.

**Overall verdict: CONDITIONAL.** The repository is ready to be presented as a reviewed release candidate on the evidence above; it is **not** ready for promotion to a final tag until S16-19 lands and a fresh live cycle is run as the promotion precondition.

**Update (2026-12-24, S16-19):** gap G-1 has closed — the documentation-verification gate landed (the `docs-gate` CI job + `scripts/check-docs.sh` + the documentation checklist). The verdict text above stays as derived at review time (point-scoped, per the D-3 convention); the promotion precondition now narrows to the fresh live cycle — still a separate user-commanded step.

### Promotion-path note (promotion is OUT of scope)

Per `docs/deployment/release.md:21-27`: the `-rc.N` suffix marks a pre-release — `v0.9.4-rc.1` is a release candidate of 0.9.4 **until the documentation gate (S16-19) lands** — the readiness review (S16-18) landed 2026-12-23 (CONDITIONAL); an RC tag never claims a reviewed release the sprint has not done. The promotion path: after S16-19 lands (S16-18 landed 2026-12-23 — CONDITIONAL), a final `v0.9.4` tag — or `v0.9.4-rc.2` if changes land in between; promotion is always a NEW tag, never a move of an existing one. **Promotion is a separate user-commanded step and is outside this task's scope.** The fresh-cycle precondition below is this document's own derivation from the recorded-evidence posture (D1=1), not a release.md statement: because the live rows carry recorded (drill-time) evidence, the honest precondition for promotion is a fresh live cycle in addition to S16-19 landing.

---

## 7. Re-verification procedure

How a later task re-proves this matrix (every command below is real and was run for this review):

**Fresh static gates (re-run from the repo root; capture stdout to a log and echo the exit code — never pipe, a pipe hides the exit code):**
```bash
./gradlew :apps:agentflow-app:check --rerun-tasks          # expect exit 0; per-class JUnit XML counts
bash scripts/check-dev-bypasses.sh                          # expect exit 0 (rules 1-4 green)
bash scripts/check-dev-bypasses.sh --self-test              # expect exit 0
for f in scripts/*.sh; do bash -n "$f"; done                # expect 0 failures
```
Unit-test counts come only from the JUnit XML (`apps/agentflow-app/build/test-results/test/TEST-*.xml`), extracted per attribute (`tests`/`skipped`/`failures`/`errors`) — a suite sum can hide a zero-test class, so check each class.

**Reachability proof for every recorded green (Appendix A):**
```bash
git log --all --grep '<task-id>' --oneline        # find the implementation commit(s)
git merge-base --is-ancestor <sha> HEAD && echo ANCESTOR-YES
```

**Live external CI (check live, never recall):**
```bash
gh run list --limit 10        # expect all completed/success; note the newest run on main
```

**Runbook markings (accepted gap G-5):**
```bash
grep -rn 'unverified' docs/runbooks/ | wc -l      # 18 lines
grep -rl 'unverified' docs/runbooks/ | wc -l      # 10 files
```

**RC tag reachability:**
```bash
git rev-list -n1 v0.9.4-rc.1                       # 0a09df7…
git merge-base --is-ancestor v0.9.4-rc.1 HEAD && echo TAG-ANCESTOR-YES
```

**Artifact re-derivation:** every path/line cited in §3-§5 is re-derivable from the tree (`ls`, `sed -n`, `grep`); the WS-A recon helper script (outside the repo) is `C:/Users/andro/AppData/Local/hermes/cache/scratch/s16-18-ws-a-reach.sh`, and all proofs are re-runnable via the two git commands above.

---

## Appendix A — Reachability proofs (45/45 ANCESTOR-YES)

Method: `git log --all --grep '<task-id>'` finds the implementation commit(s); `git merge-base --is-ancestor <sha> HEAD` proves containment. HEAD = `feat/s16-18-release-readiness` @ `662bb1e` (branched from `main` @ `662bb1e`, no commits of its own), so ancestor-vs-HEAD == ancestor-vs-`main`. Executed 2026-12-23 (WS-A recon); the author spot-re-derived a subset (S16-04/05/07/08/14/15/17/20, S15-32/49, S09-14, S10-16) — all ANCESTOR-YES.

| Task | Content commit | Verdict |
|---|---|---|
| S16-01 | `1106447` | ANCESTOR-YES |
| S16-02 | `6b0568d` | ANCESTOR-YES |
| S16-03 | `0467128` | ANCESTOR-YES |
| S16-04 | `7794735` | ANCESTOR-YES |
| S16-05 | `6381351` (main); merge `53416e2`; follow-up `235d5f4` | ANCESTOR-YES (all three) |
| S16-06 | `a3f22d0` | ANCESTOR-YES |
| S16-07 | `fbc9eae` (main); merge `0fee5bf`; gitleaks fix `7071641` | ANCESTOR-YES (all proved) |
| S16-08 | `cb67779` | ANCESTOR-YES |
| S16-09 | `d6fb4e1` | ANCESTOR-YES |
| S16-10 | `a3fad29` | ANCESTOR-YES |
| S16-11 | `0d300f7` | ANCESTOR-YES |
| S16-12 | `8d2a9e6` (content); `21606d2` (plan closeout) | ANCESTOR-YES (both content commits proved) |
| S16-13 | `086cfd3` | ANCESTOR-YES |
| S16-14 | `2c4b875` | ANCESTOR-YES |
| S16-15 | `1fc43b1` | ANCESTOR-YES |
| S16-16 | `b2039fb`; tag commit `0a09df7` | ANCESTOR-YES (both) |
| S16-17 | `037e2f6`; merge `662bb1e` (= HEAD) | ANCESTOR-YES |
| S16-20 | `ee92546` | ANCESTOR-YES |
| S16-21 | `f68a79c` | ANCESTOR-YES |
| S16-22 | `c11f932` (content); `8603711` (record closeout) | ANCESTOR-YES (both proved) |
| S16-23 | `416882e` | ANCESTOR-YES |
| S16-24 | `8db1e1e` | ANCESTOR-YES |
| S16-25 | `c07c87c` | ANCESTOR-YES |
| S16-26 | `929360e` | ANCESTOR-YES |
| S16-27 | `94544b7` | ANCESTOR-YES |
| S16-28 | `b2657c5` | ANCESTOR-YES |
| S16-29 | `b457c96` | ANCESTOR-YES |
| S16-30 | `3d032f4` | ANCESTOR-YES |
| S16-31 | `67f7bbe` | ANCESTOR-YES |
| S15-15 | `602f179` | ANCESTOR-YES |
| S15-17 | `1bfc13d` | ANCESTOR-YES |
| S15-18 | `dd8f76e` | ANCESTOR-YES |
| S15-29 | `4a3de6a` | ANCESTOR-YES |
| S15-31 | `d1a5a09` | ANCESTOR-YES |
| S15-32 | `cc3550b` | ANCESTOR-YES |
| S15-49 | `9e67f62` | ANCESTOR-YES |
| S15-50 | `5adac0e` | ANCESTOR-YES |
| S15-55 | `2f95bce` | ANCESTOR-YES |
| S13-18 | `f125ebe` | ANCESTOR-YES |
| S13-23 | `77e511a` | ANCESTOR-YES |
| S14-18 | `f473b44` | ANCESTOR-YES |
| S09-14 | `34afec6` | ANCESTOR-YES |
| S10-14 | `1887e10` | ANCESTOR-YES |
| S10-15 | `474f322` | ANCESTOR-YES |
| S10-16 | `74290d8` | ANCESTOR-YES |

**Result: 45/45 task ids — commit found AND ancestor of HEAD. No commit exists only on an unmerged branch.**

## Appendix B — Fresh gate results (WS-B, 2026-12-23)

The single Gradle-owning gate child (WS-B) ran these fresh; all writes were scratch files outside the repo.

| Gate | Command | Result |
|---|---|---|
| Full check | `./gradlew :apps:agentflow-app:check --rerun-tasks` | **GREEN** — exit 0, `BUILD SUCCESSFUL in 1m 59s`, `8 actionable tasks: 8 executed` (no cache hits); log `s16-18-ws-b-check.log` |
| Unit suite (JUnit XML) | parse `apps/agentflow-app/build/test-results/test/TEST-*.xml` | **GREEN** — 296 files, tests=2486, skipped=0, failures=0, errors=0, zero zero-test classes; XML newer than every source edit |
| Dev-bypass gate | `bash scripts/check-dev-bypasses.sh` | **GREEN** — exit 0; rules 1-4 green (files=1103/549/1/5, hits=0, allowlisted=0); all 4 planted violations detected |
| Dev-bypass self-test | `bash scripts/check-dev-bypasses.sh --self-test` | **GREEN** — exit 0; planted violations detected per rule + real tree re-asserted |
| Script syntax | `bash -n` over every `scripts/*.sh` | **GREEN** — `TOTAL_FILES=51 FAILURES=0` |
| IT tier (Testcontainers) | — | **NOT RUN** — out of confirmed scope per D1=1 (daemon-up premise shift resolved by the parent; recorded IT evidence accepted with reachability proofs) |
| Docker probe | `docker version --format 'server={.Server.Version}'` | `server=29.10.2`, exit 0 (daemon UP at execution; premise shift recorded) |
| Live CI | `gh run list --limit 10` | **GREEN** — all 10 latest runs `completed`/`success` (workflow `security`, the repo's only workflow); newest on `main`: run `51297989698`, 2026-12-23T09:28:09Z |

## Appendix C — Deviations and honest limits

Citations from the plan fact base / recon that did not reproduce, with the real text (never silently paraphrased):

- **D-1 — runbook `unverified` count.** The plan fact base said "16 `unverified` hits across 10 runbook files". **Disk reality: 18 lines across 10 files** (`grep -rn 'unverified' docs/runbooks/ | wc -l` = 18; `grep -rl … | wc -l` = 10). Composition: **13 step-markings** (`unverified — <reason>` table rows: `db-saturation.md:91`; `deployment.md:260/:266/:267`; `dlq-redrive.md:159`; `expired-leases.md:98`; `kafka-lag.md:80/:81`; `outbox-age.md:95/:96`; `provider-failures.md:94`; `workflow-recovery.md:437/:443`) + **5 convention/prose lines** (`deployment.md:246`, `dlq-redrive.md:143`, `provider-failures.md:80`, `README.md:69` — legend text; `postgresql-upgrade.md:272` — a hyphenated prose wrap "verified-shape-but-unverified-", not a step marking). This review cites the disk-verified **18 lines / 10 files** (or the 13 step-markings with the definition above), not the plan's 16. The runbooks' last change is `086cfd3` (S16-13) — no later commit touched them.
- **Runbook directory size.** `docs/runbooks/` holds **26** Markdown files on disk (`ls docs/runbooks/*.md | wc -l` = 26). The "10 files" figure in the gap/markings context is the count of files **carrying `unverified` markings**, not the directory total. Both numbers are cited precisely above to avoid conflation.
- **D-2 — Docker daemon state.** The plan fact base said the daemon was DOWN; the live probe at execution returned UP (`server=29.10.2`). The orchestrator recorded this premise shift; D1=1 stands and the IT tier stays out of confirmed scope. Not a new finding.
- **D-3 — release-notes framing.** `docs/release-notes/v0.9.4-rc.1.md:161-164` names S16-17/S16-18/S16-19 as unlanded — that passage is **RC-point-scoped** ("this document describes the tree at the RC point"); S16-17 has since landed (`037e2f6`). It is **not** cited anywhere in this document as current status for S16-17.
- **Path/filename refinements re-derived for this review:** `PromptCatalogue.java` lives at `apps/agentflow-app/src/main/java/com/example/agentflow/ai/prompt/PromptCatalogue.java`; the ADR-009 file is `docs/adr/ADR-009-single-persistence-spring-data-jdbc.md`.
- **Honest limits carried from S16-16** (`docs/deployment/release.md:114-122`): no registry push (image identity is the local config digest), single-arch local build host, trivy vuln-DB cache dependency (honest failure mode). Recorded as gap G-6.
- **S16-08 honest limits (context for rows 11/12):** single-host kind gate (never a production/HA claim); the k8s clean-room retries ran `--reuse-cluster` (the compose leg is the strict wipe-first one); gitleaks/trivy absent from the host — the CI `security` workflow is the covering gate.

---

*Authored by the S16-18 synthesis workstream (WS-C), 2026-12-23. The only repository file created by this workstream is `docs/release-readiness.md`; no other file was edited, and no commits were made.*
