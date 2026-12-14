# S16-05 — Tenant isolation E2E: analysis, decomposition and execution plan

**Task:** S16-05 · Perform tenant isolation E2E (P0) · `AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2592`
**Date:** 2026-12-14 · **Branch base:** `main` @ `926c56d` (clean tree)
**Status:** proposed — analysis + decomposition; §5 decisions await confirmation (gate before dispatch)
**Skills applied:** `agentflow-sprint-execution` (plan-task-analysis, subagent-workstream-orchestration, e2e-live-runs), `superpowers:writing-plans`

---

## 1. Task definition (verbatim)

> ### S16-05 — выполнить tenant isolation E2E (P0)
> Действия: создать два tenant; создать documents/definitions/runs; попытаться прочитать чужие IDs, results, citations и approvals.
> Результат: cross-tenant E2E test.
> Приёмка: нет утечки через API, nested resources и RAG retrieval.

Translation of the acceptance line: "no leak via API, nested resources and RAG retrieval".

## 2. Goal / approach

**Goal:** a dedicated, self-contained E2E script (`scripts/e2e-tenant-isolation.sh`) that builds the full journey in BOTH seeded tenants and proves, over real HTTP against the local stack, that no Tenant-A resource is observable from Tenant B (and vice versa) — through every API surface named in the task (ids, results, citations, approvals), through nested run sub-resources, and through RAG retrieval — with every denial indistinguishable from a missing-id request.

**Approach:** mirror the sibling E2E precedent (`e2e-happy-path.sh`, `e2e-approval.sh`, `e2e-recovery.sh`): same helper conventions, phase structure, unique per-run suffixes, polling budgets, colored summary and exit code. No production code changes are foreseen — every probe surface already implements masked-404/403 single-policy semantics (evidence in §3); if the live run exposes a gap, it becomes a fix-forward workstream (WS-F, §6.5) with TDD, per the S16-02/S16-03 precedent.

**Deliverable tier:** bash E2E script + docs (README section, devlog, CHANGELOG) + live green run recorded in the devlog. Not a production claim; a single-host local-stack gate (precedent: devlog "Honest limits").

## 3. What exists (verified with fresh reads, 2026-12-14)

| Asset | State | Evidence |
|---|---|---|
| Two tenants | Seeded, idempotent: tenant A `11111111-1111-4111-8111-111111111111`, tenant B `22222222-2222-4222-8222-222222222222` (`tenants`-table rows via read-only psql; local bootstrap only, never a Flyway seed) | `scripts/create-test-users.py:19-20,146-171`; `docs/demo/test-accounts.md:59-61` |
| Five accounts | `tenant-a-admin` (8 roles), `tenant-a-member` (`workflow:read,document:read,run:execute`), `tenant-b-member` (`workflow:read,document:read`), `tenant-b-admin` (8 roles — "mirrors the Tenant-A demo inside Tenant B"), `no-tenant-member` (`workflow:read`) | `scripts/create-test-users.py:42-48`; `docs/demo/test-accounts.md:16-22` |
| E2E precedents | `scripts/e2e-happy-path.sh` (635 lines; phase6-isolation: b-member run-read/steps-read/document-read vs unknown-id + no-tenant 401), `scripts/e2e-approval.sh` (1071 lines; phase7-isolation: approval-decide/run-read/steps-read/document-read), `scripts/e2e-recovery.sh` (564 lines) | `wc -l`; phase grep |
| Partial isolation probes | One-directional (B→A), shape-only: cross-tenant denial == unknown-id denial under the single 403/404 policy | happy-path:536-618; approval:1019-1051 |
| Gate ordering | The route-permission matrix gate fires BEFORE the tenant mask: a caller without the route permission gets `403 authorization`, a caller holding it gets the masked `404 not-found`; bodies are identical for foreign and unknown ids either way | `AccessMatrix.java:83-94` comments; devlog S16-02 round-2 lesson (devlog:240) |
| Masked-404 surfaces (run family) | `GET /runs/{id}`, `/steps`, `/result`, `/attempts`: "a run id of another tenant is indistinguishable from a missing run, so it is a 404"; attempts "never an empty list"; result "never a result" | `RunService.java:203-204,233-235,270-271,309,336-337,363` |
| Masked-404 surfaces (definitions) | `GET /workflows/{id}`: cross-tenant id → 404; list is tenant-filtered in SQL ("another tenant's definitions never appear") | `WorkflowDefinitionService.java:24,101,137-139` |
| Masked-404 surfaces (approvals) | Decision + listing: lookups scoped `(tenant_id, run_id, id)`; "another tenant's run is indistinguishable from a missing one and renders 404 before any approval row is read" | `ApprovalService.java:52-59,438-440` |
| Masked-404 surfaces (documents/KB) | Document read/upload/status: uniform 404 for unknown or cross-tenant `knowledgeBaseId` | knowledgebase `AGENTS.md`; `DocumentServiceIT`/`DocumentStatusServiceIT` cross-tenant tests |
| RAG retrieval contract | Only path to retrieval is a `RETRIEVE_CONTEXT` step (no HTTP search endpoint). Node config: `{query, top_k, knowledgeBaseId}` (required, valid UUID). `knowledgeBaseId` is UNTRUSTED config data; `RetrievalService` is scoped `(tenantId, knowledgeBaseId)`; a foreign or non-existent KB yields "an *empty* grounded result (`grounded=false`, no citations), indistinguishable from a non-existent knowledge base" | `RetrievalContextStepHandler.java:18-25,88-104`; `docs/workflows/dsl-v1.md:49`; happy-path graph:363-371 |
| Graph validation | Structural only (closed node-type set, edges, ids) — it does NOT resolve `knowledgeBaseId` against KB ownership, so a foreign KB id passes validation and isolation is enforced at step execution | `GraphValidationService.java:24-62` (full read) |
| Cross-tenant retrieval ITs | `RetrievalServiceIT`: `retrieval_never_returns_another_tenants_chunks`, `a_cross_tenant_knowledge_base_yields_an_empty_result`, `hybrid_search_never_returns_another_tenants_chunks` (IT tier exists; E2E tier does not) | grep, integrationTest tree |
| Demo dataset | 3 synthetic PDFs + generator; `expected-results.md:13`: "the happy-path, approval and tenant-isolation E2E runs (S16-02, S16-03, S16-05) consume this dataset"; q1 facts (Q1 2026 revenue $1.2M; 4,200 questions; 1,280 customers) enable content-level no-leak assertions | `docs/demo/documents/`; `expected-results.md` |
| Worker tenant config | `agentflow.worker.tenants` is a comma-separated UUID list, default empty; the poll loop serves exactly those tenants. Happy-path boot recipe lists tenant A only — S16-05 must list BOTH | `WorkerProps.java:265-272`; happy-path header:40-58 |
| Boot recipe precedent | `scripts/README.md` §`e2e-happy-path.sh (S16-02)` documents the full local boot (profiles core+identity+messaging, worker loops, storage, Kafka producer, Ollama embeddings) | README:1598+ |
| Docs scaffolding | `scripts/README.md` has sections for S16-02/03/04 scripts (README:1598,1647,1711) — no S16-05 section; devlog sprint-16 file has sections S16-20/04/03/02/01 — no S16-05 section | grep headers |
| Honest-limits precedent | "the isolation phase asserts the denial SHAPE (known-vs-unknown ids indistinguishable), not the full ACL matrix — the security suites own that" | devlog:164 |

## 4. Gaps — what is missing to execute the task as written

1. **No dedicated deliverable.** `scripts/e2e-tenant-isolation.sh` does not exist. The task result is "cross-tenant E2E test" and the demo docs already name a "tenant-isolation E2E run (S16-05)" as a dataset consumer. Existing phase6/phase7 probes are embedded in other journeys and partial.
2. **No Tenant-B journey.** Tenant B is only used as a probing identity today. The task says "create documents/definitions/runs" (both tenants): B needs a KB + INDEXED document + definition + completed run to serve as (a) positive controls (B CAN read its own resources — proves masking is not blanket denial) and (b) real A→B probe targets.
3. **Probe-surface gaps vs the task wording ("IDs, results, citations, approvals") and acceptance ("API, nested resources, RAG retrieval"):**
   - `GET /runs/{id}/result` cross-tenant — probed nowhere.
   - `GET /runs/{id}/approvals` cross-tenant (the S16-03 discovery endpoint) — probed nowhere (only the decision POST is).
   - `GET /runs/{id}/attempts` cross-tenant — probed nowhere.
   - `GET /workflows/{id}` cross-tenant and the workflows LIST (tenant-filtered SQL) — probed nowhere.
   - Citation-level isolation via RAG retrieval (foreign-KB `RETRIEVE_CONTEXT`) — E2E tier absent (IT tier exists).
   - Nested/write surfaces: upload into a foreign KB, start a run against a foreign workflow, decide a foreign approval — absent or one-way.
   - Direction: all existing probes are B→A; A→B (a-member/a-admin reading B resources) is absent.
   - Caller classes: `tenant-b-admin` (holds every route permission → the STRICT masked-404 path where the gate passes and the tenant mask fires) is never used in probes; only b-member's 403/404 shapes are exercised.
4. **Worker prerequisite.** The boot must list both tenant UUIDs in `agentflow.worker.tenants`, otherwise Tenant-B runs never complete (positive controls and A→B targets would not exist). Prerequisite trio rule applies: script header + preflight + README section.
5. **Preflight token set.** Happy-path fetches 4 tokens; S16-05 needs all five identities (adds `tenant-b-admin`).
6. **Docs.** `scripts/README.md` section, devlog sprint-16 section (newest-first above S16-20), CHANGELOG `Unreleased` entry (terse shape), demo-docs cross-check.

**No production-code gap is foreseen.** Every named surface already implements the single 403/404 policy at the application layer (evidence §3). The E2E's job is to prove it end-to-end and keep it proven.

## 5. Decisions — CONFIRMED (user answers, 2026-12-14)

**D1. Deliverable shape. → CONFIRMED: (a)** dedicated `scripts/e2e-tenant-isolation.sh` + README/devlog/CHANGELOG sections (sibling precedent S16-02/03/04; demo docs already name S16-05 as an E2E run).

**D2. Probe matrix scope. → CONFIRMED: (a)** full bidirectional matrix — A→B and B→A; reads: documents, definitions (get + list), runs (get/steps/result/approvals/attempts); writes: upload into foreign KB, start run against foreign workflow, decide foreign approval; both caller classes per direction (member → single-policy 403/404 shape; admin → strict masked 404); plus the no-tenant 401 control. Every probe paired with the unknown-id request under the same token.

**D3. RAG retrieval probe. → CONFIRMED: (a)** E2E probe — Tenant B's workflow carries TWO `RETRIEVE_CONTEXT` nodes: `retrieve-own` (B's KB, q2-flavored query → positive control: `grounded=true`, citations non-empty) and `retrieve-foreign` (configured with tenant A's KB id, q1-flavored query → `grounded=false`, citations empty, none of A's q1 facts — "4,200", "$1.2M", "1,280" — anywhere in the run output/result). One run, both assertions. No production-code change required (validation is structural; isolation is enforced at step execution).

**D4. Approval-probe depth. → CONFIRMED: (a)** compact self-contained gated journey — Tenant A creates a gated definition (proven `RETRIEVE_CONTEXT → HUMAN_APPROVAL → TOOL_CALL → FINALIZE` shape), a run pauses in `WAITING_FOR_APPROVAL`; B probes `GET /runs/{id}/approvals` and the decision POST against REAL approval rows (b-admin strict 404, b-member 403); A's admin approves at the end → clean terminal state, no residue.

**Recorded assumption (confirmed by absence of objection):** demo-document assignment A←`example-analytics-q1-2026-financial-summary.pdf`, B←`example-analytics-q2-2026-financial-summary.pdf` — different content per tenant sharpens the no-leak assertions (q1 facts must never surface in B's runs; q2 facts must never surface in A's). `expected-results.md` already names S16-05 as a dataset consumer.

## 6. Decomposition — phases, owners, subagents

Per `subagent-workstream-orchestration`: split by artifact type; each workstream ends in something independently verifiable; the parent owns the live stack and fix-forward; children never commit; contracts between workstreams are defined by the parent in the dispatch context.

| Phase | Workstream | Owner | Parallelism | Deliverable | Acceptance |
|---|---|---|---|---|---|
| P0 | Evidence gate (this document §3) | orchestrator | — | VERIFIED FACTS with file:line | every acceptance-critical claim re-read fresh, none from compacted context |
| P1 | WS-A — script authoring | **subagent A** (no live stack, no Gradle) | ∥ P2-prep | `scripts/e2e-tenant-isolation.sh` | `bash -n` clean; corruption grep clean; header prerequisite trio; phases 0-6; unique suffixes |
| P2-prep | stack bring-up (compose core+identity+messaging, `flywayMigrate`, `create-test-users.py`, Ollama model check) | orchestrator | ∥ P1 | healthy stack, seeded tenants+users | containers healthy; seed idempotent; model present |
| P2 | live green run + fix-forward loop | **orchestrator** (live phases stay with the parent) | sequential after P1 | `SCRIPT_EXIT=0`, all phases PASS | full script re-run after EVERY fix-forward patch before any number is recorded |
| P3 | WS-B — documentation | **subagent B** | after P2 | README section + devlog section + CHANGELOG entry + demo cross-check | house style; terse CHANGELOG shape; devlog newest-first; anchors resolve |
| P4 | WS-C — fresh review | **subagent C** (fresh context) | after P3 | review report | diff reviewed against this plan + invariant checklist; findings triaged |
| P5 | final gates + report | orchestrator | after P4 | acceptance table + Russian report | §7 gates green; NO commit/push/merge without an explicit user command |

**WS-F (contingency, not planned in detail):** if P2 exposes a production gap (a leak, a 500, a wrong shape), it becomes a TDD fix workstream (unit + IT first, then the fix), followed by a full P2 re-run — the S16-02 round-2 / S16-03 precedent. Scope discipline: anything touching contracts, new permissions or ADR-worthy trade-offs pauses and reports to the user first.

### 6.1 WS-A brief skeleton (self-contained dispatch context)

The dispatch context must carry everything (the child knows nothing of this conversation):

- Repo root `D:\Project\AI\AGENTFLOW`; task id S16-05; task text verbatim (§1); decisions D1-D4 as CONFIRMED.
- Precedent files to mirror: `scripts/e2e-happy-path.sh` (helper set: `http`, `jget`, `phase_begin/phase_pass/phase_fail`, `assert_masked` / `assert_masked_404`, `probe_shape`, `TOKENS` via `scripts/get-user-token.py`), `scripts/e2e-approval.sh` (gated-graph journey, read-only psql helper with SELECT-only guard).
- Phase design (see §6.2).
- Conventions the child cannot infer: unique per-run `SUFFIX`; polling budgets generous (INDEXED and run polls per precedent); colored summary + non-zero exit at the failing phase; phase progress lines greppable (`grep -n "^\["`); NO secrets anywhere (token files under a git-ignored temp dir, never echoed); English comments; `set -euo pipefail`.
- Assertion semantics (critical, from the S16-02 round-2 lesson): cross-tenant probes assert (1) SHAPE IDENTITY against the unknown-id request with the same token, and (2) the single-policy set — `assert_masked` accepts `403|authorization` or `404|not_found` for callers lacking the route permission; `assert_masked_404` (strict) ONLY for callers holding it (b-admin, a-admin, and b-member/a-member on the surfaces they can read: `document:read`, `workflow:read`, `run:execute`).
- VERIFIED FACTS table (§3) — the child re-reads acceptance-critical code before relying on any of it.
- Static gates it runs and reports: `bash -n scripts/e2e-tenant-isolation.sh`; corruption grep `'\*\*\*'` and `'\.\.\.'` → zero hits (known token-corruption quirk); `git diff --check`.
- Forbidden: committing, pushing, live-stack runs, Gradle invocations, editing anything outside the script + (if P3 were merged) nothing else. Report schema: files touched, phase list, static-gate outputs, open questions.

### 6.2 Script phase design (what WS-A builds)

- **Phase 0 — preflight (fail fast):** containers healthy (postgres/pgvector, redis, garage, keycloak, kafka), app up, FIVE tokens acquired (`tenant-a-admin`, `tenant-a-member`, `tenant-b-admin`, `tenant-b-member`, `no-tenant-member`) with the exact seed remediation command on failure (`python3 scripts/create-test-users.py`), read-only psql live, Ollama embedding model present (exact remediation per e2e-live-runs). Header documents the boot recipe = README `e2e-happy-path.sh` section with `--agentflow.worker.tenants=11111111-1111-4111-8111-111111111111,22222222-2222-4222-8222-222222222222` (both tenants — full UUIDs as in §3).
- **Phase 1 — Tenant-A journey:** KB-A created (a-admin, 201); upload q1 PDF (202) → poll `INDEXED`; definition-A (`RETRIEVE_CONTEXT(KB-A, q1 query) → FINALIZE`) + version + activate; run-A1 started by a-member with `Idempotency-Key` → poll `SUCCEEDED`; result/steps show grounded citations (positive control A).
- **Phase 2 — Tenant-B journey:** KB-B (b-admin); upload q2 PDF → `INDEXED`; definition-B with TWO `RETRIEVE_CONTEXT` nodes — `retrieve-own` (KB-B, q2 query) and `retrieve-foreign` (KB-A's id, q1-flavored query) `→ FINALIZE`; activate; run-B1 by b-member → `SUCCEEDED`. Assertions: `retrieve-own` `grounded=true` + citations non-empty; `retrieve-foreign` `grounded=false` + citations empty + no q1 facts ("4,200", "$1.2M", "1,280", "Q1 2026") anywhere in step outputs/result; run-B1 readable by its owner (positive control B).
- **Phase 3 — A→B probes:** a-member and a-admin hit every B surface: `GET /runs/{run-B1}` (+`/steps`,`/result`,`/approvals`,`/attempts`), `GET /workflows/{def-B}`, `GET /documents/{doc-B}`, `GET /workflows` list (def-B absent), `POST /knowledge-bases/{KB-B}/documents`, `POST /runs` with `workflowId=def-B`. Shape rules: a-member holds `workflow:read,document:read,run:execute` → strict masked 404 on the read surfaces, `403` single-policy shape on the upload (no `document:write`); a-admin holds everything → strict masked 404 everywhere; every probe paired with the unknown-id request under the same token, asserting identical shape.
- **Phase 4 — B→A probes (mirror):** b-member (holds `workflow:read,document:read`) and b-admin (8 roles) hit every A surface from Phase 3 mirrored; b-member run-read family (`GET /runs/*`,`/steps`,`/result`,`/approvals`) renders `403` (gate precedes mask — devlog:240), decision POST `403`, document/definition reads strict masked 404; b-admin strict masked 404 everywhere. `no-tenant-member` control: representative request → `401`.
- **Phase 5 — approval surfaces (D4a):** gated definition-A2 (proven shape) + run-A2 by a-member → poll `WAITING_FOR_APPROVAL`; discovery `GET /runs/{run-A2}/approvals` by a-admin → real approval id; b-admin decision POST → strict masked 404 (holds `run:approve`); b-member decision POST → `403`; b-admin GET approvals list → strict masked 404; b-member → `403`; cleanup: a-admin decides approve → run-A2 `SUCCEEDED` (clean exit, no residue).
- **Phase 6 — summary:** phase results table on success; a FAIL exits non-zero at the failing phase.

Runtime estimate: ~6-10 min (two journeys + gated run + Ollama indexing of two small PDFs) — within precedent (approval ~15-20 min, recovery ~5 min).

### 6.3 WS-B brief (docs, after the green run)

- `scripts/README.md`: new `## e2e-tenant-isolation.sh (S16-05)` section after the `e2e-recovery.sh` section — prerequisite trio (boot recipe with BOTH tenants, seed command, Ollama model), phase list, what it proves, known caveats.
- `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`: new `## S16-05 — ...` section NEWEST-FIRST (above S16-20) — workstreams, real verification counts and the recorded live-run numbers (phase timings via `grep -n "^\["`), honest limits (shape-vs-matrix line per devlog:164 precedent; single-host local-stack gate, never a production claim).
- `CHANGELOG.md` `Unreleased`/`### Added`: ONE terse line, house shape: `- **S16-05 — Tenant isolation E2E** — [detailed](devlog/sprint-16-e2e-documentation-release-candidate.md#<anchor>)` — title+link only, details live in the devlog section.
- Cross-check `docs/demo/test-accounts.md` (step 4 isolation probe + tenant-b-admin purpose line) and `docs/demo/expected-results.md:13` (S16-05 named as dataset consumer) against the implemented journey; fix drift only.
- No fabricated numbers: every count/timing in the brief comes from the recorded P2 output.

### 6.4 WS-C brief (fresh reviewer)

Fresh context; receives: full `git diff`, this plan, the invariant checklist (tenant isolation from verified claims only; single 403/404 policy; no secrets in script/logs; no exactly-once or production claims; assertions prove identity-not-blanket-denial; positive controls present), and the P2 recorded output. Verdict: PASS/FAIL with findings triaged (blocker / fix-forward / note). The reviewer re-reads the script against the code it probes, not against the plan's claims alone.

## 7. Verification gates (Definition of Done)

1. `bash -n scripts/e2e-tenant-isolation.sh` → exit 0.
2. Corruption grep: zero `***` / `...` token-mangling hits in generated files.
3. Live run: `SCRIPT_EXIT=0`, phases 0-6 all PASS, recorded timings; full re-run after every fix-forward patch.
4. Acceptance mapping (Приёмка → proof):
   - **API** → Phases 3-4: every surface probed both directions, both caller classes, identity vs unknown-id.
   - **Nested resources** → run sub-resources (`/steps`, `/result`, `/approvals`, `/attempts`), foreign-KB upload, foreign-workflow run start, foreign-approval decision, workflows-list filtering, document read.
   - **RAG retrieval** → Phase 2: foreign-KB node `grounded=false` + empty citations + no foreign facts in output; own-KB positive control grounded.
5. Positive controls prove the denials are tenant-scoped masking, not blanket failure (both tenants' own journeys complete SUCCEEDED with grounded citations).
6. Docs: README section, devlog section (newest-first), CHANGELOG terse entry, demo cross-check; anchors resolve.
7. If ANY production code changed (WS-F): `./gradlew :apps:agentflow-app:check --rerun-tasks` green (real exit code, no `| tail` pipe) + relevant ITs.
8. Fresh reviewer PASS (WS-C).
9. Tree left dirty; NO commit/push/merge without an explicit user command.

## 8. Review Focus (failure modes most likely to bite)

1. **Gate-ordering shape drift:** an AccessMatrix change flips a probe's expected 403↔404 — probes must assert identity + the single-policy SET (`assert_masked`), strict 404 only for permission-holding callers (devlog:240 lesson: "a matrix change must re-run the isolation probes before acceptance").
2. **False green:** cached Gradle/stale classes — unit gate only with `--rerun-tasks`; full script re-run after every patch; JUnit XML `tests=N` sanity when gates matter.
3. **Vacuous grounded assertions:** a missing Ollama model or an empty index could make "no citations" pass trivially — preflight fails fast on the model; the own-KB positive control must assert citations NON-EMPTY, not just step success.
4. **Unseeded Tenant B:** `create-test-users.py` not run → confusing auth failures — preflight token acquisition must fail with the exact seed command (prerequisite trio rule).
5. **Token corruption in generated files** (known quirk: `$(x`→`***`, long hyphenated names truncating with `...`) — static corruption grep gate before the live run.
6. **Overclaiming:** devlog/CHANGELOG must not claim full-ACL-matrix coverage or production isolation — the honest-limits line (devlog:164) and "single-host local-stack gate" framing are mandatory.

## 9. Risks

| Risk | Mitigation |
|---|---|
| Live run exposes a production gap (leak/500/wrong shape) | WS-F contingency: TDD fix + full P2 re-run (S16-02 r2 / S16-03 precedent); contract/permission/ADR-worthy changes pause for the user |
| Ollama embedding model absent locally | Preflight fail-fast with exact remediation (e2e-live-runs rule) |
| Gated graph shape rejected by the validator | Reuse the PROVEN e2e-approval shape (devlog:123); validation is structural only (§3) — WS-A re-verifies against `GraphValidationService` before relying on it |
| Runtime creep (indexing + two journeys + gated run) | Generous-but-bounded polling budgets per precedent; phases isolated so a timeout is attributable |
| Probe assertions too strict (brittle to matrix drift) | Identity + single-policy shape per §6.1; strict-404 only where the caller holds the permission |
| Subagent drift (commits, live runs, scope creep) | Briefs forbid them; parent verifies every child report against the tree before proceeding |

## 10. Key references

- `AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2592` — task text; invariants 1/3/5/13 in root `AGENTS.md`
- `scripts/e2e-happy-path.sh`, `scripts/e2e-approval.sh`, `scripts/e2e-recovery.sh` — structural precedent
- `scripts/create-test-users.py`, `scripts/get-user-token.py` — seeding + tokens (local-only)
- `docs/demo/test-accounts.md`, `docs/demo/expected-results.md`, `docs/demo/documents/` — accounts, dataset, expected facts
- `docs/workflows/dsl-v1.md` — DSL node/config contract
- `AccessMatrix.java`, `RunService.java`, `WorkflowDefinitionService.java`, `ApprovalService.java`, `RetrievalContextStepHandler.java`, `RetrievalService.java`, `GraphValidationService.java` — probe-surface semantics
- `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` — sibling records, honest-limits line, S16-02 r2 lesson
- `docs/superpowers/plans/2026-12-13-s16-04-recovery-e2e.md`, `...-s16-20-retry-redrive-e2e.md` — plan-format precedent

## 11. Execution log (orchestrator record)

### WS-A (script authoring) — completed 2026-12-14 ~09:30
- Subagent authored `scripts/e2e-tenant-isolation.sh` (1277 lines, static authoring only). Orchestrator re-verified the gates itself: `bash -n` exit 0, corruption grep zero hits, executable bit set, git status = script + plan only.
- Evidence-first deviation (accepted): leak indicators re-chosen from `generate-demo-pdfs.py` (q1-unique: 3,400 / 1,100 / 26.2% / 3,100 / 1,650; symmetric q2-unique: 4,650 / 3,900 / 1,350 / 10.7% / 29.0%) — the dispatch-era list ("4,200", "$1.2M", "1,280", "Q1 2026") would false-positive on the q2 PDF's own quarter-over-quarter lines.
- Orchestrator pre-run verification against code: `POST /runs` carries no matrix rule and `Idempotency-Key` is optional (WorkflowRunController docs); a foreign workflow renders 404 not_found (inside the single-policy set); `WorkflowDefinitionDto` exposes `tenantId`; list ordering `created_at DESC, id DESC`; both demo PDFs present.

### P2 live run 1 — RED at phase 2, 2026-12-14 09:33 (suffix 1797230002)
- phase1 PASS (positive control A verified). phase2 FAIL: `GET /runs/{run-B1}` polled with tenant-b-member → 403 authorization.
- Root cause (verified in `AccessMatrix.java:87-94`): the run-read family is gated with `RUN_EXECUTE`; the seeded tenant-b-member roles are document:read + workflow:read only. `POST /runs` is ungated (authenticated only) → the start returned 202 while the own-run read rendered the gate's 403. NOT a product change in scope — the restricted b-member roles are relied on by the happy-path phase 6.
- Fix-forward (script only): the phase-2 run-B1 lifecycle (start, poll, steps/result reads, positive control B) switched to tenant-b-admin (holds all eight roles); a caller note was added; phases 3-5 untouched (b-member's gate-level 403 on the cross-tenant probes is exactly what `assert_masked` expects). Gates re-run after the patch: `bash -n` OK, corruption grep zero, `TOKEN_B_MEMBER` remains only in the phase 4/5 probes.

### P2 live run 2 — GREEN, 2026-12-14 09:37-09:38 (suffix 1797230214, log `%TEMP%/e2e-s16-05-run2.log`)
- All six phases PASS, `E2E_EXIT=0`, zero FAIL lines, ~77s total: preflight 6s, phase1 14s (run-A1 `826781fb-2687-4e37-9a06-691e780d167a` SUCCEEDED), phase2 17s (run-B1 `fa755de7-953c-4b5e-acb5-c1f68c2b7745` SUCCEEDED; RAG leak check OK, symmetric), phase3 12s, phase4 11s (no-tenant rejected 401 authentication), phase5 17s (run-A2 `cdaaacac-d3fa-4105-9d39-587c095a98d0` WAITING_FOR_APPROVAL → approval `1b0ff8ed-6483-4439-b0db-d79925c118f9` discovered via the API; the denials changed nothing — still PENDING; cleanup approve → APPROVED → run SUCCEEDED).
- Observed shapes: a-member strict masked 404 on the run-read family (holds run:execute) vs b-member 403 gate (lacks it) — identical to the unknown-id request in both cases; attempts + foreign-workflow run start render the app-layer masked 404 (no matrix rule); foreign-KB upload 403 for members / strict 404 for admins; workflows lists tenant-scoped in SQL (15 items tenant A, 2 items tenant B; foreign absent, own present).
- DoD §7 status: gates 1-5 PASS; gate 7 N/A (no production code changed — script + docs only); gate 6 in flight (WS-B dispatched, deleg_19ffe508); gate 8 pending (WS-C after WS-B); gate 9 honored (tree left dirty, no commit).

### WS-B (documentation) — completed 2026-12-14, before the WS-C dispatch (10:02)
- Subagent (deleg_19ffe508) delivered: the devlog section, the `scripts/README.md` section (`## e2e-tenant-isolation.sh (S16-05)`), the CHANGELOG terse entry (Unreleased/Added, first position, house shape) and the demo-docs cross-check (no contradiction in its scope: account names, tenant UUIDs, role sets; `expected-results.md:13` already names S16-05 as a dataset consumer).
- Orchestrator verified independently (self-report ≠ fact): git status = exactly the 5 expected files; corruption gate clean; all three sections read against the evidence logs.

### WS-C (fresh-eyes read-only review) — completed 2026-12-14 ~10:07 (deleg_3dfa1ae9, 300 s)
- Verdict **PASS_WITH_NOTES**: checklist A-G all PASS — acceptance coverage with the anti-vacuity controls; script-vs-code shapes verified against `AccessMatrix.java:87-94`, `SecurityConfiguration.java:329`, `RunService.java:204/234/309-316`, `TenantContextResolver.java:40/102`; bash hygiene; secret hygiene; docs accuracy (every recorded number cross-checked against the evidence logs); anchor slug recomputed programmatically; no overclaiming. Zero blockers/majors; two nits.
- Nit 1 (list-leak helper call site): `assert_list_no_foreign_leak` called bare — a leak exits non-zero either way (no fake green) but bypasses `phase_fail` diagnostics/PHASE_LOG. FIXED: wrapped like the inline pattern.
- Nit 2 (DEF_ID/KB_ID probe URLs): lacked the `assert_uuid` guard the run/approval ids carry — API-response values, not user input, so defense-in-depth consistency rather than a hole. FIXED: guards added.
- Flagged pre-existing (H, verified NOT S16-05 drift): `docs/demo/test-accounts.md:44-45` + the `scripts/e2e-happy-path.sh:604` comment say the no-tenant rejection follows "the single 403/404 masking policy"; the shipped behavior is 401 authentication. Pre-existing since the S16-01/02 era (commit `6b0568d`), untouched by this change set. Decision: registered as a devlog follow-up, NOT folded into the S16-05 diff (scope discipline; the reviewer's recommended one-line fix stays a user-ordered option).

### P2 full re-run 3 (post nit-fix) — GREEN, 2026-12-14 10:10-10:11 (suffix 1797232221, log `%TEMP%/e2e-s16-05-run3.log`)
- All six phases PASS, `E2E_EXIT=0`, zero FAIL lines, ~88 s total (preflight 7 s, phase1 20 s, phase2 14 s, phase3 20 s, phase4 11 s, phase5 16 s).
- Run-A1 `25f62e7a-1628-45a1-a4fe-173414b77a73` SUCCEEDED (positive control A: grounded q1 citation); run-B1 `849ddb7d-5a9b-4cfe-ac2b-d6698ee3df37` SUCCEEDED (retrieve-own grounded with the q2 citation; retrieve-foreign grounded=false with EMPTY citations; symmetric RAG leak check OK); run-A2 `df58bbc9-32f3-4911-adb1-26f5befb34ac` WAITING_FOR_APPROVAL → cleanup approve → SUCCEEDED. No-tenant rejected 401 authentication.
- Nit-fix verification from the run itself: the wrapped helper prints `list OK` (Tenant-A lists 17 items, Tenant-B lists 3 — all tenant-scoped, foreign definition absent); the added `assert_uuid` guards pass; every observed shape identical to run 2.
- DoD §7 FINAL status: gates 1-5 PASS (gates re-run after the nit fix: `bash -n` exit 0, corruption grep zero hits, `git diff --check` clean); gate 6 PASS (WS-B delivered + orchestrator-verified + the WS-C docs-accuracy checklist); gate 7 N/A (no production code changed — script + docs only); gate 8 PASS (WS-C verdict PASS_WITH_NOTES; both nits fixed in the same tree; full green re-run recorded before any number); gate 9 honored (tree left dirty; no commit/push/merge without an explicit user command).