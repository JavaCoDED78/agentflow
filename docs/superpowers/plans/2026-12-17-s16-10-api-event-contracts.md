# Plan — S16-10: Finalize API/event contracts (OpenAPI + event schemas alignment)

> **Status (2026-12-17):** analysis + decomposition delivered; decisions D1–D4 CONFIRMED at the
> 2026-12-17 gate; D5 (envelope `aggregateType` pattern conflict, found during WS-B prep)
> CONFIRMED at a second clarify gate the same day. IMPLEMENTATION IN PROGRESS — WS-A landed and
> was verified by the parent pass (fix-forward included, see Execution log); WS-B ∥ WS-C
> dispatched. This plan is the living record: patch it in the same
> turn as any later gate answer or phase completion. Tree was clean at `7c086f8` (main) at
> dispatch; no commits until the user commands them.
>
> **Task:** S16-10 (P0, Sprint 16). Prerequisites: none blocking — the contract tooling and all
> gates already exist in the tree (verified below). Sibling context: S16-24 regenerated the spec
> (Idempotency-Key 400), S16-26/27/28 corrected the Kafka topic/consumer/ACL surface; none of
> them touched the divergences catalogued here.

## Task (verbatim from AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2617-2621)

> ### S16-10 — финализировать API/event contracts (P0)
> Действия: пересобрать OpenAPI и event schemas; проверить auth/idempotency/pagination/error examples; запустить compatibility check.
> Результат: опубликованные API/event contracts.
> Приёмка: примеры совпадают с фактическим поведением endpoints.

## Decision gates (D1–D4 CONFIRMED 2026-12-17 clarify form; D5 confirmed at a second gate during execution)

| Gate | Question | CONFIRMED decision |
|---|---|---|
| D1 | Per-event payload JSON Schemas promised by `contracts/AGENTS.md` ("envelope v1 and the payload of every event") but never created (pending since S06-16) | **Create for the 5 producer-backed events** (`workflow.run.requested.v1`, `workflow.run.resumed.v1`, `workflow.run.rejected.v1`, `document.ingestion-requested.v1`, `document.indexed.v1`). The 3 declared-surface events (`workflow.step-ready.v1`, `workflow.run-cancelled.v1`, `workflow.run-finished.v1` — no code producer, per S16-27) → registered follow-up (S16-30). |
| D2 | OpenAPI spec diverges from actual endpoint behavior: all 4xx/5xx documented as `*/*` + success DTO instead of `application/problem+json` ProblemDetails (what `GlobalExceptionHandler` actually renders); POST /runs body declared as `string` instead of JSON `{workflowId, idempotencyKey?}` | **Fix**: problem+json + ProblemDetails schema for all 4xx/5xx error responses, swagger `@RequestBody` override for POST /runs (ApprovalController precedent), regenerate the spec. |
| D3 | `docs/architecture/api-conventions.md` is stale ("the workflow-definition API is the only /api/v1 surface today", Sprint-3-scoped examples, spec now has 19 paths) | **Update within S16-10**: verify auth/idempotency/pagination/error examples against the regenerated spec and code; remove/correct stale claims. |
| D4 | `contracts/asyncapi/` absent although root AGENTS.md (layout) and `contracts/AGENTS.md` mention it; plan §17 lists AsyncAPI as P1 | **Register a P1 follow-up (S16-29); do NOT create AsyncAPI within S16-10.** |
| D5 | **Found during WS-B prep:** the `envelope-v1.json` `aggregateType` pattern `^[a-z][a-z0-9-]{0,63}$` forbids underscores, but every workflow producer emits `workflow_run` (RunService.java:582, ApprovalService.java:535; 10 IT files pin it) and the `kafka-topics.md:68-73` catalog declares `workflow_run` for all six workflow topics — the schema's own `aggregateType` description cites that catalog. The fixture masks the conflict with `aggregateType: "run"`, a value no producer emits; fixing the fixture to producer truth forces the conflict open (fact 16). | **Relax the pattern to `^[a-z][a-z0-9_-]{0,63}$`** — a compatible widening (superset of valid values; `schemaVersion` stays `1.0.0`). Fixture + schema `examples` block + events-README instances → producer truth. **ADR-034** records the decision: parent-owned in P5, `Status: Proposed`, surfaced to the user as the explicit review gate in P7 (guarded-contract doctrine — never self-approved). Rejected alternative (renaming the producers' wire value) would touch 10 IT files + the catalog and change published wire data. |

## Verified facts (re-derived against the tree on 2026-12-17 — never recall from memory)

| # | Fact | Evidence (file:line) |
|---|---|---|
| 1 | Spec state: OpenAPI 3.1.0, 19 paths, 25 schemas, 57,749 bytes; last regenerated at `8db1e1e` (S16-24); no controller changes since (`git log 8db1e1e..HEAD -- apps/agentflow-app/src/main/java` shows no `*Controller.java`). | `contracts/openapi/openapi.json`; `git log` |
| 2 | Generation tooling exists and is wired: Gradle task `generateOpenApiContract`, normalization strips the ephemeral servers entry, port overridable via `-Dopenapi.contract.port`, baseline file/description properties. | `apps/agentflow-app/build.gradle.kts:243` (+ normalization block ~:250-310) |
| 3 | Compatibility gates exist: `OpenApiContractCheckTest` (unit source set — boots the app, compares the live spec against the committed baseline through the `OpenApiCompatibility` breaking-change classifier), `OpenApiCompatibilityTest` (classifier unit tests), `OpenApiContractTest` (root package — metadata + `bearerAuth` scheme), `EventContractTest` (unit — envelope fixture vs schema; `vent.contract.dir` system property wired in the test task). | `apps/agentflow-app/src/test/java/.../openapi/`, `.../eventcontract/EventContractTest.java`, `build.gradle.kts:313-323` |
| 4 | **Spec divergence (error responses):** POST /api/v1/runs responses 202/400/409/503 are documented with content `*/*` and schema `$ref RunDto`; only 429 references `ProblemDetails` (still `*/*`). Actual behavior: the global handler renders `application/problem+json` Problem Details (RFC 9457) for ResponseStatusException / MethodArgumentNotValidException / HttpMessageNotReadableException / MissingServletRequestParameterException. Same `*/*`-success-DTO pattern repeats across the other controllers' 4xx/5xx annotations. | spec dump of `/api/v1/runs` POST; `apps/agentflow-app/src/main/java/com/example/agentflow/common/error/GlobalExceptionHandler.java:34-46`; `@ApiResponse` annotations in the 7 `*Controller.java` files |
| 5 | **Spec divergence (request body):** POST /runs `requestBody` = `{"application/json": {"schema": {"type": "string"}}}` — the controller takes `@RequestBody String rawBody` for the canonical idempotency fingerprint and has NO swagger override, so the published contract advertises a raw string instead of the real JSON body `{workflowId, idempotencyKey?}`. Override precedent exists: ApprovalController documents the real shape via `@io.swagger.v3.oas.annotations.parameters.RequestBody`. | `WorkflowRunController.java:181`; `ApprovalController.java:143-151`; spec dump |
| 6 | The spec contains **zero `example` keys**; pagination parameters (`page`/`size` on GET /workflows, /runs/{runId}/steps, /runs/{runId}/approvals, /ops/dlq) carry empty descriptions — the `MAX_PAGE_SIZE=100` clamp is documented only in `api-conventions.md`. | spec dump (`"example"` count = 0); parameter dumps |
| 7 | **Producer eventType literals (code = truth):** `workflow.run.requested.v1` (DOTS) on topic `agentflow.workflow.run-requested.v1` (hyphens), aggregateType `workflow_run`, payload `{"runId":...,"workflowVersionId":...}`; `workflow.run.resumed.v1` / `workflow.run.rejected.v1` (dots); `document.ingestion-requested.v1` (hyphen), aggregateType `document`, payload `payloadJson(documentId, knowledgeBaseId)`; `document.indexed.v1`. The dotted workflow spellings are pinned by ITs. | `RunService.java:577-587` + `payloadJson` `:631-633`; `ApprovalService.java:529-545`; `DocumentService.java:212-222`; `IngestionService.java:370-380`; `OutboxPublisherBenchmarkIT.java:184`, `DlqRedriveServiceIT.java:58`, `BrokerRestartPublisherCrashIT.java:80` |
| 8 | **Envelope fixture drift:** `envelope-v1.example.json` uses eventType `workflow.run-requested.v1` (hyphen — code emits dots), aggregateType `run` (code: `workflow_run`), payload `{definitionId, version}` (code: `{runId, workflowVersionId}`) — all three diverge from the producer. `envelope-v1.json`'s `examples` array repeats the hyphen spelling. The envelope pattern `^[a-z][a-z0-9._-]{0,120}$` permits both spellings, so `EventContractTest` passes despite the drift. | `contracts/events/json-schema/envelope-v1.example.json`; `contracts/events/json-schema/envelope-v1.json` (examples array) |
| 9 | **Events README drift:** `docs/architecture/events/README.md` — the `### workflow.run-requested.v1` section (:190) instance repeats all three fixture divergences; `### document.ingestion-requested.v1` (:317) shows payload `{}` while the code emits `{documentId, knowledgeBaseId}`; the resumed (:266) / rejected (:291) / indexed (:334) instances match the code; the 3 declared-surface sections (:210, :230, :247) are illustrative (no producer). :182-184 states the per-event JSON Schema formalization is "not yet committed". | `docs/architecture/events/README.md` |
| 10 | **Per-event payload schemas: absent.** `contracts/events/README.md:63` carries the "Pending (not yet created)" section; `contracts/AGENTS.md` promises "JSON Schema of envelope v1 and the payload of every event". | `contracts/events/README.md:63`; `contracts/AGENTS.md` |
| 11 | **AsyncAPI absent:** `contracts/` contains only `events/`, `openapi/`, `workflow-graph/`; the root AGENTS.md layout and `contracts/AGENTS.md` mention `asyncapi/`; plan §17 lists AsyncAPI under P1. | `find contracts -type d`; `contracts/AGENTS.md`; `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §17 |
| 12 | `api-conventions.md` is Sprint-3-scoped and claims "The workflow-definition API is the only /api/v1 surface today" — stale (19 paths); its curl examples cover workflow endpoints only. | `docs/architecture/api-conventions.md` |
| 13 | Records: no devlog section and no CHANGELOG entry for S16-10. Sprint-16 devlog highest-id sibling section = S16-28; devlog-README range already reads "S16-01 … S16-28" (no update needed). CHANGELOG Unreleased subsections: Added (:20, first entry S16-25), Security (:289), Fixed (:299), Changed (:316). | `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`; `CHANGELOG.md`; `docs/devlog/README.md:7` |
| 14 | Free follow-up ids: S16-29, S16-30 unused. Sprint-16 release gate line sits at plan :2712, last task S16-28 at :2707-2710 → follow-ups register between them. | `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` |
| 15 | Environment readiness: tree clean at `7c086f8` (main); the unit-tier contract gates need no Docker (contract generation boots the app without a database); nothing else missing. | `git status --short` (empty) |
| 16 | **Envelope `aggregateType` pattern conflict (D5):** the schema pattern `^[a-z][a-z0-9-]{0,63}$` rejects `workflow_run` (python `re.match` → False), while RunService.java:582 and ApprovalService.java:535 emit `workflow_run` and 10 IT files pin it (OutboxPublisherBenchmarkIT:186,238; OutboxPublisherConcurrencyIT:119,211; DlqRedriveServiceIT:59; BrokerRestartPublisherCrashIT:81; KafkaMessageDelivererIT:68; KafkaTraceContextIT:137; OutboxCommitToPublishLatencyIT:64; OutboxPublisherLifecycleIT:197; ReliabilityScenarioIT:91). The catalog `kafka-topics.md:68-73` declares `workflow_run` (key `runId`) for all six workflow topics. The fixture + the schema's top-level `examples` block (eventType hyphens, aggregateType `run`, payload `{definitionId, version}`) + the README run-requested instance carry the non-producer values. | `contracts/events/json-schema/envelope-v1.json` (pattern + `examples`); `envelope-v1.example.json`; greps above |

## Decomposition — phases and workstreams

Owners: ORCH = orchestrator (this session), SUB = subagent via `delegate_task`. ∥ = may run in
parallel; Gradle-owning workstreams are strictly SEQUENTIAL (concurrent `./gradlew` invocations
corrupt the shared `build/` tree — skill pitfall).

| Phase | WS | Owner | Workstream | Files (ownership) | Deliverable | Verification |
|---|---|---|---|---|---|---|
| P0 | Recon | ORCH | Verify current state; catalogue divergences; find gaps | — (read-only) | fact table above | done 2026-12-17 |
| P1 | Gates | ORCH+user | D1–D4 scope decisions | this file | CONFIRMED decisions | done — clarify form, all 4 answered |
| P2 | WS-A | SUB (Gradle) | OpenAPI alignment (D2): `application/problem+json` + `ProblemDetails` schema on every 4xx/5xx `@ApiResponse` across the controllers; swagger `@RequestBody` override on `WorkflowRunController.create` (ApprovalController precedent); pagination parameter descriptions (page/size bounds, `MAX_PAGE_SIZE`); regenerate `openapi.json` and review the diff | the 7 `*Controller.java` files, `contracts/openapi/openapi.json` | spec matching real endpoint behavior | `generateOpenApiContract` + targeted `OpenApiContractCheckTest`, `OpenApiCompatibilityTest`, `OpenApiContractTest` + `spotlessApply` |
| P3 | WS-B | SUB (Gradle, after WS-A) | Event contracts alignment + per-event schemas (D1) + D5 pattern relaxation: relax the `envelope-v1.json` `aggregateType` pattern to `^[a-z][a-z0-9_-]{0,63}$` (`schemaVersion` unchanged — compatible widening); fix `envelope-v1.example.json` + the schema `examples` block + events-README instances to the producer literals (docs follow code — producers and ITs are truth); create 5 per-event payload JSON Schemas + payload-only example fixtures (design locked by the parent: envelope-level truth stays in the single canonical `envelope-v1.example.json`; per-event examples carry the payload object only); extend `EventContractTest` — every per-event example validates against its payload schema (valid) + mutation probes (each required field removed → invalid; an undeclared field added → invalid), and the canonical fixture's `payload` node cross-validates against the `workflow.run.requested.v1` payload schema; update the "Pending" sections | `contracts/events/**`, `docs/architecture/events/README.md`, `EventContractTest.java` | examples match producers; pattern accepts the catalog vocabulary; 5 payload schemas gated by tests | `EventContractTest` (+ new fixture validations) green; fixture/schema JSON parses |
| P3' | WS-C | SUB (docs only, NO Gradle; ∥ with WS-B) | api-conventions.md alignment (D3): verify auth/idempotency/pagination/error examples against the regenerated spec + code; remove/correct the stale "only /api/v1 surface" claim; error examples show real problem+json bodies | `docs/architecture/api-conventions.md` only | examples match the committed contract | byte-compare quoted blocks vs spec/code; link resolution; `git diff --check` |
| P4 | Gate | ORCH | Full verification | — | green-gate evidence | `./gradlew :apps:agentflow-app:check --rerun-tasks` (no pipe; log file + `EXIT=` line), JUnit XML counts (`tests=N>0`, `skipped=0`, failures/errors=0 per changed class), link resolver over changed docs, `git diff --check`, corruption grep |
| P5 | Records | ORCH | devlog `## S16-10` section + Contents line (inserted directly above the highest-id sibling section, S16-28); CHANGELOG entry (newest-first in the relevant Unreleased subsection, `[detailed]` anchor derived with the slugger recipe and sanity-checked against two shipped sibling anchors); **ADR-034** (`docs/adr/ADR-034-*.md` + `docs/adr/README.md` register row, `Status: Proposed` — surfaced to the user as the explicit review gate in P7, guarded-contract doctrine); **ADR-035** (file landed in the P2 fix-forward — its register row + architecture-index link land here, `Status: Proposed`, same P7 review gate); register follow-ups in the plan file: **S16-29 (P1)** AsyncAPI description, **S16-30 (P2)** per-event payload schemas for the 3 declared-surface events — after S16-28 (:2707-2710), before the sprint gate (:2712) | `docs/devlog/sprint-16-*.md`, `CHANGELOG.md`, `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, `docs/adr/ADR-034-*.md`, `docs/adr/README.md` | records landed | `grep -n '^## S'` placement check; anchor re-derivation; `git diff --check` |
| P6 | Review | SUB (fresh, read-only) | Final review: diff vs plan + invariants; expected changeset = WS-A/B/C file lists (any deviation is itself a finding); re-derive every claim against the tree, not the records | — (no edits, no Gradle, no commits) | verdict + severity-graded findings | structured output schema; parent re-derives citations before applying |
| P7 | Report | ORCH | Final report in Russian | — | status / evidence / acceptance table | — |

Sequencing: P2 → P3 (Gradle serialization); P3' runs ∥ with P3 (disjoint files, never invokes
Gradle). P4 only after all three land. Records (P5) stay orchestrator-owned — children never
touch devlog/CHANGELOG.

## Subagent dispatch contracts (parent owns; each brief is self-contained)

Every brief carries: repo root, task id, this plan's verbatim task text, the relevant VERIFIED
FACTS rows (re-checked at dispatch time, never recalled), the ownership ALLOWLIST and the
do-not-touch list, repo conventions a child cannot infer (lowercase snake_case `@Test` names,
`spotlessApply` after any Java/doc-format change, exit-code discipline: foreground command → log
file → `echo EXIT=$?` → read the log, never a piped exit code), and the report schema: files
changed, tests added with real counts read from JUnit XML, gate results with `actual_exit_code`
integer, `docs_summary_for_changelog`, follow-ups discovered.

- **WS-A brief additions:** the divergence evidence rows 4-6; the ApprovalController override
  precedent (:143-151) as the pattern to mirror; instruction to regenerate via the Gradle task
  and review the spec diff hunk-by-hunk; WARNING that the compatibility classifier may treat the
  requestBody schema type change (string → object) as a notable/breaking delta — report it
  verbatim, never weaken or exclude the gate; do not touch `contracts/events/**` or the events
  docs; devlog/CHANGELOG are forbidden.
- **WS-B brief additions:** the direction rule — **docs/examples follow the code** (producers +
  IT-pinned literals are truth; changing producer eventType literals is OUT of scope, it would be
  a published-contract change); payload allowlists to re-derive from `payloadJson` builders at the
  cited lines (row 7); parent-owned schema naming: `contracts/events/json-schema/<eventType>.payload.json`
  + `<eventType>.payload.example.json` (5 files pairs, eventType spellings exactly as in code —
  dots for the workflow events, hyphen for `document.ingestion-requested.v1`); each payload
  schema: draft 2020-12, `additionalProperties: false`, explicit field allowlist, the payload
  fields only (envelope stays envelope-v1.json's job); the 3 declared-surface events stay
  untouched except that their "schema pending" notes gain the S16-30 follow-up id; **D5 addition:**
  relax the `aggregateType` pattern in `envelope-v1.json` to `^[a-z][a-z0-9_-]{0,63}$`
  (`schemaVersion` stays `1.0.0` — a compatible widening, not a schema-version bump), then bring
  the fixture + the schema `examples` block + the README run-requested instance to producer truth
  (`workflow.run.requested.v1` with dots, aggregateType `workflow_run`, payload `{runId,
  workflowVersionId}`); ADR-034 is parent-owned in P5 — the child must NOT create it; do not touch
  `contracts/openapi/**`, controllers, or `api-conventions.md`; devlog/CHANGELOG forbidden.
- **WS-C brief additions:** the regenerated spec (post-WS-A) is the reference for verification;
  stale-claim row 12; error examples must show real `application/problem+json` bodies consistent
  with `GlobalExceptionHandler`; idempotency example consistent with the S16-24 behavior (malformed
  Idempotency-Key → 400 ProblemDetails); NO Gradle invocation of any kind; do not touch
  `contracts/**` or the events README.

## Verification commands (exact, exit-code discipline)

```bash
# WS-A: regenerate + targeted contract gates (child-run, foreground, log + EXIT echo)
./gradlew :apps:agentflow-app:generateOpenApiContract -Dopenapi.contract.port=<free-port>
./gradlew :apps:agentflow-app:test --tests '*OpenApiContract*' --tests '*OpenApiCompatibility*' --rerun-tasks
./gradlew :apps:agentflow-app:spotlessApply

# WS-B: event contract gate (child-run)
./gradlew :apps:agentflow-app:test --tests '*EventContractTest*' --rerun-tasks

# P4: full gate (orchestrator, once, after all workstreams land — never per child)
./gradlew :apps:agentflow-app:check --rerun-tasks > "$TMPDIR/s16-10-check.log" 2>&1; echo EXIT=$?
# then read JUnit XML per changed test class: apps/agentflow-app/build/test-results/test/TEST-*.xml
# (tests=N>0, skipped=0, failures/errors=0), git diff --check, link resolver, corruption grep.
```

JUnit XML is read per file and per attribute (attribute order is unstable); a green
`BUILD SUCCESSFUL` tail without the XML read proves nothing. `--rerun-tasks` everywhere: a cached
green is a false green.

## Acceptance criteria map

| Criterion (plan text) | Evidence path |
|---|---|
| "пересобрать OpenAPI" | WS-A: regenerated spec, diff reviewed hunk-by-hunk, contract gates green |
| "пересобрать event schemas" | WS-B: envelope fixture + examples array corrected to producer literals; 5 per-event payload schemas + fixtures created and validated by `EventContractTest` |
| "проверить auth/idempotency/pagination/error examples" | WS-A (bearerAuth already present; pagination descriptions added; error responses now problem+json), WS-C (api-conventions.md examples verified/corrected), WS-B (event instances verified against producers) |
| "запустить compatibility check" | P4: full `check --rerun-tasks` (includes `OpenApiContractCheckTest` + `OpenApiCompatibilityTest` + `EventContractTest`), XML counts read |
| Приёмка: "примеры совпадают с фактическим поведением endpoints" | Every example artifact (spec error/requestBody docs, envelope fixture, per-event fixtures, events-README instances, api-conventions curl examples) re-derived against producer code + `GlobalExceptionHandler` + IT-pinned literals; P6 fresh review re-checks the mapping |

## Execution log

- **2026-12-17 P0 (recon):** done — fact table above; divergences catalogued with file:line
  evidence; tree clean at `7c086f8`; no controller changes since the S16-24 regeneration.
- **2026-12-17 P1 (gates):** done — D1 create-5 / D2 fix-spec / D3 update-conventions /
  D4 defer-AsyncAPI, all CONFIRMED via the clarify form in one batch.
- **2026-12-17 P2 (dispatch):** the user ordered execution. WS-A dispatched with a self-contained
  brief: facts rows 1-6 plus fresh dispatch-time evidence (WorkflowDefinitionController carries
  zero `@ApiResponse` while its services throw 404/409/503; the page-size clamp lives in the
  WorkflowRunController steps javadoc and must be code-verified before any description states it;
  the ApprovalController override and the WorkflowRunController 429 annotation as mirror
  patterns). Running.
- **2026-12-17 D5 (second gate):** WS-B prep found the `aggregateType` pattern conflict (fact 16;
  RunService.java:582 + ApprovalService.java:535 + 10 ITs + kafka-topics.md:68-73). The user
  chose the pattern relaxation via the clarify form; ADR-034 confirmed free (highest existing =
  ADR-033); WS-B scope, WS-B brief additions and P5 ownership updated above.
- **2026-12-17 P2 (WS-A verification + fix-forward):** WS-A returned completed (61 error
  responses normalized to problem+json, CreateRunRequest override, pagination descriptions, spec
  regenerated, contract trio 12/0/0/0). The parent verification pass found two gaps and fixed
  both in-tree: (1) internal consistency — 8 UUID-path endpoints lacked the code-reachable 400
  (MethodArgumentTypeMismatch → GlobalExceptionHandler) that their siblings already declared
  (DocumentStatusController precedent wording): added to WorkflowRunController
  getRun/attempts/result/cancel, WorkflowDefinitionController getDefinition/validate/activate,
  DlqInspectionController getById; spec regenerated (port 18091). (2) boundary gate — the
  `@Schema(implementation = ProblemDetails.class)` annotation member is a compile edge to
  `common.error.ProblemDetails`; `workflowdefinition` + `knowledgebase` lacked the `common`
  grant, so `moduleBoundaries` failed (9 violations: 6 WD + 3 KB methods; WS-A's filtered gate
  never ran ArchitectureBoundaryTest — the parent's re-run did) → ADR-035 (Proposed; user
  review gate in P7) + ALLOWED-map grant + module-map outgoing-deps rows. Re-run green:
  spotless 0; XML per class — ArchitectureBoundaryTest 1/0/0/0, StorageBoundaryTest 2/0/0/0,
  contract trio 12/0/0/0, XML newer than the last source edit; `git diff --check` clean;
  corruption grep 0 on the edited files.
- **2026-12-17 P3 (WS-B + WS-C landed, parent-verified):** WS-B completed (1388 s): D5 pattern
  `^[a-z][a-z0-9_-]{0,63}$` applied (schemaVersion untouched), canonical fixture + schema examples
  + both READMEs aligned to producer truth, 5 per-event payload schemas + examples created (10
  files), EventContractTest +4 methods — gate EXIT=0, XML 41/0/0/0 (parent re-read the XML:
  matches; XML newer than the final source edit). Finding folded: `pipelineVersion` is a String
  in the producer (the brief's int hypothesis corrected per the direction rule — code is truth).
  WS-C completed (882 s): api-conventions.md +106/−36 — stale Sprint-3 claims corrected,
  Idempotency-Key subsection added, error examples byte-matched against the ProblemDetails
  rendering, pre-existing `||` table rows normalized (verified pre-existing in HEAD via
  `git show`). Parent verification: changeset = exactly WS-A (7 controllers + spec) + fix-forward
  (boundary test, module-map, ADR-035) + WS-B (5 M + 10 new) + WS-C (1 M) + plan file; HEAD
  unmoved (7c086f8). WS-C finding re-derived against the tree: the spec carries Idempotency-Key
  only on POST /runs + POST /runs/{runId}/approvals/{approvalId}; no upload-finalize endpoint
  exists (0 spec hits; DocumentUploadController has no header param) — invariant-11 names a
  not-yet-existing endpoint; the doc follows the spec (correct judgment); observation recorded
  for P7, no action in scope (AGENTS.md is a protected file).
- **2026-12-17 P4 (full gate):** GREEN — `./gradlew :apps:agentflow-app:check --rerun-tasks`
  BUILD SUCCESSFUL (log s16-10-p4-check.log, 8 tasks executed); JUnit XML aggregate 296 classes /
  2476 tests / 0 failures / 0 errors / 0 skipped (no zero-test class); link resolver 57/0 broken;
  `git diff --check` clean; corruption grep 0; all 12 contract JSON files parse.
- **2026-12-17 P5 (records):** landed — devlog `## S16-10` section (directly above the S16-28
  heading) + Contents line (between the S16-27 and S16-28 lines; a doubled `S16-10 —` prefix from
  the splice script was caught in verification and fixed in the same phase); CHANGELOG entry
  (top of `### Changed` under Unreleased; anchor derived with the slugger, sanity-checked against
  the shipped S16-26/S16-27 anchors, byte-equal to the Contents fragment — 345 chars); ADR-034
  file + register row, ADR-035 register row (both `Proposed`, user review gate in P7);
  S16-29/S16-30 blocks registered in the root plan between S16-28 and the Sprint 16 gate;
  events-README cross-link bullet to ADR-034. Verification: link resolver 468/0 broken over the 7
  P5 docs; `git diff --check` clean (one benign CRLF notice on the regenerated openapi.json);
  EOL i/lf w/lf preserved on all five spliced files; corruption grep 0 on all new content
  (pre-existing prose ellipses classified legitimate).
- **2026-12-17 P6 (review):** fresh read-only reviewer dispatched (deleg_2fb5bd92,
  sa-0-b5b7719e) — brief per the P6 row: changeset conformance vs the ownership lists, claim
  re-derivation (61 problem+json responses, envelope pattern/schemaVersion, producer literals,
  XML aggregates, anchor slugger, records placement, swagger-only src diff), invariant sweep,
  acceptance-criteria walk. Awaiting verdict; parent triages findings before P7.
- **2026-12-17 P6 (verdict + parent triage):** reviewer returned PASS_WITH_FINDINGS (0 blockers,
  2 major, 1 minor, 2 nit). Parent re-derived every finding against the tree before applying:
  F1 CONFIRMED — api-conventions.md:378 404-example title regressed by WS-C ("Not found");
  `GlobalExceptionHandler.java:242` (common/error/) renders
  `HttpStatus.resolve(...).getReasonPhrase()` = "Not Found" → restored. F2 CONFIRMED — test-method
  delta is +4 (HEAD 7 @Test + 1 @ParameterizedTest → now 8 + 4), not +5; devlog + this log
  corrected ("(25 invocations)" stands — reviewer re-counted 5+14+5+1). F3 CONFIRMED — ADR-035
  "five controllers" matches no derivable count (HEAD: 1 controller mentions ProblemDetails;
  now: 7; the granted modules own 4 controllers) → clause reworded to the derivable "three
  controllers outside the granted modules"; "~9 endpoints" verified exact (6+1+1+1 = 9). F4
  accepted as nit — transient working-tree CRLF on the regenerated openapi.json, `.gitattributes`
  normalizes at commit. F5 CONFIRMED — fact 4 cited `workflowexecution/web/GlobalExceptionHandler.java`
  (path never existed per `git log --all`); corrected to `common/error/GlobalExceptionHandler.java:34-46`
  (range holds the classification javadoc). O1 (pre-existing, untouched file): error-taxonomy.md:129
  `"title": "Service unavailable"` vs the actual "Service Unavailable" phrase — out of S16-10
  scope, reported to the user, not fixed in this diff. Changeset conformance: EXACT (33 files,
  zero deviations); swagger-only src diff PROVEN (code bodies identical HEAD vs now); invariant
  sweep clean; anchors byte-equal; XML aggregates re-confirmed 296/2476/0/0/0 + 41/0/0/0 + 12/0/0/0.
- **Next:** P7 final report in Russian (status Done; ADR-034/035 user review gate; the
  invariant-11 upload-finalize + O1 observations).
