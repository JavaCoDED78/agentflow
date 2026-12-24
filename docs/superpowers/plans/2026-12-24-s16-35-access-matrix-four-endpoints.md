# Plan — S16-35 AccessMatrix coverage: four uncovered endpoints

**Status:** DONE — verified 2026-12-24. Decisions D1=1, D2=1, D3=1 (user-confirmed
2026-12-24). P1–P6 executed by subagents with parent cross-checks; P7 records landed.
Not committed/pushed (standing convention: explicit user command only).
**Task:** S16-35 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2742-2746`)
**Prepared:** 2026-12-24 (skill `agentflow-sprint-execution` +
`references/plan-task-analysis.md` + `references/subagent-workstream-orchestration.md`)
**Branch at execution:** `feat/s16-35-access-matrix-four-endpoints` — create from `main` at
execution time; verify with `git branch --show-current` before the first edit.
**Predecessor:** S16-32 (`docs/superpowers/plans/2026-12-23-s16-32-access-matrix-documents.md`,
merged) — the 20-endpoint inventory and the matcher verdict are inherited, re-derived below.

## Task (verbatim)

> ### S16-35 — AccessMatrix coverage: four uncovered endpoints (P2)
> Контекст: инвентарь S16-32 (20 endpoint'ов, 16 покрыто) доказал, что четыре endpoint'а молча
> падают на `anyRequest().authenticated()` без permission-gate: у них нет правила в AccessMatrix,
> а ближайшие `/*`-правила их не спасают, потому что `*` в `PathPatternRequestMatcher`
> (Spring Security 7.1.3) соответствует ровно одному сегменту (только
> `GET /runs/{id}/attempts` формально «затенён» `GET /runs/*`; у остальных нет wildcard-правила
> на свой метод вообще): `POST /api/v1/runs` (WorkflowRunController),
> `POST /api/v1/workflows/{workflowId}/validate` (WorkflowDefinitionController),
> `GET /api/v1/runs/{runId}/attempts` (WorkflowRunController),
> `POST /api/v1/runs/{runId}/cancel` (WorkflowRunController).
> Действия: решить permission-mapping для каждого (например `RUN_EXECUTE` / `WORKFLOW_WRITE`
> против `WORKFLOW_READ` — policy-решение, не механика), добавить правила в AccessMatrix +
> denial-пины в AccessMatrixTest и SecurityFilterChainTest, добавить completeness-guard
> (статический gate-скрипт или test-time enumeration), чтобы новые endpoint'ы не попадали
> в матрицу молча.
> Результат: AccessMatrix, тесты, docs/security/permissions.md.
> Приёмка: каждый endpoint инвентаря имеет явное правило AccessMatrix или зафиксированное
> исключение; guard падает в CI на unmapped endpoint.

Sprint 16 context: registered by S16-32 (D1=1 verify-and-close, D3=1 guard deferred to this
follow-up). Dependencies: S16-32 (done), S16-09/S16-18 (done). Gate G16 (plan:2748) is
clean-room E2E + evidence; S16-35 contributes the security-inventory evidence only.

## Task nature

A **policy + mechanics** task, not a premise-false verification like S16-32. The four gaps
are proven (S16-32 matcher probe against the pinned jars), the catalogue already contains
every permission the mapping needs (no new permission, no realm change, no ADR — no
AGENTS.md trigger fires: no module edge, no invariant, no contract change), and the
mechanics are small. The genuinely open work is (a) one policy decision — `validate` is a
read-only preview behind a POST, so `WORKFLOW_READ` vs `WORKFLOW_WRITE` is a judgement
call, not a lookup; (b) the completeness-guard design, whose acceptance ("guard fails in
CI") is environment-dependent: the only CI workflow is `.github/workflows/security.yml`
and it runs **no** Gradle task (verified 2026-12-24 — `grep -rn gradlew .github/` hits
only the PR template), so a test-only guard cannot satisfy the acceptance as written.

## Fact base (verified 2026-12-24, read-only; re-derive every citation at execution)

### The four gaps — endpoints and current fallthrough

| Endpoint | Controller anchor | Current state |
|---|---|---|
| `POST /api/v1/runs` | `workflowexecution/web/WorkflowRunController.java:63,179` (`@PostMapping` bare) | No rule; `anyRequest().authenticated()` (`SecurityConfiguration.java:322-329`) |
| `POST /api/v1/workflows/{workflowId}/validate` | `workflowdefinition/web/WorkflowDefinitionController.java:48,240` | No rule (nearest `GET /workflows/*` is GET and single-segment) |
| `GET /api/v1/runs/{runId}/attempts` | `WorkflowRunController.java:335` | No rule (`GET /runs/*` matches one segment only) |
| `POST /api/v1/runs/{runId}/cancel` | `WorkflowRunController.java:549` | No rule |

Inherited from S16-32 (re-derived this session where load-bearing): inventory = 20
endpoints, 16 rules, 1:1 (`docs/devlog/sprint-16-...md:372-413`); matcher verdict —
Spring Security 7.1.3 / Framework 7.0.11, `PathPatternRequestMatcher`, `*` = exactly one
path segment, proven with a scratch probe against Gradle-cache jars.

### The catalogue already says the answer for three of the four

- `Permission.RUN_EXECUTE` (`identity/domain/Permission.java:53-56`): "Create a run, read
  run status/steps/result, list a run's approvals and cancel it" — `POST /runs` (create)
  and `POST /runs/{id}/cancel` (cancel) are named verbatim; `attempts` is the run-read
  family (same shape as `steps`/`result`/`approvals`, all `RUN_EXECUTE` at
  `AccessMatrix.java:87-94`). No new permission for any of the three.
- `WORKFLOW_READ` (`Permission.java:39`) / `WORKFLOW_WRITE` (`:42`) both exist.
  `GraphValidationService` (`workflowdefinition/application/GraphValidationService.java:18-27`)
  is explicitly a **read-only preview**: "never writes anything … No version, audit or
  other side effect is produced at validation time". The controller (`:240-248`) calls it
  directly, no `isWired` guard — a DB-free positive probe must assert `!= 401/403`
  (503 acceptable, mirroring the run-read positive pins), or mock the service.
- Docs mirror already anticipates the mapping: `docs/security/permissions.md:24` and
  `docs/security/authentication-authorization.md:142` describe `RUN_EXECUTE` as "Create a
  run … and cancel it". The endpoint table in `permissions.md:91-108` has 16 rows — it
  must grow by four; `authentication-authorization.md` has no endpoint table (points to
  `permissions.md`, S16-32 verified) and needs no endpoint rows.

### Existing pin patterns the four rules must follow

- `AccessMatrixTest` (13 tests, `src/test/java/com/example/agentflow/identity/AccessMatrixTest.java`)
  — one `@Test` per rule using the private `find(matrix, method, path)` helper
  (`:200-205`); snake_case names; `new AccessMatrix()` direct instantiation.
- `SecurityFilterChainTest` (`src/test/java/com/example/agentflow/security/SecurityFilterChainTest.java`,
  29 tests) — `secured-test` profile, `signWithRoles(...)` JWTs, per-endpoint
  `authorized*` helpers (`:202-341`); denial = 403, positive = `!= 401/403` (503 from the
  DB-free skeleton is acceptable) or stubbed 200/201 with a `@Primary` mock bean.
  **No mock exists for `GraphValidationService`** and none is needed for the run endpoints
  (run-read positives rely on the skeleton 503). WS-B must re-derive the positive shape
  for `POST /runs` / `cancel` / `attempts` / `validate` against the live skeleton before
  writing the pins — a 503-vs-200 assertion copied from the wrong sibling is a false pin.
- Chain wiring: `SecurityConfiguration.java:322-325` iterates `accessMatrix.rules()` in
  declaration order, first match wins. New rules go **after** the existing run/workflow
  rules; ordering vs the `GET /runs/*` rule does not matter for `attempts` (single-segment
  `*` never matches two segments), but the brief must state the insertion point explicitly.

### E2E / demo-user impact (checked — no regression expected)

- `docs/demo/test-accounts.md:18-21` + `scripts/create-test-users.py:11-14`:
  `tenant-a-admin` and `tenant-b-admin` hold all eight roles; `tenant-a-member` holds
  `workflow:read`, `document:read`, `run:execute`; `tenant-b-member` holds
  `workflow:read`, `document:read` only.
- `scripts/e2e-happy-path.sh:411`, `scripts/e2e-recovery.sh:845` start runs as
  `TOKEN_MEMBER` (tenant-a-member, has `run:execute`); recovery `attempts` reads
  (`e2e-recovery.sh:685`) also as `TOKEN_MEMBER`. Gating `POST /runs` and `attempts`
  with `RUN_EXECUTE` keeps every scripted positive green. `validate` is used by no E2E
  script (grep 2026-12-24: only comments). Tenant-isolation probes that expect the
  `403|404` set from `tenant-b-member` stay valid (gate fires before the tenant mask —
  the S16-02 lesson, devlog S16-05).
- **Verification constraint (not a blocker):** a live E2E re-run is not required for
  acceptance (the guard + unit/chain pins are the evidence bar), but WS-D (review) must
  confirm the token-role audit above, and any WS-B pin that changes a positive shape
  must be re-checked against the skeleton boot, not assumed.

## Gaps blocking execution as written

| # | Kind | Gap |
|---|---|---|
| G1 | **Decision gate D1** | `validate` permission: `WORKFLOW_READ` (read-only preview semantics) vs `WORKFLOW_WRITE` (POST authoring surface, sibling of `POST /versions`). Catalogue descriptions fit both; no precedent pins it. Blocks rule authoring only. |
| G2 | **Decision gate D2** | Guard mechanism: static `scripts/check-access-matrix.sh` wired into `security.yml` vs test-time enumeration (e.g. `RequestMappingHandlerMapping` in a `secured-test` context) vs both. A test-only guard cannot fail CI — `security.yml` runs no Gradle. Blocks guard authoring only. |
| G3 | **Decision gate D3** | Guard scope: exactly the 20 inventoried endpoints (guard asserts every controller mapping has a rule, exceptions enumerated explicitly) vs also asserting rule→endpoint direction (no stale rules). Recommend D3=1 (both directions, empty exception list). |
| G4 | Verification constraint | Positive-pin shapes for the four endpoints on the DB-free skeleton (503 vs stubbed 200) must be re-derived per endpoint, not copied. Recorded in WS-B brief; not a blocker. |
| G5 | Verification constraint | `permissions.md` table + any `RUN_EXECUTE`/`WORKFLOW_*` description drift must be byte-checked against `Permission.java` before editing (skill pitfall: never cite enum names from memory). Not a blocker. |

**No hard blockers.** Every gate is a policy/design choice with a recorded recommendation
and a pre-written verdict tree (§4); implementation can start once D1–D3 are answered.

## Decisions — CONFIRMED 2026-12-24 (user answer: 1, 1, 1)

### D1 — `validate` permission (recommended: 1)

1. **`WORKFLOW_READ` — read-only preview.** The service writes nothing (verified
   `GraphValidationService.java:18-27`); the least-privilege rule is "read for a read,
   write for a write" (AccessMatrix javadoc). Consequence: a `workflow:read`-only token
   (e.g. `tenant-b-member`) can preview-validate a definition it may read — consistent
   with `GET /workflows/{id}`. ← CHOSEN (D1=1)
2. **`WORKFLOW_WRITE` — authoring surface.** POST verb + sibling of the write-only
   `POST /versions` rule (`AccessMatrix.java:76-77`); a read-only token should not
   author graphs. Consequence: `tenant-b-member` gets 403 on validate; the E2E scripts
   are unaffected (admin/member only). Acceptable, stricter.
3. **New permission** (e.g. `workflow:validate`). Rejected by default: catalogue growth
   touches realm + mapper + demo docs for a preview; needs an ADR-adjacent rationale.
   Only if the user wants a distinct validate capability.

### D2 — Completeness guard (recommended: 1)

1. **Static gate script `scripts/check-access-matrix.sh` + CI job.** Parses class-level
   `@RequestMapping` + method-level `@*Mapping` in `src/main/java` (the S16-32 inventory
   method), parses `AccessMatrix` `EndpointRule` literals, asserts every mapping has a
   rule (with an explicit, empty-by-default exception allowlist carrying rationale) and
   every rule matches a mapping. `--self-test` plants an unmapped endpoint and an
   empty-scope probe (S16-34 pattern) and proves the gate fails. Wired as a new job in
   `.github/workflows/security.yml` next to `dev-bypass-gate`. Consequence: fails in CI
   as the acceptance requires; parser must handle bare `@PostMapping`, multi-line
   annotations and `{workflowId}` vs `*` pattern normalization. ← CHOSEN (D2=1)
2. **Test-time enumeration only** (unit test scanning controller annotations via
   reflection, or `RequestMappingHandlerMapping` in `secured-test`). More accurate
   (real Spring mapping), but no Gradle job exists in CI, so the acceptance clause
   "guard fails in CI" is unmet unless a Gradle CI job is added (out of scope — separate
   task). Acceptable only with that limitation recorded honestly.
3. **Both** (script for CI + reflection test for the unit tier). Strongest; costs a
   second implementation. Acceptable if D1/D3 leave budget; the script remains the CI
   gate.

### D3 — Guard scope (recommended: 1)

1. **Both directions, zero exceptions.** Mapping→rule and rule→mapping; the exception
   allowlist starts empty and any future entry needs a rationale comment. ← CHOSEN (D3=1)
2. **Mapping→rule only** (stale rules allowed). Simpler; a dead rule can linger silently.
3. **20-endpoint pin only** (hardcoded inventory list in the guard). Cheapest; rots the
   first time a 21st endpoint lands — the exact failure the guard exists to prevent.

## Decomposition

Phases follow `references/subagent-workstream-orchestration.md`: one Gradle-owning child
at a time (shared `build/`), docs-only children may run parallel only if they never
invoke Gradle, the parent owns live-stack/E2E and the final gate, no subagent commits.
Dispatch only after D1–D3 are CONFIRMED and recorded in this file.

| Phase | Owner | ∥ / seq | Deliverable + acceptance |
|---|---|---|---|
| P0 — Recon refresh | Orchestrator | seq | Re-derive §2 citations (grep `-n` on disk); confirm D1–D3 verdicts recorded; branch created, `git branch --show-current` verified. No edits. |
| P1 — Rules + pins (WS-A) | Subagent (Gradle-owning) | seq | `AccessMatrix.java`: four `EndpointRule`s with house-style comments (insertion point after run/workflow rules); `AccessMatrixTest`: one pin per rule + a count assertion (20 rules). Targeted run `--rerun-tasks --tests '*AccessMatrixTest*'` exit 0, XML `tests=N>0` read from disk. Allowlist: `AccessMatrix.java`, `AccessMatrixTest.java` only. |
| P2 — Filter-chain pins (WS-B) | Subagent (Gradle-owning) | seq, after P1 | `SecurityFilterChainTest`: `authorized*` helpers + denial (403) and positive (`!= 401/403`, or stubbed) tests for all four endpoints, re-deriving each positive shape on the skeleton first (G4). Targeted run `--rerun-tasks --tests '*SecurityFilterChainTest*'` exit 0; XML counts per class. Allowlist: `SecurityFilterChainTest.java` only (plus `TestKeycloak` mock bean only if the validate positive proves to need it — report, don't silently add). |
| P3 — Guard (WS-C) | Subagent (no Gradle) | ∥ with P2 if it never touches Java; seq otherwise | Per D2 verdict: `scripts/check-access-matrix.sh` (exec bit, LF, `bash -n`, `--self-test` with planted unmapped endpoint + empty-scope probe, real-tree run exit 0) and/or the reflection enumeration test. CI wiring in `.github/workflows/security.yml` (actionlint clean — native binary, explicit tag). Allowlist: the script, `security.yml`, (D2=3) the enumeration test file. |
| P4 — Docs (WS-D) | Subagent (docs-only) | ∥ with P3 (never Gradle) | `docs/security/permissions.md`: four new rows in the endpoint table (16→20), byte-checked against `Permission.java`; a short S16-35 note in the follow-up paragraph style of the S16-02/S16-03 notes. `authentication-authorization.md`: no endpoint table — touch only if a catalogue description byte-check fails. No devlog/CHANGELOG (orchestrator-owned). |
| P5 — Verification (orchestrator) | Orchestrator | seq | Full gate once: `./gradlew :apps:agentflow-app:check --rerun-tasks` exit 0 (not piped); per-class JUnit XML counts for `AccessMatrixTest` / `SecurityFilterChainTest` re-read from disk; guard script + `--self-test` re-run by the parent; `git diff --check`; corruption grep on added lines; token-role audit re-confirmed (G4/G5). |
| P6 — Fresh review (WS-E) | Subagent (read-only) | seq | Fresh reviewer, no shared context: diff vs plan, invariants checklist (tenant from SecurityContext untouched, no new permission, first-match ordering, no `**` wildcard abuse), guard negative proof re-run, record-placement check. Parent applies fix-forwards, re-runs the fast gate. |
| P7 — Records (orchestrator) | Orchestrator | seq | Devlog section in `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` (newest-first, above the newest-merge sibling — re-derive position empirically, Contents line anchored to the adjacent task entry, byte-for-byte sibling line), `CHANGELOG.md` one-line `Unreleased` entry at top with `[detailed]` anchor derived from the heading slugger and sanity-checked against two shipped sprint-16 anchors, plan status flip to DONE + execution log. Stop: no commit/push/merge without an explicit user command. |

**Contract the parent owns:** the four rule literals (method + `pathPattern` + permission)
are fixed in the P0 dispatch context once D1 is confirmed — `POST /api/v1/runs →
RUN_EXECUTE`, `GET /api/v1/runs/*/attempts → RUN_EXECUTE`, `POST /api/v1/runs/*/cancel →
RUN_EXECUTE`, `POST /api/v1/workflows/*/validate → D1 verdict`. Children do not
renegotiate the mapping; a child that re-derives a different permission reports it with
disk evidence instead of silently substituting.

## Acceptance-criterion → evidence mapping

| Приёмка clause | Proof |
|---|---|
| Every inventory endpoint has an explicit rule or a recorded exception | Guard (P3) real-tree run exit 0 with both-direction assertion + empty exception list; `AccessMatrixTest` count pin = 20 rules |
| Denial pins for the four endpoints | `SecurityFilterChainTest` 403 tests (wrong-permission tokens) + `AccessMatrixTest` permission pins, fresh `--rerun-tasks` XML counts |
| Guard fails in CI on an unmapped endpoint | `--self-test` planted unmapped endpoint detected (exit 1 inside self-test harness) + CI job in `security.yml` (D2=1/3); D2=2 limitation recorded honestly if chosen |
| Docs describe one reality | `permissions.md` table = 20 rows byte-matched to `AccessMatrix.java`; link resolver + `git diff --check` clean |
| No regression for scripted journeys | Token-role audit (G4) + P5 full `check`; live E2E re-run is a recorded constraint, not acceptance (no hard blocker) |

## Risks / ADR

- **No ADR owed.** No new permission, module edge, invariant, persistence or contract
  change; the mapping reuses the closed catalogue (precedent: every S16-02/S16-03 drift
  fix). If D1=3 (new permission) is chosen, an ADR + realm/mapper/demo-doc sweep become
  a separate, larger task — do not absorb it here.
- **Security:** gating `POST /runs` with `RUN_EXECUTE` is a tightening (any authenticated
  token → permission holder). Tenant masking is unchanged (gate fires first, then the
  application-layer 404 mask — invariant 1 untouched). No `**` patterns: `*` stays
  single-segment, matching the S16-32 verdict.
- **Guard parser fragility (D2=1):** bare `@PostMapping`, `consumes =` attributes,
  multi-line annotations, and `{id}` → `*` normalization are the known traps; the
  `--self-test` plantings must cover bare and valued forms, and the parent re-runs the
  guard on the final tree before P7.
- **First-match ordering:** `SecurityConfiguration.java:322` is first-match; inserting
  the `attempts` rule anywhere is safe (single-segment `*` never shadows it), but the
  brief pins the insertion point so the diff stays reviewable.
- **Scope discipline:** one PR = one problem. Findings beyond the four endpoints (e.g. a
  fifth gap the guard surfaces) become registered follow-ups, not silent scope growth.

## Execution log

- 2026-12-24 — Analysis only. Fact base re-derived against the tree (AccessMatrix,
  Permission, SecurityConfiguration, both test classes, controllers, permissions.md,
  S16-32 devlog section, CI workflow inventory, E2E token-role audit). Gates D1–D3
  PENDING. Implementation NOT started; no subagent dispatched. Next: user answers
  D1–D3 (numbered options above), then P0 recon refresh and dispatch.
- 2026-12-24 — Gates answered by the user: **D1=1, D2=1, D3=1** (all recommendations).
  Status flipped to CONFIRMED; `← CHOSEN` markers set on the three chosen options.
  Next: P0 recon refresh (re-derive §2 citations, branch), then dispatch P1 (WS-A).
- 2026-12-24 — P0 done: branch `feat/s16-35-access-matrix-four-endpoints` created and
  verified (`git branch --show-current`); fact base re-derived (16 rules at
  `AccessMatrix.java:70-116`, 13 `@Test` in `AccessMatrixTest`, `dev-bypass-gate` job at
  `security.yml:744`). P1 dispatched: batch `deleg_e3f6f459`, child `sa-0-297923b3`
  (WS-A: four rules + pins, allowlist `AccessMatrix.java` + `AccessMatrixTest.java`).
  Next: P1 report → cross-check tree → P2 (WS-B, sequential, Gradle-owning).
- 2026-12-24 — P1 DONE and cross-checked by the parent: diff additions-only (22 lines
  `AccessMatrix.java`, 59 lines `AccessMatrixTest.java`), 20 `EndpointRule`s, JUnit XML
  `tests=18, failures=0, errors=0, skipped=0`. P2 dispatched: batch `deleg_5379cd5a`,
  child `sa-0-1dd7346a` (WS-B: denial/positive pins in `SecurityFilterChainTest`,
  allowlist that file only). Next: P2 report → cross-check → P3 (WS-C guard) and P4
  (WS-D docs) in parallel (WS-C/WS-D never invoke Gradle).
- 2026-12-24 — P2 DONE and cross-checked: diff additions-only (176 lines
  `SecurityFilterChainTest.java`), JUnit XML `tests=37, failures=0, errors=0,
  skipped=0`; positive shape re-derived (all four downstream answers are 503 on the
  DB-free skeleton, no mock added). P3+P4 dispatched in parallel: batch `deleg_62db2e6f`,
  WS-C `sa-0-b3bc5231` (guard script + CI job), WS-D `sa-1-9088ec8d` (`permissions.md`
  16→20 rows). Next: reports → cross-check → P5 full gate.
- 2026-12-24 — P3+P4 DONE and cross-checked by the parent: guard real-tree exit 0
  (`OK: 20 controller mappings, 20 AccessMatrix rules`), `--self-test` exit 0 (three
  plants detected), `permissions.md` endpoint table has exactly 20 data rows,
  `access-matrix-gate` job at `security.yml:772`. P5 DONE: `./gradlew
  :apps:agentflow-app:check --rerun-tasks` exit 0, XML `AccessMatrixTest` 18/0/0/0,
  `SecurityFilterChainTest` 37/0/0/0, `git diff --check` clean, script LF + exec bit.
  P6 dispatched: batch `deleg_e8a54c67`, child `sa-0-17f452ec` (fresh read-only
  review). Next: review verdict → P7 records (devlog + CHANGELOG + plan DONE).
- 2026-12-24 — P6 DONE: fresh review verdict PASS (batch `deleg_e8a54c67`), no
  blockers; guard re-run by the reviewer exit 0 both modes. P7 DONE: devlog section
  `## S16-35 — AccessMatrix coverage: the four uncovered endpoints` inserted before
  S16-34 (newest-first, Contents line anchored to the adjacent S16-34 line),
  CHANGELOG `Unreleased` one-line entry at top with the matching anchor slug,
  plan status flipped to DONE. Tree: 7 tracked files modified, 2 new files
  (`scripts/check-access-matrix.sh`, this plan), additions-only, `git diff --check`
  clean. **Stop:** no commit/push/merge without an explicit user command.
