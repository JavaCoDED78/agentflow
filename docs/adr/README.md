# `docs/adr/` — architecture decision records

Architecture decision records (ADRs) follow the Context → Decision → Alternatives
→ Consequences → Status pattern. Statuses are `Proposed`, `Accepted`,
`Superseded`, `Deprecated`. A superseded ADR is not deleted; it links to its
successor. The full cross-referencing register is completed in **S02-16**; each
ADR below links to its record.

This folder is the **ADR register** (`docs/adr/README.md`) plus one file per
decision. The register is the single source of truth for *which decisions exist,
what status each has, and how they relate*; the individual ADR files hold the
reasoning. The architecture index (`docs/architecture/README.md`) links back from
each standing constraint to its ADR, so a reader travels between the two.

## ADR register

| ID | Title | Date | Task | Status |
|---|---|---|---|---|
| [`ADR-001`](ADR-001-modular-monolith.md) | Modular monolith first | 2026-10-20 | S02-05 | Accepted |
| [`ADR-002`](ADR-002-postgresql-source-of-truth.md) | PostgreSQL is the source of truth for workflow state | 2026-10-20 | S02-06 | Accepted |
| [`ADR-003`](ADR-003-at-least-once-idempotency.md) | At-least-once delivery + idempotency | 2026-10-20 | S02-06 | Accepted |
| [`ADR-004`](ADR-004-transactional-outbox.md) | Transactional outbox between PostgreSQL and Kafka | 2026-10-20 | S02-06 | Accepted |
| [`ADR-005`](ADR-005-versioned-workflow-dsl.md) | Versioned workflow DSL with no arbitrary code | 2026-10-25 | S03-09 | Accepted |
| [`ADR-006`](ADR-006-untrusted-planner.md) | The model is an untrusted planner, never an authorization authority | 2026-10-25 | S09 | Accepted |
| [`ADR-007`](ADR-007-tenant-isolation.md) | Tenant isolation by default | 2026-10-25 | S04-07 | Accepted |
| [`ADR-008`](ADR-008-database-migrations.md) | Single migration tool: Flyway | 2026-10-21 | S03-01 | Accepted |
| [`ADR-009`](ADR-009-single-persistence-spring-data-jdbc.md) | Single persistence approach — Spring Data JDBC | 2026-10-22 | S03-08 | Accepted |
| [`ADR-010`](ADR-010-audit-workflow-definition-mutations.md) | Audit dependency from workflowdefinition to audit | 2026-10-25 | S04-12 | Accepted |
| [`ADR-011`](ADR-011-workflow-run-lease.md) | Workflow run lease, heartbeat and recovery (fencing) | 2026-11-02 | S07-01 | Accepted |
| [`ADR-012`](ADR-012-local-tenant-default-bypass.md) | The local-skeleton tenant default is a documented, removable tenant-isolation bypass → ADR-026 | 2026-11-02 | S03-13 / S03-14 / S04-05 / S04-10 | Superseded |
| [`ADR-013`](ADR-013-s3-object-storage-garage.md) | S3-compatible object storage: Garage for the local stack | 2026-10-18 | S01-15 | Accepted |
| [`ADR-014`](ADR-014-provider-port.md) | The AI provider is accessed behind a neutral application port | 2026-11-07 | S09-01 | Accepted |
| [`ADR-015`](ADR-015-knowledgebase-outbox-edge.md) | knowledgebase enqueues ingestion through the transactional outbox (its only `messaging` edge) | 2026-11-11 | S10-06 | Accepted |
| [`ADR-016`](ADR-016-ingestion-ai-embedding-edge.md) | ingestion embeds chunks through the `ai` embedding port (arrow 19) | 2026-11-12 | S10-12 | Accepted |
| [`ADR-017`](ADR-017-tool-risk-classification.md) | Tool risk classification is a closed, deny-by-default vocabulary owned by the catalogue | 2026-11-14 | S11-01 | Accepted |
| [`ADR-018`](ADR-018-workflowexecution-audit-edge.md) | The approval decision is audited through a new `workflowexecution -> audit` compile edge | 2026-11-14 | S11-04 | Accepted |
| [`ADR-019`](ADR-019-mcp-streamable-http-transport.md) | MCP transport and client/server compatibility: Streamable-HTTP on the stable Spring AI 2.0.x line | 2026-11-15 | S11-07 | Accepted |
| [`ADR-020`](ADR-020-shared-redaction-in-common.md) | Centralised secret redaction is a shared primitive in `common`, consumed by `observability`, `audit` and `messaging` | 2026-11-18 | S12-09 | Accepted |
| [`ADR-021`](ADR-021-redis-role.md) | Redis is a helper component: cache, rate-limit state and short-lived coordination only — correctness never depends on it | 2026-11-19 | S02-17 | Accepted |
| [`ADR-022`](ADR-022-messaging-audit-edge.md) | The DLQ inspection audit is written through a new `messaging -> audit` compile edge (operator family `READ`/`DLQ`) | 2026-11-19 | S12-11 | Accepted |
| [`ADR-023`](ADR-023-service-identity-worker-actor.md) | The durable worker runs under one stable service-principal actor (`agentflow-worker`); the requester stays on the run | 2026-11-26 | S07-18 | Accepted |
| [`ADR-024`](ADR-024-object-storage.md) | Object Storage: PostgreSQL owns metadata/ownership, Garage owns bytes — tenant-scoped keys, no public buckets, runtime/admin credential separation, no transactional link, bounded retry + compensation + orphan reconciliation, consumer-owned retention | 2026-11-27 | S02-20 | Accepted |
| [`ADR-025`](ADR-025-knowledgebase-audit-edge.md) | The document deletion is audited through a new `knowledgebase -> audit` compile edge (`DELETE` verb / `DOCUMENT` resource) | 2026-11-29 | S10-02E | Accepted |
| [`ADR-026`](ADR-026-tenant-context-http-edges.md) | The tenant is resolved from the verified `TenantContext` at every business endpoint — `workflowdefinition -> identity` / `workflowexecution -> identity` / `knowledgebase -> identity` / `messaging -> identity` / `common -> identity` and `common -> workflowexecution` — and the `agentflow.local.*` local-skeleton default is removed (supersedes ADR-012) | 2026-11-29 | S04-10 follow-up | Accepted |
| [`ADR-027`](ADR-027-dependency-cve-fixes.md) | Bounded dependency CVE-fix pass for the security gate: Spring Boot 4.1.3, Tika 3.2.2, explicit transitive constraints (swagger-core-jakarta 2.2.56 / lz4 1.11.4 / snappy 1.1.10.9 / bouncycastle 1.85), legacy non-jakarta swagger-annotations excluded from spring-ai-openai — no waivers, registry stays empty | 2026-12-01 | S14-11 follow-up | Accepted |
| [`ADR-028`](ADR-028-postgresql-kubernetes.md) | PostgreSQL in Kubernetes: CloudNativePG — operator in a dedicated namespace, database in a separate infrastructure namespace, single-instance local profile vs opt-in ha-test overlay, version pinning with the pgvector verification gate, plugin-based backup path (not the deprecated in-core barmanObjectStore) | 2026-12-03 | S02-22 | Accepted |
| [`ADR-029`](ADR-029-postgresql-bootstrap-roles-credentials.md) | PostgreSQL bootstrap: distinct consumer roles (`agentflow_migrator` DDL / `agentflow_app` runtime) declared declaratively via `Database` + `DatabaseRole`, passwords out of band in Kubernetes Secrets, grants applied out of band (the Database CRD has no permissions field), rotation via Secret-replacement runbook | 2026-12-04 | S15-29 | Accepted |
| [`ADR-030`](ADR-030-kafka-kubernetes.md) | Kafka in Kubernetes: Strimzi and KRaft — operator in a dedicated namespace, KRaft-only cluster (no ZooKeeper) in a separate infrastructure namespace, local single-node vs opt-in ha-test vs documented prod-like topology, pinned Kafka 4.3.1 broker image, internal TLS + SCRAM-SHA-512 + ACL security path, GitOps-protected stateful resources, Git-restore + replay DR policy (PVC snapshots are not backups) | 2026-12-06 | S02-23 | Accepted |
| [`ADR-031`](ADR-031-step-reclaim-reconciliation.md) | Re-claim reconciliation of orphaned in-flight steps: step transitions `RUNNING → PENDING` / `READY → PENDING`, fenced on the re-claiming owner's `lease_epoch`, killed attempt concluded `INCOMPLETE`, idempotent, code-only (no migration) | 2026-12-13 | S16-04 | Accepted |
| [`ADR-032`](ADR-032-step-retry-redrive.md) | Re-drive of elapsed retry backoffs: drive-loop trigger `reconcileDueRetries` after re-claim (event `step.retry-due`), per-step deadline column `workflow_step_runs.next_action_at` (migration `V3_3_33`, no index), fenced lease release after a quiescent non-terminal drive, no per-step attempt cap (the per-run retry budget bounds) | 2026-12-13 | S16-20 | Accepted |
| [`ADR-033`](ADR-033-single-trace-continuity.md) | Single-trace continuity across the worker boundary: persist the run's effective request traceparent (`workflow_runs.request_traceparent`, migration `V3_3_34`, no index — the incoming header, else the folded-in active server span) and restore it as the worker step-span parent via `MessagingTracing.parentContext`; one continuous trace per run, DB-polling drive model preserved | 2026-12-14 | S16-21 | Accepted |
| [`ADR-034`](ADR-034-event-aggregate-type-vocabulary.md) | Envelope aggregateType vocabulary: the pattern admits underscores so the catalogue `workflow_run` passes and the fixtures mirror the producer literals — a compatible widening, `schemaVersion` unchanged | 2026-12-17 | S16-10 | Accepted |
| [`ADR-035`](ADR-035-problem-details-compile-edges.md) | Shared error-taxonomy compile edges: web controllers reference `common`'s `ProblemDetails` for RFC 9457 contract documentation; `workflowdefinition` + `knowledgebase` gain the `common` edge | 2026-12-17 | S16-10 | Accepted |

## Statuses

Each ADR carries one of the four statuses in its header (and in the register
table). The status is the only field that changes without a new ADR *file* — the
lifecycle below governs how and when it changes.

- **Proposed.** The decision has been drafted and linked from a task but has not
  yet been reviewed and accepted. A `Proposed` ADR is a candidate; its decision
  must not yet be cited as architecture in the constraints list. Real ADRs should
  not stay `Proposed` for long — review quickly.
- **Accepted.** The decision is ratified and in force. Accepted ADRs are the ones
  referenced from the architecture index's *Current architectural constraints*
  and enforced by the architecture tests. This is the normal state for a settled
  core decision.
- **Superseded.** A later ADR made this one obsolete. The file is **not deleted**
  and keeps its original history; it records `Supersedes` (what it replaced) in
  its header and is linked *from* the successor's `Supersedes` field. Use it for a
  settled decision that was later replaced by a clearly better one (for example a
  first cut, then corrected). The register marks it `Superseded` with the
  successor's ID in the title cell.
- **Deprecated.** The decision is no longer recommended and is on a path to be
  retired, but there is no clean successor yet. Between `Deprecated` and
  `Superseded`: `Superseded` names a concrete successor; `Deprecated` means no
  successor exists yet and the change is tracked separately. Never delete a
  `Deprecated` ADR.

## Lifecycle

```text
Proposed ──review──▶ Accepted ──later decision──▶ Superseded
                          │
                          └─────────────────────────▶ Deprecated (retire path)
```

1. **Create.** Copy [`000-template.md`](000-template.md) to
   `docs/adr/ADR-NNN-<slug>.md` with the next free `NNN` (never reuse a number).
   Set **Status** to `Proposed`. An ADR is required for a decision with lasting,
   cross-module consequences — a new inter-module dependency, bypassing the BOM,
   a persistence/migration change, a new workflow node type or tool risk class, or
   relaxing an invariant (see the template's *When to write an ADR*).
2. **Accept.** After review, set **Status** to `Accepted` and add a row to this
   register (ID, title, date, task, status). Only an `Accepted` ADR may be cited
   from the architecture index's constraints.
3. **Supersede.** Never edit an accepted ADR in place. Add a **new** ADR whose
   `Supersedes` points at the old one; set the old ADR's **Status** to
   `Superseded` and its `Superseded by` to the successor. Keep both files.
4. **Deprecated.** When a decision is no longer recommended but has no clean
   successor, set **Status** to `Deprecated` and note the retire path; do not
   delete it.

Every status change is recorded in this register and, where the ADR is a standing
constraint, in the architecture index — in the same PR as the ADR that caused it.

## Marking superseded decisions

A superseded ADR is a historical record, not a lost one. To mark one:

1. Create the successor ADR (`ADR-NNN-<slug>.md`) and record in its header
   `Supersedes: ADR-0XX`. Set it to `Accepted` once reviewed.
2. In the superseded ADR (`ADR-0YY`), set **Status** to `Superseded`, add
   `Superseded by: ADR-NNN`, and point any prominent references at the successor
   while keeping the old body for context.
3. In this register, change the row's **Status** to `Superseded` and add
   `→ ADR-NNN` to the title cell so a reader sees the replacement at a glance.
4. Update the architecture index's constraint list if the old ADR is no longer a
   standing constraint — it moves out of *Current architectural constraints*.

The invariant is simple: an accepted ADR is never rewritten, and a superseded
record always resolves to its successor.

### Template

New ADRs start from [`000-template.md`](000-template.md): the header metadata
(`Status`, `Date`, `Task`, `Supersedes`), the `Context` → `Decision` →
`Alternatives considered` → `Consequences` sections, the rules for *when an ADR
is needed*, and the copy-paste register steps. See the pitfall in `docs/adr/`
about one ADR per referenced number.

Scaffolded in **S01-03**. `ADR-001 (Modular monolith first)` is added in **S02-05**; the
consistency/core ADRs (`ADR-002`…`ADR-007`) follow in **S02-06 – S04-07**, the migration and
persistence ADRs (`ADR-008`…`ADR-010`) in **S03-01 – S04-12**, and the durable-execution lease
ADR (`ADR-011`) in **S07-01**.
