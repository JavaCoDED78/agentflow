# Architecture index — AgentFlow

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S02-15`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (§2 stack, §3 ADRs,
> §4 modules, §6–§11 invariants) · root `AGENTS.md` (dependency rules, invariants,
> Open decisions) · `docs/adr/` (ADR register)
> **Purpose:** the navigation page for the architecture documentation. It points to
> where each architecture topic lives, links the documents that exist today, marks
> the ones that do not yet exist with a `⚠ planned` badge, and records the current
> architectural constraints and the list of deferred decisions. It is a map, not a
> restatement — every link below is a single source of truth.

---

## How to read this index

This index sits under the **documentation index** (`docs/README.md`), which is the
documentation entry point. The **project** entry point is the root
[`README.md`](../README.md).

- This index **links** to the architecture documents; it does **not** copy them.
  There is one owner per topic (see the *One source of truth* rule in
   [`docs/AGENTS.md`](../AGENTS.md)).
- A document that exists today is a clickable link. A document that does not yet
  exist is a plain `⚠ planned` path, never a link — so the index never carries a
  broken link.
- The two C4 diagrams (Level 1 *system context*, Level 2 *module map*) are the
  anchors of this index; the glossary, error taxonomy and ADR register are the
  references they depend on.

---

## Architecture documents (exist today)

| Document | Covers | Link |
|---|---|---|
| **System context** (C4 Level 1) | External actors and systems, the trusted boundary, and the direction of trust for secrets and documents | [`system-context.md`](./system-context.md) |
| **Module map** (C4 Level 2) | Bounded contexts, each module's responsibility, data ownership (one owner per table), business-rule ownership, and the single allowed dependency direction | [`module-map.md`](./module-map.md) |
| **Module public API** | Public application services, published event types, permitted DTOs and internal packages per module (the boundary architecture tests check) | [`module-api.md`](./module-api.md) |
| **Error taxonomy** | Canonical `error_class` set, HTTP mapping (RFC 9457 Problem Details), retry decision, the `401/403/404` policy | [`error-taxonomy.md`](./error-taxonomy.md) |
| **Durable execution** | Run/step state machine, run-level lease + heartbeat, `lease_epoch` fencing, crash-window recovery and the recovery scheduler ([`ADR-011`](../adr/ADR-011-workflow-run-lease.md), `S07-17`) — operational runbook in [`docs/runbooks/workflow-recovery.md`](../runbooks/workflow-recovery.md) | [`durable-execution.md`](./durable-execution.md) |
| **Run state machine** | Run states, transitions, triggers and guards (`S05-01`), reconciled with the lease/fencing model | [`run-state-machine.md`](./run-state-machine.md) |
| **Step state machine** | Step states, transitions, triggers and guards (`S05-02`) | [`step-state-machine.md`](./step-state-machine.md) |
| **Document lifecycle** | `documents.status` state machine — `UPLOAD_PENDING → UPLOADED → QUEUED → PROCESSING → INDEXED`, with `FAILED`, `DELETE_REQUESTED`, `DELETED` (`UPLOAD_PENDING` planned with the upload orchestration); terminal and retry states, per-transition guards, lease/fencing and the one-transition-service rule | [`document-lifecycle.md`](./document-lifecycle.md) |
| **Events catalog** | Topics, producers/consumers, partition key, envelope fields, at-least-once + idempotency, retry/DLQ, outbox/inbox and the safe-contract-change rules | [`events/README.md`](./events/README.md) |
| **Kafka topics** | Topic catalogue, partition keys and the single producer/consumer ownership (`S06-02`) | [`kafka-topics.md`](./kafka-topics.md) |
| **Polling outbox benchmark** | Publish delay and poll load of the transactional-outbox publisher (`ADR-004`), and the numerical gate for a future Debezium CDC migration (`S06-15`) | [`observability/outbox-polling-benchmark.md`](./observability/outbox-polling-benchmark.md) |
| **Engineering conventions** | `UUID`, UTC `timestamptz`, injectable `Clock`, identifier and naming conventions | [`engineering-conventions.md`](./engineering-conventions.md) |
| **API and persistence conventions** | `/api/v1` endpoints, pagination, RFC 9457 Problem Details, optimistic locking, tenant-scoped lookup and how to change the OpenAPI contract | [`api-conventions.md`](./api-conventions.md) |
| **Database configuration** | The typed PostgreSQL DataSource contract — `agentflow.database.*` binding, the password rule (never a typed field), Hikari pool defaults, the connection budget (pool max × replicas + reserve) and the Compose / Testcontainers / Kubernetes distinction (`S03-18`) | [`database-configuration.md`](./database-configuration.md) |
| **Database migrations** | Migration rules and the single process: forward-only, expand/contract, forward-fix, adding a migration | [`database-migrations.md`](./database-migrations.md) |
| **Database conventions** | Tables, columns, `timestamptz`, unified audit timestamps, constraint/index naming and optimistic versioning | [`database-conventions.md`](./database-conventions.md) |
| **Database transactions** | One `DataSourceTransactionManager` over the pool, `@Transactional` boundaries at the application-service layer, read-only query transactions, what commits atomically with what, no transaction spanning an external call, optimistic-lock/unique-constraint race protection, idempotency-retry rules and the outbox boundary contract (`S03-20`) | [`database-transactions.md`](./database-transactions.md) |
| **Dependency management** | Version catalog, BOM policy, dependency locking, `check` gate | [`dependency-management.md`](./dependency-management.md) |
| **Dependency insight** | Resolved dependency graph (S01-08, reference artifact) | [`dependency-insight.txt`](./dependency-insight.txt) |
| **Domain glossary** | Canonical names, one concept — one name, concept → owner (§13) | [`../domain-glossary.md`](../domain-glossary.md) |
| **ADR register** | Architecture decision records, statuses, lifecycle | [`../adr/README.md`](../adr/README.md) |
| **Threat model** | Assets, attacker goals, trust boundaries, mitigations (tenant isolation, prompt injection, SSRF, log leaks) | [`../threat-model/README.md`](../threat-model/README.md) |
| **Redis usage** | The single operational reference for every Redis use — key format, TTL, failure mode, config reference, observability (`ADR-021`, `S12-21`) | [`redis-usage.md`](./redis-usage.md) |
| **Object storage** | The provider-neutral `ObjectStoragePort` contract — the five operations, `ObjectReference`/value types, stream ownership, idempotency and error policy (`S02-19`), with the consistency/security/lifecycle policy in [`ADR-024`](../adr/ADR-024-object-storage.md) (`S02-20`) | [`object-storage.md`](./object-storage.md) |
| **PostgreSQL in Kubernetes** | The single source-of-truth database in the local Kubernetes profile — CloudNativePG operator + `Cluster` CR, the single-instance vs opt-in `ha-test` topology, the pinned versions and the pgvector verification gate, internal read/write/read-only services, secrets/TLS/NetworkPolicy, the migration Job ordering and the plugin-based backup path (`ADR-028`, `S02-22`) | [`postgresql-kubernetes.md`](./postgresql-kubernetes.md) |
| **Kafka in Kubernetes** | The Kafka event transport in the local Kubernetes profile — Strimzi operator + KRaft (no ZooKeeper), the `local`/`ha-test`/`prod-like` topologies, the pinned Kafka 4.3.1 broker image, internal TLS + SCRAM-SHA-512 + ACL security path, topic/user lifecycle, GitOps ordering, the DR/replay policy and the clean-deployment runbook §11 (`ADR-030`, `S02-23`) | [`kafka-kubernetes.md`](./kafka-kubernetes.md) |

---

## Architecture diagrams

The two Mermaid diagrams are the navigational anchors of this index. Both live in
Markdown inside their own documents (so they live in the diff) and are kept in
sync with the code — a stale diagram is worse than none.

- **C4 Level 1 — system context** (`system-context.md`): the Client, Keycloak, the
  model provider, object storage and allowlisted external tools around the trusted
  AgentFlow boundary.
- **C4 Level 2 — module map** (`module-map.md`): the thirteen bounded contexts
  behind that boundary, their owners, and the allowed `module -> module` edges
  (the execution `StepHandler` SPI is the only sanctioned feedback path).
- **Deployment topology** (`../deployment/README.md`): the Kubernetes roles and
  namespaces topology (one image, three role Deployments + the migration Job;
  CloudNativePG PostgreSQL and Strimzi Kafka in dedicated namespaces) and the
  Compose data plane.
- **Execution diagrams** — the run / step state machines (`run-state-machine.md`,
  `step-state-machine.md`), the document lifecycle (`document-lifecycle.md`) and
  the lease/fencing recovery model (`durable-execution.md`) carry their own
  state diagrams; the two C4 diagrams above anchor the index, these carry the
  lifecycle detail.

---

## Deferred / open decisions

The plan fixes the modules and the stack, but a few decisions are still open.
They are recorded here so a reader sees what is decided and what is not. A
decision is promoted out of this list with an ADR once the trade-off is resolved.

| Decision | Status | Where it is resolved / who |
|---|---|---|
| Base package `com.example.agentflow` and the intra-module sub-package layout (`domain` / `application` / `web` / `persistence` / `worker`, by-feature) | **Resolved.** Fixed by `S02-07` and established in code (`apps/agentflow-app/AGENTS.md`) | `apps/agentflow-app/AGENTS.md`, root `AGENTS.md` (settled) |
| Execution SPI — how `workflowexecution` calls `toolexecution` / `ai` / `knowledgebase` without a compile-time cycle | **Resolved.** `workflowexecution` (`domain.StepHandler`) owns the `StepHandler` port; the three implementers depend on the port owner, so the orchestrator never depends on them back | `module-map.md` ("The execution SPI is the only feedback path") — root `AGENTS.md` (settled) |
| Ownership of data/logic not named in plan §4.2 (approvals, idempotency keys, DLQ, tool registry, redaction, global Problem Details) | Data ownership **resolved** by `module-map.md` (one owner per table); the remaining specifics are still open (`approvals`/idempotency → `workflowexecution`, DLQ → `messaging.dlq`, `tool_definitions` → `toolexecution`, secret redaction → `common.redaction`, global Problem Details handler → `common.error`) | `module-map.md`, root `AGENTS.md` (still open) |
| Permission catalogue | The plan's `S04-04` list is used; the example scopes in plan §11.1 (`knowledge:read`, `tenant:admin`) are illustrative, not final | `docs/domain-glossary.md`, plan §11.1 (still open) |
| PostgreSQL Kubernetes lifecycle — how the primary database is managed in the local Kubernetes profile (CloudNativePG operator + `Cluster` CRD vs a manual StatefulSet, topology, version pinning, backup/WAL path, and the single-instance local-topology limits) | **Resolved.** CloudNativePG — the operator is installed in the dedicated `cnpg-system` namespace and the `Cluster` CR in a separate `agentflow-data` infrastructure namespace; the default local profile is single-instance (non-HA), `ha-test` is an opt-in 3-instance overlay; versions are pinned and verified (the `standard` image carries pgvector — verified at deployment time); the backup path is plugin-based, never the deprecated in-core `barmanObjectStore` ([`ADR-028`](../adr/ADR-028-postgresql-kubernetes.md), `S02-22`) | [`postgresql-kubernetes.md`](./postgresql-kubernetes.md), [`ADR-028`](../adr/ADR-028-postgresql-kubernetes.md) |
| PostgreSQL roles and credentials — how the database is populated with least-privilege identities (who may connect, with what rights) | **Resolved.** Distinct consumer roles — `agentflow_migrator` (login, no superuser/createdb/createrole; schema `USAGE + CREATE` for Flyway) and `agentflow_app` (login, no superuser/createdb/createrole; schema `USAGE`, existing+future DML + sequence `USAGE`) — declared declaratively via `Database` + `DatabaseRole`; passwords out of band in Kubernetes Secrets, never in Git; grants applied out of band because the `Database` CRD exposes no permissions field; rotation via the Secret-replacement runbook ([`ADR-029`](../adr/ADR-029-postgresql-bootstrap-roles-credentials.md), `S15-29`) | [`infra/postgresql/bootstrap/README.md`](../../infra/postgresql/bootstrap/README.md), [`ADR-029`](../adr/ADR-029-postgresql-bootstrap-roles-credentials.md), [`postgresql-bootstrap.md`](../runbooks/postgresql-bootstrap.md) |
| Kafka in Kubernetes — how the Kafka event transport is managed in the local Kubernetes profile (Strimzi operator + KRaft vs a manual StatefulSet, the `local`/`ha-test`/`prod-like` topologies, internal TLS listeners and security, topic/user lifecycle, GitOps ordering and DR) | **Resolved.** Strimzi 1.3.1 (official Helm chart, dedicated `strimzi-system` namespace) manages a KRaft-only cluster (no ZooKeeper) in a separate `agentflow-kafka` infrastructure namespace; `local` is a single combined node (explicitly non-HA), `ha-test` an opt-in 3-node quorum overlay, `prod-like` the documented target topology (not deployed on the single-node kind cluster); Kafka 4.3.1 is pinned by broker image digest matching the Compose pin; the security path is internal TLS + SCRAM-SHA-512 + deny-by-default ACL with no external listener; DR is Git restore + replay from guaranteed-retained sources — PVC snapshots and the replication factor are not backups ([`ADR-030`](../adr/ADR-030-kafka-kubernetes.md), `S02-23`) | [`kafka-kubernetes.md`](./kafka-kubernetes.md), [`ADR-030`](../adr/ADR-030-kafka-kubernetes.md) |
| Persistence approach and migration tool | **Resolved.** Single persistence approach: Spring Data JDBC, documented in [`ADR-009`](../adr/ADR-009-single-persistence-spring-data-jdbc.md) (`S03-08`). Single migration tool: Flyway, documented in [`ADR-008`](../adr/ADR-008-database-migrations.md) (`S03-01`). No JPA + jOOQ side by side, no mixing tools — the fixed-stack invariant | [`ADR-009`](../adr/ADR-009-single-persistence-spring-data-jdbc.md), [`ADR-008`](../adr/ADR-008-database-migrations.md), root `AGENTS.md` |

---

## Current architectural constraints

These are the invariants that hold today. They are enforced by architecture tests
where possible (`S02-08` rejects any edge outside the module-map table;
`S02-09` rejects any cycle in the compile graph), not by code review alone.

- **Modular monolith first** — domain modules live in one app and one image;
  boundaries are checked automatically ([`ADR-001`](../adr/ADR-001-modular-monolith.md)).
- **PostgreSQL is the source of truth** for workflow state; Kafka delivers, Redis
  caches, and losing Redis must not lose a run ([`ADR-002`](../adr/ADR-002-postgresql-source-of-truth.md)).
- **Redis is a helper, never a store of truth** — cache, rebuildable cache and
  rate-limit state only; never workflow state, lease/fencing, idempotency, inbox,
  permissions or usage/cost counters; failure mode documented per use ([`ADR-021`](../adr/ADR-021-redis-role.md)).
- **Object Storage: PostgreSQL owns metadata and ownership, Garage owns bytes** —
  no transactional link between the two; upload is object-then-metadata (no row
  pointing at a missing object), delete is object-then-metadata-terminal; no public
  buckets or permanent public URLs; runtime and provisioning/admin credentials are
  separate; tenant-scoped keys are server-generated; orphan objects are swept, not
  forgotten; retention is consumer-owned ([`ADR-024`](../adr/ADR-024-object-storage.md), [`object-storage.md`](./object-storage.md)).
- **PostgreSQL is managed by CloudNativePG in Kubernetes** — the operator lives in the dedicated `cnpg-system` namespace, the `Cluster` CR in a separate `agentflow-data` infrastructure namespace; the default local profile is single-instance and non-HA (opt-in 3-instance `ha-test` overlay for failover demonstrations); the `standard` image carries pgvector (verified at deployment time, not assumed); backup is plugin-based (`barmancloud.cnpg.io/v1` ObjectStore + `ScheduledBackup`), never the deprecated in-core `barmanObjectStore` ([`ADR-028`](../adr/ADR-028-postgresql-kubernetes.md), [`postgresql-kubernetes.md`](./postgresql-kubernetes.md)).
- **PostgreSQL roles and credentials are two distinct least-privilege identities** — `agentflow_migrator` (login, no superuser/createdb/createrole; schema `USAGE + CREATE` for Flyway) and `agentflow_app` (login, no superuser/createdb/createrole; schema `USAGE`; existing+future table DML + sequence `USAGE`) — declared declaratively via `Database` + `DatabaseRole`; passwords live out of band in Kubernetes Secrets (never in Git, manifests or logs); grants are applied out of band (`grants.sql`) because the `Database` CRD exposes no permissions field; rotation is Secret-replacement per the runbook ([`ADR-029`](../adr/ADR-029-postgresql-bootstrap-roles-credentials.md), [`postgresql-bootstrap.md`](../runbooks/postgresql-bootstrap.md)).
- **Kafka is managed by Strimzi in Kubernetes** — the operator lives in the dedicated `strimzi-system` namespace; the KRaft cluster (no ZooKeeper), topics and users live in a separate `agentflow-kafka` infrastructure namespace and are never rendered by the app chart; `local` is a single combined node and explicitly non-HA (opt-in `ha-test` 3-node quorum overlay; `prod-like` is the documented target topology, not deployed on the single-node kind cluster); Kafka 4.3.1 is pinned by broker image digest matching the Compose pin; the security path is internal TLS + SCRAM-SHA-512 + deny-by-default ACL with no external listener; DR is Git restore + replay from guaranteed-retained sources — PVC snapshots and the replication factor are not backups ([`ADR-030`](../adr/ADR-030-kafka-kubernetes.md), [`kafka-kubernetes.md`](./kafka-kubernetes.md)).
- **At-least-once + idempotency** — never promise exactly-once between PostgreSQL
  and Kafka; state and the outbox record write in one transaction ([`ADR-003`](../adr/ADR-003-at-least-once-idempotency.md)).
- **Transactional outbox** between PostgreSQL and Kafka, polling publisher,
  idempotent publish by `event_id` ([`ADR-004`](../adr/ADR-004-transactional-outbox.md)).
- **One transaction manager; boundaries at the service layer** — one
  `DataSourceTransactionManager` over the pool, `@Transactional` on the
  application use case (never the repository), `readOnly = true` for query
  methods, related state (definition + audit row / run + outbox row) committing
  or rolling back together, no DB transaction spanning an LLM/HTTP/Kafka/file
  call ([`database-transactions.md`](./database-transactions.md)).
- **Versioned workflow DSL with no arbitrary code** — a versioned, typed JSON graph of
  allowed steps (`RETRIEVE_CONTEXT`, `LLM_PLAN`, `TOOL_CALL`, `HUMAN_APPROVAL`,
  `LLM_EVALUATE`, `FINALIZE`); an invalid or unsafe graph is rejected before it is
  serialized or activated ([`ADR-005`](../adr/ADR-005-versioned-workflow-dsl.md)).
- **Tenant isolation** — the tenant comes only from the verified security context
  (HTTP or a stored event re-checked against PostgreSQL); another tenant's resource
  is indistinguishable from a missing one (`404`/`403`) ([`ADR-007`](../adr/ADR-007-tenant-isolation.md), plan §11).
- **AI is an untrusted planner** — the model proposes a typed plan that a
  server-side validation gate checks before execution; it never changes
  permissions, policies or allowlists ([`ADR-006`](../adr/ADR-006-untrusted-planner.md)).
- **Tool risk is classified by default** — every tool carries a risk class
  (`READ_ONLY` / `WRITE` / `EXTERNAL_SIDE_EFFECT`); an unknown or missing class
  is denied by default, and the classification is defined once and owned by the
  catalogue ([`ADR-017`](../adr/ADR-017-tool-risk-classification.md)).
- **Errors are classified** by the taxonomy; retry applies only to transient
  classes (plan §12, invariant 12).
- **Build integrity** — one Java 25 toolchain, one formatter (Spotless/Google Java
  Format), version-catalog dependency management and dependency locking; a
  formatting or boundary violation fails `./gradlew check`.

---

## Verification against the build

The module names and external systems in these documents are checked against the
build and repository, not assumed:

- **Modules.** The thirteen modules in the module map (`identity`, `agentcatalog`,
  `workflowdefinition`, `workflowexecution`, `toolexecution`, `knowledgebase`,
  `ingestion`, `storage`, `ai`, `usage`, `audit`, `messaging`, `observability`) plus the
  cross-cutting `common` package are present under
  `apps/agentflow-app/src/main/java/com/example/agentflow/<module>/`, matching the
  base package `com.example.agentflow` (main class
  `com.example.agentflow.AgentflowApplication`, `apps/agentflow-app/build.gradle.kts`).
  `storage` is the one module whose full adapter test surface is not complete yet (the plan,
  the module map, the ownership boundary and the contract are in place — the
  contract is [`object-storage.md`](./object-storage.md), `S02-19`). As of `S07-06B`
  the module's root-package contract is in code — `ObjectStoragePort`, the value
  types, the error taxonomy and the contract unit tests — and as of `S07-06C`/`S07-06D`/`S07-06E`
  its Garage adapter's `put`, `get`, `head`, `list` and `delete` paths are in code
  (`GarageS3Adapter`, streaming, bounded-memory, checksum-verified, bound to the
  configured bucket), with a unified error policy landed in `S07-06F` — one `mapFailure` mapper
  for every operation, retryable/permanent classification (`UNAVAILABLE`/`TIMEOUT` retryable, the
  retry loop living in the bounded wired client) and request/correlation id preservation. The
  `S07-06A` typed `agentflow.storage.*`
  configuration (`StorageProps`) and its opt-in singleton S3 client
  wiring (`StorageClientConfiguration`) live under `config`. The observability wiring landed with
  `S07-06I` — the adapter registers the bounded `agentflow.storage.operation.*` metrics on the
  shared registry (operation/result labels, never a tenant/key/filename, percentiles-histogram opt-in
  on the latency timer) and `StorageHealthIndicator` probes Garage with a bounded single-key list
  request on a non-critical health group (never part of readiness/liveness). Two further packages live under
  the same root but are **not** domain modules: `config` (framework wiring —
  Hikari, rate limiter, Redis, MCP/OpenAPI beans, the storage S3 client — and the `config/props` `@Validated` records the root `AgentFlowProperties` aggregates) and
  `tooling` (build tooling — `FlywayMigrate`, `OpenApiContractTool`). Today Garage /
  S3 is an external runtime dependency.
- **External systems.** Keycloak (OIDC), the model provider, Garage / S3 object
  storage, PostgreSQL (+ pgvector / FTS), Kafka, Redis and OpenTelemetry are the
  runtime dependencies named in the system context and module map; Spring AI is
  consumed through its BOM (`gradle/libs.versions.toml`, `apps/agentflow-app/`).
  They are described as external/runtime dependencies, not app modules, so the
  architecture tests do not treat them as module edges.

---

## Related

- [`docs/README.md`](../README.md) — the documentation index (this index sits under it).
- [`docs/adr/README.md`](../adr/README.md) — the ADR register (created by `S02-16`).
- [`docs/AGENTS.md`](../AGENTS.md) — documentation conventions and the "one source of
  truth" rule.
- [`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md)
  — the target backlog (`S02-15`).

**Planned — not yet created (marked `⚠ planned`, never linked):**

- The full `storage` module implementation and its integration scenarios — the typed `agentflow.storage.*` configuration and the opt-in singleton S3 client wiring landed with `S07-06A`; the `ObjectStoragePort` contract landed with `S07-06B` (the root-package models, port, error taxonomy and contract unit suite) — [`object-storage.md`](./object-storage.md) — and the consistency/security/lifecycle policy is fixed ([`ADR-024`](../adr/ADR-024-object-storage.md), `S02-20`); the Garage adapter's `put` and `get` paths landed with `S07-06C`/`S07-06D` (`GarageS3Adapter`), `head`/`list`/`delete` with `S07-06E`, and the unified error policy with `S07-06F` (one `mapFailure` mapper for all five operations, retryable/permanent classification, request/correlation id preservation), and the storage access policy with `S07-06G` (least-privilege runtime credentials, public access not configurable, no administrative operations at the runtime credential, tenant authorization left to the consumer); the §9-equivalent integration/contract suite landed with `S07-06H` — `GarageS3AdapterIT`, the full contract scenario set against the real pinned Garage fixture (the same image the compose stack runs), with a best-effort sweep of every `it/` prefix after the run — and the observability wiring landed with `S07-06I` — the bounded `agentflow.storage.operation.*` metrics on the shared registry (operation/result labels, never a tenant/key/filename, percentiles-histogram opt-in on the latency timer) and `StorageHealthIndicator`, a bounded single-key list probe on a non-critical health group (never part of readiness/liveness) — and the developer guide landed with `S07-06J` — [`docs/storage/garage-s3.md`](../storage/garage-s3.md) — and the large-payload checkpoint path landed with `S07-07` (`workflowexecution` — the `CheckpointAdapter` large-payload path and the checkpoint key convention, both landed; see §11.1 of `object-storage.md`). The remaining Sprint 10/15 scenarios are enumerated there (`S10-02C`…`S10-02H` — document storage — landed with `S10-02C` (`DocumentService#upload` + `DocumentUploadCommitter`), `S10-02D` (`ObjectStorageDocumentPayloadStore`), `S10-02E` (`DocumentDeleteService` + `DocumentDeleteCommitter` + `DocumentCleanupScheduler`), `S10-02F` (`DocumentOrphanReconciliationService` + `DocumentOrphanSweepScheduler`), `S10-02G` (`GarageDocumentStorageOutageIT`) and `S10-02H` (`docs/storage/garage-s3.md` §10 + `docs/rag/pipeline.md` §8), and `S15-24`/`S15-25` — Garage backup/restore and network policy (the Garage chart and its runtime-credentials wiring landed with `S15-22`/`S15-23`)). The ownership boundary is in place (`S02-18`) — the module and its dependency edges (`knowledgebase → storage`, `workflowexecution → storage`) exist in the module map, with the contract in code at `S07-06B` (`config` holds the `S07-06A` config/client foundation).

No other index topic is planned beyond the items above.
