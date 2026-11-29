# AGENTS.md — `knowledgebase`

> **Owner:** `knowledgebase` — document metadata, access policy, tenant/ACL-filtered chunk search and citations.
> **Applies:** `S02-07` — package-by-feature skeleton for this module.
> **Authority:** `docs/architecture/module-map.md` (owners + dependency direction) and
> `docs/architecture/module-api.md` (public-API boundary). They are the single source of truth;
> this file restates the essentials only.

## Responsibility

document metadata, access policy, tenant/ACL-filtered chunk search and citations.

## Document upload validation (`S10-03`)

`knowledgebase` owns the accept/bound checks the upload API (`POST /v1/documents`) runs before a single
byte is written to object storage and before a single `documents` row is committed. It is DB-free (no
`DataSource` / storage dependency) and safe to call from an early API:

- [`application.DocumentUploadValidator`](application/DocumentUploadValidator.java) drives the
  reject-before-persist checks — filename → content type → size → magic bytes → media duration →
  SHA-256 checksum — and every rejection is one `DocumentUploadValidationException` (the HTTP layer maps
  it to a `400`); the payload bytes are never written by this call.
- [`domain.DocumentContentType`](domain/DocumentContentType.java) is the **closed** allowlist (rejects
  anything not on it — an untrusted header cannot expand the surface) and verifies the real leading bytes
  (`matches`). [`domain.FileNameSanitizer`](domain/FileNameSanitizer.java) strips any path/traversal to a
  bare base name so the filename can never become an object path. [`domain.MediaDuration`](domain/MediaDuration.java)
  decodes the WAV duration. [`domain.DocumentUploadLimits`](domain/DocumentUploadLimits.java) is the
  immutable domain view of the three configured limits. [`domain.DocumentUploadStatus`](domain/DocumentUploadStatus.java)
  is the upload lifecycle state.
- The limits bind from `agentflow.upload.*` (`config.AgentFlowProperties.Upload`); `knowledgebase.application.config.DocumentUploadConfiguration`
  wires the validator, following `ToolExecutionConfiguration`.

The upload API, the storage client, the `documents` schema (`S10-05`) and the ingestion worker are
separate; this layer only validates, it owns no row.

## Document originals storage (`S10-02B`)

`knowledgebase` owns the document-originals storage path on top of the provider-neutral `ObjectStoragePort`
(`storage` module, contract `S07-06B`):

- [`application.DocumentObjectStorageService`](application/DocumentObjectStorageService.java) is the
  storage adapter for the document originals: it takes the verified tenant, the server-issued
  `documentId`, the optimistic-lock row `version` and the streamed payload — never a bucket, key or
  client filename (a client-supplied key is a contract violation, `ADR-024` rule 6) — and returns the
  verified `ObjectReference` (bucket, key, content type, size, computed SHA-256). It generates the
  tenant-scoped key through the [`domain.DocumentObjectKey`](domain/DocumentObjectKey.java) builder
  (`documents/<tenantId>/<documentId>`), stamps the row `version` as the bounded metadata marker
  `document.version`, transfers the stream to the `ObjectStoragePort` (never the adapter) and fails
  loudly at call time on an absent port. The caller's stream stays caller-owned; the declared
  `sha256` is verified against the computed digest before the reference is returned — a mismatch or a
  storage failure propagates as a typed exception (`ObjectStorageException`, `IllegalStateException`),
  never a plausible reference.
- The orchestration that wires the validator (`S10-03`) + this service + the `documents` row
  (`S10-02C`) is deliberately separate — this layer stores bytes and nothing else; no `DataSource`, no
  `Kafka`, no Garage/AWS type may leak past the public API.

## Upload orchestration (`S10-02C`)

`knowledgebase` owns the upload orchestration — the single entry point that turns a validated upload
into a durable, queued document. It composes the existing pieces (`DocumentUploadValidator` (`S10-03`)
+ `DocumentObjectStorageService` (`S10-02B`) + the `documents` row + the outbox record
(`S10-06`)) and adds exactly one `knowledgebase → messaging` edge already in place (`ADR-015`):

- `application.DocumentUploadCommitter` is the single transaction that commits the `documents` row
  and its `agentflow.document.ingestion-requested.v1` event together (`ADR-024` rule 2 / invariant 3 /
  `ADR-004`). The object is deliberately NOT written there — the storage call is a network call that must
  never hold a pooled connection, so the committer is invoked only after the store succeeds, and a row
  is never committed without its event.
- `application.DocumentService#upload` drives the flow in the `ADR-024` rule 2 order: the duplicate
  check (`(tenant_id, sha256)`, `S10-19`) → server-issued `documentId` + `object_key` → the original is
  stored + checksum-verified (`DocumentObjectStorageService#storeOriginal`) → the committer commits row +
  event in one transaction → `UPLOADED` is returned (`202 Accepted`). A store failure leaves nothing
  committed and propagates the port's error; a commit failure after a successful store makes a best-effort
  delete of the object (idempotent — a missing key is a success), logs the reference and rethrows the
  original failure. The planned `UPLOAD_PENDING` initial state is NOT persisted — `ADR-024` rule 2 forbids
  a metadata row before the object exists. The event is correlation metadata only (opaque ids +
  `CorrelationHeaders`), never a secret or document content.
- `application.DocumentObjectStorageService#deleteOriginal` is the idempotent delete used by the
  commit-failure compensation and by the `S10-02E` delete path (`ALREADY_ABSENT` is a success).

## Document-payload read path (`S10-02D`)

`knowledgebase` owns the read half of the document-storage contract: the `ingestion` worker's
trusted-record-verify-then-stream path over the same `ObjectStoragePort` the upload path uses.

- [`application.DocumentPayloadIntegrityException`](application/DocumentPayloadIntegrityException.java)
  is the typed, permanent integrity fault on the read path — it carries exactly two safe values
  (a machine-readable `errorCode` from a closed set + a short redacted summary) and never the key,
  digest, size, content or any other byte of the payload (`invariant 8`).
- [`application.ObjectStorageDocumentPayloadStore`](application/ObjectStorageDocumentPayloadStore.java)
  is the `DocumentPayloadStore` implementation (`ADR-014`): given the `(tenant_id, document_id)` pair
  from the event, it re-reads the trusted `documents` row by that pair (the tenant predicate inside the
  query — a missing and a cross-tenant pair are indistinguishable), parses the stored object key and
  cross-checks it against the claimed pair, bounds the buffer at the declared size (fail-closed on an
  absurd declaration), streams the object in bounded chunks through the port (never `readAllBytes()`),
  verifies the actual size and an incrementally-computed SHA-256 against the trusted row, and only
  then returns the verified bytes. A short/oversized/digest/key-mismatch stream is a controlled
  `DocumentPayloadIntegrityException`; a missing object is the same controlled fault; a transient
  port failure propagates unmodified. A forgery in the event can never drive a cross-tenant read.
- The service is gated on the `ObjectStoragePort` bean (`@ConditionalOnBean`, the
  `RedisConnectionConfiguration` / `StorageAdapterConfiguration` precedent): with no Garage client
  wired the bean does not exist, `IngestionConfiguration`'s `ObjectProvider<DocumentPayloadStore>`
  stays empty and `IngestionService#index` fails loudly at call time — the S01-02 boot skeleton.

## Document deletion (`S10-02E`)

`knowledgebase` owns the tenant-scoped document deletion — the terminal half of the document-storage
contract. It composes the upload contract (`S10-02B`/`S10-02C`) and the single transition owner
(`DocumentTransitionService`) and adds exactly one `knowledgebase → audit` edge already in place
(`ADR-025`):

- [`application.DocumentDeleteService`](application/DocumentDeleteService.java) is the deletion entry
  point: trusted-row read (`(tenant_id, document_id)` — the tenant predicate inside the query, so a
  cross-tenant or forged id is indistinguishable from a missing one) → the `DELETE_REQUESTED`
  transition (the lease drain: `transitions.requestDeletion`, the guarded conditional `UPDATE`, never
  a lease-release column — a stale worker write affects zero rows, exactly like the run cancel) → the
  idempotent object delete through `DocumentObjectStorageService#deleteOriginal` (a network call, never
  inside a transaction) → the committer. The actor recorded is the requester principal, never a token;
  a sweep-driven deletion records the stable system principal `agentflow-worker` (`AGENTS.md`
  precedent). A transient object-delete failure (`UNAVAILABLE`/`TIMEOUT`) leaves the document in
  `DELETE_REQUESTED` (never a terminal `DELETED`) and returns `RETRYABLE_FAILURE`; a terminal failure
  propagates unmodified and the document stays in `DELETE_REQUESTED` for the sweep; a document
  already `DELETED` is the idempotent `ALREADY_ABSENT` no-op.
- [`application.DocumentDeleteCommitter`](application/DocumentDeleteCommitter.java) is the single
  transaction that commits the terminal deletion — `DELETE_REQUESTED → DELETED` (the state machine
  gate: a lost race leaves the row unwritten, and the no-op is only valid once the document is
  `DELETED`) + the tenant-scoped chunk delete (`DocumentChunkRepository#deleteByDocument`) + the
  `DELETE`/`DOCUMENT` audit row (`ADR-025`), recorded atomically — the audit record can never diverge
  from the state it describes. A lost race rolls back the row **and** the chunk delete.
- [`application.DocumentCleanupScheduler`](application/DocumentCleanupScheduler.java) is the
  bounded `@Scheduled` sweep (`agentflow.worker.cleanup-sweep-enabled`, default off, enabled by the
  `ingestion-worker` role; cadence `agentflow.worker.cleanup-sweep-fixed-rate-ms`; per-pass bound
  `agentflow.worker.cleanup-sweep-batch-size`). Each pass reads a bounded page of `DELETE_REQUESTED`
  rows (oldest first, `DocumentRepository#findPendingDeleteCleanups`) and re-drives the same
  idempotent deletion — the tenant comes from the stored row, never from the caller — so a Garage
  outage at delete time never leaves a document stuck; one failing item never stops the batch. It
  registers the bounded `agentflow.knowledgebase.document-cleanup.completed` counter (no labels,
  invariant 9) and skips the counter when no meter registry is wired.
- `DocumentChunkRepository#findNearest` and `findByKeyword` now exclude chunks whose document is in
  `DELETE_REQUESTED`/`DELETED` — an in-flight deletion can never surface as a false hit.

## Orphan object reconciliation (`S10-02F`)

`knowledgebase` owns the bounded, dry-run-by-default orphan sweep that reconciles the document-
originals prefix — the objects the lifecycle never reaches. It composes the upload contract
(`S10-02B`/`S10-02C`), the deletion path (`S10-02E`) and the object-storage contract (`S07-06B`,
`ADR-024`) and adds no new module edge:

- [`application.DocumentOrphanReconciliationService`](application/DocumentOrphanReconciliationService.java)
  is the reconciliation pass. The object side lists the `documents/<tenantId>/<documentId>` prefix in
  bounded pages (never the whole bucket), heads each key, reads the tenant-scoped `documents` rows
  (via the bounded `DocumentRepository` reads) and classifies every object into a closed verdict
  (`DELETED` / `DRY_RUN_WOULD_DELETE` / `PRESERVED_ACTIVE_UPLOAD` / `PRESERVED_RETAINED` /
  `PRESERVED_IN_FLIGHT_RETRY` / `REPORTED_*`) — never a blanket delete. An object is deleted only
  when it is a safe orphan (no tenant-scoped row, or a `DELETED` row whose object was never actually
  removed) and older than the grace period; the deletion is idempotent (`ALREADY_ABSENT` is a
  success) and its `DELETE`/`DOCUMENT` audit row (`ADR-025`, actor `agentflow-worker`) is written in
  the live pass only — a dry-run pass deletes nothing and writes no audit row. The row side reports
  stale `FAILED` records and dangling rows for the operator — never deletes for them. A failing
  head/delete is surfaced, never swallowed, never retried inside the pass.
- [`application.DocumentOrphanSweepScheduler`](application/DocumentOrphanSweepScheduler.java) is the
  bounded `@Scheduled` trigger (`agentflow.worker.orphan-sweep-enabled`, default off, enabled by the
  `ingestion-worker` role): each pass reads the bounded settings from `AgentFlowProperties`, drives
  the reconciliation through the service, registers the bounded
  `agentflow.knowledgebase.orphan-sweep.deleted` counter (no tenant/document label, invariant 9)
  and swallows a failing pass (logged, retried on the next cadence).
- `DocumentRepository` gains the bounded reads the sweep drives: `findDistinctTenantIds(limit)`,
  `findStatusesByTenantAndIds(tenantId, ids)` (tenant-scoped), `findStaleFailedRows(tenantId,
  cutoff, limit)` (oldest-first, `?::timestamptz` cutoff) and `findMostRecentRows(tenantId, limit)`
  (bounded, tenant-scoped). The `AgentFlowProperties.Worker` group gains the bounded
  `orphan-sweep-*` knobs (enabled / fixed-rate-ms / grace-period-ms / dry-run / max-objects-per-pass
  / list-page-size / max-tenants-per-pass / max-rows-per-tenant), validated at startup.

## Garage outage / recovery / tenant isolation (`S10-02G`)

`knowledgebase` owns the outage/recovery/tenant-isolation proof for the document-storage contract —
the real stop/restart/stall-server integration suite over the exact services above (`DocumentService`,
`ObjectStorageDocumentPayloadStore`, `DocumentDeleteService`) plus the repositories — against the real
`dxflrs/garage:v2.4.1` and `pgvector/pgvector:0.8.6-pg18` images:

- [`GarageDocumentStorageOutageIT`](../../../../../../integrationTest/java/com/example/agentflow/knowledgebase/application/GarageDocumentStorageOutageIT.java)
  is the S10-02G suite: an outage during upload leaves nothing durable and the retry completes exactly
  once; an outage during the read never produces an `INDEXED` document without its original; an outage
  during the delete leaves a retryable `DELETE_REQUESTED` row and the bounded sweep completes it after
  recovery; the same document id under two tenants stays isolated (the forged object key is refused
  before any port call); a checksum mismatch is detected at store time and at read time; a network
  timeout during upload/download/delete is a transient fault, never a terminal failure.

The one production change the suite pinned: the streaming `put` is issued through a single-attempt
client (`putS3Client`, `maxAttempts=1`) — the caller's non-re-readable stream cannot be re-sent by
the SDK — never the shared bounded-retry client; `StorageClientConfiguration` wires both singletons.

## Vector retrieval (`S10-14`)

`knowledgebase` owns the tenant/ACL-filtered vector search the glossary "Retrieval" names:

- [`application.RetrievalService`](application/RetrievalService.java) is the public read entry point —
  `search(tenantId, knowledgeBaseId, SearchRequest)`: it resolves the collection's pinned
  `embedding_model` through [`persistence.KnowledgeBaseRepository`](persistence/KnowledgeBaseRepository.java)
  (the `(tenant_id, id)` read — a cross-tenant collection is indistinguishable from a missing one),
  embeds the query through the neutral `ai.application.EmbeddingPort` (opt-in, `ADR-014`), and returns
  the closest chunks as `ChunkDto`s inside a `SearchResult`. The caller's `topK` falls back to
  `agentflow.retrieval.default-top-k` and is clamped to `max-top-k`; candidates beyond the configured
  cosine `threshold` are dropped.
- [`persistence.DocumentChunkRepository.findNearest`](persistence/DocumentChunkRepository.java) keeps
  the access predicate **inside** the query — `WHERE c.tenant_id = ? AND d.knowledge_base_id = ?`
  (a `documents` join), before the ordering and the limit, never a post-filter — and excludes chunks
  with a `NULL` embedding; the cosine distance is selected as a plain `float8` column (the stored
  `vector` is never read back).
- The fragment text of a `ChunkDto` is **untrusted content** (invariant 7): it is fed to a model only
  as `USER` content and is never logged, hashed or written to metrics/traces (invariant 8).
- `knowledgebase.application.config.RetrievalConfiguration` wires the service; both repositories are
  `@ConditionalOnBean(DataSource.class)` and the port is opt-in, so a default boot has neither and the
  service fails loudly at call time (S01-02).

## Data ownership

`knowledgebase` owns exactly one table (plus related) and no other module may change its migration or schema: `knowledge_bases`, `documents`, `document_chunks`.

## Package layout (internal vs public)

```text
com.example.agentflow.knowledgebase/               ← public API boundary
├── domain/          pure model + invariants        internal
├── application/     use cases, transactions         public services + DTOs
├── evaluation/      RAG eval corpus + runner        internal (S10-20)
├── web/             controllers + API DTOs          internal
├── persistence/     repositories, mappers, SQL       internal
└── worker/          Kafka listeners                 internal
```

`persistence`, `web`, `worker`, `domain` and `evaluation` are internal: another module must not import them
(enforced by the architecture test, `S02-08` / `S02-09`).

## Rules

- Business rules stay in `application` (transactions) or `domain` (invariants); never in `web` or
  infrastructure.
- A new `module → module` edge requires an ADR (root `AGENTS.md`).
