# Plan — S16-28: ACL least-privilege trim of the agentflow.workflow-worker identity

> **Status (2026-12-17):** analysis + decomposition delivered; decisions D1/D2 CONFIRMED at the
> 2026-12-17 gate (user answered via the clarify form: D1 = TRIM, D2 = skip the live probe).
> Execution started 2026-12-17 (user command «выполняй»): P2 DONE, P3 DONE + P3v PASS (parent
> fresh gate re-run EXIT=0 9/9), P4 DONE (devlog + Contents + CHANGELOG Security entry +
> devlog-README range sweep — insertions verified, diffstat arithmetic reconciled), P5 DONE
> (fresh REVIEW subagent: verdict APPROVE — one nit on the link-count scope, applied in the
> same change), P6 = the final report (delivered in the chat). Tree dirty at `d48323c` (main)
> with the 9-file changeset
> + this plan file — no commits until the user commands them. This plan is the living record:
> patch it in the same turn as any later gate answer or phase completion.
>
> **Task:** S16-28 (P1, Sprint 16 — registered from the S16-26 consumer-table correction,
> finding N4). Sibling: S16-27 (P2, producer-side alignment) — same identity, same files,
> DIFFERENT scope; this plan never touches the Write rules.

## Task (verbatim from AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2707-2710)

> ### S16-28 — ACL least-privilege review: unused Read/group rules on the agentflow.workflow-worker identity (P1)
>
> Действия: зарегистрировано по итогам S16-26 (finding N4): identity `agentflow.workflow-worker`
> (`infra/kafka/users/agentflow-workflow-worker.yaml`, матрица `docs/architecture/kafka-kubernetes.md`
> §5, gate `scripts/check-kafka-users.sh`) держит Read-правила на 4 workflow-топика + group Read
> `agentflow.workflow-worker`, которые в данный момент не использует ни один код-путь (in-app
> consumer отсутствует — run journey driven DB polling); ACL-поверхность provisioned ahead of the
> consumer implementation. Требуется review: либо trim до least-privilege (с обновлением
> gate/матрицы/README), либо задокументировать provisioning-ahead rationale.
>
> Результат: ACL-набор agentflow.workflow-worker соответствует least-privilege либо rationale
> документально зафиксировано.
>
> Приёмка: review-решение задокументировано (devlog/ADR); при trim — gate `check-kafka-users.sh`
> и матрица §5 обновлены и зелёные; при keep — rationale виден в `infra/kafka/users/` README.

## Verified facts (re-derived against the tree on 2026-12-17 — never recall from memory)

| # | Fact | Evidence (file:line) |
|---|---|---|
| 1 | The identity's ACL set: Read on 4 workflow topics + Write on 4 + group Read. Rule blocks: run-requested Read (:40-45), step-ready [Read, Write] (:46-52), run-cancelled Read (:53-58), run-finished [Read, Write] (:59-65), run-resumed Write (:66-72), run-rejected Write (:73-78), group `agentflow.workflow-worker` Read (:79-85). Header comment (:1-22) derives READ from the catalogue consumer-group table and notes step-ready/run-finished are "both consumed and produced by this role" (:13-15). | `infra/kafka/users/agentflow-workflow-worker.yaml` |
| 2 | No in-app consumer exists — TWO independent mechanisms: (a) zero `@KafkaListener` in `apps/agentflow-app/src` (main/test/integrationTest); the only raw `KafkaConsumer` in main is `DocumentIndexingWorker` (ingestion topic, the ingestion-worker identity); (b) the run journey is DB-polling driven (`WorkflowWorker.pollOnce` → `findClaimableRuns`, gate `agentflow.worker.loop-enabled`). | grep over both source sets; spike G3 (`2026-12-14-s16-06-spike-report.md`); the S16-26 catalogue correction |
| 3 | The architecture of record keeps DB polling: ADR-033 Option A chosen ("The DB-polling drive model is unchanged", :74); Option B (consume `run-requested` via Kafka) REJECTED — "Worth revisiting only if event-driven pickup latency ever becomes a requirement" (:131-138). The "provisioned ahead of the consumer" rationale therefore has no sanctioned consumer path behind it. | `docs/adr/ADR-033-single-trace-continuity.md` |
| 4 | The gate pins the matrix: `EXPECTED_ACLS['agentflow-workflow-worker']` (:162-170) lists exactly the current 7 rules; a missing/extra/widened rule fails; the gate's own failure text requires updating EXPECTED_ACLS + the matrix doc in the same PR (:371-375). The 9 self-tests (:501-552) do NOT depend on the Read rules being present (plant #4 appends a DLQ write to the workflow-worker file; plant #5 appends a group ACL to the API file; plant #6 edits the ingestion pattern) — a trim breaks no planting. Catalogue cross-check (:386-408) validates only names the identity actually holds — after the trim the four remaining Write topics are all catalogued; the group rule is gone, so no group cross-check runs for this identity. | `scripts/check-kafka-users.sh` |
| 5 | The gate CANNOT run on this host as-is: no python with PyYAML (python3/python lack the module; python3.11 is a broken install) — the script's documented fallback chain dies with exit 2. Documented override: `AGENTFLOW_GATE_PYTHON` (:76-86). uv 0.13.15 is available. Authoritative runner: CI job `kafka-users-gate` (`.github/workflows/security.yml:521`). | baseline run 2026-12-17: `EXIT=2`, "no Python interpreter with PyYAML found" |
| 6 | Matrix row to update: `docs/architecture/kafka-kubernetes.md:170` (Reads column lists the 4 topics; group column lists `agentflow.workflow-worker`). The prose below the table (:181-192) — "each consumer role is scoped to its own group" — stays true for the remaining group-holding roles (ingestion-worker, smoke). Drill evidence (:356-365, "kafka_consumergroup_lag = 7 on the REAL agentflow.workflow-worker group") is a 2026-12-08 point-in-time record — FROZEN, never rewrite. | `docs/architecture/kafka-kubernetes.md` |
| 7 | `infra/kafka/users/README.md:15` — the identity-map row says "Read/Write its own topics + its own group" — goes stale on trim; this README is also where the Приёмка's keep-rationale would live (not chosen). | `infra/kafka/users/README.md` |
| 8 | Catalogue surfaces carrying the "provisioned on the ACL surface" claim (present tense — go stale on trim): `docs/architecture/kafka-topics.md:216` (the consumer-groups row parenthetical) + the correction record (:234-243, "The group identity is provisioned on the ACL surface ... ahead of any consumer implementation"); the mirror `docs/architecture/events/README.md:63`/`:108`/`:127`; the main-table Consumer column rows (:64-67, "declared/provisioned surface") — the TOPIC provisioning (KafkaTopic CRs) is untouched, only the ACL consumer provisioning goes away; wording must not claim an ACL consumer surface after the trim. | grep tree-wide 2026-12-17 |
| 9 | Runbook diagnostics are UNAFFECTED: `kafka-consumer-groups --describe --group agentflow.workflow-worker` runs under the OPERATIONS identity ("the matrix grants it group Read" — the operations prefix rule covers any `agentflow.` group name), not the workflow-worker identity. `docs/runbooks/kafka-operations.md:321-337`. `docs/runbooks/kafka-recovery.md:134` (`kubectl apply -f infra/kafka/users/agentflow-workflow-worker.yaml`) stays a valid command. `scripts/check-helm-kafka.sh:228` pins the client-id set (chart surface), not ACLs. VERIFY ONLY. | the cited files |
| 10 | Frozen history — verify only, never rewrite: sprint-15 devlog :2315 (the S15-42 landing record describing the full ACL set), sprint-16 devlog S16-26 :162 (the registration sentence — still true), the spike report, the s16-06/s16-21/s16-26 plan files, ADR-033 body, `docs/observability/metrics.md:351-352` + `kafka-kubernetes.md:356-365` (drill evidence), `docs/observability/tracing-walkthrough.md:336` (historical narrative), `docs/testing/kubernetes-clean-room-report.md` (test record). | the cited files |
| 11 | Devlog placement for the records phase: the newest-first rule puts the new `## S16-28` section directly above the highest-id sibling — `## S16-26` (currently `sprint-16-e2e-documentation-release-candidate.md:152`; the file is NOT top-sorted, S16-05…S16-09 sit above it). Re-grep `^## S` at execution time. A `## Contents` TOC exists — its line goes in the same change (copy a sibling line byte-for-byte). | grep `^## S16-` 2026-12-17 |
| 12 | CHANGELOG shape: terse one-liner `- **S16-28 — Title** — [detailed](docs/devlog/sprint-16-e2e-documentation-release-candidate.md#anchor)`, newest-first inside its section; the ACL trim is a security-surface change — section choice per `references/changelog-ordering.md` at execution time (the file carries `### Security` sections). The anchor is derived with the byte-exact slugger recipe, never hand-written. | `CHANGELOG.md` |

## Gaps and observations

- **G1 (environment, solvable):** the gate needs a PyYAML-capable interpreter (fact 5). Fix: a
  uv venv under the NATIVE scratch dir + `AGENTFLOW_GATE_PYTHON=<venv python>` for every gate run
  (phase P2 owns this; the baseline must be green BEFORE any edit).
- **G2 (scope boundary, recorded not resolved — S16-27 territory):** the Write rules on run-resumed/
  run-rejected sit on the workflow-worker identity, but the actual code producers are the
  `ApprovalService` outbox enqueues (`workflowexecution` — `ApprovalService.java:534`/`:554`), and
  the matrix attributes the outbox publisher to the API role (agentflow-api — whose pinned Write
  set covers only run-requested/run-cancelled/ingestion-requested). Which identity actually
  delivers those events at the broker is an unresolved producer-side question. S16-28 does NOT
  touch the Write rules (one PR = one problem); the question is recorded here and in the devlog
  section as an observation for S16-27.
- **G3 (no repo link-check script yet):** `scripts/` carries no check-links/docs gate (grep 2026-12-17;
  S16-19 may land a CI-side gate later). The child uses the skill's `scripts/check-links.py`
  copied from the skill dir into the native scratch dir; at execution time re-check `.github/workflows`
  for a docs gate first.

## Decisions — options (the 2026-12-17 gate)

- **D1 — trim or keep:**
  - **(1) TRIM (recommended, CHOSEN):** remove the 4 topic Read rules + the group Read rule;
    step-ready/run-finished become Write-only; keep the 4 Write rules (S16-27 territory). Rationale:
    least privilege (ADR-030 §7 deny-by-default); no sanctioned consumer path exists (fact 3 —
    ADR-033 rejected Option B); an unused broker-level Read is attack surface on credential leak
    (Kafka ACLs are not tenant-aware — a leaked SCRAM credential would allow cross-tenant event
    reads on 4 topics); re-add is a cheap gated PR (the gate pins the matrix — adding a rule back
    is one reviewed change).
  - **(2) KEEP:** document the provisioning-ahead rationale in `infra/kafka/users/README.md` +
    the yaml header. Rejected: the rationale contradicts the architecture of record (fact 3) and
    keeps unused broker surface on a runtime identity.
  - **(3) DEFER to S16-27:** settle the whole identity in one PR later. Rejected: S16-28 is P1,
    S16-27 is P2; deferral inverts the priority.
- **D2 — live negative probe after the trim:**
  - **(1) SKIP (recommended, CHOSEN):** the Приёмка's bar is the static gate + self-tests + docs;
    deny-by-default is Strimzi semantics (removing an allow rule = deny — no new mechanism);
    the kind stack bring-up is heavy (~30-45 min) on a disposable cluster.
  - **(2) RUN:** the S15-42 precedent (live negative ACL probes). Not chosen.
- **No ADR:** none of the AGENTS.md triggers fires — no invariant abandoned (the trim ENFORCES
  least privilege), no new module edge, no persistence/migration change, no new node type/risk
  class; the S16-26 precedent made the same call. The decision record lives in the devlog section
  + the yaml header comment + the matrix note. The Приёмка's "(devlog/ADR)" is satisfied by devlog.

## Design contract (the trim — transcribe, do not renegotiate)

1. **`infra/kafka/users/agentflow-workflow-worker.yaml`:** remove the run-requested Read rule,
   the run-cancelled Read rule, and the group Read rule; step-ready and run-finished become
   Write-only rules. Keep run-resumed/run-rejected Write untouched. Rewrite the header comment
   (:1-22): the READ-derivation bullet and the "both consumed and produced" note (:7-15) are
   stale — state the post-trim reality (no in-app consumer; DB-polling drive; ADR-033; trimmed
   by S16-28) and the re-add procedure (a future consumer landing re-adds the rules + the gate
   pin + the matrix in one reviewed PR — cite S16-27 as the sibling producer-side review).
2. **`scripts/check-kafka-users.sh`:** `EXPECTED_ACLS['agentflow-workflow-worker']` (:162-170)
   becomes the 4 Write rules (step-ready Write, run-finished Write, run-resumed Write,
   run-rejected Write); the comment above it (:159-161) is rewritten to match. No self-test
   changes (fact 4). The header usage block and the final log lines stay as they are (generic).
3. **`docs/architecture/kafka-kubernetes.md` §5:** the matrix row (:170) — Reads column becomes
   an explicit "no in-app consumer (DB-polling drive; S16-28 trimmed the unused Read rules)"
   marker, group column becomes "—" with the same annotation; match the sibling rows' terse
   shape. The drill-evidence block (:356-365) is FROZEN (fact 6). If a prose sentence below the
   table needs a clause (e.g. the group-scoping sentence), add the minimal clarification — the
   remaining group-holding roles keep their rules.
4. **`infra/kafka/users/README.md`:** the identity-map row (:15) describes the post-trim scope
   (Write on its topics; the unused Read/group rules trimmed by S16-28 — pointer to the
   rationale). The keep-rationale section is NOT added (D1 = trim).
5. **Catalogue surfaces (one PR = full consistency, the S16-26 D1 precedent):**
   `docs/architecture/kafka-topics.md` — the :216 row parenthetical + a dated update sentence
   appended to the correction record (:234-243; annotate, never rewrite the historical body);
   the :64-67 Consumer-column wording checked so no surface claims an ACL consumer provisioning
   that no longer exists (the KafkaTopic provisioning itself is untouched — S16-27 territory).
   Mirror: `docs/architecture/events/README.md` :63/:108/:127 — the same claims, the same
   correction (one source of truth).
6. **Verification (child-owned, fresh, no pipes):** the gate via `AGENTFLOW_GATE_PYTHON` —
   expect PASS + all 9 self-tests OK; `git diff --check`; the link resolver over every changed
   doc; the token-corruption greps (`***` and mid-token `...`) on every changed file; the
   edited-table pipe-balance check on the matrix row + the catalogue rows.

## Decomposition — phases and workstreams

| Phase | WS | Owner | Execution | Deliverable | Acceptance |
|---|---|---|---|---|---|
| 0 | Recon — the task, the ACL surface, both source sets, the gate + self-tests, the matrix, the README, the catalogue/mirror surfaces, the runbook/observability mentions, ADR-033, the environment | Orchestrator | **DONE 2026-12-17** — the Verified facts table above (facts 1-12), gaps G1-G3 | facts pinned file:line | tree untouched; every claim re-derived against the current tree |
| 1 | Decision gates D1/D2 | Orchestrator + user | **DONE 2026-12-17** — D1 = 1 (TRIM), D2 = 1 (SKIP the live probe); clarify form submitted; this plan carries the recorded answers | the recorded answers above | the answers recorded in this plan before any dispatch |
| 2 | Environment + baseline: uv venv with PyYAML under the native scratch dir; `AGENTFLOW_GATE_PYTHON` export; the gate run FRESH on the untouched tree | Orchestrator (sequential, before any edit) | **DONE 2026-12-17** — af-gate-venv (CPython 3.13.18 + PyYAML 6.0.5) at `C:/Users/andro/AppData/Local/hermes/cache/scratch/af-gate-venv`; baseline: EXIT=0, "PASS: 5 KafkaUser identities, ACL matrix pinned, catalogue cross-check clean", 9/9 plantings rejected (log: `C:/Users/andro/AppData/Local/hermes/cache/scratch/kafka-users-baseline.log`) | the baseline gate log (exit 0 + the PASS line + 9 self-tests OK) + the venv path recorded for the child brief | the baseline proves the environment works AND the tree starts green — a red baseline is a pre-existing failure to report, never a trim justification |
| 3 | The changeset: the yaml trim + header rewrite, the gate pin + comment, the matrix row, the README row, the catalogue row + correction-record annotation, the events/README mirror sweep | Subagent IMPLEMENT (docs+infra child; NEVER invokes Gradle — no Java changes; NEVER commits) | **DONE 2026-12-17** (delegation `deleg_e548767d`, child `sa-0-526c2c07`; P3v parent verification PASS — fresh gate EXIT=0 9/9, diff review, links 68/0, tables balanced, EOL LF, corruption 0) — conditional on D1 = trim (chosen) | the diff over the 6 allowlisted files + the verify report (gate fresh run, diff --check, links, corruption greps, table balance) | every claim cites file:line re-read byte-for-byte; the gate green + self-tests all reject; no Write rule touched; the frozen surfaces untouched |
| 4 | Records: the devlog `## S16-28` section (+ the Contents line) + the CHANGELOG one-liner + the G2 observation recorded (S16-27 handoff) | **Orchestrator** (children do NOT write devlog/CHANGELOG) | **DONE 2026-12-17** — devlog section at :153 (directly above S16-26 :176, one blank line each side) + Contents line :13; CHANGELOG `### Security` entry :291 (first entry; slugger sanity-checked against the shipped S16-26/S16-25 anchors — 2/2 byte-exact); devlog-README range line swept to S16-28 (the pre-existing S16-25/S16-26 omission fixed in the same line); diffstat arithmetic reconciled (+24 devlog, +1 CHANGELOG, +1/-1 README), `git diff --check` EXIT=0, corruption 0/3, LF preserved (CR=0) | the records diff | the section sits directly above the highest-id sibling (`grep -n '^## S'` first — fact 11); the anchor derived by the byte-exact slugger recipe + sanity-checked against two shipped sprint-16 anchors; newest-first CHANGELOG placement; `git diff --check` clean |
| 5 | Fresh independent review (no shared context with the implementer) | Subagent REVIEW (read-only: no edits, no Gradle, no commits) | **DONE 2026-12-17** — verdict APPROVE (delegation `deleg_ce1f0cda`, child `sa-0-db6e8637`): changeset exact (9 files + the plan, base d48323c, no deviation), design contract transcribed faithfully, frozen surfaces untouched, records correctly placed, anchors byte-exact (recipe sanity 2/2), hygiene clean, fresh ungated gate green 9/9; one nit — the link-count scope unreproducible — applied in the same change (the Verification paragraph now records the scope + the review's independent 495/0 full-scope re-run) | the review report (verdict enum + severity-graded findings with file/location/issue/suggestion) | the Приёмка mapped criterion-by-criterion; the expected changeset checked (`git status --short` — any deviation is itself a finding); findings applied by the parent under re-derived citations |
| 6 | Final report (Russian) | Orchestrator | **DONE 2026-12-17** — delivered in the chat | the report | status/evidence/limits honest; no commit without an explicit user command (the `agentflow-git-workflow` skill) |

Sequencing rationale: a single coherent changeset (the yaml, the gate pin and the docs must
agree — splitting them across children invites contradiction); no parallelism to gain (the
S16-22/S16-26 precedents); the records phase waits for the child's final text; the review is
fresh-eyes by rule. D2 = skip removes the live-stack phase entirely. Estimates: P2 ~15 min,
P3 ~1-2 h, P4 ~30 min, P5 ~30 min — the whole task fits the half-day guidance for P1.
The tree stays dirty between phases (no commits until the user commands them).

## Dispatch-context requirements (self-contained — children see nothing of this session)

Every child brief carries: the repo root (`D:\Project\AI\AGENTFLOW`), the task id + the verbatim
Результат/Приёмка, the VERIFIED FACTS table above (re-checked fresh at dispatch time, never
recalled from compacted context), the D1/D2 recorded answers, the design contract above
(transcribe, do not renegotiate), the explicit ALLOWLIST (phase 3: `infra/kafka/users/agentflow-workflow-worker.yaml`,
`scripts/check-kafka-users.sh`, `docs/architecture/kafka-kubernetes.md` §5, `infra/kafka/users/README.md`,
`docs/architecture/kafka-topics.md`, `docs/architecture/events/README.md` — nothing else) + the
do-not-touch list (the exclusions below), the conventions the child cannot infer (English docs
and comments; one-source-of-truth; no identifiers/line numbers from memory — re-read byte-for-byte
against the tree; the token-corruption shapes (`***`, mid-token `...`); Windows `/tmp` invisible
to native tools — the native scratch dir everywhere; the gate-run discipline: foreground, capture
to a log file, `echo EXIT=$?`, never a pipe), the gate environment (the P2 venv path +
`AGENTFLOW_GATE_PYTHON`), and the report schema (files changed with paths, the verify outputs,
`docs_summary_for_changelog` — one terse entry the orchestrator places, follow-ups discovered).
For the REVIEW child: the expected changeset (the `git status --short` file list — any deviation
is itself a finding) + the diff + this plan + the Приёмка + the invariants checklist — no
implementer context; the hard constraints (read-only: no file edits, no Gradle, no commits; the
final gate stays parent-owned); the structured output schema (verdict enum + severity-graded
findings) so the verdict is machine-checkable.

## Exclusions for every dispatch context

- Do NOT touch the Write rules on run-resumed/run-rejected or the step-ready/run-finished Write
  operations — the producer-side alignment is S16-27 (P2), a separate PR (fact: G2).
- Do NOT touch any other identity's CRs (api/ingestion-worker/smoke/operations), the KafkaTopic
  CRs, the Kafka CR, the NetworkPolicy manifests, the chart values or `check-helm-kafka.sh`.
- Do NOT rewrite frozen history (fact 10) — verify-and-report only; the correction record gets a
  dated ANNOTATION, never a rewrite.
- Do NOT touch the drill-evidence blocks (`kafka-kubernetes.md` :356-365, `metrics.md` :351-352)
  — point-in-time records.
- Do NOT edit the S16-28 task text in `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (the plan file carries
  no status convention — completion is recorded in devlog/CHANGELOG).
- Do NOT create an ADR (no trigger fires — the Decisions section).
- Children do NOT write devlog/CHANGELOG (the orchestrator places them with the re-derived
  anchor); children do NOT commit, push or merge.
- Do NOT run Gradle — no Java/contract surface changes; the relevant gate is
  `scripts/check-kafka-users.sh` (plus CI `kafka-users-gate`). State honestly in the report that
  no Gradle gate applies.

## Acceptance mapping (Приёмка → evidence)

| Приёмка clause | Evidence (phase) |
|---|---|
| review-решение задокументировано (devlog/ADR) | the devlog `## S16-28` section + the yaml header comment + the matrix note (P4; no ADR — the Decisions section) |
| при trim — gate `check-kafka-users.sh` ... зелёные | the fresh gate run: exit 0 + the PASS line + 9/9 self-tests (P3 child run + P4/P5 parent re-run) |
| при trim — матрица §5 обновлены | the `kafka-kubernetes.md` §5 row + the README row + the catalogue/mirror consistency (P3 diff + P5 review) |
