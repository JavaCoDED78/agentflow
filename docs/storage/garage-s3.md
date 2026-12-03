# Garage adapter — developer guide

> **Owner:** `storage` module (`com.example.agentflow.storage`)
> **Task:** `S07-06J` (Sprint 7, P1) · `S10-02H` (Sprint 10, P1) — the §10 document-lifecycle section
> **Update:** 2026-11-29 — §10 documents the landed upload → store → commit → index → download →
> delete → reconcile path end to end (upload sequence, key convention, object reference, consistency gap,
> download/delete/retention, reconciliation, outage/retry and manual diagnostics).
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

The **§10 document-lifecycle section** (`S10-02H`) is the developer/operator companion for the
`knowledgebase` consumer: it documents the landed upload → store → commit → index → download →
delete → reconcile path end to end — the sequence, the key convention, the object reference, the
consistency gap and its backstop, the download/delete/retention semantics, the outage behaviour
and the manual diagnostics, plus the reproducible local verification scenario. It links to
[`docs/architecture/document-lifecycle.md`](../architecture/document-lifecycle.md) (the state machine)
and [`docs/rag/pipeline.md`](../rag/pipeline.md) (the pipeline that consumes the committed document)
instead of re-stating either.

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

### 3.3 Kubernetes runtime credentials (`S15-23`)

The Kubernetes demo cluster wires storage through a dedicated **runtime Secret** — never the
bootstrap Secret — and a dedicated **provisioning gate**:

- `scripts/garage-provision-k8s.sh` — the admin/provisioning path (`ADR-024` rule 5). It shells
  into the Garage StatefulSet pod over the container-local RPC and never sees or uses the app's
  runtime credential beyond the Key ID (a public identifier). It idempotently creates the bucket
  (if missing), verifies the bucket is private (website access refused otherwise), creates the
  **runtime key** (least-privilege: `read` + `write` on the bucket, never `--owner`, never
  `--create-bucket`) when absent, re-verifies the grant (and removes drift), and writes the
  credential into the **runtime Secret** (`agentflow-garage-runtime-secret` by default —
  distinct from the bootstrap Secret `agentflow-garage-secret`, never the same object). Every
  credential value is carried only by temp files (600, deleted at exit) and the `kubectl` stdin
  pipe — never on a command line, never printed, never in Git or the repo.
- The app chart's storage block renders the non-secret `AGENTFLOW_OBJECT_STORAGE_*` entries
  (`ENABLED`/`ENDPOINT`/`BUCKET`/`REGION`) into the ConfigMap and, for the three storage roles
  (`api` / `workflow-worker` / `ingestion-worker`), one name-only `envFrom: secretRef` entry per
  role pointing at the runtime Secret. The default render leaves storage off (no runtime Secret
  reference, no storage ConfigMap entries); the local overlay enables it with the in-cluster
  endpoint.
- `application-kubernetes.yml` binds `agentflow.storage.enabled` from the environment
  (`AGENTFLOW_OBJECT_STORAGE_ENABLED`), and since the kubernetes profile has **no default
  endpoint**, a missing `endpoint` with storage enabled fails boot loudly at startup.

```bash
bash scripts/garage-provision-k8s.sh                      # bucket + runtime key + Secret (idempotent)
bash scripts/garage-provision-k8s.sh --new-key agentflow-runtime-2   # rotation (see below)
```

**Rotation without losing access** (the app keeps working throughout — the old key is deleted by
the operator only after the new key serves the app):

1. Run `bash scripts/garage-provision-k8s.sh --new-key <new-name>` — it creates and grants the
   NEW key, re-points the runtime Secret at it, and leaves the old key untouched.
2. Restart the app roles — `kubectl rollout restart deploy -n agentflow-local -l app.kubernetes.io/instance=agentflow` — so the pods read the new credentials (envFrom is not hot-reloaded).
3. Verify the app with the new credentials (the storage health contributor, the document upload
   path — the same contract as `S10-02`) and confirm the bucket is still reachable.
4. Delete the OLD key: `kubectl exec -n agentflow-local <garage-pod> -- /garage key delete agentflow-runtime`.

An interrupted rotation can never lock the app out of the bucket — the old key stays valid
until the operator deletes it explicitly. The Secret is only ever written at key creation time
(the secret is not re-derivable for an existing key); a re-run of the script is always a safe
verify-only pass — and it verifies the key the Secret actually references, never the `--key`
default: when the Secret is provisioned, the script resolves the key it carries (by access key
ID, a public identifier) and verifies THAT key, so a re-run after an interrupted rotation can
never re-create a rotated-and-deleted key or re-point the Secret at the wrong one.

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

## 10. Document lifecycle — the landed path (`S10-02H`)

> **Owner:** `knowledgebase` — the document-storage contract's consuming path over the `storage` port.
> Every state, service and knob in this section is in code today; nothing here is a plan.

This section documents the full life of one uploaded document — validate → store → commit → index →
download → delete → reconcile — riding on the storage contract in §4 of this guide. It is the
developer/operator companion to
[`docs/architecture/document-lifecycle.md`](../architecture/document-lifecycle.md) (the state machine)
and [`docs/rag/pipeline.md`](../rag/pipeline.md) (the pipeline that consumes the committed document) —
both are linked, never re-stated. The `S10-02B`…`S10-02G` halves landed in the same sprint and each
follow-up in the
[sprint-10 devlog](../devlog/sprint-10-document-ingestion.md) records its own verification.

### 10.1 The journey, end to end

```mermaid
flowchart LR
    V["DocumentService#upload<br/>validate + bound (S10-03)<br/>in the caller"] --> S["DocumentObjectStorageService#storeOriginal<br/>object stored + verified (S10-02B)"]
    S --> C["DocumentUploadCommitter<br/>row UPLOADED + outbox event, one txn (S10-02C)"]
    C --> W["DocumentIndexingWorker<br/>claim + extract + chunk + embed + index (S10-13)"]
    W -->|document.indexed| X["INDEXED"]
    X --> R["readback / retrieval<br/>tenant-scoped, in the query (S10-14)"]
    X --> D["DocumentDeleteService<br/>DELETE_REQUESTED → DELETED (S10-02E)"]
    S -.->|commit lost| O["orphan object"]
    O --> SW["DocumentOrphanSweepScheduler<br/>reconcile (S10-02F)"]
    D -.->|transient delete failure| CL["DocumentCleanupScheduler<br/>retry cleanup (S10-02E)"]
```

The row is the source of truth for every decision the pipeline makes (ADR-002); the object is the
payload behind it. Two rules hold across the whole journey:

- **Object first, row second, never the reverse** (ADR-024 rule 2): the object exists — and has been
  checksum-verified — before a single `documents` row is committed, and a committed row can never
  point at a missing object. A crash between the store and the commit is the one gap; it is closed by
  the orphan sweep, never by silent acceptance.
- **No exactly-once, ever.** The upload is at-least-once-safe by idempotency key; the worker is
  at-least-once by inbox dedup + `ON CONFLICT` upsert; the delete is idempotent; the sweep and the
  cleanup re-drive are safe to run repeatedly.

### 10.2 Upload sequence — object first, row second

`knowledgebase.application.DocumentService#upload` turns a validated, bounded upload into a durable,
queued document in `ADR-024` rule 2 order (`S10-02C`):

1. **Duplicate check** — `documentRepository.findByTenantAndSha256(tenantId, sha256)` (the
   `(tenant_id, sha256)` key, plan §8.2). A content-identical upload is absorbed: the existing
   document is returned with **no new row, no new event, no new object**. The lookup is tenant-scoped
   inside the query, so another tenant's content-identical payload is indistinguishable from a
   missing one — a cross-tenant upload is a fresh upload (`S10-19`).
2. **Server-issued identity** — `documentId` (a fresh `UUID.randomUUID()`, stable across a retry) and
   the server-owned `object_key` via the `DocumentObjectKey` builder (two-arg form — no extension
   hint today; `documents.mime_type` is the source of truth for the payload type, never the key).
3. **Store + verify** — `DocumentObjectStorageService#storeOriginal` transfers the stream to the
   `ObjectStoragePort` with the declared `contentLength` and the declared `sha256`. The declared
   length is enforced by the adapter's bounded reader; the declared checksum is verified against the
   computed digest; the reference it returns is the only thing the caller keeps. This is a **network
   call made before any durable state is written** — it never holds a pooled connection.
4. **Commit + enqueue** — `DocumentUploadCommitter#commit` commits the `documents` row (status
   `UPLOADED`) and the `agentflow.document.ingestion-requested.v1` outbox record in **one
   transaction** (invariant 3, ADR-004). Parsing and embedding are never awaited on this path — the
   document is enqueued for the worker and the web layer (not wired yet — see `docs/rag/pipeline.md`
   §7) is the caller that would answer `202 Accepted`.

The planned `UPLOAD_PENDING` initial state is **not persisted** — ADR-024 rule 2 forbids a metadata
row before the object exists, so the flow has no persisted in-flight state.

**Failure shapes.** A validation failure or a duplicate absorb leaves nothing committed and publishes
no event. A store failure (transient `UNAVAILABLE`/`TIMEOUT`, or a structural rejection) leaves
nothing committed — no row, no event — and propagates the port's error unmodified. A commit failure
*after* a successful store leaves the object stored and uncommitted: the reference is logged, a
**best-effort delete** of the object is attempted (idempotent — a missing key is a success), and the
original failure is rethrown. A silent success is never reported.

### 10.3 Key convention and the object reference

- **Key convention** (`DocumentObjectKey`): `documents/<tenantId>/<documentId>[.<ext>]` — two
  server UUIDs plus an optional content-type hint. The optional extension is a sanitised,
  whitelisted hint (`pdf`, `txt`, `md`, `rtf`, `html`, `csv`, `json`, `xml`, `png`, `jpg`, `jpeg`,
  `gif`), never the client filename and never a path segment — the key can never carry a `..`
  traversal or a hostile suffix (`S10-04`). The landed upload path builds the key **without** the
  hint (`of(tenantId, documentId)`); the authoritative content type is the `documents.mime_type`
  column, not the key.
- **Object reference** (`ObjectReference`) — the provider-neutral handle the port returns and the only
  thing the caller keeps: `bucket`, `key`, `contentType`, `size` (actual bytes), `sha256` (verified
  digest). It is persisted alongside the metadata row; the bytes live in Garage.
- **The `document.version` metadata marker** — the row optimistic-lock `version` is stamped as the
  bounded metadata entry `document.version` on the stored object, the one piece of document identity
  the key does not carry. It is what the orphan sweep recognises to find which row version an object
  was written under — and it is the only metadata entry the adapter accepts at store time beyond the
  `checksum-sha256` anchor.
- **Credits, keys and filenames are never in object metadata.** The only sanctioned metadata is the
  bounded `document.version` marker plus the required `checksum-sha256` anchor, never tenant ids,
  document names or secrets.

### 10.4 The consistency gap (and the backstop)

The landed upload has exactly one gap, and it is the honest one:

```text
store (object written, checksum-verified)  ──►  commit (row + event, one txn)
        │                                       │
        └── crash here → the object is orphaned: stored, no row, no event
```

The commit-failure path mitigates it in-process (best-effort delete + logged reference), but a crash
between the store and the commit defeats the compensation. The guarantee is therefore **not** "no
orphan ever exists" — it is "an orphan is never silently accepted": the object is old enough to be a
safe orphan candidate and is classified by the orphan sweep (§10.8), which is the designed backstop
for objects no row reaches. Note the asymmetry this preserves: a row never points at a missing object
(store before commit), while an object with no row is at worst an orphan — visible, classified,
sweepable — never a hidden silent state.

No exactly-once claim is made anywhere in this section: upload is at-least-once-safe by content
idempotency, the worker is at-least-once by inbox dedup + `ON CONFLICT` upsert, the delete is
idempotent, and both sweeps are safe to re-drive.

### 10.5 Download — the safe read (`S10-02D`)

The ingestion worker is the read-side consumer. `IngestionService#index` drives the trusted
`knowledgebase` read port `DocumentPayloadStore` (not a Garage client) and hands the verified bytes to
the extractor. Its implementation, `ObjectStorageDocumentPayloadStore`:

1. **Trusted-row read** — given the `(tenant_id, document_id)` pair from the event, it re-reads the
   owning `documents` row by that pair — the tenant predicate **inside the query itself**, so a
   missing and a cross-tenant (or forged) pair are indistinguishable and no port call happens;
2. **Key cross-check** — the stored object key is parsed and cross-checked against the claimed
   `(tenant_id, document_id)` pair; a corrupt or hand-forged row is refused fail-closed before
   any port call (`PAYLOAD_KEY_MISMATCH`);
3. **Bounded streaming read** — the declared size is the hard buffer bound (plus one chunk for the
   oversize check); a row declaring more than `MAX_SAFE_PAYLOAD_BYTES` is refused outright; the
   bytes are read in bounded 8 KiB chunks — never `readAllBytes()` on the port stream;
4. **Verification before trust** — the actual byte count and an incrementally-computed SHA-256 are
   verified against the trusted row's declared size and digest **before** the payload is handed to
   Tika/PDFBox. A short/oversized/digest/key-mismatch stream is a controlled
   `DocumentPayloadIntegrityException` (typed permanent fault — `PAYLOAD_MISSING` /
   `PAYLOAD_SIZE_MISMATCH` / `PAYLOAD_CHECKSUM_MISMATCH` / `PAYLOAD_KEY_MISMATCH` — carrying a
   redacted summary, never the key, digest, size or content): the document is marked `FAILED`, the
   ingestion is recorded as a permanent failure and nothing is indexed; a transient port failure
   (`UNAVAILABLE` / `TIMEOUT`) propagates unmodified to the caller's error policy.

The event carries only identity (the `documentId` and the parent `knowledgeBaseId`) plus correlation
headers — **never** the key, size or checksum — so a forged event can never drive a cross-tenant
read: the read answers from the trusted row or it fails closed. An outage during the read never
produces an `INDEXED` document without its original — the read is the gate (`S10-02G`, §10.9).

### 10.6 Delete — `DELETE_REQUESTED` → `DELETED` (`S10-02E`)

`knowledgebase.application.DocumentDeleteService` drives the deletion in the ADR-024 rule 3 order —
**not** one transaction, because the network call must never hold a pooled connection:

1. **Read the trusted row** by `(tenant_id, document_id)` — a missing and a cross-tenant pair are
   indistinguishable (`404`);
2. **Transition** to `DELETE_REQUESTED` through the single writer — the guarded conditional
   update releases the document from whatever state it was in (a `PROCESSING` document is claimed
   by the delete, so a stale worker write `PROCESSING → INDEXED` after the request affects zero rows);
   a document already in `DELETE_REQUESTED` or `DELETED` is the idempotent repeated delete
   (`ALREADY_ABSENT` — never a second transition, never a second object delete);
3. **Delete the object** — the idempotent `DocumentObjectStorageService#deleteOriginal` (`ALREADY_ABSENT`
   is a success); a missing key is not an error;
4. **Commit** — `DocumentDeleteCommitter` flips `DELETE_REQUESTED → DELETED` (guarded, single
   transaction) and deletes the tenant-scoped `document_chunks` and writes the `DELETE`/`DOCUMENT`
   audit row (`ADR-025`) in **one** transaction — a rollback of any one rolls the rest back, so the
   terminal state can never diverge from its chunks or its audit record.

**Transient failure.** An `UNAVAILABLE`/`TIMEOUT` object delete leaves the document in the retryable
`DELETE_REQUESTED` state, returns `RETRYABLE_FAILURE` with the safe failure code and records **no**
audit row — the terminal `DELETED` is never recorded without a successful object delete. The
`DocumentCleanupScheduler` (`agentflow.worker.cleanup-sweep-enabled`, default off, enabled by the
`ingestion-worker` role; cadence `cleanup-sweep-fixed-rate-ms`, default `5000` ms; per-pass bound
`cleanup-sweep-batch-size`, default `16`) re-drives the pending rows oldest-first on a bounded cadence
— a Garage outage at delete time never leaves a document stuck, and one failing item never stops the
batch. **Terminal failure** propagates unmodified; the document stays in `DELETE_REQUESTED` for the
sweep to re-drive on the next tick.

Once a document is in `DELETE_REQUESTED` or `DELETED`, chunks are excluded from retrieval (the
`findNearest` / `findByKeyword` status predicate) — an in-flight deletion can never surface as a
false hit.

### 10.7 Retention

Retention is defined by what is preserved and what is never auto-deleted:

- **No automatic deletion of live data.** The only auto-delete path anywhere is the orphan sweep
  (below), and it preserves every retained row — a live or `FAILED` `documents` row is kept, with
  its object. Retention is a human/operator decision: the explicit `delete` command is the only
  path to `DELETED`, and retention of the document itself is whatever the row says.
- **In-flight uploads** (object stored, row not yet committed) are protected by the grace period —
  an object younger than the grace period (`agentflow.worker.orphan-sweep-grace-period-ms`, default
  1 hour) is never deleted by the orphan sweep (`PRESERVED_ACTIVE_UPLOAD`).
- **Retained rows** (`UPLOADED` / `QUEUED` / `PROCESSING` / `INDEXED`) and a `FAILED` row keep their
  object — `PRESERVED_RETAINED`, never touched by the sweep. A stale `FAILED` row (older than the
  stale cutoff) is **reported** to the operator, never auto-deleted.
- **In-flight retry** — a `DELETE_REQUESTED` row's object is owned by the cleanup sweep, never the
  orphan sweep (`PRESERVED_IN_FLIGHT_RETRY`).
- **`DELETED` row whose object was never removed** is the one object the sweep may delete (after the
  grace period) — and a row with no tenant-scoped object is the safe-orphan case. A `DELETED` row
  with no object is a no-op, never an error.
- **Retention is schema-only.** The `documents` table carries a nullable `retained_until` column (`V3_3_18`: the retention deadline for object + chunks), but no code reads it today — no TTL, no auto-expire, no retention-policy flag, no sweep that deletes on that deadline. A document is retained exactly as long as its row says; do not add a retention mechanism without an ADR.

### 10.8 Reconciliation — the orphan sweep (`S10-02F`)

`knowledgebase.application.DocumentOrphanReconciliationService` is the bounded, dry-run-by-default
sweep of the document-originals prefix. Its trigger is `DocumentOrphanSweepScheduler`
(`agentflow.worker.orphan-sweep-enabled`, default off, enabled by the `ingestion-worker` role;
cadence `orphan-sweep-fixed-rate-ms`, default `60000` ms). Each pass:

- **Object side** — a bounded `list` over `documents/<tenantId>/<documentId>` (never the whole
  bucket) + `head` + a diff against the tenant-scoped `documents` rows; every listed object is
  classified into a **closed verdict** — never a blanket delete:
  `DELETED` (live pass) · `DRY_RUN_WOULD_DELETE` (dry-run) · `PRESERVED_ACTIVE_UPLOAD` ·
  `PRESERVED_RETAINED` · `PRESERVED_IN_FLIGHT_RETRY` · `REPORTED_UNPARSEABLE_KEY` ·
  `REPORTED_CROSS_TENANT` · `REPORTED_MISSING_OBJECT` · `REPORTED_STORAGE_FAILURE` ·
  `REPORTED_AUDIT_FAILURE`.
- **Deletion gate** — an object is deleted only when it is a safe orphan (no tenant-scoped row, or a
  `DELETED` row whose object was never actually removed) **and** older than the grace period; the
  deletion is idempotent (`ALREADY_ABSENT` is a success) and, in the live pass, its `DELETE`/`DOCUMENT`
  audit row (`ADR-025`, actor `agentflow-worker`) is written — a dry-run pass deletes nothing and
  writes no audit row.
- **Row side** — bounded per-tenant scans (`findStaleFailedRows`, `findMostRecentRows`) report stale
  `FAILED` records and dangling rows for the operator — never deletes for them.
- **Bounded** — `orphan-sweep-max-objects-per-pass` (default 32), `list-page-size` (default 50,
  1–100), `max-tenants-per-pass` (default 4), `max-rows-per-tenant` (default 16). One failing head or
  delete is surfaced in the report, never swallowed, never retried inside the pass.

The sweep is a **backstop, never a source of truth**: the `documents` row is authoritative for
ownership, and the sweep reconciles objects against it — never the reverse.

### 10.9 Outage and retry (`S10-02G`)

The outage behaviour is a contract-level property, proven by the real stop/restart/stall-server
integration suite (`GarageDocumentStorageOutageIT`, §7 of this guide), never a mock:

- **The streaming `put` is the one exception** — the caller's non-re-readable `InputStream` cannot be
  re-sent by the SDK, so the adapter issues the streaming `put` through a **single-attempt client**
  (`putClient`, `maxAttempts=1`). Every non-streaming operation stays on the shared client
  (`StandardRetryStrategy`, `maxAttempts = max-retry-attempts + 1`, default 3 → at most 4 attempts).
  The bounded backoff with a fresh stream is the **caller's** policy (invariant 12) — today the local stack does
  not wire an automatic retry loop; the outage integration suite drives the retry explicitly (a fresh
  `InputStream` after the recovery) and asserts the upload commits exactly once.
- **Retryable vs terminal.** Only `UNAVAILABLE` and `TIMEOUT` are retryable. Upload: a store failure
  leaves nothing durable — no row, no event, no object; the caller retries with a fresh stream after
  the recovery. Read: a retryable failure leaves the document in `PROCESSING`, never `INDEXED`; the
  retry after recovery completes exactly once, with the verified bytes equal to the payload. Delete:
  a transient failure leaves the row retryable (`DELETE_REQUESTED`); the bounded sweep completes it
  after the outage — one audit row, no duplicate.
- **Network timeout** is transient, never terminal, in all three paths (upload/download/delete) —
  the stall-server test proves the upload/read/delete classify as retryable.
- **Terminal failures** (structural `4xx`, `ACCESS_DENIED`, `INVALID_*`, `PERMANENT_FAILURE`) propagate
  unmodified — the document stays in whatever honest state it was in.

### 10.10 Manual diagnostics

The document lifecycle gives the operator a small, fixed surface of checks — never by querying the
object bytes, only by looking at the row + the object:

- **Bucket state** — `docker exec agentflow-garage /garage bucket list` and `bucket info agentflow`
  (the S10-02A recovery path); `docker compose --file infra/compose/docker-compose.yml --profile core ps garage` and `docker logs agentflow-garage` for the container.
- **`/health/storage`** — when a profile pins `management.endpoint.health.group.storage.include: storage`, `GET /health/storage` reports `UP` / `DOWN` with the fixed safe detail (`object-storage reachable` / `object-storage unavailable`) — an operator observation, never a readiness/liveness restart.
- **The `agentflow.storage.operation.*` meters** — `agentflow.storage.operation.total`, `.errors.total` and `.latency.seconds` (labels `operation` ∈ {`put`/`get`/`head`/`list`/`delete`}, `result` ∈ {`succeeded`,`failed`} — never a tenant, key or filename). A `DOWN` Garage shows up there as failed operations with no labels to misread.
- **The document row** — `SELECT status, updated_at, version FROM documents WHERE tenant_id = <tenant> AND id = <documentId>` (or the `documents` repository read behind the app) — `UPLOADED`/`QUEUED`/`PROCESSING` means in flight; `INDEXED` is terminal; `FAILED` with a safe `error_code`/`error_summary` means a permanent failure to investigate (§10.11's verification commands cover the pipeline; the `docs/rag/pipeline.md` §7 gap notes the absence of a web controller); `DELETE_REQUESTED` is the retryable cleanup state and is **owned by the cleanup sweep**; `DELETED` is terminal.
- **Audit + log** — the `DELETE`/`DOCUMENT` audit row (`ADR-025`) is written in the same transaction as the terminal state (and by the orphan sweep with actor `agentflow-worker`); the log carries the reference (document id, key, size, checksum) on a commit-failure compensation. Neither is a document dump.

Never delete or edit object bytes or metadata rows manually to "fix" a drift — a confirmed orphan is reconciled by the sweep; the row is authoritative for ownership, never the other way.

### 10.11 Clean-room verification — the reproducible local scenario

The scenario the plan's acceptance asks for — a clean environment reaches upload → index → download → delete — is reproducible today with the integration suites and the local stack, no web controller required:

1. **Bring the base stack up** (PostgreSQL+pgvector, Redis, Garage):
   `docker compose --file infra/compose/docker-compose.yml --profile core up -d`
2. **Verify the bucket contract** (idempotent — safe to re-run):
   `bash scripts/garage-provision-bucket.sh`
3. **Run the lifecycle suites** — these spin their own pinned containers (Testcontainers, the same images the compose stack runs) and exercise the landed paths for real:
   `./gradlew :apps:agentflow-app:integrationTest --tests '*DocumentServiceIT' --tests '*IngestionIndexingIT' --tests '*GarageDocumentStorageOutageIT' --tests '*DocumentDeleteCommitterIT'`
   - `DocumentServiceIT` — the upload path (object first, row + event in one transaction; content-identical duplicate absorb; commit-failure rollback);
   - `IngestionIndexingIT` — the claim → extract → chunk → embed → index path (the download half);
   - `GarageDocumentStorageOutageIT` — outage/recovery/timeout/cross-tenant/checksum-mismatch;
   - `DocumentDeleteCommitterIT` — the delete committer (tombstone + chunk delete + audit row, atomic).
4. **Inspect the bucket** (operator view, never the app's runtime credential):
   `docker exec agentflow-garage /garage bucket list` / `bucket info agentflow` — the lifecycle objects land under `documents/<tenantId>/<documentId>`.
5. **Tear down** when done: `docker compose ... --profile core down` (add `-v` only on a clean stack you want to drop).

The output of step 3 is the honest answer to "does it work end to end": the six outage tests, the upload tests and the committer tests all green against the real pinned images — no mock, no shortcut. If a step fails, stop: a red suite means the guide is not reproducing, not that the scenario is "optional".

## 11. References and boundaries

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
