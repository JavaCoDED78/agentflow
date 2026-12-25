# `docs/` — documentation index

This is the **index** for the project documentation. It points to where each
topic lives and marks what exists today versus what is planned.

- It is **not** the project entry point — that is the root
  [`README.md`](../README.md).
- It is **not** the rulebook — conventions (how to write, link, version, and
  verify documentation) live in [`AGENTS.md`](AGENTS.md).
- Do **not** copy content here. Point to the source document so there is a
  single source of truth (see the *One source of truth* rule in
  [`AGENTS.md`](AGENTS.md)).

It shows where every topic lives (the tree below), links the documents that
exist today, and marks future sections with a `⚠ planned` badge so the index
stays truthful while the backlog is being filled out. The documents that exist
now are: [`docs/AGENTS.md`](AGENTS.md) (conventions),
[`docs/product-scope.md`](product-scope.md) (MVP boundaries),
[`adr/`](adr/README.md) (architecture decision records),
[`architecture/`](architecture/README.md) (internals),
[`runbooks/`](runbooks/README.md) (operational recovery),
[`threat-model/`](threat-model/README.md) (threat model) and the
[`contracts/`](../contracts/) family (machine-readable API/event contracts).

## Where things live

```text
docs/
├── README.md                          ← you are here (this index)
├── AGENTS.md                          ← documentation rules & conventions
├── product-scope.md                   ← MVP boundaries, v1 persona, in/out of scope
├── roadmap-v2.md                      ← v2 backlog: deferred optional work, priority + hypothesis (S16-17)
├── release-readiness.md               ← release-gate readiness verdict: the final-matrix walk with command/evidence + evidence labels + the accepted gaps + the derived CONDITIONAL verdict (S16-18)
├── documentation-checklist.md         ← pre-release documentation verification gate: automated rules + manual procedures (S16-19)
├── domain-glossary.md                 ← shared terms, one concept one name
├── usage-and-costs.md                   — tokens, prices, cost budgets, reservation lifecycle, DLQ inspection/redrive (S12-15)
├── adr/                               ← architecture decision records
│   ├── README.md                      ← ADR register
│   ├── ADR-001-modular-monolith.md    ← modular monolith first (S02-05)
│   ├── ADR-002-postgresql-source-of-truth.md   ← workflow source of truth (S02-06)
│   ├── ADR-003-at-least-once-idempotency.md    ← at-least-once + idempotency (S02-06)
│   ├── ADR-004-transactional-outbox.md         ← transactional outbox (S02-06)
│   ├── ADR-005-versioned-workflow-dsl.md         ← versioned typed DSL, no arbitrary code (S03-09)
│   ├── ADR-006-untrusted-planner.md              ← model is a planner, never an authorization authority (S09)
│   ├── ADR-007-tenant-isolation.md               ← tenant isolation by default (S04-07)
│   ├── ADR-008-database-migrations.md            ← single migration tool: Flyway (S03-01)
│   ├── ADR-009-single-persistence-spring-data-jdbc.md  ← single persistence: Spring Data JDBC (S03-08)
│   ├── ADR-010-audit-workflow-definition-mutations.md  ← audit on definition mutations (S04-12)
│   ├── ADR-011-workflow-run-lease.md             ← workflow run lease, heartbeat, fencing, recovery (S07-01)
│   ├── ADR-012-local-tenant-default-bypass.md            ← local-skeleton tenant default bypass (S03-13/…/S04-10)
│   ├── ADR-013-s3-object-storage-garage.md  ← S3 object storage: Garage for the local stack (S01-15)
│   ├── ADR-014-provider-port.md              ← the AI provider behind a neutral application port (S09-01)
│   ├── ADR-015-knowledgebase-outbox-edge.md  ← knowledgebase → messaging outbox edge (S10-06)
│   ├── ADR-016-ingestion-ai-embedding-edge.md ← ingestion → ai embedding port edge (S10-12)
│   ├── ADR-017-tool-risk-classification.md   ← closed, deny-by-default tool risk vocabulary (S11-01)
│   ├── ADR-018-workflowexecution-audit-edge.md ← the approval decision audited across a new audit edge (S11-04)
│   ├── ADR-019-mcp-streamable-http-transport.md ← MCP transport: Streamable-HTTP on stable Spring AI 2.0.x (S11-07)
│   ├── ADR-020-shared-redaction-in-common.md ← centralised secret redaction in common, consumed by observability/audit/messaging (S12-09)
│   ├── ADR-021-redis-role.md ← Redis is a helper: cache, rate-limit state, short-lived coordination only (S02-17)
│   ├── ADR-022-messaging-audit-edge.md ← DLQ inspection audited across a new messaging -> audit edge (S12-11)
│   ├── ADR-023-service-identity-worker-actor.md ← the durable worker under one stable service-principal actor (S07-18)
│   ├── ADR-024-object-storage.md ← Object Storage: PostgreSQL owns metadata/ownership, Garage owns bytes (S02-20)
│   ├── ADR-025-knowledgebase-audit-edge.md ← document deletion audited through a new knowledgebase -> audit edge (S10-02E)
│   ├── ADR-026-tenant-context-http-edges.md ← tenant resolved from the verified TenantContext at every business endpoint; supersedes ADR-012 (S04-10 follow-up)
│   ├── ADR-027-dependency-cve-fixes.md ← bounded dependency CVE-fix pass for the security gate (S14-11 follow-up)
│   ├── ADR-028-postgresql-kubernetes.md ← PostgreSQL in Kubernetes: CloudNativePG operator + Cluster CR (S02-22)
│   ├── ADR-029-postgresql-bootstrap-roles-credentials.md ← PostgreSQL bootstrap: consumer roles + credentials, rotation runbook (S15-29)
│   ├── ADR-030-kafka-kubernetes.md ← Kafka in Kubernetes: Strimzi + KRaft, TLS/SCRAM/ACL, DR policy (S02-23)
│   ├── ADR-031-step-reclaim-reconciliation.md ← re-claim reconciliation of orphaned in-flight steps (S16-04)
│   ├── ADR-032-step-retry-redrive.md ← re-drive of elapsed retry backoffs (S16-20)
│   ├── ADR-033-single-trace-continuity.md ← single-trace continuity across the worker boundary (S16-21)
│   ├── ADR-034-event-aggregate-type-vocabulary.md ← envelope aggregateType vocabulary widening (S16-10)
│   └── ADR-035-problem-details-compile-edges.md ← shared error-taxonomy compile edges (S16-10)
├── architecture/
│   ├── system-context.md              ← C4 context diagram: externals, trust boundaries, flows (S02-02)
│   ├── dependency-management.md       ← version catalog / BOM policy (S01-06, S01-08)
│   ├── dependency-insight.txt         ← resolved dependency graph (S01-08)
│   ├── module-map.md                  ← bounded contexts, owners, dependency direction (S02-03)
│   ├── module-api.md                  ← public API per module: services, event types, permitted DTOs, internal packages (S02-04)
│   ├── run-state-machine.md           ← run state machine + transitions (S05-01)
│   ├── document-lifecycle.md          ← document lifecycle: UPLOAD_PENDING→UPLOADED→QUEUED→PROCESSING→INDEXED + FAILED/DELETE_REQUESTED/DELETED (S10-01)
│   ├── step-state-machine.md          ← step state machine + run-state aggregation (S05-02)
│   ├── durable-execution.md               ← lease, fencing, recovery (S07-17)
│   ├── error-taxonomy.md                ← error classes & retryability (S02-10)
│   ├── engineering-conventions.md       ← UUID, UTC/timestamptz, injectable Clock, identifier naming (S02-11)
│   ├── api-conventions.md               ← API, pagination, Problem Details, optimistic locking, tenant lookup (S03-17)
│   ├── redis-usage.md                  ← Redis helper: applications, key format + TTL, failure policy, config reference, metrics (S12-21)
│   ├── object-storage.md               ← provider-neutral ObjectStoragePort contract: operations, ObjectReference, stream ownership, idempotency, error policy (S02-19) + ADR-024 consistency/security/lifecycle policy (S02-20)
│   ├── kafka-topics.md                ← topics & partition keys (S06-02)
│   ├── observability/
│   │   └── outbox-polling-benchmark.md ← poll delay & poll load: poll-vs-CDC justification gate (S06-15)
│   ├── events/README.md               ← event catalogue & delivery guarantees (S06-16)
│   ├── database-migrations.md         ← migration rules: forward-only, expand/contract, forward-fix (S03-02)
│   ├── database-conventions.md        ← tables, columns, indexes, versioning conventions (S03-06)
│   ├── database-configuration.md      ← typed DataSource contract: binding, password rule, pool budget (S03-18)
│   └── database-transactions.md       ← transaction boundaries & single transaction manager: boundaries, atomicity, race protection, idempotency rules (S03-20)
├── security/                          permissions/permissions.md ← S04-04 catalogue; tenant-claim.md ← S04-05 tenant claim contract; response-policy.md ← S04-09 403/404 masking policy; authentication-authorization.md ← S04-15 authn/authz; secrets.md ← S09-03 secrets policy; audit-contract.md ← S12-07 audit action catalogue; agent-actions.md ← S11-15 agent execution security guide; dev-bypass-audit.md ← S16-09 development-bypass audit (prod-like verdict, local-only inventory, CI gate)
├── threat-model/
│   ├── README.md                      ← scaffold (S01-03); index to the model below
│   └── agent-execution.md             ← the full threat model: assets, trust boundaries, six high-risk threats with control + test + recorded residual risk (S11-14)
├── workflows/
│   └── dsl-v1.md                      ← workflow DSL v1: shape, node types, validation, examples (S05-17)
├── tools/
│   └── README.md                      ← tool authoring guide (S08-15)
├── ai/                                README.md ← AI integration guide (S09-15); provider-configuration.md ← S09-15; real-provider-contract-test.md ← S09-12; mcp.md ← MCP transport & configuration (S11-07); rag/ README.md ← RAG grounding guide (S10-11 follow-up); pipeline.md ← full pipeline: upload→chunk→embed→index→retrieval→ground (S10-11…S10-20) + the document-lifecycle view (S10-02H)
├── evaluation/
│   ├── README.md                      ← Planner baseline eval cases (S09-14)
│   └── rag/                           README.md ← how the RAG eval works (S10-20); corpus.md ← the fixed sample documents, questions and reference pages/chunks (S10-20)
├── demo/                              ← safe demo dataset (S16-01): README.md ← the dataset index; documents/ ← three synthetic sample PDFs + the deterministic generator (generate-demo-pdfs.py); expected-results.md ← demo questions → expected answers + evidence pages; tool-fixtures.md ← the exact assertable tool values; test-accounts.md ← the demo account map (accounts owned by security/test-users.md)
├── storage/
│   └── garage-s3.md                   ← Garage adapter developer guide: local run, configuration, the contract in practice, stream ownership, error/retry mapping, integration tests, troubleshooting (S07-06J) + the document-lifecycle section: upload → commit → index → download → delete → reconcile, diagnostics and the reproducible scenario (S10-02H)
├── deployment/                        README.md (S15-19) ← the deployment guide: Compose profiles, the one image, roles, budgets, probes, migration Job, rollout/rollback, local URLs; configuration.md (S15-19) ← the configuration reference: required keys, defaults, secret references, Helm values surface; release.md (S16-16) ← the release-tag procedure: tag, immutable image build, pinned-trivy SBOM, the manifest record, build-after-merge sequencing
├── release-notes/                     v0.9.4-rc.1.md (S16-16) ← the release-notes document: features, known limitations, breaking changes, security notes — one committed doc per versioned release
├── runbooks/                          ← operational runbooks: workflow-recovery.md (S07-17); local-auth.md (S04-14); dlq-redrive.md (S12-12); redis-outage.md (S12-21); deployment.md (S15-18); postgresql-operations.md / postgresql-upgrade.md (S15-35)
├── observability/                     README.md (S13-21) ← the observability handbook; standards.md (S13-01) ← telemetry conventions; metrics.md (S13-11) ← metric catalogue (machine-checked, S13-19); SLO assessment (S14-16, s14-16-slo-assessment.md); formal SLO definitions (S16-14, load-tests/final-report.md section 8.2)
├── testing/                           README.md (S14-17) ← test strategy: levels, gates, fixtures, fake provider; failure-matrix.md (S14-01) ← outage scenarios for every critical dependency
├── performance/                       benchmarking.md (S14-17) ← k6 profile, environment, warm-up, duration, metrics, comparison method
└── load-tests/                        ├── create-run-status.k6.js (S14-12) ← create-run/status-polling scenario
                                       ├── README.md ← scenario docs, commands, output catalogue
                                       ├── s14-13-baseline-environment.md (S14-13) ← frozen baseline environment + 5-run variability
                                       ├── s14-14-saturation-report.md (S14-14) ← p50/p95/p99, throughput, saturation + resource evidence
                                       ├── s14-15-create-run-burst.md (S14-15) ← create-run bottleneck fix: hypothesis, before/after, EXPLAIN, honest non-claims
                                       ├── s14-16-slo-assessment.md (S14-16) ← SLO check: section 12.3 targets vs the measured results — all five PASS (three on recorded evidence, one test-backed, two test-backed via the S14-16 follow-up), with the honest scoping of what is not claimed
                                       ├── s14-18-cache-decision.md (S14-18) ← the GET /runs/{id} cache decision: NOT needed (uncached path meets the target, ~6.3× headroom) — the "warm cache" caveat is removed from section 12.3
                                       └── final-report.md (S16-14) ← final benchmark/SLO report: fresh 40/60 VU confirmation run + frozen S14 dataset + formal SLO definitions + reproducible command set
```

Machine-readable contracts are **not** in `docs/`; they live in
[`../contracts/`](../contracts/) and are referenced from here only:

```text
../contracts/
├── AGENTS.md                          ← contract rules & conventions
├── openapi/                           ← REST API (/api/v1); spec added S03-12
├── workflow-graph/                    ← workflow graph JSON Schema (S05-03)
├── events/
│   └── json-schema/                   ← envelope + event payloads (S06-01)
└── asyncapi/                          ← topics & producer/consumer roles (S16-29)
```

## Document type → location

Use this table to decide where a new document belongs. The owning
`AGENTS.md` (`docs/` or `contracts/`) is the authority; `docs/` holds human
documentation, `contracts/` holds machine-readable integration contracts.

| Document type | Lives in | Source |
|---|---|---|
| Project entry point, quickstart, ports, build/run | root `README.md` | `../README.md` |
| Documentation & code-authoring conventions | `docs/AGENTS.md` | `docs/AGENTS.md` |
| Product scope / MVP boundaries | `docs/product-scope.md` | `docs/product-scope.md` |
| Roadmap v2 (deferred optional-work backlog — priority bands, hypotheses, entry criteria) | `docs/roadmap-v2.md` | `docs/roadmap-v2.md` (S16-17) |
| Shared domain terms | `docs/domain-glossary.md` | `docs/domain-glossary.md` |
| Architecture decision records | `docs/adr/` | `docs/adr/README.md` |
| Architecture internals (modules, events, DB, etc.) | `docs/architecture/` | this index |
| Security & threat model | `docs/security/`, `docs/threat-model/` | `permissions.md` (S04-04 catalogue), `tenant-claim.md` (S04-05 tenant claim), `response-policy.md` (S04-09 masking policy), `secrets.md` (S09-03 secrets policy), `scan-policy.md` (S14-11 security scan policy), `agent-actions.md` (S11-15 agent execution guide), `dev-bypass-audit.md` (S16-09 development-bypass audit); threat-model full model (S11) |
| Workflow DSL & examples | `docs/workflows/` | `docs/workflows/dsl-v1.md` (S05-17) |
| Tools | `docs/tools/` | `README.md` authoring guide (S08-15) |
| AI, RAG, evaluation | `docs/ai/`, `docs/rag/`, `docs/evaluation/` | `docs/evaluation/README.md` (S09-14 Planner baseline eval cases), `docs/ai/README.md` (S09-15 AI integration guide), `docs/ai/provider-configuration.md` (S09-15 provider configuration), `docs/ai/real-provider-contract-test.md` (S09-12 opt-in live provider contract test), `docs/rag/README.md` (RAG grounding — S10-11 follow-up), `docs/rag/pipeline.md` (full pipeline upload→…→ground — S10-11…S10-20; + the document-lifecycle view — S10-02H) |
| Demo dataset (synthetic sample PDFs, expected results, tool fixtures, demo account map) | `docs/demo/` | `docs/demo/README.md` (S16-01) |
| Observability (metrics, dashboards, alerts, SLOs) | `docs/observability/` | `README.md` (S13-21) ← the observability handbook; `standards.md` (S13-01) ← telemetry conventions; `metrics.md` (S13-11) ← metric catalogue (machine-checked, S13-19); SLO assessment (S14-16, `s14-16-slo-assessment.md`); formal SLO definitions (S16-14, `load-tests/final-report.md` section 8.2) |
| Load tests | `docs/load-tests/` | `create-run-status.k6.js` (S14-12) + `README.md` (scenario docs, commands, output catalogue) + `s14-13-baseline-environment.md` (S14-13 baseline environment report) + `s14-14-saturation-report.md` (S14-14 p50/p95/p99/saturation report) + `s14-15-create-run-burst.md` (S14-15 create-run bottleneck fix: hypothesis, before/after, EXPLAIN, honest non-claims) + `s14-16-slo-assessment.md` (S14-16 SLO check: section 12.3 targets vs the measured results — all five PASS; three on recorded evidence, one test-backed, two test-backed via the follow-up) + `s14-18-cache-decision.md` (S14-18 `GET /runs/{id}` cache decision: NOT needed — uncached path meets the target, ~6.3× headroom; the "warm cache" caveat removed from section 12.3) + `final-report.md` (S16-14 final benchmark/SLO report: fresh 40/60 VU confirmation run + frozen S14 dataset as labeled history + formal SLO definitions + reproducible command set) |
| Failure matrix (outage scenarios for critical dependencies) | `docs/testing/failure-matrix.md` | S14-01 |
| Test strategy (unit/module/contract/Testcontainers/E2E/failure/security/load) | `docs/testing/README.md` | S14-17 |
| Benchmarking methodology (k6 profile, environment, warm-up, duration, metrics, comparison method) | `docs/performance/benchmarking.md` | S14-17 |
| Usage, costs, budgets | `docs/usage-and-costs.md` | S12-15 |
| Redis helper reference (applications, key format + TTL, failure policy, config, metrics) | `docs/architecture/redis-usage.md` | S12-21 |
| Object storage contract & policy (operations, `ObjectReference`, stream ownership, idempotency, error policy — S02-19; PostgreSQL-metadata/Garage-bytes, tenant-scoped keys, checksum, streaming, no logging of credentials/content — ADR-024, S02-20; planned Sprint 7/10/15 integration scenarios — S02-21) | `docs/architecture/object-storage.md` | S02-19 / S02-20 / S02-21 |
| PostgreSQL in Kubernetes (CloudNativePG operator + Cluster CR — single-instance local profile vs opt-in ha-test overlay, pinned versions with the pgvector verification gate, internal services/Secrets/TLS/NetworkPolicy, migration Job ordering, plugin-based backup path — ADR-028, S02-22) | `docs/architecture/postgresql-kubernetes.md` | S02-22 |
| Kafka in Kubernetes (Strimzi operator + KRaft — local single-node vs opt-in ha-test vs documented prod-like topology, pinned Kafka 4.3.1 broker image, internal TLS + SCRAM-SHA-512 + ACL security path, topic/user lifecycle, GitOps ordering, DR/replay policy, the clean-deployment runbook §11 — ADR-030, S02-23) | `docs/architecture/kafka-kubernetes.md` | S02-23 |
| Object storage developer guide (Garage: local run, config, contract in practice, stream ownership, error/retry mapping, integration tests, troubleshooting — S07-06J; + the document-lifecycle section — upload → commit → index → download → delete → reconcile, diagnostics and the reproducible scenario — S10-02H) | `docs/storage/garage-s3.md` | S07-06J / S10-02H |
| Operational runbooks (Redis outage) | `docs/runbooks/redis-outage.md` | S12-21 |
| Deployment guide (Compose profiles, the one image, roles, budgets, probes, migration Job, rollout/rollback, local URLs) | `docs/deployment/README.md` | S15-19 |
| Configuration reference (required keys, defaults, secret references, Helm values surface) | `docs/deployment/configuration.md` | S15-19 |
| Release-tag procedure (tag, immutable image build, pinned-trivy SBOM, the manifest record, build-after-merge sequencing) | `docs/deployment/release.md` | S16-16 |
| Release notes (one committed doc per versioned release) | `docs/release-notes/` | `v0.9.4-rc.1.md` (S16-16) |
| Release readiness verdict (the final-matrix walk with command/evidence per claim item, evidence labels, the accepted-gaps table, the promotion-path note) | `docs/release-readiness.md` | `docs/release-readiness.md` (S16-18) |
| Documentation verification checklist (pre-release docs gate: automated rule ids + reproducible manual procedures + recorded clean-environment evidence) | `docs/documentation-checklist.md` | `docs/documentation-checklist.md` (S16-19) |
| Deployment/upgrade runbook (image update, migration ordering, rollback limitations, forward fixes) | `docs/runbooks/deployment.md` | S15-18 |
| PostgreSQL operations runbook (status, primary/replica, connections, WAL/backup, events, capacity, scale change, maintenance window, restore drill, troubleshooting) | `docs/runbooks/postgresql-operations.md` | S15-35 |
| PostgreSQL upgrade runbook (operator upgrade, minor update, major upgrade — pre-backup/extension gate/rehearsal/validation, rollback limits + forward fix) | `docs/runbooks/postgresql-upgrade.md` | S15-35 |
| Audit action catalogue (audit contract) | `docs/security/audit-contract.md` | S12-07 |
| HTTP API (`/api/v1`) | `contracts/openapi/` | `../contracts/openapi/README.md` |
| Event envelope & payloads | `contracts/events/json-schema/` | `../contracts/events/README.md` |
| Kafka topics & roles | [`architecture/kafka-topics.md`](architecture/kafka-topics.md) (S06-02) · machine roles in [`contracts/asyncapi/`](../contracts/asyncapi/README.md) (S16-29) |
| Contribution & changelog rules | `CONTRIBUTING.md`, `CHANGELOG.md` | `../CHANGELOG.md` |

> ⚠ = planned. The marker marks a section that does not exist yet; remove it
> when the document is created. Do not leave ⚠ markers in implemented files.

## Conventions

The detailed rules are in [`AGENTS.md`](AGENTS.md); this section is the short
version so a new author knows the guardrails before writing.

- **One source of truth.** Link to a document instead of copying it. There is
  no "two truths" for the module map, topics, or permissions.
- **Documentation as code.** Code, docs and contracts change in one PR. A new
  module, package, table, metric, permission, event, or tool updates its owning
  doc, the matching `contracts/`, and the relevant `AGENTS.md`.
- **Examples are executable.** Commands are verified, workflow examples pass the
  validator, and `curl` matches the OpenAPI spec. A stale example is worse than
  none. Never put tokens, keys, real credentials, real data, full documents, or
  prompts in a doc or example.
- **Claims are backed by evidence.** Reliability, recovery, and performance are
  stated only when a test or a report confirms them. Exactly-once is never
  promised. A load report includes the environment description.
- **Diagrams are Mermaid inside Markdown.** See `docs/AGENTS.md` for the
  diagram rules; keep them small, annotated, and in sync with the code.
- **Links must not be broken.** Point to documents that exist; planned
  documents are marked with ⚠ above, not linked.

## Contribution conventions

- Read [`docs/AGENTS.md`](AGENTS.md) before adding or editing a document.
- Create the document where it belongs (the table above) or reuse an existing
  one; do not introduce a second document about the same topic.
- Change documentation in the same PR as the code or contract it describes.
- After creating a document, remove its ⚠ `planned` marker here.
- Read [`CONTRIBUTING.md`](../CONTRIBUTING.md) (branch, PR, test, and doc rules)
  before opening a pull request.

---

Scaffolded in **S01-21**. The `adr/` register (`S02-16`), the security and
threat-model documents (`S11`), the observability handbook (`S13`), and the final
README/CHANGELOG/link verification (`S16`) complete the documentation set.
