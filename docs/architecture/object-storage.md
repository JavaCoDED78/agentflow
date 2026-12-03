# Object Storage — provider-neutral `ObjectStoragePort` contract

> **Status:** Accepted
> **Owner:** `storage` module (`com.example.agentflow.storage`)
> **Task:** `S02-19`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 2, `S02-18`/`S02-19`, Sprint 7 `S07-06A`…`S07-06I`) ·
> `docs/architecture/module-map.md` ("Storage ownership and boundaries") ·
> `docs/architecture/module-api.md` (`storage` row) ·
> `ADR-013` (Garage is the local S3 backend) · `ADR-024` ([object-storage lifecycle/consistency/security](../adr/ADR-024-object-storage.md) — consistency/security/lifecycle, `S02-20`)
> **Purpose:** the provider-neutral contract between the consuming modules and the object store — the five operations, the value types, the stream-ownership and idempotency rules, and the error policy — so that a Garage adapter (`S07-06C`…`S07-06I`) is a conformance implementation, not a re-interpretation. It is written for the two sanctioned consumers (document originals, workflow checkpoints) and is the specification the contract test suite (`S07-06B`/`S07-06H`) verifies (the health/metrics wiring is the `S07-06I` observability layer on top of it).

---

## 0. Where this sits

`storage` is the 13th bounded context (`S02-18`). It owns the **bytes**; the consuming modules own their
metadata rows in PostgreSQL:

| Object kind | Metadata row (owner) | Bytes (owner) |
|---|---|---|
| Document original | `documents` (`knowledgebase`): `object_key`, `sha256`, `size_bytes`, `mime_type`, `pipeline_version` | `storage` (Garage) |
| Workflow large-payload checkpoint | `workflow_step_runs.output_ref` (`workflowexecution`): ref + checksum + size + `output_schema_version` | `storage` (Garage) |

The contract lives in the `storage` **root package** (`com.example.agentflow.storage`) — that is the
module's public-API boundary, enforced by `StorageBoundaryTest` (no `storage.adapter.*`, no AWS SDK
types, no Garage classes). The adapter is internal (`com.example.agentflow.storage.adapter`, `GarageS3Adapter`)
and is never imported by any other module.

**This document defines the contract; the code implements it.** The `storage` module lands its
root-package contract in `S07-06B`: `ObjectStoragePort`, the value types (`ObjectReference`,
`ObjectMetadata`, `CreateObjectRequest`, `OpenedObject`, `ObjectListPage`, `DeleteResult`), the error
carrier (`ObjectStorageException` + the `ObjectStorageErrorCode` taxonomy), provider-neutral validation
(`StorageValidation`, package-private) and the §9 contract unit tests — all in code, verified by
`StorageBoundaryTest` and the §9 unit suite. The adapter landed with `S07-06C`/`S07-06D`/`S07-06E`:
`GarageS3Adapter` (`com.example.agentflow.storage.adapter`) implements the `put`, `get`, `head`,
`list` and `delete` paths against the S3 API — streaming, bounded-memory, checksum-verified — bound
to the configured bucket; `delete` is idempotent and `list` is paginated over a server-side prefix.
The error policy landed with `S07-06F`: every operation classifies provider failures through one
shared `mapFailure` mapper — a deterministic caller-side rejection, a typed miss, the SDK's own
timeout, a throttling classification or `429`/`5xx`, a `401`/`403`, a model-level `400`, a `408`/`504`,
or a transport fault; only `UNAVAILABLE`/`TIMEOUT` are retryable (the retry loop itself lives in the
bounded wired client, never in the adapter) and the provider's request/correlation id, when supplied,
is preserved on the contract exception.
The storage access policy landed with `S07-06G` — the runtime credential is least-privilege (read/write/head/list/delete on the working bucket only, never an administrative operation) and is never placed in object metadata, logs, traces or Kafka; public access is not configurable (fail-closed); tenant authorization stays with the consuming application service by PostgreSQL ownership record, never the adapter — see §11.2. The §9-equivalent integration/contract suite landed with `S07-06H`: `GarageS3AdapterIT` runs the full suite against the real pinned Garage fixture (the same image the compose stack runs) — put/get/head/list/delete, streaming, metadata, missing object, repeat operations, different-content replace, pagination, stream ownership, invalid credentials and the network-timeout classification — plus a best-effort sweep of every `it/` prefix after the run. The observability wiring landed with `S07-06I`: `GarageS3Adapter` registers the bounded `agentflow.storage.operation.*` metrics (operation/result labels, never a tenant/key/filename), `StorageHealthIndicator` probes the Garage endpoint with a bounded single-key list request on a non-critical health group, and the bounded latency timer carries a percentiles-histogram opt-in — see §11.3. The developer guide landed with `S07-06J` — [`docs/storage/garage-s3.md`](../storage/garage-s3.md) — the `core` profile, the typed configuration, the operations in practice, the consumer-wiring checklist and the troubleshooting table. The S10-02A bucket-provisioning gate landed with the idempotent script [`scripts/garage-provision-bucket.sh`](../../scripts/garage-provision-bucket.sh) and a bucket-existence/configuration pre-check in the `GarageS3AdapterIT` suite (`awaitBucket()` + `verifyBucketPrivacy()` — website access off, fail closed) — the provisioning contract behind the `core` profile's `--default-bucket` convenience. The knowledgebase document-originals upload path landed with `S10-02B`: `DocumentObjectStorageService` (`com.example.agentflow.knowledgebase.application`) takes the verified tenant, the server-issued `documentId`, the optimistic-lock row `version` and the streamed payload (never a bucket, key or client filename), generates the tenant-scoped key via the `DocumentObjectKey` builder, transfers the stream to the `ObjectStoragePort` — never the adapter — and returns the verified `ObjectReference`; the declared checksum is verified against the computed digest before the reference is returned, and the declared content length is enforced by the adapter's bounded reader. Stream ownership stays caller-owned; a storage failure propagates as the typed `ObjectStorageException` taxonomy. The upload orchestration landed with `S10-02C` (`DocumentService#upload` + `DocumentUploadCommitter` — the rule 2 order) and the document-originals deletion landed with `S10-02E`: `DocumentDeleteService` drives the deletion (trusted-row read → `DELETE_REQUESTED` lease drain → the idempotent object delete through `deleteOriginal` → the `DocumentDeleteCommitter` single transaction — `DELETED` tombstone + tenant-scoped chunk delete + the `DELETE`/`DOCUMENT` audit row, `ADR-025`), and `DocumentCleanupScheduler` re-drives the pending `DELETE_REQUESTED` deletions after a transient object-delete failure — the terminal `DELETED` is never recorded without a successful object delete. The safe document read for the ingestion worker landed with `S10-02D` (`ObjectStorageDocumentPayloadStore` — the trusted-row read, the key cross-check and the size/SHA-256 re-verify before the bytes reach Tika/PDFBox) and the orphan sweep landed with `S10-02F` (`DocumentOrphanReconciliationService` + `DocumentOrphanSweepScheduler` — the bounded, dry-run-by-default reconciliation for objects the lifecycle never reaches). The outage/recovery/tenant-isolation proof landed with `S10-02G`: `GarageDocumentStorageOutageIT` stops the real Garage mid-test, stalls a connection and tamper-checks the bytes — an outage never produces a `INDEXED` document without its original, the retry after recovery completes exactly once, the same document id under two tenants stays isolated and a checksum mismatch is detected explicitly. The streaming `put` is issued through a single-attempt client (`putS3Client`, `maxAttempts=1`) — the caller's non-re-readable stream cannot be re-sent by the SDK — never the shared bounded-retry client.
Java-shaped signatures below are **indicative contract sketches** where they differ from the code;
where the code is exact, the code is normative. Naming, annotations and exact method shapes must not
deviate from this contract without an ADR.

## 1. The operations

The port exposes exactly five operations. There is no public surface beyond them.

| Operation | Signature (indicative) | Returns | Notes |
|---|---|---|---|
| `put` | `ObjectReference put(CreateObjectRequest request)` | `ObjectReference` | Store a stream; returns the persistable handle |
| `get` (`openStream`) | `OpenedObject get(String key)` | `OpenedObject` | Streaming read; caller owns the stream |
| `head` | `Optional<ObjectMetadata> head(String key)` | `Optional` | Presence + metadata; never throws for a missing key |
| `list` | `ObjectListPage list(String prefix, String cursor, int limit)` | `ObjectListPage` | Paginated, server-side prefix; not user-facing |
| `delete` | `DeleteResult delete(String key)` | `DeleteResult` | Idempotent; never fails for a missing key |

Only `knowledgebase` (document originals) and `workflowexecution` (large-payload checkpoints) may call
the port. `ingestion` reaches object bytes through `knowledgebase`'s `DocumentPayloadStore` — never
through `storage` directly. No other module depends on `storage` (arrows 22/23 in the module map).

## 2. Value types

All value types are Java, immutable, in `com.example.agentflow.storage`, and carry no provider types.

### 2.1 `ObjectReference` — the opaque, persistable handle

| Field | Type | Rule |
|---|---|---|
| `bucket` | `String` | The configured bucket the object was written to (self-describing; never re-chosen by the caller) |
| `key` | `String` | The object key (server-generated; see §8) |
| `contentType` | `String` | The media type stored with the object, as accepted by the contract |
| `size` | `long` | The stored size in bytes, `≥ 0` |
| `sha256` | `String` | Lower-case hex SHA-256 of the stored bytes (64 chars) |

The reference is the value persisted alongside the metadata row (documents keep the key; checkpoints
keep the ref/checksum/size) and returned by `put` and `list`. It is a plain value — no provider hooks.

### 2.2 Request / response views

| Type | Role |
|---|---|
| `CreateObjectRequest` | `put` input: `key` (required, validated), `stream` (required), `contentType` (required), optional `contentLength` (declared `long`, `≥ 0`), optional `sha256` (declared hex), optional `metadata` (bounded map) |
| `OpenedObject` | `get` result: `ObjectMetadata metadata()` + `InputStream stream()` — the stream is opened eagerly with the metadata, and the caller must close it (try-with-resources) |
| `ObjectMetadata` | `head` result: the five `ObjectReference` fields plus `lastModified` (`Instant`) and `etag` (`String`, provider-neutral) |
| `ObjectListPage` | `list` result: `List<ObjectReference> items` (ascending `key` order), `nextCursor` (`String?` — null when the page is the last), `hasMore` (`boolean`) |
| `DeleteResult` | `delete` result: an enum outcome — `DELETED` (the object existed and was removed) or `ALREADY_ABSENT` (it did not exist; an idempotent success). Never a failure |

### 2.3 Errors — `ObjectStorageException`

The port's failure taxonomy. Codes are provider-neutral and stable; the adapter converts provider
exceptions into these — no AWS SDK exception, class name or detail may escape through the contract.

| Code | Class of failure | Retryable? | Typical cause |
|---|---|---|---|
| `INVALID_KEY` | Deterministic caller-side rejection | No | blank/oversized/illegal key |
| `INVALID_REQUEST` | Deterministic caller-side rejection | No | bad `contentType`, bad `limit`, unexpected/mismatched declared length, bad metadata |
| `NOT_FOUND` | Typed miss | No | `get` (or a future operation) on a missing key |
| `ACCESS_DENIED` | Permission/auth | No | credentials lack the operation on the bucket |
| `UNAVAILABLE` | Transient infrastructure | Yes (bounded backoff) | network failure, throttling, 5xx |
| `TIMEOUT` | Transient infrastructure | Yes (bounded backoff) | bounded wait exceeded |
| `PERMANENT_FAILURE` | Non-transient infrastructure | No | structural provider fault (e.g. malformed bucket config) |

Retries (when a caller retries at all) are bounded and exponential with jitter, and applied only to
`UNAVAILABLE` / `TIMEOUT` — never to `NOT_FOUND`, `ACCESS_DENIED`, `INVALID_*` or `PERMANENT_FAILURE`.
The full retry policy is the caller's responsibility; `storage` classifies and reports, it does not
sleep. In the current adapter, the bounded client is the **SDK client itself** — `StandardRetryStrategy`
with `maxAttempts = agentflow.storage.max-retry-attempts + 1` (default 3 → at most 4 attempts) and
bounded connect/socket timeouts — so the adapter issues exactly one request per operation and the
bounded retry, backoff and jitter live in the wired client, never in the adapter and never as an
unbounded loop. The adapter never re-tries internally and never swallows a failure.

### 2.3.1 Correlation id — `ObjectStorageException.requestId()`

When the provider supplies a request/correlation identifier (the S3 `x-amzn-request-id`, carried on
the SDK's `AwsServiceException`), the adapter preserves it on the contract exception — the only
safe value for tracing a failure back to the provider request. It is **never** fabricated: an
exception that carries no provider-side identifier simply carries none (`Optional.empty()`). It is
**never** a secret, header, credential or body — the adapter reads exactly the `requestId` value,
and a blank value is treated as absent. `ObjectStorageException.toString()` echoes only the code
and the optional correlation id — never the message (a message could carry a key) and never any
header or credential. Typed caller-side rejections (`INVALID_KEY`/`INVALID_REQUEST`/`NOT_FOUND`
miss) that never reach the provider carry no id.

## 3. Streaming and ownership

No operation may require the whole object to fit in heap:

- **`put`** consumes a caller-provided `InputStream`. The caller transfers stream ownership to the
  adapter when the call starts; the adapter must close (or release) the stream on success, failure
  and cancellation, and the caller must not reuse it after `put` returns. The adapter may not
  buffer the stream (it may use a bounded chunk — e.g. 64 KiB — but never `readAllBytes()`).
- **`get`** returns `OpenedObject` whose `stream()` is the caller's to read and close. The caller
  must close the stream (try-with-resources). The adapter guarantees the underlying provider stream
  is released on success, exception and cancellation. Reading is bounded-memory — the consumer
  reads in chunks, not as a single buffer.
- **`head`** reads metadata only; it never opens the object content.
- **`list`** reads keys and list metadata only; it never opens object content.
- **`delete`** never opens content.

The concrete bounded-memory test (a large stream read in chunks, asserting the consumer never holds
the full object) is part of the contract suite (§9).

## 4. Behaviour — the four required cases

| Case | `put` | `head` | `get` | `delete` |
|---|---|---|---|---|
| **Missing object** | n/a — `put` is a create/replace | `Optional.empty()` (no exception) | `ObjectStorageException` `NOT_FOUND` | `DeleteResult.ALREADY_ABSENT` (success) |
| **Empty object (0 bytes)** | Stores a zero-size object; reference carries `size = 0` and `sha256` = hex of the empty string (`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`) | `ObjectMetadata` with `size = 0`, same `sha256` | `OpenedObject` whose stream yields 0 bytes | `DELETED` on first delete, `ALREADY_ABSENT` after |
| **Repeated write (same key)** | Deterministic: re-`put` is a replace, never a second logical object. Identical content → same reference, one logical object. Different content → the new content replaces the old (the reference's `size`/`sha256` change) | Reflects the current content | Reads the current content | n/a |
| **Repeated delete (same key)** | n/a | `Optional.empty()` | `NOT_FOUND` | First → `DELETED`; subsequent (or after an external delete) → `ALREADY_ABSENT` — always a success |

Guarantees:

- `put` on the same key is **idempotent in identity**: repeated writes never create a second logical
  object (the contract is not an append log). Immutability of a key's *content* is the consumer's
  responsibility — the consumer (`knowledgebase`/`workflowexecution`) never reuses a live key for
  different content (the key is generated once, at upload time, and never changes).
- `list` returns objects in ascending `key` order. The cursor is opaque — a caller must not parse it.
- `delete` of a missing object is a success, never an error — this is what makes replay/redrive safe.

## 5. The operations in detail

### 5.1 `put`

- **Input:** `key`, a `stream`, `contentType`, and optionally `contentLength`, `sha256`, `metadata`.
- **Validation (deterministic):** blank or oversized key (> 1024 chars, S3's limit), keys containing
  control characters (NUL/CR/LF) or `..` path segments, or a blank `contentType` → `INVALID_KEY` /
  `INVALID_REQUEST`. Bounded metadata (≤ 10 entries, keys ≤ 128 chars, values ≤ 256 chars, no
  secrets, no prompts, no document text — the contract refuses anything outside its whitelist) →
  `INVALID_REQUEST`. If a declared `contentLength` or `sha256` is provided, the adapter must verify
  the actual bytes against it and fail `INVALID_REQUEST` on mismatch (never silently accepts a
  mismatched write).
- **Semantics:** a streaming upsert. Identical re-`put` is an idempotent no-op in identity (same
  reference — one logical object); different content replaces the object atomically.
- **Errors:** `INVALID_KEY` / `INVALID_REQUEST` (caller-side); `ACCESS_DENIED`, `UNAVAILABLE`,
  `TIMEOUT`, `PERMANENT_FAILURE` (adapter-side). Never a provider-specific exception.

### 5.2 `get` (`openStream`)

- **Input:** the key (never a bucket — the adapter is bound to its configured bucket).
- **Behavior:** opens the object for streaming read and returns `OpenedObject` (metadata + stream).
  Missing key → `NOT_FOUND` (typed — never a raw provider exception). The stream is caller-owned:
  close it after reading (try-with-resources); an adapter that fails mid-stream surfaces `UNAVAILABLE`
  / `TIMEOUT`.
- **No heap-loading:** the read is chunked; the consumer never holds the whole object in memory.

### 5.3 `head`

- **Input:** the key.
- **Behavior:** `Optional<ObjectMetadata>`. Present → metadata (five reference fields + `lastModified`
  + `etag`). Missing → `Optional.empty()` — presence is checked without throwing.

### 5.4 `list`

- **Input:** a prefix, an opaque cursor (`null` for the first page), a `limit` (`1 ≤ limit ≤ 100`,
  default `50`).
- **Behavior:** returns `ObjectListPage` — ascending-`key` items, `hasMore`, and a `nextCursor`
  (non-null iff `hasMore`). Paginated: a page is stable while other objects appear/disappear
  *after* it (the cursor encodes the last returned key).
- **Scope:** the prefix is server-generated and tenant-scoped (a consumer passes the prefix it is
  authorized to see; `storage` never derives or checks tenant scope — see §8/§10). A blank or
  out-of-contract prefix, or an out-of-range limit, is rejected deterministically
  (`INVALID_KEY` / `INVALID_REQUEST`).
- **Safety:** `list` is never used for authorization — it is a reconciliation/inspection operation,
  never a path to a cross-tenant read (the consumer scopes the prefix itself).

### 5.5 `delete`

- **Input:** the key.
- **Behavior:** `DeleteResult` — `DELETED` if the object existed and was removed, `ALREADY_ABSENT` if
  it did not. Always a success; replay/redrive safe. Never opens content.

## 6. What the contract deliberately does not do

- **No tenant scope enforcement.** `storage` does not inspect, parse or authorize keys. A consumer
  derives the tenant from the verified security context (HTTP/stored event re-checked against
  PostgreSQL), generates the tenant-scoped key itself, checks access against its own metadata row,
  and only then calls the port. A foreign tenant's object is indistinguishable from a missing one —
  by the consumer's own `(tenant_id, resource_id)` query, not by `storage`.
- **No metadata rows.** `storage` never owns a table; it moves bytes and reports what happened.
  The `documents` row and the `workflow_step_runs.output_ref` row carry the reference/checksum/size;
  `storage` is the bytes only.
- **No public URLs.** No public buckets, no anonymous access, no public URLs — an object is addressed
  only through the app (see [ADR-024](../adr/ADR-024-object-storage.md), `S02-20`).
- **No logging of credentials or object content.** The contract carries no credential fields;
  the metadata rows carry no credential-shaped values; logs, metrics, traces, prompts and responses
  never contain credentials, object content, document text, prompts or unrestricted keys (see
  [ADR-024](../adr/ADR-024-object-storage.md) rule 11 and `ADR-020`'s shared redaction gate).
- **No retry loop in the adapter.** The retry budget lives in the wired bounded SDK client (`StandardRetryStrategy`, `maxAttempts = max-retry-attempts + 1`) and, if a caller wants its own, a bounded backoff on top. `storage` classifies and reports; the adapter issues exactly one request per operation and never sleeps, never retries internally and never swallows a failure.
- **No provider types.** No AWS SDK / Garage class crosses the contract boundary in either direction
  (arguments, returns, exceptions). The gate is `StorageBoundaryTest` (contract purity) plus a
  reflection check in the contract suite (§9).
- **No arbitrary keys from the client.** The port stores what it is told; the key is always
  application-generated (§8).
- **Not lifecycle/consistency policy.** Upload/delete state transitions, orphan cleanup, checksum
  verification, retry/compensation policy and the PostgreSQL↔Garage consistency gap are ADR-024's
  business ([ADR-024](../adr/ADR-024-object-storage.md), `S02-20`) — recorded there, not here.

## 7. Sufficiency — document originals and workflow artifacts

The contract is sufficient for both sanctioned consumers:

| Consumer | Use | How the contract covers it |
|---|---|---|
| `knowledgebase` (document originals) | Upload: generate the tenant-scoped key (`documents/<tenantId>/<documentId>[.<ext>]`), `put` with declared `sha256`/`contentLength`; read: `get`/`head`; delete: `delete` | `put` (streaming, checksum-verified, empty-object safe) · `get`/`head` (bounded read, typed miss) · `delete` (idempotent) |
| `workflowexecution` (large-payload checkpoints, S07-07) | Persist `output_ref` (ref + checksum + size + `output_schema_version`), `put` of the checkpoint payload; read for recovery; cleanup on fix-up | `put` (streaming, replace-on-repeat, checksum-verified) · `get` (bounded read) · `head` + `delete` (presence, size, cleanup) · `list` (reconciliation/inspection over the checkpoint prefix) |

Neither consumer needs anything beyond these five operations and the value types above. Nothing in the
contract carries document state, run state, a workflow step state or a tenant id — so the contract
never constrains a consumer's lifecycle.

## 8. Keys are application-generated — never the user's

- The object key is always **server-generated** from the server-issued identifiers, never from the
  client's filename, body, query parameter or a Kafka header (invariant 1 / ADR-007).
- `knowledgebase` generates the document key: `documents/<tenantId>/<documentId>[.<ext>]`, with the
  extension a content-type hint (a closed whitelist) and never a path segment — so a hostile or
  prompt-injected filename can never become an object path or leak across tenants.
- `workflowexecution` generates the checkpoint key: `checkpoints/<tenantId>/<runId>/<stepRunId>` (`S07-07`, landed — the key carries the server-issued step-run id, never a client identifier).
- The port treats the key as an opaque, structurally-validated string; it never interprets it.
  `storage` never derives, rewrites or validates tenant scope from the key.
- A client-supplied key is a contract violation: the port validates the key structurally (blank,
  oversized, control characters, `..` segments) and rejects it deterministically — the app layer
  generates keys and the port refuses anything else.

## 9. Contract test suite — how future adapters are tested

Unit tests for a future adapter are written through a **shared, parameterized contract suite** — the
same suite drives any implementation of `ObjectStoragePort`, with the adapter under test injected as
the single substitution point. The suite lives next to the adapter (e.g. a shared base class in the
`storage` test source set, parameterized over `ObjectStoragePort`); the adapter supplies one instance
and a fixture per run. The unit suite over the contract itself lands with `S07-06B`; the adapter's own
unit suite (`GarageS3AdapterTest`) and integration suite (`GarageS3AdapterIT`, real Garage) land with
`S07-06C` (put path), `S07-06D` (get path) and `S07-06E` (head/list/delete); the full (§9-equivalent)
suite against the real Garage fixture landed with `S07-06H` (`GarageS3AdapterIT`); this section is
its specification.
The unit suite covers the contract's invariants directly: type safety, provider neutrality, validation
and failure encoding — it is not a Garage suite (that is `S07-06H`).

| # | Case | Proves |
|---|---|---|
| 1 | **Type safety** — `ObjectReference` rejects blank/oversized/illegal keys; `CreateObjectRequest` rejects a blank content type; bounded metadata | Required-field discipline |
| 2 | **Empty object** — `put` a 0-byte stream; `head` reports `size = 0` + the empty-string SHA-256; `get` yields an empty stream; `list` includes it | Empty-object contract |
| 3 | **Missing object** — `head` → empty; `get` → `NOT_FOUND`; `delete` → `ALREADY_ABSENT` (success) | Typed miss policy |
| 4 | **Repeated put** — identical content re-`put` yields the same reference and one logical object; different content re-`put` replaces | Idempotency / replace determinism |
| 5 | **Repeated delete** — first → `DELETED`; subsequent → `ALREADY_ABSENT`; either is a success | Idempotent delete |
| 6 | **Invalid key / metadata** — blank, oversized, control-char, `..` keys and out-of-bound metadata are rejected deterministically | Contract validation |
| 7 | **Declared length/checksum mismatch** — a declared `contentLength` or `sha256` that disagrees with the actual bytes is rejected | Fail-loud verification |
| 8 | **Streaming / bounded memory** — a large stream is `put` and `get` in chunks; the consumer never holds the full object | No heap-loading; bounded memory |
| 9 | **Stream ownership** — the incoming stream is released after `put` (success and failure); the returned stream is released on success and failure | No leaked streams |
| 10 | **Pagination** — `list` honours `limit`, returns ascending keys, yields a cursor whose page is stable, and `hasMore`/`nextCursor` are consistent with the data | Paginated listing |
| 11 | **No provider leakage** — reflection over the public API: no `software.amazon.awssdk.*` (or Garage class) in any public parameter, return type or exception | Provider neutrality |
| 12 | **Unified error policy** — every failure classifies through the single mapper (deterministic rejection / typed miss / SDK timeout / throttling / 401-403 / model-400 / timeout / 5xx / transport) with no drift between operations; correlation ids preserved when supplied, never fabricated; `UNAVAILABLE`/`TIMEOUT` are the only retryable codes | Error taxonomy, retry classification and correlation |

Coverage discipline: the suite runs against **every** adapter (the current Garage adapter in
`S07-06H` and any future provider), and it is reusable — a second provider adds a new adapter package
and a new wiring of the same suite, not a new suite.

## 10. Example calls (indicative — the contract is in code; these calls remain illustrative)

Illustrative pseudo-Java, shown for the two consumers. The signatures in code are normative; these
examples are illustrative and must not drift from them without an ADR.

```java
// knowledgebase — upload a document (S10-02's DocumentPayloadStore path)
String key = documentObjectKey.generate(tenantId, documentId, contentType); // server-generated
ObjectReference ref = storage.put(new CreateObjectRequest(
        key, stream, "application/pdf", bytes, declaredSha256, Optional.empty()));
// ref = ObjectReference(bucket, key, "application/pdf", size, sha256) — persisted as documents.object_key + sha256

// knowledgebase — read back for re-ingestion / download
try (OpenedObject obj = storage.get(key)) {
    ObjectMetadata meta = obj.metadata();   // size, sha256, contentType, lastModified
    try (InputStream in = obj.stream()) { readChunks(in); }
} catch (ObjectStorageException e) { /* NOT_FOUND → the caller reports insufficient evidence */ }

// knowledgebase — lifecycle cleanup
DeleteResult r = storage.delete(key);       // DELETED — or ALREADY_ABSENT on replay; never an error

// workflowexecution — large-payload checkpoint (S07-07)
ObjectReference ref = storage.put(new CreateObjectRequest(
        checkpointKey, stream, "application/octet-stream", null, declaredSha256, Optional.empty()));

// workflowexecution — recovery: check presence + size before reading
Optional<ObjectMetadata> meta = storage.head(checkpointKey);  // Optional.empty() → the payload is gone

// workflowexecution — paginate a tenant prefix for reconciliation (never for authorization)
ObjectListPage page = storage.list("checkpoints/" + tenantId + "/", null, 50);
while (page.hasMore()) { page = storage.list("checkpoints/" + tenantId + "/", page.nextCursor(), 50); }
```

## 11. Trace to the plan and the pending work

| Task | Role in the lifecycle |
|---|---|
| `S02-19` (this doc) | Defines the contract — the spec above |
| `S02-20` (`Accepted`) | ADR-024: consistency/security/lifecycle — the PostgreSQL↔Garage gap, upload/delete state transitions, retry/compensation, orphan cleanup, checksum verification policy, Garage-outage policy, credential separation, key-convention reconciliation |
| `S07-06A` (landed) | AWS SDK for Java v2 + `agentflow.storage.*` typed config — validated `@ConfigurationProperties` (endpoint/region/bucket/path-style/timeouts/retry limits), env-var credentials, singleton `S3Client` wiring, opt-in |
| `S07-06B` (landed) | `ObjectStoragePort` + the value types (`ObjectReference`, `ObjectMetadata`, `CreateObjectRequest`, `OpenedObject`, `ObjectListPage`, `DeleteResult`, `ObjectStorageException`, `ObjectStorageErrorCode`) in code; §9 contract unit suite over the contract |
| `S07-06C` (landed) | Garage `put` — streaming write, checksum-verified, deterministic overwrite on the same key |
| `S07-06D` (landed) | Garage `get` streaming — lazy bounded-memory read, released stream, typed not-found |
| `S07-06E` (landed) | `head` + paginated `list` + idempotent `delete` |
| `S07-06F` (landed) | Unified error policy — one mapper for every operation, retryable/permanent classification, requestId correlation |
| `S07-06G` (landed) | Storage access policy — least-privilege runtime credentials, public access not configurable, no administrative operations at the runtime credential, tenant authorization stays in the consuming application service |
| `S07-06H` (landed) | Garage integration/contract test suite — the §9 suite against the real Garage fixture (`GarageS3AdapterIT`) |
| `S07-06I` (landed) | Garage health/metrics wiring — bounded `HealthIndicator` (`StorageHealthIndicator`) + bounded-label storage operation metrics (`agentflow.storage.operation.*`) on a non-critical health group |
| `S07-06J` (landed) | Garage adapter developer guide — [`docs/storage/garage-s3.md`](../storage/garage-s3.md) |

The contract is **sufficient** for both document originals and workflow artifacts and is **not** a
Garage-specific type. Unit tests for future adapters are specified in §9 and land with `S07-06B` /
`S07-06H`.

### 11.1 Integration scenarios — Sprint 7 / 10 / 15 (planned; the S07-07 checkpoint scenario, the S10-02A bucket-provisioning path, the S10-02B document-originals upload path, the S10-02C upload orchestration, the S10-02D safe document read, the S10-02E document deletion, the S10-02F orphan sweep and the S10-02G outage proof and the S10-02H document-lifecycle guide are landed)

These are the cross-module scenarios that exercise the contract end to end. The
`storage` root-package contract is in code (`S07-06B`, landed) and the adapter's `put`/`get`/`head`/`list`/`delete` paths are in code (`S07-06C`…`S07-06I`, landed); the consuming paths are partially landed — the `workflowexecution` large-payload checkpoint path (`S07-07`) and the S10-02A bucket-provisioning gate (`scripts/garage-provision-bucket.sh` + the `GarageS3AdapterIT` pre-check) are in code, and the `knowledgebase` document-originals upload path (`S10-02B` — `DocumentObjectStorageService`), the upload orchestration (`S10-02C` — `DocumentService#upload` + `DocumentUploadCommitter`), the safe document read for the ingestion worker (`S10-02D` — `ObjectStorageDocumentPayloadStore`) and the document deletion (`S10-02E` — `DocumentDeleteService` + `DocumentDeleteCommitter` + `DocumentCleanupScheduler`) are in code, and the orphan-sweep (`S10-02F` — `DocumentOrphanReconciliationService` + `DocumentOrphanSweepScheduler` + bounded `agentflow.worker.*` knobs) and the outage/recovery/tenant-isolation proof (`S10-02G` — `GarageDocumentStorageOutageIT`, the stop/restart/timeout/cross-tenant/checksum-mismatch suite) are in code too — and the document-lifecycle guide (`S10-02H` — `docs/storage/garage-s3.md` §10 + `docs/rag/pipeline.md` §8) is landed too — so every Sprint 7/10/15 scenario recorded here is either landed or recorded as planned below:

| Sprint | Task | Scenario (planned) |
|---|---|---|
| 7 | `S07-06A` (landed) | AWS SDK for Java v2 + validated `agentflow.storage.*` typed config (endpoint/region/bucket/timeouts); secrets only from env/Secret references |
| 7 | `S07-06B` (landed) | `ObjectStoragePort` + value types in code; §9 contract unit suite over the contract |
| 7 | `S07-06C` (landed) | `put` — streaming write to Garage, deterministic replace on the same immutable key |
| 7 | `S07-06D` (landed) | `get` — bounded streaming read, no `readAllBytes()`; stream released on success/failure/cancellation |
| 7 | `S07-06E` (landed) | `head` + paginated `list` (server-side prefix only) + idempotent `delete` |
| 7 | `S07-06F` (landed) | Unified error policy — one mapper for every operation, `UNAVAILABLE`/`TIMEOUT` retryable, everything else not; requestId preserved when supplied |
| 7 | `S07-06G` (landed) | Credentials: provisioning/admin vs runtime separation; public access not configurable (fail-closed); tenant authorization stays in the consuming application service — never the adapter |
| 7 | `S07-06H` (landed) | Garage integration/contract test suite — the §9 suite against the real Garage fixture (`GarageS3AdapterIT`) |
| 7 | `S07-06I` (landed) | Storage health/metrics wiring (`StorageHealthIndicator` + `agentflow.storage.operation.*` metrics) |
| 7 | `S07-06J` (landed) | Garage adapter developer guide — [`docs/storage/garage-s3.md`](../storage/garage-s3.md) |
| 7 | `S07-07` (landed) | Workflow checkpoints — `output_ref` (ref + checksum + size + `output_schema_version`) + the large-payload path; checkpoint key convention `checkpoints/<tenantId>/<runId>/<stepRunId>[.<ext>]` |
| 10 | `S10-02` (landed) | Garage bucket provisioning + key convention (`documents/<tenantId>/<documentId>[.<ext>]`, private bucket) |
| 10 | `S10-02A` (landed) | Idempotent bucket provisioning Job/script; bucket exists check before storage integration tests |
| 10 | `S10-02B` (landed) | `DocumentObjectStorageService` — server-generated keys via a key builder, checksum + metadata, provider-neutral `ObjectReference` |
| 10 | `S10-02C` (landed) | Upload orchestration — `UPLOAD_PENDING → object stored/verified → UPLOADED/QUEUED + outbox` in one transaction; no event on an unverified object |
| 10 | `S10-02D` (landed) | Safe document read — tenant/document ownership from PostgreSQL, streaming read, size + SHA-256 re-verify before Tika/PDFBox (`ObjectStorageDocumentPayloadStore` — trusted-row read, key cross-check, never the Kafka envelope) |
| 10 | `S10-02E` (landed) | Document deletion — `DELETE_REQUESTED → DELETED`, object deleted first, `DELETED` only after successful removal |
| 10 | `S10-02F` (landed) | Orphan object reconciliation — bounded windows, grace period, dry-run by default, audited decisions (never blind deletion) |
| 10 | `S10-02G` (landed) | Garage outage / recovery / tenant isolation — upload/download/delete failure modes, cross-tenant denial, checksum mismatch detection |
| 10 | `S10-02H` (landed) | Garage document lifecycle guide (`docs/storage/garage-s3.md` §10 + `docs/rag/pipeline.md` §8) |
| 15 | `S15-22` | Garage deployed in the local Kubernetes cluster (Helm StatefulSet, internal Service, PVC) |
| 15 | `S15-23` (landed) | Kubernetes bucket + runtime credentials provisioning (`Secret` references, rotation) — `scripts/garage-provision-k8s.sh`, the app chart's storage block + runtime `envFrom` secretRef, the Garage egress destination; least-privilege runtime key (RW, never owner), distinct runtime Secret, rotation procedure |
| 15 | `S15-24` (landed) | Garage backup/restore — strategy, restore runbook (`docs/runbooks/garage-backup-restore.md`), checksum verification of originals/checkpoints |
| 15 | `S15-25` (landed) | NetworkPolicy + smoke test — only API/ingestion/workflow roles reach Garage; live CRUD smoke per role via the app's `GarageS3Adapter` + bounded clients, restart-persistence probe, outage drill, in-cluster egress probe, credential redaction — `scripts/smoke-storage-k8s.sh` + `com.example.agentflow.tooling.StorageSmokeRunner` |


### 11.2 The storage access policy (landed — `S07-06G`)

The storage access policy is the contract between the runtime environment and Garage: what the app is allowed to do with the runtime credential, what it must never do, and where tenant authorization lives. The concrete settings are fixed here; the ADR-024 ruling ([ADR-024](../adr/ADR-024-object-storage.md) rule 4/5) is the authority and this section records it in the operational detail.

- **Runtime credential — least privilege.** The app uses one S3 key granted read/write/head/list/delete on the configured bucket only. The key is the single runtime credential the app reads; it is never used to create buckets, keys or metadata, never to revoke or inspect access keys, and never to grant or revoke policies — the adapter source contains no such call (asserted by the `StorageCredentialsSecurityTest` source scan: every `s3Client.<method>(` / `putClient().<method>(` in the runtime adapter is one of the five contract operations). One deliberate exception exists — the streaming `put` is issued through the single-attempt `putClient()` (`maxAttempts=1`), never the shared bounded-retry client: the caller's non-re-readable stream cannot be re-sent by the SDK (`S10-02G`).
- **Provisioning/admin credential — separate and out-of-process.** Bucket and key creation, rotation and other administrative operations use a separate root/admin credential (or the `garage` CLI via `docker exec`, per ADR-013) — never the app's runtime credential, never the app's env/config. The admin path is operator-driven, out of the app process, and is not part of the runtime data path.
- **Credentials come from the environment only.** The runtime credential is injected as `AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `AGENTFLOW_OBJECT_STORAGE_SECRET_KEY` — never from Git, the image, the application config file, logs, metrics, traces, prompts or responses. The typed `agentflow.storage.*` group carries no credential field (asserted by the `S07-06A` structural test), so a secret can never be bound into config, dumped by a properties export, or logged by Spring. The git-ignored local `.env` provides the localhost defaults; production uses a Kubernetes Secret mounted read-only.
- **No credential leakage.** Object metadata is caller-supplied (bounded, never secret-shaped) plus the declared `checksum-sha256` — the adapter never stamps credential material (`put_metadata_never_carries_the_runtime_credential`). No error message, exception `toString()` or log line may contain the runtime credential — the contract boundary is message-safe (`error_path_never_echoes_the_runtime_credential`); the canary fixture is git-tracked-scanned by the `S07-06A` suite.
- **No public access.** The bucket is private; public/anonymous access is not configurable. There is no public-access field or enum in `AgentFlowProperties.Storage` — public/anonymous access can never be opted in, only read through the app (an unknown `agentflow.storage.*` key, such as a stale `public-access=public`, is ignored and fails closed — the bucket stays private). ADR-024 rule 4 already ruled no public buckets; the config no longer carries a knob at all.
- **Tenant authorization stays in the consuming application service.** `storage` never derives or checks tenant scope — the owning module (`knowledgebase`, `workflowexecution`) derives the tenant from the verified security context (or a stored event re-checked against PostgreSQL), checks access against its own metadata row `(tenantId, resourceId)` and generates the tenant-scoped key itself, then calls the port. The adapter never sees or checks `tenantId` (asserted by the source scan) — it only moves bytes. The adapter is not a tenant-authorization mechanism. The Sprint 10 acceptance (cross-tenant denial at `knowledgebase`) is the exercise of this policy, not a substitute for it.
- **Tenant authorization is not a storage concern** — the port contract is pinned by `ObjectStoragePortContractTest` (exactly five provider-neutral operations, no AWS SDK types) and the adapter never implements it; a future second provider gains the same guarantee by the same scan.

### 11.3 The storage health/metrics wiring (landed — `S07-06I`)

Garage is a storage dependency, not the source of truth (PostgreSQL is — `ADR-013`/`ADR-024`), so the observability wiring must make a Garage outage **observable without ever dropping the pod or rerouting traffic**. The wiring has two halves and one standing rule — nothing in the metrics, the health check or either failure path ever carries a tenant, key, filename or request identifier as a label or a detail:

- **Bounded health contributor (`StorageHealthIndicator`).** The indicator extends `AbstractHealthIndicator` and probes the Garage endpoint through the shared `S3Client` with a single bounded list request — `listObjectsV2` with `maxKeys=1`, no prefix, no content read — on the configured bucket. It is bound by the same opt-in condition as the adapter (`agentflow.storage.enabled=true`), so the app boots with no storage wiring as today. The probe is fail-fast and bounded by the client's bounded connect/request timeouts; a failure reports `DOWN` with a fixed safe detail (`object-storage unavailable`), never the endpoint, bucket, request id or exception class — and a success reports `UP` with `object-storage reachable`. The indicator is deliberately **not** part of the readiness/liveness probes: it lives as a non-critical contributor (the same shape as the Redis `cache` group in `application-local.yml`/`application-kubernetes.yml`) so a down Garage is an operator observation on `/health` (and a dedicated `/health/storage` group when a profile pins `management.endpoint.health.group.storage.include: storage`), never a pod re-routing signal. The base profile keeps readiness/liveness empty, exactly as the Redis precedent.
- **Bounded operation metrics (`agentflow.storage.operation.*`).** `GarageS3Adapter` wraps every one of the five contract operations (`put`/`get`/`head`/`list`/`delete`) in a metering wrapper and registers, on the shared meter registry, three meters:
  - `agentflow.storage.operation.total` (counter, labels `operation` + `result`) — one increment per operation, `result` ∈ {`succeeded`, `failed`};
  - `agentflow.storage.operation.errors.total` (counter, label `operation`) — one increment per failed operation;
  - `agentflow.storage.operation.latency.seconds` (timer, labels `operation` + `result`) — one latency sample per operation, with the percentiles-histogram opt-in in `application.yml` (the same shape as the HTTP/workflow/Redis timers).
  Both the operation/result values are bounded closed sets from `TelemetryCatalogue` — `operation` ∈ {`put`, `get`, `head`, `list`, `delete`}, `result` ∈ {`succeeded`, `failed`} — and the `TelemetryPrivacyTest` machine-checks that every meter produced in `src/main/java` has a catalogue entry, that every catalogue entry is produced in the source tree, and that every label key in the code is in the catalogue's allowed set. Metering never fails a business operation: a registry error is a debug-level swallow, and a `null` registry (the no-observability / standby path — the two-arg constructor) skips the metering silently. A *missing object* is a successful outcome, not a failure: a `head` miss (`Optional.empty()`) and a `delete` of an absent key (`ALREADY_ABSENT`) are successes, so they increment the succeeded counter and record a latency sample — never the errors counter.
- **Runtime roles that depend on Garage.** Garage is reached through `storage` (`knowledgebase → storage` for document payloads, `workflowexecution → storage` for checkpoint payloads — `module-map.md`), so the roles that drive those consumers are the ones that reach Garage: the **API deployment** (document catalog/metadata served over `/api/v1`), the **ingestion-worker deployment** (document payloads via the `DocumentPayloadStore` path) and the **workflow-worker deployment** (checkpoint payloads). The `agentflow-mcp-lab` service never reaches Garage — it is a read-only fixture over Streamable-HTTP with no JDBC/driver, so it has no path to the business database and no path to storage (it must not gain one without an ADR). This is the same set the `S15-25` NetworkPolicy gates (API/ingestion/workflow roles reach Garage; everything else is denied), and it is why a down Garage is never a liveness input — the storage health check lives outside the probes.

Verification: the unit suite (`GarageS3AdapterMetricsTest` — one test per operation per outcome, the bounded-label standing check over the live meters, the `null`-registry no-op path) and the health-indicator suite (`StorageHealthIndicatorTest` — UP/DOWN via mock, the bounded single-key probe, the fixed-safe details, the unreachable-endpoint path over a real client pointed at a closed loopback port, the `StorageAdapterConfigurationTest` wiring — one health bean, one contributor, same opt-in). The existing integration suite (`GarageS3AdapterIT`) continues to own the live-object behavior; it is not required to prove health/metrics, and is not modified by this task.

Every one of these scenarios must be checked against [ADR-024](../adr/ADR-024-object-storage.md)
(upload/delete policy, failure behaviour, orphan reconciliation, credential separation) and this
contract — none of them may introduce a storage-specific assumption that contradicts either.
