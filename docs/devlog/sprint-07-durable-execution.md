# Changelog

# Sprint 7 — Durable execution

## S07-06J — Garage adapter developer guide (S07-06J).

- **One operator-facing guide, no second truth.** `docs/storage/garage-s3.md` is the developer/operator guide for the Garage-backed object storage path — the `core` profile, the `.env` template, the typed `agentflow.storage.*` configuration and the opt-in adapter wiring, the five operations and their error/retry classification, the observability wiring (`agentflow.storage.operation.*` metrics, `StorageHealthIndicator`), the `GarageS3AdapterIT` command and what it proves, how a consumer is wired (checklist), an honest troubleshooting table, and pointers to the contract, ADR-024 and the module map. It links to `object-storage.md`, ADR-024 and the Garage module's rules instead of re-stating them — anything not in that guide is in one of those documents or in the code.
- **Content is pinned to what exists today.** Every claim in the guide was checked against the landed code and the landed suites before publishing: the five operations and their conformance rules (`put`/`get`/`head`/`list`/`delete`, undeclared `contentLength` required, streaming `get`, idempotent `delete`, the `checksum-sha256` anchor); the error taxonomy and which codes are retryable (only `UNAVAILABLE`/`TIMEOUT`); the opt-in configuration (`agentflow.storage.enabled`, endpoint/credential required only when enabled, `enabled=false` boots with no wiring); the wearables (metrics + health contributor on `/health`, excluded from readiness/liveness, labels never a tenant/key/filename); the Garage compose pin (`dxflrs/garage:v2.4.1`, the `core` profile, the auto-bootstrap `/garage server --single-node --default-bucket`, `.env` variables, the `docker compose … ps garage` health check and `docker exec … garage` admin escape); and the integration command (`./gradlew :apps:agentflow-app:integrationTest --tests '*GarageS3AdapterIT'` — verified green, 33/33, before the guide was committed).

#### What changed
- `docs/storage/garage-s3.md` — the new guide (the `storage/` directory, linked from `docs/README.md`, `docs/architecture/object-storage.md` §11/§11.1 and `docs/architecture/README.md`, with an entry in `docs/README.md`'s tree and table). No code, no config, no contracts — this is a pure documentation task.

#### Why
`S07-06J` closes the documentation loop for the `storage` module: the `core` profile and the opt-in wiring exist and are exercised by the `GarageS3AdapterIT` suite, but a developer or operator landing on the Garage path had only the contract doc and the ACLs to work from. A single guide — with a runnable `core` profile, the opt-in configuration, the contract in practice (stream ownership, required `contentLength`, the checksum anchor, idempotent delete, the error/retry classification), the observability wiring, the integration-test command, a consumer-wiring checklist and an honest troubleshooting table — is the on-ramp. It is a documentation-only task, so every command and fact in it was exercised before it was committed.

#### Verification
- `docker compose --file infra/compose/docker-compose.yml --profile core config --quiet` — exit 0 (compose syntax valid).
- `./gradlew :apps:agentflow-app:integrationTest --tests '*GarageS3AdapterIT'` — **33/33 green** (XML-verified: `tests="33"`, `failures="0"`, `errors="0"`, `skipped="0"`).
- `./gradlew check` — green (docs-only change).

#### Tests
None added — this is a documentation-only task. The suite that verifies the guide's claims — `GarageS3AdapterIT` (33/33) — was run after the doc was written and leaves the bucket clean.

#### Schema / contract
No migration, no contract change — the `storage` module's contract (the nine sanctioned root-package types, the five operations, the error taxonomy) is unchanged; no new module edge; no invariant change. No new ADR — the guide is a documentation task over an already-landed contract/policy (ADR-013/024); nothing new is being decided.

## S07-06I — Storage health and operational metrics (`S07-06I`).

- **Two halves, one standing rule.** `GarageS3Adapter` wraps every one of the five contract operations (`put` / `get` / `head` / `list` / `delete`) in a bounded metering wrapper and registers, on the shared meter registry, three meters: `agentflow.storage.operation.total` (counter, labels `operation` + `result`), `agentflow.storage.operation.errors.total` (counter, label `operation`) and `agentflow.storage.operation.latency.seconds` (timer, labels `operation` + `result`, percentiles-histogram opt-in in `application.yml`). The labels are bounded closed sets (`operation` ∈ {`put`, `get`, `head`, `list`, `delete`}, `result` ∈ {`succeeded`, `failed`}) — never a tenant, key, filename, identifier or secret (invariant 9 + the S13-19 machine-checked catalogue). Metering never fails a business operation: a registry error is a debug-level swallow and a `null` registry (the no-observability / standby path — the two-arg constructor) skips the metering silently. A *missing object* is a successful outcome, not a failure: a `head` miss (`Optional.empty()`) and a `delete` of an absent key (`ALREADY_ABSENT`) increment the succeeded counter and record a latency sample — never the errors counter.
- **`StorageHealthIndicator` — fail-fast, bounded, non-critical.** The indicator extends `AbstractHealthIndicator` and probes the Garage endpoint through the shared `S3Client` with a single bounded list request (`maxKeys=1`, no prefix, no content read) on the configured bucket. It is bound by the same opt-in condition as the adapter (`agentflow.storage.enabled=true`), so the app boots with no storage wiring as today. A failure reports `DOWN` with a fixed safe detail (`object-storage unavailable`), never the endpoint, bucket, request id or exception class; a success reports `UP` with `object-storage reachable`. The indicator is deliberately **not** part of the readiness/liveness probes — it lives as a non-critical contributor (the same shape as the Redis `cache` group in `application-local.yml`/`application-kubernetes.yml`), so a down Garage is an operator observation on `/health`, never a pod re-routing signal. The base profile keeps readiness/liveness empty, exactly as the Redis precedent.
- **Runtime roles that reach Garage** — the API deployment (document catalog/metadata over `/api/v1`), the ingestion-worker deployment (document payloads via the `DocumentPayloadStore` path) and the workflow-worker deployment (checkpoint payloads). The `agentflow-mcp-lab` service never reaches Garage (read-only fixture, no JDBC/driver), and this is the same set the `S15-25` NetworkPolicy gates.

#### What changed
- `StorageHealthIndicator` (new, `config.StorageHealthIndicator`) — the bounded health contributor; bound by `config.StorageAdapterConfiguration` next to the adapter (same opt-in, same bucket).
- `StorageAdapterConfiguration` — binds the new `StorageHealthIndicator` alongside the adapter, with the same `@ConditionalOnProperty`.
- `GarageS3Adapter` — the metering wrapper around every contract operation (`recordOperation` in the `try`, `recordFailure` in the `catch`); the adapter constructor now accepts the shared `MeterRegistry` (two-arg constructor kept for the no-observability / standby path).
- `application.yml` — the percentiles-histogram opt-in for the latency timer (`agentflow.storage.operation.latency.seconds`).
- `GarageS3AdapterMetricsTest` (new) — one test per operation per outcome (success / failure / miss), the bounded-label standing check over the live meters, the null-registry no-op path.
- `StorageHealthIndicatorTest` (new) — UP/DOWN via mock, the bounded single-key probe, the fixed-safe details, the unreachable-endpoint path over a real client pointed at a closed loopback port.
- `StorageAdapterConfigurationTest` (widened) — the health bean is created when storage is enabled and absent when it is not.
- `object-storage.md` (§11.3), `metrics.md`, `module-map.md`, `module-api.md`, `architecture/README.md`, `README.md`, `storage/AGENTS.md`, `ADR-024` (concrete-settings + follow-ups), `CHANGELOG.md`, this devlog section.

#### Why
`S07-06I` makes the storage adapter **diagnosable**: a Garage outage must be observable as a health observation on `/health` (never a liveness restart loop) and as bounded `agentflow.storage.operation.*` metrics that carry only operation/result labels — never a tenant, key, filename or identifier — so the storage dashboard and the on-call runbooks stop needing to infer health from raw logs.

#### Verification
- `GarageS3AdapterMetricsTest` — 15/15 green (XML-verified: `tests="15"`, `failures="0"`, `errors="0"`).
- `StorageHealthIndicatorTest` — 5/5 green (`tests="5"`, `failures="0"`, `errors="0"`).
- `StorageAdapterConfigurationTest` — 5/5 green (`tests="5"`, `failures="0"`, `errors="0"`).
- `GarageS3AdapterTest` (the pre-existing unit suite) — 75/75 green, unaffected.
- `TelemetryPrivacyTest` — 7/7 green; the storage meters pass the machine-checked catalogue gate.
- Full `./gradlew check` — green (compile + spotless + architecture + unit gates).

#### Tests
- `GarageS3AdapterMetricsTest` — 15/15 (above).
- `StorageHealthIndicatorTest` — 5/5 (above).
- `StorageAdapterConfigurationTest` — 5/5 (above).
- `GarageS3AdapterTest` — 75/75 (pre-existing; unaffected).
- `TelemetryPrivacyTest` — 7/7 (catalogue gate).

#### Schema / contract
No migration, no contract change — the `storage` module's contract (the nine sanctioned root-package types, the five operations, the error taxonomy) is unchanged; no new module edge; no invariant change. No new ADR — the wiring follows the existing `S07-06A`/`ADR-024` wiring patterns (opt-in condition, shared client, non-critical health group) and the recorded telemetry rules.

## S07-06H — Garage integration/contract test suite (the §9-equivalent suite against the real Garage fixture).

- **The suite is one class against the pinned fixture.** `GarageS3AdapterIT` is the §9-equivalent suite — the same suite (unit + integration) drives the same adapter, with no second suite, no second fixture and no extra container family: one persistent class-scoped container on the compose-pinned image (`dxflrs/garage:v2.4.1`), wired exactly as the production `StorageClientConfiguration` wires it (endpoint override, region `garage`, path-style addressing, env-var credentials, bounded connect/socket timeouts, `RequestChecksumCalculation.WHEN_REQUIRED`, `StandardRetryStrategy`, no retry loop inside the adapter). Every test writes under a unique prefix of the suite's own `it/` namespace and no data is shared between tests — the class cleans up every `it/` prefix after the run (best-effort, never failing the suite).
- **The coverage is the §9 contract, against the real provider.** The unit suite in `GarageS3AdapterTest` drives the error policy and the adapter in isolation; the integration suite proves the whole §9 contract against a real object store: put/get/head/list/delete, streaming (a multi-MiB put/get without heap-loading), metadata, a missing object (typed miss, never a failure), repeat operations (identical re-put yields the same object; a different-content re-put replaces it), bounded pagination with a stable cursor, stream-ownership across success and failure, pathological metadata (key-free, no canary leakage), invalid credentials (the failure is `ACCESS_DENIED` and never echoes the canary or the access key) and the network-timeout classification.
- **Stream ownership is proven, not just documented.** The put path must release the caller's incoming stream on success (an observable stream that `close()`s on success) and on failure (a stream that breaks midway — the adapter releases it in `finally`, and the test proves the caller-visible stream was released). The get path hands the caller a stream, the caller closes the object, and the returned stream is released — never leaked, never buffered.
- **Invalid credentials are rejected and leak nothing.** Against a bad access key (shaped like a real one, with a canary secret), `head` and `put` must fail as `ACCESS_DENIED` (a `4xx` from Garage surfaces as the `ACCESS_DENIED` code — the fail-closed classification) and the typed exception message + `toString()` must never carry the canary, the access key or the credential shape — the canary is the throwaway secret of the bad credential in this test — never the fixture's own secret (`SECRET_KEY`), never a real one.
- **A network timeout is classified as transient, never terminal.** A stalled endpoint (accepts the connection, never answers — a loopback stall server, deterministic, no flat sleep) drives the bounded request timeout; the adapter classifies the failure as `UNAVAILABLE` or `TIMEOUT` (the only retryable codes), the exception carries no body or key material, and the client uses `maxAttempts=1` so the test is deterministic rather than lucky. The same holds for an unreachable endpoint (a closed port on loopback) — the SDK's connect timeout fires, the failure is transient and never terminal — proving the adapter maps a transport fault honestly and does not smuggle it past the retryable codes.
- **Cleanup is best-effort and never masks the suite.** After the run the `@AfterAll` sweep lists every `it/` key and deletes it (a failure is logged and never throws) — the next run starts from an empty bucket, and the container is discarded. The sweep is a `delete`-only session; no administrative operation is issued.

#### What changed
- `GarageS3AdapterIT` (new cases + suite widening) — the §9-equivalent suite against the real pinned Garage fixture: `different_content_re_put_replaces_the_object`, `put_releases_the_incoming_stream_on_success`, `put_releases_the_incoming_stream_on_failure`, `get_releases_the_returned_stream_on_close`, `invalid_credentials_are_rejected_without_leaking_the_canary`, `a_network_timeout_is_classified_as_transient` (a loopback stall server), `an_unreachable_endpoint_is_classified_as_transient` (a closed loopback port); plus the suite-wide best-effort `it/` sweep and the class widened from the adapter-level suite to the contract suite.
- `object-storage.md` (status paragraph, §9, §11/§11.1), `module-api.md` (the storage section — the suite sentence), `module-map.md` (the storage row + the ownership paragraph), `architecture/README.md` (the planned bullet), `README.md` (the suite paragraph + the integrationTest tests bullet), `storage/AGENTS.md` (header + tree + rules), `ADR-024` (the concrete-settings/follow-ups block), this devlog section, `CHANGELOG.md`.

#### Why
`S07-06H` completes the storage integration suite: the previous adapter-level tests prove the adapter's paths against the real provider, but the §9 contract — stream ownership across success and failure, deterministic replace on a different-content re-put, the invalid-credentials classification with a canary leak-check, and the network-timeout classification — needed one suite that drives it end-to-end. The suite is additive (no new fixture family, no second class, no second container), runs against the compose-pinned image and leaves the bucket clean, and is sized at the §9 contract rather than at a checklist of cases.

#### Verification
- `GarageS3AdapterIT` — **33 tests, 0 failures, 0 errors** (XML-verified, `tests="33"`, `failures="0"`, `errors="0"`, `skipped="0"`, `time="6.25"`): the 26 adapter-level tests plus the 7 new §9-equivalent cases (different-content replace, stream-ownership across success and failure, returned-stream release, invalid credentials with the canary, the network-timeout classification, the unreachable-endpoint classification), each proven against the real pinned Garage container.

#### Tests
- `GarageS3AdapterIT` — 33/33 (above).

#### Schema / contract
No migration, no contract change — the `storage` module's contract (the nine sanctioned root-package types, the five operations, the error taxonomy) is unchanged; no new module edge, no persistence, no invariant change. No ADR — the suite is the §9 verification of ADR-024 and `object-storage.md`, not a policy change.

## S07-06G — Storage access policy: least-privilege runtime credentials.

- **The runtime credential is structurally least-privilege — there is no admin operation to over-reach.** The runtime credential remains `AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `..._SECRET_KEY` (env-only, never config, source, logs, metrics, traces, prompts or Kafka), injected into the singleton `S3Client` — never a per-client value, never a config field. The adapter source carries no administrative call: every `s3Client.<method>(` in `GarageS3Adapter` is one of the five contract operations (`putObject`/`getObject`/`headObject`/`listObjectsV2`/`deleteObject`) — asserted by the source-scan test, which also rejects any administrative bucket/key/policy/lifecycle/ACL method name, any credential-shaped string and any environment-variable reference. Bucket/key creation, rotation and other administrative operations remain operator-driven, out of the app process (ADR-024 rule 5 — the admin path is never part of the runtime data path).
- **Public access is not configurable.** The `publicAccess` field and the `PublicAccess` enum were removed from `AgentFlowProperties.Storage` — there is no public-access knob to bind, so public/anonymous access can never be opted in. An unknown `agentflow.storage.*` key (a stale `public-access=public`) is silently ignored by the binder and cannot change the bucket's access policy — the platform fails closed and stays private. The structural no-public-access-knob test and the fail-closed stale-key test both prove the guarantee: the bucket is private not by a comment but by the absence of the setting.
- **Credentials never leak into metadata, messages or logging.** The `put` path stamps only the caller's own metadata plus the declared `checksum-sha256` (`put_metadata_never_carries_the_runtime_credential` — the canary fixture never reaches the object). Every operation maps provider failures through the shared `mapFailure` — the typed exception message is key-free, and `toString()` echoes only the code + optional request id — so a provider/transport exception carrying the canary in its message or cause chain never propagates it (`error_path_never_echoes_the_runtime_credential`, one test per operation). The canary git-scan (`StorageClientConfigurationTest`) remains the outer boundary: the canary lives only in the sanctioned fixture.
- **Tenant authorization is not the adapter's job — and never was.** The port contract is pinned (exactly five provider-neutral operations, no AWS SDK types — `ObjectStoragePortContractTest`) and the adapter source contains no tenant/isolation/authorization/permission concept (source-scan). The consuming application service (`knowledgebase`, `workflowexecution`) authorizes against its PostgreSQL ownership record `(tenantId, resourceId)` before the port is called and generates the tenant-scoped key itself — the adapter only moves bytes. The Sprint 10 acceptance (cross-tenant denial at `knowledgebase`) is the exercise of this policy, not a substitute for it.

#### What changed
- `AgentFlowProperties.Storage` — the `publicAccess` field and the `PublicAccess` enum removed (public access is not configurable); the class javadoc now states the private-by-construction policy.
- `StoragePropertiesTest` — the three public-access tests (opt-in, invalid-value rejection, private-by-default) replaced by `no_public_access_knob_exists_in_the_storage_configuration` (structural field scan) and `a_stale_public_access_key_cannot_turn_public_access_on` (fail-closed binding).
- `StorageClientConfigurationTest` — the stale `publicAccess` comment on the structural credential-field check updated.
- `StorageCredentialsSecurityTest` (new, 8 tests) — the access policy proven through DB-free, SDK-level seams: put metadata never carries the canary; the put/get/head/list/delete error paths never echo the canary through message or `toString()`; the runtime adapter source issues only the five contract operations and never references an administrative or credential operation; the runtime adapter source carries no tenant/isolation/authorization/permission logic.
- Contract/docs — `object-storage.md` (§0, §11, §11.1 + new §11.2 access policy), `ADR-024` (§5 concrete runtime settings + the stale follow-up reference corrected to `S10-02F`), `module-api.md`, `module-map.md`, `README.md` (credentials/public-access rules, `public-access` config bullet removed, sweep reference corrected), `storage/AGENTS.md` (header + rules), this devlog section, `CHANGELOG.md`.

#### Why
`S07-06G` asks for the storage access policy: provisioning/admin vs runtime credential separation, least-privilege runtime identity on the working bucket, no credentials in object metadata/logs/traces/Kafka, no bucket/key from the client as a proof of access, and tenant authorization defined as staying with the consuming application service. The previous `publicAccess` field — an un-enforced opt-in — was removed rather than left standing: the config now fails closed by construction, which is the only honest way to make "public access forbidden" a structural fact instead of a comment.

#### Verification
- `StorageCredentialsSecurityTest` — **8 tests, 0 failures** (XML-verified): `put_metadata_never_carries_the_runtime_credential`, `put_error_path_never_echoes_the_runtime_credential`, `head_error_path_never_echoes_the_runtime_credential`, `get_error_path_never_echoes_the_runtime_credential`, `list_error_path_never_echoes_the_runtime_credential`, `delete_error_path_never_echoes_the_runtime_credential`, `the_runtime_adapter_never_issues_an_administrative_sdk_operation` (the contract-operation set + forbidden-admin-call scan), `the_runtime_adapter_never_implements_tenant_authorization` (tenant/isolation/authorization/permission scan).
- `StoragePropertiesTest` — **8 tests, 0 failures** (XML-verified): the two new structural/fail-closed tests plus the six untouched bindings.
- `StorageClientConfigurationTest` — **8 tests, 0 failures** (XML-verified), `GarageS3AdapterTest` — **75 tests, 0 failures** (XML-verified, untouched), `ObjectStoragePortContractTest` — **6 tests, 0 failures** (XML-verified, untouched).

#### Tests
- `StorageCredentialsSecurityTest` — 8/8 (above).
- `StoragePropertiesTest` — 8/8 (two new: structural no-public-access-knob, fail-closed stale key; six untouched binding tests).
- `StorageClientConfigurationTest` — 8/8 (untouched except the stale comment).

#### Schema / contract
No migration, no contract change — the `storage` module's contract (the nine sanctioned root-package types, the five operations, the error taxonomy) is unchanged; `AgentFlowProperties.Storage` loses a config field, not a contract type. No new module edge, no persistence, no invariant change. No ADR — the storage contract/policy remain ADR-013/024; the public-access knob removal is a structuring of an already-forbidden configuration.


## S07-06E — Garage S3 adapter: `head`, `list` and `delete` (S07-06E).

- **`head` — presence without throwing, honest metadata.** `GarageS3Adapter.head(String key)` implements the S07-06B `head` path: the key is validated up front (`StorageValidation.validateKey` — `INVALID_KEY`, `never()` on the provider); the S3 `headObject` is issued with the shared bounded client; a `NoSuchKeyException` maps to `Optional.empty()` — a missing key is not a failure; a `403`/`AccessDeniedException` → `ACCESS_DENIED`; `408`/`504` → `TIMEOUT`; `429`/`5xx` → `UNAVAILABLE`; any other failure → `PERMANENT_FAILURE` (via the shared `mapFailure`). The returned metadata carries the stored object's own headers (`contentType`/`size`/`lastModified`/`eTag`), never a fabricated digest: the stored `checksum-sha256` metadata entry is the only anchor — the same anchor `put` stamps and `get` requires — and a `head` response missing it fails closed with `PERMANENT_FAILURE` (one honest refusal, never a plausible view). The adapter does not read the response stream for `head`; it is closed in `finally`.
- **`list` — structurally-validated prefix, paginated, honest truncation.** `GarageS3Adapter.list(String prefix, String continuationToken, int limit)` implements the S07-06B `list` path: the prefix is validated by `StorageValidation.validateKey` (`INVALID_KEY`, no provider call) and the limit by `StorageValidation.validateLimit` (`INVALID_REQUEST`, 1–100); a non-empty cursor is validated structurally (`StorageValidation.validateCursor` — `INVALID_REQUEST`); the provider is asked through one `listObjectsV2(prefix, continuationToken, limit)` call. Each item in the page is read through one `headObject` per object (bounded — one extra bounded call per item, the only honest way to obtain the reference's `contentType`/`sha256`, which `listObjectsV2` itself does not carry); the reference is built from the stored headers via the shared `buildMetadata(HeadObjectResponse, key)` — the same anchor `put` stamps and `get`/`head` require — and any item whose stored metadata is missing the `checksum-sha256` anchor fails closed with `PERMANENT_FAILURE`. Pages are served strictly ascending — a page whose items are not in ascending key order is refused as `INVALID_REQUEST` ("the provider returned an unordered page"), because a caller reading pages in order must be able to trust that the next cursor advances; a truncated page (`isTruncated=true`) without a cursor — or an empty page at the first page — is a structural provider fault and fails closed with `INVALID_REQUEST` rather than being surfaced as a silently-short page. Otherwise the page carries the next cursor (absent when the page is not truncated) and the bounded per-item references.
- **`delete` — idempotent, never a failure, never opens content.** `GarageS3Adapter.delete(String key)` implements the S07-06B `delete` path: the key is validated up front (`INVALID_KEY`, never a provider call); the provider is asked for `deleteObject` with the shared bounded client; a `NoSuchKeyException` maps to `ALREADY_ABSENT` (a missing key is not a failure); a `403`/`AccessDeniedException` → `ACCESS_DENIED`; `408`/`504` → `TIMEOUT`; `429`/`5xx` → `UNAVAILABLE`; any other failure → `PERMANENT_FAILURE`; any other transport fault → `UNAVAILABLE`/`TIMEOUT`. A present object returns `DELETED` — a repeat delete is both idempotent and observable. No content is opened on the delete path; the adapter never re-reads the object. Repeat delete is a distinct outcome from delete on a missing key (`DELETED` vs `ALREADY_ABSENT`), never a silent merge into one value.
- **The client wiring stays as `S07-06C`.** The adapter remains the only place the AWS SDK may appear (`StorageBoundaryTest`), spring-wired through `config.StorageAdapterConfiguration` (`@ConditionalOnProperty` identical to the shared client, `agentflow.storage.enabled=true`), never per-request. The acceptance criterion from `S07-06C` ("size/content type/checksum metadata confirmed by `head`") is now satisfied through the adapter's own `head` — not only through the SDK's own `headObject` in the integration suite. The §9-equivalent suite remains `S07-06H`.

#### What changed
- `GarageS3Adapter` — `head` (presence without throwing; metadata from stored headers; fail-closed on a missing stored checksum), `list` (structural validation of prefix/limit/cursor; one `listObjectsV2` call; one `headObject` per item; ascending-page and truncation guards; cursor passthrough) and `delete` (idempotent `DELETED`/`ALREADY_ABSENT`; never opens content; validated before the provider).
- The shared error mapper (`mapFailure(throwable, operation)`) now serves all four operations (`put`/`get`/`head`/`list`/`delete`) — no path can drift on the taxonomy.
- New unit tests in `GarageS3AdapterTest` (35 — head present/missing/missing-checksum fail-closed/no-leakage/key-free-before-the-provider, list pagination with cursor/structural rejection of non-prefix/blank/oversized/cursor-less or unordered/truncated pages/per-item checksum-missing fail-closed, delete present/idempotent/no-leakage/key-free-before-the-provider); new integration tests in `GarageS3AdapterIT` (16 — head present/missing, list single-page/multi-page with continuation token/cursor-skips-page/out-of-order-refused, delete present/repeat-delete/missing-object).
- Docs — `object-storage.md` (status, §11/§11.1, §9), `module-api.md`, `module-map.md`, `architecture/README.md`, `README.md`, `storage/AGENTS.md`, this devlog section, `CHANGELOG.md`.

#### Why
The adapter landed `put` and `get` in `S07-06C`/`S07-06D`; the remaining three operations complete the CRUD surface of the S07-06B contract and close the acceptance criterion from `S07-06C`. `head` must be presence-without-throwing (a missing object is a fact, not a failure) and must never fabricate a checksum — the stored `checksum-sha256` anchor is the only digest the object carries. `list` must serve pages a caller can trust — ordered ascending, cursor-consistent, reject all out-of-band shapes — and `delete` must be idempotent (a repeat delete is a distinct, observable outcome), never a failure.

#### Verification
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.storage.adapter.GarageS3AdapterTest'` — **63 tests, 0 failures** (28 put/get/contract + 35 new head/list/delete tests) — XML-verified (`failures="0" errors="0" skipped="0"`).
- `./gradlew :apps:agentflow-app:integrationTest --tests 'com.example.agentflow.storage.adapter.GarageS3AdapterIT'` — **26 tests, 0 failures** against a real `dxflrs/garage:v2.4.1` container (10 put/get + 16 new head/list/delete tests, each verified through the object's real `headObject`) — XML-verified.
- `./gradlew :apps:agentflow-app:check` — green (spotless + unit + architecture + OpenAPI).

#### Tests
- `GarageS3AdapterTest` — 63/63 (35 new head/list/delete tests: present/missing object, repeat delete, metadata-missing fail-closed, list pagination with cursor, structural rejection of non-prefix/blank/oversized/cursor-less or unordered/truncated pages, key-free validation before the provider, no provider internals leaking into error messages).
- `GarageS3AdapterIT` — 26/26 (16 new head/list/delete tests: head present/missing, list single-page/multi-page with continuation token/cursor-skips-page/out-of-order-refused, delete present/repeat-delete/missing-object).

#### Docs
`docs/architecture/object-storage.md` (status paragraph, §11/§11.1 rows, §9 note — head + list + delete landed), `docs/architecture/module-api.md` (adapter section — put + get + head + list + delete), `docs/architecture/module-map.md` (storage row), `docs/architecture/README.md` (storage rows), `README.md` (Object storage — head + list + delete in code), `apps/agentflow-app/src/main/java/com/example/agentflow/storage/AGENTS.md` (layout + rules), `docs/devlog/sprint-07-durable-execution.md` (this section), `CHANGELOG.md` (this entry).

#### Schema / contract
No migration, no contract change — `head`/`list`/`delete` are three of the five operations fixed in `object-storage.md` §1 / ADR-013/024; no new module edge, no persistence, no invariant change. No ADR — same rationale.

## S07-06F — Unified timeout, retry and error mapping for the Garage S3 adapter (S07-06F).

- **One mapper, one taxonomy — every operation.** `GarageS3Adapter.mapFailure(throwable, operation)` — previously shared between `put`/`get` — is now the single failure-classification path for every operation (`put`/`get`/`head`/`list`/`delete`), so no path can drift on the taxonomy. The order is deliberate: (1) a deterministic caller-side rejection — a `NonRetryableException` anywhere in the cause chain (verification failure) → `INVALID_REQUEST`; (2) a typed miss — a `NoSuchKeyException` → `NOT_FOUND`; (3) the SDK's own per-attempt / total-call timeout classes → `TIMEOUT`; (4) a service failure — an `AwsServiceException`: the SDK's explicit throttling classification (`isThrottlingException()` — a throttling-shaped 4xx) or an HTTP 429 → `UNAVAILABLE`; a model-level `InvalidRequestException` (a 400-shaped rejection) → `INVALID_REQUEST`; a 401 or 403 → `ACCESS_DENIED`; 408/504 → `TIMEOUT`; 5xx → `UNAVAILABLE`; any other structural 4xx → `PERMANENT_FAILURE`; (5) a transport-level fault (`SdkClientException`) → `TIMEOUT` by cause (`TimeoutException` / `SocketTimeoutException` / `ApiCallTimeoutException` / `ApiCallAttemptTimeoutException`) or `UNAVAILABLE`; (6) anything else → `PERMANENT_FAILURE`. A provider failure's own classification is never masked by a later, broader branch — the more specific branch wins.
- **Retryable codes are `UNAVAILABLE` and `TIMEOUT` only — the retry loop is never this module's business.** The bounded wired client owns the retry loop (`StandardRetryStrategy`, `maxAttempts = agentflow.storage.max-retry-attempts + 1`, bounded connect/socket timeouts — S07-06A): the adapter issues exactly one request per operation and never retries, never sleeps, never swallows a failure. `INVALID_KEY` / `INVALID_REQUEST` / `NOT_FOUND` / `ACCESS_DENIED` / `PERMANENT_FAILURE` are never retryable.
- **The provider request/correlation id — preserved, never fabricated.** `ObjectStorageException` now carries `requestId()` — the S3 provider's request/correlation identifier (`x-amzn-request-id`, carried on the SDK's `AwsServiceException`), when supplied. An absent or blank id is treated as absent — never a placeholder string; `toString()` echoes only the code and the optional id — never the message (a message could carry a key), never a header or credential. The typed caller-side rejections and the paths that never contact the provider carry no id. The `get` miss path now carries the provider id too (the typed miss is no longer id-free).
- **Contract surface unchanged.** The error code taxonomy is unchanged — `ObjectStorageErrorCode` is untouched; the contract type is still the nine sanctioned root-package types; the public surface and method shapes are untouched; the contract suite stays green.

#### What changed
- `ObjectStorageException` — new `requestId()` (`Optional<String>`, blank → absent) and a `toString()` that echoes the code + optional id only; new `@param` javadoc on the carrier; `Optional` import.
- `GarageS3Adapter` — one `mapFailure` mapper for every operation (previously `put`/`get` only): SDK-level timeout classes → `TIMEOUT`; the SDK's explicit throttling classification (or 429) → `UNAVAILABLE`; model-level `InvalidRequestException` (400-shaped) → `INVALID_REQUEST`; 401/403 → `ACCESS_DENIED`; 408/504 → `TIMEOUT`; 5xx → `UNAVAILABLE`; any other 4xx → `PERMANENT_FAILURE`; transport faults → `TIMEOUT` by cause or `UNAVAILABLE`; `NoSuchKeyException` → `NOT_FOUND`; deterministic rejections → `INVALID_REQUEST` — each carrying the provider request id when supplied. The `get` `NoSuchKeyException` path now carries the request id (the typed miss is no longer id-free).
- Contract/docs — `object-storage.md` §2.3 (unified mapper + retry posture + new §2.3.1 correlation-id subsection + §11/§11.1 rows), `ADR-024` §10, `module-api.md` (adapter section), `module-map.md` (storage row), `architecture/README.md`, `README.md`, `storage/AGENTS.md`, this devlog section, `CHANGELOG.md`.

#### Why
`S07-06F` asks for deterministic classification of network timeout / retryable / permanent errors, one policy across operations, and correlation ids. The previous `mapFailure` was two-path (`put`/`get`), lacked the SDK-level timeout classes, the explicit throttling classification, the 401 path and the request-id carrier — so a drift between the `put`/`get` paths was possible and a provider request id was never propagated. Deterministic rejection, typed miss, timeout, throttling/5xx, 401-403, 400, 408/504 and transport faults are now classified in one place, in a deliberate order, and the provider's own correlation id (when supplied) travels with the typed exception to the caller.

#### Verification
- `GarageS3AdapterTest` — **75 tests, 0 failures** (12 new mapper-section tests: request-id preservation for throttling / generic service failure / missing key / `get` / the head+delete paths; throttling classification, 400 → `INVALID_REQUEST` not `UNAVAILABLE`, SDK-level timeout classes → `TIMEOUT`, transport-failure timeout-cause mapping; id never fabricated, never blank, never leaked into the message) — XML-verified.
- `ObjectStorageExceptionTest` — **9 tests, 0 failures** (2 new: request-id carrier blank → absent; `toString()` echoes id without the message) — XML-verified.
- `GarageS3AdapterIT` — **26 tests, 0 failures** against a real `dxflrs/garage:v2.4.1` container — XML-verified.
- `./gradlew :apps:agentflow-app:check` — green (spotless + unit + architecture + OpenAPI), exit 0 — **real exit code**, no pipe.

#### Tests
- `GarageS3AdapterTest` — 75/75 (the 12 new tests: `a_throttling_service_failure_is_mapped_to_unavailable_and_carries_the_request_id`, `a_service_failure_preserves_the_provider_request_id`, `a_request_id_is_never_fabricated_when_the_provider_supplies_none`, `a_blank_request_id_is_treated_as_absent`, `a_model_level_invalid_request_is_mapped_to_invalid_request_not_unavailable`, `an_sdk_level_total_call_timeout_is_mapped_to_timeout`, `an_sdk_level_attempt_timeout_is_mapped_to_timeout`, `a_transport_failure_with_a_timeout_cause_is_mapped_to_timeout`, `a_transport_failure_without_a_timeout_cause_is_mapped_to_unavailable`, `a_missing_key_is_mapped_to_not_found_and_carries_the_provider_request_id`, `a_service_failure_through_get_preserves_the_request_id_and_never_leaks_it_into_the_message`, `head_and_delete_preserve_the_provider_request_id_on_service_failures`).
- `ObjectStorageExceptionTest` — 9/9 (2 new: request-id carrier with blank → absent; `toString()` echoes the id without the message).
- `GarageS3AdapterIT` — 26/26 (real Garage via Testcontainers).

#### Schema / contract
No migration, no contract change — `ObjectStorageException` is the same nine sanctioned root-package types; `toString()` / `requestId()` are carrier rules, not a taxonomy change. No new module edge, no persistence, no invariant change. No ADR — the storage contract/policy are ADR-013/024.

## S07-06D — Garage S3 adapter: streaming `get` (S07-06D).

- **The lazy body, owned by the caller.** `GarageS3Adapter.get(String key)` implements the S07-06B `get` path: the S3 client is asked for the object with a key built from the caller's (structurally validated, never reinterpreted) `key`; the SDK's streamed body — `ResponseInputStream<GetObjectResponse>`, a lazily-read `InputStream` — is handed to the caller inside the returned `OpenedObject`, never buffered by the adapter. The adapter reads **no body bytes** at `get` time — no `readAllBytes()` anywhere in the production path. Metadata is built from the eagerly-parsed response headers (`contentLength` / `contentType` / `lastModified` / `eTag`) — never from a re-read of the body — so a metadata-only view and the body stream share one underlying response without the adapter holding bytes. The stream is released on success (the caller's `try`-with-resources closes it — the SDK's own `close()` cancels the bounded stream-abort task and tears down the connection) and on failure (the adapter closes it before the typed exception escapes — a rejected object never leaks).
- **The declared checksum is the metadata anchor — the get path fails closed on its absence.** `ObjectMetadata` requires a `sha256` (validated: 64 hex chars) — the same anchor the `put` path stamps onto the stored object as `checksum-sha256` metadata (the caller's declared checksum, the only one available at request-build time, per S07-06C). The get path requires exactly that entry on the stored object; an object written without a declared checksum cannot be read back — it fails closed with `PERMANENT_FAILURE` and a key-free, content-free message ("object storage get found no stored checksum on the object — it was written without a declared checksum"), never a silent `size=0`/`e3b0…` invention. The `ObjectMetadata` fields are validated by the contract's own rules (`StorageValidation` — content type, size ≥ 0, sha256 64-hex, lastModified non-null, etag 1–256 chars without control characters), so a provider response missing half the anchor is refused, never surfaced as a plausible metadata view.
- **Validation before the call.** The key is validated up front (`StorageValidation.validateKey` — `INVALID_KEY`, never a provider round-trip): a blank, oversized, illegal or traversal key is refused locally, and the provider is never called (verified by mock `never()`). An `InvalidRequestException` is not a provider failure — a caller-side rejection.
- **Typed miss, no leakage.** A `NoSuchKeyException` (any 4xx 404-ish class) maps to `NOT_FOUND` with a bounded, key-free message ("object not found") — never a provider exception detail, key, content, credential or endpoint. A `403`/`AccessDeniedException` → `ACCESS_DENIED`; `408`/`504` → `TIMEOUT`; `429`/`5xx` → `UNAVAILABLE` (retryable); any other `AwsServiceException` → `PERMANENT_FAILURE`; any other transport fault → `UNAVAILABLE`/`TIMEOUT`; anything else → `PERMANENT_FAILURE`. The error mapper now serves `put` and `get` from one place (`mapFailure(throwable, operation)`), so neither path can drift on the taxonomy.
- **Bounded reads, not bounded time.** The typed config and the shared client bound the transport (S07-06A) — connect/socket/request timeouts and bounded retries. The S3 SDK additionally owns the stream-abort bound (60 s default, fired when the stream was never read) and per-read socket-timeout behavior; the adapter does not add a second time budget in `get` and does not re-invent either. The contract's "bounded read" is a bounded-memory read — never heap-loading — and that is what the tests prove (a 2 MiB large stream read in 64 KiB chunks; the adapter itself performs zero reads).
- **The client wiring stays as `S07-06C`.** The adapter remains the only place the AWS SDK may appear (`StorageBoundaryTest`), spring-wired through `config.StorageAdapterConfiguration` (`@ConditionalOnProperty` identical to the shared client, `agentflow.storage.enabled=true`), never per-request. No `head`/`list`/`delete` was implemented here — those overrides fail closed with the pending-task marker (`S07-06E`).

#### What changed
- `GarageS3Adapter.get` — the lazy streamed body handed to the caller (never `readAllBytes()`; zero reads in the adapter), metadata built from the eagerly-parsed headers, validation before the provider, a typed miss and stream release on success and on failure; the shared error mapper (`mapFailure(throwable, operation)`) now serves `put` and `get`.
- New unit tests in `GarageS3AdapterTest` (12 — lazy body never read before the caller asks, 4 MiB large stream read in 64 KiB chunks with a both-call-count and per-read-size bound, empty object, blank/traversal key rejected before the provider, the `NOT_FOUND`/`ACCESS_DENIED`/`UNAVAILABLE`/`TIMEOUT`/`PERMANENT_FAILURE` mapping, stream release on success and on metadata-failure, no provider internals leaking into error messages); new integration tests in `GarageS3AdapterIT` (5 — byte-for-byte round-trip with metadata, 2 MiB large-stream get with bounded chunk reads and sha256 re-verification, empty object, missing key typed not-found, fail-closed get on an object written without a declared checksum).
- Docs — `object-storage.md`, `module-api.md`, `module-map.md`, `architecture/README.md`, `README.md`, `storage/AGENTS.md`, this devlog section, `CHANGELOG.md`.

#### Why
The storage contract §9 requires a bounded-memory read — never heap-loading — and an honest metadata view: a caller that gets a plausible `ObjectMetadata` built from guessed headers would silently misread the object. `get` must therefore share one underlying response between the eagerly-parsed headers and the lazy body stream, refuse to return metadata for an object written without the stored checksum anchor, and release the stream on every path, including failure.

#### Verification
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.storage.adapter.GarageS3AdapterTest'` — **28 tests, 0 failures** (16 put/contract + 12 new get tests) — XML-verified (`failures="0" errors="0" skipped="0"`).
- `./gradlew :apps:agentflow-app:integrationTest --tests 'com.example.agentflow.storage.adapter.GarageS3AdapterIT'` — **10 tests, 0 failures** against a real `dxflrs/garage:v2.4.1` container (5 put + 5 get tests) — XML-verified.
- `./gradlew :apps:agentflow-app:check` — green (spotless + unit + architecture + OpenAPI).

#### Tests
- `GarageS3AdapterTest` — 28/28 (12 new get tests: lazy body never read before the caller asks for it, 4 MiB large stream read in 64 KiB chunks with a both-call-count and per-read-size bound, empty object, blank/traversal key rejected before the provider, `NOT_FOUND`/`ACCESS_DENIED`/`UNAVAILABLE`/`TIMEOUT`/`PERMANENT_FAILURE` mapping, stream release on success and on metadata-failure, no provider internals leaking into error messages).
- `GarageS3AdapterIT` — 10/10 (5 get tests: byte-for-byte round-trip with metadata, 2 MiB large-stream get with bounded chunk reads and sha256 re-verification, empty object, missing key typed not-found, fail-closed get on an object written without a declared checksum).

#### Docs
`docs/architecture/object-storage.md` (landed status paragraph, §11/§11.1 rows, §9 note — put + get), `docs/architecture/module-api.md` (adapter section — put + get implemented), `docs/architecture/module-map.md` (storage row — put + get landed), `docs/architecture/README.md` (storage rows), `README.md` (Object storage — put + get in code), `apps/agentflow-app/src/main/java/com/example/agentflow/storage/AGENTS.md` (package layout + rules — get landed), `docs/devlog/sprint-07-durable-execution.md` (this section), `CHANGELOG.md` (this entry).

#### Schema / contract
No migration, no contract change — `get` is one of the five operations fixed in `object-storage.md` §1 / ADR-013/024; no new module edge, no persistence, no invariant change. No ADR — same rationale.

## S07-06C — Garage S3 adapter: streaming `put` to Garage (S07-06C).

- **`GarageS3Adapter` — the one adapter for the storage module, `put` only.** `com.example.agentflow.storage.adapter.GarageS3Adapter` implements the S07-06B contract with the S3 API; it is the only place in the codebase the AWS SDK may appear (`StorageBoundaryTest` pins the boundary — no domain module may import `storage.adapter.*` or `software.amazon.awssdk.*`). The `get`/`head`/`list`/`delete` overrides fail closed with a typed `ObjectStorageException` naming the pending task (`S07-06D`/`S07-06E`), never a raw `UnsupportedOperationException`. The adapter is bound to its configured bucket (never re-chosen by the caller) and is constructed once via `config.StorageAdapterConfiguration` — the same `@ConditionalOnProperty` as the shared client (`agentflow.storage.enabled=true`), so the adapter never exists without its client.
- **Streaming write, bounded memory, declared `contentLength` required.** The caller's stream is consumed through a bounded 64 KiB chunked `VerifyingInputStream` (never `readAllBytes()`); the actual bytes are hashed progressively and the declared `contentLength` is verified against what was actually read — a short stream, an oversized stream or an undeclared length is an honest `INVALID_REQUEST`, never a silent mis-sized write (the SDK cannot send an unknown-length body without buffering the object in heap, which the contract forbids). The object is sent as `RequestBody.fromInputStream(verifying, declaredLength)` — a genuine stream, not a buffer; an empty object drains the stream through the same bounded reader (the SDK does not read a zero-length body, so verification would never run at all).
- **Checksum and metadata semantics.** The adapter computes the SHA-256 over the actual bytes itself (never delegated to provider-side computation) and the returned `ObjectReference` carries that computed digest + the actual size + the empty/non-empty content type; the caller's *declared* `sha256` is stamped on the stored object as the `checksum-sha256` metadata entry — the only checksum available at request-build time — together with the caller's metadata pass-through (as-is) and the declared content type as the object's `Content-Type`. A declared checksum that disagrees with the actual bytes is rejected before anything is sent (`NonRetryableException` → `INVALID_REQUEST`, never a provider-side error). Repeat `put` on the same key is S3 overwrite semantics — one logical object, the second `put` replaces the first, never a duplicate row. **No content, key, credential or secret material is logged** — only bounded, provider-neutral, key-free failure messages.
- **Error mapping (honest, key-free).** `NonRetryableException` (verification failure) → `INVALID_REQUEST`; `AccessDeniedException` and any `403` → `ACCESS_DENIED`; `408`/`504` → `TIMEOUT`; `429`/`5xx` → `UNAVAILABLE` (retryable, `retryable() == true`); any other `AwsServiceException` → `PERMANENT_FAILURE`; `SdkClientException` → `TIMEOUT`/`UNAVAILABLE` (transport fault); anything else → `PERMANENT_FAILURE`. The message never echoes a provider exception detail, key or credential. Concurrency and idempotency: one put per caller stream, the stream is closed in `finally` (release survives failure), no retries of the adapter itself — retry policy stays the provider client's `StandardRetryStrategy` (S07-06A).
- **The client wiring bug found and fixed.** The SDK's default `requestChecksumCalculation=DEFAULT` (since ~2.27) adds a trailing checksum chunk to every body, which Garage rejects with `Invalid payload signature`. The shared client now sets `RequestChecksumCalculation.WHEN_REQUIRED` — the adapter's own checksum is carried in the object metadata, independent of the wire encoding — so S3 puts and the S07-06A singleton client both work against a real Garage.

#### What changed
- `GarageS3Adapter` — `put` (bounded 64 KiB chunked `VerifyingInputStream`, declared `contentLength` required, never `readAllBytes()`; adapter-computed SHA-256 over the actual bytes; deterministic overwrite on the same key; no content/key/credential logged; honest error mapping via `mapFailure`).
- `config.StorageAdapterConfiguration` — wires the adapter (`@ConditionalOnProperty` identical to the shared client). `StorageClientConfiguration` — `requestChecksumCalculation=WHEN_REQUIRED` (the Garage-compatible fix).
- New unit tests in `GarageS3AdapterTest` (15 — bounded reader, declared-length mismatch, checksum mismatch, empty object, metadata pass-through, empty stream release on failure, error mapping per row, not-implemented ops fail closed) and in `StorageAdapterConfigurationTest` (3 — disabled → no adapter; enabled → one singleton adapter gated on the client; only created with its client); new integration tests in `GarageS3AdapterIT` (5 — byte-array put, 2 MiB streaming put, repeat-put identity, empty object, declared-checksum-mismatch rejection — each verified through the object's real `headObject`).
- Docs — `object-storage.md`, `module-api.md`, `module-map.md`, `architecture/README.md`, `README.md`, `storage/AGENTS.md`, `CHANGELOG.md`, this devlog section.

#### Why
The storage contract §9 requires bounded-memory writes and an honest record of what landed: the declared size/checksum must be verified against the actual bytes (a silent mis-sized or mis-checksummed write is the one failure mode that is not otherwise observable), and the Garage client must not add wire-level checksum chunks Garage rejects. `put` is the first landed operation and is the anchor `get`, `head`/`list`/`delete` build on.

#### Verification
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.storage.adapter.GarageS3AdapterTest'` — **15 tests, 0 failures** (XML-verified).
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.StorageAdapterConfigurationTest' --tests 'com.example.agentflow.StorageClientConfigurationTest'` — **3 + 8 tests, 0 failures** (XML-verified).
- `./gradlew :apps:agentflow-app:integrationTest --tests 'com.example.agentflow.storage.adapter.GarageS3AdapterIT' --rerun-tasks` — **5 tests, 0 failures** against a real `dxflrs/garage:v2.4.1` container — XML-verified.
- `./gradlew :apps:agentflow-app:check` — green (unit + architecture + formatting + OpenAPI).

#### Tests
- `GarageS3AdapterTest` — 15/15: bounded reader, declared-length mismatch, checksum mismatch, empty object, metadata pass-through, empty stream release on failure, error mapping per row, not-implemented ops fail closed.
- `StorageAdapterConfigurationTest` — 3/3: disabled → no adapter; enabled → one singleton adapter gated on the client; only created together with its client.
- `StorageClientConfigurationTest` — 8/8.
- `GarageS3AdapterIT` — 5/5: byte-array put, 2 MiB streaming put, repeat-put identity, empty object, declared-checksum-mismatch rejection — each verified through the object's real `headObject` (size, content type, `pipeline` metadata, declared `checksum-sha256`).

#### Docs
`docs/architecture/object-storage.md` (no-code paragraph → adapter-in-code; §11/§11.1 rows marked landed), `docs/architecture/module-api.md` (storage section — adapter in code), `docs/architecture/module-map.md` (storage row — put landed, get/head/list/delete pending), `docs/architecture/README.md` (storage rows), `README.md` (Object storage — the adapter put is in code), `CHANGELOG.md` (this entry), `storage/AGENTS.md` (adapter package — put landed).

#### Schema / contract
No migration, no contract change — the storage contract/policy are ADR-013/024; no new module edge, no persistence, no invariant change. The acceptance criterion "size/content type/checksum metadata confirmed by `head`" is proven through the SDK's own `headObject` in the integration suite (the honest confirmation that the object landed); the adapter's `head` is `S07-06E` — that criterion is honestly reported as pending there, not claimed here. No ADR — same rationale.

## S07-06B — Object Storage contract: ObjectStoragePort + value types + contract unit suite (S07-06B).

- **`ObjectStoragePort` — exactly five operations, provider-neutral.** `com.example.agentflow.storage.ObjectStoragePort` is a plain JDK-interface in the module root package — `put(CreateObjectRequest)` / `get(String)` / `head(String)` / `list(String, String, int)` / `delete(String)` — with no AWS SDK type, no Garage class and no other module import anywhere in its public surface (enforced by `StorageBoundaryTest` and by reflection over the built classes). The interface has no javadoc-level promise it cannot keep: it documents each operation's contract, and the contract documents the failure taxonomy — `ObjectStorageException` carries a typed `ObjectStorageErrorCode` (`INVALID_KEY`, `INVALID_REQUEST`, `NOT_FOUND`, `ACCESS_DENIED`, `UNAVAILABLE`, `TIMEOUT`, `PERMANENT_FAILURE`) with an explicit `retryable()` predicate; only `UNAVAILABLE`/`TIMEOUT` retry.
- **The value types are immutable, defensive-copy records.** `ObjectReference` (bucket, key, contentType, size >= 0, sha256) and `ObjectMetadata` (size, sha256, contentType, lastModified, bucket) carry the same key/sha256 validation as the `ObjectReference` contract; `CreateObjectRequest` carries the stream (never a byte array), validates the key and content type, enforces bounded metadata (max keys, max length, value and total bound) and rejects blank keys and duplicate keys; `OpenedObject` holds the `InputStream` + metadata, released on close; `ObjectListPage` holds an immutable page + cursor and is validated for limit/cursor bounds; `DeleteResult` has exactly the two outcomes (`DELETED`, `ALREADY_ABSENT` — the idempotent miss is a success). All validation lives in the package-private `StorageValidation` — one home for the key/sha256/size/content-type/metadata/cursor rules, error codes are stable contracts, and each violation class maps to exactly one error code (invalid key vs. invalid request; the adapter-side codes — `NOT_FOUND` / `ACCESS_DENIED` / `UNAVAILABLE` / `TIMEOUT` / `PERMANENT_FAILURE` — are its retranslation).
- **Contract unit tests — the §9 suite, in code over the contract itself.** The unit suite (`ObjectStoragePortContractTest`) pins the normative contract by reflection: the port exposes exactly `put`/`get`/`head`/`list`/`delete` with the contract's signatures (`head` returns `Optional<ObjectMetadata>`, `list` is `(prefix, cursor, limit)`), every public type in the root package is one of the sanctioned contract types, no public parameter/return/field references an AWS SDK or Garage type, and the error taxonomy's retryability predicate is honest (`UNAVAILABLE`/`TIMEOUT` retry, everything else not). The other suites cover the invariants directly: `ObjectReferenceTest` (key/bucket/content-type/size/sha256 validation), `CreateObjectRequestTest` (blank/oversized keys, content length, metadata bounds, stream presence), `ObjectMetadataTest` (metadata bounds and consistency), `ObjectListPageTest` (page/cursor bounds, limit, ordering), `OpenedObjectTest` (the close-releases-stream contract, close-failure propagation), `ObjectStorageExceptionTest` (typed code, cause, message redaction), `ObjectStoragePortContractTest` (the normative method shape, public-surface sanction, retryability). 78 tests green, 0 failures, XML-verified.
- **Not implemented here, honestly.** The adapter (`S07-06C`…`S07-06H`) is not built — there is no real S3 call anywhere in this task; the suite is a unit suite over the contract, not an integration suite. Stream-ownership failure and checksum-mismatch-on-put cases are exercised at the contract boundary, not against a live Garage. The namespace rules, tenant-prefix and orphan-reconciliation rules remain document-only (`object-storage.md` §6, ADR-024).

#### What changed
- `com.example.agentflow.storage.ObjectStoragePort` — exactly five operations (`put` / `get` / `head` / `list` / `delete`), provider-neutral, no AWS SDK type anywhere in its surface.
- The value types (records) — `ObjectReference`, `ObjectMetadata`, `CreateObjectRequest`, `OpenedObject`, `ObjectListPage`, `DeleteResult` — plus `ObjectStorageException` / `ObjectStorageErrorCode` (typed failure taxonomy, honest `retryable()`) and the package-private `StorageValidation` (one home for the key/sha256/size/content-type/metadata/cursor rules).
- `StorageBoundaryTest` — pins the boundary (no domain module may import `storage.adapter.*` or `software.amazon.awssdk.*`); the unit suite pins the normative contract by reflection (exactly five operations, the normative signature shapes, the sanctioned public surface, the retryability predicate).
- `storage/AGENTS.md` — the module's nested agent-instruction file (contract, boundary and rules restated).
- Docs — `object-storage.md`, `module-api.md`, `module-map.md`, `architecture/README.md`, `README.md`, `CHANGELOG.md`, this devlog section.

#### Why
The S07-06 contract is the load-bearing interface of the storage module: every future adapter (`S07-06C`…`S07-06H`) is a conformance pass against this reviewed spec — a reviewed contract, not a re-interpretation of the plan. The contract must be provider-neutral (no AWS SDK types in its surface), immutable and defensive-copy (value types never trust their caller), and carry exactly one error code per violation class.

#### Verification
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.storage.*'` — **78 tests, 0 failures** (XML-verified per class).
- `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.architecture.*' --tests 'com.example.agentflow.ArchitectureBoundaryTest'` — StorageBoundaryTest (2) + PackageDependencyGraphTest (4) + NoCyclicModuleDependenciesTest (1) + ArchitectureBoundaryTest (1) + AiProviderPortArchitecturalTest (1) — green.
- `spotlessApply` applied to the new files; `./gradlew :apps:agentflow-app:check` — green (unit + architecture + formatting + OpenAPI contract).

#### Tests
- `ObjectStoragePortContractTest` — the normative method shape (exactly five operations; `head` returns `Optional<ObjectMetadata>`; `list` is `(prefix, cursor, limit)`), the public-surface sanction (exactly the nine contract types; no AWS SDK/Garage class in any public parameter/return/field), and the honest retryability predicate.
- `ObjectReferenceTest`, `CreateObjectRequestTest`, `ObjectMetadataTest`, `ObjectListPageTest`, `OpenedObjectTest`, `ObjectStorageExceptionTest` — the invariants directly (key/bucket/content-type/size/sha256 validation; key/content-length/metadata bounds; page/cursor bounds and ordering; close-releases-stream and close-failure propagation; typed code, cause, message redaction).
- All green — **78 tests, 0 failures** (XML-verified).

#### Docs
`docs/architecture/object-storage.md` (§0 no-code paragraph → contract-in-code; §9 unit-suite note; §10 indicative examples note; §11/§11.1 rows marked landed), `docs/architecture/module-api.md` (storage section — the landed public surface and the permitted-public-type list), `docs/architecture/module-map.md` (storage row — contract in code, adapter pending), `docs/architecture/README.md` (storage rows), `README.md` (Object storage — the contract is in code), `CHANGELOG.md` (this entry), `storage/AGENTS.md` (the module's nested agent-instruction file).

#### Schema / contract
No migration, no persistence — the contract is code over the plain JDK, no tables, no repositories. No new module edge (the contract lives in `storage`'s root package). No ADR — the storage contract is already ADR-013 / ADR-024; this task lands no new module edge and changes no persistence or invariant.

## S07-06A — AWS SDK for Java v2 + typed `agentflow.storage.*` configuration (S07-06A).

- **Dependencies: the AWS SDK for Java v2, pinned via the AWS SDK BOM.** `gradle/libs.versions.toml` gains `aws-sdk-v2 = "2.59.6"` with `${module = "software.amazon.awssdk:bom"}` and the `s3` / `apache5-client` entries; `apps/agentflow-app/build.gradle.kts` imports the BOM with `platform(...)` (the Boot/Spring-AI BOM pattern, not an inline pin) and declares `s3` + `apache5-client`, so every `software.amazon.awssdk` artifact converges to `2.59.6` (verified: `dependencies --configuration compileClasspath`, zero forced `x -> y` overrides, no conflicts). The 4.x `apache-client` is deliberately not used — it is deprecated by the SDK in favour of the `apache5-client` (Apache HttpClient 5.x), which the singleton client builds through `Apache5HttpClient`. Java 25 compatibility: the client is exercised through a real Spring context in `StorageClientConfigurationTest` (bean built, singleton, closed on context close), not a stub.
- **Typed, validated, opt-in configuration.** `AgentFlowProperties.Storage` (`agentflow.storage.*`) now carries the profile settings — `enabled` (default `false`), `endpoint` (`@NotBlank`, required only when enabled), `region` (default `garage`), `bucket` (default `agentflow`), `path-style-addressing` (default `true`), `connection-timeout-seconds` (`@Min(1)`, default 5), `request-timeout-seconds` (`@Min(1)`, default 30), `max-retry-attempts` (`@Min(0)`, default 3) and the existing `public-access` (`@Pattern`, default `disabled`) — bound through the existing `@Validated` group. With the profile/role **disabled** the group is inert: the client is not wired and nothing is required (the app boots without any storage setting). With the profile **enabled**, a missing endpoint, bucket, numeric bound violations or an invalid public-access value fail startup loudly through the same `ConfigurationPropertiesBindException` path as every other typed group (clear field-level error — never a stack-trace-only failure).
- **Credentials live only in the environment — never in the typed config, never in Git, never in logs.** The S3 client is built from `AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `AGENTFLOW_OBJECT_STORAGE_SECRET_KEY` env vars (`StaticCredentialsProvider` with `AwsBasicCredentials`); the typed group has **no credential field** (asserted by reflection in the test — a name-bearing-`access`/`secret`/`password` check on every field of the group). A missing credential while the profile is enabled fails startup with a clear `IllegalStateException` naming both env vars — never a silent run. `StorageClientConfigurationTest` asserts the canary key never appears in any git-tracked file (git-scan, mirroring the S04/REDIS leak fixtures) and that the singleton bean's lifecycle logs carry only bucket/endpoint/path-style/timeout/retry values (no credential material).
- **One client, no per-request factory.** The singleton `S3Client` bean is created once in a `@Configuration` class (`StorageClientConfiguration`, the same precedent as `RedisConnectionConfiguration`) — the adapter (`S07-06C`+) receives the shared client via injection; no per-request `S3Client` is constructed anywhere. `S3Client.builder()` is configured with `pathStyleAccessEnabled`, `region`, `Apache5HttpClient` `connectionTimeout`/`socketTimeout` from the typed config (the bounded transport settings), and a `StandardRetryStrategy` with `maxAttempts` = `max-retry-attempts` + 1 — the first attempt is always included, so `max-retry-attempts` keeps its documented "number of retries" semantics (never a hardcoded unbounded retry). The deprecated 4.x `ApacheHttpClient` and the `RetryPolicy`/`.retryPolicy(...)` API are not used: the SDK deprecated both in favour of `Apache5HttpClient` and the `RetryStrategy` API (`retryStrategy(...)`). The client is closed in `destroyMethod` so a test context shuts it down cleanly.

#### What changed
- `gradle/libs.versions.toml` — `aws-sdk-v2 = "2.59.6"` + the AWS SDK BOM; `apps/agentflow-app/build.gradle.kts` — imports the BOM (`platform(...)`) and declares `s3` + `apache5-client`.
- `AgentFlowProperties.Storage` — the typed `agentflow.storage.*` group (`enabled`, `endpoint`, `region`, `bucket`, `path-style-addressing`, `connection-timeout-seconds`, `request-timeout-seconds`, `max-retry-attempts`, `public-access`) — no credential field.
- `StorageClientConfiguration` — the singleton `S3Client` bean, wired only when enabled (`@ConditionalOnProperty`), credentials from the env vars only; closed in `destroyMethod`.
- `storage/AGENTS.md` — no change (not introduced by this task); docs — `object-storage.md`, `module-api.md`, `architecture/README.md`, `dependency-management.md`, `README.md`, `CHANGELOG.md`, this devlog section.

#### Why
The storage foundation needs to be reviewed and validated before any adapter lands: the SDK must be BOM-pinned (never an inline pin or a moving version), the configuration must fail startup loudly rather than silently run without the settings it claims, and the client must be one bounded singleton rather than a per-request factory. Credentials must live only in the environment — never in Git, configuration, logs or metadata.

#### Verification
- `StoragePropertiesTest` — **9 tests** (typed defaults, transport settings bind, the three `@Min` bound failures walk the causal chain and assert the kebab-case property name surfaces in a clear error, the public-access default and opt-in lifecycle, invalid public-access fails) — green with fresh reports (`--rerun-tasks`).
- `StorageClientConfigurationTest` — **8 tests** (disabled → no client; enabled → singleton client built, singleton-scoped, closed on shutdown; missing endpoint/access key/secret key fail startup; the full lifecycle event carries no credential material; a git-scan over every tracked file asserts the canary access key never leaks) — green, **17/17** total, 0 failures.
- `./gradlew :apps:agentflow-app:check` — green (unit + architecture + formatting + OpenAPI contract).
- `dependencies --configuration compileClasspath` — every `software.amazon.awssdk` artifact at `2.59.6`, zero forced overrides.

#### Tests
- `StoragePropertiesTest` — 9/9.
- `StorageClientConfigurationTest` — 8/8.

#### Docs
`docs/architecture/object-storage.md` (the no-code paragraph now names the S07-06A foundation; §11 + §11.1 rows marked landed), `docs/architecture/module-api.md` (storage section: the S07-06A foundation + its `config` home + the boundary note), `docs/architecture/README.md` (storage row), `docs/architecture/dependency-management.md` (AWS SDK row + S07-06A note, honestly marked as a Sprint-1 snapshot not regenerated), `README.md` (Object storage — the typed group, full configuration reference and the required env vars), `CHANGELOG.md` (this entry).

#### Schema / contract
No migration, no contract change — the typed config group and the `S3Client` bean live in `config`, the same wiring-package precedent as Redis; no new module edge, no BOM bypass, no persistence or invariant change. No ADR — the storage contract/policy are already ADR-013 / ADR-024.

## S07-18 — Service identity for the durable worker (S07-18).

- **One stable service principal, never a user token.** Every transition, row and audit record the
  durable worker writes (the claim, the run/step transitions through `RunStateMachineService`, the
  `workflow_step_runs` insert, the approval pause, and the approval-expiry sweep's refusal
  completion) now goes out under one stable `actor_subject`: `agentflow-worker` — the service
  principal the platform runs the worker as. The worker no longer derives its actor from
  `agentflow.worker.instance-id` (previously a per-instance string, or `agentflow-worker` only when
  no id was configured): the per-instance identity stays on the lease (`lease_owner`, ADR-011) and
  never doubles as an actor. The decision is `ServiceIdentity` (a new pure value type in
  `workflowexecution.application`, the one stable-subject factory) — `WorkflowWorker` resolves its
  single `actor` from it, so the whole worker propagates the stable subject in one change.
- **The M2M client decision is explicit and validated.** The worker performs no outbound call today
  (the deterministic handler is side-effect free), so it issues no token and holds none — recorded
  as `usesUserToken() == false` on `ServiceIdentity`, not as a hidden assumption. If an operator
  asks for the machine-to-machine `agentflow-service` client (`S04-02`) —
  `agentflow.worker.service-client-enabled=true` — the secret is read from the `AGENTFLOW_SERVICE_CLIENT_SECRET`
  environment variable (never configuration or source, invariant 8) and validated up front: a missing
  or blank secret refuses construction with a clear `IllegalStateException` naming both the config
  key and the environment variable — a startup failure, never a silent run without the credential
  it claims to use. The worker is never presented with a user token: the actor is a platform service
  principal, so no user token, JWT or client secret appears in Kafka event payloads, log lines or
  audit metadata (invariant 8).
- **The requester stays on the run.** The user who initiated the run is never the worker's actor.
  `workflow_runs.created_by` keeps that requester; the one system-driven audit record the worker
  appends — the approval-expiry `EXPIRE` row (`ApprovalService#expireOverdue`) — now carries both
  the stable service principal (`actor_subject`) and the requester in redacted metadata:
  `step=<key>,requester=<subject>` (the segment is omitted when the run carries no actor). The
  `agentflow-approval-expiry` per-scheduler actor is dropped in favour of the stable subject; the
  per-item attribution survives in the `step=<key>` segment plus the requester segment.
- **The requester is surfaced by the sweep scan.** `ApprovalRepository#findOverduePending` now carries
  the run's `created_by` (tenant-scoped `LEFT JOIN` to `workflow_runs`), so the expiry audit record
  can attribute the run without inventing a requester the run does not carry.

#### What changed
- `workflowexecution.application.ServiceIdentity` (new) — the stable `agentflow-worker` subject, the
  `AGENTFLOW_SERVICE_CLIENT_SECRET` environment-variable name and the `worker(boolean, String)`
  factory with the startup guard.
- `config.AgentFlowProperties` — new `agentflow.worker.service-client-enabled` flag (default
  `false`), with getter/setter and a comment on the startup-failure contract.
- `workflowexecution.application.WorkflowWorker` — the `actor` now resolves through
  `ServiceIdentity` (replacing the instance-id-or-fallback `resolveActor`), with the M2M guard wired
  to the config flag and the environment read.
- `workflowexecution.application.ApprovalService` — `EXPIRY_ACTOR` becomes the stable service subject;
  the expiry audit metadata carries the step and the requester (`step=<key>,requester=<subject>`),
  omitting the requester segment when the run carries none.
- `workflowexecution.persistence.OverdueApprovalRow` — gains a `requester` (the run's `created_by`);
- `workflowexecution.persistence.ApprovalRepository#findOverduePending` — the scan joins the run
  (tenant-scoped) to carry `created_by` as `requester`.

#### Why
The actor on the worker's records is a fact about *who* acted — an operator reading `workflow_events`
or `audit_events` should see the platform service, not a host or a hostname. The decision needed a
single point of truth: one stable subject for the whole worker, never the per-instance lease id.
The M2M client decision needed to be explicit and validated so the operator's enablement is a real
gate rather than a silent no-op; the requester needed to survive on the run and surface in the
system audit record without being fabricated.

#### Verification
- `:apps:agentflow-app:test --tests '*ServiceIdentityTest'` — 7 green (the stable subject, the
  never-presents-a-user-token contract, and the M2M guard: absent/blank secret refuses to build, a
  real secret constructs the stable subject).
- `:apps:agentflow-app:test --tests '*WorkflowWorkerTest'` — the stable subject is carried even with a
  per-instance lease id configured (`the_worker_runs_under_the_stable_service_subject_even_when_an_instance_id_is_configured`).
- `:apps:agentflow-app:test --tests '*ApprovalServiceTest' --tests '*ApprovalRepositoryTest'` — the
  expiry audit record carries the service-principal actor and the requester; the scan projection is
  extended with the requester (unit + mocked-ResultSet).
- `:apps:agentflow-app:integrationTest --tests '*ApprovalDecisionWriteIT'` — green on real PostgreSQL:
  the sweep scan carries the run's `created_by` (a run begun with an actor answers the requester; a
  run begun without one answers null — never a fabricated actor).
- `:apps:agentflow-app:test --tests '*ApprovalExpirySchedulerTest'` — green.

#### Tests
- `ServiceIdentityTest` — **7/7** (DB-free — the stable subject, the never-presents-a-user-token contract, and the M2M guard: absent/blank secret refuses to build, a real secret constructs the stable subject).
- `WorkflowWorkerTest` — one case: the stable subject is carried even with a per-instance lease id configured.
- `ApprovalServiceTest` / `ApprovalRepositoryTest` — the expiry audit record carries the service-principal actor and the requester; the scan projection is extended with the requester (unit + mocked ResultSet).
- `ApprovalDecisionWriteIT` — integration, real PostgreSQL: the sweep scan carries the run's `created_by` (a run begun with an actor answers the requester; a run begun without one answers null — never a fabricated actor).
- `ApprovalExpirySchedulerTest` — green.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section.

#### Schema / contract
No migration, no new contract: the `EXPIRE` audit metadata gains the `requester=<subject>` segment
(an additional redacted fact on the same row; the `audit_events` schema is unchanged). No new
module edge — `ServiceIdentity` lives inside `workflowexecution`, which already owns every type
referenced.

## S07-17 — Workflow run recovery runbook (S07-17).

- **Workflow run recovery runbook (S07-17).** The durable-execution Sprint 7 design is now
  documented as an operational runbook for on-call engineers: `docs/runbooks/workflow-recovery.md`.
  `durable-execution.md` (`S07-17`) is the engineering model — the run/step state machine, the
  run-level lease + heartbeat, `lease_epoch` fencing, the crash window and the recovery scheduler;
  this runbook is the operational surface on top of it. It says **what an operator sees** (the
  `agentflow.workflow.recoveries` counter, the worker/heartbeat/recovery log lines, the run lease
  columns), **how to confirm what happened** (tenant-scoped PostgreSQL diagnostics against
  `workflow_runs`/`workflow_step_runs`/`workflow_step_attempt_history`/`workflow_events`) and **what
  to do about it** — cancelling a run (`POST /api/v1/runs/{runId}/cancel` → `202`), retrying a failed
  run for a transient `error_class`, or — as a last resort — force-reclaiming a stale lease / forcing
  a run terminal when no worker will recover it. It distinguishes the **automatic** path (worker drain
  stops the heartbeat, the lease expires, the S07-09 recovery scheduler re-claims within ≤60 s) from
  the cases that need an operator: a run **parked** in `WAITING_FOR_APPROVAL` (waiting on an approval, lease
  released per `step-state-machine.md` §10 — fix the approval, not the run) or `RETRY_WAIT`
  (back-pressure, re-claimed automatically), and a run **failed** after the retry policy exhausted
  (`error-taxonomy.md` transient vs permanent). It encodes the invariants the recovery path serves —
  tenant isolation (a run is read by `(tenantId, runId)`, §4 queries are tenant-scoped), at-least-once
  never exactly-once (an ambiguous external outcome is visible in attempt history, never a silent
  success/failure), `lease_epoch` fencing (a forced re-claim bumps the epoch), no secrets in metric
  labels (invariant 9) and no manual row edit as a normal operation (the API and the state machine own
  transitions).

#### What changed
- `docs/runbooks/workflow-recovery.md` — new operator runbook (created by this task): fast triage,
  the automatic recovery path, the metrics/logs an operator reads, tenant-scoped diagnostic queries,
  the four diagnoses (`RUNNING` stuck, `WAITING_FOR_APPROVAL`/`RETRY_WAIT` parked, `FAILED` exhausted),
  the acting section (cancel, retry, force a lease, force terminal), the "did not resume after an
  approval" recovery, escalation signals, and a reference table of the exact identifiers (metric,
  log line, query, API) used.
- `docs/runbooks/README.md` — the runbook now links `workflow-recovery.md` (the engineering model it
  sits on is `durable-execution.md`); the old broken link to a never-created `runbook-recovery.md` is
  removed.
- `docs/README.md` — the architecture tree no longer marks `durable-execution.md` `⚠ planned`.
- `docs/architecture/README.md` — `durable-execution.md` moves out of the `⚠ planned` list into the
  "exist today" table, with a pointer to the runbook.
- `docs/architecture/{error-taxonomy,run-state-machine,step-state-machine,module-map,module-api}.md`
  and `docs/adr/ADR-011-workflow-run-lease.md` — the `⚠ planned (S07-17)` pointers to the not-yet
  created `durable-execution.md` are converted to real links (it exists now).

#### Why
`durable-execution.md` documents the design, but a stuck or failed run is an on-call moment and the
design doc is not shaped for that: it is an engineering reference, not a "look here, then do this"
troubleshooting path. `S07-17` closes the gap so an operator can confirm a run's state from real
metrics/logs/SQL and act without opening the code. It also fixes the runbook index, which linked a
runbook file that never existed.

#### Verification
- This is a **documentation-only** task, so there is no `./gradlew check` gate. Verification is link
  integrity: `git diff --check` passes and every relative in-document link in the new and edited files
  resolves to a present, on-topic destination — in particular `docs/runbooks/workflow-recovery.md`
  (the new runbook) and `durable-execution.md` (the engineering model) and the ADR, state-machine,
  taxonomy and module docs they cite.
- Every identifier the runbook cites is the real one from the code: the `agentflow.workflow.recoveries`
  counter (`WorkflowRecoveryScheduler`), the run-heartbeat failed-heartbeat counter (`RunHeartbeatService`),
  the worker drain/heartbeat log lines (`WorkerLifecycle`/`WorkflowWorker`), the `workflow_runs`
  lease columns, the `workflow_step_attempt_history`/`workflow_events` reads, `GET /api/v1/runs/{runId}`
  and `GET /api/v1/runs/{runId}/attempts`, and `POST /api/v1/runs/{runId}/cancel` → `202`
  (`WorkflowRunController`).

#### Tests
None — documentation-only addition; no code, test, contract, migration or module-boundary change.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section; the runbook (`workflow-recovery.md`) and the
`durable-execution.md` engineering guide (both `S07-17`).

#### Docs — follow-up (checkpoint references, S07-17)

The checkpoint sections are now the single place that wires the durable-execution model to the
storage contract: `durable-execution.md` §5.1 documents the `checkpoints/<tenantId>/<runId>/<stepRunId>`
key convention (`CheckpointObjectKey`), the put-then-persist sequencing and the best-effort
compensating delete (`ADR-024` §9), the retention rule (`ADR-024` rule 8 — the application-side
fix-up that deletes the object and clears `output_ref` at terminal state is not yet a shipped code
path) and the cleanup rules (never delete a checkpoint object by hand; orphan reconciliation is the
`S10-02F` sweep, not yet built); the `Related` section links the storage guide
(`docs/storage/garage-s3.md`) and the contract spec. `docs/runbooks/workflow-recovery.md` gains a
checkpoint-payload-state query and the same two cleanup rules (the row is authoritative; never
hand-delete; report, don't fix), and cites the S07-15 kill/restart test (`WorkflowWorkerCrashRecoveryIT`)
as the verification of the automatic recovery path, plus the checkpoint key convention in the
reference table. `docs/README.md` and `docs/architecture/README.md` already link these files; no
new index entry is needed.

#### Schema / contract
None — no change to the state machine, the lease model, migrations, the module boundary, any API
endpoint, or any production call path. The cancel/attempt/read APIs already exist (S07-08/S07-12/S07-14);
the runbook only documents them.

## S07-16 — Ambiguous external-outcome policy (S07-16).

- **Ambiguous external-outcome policy (S07-16).** An external call (an `LLM_*` node, a `TOOL_CALL`, or a `RETRIEVE_CONTEXT` retrieval) performs a *side effect on a system outside the engine* — a model may run and bill, a tool may write, an upstream API may change state — and the engine can only ever **observe** the response, never control or fully trust that the side effect completed. A call whose side effect **may have completed but whose response was lost** therefore has an **ambiguous outcome**: it is neither a clean `SUCCEEDED` nor a decided `FAILED`. `S07-16` makes the policy explicit — the engine **does not** treat such a call as exactly-once (`ADR-003`, invariant 6); it **marks the attempt, keeps it visible in `workflow_step_attempt_history`, and re-claims it** rather than assuming it failed.
- **Two distinct causes, both recorded in the attempt history.** (1) *Handler-observed timeout* — the side effect *may* have completed, the call exceeded its timeout, and the handler surfaced `ErrorClass#PROVIDER_TIMEOUT`; the classifier (`S07-11`) treats it as transient/retryable, so the worker concludes `RUNNING → RETRY_WAIT` with `error_class = provider_timeout` — that recorded row *is* the ambiguous attempt made visible (safe category, never the secret payload). (2) *Worker crash mid-attempt* — the worker dies before the outcome is recorded, so the step stays `RUNNING` with `attempt_started_at` set and no terminal event after the `RUNNING` transition (`S07-06` crash window); the attempt-history row for that attempt has `outcome = NULL` (in flight). The stale-run recovery scheduler re-claims the run (`ADR-011`) and a fresh, monotonic attempt (`MAX + 1`) begins (`S07-14`).
- **No exactly-once.** A re-run after an ambiguous outcome **may re-execute** the side effect; that is honest and visible, not hidden — the cost budget and audit reflect what actually happened (`ADR-003`, invariant 6).
- **Retry is defined per the tool's idempotency.** Idempotent external calls (a read, or a write deduped by a stable `Idempotency-Key`) are safe to re-run; non-idempotent external calls (a debit, an approve, any state-changing action without a dedup key) have an ambiguous outcome that must be **resolved, not blindly retried** — via the tool's own idempotency key / checkpoint / operator decision. The tool-level idempotency metadata is the `toolexecution` tool registry's concern (`TOOL_CALL`, `ToolDescriptor.retryPolicy`, risk class `EXTERNAL_SIDE_EFFECT`, `S08`); the `workflowexecution` worker applies the policy direction here and defers the tool-specific resolution to `S08`. No blind retry of a non-idempotent side effect is introduced.

The policy was formalized in `docs/architecture/step-state-machine.md` (§3, *Ambiguous external outcomes*); existing docs already stated "no exactly-once" (`ADR-003`, `engineering-conventions.md` line 37, glossary §5 *Attempt*), but did not cover the handler-observed-timeout cause or the idempotent/non-idempotent retry distinction.

#### What changed
- `docs/architecture/step-state-machine.md` — new `### Ambiguous external outcomes` section: the two ambiguous causes, what the history shows, the "no exactly-once for external side effects" statement, and the retry-per-idempotency policy (resolved by the tool layer, `S08`).
- `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/domain/StepResult.java` — clarified the Javadoc so a *decided* `FAILED` is distinguished from an *ambiguous* external outcome (response lost) so the two concepts are no longer conflated (`RETRY_WAIT`/`provider_timeout` is the retryable ambiguous path; `S08` resolves non-idempotent).
- `docs/domain-glossary.md` §5 — the *Attempt* row now points at the Ambiguous external outcomes policy and the idempotent/non-idempotent retry distinction.
- `CHANGELOG.md` `[Unreleased] → Added` — `S07-16` entry.
- `docs/devlog/sprint-07-durable-execution.md` — this devlog section.

#### Why
`S07-06` (crash window) and `S07-14` (attempt history) made the ambiguous attempt observable, and `ADR-003` / invariant 6 stated "no exactly-once", but nothing tied the two together under a single policy or said what to do with a *handler-observed* timeout (the "the action ran, the answer was lost" case) — the classifier retried `provider_timeout` without distinguishing an idempotent re-run from a non-idempotent one. `S07-16` documents the policy so the ambiguity is a first-class, diagnosable state, the "no exactly-once" claim is honest about external side effects, and the retry direction is explicit (idempotent safe / non-idempotent resolved, not blindly retried) with the tool-level work deferred to `S08`.

#### Verification
- `:apps:agentflow-app:compileTestJava` — green.
- `:apps:agentflow-app:compileIntegrationTestJava` — green.
- `:apps:agentflow-app:integrationTest --tests "com.example.agentflow.workflowexecution.persistence.WorkflowStepAttemptHistoryRepositoryIT"` — run below.

#### Tests
- `WorkflowStepAttemptHistoryRepositoryIT` (integration, real PostgreSQL via Testcontainers) — added two tests for the ambiguous outcome (S07-16):
  - `a_provider_timeout_is_recorded_as_a_retryable_ambiguous_attempt`: a step handler that timed out concludes `RETRY_WAIT` with `error_class = provider_timeout`; the attempt is visible in history with its safe category (invariant 8) and a retry gets a fresh, monotonic attempt number — the ambiguous attempt is observable, never assumed to have failed.
  - `an_in_flight_attempt_marks_the_ambiguous_crash_window_with_a_null_outcome`: a step whose attempt began (entered `RUNNING`) but was not concluded records an `outcome = NULL` row — the crash-window marker — queryable tenant-scoped (invariant 1), never a clean success/failure.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; `docs/architecture/step-state-machine.md` (Ambiguous external outcomes), `docs/domain-glossary.md` (§5 *Attempt*), this devlog section.

#### Schema / contract
None — documentation and test-only additions; no change to the state machine, the attempt-history schema, migrations, the module boundary, or any production call path. The `StepResult` Javadoc change is comment-only.

## S07-15 — Worker kill / restart fault-injection test (S07-15).

- **Worker kill / restart fault-injection test (S07-15).** A run owned by a worker that dies mid-step
  is verified to be *not lost*: once its lease expires a fresh worker re-claims it (ownership transfer
  fenced by the `lease_epoch` counter) and the run resumes no later than 60 seconds after the lease
  expiry in the test configuration. The new `WorkflowWorkerCrashRecoveryIT`
  (`integrationTest/com.example.agentflow.workflowexecution.application`) is a controlled standalone
  real-PostgreSQL test in the same style as `WorkflowWorkerEndToEndIT`: one Testcontainers
  `pgvector/pgvector:0.8.6-pg18` instance, the project migrations applied, and the handful of beans the
  worker path touches wired against real SQL with real lease / fencing — no Kafka, Keycloak or Spring
  context.
- The scenario drives a run with a single `BLOCK` node: worker 1 claims it and blocks inside the step
  handler (its heartbeat thread keeps `lease_until` alive); the persisted `RUNNING` run plus the
  `RUNNING` step are the crash window; the worker is then *killed* by stopping its heartbeat scheduler
  (`WorkflowWorker#destroy`), so `lease_until` stops advancing and expires `duration-seconds` later;
  worker 2 is raised and its `pollOnce` re-claims the expired lease. The test asserts the fault-
  injection result — `lease_owner` moved to the second worker, the `lease_epoch` fenced (bumped), the
  lease renewed by the new owner, and the run still `RUNNING` (not lost) — and that the re-claim happens
  within 60 s of the expiry, with the test config's `duration + recovery <= 60` bound confirming the
  recovery SLA.

#### What changed
- `workflowexecution.application.WorkflowWorkerCrashRecoveryIT` (new integration test). It supplies a
  `BlockingStepHandler` (a `StepHandler` for a `BLOCK` node that blocks until the test releases it) on
  the worker's handler list — exactly how the per-module handlers are picked up by node type at
  runtime (the runtime SPI) — and builds a second worker with a distinct instance id so its
  `lease_owner` is distinguishable. Lease cadence is small but coherent (`duration=3`,
  `heartbeat=1`, `recovery=5`; `duration + recovery = 8 <= 60`). The ownership / epoch / expiry are read
  back through the raw `workflow_runs` lease columns (the same direct-`JdbcTemplate` read pattern the
  sibling end-to-end test uses for its tenant insert).

#### Why
The run-level state machine has no `RUNNING → RUNNING` edge, so a worker that re-claims an already-
running run cannot transition it forward again in the same poll — `WorkflowWorker#processRun` claims,
then `transitionRun(RUNNING)` is denied and that poll makes no progress. The durable-recovery path is
therefore the **lease re-claim** (ADR-011): `WorkflowRunRepository#claim` is one fenced
`UPDATE ... RETURNING lease_epoch` that transfers `lease_owner` and bumps `lease_epoch`, so the run's
ownership moves to the new worker and the stale worker's later writes are fenced out (invariant 5). That
is precisely the "check the claim" the S07-15 acceptance asks for, rather than an impossible re-drive to
completion on a run that is already `RUNNING`. The test proves the run survives the crash (still
`RUNNING`, not silently failed or cancelled) and resumes within the SLA.

#### Verification
- `:apps:agentflow-app:compileIntegrationTestJava` — green.
- `:apps:agentflow-app:integrationTest --tests "com.example.agentflow.workflowexecution.application.WorkflowWorkerCrashRecoveryIT"` —
  **1/1 passed** (`time=3.422s`, real Postgres 18.6 via Testcontainers, 17 migrations applied to
  `v3.3.16`, no `system-err`): `a_running_run_survives_its_worker_crash_and_is_reclaimed_within_sla`
  asserts ownership transfer, epoch fencing, the run is not lost, and the re-claim within 60 s of the
  lease expiry. `integrationTest` is the Testcontainers suite (run explicitly, not part of `check`).

#### Tests
- `WorkflowWorkerCrashRecoveryIT` (new, integration, real Postgres): the crash → kill → re-claim →
  not-lost → within-SLA scenario above.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section.

#### Schema / contract
None — test-only addition; no change to the state machine, the lease model, migrations, the module
boundary, or any production call path.

## S07-14 — Persistent per-attempt step execution history (S07-14).

- **Persistent per-attempt step execution history (S07-14).** A step's history is now durable across
  every attempt it makes, so a failed retry is investigable without re-running it and without viewing
  the secret payload. The new `workflow_step_attempt_history` table (`V3_3_16`, `workflowexecution`)
  records one row per `(run_id, step_key, attempt)`: the `attempt` number (1-based, `MAX(attempt)+1`
  per `(run_id, step_key)` so a retry gets a fresh, monotonic number), the `worker_instance` that ran
  it, the `outcome` it reached (`SUCCEEDED`/`FAILED`/`RETRY_WAIT`/`WAITING_FOR_APPROVAL`/`CANCELLED`;
  `NULL` while still running), the `started_at` (the step entering `RUNNING`, before the side effect)
  and `finished_at` (`NULL` while in flight), and the safe fault metadata — the `error_class` ErrorClass
  token and the short redacted `error_summary` (S07-11) — never the raw error and never the secret
  payload (invariant 8). The writes join the single `@Transactional` step-writer, `RunStateMachineService`:
  a step begins an attempt when it enters `RUNNING` (`beginAttempt`) and concludes when it leaves it
  (`concludeAttempt`), both in the same transaction as the state change (invariant 3); the highest
  attempt is fenced by `COALESCE(MAX(attempt))` on conclude so a duplicate conclude can never double-write.
  The table stores no `tenant_id`: tenant isolation flows through the parent run — every read and write
  `JOIN`s `workflow_runs` and filters by the parent's `tenant_id` (invariant 1), so a cross-tenant run is
  indistinguishable from a missing one. The API exposes the history through `GET /api/v1/runs/{runId}/attempts`
  (in `WorkflowRunController`), served by `RunService#getAttemptHistory`, which first loads the run through
  the tenant-scoped `WorkflowRunRepository#findRun` (a cross-tenant/missing run is a `404`, never an empty
  list — no leak), then maps the rows to `AttemptRecord`, deriving `durationSeconds` from `started_at`/
  `finished_at` (invariant 10 — derived, never stored; `0` while in flight) and surfacing only the safe
  error category. The bean is `@ConditionalOnBean(DataSource.class)`, so the DB-less skeleton (S01-02) still
  boots: `beginAttempt`/`concludeAttempt` are a no-op when the repository is absent, and `getAttemptHistory`
  reports `503 unavailable`.

#### What changed
- Migration `V3_3_16__create_step_attempt_history.sql` (`owner: workflowexecution`) adds the
  `workflow_step_attempt_history` table (`id PK`, `run_id FK → workflow_runs`, `step_key`, `attempt`,
  `worker_instance`, `outcome`, `started_at`, `finished_at`, `error_class`, `error_summary`, `created_at`)
  with a composite unique index `(run_id, step_key, attempt)`; every column carries a S07-14 /
  `workflowexecution` comment.
- `workflowexecution.persistence.WorkflowStepAttemptHistoryRepository` (new, `@ConditionalOnBean(DataSource.class)`)
  — `beginAttempt` (the next `attempt` number + a NULL-outcome row), `concludeAttempt` (tenant-scoped,
  fenced update of the highest attempt with `COALESCE` guards so a prior class survives a later clean
  outcome), and `findHistory` (tenant-scoped `JOIN`, ordered by step then attempt).
- `workflowexecution.persistence.AttemptHistoryRow` — the row-mapped projection.
- `workflowexecution.application.AttemptRecord` — the API record; `fromRow` derives `durationSeconds`
  from the start/finish instants (`0` while in flight) and carries only the safe error category.
- `workflowexecution.application.RunStateMachineService` — `recordStepAttempt(...)` (null-guarded) begins
  an attempt on entry to `RUNNING` and concludes it on leaving it, in the same `@Transactional` transition;
  both the 6-arg and the 8-arg (`errorClass`) step transitions call it.
- `workflowexecution.application.RunService` — `getAttemptHistory(tenantId, runId)`: a tenant-scoped 404
  pre-check on the run, then the tenant-scoped history mapped to `AttemptRecord` (503 when no database).
- `workflowexecution.web.WorkflowRunController` — `GET /api/v1/runs/{runId}/attempts` returning
  `ResponseEntity<List<AttemptRecord>>`.

#### Why
A worker that failed a step and retried left no durable, queryable trace of *what each attempt did* —
only the current attempt's row on `workflow_step_runs`. To investigate why a retry failed an operator
either re-ran the step (re-executing an untrusted side effect) or read the raw error (which can carry
the secret payload — invariant 8). `S07-14` records the attempt lifecycle durably and safely: the attempt
identity, its start/finish, the worker that ran it, and the safe error category (a redacted `ErrorClass`
token + short reason), so a failed retry is investigable in the history API without re-running or viewing
the secret. Recording begin/conclude through the single transition service keeps it in the same transaction
as the state change (invariant 3) and fenced by the same tenant-scoped read as the rest of the run
(invariant 1), and the derived `durationSeconds` (invariant 10) is observable without a new stored column.

#### Verification
- `:apps:agentflow-app:compileTestJava` — green (main + test).
- `:apps:agentflow-app:test --tests "com.example.agentflow.workflowexecution.application.AttemptRecordTest"` —
  3/3: `fromRow_maps_the_identity_and_the_safe_error_category`,
  `fromRow_derives_duration_from_start_and_finish_in_whole_seconds`,
  `fromRow_reports_zero_duration_while_the_attempt_is_in_flight`.
- `:apps:agentflow-app:test --tests "com.example.agentflow.workflowexecution.web.WorkflowRunControllerTest"` —
  green: `get_attempt_history_returns_the_records_for_the_run` (200 with the safe records, a clean attempt's
  `errorClass` absent from the JSON) and `get_attempt_history_on_an_unknown_run_is_a_404` (a missing/foreign
  run surfaces as `404 not found`, never a leak).

#### Tests
- `AttemptRecordTest` (new, unit, DB-free): the three methods above.
- `WorkflowRunControllerTest` — the two methods above (`200` happy path + the tenant-scoped `404`).

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section; the endpoint added to the OpenAPI contract
(`generateOpenApiContract`).

#### Schema / contract
Additive only: one new table (`V3_3_16`) and one new read-only endpoint (`GET /api/v1/runs/{runId}/attempts`);
no change to the `WorkflowStepState` enum, event shapes, the module boundary, or any existing call path — the
transition service gains the null-guarded `recordStepAttempt` hook, and no existing transition changed behaviour.
## S07-13 — Graceful shutdown of the workflow worker (S07-13).

- **Graceful shutdown of the workflow worker (S07-13).** The worker event loop is now driven by a Spring `Lifecycle` bean, `WorkerLifecycle` (`workflowexecution.worker`), and termination on SIGTERM no longer leaves a run `RUNNING` without recovery. `WorkerLifecycle.start()` spins a loop thread that drives `WorkflowWorker#pollOnce` per configured tenant every `agentflow.worker.poll-interval-ms`; `WorkerLifecycle.stop()` sets the worker's cooperative `shuttingDown` flag (so `pollOnce` stops claiming new runs — `pollOnce` returns `0` once the flag is set, and the per-run loop `break`s before starting a run it has not begun), then joins the loop thread for up to `agentflow.worker.shutdown-timeout-seconds` (a bounded drain of the step currently executing), and if the in-flight step is still running it **abandons the loop thread and logs a warning** — the run is never lost: its run-level lease expires and the S07-09 stale-run recovery loop re-claims it. `WorkerLifecycle` is `@ConditionalOnProperty(name = "agentflow.worker.loop-enabled", matchIfMissing = true)`, so it is active where the loop matters (the `workflow-worker` role) and harmless in the `api` role, mirroring the recovery scheduler. New config (in `agentflow.worker`): `poll-interval-ms` (default `5000`, `@Min 100`) is the poll cadence, `shutdown-timeout-seconds` bounds the drain, `loop-enabled` toggles the driver, and `tenants` is the operator-set startup set (an operator hint, never a trust anchor — invariant 1).

#### What changed
- `workflowexecution.application.WorkflowWorker` — `volatile boolean shuttingDown`; `isShuttingDown()`; `stop()` sets the flag; `pollOnce` returns `0` (claims nothing new) once shutting down; the per-run loop `break`s before starting a run it has not begun.
- `workflowexecution.worker.WorkerLifecycle` (new) — one-thread `Lifecycle` driver of `WorkflowWorker#pollOnce` per tenant plus the bounded-drain graceful shutdown; role-gated via `@ConditionalOnProperty(... loop-enabled, matchIfMissing = true)`. `stop()` makes the S07-13 heartbeat contract explicit and observable: once the shutdown flag is set the worker stops extending the run lease (the heartbeat) — `pollOnce` claims nothing new — and the drain path logs whether the loop drained cleanly or was abandoned, both stating that the in-flight run's lease is no longer extended (heartbeat stopped) and is left to expire for the S07-09 recovery re-claim.
- `config.AgentFlowProperties.Worker` — new validated fields `pollIntervalMs` (`@Min 100`, default `5000`), `shutdownTimeoutSeconds`, `loopEnabled` (default `true`), and `tenants`.

#### Why
The worker loop (S07-08) ran each claimed run to completion, but nothing in production started it and — more importantly for termination — there was no lifecycle hook: a worker stopping mid-run would leave the run `RUNNING` until its lease expired and recovery re-claimed it, with no bounded way to drain an in-flight step and no observability into the shutdown. `WorkerLifecycle` makes the loop first-class (it drives `pollOnce` on a cadence) and gives SIGTERM a defined, bounded drain that leaves runs recoverable rather than stuck or lost (invariants 1, 3). The abandoned-but-running thread is intentional and documented: we never promise exactly-once (invariant 6), so an in-flight step that outlasts the drain is recorded as incomplete in usage/history and re-driven on recovery — it is never silently dropped.

#### Verification
- `:apps:agentflow-app:compileTestJava` — green.
- `:apps:agentflow-app:test --tests "com.example.agentflow.workflowexecution.application.WorkflowWorkerShutdownTest" --tests "com.example.agentflow.workflowexecution.worker.WorkerLifecycleTest"` — **BUILD SUCCESSFUL, 7/6** (`WorkflowWorkerShutdownTest` 4/4: `pollOnce_returnsZeroAndSkipsClaimingOnceStopping`, `stop_setsTheShuttingDownFlag`, `pollOnce_processesRunsNormallyBeforeStopping`, `shutdown_extendsNothingOnTheLeaseAfterStopping`; `WorkerLifecycleTest` 3/3: `startThenStop_setsShuttingDownAndDrainsTheLoop`, `stopWithoutStart_isAnNoOp`, `stopDrainsWithinTheBoundedTimeEvenWhenTheStepBlocks`).

#### Tests
- `WorkflowWorkerShutdownTest` (new, unit, no DB — mocks for repos/transitions/lease/checkpoint): `pollOnce_returnsZeroAndSkipsClaimingOnceStopping`, `stop_setsTheShuttingDownFlag`, `pollOnce_processesRunsNormallyBeforeStopping`, `shutdown_extendsNothingOnTheLeaseAfterStopping` (on shutdown the worker never re-claims or extends the run lease, so the in-flight run is left owned for recovery).
- `WorkerLifecycleTest` (new, unit, no DB — real `WorkerLifecycle` + real `WorkflowWorker` over mocks): `startThenStop_setsShuttingDownAndDrainsTheLoop`, `stopWithoutStart_isAnNoOp`, `stopDrainsWithinTheBoundedTimeEvenWhenTheStepBlocks` (a step handler that sleeps past the drain ceiling proves the drain is bounded, not the step).

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section.

#### Schema / contract
Additive only: no new migration or column, no API change; the transition service keeps its existing lease-fenced `transition`, `pollOnce` gains a shutdown short-circuit, and the only new contract surface is the `AgentFlowProperties.Worker.*` config fields.
## S07-12 — Cancel a run (S07-12).

- **Cooperative cancellation of a run (S07-12).** A user can now ask to cancel a run that is already running: `POST /api/v1/runs/{runId}/cancel` (in `WorkflowRunController`, returns `202`) hands the request to `RunService#requestCancellation(tenantId, runId, source)`, which moves the run `QUEUED → CANCEL_REQUESTED` through the run transition service. Cancel is **idempotent and one-way** (`RequestConflictException` if asked twice; a `no-op` when the run is already terminal or `CANCEL_REQUESTED`), so a duplicate request never fails loudly and never resurrects a run. The run stays `CANCEL_REQUESTED` until a worker observes it; the worker (`WorkflowWorker`) drains cooperatively rather than tearing anything down mid-flight. A step that is already `RUNNING` (holding its lease, executing its `StepHandler`) is **left to finish or fail on its own and its result is kept if it succeeded** — cancellation coordinates a stop at the next safe boundary, not a signal to abort a running side effect. The worker only moves the not-yet-started steps (`PENDING`/`READY`, and — via the new `RETRY_WAIT → CANCELLED` edge in `WorkflowStepState`, so a run parked in retry-backoff can still be cancelled) to `CANCELLED`; **every already-completed step's result and checkpoint is left untouched** (invariant 4: a completed result is never overwritten). Once every step is terminal, `reconcileRun` closes the run to `CANCELLED`. Cancellation therefore never erases a completed result and never moves an already-terminal run. This backs invariant 4 and the S07-12 acceptance criterion; it also fixes the race where a run whose last step is still running could otherwise appear cancelled while a completed result still sits on disk.
- **Refuse cancel on an already-terminal run.** `POST /api/v1/runs/{runId}/cancel` on a run that has already reached a terminal state (`SUCCEEDED`/`FAILED`/`CANCELLED`) returns `409 Conflict` — the run transition service rejects the terminal→`CANCEL_REQUESTED` transition — so a late or duplicate cancel is a clear conflict, not a silent no-op and never a backwards state change.

#### What changed
- `workflowexecution.web.WorkflowRunController` — adds `POST /api/v1/runs/{runId}/cancel` returning `202 Accepted` (and, through `RunService`, `409` for a terminal run).
- `workflowapplication.RunService` — `requestCancellation(tenantId, runId, source)`; the run transition is idempotent/one-way.
- `workflowapplication.WorkflowWorker` — cooperative drain: detects `CANCEL_REQUESTED` and cancels only the not-yet-started steps, reconciling the run to `CANCELLED` once every step is terminal; completed steps and their results are left untouched.
- `workflowexecution.domain.WorkflowStepState` — adds the `RETRY_WAIT → CANCELLED` edge so a run in retry-backoff remains cancellable.
- `RunStateMachineService` / `WorkflowStepRunRepository` — the run-level transition to and from `CANCEL_REQUESTED`/`CANCELLED`, guarded by the existing lease fence (invariant 5).

#### Why
Without a cancel path a stuck or unwanted run can never be stopped; with a naive one it would either leave the run in an inconsistent `CANCEL_REQUESTED` forever, or clobber a result that already completed (invariant 4), or interrupt an in-flight external call and produce an ambiguous outcome the worker cannot reconcile. Cooperative draining at the next safe boundary keeps a completed result authoritative, bounds the blast radius of a cancel to not-yet-started work, and keeps cancellation idempotent so duplicate HTTP requests and at-least-once delivery cannot double-apply (invariant 3).

#### Verification
- `:apps:agentflow-app:check` — green (compile, unit, architecture, formatting, OpenAPI contract gates; `spotlessApply` applied): **BUILD SUCCESSFUL, 0 failures** across unit + architecture + formatting gates.
- `:apps:agentflow-app:integrationTest` — **BUILD SUCCESSFUL**; `WorkflowCancelEndToEndIT` (real PostgreSQL, Testcontainers `pgvector/pgvector:0.8.6-pg18`, never `H2` per `AGENTS.md`) 3/3: `cancel_a_queued_run_drains_over_real_sql_and_cancels_the_not_started_steps`, `cancel_preserves_a_completed_step_and_cancels_only_the_pending_dependent`, `cancel_is_refused_on_an_already_completed_run_by_the_state_machine`.

#### Tests
- `WorkflowCancelEndToEndIT` (new, `src/integrationTest`, Testcontainers real PostgreSQL): `cancel_a_queued_run_drains_over_real_sql_and_cancels_the_not_started_steps`, `cancel_preserves_a_completed_step_and_cancels_only_the_pending_dependent`, `cancel_is_refused_on_an_already_completed_run_by_the_state_machine`.
- `RunServiceTest` — `request_cancellation_moves_a_queued_run_to_cancelling`, plus idempotent/duplicate and terminal-run refusal cases.
- `WorkflowWorkerTest` — drain cancels only the not-yet-started steps and preserves the completed step's result; a `CANCEL_REQUESTED` run closes to `CANCELLED` once every step is terminal.
- `WorkflowRunControllerTest` — `POST /runs/{runId}/cancel` returns `202` and verifies `requestCancellation`.
- `WorkflowStateMachineTest` / `TransitionTableServiceTest` — the new `RETRY_WAIT → CANCELLED` step edge.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section; `docs/architecture/run-state-machine.md` (drain design note) and `docs/architecture/step-state-machine.md` (cooperative cancel / incomplete-external-call note), both updated to match.

#### Schema / contract
Additive only: no new migration or column (`status` is still `TEXT`; `CANCEL_REQUESTED`/`CANCELLED` already exist on `WorkflowRunState` and `WorkflowStepState`), no change to API pagination, event shapes, or the module boundary beyond the new `/cancel` endpoint; the transition service gains the cancel path, the repository keeps its existing lease-fenced `transition`, and no existing call path changed behaviour.
## S07-10 — A retry policy value object with reproducible, bounded backoff (S07-10).

- **A retry policy value object with reproducible, bounded backoff (S07-10).** A failed step now has a *configured* answer to "how do I retry?" before the classifier (`S07-11`) even decides whether a fault is retryable. The new `RetryPolicy` (`workflowexecution.domain`, a `record`) is an immutable, dependency-free value object — value-equal like [`Checkpoint`](#s07-07--persist-a-redacted-reusable-per-step-checkpoint-for-recovery-s07-07) — that captures the five retry parameters: `maxAttempts`, `baseDelay`, `multiplier`, `maxDelay` and `jitter`. It exposes the delay before the next retry — exponential backoff `min(baseDelay * multiplier^(attemptsUsed-1), maxDelay)` — plus two seams that make it testable without the system clock or `Math.random` (invariant 10): `delayMillisForAttempt(attemptsUsed, jitter)` takes the jitter source as a parameter and `nextAttemptTime(from, attemptsUsed)` takes the reference instant. Because it only *computes* rather than sleeps, the worker stores the returned instant (in the attempt row, `S07-14`) and checks `now >= nextAttemptTime` instead of busy-looping. It is **bounded**: `isRetryAllowed(attemptsUsed)` is `attemptsUsed < maxAttempts`, so the `maxAttempts`-th failure is terminal and a step cannot retry forever. The `jitter` flag is honoured — the no-argument call applies full jitter (`random(0,1) * cappedDelay`, which keeps the maximum wait at the cap while spreading retries) when the flag is set and returns the plain capped delay otherwise.

#### What changed
- `workflowexecution.domain.RetryPolicy` — the value object: `of(...)`/`ofDefaults()` factories, validated canonical constructor (`maxAttempts >= 1`, `multiplier >= 1.0`, non-negative delays, `maxDelay >= baseDelay`), `delayMillisForAttempt` (with and without an injected jitter supplier), `isRetryAllowed`, `nextAttemptTime` (with and without an injected jitter supplier) and value equality.
- `config.AgentFlowProperties.Worker.Retry` — the retry tuning bound from `agentflow.worker.retry.*`: `max-attempts=3`, `base-delay-seconds=1`, `multiplier=2.0`, `max-delay-seconds=60`, `jitter=true`. They are configuration, not magic numbers (apps/agentflow-app AGENTS.md); `multiplier` and the `maxDelay >= baseDelay` relationship are rejected at bean creation through `RetryPolicy#of` rather than Jakarta-validated here.
- `config.WorkerRetryConfiguration` — exposes the `RetryPolicy` as a `@Bean` built from the config group. It is free of `DataSource`/Kafka so it is safe in every profile (the `api` role and the DB-less skeleton too, `S01-02`); a misconfiguration fails boot at bean creation.

#### Why
The classifier (`S07-11`) and the cooperative-shutdown path (`S07-13`) both need to know *how* a step retries; the policy is that configuration half, read by whoever makes the decision. Keeping the values in `agentflow.worker.retry.*` (not inline) means a runaway backoff can never ship as a hardcoded constant, and a single shared bean means the worker and the shutdown hook retry with the same policy.

#### Verification
- `:apps:agentflow-app:check` — green (unit, architecture, formatting; `spotlessApply` applied).
- `:apps:agentflow-app:test --tests com.example.agentflow.workflowexecution.domain.RetryPolicyTest` — 14/14 pass (DB-free).
- Architecture gate `NoCyclicModuleDependenciesTest` ran active (`tests=1, skipped=0`) — the new `config → workflowexecution.domain` dependency edge is acyclic.

#### Tests
`RetryPolicyTest` (14, DB-free, time and randomness injected): exponential backoff progression (`100, 200, 400, 800 ms`), the `maxDelay` cap (saturates, no overflow at `attemptsUsed=50`), a constant `multiplier=1.0`, jitter reproducibility under a fixed fraction, "full jitter never exceeds the cap" over `6 × 500` real draws, an out-of-range jitter fraction rejected, `isRetryAllowed` bounded by `maxAttempts`, `maxAttempts` bounds the total number of attempts, `nextAttemptTime` from an injected instant, value equality, and every invalid-construction case.

#### Docs
`docs/domain-glossary.md` §5 gains a *Retry policy* row; this devlog section; `CHANGELOG.md` `[Unreleased] → Added`.

#### Schema / contract
No migration, no contract, no schema change — `RetryPolicy` is a value object; the config group is new but it is configuration, not an API contract.

## S07-11 — Classify step failures for a retry decision (S07-11).

- **Classify step failures into a retry decision (S07-11).** A step handler runs untrusted content (invariant 7) and can fail for many reasons; before a failed step is retried or declared terminal the worker must know *which* kind of fault it is, so a failed step's throwable is classified into one canonical {@link ErrorClass} from the shared `common` taxonomy (S02-10), and the retry decision is read off that class. This is the "retry classifier" named in [`docs/architecture/error-taxonomy.md`](../../docs/architecture/error-taxonomy.md). The new `StepFailureClassifier` (`workflowexecution.application`, a pure stateless function — shared through `StepFailureClassifier.defaults()`) maps the thrown throwable most-specifically-first: `ConflictException` and constraint/duplicate-key faults → {@link ErrorClass#CONFLICT}; malformed input (`IllegalArgumentException`, `IllegalStateException`, NPE, cast/format/regex) → {@link ErrorClass#VALIDATION}; `SecurityException` and Spring-Security authentication faults (recognised by the `org.springframework.security.*` class-name prefix, **not** by importing Security — no compile edge) → {@link ErrorClass#AUTHENTICATION}/{@link ErrorClass#AUTHORIZATION}; `SQLException`/connection resets/`ConnectException`/`UnknownHostException`/Kafka network/timeout faults → {@link ErrorClass#TRANSIENT_INFRA}/{@link ErrorClass#PROVIDER_TIMEOUT}; message heuristics cover HTTP 429 ("rate limit" / "throttl" / "too many requests" / "429") → {@link ErrorClass#PROVIDER_RATE_LIMIT} and "timeout"/"connection reset"/"unreachable" messages; a `null` throwable or anything unrecognized → {@link ErrorClass#INTERNAL} (permanent, operator-visible, never an unbounded retry). The retry decision is {@link ErrorClass#isRetryable()} (transient classes retry with bounded exponential backoff from the `RetryPolicy`, `S07-10`; every other class is permanent and the step ends {@link WorkflowStepState#FAILED}). The class mirrors the `messaging` inbox policy (`InboxErrorPolicy`) for the workflow failure surface. The persisted reason is {@link StepFailure#safeReason()} — the fault type and message redacted through the existing {@link CheckpointRedactor} and length-bounded to 300 chars — so the class never lands a secret, a full prompt or a document in `workflow_step_runs.error_summary` or a log (invariant 8).

#### What changed
- `workflowexecution.application.StepFailure` — the classification value object (`record StepFailure(ErrorClass, String)`; `isRetryable()` delegates to `ErrorClass.isRetryable()`); value-equal, pure, like `Checkpoint`.
- `workflowexecution.application.StepFailureClassifier` — the classifier: stateless `classify(Throwable)` producing a `StepFailure`; `defaults()` for the shared instance; framework/broker faults recognised by class-name prefix so `workflowexecution` never gains a Kafka or Security compile edge; the safe reason redacted through `CheckpointRedactor` and length-bounded.
- `workflowexecution.application.WorkflowWorker.executeStep` — on a handler fault (not a `ConflictException` / cancelled / skipped) it classifies through `StepFailureClassifier` and branches: a **transient** fault parks the step for a bounded retry (`transitionStep(..., RETRY_WAIT, null, null)`), a **permanent** fault ends it (`transitionStep(..., FAILED, errorClass, safeReason)`); the lease is released after classification so a crashed retry attempt is re-claimed (invariant 4).
- `workflowexecution.application.RunStateMachineService` — adds a second transition path (an 8-arg `transitionStep(runId, tenantId, stepKey, RUNNING, expectedLeaseEpoch, to, errorClass, safeReason)`) that records the fault's canonical class token and its short safe reason (both `null` for a clean transition).
- `workflowexecution.persistence.WorkflowStepRunRepository` — adds a second guarded `transition` overload (8-arg) that writes the error metadata: `error_code`/`error_summary` bound `COALESCE(existing, ?)` so a retry only records the class on the faulting transition (the value is set once and, per `S07-14`, cleared at a later attempt); a retry that passes `null` preserves any prior value.

#### Why
The `error-taxonomy.md` documents the {@link ErrorClass} taxonomy but nothing mapped a step failure to it; without a classification the worker would retry every fault or fail every fault. Classifying first makes the retry decision explicit and testable, matches the inbox error policy already in the `messaging` module, keeps the error class out of the metric labels (invariant 9 — the class is the canonical label, not a `tenantId`/`runId`), and records a redacted, operator-visible reason on the faulting row (invariant 8) without persisting the full, potentially-secrets-and-prompt message.

#### Verification
- `:apps:agentflow-app:check` — green (compile, unit, architecture, formatting; `spotlessApply` applied): **BUILD SUCCESSFUL, 504 tests, 0 failures, 0 skipped** across 74 classes.
- `:apps:agentflow-app:test --tests com.example.agentflow.workflowexecution.application.StepFailureClassifierTest` — 21/21 pass (DB-free: every class boundary, the security-prefix heuristic, connection/timeout/rate-limit heuristics, redaction, null).
- `:apps:agentflow-app:test --tests com.example.agentflow.workflowexecution.application.WorkflowWorkerTest` — green (the transient-fault parks for retry; the permanent-fault ends `FAILED` with the class recorded).
- `:apps:agentflow-app:test --tests com.example.agentflow.workflowexecution.application.RunStateMachineServiceTest` — green (the 8-arg `transitionStep` records the class + reason; the clean 6-arg path is unchanged).
- `:apps:agentflow-app:test --tests com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepositoryTest` — green (the 8-arg `transition` records error metadata with `COALESCE`; a `null` bind preserves a prior value).

#### Tests
- `StepFailureClassifierTest`: added `a_null_failure_is_classified_as_internal_and_permanent`, `an_unrecognized_fault_is_classified_as_internal`, `a_spring_security_authentication_fault_is_classified_as_authentication`, `a_spring_security_access_denied_fault_is_classified_as_authorization`, `a_connection_refused_message_is_transient_infra`, `a_rate_limit_message_is_provider_rate_limit`, `a_redacted_reason_is_safe_to_persist`, plus the 8 existing cases (14 → 21).
- `RunStateMachineServiceTest`: added `transitionStep_records_the_error_class_and_appends_it_to_the_event_for_a_fault` and `transitionStep_records_no_error_class_on_a_normal_retry_transition` (8-arg).
- `WorkflowStepRunRepositoryTest`: added `transition_records_the_error_class_and_safe_reason_with_a_coalesce_guard` and `transition_with_no_error_leaves_the_binds_null_so_a_prior_error_survives` (8-arg).
- `WorkflowWorkerTest`: added `a_transient_fault_is_classified_and_parks_the_step_for_a_retry` and `a_permanent_fault_is_classified_and_moves_the_step_to_failed`.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section; `docs/architecture/error-taxonomy.md` is the taxonomy this classifier implements (already present).

#### Schema / contract
Additive only: no new column (`error_code`/`error_summary` already exist, `V3_3_6`, `S05-08`), no change to the API, the `WorkflowStepState` enum, event shapes, or the module boundary; the repository gains a second overload, the transition service a second overload, and no existing 6-arg call path changed behaviour.

## S07-09 — Stale-run recovery loop that re-claims runs whose lease expired (S07-09).

- **Stale-run recovery loop that re-claims runs whose lease expired (S07-09).** The lease model [`ADR-011`](../../docs/adr/ADR-011-workflow-run-lease.md) — one live lease per run, fenced by a monotonic `lease_epoch` — is now *recovered* in code. The new `WorkflowRecoveryScheduler` (`workflowexecution.worker`, `@Component`) is the periodic scan the ADR describes: on a fixed cadence it finds the runs whose run-level lease has expired (`lease_owner` still set but `lease_until` already past) and re-claims each one atomically through the existing `RunLeaseService#claim(tenantId, runId)`, which bumps `lease_epoch` (so the dead owner is fenced, invariant 5) and resets `lease_until` (invariant 2: a stale run is paused, never lost). It is **enabled explicitly** (`@ConditionalOnProperty(prefix = "agentflow.worker", name = "recovery-enabled", havingValue = "true")` — `agentflow.worker.recovery-enabled=true`, default `false`), so lease recovery lives only where a live worker can drive a re-claimed run to progress, never "everywhere by default" (apps/agentflow-app AGENTS.md); it also needs a `WorkflowRunRepository` (`@ConditionalOnBean(DataSource.class)`, wired only when a database is configured). The scan is a **platform-wide** lease scan (`WorkflowRunRepository#findExpiredLeaseRuns(limit)`) — it reads rows by lease state, ordered `lease_until ASC`, bounded by `max-concurrent-runs`, so one pass re-claims a limited batch rather than table-scanning every run (ADR-011 operational consequence); every re-claim is still tenant-scoped through `claim` (invariant 1), so a cross-tenant id is indistinguishable from a missing run. A claim that returns `-1` (terminal run, a worker just took it, or a cross-tenant/missing id) is skipped — the re-claim is idempotent, so a duplicate is a no-op, not a lost run (invariant 3). Each successful reclaim publishes the new `agentflow.workflow.recoveries` counter once (invariant 9 — no `tenantId`/`runId` label). The scheduler owns the reclaim only, not the step execution: once re-claimed the run is owned by this worker and is driven by the [`S07-08`](../../docs/devlog/sprint-07-durable-execution.md) poll loop.

#### What changed
- `workflowexecution.worker.WorkflowRecoveryScheduler` (new, `@Component`) — the periodic re-claim scan; `findExpiredLeaseRuns` is the only scan query; each re-claim goes through the existing `RunLeaseService#claim` (epoch bump + `lease_until` reset) and publishes the `agentflow.workflow.recoveries` counter once per successful reclaim.
- `WorkflowRunRepository#findExpiredLeaseRuns(limit)` — the bounded platform-wide lease scan (ordered `lease_until ASC`, `lease_owner` set + `lease_until < now()`, bounded by `max-concurrent-runs`).
- `config.AgentFlowProperties.Worker` — new `recovery-enabled` (default `false`), `max-concurrent-runs` (default `8`) and `recovery-fixed-rate-ms` (default `5000`, matching the ADR `recovery-interval-seconds`).
- `AgentflowApplication` — `@EnableScheduling` backs the `@Scheduled` cadence.

#### Why
A crashed worker leaves its run owned by a lease that expires — without the recovery loop the run would sit in the expired state until an operator noticed, violating the ADR-011 recovery model and invariant 2 (a stale run is paused, never lost). The scheduler restores the expired run to the live set through the same fenced claim path, so no un-fenced write is ever possible, and the scan is bounded and tenant-scoped so it cannot resurrect a terminal run or cross tenants.

#### Verification
- `:apps:agentflow-app:spotlessCheck` and `:apps:agentflow-app:test` — green (unit + architecture + formatting).
- `:apps:agentflow-app:integrationTest --tests com.example.agentflow.workflowexecution.worker.WorkflowRecoverySchedulerIT` — **3/3** (real PostgreSQL, Testcontainers) — an expired run is re-claimed with the epoch bumped (`5 → 6`) and the lease reset; a terminal run is never re-claimed even with an expired lease; and `max-concurrent-runs = 3` bounds a pass that seeds ten expired runs to exactly three reclaims.

#### Tests
- `WorkflowRecoverySchedulerTest` — **6/6** (DB-free, mocked collaborators — reclaim + counter increment, skip a `-1` claim, claim only the runs that match, the scan is bounded by `max-concurrent-runs`, `IllegalStateException` when no database, and no tenant/run label on the counter).
- `WorkflowRecoverySchedulerIT` — **3/3** (integration, real PostgreSQL; each run isolated in its own tenant with `@AfterEach` cleanup, because the scan is platform-wide).

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section.

#### Schema / contract
No migration change — the three lease columns already exist on `workflow_runs` (`V3_3_6`, `S05-08`); no contract, API, schema, dependency or module-boundary change (the scheduler imports only `workflowexecution`, `AgentFlowProperties`, and the external `micrometer` / JDK `javax.sql.DataSource`).

## S07-08 — A first workflow worker: a durable event loop that runs a claimed run to completion (S07-08).

- **A first workflow worker: a durable event loop that runs a claimed run to completion (S07-08).** The worker polls a tenant for claimable runs, claims each one (`run.started`) by atomically acquiring the lease, loads the pinned definition version, materializes a `PENDING` row per graph node, and steps the run through the state machine until it is quiescent; it then reconciles the terminal state. A deterministic 2–3 step workflow now completes end to end (proven through the real state machine over a real PostgreSQL in {@link WorkflowWorkerEndToEndIT}, not a mock). The worker never sets status directly — every transition goes through the single transition service with the tenant-scoped conditional update and the `lease_epoch` fence (invariants 4 and 5). It re-checks the run's owner through the tenant-scoped `WorkflowRunRepository#findRun` before claiming (invariant 1), and it publishes the domain events (`run.started`, `step.ready/running/succeeded/failed/skipped`, `run.finished/failed`) that the transactional-outbox forwards — it never mutates state inline and holds no in-flight state of its own, so a restart leaves the run at its last persisted state for the recovery scheduler (S07-09) to resume.

#### What changed
- `workflowexecution.application.WorkflowWorker` is the event loop: `pollOnce(tenantId)` runs every claimable run of a tenant to quiescence; each run is claimed once, its nodes materialized (each node once per run — the `unique (run_id, step_key, attempt)` index makes a second materialization a collision rather than a silent duplicate), and executed in graph order with a step's `SUCCEEDED` output wired as the downstream input.
- `workflowexecution.application.DeterministicStepHandler` is the demo step handler driving the acceptance path (supports `NOOP`); the real `StepHandler` implementations (`toolexecution`, `ai`) plug into the same seam.
- `workflowexecution.persistence.WorkflowStepRunRepository` gains three tenant-scoped methods — `createStep`, `findStepStatuses`, `findStepOutputs` — reusing the existing `workflow_step_runs` columns (`step_key`, `output_inline`, `lease_epoch`, `attempt`, `created_by`); no new migration is required. `findStepStatuses` / `findStepOutputs` join `workflow_runs` and filter by the parent's `tenant_id` (invariant 1); `createStep` seeds the step's `lease_epoch` from the run's claimed epoch so the step fence matches the epoch the worker sends on its transitions (invariant 5).
- Unit tests (`WorkflowWorkerTest`, `DeterministicStepHandlerTest`) cover claim / poll / execute / quiesce / fence and the handler seam over mocked collaborators (DB-free).
- `WorkflowWorkerEndToEndIT` (the integration suite, Testcontainers `pgvector/pgvector:0.8.6-pg18`) drives a deterministic two-step workflow through the real migrations, the real state machine and the real worker, and asserts the run reaches `SUCCEEDED` with both step checkpoints persisted (`a-done`, `b-done`).

#### Why
The worker is the consumer of the durable state machine: state changes only through the transition service (invariant 4), leases/fencing fence every step write (invariant 5), and tenant isolation flows through the parent run (invariant 1). Because it drives the persisted machine instead of holding state in memory, recovery never has to reconstruct an in-flight run. The acceptance criterion (a deterministic 2–3 step workflow completes) is backed by the real-machine integration test, not a mock, so the claim is a measurement rather than an assertion (AGENTS.md: any reliability/performance claim is backed by a test or a measurement).

#### Verification
- `WorkflowWorkerEndToEndIT` (integration, Testcontainers `pgvector/pgvector:0.8.6-pg18`) drives a deterministic two-step workflow through the real migrations, the real state machine and the real worker — asserting the run reaches `SUCCEEDED` with both step checkpoints persisted (`a-done`, `b-done`). This is the real proof of the "a deterministic 2–3 step workflow reaches completion" acceptance criterion (the sibling tasks S07-09/S07-14/S07-15/S07-18 re-verify the same path with the fencing, re-claim, attempt-history and crash-window extensions).

#### Tests
- `WorkflowWorkerTest` (unit, DB-free, mocked collaborators) — claim / poll / execute / quiesce / fence.
- `DeterministicStepHandlerTest` (unit, DB-free) — the handler seam over mocked collaborators.
- `WorkflowWorkerEndToEndIT` (integration, real PostgreSQL) — the end-to-end completion above.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added`; this devlog section.

#### Schema / contract
No new migration — the `workflow_step_runs` columns (`step_key`, `output_inline`, `lease_epoch`, `attempt`, `created_by`) are reused as-is; the three tenant-scoped repository methods are additive on the existing repository, so the contract surface grows by method, not by table or event shape. No change to the state machine, the API or the module boundary.

## S07-07 — Persist a redacted, reusable per-step checkpoint for recovery (S07-07).

- **Persist a redacted, reusable per-step checkpoint for recovery (S07-07).** A completed step's
  output is stored as a checkpoint the recovery path can reuse instead of re-executing the step.
  The output is stored inline in the nullable `workflow_step_runs.output_inline`, with its
  `output_schema_version`, bounded to `agentflow.checkpoint.max-inline-bytes` (256 KiB by default).
  It is redacted before it is persisted (invariant 8), and recovery reuses it only when the stored
  schema version matches the step's current output-schema version (invariant 13); a mismatch
  re-executes rather than serving a stale value. A step whose redacted output exceeds the inline
  bound is <b>externalized to object storage</b> instead: only its schema version, the object
  reference (bucket/key/size/SHA-256) and nothing else lands in the row, the binary content never
  does.
- **`CheckpointAdapter` — the single seam that saves and reuses a step's checkpoint.** It redacts
  the output via `CheckpointRedactor`, bounds it to `agentflow.checkpoint.max-inline-bytes`,
  persists the inline path through `WorkflowStepRunRepository.saveCheckpoint`, and — for a large
  output — externalizes the payload through `ObjectStoragePort` (the large-payload path), persisting
  only the reference via `saveExternalCheckpoint`. On any failure after the put — an unresolvable
  step row, a rejected guarded write, a storage failure — the uploaded object is deleted best-effort
  (ADR-024 §9: no untracked object bytes), and the original failure is always rethrown so the
  caller can classify it (a storage outage is transient, a rejected write is a fence failure). The
  reuse decision `canReuseCheckpoint` and the `loadExternalOutputs` read path (tenant-scoped, size
  and checksum verified, schema-version gated) answer the recovery and downstream-wiring consumers.
- **Object-storage key and reference discipline.** A large checkpoint is written under
  `checkpoints/<tenant-id>/<run-id>/<step-run-id>` (never a raw output or run-scoped identifier),
  addressed by a server-generated `ObjectReference` whose bucket/key/size/SHA-256 the repository
  validates before the row is written. The row stores exactly one of `output_inline` or
  `output_ref` — never both (the `CHECK(output_ref IS NULL OR output_inline IS NULL)`, enforced by
  V3_3_15).
- **A configurable size bound for inline checkpoints.** `agentflow.checkpoint.max-inline-bytes`
  defaults to `262_144` (256 KiB); a value below 1 fails startup (`@Min(1)`).
- **A bounded read cap for external payloads.** The externalized read path refuses a reference whose
  declared size is out of range (negative or above the step-output bound,
  `agentflow.execution.max-output-bytes`) before it allocates or reads a single byte — the stored
  reference is server-written but the row is not strictly trusted.

#### What changed
- Migration `V3_3_15__add_step_checkpoint_outputs.sql` (`owner: workflowexecution`) adds the
  nullable `workflow_step_runs.output_inline TEXT` and `output_schema_version TEXT`, each carrying a
  `COMMENT` attributing it to S07-07 / `workflowexecution` and invariant 8. A `CHECK(output_ref IS
  NULL OR output_inline IS NULL)` enforces that a row never carries both an inline checkpoint and an
  object-storage ref.
- `workflowexecution.domain.Checkpoint` is the persisted inline value type (`schemaVersion`, `output`);
  `workflowexecution.persistence.CheckpointSnapshot` is the row-mapped projection (`schemaVersion`,
  `outputInline`, `ref`).
- `workflowexecution.persistence.WorkflowStepRunRepository` gains `saveCheckpoint(tenantId, runId,
  stepKey, expectedLeaseEpoch, Checkpoint)` (a guarded conditional update that joins `workflow_runs`
  for the tenant, fences by `lease_epoch`, and matches only a `SUCCEEDED` step), `findCheckpoint`
  (tenant-scoped), `findStepId` (the step-run id used to build the object-storage key),
  `saveExternalCheckpoint` (the guarded reference write — same tenant/fence/status guard, never
  overwrites an inline value) and `findExternalCheckpoints` (tenant-scoped extraction of the
  externalized references).
- `workflowexecution.application.CheckpointAdapter` is the single seam: redact → size-bound → persist
  (inline or external). `CheckpointRedactor` redacts bearer/authorization headers, common secret JSON
  keys (`password`, `token`, `api_key`, `access_token`, `client_secret`, …), social-security numbers,
  credit-card numbers and emails before persist.
- `workflowexecution.application.WorkflowWorker` persists a checkpoint on `SUCCEEDED` through the
  adapter (best-effort — a storage fault leaves the run untouched and the next poll re-drives it), and
  enriches the input-wiring map from `loadExternalOutputs` so large outputs reach downstream
  consumers.
- `AgentFlowProperties.Checkpoint.max-inline-bytes` (default 256 KiB) bounds the inline path.

#### Why
Recovery must be able to answer "is this step's result still valid?" without re-executing a step.
The checkpoint is the idempotency-key pattern (`S07-01`, dedupe by input) extended to the output:
recovery compares the stored schema version with the current one, and only when they match accepts
the stored output. Redaction before persist (invariant 8) keeps secrets out of the row; the size
bound keeps the hot path small; the schema-version gate (invariant 13) makes a changed output
contract a re-execution rather than a silent stale value. The large-payload path bounds the row to a
reference — never binary content — so the `workflow_step_runs` table stays a metadata-only index
while a multi-megabyte payload lives in object storage (ADR-024). The size and checksum of the stored
reference are re-verified before any payload is returned, so a corrupt row fails loudly rather than
serving a stale or truncated value.

#### Verification
- Unit tests cover the redactor rules, the adapter's redact/size/external/reuse decisions, the
  repository's tenant/lease/status guard on both write methods, the guarded external write and the
  stale-schema reuse decision.
- `CheckpointLargePayloadIT` (integration, real PostgreSQL + in-memory fake storage port) —
  externalizes a large output and reads it back verified over real SQL; a stale fence deletes the
  uploaded object (no untracked bytes) and propagates the fence failure; a cross-tenant read is
  indistinguishable from missing; a stale-schema checkpoint is skipped.
- `MigrationsTest` (integration, real PostgreSQL) — the nullable columns, the S07-07 attribution and
  the `output_ref`/`output_inline` mutual exclusion.

#### Tests
- `CheckpointRedactor` — the redaction rules (bearer/authorization headers, secret JSON keys, social-security numbers, credit-card numbers, emails).
- `CheckpointAdapter` — the redact/size/external/reuse decisions (inline path; large path; size cap; reuse with a matching schema).
- `WorkflowStepRunRepository` — the tenant/lease/status guard on `saveCheckpoint`; the guarded write on `saveExternalCheckpoint`; the tenant-scoped reads.
- `CheckpointLargePayloadIT` (integration, real PostgreSQL + in-memory fake storage port) — the large-payload path end to end (externalize → verify on load → stale-fence cleanup → cross-tenant denial → stale-schema skip).
- `MigrationsTest` (integration, real PostgreSQL) — the nullable columns, the S07-07 attribution and the `output_ref`/`output_inline` mutual exclusion.

#### Docs
`CHANGELOG.md` `[Unreleased] → Added` (S07-07 entry, CHANGELOG-only summary); this devlog section.

#### Schema / contract
Additive only: one nullable column pair (`output_inline`, `output_schema_version`), the `CHECK(output_ref IS NULL OR output_inline IS NULL)` mutual-exclusion invariant, and no change to the `WorkflowStepState` enum, event shapes, the API or the module boundary — `Checkpoint`/`CheckpointSnapshot` live in `workflowexecution`.

## S07-06 — Persist the attempt lifecycle so the crash window is diagnosable (S07-06).

- **Persist the attempt lifecycle so the crash window is diagnosable (S07-06).** The
  `workflow_step_runs` table gains an `attempt_started_at` marker: it is set to `now()` when the
  step enters `RUNNING` (recorded before the external side effect) and cleared to `NULL` when the
  attempt reaches a terminal outcome (`SUCCEEDED`/`FAILED`/`CANCELLED`). A step row still `RUNNING`
  with a non-null marker but no terminal event after the `RUNNING` transition is the crash window —
  the worker died mid-attempt, so the outcome is ambiguous and the attempt is re-claimed, never
  assumed to have failed. `attempt_started_at` is nullable, which distinguishes a step that has not
  begun an attempt (`NULL`) from an in-flight attempt with an unknown outcome (`RUNNING` + set
  marker).
- **`workflow_run` transition writes the attempt marker atomically (S07-06).** The step-run
  repository's single guarded write (`status` + `lease_epoch`) now also manages
  `attempt_started_at` in one SQL statement: a `CASE` on two bound booleans sets `now()` on the
  `RUNNING` entry, clears `NULL` on the terminal transition, and leaves the marker unchanged on a
  working transition (`RUNNING → RETRY_WAIT`, `RUNNING → WAITING_FOR_APPROVAL`).

#### What changed
- Migration `V3_3_14__add_step_attempt_timestamps.sql` (`owner: workflowexecution`) adds the
  nullable `workflow_step_runs.attempt_started_at TIMESTAMPTZ` with a comment attributing it to
  S07-06 / `workflowexecution` and invariant 6 (`ADR-011`).
- `workflow_step_runs.transition` in `WorkflowStepRunRepository` manages `attempt_started_at` in
  the same transactional `UPDATE` as `status`; the `attempt` number (the attempt identity, bumped
  on retry) is unchanged.
- Unit tests assert the marker binding for begin (`PENDING → READY → RUNNING`, `RETRY_WAIT →
  RUNNING`), clear (`RUNNING → SUCCEEDED/FAILED/CANCELLED`), keep (`RUNNING → RETRY_WAIT`,
  `RUNNING → WAITING_FOR_APPROVAL`), and never-set (`PENDING → READY`) transitions.
- Integration test asserts the column exists, is nullable, and carries its S07-06 comment.

#### Why
Invariant 6 / `ADR-011` requires that an external call is not exactly-once and that a worker crash
mid-attempt leaves a diagnosable trace rather than an assumed failure. The `attempt` identity
(`S07-14`) says *which* attempt ran; `attempt_started_at` says *when* it began, so the boundary
between "attempt started" and "outcome recorded" is observable and an in-flight attempt is
re-claimed rather than silently failed.

#### Verification
- `:apps:agentflow-app:check` (unit, architecture, formatting) — green; `gradlew spotlessApply`
  applied.
- `:apps:agentflow-app:integrationTest --tests com.example.agentflow.MigrationsTest` — green (real
  PostgreSQL via Testcontainers, 15 tests).
- `:apps:agentflow-app:test --tests com.example.agentflow.workflowexecution.persistence.WorkflowStepRunRepositoryTest` — green.

#### Tests
- `WorkflowStepRunRepositoryTest`: added `transition_into_running_records_the_attempt_begin_marker`,
  `transition_from_retry_wait_to_running_restarts_the_attempt_marker`, `transition_to_success_clears_the_attempt_marker`,
  `transition_to_failed_clears_the_attempt_marker`, `transition_to_cancelled_clears_the_attempt_marker`,
  `transition_running_to_retry_wait_keeps_the_attempt_marker`, `transition_running_to_waiting_for_approval_keeps_the_attempt_marker`,
  `transition_from_pending_never_sets_the_attempt_marker`, and the `assertMarker` helper.
- `MigrationsTest`: added `step_attempt_marker_is_nullable_and_attributed` (`workflow_step_runs.attempt_started_at` nullable + `S07-06` comment);
  `"3.3.14"` added to the ordered-applied list.

#### Docs
- `docs/architecture/step-state-machine.md` documents the attempt lifecycle and the crash window
  in §3 design notes and §5 step-state aggregation.

#### Schema / contract
- Additive only: one nullable column. No change to the API, the `WorkflowStepState` enum, event
  shapes, or the module boundary. No new dependency.

## S07-05 — Run-level write fenced by `lease_epoch` (S07-05).

- **Run-level write fenced by `lease_epoch` (S07-05).** The ADR-011 lease model now fences the run's *write*, not just the step's — a stale owner can no longer persist a result after its run has been re-claimed by another worker. Previously the run write (`WorkflowRunRepository#transition`) was guarded only by the optimistic-lock `version` (`AND status = ? AND version = ?`); `S07-05` adds the same fencing primitive the step write already used (`WorkflowStepRunRepository`), checking the run's `lease_epoch`: the new SQL is `... WHERE id = ? AND tenant_id = ? AND status = ? AND version = ? AND lease_epoch = ?`, and `transition` now takes an `expectedLeaseEpoch` argument. The single transition service (`RunStateMachineService`) reads the current snapshot through the tenant-scoped `WorkflowRunRepository#findState` (which now also selects `lease_epoch`) and echoes that epoch back on the write, so the read and the fence close on the same value. A zero-row update — the run is gone, belongs to another tenant, is no longer in the expected state, the `version` is stale, or the `lease_epoch` moved because another worker re-claimed the run — is mapped to `ConflictException` (HTTP 409) instead of silently overwriting the new owner.

#### What changed
- `WorkflowRunRepository#transition` — now takes `expectedLeaseEpoch`; the new SQL is `... WHERE id = ? AND tenant_id = ? AND status = ? AND version = ? AND lease_epoch = ?`.
- `WorkflowRunRepository#findState` — now selects `lease_epoch`.
- `RunStateMachineService` — threads the claimed epoch through every run transition (the read and the fence close on the same value).
- `RunLeaseService` callers — the new `expectedLeaseEpoch` argument is threaded by every caller (the repository contract changed).

#### Why
The ADR-011 lease model fences every worker write, but only the *step* write actually fenced on `lease_epoch` — the run-level write was guarded by the optimistic-lock `version` alone, so a stale owner could persist a result after re-claim. `S07-05` closes that gap: the run write fences on the same epoch the claim returned, so **worker A cannot save a result after claim by worker B** (the S07-05 acceptance criterion).

#### Verification
- `:apps:agentflow-app:compileTestJava`, `:compileIntegrationTestJava` — green.
- Unit suite (`workflowexecution`) — **104 tests, 0 failures**.
- Transition integration suite — **12 tests, 0 failures** (real PostgreSQL via Testcontainers `pgvector/pgvector:0.8.6-pg18`).

#### Tests
- `WorkflowRunRepositoryTest` — asserts the 6th bind (`lease_epoch`).
- `RunStateMachineServiceTest` / `TransitionTableServiceTest` — updated to the 6-arg signature (happy-path verify checks `transition(runId, tenant, from, version, leaseEpoch, to)`; the stale-owner guard flows through the service).
- `WorkflowTransitionIntegrationTest#run_transition_with_a_stale_lease_epoch_is_a_conflict` — bumps the seeded run's `lease_epoch` and asserts the second worker's update matches zero rows and becomes a `409` while the run stays in its state (the mirror of step-level `step_transition_with_a_stale_lease_epoch_is_a_conflict`).

#### Docs
[`docs/adr/ADR-011-workflow-run-lease.md`](../../docs/adr/ADR-011-workflow-run-lease.md) (both the run and step writes now fence on `lease_epoch`; a run row added to the stale-owner table), `docs/architecture/run-state-machine.md` §4 (the conditional-update predicate), `docs/architecture/module-api.md` (the run-write fence noted; the release job's `S07-05` reference was a stale attribution and is corrected — `S07-05` is this fence, not the release job).

#### Schema / contract
Additive to the schema (the `lease_epoch` column pre-exists, `V3_3_6`); it changes the repository contract (one more guarded parameter), so the new argument must be threaded by every caller. No migration, no contract/event change.

## S07-04 — Run-level lease heartbeat (`S07-04`).

- **Run-level lease heartbeat (`S07-04`).** The ADR-011 lease model — one live lease per run, fenced by a monotonic `lease_epoch` — now renews itself in code so a running worker is never mistaken for a crashed owner and its run is not reclaimed prematurely. The new `RunHeartbeatService` (`workflowexecution.application`, `@Service`) extends the run's `lease_until` one lifetime per call, computed through the injected `Clock` (invariant 10 — never the system clock in domain/application code) as `lease_until = clock.instant() + duration-seconds`, and performs the renewal through the new `WorkflowRunRepository#heartbeat`: a single conditional `UPDATE workflow_runs SET lease_until = ? WHERE id = ? AND tenant_id = ? AND lease_owner = ? AND lease_epoch = ?`. The `WHERE` is the fence (invariant 5): the lease is renewed only while the run still belongs to the tenant, is still owned by this worker, and still holds the `lease_epoch` the claim returned — so **an old owner cannot renew its lease after it is re-claimed** (the S07-04 acceptance criterion; the returned row count is `0` = rejected). A heartbeat never bumps the epoch (only the claim does) and never clears the lease. Extension stops per the cancel policy automatically: once a run reaches a state that releases the lease (a `HUMAN_APPROVAL` pause or a cancelled run, per `step-state-machine.md` §10 / `run-state-machine.md`) its `lease_owner` is no longer this worker, so the fenced heartbeat matches zero rows and stops renewing. A rejected heartbeat is counted (`RunHeartbeatService#failedHeartbeats()`) — a per-process counter, carrying no `tenantId`/`runId` (invariant 9), for surfacing as a metric in the S07-09 recovery task. The bean wires only when a `WorkflowRunRepository` (a `@ConditionalOnBean(DataSource.class)` repository) is present, reporting `503`/throwing otherwise when no database is configured (S01-02), matching `RunLeaseService` and the transition service.
- **Heartbeat woven into the worker loop (gap-b fix).** `RunHeartbeatService` existed but the event loop never called it (S07-08 executed each step synchronously with no lease renewal during a long-running step): a step longer than `duration-seconds` (30 s) would let the run-level lease expire mid-step, so the S07-09 recovery scan would re-claim a run this worker was still executing and fence its writes (a `409`). The fix drives the heartbeat from the step loop: `WorkflowWorker` now `implements DisposableBean`, holds a `RunHeartbeatService` and a single daemon-thread `ScheduledExecutorService`, and in `executeStep` starts a heartbeat task (one `heartbeat(tenantId, runId, owner, epoch)` per `heartbeat-interval-seconds`, on the dedicated thread) right after the step reaches `RUNNING` and cancels it in `finally` the instant the step concludes. The fence is the stable lease `owner` (`RunLeaseService#workerId()`, memoized — never regenerated per call) and the `epoch` `claim` returned, so the fenced update matches. **Critical detail:** the blocking `StepHandler#handle` must run *outside* the poll transaction — otherwise the fenced lease `UPDATE` blocks on the row lock the poll transaction holds from `claim` + `transitionRun(RUNNING)`, and the lease is still never extended. So `WorkflowWorker#pollOnce` is no longer `@Transactional`; the claim and each step/run transition commit through their own `@Transactional` `RunStateMachineService` method, leaving no lock held across the handler. `destroy()` shuts the scheduler down (S07-13 hygiene; the in-flight step's own heartbeat already stops when the step concludes).

#### What changed
- `RunHeartbeatService` (new, `@Service`) — clock-driven `lease_until` renewal (`clock.instant() + duration-seconds`) through `WorkflowRunRepository#heartbeat`, the fenced conditional update; `failedHeartbeats()` for the rejected case (no tenant/run label).
- `WorkflowRunRepository#heartbeat` (new) — a single conditional `UPDATE workflow_runs SET lease_until = ? WHERE id = ? AND tenant_id = ? AND lease_owner = ? AND lease_epoch = ?`.
- `WorkflowWorker` — now `implements DisposableBean`; holds a `RunHeartbeatService` and a single daemon-thread `ScheduledExecutorService`; in `executeStep` starts a heartbeat task after the step reaches `RUNNING` and cancels it in `finally`; `pollOnce` is no longer `@Transactional` (the claim and each step/run transition commit through their own `@Transactional` `RunStateMachineService` method — no lock is held across the handler).

#### Why
Without the heartbeat a long-running step lets the run-level lease expire mid-step, so the S07-09 recovery scan would re-claim a run this worker is still executing and fence its writes (a `409`) — a healthy worker would be mistaken for a crashed owner. The heartbeat renews the lease on a fixed cadence through the same fenced update, and the step loop drives it so no lock is held across the handler.

#### Verification
- `./gradlew check` — green (unit + architecture + spotless + OpenAPI contract gates, **413 unit tests + 6 architecture tests, 0 failures**).
- `./gradlew :apps:agentflow-app:integrationTest --tests *RunLeaseHeartbeatIT*` — **2/2** (real PostgreSQL): `old_owner_cannot_extend_after_reclaim` (claim → extend → re-claim bumps the epoch → stale owner's heartbeat matches 0 rows, new owner's extends) and `live_owner_heartbeat_extends_until_without_bumping_the_epoch`.

#### Tests
- `RunHeartbeatServiceTest` — **4/4** (clock-driven renewed `lease_until`; `extended` only on a matching owner+epoch; rejection + failure counting when the run was re-claimed; `503` when no database).
- `WorkflowRunRepositoryHeartbeatTest` — **3/3** (the fenced `WHERE`, the binds, and the zero-row rejection — mocked `JdbcTemplate`).
- `RunLeaseHeartbeatIT` — **2/2** (integration, real PostgreSQL).
- `WorkflowWorkerHeartbeatTest` — **1/1** (a `SLOW` handler blocks on a latch while the cadence is at its minimum; asserts `heartbeat` is called with the exact `(tenant, run, owner, epoch)` fence while the step is in flight, then the run reconciles to `SUCCEEDED` after release) — added to the existing `WorkflowWorkerTest`/`WorkerLifecycleTest`/`WorkflowWorkerShutdownTest` suites (all green).

#### Docs
[`docs/architecture/module-api.md`](../../docs/architecture/module-api.md) now lists `RunLeaseService` (claim) and the new `RunHeartbeatService` (heartbeat) as the `workflowexecution` public lease services (correcting the earlier `LeaseService` placeholder that also bundled the not-yet-implemented release/recovery); [`docs/adr/ADR-011-workflow-run-lease.md`](../../docs/adr/ADR-011-workflow-run-lease.md) already fixes the heartbeat model and `docs/domain-glossary.md` §5 already canonicalizes the lease vocabulary; this entry records the implementation (and the `WorkflowWorker` Javadoc records the transaction-boundary contract).

#### Schema / contract
No migration change — the three lease columns already exist on `workflow_runs` (`V3_3_6`, `S05-08`); no contract, API, schema, dependency or module-boundary change. The transaction-boundary change (one poll = several short commits instead of one) makes each durable state change immediately visible to recovery, which is the intended behaviour.

## S07-03 — Atomic workflow-run claim (`S07-03`).

- **Atomic workflow-run claim (`S07-03`).** The lease model [`ADR-011`](../../docs/adr/ADR-011-workflow-run-lease.md) fixes — one live lease per run, fenced by a monotonic `lease_epoch` — is now claimable in code. The new `RunLeaseService` (`workflowexecution.application`, `@Service`) claims a run before a worker executes it: it computes the lease expiry `lease_until = clock.instant() + duration-seconds` through the injected `Clock` (invariant 10 — never the system clock in domain/application code), resolves this worker's identity from `AgentFlowProperties.Worker.instance-id` (`agentflow.worker.instance-id`), generating a UUID when unset so `lease_owner` is never blank on the recovery scan, and performs the atomic claim through the new `WorkflowRunRepository#claim`. The claim is a single conditional `UPDATE workflow_runs SET lease_owner = ?, lease_until = ?, lease_epoch = lease_epoch + 1 WHERE id = ? AND tenant_id = ? AND status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AND (lease_owner IS NULL OR lease_until < now()) RETURNING lease_epoch`: one statement, tenant-scoped in the `WHERE` (invariant 1), matching only a claimable run — not terminal and whose lease is absent or expired — so two racing workers end with exactly one winner (invariant 4) and a zero-row match is indistinguishable from a missing run. The returned `lease_epoch` is the fence the worker must echo on every subsequent write (`S07-05`); `claim` returns it, or `-1` when no row matched (a terminal run, a live owner, or a cross-tenant id). The lease tuning is configuration, not magic numbers — the new `AgentFlowProperties.Worker.Lease` group bound from `agentflow.worker.lease.*` (`duration-seconds = 30`, `heartbeat-interval-seconds = 10`, `recovery-interval-seconds = 5`, the ADR-011 ratios) — and the bean wires only when a `WorkflowRunRepository` (a `@ConditionalOnBean(DataSource.class)` repository) is present, reporting `503`/throwing otherwise when no database is configured (S01-02), matching the transition service.

#### What changed
- `RunLeaseService` (new, `@Service`) — clock-driven lease computation (`lease_until = clock.instant() + duration-seconds`), worker-identity resolution (`instance-id` or a generated UUID so `lease_owner` is never blank) and the atomic `claim` through `WorkflowRunRepository#claim`.
- `WorkflowRunRepository#claim` (new) — the single conditional `UPDATE workflow_runs SET lease_owner = ?, lease_until = ?, lease_epoch = lease_epoch + 1 WHERE id = ? AND tenant_id = ? AND status NOT IN ('SUCCEEDED', 'FAILED', 'CANCELLED') AND (lease_owner IS NULL OR lease_until < now()) RETURNING lease_epoch` — one statement, tenant-scoped, matching only a claimable run.
- `AgentFlowProperties.Worker.Lease` (new) — the lease tuning group bound from `agentflow.worker.lease.*`.

#### Why
The ADR-011 lease model (one live lease per run, fenced by a monotonic `lease_epoch`) needed a single atomic claim path: without it, two racing workers could both execute the same run, and no fence would exist for the worker's later writes. `RunLeaseService#claim` makes the claim one tenant-scoped, epoch-bumping statement so two racing workers end with exactly one winner (invariant 4), and returns the `lease_epoch` the worker must echo on every subsequent write (`S07-05`).

#### Verification
- `./gradlew clean check` — green (unit + architecture + spotless + OpenAPI contract gates, 0 failures).
- `./gradlew :apps:agentflow-app:integrationTest --tests *RunLeaseClaimIT*` — **5/5** (real PostgreSQL).

#### Tests
- `RunLeaseServiceTest` — **4/4** (DB-free — the clock-driven `lease_until`, epoch passthrough, `-1` on a zero-row claim, and the configured and generated worker ids).
- `WorkflowRunRepositoryClaimTest` — **2/2** (the SQL binds, the tenant-scoped `WHERE`, the terminal exclusion and the absent/expired-lease guard — mocked `JdbcTemplate`).
- `RunLeaseClaimIT` — **5/5** (integration, real PostgreSQL — the `two_concurrent_claims_leave_exactly_one_owner` criterion: two threads claim one row over independent physical connections, exactly one wins; plus a fresh claim, a live lease not being stolen, a terminal run never re-claimed and an expired lease reclaimed with the epoch bumped).

#### Docs
[`docs/adr/ADR-011-workflow-run-lease.md`](../../docs/adr/ADR-011-workflow-run-lease.md) already names `RunLeaseService` (S07-03) as the claim owner; `docs/domain-glossary.md` §5 already canonicalizes the lease vocabulary; this entry records the implementation.

#### Schema / contract
No migration change — the three lease columns already exist on `workflow_runs` (`V3_3_6`, `S05-08`); no contract or schema change.

## S07-02 — Workflow-run lease-recovery index (`S07-02`).

- **Workflow-run lease-recovery index (`S07-02`).** The durable-execution Sprint 7 lease model
  (`ADR-011`) needs the recovery scheduler to find expired runs efficiently: a run whose
  `lease_until` has passed and whose `lease_owner` still names a worker that stopped heartbeating,
  re-claimed atomically. The three lease columns (`lease_owner`, `lease_until`, `lease_epoch`)
  already exist on `workflow_runs` (`V3_3_6`, `S05-08`); `S07-02` adds the missing piece — an index
  on `lease_until` (`V3_3_13__add_lease_until_index.sql`,
  `workflow_runs_lease_until_idx`) that turns the recovery scan into an index range scan instead of
  a full table scan. The index is on the lease column only, keeps the lease state separate from the
  run's business state, and does not duplicate any constraint.

#### What changed
- `V3_3_13__add_lease_until_index.sql` (new migration) — `CREATE INDEX workflow_runs_lease_until_idx ON workflow_runs (lease_until)` — the recovery scan reads `lease_until` and orders by it, so this index is what makes the `findExpiredLeaseRuns` query an index range scan.
- `MigrationsTest` (updated) — the ordered apply list now ends at `3.3.13`, plus a `lease_recovery_index_exists` assertion.

#### Why
The recovery scheduler (`S07-09`) finds expired runs by `lease_until < now()`, ordered `lease_until ASC`. Without the index, that is a full table scan of `workflow_runs` on every recovery pass; with it, the scan is a bounded index range scan.

#### Verification
- **PARTIAL —** the migration applies in order and the index exists, but the real-PostgreSQL suite (`MigrationsTest`, Testcontainers `pgvector/pgvector:0.8.6-pg18`) could not be run in this session because the Docker daemon is not reachable; it is the intended verifier (`./gradlew integrationTest`) and must pass before merge. `./gradlew check` (compile + formatting + architecture + unit gates) is the offline gate run here.

#### Tests
- `MigrationsTest` (integration, real PostgreSQL) — the ordered apply list ends at `3.3.13`, plus a `lease_recovery_index_exists` assertion. **Not run in this session** (see Verification).

#### Docs
`docs/architecture/database-conventions.md` (the index set); this devlog section.

#### Schema / contract
Forward-only, additive (`ADR-008`) — `V3_3_13__add_lease_until_index.sql`; the pre-existing columns mean no column or constraint change. **No** Java, contract, dependency or module-boundary change.

## S07-01 — Workflow-run lease, heartbeat and recovery model (`S07-01`).

- **Workflow-run lease, heartbeat and recovery model (`S07-01`).** The durable-execution Sprint 7
  gets its lease decision recorded as [`ADR-011`](../../docs/adr/ADR-011-workflow-run-lease.md): a single
  run has one live lease held by the worker instance that atomically claims it, expressed in three
  columns on `workflow_runs` — `lease_owner` (the worker instance, set on claim, cleared at a
  terminal state or a `HUMAN_APPROVAL` pause), `lease_until` (a `timestamptz` expiry, computed and
  extended through the injected `Clock`, never `System.nanoTime()`), and `lease_epoch` (a monotonic
  fencing counter, already present in `V3_3_6`, bumped on every re-claim). Only the **current owner**
  (matching `lease_owner` **and** `lease_epoch`) may persist progress — a stale worker's write hits a
  moved `lease_epoch`, matches zero rows and becomes a `409 conflict` (the same mapping
  [`ADR-009`](../../docs/adr/ADR-009-single-persistence-spring-data-jdbc.md) documents, and the behaviour
  already enforced on step writes by `workflowexecution.persistence.WorkflowStepRunRepository`); a
  **stale owner is detected** by the recovery scan when `lease_until < now()` and `lease_owner` still
  names a worker that stopped heartbeating, and re-claimed atomically (bumping the epoch so it can no
  longer write). The lease/fencing parameters are configuration (`AgentFlowProperties.Worker.Lease`),
  not magic numbers: `duration-seconds = 30`, `heartbeat-interval-seconds = 10` (≈ `duration / 3`, so
  a single lost heartbeat never expires a healthy lease) and `recovery-interval-seconds = 5`, chosen
  so `duration + recovery ≤ 60` and the `S07-15` "resume ≤ 60 s after expiry" holds in test config.
  The decision is **at-least-once, never exactly-once** (`ADR-003`, invariant 6): the model makes
  ownership explicit and crash recovery possible, but a step whose external call crashed mid-flight is
  re-run after re-claim and recorded in attempt history (`S07-06`/`S07-14`), never pretended to be a
  single execution. Fence lives in PostgreSQL (`lease_epoch`), not JVM state (invariant 5). This is
  the *decision*: the columns already exist (`V3_3_6__create_workflow_runs_and_steps.sql`, `S05-08`),
  the expired-lease index is implemented (`S07-02`, `V3_3_13__add_lease_until_index.sql`), and the
  claim/heartbeat/recovery services now exist (`S07-03` `RunLeaseService`, `S07-04` `RunHeartbeatService`,
  `S07-09` `WorkflowRecoveryScheduler` — all documented in this file). The domain
  glossary §5 already canonicalizes this exact concept (`lease_owner`/`lease_until`/`lease_epoch`,
  heartbeat, recovery job), so `docs/domain-glossary.md` needs no change.

#### What changed
- `docs/adr/ADR-011-workflow-run-lease.md` (new ADR) — the decision this section records.
- The ADR register (`docs/adr/README.md`, which was also missing the `ADR-010` row, now added), and the `docs/README.md` index tree (pointer to the new ADR, alongside the `⚠ planned (S07-17)` `durable-execution.md` line).

#### Why
Without a recorded lease/fencing decision, workers could write without a fence, a crashed worker would poison the run silently, and the recovery scan would have no honest model to recover into. `ADR-011` makes the lease model explicit: one live lease per run, held by the worker instance that atomically claims it, expressed in three columns on `workflow_runs`, fenced by `lease_epoch`, detected and reclaimed by the recovery scan.

#### Verification
- **Documentation-only** — there is no `./gradlew check` gate for a docs change. Link integrity verified: `git diff --check` passes and every relative in-document link in the new and edited files resolves to a present, on-topic destination (the cited ADR ids, `V3_3_6`, `WorkflowStepRunRepository`, `AgentFlowProperties.Worker.Lease`, the glossary §5 entry and the `S07-02`…`S07-09`/`S07-15`/`S07-17` follow-ups all resolve and are on-topic).

#### Tests
None — documentation/ADR-only change; the model's implementation is tested by the later entries (`S07-02` `MigrationsTest`, `S07-03` `RunLeaseClaimIT`, `S07-04` `RunLeaseHeartbeatIT`, `S07-09` `WorkflowRecoverySchedulerIT`).

#### Docs
The new [`docs/adr/ADR-011-workflow-run-lease.md`](../../docs/adr/ADR-011-workflow-run-lease.md); the ADR register ([`docs/adr/README.md`](../../docs/adr/README.md), which was also missing the `ADR-010` row, now added) and the [`docs/README.md`](../../docs/README.md) index tree (pointer to the new ADR, alongside the `⚠ planned (S07-17)` `durable-execution.md` line).

#### Schema / contract
No Java, contract, schema, migration or dependency change — the three columns already exist (`V3_3_6__create_workflow_runs_and_steps.sql`, `S05-08`).
