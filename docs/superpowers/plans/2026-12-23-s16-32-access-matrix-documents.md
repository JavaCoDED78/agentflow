# Plan — S16-32 AccessMatrix coverage for `GET /api/v1/documents/{documentId}`

**Status:** DONE — verified 2026-12-23, awaiting explicit commit command.
Final gate `:apps:agentflow-app:check --rerun-tasks` exit 0 (BUILD
SUCCESSFUL, 8 tasks executed). Zero production-code changes: the documents
rule already existed; this task verified it, inventoried all 20 endpoints,
and registered the four uncovered ones as S16-35.
**Task:** S16-32 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2727-2730`)
**Prepared:** 2026-12-23 (skill `agentflow-sprint-execution` +
`references/plan-task-analysis.md` + `references/subagent-workstream-orchestration.md`)
**Branch at execution:** `feat/s16-32-access-matrix-documents` — create from `main` at
execution time; verify with `git branch --show-current` before the first edit.

## Task (verbatim)

> ### S16-32 — добавить `GET /api/v1/documents/{documentId}` в AccessMatrix (P2)
> Контекст: `GET /api/v1/documents/{documentId}` (`DocumentStatusController`) нигде не
> упомянут в AccessMatrix и docs/security/authentication-authorization.md; endpoint
> работает по `anyRequest().authenticated()` вместо явного `document:read`.
> Действия: добавить endpoint в AccessMatrix (правило `GET /api/v1/documents/*` →
> `DOCUMENT_READ`) либо зафиксировать явное решение-исключение; синхронизировать
> инвентарь endpoint'ов с AccessMatrix; добавить security-тест отказа для
> аутентифицированного, но не имеющего `document:read` субъекта.
> Результат: `AccessMatrix`, код + docs/security/authentication-authorization.md.
> Приёмка: ни один endpoint не работает молча без явного правила AccessMatrix или
> зафиксированного исключения.

Sprint 16 context: registered as a follow-up from the S16-09 dev-bypass audit
(`docs/security/dev-bypass-audit.md:302-345`, candidate 2) and carried into the
S16-18 release-readiness review as accepted gap G-3a. Dependencies: S16-09 (done),
S16-18 (done, PR #376 merged `d0eb2a8`). Gate G16 (plan:2750) is clean-room E2E +
evidence; S16-32 contributes the security-inventory evidence only.

## Task nature — the premise is already half-landed

This is an **evidence-audit / already-implemented verification** task, not a feature
task. The rule the task asks to add already exists in the tree, added by an earlier
workstream (S16-02 WS1b). The real work is therefore:

1. Prove (fresh, from the tree) that the documents endpoint is covered and denied
   correctly — or find the missing denial pin and add it.
2. Run the **full** endpoint inventory the task's acceptance criterion implies, and
   disposition whatever else the inventory finds (the documents endpoint is unlikely
   to be the only gap).
3. Correct the records that still state the gap as current fact, without rewriting
   frozen history silently.

Do not re-implement the rule, do not "touch" working code to make the task look
fresh (skill §2). If WS-B verification shows the rule, its pins and the denial test
all present and green, the code change for S16-32 may be **zero** — the deliverable
is then verification evidence + records. That outcome is a legitimate Done, and
must be reported as such, with the split stated plainly.

## Fact base (verified 2026-12-23, read-only; re-derive every citation at execution)

### The documents rule already exists

| Fact | Value | Evidence |
|---|---|---|
| Rule | `new EndpointRule("GET", API_V1 + "/documents/*", Permission.DOCUMENT_READ)` with comment "S16-02 WS1b: the document-status read surface" | `AccessMatrix.java:84-87` (this session) |
| Rule history | Added in `6b0568d` (2026-12-11, S16-02 happy-path E2E) | `git log -S '"/documents/*"'` (this session) |
| Rule present at audit time | `git show d6fb4e1:...AccessMatrix.java` contains the documents rule | S16-09 audit commit `d6fb4e1` is **2026-12-15** — the audit's candidate-2 claim was false when written (missed rule, not a later change) |
| Unit pin | `documents_status_maps_to_document_read` + `document_status_without_document_read_denied` (expect `deniedFor(...) == true`) | `AccessMatrixTest.java:81-86` (this session) |
| Filter-chain pins | `document_status_allowed_with_document_read` (200), `document_status_denied_without_document_read` (403, no `workflow:read` confusion), `document_status_denied_without_document_read_only_scope` (403) | `SecurityFilterChainTest.java:565-617` (this session) |
| Controller | `GET /api/v1/documents/{documentId}` → `DocumentStatusService` (tenant-scoped by `(tenantId, documentId)`; returns 404 for missing **or** another tenant's document) | `DocumentStatusController.java` (this session) |
| Docs row | `GET /api/v1/documents/*` → `document:read` already present | `docs/security/permissions.md:105` (this session) |
| Chain wiring | `SecurityConfiguration` iterates `accessMatrix.rules()` in order, first match wins; fallthrough is `anyRequest().authenticated()` | `SecurityConfiguration.java:285-335` (this session) |
| Permission | `DOCUMENT_READ` ("document:read") exists in the catalogue | `Permission.java` (this session) |

**Consequence:** the task's first action ("добавить endpoint в AccessMatrix") is
already done. What remains is proof + inventory + records. WS-A must still
re-derive the denial-test lines above from disk (the parent read only the grep
hits and the 540-620 window) before any "already done" claim is written.

### Inventory sweep already hints at wider gaps (UNPROVEN — WS-A must confirm)

Grepping all `@*Mapping` in `apps/agentflow-app/src/main/java` against the
`AccessMatrix` rule list surfaces four endpoints with **no obvious matching rule**:

| Endpoint | Controller | Candidate rule | Status |
|---|---|---|---|
| `POST /api/v1/runs` | `WorkflowRunController` | none (only `POST /runs/*/approvals/*` exists) | UNPROVEN gap |
| `POST /api/v1/workflows/{workflowId}/validate` | `WorkflowDefinitionController` | none (`/workflows/*` is single-segment) | UNPROVEN gap |
| `GET /api/v1/runs/{runId}/attempts` | `WorkflowRunController` | none (`GET /runs/*` is single-segment) | UNPROVEN gap |
| `POST /api/v1/runs/{runId}/cancel` | `WorkflowRunController` | none | UNPROVEN gap |

The whole question hinges on **Ant-path matcher semantics** in the pinned Spring
Security version: does `*` cross `/`? In Spring Framework 6+/Security 6+, `*`
matches within a single path segment, so `/runs/*` does **not** match
`/runs/<id>/attempts` — but this must be proven with a targeted test or a
`SecurityFilterChainTest`-style probe, never asserted from memory. WS-A proves
the matcher semantics; WS-B (if D1=2) pins each gap with a denial test. Do not
quote these four as "gaps" in any record until WS-A's proof lands.

Other endpoints checked and apparently covered: `POST /knowledge-bases/{kbId}/documents`
(upload), `POST/GET /knowledge-bases`, `GET/POST /workflows`, `GET /workflows/{id}`,
`POST /workflows/{id}/versions`, `POST /workflows/{id}/activate`, `GET /runs/{id}`,
`GET /runs/{id}/steps/{stepId}`, `GET /runs/{id}/steps/{stepId}/result`,
`POST /runs/{runId}/approvals/{approvalId}`, `GET /runs/{runId}/approvals`,
DLQ `GET/POST`. WS-A re-derives this table exhaustively — the parent's grep was a
first pass, not an inventory.

### Stale records that carry the false gap

- `docs/security/dev-bypass-audit.md:320-345` — candidate 2 states the documents
  endpoint "has no AccessMatrix rule". False at writing time (see above). The file
  is a point-in-time S16-09 audit report; disposition = gate D2.
- `docs/release-readiness.md` — G-3a accepted gap restates the same claim; it is a
  dated readiness verdict (2026-12-23). Disposition = gate D2 (re-derive the exact
  wording at execution; do not edit from this plan's paraphrase).
- `docs/superpowers/plans/2026-12-23-s16-18-release-readiness.md` — inherited-triage
  item 2 repeats the claim; it is a living record of the S16-18 execution. It is
  history for S16-18; S16-32 records the correction in its own devlog section.
- `docs/security/authentication-authorization.md` — references the matrix and
  `permissions.md` as the canonical table; no endpoint-level table of its own
  (grep found no `/documents` row). Whether it needs a row is a WS-A finding, not
  an assumption.

### Environment

- Git: `main` @ `966df86`, clean tree (this session).
- Docker daemon state must be re-verified at execution; it is **not** needed for
  the recommended path (unit + filter-chain tests only, no Testcontainers).
  If D1=2 widens scope, an integration run is still not required — the matrix is
  a pure rule list tested by `AccessMatrixTest` / `SecurityFilterChainTest`.
- Java 25 / Gradle wrapper: re-verify at execution (`java -version`, `./gradlew
  --version`); one Gradle invocation at a time, gates without pipes.

## What is missing to execute (Definition-of-Ready gaps)

1. **Scope decision (D1).** The task text assumes the rule is absent. It is not.
   The user must decide whether S16-32 closes as verify-and-record with the other
   inventory gaps registered as a new follow-up, or widens to fix all gaps in one
   PR (which also forces permission-mapping decisions for `POST /runs` etc.).
2. **Matcher-semantics evidence.** Without a proof of `*` scope, the four
   candidate gaps are hypotheses. WS-A must produce it before any record names
   them as gaps.
3. **Denial-pin completeness.** Parent saw `AccessMatrixTest` denial + SFC 403
   pins in grep output only. WS-B must re-run the three test classes fresh and
   read the JUnit XML (`tests=N`, `skipped=0`) before claiming the pin exists.
4. **Permission mapping for the other gaps (only if D1=2).** `POST /runs` →
   `RUN_EXECUTE`? `validate` → `WORKFLOW_WRITE` or `WORKFLOW_READ`? `attempts` →
   `RUN_READ`? `cancel` → `RUN_EXECUTE`? These are security-policy decisions,
   not mechanical picks; the task text names none of them.
5. **Follow-up id (if D1=1).** The next free id after S16-32 must be assigned by
   the parent at registration time (expected `S16-33`, verify no collision in the
   plan first). No GitHub issue — plan follow-up + devlog "Registered follow-ups"
   only (S16-09 D2 precedent).
6. **Stale-record disposition (D2).** Whether `dev-bypass-audit.md` and
   `docs/release-readiness.md` get correction notes, or stay frozen with the
   correction recorded only in the S16-32 devlog/CHANGELOG. Sibling precedent
   (S16-18 landing) left the audit frozen; the parent decides, the child does
   not.
7. **Completeness-guard decision (D3).** A one-off manual inventory does not
   prevent recurrence. Whether S16-32 adds an automated guard (static gate
   script or test) or registers it as part of the follow-up is open.
8. **No ADR needed on the recommended path.** No new permission, no new module
   edge, no contract change — the rule and `DOCUMENT_READ` pre-exist. If D1=2
   and a mapping needs a new permission, stop and raise an ADR gate first.

## Decomposition

Four workstreams + one fresh review. **Sequential for Gradle-owning children**
(one `./gradlew` at a time, shared `build/`); docs-only work runs after WS-A
facts land, never in parallel with a Gradle child editing the same files.
Children never commit, push, or edit `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`
except the parent-owned follow-up registration in WS-C.

### WS-A — Inventory & matcher proof (read-only, no Gradle)

- Re-derive the complete endpoint inventory: every `@*Mapping` under
  `apps/agentflow-app/src/main/java` (class-level + method-level path join),
  mapped to `AccessMatrix` rules with the exact matcher used by
  `SecurityConfiguration` (read the matcher construction, do not assume Ant).
- Prove `*` semantics empirically (a scratch JUnit probe or a focused
  `SecurityFilterChainTest`-style request against a dummy rule — scratch only,
  deleted before reporting; evidence written to the scratch inventory file).
- Re-verify the three documents denial pins from disk (test names, assertions,
  line anchors) and the `permissions.md` / `authentication-authorization.md`
  state.
- Sweep stale claims tree-wide: `grep -rn "documents" docs/security/`,
  `docs/release-readiness.md`, S16-09/S16-18 devlog sections — classify each hit
  as live claim / historical record / already-correct.
- Output: inventory table (endpoint → rule / NO RULE / matcher-proof) + findings
  list written incrementally to the native scratch dir
  (`C:/Users/andro/AppData/Local/hermes/cache/scratch/s16-32-inventory.md`).
  No file edits in the repo.

### WS-B — Fresh verification (Gradle-owning, sequential)

- Run the three classes fresh with `--rerun-tasks`, capture to a log file, echo
  exit code, read JUnit XML: `AccessMatrixTest`, `SecurityFilterChainTest`,
  `DocumentStatusControllerTest`. Report `tests=N / failures / errors / skipped`
  per class from the XML, not from `BUILD SUCCESSFUL`.
- If D1=1 and a denial pin is missing (WS-A says it is not), add only that
  test — `AccessMatrix` itself is not edited.
- If D1=2: add rules for the WS-A-proven gaps + a denial pin per rule in
  `AccessMatrixTest` and `SecurityFilterChainTest`, following the existing
  `document_status_*` shapes. Parent-owned: the permission mapping table from
  gate D1's answer goes into the brief verbatim.
- `spotlessApply` before reporting (a scoped child never runs `spotlessCheck`
  alone). Report schema: files changed, per-class XML counts, gate exit codes,
  `docs_summary_for_changelog`.

### WS-C — Records & docs (docs-only, after WS-A/WS-B facts)

- Devlog: new `## S16-32 — ... (P2)` section in
  `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`, inserted
  directly **above the newest-merge sibling section** (re-derive empirically:
  `git log -S` for the newest task commit + `git show <sha> -- <devlog>` hunk
  position — never id-adjacency, never top-of-file by default). Contents TOC
  line anchored to the adjacent `- [S##-##` entry, never to the first `^## `.
  Include the WS-A inventory table and the verification evidence; state the
  already-implemented finding explicitly (rule landed in S16-02, audit claim
  false at writing time).
- CHANGELOG: one terse line at the **top** of `### Added` under `## Unreleased`:
  `- **S16-32 — Title** — [detailed](docs/devlog/…#anchor)`; anchor derived
  with the slugger recipe from the new heading, sanity-checked against two
  shipped sprint-16 anchors.
- Follow-up registration (D1=1 only): new plan task definition in
  `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (parent-owned, after the sprint's last
  task, before the gate) + devlog "Registered follow-ups" bullet; link the id
  at every place the gap is mentioned.
- Stale-record corrections per D2 (parent decides file-by-file; child applies
  only the approved list). `permissions.md` already has the row — verify, do
  not duplicate. `authentication-authorization.md` row only if WS-A finds a
  real gap there.
- `docs/devlog/README.md` range line: verify `S16-01 … S16-32` covers the new
  section (it already lists through S16-31 — extend only if the range is
  stated as landed sections; re-derive at landing).

### WS-D — Fresh reviewer (read-only, no Gradle)

- Fresh subagent, no shared context with implementers. Inputs: the diff, this
  plan, the invariant checklist (tenant isolation, permission catalogue, no
  `exactly-once` claims, no high-cardinality metric labels, no secrets).
- Must re-derive every claim against the tree (records are claims, not
  evidence), check the inventory table against `AccessMatrix` and the
  controllers, and flag any record that still presents the documents gap as
  current. Structured verdict: `verdict` enum + severity-graded findings
  (file / location / issue / suggestion). Parent triages and applies fix-forwards
  before the final gate.

### Parent-owned (never delegated)

- Gates D1–D3 (chat, numbered options — the user answers with a bare number).
- The follow-up task definition text and the permission-mapping table (D1=2).
- Final gate: `./gradlew :apps:agentflow-app:check --rerun-tasks` (no pipe;
  log file + exit echo), then `git diff --check`, then commit/push/merge only
  on explicit user command (`agentflow-git-workflow` skill).
- Living-record refresh: this plan's Status line + execution log after each
  phase lands, before the next dispatch.

## Decision gates (ask in chat, numbered)

### D1 — Scope: verify-and-close, or widen to all inventory gaps?

1. **Verify-and-close (recommended).** S16-32 proves the documents rule + denial
   pins, records the inventory, and registers the other proven gaps as a new
   follow-up (S16-33) for a permission-mapping decision. Smallest complete
   change; the task's acceptance criterion is met for the documents endpoint
   and the remaining gaps become explicit, not silent.
2. **Widen.** Fix all WS-A-proven gaps in this PR (rules + denial pins).
   Requires the parent to fix the permission mapping for `POST /runs`,
   `validate`, `attempts`, `cancel` with the user first — these are policy
   choices, and a wrong pick is worse than a registered gap.
3. **No inventory sweep.** Close on the documents endpoint only. Rejected:
   the acceptance criterion ("ни один endpoint не работает молча") is
   inventory-wide; this option would ship a false PASS.

### D2 — Stale records: correct, or freeze with a correction note?

1. **Correction notes, history preserved (recommended).** Leave
   `dev-bypass-audit.md`'s historical claim verbatim, but append a dated
   correction note at the end of the file ("rule existed since S16-02; claim
   was incorrect at writing time — closed by S16-32"); add a one-line
   correction to `docs/release-readiness.md` G-3a pointing at S16-32. The
   S16-32 devlog section carries the full evidence.
2. **Rewrite the claims in place.** Fix the audit and readiness wording
   directly. Loses the audit-trail value of the original report; not
   recommended.
3. **Freeze everything.** Correct only the S16-32 devlog + CHANGELOG. The
   readiness doc then keeps stating an accepted gap that no longer exists —
   acceptable only if the user wants all point-in-time docs untouched.

### D3 — Completeness guard: now, or in the follow-up?

1. **Register the guard in the follow-up (recommended).** S16-32 ships the
   manual inventory + follow-up; the guard design (static `scripts/` gate vs.
   test-time enumeration) is decided with the permission-mapping work in the
   follow-up, where all gaps are fixed together.
2. **Add a static gate now.** `scripts/check-access-matrix-coverage.sh`
   scanning controller mappings vs `AccessMatrix` rules (matcher semantics
   encoded from WS-A's proof). Parent-owned design; WS-B implements it with
   the same sequential Gradle discipline (script itself is `bash -n` +
   self-test, no Gradle).
3. **Add a test-time guard now.** A test enumerating expected rules vs.
   `AccessMatrix.rules()` — brittle against legitimate additions; not
   recommended unless the user wants a pin list maintained by hand.

## Phases

| Phase | Work | Gate |
|---|---|---|
| P0 | Parent: gates D1–D3 answered; branch `feat/s16-32-access-matrix-documents` created | User answers in chat |
| P1 | WS-A inventory + matcher proof (read-only) | Inventory file + findings; parent re-derives key rows |
| P2 | WS-B fresh verification of the three classes (sequential, Gradle) | XML counts, exit codes; any missing denial pin added |
| P3 | WS-C records: devlog + Contents + CHANGELOG + follow-up registration + D2 corrections | Anchor re-derived; `git diff --check` |
| P4 | WS-D fresh review (read-only) | Verdict; parent applies fix-forwards |
| P5 | Parent: final `:apps:agentflow-app:check --rerun-tasks`, diff review | Green gate; commit only on explicit command |

## Acceptance-criteria mapping (to be evaluated at P5, not now)

| Criterion (plan text) | Evidence required |
|---|---|
| Rule `GET /api/v1/documents/*` → `DOCUMENT_READ` in AccessMatrix, or explicit exception | Already present (`AccessMatrix.java:84-87`, S16-02). WS-B fresh XML proves the pins. Exception branch is moot — code, not a decision. |
| Inventory synchronized with AccessMatrix | WS-A inventory table in the devlog; gaps dispositioned per D1 (fixed or registered with an id). |
| Security test denies authenticated subject without `document:read` | `AccessMatrixTest` + `SecurityFilterChainTest` pins (WS-A re-derives, WS-B re-runs fresh). |
| No endpoint silently without a rule or recorded exception | D1=1: proven gaps carry a follow-up id; D1=2: rules added. D1=3 is rejected. |
| Result artifacts: AccessMatrix, code, `docs/security/authentication-authorization.md` | WS-C: devlog/CHANGELOG + D2 corrections; `authentication-authorization.md` row only if WS-A finds a gap. |

## Risks

- **False "already done".** The rule exists, but if the denial pin or the
  docs row were missing, closing on the rule alone would be a false PASS.
  WS-A/WS-B re-derive before any Done claim.
- **Matcher misjudgement.** If `*` actually crosses `/` in the pinned
  version, the four candidate gaps vanish and D1's widening branch is empty.
  WS-A's empirical proof decides; the plan must not pre-judge it.
- **Permission-mapping overreach (D1=2).** Picking `RUN_EXECUTE` for
  `POST /runs` vs. a dedicated permission is a policy call; a mechanical
  pick can silently widen who may start runs. Parent + user decide, child
  implements verbatim.
- **Stale-record churn.** Correcting point-in-time docs (audit, readiness)
  can blur history. D2=1 appends corrections instead of rewriting.
- **Gradle races.** Only WS-B runs Gradle; WS-C runs after WS-B settles.
  Never two Gradle invocations concurrently.

## Execution log

- 2026-12-23 — Plan prepared (analysis only). Fact base verified read-only:
  rule present since S16-02 (`6b0568d`), audit claim false at writing time
  (`d6fb4e1`, 2026-12-15), four candidate inventory gaps unproven pending
  matcher-semantics proof. Gates D1–D3 unanswered; implementation NOT
  started. Next: user answers D1–D3 in chat.
- 2026-12-23 — Gates answered: D1=1, D2=1, D3=1 (user, bare numbers in chat).
  Branch `feat/s16-32-access-matrix-documents` created from `main` @ `966df86`.
  Next: P1 WS-A (inventory + matcher proof, read-only).
- 2026-12-23 — P1 dispatched: WS-A (batch deleg_8d4ba189, child sa-0-92b9375b,
  read-only inventory + matcher proof). Next: WS-B after WS-A report is
  cross-checked against the tree.
- 2026-12-23 — P1 accepted (parent re-derived: rule `AccessMatrix.java:106`,
  SFC pins `:542`/`:583`, G-3a `docs/release-readiness.md:293`, S16-33 taken
  at plan:2732). WS-A findings: 20 endpoints, 16 covered, 4 NO RULE
  (`POST /runs`, `POST /workflows/{id}/validate`, `GET /runs/{id}/attempts`,
  `POST /runs/{id}/cancel`); `*` is single-segment (real
  `PathPatternRequestMatcher` 7.1.3 probe, no Gradle). Denial pin exists
  (`read_permission_is_required_for_document_status`, 403). Next free id:
  S16-35 (S16-34 taken at plan:2737).  Parent fact-base anchors corrected
  (rule :106, not :84-87; test names as above). Next: P2 WS-B fresh
  verification.
- 2026-12-23 — P2 dispatched: WS-B (batch deleg_53502f21, child
  sa-0-164905d8, Gradle-owning, sequential --rerun-tasks of the three
  pinning classes). Next: P3 WS-C records after WS-B evidence lands.
- 2026-12-23 — P2 accepted: Java 25.0.4.1 / Gradle 9.8.1; fresh
  --rerun-tasks exits 0 — AccessMatrixTest 13/0/0/0,
  SecurityFilterChainTest 29/0/0/0, DocumentStatusControllerTest 5/0/0/0
  (JUnit XML). Documents pins confirmed in XML. Zero code changes.
  Next: P3 WS-C records + S16-35 follow-up registration.
- 2026-12-23 — P3 dispatched: WS-C (batch deleg_79c678a1, child
  sa-0-8267b92e, docs-only: devlog + CHANGELOG + S16-35 registration +
  D2 correction notes). Next: P4 WS-D fresh review after WS-C lands.
- 2026-12-23 — P3 accepted (parent re-derived all six diffs): devlog
  S16-32 section above S16-18, CHANGELOG top entry, S16-35 verbatim after
  S16-34, audit correction at EOF, readiness corrections at :181/:293,
  devlog README range S16-01…S16-32. Next: P4 WS-D fresh review.
- 2026-12-23 — P4 dispatched: WS-D fresh reviewer (batch
  deleg_967d2245, child sa-0-2f864fc3, read-only, no Gradle). Next:
  P5 parent final gate after verdict application.
- 2026-12-23 — P4 verdict PASS_WITH_FINDINGS (one MINOR wording
  overgeneralization: only `GET /runs/{id}/attempts` is shadowed by a
  `/*` rule). Parent applied the fix-forward in
  `AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2743` and the devlog matcher
  verdict. P5: `git diff --check` exit 0;
  `./gradlew :apps:agentflow-app:check --rerun-tasks` exit 0
  (BUILD SUCCESSFUL, 8 tasks executed). DONE — awaiting explicit
  commit command; no commit/push made.
