# Plan — S16-36 Contracts documentation accuracy: the CI-claim wording and the envelope field-list wording

**Status:** COMPLETE (implementation + verification; pending the user commit command) — gates D1–D2 CONFIRMED 2026-12-25 (user answers: D1=1, D2=1 —
both recommendations). Implementation COMPLETE — P0–P4 done (branch + P1a/P1b edits byte-verified + P2 records + P3 docs gate PASS + P4 fresh review CLEAN, zero findings); P5 report delivered. Tree left dirty — commit/push/merge awaits the explicit user command (standing convention).
**Task:** S16-36 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2748-2752`)
**Prepared:** 2026-12-25 (skill `agentflow-sprint-execution` +
`references/plan-task-analysis.md` + `references/subagent-workstream-orchestration.md`)
**Branch at execution:** `feat/s16-36-contracts-docs-accuracy` — create from `main` at
execution time; verify with `git branch --show-current` before the first edit.
**Predecessor:** S16-19 (`docs/superpowers/plans/2026-12-24-s16-19-docs-verification-gate.md`,
merged) — registered this task; its D3=1 decision ("static contract rules in the gate + the
Gradle tier documented as the pre-PR semantic check", plan file :91, :204) is the recorded
direction the wording-fix disposition continues.

## Task (verbatim)

> ### S16-36 — Contracts documentation accuracy: the CI-claim wording and the envelope field-list wording (P2)
> Контекст: зарегистрировано по итогам S16-19 (2026-12-24): (1) `contracts/AGENTS.md:20` и
> `contracts/events/README.md:41-42` утверждают, что валидация fixture'ов выполняется «в CI»,
> но единственный CI-workflow (`security.yml`) не содержит Gradle-джобы — утверждение верно
> только для локального pre-PR тира (Gradle-тест `EventContractTest`); (2)
> `contracts/AGENTS.md:16` перечисляет все 10 полей envelope как «contains», тогда как
> `envelope-v1.json` требует 9 (`causationId` — optional; schema +
> `contracts/events/README.md:20-21`).
> Действия: выбрать disposition — либо добавить CI Gradle-джобу для contracts-тира, либо
> исправить формулировки в `contracts/AGENTS.md` + `contracts/events/README.md`
> (agent-instruction файлы — правка формулировок требует явной команды пользователя).
> Результат: документация contracts соответствует реальности; disposition зафиксирован
> (новый CI-джоб или исправленная формулировка).
> Приёмка: каждое утверждение в документации contracts ре-derivable из конфигурации CI/схем;
> если добавлен CI-джоб — workflow проходит actionlint и зелёный на push.

## Task nature

A **docs-accuracy + disposition** task, not a feature. Two divergences are registered and
re-verified against the tree this session (F3, F4, F6): the "checked in CI" claim for
fixture validation is false as written (CI runs no Gradle — F1; CI does run static contract
shape checks via the docs-gate — F2), and the envelope "contains" list omits the
required/optional split (the schema requires 9 of the 10 listed fields — F4). The task's own
Действия defer the disposition to a user decision, and the wording-fix branch requires
explicit user authorization because `contracts/AGENTS.md` is a protected agent-instruction
file. The envelope wording fix (finding 2) lands under ANY disposition — a CI job does not
address it. Scope: the Приёмка demands "every claim in the contracts documentation" be
re-derivable, which is broader than the two registered surfaces — the sweep (F6) found
sibling CI-claims of the same class inside `contracts/` (D2 gate).

## Fact base (verified 2026-12-25, read-only; re-derive every citation at execution)

### F1 — CI runs no Gradle job

- The only workflow is `.github/workflows/security.yml` (864 lines, `name: security`,
  triggers `pull_request` + `push: [main]`). Jobs: secret-scan, five helm gates,
  argocd-gitops-gate, four cnpg gates, strimzi-operator-gate, ten kafka gates,
  helm-kafka-gate, dev-bypass-gate (`security.yml:744`), access-matrix-gate
  (`security.yml:772`), docs-gate (`security.yml:793`), dependency-scan, container-scan.
- `grep -i gradle .github/workflows/security.yml` hits only comments: `:760` ("both Gradle
  subprojects" — the dev-bypass rule description), `:775` ("no Gradle" — access-matrix job),
  `:796` ("no Gradle, no network" — docs-gate job). No job invokes `./gradlew`.
- `.github/PULL_REQUEST_TEMPLATE.md:16` mentions `./gradlew clean check` — a human PR
  checklist item, not a CI check.

### F2 — What CI DOES check for contracts (the static tier)

- The `docs-gate` job (`security.yml:793-820`) runs `bash scripts/check-docs.sh`.
- `scripts/check-docs.sh` R6 (`:31-39` header, `:352-448` implementation): every
  `contracts/**/*.json` parses; `contracts/openapi/openapi.json` — `openapi` key starts
  with `3`, paths under `/api/v1`; every `contracts/events/json-schema/*.json` has a
  matching `.example.json`; `contracts/asyncapi/asyncapi.json` exists; the envelope shape is
  checked SCHEMA-DRIVEN (required set == schema, property set == schema,
  `additionalProperties: false`) — and `:37` states explicitly the `contracts/AGENTS.md`
  prose is NOT a gate input.
- R7 (`:39`, `:51`): `contracts/events/README.md` table rows <-> json-schema files <->
  asyncapi channels — the 8/8/8 catalog consistency.
- Conclusion: CI validates STRUCTURAL integrity only. Producer-fixture-vs-schema validation
  (the semantic tier) is the local Gradle tier alone.

### F3 — The registered divergences (byte-exact, current tree)

- `contracts/AGENTS.md:20` (file is 25 lines): "- Contracts are checked in CI: producer
  fixtures validate against the schema, required fields and optional-field compatibility are
  covered by tests. Avro + Apicurio Registry — later, not a blocker."
- `contracts/events/README.md:41-42` (file is 107 lines): "Producer fixtures validate
  against the committed schema in CI; a breaking schema change fails / `./gradlew check`."
  (the sentence wraps across the two lines; `./gradlew check` is the LOCAL gate).
- `contracts/AGENTS.md:16`: "- Envelope v1 contains: `eventId`, `eventType`,
  `schemaVersion`, `occurredAt`, `tenantId`, `aggregateType`, `aggregateId`,
  `correlationId`, `causationId`, `payload`. Describe `tenantId` as a correlation field,
  **not** an authorization source." — lists all 10 fields under "contains" with no
  required/optional split.

### F4 — The envelope schema truth

- `contracts/events/json-schema/envelope-v1.json:8-18`: `required` = 9 fields
  (`eventId`, `eventType`, `schemaVersion`, `occurredAt`, `tenantId`, `aggregateType`,
  `aggregateId`, `correlationId`, `payload`).
- `:69-74`: `causationId` is a property of type `["string", "null"]`, NOT in `required`
  → optional (null for the first event in a correlation chain).
- `contracts/events/README.md:18-21` states this correctly: Required (the 9) / Optional
  (`causationId`). The schema is the source of truth; the AGENTS.md:16 prose diverges.

### F5 — The local semantic tier

- `apps/agentflow-app/src/test/java/com/example/agentflow/eventcontract/EventContractTest.java`
  (317 lines, `src/test` tier → runs under `./gradlew :apps:agentflow-app:test` and
  therefore `./gradlew check`, locally). Covers the envelope (fixture accepted, every
  required field enforced, additionalProperties rejection, `schemaVersion` const, type/format
  probes, optional `causationId`) plus the eight per-event payload schemas (five
  producer-backed S16-10, three declared-surface S16-30) with removal/undeclared-field probes.
- Javadoc `:58-61`: a breaking schema change "fails the relevant assertion and therefore
  `./gradlew check`" — local, not CI.

### F6 — Sibling surfaces carrying the same CI-claim class (sweep inventory)

Grep `contracts/` for CI claims (2026-12-25), classified:

| Surface | Claim | Verdict |
|---|---|---|
| `contracts/AGENTS.md:14` | "A mismatch between code and contract breaks CI." | Same class — false as written: no CI job validates code-vs-contract; locally, `EventContractTest` catches fixture-vs-schema drift, but NO automated test validates actual producer output against the schema (S16-19 recorded observation, plan file :171) |
| `contracts/AGENTS.md:20` | "Contracts are checked in CI: producer fixtures validate..." | Registered divergence (F3) |
| `contracts/events/README.md:41` | "Producer fixtures validate against the committed schema in CI" | Registered divergence (F3) |
| `contracts/openapi/README.md:4` | "The spec is generated deterministically and checked in CI" | Same class — the regeneration/diff gate is the local Gradle OpenAPI contract task (`apps/agentflow-app/AGENTS.md`: `check` includes it); CI's docs-gate R6 checks openapi.json SHAPE only |
| `contracts/asyncapi/README.md:155` | "No CI gate (S16-29 D5): validation runs locally during the task" | HONEST — accurate, classify and do not touch |
| root `README.md:363` | "machine-readable contract is generated deterministically and checked in CI" | Outside `contracts/` scope — observation / follow-up candidate |
| root `AGENTS.md:101` (invariant 11) | "OpenAPI in CI" | Outside `contracts/` scope + PROTECTED file — observation only |

### F7 — Predecessor records (the registered direction)

- S16-19 plan file :91: "register the `contracts/AGENTS.md` CI-claim divergence as a
  follow-up (next free id S16-36: either a CI Gradle job or a wording fix — the wording fix
  needs explicit user authorization, agent-instruction file)".
- S16-19 plan file :204: D3=1 confirmed by the user — "static contract rules in the gate +
  the Gradle tier documented as the pre-PR semantic check + the divergence registered as
  follow-up S16-36".
- S16-19 plan file :171: the envelope :16 wording divergence is "a recorded observation
  folded into the S16-36 follow-up scope, never a gate input".
- Devlog `docs/devlog/sprint-16-e2e-documentation-release-candidate.md:347`: "the
  `contracts/AGENTS.md` 'in CI' claim divergence is registered as S16-36, not silently
  fixed (agent-instruction files are protected)".
- `docs/documentation-checklist.md:100` references S16-37 "registered as follow-up S16-37
  (root plan, after S16-36)" — position context only, no content dependency.

### F8 — Precedent: the zero-Gradle CI status quo

- S16-35 plan (`2026-12-24-s16-35-access-matrix-four-endpoints.md:164-168`, D2 analysis):
  "no Gradle job exists in CI, so the acceptance clause 'guard fails in CI' is unmet unless
  a Gradle CI job is added (out of scope — separate task)" → chose a static bash gate script
  wired as a CI job. CI today runs zero Gradle — not even unit tests, arch tests or
  spotless. A contracts-only Gradle job would be an asymmetric precedent.

### F9 — Environment

- `actionlint` NOT installed (`command -v actionlint` → exit 1, 2026-12-25). Needed only if
  a CI job is added; skill recipe: download the release zip with an explicit tag (owner
  `rhysd/actionlint`, exact asset name from `gh release view <tag> --repo rhysd/actionlint
  --json assets`), run the `.exe` from the native scratch dir.
- Git state at preparation: `main`, clean, HEAD `1d80d9e`. Standing convention: NEVER
  commit/push/merge without an explicit user command — "green on push" acceptance (D1=2
  branch only) therefore requires a user-commanded push/merge cycle.
- Docs verification tier (no Java changes under any disposition): `bash
  scripts/check-docs.sh` fresh (log file + `echo EXIT=$?`, never a pipe),
  `python3 scripts/check-links.py` with explicit changed-file paths, `git diff --check`,
  corruption grep on added lines, EOF-byte check per changed file.

### F10 — Records state at preparation

- Sprint-16 devlog exists; its first `^## ` heading is the `## Contents` TOC (pitfall:
  never anchor a Contents insertion to the first `^## ` match — anchor to the adjacent
  `- [S##-##` line). Body placement: newest-first above the MOST-RECENTLY-MERGED sibling
  section (re-derive empirically at landing via `git log -S`; sprint ids are not in merge
  order).
- `CHANGELOG.md`: `## Unreleased` at :18 with only `### Added` at :20 so far — a
  docs-accuracy fix introduces a `### Changed` (or `### Fixed`) subsection; load
  `references/changelog-ordering.md` before inserting; terse one-line shape
  `- **S16-36 — Title** — [detailed](devlog#anchor)`; the anchor slug derived by CALLING
  the repo slugger (`github_slug()` in `scripts/check-links.py`), sanity-checked against two
  shipped sprint-16 anchors.

## Gaps blocking execution as written

| # | Kind | Gap |
|---|---|---|
| G1 | **Decision gate D1** | Disposition (the task's own "выбрать disposition"): wording fix vs CI Gradle job vs (surfaced by the sweep) a CI-native static fixture-validation gate. The wording-fix branch additionally requires explicit user authorization for the protected `contracts/AGENTS.md` (F7; the gate answer carries it). Blocks ALL implementation. **RESOLVED 2026-12-25: D1=1 — wording fix; the authorization is carried by the answer.** |
| G2 | **Decision gate D2** | Sweep scope: the Приёмка demands "every claim in the contracts documentation" be re-derivable — the registered surfaces are three lines in two files, but F6 finds same-class sibling claims (`contracts/AGENTS.md:14`, `contracts/openapi/README.md:4`). Fix-all vs literal-minimum vs fix-all-plus-root-README. Blocks the implementation scope only. **RESOLVED 2026-12-25: D2=1 — full sweep of contracts/ docs.** |
| G3 | Verification constraint (recorded, not a blocker) | If D1=2/3 (a CI mechanism): actionlint binary absent (F9, download recipe exists); "green on push" needs a user-commanded push (standing convention); D1=2 brings a conditional job-shape sub-decision (D3 in the verdict tree: targeted contracts-tier job vs full `check`). |
| G4 | Verification constraint (recorded, not a blocker) | The corrected wording must itself be re-derivable sentence-by-sentence (CI job ids, script rule ids, schema facts) — every claim re-verified against disk bytes at execution; `:14`'s correction must be honest about the absence of automated producer-output validation (F6), not a simple CI→local substitution. |
| G5 | Verification constraint (recorded, not a blocker) | `check-docs.sh` R6 is schema-driven and does NOT read the AGENTS.md prose (`check-docs.sh:37`) — the wording fix cannot break the gate's envelope rule, but the gate still runs fresh (it resolves links/anchors in the changed files); R7's catalog-coverage rule reads `contracts/events/README.md` table rows — a wording edit must not alter table rows (it does not touch them). |

**No hard blockers.** Every gate was a decision with a recorded recommendation and a
pre-written verdict tree (§4); D1–D2 are answered (2026-12-25: D1=1, D2=1), so the confirmed
path is the D1=1 branch with the D2=1 sweep scope. The remaining gate is the explicit
execute command.

## Decisions — CONFIRMED 2026-12-25 (user answers: D1=1, D2=1; chosen options marked `← CHOSEN`)

### D1 — Disposition (recommended: 1)

1. **Wording fix (the task's option B).** Correct `contracts/AGENTS.md` (:16 required/
   optional split; :20 two-tier wording) + `contracts/events/README.md:41-42` (two-tier
   wording) so every claim re-derives from F1/F2/F4. Continues the recorded S16-19 D3=1
   direction ("the Gradle tier documented as the pre-PR semantic check") and the zero-Gradle
   CI status quo (F8). Cost: docs-only, statically verifiable, no push needed. Requires the
   explicit user authorization for the protected `contracts/AGENTS.md` (this answer carries
   it; the write happens exactly once, parent-performed). ← CHOSEN (D1=1)
2. **CI Gradle job (the task's option A).** Add a job to `security.yml` running the
   contracts tier — makes the "checked in CI" claim true without touching the prose.
   Consequences: reverses the recorded S16-19 D3=1 direction; asymmetric precedent (CI runs
   zero Gradle today — F8); runner needs JDK 25 + Gradle setup; CI time cost on every
   PR/push; acceptance requires actionlint (binary absent — F9) AND "green on push" (a
   user-commanded push/merge cycle — standing convention); a conditional job-shape
   sub-decision (D3 below). The envelope :16 fix STILL lands (a CI job does not address it).
3. **CI-native static fixture-validation gate (surfaced by the sweep — beyond the task's
   binary framing).** A script gate (python `jsonschema` or node `ajv`, matching the
   envelope README's existing ajv precedent) wired beside the docs-gate, validating every
   `*.example.json` against its schema in CI — makes the claim true WITH the zero-Gradle
   status quo. Cost: the most work of the three (new gate + self-test + job wiring +
   actionlint + push-green), and it adds a CI semantic tier the S16-19 decision explicitly
   left local. Only if the user wants CI-side fixture validation without Gradle.

**Conditional D3 (only if D1=2 — MOOT under the confirmed D1=1): job shape.** (a) targeted —
`./gradlew :apps:agentflow-app:test --tests '*EventContractTest*'` (cheap, contracts-tier
only, recommended within the branch); (b) full `./gradlew check` (also pins arch/spotless/
OpenAPI — much slower, effectively a new CI baseline for the whole repo); (c) targeted +
the OpenAPI contract task (if the openapi/README.md:4 claim is to become true in CI too).

### D2 — Sweep scope (recommended: 1)

1. **Full sweep of `contracts/` docs (the Приёмка's literal demand).** Fix every same-class
   claim inside `contracts/`: `AGENTS.md:14` + `:16` + `:20`, `events/README.md:41-42`,
   `openapi/README.md:4`; classify `asyncapi/README.md:155` as honest (no touch). Root
   `README.md:363` + root `AGENTS.md:101` recorded as observations (outside contracts/
   scope; root AGENTS.md is protected — one PR = one problem). A half-corrected surface is
   two truths. ← CHOSEN (D2=1)
2. **Literal minimum.** Fix only the registered surfaces (`AGENTS.md:16`, `:20`,
   `events/README.md:41-42`); siblings recorded as observations in the devlog. Cheapest;
   leaves the Приёмка's "every claim" clause arguably unmet (the sibling claims stay
   non-re-derivable).
3. **Full sweep + root `README.md:363`.** Also correct the root README instance. Widens
   scope beyond contracts/ docs; root `AGENTS.md:101` stays an observation (protected).

## Verdict tree (pre-written; the executor follows the recorded branch)

- **D1=1 (CONFIRMED)** → P1a (parent: `contracts/AGENTS.md` edits, consent carried by the answer) +
  P1b (child: non-protected surfaces, parent-drafted wording, disjoint allowlist) → P2
  records → P3 docs gate → P4 fresh review → P5 report. Приёмка clause 2 ("actionlint +
  green on push") = N/A (no CI job added).
- **D1=2** → ask D3 (job shape) → P1' (child drafts the `security.yml` job; parent
  pre-fetches actionlint, validates, runs a LOCAL simulation of the job command) + the
  envelope :16 wording fix still lands → P2 records → P3 gate + actionlint → user-commanded
  push/merge → CI green watch (`gh run watch`) → P4 review → P5 report.
- **D1=3** → P1'' (child drafts the static fixture-validation gate + self-test + wiring;
  same validation ladder as D1=2 minus Gradle) + the :16 fix → same tail as D1=2.
- **Scope-conflict rule (all branches):** when a verdict demands work outside the confirmed
  scope (e.g. a sibling divergence found mid-flight, or a root-AGENTS.md instance), the
  child/executor stops before any out-of-scope edit and escalates; the narrower confirmed
  decision wins; the out-of-scope fix becomes a registered follow-up carrying the evidence.
- **D2=1 (CONFIRMED)** → the sweep fix list in P1 covers every surface in F6's table except
  the honest `asyncapi` row (the D2=2/3 branches are moot).

## Parent-owned contract (D2=1 confirmed — every listed surface is in scope except the
## asyncapi no-edit row; draft wording — children do not renegotiate; re-derive against disk
## bytes at execution; every sentence must re-derive from F1/F2/F4/F5)

- `contracts/AGENTS.md:20` (D1=1): two-tier wording — local pre-PR tier (`./gradlew check`,
  `EventContractTest`: fixtures vs schema, required-field enforcement, optional-field
  compatibility) + CI tier (`docs-gate` job → `scripts/check-docs.sh` R6/R7: structural
  integrity only); explicit "no CI job runs Gradle"; keep the Avro/Apicurio sentence.
- `contracts/AGENTS.md:16`: required (the 9) / optional (`causationId`, null for the first
  event in a chain); the schema file is the source of truth; keep the tenantId-correlation
  sentence verbatim.
- `contracts/AGENTS.md:14` (D2=1): honest correction — fixture-vs-schema mismatch fails the
  local pre-PR gate; producer-code drift is caught by the S16-10 method (fixtures mirror
  producer literals) and review; NO automated producer-output validation exists (recorded
  observation) — never a simple "CI"→"local" substitution.
- `contracts/events/README.md:41-42`: same two-tier wording as :20 (the sentence must not
  alter R7's table rows — F6/G5).
- `contracts/openapi/README.md:4` (D2=1): local `check` regenerates and diffs the spec;
  CI docs-gate R6 checks its shape.
- `contracts/asyncapi/README.md:155`: NO edit (honest).

## Decomposition

Phases follow `references/subagent-workstream-orchestration.md`: the deliverable is ONE
cohesive small artifact (a wording change across 2–4 files + records) — splitting its
authorship across children would force contract renegotiation, so the shape is ONE
implementation child (non-protected files) + ONE fresh reviewer; the protected
`contracts/AGENTS.md` edit, the records and the verification stay parent-owned per the
protection rule and the records convention. No Gradle-owning child exists under D1=1
(docs-only); under D1=2/3 the job/gate draft is the sole build-adjacent child and runs
solo. Dispatch only after D1–D2 are CONFIRMED and recorded in this file.

| Phase | Owner | ∥ / seq | Deliverable + acceptance |
|---|---|---|---|
| P0 — Recon refresh + branch | Orchestrator | seq | Re-derive every F1–F10 citation (`grep -n` on disk; the tree may have moved); confirm D1–D2 verdicts recorded with `← CHOSEN`; branch `feat/s16-36-contracts-docs-accuracy` created, `git branch --show-current` verified. No edits. |
| P1a — Protected-file wording (D1=1) | Orchestrator | ∥ with P1b (disjoint files) | `contracts/AGENTS.md` :14 (D2=1) / :16 / :20 per the parent-owned contract; written EXACTLY ONCE after the explicit consent carried by the D1 answer; a refused write is never retried — stop and report. |
| P1b — Non-protected wording (D1=1) | Subagent (docs-only, no Gradle) | ∥ with P1a | `contracts/events/README.md:41-42` + `contracts/openapi/README.md:4` (D2=1 confirmed — both in scope): apply the parent-drafted wording verbatim; allowlist = those files ONLY; corruption grep on added lines; byte-verify (CR count, EOF byte); report files changed + exact added lines. |
| P1' / P1'' — CI job / static gate draft | — | — | MOOT under the confirmed D1=1: no CI mechanism is added; the D1=2/3 branches and the conditional D3 are not reached. |
| P2 — Records | Orchestrator | seq, after P1 | Devlog section in `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` (newest-first above the newest-merge sibling — position re-derived empirically; Contents line anchored to the adjacent `- [S##-##` entry, copied byte-for-byte; the first `^## ` match is the TOC heading — never anchor to it); `CHANGELOG.md` Unreleased one-line entry (terse shape, slugger-derived anchor sanity-checked against two shipped sprint-16 anchors, `### Changed` subsection introduced if needed); devlog-README range-line sweep if the id extends it; plan status flip. |
| P3 — Verification | Orchestrator | seq | `bash scripts/check-docs.sh > "$TMPDIR/s16-36-docs-gate.log" 2>&1; echo EXIT=$?` fresh (read the log, never a pipe); `python3 scripts/check-links.py <explicit changed files>`; `git diff --check`; corruption grep scoped to added lines; EOF byte per changed file. The D1=2/3 actionlint/simulation add-ons are moot under the confirmed D1=1. |
| P4 — Fresh review | Subagent (read-only) | seq | Fresh reviewer, no shared context: expected changeset (`git status --short` — any deviation is a finding); hard constraints (read-only, no Gradle, no commits); re-derive EVERY claim against the CI config/schema/tree, not against the records under review; structured verdict (enum + severity-graded findings with file/location/issue/suggestion). Parent applies fix-forwards only after re-deriving each finding; declined notes get a reason in the log. |
| P5 — Report | Orchestrator | seq | Russian report: status, acceptance-criterion table (PASS/PARTIAL/BLOCKED/N/A per clause), evidence, follow-ups. The D1=2/3 push/CI-green-watch tail is moot under the confirmed D1=1 (no push needed for acceptance). |

**Why the child count is what it is:** one implementation child (the artifact is small and
cohesive — the wording contract is parent-drafted precisely so the child cannot renegotiate
it) + one fresh reviewer (implementer context breeds self-confirmation). Parallelism between
P1a/P1b is allowed only because the file sets are disjoint and neither child runs Gradle.

## Acceptance-criterion → evidence mapping

| Приёмка clause | Proof |
|---|---|
| "каждое утверждение в документации contracts ре-derivable из конфигурации CI/схем" | Sweep table (claim → file:line → source: `security.yml` job / `check-docs.sh` rule id / schema `required` set → verdict) maintained through P1; final diff limited to the confirmed scope; P4 reviewer re-derives every claim independently against the tree; P3 docs gate + link resolver fresh |
| "если добавлен CI-джоб — workflow проходит actionlint" | **N/A — D1=1 confirmed: no CI job added** |
| "...и зелёный на push" | **N/A — D1=1 confirmed: no CI job added; no push needed for acceptance** |

## Risks / ADR

- **No ADR owed.** No contract change (the schemas are untouched — the fix aligns PROSE to
  the schema), no module edge, no invariant change, no new CI gate under D1=1. Under
  D1=2/3 a new CI job/gate is infrastructure, not an architectural decision (precedent: the
  S16-35 guard job needed no ADR); record the disposition in the devlog either way.
- **Protected-file discipline:** `contracts/AGENTS.md` — the D1=1 answer carries the
  consent; the write happens exactly once, parent-performed; a refused/declined write is
  never retried via another path (skill pitfall: agent-instruction files are protected
  targets; silence is not consent).
- **Wording honesty:** the corrected sentences must state what CI actually does (static R6/R7
  shape checks — F2) and what the local tier does (F5); `:14` must carry the recorded
  observation that no automated producer-output validation exists (F6) — a fix that merely
  swaps "CI" for "local" ships a new non-re-derivable claim.
- **R7 coupling:** `check-docs.sh` R7 reads `contracts/events/README.md` table rows for the
  8/8/8 catalog check — the wording edit touches prose (`:41-42`), never table rows; the
  fresh gate run proves it (G5).
- **Scope discipline:** one PR = one problem. Root `README.md:363` / root `AGENTS.md:101`
  instances and any new divergence found mid-flight become registered follow-ups or
  devlog observations — never silently absorbed (the scope-conflict rule above).
- **Line-anchor drift:** every `file:line` in this plan is a 2026-12-25 reading; P0
  re-derives them before any edit.

## Execution log

- 2026-12-25 — Analysis + decomposition only (user request: «проанализируй задачу S16-36…
  декомпазируй… напиши подробный план… с использованием субагентов»). Fact base re-derived
  against the tree (security.yml full read — no Gradle job; check-docs.sh R6/R7 behavior;
  envelope-v1.json required set; EventContractTest location/tier; contracts/ CI-claim sweep;
  S16-19 registration records; S16-35 zero-Gradle precedent; actionlint absence; git state).
  Gates D1–D2 PENDING, presented as numbered chat options with recommendations.
  Implementation NOT started; no subagent dispatched — the request is scoped to analysis +
  plan; execution waits for the gate answers and an explicit execute command. Next: user
  answers D1–D2 (bare numbers), then P0 recon refresh + branch, then dispatch per the
  verdict tree.
- 2026-12-25 — Gates answered by the user: **D1=1, D2=1** (both recommendations: wording fix
  + full contracts/ sweep). Living record flipped in the same turn: status → CONFIRMED,
  `← CHOSEN` markers on the chosen options, G1/G2 annotated RESOLVED, the conditional D3 +
  P1'/P1'' phases + the D1=2/3 verification tails marked moot, verdict-tree branches
  annotated. The prior log entry's "PENDING" mentions are historical and stay verbatim.
  Next: on the explicit execute command — P0 recon refresh + branch, then P1a (parent:
  `contracts/AGENTS.md` :14/:16/:20) + P1b (child: `events/README.md:41-42` +
  `openapi/README.md:4`), then P2–P5. Implementation NOT started; no subagent dispatched.
- 2026-12-25 — EXECUTED (user command «выполняй»). P0: F1–F10 citations re-derived against
  disk (all confirmed; `openapi/README.md:25` already documents the OpenAPI gate — local
  `./gradlew check` runs `OpenApiContractCheckTest`, CI shape-only via docs-gate R6); branch
  `feat/s16-36-contracts-docs-accuracy` created + verified. P1a: parent applied the three
  protected `contracts/AGENTS.md` edits (:14 honest correction, :16 required/optional split,
  :20 two-tier wording), written once (consent carried by D1=1); byte-verified. P1b: one
  docs-only subagent applied `events/README.md:41-42` + `openapi/README.md:4` verbatim; parent
  byte-verified the diff (exact match, R7 table untouched). P2: devlog section + Contents
  line, CHANGELOG Unreleased/Changed one-liner, devlog-README range line; anchor slugger-
  derived + sanity-checked against two shipped anchors. P3: fresh `check-docs.sh` → exit 0,
  `SUMMARY: R1=0 … R9=0`, DOCS GATE PASS; both new anchors resolved (R1: 2786 matches,
  0 broken); `git diff --check` exit 0; corruption grep clean on added lines; every changed
  file CR=0 with a trailing-newline EOF. Scope: 6 modified + 1 untracked plan. Next: P4
  fresh reviewer, then P5 report. Tree left dirty — nothing committed (standing convention).
- 2026-12-25 — P4 fresh reviewer (read-only subagent, no shared context) → verdict **CLEAN**,
  zero findings. All 10 checks re-derived against the tree (CI config, schemas, scripts, test
  sources), not the devlog/plan: two-tier :20 (gradle = comments only; docs-gate runs
  check-docs.sh; R6 schema-driven; R7 8/8/8; Avro preserved); :16 split (required = 9,
  causationId optional, tenantId sentence preserved); :14 honest (EventContractTest reads
  committed fixtures, no live-producer-output test); events/README prose-only (table untouched);
  openapi :4 wiring confirmed; asyncapi untouched; devlog +10/-7 matches diffstat; CHANGELOG
  anchor resolves (check-links exit 0); corruption/bytes clean (CR=0, EOF newline, diff --check
  exit 0); scope respected (root README/AGENTS untouched); fresh gate PASS. No fix-forwards.
  P5 report delivered (RU, acceptance table). Task COMPLETE — tree left dirty for review;
  commit/push/merge awaits the explicit user command (standing convention).
- 2026-12-25 — SCOPE EXPANSION (user command «исправь тоже», quoting the follow-up note about
  the two root instances): the user authorized fixing root `README.md:363` + root
  `AGENTS.md:101` (invariant 11) — the same-class CI-claims initially recorded as observations.
  This expands D2 beyond `contracts/` to the two root files; the protected root `AGENTS.md`
  edit carries the user's explicit authorization. Both applied parent-performed:
  `README.md:363` "checked in CI" → "checked by the local `check` gate (CI verifies its
  shape)"; root `AGENTS.md:101` invariant 11 "OpenAPI in CI" → "OpenAPI contract checked by
  the local `check` gate (CI verifies its shape)" — a wording clarification preserving the
  invariant's requirement (no ADR owed; not an invariant change). Content diffstat now
  +12/-9 across five files (three contracts +10/-7, two root +2/-2). Records updated to the
  expanded scope (devlog section: Decision / What changed / Verification / Honest limits /
  Follow-ups; this log). The CHANGELOG one-line entry + devlog heading/anchor stay stable
  (the root expansion is recorded in the devlog body; the anchor must not churn). Docs gate
  re-run fresh on the final tree.
