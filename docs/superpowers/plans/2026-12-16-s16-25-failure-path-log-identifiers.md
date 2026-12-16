# Plan — S16-25: run/step ids in failure-path log lines (D1/D2/D3 CONFIRMED at the 2026-12-16 gate)

Date: 2026-12-16. Status: **PLANNED — analysis complete; all three gate decisions confirmed by the user (clarify form, submitted 2026-12-16); implementation NOT started (awaits an explicit execute command). Tree clean at `eaec47b` (main).**

Task source: `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` §Sprint 16, task `S16-25` (P1, `:2692`).

Predecessors: `docs/superpowers/plans/2026-12-14-s16-06-spike-report.md` (finding F4; investigation story `:130-138`), `docs/observability/tracing-walkthrough.md` §5 point 3 (`:254-258`) + verdict paragraph (`:274-279`) + §8 table row (`:350`), devlog `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` (S16-06 Honest limits `:80`, registered bullet `:88`), plan precedents `2026-12-14-s16-21-single-trace-continuity.md` and `2026-12-15-s16-22-persistence-span-decision.md` (LANDED-row shape, frozen-registration precedent, phase-table shape).

## Task (verbatim)

> ### S16-25 — run/step ids in failure-path log lines (P1)
> Действия: зарегистрировано по итогам S16-06 (spike F4): failure-path log lines не содержат run/step identifiers — строка `StepFailureClassifier` не несёт ID, permanent failure не производит WARN/ERROR line с identifiers (только outbox line содержит run ID). Ослабляет приёмку S16-06 (исследование одной ошибки без println). Механизм решения — с учётом pinned MDC-whitelist (five keys, `standards.md` §Logs): identifiers в message body либо расширение whitelist, с privacy-ограничениями.
> Результат: failure-path log lines несут run/step identifiers (или документально зафиксированное решение) + WARN severity для permanent failure.
> Приёмка: по одному failure run можно найти все его log lines по identifier без временной инструментации.

## Verified current state (fresh reads 2026-12-16 — every line re-read against the tree)

| Element | Evidence | State |
|---|---|---|
| The classified-fault DEBUG line | `StepFailureClassifier.java:71-77` — `log.debug("step failure classified as {} (retryable={}): {}", …)` | exists, carries **no run/step id**; `classify(Throwable)` is a pure stateless function (javadoc `:30-37`), called from exactly one production site: `WorkflowWorker.java:1035` |
| Throwing-fault path (catch Throwable) | `WorkflowWorker.java:1031-1067` — classify → FAILED (permanent) or RETRY_WAIT → `transitionStepError` `:1057-1065` | **no log line with ids anywhere on this path** |
| Non-throwing FAILED (decided domain outcome) | `WorkflowWorker.java:1016-1021` | **no log line** |
| Limit-breach closure | `WorkflowWorker.java:1200-1217` (`failRunDueToLimit`, called from `:952`, `:1027`, `:1048`) | silent at step level; the poll-loop catch `:578-587` logs INFO **with runId** (limit accounting: "run {} stopped at the {} execution limit") |
| Run-level terminal FAILED | `WorkflowWorker.java:1374-1378` (`reconcileRun`, `transitionRun(… FAILED, "run.failed")` at `:1377`) | **no log line** |
| Existing message-body id convention | `WorkflowWorker.java:619-622`, `:687-690`, `:1270-1271` ("run {} step {} …") | the worker already embeds run/step ids in log message bodies — D1's chosen mechanism is an established convention, not a new one |
| MDC whitelist — five pinned keys | `StructuredJsonLogstashEncoder.java:34-36` (`WHITELISTED_MDC_KEYS`), `TelemetryCatalogue.java:331-336` (`ALLOWED_LOG_MDC_KEYS`), gate `TelemetryPrivacyTest.java:374-384` (`log_whitelist_is_exactly_the_pinned_keys` — exact match, both directions), `standards.md:79-84` (§Logs), `observability/AGENTS.md:19-25` | closed on purpose; extending it = contract change + ADR — **D1 keeps it untouched** |
| Ids are legal in log message bodies | root `AGENTS.md` invariant 9 ("Identifiers live only in traces/logs"); `TelemetryPrivacyTest` scans metric labels, span attributes/names and MDC keys — **not message text** | message-body ids need no catalogue/privacy-test change |
| Redaction discipline for logged reasons | `StepFailureClassifier.java:245-259` (`CheckpointRedactor.redact`, `MAX_REASON_LENGTH = 300`); devlog S16-06 WS1: "Fault events carry only classified and redacted tokens — never raw exception text (invariant 8)" | new lines must carry only the `errorClass` token + `safeReason` — never raw exception text |
| Test harness for worker paths | `WorkflowWorkerTest.java` — DB-free mock harness (`buildWorker` helper, e.g. `:117`); fault tests: transient `:366-367`, permanent `:447-448`, cascade-skip `:141-142` | log assertions attach here |
| ListAppender precedent | `LoggingJsonFormatTest.java:38-61`, `DatabaseConfigurationTest.java:208-209` | the repo's established log-capture pattern |
| Classifier test has no log assertions | `StepFailureClassifierTest.java` (294 lines, verified — no ListAppender, no log assertions) | removing/replacing the classifier DEBUG line breaks no test |
| Walkthrough live claims | `tracing-walkthrough.md:254-258` (§5 point 3 — F4 "Registered as follow-up S16-25"), `:274-279` (verdict — "(F4 — follow-up S16-25, still open)"), `:350` (§8 row) | live "still open" claims — updated to LANDED in the same change (point 4's "(since S16-21 …)" annotation shape is the precedent) |
| Devlog insertion point | sprint-16 devlog headings: `## Contents` `:5`; highest-id sibling `## S16-24` at `:150`; S16-06 section `:58` (Honest limits `:80`, registered bullet `:88`) | new `## S16-25` section goes directly above the S16-24 heading (re-grep `^## ` at docs time); registered bullet `:88` stays frozen (S16-22/23/24 precedent); Honest-limits sentence `:80` is a live "still lack" claim — swept in the same change (skill sweep rule) |
| CHANGELOG head | `## Unreleased` → `### Added`, first entry S16-23 | new terse one-liner at the top of the relevant section per `references/changelog-ordering.md` |
| Link resolver | `scripts/check-links.py` — **absent** from the repo (S16-19 artifact, not landed; re-verified 2026-12-16) | docs verification uses the skill's copy (`agentflow-sprint-execution` `scripts/check-links.py`) from the native scratch dir |
| Tree | `git status --short` empty; HEAD `eaec47b` (main) | clean baseline |

## Gaps

1. **G1 — mechanism decision (message body vs MDC-whitelist extension) — RESOLVED at the 2026-12-16 gate: D1 = message body.** The task text allows both; the whitelist is pinned-exact (gate + catalogue + encoder + standards + AGENTS.md), so extension would be an ADR-level contract change; message body is the existing worker convention (verified above).
2. **G2 — scope boundary ("все его log lines" vs the spike's two concrete gaps) — RESOLVED at the gate: D2 = full journey inside `workflowexecution`** (classified faults + non-throwing FAILED + limit closure + run-level `run.failed`), classifier stays pure, ids on the caller side.
3. **G3 — verification depth — RESOLVED at the gate: D3 = unit tests (ListAppender) + the full `check` gate; no live stack run.**
4. **G4 — disposition of the classifier DEBUG line (design decision within confirmed D2 scope, reported — not a user gate).** The acceptance ("all its log lines findable by identifier") cannot hold for an id-less line, and F4 names the classifier line explicitly; `classify()` must stay pure (D2), so the DEBUG line is **replaced** by the caller-side WARN/INFO lines, which are a strict superset of its content (errorClass + retryable + safeReason). Verified: `StepFailureClassifierTest` asserts no logs → no test breakage.
5. **G5 — disposition of the limit-breach path (design decision within confirmed D2 scope, reported).** `failRunDueToLimit` closes step+run to a permanent FAILED (a "permanent failure" per the Результат) but only the poll-loop INFO (run-level accounting) exists; a step-level WARN inside `failRunDueToLimit` covers all three call sites (`:952`, `:1027`, `:1048`) in one place. The poll-loop INFO stays as-is.

## Design — CONFIRMED mainline (message-body ids, full journey)

Log-line contract. Severity + required elements; exact wording follows the existing "run {} step {} …" convention; slf4j `{}` placeholders only (never `%s` — the JSON encoder lands `%s` verbatim); lines carry `runId` + `stepKey` + (where available) the `errorClass` token + `safeReason`; **never** raw exception text (invariant 8), **never** `tenantId` (convention: run/step only); no MDC writes, no new meters/spans/attributes.

| # | Site (file:line, re-verified at dispatch) | Severity | Required elements |
|---|---|---|---|
| L1 | `WorkflowWorker.runHandler` catch(Throwable) path — permanent branch (`:1035-1067`, at/after the `transitionStepError` call `:1057-1065`) | **WARN** | runId, stepKey, errorClass token, safeReason |
| L2 | same site — transient branch (→ RETRY_WAIT) | **INFO** | runId, stepKey, errorClass token, safeReason |
| L3 | `runHandler` non-throwing FAILED branch (`:1016-1021`) | **WARN** | runId, stepKey (no errorClass — a decided domain outcome; `StepResult` carries only outcome+output) |
| L4 | `failRunDueToLimit` (`:1200-1217`) | **WARN** | runId, stepKey, limit breach details (limitEx errorClass + safeReason) — one site covers all three callers |
| L5 | `reconcileRun` FAILED branch (`:1374-1378`, the `"run.failed"` transition) | **WARN** | runId (terminal run closure) |
| L6 | `StepFailureClassifier.classify` DEBUG line (`:71-77`) | **removed** | the L1/L2 caller lines replace its content (superset); the classifier becomes log-free; unused `log` field/imports removed; javadoc sweep (`:39-41` "or a log" sentence stays true — the caller logs the same redacted reason) |

Invariants respected: logging-only change (no state-machine, transition, contract, metric, span, MDC or config change); observability never fails a step; `TelemetryPrivacyTest` needs no change (message text is not scanned; the whitelist stays exactly five keys).

## Artifacts

| # | Artifact | Change |
|---|---|---|
| 1 | `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/application/WorkflowWorker.java` | L1–L5 log lines |
| 2 | `apps/agentflow-app/src/main/java/com/example/agentflow/workflowexecution/application/StepFailureClassifier.java` | L6 — DEBUG line removed, unused log field/imports removed, javadoc consistency |
| 3 | `apps/agentflow-app/src/test/java/com/example/agentflow/workflowexecution/application/WorkflowWorkerTest.java` (preferred — reuses the `buildWorker` mock harness; a dedicated class would duplicate ~100 lines of harness) | ListAppender tests: L1 permanent → WARN with runId+stepKey; L2 transient → INFO with ids; L3 non-throwing → WARN; L4 limit breach → WARN with ids; L5 `run.failed` → WARN with runId; plus a redaction assertion (a secret-shaped fault message appears as `[REDACTED]`, never raw) |
| 4 | `docs/observability/tracing-walkthrough.md` | §5 point 3 (`:254-258`) annotated with the landed state (point 4's "(since S16-21 …)" shape); verdict (`:274-279`) "still open" → landed; §8 row (`:350`) → **LANDED** annotation mirroring the S16-23/S16-24 row shape |
| 5 | `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` | new `## S16-25` section directly above the highest-id sibling (`## S16-24`, currently `:150` — re-grep `^## ` first; insertion only, never a reshape of the non-sorted file) + the `## Contents` line (sibling format copied byte-for-byte) + end-of-sprint marker check + the Honest-limits sweep (`:80` "still lack run/step ids" updated; the registered bullet `:88` stays frozen) |
| 6 | `CHANGELOG.md` | one terse one-liner, newest-first, at the top of the relevant `## Unreleased` section (`### Added` vs `### Changed` per `references/changelog-ordering.md` at docs time), shape `- **S16-25 — …** — [detailed](docs/devlog/sprint-16-e2e-documentation-release-candidate.md#anchor)` with the anchor derived by the byte-exact slugger recipe (never hand-written) |
| 7 | `docs/observability/standards.md` §Logs | optional one-clause clarification that failure-path lines carry run/step ids in the message body while the MDC whitelist stays five keys — decide at docs time (the convention is already established in code; one-source-of-truth rule: link, do not duplicate) |

Unchanged by design: `TelemetryCatalogue.java`, `StructuredJsonLogstashEncoder.java`, `TelemetryPrivacyTest.java`, `contracts/`, `infra/`, all `AGENTS.md` files, OpenAPI, `application*.yml` (no new config), `AGENTFLOW_ARCHITECTURE_AND_PLAN.md`. No ADR (no invariant abandoned, no new dependency/module edge/contract change; the pinned whitelist stays).

## Exclusions (every dispatch context)

- Do NOT extend the MDC whitelist or write any MDC key (D1 = message body; the five pinned keys stay exact — the gate fails otherwise).
- Do NOT add id parameters to `StepFailureClassifier.classify` or make it stateful (D2 — the classifier stays pure; ids live on the caller side).
- Do NOT touch `RunStateMachineService`, ingestion, messaging or any other module's log lines — scope = the `workflowexecution` failure journey (D2).
- Do NOT change state-machine/transition logic, event payloads, error taxonomy or persistence — logging only.
- Do NOT log raw exception text or stack traces on the new lines — `errorClass` token + `safeReason` only (invariant 8; `safeReason` is already redacted + bounded).
- Do NOT put `tenantId` in the new lines (convention: run/step ids only).
- Do NOT absorb `S16-26` (kafka-topics consumer table) or the other spike findings — separate follow-ups; this task may NAME them as context, never fix them.
- Do NOT rewrite frozen history: the devlog S16-06 registered bullet (`:88`), ADR-033 `:188`, the s16-21/s16-22 plan mentions — verify-and-report only (the S16-22/23/24 precedent).
- Do NOT edit `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (no status convention in the plan file; completion is recorded in devlog/CHANGELOG).
- Children do NOT write devlog/CHANGELOG (orchestrator-owned, anchor re-derived); children do NOT commit/push/merge.
- No live stack run (D3); no new dependency; no `./gradlew --stop` while any live app depends on the daemon (none here — but never run two Gradle invocations concurrently).

## Decisions — CONFIRMED (2026-12-16 gate; clarify form submitted, user answered all three)

- **D1 — mechanism — CONFIRMED: message body.** The existing WorkflowWorker convention ("run {} step {} …"); the pinned 5-key MDC whitelist unchanged; no ADR. (MDC-whitelist extension NOT chosen — it would change the S13-09 pinned contract: catalogue + encoder + TelemetryPrivacyTest + standards.md + AGENTS.md, ADR-level.)
- **D2 — scope — CONFIRMED: full journey inside `workflowexecution`.** WARN with ids for permanent fault (throwing + non-throwing FAILED), INFO with ids for RETRY_WAIT, run-level line for `run.failed`; the classifier stays pure, ids on the caller side. (Minimal spike-F4-only scope NOT chosen.)
- **D3 — verification — CONFIRMED: unit tests (ListAppender) + the full gate.** Deterministic, fast, inside `./gradlew check`; proves line content + severity. (Live stack run NOT chosen.)
- **Design decisions within the confirmed scope (reported, not gates):** G4 — the classifier DEBUG line is replaced by the caller-side superset lines (the acceptance's "all log lines" cannot hold for an id-less line; no test asserts it); G5 — a step-level WARN inside `failRunDueToLimit` covers the limit-breach permanent closure (the poll-loop INFO stays).

## Decomposition — phases and workstreams

| Phase | WS | Owner | Execution | Deliverable | Acceptance |
|---|---|---|---|---|---|
| 0 | Recon (read-only sweep: task, spike F4, walkthrough, standards, encoder/catalogue/privacy gate, worker failure paths, test harness, devlog/CHANGELOG state, tree) | Orchestrator | **DONE 2026-12-16** — the Verified current state table above | facts pinned file:line | zero leftover changes (tree untouched; no live stack needed) |
| 1 | Decision gate D1–D3 | Orchestrator + user | **DONE 2026-12-16** — all three answered (clarify form, submitted) | this plan's Decisions section | the recorded answers above |
| 2 | WS1 — code + tests: L1–L6 + ListAppender tests | **Subagent WS1** (the single Gradle owner; sequential dispatch) | **DONE 2026-12-16** — child completed (29m42s); brief was at native scratch `s16-25-ws1-brief.md`; landed: L1–L6 sites in `WorkflowWorker.java` (:1021/:1074/:1245/:1415) + log-free `StepFailureClassifier.java` (javadoc :40) + 5 ListAppender tests (4 in `WorkflowWorkerTest`, 1 in `WorkflowWorkerLimitsTest`); `spotlessApply` run by the child | `WorkflowWorker.java` + `StepFailureClassifier.java` + `WorkflowWorkerTest.java` diff; targeted tests green | every failure-path line carries ids + the contract severity; redaction preserved; whitelist/catalogue untouched; `spotlessApply` run |
| 3 | Parent verification of WS1 | Orchestrator | **DONE 2026-12-16** — solo targeted re-run EXIT=0 (`BUILD SUCCESSFUL`, 5 tasks executed, no pipe, log to file); JUnit XML re-derived: WorkflowWorkerTest tests=32 (was 28), WorkflowWorkerLimitsTest tests=8 (was 7), StepFailureClassifierTest tests=26 (unchanged); failures/errors/skipped=0; parent read the full diffs + classified the corruption scan | targeted re-run + fresh JUnit XML counts per class (`tests=N>0`, `skipped=0`, failures/errors=0); `git status` file list vs the report | numbers re-derived from the XMLs, never from the child summary |
| 4 | WS2 — docs: walkthrough annotations + §8 LANDED row; devlog section + Contents + Honest-limits sweep; CHANGELOG one-liner | **Orchestrator** (devlog/CHANGELOG orchestrator-owned; the walkthrough rows may go to a docs subagent that NEVER invokes Gradle) | **DONE 2026-12-16** — orchestrator-native (no docs subagent needed): walkthrough §5 pt-3 + verdict + §8 LANDED row; `standards.md` Logs one clause (message-body ids vs the MDC contract); devlog section (:151) + Contents (:13) + Honest-limits sweep (:81; frozen bullet count=1 untouched); CHANGELOG one-liner at the Added top; slugger sanity-checked against the shipped S16-09+S16-23 anchors (byte-for-byte); check-links 441 links / 0 broken; `git diff --check` clean; CR=0 in all four docs | docs diff | anchor derived by the slugger recipe + sanity-checked against two shipped sprint-16 anchors; link resolver (skill copy) green; `git diff --check`; frozen bullet untouched; corruption greps clean |
| 5 | Full gate | Orchestrator | **DONE 2026-12-16** — EXIT=0, BUILD SUCCESSFUL in 1m20s, 8/8 actionable tasks executed, 0 FROM-CACHE; the full `test` task ran (12-task graph incl. spotlessCheck); TelemetryPrivacyTest fresh XML: tests=7, failures=0, errors=0, skipped=0 | `./gradlew :apps:agentflow-app:check --rerun-tasks` exit 0 (captured to a log, no pipe) | BUILD SUCCESSFUL with real execution; `TelemetryPrivacyTest` green inside the gate |
| 6 | Fresh review (no shared context with the implementer) | **Subagent REVIEW** (read-only: no edits, no Gradle, no commits) | **DONE 2026-12-16** — fresh read-only subagent (`deleg_5d1106d0`, 345s): **APPROVE**, 10/10 criteria PASS, changeset matches the expected 8+1 file list exactly, one nit (the devlog L6-bullet wording) — applied in the same change | verdict + severity-graded findings (structured schema) | the Приёмка mapped criterion-by-criterion; ids present on every failure-path line; severity per contract; redaction; whitelist unchanged; frozen history intact; expected-changeset deviations are findings |
| 7 | Final report (Russian) | Orchestrator | **DONE 2026-12-16** — final report delivered (Russian); tree left dirty for review; no commit/push/merge without an explicit user command | the report | status/evidence/limits honest; no commit/push/merge without an explicit user command |

Sequencing rationale: WS1 is the only Gradle owner — concurrent `./gradlew` invocations corrupt the shared `build/` tree, so dispatch is strictly sequential; WS2 cites the landed wording → after WS1; the full gate runs ONCE after all workstreams land (never per child); the review is fresh-eyes by rule. The tree stays dirty between phases (no commits until the user commands them).

## Dispatch-context requirements (self-contained — children see nothing of this session)

**WS1 (code+tests) brief carries:** repo root (`D:\Project\AI\AGENTFLOW`); task id + the verbatim Результат/Приёмка; the VERIFIED FACTS table above re-checked fresh at dispatch time; the L1–L6 log-line contract with exact sites, severities and required elements; conventions the child cannot infer (lowercase snake_case `@Test` names; slf4j `{}` placeholders, never `%s`; Google Java Format — run `./gradlew spotlessApply` after Java edits; the mock harness style of `WorkflowWorkerTest` with the `buildWorker` helper; ListAppender precedent `LoggingJsonFormatTest.java:38-61`); the exclusions list; verification commands with exit-code discipline (foreground, capture to a log file, echo the exit code on the next line, read the log — never a piped exit; targeted run `./gradlew :apps:agentflow-app:test --tests '*WorkflowWorkerTest*' --tests '*StepFailureClassifierTest*'`); host quirks (the token-corruption `***`/`...` shapes — grep generated files for both; Windows `/tmp` invisible to native tools — use the native scratch dir); the report schema (files changed with paths, tests added + real counts read from the JUnit XMLs, gate results with `actual_exit_code`, `docs_summary_for_changelog` — one terse entry the orchestrator will place, follow-ups discovered). **No devlog/CHANGELOG writing, no commits.**

**REVIEW brief carries:** the diff + this plan + the Приёмка + the invariants checklist; explicit hard constraints (read-only: no file edits, no Gradle, no commits; the final gate stays parent-owned); the expected changeset (the `git status --short` file list — any deviation is itself a finding); a structured output schema (verdict enum + severity-graded findings with file/location/issue/suggestion).

## Out of scope / honest limits (pre-registered)

- Logging-only change: no state-machine, transition, contract, metric, span, MDC, config or schema change; `./gradlew integrationTest` is not required by this change set (no DB/Kafka surface touched) — the unit tier + `check` gate is the verification (D3).
- `S16-26` (kafka-topics consumer table, P2) and the other spike findings stay separate — named as context, never absorbed.
- The P0 siblings S16-10…S16-19 are not landed (observation, not a blocker: S16-25 is P1 and independent; the S16-22/23/24 precedents proceeded the same way).
- Frozen mentions of S16-25 (devlog registered bullet `:88`, ADR-033 `:188`, the s16-21/s16-22 plan lines) are historical records — they keep their wording; the live artifacts (walkthrough §5/§8, devlog Honest-limits `:80`, CHANGELOG) carry the landed state.
- WARN volume: one WARN per permanent step failure / limit closure / run-terminal FAILED; bounded by the run budgets (retries capped) — failures are rare events; the transient path stays INFO.
- Nothing is committed/pushed/merged without an explicit user command (standing convention); the tree stays dirty between phases.
