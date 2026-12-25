# Plan — S16-37 ADR register currency: the superseded ADR-012 status row and the .gitignore python-artifact entry

**Status:** D1 CONFIRMED (D1=2). IMPLEMENTATION COMPLETE — P0–P4 done. Fresh reviewer verdict
PASS (8/8 claims confirmed, 3/3 acceptance criteria met, scope exact: 7 files + plan file,
nothing staged, no ADR/AGENTS/contract/script/infra/build file touched, docs gate green,
corruption/whitespace clean; 1 NOTE = pre-existing `(P2)`-suffix convention split, no action).
P5 report delivered. Commit/push/merge/sync cycle AUTHORIZED by user command (2026-12-25) and
executing on feat/s16-37-adr-register-gitignore; the plan file rides this commit (repo
convention). A follow-up `docs(plans):` close PR will mark this record COMPLETE at the merge
commit (flagged in the report, not folded into this PR).
**Task:** S16-37 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2754-2758`)
**Prepared:** 2026-12-25 (skill `agentflow-sprint-execution` +
`references/plan-task-analysis.md` + `references/subagent-workstream-orchestration.md` +
`references/changelog-ordering.md`)
**Branch at execution:** `feat/s16-37-adr-register-gitignore` — create from `main` at
execution time; verify with `git branch --show-current` before the first edit.
**Predecessor:** S16-19 (`docs/superpowers/plans/2026-12-24-s16-19-docs-verification-gate.md`,
merged) — registered this task: devlog
`docs/devlog/sprint-16-e2e-documentation-release-candidate.md:375` (frozen record) and the
living baseline note at `docs/documentation-checklist.md:100`.

## Task (verbatim)

> ### S16-37 — ADR register status-row fix (ADR-012) and the .gitignore __pycache__ entry (P2)
> Контекст: зарегистрировано по итогам ревью S16-19 (2026-12-24): (1) строка реестра
> `docs/adr/README.md:30` для ADR-012 стоит в статусе `Accepted`, тогда как заголовок файла
> `ADR-012-local-tenant-default-bypass.md:3` — `Status: Superseded by ADR-026 (2026-11-29)`:
> пропущен шаг 3 конвенции `docs/adr/README.md:108-118` (в реестре статус → `Superseded` +
> `→ ADR-026` в ячейку заголовка); шаги 1–2 конвенции выполнены (у ADR-026 есть
> `Supersedes: ADR-012` на :7, маркер superseded стоит у ADR-012). Предмет security-adjacent —
> ADR-012 описывает tenant-isolation bypass (local-skeleton default `agentflow.local.tenant-id`
> / `agentflow.local.actor`), а изоляция арендаторов — инвариант №1: читающий только реестр
> может принять bypass за актуально утверждённую практику вместо bounded-решения по ADR-026.
> (2) В `.gitignore` (59 строк) нет записей `__pycache__/` / `*.pyc`: при импорте python-модулей
> (не запуске как скрипт) CPython оставляет `__pycache__/` рядом с исходниками — untracked
> residue в `git status` и риск утащить `.pyc` в индекс через `git add -A`. Гейт S16-19 residue
> не производит (`check-docs.sh:157` вызывает `check-links.py` как скрипт).
> Действия: привести строку реестра ADR-012 к конвенции (статус `Superseded` + `→ ADR-026` в
> title cell); добавить в `.gitignore` `__pycache__/` и `*.pyc`. Изменения тривиальные, но
> лежат вне allowlist S16-19 (дисциплина «один PR — одна проблема») — поэтому отдельная задача.
> Результат: реестр ADR согласован с файлами-носителями; python-артефакты не создают
> untracked-шума.
> Приёмка: статус ADR-012 в реестре = `Superseded` с `→ ADR-026`; ручная проверка «status-column
> currency» (`docs/documentation-checklist.md` §3) не имеет известных хитов; `git check-ignore`
> на тестовом пути `__pycache__` exit 0.

## Task nature

A **docs-currency + repo-hygiene** task, not a feature. Two registered divergences, both
re-verified against the tree this session (F1, F5): the ADR-012 register row was never brought
to convention step 3 (the ADR file itself and the successor are already correct — F2, F3), and
`.gitignore` carries no python-artifact entries (F5). The task's own Приёмка pulls in a third
surface beyond the two Действия files: the §3 known-hit note
(`docs/documentation-checklist.md:100`) states in the PRESENT tense that the row "still reads
`Accepted`" — that claim goes stale the moment the fix lands, and the acceptance clause
"§3 не имеет известных хитов" names the check whose recorded baseline is that very note. The
note is a living verification-checklist surface (its "Re-derived as of …" shape is explicitly
re-derivable), so it is re-derived in the same change (F7). No protected file is touched
(`docs/adr/README.md`, `docs/documentation-checklist.md`, `.gitignore` are not agent-instruction
files — contrast S16-36), so no consent gate exists. Docs-only: no Gradle, no Docker, no
network anywhere in the chain.

## Fact base (verified 2026-12-25, read-only; re-derive every citation at execution)

### F1 — The stale register row (byte-exact, `docs/adr/README.md:30`)

```text
| [`ADR-012`](ADR-012-local-tenant-default-bypass.md) | The local-skeleton tenant default is a documented, removable tenant-isolation bypass | 2026-11-02 | S03-13 / S03-14 / S04-05 / S04-10 | Accepted |
```

The register carries 35 rows (`:19-53`, checklist :82); row 30 is ADR-012. Line bytes verified
with `od -c` (LF endings, no CR). This is the task's target line.

### F2 — The ADR-012 file header is already correct (convention steps 1–2 done)

`docs/adr/ADR-012-local-tenant-default-bypass.md:3`:
`- **Status:** Superseded by [`ADR-026`](ADR-026-tenant-context-http-edges.md) (2026-11-29).`
plus the `Superseded by:` field at :9. The file is a historical record — an accepted/superseded
ADR file is never rewritten (convention invariant, `docs/adr/README.md:122-123`). NO edit here.

### F3 — The successor ADR-026

`docs/adr/ADR-026-tenant-context-http-edges.md:7`:
``- **Supersedes:** `ADR-012` (the `agentflow.local.tenant-id` / `agentflow.local.actor` default).``
Status `Accepted`. The successor side of the convention is complete.

### F4 — The marking convention (`docs/adr/README.md:108-123`)

Step 3 (`:117-118`): "In this register, change the row's **Status** to `Superseded` and add
`→ ADR-NNN` to the title cell so a reader sees the replacement at a glance." Statuses section
(`:69-74`): "The register marks it `Superseded` with the successor's ID in the title cell."
Invariant (`:122-123`): "an accepted ADR is never rewritten, and a superseded record always
resolves to its successor." The row edit IS the convention's own step 3 — the register's
"rows never change" note is explicitly overridden for superseded rows (`:116-118`). The arrow
is the literal glyph `→` (U+2192), plain text in the title cell (the convention says "the
successor's ID", not a link — and a plain-text cell adds no link for the resolver to check).

### F5 — `.gitignore` state (byte-exact)

59 lines, LF endings, EOF byte `\n` (od-verified: `.superpowers/\n`). Zero `__pycache__` /
`*.pyc` entries (grep exit 1). `git check-ignore scripts/__pycache__/x.pyc` → exit 1 (not
ignored today). No tracked `*.pyc` / `__pycache__` file (git ls-files count 0). Five tracked
`.py` files under `scripts/` (`check-links.py`, `create-test-users.py`, `generate-demo-pdfs.py`,
`get-user-token.py`, `check-waivers.py`). Sections use `# ---- Name ----` headers; no Python
section exists. Last section: "Plan-execution workspace (SDD ledger/briefs scratch)"
(`:58-59`, entry `.superpowers/`).

### F6 — Status-column sweep re-derivation (35 rows, 2026-12-25)

Bullet-parse of every register row vs every ADR file header: 35 rows; true mismatches = 1
(ADR-012: register `Accepted` vs file `Superseded`). ADR-009 and ADR-014 carry a YAML
frontmatter `status: Accepted` (no `- **Status:**` bullet) — the status VALUE agrees with the
register; the format divergence is pre-existing and outside this task. The 2026-12-24
re-derivation baseline (checklist :100) counted exactly ONE known hit, which pins the
established interpretation of the §3 check: status-VALUE agreement, frontmatter included.
After the F1 fix, a frontmatter-aware sweep yields 0 known hits.

### F7 — The checklist §3 note (living surface, `docs/documentation-checklist.md:98-100`)

`:98` heading: `### Manual — status-column currency`. `:100` (current, verbatim):

```text
Compare each register row's Status against the ADR file's own `**Status:**` header; they must agree. Re-derived as of 2026-12-24 this check has one known hit: the ADR-012 register row (`docs/adr/README.md:30`) still reads `Accepted` while the ADR file header (`docs/adr/ADR-012-local-tenant-default-bypass.md:3`) reads `Superseded by ADR-026` — a pre-existing inconsistency outside S16-19's allowlist, recorded here so the check has a concrete baseline — registered as follow-up S16-37 (root plan, after S16-36).
```

After the F1 fix, "still reads `Accepted`" is false — the note is re-derived in the same change
(acceptance clause "§3 не имеет известных хитов" + the stale-claim sweep rule: live references
citing the divergence as open go stale the moment it lands). The `:96` worked example cites the
ADR FILE header (immutable) — stays true, no edit. The `:98` heading stays. File is 170 lines;
`:100` is replaced in place (line count unchanged).

### F8 — The residue generation path (synergy)

`scripts/check-docs.sh:157` runs `check-links.py` AS A SCRIPT (`"$PY"
"$script_native/check-links.py"`) — script execution leaves no `__pycache__` next to the
source. The slugger recipe (importlib `exec_module` on `scripts/check-links.py` — `github_slug`
at :136, `__main__` guard at :297) DOES write `scripts/__pycache__/`. So this task's own
verification tooling produces exactly the artifact the task ignores: after the F5-style fix
lands, that residue is invisible to `git status` (that invisibility is acceptance clause 3's
proof); the residue is still `rm`'d before the final status check per the residue-check
convention.

### F9 — Records state (devlog / CHANGELOG / index)

- Devlog `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` (1123 lines):
  newest-merge section = S16-36 at `:330` (merged via PR #383, HEAD `7dbeddc`); the new
  `## S16-37` section goes directly ABOVE it — position re-derived empirically at landing
  (`git log -S '<heading fragment>' -- <devlog>` for the newest task commit, then
  `git show <sha> -- <devlog> | grep '^@@'`). Contents: the S16-36 line sits at `:20` — the
  new Contents line goes above it, anchored to the adjacent `- [S16-36` line; the first `^## `
  match in the file is the `## Contents` TOC heading itself (`:5`) — never anchor to it. No
  "End of Sprint" footer exists (grep: none) — nothing to sweep there. The S16-35 section sits
  at `:377` (the body is island-sorted by merge history — existing order is preserved, never
  reshuffled).
- `docs/devlog/README.md:7` range line: `— S16-01 … S16-36` → `— S16-01 … S16-37` (highest
  landed id; the ellipsis is U+2026, preserved byte-for-byte).
- `CHANGELOG.md`: `## Unreleased` at `:18`, only `### Added` at `:20`; top entry = S16-36
  (`:22`). Classification decision: F10.
- Plan-file precedent: `docs/superpowers/plans/2026-12-25-s16-36-contracts-docs-accuracy.md`
  — structure template; this file follows its shape.

### F10 — CHANGELOG subsection classification (decision recorded)

`references/changelog-ordering.md` rule: choose the subsection by the nature of the change
(defect fix → Fixed), BUT "when the nature-matching subsection does not exist under
`## Unreleased`, do not create one mid-task — place under the subsection the nearest precedent
for that change class used … and record the classification decision in the plan log."
Unreleased carries only `### Added`; the nearest precedent for the docs-accuracy class is
S16-36 under `### Added`. DECISION: `### Added`, top of section (above `:22`), terse one-line
shape; the decision is recorded here. (S16-36's own plan anticipated a Changed/Fixed
subsection; the shipped tree placed it under Added — the tree is truth.)

### F11 — S16-38 id availability

`grep -c 'S16-38' AGENTFLOW_ARCHITECTURE_AND_PLAN.md` → 0 — free if D1=3 wants a registered
follow-up. (The id-availability check is re-run at registration time, per the rule.)

### F12 — Environment

`main`, clean tree, HEAD `7dbeddc` (merge of PR #383, verified 2026-12-25). Branch at
execution: `feat/s16-37-adr-register-gitignore`. No protected file is touched — contrast
S16-36. Docs-only tier: no Gradle, no Docker, no network; `check-docs.sh` runs in seconds
(S16-36 measured: exit 0, R1=2786 matches). Standing convention: NEVER commit/push/merge
without an explicit user command — the tree stays dirty after P4; acceptance needs no push
(local verification only).

### F13 — Registration records (predecessor S16-19)

Devlog `:375` (frozen, verbatim): "**Registered follow-ups.** … S16-37 — ADR register
status-row fix (ADR-012 `Accepted` vs `Superseded by ADR-026`) + the `.gitignore`
`__pycache__` entry; registered in the root plan after S16-36, before the release gate
(post-review addition to the same change, user-approved 2026-12-24; the id-availability check
re-run at registration: free)." Checklist `:100` carries the living baseline note (F7). Root
plan `:2754-2758` carries the task definition.

### F14 — Byte/encoding discipline

U+2192 (`→`) enters the register row and the checklist note; U+2014 (`—`) already occurs in
both files; U+2026 (`…`) in the devlog README range line. Generated content: assemble
non-ASCII via `chr()`/literals inside splice scripts and verify with `od -c` after every edit
(token-corruption quirk — `***`/`...` scan scoped to ADDED lines, hits classified before any
"fix"). LF preservation: python writes with `newline=''`; CR count 0 per file
(`tr -cd '\r' | wc -c` — byte-level, never a shell grep); EOF = last content line + exactly
one `\n` (`tail -c 1 | od -c`).

## Sweep inventory — every surface carrying the ADR-012-status claim (frozen-vs-living)

| Surface | Claim | Classification / verdict |
|---|---|---|
| `docs/adr/README.md:30` | Register row status `Accepted` | **Living — FIX (the task)** → `Superseded` + `→ ADR-026` |
| `docs/documentation-checklist.md:100` | §3 known-hit note ("still reads `Accepted` … registered as follow-up S16-37") | **Living — UPDATE in the same change** (acceptance clause + stale-claim sweep rule; F7) |
| `docs/documentation-checklist.md:96` | Worked example citing the ADR-012 file header | Still true (file header immutable) — no edit |
| `docs/devlog/sprint-16-…md:375` | S16-19 registration record | **Frozen history** — verbatim, never touched |
| `docs/documentation-checklist.md:162-170` | Known observations (b)/(c) — contracts wordings | **Frozen S16-19 snapshot** ("recorded, not fixed by S16-19") — untouched; the resolutions (S16-36 landed) are recorded by S16-36's own devlog section |
| Root plan `:2754-2758` | Task text describing the divergence | Frozen record — untouched |
| `docs/AGENTS.md:33` | "A superseded ADR is not deleted — it gets a link to its successor" | Convention description — still true; protected file; no edit |
| `docs/adr/ADR-022-…md:32` | "(invariant 1, `ADR-012`)" citation | Chain resolves via supersession (ADR-012 header → ADR-026; the register will show `Superseded`); ADR files are historical — no action |
| `docs/README.md:42-62` | ADR file tree stops at ADR-024 (11 record files missing) | **Living but out of task scope** — D1 finding (ii) |
| ADR-009 / ADR-014 headers | YAML-frontmatter `status:` format (values agree) | Format divergence — D1 finding (i); the basis clarification lands via the §3 note update |

## Gaps blocking execution as written

| # | Kind | Gap |
|---|---|---|
| G1 | **Decision gate D1** | Sweep-findings scope: (i) ADR-009/ADR-014 frontmatter header format (values agree; the basis clarification lands via the §3 note; the format divergence itself touches accepted ADR files); (ii) `docs/README.md:42-62` ADR tree stops at ADR-024 — 11 record files (ADR-025…ADR-035) missing from the index tree. Fix vs record vs register. Blocks the implementation SCOPE only — the core task (F1 row + F5 entries) is unaffected. **RESOLVED (D1=2, user, 2026-12-25): also fix (ii) in-task — the 11 tree rows are parent-drafted (contract item 8), prefix/glyph bytes derived programmatically from the ADR-024 sibling line; (i) stays an observation.** |
| G2 | Verification constraint (recorded, not a blocker) | Line-anchor drift (every `file:line` is a 2026-12-25 reading — P0 re-derives); U+2192/U+2014/U+2026 byte handling (F14); LF/EOF discipline; slugger residue (`scripts/__pycache__` — rm'd per convention, and ignored after the fix lands — F8); docs-only tier — no build gate exists, verification = fresh `check-docs.sh` (log file + `echo EXIT=$?`, absolute native path, never a pipe) + `check-links.py <explicit changed files>` + `git diff --check` + byte checks; never claim a build ran. |
| G3 | Standing convention (recorded) | No commit/push/merge without an explicit user command; the tree stays dirty after P4; acceptance needs no push (local verification only). |

**No hard blockers.** The only gate is a scope decision with a recorded recommendation and a
pre-written verdict tree (§Decisions, §Verdict tree). Everything else is verified fact.

## Decisions — PENDING (chosen options marked `← CHOSEN` once answered)

### D1 — Sweep-findings scope (recommended: 1)

1. **Record as observations (recommended).** Findings (i) and (ii) land in the devlog
   section's Follow-ups/Honest limits + this plan's execution log; no in-task fixes.
   Rationale: one PR = one problem — the task's Действия define the scope exactly (register
   row + gitignore entries); (ii) is an index-file scope expansion (`docs/README.md` is a
   navigation index — a third artifact class); (i)'s practical risk (a future §3 checker
   false-flagging the frontmatter files) is already defused by the basis clarification in the
   §3 note update (F7). S16-38 is free (F11) if a follow-up is wanted later. ← RECOMMENDED
2. **Also fix (ii) in-task.** Add the 11 missing ADR rows to the `docs/README.md` tree.
   Index-file scope expansion beyond the task text; the tree block is column-aligned — rows
   must be derived programmatically from a sibling line (connector-glyph index, never
   hand-counted spaces — changelog-ordering rule). (i) stays an observation. ← CHOSEN (D1=2, user, 2026-12-25)
3. **Register follow-up task(s).** S16-38+ registered in the root plan after S16-37, before
   the release gate (S16-19 registration shape; id-availability re-checked at registration —
   F11); the registration ships in the same change; devlog + CHANGELOG mention it. Most
   overhead; only if the findings are judged worth tracking beyond observations.

## Verdict tree (pre-written; the executor follows the recorded branch)

- **D1=1 (recommended — not chosen)** → P1 covers the three contract files only; the observations are
  recorded in P2's devlog section (Follow-ups) and this plan's execution log. No other file
  is touched.
- **D1=2 (CONFIRMED — user, 2026-12-25)** → P1's allowlist gains `docs/README.md`; the parent drafts the 11 tree rows
  (column-aligned, programmatic derivation from a sibling line); P2/P3 unchanged plus tree
  verification (the rows are plain text — no links for the resolver; `check-links.py` still
  runs over the changed file set).
- **D1=3 (not chosen)** → P2 gains the root-plan registration (S16-38 task shape after S16-37, before the
  release gate) + the devlog/CHANGELOG mention of the registration; P1 unchanged.
- **Scope-conflict rule (all branches):** when a verdict demands work outside the confirmed
  scope (e.g. a new divergence found mid-flight), the child/executor stops before any
  out-of-scope edit and escalates; the narrower confirmed decision wins; the out-of-scope fix
  becomes a registered follow-up or a devlog observation carrying the evidence.

## Parent-owned contract (children do not renegotiate; re-derive against disk bytes at
## execution; every exact string below is a 2026-12-25 reading — P0 re-derives)

1. **`docs/adr/README.md:30`** — register row (the task's Действия 1; convention F4):
   - OLD (full line):
     `| [`ADR-012`](ADR-012-local-tenant-default-bypass.md) | The local-skeleton tenant default is a documented, removable tenant-isolation bypass | 2026-11-02 | S03-13 / S03-14 / S04-05 / S04-10 | Accepted |`
   - NEW (full line):
     `| [`ADR-012`](ADR-012-local-tenant-default-bypass.md) | The local-skeleton tenant default is a documented, removable tenant-isolation bypass → ADR-026 | 2026-11-02 | S03-13 / S03-14 / S04-05 / S04-10 | Superseded |`
   - Arrow = U+2192 with single spaces around it; status cell exactly `Superseded`; the row
     stays 5 columns (6 pipe characters); the link target is unchanged.
2. **`.gitignore`** — append after `:59` (`.superpowers/`; the task's Действия 2):
   - A blank line, then the new section (sibling header style, one-line comment):
     ```text
     # ---- Python artifacts ----
     # Bytecode caches from the python scripts and the check-links slugger recipe.
     __pycache__/
     *.pyc
     ```
   - File ends with `*.pyc\n` (exactly one trailing newline); LF preserved.
3. **`docs/documentation-checklist.md:100`** — §3 known-hit note replaced in place (F7;
   acceptance clause + stale-claim sweep):
   - OLD: the full current `:100` line. **CORRECTED post-P1:** the F7-recorded OLD was a
     paraphrase (disk says "one known hit", not "exactly one known hit"; the true line also
     carries a trailing "registered as follow-up S16-37" clause) — the child correctly STOPped
     on the containment rule; the parent re-derived the true disk line and applied this edit
     itself (fix-forward). Lesson recorded in the execution log.
   - NEW:
     `Compare each register row's Status against the ADR file's own status header — the `- **Status:**` bullet or the YAML-frontmatter `status:` key (ADR-009 and ADR-014 carry the frontmatter shape; the status VALUE is what must agree) — they must agree. Re-derived as of 2026-12-25 (S16-37) this check has no known hits: the ADR-012 register row (`docs/adr/README.md:30`) now reads `Superseded` with `→ ADR-026` in the title cell, matching the ADR file header (`docs/adr/ADR-012-local-tenant-default-bypass.md:3`); the 2026-12-24 re-derivation's single known hit (the same row, then `Accepted`) is resolved by S16-37.`
   - The `:96` worked example and the `:98` heading stay untouched; file stays 170 lines.
4. **Devlog section** (`docs/devlog/sprint-16-e2e-documentation-release-candidate.md`):
   - Heading (drafted; the anchor is derived programmatically at landing, never hand-traced):
     `## S16-37 — ADR register currency: the superseded ADR-012 row carries Superseded and its successor, and .gitignore covers python bytecode artifacts — the register now agrees with the ADR file headers and the status-column check has no known hits (P2)`
   - Placement: directly above the newest-merge sibling section (S16-36 at `:330` at
     preparation time) — position re-derived empirically at landing (F9).
   - Body shape (S16-36 sibling shape): heading, blank line, `Task: S16-37 (P2, Sprint 16 — …)`
     lead line, then bold lead-in paragraphs — **Decision** / **What changed** /
     **Verification** / **Honest limits** / **Follow-ups** (D1 observations land here). No
     `###` subsections; prose only.
   - Contents line: inserted above the `- [S16-36` line (`:20`), byte-for-byte copy of the
     sibling's shape with the new id/heading/anchor; anchored to the adjacent `- [S16-36`
     line — never to the first `^## ` match (the TOC heading at `:5`).
5. **CHANGELOG entry** (`CHANGELOG.md`, `### Added`, top — above the S16-36 line `:22`;
   classification decision recorded in F10):
   - Terse shape:
     `- **S16-37 — ADR register currency: the superseded ADR-012 row carries Superseded and its successor, and .gitignore covers python bytecode artifacts — the register now agrees with the ADR file headers and the status-column check has no known hits** — [detailed](docs/devlog/sprint-16-e2e-documentation-release-candidate.md#<anchor>)`
   - `<anchor>` = the slugger's output for the devlog heading (importlib-load
     `scripts/check-links.py`, call `github_slug()`; ground-truth-checked against two shipped
     sprint-16 anchors before use). The title carries the id exactly once; `(P2)` is dropped
     from the title but KEPT in the anchor (slugger turns it into a trailing `-p2`).
   - Long composed lines are inserted by a small python script (never `patch` against the
     long sibling line); assert-before-write; id-exactly-once + anchor-byte-equality gates
     run BEFORE any write.
6. **`docs/devlog/README.md:7`** — range line: `— S16-01 … S16-36` → `— S16-01 … S16-37`
   (U+2026 preserved; highest landed id).
7. **This plan file** — status header flipped at execution; execution log appended per phase.
8. **`docs/README.md` ADR tree (P1 content edit — D1=2 allowlist expansion).** The `adr/`
   branch of the "Where things live" tree stops at ADR-024 (`:62`). Fix: that line's `└──`
   becomes `├──`, and 11 rows (ADR-025 through ADR-035, last one `└──`) are appended after
   it. Each new row = `<prefix><filename> ← <caption> (<task>)` where `<prefix>` is the
   ADR-024 sibling line's prefix bytes derived programmatically from disk — `│` (U+2502) +
   3 spaces + connector (`├` U+251C for rows 025–034, `└` U+2514 for row 035) + `──`
   (2× U+2500) + 1 space = 16 bytes; the label column starts at byte offset 16 (verified by
   od 2026-12-25) — never hand-transcribed (changelog-ordering rule). Caption spacing
   follows the closest recent siblings (021–024): a single space before `←`. Filenames +
   captions (parent-drafted, ASCII; captions mirror the register titles, abbreviated):
   - `ADR-025-knowledgebase-audit-edge.md` ← document deletion audited through a new knowledgebase -> audit edge (S10-02E)
   - `ADR-026-tenant-context-http-edges.md` ← tenant resolved from the verified TenantContext at every business endpoint; supersedes ADR-012 (S04-10 follow-up)
   - `ADR-027-dependency-cve-fixes.md` ← bounded dependency CVE-fix pass for the security gate (S14-11 follow-up)
   - `ADR-028-postgresql-kubernetes.md` ← PostgreSQL in Kubernetes: CloudNativePG operator + Cluster CR (S02-22)
   - `ADR-029-postgresql-bootstrap-roles-credentials.md` ← PostgreSQL bootstrap: consumer roles + credentials, rotation runbook (S15-29)
   - `ADR-030-kafka-kubernetes.md` ← Kafka in Kubernetes: Strimzi + KRaft, TLS/SCRAM/ACL, DR policy (S02-23)
   - `ADR-031-step-reclaim-reconciliation.md` ← re-claim reconciliation of orphaned in-flight steps (S16-04)
   - `ADR-032-step-retry-redrive.md` ← re-drive of elapsed retry backoffs (S16-20)
   - `ADR-033-single-trace-continuity.md` ← single-trace continuity across the worker boundary (S16-21)
   - `ADR-034-event-aggregate-type-vocabulary.md` ← envelope aggregateType vocabulary widening (S16-10)
   - `ADR-035-problem-details-compile-edges.md` ← shared error-taxonomy compile edges (S16-10)
   Asserts: exactly one pre-existing line contains `ADR-024-object-storage.md` (verified —
   grep count 1); the file grows by exactly 11 lines; each ADR-025 through ADR-035 filename
   appears exactly once in the tree block; the ADR-024 caption text is unchanged; CR count 0;
   LF preserved; nothing outside the tree block touched.

## Decomposition

Phases follow `references/subagent-workstream-orchestration.md`: the deliverable is ONE
cohesive small artifact (a three-file content edit + records) — splitting its authorship
across children would force contract renegotiation, so the shape is ONE implementation child
(docs-only, no Gradle) + ONE fresh reviewer; the records, the verification battery and the
report stay parent-owned per the records convention and the anchor discipline. No protected
file exists in the scope (no consent gate). Dispatch only after D1 is CONFIRMED and recorded
in this file.

| Phase | Owner | ∥ / seq | Deliverable + acceptance |
|---|---|---|---|
| P0 — Recon refresh + branch | Orchestrator | seq | Re-derive every F1–F14 citation (`grep -n`/`awk` on disk; the tree may have moved); confirm the D1 verdict is recorded with `← CHOSEN`; branch `feat/s16-37-adr-register-gitignore` created, `git branch --show-current` verified. No edits. |
| P1 — Content edits | Subagent (docs-only, no Gradle) | seq, after P0 | The three contract files per the parent-owned contract above: `docs/adr/README.md:30`, `.gitignore` append, `docs/documentation-checklist.md:100`. Allowlist = those files ONLY — **D1=2 CONFIRMED**: the allowlist is the three files + `docs/README.md` with the parent-drafted tree rows (contract item 8); D1=3 is moot. Dispatch context is self-contained: verbatim task quote + exact OLD/NEW strings + byte-verification commands + constraints (no records files, no plan file, no ADR files, no Gradle, no commits) + report format (files changed + exact added lines + verification output). Child verifies its OWN edits byte-level (od/grep/check-ignore) but does NOT run the docs gate (P3 owns it, after the records land). Corruption grep on added lines; CR count 0; EOF byte per file. |
| P2 — Records | Orchestrator | seq, after P1 | Devlog section + Contents line + CHANGELOG entry + devlog-README range line, all per the parent-owned contract; one splice script for the long composed lines; anchor derived by CALLING the repo slugger with a ground-truth check against two shipped sprint-16 anchors; assert-before-write; id-exactly-once gate. |
| P3 — Verification | Orchestrator | seq | (a) Frontmatter-aware status-column sweep re-derivation → 0 mismatches across 35 rows; (b) `git check-ignore -v scripts/__pycache__/probe.pyc` → exit 0 + negative control (`git check-ignore scripts/check-links.py` → exit 1 — the patterns must not swallow tracked sources). **P1-proven correction (git 2.56 semantics):** a BARE nonexistent directory path (`scripts/__pycache__`) returns exit 1 — a directory-only pattern does not match a path that does not exist on disk; that is git semantics, not a pattern defect. Real `__pycache__` residue exists on disk when produced, so it IS ignored then; the acceptance probe is the file path inside the directory; (c) fresh `bash scripts/check-docs.sh` → log at an ABSOLUTE native scratch path + `echo EXIT=$?` (never a pipe); (d) `python3 scripts/check-links.py <explicit changed files>`; (e) `git diff --check`; (f) corruption grep scoped to added lines (hits classified); (g) CR=0 + EOF byte per changed file; (h) `rm -rf scripts/__pycache__` (residue check — F8) then fresh `git status --short` = the intended changeset only. |
| P4 — Fresh review | Subagent (read-only) | seq | Fresh reviewer, no shared context: expected changeset (`git status --short` — any deviation is a finding); hard constraints (read-only, no Gradle, no commits); re-derive EVERY claim against the tree, not against the records under review (register row vs ADR-012:3 / ADR-026:7; convention :117-118 shape; gitignore entries + check-ignore behavior; checklist §3 currency; devlog/Contents/CHANGELOG/range-line consistency; anchor resolution; scope: ADR files untouched, docs/README untouched unless D1=2); structured verdict (enum + severity-graded findings with file/location/issue/suggestion). Parent applies fix-forwards only after re-deriving each finding; declined notes get a reason in the log. |
| P5 — Report | Orchestrator | seq | Russian report: status, acceptance-criterion table (PASS/PARTIAL/BLOCKED/N/A per clause), evidence, follow-ups (D1 observations). Tree left dirty — commit/push/merge awaits the explicit user command (standing convention; acceptance needs no push). |

**Why the child count is what it is:** one implementation child (the artifact is small and
cohesive — the contract is parent-drafted down to exact OLD/NEW strings precisely so the child
cannot renegotiate it) + one fresh reviewer (implementer context breeds self-confirmation).
Records stay parent-owned: the anchor discipline (slugger ground-truth, assert-before-write,
id-exactly-once) is the most corruption-prone part of the chain. No parallelism: P1→P2 is
sequential because the records describe the content edits (S16-36 precedent: P2 after P1);
P4 is read-only and sequential. No Gradle anywhere — no build-serialization constraint.

## Acceptance-criterion → evidence mapping

| Приёмка clause | Proof |
|---|---|
| "статус ADR-012 в реестре = `Superseded` с `→ ADR-026`" | Byte-verified diff of `docs/adr/README.md:30` (`od -c` the line — U+2192 bytes `e2 86 92`, status cell `Superseded`, 6 pipes); convention :117-118 shape; P4 reviewer re-derives against ADR-012:3 + ADR-026:7 independently |
| "ручная проверка «status-column currency» (§3) не имеет известных хитов" | Frontmatter-aware sweep re-derivation (P3a): 0 mismatches across 35 rows; checklist §3 note re-derived (zero known hits, dated 2026-12-25, S16-37) with the comparison basis made explicit (bullet vs frontmatter) |
| "`git check-ignore` на тестовом пути `__pycache__` exit 0" | `git check-ignore -v scripts/__pycache__/probe.pyc` → exit 0 (pattern match — no probe file needed) + directory-path probe + negative control (tracked `scripts/check-links.py` → exit 1); fresh `git status --short` shows no untracked python artifacts (residue rm'd per F8; after the fix it would be ignored anyway) |

## Risks / ADR

- **No ADR owed.** Register-currency fix + gitignore hygiene: no contract change, no module
  edge, no invariant change, no deployment topology change (precedent: S16-36 needed none;
  this scope is smaller).
- **U+2192 / U+2014 / U+2026 bytes:** non-ASCII in generated content — assemble via
  `chr()`/literals in splice scripts, `od -c` verify after every edit; corruption grep
  (`***` / `...`) scoped to ADDED lines, every hit classified before any "fix" (F14).
- **Frozen-vs-living discipline:** devlog :371-375 (S16-19 record) and checklist :162-170
  (S16-19 known-observations snapshot) are frozen — never touched; checklist :100 is living —
  updated in the same change; the root plan's task text is a frozen record — untouched.
- **Scope discipline:** one PR = one problem. The D1 findings become observations or
  registered follow-ups — never silently absorbed; ADR files (accepted) are never rewritten;
  `docs/README.md` is touched only under D1=2.
- **Line-anchor drift:** every `file:line` in this plan is a 2026-12-25 reading; P0
  re-derives them before any edit.
- **check-docs.sh coupling:** R8 requires every `docs/adr/ADR-*.md` file to be mentioned in
  the register — the row edit keeps the row and its link target (35 rows unchanged); R1
  resolves links/anchors in the changed files (the `→ ADR-026` cell is plain text — no new
  link); the gate runs fresh in P3 and is the authority.
- **Slugger residue synergy:** the P2 slugger recipe writes `scripts/__pycache__/` — after
  the gitignore fix that residue is invisible to `git status` (the task's own artifact is
  what the task ignores — recorded in the devlog); it is still rm'd before the final status
  check per the residue-check convention.
- **Standing convention:** no commit/push/merge without an explicit user command; the tree
  stays dirty after P4; acceptance needs no push.

## Execution log

- 2026-12-25 — Analysis + decomposition only (user request: «проанализируй задачу s16-37.
  оцени чего тебе не хватает на её исполнение. декомпазируй ее. напиши подробный план для ее
  выполнения с использованием субагентов»). Fact base re-derived against the tree (register
  row bytes; ADR-012/ADR-026 headers; convention :108-123; .gitignore bytes + check-ignore
  behavior; 35-row status-column sweep with the frontmatter finding; checklist §3 + known
  observations; devlog/CHANGELOG/README records state; S16-38 availability; environment).
  Gap assessment: no hard blockers — the only gate is D1 (sweep-findings scope, recommendation
  recorded); verification constraints and the standing convention recorded as G2/G3.
  Implementation NOT started; no subagent dispatched — the request is scoped to analysis +
  plan. Next: user answers D1 (bare number), then P0 recon refresh + branch, then dispatch
  per the verdict tree.
- 2026-12-25 — Gates answered by the user: **D1=2** (option 2 + execute command). Living
  record flipped in the same turn (status → D1 CONFIRMED; `← CHOSEN` on option 2; G1
  annotated RESOLVED; verdict-tree branches annotated; contract item 8 added — the
  parent-drafted 11 tree rows; P1-row allowlist annotated). P0 recon refresh: F1–F14
  citations re-derived against disk — all unchanged (date 2026-12-25 12:16); ADR-025…035
  filenames + register rows re-derived for the tree captions; `docs/README.md` tree prefix
  bytes confirmed by od (bar + 3 spaces + connector + 2 dashes + space = 16 bytes; label at
  offset 16); ADR-024 filename unique in docs/README.md; CR=0 in all four target files;
  task heading re-derived at `AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2754` (`### S16-37`).
  Branch `feat/s16-37-adr-register-gitignore` created + `git branch --show-current`
  verified. P1 dispatched: docs-only subagent `sa-0-01299c75` (deleg_a6630ce3), allowlist =
  4 files (docs/adr/README.md, .gitignore, docs/documentation-checklist.md, docs/README.md);
  transcript at the delegation live path. Implementation IN PROGRESS.
- 2026-12-25 — P1 complete (child `sa-0-01299c75`, 271s): edits 1 (register row), 2
  (.gitignore), 4 (docs/README.md tree, D1=2) applied + byte-verified; edit 3 (checklist
  :100) correctly STOPped on the containment rule — the parent-recorded OLD was a PARAPHRASE
  (disk: "one known hit", no "exactly"; the true line carries a trailing "registered as
  follow-up S16-37" clause). Child issue 2 resolved: a bare nonexistent directory path under
  `git check-ignore` returns exit 1 (git 2.56: directory-only patterns do not match
  nonexistent paths) — the P3 expectation is corrected (P3 row); the file-path probe
  (`scripts/__pycache__/probe.pyc` → 0) and the negative control (→ 1) both passed. Parent
  fix-forward: re-derived the true :100 line from disk, applied edit 3 via patch (numstat
  +1/-1; 170 lines unchanged; :96/:98 untouched; CR=0; → bytes e2 86 92 verified). All four
  content edits now on disk. Child issue 3 noted: docs/adr/README.md is 136 lines (the
  dispatch brief's "53+?" was a placeholder error; register rows :19-53 are positions within
  it — no plan fact affected). P2 (records) next.
- 2026-12-25 — P2 (records, parent-owned) + P3 (verification) complete. P2: anchor derived
  by CALLING the repo slugger (importlib-load `scripts/check-links.py`, `github_slug`),
  ground-truthed byte-for-byte against the shipped S16-36 + S16-19 anchors; task quote
  derived from disk (root plan `### S16-37` body, 4 lines joined — never hand-transcribed,
  the Edit-3 lesson); one splice script wrote the devlog section (+24 lines: heading :331,
  Contents :20, body Task/Decision/What changed/Verification/Honest limits/Registered
  follow-ups), the CHANGELOG Unreleased/Added entry (:22 — display title drops `(P2)` per the
  S16-19-codified convention, anchor keeps `-p2`; note the pre-existing divergence: S16-36/S16-35
  keep the marker in their display titles — not fixed here, out of scope), and the
  devlog-README range line (:7 → `S16-01 … S16-37`); assert-before-write; id-exactly-once
  gates 1/1/1. Pass 2 added the three gate bullets to the Verification paragraph after the
  gate run; the byte-check bullet was re-worded once to drop an over-claimed "only hit"
  statement and its self-referential quoted pattern. P3 battery (all fresh, real runs):
  (a) frontmatter-aware status-column sweep 35/35 rows, 0 mismatches; (b) `git check-ignore`
  file-path probe exit 0 + negative control exit 1 (bare nonexistent dir path exit 1 = git
  2.56 semantics, recorded); (c) `bash scripts/check-docs.sh` fresh (post-splice + post-
  pass-2): exit 0, `SUMMARY: R1=0 R2=0 R3=0 R5=0 R6=0 R7=0 R8=0 R9=0` (254 md files, 2788
  link matches, 2780 relative checked, 0 broken, 38 exempt; R8 36 ADR files 0 missing);
  (d) standalone `check-links.py --root . --enum git` exit 0, 0 broken; (e) `git diff --check`
  exit 0; (f) corruption grep on added lines 0 hits (all file-wide ellipsis/asterisk hits are
  pre-existing older-section lines); (g) CR=0 + EOF `\n` on every changed file; (h)
  `scripts/__pycache__` (slugger-recipe residue, observed during anchor derivation) removed —
  the new .gitignore entries cover it — and `git status --short` = the intended 7-file
  changeset + the parent plan file only. Final numstat: .gitignore +5/-0, CHANGELOG +1/-0,
  docs/README +12/-1, adr/README +1/-1, devlog/README +1/-1, devlog +27/-0, checklist +1/-1.
  P4 (fresh read-only reviewer) dispatched next.
- 2026-12-25 — P4 (fresh read-only reviewer, sa-0-b6031a0b / deleg_c7c976eb) complete:
  verdict **PASS**. Independent re-derivation (no shared context with the implementer):
  branch + changeset (8 entries, nothing staged) + numstat all match the expected set;
  AC1/AC2/AC3 met — row :30 `Superseded` + `→ ADR-026` with 6 pipes, ADR-012:3 / ADR-026:7
  markers, convention step at :117-118; the reviewer re-ran the status-column sweep itself
  (35/35, both header shapes: 33 bullet + 2 frontmatter ADR-009/ADR-014); check-ignore probe
  exit 0 + negative control exit 1 (bare dir exit 1 = git 2.56 semantics, recorded).
  C1-C8 all confirmed: checklist 170 lines / only :100 changed / :96,:98 byte-identical to
  S16-19 (last touched a1e6d52); tree 227 lines / 11 captions :63-73 / ADR-024 └→├ / ADR-035
  └ last / architecture/ branch intact / all 11 ADR files exist; records 1/1/1 + anchor
  re-derived via the repo's own slugger (check-links.py github_slug) MATCH=True; scope clean —
  no ADR file, AGENTS.md, contracts/, scripts/, infra/, apps/, gradle, schema/CI touched;
  gate exit 0 `SUMMARY: R1=0 R2=0 R3=0 R5=0 R6=0 R7=0 R8=0 R9=0` (254 md, 2788 matches, 2780
  checked, 0 broken, 38 exempt; R8 36 ADR files 0 missing); `git diff --check` clean; 48 added
  lines zero `***`/`...` corruption hits. 1 NOTE finding: the CHANGELOG display title drops
  `(P2)` while the devlog heading keeps it — reviewer confirms the tree is split (S16-19/S16-34
  drop, S16-35/S16-36 keep); the task followed the codified convention and the divergence is
  already recorded in the P2/P3 entry above; no action required (a future uniformity sweep is
  out of scope). P5 report delivered to the user; commit/push/merge await the explicit user
  command (standing convention — work stays in the tree on feat/s16-37-adr-register-gitignore).
