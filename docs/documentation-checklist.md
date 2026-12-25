# AgentFlow documentation checklist

> **Task:** `S16-19` — automated pre-release documentation verification (plan `AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2662-2665`)
> **Purpose:** the pre-release documentation-verification gate for AgentFlow — what is checked automatically, what is checked manually, and where the evidence lives. This checklist is the documentation surface of the S16-19 gate; the gate script itself is a same-change artifact.
> **Run the gate:** `bash scripts/check-docs.sh` runs every automated rule cited below; `bash scripts/check-docs.sh --self-test` plants violations and proves the gate can fail (a gate that cannot fail is not a gate). `scripts/check-docs.sh` and `scripts/check-links.py` land with this change (S16-19).
> **Scope note:** every item below is either **automated** (rule id + what it checks + command) or **manual** (reproducible procedure + evidence pointer). A manual item is not a gap — it is a check that cannot be reduced to a gate rule, written down so a reviewer can re-run it and reach the same verdict. All facts in this file were re-derived against the tree on 2026-12-24.

---

## 1. README / quickstart

### Automated

| Rule | Checks | Command |
|---|---|---|
| R1 | every relative local link in Markdown resolves — an erroneous local link fails the gate | `bash scripts/check-docs.sh` |

### Manual — quickstart spot-run

The quickstart is `README.md`'s section map (restructured by S16-15). Walk it top to bottom against a clean checkout and spot-run each command; each must succeed without undocumented manual state. Record pass/fail per section.

Section map (re-derived, `README.md`): `## Prerequisites` (:75) → `## Build` (:109) → `## Formatting` (:121) → `## Setup` (:141) with `### 1. Start the base stack` (:157), `### 2. Verify with the smoke test` (:174), `### 3. Run the API` (:191), `### 4. Local Kubernetes cluster (kind)` (:203).

### Manual — clean-environment procedure

"Verified on a clean environment" means the stack/target comes up from empty state using only Git plus explicitly documented local inputs. Three scripts cover this; each exists in `scripts/` (cite from the file header; do not run them to author this checklist):

- `scripts/clean-room-compose.sh` — header: *"Clean-room Compose test (S16-07): prove the local stack comes up from EMPTY Docker volumes using only Git plus explicitly documented local inputs …"* Phases: preflight → wipe (`--wipe`) → bring-up → smoke.
- `scripts/clean-room-k8s.sh` — header: *"Clean-room Kubernetes test (S16-08): prove the whole Kubernetes target comes up from an EMPTY kind cluster using only Git plus explicitly documented local inputs …"*
- `scripts/smoke-local.sh` — header: *"Local smoke test for the AgentFlow base stack (S01-20) … a green run proves the base stack starts reproducibly from a clean checkout without any verbal instructions."*

### Recorded evidence (D4=1 — recorded, not fresh)

A clean-environment verification is satisfied by recorded evidence with reachability proofs, **not** by a fresh run at checklist time. Recorded cycles, each re-derived against the tree (`git log --all --oneline --grep=<task>` plus `git merge-base --is-ancestor <sha> HEAD; echo EXIT=$?` → `0`):

| Evidence | Task | Commit (re-derived) | Reachability |
|---|---|---|---|
| full live cycle exercising every quickstart command | S16-15 | `e20bebf` (merge of PR #372, `feat/s16-15-readme-quickstart`) | ancestor of HEAD |
| runbook claim-check | S16-13 | `e52d23f` (merge of PR #369, `feat/s16-13-runbooks-verification`) | ancestor of HEAD |
| release-readiness review | S16-18 | `966df86` (plans commit of PR #376) | ancestor of HEAD |

---

## 2. CHANGELOG

### Automated

| Rule | Checks | Command |
|---|---|---|
| R5 | structure: `## Unreleased` is the first version section; version sections match `## [vX.Y.Z] - <date>`; subsections are from the allowlist (`Added` / `Changed` / `Fixed` / `Security`); every git tag has a matching version section and vice versa | `bash scripts/check-docs.sh` |

Re-derived current state: `## Unreleased` is first (`CHANGELOG.md:18`); the first version section is `## [v0.9.4-rc.1] - 2026-12-23` (`CHANGELOG.md:30`); the only git tag is `v0.9.4-rc.1`, matching that section.

### Manual — entry shape and anchors

One line per task under `### Added`, newest first:

```text
- **S##-## — Title** — [detailed](docs/devlog/<sprint-file>.md#<anchor>)
```

Real example: the S16-35 entry at `CHANGELOG.md:23`; its link target is the GitHub-slug anchor of the S16-35 heading in `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`.

Inventory (re-derived): recent detail lives in `docs/devlog/` (`README.md` + `sprint-06-messaging.md` … `sprint-16-e2e-documentation-release-candidate.md`); archived detail (≤ 0.9.3, tasks S01–S05) lives in `docs/changelog/` (`added.md`, `changed.md`, `fixed.md`, `security.md`, `README.md`). The current sprint file for S16 tasks is `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`.

**Anchor derivation (GitHub slugger).** Take the devlog `## S16-NN — Title` heading, lowercase it, strip punctuation (em dash, colon, slash, parentheses; keep hyphens/underscores), replace each space with a hyphen, prefix `#`. An em dash sitting between two spaces yields a double hyphen. Worked example: heading `## S16-18 — Release Readiness review: …` (`docs/devlog/sprint-16-e2e-documentation-release-candidate.md:462`) → anchor `#s16-18--release-readiness-review-…`. Verify by grepping the heading in the devlog file (`grep -n '^## S16-18' docs/devlog/sprint-16-e2e-documentation-release-candidate.md`).

### Manual — version-section promotion (final release)

At the final release, promote the `## Unreleased` entries into a new `## [v0.9.4] - <date>` section (or `v0.9.4-rc.2` if changes land in between — `docs/deployment/release.md:26-27`). RC notes stay RC-scoped: `docs/release-notes/v0.9.4-rc.1.md` remains the RC-point record (S16-18 D-3, `docs/release-readiness.md:451`).

---

## 3. ADR index

### Automated

| Rule | Checks | Command |
|---|---|---|
| R8 | every `docs/adr/ADR-*.md` record file is mentioned in the register `docs/adr/README.md` | `bash scripts/check-docs.sh` |

Re-derived current state: all 35 ADR record files (`ADR-001` … `ADR-035`) are mentioned; the register carries 35 rows (`docs/adr/README.md:19-53`).

### Manual — register-row shape

Each register row is a 5-column table row — ID (a link to the ADR file), Title, Date, Task, Status:

```text
| [`ADR-NNN`](ADR-NNN-<slug>.md) | Title | Date | Task | Status |
```

Real example: `docs/adr/README.md:19` (ADR-001).

### Manual — superseded-ADR link convention

Per `docs/AGENTS.md:33` (*"A superseded ADR is not deleted — it gets a link to its successor"*) and the marking procedure in `docs/adr/README.md:108-118`: the successor's header carries `Supersedes: ADR-0XX`; the superseded ADR's `**Status:**` becomes `Superseded` with `Superseded by: ADR-NNN`; the register row's Status becomes `Superseded` with `→ ADR-NNN` added to the title cell. Worked example: ADR-012 (`docs/adr/ADR-012-local-tenant-default-bypass.md:3` → "Superseded by ADR-026").

### Manual — status-column currency

Compare each register row's Status against the ADR file's own status header — the `- **Status:**` bullet or the YAML-frontmatter `status:` key (ADR-009 and ADR-014 carry the frontmatter shape; the status VALUE is what must agree) — they must agree. Re-derived as of 2026-12-25 (S16-37) this check has no known hits: the ADR-012 register row (`docs/adr/README.md:30`) now reads `Superseded` with `→ ADR-026` in the title cell, matching the ADR file header (`docs/adr/ADR-012-local-tenant-default-bypass.md:3`); the 2026-12-24 re-derivation's single known hit (the same row, then `Accepted`) is resolved by S16-37.

---

## 4. Runbooks

Manual by design: verification shapes are not uniform across runbooks, and there is no gate rule for status lines. The P0-alert→runbook mapping is the one automated part (R9).

### Manual — status-line convention

Runbooks with a verification section mark each claim `verified — <pointer>` or `unverified — <reason>`; pointers are `file:line`, migration version + column, devlog section, or test method name. Convention definition: `docs/runbooks/dlq-redrive.md:142-144` (restated at `docs/runbooks/provider-failures.md:78-80`).

### Manual — current distribution (re-derived 2026-12-24)

- 26 runbook files in `docs/runbooks/`.
- 12 carry a verification section: 10 `## Verification` + 2 `## Verification evidence`.
- 8 carry per-claim status lines.
- Status-marker census: **104 `verified —` table rows** and **13 `unverified —` table rows**. Raw line counts run slightly higher because the convention definition itself is prose carrying both markers: 105 lines contain `verified —` (excluding lines that also contain `unverified —`) and 15 lines contain `unverified —` — the 13 table rows plus the convention prose at `dlq-redrive.md:143` and `provider-failures.md:80`.

### Automated — P0-alert→runbook mapping (R9)

| Rule | Checks | Command |
|---|---|---|
| R9 | every alert's `runbook_url` target exists under `docs/runbooks/` | `bash scripts/check-docs.sh` |

Re-derived current state: 20 `runbook_url` annotations (14 in `agentflow-alerts.yaml` + 6 in `kafka-alerts.yaml`), 11 unique target paths, all exist. Reproducible procedure: `grep -rn 'runbook_url:' infra/observability/grafana/provisioning/alerting/*.yaml`, then check each `docs/runbooks/<file>.md` path exists.

### Manual — severity labels and the "P0" mapping

Severity labels are `critical` / `warning` only — there is no `severity: P0` label; "P0" is comment-only. Re-derived: `agentflow-alerts.yaml` carries 3 `critical` + 11 `warning`; `kafka-alerts.yaml` carries 3 `critical` + 3 `warning`. The four comment-marked `(P0)` rules and their runbooks:

| Alert rule (comment) | Comment line | `runbook_url` | Runbook |
|---|---|---|---|
| API 5xx error rate | `agentflow-alerts.yaml:110` | `:175` | `docs/runbooks/api-error-rate.md` |
| DB pool saturation | `agentflow-alerts.yaml:179` | `:242` | `docs/runbooks/db-saturation.md` |
| Broker count below 1 | `kafka-alerts.yaml:52` | `:126` | `docs/runbooks/kafka-operations.md` |
| Partitions without an online leader | `kafka-alerts.yaml:205` | `:270` | `docs/runbooks/kafka-operations.md` |

"Every P0 alert has a runbook" (`docs/runbooks/README.md:5`) holds for all 20 alerts: every rule carries a `runbook_url` and every target exists (R9).

---

## 5. Release notes

Manual: one committed document per versioned release; the shape is not reducible to a gate rule.

### Convention and inventory (re-derived)

`docs/release-notes/` holds one file per versioned release. Current inventory: `v0.9.4-rc.1.md` (the only file). It is RC-scoped per S16-18 D-3 — `docs/release-readiness.md:451` records that the passage naming S16-17/S16-18/S16-19 as unlanded is RC-point-scoped. Pointer: `docs/release-readiness.md` (read; do not edit from this checklist).

### Promotion path

`docs/deployment/release.md:21-23` and `:26-27` name S16-19 as the gate whose landing opens the promotion path: `v0.9.4-rc.1` is "a release candidate of 0.9.4 — the documentation gate (S16-19) landed 2026-12-24" (`:21-22`); "Promotion path: after S16-19 landed (2026-12-24), a final `v0.9.4` tag — or `v0.9.4-rc.2`" (`:26-27`). A pointer to this checklist sits in that block (`docs/deployment/release.md:28`, under the promotion-path bullet).

### Final-release notes procedure

1. Create `docs/release-notes/v0.9.4.md` — one committed doc per release, filename byte-exact to the git tag (`docs/deployment/release.md` version-string mapping).
2. Promote the CHANGELOG `## Unreleased` section into `## [v0.9.4] - <date>` (see §2).
3. Leave RC notes (`v0.9.4-rc.1.md`) untouched as the RC-point record.

---

## Known observations (recorded, not fixed by S16-19)

These are recorded so a reviewer sees them; none is a gate rule, and none is fixed by this change.

**(a) Mermaid caption placement.** `docs/AGENTS.md:55` requires *"a plain-language caption above each block."* Re-derived: 14 mermaid blocks repo-wide have only a section heading above them (no caption above) — 11 under `docs/` (none in the root `README.md` — its blocks carry captions above), plus the 3 illustrative blocks in `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`. Five of those place a caption-form line **below** the block instead (the `A plain-language caption: …` form; derivation: nearest-non-empty line below the closing fence), including `docs/architecture/module-map.md` (block opens `:40`, caption at `:117` — the task brief cited ~`:111`; re-derived `:117`). Manual-review item, not a gate rule (no mermaid renderer gate exists — plan gap G5).

**(b) Contracts "in CI" wording.** `contracts/AGENTS.md:20` and `contracts/events/README.md:41-42` state that producer fixtures validate against the schema "in CI," but CI runs no Gradle job — `.github/workflows/` holds only `security.yml`, and its only Gradle mentions are inside comments (`security.yml:760` scan-coverage note; `:775` and `:796` "no Gradle" — the latter is this change's own docs-gate comment). The claim is true only of the local pre-PR tier. Tracked as the follow-up registered with S16-19 (the S16-19 devlog entry in `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` — same change).

**(c) Envelope field-list wording.** `contracts/AGENTS.md:16` lists all 10 envelope fields as "contains," while `contracts/events/json-schema/envelope-v1.json` requires 9 — `causationId` is optional per the schema and `contracts/events/README.md:20`. Same follow-up as (b).
