# Plan — S16-22: persistence-span decision (Option B CONFIRMED at the 2026-12-15 gate: document the absence; the adopt-JDBC-spans branch stays on record as the revisit path)

Date: 2026-12-15. Status: **DONE — all phases complete: gate D1 CONFIRMED (Option B — document the absence); implementation + records + fresh-eyes review (PASS, one minor finding fixed in-tree); landed via commit `c11f932`, merged via PR #351 (`4e25e97`) — reachable from main (merge-base re-verified 2026-12-16). Closure-gap fix 2026-12-16: this status line refreshed (the stale "tree is dirty / nothing committed" claim) and the devlog S16-06 Honest-limits G5 mention swept to the decided state.**
Task source: `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §Sprint 16, task `S16-22` (P2, `:2677`).
Predecessors: `docs/superpowers/plans/2026-12-14-s16-06-spike-report.md` (G5 verdict `:148`, follow-up §10 `:197`), `docs/observability/tracing-walkthrough.md` §4/§8 (the registered gap), `docs/superpowers/plans/2026-12-14-s16-21-single-trace-continuity.md` (plan shape + the LANDED-row precedent), ADR-033 (the sibling observability decision).

## Task (verbatim)

> ### S16-22 — persistence-span decision (P2)
> Действия: зарегистрировано по итогам S16-06 (spike G5): persistence (JDBC) spans отсутствуют — ноль db/jdbc spans в окне из 411 traces, JDBC-инструментации нет ни в коде, ни в конфиге. Решение: принять Boot JDBC spans (и обновить catalogue/standards) либо документально зафиксировать их отсутствие.
> Результат: решение задокументировано (ADR или запись в `standards.md`/walkthrough).
> Приёмка: решение принято; span inventory walkthrough'а согласован с ним.

This is a decision task: its Результат is a documented decision, and its Приёмка is decision + walkthrough alignment. The two branches have materially different scope (B = docs-only; A = spike + ADR + implementation + live verification).

## Verified current state (fresh reads 2026-12-15 — every line re-read against the tree)

| Element | Evidence | State |
|---|---|---|
| The registered gap | `docs/observability/tracing-walkthrough.md:206` (§4 Persistence row: "ABSENT — zero db/jdbc spans across all 411 window traces; no JDBC instrumentation in code or config (finding G5, spike §5/§6). Decision registered as follow-up `S16-22`"); §8 table row `:344` | the walkthrough already carries the honest absence row — it awaits the decision |
| Spike G5 verdict | `docs/superpowers/plans/2026-12-14-s16-06-spike-report.md:148` (CONFIRMED), `:197` (§10) | the task's fact base |
| No JDBC instrumentation (re-verified today) | grep `datasource-micrometer\|db.statement\|DataSourceObservation\|JdbcObservation` across `apps/agentflow-app/src/main` + `apps/agentflow-app/build.gradle.kts` + `gradle/libs.versions.toml` = zero hits | the absence is still true on the current tree |
| Tracing stack | `spring-boot-starter-opentelemetry` (Boot **4.1.3**, `gradle/libs.versions.toml:15`; `apps/agentflow-app/build.gradle.kts:72`) + `spring-boot-starter-jdbc` (`:100`) + Spring Data JDBC (ADR-009); OTLP config `application.yml:326-331`, `application-local.yml:157-158` | the Micrometer Tracing OTel bridge is present; NO JDBC observation layer |
| Boot 4.1 ships NO built-in JDBC spans | Official Spring Boot 4.1 reference (actuator/observability): "Observability for JDBC can be configured using a separate project. The Datasource Micrometer project provides a Spring Boot starter which automatically creates observations when JDBC operations are invoked." | "принять Boot JDBC spans" in practice = a third-party starter outside the BOM, or the OTel javaagent (image-level change) |
| Closed span vocabulary | `TelemetryCatalogue.ALLOWED_SPAN_NAMES` (`TelemetryCatalogue.java:322`, six names `:324-329`) + `TelemetryPrivacyTest.span_attributes_and_names_in_code_are_closed_vocabulary` (the walkthrough §9 cites `:338`), enforced by `./gradlew :apps:agentflow-app:check` | any new span name/attribute is a gate change in the same diff |
| Trace-content authority | `docs/observability/standards.md`: the new-span rule `:38-40`; forbidden labels `:84-90`; the enforcement paragraph `:92`; §Trace attributes closed vocabularies `:94+` | the decision record's natural home |
| Runtime image | `infra/docker/Dockerfile` — no javaagent; digest-pinned bases; read-only rootfs; non-root uid 10001 | the javaagent variant = an image + compose + helm change surface |
| DB-polling drive model | the worker drives runs by polling (`WorkflowWorker.pollOnce` → `findClaimableRuns`; the walkthrough §4 Consumer row; spike G3 CONFIRMED); the scheduler noise is already 72% of traces (spike F1; `S16-23` open, P1) | JDBC spans would add root/orphan db spans per poll tick — noise amplification |
| Pending mentions of S16-22 | devlog `docs/devlog/sprint-16-e2e-documentation-release-candidate.md:74` (S16-06 Honest limits), `:79` (S16-06 follow-up bullet), `:111` (S16-21 follow-up note); ADR-033 `:187`; the s16-21 plan `:110` | frozen historical records — the S16-21 precedent kept its predecessors' mentions as history; verify, do not rewrite |
| Sprint-16 state | landed: S16-01…S16-06, S16-20, S16-21 (git log `--grep="S16-"`); NOT landed by the available evidence: S16-07…S16-19 (no devlog sections, no commits; `docs/release-readiness.md`, `docs/load-tests/final-report.md`, `scripts/check-links.py` absent) and S16-22…S16-26 | the priority-tension observation (gap G6) |
| Tree | `git status --short` empty; HEAD `2ba43fc` (main) | clean baseline |

## Gaps (blocking first)

1. **G1 — THE DECISION ITSELF (D1: branch A vs B) — RESOLVED at the 2026-12-15 gate: Option B (document the absence).** The task's Результат is the decision; the Приёмка is decision + walkthrough alignment. The clarify form timed out 2026-12-15; the options were re-stated in chat and the user answered "B".
2. **G2 — (branch A only) the datasource-micrometer facts are unverified.** Version, Boot 4.1.3 / Java 25 compatibility, the attribute shape (span names; does it capture `db.statement`/parameters? sanitizer options?), the BOM exemption needed — an evidence-first spike (phase A0) settles them before any implementation.
3. **G3 — (branch A only) privacy design.** JDBC spans carry SQL + parameters (tenant filters, RAG query text) vs the standards.md closed-attribute discipline (`:84-90`; invariants 8/9) — a sanitizer stance + a vocabulary revision are required; `TelemetryCatalogue` + `TelemetryPrivacyTest` change in the same diff.
4. **G4 — (branch A only) ADR.** A new third-party dependency outside the BOM ("Versions change only through a PR" + the BOM rule) → an ADR (Proposed → user review) before implementation.
5. **G5 — (branch A only) noise interaction with S16-23.** DB polling (worker claim, outbox publish, lease recovery) would emit db spans per tick on top of the existing scheduler flood; the adoption decision must weigh S16-23 (suppress/sample) alongside.
6. **G6 — observation (not blocking): priority tension.** S16-22 is P2 while the P0 siblings S16-07…S16-19 are not landed. The rule "do not start P2 while P0 is unstable" targets instability; the landed P0s are green, this task is decision-only (zero runtime risk) and explicitly requested → proceed, recorded here.
7. **G7 — note: the repo has no `scripts/check-links.py` yet** (an S16-19 artifact, not landed) — the docs verification uses the skill's copy (`agentflow-sprint-execution` `scripts/check-links.py`) from the native scratch dir.

## Design — branch B (CONFIRMED mainline — the 2026-12-15 gate): document the absence, docs-only

Decision content (the record's contract — children transcribe, do not renegotiate):

- **Decision:** persistence (JDBC) spans stay ABSENT — a deliberate, documented decision, not an oversight. No JDBC instrumentation is added.
- **Rationale (all verified facts above):** (1) Boot 4.1.x ships no built-in JDBC spans — adoption means the third-party `datasource-micrometer` starter (outside the BOM) or the OTel javaagent (an image/compose/helm change; it does not cover the local `bootRun` path; it instruments far beyond JDBC); (2) privacy — SQL statements/parameters (tenant filters, RAG query text) conflict with the closed-attribute discipline (standards.md `:84-90`; invariants 8/9); (3) noise — DB-polling ticks would add root/orphan db spans on top of the scheduler flood (spike F1; `S16-23` open); (4) value — DB-level timing is already observable via the step spans (`WorkflowWorker#executeStep`), the `workflow_events` trail and the domain meters; the walkthrough's failure-investigation story works without db spans.
- **Revisit criteria:** a measured need for per-query latency visibility (e.g. a slow-query investigation the current signals cannot answer) AND `S16-23` noise resolved → revisit via an ADR (the branch-A design sketch below).
- **Where the record lands:** a short subsection in `docs/observability/standards.md` §Trace attributes ("Persistence (JDBC) spans — S16-22 decision"). The task text allows "ADR или запись в standards.md/walkthrough" — for branch B the standards.md record + the walkthrough alignment is the sufficient, lighter vehicle (no invariant abandoned, no new dependency, no module edge → no ADR trigger fires per the AGENTS.md ADR list).

Artifacts (branch B):

| # | Artifact | Change |
|---|---|---|
| 1 | `docs/observability/standards.md` | new short subsection under §Trace attributes: the decision + rationale + revisit criteria + a pointer to the walkthrough §4 row |
| 2 | `docs/observability/tracing-walkthrough.md:206` (§4 Persistence row) | from "Decision registered as follow-up `S16-22`" to the decided state: ABSENT BY DECISION, pointer to the standards.md subsection; the zero-spans evidence stays (it is the fact base, not a defect claim) |
| 3 | `docs/observability/tracing-walkthrough.md:344` (§8 table row) | a DECIDED annotation mirroring the S16-21 LANDED-row shape ("**DECIDED (S16-22, 2026-12-XX):** absence documented — …") |
| 4 | `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` | a new `## S16-22` section directly above the highest-id sibling (`grep -n '^## S'` first — the file is non-sorted, S16-21 sits at `:85`; insertion follows the newest-first rule, never a reshape) + the `## Contents` line (a sibling's format copied byte-for-byte) |
| 5 | `CHANGELOG.md` | one terse entry, newest-first under `## Unreleased` (`### Added` or `### Changed` per `references/changelog-ordering.md`), shape `- **S16-22 — …** — [detailed](docs/devlog/sprint-16-e2e-documentation-release-candidate.md#anchor)` with the anchor derived by the byte-exact slugger recipe |
| 6 | frozen history — VERIFY ONLY | devlog `:74`/`:79` (S16-06 section) and `:111` (S16-21 section), ADR-033 `:187`, the s16-21 plan `:110` — the S16-21 precedent kept its predecessors' mentions as history; confirm each mention is a historical record (not a live "pending" claim), report, do not rewrite |

No code, no config, no dependency, no catalogue/privacy-test change, no contract change. No Gradle gate applies (docs-only): verification = the link resolver over every changed doc + `git diff --check` + a grep sweep that no live artifact still says "decision registered/pending" for S16-22 + the token-corruption greps (`***`, mid-token `...`) on every changed file.

## Design — branch A (NOT TAKEN — the 2026-12-15 gate answered B): adopt JDBC spans

Stays on record as the revisit path per the branch-B revisit criteria; had the gate answered A, the plan would be re-cut at that gate (the scope is materially larger than a P2 decision task):

- **A0 — evidence spike (subagent, Gradle solo):** settle the datasource-micrometer facts — current version, Boot 4.1.3 / Java 25 compatibility, the observation attribute shape (span names, `db.statement` capture, sanitizer options), the BOM exemption needed; observation-only probes written to a fixed scratch file; the throwaway harness deleted before the child finishes.
- **Gate — ADR-034 (draft `Proposed`, user review):** the new third-party dependency + the privacy stance (sanitized statements only, or statements off) + the noise stance; the rejected alternatives recorded (javaagent; manual spans).
- **A1 — implementation (subagent, Gradle strictly sequential):** the dependency pin (catalog + locking), the starter configuration, the `TelemetryCatalogue.ALLOWED_SPAN_NAMES` + attribute-vocabulary extension, the `TelemetryPrivacyTest` inputs, the standards.md vocabulary rows — all in one diff (the gate fails otherwise).
- **A2 — live verification (ORCHESTRATOR — never dispatched):** stack up, app boot, a run journey, db spans present in Tempo under the run trace; a noise assessment against the S16-23 baseline (db spans per poll tick counted); the fix-forward loop.
- **A3 — docs alignment (subagent docs):** the walkthrough §4 row becomes a live span-inventory entry; §8 DECIDED→LANDED; the standards.md rows; the devlog + CHANGELOG (orchestrator).
- **A4 — fresh review + full gate:** `./gradlew :apps:agentflow-app:check --rerun-tasks` (+ the IT tier if the dependency changes the context) + the fresh-eyes review subagent.
- **Pre-registered risk:** if A2's noise assessment shows the db-span flood is unacceptable without S16-23, the honest outcome is to land S16-23 first or revert to B — report, never absorb.

### Exclusions for every dispatch context (proven-broken / adjacent traps)

- Branch B: do NOT add any JDBC dependency, config key or instrumentation — the decision is "absence"; a code change would contradict the record.
- Branch B: do NOT touch `TelemetryCatalogue.java`, `TelemetryPrivacyTest.java`, `contracts/`, `infra/`, `apps/agentflow-app/src/**` — docs-only.
- Do NOT absorb `S16-23` (scheduler noise), `S16-24`, `S16-25`, `S16-26` — separate follow-ups; the S16-22 record may NAME them as context, never fix them.
- Do NOT rewrite frozen devlog history (the S16-06/S16-21 sections) — the S16-21 precedent kept predecessor mentions as history; verify-and-report only.
- Do NOT edit `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (the task text; the plan file carries no status convention — completion is recorded in devlog/CHANGELOG).
- Do NOT create an ADR for branch B (the task text allows a standards.md/walkthrough record; no ADR trigger fires). For branch A the ADR is mandatory (G4).
- Children do NOT write devlog/CHANGELOG (convention — the orchestrator places them with the re-derived anchor); children do NOT commit.
- Do NOT cite enum/code names or line numbers from memory — every citation in the record is re-read byte-for-byte against the tree before it lands (the S16-21 verification precedent).

## Decisions — CONFIRMED (2026-12-15 gate, user answered: B)

- **D1 — branch — CONFIRMED: Option B, document the absence.**
  **(1) Option B — document the absence — CHOSEN.** The decision record in standards.md §Trace attributes + the walkthrough §4/§8 alignment + devlog + CHANGELOG; docs-only, no code/config/dependency; the Приёмка ("решение принято; span inventory walkthrough'а согласован") closes fully. Rationale: Boot 4.1.x has no built-in JDBC spans (official reference); adoption = a third-party starter outside the BOM or an image-level javaagent; the privacy conflict (SQL parameters vs the closed vocabulary); the noise amplification over the open S16-23; the marginal diagnostic value (step spans + workflow_events + meters already cover DB timing).
  **(2) Option A — adopt JDBC spans — NOT CHOSEN** (the gate answered B). The full branch-A design above: spike → ADR-034 → implementation → live verification → docs → review. Materially larger than the P2 decision-task text; it stays on record as the revisit path.
  **(3) Defer S16-22 until the P1/P0 siblings land (S16-23…S16-26, S16-07…S16-19) — NOT CHOSEN**; the plan file stays as the registered analysis.
- **Not decisions (fixed by the plan, reported as findings):** the record vehicle for B (standards.md + walkthrough — the task text's lighter option); no ADR for B; the devlog/CHANGELOG shapes per convention; the frozen-history treatment (verify, do not rewrite); branch B needs no Gradle gate (docs-only — link resolver + diff check + grep sweep).

## Decomposition — phases and workstreams (branch B mainline; the branch-A phases live in the conditional design)

| Phase | WS | Owner | Execution | Deliverable | Acceptance |
|---|---|---|---|---|---|
| 0 | Recon (read-only sweep: the task, spike G5, the walkthrough, standards, the catalogue, the privacy test, the Dockerfile, the deps, the Boot docs, the sprint state, the tree) | Orchestrator | **DONE 2026-12-15** — the Verified current state table above | facts pinned file:line | zero leftover changes (tree untouched; no live stack needed) |
| 1 | Decision gate D1 | Orchestrator + user | **DONE 2026-12-15** — D1 = Option B (the clarify form timed out; the options re-stated in chat; the user answered "B") | this plan patched: "Decisions — CONFIRMED" + the status line flipped | the recorded answer above |
| 2 | DOCS content: the standards.md decision subsection + the walkthrough §4 row + the §8 row (the frozen-history verify pass included) | Subagent DOCS (docs-only, NEVER invokes Gradle) | **DONE 2026-12-15** — Subagent DOCS (deleg_5d9718a9) delivered the two-file diff; the orchestrator re-verified every claim against the tree: git status/HEAD/diff, check-links 0 broken, `git diff --check` 0, corruption greps clean, identifier-claims byte-for-byte (`TelemetryCatalogue.java:328`, `V3_3_7__create_workflow_events.sql`, plan `:2677`/`:2682`, slug `trace-attributes`), table balance NF=5/6 | the two-file diff + the verify report | every claim cites file:line re-read byte-for-byte; the closed-vocabulary claims match `TelemetryCatalogue.java` exactly; the link resolver + `git diff --check` green; the token-corruption greps clean |
| 3 | Records: the devlog `## S16-22` section (+ the Contents line) + the CHANGELOG one-liner + the live-artifact sweep | **Orchestrator** (children do NOT write devlog/CHANGELOG) | **DONE 2026-12-15** — the devlog section spliced at `:86` (directly above S16-21 at `:96`; `grep -n '^## S'` verified; insertion only, no reshape of the non-sorted file); the Contents line at `:10` (1:1 heading audit 11==11); the CHANGELOG entry first in `### Added` (added-ids S16-22, S16-21, S16-06, S16-05 — newest-first); a duplicated task-id in the entry title was caught by the verification pass and fixed before the review; the anchor slug derived by the byte-exact slugger recipe, sanity-checked against the two shipped sprint-16 anchors (S16-21, S16-05 follow-up) and byte-matched across heading/Contents/CHANGELOG; the live-artifact sweep found zero live "pending S16-22" claims — every other mention classified historical (frozen devlog/ADR-033/s16-21-plan/s16-06-plan records, the S16-21 precedent) | the devlog + CHANGELOG diff | the section sits directly above the highest-id sibling (`grep -n '^## S'`); the anchor derived by the byte-exact slugger recipe + checked against two shipped sprint-16 links; newest-first CHANGELOG placement |
| 4 | Fresh review (no shared context with the implementer) | Subagent REVIEW | **DONE 2026-12-15** — REVIEW subagent (deleg_37625fe8): PASS_WITH_ONE_MINOR_FINDING — all 12 checklist items independently re-derived against the tree; F1 (minor): the devlog attributed the closed-vocabulary quote to §Trace attributes while the sentence sits at `standards.md:92` (§Bounded labels (metrics), Enforcement) — fixed in the same tree; the frozen-history classification and the live-artifact sweep CONFIRMED; observations O1–O4 registered (O1 — the slugger recipe underscore gap — fixed in the skill reference; O2–O4 no action) | the review report | the Приёмка mapped criterion-by-criterion; every identifier/line-number claim re-verified against the tree; findings applied or registered |
| 5 | Final report (Russian) | Orchestrator | **DONE 2026-12-15** — the report delivered; the task's implementation + review are complete in the working tree | the report | status/evidence/limits honest; no commit without an explicit user command |

Sequencing rationale: a single docs workstream — no parallelism to gain (a docs-only child may run alongside Gradle siblings, but there is no Gradle sibling here); the DOCS child never invokes Gradle; the records phase waits for the child's final text (the devlog section quotes the landed wording); the review is fresh-eyes by rule. The tree stays dirty between phases (no commits until the user commands them).

## Dispatch-context requirements (self-contained — children see nothing of this session)

Every child brief carries: the repo root (`D:\Project\AI\AGENTFLOW`), the task id + the verbatim Результат/Приёмка, the VERIFIED FACTS table above (re-checked fresh at dispatch time, never recalled from compacted context), the spike G5 citation, the standards.md/walkthrough current text at the cited lines, the exclusions list, the sibling state (which files are uncommitted), the explicit ALLOWLIST (branch B: `docs/observability/standards.md` + `docs/observability/tracing-walkthrough.md` for the DOCS child; the orchestrator owns the devlog + CHANGELOG) + the do-not-touch list (everything in the exclusions), the conventions (English docs; the one-source-of-truth rule; no memory-cited identifiers), the verification commands with exit-code discipline (foreground, capture to a log, echo the exit code; the skill's `check-links.py` copy from the native scratch dir — the repo has none yet; `git diff --check`; the token-corruption greps), the host quirks (the token-corruption `***`/`...` shapes; Windows `/tmp` invisible to native tools), and the report schema (files changed with paths, the verify outputs, `docs_summary_for_changelog`, follow-ups discovered). For the REVIEW child: the diff + this plan + the Приёмка + the invariants checklist — no implementer context.

## Out of scope / honest limits (pre-registered)

- Branch B changes NO behavior: the absence stays absent — the decision ratifies and documents it; the walkthrough's "zero db/jdbc spans" evidence row stays true (it is the fact base, not a defect claim).
- `S16-23` (scheduler noise, P1), `S16-24`, `S16-25`, `S16-26` stay separate — named as context, never absorbed.
- The P0 siblings S16-07…S16-19 are not landed; this P2 decision task does not depend on them and does not block them (gap G6 recorded).
- Branch A (if chosen): the datasource-micrometer compatibility is a spike fact, not an assumption; the ADR gates the implementation; the noise assessment may honestly revert the branch — reported, never fudged.
- The frozen devlog/ADR/plan mentions of S16-22 are historical records — they keep their wording; the live artifacts (the walkthrough rows) carry the decided state.
- Nothing is committed/pushed/merged without an explicit user command (standing convention); the tree stays dirty between phases.