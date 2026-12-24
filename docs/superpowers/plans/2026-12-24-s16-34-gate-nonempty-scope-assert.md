# Plan — S16-34 check-dev-bypasses.sh: non-empty scope assertion for rules 1/2/4 + planted empty-pathspec probe

**Status:** COMPLETE — D1/D2/D3 answered (user, 2026-12-24: «1, 1, 1») and CONFIRMED per recommendation; P0-P5 all landed: implementation (WS-A), records + citation sweep (P3), review cycle closed (P4: first review CHANGES REQUIRED on the bare gate-table citations → fix → focused re-review APPROVE_WITH_NOTES, its one minor applied), P5 final battery green; flipped at this user-commanded cycle (commit/push/merge/sync), before staging.
**Task:** S16-34 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2737-2740`, P2)
**Prepared:** 2026-12-24 (skill `agentflow-sprint-execution` + `references/plan-task-analysis.md` + `references/subagent-workstream-orchestration.md`)
**Branch at execution:** `feat/s16-34-gate-nonempty-scope-assert` — create from `main` at execution time; verify with `git branch --show-current` before the first edit.

## Task (verbatim)

> ### S16-34 — check-dev-bypasses.sh: проверка непустого scope проверяемых файлов (P2)
> Действия: зарегистрировано по итогам S16-09 (отсрочено до release-gate triage S16-18 по D3=1):
> правила 1/2/4 не проверяют непустой scope проверяемых файлов — сломанный pathspec мог бы тихо
> обнулить правило, пока explicit-path self-test проходит (сегодня митигация: per-rule file counts
> печатаются на каждом прогоне; правило 3 падает на отсутствующем compose-файле) — optional
> candidate аудита. Добавить assert непустого scope на правило (нулевое число проверенных файлов =
> fail) + planted empty-pathspec probe в `--self-test`.
> Результат: тихо обнулённое правило невозможен; self-test гейта пиннит assert.
> Приёмка: `scripts/check-dev-bypasses.sh --self-test` детектит planted empty-scope probe;
> zero-file прогон падает; CI-гейт зелёный.

Sprint 16 context: registered from the S16-09 dev-bypass audit as optional follow-up candidate 4
(`docs/security/dev-bypass-audit.md:338-345`), surfaced by the S16-09 fresh-eyes review (finding #2
— the fix was deferred THERE precisely because applying it would cascade every gate-location
citation in the audit report; the S16-09 plan's execution log records that decision). Carried into
the S16-18 release-readiness review as accepted gap **G-3c** (`docs/release-readiness.md:295`,
non-blocking) and registered in the root plan by the S16-18 triage (D3=1, orchestrator-assigned id,
after S16-31, before the release gate). Dependencies: S16-09 (landed, `d6fb4e1`), S16-18 (landed).
Sibling registrations S16-32 (landed, PR #377) and S16-33 (landed, PR #378, HEAD `840a5b0`) are
unrelated surfaces — no shared files beyond the records (devlog/CHANGELOG) and the audit report's
citation sweep.

## Task nature

A small, cohesive gate-hardening artifact: one script edit (assert + planted probe), one README
sentence, one records pass with a citation re-pointing sweep. Per
`references/subagent-workstream-orchestration.md`, the «use subagents» shape is ONE implementation
child + a FRESH reviewer; records and the citation sweep stay orchestrator-owned — the sweep needs
the FINAL script line numbers, which exist only after the implementation child lands.

## Fact base (verified 2026-12-24, read-only; re-derive every citation at execution)

### The gap (verified against the script on disk)

| Fact | Value | Evidence |
|---|---|---|
| Rule 1 scope enumeration | `git ls-files -z -- apps infra scripts` → 1104 files today (1103 checked after the GATE_SELF exclusion) | `scripts/check-dev-bypasses.sh:177-179`; fresh count this session |
| Rule 2 scope enumeration | `git ls-files -z -- apps/agentflow-app/src/main apps/agentflow-mcp-lab/src/main` → 549 files | `:210-213`; fresh count |
| Rule 4 scope enumeration | `git ls-files -- infra/helm` piped through the values glob → 5 files | `:328-331`; fresh count |
| No empty-scope assert | Each scan loop resets `RULEn_CHECKED=0` and iterates stdin; zero files → zero hits → the rule passes green | `rule1_scan :155-175`, `rule2_scan :185-208`, `rule4_scan :273-326` — no post-loop scope check anywhere |
| Rule 3 already covered | Single fixed file; `[[ -f "$full" ]] || die` → exit 2 on a missing compose file | `:225` |
| The silent-zeroing mechanism is real | `git ls-files -z -- scripts/__s16-34-nonexistent-probe__` → 0 bytes, EXIT=0 (a non-matching pathspec silently yields an empty list — verified this session) | terminal probe |
| The self-test never exercises enumeration | Fixtures are fed via explicit paths per rule (`printf '...\0'`) — a broken pathspec in the real-tree wrappers would pass the self-test | `run_self_test :404-460` |
| Today's mitigation | The per-rule `files=%d` summary prints on every run (a zero scope would be visible in the logs) | `rule_summary :335-337` |
| Exit-code taxonomy | 0 — all rules pass; 1 — a violation or a self-test expectation failed; 2 — a usage error or a missing tool/scope | gate header `:52-54` |
| `usage()` prints a fixed header range | `sed -n '2,62p' "$0"` — ANY header edit MUST extend the range or `--help` silently truncates | `:82-85` |
| set -e / command-substitution constraint | The self-test calls the scans as `out="$(ruleN_scan ...)"` — a non-zero exit inside a scan aborts the WHOLE run via `set -e`; the assert must print a marker and return 0, letting the caller convert the failure | `:413,421,429,437` + `set -euo pipefail` at `:63` |
| Gate history / state | Single commit `d6fb4e1` (S16-09); 528 lines; LF; fresh normal-mode run this session EXIT=0 (rules GREEN, 4/4 planted DETECTED) | `git log -- scripts/check-dev-bypasses.sh`; session run |

### The citation cascade (why S16-09 deferred; S16-34 absorbs it)

The audit report cites the gate's line numbers; ANY insertion into the script shifts them:

| Citation site | Current text | Target |
|---|---|---|
| `docs/security/dev-bypass-audit.md:109` | `scripts/check-dev-bypasses.sh:99-107` | rule 1 pattern + allowlist |
| `docs/security/dev-bypass-audit.md:133` | `scripts/check-dev-bypasses.sh:113-117` | rule 2 patterns |
| `docs/security/dev-bypass-audit.md:391` | `scripts/check-dev-bypasses.sh:107,118,126,137` | allowlist lines |
| `docs/security/dev-bypass-audit.md:267-270` (gate table) | `:99-107`, `:151-179`, `:109-118`, `:181-213`, `:120-126`, `:215-267`, `:128-137`, `:269-331` | per-rule anchors (incl. rule 3's — it shifts too even though rule 3 is not modified) |
| `docs/security/dev-bypass-audit.md:275` | `:339-460` | self-test block |
| `docs/security/dev-bypass-audit.md:280` | `scripts/README.md:2074-2137` | README section (shifts if the README edit changes the line count) |
| `docs/security/dev-bypass-audit.md:282` | gate header `:52-54` | exit-code doc |
| `docs/release-readiness.md:295` (G-3c row) | audit `:338-345` | candidate-4 block (shifts if the audit edit changes the line count) |

Sweep discipline: re-derive EVERY `:NN` token against the FINAL tree with `grep -n` before it lands
(a citation carried in a brief or a summary is a re-derivation target, not a fact); prefer
line-count-neutral replacements (digit swaps at equal token width, same wrap) so the audit's own
line count — and the readiness row's audit citation — stay stable; verify `wc -l` of both docs
before/after. The audit's prose claims stay VERBATIM (frozen history — see the anchors table).

### Record anchors (verified 2026-12-24; re-derive empirically at landing)

| Anchor | Current state | Rule at landing |
|---|---|---|
| devlog newest-merge sibling | `## S16-33` at `docs/devlog/sprint-16-e2e-documentation-release-candidate.md:326` (PR #378 = the newest merge, HEAD `840a5b0`) | the new `## S16-34` heading goes DIRECTLY ABOVE it — re-derive the position empirically (`git log -S` for the newest task commit); never anchor to id-adjacency alone |
| devlog Contents | the `- [S16-33 ...]` entry sits directly above the `- [S16-32 ...]` entry | insert the new Contents line ABOVE the `- [S16-33` line — anchored to that ENTRY, NEVER to the first `## ` match (that is the `## Contents` heading itself) |
| CHANGELOG | `Unreleased` → `### Added` top entry is S16-33 (`CHANGELOG.md:22`) | insert the S16-34 entry ABOVE it (newest-first); terse one-line shape; the `[detailed]` anchor derived from the on-disk heading via the slugger recipe, sanity-checked against two shipped sibling anchors |
| devlog README range | `docs/devlog/README.md:7` — "S16-01 … S16-33" | bump to "S16-01 … S16-34" |
| readiness G-3c | `docs/release-readiness.md:295` — gap row with the "today's mitigation" column | in-row correction note, S16-32/S16-33 precedent shape ("— Correction (S16-34, date): resolved — ... — see devlog S16-34"); sweep the whole file for OTHER G-3c mentions (verdict text) at landing — S16-33 corrected BOTH surfaces (verdict + row) |
| audit candidate 4 | `docs/security/dev-bypass-audit.md:338-345` | FROZEN history — the claim was TRUE at writing time (unlike S16-32's candidate 2, whose claim was FALSE → correction section). NO correction section here; the resolution is recorded in the devlog + the readiness row. Only the line-number POINTERS in the audit get re-pointed (living references to current code); the prose stays verbatim |
| audit verification record | `:288` "1101/549/1/5 files" | frozen drill-time numbers — leave verbatim (the tree grew; current checked counts are 1103/549/1/5) |

### Environment (probed 2026-12-24)

| Fact | Value |
|---|---|
| Repo | `main`, clean (`git status --short` empty), HEAD `840a5b0` (PR #378 merge) |
| bash + git + grep | present — the gate's only dependencies; the gate ran green fresh this session |
| Gradle / Docker / helm | NOT needed (bash-only change; no Java surface; spotless covers Java only) — no concurrent-Gradle risk |
| actionlint | NOT needed: `.github/workflows/security.yml` stays UNTOUCHED (its job comment describes the four rules and remains accurate; the assert+probe are gate-health, not a rule change; touching the yml would drag in the actionlint verification requirement for zero benefit) |
| Gate pre-state | normal mode EXIT=0 this session (rules GREEN over the real tree, 4/4 planted violations DETECTED) |

## What is missing to execute (Definition-of-Ready gaps)

> RESOLVED 2026-12-24: gaps 1-3 answered «1, 1, 1» — D1/D2/D3 CONFIRMED per recommendation (gate sections below); gap 4 ("no hard blockers") confirmed at dispatch.

1. **D1 — assert semantics** (decision gate): scope-based (enumerated files ≥ 1) vs
   checked-count-based (post-exclusion/post-allowlist) vs a minimum expected count. Recommendation:
   scope-based — the task's failure mode is «сломанный pathspec мог бы тихо обнулить правило» (a
   broken pathspec zeroes the ENUMERATION); an all-allowlisted or GATE_SELF-only scope is a
   deliberate, visible state, not silent zeroing; a minimum count is brittle against legitimate
   tree growth and recreates the staleness class S16-33's D1=2 rejected.
2. **D2 — exit code for the empty-scope failure** (decision gate): 1 (FAIL — the task wording
   «нулевое число проверенных файлов = fail» and the script's `fail()` vocabulary) vs 2 (the
   header's existing «missing tool/scope» class, consistent with rule 3's `die`). Recommendation: 1.
   Technical constraint either way: the scan functions must NOT `die` inside themselves (the
   command-substitution + `set -e` trap above); the scan prints a marker and returns 0, the caller
   converts the failure.
3. **D3 — citation-cascade handling + doc scope** (decision gate): re-point every gate/README line
   citation in the same change (recommended — the skill's tree-wide rule; S16-09 deferred the
   CASCADE, not the fix) vs leave stale + register a follow-up (not recommended — stale pointers)
   vs force a line-count-neutral script edit (not recommended — header + 3 asserts + probe cannot
   stay neutral; the constraint would distort the artifact to protect citations D3=1 fixes
   honestly).
4. **No hard blockers.** Every fact above was verified this session against the tree; precedents
   are clear (S16-33 records shape, S16-32 in-row readiness correction, S16-09 gate design); the
   environment is sufficient (bash + git + grep; the gate's own fresh run is green).

## Decision gates (ask in chat, numbered; bare-number reply expected)

### D1 — Assert semantics — CONFIRMED: option 1 (scope-based) ← CHOSEN (user answer «1, 1, 1», 2026-12-24)

**Option 1 (RECOMMENDED) — scope-based non-empty assert.** Each of `rule1_scan` / `rule2_scan` /
`rule4_scan` counts the files it READ from stdin (the enumerated scope, before the GATE_SELF
exclusion and the allowlist); zero → the empty-scope failure fires. Rationale: the failure mode is
a broken pathspec zeroing the enumeration; the allowlist (expected EMPTY, entries require a
rationale) and the documented GATE_SELF exclusion are deliberate states, not silent zeroing.
*Consequence:* the assert never fires on a healthy tree; the summary's `files=` (checked count)
stays as the printed mitigation; rule 2's PARTIAL shrinkage (one of its two trees disappearing
while the other still feeds files) is NOT caught — recorded as a known limitation, not absorbed.

**Option 2 — checked-count-based assert.** The assert fires when `RULEn_CHECKED == 0`
(post-exclusion). *Consequence:* stricter, but conflates a deliberate allowlist decision with a
broken pathspec; the GATE_SELF-only-scope edge (scope=1, checked=0) would fail a rule working as
documented.

**Option 3 — minimum expected count.** Pin per-rule minimums (e.g. rule 1 ≥ 1000 files).
*Consequence:* brittle against legitimate growth/shrinkage; creates a bump obligation no process
owns — the same staleness class S16-33 rejected; the readiness row's «or a minimum expected
count» is an alternative, not a requirement — the task wording says non-empty.

*Verdict tree:* D1=1 (CONFIRMED — taken) → the child asserts on the stdin-enumerated count. D1=2 → the child asserts
on `RULEn_CHECKED`. D1=3 → the child pins the agreed minimums and the bump owner is recorded.
Scope-conflict rule: a verdict demanding work outside the confirmed allowlist stops the child
before any out-of-scope edit and escalates — the narrower confirmed decision wins; the
out-of-scope fix becomes a registered follow-up carrying the evidence.

### D2 — Exit code for the empty-scope failure — CONFIRMED: option 1 (exit 1 FAIL) ← CHOSEN (user answer «1, 1, 1», 2026-12-24)

**Option 1 (RECOMMENDED) — exit 1 (FAIL).** The task wording «нулевое число проверенных файлов =
fail» and the script's vocabulary (`fail()` → FAIL banner, exit 1) point here; the empty scope is
discovered DURING the run and the FAIL banner carries the remediation hint. The header's
exit-code doc gains a clause (the audit's `:52-54` citation re-points accordingly).
*Consequence:* consistent with the violation path; CI is red either way.

**Option 2 — exit 2 (ERROR / «missing scope»).** The header already documents «Exit 2 — a usage
error or a missing tool/scope», and rule 3's missing compose file dies with 2. *Consequence:*
taxonomy-consistent with rule 3, but the ERROR class was documented for pre-run preconditions;
the empty scope is a mid-run discovery and the task text says «fail».

*Verdict tree:* D2=1 (CONFIRMED — taken) → main converts the scope-failure counter into `fail` (exit 1). D2=2 → into
`die` (exit 2) + the header taxonomy note. Either way the scan functions stay
exit-0-with-marker (the set -e / command-substitution constraint).

### D3 — Citation cascade + doc scope — CONFIRMED: option 1 (re-point everything in the same change) ← CHOSEN (user answer «1, 1, 1», 2026-12-24)

**Option 1 (RECOMMENDED) — re-point everything in the same change.** P3 (orchestrator) re-derives
EVERY `check-dev-bypasses.sh:NN` and `scripts/README.md:NNN-NNN` citation against the FINAL tree
and re-points them in `docs/security/dev-bypass-audit.md` (line-count-neutral replacements
preferred; `wc -l` verified before/after), adds the one-sentence README update, and re-derives the
readiness row's audit citation (`:338-345`) after the audit edit. Candidate-4 prose stays verbatim
(frozen).
*Consequence:* one coherent changeset; no stale pointers; the cascade S16-09 deferred is absorbed
where it belongs.

**Option 2 — leave citations stale + register a follow-up.** *Consequence:* ships wrong pointers
(the skill's rule is re-point tree-wide in the same change); a follow-up for pure line drift is
churn without value.

**Option 3 — force a line-count-neutral script edit.** *Consequence:* header documentation +
3 asserts + probe cannot stay neutral without contorting the implementation; the constraint would
distort the artifact to protect citations that option 1 fixes honestly.

## Decomposition — phase table

Child count rationale: the deliverable is ONE cohesive small artifact (script assert + probe + one
README sentence). Per `references/subagent-workstream-orchestration.md`, splitting one cohesive
artifact across implementers forces contract renegotiation mid-flight — the right shape is ONE
implementation child + a FRESH reviewer; records and the citation sweep are orchestrator-owned (the
sweep needs the final script line numbers, which exist only after the implementation lands).

| Phase | Workstream | Owner | Parallel | Deliverable | Acceptance |
|---|---|---|---|---|---|
| P0 | Branch + pre-state | orchestrator | — | `feat/s16-34-gate-nonempty-scope-assert` from `main`; `git status` clean; no surviving Gradle jobs (`process_manage` list); exec bit + EOL re-verified (`git ls-files -s scripts/check-dev-bypasses.sh`) | `git branch --show-current` verified before the first edit |
| P1 | Gate answers → plan flip | orchestrator | — | D1/D2/D3 CONFIRMED; plan patched SAME turn (status line, gate headings, `← CHOSEN` rows, RESOLVED gap notes, verdict trees annotated); `grep -n 'PENDING'` zero OPEN markers (historical self-quotes classified) | living-record rule satisfied |
| P2 | WS-A — implement + gates | subagent (script+README allowlist) | sequential | the assert + marker + counter + main check (per D1/D2) in the rule1/2/4 scans; the planted empty-scope probe in `run_self_test` (BOTH modes); header docs + `usage()` range; one README sentence; gates: `bash -n`, normal EXIT=0, `--self-test` EXIT=0, scratch negative simulation | changeset ⊆ allowlist; every gate exit 0; negative simulation RED with the empty-scope message |
| P3 | Records + citation sweep | orchestrator | — | devlog `## S16-34` (above the newest-merge sibling, empirically re-derived) + Contents line (anchored to the `- [S16-33` entry) + CHANGELOG top entry (terse, slugger-derived anchor) + devlog README range → S16-34 + readiness G-3c in-row correction (+ any verdict mention) + audit citation re-pointing (script + README pointers; candidate prose verbatim) + cross-citation re-derivation | one atomic pass; anchors byte-equal; `wc -l` stable where neutrality was the goal; `git diff --check` clean |
| P4 | WS-B — fresh review | subagent (read-only) | sequential | verdict APPROVE / APPROVE_WITH_NOTES / REQUEST_CHANGES + severity-graded findings; every claim re-derived against the tree | no edits, no Gradle, no commits; parent gate numbers as CONTEXT only |
| P5 | Verdict application + final battery | orchestrator | — | findings re-derived BEFORE applying; solo gate re-runs (normal + `--self-test` + `bash -n` + negative simulation); link resolver over changed docs; `git diff --check`; CR/EOF/corruption greps; Russian report | no commit/push/merge without an explicit user command |

### WS-A brief contract (P2 — self-contained, built at dispatch time)

- Repo root `D:\Project\AI\AGENTFLOW`; task S16-34; the plan section verbatim; the D1/D2 verdicts
  as CONFIRMED decisions (the child follows the recorded decision, never re-derives it).
- VERIFIED FACTS: the fact-base tables above; every `file:line` re-derived with `grep -n` against
  disk at dispatch time (anchor hygiene — a brief citation that does not reproduce is reported by
  the child WITH the real text, never paraphrased to fit).
- Parent-owned design contract (the child implements THIS shape, not its own):
  - The assert lives INSIDE each of `rule1_scan` / `rule2_scan` / `rule4_scan` (NOT in the
    `*_over_real_tree` wrappers — the self-test must be able to probe it): count the files read
    from stdin; zero → print the empty-scope marker and return 0 (NEVER `die`/`exit` inside — the
    scan runs under command substitution in the self-test; a non-zero exit aborts the whole run
    via `set -e`).
  - Marker format (parent-owned, byte-exact in the brief): `EMPTY-SCOPE [rule N] ...` on stdout;
    the probe greps for it; the marker text must not contain review-marker tokens (rule 1 scans
    `scripts/` — the gate excludes its own path, but keep the marker clean anyway).
  - Failure propagation: a counter (e.g. `SCOPE_FAILURES`) incremented by the scan in the
    parent-shell context (normal-mode real-tree runs); the self-test probes run under command
    substitution, so the counter stays isolated there; main converts it per D2 (`fail`/`die`)
    alongside `TOTAL_HITS`/`SELFTEST_FAILED`; the `--self-test` full-mode real-tree re-assertion
    checks it too.
  - The planted probe: per rule 1/2/4, call the scan with EMPTY stdin (e.g. `< /dev/null`) and
    assert the marker is detected; log a DETECTED/FAIL line per rule; BOTH modes
    (`detect-only` and `full`) run it.
  - `usage()` prints `sed -n '2,62p'` — the header edit MUST extend the range to the new header
    end; verify the `--help` output covers the new docs.
  - Header comment: document the assert + the probe (the script is self-documenting; the header is
    the operator-facing doc).
- ALLOWLIST (the only files WS-A may edit): `scripts/check-dev-bypasses.sh`, `scripts/README.md`
  (the gate section, one sentence).
- DO-NOT-TOUCH: `docs/security/dev-bypass-audit.md`, `docs/devlog/**`, `CHANGELOG.md`,
  `docs/release-readiness.md`, `.github/workflows/security.yml`,
  `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`, the plan file, rule 3's `die` path, the allowlist arrays,
  the pattern constants.
- Exclusions (proven-broken / out-of-scope naming): partial pathspec shrinkage (one of rule 2's
  two trees disappearing while the other still feeds files) is OUT of scope — the assert catches
  FULL zeroing only; rule 3 is already covered by its `die`; no minimum-count pin unless D1=3.
- Gate discipline: every gate run foreground, output captured to a scratch log file,
  `echo EXIT=$?` on the next line, the log read — never a piped exit code. No Gradle.
- Negative simulation (the acceptance's «zero-file прогон падает» proof): copy the script to the
  scratch dir, break one pathspec (e.g. `apps` → `apps_typo`), run → expect non-zero exit + the
  empty-scope message; record the log path + exit code in the report.
- Incremental-write requirement: append each confirmed section to
  `C:/Users/andro/AppData/Local/hermes/cache/scratch/s16-34-ws-a-report.md` as it is produced.
- Report schema: files changed (paths), gate results (command + exit code per gate),
  negative-simulation result, `docs_summary_for_changelog` (one terse entry), follow-ups
  discovered.

### WS-B brief contract (P4 — fresh reviewer, no shared context)

- The diff (`git diff` + `git status --short`), the task verbatim, the plan file path, the
  invariants checklist:
  - the assert fires on zero enumerated scope for rules 1/2/4 — ALL THREE, not two;
  - the probe is detected in BOTH self-test modes and does NOT pollute the real-tree
    counters/summary (the summary's checked counts stay correct);
  - the real-tree run stays green (normal + `--self-test` EXIT=0);
  - rule 3 untouched; allowlists/patterns untouched; the GATE_SELF exclusion untouched;
  - `usage()` range correct (`--help` covers the new header);
  - the header documents the assert + probe;
  - citation sweep: every gate/README `:NN` citation in the audit re-points to the final tree;
    candidate-4 prose verbatim; the audit's frozen verification numbers verbatim;
  - records placed per the anchors table (newest-first body, Contents anchored to the ENTRY,
    range bumped, readiness in-row correction, no standalone devlog file).
- EXPECTED CHANGESET (any deviation is itself a finding): `scripts/check-dev-bypasses.sh`,
  `scripts/README.md`, `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`,
  `docs/devlog/README.md`, `CHANGELOG.md`, `docs/release-readiness.md`,
  `docs/security/dev-bypass-audit.md`, the plan file.
- Hard constraints: read-only — no file edits, no Gradle, no commits; re-derive every claim
  against the tree/code, NOT against the records under review (the devlog/CHANGELOG prose is a set
  of claims to verify, not evidence); parent gate numbers carried as CONTEXT only, marked
  "not re-derivable statically" where applicable.
- Structured output: verdict enum + severity-graded findings (file/location/issue/suggestion).

## Acceptance-criteria → evidence-path mapping

| Приёмка clause | Evidence that will demonstrate it |
|---|---|
| `scripts/check-dev-bypasses.sh --self-test` детектит planted empty-scope probe | the `--self-test` run log: per-rule «empty-scope probe DETECTED» lines + EXIT=0; the same probe fires in the normal mode's gate 5/5 (detect-only) |
| zero-file прогон падает | the WS-A negative simulation: a scratch copy with a broken pathspec → non-zero exit + the empty-scope message (log path + exit code in the report); the planted probe IS the zero-file run against the scan functions |
| CI-гейт зелёный | local fresh runs of BOTH modes on the real tree EXIT=0 (P2 + the P5 solo re-run); at PR time the `dev-bypass-gate` job (`.github/workflows/security.yml:744-770`) green via `gh run` — the commit/push/merge cycle is user-commanded, separate |

## Risks

- **Citation cascade:** ~12 line-citation sites shift; mitigated by the P3 sweep with
  line-count-neutral replacements preferred and `wc -l` verification of both docs.
- **usage() range drift:** a header edit without the range update silently truncates `--help`;
  the brief carries the exact update + a `--help` verification step.
- **set -e / command-substitution trap:** a `die` inside a scan aborts the whole self-test run;
  the design contract forbids it (marker + counter, caller converts).
- **Counter pollution:** the probe runs under command substitution (isolated) — verify the
  normal-mode summary counts are unaffected after the change.
- **Frozen-vs-living:** candidate-4 prose stays verbatim; only pointers re-point — the executor
  must not conflate the two (the S16-32 correction precedent is for FALSE-at-writing claims;
  candidate 4 was TRUE at writing time).
- **Token corruption / masking:** every file the child writes is corruption-grepped before the
  records pass; byte verification (`od -c`) for the marker strings; LF bytes + EOF newline +
  exec bit (755) re-verified at P0/P5.
- **Rule 2 partial shrinkage:** the assert catches FULL zeroing only — recorded as a known
  limitation in the devlog section (the readiness row's «minimum expected count» alternative is
  NOT chosen; D1 governs).

## Execution log

- 2026-12-24 (analysis session): task located at plan:2737-2740; registration lineage traced
  (audit candidate 4 `docs/security/dev-bypass-audit.md:338-345` ← S16-09 WS5 review finding #2
  (deferred: the citation cascade) ← S16-18 D3=1 → root plan → readiness G-3c `:295`). Gap
  verified against the script on disk (no post-loop scope check in the rule1/2/4 scans; rule 3
  `die` at `:225`; the self-test feeds explicit paths; `usage()` fixed range `:82-85`).
  Silent-zeroing mechanism proven: `git ls-files` with a non-matching pathspec → 0 bytes,
  EXIT=0. Scope counts fresh: enumerated 1104/549/1/5 (checked 1103/549/1/5). Citation sites
  inventoried (audit :109/:133/:391 + gate table :267-275 + :280/:282; readiness :295). Record
  anchors verified (devlog S16-33 section :326 = newest-merge sibling; CHANGELOG top :22; devlog
  README range :7). Environment probed: bash+git+grep present, gate fresh EXIT=0, no
  Gradle/Docker/helm needed, security.yml stays untouched (no actionlint). Classification: no hard
  blockers; gates D1/D2/D3 recorded PENDING with recommendations and option tables; the plan
  written. Next: user answers D1/D2/D3 → patch the plan to CONFIRMED (living-record rule) → P0
  branch → dispatch WS-A.
- 2026-12-24 (execution session): D1/D2/D3 answered «1, 1, 1» — all CONFIRMED per recommendation;
  plan flipped this turn (status line, gate headings, verdict-tree annotations, RESOLVED gap note —
  living-record rule). P0: branch `feat/s16-34-gate-nonempty-scope-assert` created + verified
  (`git branch --show-current`); pre-state re-verified fresh — normal EXIT=0 (files=1103/549/1/5,
  hits=0, 4/4 planted DETECTED), --self-test EXIT=0 (real 1m25s — ~85s per full run on this host,
  never chain two runs in one short command); gap demo: untracked scripts/ copy with all three
  rule-1 pathspecs broken (`apps infra scripts` → `apps_typo infra_typo scripts_typo`) →
  GAPDEMO_EXIT=0 with `rule 1: files=0` printed yet the gate PASSED — the silent-zeroing gap
  demonstrated end-to-end (log: scratch s16-34-gapdemo.log); copy removed, tree clean. Negative-sim
  shape settled: ROOT is script-dir-based (:66), so the sim copy lives untracked inside scripts/
  (invisible to `git ls-files`, ROOT resolves to the repo) and ALL THREE pathspecs must break
  (breaking only `apps` still enumerates infra/scripts → non-zero scope → the assert never fires).
  WS-A dispatching (self-contained brief; allowlist = scripts/check-dev-bypasses.sh + one README
  sentence; D1=1 scope-based stdin-enumerated count, D2=1 exit 1 mirroring the FAIL banner idiom;
  marker `EMPTY-SCOPE [rule N]`; global SCOPE_FAILURES; scans never die inside — set -euo +
  command-substitution trap). Next: WS-A report → tree cross-check → P3 records + citation sweep
  (orchestrator) → P4 fresh reviewer.
- Dispatch receipt (2026-12-24): delegation batch `deleg_f03aa5ce`, child `sa-0-dd77fc8b` (WS-A),
  live transcript `delegation/live/deleg_f03aa5ce/task-0.log`; background mode — completion
  re-enters the conversation as a new message; the orchestrator does not poll the transcript.
- 2026-12-24 (P2 verification + P3 records, orchestrator): WS-A returned all-green; parent
  verification first (the report is a set of claims, not facts): HEAD `840a5b0` unmoved, tree =
  the two allowlist files + this plan only, nothing committed; semantic diff read against the
  contract (scoped counter after the -n guard and before the GATE_SELF/allowlist filters in all
  three scans; marker bytes exact; globals initialised once; scans never exit non-zero — marker +
  return 0 under command substitution; both verdict paths convert SCOPE_FAILURES into exit 1 via
  the banner idiom; probe loop for rules 1/2/4 before the full-mode branch; usage range
  `2,69p` = the real header end); bytes verified (CR=0 both files, EOF \n, mode 100755, zero
  corruption stars). Parent gate re-runs (fresh, this session): `bash -n` EXIT=0; normal EXIT=0 —
  files=1103/549/1/5, hits=0 all, 4/4 planted + 3/3 empty-scope probes DETECTED, PASS;
  `--self-test` EXIT=0 — 4/4 + 3/3 DETECTED, real-tree GREEN, PASS; negative simulation
  (independent untracked copy under scripts/, rule 1's pathspec directory args ALL broken —
  `apps infra scripts` → `apps_typo infra_typo scripts_typo`, per the note above: breaking only
  `apps` still enumerates infra/scripts): EXIT=1 with `EMPTY-SCOPE [rule 1]` + `FAIL (empty scope
  on rules: 1)`, copy removed, tree clean; `--help` prints the full header; `git diff --check`
  clean. P3 records (one python pass, gates before write, em-dashes via chr(0x2014)): devlog
  `## S16-34` section at :327 (directly above the newest-merge sibling S16-33, between S16-15 and
  S16-33 — empirical `git log -S` re-derivation, never id-adjacency) + Contents line at :20
  (above the `- [S16-33` entry; the file is NOT top-sorted — the first `## S` match is S16-05, the
  recorded pitfall); slugger sanity-checked against the two shipped sibling anchors (S16-33,
  S16-32) before the fresh anchor was trusted; CHANGELOG entry at the top of Unreleased/Added
  (len 550, id exactly once; classification: Added — Unreleased carries no Security subsection,
  S16-09 gate precedent); devlog README range :7 → S16-01 … S16-34 (the "]" in the awk view was
  the printf artifact — the line carries no closing bracket); readiness G-3c :295 in-row
  correction note (G-3b precedent shape; whole-file G-3c sweep: the row is the ONLY mention — no
  verdict-text surface, unlike S16-33); audit six-citation re-point (`:114-122`, `:128-132`,
  `:372-512`, `:59-61`, `:122,133,141,152`, README `:2077-2143` — the old README anchor
  `:2074-2137` was stale before this task; the heading sits at :2077) with candidate-4 prose +
  frozen numbers verbatim and the line count unchanged (425). Cross-citation sweep: every other
  devlog/CHANGELOG/readiness line citation in the tree is frozen history (ADR-002:85, plan files,
  devlog sections, completed-review evidence) — the S16-33 precedent left readiness:74 and
  ADR-002:85 un-re-pointed under an equivalent shift, so no action; the readiness row's audit
  citation (`:338-345`) stays valid (line-count-neutral audit edit). Post-write readback:
  placement by neighbour greps (not hunk counts — the recorded rule), id-order checks, anchor
  byte-equality, corruption/CR scan on all five record files (the one devlog `***` hit at :221 is
  the pre-existing legitimate threat-model masker mention in the S16-11 section (heading :207 —
  reviewer clarification) — not this
  change), EOF \n on all five, devlog 1025→1049 (+24 = 23 section + 1 Contents). Next: P4 fresh
  reviewer.
- P4 dispatch receipt (2026-12-24): delegation batch `deleg_1e4dfa3c`, child `sa-0-a8088279`
  (fresh independent reviewer, read-only; the brief carries the expected tree snapshot — branch
  `feat/s16-34-gate-nonempty-scope-assert`, HEAD `840a5b0`, seven modified files + one untracked
  plan, zero commits — and the full re-derivation checklist incl. the slugger byte-equality and
  the ~85 s/run timing pitfall); background mode — the verdict re-enters the conversation as a new
  message; the orchestrator does not poll.
- 2026-12-24 (P4 review + fix, orchestrator): the fresh independent reviewer (batch
  `deleg_1e4dfa3c`, child `sa-0-a8088279`, 639 s) re-ran ALL gates itself (bash -n 0; normal 0 —
  1m43s, files=1103/549/1/5, 4/4 + 3/3 DETECTED; --self-test 0; negative sim 1 with the marker +
  FAIL banner; --help full) and verified the script semantics, the records, the slugger
  byte-equality and the byte hygiene — verdict CHANGES REQUIRED with ONE MAJOR: the audit gate
  table (:267-270) still carried 8 HEAD-era line citations. Root cause: the table uses BARE `:NN`
  tokens (no file prefix) — the P3 sweep grepped `check-dev-bypasses.sh:[0-9]` and missed them;
  the bare `:113-117` at :183/:356 are legitimate check-helm-kafka.sh citations (reviewer
  clarification — untouched). HEAD-era semantics re-derived from `git show HEAD`: every scan
  citation = separator comment → wrapper end (rule 1 :151-179, rule 2 :181-213, rule 3 :215-267,
  rule 4 :269-331); the constants citations = comment → `RULE_N_ALLOWLIST`. Fix applied (audit
  only, line-count neutral, 425 kept): scan tokens re-pointed to the faithful final-tree ranges —
  rule 1 `:166-200` (sep :166 → wrapper `}` :200), rule 2 `:202-240`, rule 3 `:242-294` (wrapper
  one-liner :294 — exact structural parallel), rule 4 `:296-364`; constants tokens `:114-122`,
  `:124-133`, `:135-141`, `:143-152` (+15 offset — consistent with the prose re-points). The
  reviewer's suggested scan-function-only ranges (:170-196 etc.) were NOT used — they would
  silently narrow the citation scope; the separator→wrapper mapping preserves it. Lesson recorded:
  a citation sweep must grep for bare `:NN` tokens too, not only prefixed ones (table cells carry
  bare tokens). Post-fix verification: all 8 new tokens present exactly once, all 8 stale tokens
  absent, candidate-4 prose + frozen `1101/549/1/5` verbatim vs HEAD, the six P3 tokens intact,
  audit 425 lines, CR=0, `git diff --check` clean, HEAD `840a5b0` unmoved, tree = the expected
  7+1 set. Focused re-review dispatched for the verdict update.
- 2026-12-24 (session resume + P4 re-dispatch + P5 battery, orchestrator): session resumed with the tree exactly as P4 left it — branch `feat/s16-34-gate-nonempty-scope-assert` verified, HEAD `840a5b0` unmoved, the expected 7-modified + 1-untracked set, zero commits; the P4 fix re-confirmed on disk first (all eight re-pointed audit tokens present, zero HEAD-era tokens, audit 425 lines). The focused re-review dispatched at the end of the previous session did NOT survive the session end (`delegate_task list` empty, no verdict message ever entered the conversation), so it was RE-DISPATCHED: batch `deleg_cef9235d`, child `sa-0-ce2c2baa` (read-only; scope = the audit gate-table fix + changeset static health; the dynamic battery runs here in parallel; the brief carries the transient negsim-copy exception). P5 final battery (fresh solo re-runs this session; logs under the native scratch dir `s16-34-p5-*.log`): `bash -n` EXIT=0; `git diff --check` EXIT=0; exec bit 100755; `--help` EXIT=0 and covers the new header (`2,69p` = the real header end — line 69 is the last comment line, line 70 `set -euo pipefail`; the S16-34 paragraph and the exit-1 clause print); normal mode EXIT=0 — files=1103/549/1/5, hits=0 all, 4/4 planted + 3/3 empty-scope probes DETECTED, PASS; `--self-test` EXIT=0 — same DETECTED set, real tree GREEN, PASS; negative simulation (untracked copy under `scripts/`, rule 1's three pathspec args ALL broken `apps infra scripts` → `apps_typo infra_typo scripts_typo`) EXIT=1 with `EMPTY-SCOPE [rule 1]` + `FAIL (empty scope on rules: 1)`, copy removed, tree back to the expected set; byte hygiene CR=0 + EOF newline on all eight files; corruption scan: two star-pattern hits, both classified legitimate (the pre-existing S16-11 masker description at devlog :221; this plan file's own execution-log self-quote); link resolver over the seven changed docs: 458 relative links, 0 broken. Records spot-check: devlog `## S16-34` heading at :327 directly above the sibling `## S16-33` (:350); Contents line :20 above the `- [S16-33` entry; CHANGELOG top Unreleased/Added entry S16-34 with the anchor byte-equal to the Contents anchor; devlog README range :7 = S16-01 … S16-34; audit gate table carries the eight re-pointed tokens and zero HEAD-era tokens. Script semantics re-derived from the diff (unchanged since WS-A): scoped counter after the `-n` guard and before the GATE_SELF/allowlist filters in all three scans; marker + return 0 under command substitution; probe loop in both self-test modes; both verdict paths convert SCOPE_FAILURES into exit 1. Next: the reviewer verdict re-enters as a new message → re-derive any findings against the tree before applying → final Russian report; no commit/push/merge without an explicit user command.
- 2026-12-24 (P4 verdict + P5 application, orchestrator): the re-dispatched focused reviewer (batch `deleg_cef9235d`, child `sa-0-ce2c2baa`, 588 s) returned APPROVE_WITH_NOTES — all nine checklist items verified against the disk tree: the eight re-pointed tokens faithful under the separator→wrapper-end mapping (HEAD-era semantics re-derived from `git show HEAD:scripts/check-dev-bypasses.sh`); zero HEAD-era tokens (including the `:339-460`, `:2074-2137`, `:52-54` and allowlist-line forms); the six earlier re-points intact; candidate-4 prose (:338-345) + the frozen 1101/549/1/5 numbers verbatim vs HEAD; audit 425 lines; script statics (assert in all three scans with `scoped` counted before the exclusion/allowlist filters, marker pure ASCII, scans return 0, probe loop before the mode branch = both modes, `SCOPE_FAILURES=0` at :90, both verdict paths convert to exit 1, usage range `2,69p` = the real header end, `bash -n` OK, diff +69/-6 with the detect/allowlist logic untouched); records placement + anchor byte-equality; byte hygiene on all seven changed files; the `security.yml:744` citation consistent. The dynamic battery was deliberately not re-run by the reviewer (constraint) — the orchestrator's fresh battery (previous entry) covers it. Findings disposition — MINOR: the audit:78 prose-form README pointer «lines 2074-2137» (pre-existing drift; the same class as the re-pointed token-form twin at :280; missed by both sweeps because the greps were form-limited) — re-derived first (:78 text confirmed; README heading :2077, section end :2143, next heading :2145; the stale range occurs exactly once in the audit), then APPLIED as the same-width digit swap 2074→2077 / 2137→2143 (audit stays exactly 425 lines; the readiness G-3c audit citation `:338-345` remains valid); the devlog S16-34 verification bullet updated with the seventh re-point in the same diff. INFO x2: the audit:260 «528 lines» size claim (HEAD script = 528, final = 591 — verified; historical landing size, the living pointers carry the currency) and the audit:282-284 exit-1 summary omitting the empty-scope cause (pre-S16-34 summary; the plan froze the audit prose; the cited header lines + devlog + the readiness correction note carry the full semantics) — both classified FROZEN PROSE per the plan's freeze rule, no action, recorded here. Post-fix verification: audit 425 lines, :78 = «lines 2077-2143», zero occurrences of the stale range; CR=0 + EOF newline on both edited files; `git diff --check` EXIT=0; zero corruption stars on the edited lines; the devlog stays 1049 lines (line-for-line replacement). The review cycle is complete — implementation, records and the verdict application all landed; the tree awaits the explicit user command for commit/push/merge.
