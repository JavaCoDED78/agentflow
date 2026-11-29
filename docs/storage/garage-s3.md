# Garage adapter — developer guide

> **Owner:** `storage` module (`com.example.agentflow.storage`)
> **Task:** `S07-06J` (Sprint 7, P1)
> **Upstream references:** [`docs/architecture/object-storage.md`](../architecture/object-storage.md) (the contract) · [`ADR-024`](../adr/ADR-024-object-storage.md) (consistency/security/lifecycle) · [`ADR-013`](../adr/ADR-013-s3-object-storage-garage.md) (Garage as the local backend) · [`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md) (Sprint 7, `S07-06A`…`S07-06I`)
> **Purpose:** how a developer (or the operator) brings Garage up, runs the integration suite,
> configures the opt-in storage wiring, and wires a new consumer — without ever importing Garage or
> AWS SDK classes. It records the landed implementation (`S07-06A`…`S07-06I`) as it is today, not as
> a plan.

This guide is about the **opt-in** storage path: the typed `agentflow.storage.*` configuration, the
two singleton `S3Client` beans (the shared client for every non-streaming operation and the single-
attempt streaming-put client), the `GarageS3Adapter` and the bounded observability wiring. The contract
itself is [`object-storage.md`](../architecture/object-storage.md); the consistency/security/lifecycle
policy is [`ADR-024`](../adr/ADR-024-object-storage.md). This guide links to both instead of
re-stating them — anything not here is in one of those two documents.

---

## 1. Mental model in thirty seconds

PostgreSQL owns the metadata and the ownership record; Garage owns the bytes. The `storage` module
moves bytes and reports what happened — it never owns a row, never checks a tenant and never
interprets a key. Consumers (`knowledgebase` for document originals, `workflowexecution` for
large-payload checkpoints) authorize against their own PostgreSQL row, generate the tenant-scoped
key, and only then call the port. The adapter is wired only when storage is enabled — the same
opt-in shape as Redis (`S12-16`).

```mermaid
flowchart LR
    C[Consuming module<br/>knowledgebase / workflowexecution] -->|ObjectStoragePort<br/>nine root-package types| A[GarageS3Adapter<br/>storage.adapter subpackage]
    A -->|S3 API v2| G[(Garage<br/>S3-compatible, local :3900)]
    C -->|ref + checksum + size| P[(PostgreSQL<br/>documents / workflow_step_runs.output_ref)]
```

Two rules to hold before touching anything:

- **No consumer imports the adapter or the SDK.** `com.example.agentflow.storage` root package is the
  only public surface. Everything else — `storage.adapter.GarageS3Adapter`, the AWS SDK classes, the
  S3 client — is internal and may not cross the boundary (enforced by `StorageBoundaryTest`).
- **Never promise exactly-once.** Upload is object-then-metadata-row; delete is object-then-terminal.
  A crash between the two leaves an observable gap, reconciled by the orphan sweep (`S10-02F` —
  `DocumentOrphanReconciliationService` + `DocumentOrphanSweepScheduler`), never silently accepted.

## 2. Prerequisites

- Docker Engine + Docker Compose (the compose file uses Compose v2 syntax).
- Java 25 + the Gradle Wrapper — the app runs on Java 25 (`./gradlew`), never the system JDK.
- A git clone of the repository at the root you work in.
- Nothing else: no cloud account, no external network, no real credentials. The integration suite
  spins up its own pinned Garage container and needs nothing else.

## 3. Bring Garage up (local)

The `core` profile runs the Garage service alongside PostgreSQL, Redis, Garage and (in `full`) the
observability stack; it makes the app's localhost stack self-contained.

```bash
# From the repository root. Starts PostgreSQL+pgvector, Redis and Garage (S01-15).
docker compose --file infra/compose/docker-compose.yml --profile core up -d

# Check the Garage service health — the healthcheck is `/garage health`.
docker compose --file infra/compose/docker-compose.yml --profile core ps garage
```

The `garage` service:

- **Image:** `dxflrs/garage:v2.4.1` (pinned — do not bump ad hoc).
- **Command:** `/garage server --single-node --default-bucket` — the first start auto-bootstraps the
  single-node layout, the default bucket (`agentflow`) and the default S3 access key from the
  environment. Layout/bucket/key persist in the metadata volume, so restarts reconcile rather than
  re-bootstrap (`ADR-013`).
- **Ports:** `:3900` → the S3 API (the app's `agentflow.storage.endpoint` points here).
- **Config:** [`infra/compose/garage/garage.toml`](../../infra/compose/garage/garage.toml) carries
  no secrets; the RPC secret is injected via the `GARAGE_RPC_SECRET` environment variable.
- **Volumes:** `agentflow-garage-meta` (layout/bucket/key) and `agentflow-garage-data` (object
  bytes) — both named volumes, never in Git.

Tear down (without dropping data):

```bash
docker compose --file infra/compose/docker-compose.yml --profile core down
```

Add `-v` to drop the volumes too (this deletes Garage data — only use it on a clean local stack).

### 3.1 Local configuration (`.env`)

Copy the template and fill in the placeholders — the real `.env` is git-ignored and must never be
committed:

```bash
cp .env.example .env   # on Windows: Copy-Item .env.example .env
```

The object-storage section of `.env.example` provides the localhost defaults. At minimum:

```bash
AGENTFLOW_OBJECT_STORAGE_ENDPOINT=http://localhost:3900
AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY=<runtime access key>
AGENTFLOW_OBJECT_STORAGE_SECRET_KEY=<runtime secret key>
AGENTFLOW_OBJECT_STORAGE_BUCKET=agentflow
AGENTFLOW_OBJECT_STORAGE_REGION=garage
```

- The endpoint is environment-specific — never hardcoded in the app; the local default above is a
  local-development default only and is never shipped to a real profile.
- **The S3 credentials must match the Garage backend's default key.** The compose auto-bootstrap
  reads `GARAGE_DEFAULT_ACCESS_KEY` / `GARAGE_DEFAULT_SECRET_KEY` from the environment (with local
  dev defaults in the compose file). Set both sides identically — the app cannot authenticate with a
  key that Garage does not know, and the failure mode is a typed `ACCESS_DENIED` (`4xx` from
  Garage) with no useful message beyond the code. `ADR-013` records the same rule.
- Credentials are secrets: never commit them, never put them in a Java file, never log them, never
  put them in object metadata, never pass them through the contract or Kafka. `.env.example` holds
  placeholders (`CHANGEME`) only.
- `agentflow.storage.enabled` is **opt-in** and defaults to `false`. The base profile boots with no
  storage wiring at all — the client is not created, no health contributor is bound, and nothing is
  required. A local profile or a storage-role consumer opts in by setting
  `agentflow.storage.enabled=true` (and the endpoint + credentials, since they are then required).
  With storage disabled, an object call fails loudly at call time — it never silently returns an
  empty result.

The runtime/admin credential separation is the standing rule (`ADR-024` rule 5): bucket/key
creation, rotation and policies are operator-driven, out of the app process, never through the app's
runtime key. Do not grant the app's runtime key any administrative operation.

### 3.2 Provisioning the bucket (`S10-02A`)

The `core` profile's `garage` service auto-bootstraps a single-node cluster with a default bucket
(`agentflow`) on first start (`--default-bucket`), so a clean environment prepares the bucket with
one `docker compose ... up -d`. **That bootstrap is a convenience, not the provisioning contract.**
The provisioning contract — idempotent, verified, private, never admin-credential-in-the-app — is
the script below:

```bash
# From the repository root. One command against a running compose stack:
bash scripts/garage-provision-bucket.sh
# Custom container / bucket (e.g. a renamed compose target):
bash scripts/garage-provision-bucket.sh --container agentflow-garage --bucket agentflow
```

The script is the admin/provisioning path (`ADR-024` rule 5): it shells into the garage container
(`docker exec ... /garage`) and never sees or uses the app's runtime credential (`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY`
/ `..._SECRET_KEY`) — the RPC secret lives in the container. It is **idempotent**:

- bucket **absent** → it runs `garage bucket create <name>` (via the container-local RPC), then re-verifies;
- bucket **present** → it changes nothing and verifies it is still configured correctly;
- either way it then asserts the bucket exists and that **website (public) access is off** — a bucket
  with website access enabled is a public bucket by construction and is refused with a non-zero exit
  and a manual recovery note, never silently "fixed".

What the script does **not** do: it never enables website access, never mints a public URL, never
creates or modifies S3 keys, and never touches the runtime credential — Garage grants access at the
key level, so the runtime credential (granted on the bucket by whoever owns provisioning) is the only
path objects are reachable through. If provisioning fails partway (container down, cluster not
healthy, RPC error), the script exits non-zero with a recovery note; re-running it is always safe,
and a partially created bucket is left alone for the operator to inspect
(`docker exec agentflow-garage /garage bucket list` / `bucket info <name>`).

The `GarageS3AdapterIT` suite proves the same contract before any test runs: `awaitBucket()` proves
the auto-bootstrapped bucket exists, then `verifyBucketPrivacy()` shells into the container and
asserts website (public) access is off — a public bucket fails the suite fast rather than being
exercised as a test fixture.

## 4. The operations contract (`ObjectStoragePort`)

The port exposes **exactly five operations** — nothing else is public. The nine root-package types
are the only sanctioned surface. Java-shaped signatures are indicative; the `storage` root package in
`apps/agentflow-app/src/main/java/com/example/agentflow/storage/` is normative.

| Operation | Signature (indicative) | Returns | Never |
|---|---|---|---|
| `put` | `ObjectReference put(CreateObjectRequest request)` | `ObjectReference` | buffer the stream in heap |
| `get` | `OpenedObject get(String key)` | `OpenedObject` (metadata + caller-owned stream) | buffer the stream in heap |
| `head` | `Optional<ObjectMetadata> head(String key)` | `Optional` (`empty` on missing key) | open content |
| `list` | `ObjectListPage list(String prefix, String cursor, int limit)` | `ObjectListPage` (ascending keys, opaque cursor) | open content, authorize |
| `delete` | `DeleteResult delete(String key)` | `DELETED` / `ALREADY_ABSENT` (never failure) | open content |

The key is **server-generated and tenant-scoped** — never from the client filename, body, query or
header. The conventions: `documents/<tenantId>/<documentId>[.<ext>]` and
`checkpoints/<tenantId>/<runId>/<stepRunId>[.<ext>]`. Keys are never accepted from the client; a
client-supplied key is a contract violation rejected deterministically (`INVALID_KEY`).

### 4.1 `put` — the streaming upsert

- **Caller side:** the caller transfers stream ownership when the call starts — the adapter must
  close the stream on success, failure and cancellation, and the caller must not reuse it after the
  call returns.
- **Declared `contentLength` is required.** An undeclared or mismatched length fails with
  `INVALID_REQUEST` — the SDK streaming upload cannot send an unknown-length body without buffering
  the whole object in heap, which the contract forbids. A declared `sha256` is verified against the
  actual bytes (also `INVALID_REQUEST` on mismatch).
- **The adapter computes SHA-256 over the actual bytes** (never provider-side) and returns a
  reference carrying the computed digest + actual size + content type. The declared `sha256` is
  stamped on the stored object as the `checksum-sha256` metadata entry — the anchor `get`/`head`
  require.
- **Repeat put on the same key is deterministic replace** — identical content → the same reference
  (one logical object); different content → the new content replaces the old.
- Empty objects are legitimate: `size = 0` with the empty-string SHA-256
  (`e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`).
- No content, key, credential or secret material is logged. Metadata is bounded (≤ 10 entries, keys ≤
  128 chars, values ≤ 256 chars, never secret-shaped).

### 4.2 `get` — the caller-owned streaming read

- **Returns** `OpenedObject` — metadata + a plain JDK `InputStream`. The SDK's lazy body stream is
  handed to the caller; nothing is read in `get` itself, never `readAllBytes()`.
- **Stream ownership is the caller's.** Close the object with try-with-resources; closing releases
  the underlying stream. Reading after close is an `IllegalStateException`. Reading is bounded-memory —
  the consumer reads in chunks.
- **A missing key is a typed miss** (`ObjectStorageErrorCode.NOT_FOUND`), never a raw provider
  exception. An object carrying no stored `checksum-sha256` is refused with `PERMANENT_FAILURE` — never
  reported with a fabricated digest.

### 4.3 `head` — presence + metadata

- Missing key → `Optional.empty()` (never throws). Present → metadata built from the stored headers,
  which **requires** the stored `checksum-sha256` — an object written without one fails closed with
  `PERMANENT_FAILURE`.
- `head` never opens the content.

### 4.4 `list` — paginated, server-side prefix (reconciliation only)

- `limit` is `1 ≤ limit ≤ 100` — the adapter validates the caller's limit, never applies a default (pass e.g. 50). One `listObjectsV2` call plus one bounded per-item `headObject` per item — the only
  honest source of the reference's `contentType`/`sha256` (a list response carries neither).
- Ascending keys, strictly ascending within the page (a non-ascending page is refused as
  `INVALID_REQUEST`), `nextCursor` non-null iff `hasMore`, opaque cursor — **never parse it**.
- A truncated page without a cursor is refused (`INVALID_REQUEST`) — never silently short.
- **Never for authorization.** `list` is a reconciliation/inspection operation: never use it to
  decide access. Authorization stays with the consuming application service by PostgreSQL row.

```java
// Reconciliation sketch — paginate a tenant-scoped prefix (consumer-owned).
String prefix = "checkpoints/" + tenantId + "/";   // server-generated, tenant-scoped
ObjectListPage page = storage.list(prefix, null, 50);
while (page.hasMore()) {
    for (ObjectReference ref : page.items()) {
        reconcile(ref);                              // consumer-owned diff against its DB rows
    }
    page = storage.list(prefix, page.nextCursor(), 50);
}
```

### 4.5 `delete` — idempotent

- Present → `DELETED`; missing → `ALREADY_ABSENT` (a success in either case). Never fails a
  lifecycle; replay/redrive safe. Never opens content.

## 5. Error and retry mapping

Every failure — including a structurally invalid request — is thrown as a single
`ObjectStorageException` carrying a stable `ObjectStorageErrorCode`. `toString()` echoes only the
code and the optional correlation id, never the message, the key or a header. Messages are key-free
and content-free; the contract boundary is message-safe.

| Code | Class | Retryable? | Typical cause |
|---|---|---|---|
| `INVALID_KEY` | deterministic caller-side rejection | no | blank/oversized key, `..` segment |
| `INVALID_REQUEST` | deterministic caller-side rejection | no | bad content type, bounded metadata, declared `contentLength`/`sha256` mismatch, `list` out-of-contract prefix/limit |
| `NOT_FOUND` | typed miss | no | `get` on a missing key |
| `ACCESS_DENIED` | permission/auth (`401`/`403`) | no | runtime credential lacks the operation on the bucket |
| `UNAVAILABLE` | transient (throttling, `429`, `5xx`) | **yes** | transient infrastructure failure |
| `TIMEOUT` | transient (bounded wait exceeded) | **yes** | network timeout, `408`/`504`, SDK timeout classes |
| `PERMANENT_FAILURE` | structural provider fault | no | other `4xx`, malformed bucket config, missing checksum anchor |

- **Only `UNAVAILABLE` and `TIMEOUT` are retryable**, with bounded, jittered backoff — and the retry
  loop lives in the **bounded wired client**, never in the adapter: `StandardRetryStrategy` with
  `maxAttempts = agentflow.storage.max-retry-attempts + 1` (default `3` → at most 4 attempts), bounded
  connect/socket timeouts from the typed config. The adapter issues one request per operation, never
  sleeps and never swallows a failure. A caller may add its own bounded backoff on top.
- **The streaming `put` is the one exception** (`S10-02G`): the caller's non-re-readable `InputStream`
  cannot be re-sent by the SDK, so the streaming put is issued through a **single-attempt client**
  (`putS3Client`, `maxAttempts=1`) — the bounded retry belongs to the caller (the document upload path
  owns the bounded backoff with a fresh stream). The shared client stays for every non-streaming
  operation, which the SDK retries safely.
- **The provider's request/correlation id** (`x-amzn-request-id`), when supplied, is preserved as
  `ObjectStorageException.requestId()` — a safe correlation value for tracing a failure back to the
  provider request. It is never fabricated and never a secret; callers read it via `requestId()`.
- **Access denied is not a retry signal** — the credential is wrong or the grant is missing; retrying
  never helps. A `NOT_FOUND` is not a retry either.

## 6. Observability

The wiring is the same opt-in condition as the adapter (`agentflow.storage.enabled=true`) and carries
no credential field:

- **Metrics** — `GarageS3Adapter` wraps every contract operation in a bounded metering wrapper on the
  shared meter registry:
  - `agentflow.storage.operation.total` (counter, `operation` + `result`) — one increment per
    operation;
  - `agentflow.storage.operation.errors.total` (counter, `operation`) — one increment per failed
    operation;
  - `agentflow.storage.operation.latency.seconds` (timer, `operation` + `result`, percentiles-histogram
    opt-in in `application.yml`).

  Labels are bounded closed sets from the telemetry catalogue — `operation` ∈ {`put`, `get`, `head`,
  `list`, `delete`}, `result` ∈ {`succeeded`, `failed`} — never a tenant, key, filename, identifier or
  secret (invariant 9). A **missing object is a successful outcome** — `head` → `Optional.empty()` and
  `delete` → `ALREADY_ABSENT` increment the succeeded counter, never the errors counter. A `null`
  meter registry (the no-observability / standby path) skips the metering silently.
- **Health** — `StorageHealthIndicator` probes the Garage endpoint with a bounded single-key list
  request (`maxKeys=1`, no prefix, no content read) on the configured bucket. A success reports `UP`
  with `object-storage reachable`; a failure reports `DOWN` with `object-storage unavailable` — never
  the endpoint, bucket, request id or exception class. The indicator is **deliberately excluded from
  the readiness/liveness probes** (a non-critical contributor, the same shape as the Redis `cache`
  group): a down Garage is an operator observation on `/health`, never a pod re-routing signal. It is
  reachable on `/health/storage` when a profile pins
  `management.endpoint.health.group.storage.include: storage`.
- **Runtime roles that reach Garage:** the API deployment (document catalog/metadata), the
  ingestion-worker deployment (document payloads) and the workflow-worker deployment (checkpoint
  payloads). The `agentflow-mcp-lab` fixture never does (no JDBC/driver path).

## 7. Integration tests

The `GarageS3AdapterIT` suite is the §9-equivalent contract suite against the real pinned Garage
fixture — the same image the compose stack runs (`dxflrs/garage:v2.4.1`), wired the same way
(endpoint override, region `garage`, path-style addressing, static credentials, bounded timeouts,
`RequestChecksumCalculation.WHEN_REQUIRED`, `StandardRetryStrategy`). No cloud account, no external
network, no shared bucket — the class owns its container and its `it/` prefixes, and sweeps them
best-effort after the run.

```bash
# The full Garage suite (the whole §9 contract against the real fixture):
./gradlew :apps:agentflow-app:integrationTest --tests '*GarageS3AdapterIT'

# Or the whole integration tier (every Testcontainers suite, same order):
./gradlew integrationTest
```

The suite is Docker-backed and is not part of `./gradlew check` (a separate source set —
`src/integrationTest`). Run it before touching the adapter, the wiring or the contract. The suite
leaves the bucket clean afterwards, so re-running it starts from an empty suite.

Before any test runs, the suite proves the fixture's own contract: `awaitBucket()` confirms the
auto-bootstrapped bucket exists (bounded `headBucket`), then `verifyBucketPrivacy()` (S10-02A)
shells into the container over the admin path and asserts website (public) access is off — a public
bucket fails the suite fast (Section 3.2).

## 8. How to wire a new consumer

A new consumer is any module that needs to read or write objects. Follow this checklist — it is the
acceptance criteria of this guide:

1. **Check the module map first.** Only `knowledgebase` and `workflowexecution` may depend on
   `storage` today (arrows 22/23). A new module (or a new consumer of an existing one) that gains a
   `→ storage` edge needs an ADR — do not sneak the import past the boundary gates.
2. **Depend only on the root package.** Import the nine sanctioned types from
   `com.example.agentflow.storage` (`ObjectStoragePort`, `ObjectReference`, `ObjectMetadata`,
   `CreateObjectRequest`, `OpenedObject`, `ObjectListPage`, `DeleteResult`, `ObjectStorageException`,
   `ObjectStorageErrorCode`). Never import `com.example.agentflow.storage.adapter.*`, never import
   `software.amazon.awssdk.*`, never construct the adapter or the S3 client in the consumer.
3. **Authorize before the port is called.** Derive the tenant from the verified security context (or
   a stored event re-checked against PostgreSQL); check access against the consumer's own metadata
   row `(tenantId, resourceId)`; generate the tenant-scoped key; only then call the port. The adapter
   never sees or checks `tenantId` — it is not a tenant authorization mechanism.
4. **Persist the reference, not the bytes.** Store `ObjectReference` (bucket/key/contentType/size/
   `sha256`) alongside the metadata row; keep the bytes in Garage. Never store content, secrets,
   prompts or tenant ids in object metadata.
5. **Handle the taxonomy by code, never by message.** Catch `ObjectStorageException`; use
   `code()` to classify. Retry (bounded, jittered — yours, not storage's) only for `UNAVAILABLE` and
   `TIMEOUT`; never retry `NOT_FOUND`, `ACCESS_DENIED`, `INVALID_*` or `PERMANENT_FAILURE`. Read
   `requestId()` for correlation when the failure carries one.
6. **Read with stream ownership.** `get` returns a caller-owned stream — close it with
   try-with-resources, read in chunks, never `readAllBytes()`. Re-verify the checksum against the
   stored metadata before trusting the content.
7. **Never claim an object that was never verified.** Upload is object-then-metadata-row: the
   metadata row is committed (with the outbox record, in the same transaction) only after the
   object is stored and verified; a `put` failure means no row is created. Delete is
   object-then-terminal: `DELETED` is entered only after a successful object delete.

Sketch (illustrative — APIs are in the root package's code, normative):

```java
// knowledgebase-style: upload a document (S10-02's path).
String key = documentObjectKey.generate(tenantId, documentId, contentType);   // server-generated
try {
    ObjectReference ref = storage.put(new CreateObjectRequest(
            key, stream, contentType, declaredLength, declaredSha256, Map.of("source", "upload")));
    metadataRowRepository.insert(key, ref, tenantId, documentId);               // same transaction as outbox
} catch (ObjectStorageException e) {
    if (e.code().retryable()) { /* bounded retry — caller-owned, never storage's */ }
    // No row, no outbox on a failed put — never a row pointing at a missing object.
}

// knowledgebase-style: read back for re-ingestion / re-verification.
try (OpenedObject obj = storage.get(key)) {
    ObjectMetadata meta = obj.metadata();              // size, sha256, contentType, lastModified
    try (InputStream in = obj.stream()) {
        digest.updateReadChunks(in);                    // bounded-memory, never readAllBytes()
    }
    // Re-verify the digest against the persisted sha256 before trusting the content.
} catch (ObjectStorageException e) {
    // NOT_FOUND → the consumer reports insufficient evidence, never an invented result.
}
```

The consumer does **not** import the adapter, the SDK or the client. The bean is already wired by the
opt-in configuration — inject `ObjectStoragePort` (or the concrete `GarageS3Adapter` from a test
fixture) and use it. Consumers do not re-wire the client, the endpoint or the credentials.

The landed document-originals consumer is `knowledgebase`'s `DocumentObjectStorageService` (`S10-02B`):
it is exactly the checklist above applied to the document-originals path — the verified tenant and the
server-issued `documentId` come from the caller (never the client), the key is generated by the
`DocumentObjectKey` builder (`documents/<tenantId>/<documentId>`), the stream is transferred to the
port with a declared `contentLength` and the declared `sha256`, and the reference the port returns is
the only thing the caller keeps. The `documents` row is committed (with the outbox record) only after
the upload succeeds — the orchestration that wires this service (`S10-02C`) is deliberately separate.

## 9. Troubleshooting

| Symptom | Likely cause | Safe action |
|---|---|---|
| App startup fails with `agentflow.storage.endpoint is required when agentflow.storage.enabled=true` | storage enabled but no endpoint (or an unknown profile) | set `agentflow.storage.endpoint` (or `AGENTFLOW_OBJECT_STORAGE_ENDPOINT`), or leave storage disabled |
| App startup fails with `AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY is required` | storage enabled but the credential env var is missing | set both `AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` and `_SECRET_KEY`; never copy them into config or logs |
| `GET /health/storage` → DOWN (`object-storage unavailable`) | Garage down/unreachable, endpoint wrong, wrong port (default `:3900`), or credential mismatch | check `docker compose … ps garage` and `docker logs agentflow-garage`; check the endpoint/bucket/region in the local config against `.env`; a DOWN is an operator observation, never a liveness restart |
| `ACCESS_DENIED` on every call | the runtime credential is not granted on the bucket (wrong key, or the Garage backend never saw this key) | Garage grants at the key level (`ADR-013`): the runtime credential must match the backend's default key (local dev) or be a scoped key granted on the working bucket; admin ops are out-of-process (`docker exec agentflow-garage garage …`), never through the app |
| `UNAVAILABLE`/`TIMEOUT` everywhere | network fault, Garage unreachable, or exhausted retry budget | retry bounded in the caller; check the Garage container health and network reachability; the client is bounded (`connection-timeout-seconds`/`request-timeout-seconds`, `max-retry-attempts`), never hangs indefinitely |
| `INVALID_REQUEST` on `put` | declared `contentLength`/`sha256` mismatch with the actual bytes | fix the declared length/checksum; the adapter verifies against the actual stream and never silently accepts a mismatch |
| `INVALID_KEY` | key blank/oversized/contains control characters or `..` | fix the key generation — it is server-side and consumer-owned; never pass a client-supplied key |
| Integration suite fails at container start | Docker daemon not reachable | start Docker and retry (`docker info`); the suite pins the compose image and needs nothing else |
| `list` page refused (`INVALID_REQUEST`) | provider returned an out-of-order or truncated page | a truncated page without a cursor is a refusal by design — do not swallow it; report the contract violation upstream |
| `get`/`head` → `PERMANENT_FAILURE` with no stored `checksum-sha256` | object was written without a declared checksum (or by an older path) | the stored anchor is required; re-`put` the object with a declared `sha256`, or treat the object as untrustworthy — never fabricate a digest |
| Health probe DOWN but the app looks healthy | Garage down is deliberate (non-critical) | do not remove the health contributor or add it to readiness/liveness to "fix" it — it is an operator observation by design |
| Metrics carry an unexpected label | a meter is labelled with a tenant/key/filename | that is a contract violation — fix the meter, never widen the catalogue to accommodate it |

Never delete objects manually to "fix" a drift: a confirmed orphan is reconciled by the orphan sweep
(`S10-02F`, landed — `DocumentOrphanReconciliationService`, a bounded, dry-run-by-default, audited
reconciliation pass) — it classifies every object into a verdict (never a blanket delete) and reports
the per-decision report; an operator reads the verdict set and flips `agentflow.worker.orphan-sweep-dry-run=false`
only deliberately. It never deletes an in-flight upload (grace period), a retained row (`UPLOADED`/`INDEXED`/`QUEUED`/`PROCESSING`)
or an in-flight retry (`DELETE_REQUESTED`) — those are preserved for the cleanup sweep (`S10-02E`).
Never edit the PostgreSQL metadata row to match a missing/present object — the row is authoritative
for ownership; a row without an object is reported honestly, never silently accepted.

## 10. References and boundaries

- [`object-storage.md`](../architecture/object-storage.md) — the provider-neutral contract (the spec).
- [`ADR-024`](../adr/ADR-024-object-storage.md) — consistency/security/lifecycle policy (the authority
  for upload/delete order, credential separation, no public buckets, retry classification).
- [`ADR-013`](../adr/ADR-013-s3-object-storage-garage.md) — Garage as the local backend (the
  `dxflrs/garage:v2.4.1` pin, the single-node auto-bootstrap, `docker exec` admin path).
- [`architecture/module-api.md`](../architecture/module-api.md) — the `storage` module's public API
  (the nine sanctioned types) and the adapter rules.
- [`module-map.md`](../architecture/module-map.md) — the allowed `→ storage` edges (arrows 22/23).
- `apps/agentflow-app/src/main/java/com/example/agentflow/storage/AGENTS.md` — the module's
  in-repo rules.
- [`docs/architecture/durable-execution.md`](../architecture/durable-execution.md) — checkpoints and
  the large-payload path (a consumer of this guide).
- [`docs/architecture/document-lifecycle.md`](../architecture/document-lifecycle.md) — the document
  lifecycle (the other consumer).
