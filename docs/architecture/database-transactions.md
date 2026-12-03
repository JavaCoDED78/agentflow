# Database Transactions — Transaction Boundaries & the Transaction Manager — AgentFlow

> **Status:** Accepted
> **Owner:** engineering (cross-cutting — the persistence layer's transaction contract)
> **Task:** `S03-20`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 3, `S03-20`) ·
> `docs/architecture/database-configuration.md` (the DataSource contract) ·
> `docs/architecture/database-conventions.md` (schema conventions) ·
> `docs/architecture/database-migrations.md` (migrations) ·
> `ADR-009` (single persistence approach) · `ADR-004` (transactional outbox) ·
> `ADR-003` (at-least-once + idempotency) · root `AGENTS.md`
> (invariants 3, 4, 6, 11) · `docs/architecture/module-api.md`

---

## Why this document

A persistence boundary that is too wide holds a pooled connection for the
duration of whatever it covers; one that is too narrow leaves related state
half-committed. The contract in this document answers the four questions a
use case has to answer before writing a line:

1. **Where does the transaction start and stop?** (the application service, not
   the repository — the repository is a plain SQL-issuing object)
2. **What commits atomically with what?** (a business write and its audit row;
   a run and its outbox row — Sprint 6)
3. **What never happens inside a transaction?** (LLM, HTTP, Kafka network
   calls, long file processing)
4. **Which operations are safe to retry?** (idempotency keys and conditional
   updates — invariant 6)

It fixes the single transaction manager for the chosen persistence approach
(Spring Data JDBC) and states the rules the transactional application services
follow. It is the single source of truth; the service classes, the
`DatabaseConfiguration` bean and the integration suites are the implementation.

---

## The single transaction manager

One `PlatformTransactionManager` — a `DataSourceTransactionManager` over the
shared Hikari pool — is created in `DatabaseConfiguration` and is shared by
every module. It is declared explicitly next to the pool it wraps rather than
left to Boot's `DataSourceTransactionManagerAutoConfiguration`, so the selection
is pinned in code and visible in the diff. Boot's auto-configuration stands
aside when a `PlatformTransactionManager` bean already exists.

```java
@Bean
public PlatformTransactionManager transactionManager(DataSource dataSource) {
  return new DataSourceTransactionManager(dataSource);
}
```

Guarantees:

- **Exactly one manager** for the application. There is no `REQUIRES_NEW` or
  `NESTED` anywhere in the codebase; a nested transaction is only ever
  introduced with an explicit ADR.
- **The manager is conditional** on `agentflow.database.enabled=true` (the same
  guard as the pool), so an application booting without a database has no
  transaction manager at all and every `@Transactional` use case answers `503`.
- **The manager is never recreated** per request. It is a singleton bean.

---

## Where the boundary lives

The **application service** declares the boundary with `@Transactional`; the
repositories are plain, transaction-agnostic SQL issuers. No repository-internal
`@Transactional` defines a unit of work — a repository's methods join the
ambient transaction the service started (`PROPAGATION_REQUIRED`, the default).
A repository declares `@Transactional` only when it performs a multi-statement
write on its own (e.g. `WorkflowVersionRepository.create` inserts a version row;
it joins the caller's transaction rather than starting one).

```java
@Transactional                        // write use case — commits or rolls back together
public WorkflowDefinition createDefinition(...) { ... }

@Transactional(readOnly = true)       // query use case — a read-only transaction
public WorkflowDefinitionPageDto listDefinitions(...) { ... }

@Transactional                        // transition / activate — immutable after commit
public WorkflowVersionDto activateVersion(...) { ... }
```

`readOnly = true` on a query method tells the connection to run under a
read-only statement (and marks the transaction as immutable) — it costs no extra
round-trip and, unlike a default transaction, makes the no-write intent
visible in the diff.

### What never happens inside a transaction

A DB transaction must not span:

- LLM calls (provider adapters),
- HTTP/HTTPS calls (tool execution, outbound integrations),
- Kafka produce / consume callbacks,
- long file processing (extraction, chunking, embedding, tool downloads),
- any other network or I/O with unbounded latency.

The safe patterns:

- **stage + commit + call out** — the use case writes intent (e.g. the outbox
  row, the run row) in one short transaction, then calls out in a second,
  non-transactional step (the outbox poller, a worker callback);
- **call out + short commit** — the external call happens first, the short
  transaction records the outcome (e.g. an LLM attempt persisted before the
  call — invariant 6). Only an idempotent, compensatable action may be retried
  after a commit gap.

The workflowdefinition module contains no external collaborator on either
side of its transaction: graph parsing, validation and serialization are pure
in-memory CPU work (bounded by `agentflow.workflows.max-graph-bytes`), which is
allowed inside the transaction. Validation failure happens **before** any write
(the create gate: parse → validate → size-bound → checksum → insert).

---

## Atomicity and what commits together

A use case that writes two or more rows in one transaction commits **only if
every write succeeds**, and rolls back **completely** if any one fails:

| Use case | Atomic unit | Rollback on failure |
|---|---|---|
| `WorkflowDefinitionService.createDefinition` | definition row + `CREATE` audit row | the insert rolls back; no definition is created without its audit trail |
| `WorkflowVersionService.createVersion` | version row + `CREATE` audit row | the insert rolls back |
| `WorkflowVersionService.activateVersion` | version transition + `ACTIVATE` audit row | the transition rolls back |
| `RunService.createRun` (Sprint 6) | run row + outbox event row | the run rolls back |
| `WorkflowDefinitionService.updateMetadata` | the optimistic-locked metadata update | n/a (single conditional statement) |

The audit sink (`AuditService`) **does not** open its own transaction — it is
required to commit in the caller's ambient transaction. An audit write that
fails propagates unchanged (the exception type is not remapped): the caller's
transaction rolls back and the API answers the same error as the write that
would have persisted, rather than a misreported `409` or `503`.

### The audit-failure contract (S03-20 hardening)

`createDefinition` catches only the unique-constraint violation from the
repository insert — the one write-side failure that legitimately maps to
`409 CONFLICT`. Any other exception (including an audit-side
`DataIntegrityViolationException`) propagates unchanged and rolls the insert
back. This is deliberate:

- a name conflict is a **permanent, correct** `409` (the tenant owns a
  same-named definition);
- an audit failure is an **infrastructure** error and must not be presented to
  the client as a conflict.

Verification: `WorkflowDefinitionTransactionIT` — definition + audit row commit
together; a failed audit write leaves neither row on rollback; a version
insert rolls back with its audit write; the stale-writer race converges to one
success and one conflict.

---

## Races: optimistic locking + unique constraints

The database is the final authority — application locks are never the
mechanism.

- **Unique constraints** enforce the `(tenant_id, name)` definition name and the
  `(workflow_id, version)` version number (`ADR-009`, schema conventions). A
  lost race on a unique constraint is a `409`, never a silent overwrite.
- **Optimistic locking** on `workflow_definitions.version`: every metadata
  update is a conditional `UPDATE … WHERE id = ? AND tenant_id = ? AND status = ?
  AND version = ?` — a zero-row outcome is a stale reader and surfaces as
  `ConflictException` (→ `409`), never a silent overwrite (invariant 4).
- **State changes only through the state machine** (invariant 4): the version
  lifecycle `DRAFT → ACTIVATED` is a single conditional update; a zero-row
  outcome is a permanent `409` (not a retryable error).
- The repository-level `updateMetadata` loop and the concurrent-writer test
  prove exactly one of two racing writers wins; the loser gets a conflict.

---

## Outbox transaction boundary (S06 compatibility)

The full outbox implementation lands in Sprint 6 (ADR-004,
`docs/architecture/durable-execution.md`). The contract this module already
follows, and that the S06 outbox implementation must preserve:

- **The business write and the outbox row commit in one transaction** — the
  `OutboxService` participates with `PROPAGATION_REQUIRED` (joins the caller's
  transaction), never `REQUIRES_NEW`, and the publish step happens only after a
  durable commit.
- **The boundary never spans the publish.** The polling/publisher thread reads
  `PENDING` events, publishes to Kafka, and marks them published in its own
  transaction — a publish failure does not roll back the business write; the
  event is redelivered (at-least-once, invariant 3).
- **The audit-write contract (below) is preserved**: the outbox boundary is
  identical in shape to the audit boundary — the related write and its scope
  record commit together or roll back together.

---

## What is idempotent (safe to retry)

Retries are safe only where the operation is idempotent — the same operation
repeated returns the same result, with neither a second write nor a duplicate
audit/outbox row:

| Operation | Retry-safe? | Behaviour on repeat |
|---|---|---|
| Reads (`listDefinitions`, `getDefinition`, `getVersion`, `getActiveVersion`, `loadGraph`) | always | re-read, return current state |
| `activateVersion` | **yes** (state) | a repeat returns the already-activated immutable version and records no second audit row |
| `createDefinition` | **no** (unique constraint) | a repeat under the same name is a `409` (the constraint fires); a repeat under a different name creates a new draft |
| `createVersion` | **no** (no idempotency key) | a repeat creates a new draft — the client must not treat a lost-response retry as a failure; a client that needs deduplication must scope its own key (the create-run surface does) |
| `updateMetadata` | **no** (optimistic lock) | a stale repeat is a `409` |
| `createRun` (Sprint 6) | **yes** (Idempotency-Key) | a repeat with the same payload returns the original run; a repeat with a different payload is a permanent `409` |

The workflowdefinition surface does **not** carry the `Idempotency-Key` contract
of `POST /api/v1/runs` today — the keyed idempotency contract is a S06 property
of the run creation path. If a keyed definition (or version) create is added,
the contract will be the same: same payload → return the original; different
payload under the same key → `409`. Until then, callers must treat
`createDefinition` / `createVersion` as best-effort, one-shot, non-idempotent
mutations.

---

## Verification

| Check | Command |
|---|---|
| Compile + unit + architecture + spotless | `./gradlew check` |
| Read-only / transaction boundary pinning | `./gradlew :apps:agentflow-app:test --tests '*WorkflowDefinitionServiceTest' --tests '*WorkflowVersionServiceTest' --tests '*DatabaseConfigurationTest'` |
| Commit/rollback atomicity + stale-writer race | `./gradlew :apps:agentflow-app:integrationTest --tests '*WorkflowDefinitionTransactionIT'` |
| No transaction wraps external calls (code inspection) | the transactional path performs only pure in-memory work — no collaborator with network / file I/O |

## References

- [`database-configuration.md`](./database-configuration.md) — the pool contract (unchanged)
- [`database-conventions.md`](./database-conventions.md) — schema conventions
- [`database-migrations.md`](./database-migrations.md) — migrations
- [`durable-execution.md`](./durable-execution.md) — workflow/run durability, outbox (Sprint 6)
- [`module-api.md`](./module-api.md) — public API surfaces (where the services live)
- [`ADR-009`](../adr/ADR-009-single-persistence-spring-data-jdbc.md) — single persistence approach
- [`ADR-004`](../adr/ADR-004-transactional-outbox.md) — transactional outbox
- [`ADR-003`](../adr/ADR-003-at-least-once-idempotency.md) — at-least-once + idempotency
