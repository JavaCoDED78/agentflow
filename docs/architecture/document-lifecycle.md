# Document Lifecycle — AgentFlow

> **Status:** Accepted
> **Owner:** `knowledgebase` — the `documents.status` state machine and its single transition service. The `ingestion` worker leases the document and publishes `document.indexed`; the `knowledgebase` `DocumentService` drives the upload (row commit + outbox enqueue, `UPLOADED`) and the delete command (`… → DELETE_REQUESTED → DELETED`, `S10-02E`).
> **Task:** `S10-01`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 10, `S10-01`) ·
> `docs/domain-glossary.md` §7 (canonical document lifecycle: `UPLOADED → QUEUED → PROCESSING → INDEXED`, with `FAILED`, `DELETE_REQUESTED`, `DELETED` and the planned `UPLOAD_PENDING`) ·
> `docs/architecture/module-map.md` (`knowledgebase` owns the `documents` table; `ingestion` indexes into it, driven through `messaging` events) ·
> `docs/architecture/events/README.md` (the `ingestion-requested` / `indexed` topics, partition key `tenantId:documentId`) ·
> `docs/architecture/error-taxonomy.md` (transient vs. permanent) and `docs/architecture/durable-execution.md` (lease / fencing).
> **Purpose:** the document-level state machine of `knowledgebase` — the set of `documents.status` values, which of them are terminal, the transitions between them, and the event or command that triggers each one with its guard condition. This is `S10-01`'s deliverable (the lifecycle diagram). The downstream code tasks implement it: the Java enum + transition service in `knowledgebase` (owned by `knowledgebase`, the document-layer mirror of the run transition service of `S05-11`) and the upload / ingestion / delete API.

---

## 1. Document states

Two lifecycle stories share the file:

- **Landed (`S10-02C`)** — the upload orchestration: the original bytes are stored and checksum-verified first (`object stored → metadata row + outbox event in one transaction → UPLOADED`), and only then is the `ingestion-requested` event enqueued. A failed upload never publishes the `ingestion-requested` event: a store failure leaves nothing committed, and a commit failure after a successful store leaves neither row nor event (best-effort object delete + logged reference; the `S10-02F` orphan sweep (landed) is the backstop). The planned `UPLOAD_PENDING` initial state is **not** persisted — `ADR-024` rule 2 forbids the reverse ("object first, then the metadata row, never the reverse"; a metadata row may never point at a missing object), so the upload flow records the sequence above instead of a row-first shape.
- **Persisted today** — the seven-state machine the `knowledgebase` / `ingestion` code actually implements: the `documents.status` CHECK and the `DocumentUploadStatus` enum, the single transition service, and the unit/integration tests that drive them.

A document is an uploaded object plus its metadata (`docs/domain-glossary.md` §7). The original bytes live in object storage under a server-generated, tenant-scoped `object_key`; the `documents` row in PostgreSQL is the source of truth for its status (`ADR-002`). Its lifecycle is
`UPLOADED → QUEUED → PROCESSING → INDEXED`, with `FAILED`, `DELETE_REQUESTED` and `DELETED` as the failure, deletion-requested and deletion-complete states, plus `UPLOAD_PENDING` as the planned initial state.

| State | Terminal | Status | Meaning |
|---|---|---|---|
| `UPLOAD_PENDING` | No | **not landed** (`S10-02C`, superseded by `ADR-024` rule 2) | Not persisted: the upload commits the row `UPLOADED` only after the object exists — a `UPLOAD_PENDING` row would point at a possibly-missing object. The landed sequence is recorded in §2 and §3. |
| `UPLOADED` | No | persisted | The object is stored in object storage and the `documents` row is committed in the same transaction as the enqueued `ingestion-requested` event — the row stays `UPLOADED` until a worker claims it. The upload API returns `202 Accepted` with this status. |
| `QUEUED` | No | persisted | The document awaits an ingestion worker to claim it. `QUEUED` is persisted only by the retry/release edges (`PROCESSING → QUEUED`, `FAILED → QUEUED`); the upload itself commits the row as `UPLOADED`. |
| `PROCESSING` | No | persisted | An ingestion worker holds the lease and is extracting → chunking → embedding → indexing. |
| `INDEXED` | **Yes** | persisted | Every chunk is indexed (pgvector + FTS). The document is ready for tenant-scoped search. |
| `FAILED` | Partial — one outgoing edge (manual retry, `FAILED → QUEUED`); no worker edge | persisted | Processing failed permanently, or a retryable failure exhausted its bounded retry budget. |
| `DELETE_REQUESTED` | No | persisted (`S10-02E`) | Deletion was requested; the document is drained (its lease is released) before the object and its chunks are physically removed. A transient object-delete failure leaves the document in this retryable state — the terminal `DELETED` is never recorded without a successful object delete. |
| `DELETED` | **Yes** | persisted (`S10-02E`) | The object was removed from object storage and its chunks deleted from PostgreSQL. |

Terminal states: `INDEXED` and `DELETED` are **absorbing** — the transition table has no outgoing edge from them. `FAILED` is absorbing for *automatic* processing (no worker-driven transition fires out of it), but it has exactly one outgoing edge: the explicit, manual retry command (`FAILED → QUEUED`, `S10-19`), plus the planned delete edge. A second command-driven transition on a document in `INDEXED` or `DELETED` is a domain error — the same guarantee the run state machine gives its terminal states.

## 2. State diagram

```mermaid
stateDiagram-v2
    direction LR
    [*] --> UPLOADED
    UPLOADED --> PROCESSING: worker.claim (lease acquired; UPLOADED and QUEUED both claimable)
    QUEUED --> PROCESSING: worker.claim (lease acquired)
    PROCESSING --> INDEXED: document.indexed (ingestion complete)
    PROCESSING --> QUEUED: retry (transient, budget not exhausted)
    PROCESSING --> FAILED: retry exhausted / permanent failure
    UPLOADED --> DELETE_REQUESTED: delete (S10-02E, landed)
    QUEUED --> DELETE_REQUESTED: delete (S10-02E, landed)
    PROCESSING --> DELETE_REQUESTED: delete (lease released — S10-02E, landed)
    INDEXED --> DELETE_REQUESTED: delete (S10-02E, landed)
    FAILED --> DELETE_REQUESTED: delete (S10-02E, landed)
    FAILED --> QUEUED: manual retry (S10-19)
    DELETE_REQUESTED --> DELETED: object + chunks removed (S10-02E, landed)
    INDEXED --> [*]
    FAILED --> [*]
    DELETED --> [*]
```

Initial upload orchestration: the original is stored and checksum-verified first — `ADR-024` rule 2 — then the `documents` row is committed as `UPLOADED` and the `ingestion-requested` event is enqueued in **one** transaction (`DocumentUploadCommitter`). The planned `UPLOAD_PENDING` initial state (row committed before the object exists) is **not** persisted: it would violate `ADR-024` rule 2, so the upload flow has no persisted in-flight state — a store failure leaves no row at all (nothing to point at, no outbox to replay) and a commit failure after a successful store leaves neither row nor event (best-effort delete + logged reference; the `S10-02F` orphan sweep (landed) reconciles the orphan). `FAILED → QUEUED` (the manual retry) is implemented — it is the one edge out of a terminal state, driven by the `retry` command, not by a worker.

A plain-language caption: *an uploaded document starts `UPLOADED` — the metadata row is committed in the same transaction as the enqueued `ingestion-requested` event (the event is the signal, not a status assignment; the row stays `UPLOADED` until a worker claims it). An ingestion worker claims it (`worker.claim`, a lease) and moves it to `PROCESSING`. `PROCESSING` ends in one of three ways — `INDEXED` when every chunk is indexed, `QUEUED` again on a bounded transient retry, or `FAILED` on a permanent failure or an exhausted retry budget. A `FAILED` document can be moved back to `QUEUED` by the explicit, manual retry command (S10-19) — the only edge out of a terminal state.* Any non-terminal or `FAILED` document can be deleted: a delete command moves it to `DELETE_REQUESTED` (releasing the lease of a `PROCESSING` document cooperatively), and once the object and its chunks are removed it completes to the terminal `DELETED`.

## 3. Transition table

Each transition below names the triggering **event/command** and the **condition** (guard) that permits it. This is the `S10-01` acceptance criterion — every transition is driven by an explicit event or command, never by an assignment, and `INDEXED` / `DELETED` are absorbing while `FAILED` has exactly one outgoing edge (the manual retry). Rows marked **planned** describe designed-but-not-yet-implemented transitions (their `S10-##` task carries the code); all other rows are implemented in `knowledgebase` / `ingestion` today.

| # | From | To | Triggering event / command | Condition (guard) |
|---|---|---|---|---|
| 1 | — | `UPLOADED` | upload orchestration — the object is stored + checksum-verified, then the row is committed in the same transaction as the outbox event | `S10-02C` (landed): the object is stored and verified under a server-generated `object_key` (see [`ADR-024`](../adr/ADR-024-object-storage.md)); the `documents` row is committed (status `UPLOADED`) and the outbox event enqueued in one transaction (`DocumentUploadCommitter`). The planned `UPLOAD_PENDING` intermediate state is not persisted — `ADR-024` rule 2 forbids a metadata row before the object exists. |
| 2 | — | — | upload failure | `S10-02C` (landed): object-store/verification failure — nothing is committed, nothing is enqueued, the error propagates; no row exists to point at. A DB commit failure after a successful store leaves neither row nor event (best-effort object delete + logged reference; the `S10-02F` orphan sweep (landed) reconciles the orphan). |
| 3 | `UPLOADED` | `PROCESSING` | `worker.claim` (event; the ingestion worker leases the document) | A worker atomically claims a `UPLOADED` (or `QUEUED`) document and receives `lease_owner`, `lease_until` and an incremented `lease_epoch`; tenant ownership is re-checked against PostgreSQL (invariants 1/2). Applied through `knowledgebase`'s single transition service — the worker never sets status directly. (`QUEUED → PROCESSING` is the same edge; `QUEUED` persists only via the retry/release edges below.) |
| 4 | `PROCESSING` | `INDEXED` | `document.indexed` (event; the ingestion worker publishes it) | Every chunk was persisted (page refs, `content_hash`, `embedding`, `pipeline_version`) with the tenant filter, and the `indexed` event payload carries `status = INDEXED`. `knowledgebase` applies the transition when it consumes the event through its inbox (deduplicated). |
| 5 | `PROCESSING` | `QUEUED` | retry — the worker releases the lease on a transient failure | The failure is a retryable transient class and the retry count is below the document retry policy's `maxAttempts`; the lease is released. At-least-once redelivery: a duplicate `ingestion-requested` is deduplicated (inbox, same transaction as the business change) and never re-drives the document (S10-13 idempotency keyed by `tenant_id + sha256 + pipeline_version`). |
| 6 | `PROCESSING` | `FAILED` | retry exhausted / permanent failure | A permanent failure (unsupported MIME, corrupt/encrypted PDF beyond partial success, embedding-dimensionality mismatch — the `S10-08` error code), or a transient failure with `retry_count >= maxAttempts`. Permanent classes go straight to `FAILED` (invariant 12 / error taxonomy). |
| 7 | `FAILED` | `QUEUED` | manual retry command (`retryFailed`, `S10-19`) | The caller (a human or a runbook) holds the permission for this tenant-scoped document; the document exists and is tenant-owned and is in the `FAILED` state (a cross-tenant or non-`FAILED` target is indistinguishable / a `400`). The release and the re-enqueued `ingestion-requested` event commit in one transaction. |
| 8 | `UPLOADED` / `QUEUED` / `PROCESSING` / `INDEXED` / `FAILED` | `DELETE_REQUESTED` | `delete` (command; the deletion path — `DocumentDeleteService`, `S10-02E`) | **landed** (`S10-02E`): the caller holds the permission for this tenant-scoped document; another tenant's document and a missing one are indistinguishable (`404`). From `PROCESSING` the lease is released cooperatively (`transitions.requestDeletion` — the guarded conditional `UPDATE` re-checks the status and releases no lease in the table: the stale worker write affects zero rows) and any in-flight indexing is abandoned without overwriting a completed result (like the run cancellation that preserves completed steps). |
| 9 | `DELETE_REQUESTED` | `DELETED` | object + chunks removed | **landed** (`S10-02E`): the object is deleted from object storage first (idempotent delete — `ALREADY_ABSENT` is a success, see [`ADR-024`](../adr/ADR-024-object-storage.md)); on a transient failure the document stays in `DELETE_REQUESTED` (the retryable cleanup state) and the automatic cleanup sweep re-drives it — the terminal `DELETED` is never recorded without a successful object delete. The chunks are removed (tenant-scoped) and the `documents.status` flips to `DELETED` in the **same** transaction as the `DELETE` audit row (`DocumentDeleteCommitter`, `ADR-025`). `DELETED` is absorbing. |

Note on transition 3: the upload API commits the row as `UPLOADED` and enqueues the `ingestion-requested` outbox event in one transaction — the row stays `UPLOADED` until a worker claims it (`UPLOADED → PROCESSING`). `QUEUED` is persisted only by the two retry/release edges (rows 5 and 7); it is never assigned by the upload itself.

### Design notes on the transitions

- **Deletion is two-phase and one-way.** Deletion never completes instantly; it first moves to `DELETE_REQUESTED` (a visible "deletion in flight" signal, and the drain point for a `PROCESSING` document) and then to the terminal `DELETED`. `DELETE_REQUESTED` has a single outgoing edge (`→ DELETED`); there is no un-delete in the MVP, so a requested-deletion document is final — the mirror of the run's `CANCEL_REQUESTED → CANCELLED`.
- **A `PROCESSING` delete drains cooperatively.** Releasing the lease lets the worker stop; an already-completed chunk set is never overwritten mid-write (the row's `version` is the optimistic lock, `lease_epoch` the fencing token, invariant 4). The partial result of an abandoned indexing is preserved as a diagnostic (error code, page count, extracted char count — `S10-08`), never re-indexed.
- **`INDEXED` and `DELETED` are absorbing.** Guards 3–9 list no transition out of `INDEXED` or `DELETED`; the enum models them as terminal, so a second transition on the same document is a domain error — the same guarantee the run state machine gives `SUCCEEDED`/`FAILED`/`CANCELLED` (`S05-10`). `FAILED` is absorbing for *automatic* work: the worker never transitions out of it. It has exactly one outgoing edge, the manual retry command (`FAILED → QUEUED`, `S10-19`), which is driven by the caller, not by a worker.
- **Retry is bounded, and the backward edges are the only re-drives.** The worker-side transient retry edge (`PROCESSING → QUEUED`) and the human-command manual retry edge (`FAILED → QUEUED`) are the only backward edges; a document can revisit `QUEUED`, but each `QUEUED → PROCESSING` is a fresh lease, fenced by `lease_epoch`. Each `PROCESSING` outcome that exhausts the retry budget moves the document to `FAILED` — the worker cannot loop forever.
- **Idempotent redelivery.** Because delivery is at-least-once (invariant 3), the same `ingestion-requested` can arrive more than once; the inbox dedups it in the same transaction as the business change, so a duplicate never restarts or duplicates indexing (S10-13). The manual retry command (`S10-19`) enqueues a *fresh* event (a new event id), so a re-drive is never mistaken for a redelivery of the original request.

## 4. Interaction with the wider system

- **State changes through one service.** Every document transition is applied by `knowledgebase`'s single transition service — a conditional update (`UPDATE documents SET status = :new, version = version + 1, lease_owner = :leaseOwner, lease_until = :leaseUntil WHERE id = :id AND tenant_id = :tenantId AND status = :expected`) whose zero-row outcome is a `409 Conflict` (optimistic lock / stale owner) plus one append-only record, in the same transaction (`ADR-002`…`ADR-004`). A controller or Kafka listener never sets the status directly (`S05-11`).
- **Each transition is a durable, observable fact.** A transition appends an append-only audit record (the `audit` module) and is visible on `GET /api/v1/documents/{documentId}` and its history, so a document's status can be replayed (the run-equivalent of the `workflow_events` replay, `S05-09`). `tenantId` and the document id appear only in traces/logs, never in metric labels (invariant 9).
- **Lease and fencing govern the working transitions.** Only the current lease owner may move a document out of `QUEUED`/`PROCESSING` (`lease_epoch` check on every write, `durable-execution.md`). A stale worker's `PROCESSING → INDEXED` / `PROCESSING → FAILED` is fenced.
- **The worker and the transition owner are separate.** The `ingestion` worker leases the document, indexes it, and publishes `document.indexed` — it never writes `documents.status`. `knowledgebase` consumes `document.indexed` (deduplicated via its inbox) and applies `PROCESSING → INDEXED`. The upload (row commit + outbox enqueue, `UPLOADED`) and the delete command (`… → DELETE_REQUESTED`, then `DELETE_REQUESTED → DELETED`) are also `knowledgebase` `DocumentService` operations, so the status machine has exactly one writer per event (`knowledgebase`).
- **Idempotent indexed event.** A redelivered `document.indexed` is deduplicated; a second one is a no-op on an already-`INDEXED` document (the terminal state is absorbing).
- **Retry and classification** follow the error taxonomy (invariant 12): only transient classes route through `PROCESSING → QUEUED`; permanent classes go straight to `FAILED`. The document parsing error codes (`S10-08`) live in `ingestion` — `CORRUPT`, `ENCRYPTED` (S10-07) and the wall-clock `TIMEOUT` (S14-10, the bounded parser's classification of an extraction that exceeds `agentflow.ingestion.max-extraction-seconds`) are all permanent classes that route straight to `FAILED`.

## 5. Related

- **Run state machine** — the analogous run-level machine is in [`run-state-machine.md`](run-state-machine.md) (`S05-01`); the two share the same one-transition-service, lease/fencing, absorbing-terminal and two-phase-cancellation shape.
- **Step states** — the analogous step-level state machine is documented in [`step-state-machine.md`](step-state-machine.md).
- **Events catalog** — the `ingestion-requested` / `indexed` topics that drive the `QUEUED` / `INDEXED` transitions are in [`events/README.md`](events/README.md).
- **Durable execution** — lease, heartbeat and fencing are in [`durable-execution.md`](durable-execution.md).
- **The downstream code** — the Java enum and transition service (`knowledgebase.domain` / `knowledgebase.application`, DB-free, unit tested), the upload orchestration (`knowledgebase.application.DocumentService` + `DocumentUploadCommitter`, `S10-02C`; the `web` controller is a follow-up, S10-06), the ingestion worker (`ingestion.worker`, S10-13) and the delete path (`knowledgebase.application.DocumentDeleteService` + `DocumentDeleteCommitter` + `DocumentCleanupScheduler`, `S10-02E`) and the orphan reconciliation (`knowledgebase.application.DocumentOrphanReconciliationService` + `DocumentOrphanSweepScheduler`, `S10-02F` — bounded reconciliation of the document-originals prefix: an object with no tenant-scoped row, or a `DELETED` row whose object was never actually removed, is deleted after the grace period; retained/in-flight/young objects are never deleted, every decision is audited, and the pass is dry-run by default) are implemented. This document is the design they implement.
