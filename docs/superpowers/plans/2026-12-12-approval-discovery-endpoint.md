# Approval Discovery Endpoint Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Expose `GET /api/v1/runs/{runId}/approvals` — a tenant-scoped, paginated read of a run's approval requests — so clients (the S16-03 E2E script, a future approver UI) discover approval ids and their state without database access.

**Architecture:** A run-scoped read inside `workflowexecution`, mirroring the established run-read family (`GET /runs/{runId}`, `/steps`, `/result`, `/attempts`): tenant from the verified SecurityContext, run ownership verified first (cross-tenant = 404, indistinguishable from missing), an explicit tenant-filtered SQL query + count behind a new `ApprovalService.listApprovals`, page envelope identical to `StepPageDto`. The capability gate is one new `AccessMatrix` rule reusing `RUN_EXECUTE` (no new permission). The E2E script's psql discovery then switches to the endpoint, retiring DB access from the script.

**Tech Stack:** Java 25, Spring Boot 4.1.x (BOM), explicit SQL via JdbcTemplate (the module's persistence approach, ADR-009), springdoc-openapi (contract regeneration), Testcontainers `pgvector/pgvector:0.8.6-pg18`, bash (E2E script).

**Spec:** No formal spec document — the requirement is the S16-03 registered follow-up (`docs/devlog/sprint-16-e2e-documentation-release-candidate.md`: "An approval discovery endpoint: D2 chose read-only psql because no API exposes approval ids; a proper GET surface is a follow-up candidate") plus the root `AGENTS.md` invariants (1, 8, 11) and `docs/security/permissions.md`. This plan is the spec.

## Decisions (PROPOSED — confirm at plan review)

- **D1 — Permission: `RUN_EXECUTE`.** The run-read family is gated on `RUN_EXECUTE` with the house note "no new permission is introduced" (AccessMatrix, S16-02 drift fix); the approvals list becomes the fourth run-scoped read. Trade-off: a dedicated-approver persona holding only `run:approve` could not list — no such persona exists in the demo (`tenant-a-admin` holds all eight catalogue roles); the catalogue description gains the approvals read (enum + `permissions.md`). A dedicated read permission, if ever needed, is a later catalogue change, not this PR's.
- **D2 — Ordering: `created_at ASC, id ASC`** — the steps sibling's order (same module, same run sub-resource timeline), not the DLQ list's DESC.
- **D3 — DTO shape.** `ApprovalSummaryDto`: `id`, `stepKey`, `status` (the `ApprovalStatus` enum), `action`, `requester`, `expiry`, `createdAt`, `decisionActor`, `decisionAt`, `decisionComment`. Internal columns (`payload_fingerprint`, `version`, `idempotency_key`, `idempotency_fingerprint`, `created_by`, `tenant_id`) are never DTO fields — the steps-DTO precedent ("internal fields … can never leak", invariant 8). `runId` is the path parameter, not an item field.
- **D4 — 404 vs empty.** Run missing for the tenant → 404 (the run-read family's shape). Run present, zero approvals → 200 with an empty page.
- **D5 — Non-goals.** No tenant-wide approval queue, no `status` filter parameter (run approval lists are small; clients filter), no single-approval GET, no audit on the read (the run-read family is not audited; the DLQ detail view is audited because it exposes failure text — this one exposes only the redacted `action`, masked at write time under invariant 8).
- **D6 — Commits only on explicit user command** (standing convention): task steps end with verification, never with a commit.

## Global Constraints

- Java 25, Spring Boot 4.1.x BOM, springdoc-openapi from the version catalog — no new dependencies, no version overrides.
- Invariant 1: tenant only from the verified SecurityContext (`TenantContextResolver`); resources read by the `(tenantId, resourceId)` pair; cross-tenant indistinguishable from missing (single 403/404 policy).
- Invariant 8: the response carries only the already-redacted `action` summary — never the payload, fingerprints, idempotency internals, or secrets.
- Invariant 11: `/api/v1` prefix, RFC 9457 errors, pagination with max size 100, OpenAPI contract in CI.
- One module: `workflowexecution` owns `approvals`; no new module-to-module edge; no ADR needed (reuses an existing permission and the family pattern).
- Formatting: google-java-format via Spotless — `./gradlew :apps:agentflow-app:spotlessApply` after every Java edit.
- `contracts/openapi/openapi.json` is generated — never hand-edit; regenerate with `./gradlew :apps:agentflow-app:generateOpenApiContract`.
- ITs use Testcontainers `pgvector/pgvector:0.8.6-pg18` (NOT `postgres:18-pgvector` — absent tag); `integrationTest` does not run under `check`.
- Docs, code, comments and commit messages in English.

## Review Focus

1. Another tenant's `runId` in the path → 404, never an empty 200 and never a 403 that distinguishes tenants (Task 1 unit + Task 3 IT).
2. Run exists with zero approvals → 200 empty page, not 404 (Task 1 unit).
3. Malformed pagination (`page < 0`, `size < 1`) → 400; oversized `size` → clamped to 100, never an unbounded query (Task 1 unit + Task 3 IT).
4. Internal columns (`payload_fingerprint`, `idempotency_key`, `version`, `created_by`) never appear in the JSON (Task 2 controller test shape assertions).
5. The controller shipping without the matrix rule → default-deny gap: `SecurityConfiguration` closes unlisted endpoints with `anyRequest().authenticated()`, so any authenticated caller would pass — rule and endpoint land in the same task (Task 2 AccessMatrix test).

---

### Task 1: Read path — repository query, row, DTOs, service method

**Files:**
- Create: `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/persistence/ApprovalSummaryRow.java`
- Create: `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/application/ApprovalSummaryDto.java`
- Create: `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/application/ApprovalPageDto.java`
- Modify: `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/persistence/ApprovalRepository.java`
- Modify: `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/application/ApprovalService.java`
- Test: `apps/agentflow-app/src/test/java/com/example/agentflow/workflowexecution/application/ApprovalServiceTest.java`

**Interfaces:**
- Consumes: the existing `ApprovalService` constructor dependencies (`approvalRepository`, `runRepository` — both `@Autowired(required = false)`), `WorkflowRunRepository.findRun(tenantId, runId) -> Optional<RunView>`, `ApprovalStatus` enum, `ResponseStatusException`.
- Produces (Task 2 consumes these exact names):
  - `ApprovalSummaryRow(UUID id, String stepKey, String status, String action, String requester, OffsetDateTime expiry, OffsetDateTime createdAt, String decisionActor, OffsetDateTime decisionAt, String decisionComment)` — persistence record.
  - `ApprovalRepository.findPage(UUID tenantId, UUID runId, int offset, int limit) -> List<ApprovalSummaryRow>`.
  - `ApprovalRepository.count(UUID tenantId, UUID runId) -> long`.
  - `ApprovalSummaryDto(UUID id, String stepKey, ApprovalStatus status, String action, String requester, OffsetDateTime expiry, OffsetDateTime createdAt, String decisionActor, OffsetDateTime decisionAt, String decisionComment)` — application record.
  - `ApprovalPageDto(List<ApprovalSummaryDto> items, int page, int size, long totalElements, int totalPages, boolean hasNext)` — field names and order mirror `StepPageDto` exactly.
  - `ApprovalService.listApprovals(UUID tenantId, UUID runId, int page, int size) -> ApprovalPageDto`.

- [ ] **Step 1: Write the failing tests** in `ApprovalServiceTest` (follow its existing mock harness — Mockito on the repositories, fixed `Clock` where time is involved):
  - `list_approvals_returns_the_page_in_created_order` — run present, two rows oldest-first → items in that order, DTO fields mapped (status string → enum), envelope `page=0, size=20, totalElements=2, totalPages=1, hasNext=false`.
  - `list_approvals_answers_404_when_the_run_is_not_the_tenants` — `findRun` empty → `ResponseStatusException` 404; the repository list query is never called.
  - `list_approvals_returns_an_empty_page_for_a_run_without_approvals` — zero rows → `items` empty, `totalElements=0, totalPages=0, hasNext=false` (200-shape, D4).
  - `list_approvals_rejects_malformed_pagination` — `page=-1` and `size=0` → 400, no query.
  - `list_approvals_clamps_the_page_size` — `size=500` → repository called with `limit=100`, envelope `size=100`.
  - `list_approvals_computes_the_page_metadata` — `page=1, size=20`, `totalElements=45` → offset 20 passed to the repository, `totalPages=3, hasNext=true`.
  - `list_approvals_answers_503_when_no_database_is_configured` — null repository → 503 (the S01-02 pattern, `requireRepository`).
- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew :apps:agentflow-app:test --tests '*ApprovalServiceTest*'`
Expected: FAIL — `listApprovals` / the DTOs do not exist yet (compilation errors are the expected red for a new surface).
- [ ] **Step 3: Implement the read path**
  - `ApprovalSummaryRow` + `ApprovalSummaryDto` + `ApprovalPageDto` as the exact records above (javadoc per house style: what the record is, why the internal columns are absent — D3).
  - `ApprovalRepository.findPage` / `count`: explicit SQL on `approvals`, tenant-filtered in the query itself (invariant 1): `SELECT id, step_key, status, action, requester, expiry, created_at, decision_actor, decision_at, decision_comment FROM approvals WHERE tenant_id = ? AND run_id = ? ORDER BY created_at ASC, id ASC LIMIT ? OFFSET ?` and `SELECT count(*) FROM approvals WHERE tenant_id = ? AND run_id = ?`. Do NOT reuse the `COLUMNS` constant — it is the decision-row column set and lacks `action`/`requester`/`created_at`.
  - `ApprovalService.listApprovals`: `requireRepository(approvalRepository)` and `requireRepository(runRepository)`; `page < 0 || size < 1` → 400; `size = Math.min(size, MAX_PAGE_SIZE)` with a new `private static final int MAX_PAGE_SIZE = 100` (the `RunService` pattern); ownership check `runRepository.findRun(tenantId, runId)` empty → 404; offset `page * size`; map rows to DTOs (`ApprovalStatus.valueOf`); envelope metadata computed from `totalElements`.
- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew :apps:agentflow-app:test --tests '*ApprovalServiceTest*'`
Expected: PASS (all seven new tests plus the existing suite).
- [ ] **Step 5: Format and run the module suite**

Run: `./gradlew :apps:agentflow-app:spotlessApply && ./gradlew :apps:agentflow-app:test --tests '*workflowexecution*'`
Expected: BUILD SUCCESSFUL, 0 failures.

---

### Task 2: Endpoint, access-matrix rule, permission docs

**Files:**
- Modify: `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/web/ApprovalController.java`
- Modify: `apps/agentflow-app/src/main/java/com/example/agentflow/identity/application/authorization/AccessMatrix.java`
- Modify: `apps/agentflow-app/src/main/java/com/example/agentflow/identity/domain/Permission.java` (RUN_EXECUTE description only)
- Modify: `docs/security/permissions.md` (endpoint table row + RUN_EXECUTE catalogue description)
- Test: `apps/agentflow-app/src/test/java/com/example/agentflow/workflowexecution/web/ApprovalControllerTest.java`
- Test: `apps/agentflow-app/src/test/java/com/example/agentflow/identity/AccessMatrixTest.java`

**Interfaces:**
- Consumes (Task 1): `ApprovalService.listApprovals(UUID, UUID, int, int) -> ApprovalPageDto`, `ApprovalPageDto`, `ApprovalSummaryDto`.
- Produces: `GET /api/v1/runs/{runId}/approvals` — handler `ApprovalController.listApprovals(@PathVariable UUID runId, @RequestParam int page, @RequestParam int size) -> ResponseEntity<ApprovalPageDto>`, springdoc `operationId = "listApprovals"`; matrix rule `EndpointRule("GET", "/api/v1/runs/*/approvals", Permission.RUN_EXECUTE)`.

- [ ] **Step 1: Write the failing tests**
  - `AccessMatrixTest`: the rules contain `("GET", "/api/v1/runs/*/approvals", RUN_EXECUTE)` (follow the test's existing assertion style); `referencedPermissions()` unchanged (RUN_EXECUTE was already referenced).
  - `ApprovalControllerTest` (read the existing harness first and follow it): 200 returns the page envelope; 400 when `page<0`/`size<1`; 404 when the service answers not-found (cross-tenant shape); the tenant passed to the service is the resolved context tenant, never input; **shape assertion (Review Focus 4):** the serialized item JSON contains none of `payloadFingerprint`, `payload_fingerprint`, `idempotencyKey`, `idempotency_key`, `version`, `createdBy`, `created_by`, `tenantId`.
- [ ] **Step 2: Run the tests to verify they fail**

Run: `./gradlew :apps:agentflow-app:test --tests '*ApprovalControllerTest*' --tests '*AccessMatrixTest*'`
Expected: FAIL — the handler and the rule do not exist.
- [ ] **Step 3: Implement**
  - `ApprovalController.listApprovals`: `@GetMapping("/{runId}/approvals")`, tenant from `tenant()` per request, `@Operation(operationId = "listApprovals", ...)` + `@ApiResponse` set (200 page / 400 pagination / 404 run / 503 no database), javadoc in the `getSteps` style — pagination convention, tenant masking, invariant-8 redaction. `page` defaults 0, `size` defaults 20 (the `getSteps` parameter pattern).
  - `AccessMatrix`: the new rule directly after the run-read family rules (`/runs/*`, `/runs/*/steps`, `/runs/*/result`), with a comment naming the follow-up and D1 ("no new permission is introduced — the fourth run-scoped read").
  - `Permission.RUN_EXECUTE` description and `docs/security/permissions.md`: extend the read half to cover the approvals list (e.g. "create runs, read run status/steps/result, list a run's approvals and cancel"); add the table row `GET | /api/v1/runs/*/approvals | run:execute`.
- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew :apps:agentflow-app:test --tests '*ApprovalControllerTest*' --tests '*AccessMatrixTest*'`
Expected: PASS.
- [ ] **Step 5: Format and run the full unit gate**

Run: `./gradlew :apps:agentflow-app:spotlessApply && ./gradlew :apps:agentflow-app:check`
Expected: BUILD SUCCESSFUL (bare exit code 0, no `| tail` pipe — a piped exit code is not the gate's).

---

### Task 3: Integration tests — real PostgreSQL

**Files:**
- Create: `apps/agentflow-app/src/integrationTest/java/com/example/agentflow/workflowexecution/application/ApprovalDiscoveryIT.java`

**Interfaces:**
- Consumes (Tasks 1–2): the full read path and endpoint; `ApprovalLifecycleIT` as the harness template (Testcontainers PostgreSQL `pgvector/pgvector:0.8.6-pg18`, Flyway `classpath:migrations`, the same seed helpers).
- Produces: nothing later tasks consume — this task pins the SQL behaviour the units mock.

- [ ] **Step 1: Write the ITs** (service-level against the real database, following `ApprovalLifecycleIT`'s harness):
  - happy path — seed a run plus three approvals in mixed statuses (PENDING/APPROVED/EXPIRED) → one page, `created_at ASC` order, fields present including the redacted `action`, `expiry` (set and null rows), `requester`, decision metadata on the decided rows.
  - cross-tenant — tenant B calling `listApprovals` with tenant A's run id → 404 (invariant 1); the reverse direction symmetric.
  - pagination against real SQL — `size=500` clamped to 100; `page=1` offset correct; `totalElements`/`totalPages`/`hasNext` consistent with the seeded count.
  - empty run → 200 empty page (D4).
  - the tenant filter is part of the query — a second tenant's approval on the same `run_id` (defensive fixture) never appears.
- [ ] **Step 2: Run the ITs**

Run: `./gradlew :apps:agentflow-app:integrationTest --tests '*ApprovalDiscoveryIT*'`
Expected: PASS. A failure here is an implementation bug in Task 1/2 SQL — fix the implementation, never the assertion, unless the assertion contradicts D2/D4.
- [ ] **Step 3: Format**

Run: `./gradlew :apps:agentflow-app:spotlessApply`
Expected: SPOTLESS_OK (the IT is Java — google-java-format applies).

---

### Task 4: OpenAPI contract, E2E script switch, docs

**Files:**
- Regenerate (tool, never hand-edit): `contracts/openapi/openapi.json`
- Modify: `scripts/e2e-approval.sh`
- Modify: `scripts/README.md` (the `e2e-approval.sh (S16-03)` section)
- Modify: `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`
- Modify: `CHANGELOG.md` (`Unreleased` → `Added`)

**Interfaces:**
- Consumes (Tasks 1–3): the live endpoint.
- Produces: the script and docs consume the endpoint; the devlog marks the registered follow-up closed.

- [ ] **Step 1: Regenerate the OpenAPI contract**

Run: `./gradlew :apps:agentflow-app:generateOpenApiContract`
Verify: `grep -c "runs/{runId}/approvals" contracts/openapi/openapi.json` ≥ 1 and the `ApprovalSummaryDto`/`ApprovalPageDto` schemas appear. The file is tool-generated — any hand-edit is a contract violation.
- [ ] **Step 2: Switch the E2E script from psql to the API**
  - `grep -n "psql\|PG_CONTAINER" scripts/e2e-approval.sh` — inventory every DB read.
  - Replace the approval discovery (approval id of the PENDING row) and the expiry-deadline observation with `GET /runs/{runId}/approvals` using the existing `http()` helper and the admin token; extract via the script's existing python3 JSON handling (never `jq` dependency — follow the script's current tooling).
  - Assert through the API: the PENDING item's `id`, `status=PENDING`, `expiry` non-null (the S16-03 TTL write path, now observable over HTTP), and the item's `action` present.
  - If psql has no remaining use after the switch, drop the `PG_CONTAINER` preflight check and the PG-container health gate too; if unrelated observations remain, keep them — record the decision in the devlog entry.
  - Update the script header comment (prerequisites: the DB container is no longer required for discovery).
- [ ] **Step 3: Verify the script**

Run: `bash -n scripts/e2e-approval.sh && grep -c '\*\*\*' scripts/e2e-approval.sh`
Expected: SYNTAX_OK and corruption count 0 (the token-corruption check the house convention requires).
- [ ] **Step 4: Live verification against the local stack**

Run (the S16-03 prerequisites apply — compose core/messaging/identity/ai-local, ollama model pulled, bootRun with the demo property set): `APP_LOG="$TMPDIR/bootrun-approval-discovery.log" bash scripts/e2e-approval.sh`
Expected: SCRIPT_EXIT=0, every phase PASS — including the new API-based discovery phase.
- [ ] **Step 5: Docs**
  - `scripts/README.md`: the `e2e-approval.sh (S16-03)` section — the psql read-only-observation note becomes API discovery (keep the honest-limits wording; adjust the D2 reference).
  - `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`: a new dated section for this follow-up (what/why/verification, house style) and the Registered-follow-ups bullet "An approval discovery endpoint…" marked fixed, matching the third bullet's `(fixed …)` convention.
  - `CHANGELOG.md` `Unreleased` → `Added`: one terse line per the house shape, linking the devlog section.
  - Metrics/audit: `N/A` with reason — no new metric (HTTP metrics already cover the route; invariant 9 forbids id labels), no audit (D5, the run-read family is not audited).

---

### Task 5: Final gate and review

**Files:** none (verification only).

- [ ] **Step 1: Full gate**

Run: `./gradlew :apps:agentflow-app:check :apps:agentflow-app:integrationTest --rerun-tasks`
Expected: BUILD SUCCESSFUL (bare exit code — no pipe). Sanity-check the XML counts: `grep "^> Task" ` plus the JUnit XML totals (tests/failures/errors/skipped) — 0 failures, 0 errors, and the test count actually grew (an `@ArchTest` without `@AnalyzeClasses` runs 0 tests silently).
- [ ] **Step 2: Static review against the invariants**

Walk the diff against invariants 1–13: tenant source, 404 masking shape, no secrets/internal fields in the response, pagination bound, no new metric labels, no new module edge, contract regenerated not hand-edited, docs current. Fix findings in the owning task's files, re-run the gate.
- [ ] **Step 3: Report**

What changed, what was verified (real commands + results), remaining risks/limitations. No commit/push without an explicit user command (D6).

---

## Subagent dispatch scheme

The tasks are strictly sequential (Task 2 consumes Task 1's records; Task 3 pins Task 1/2 SQL; Task 4 consumes the live endpoint; Task 5 gates everything). Recommended shape:

- **Native (recommended for this plan):** one session implements Tasks 1–5 in order — the feature is small, the interfaces are pinned exactly above, and the session already holds the house-pattern context (ApprovalController/RunService/AccessMatrix facts). Cheapest; the plan carries the design.
- **Subagent-driven (alternative):** Task 1 and Task 2 as two sequential leaves (each gets its Files/Interfaces block verbatim + the Global Constraints); Task 3+4 as one verification/docs leaf after they land; Task 5 native (the gate needs the whole tree and the live stack). A fresh reviewer runs after Task 2 and after Task 4. Use when independent per-task review is wanted despite the small size.

## Execution handoff

Plan saved to `docs/superpowers/plans/2026-12-12-approval-discovery-endpoint.md`. Review the Decisions (D1–D6) first — D1 (RUN_EXECUTE vs RUN_APPROVE) and D5 (non-goals) are the two the user should consciously confirm.