# Plan — S16-27: Producer-side alignment: step-ready/run-cancelled/run-finished have no code producer

**Status:** DECISIONS CONFIRMED 2026-12-17 (one clarify batch: D1=1, D2=1, D3=2). Recon complete (fresh sweep, HEAD `5cd240c`, clean tree). Implementation NOT started — this document is the execution plan; dispatch follows the user's go.

## 1. Task (verbatim — AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2702-2705)

> ### S16-27 — Producer-side alignment: step-ready/run-cancelled/run-finished have no code producer (P2)
> Действия: зарегистрировано по итогам S16-26 (finding N1): Producer-колонка каталога `docs/architecture/kafka-topics.md` для топиков `step-ready`/`run-cancelled`/`run-finished` (+ KafkaTopic CR-ы и ACL Write rules в `infra/kafka/users/agentflow-workflow-worker.yaml`) описывает продюсеров, которых нет в коде — для этих трёх топиков в `apps/agentflow-app/src` нет ни одного producer-пути (outbox энкулит только `run-requested`/`run-resumed`/`run-rejected` + ingestion leg). Требуется решение: явно пометить declared surface в каталоге (со ссылкой на S16-21 revisit / event-driven-worker territory, возможно ADR) или реализовать продюсеров.
> Результат: Producer-колонка каталога соответствует коду либо declared surface явно помечен.
> Приёмка: каждое producer-утверждение в каталоге подтверждено кодом или явно помечено как declared surface со ссылкой на решение.

## 2. Verified facts (fresh recon 2026-12-17; HEAD 5cd240c; clean tree)

| # | Fact | Evidence (file:line) |
|---|------|----------------------|
| F1 | Code producers exist for exactly five topics: run-requested, run-resumed, run-rejected, ingestion-requested, indexed | RunService.java:581,587; ApprovalService.java:504,534 (run-resumed), :520,554 (run-rejected); DocumentService.java:216,312,318 + DocumentUploadCommitter.java:123 (ingestion-requested); IngestionService.java:370,375 (indexed) |
| F2 | Zero producer paths for step-ready/run-cancelled/run-finished in apps/agentflow-app/src (main + test). The cancel endpoint exists but does not enqueue | grep 2026-12-17 = 0 hits across both source sets; WorkflowRunController.java:434 (cancelRun — DB transition only, no outbox enqueue) |
| F3 | Divergent producer-claim surfaces (beyond the task's literal scope) | Catalog: kafka-topics.md:58-59 (header note "the producer column names the module that publishes it through the outbox"), :65-67 (the three rows), :186 (key table). Mirror: events/README.md:104-110 (header; also the "Six topics" drift vs its own 8-row table), :115-117 (rows). module-api.md:106 (all six workflow events listed as "Published event types"), :166 (ai parenthetical "the run terminal state publishes through workflowexecution / outbox"), :193 (messaging "The six from §7" — verify). infra/kafka/topics/README.md:32-34 ("all eight declared topics are the ones the application actually produces/consumes"), :39-41 (mapping rows). CR comments: workflow-topics.yaml:70 (step-ready), :90 (run-cancelled), :110 (run-finished) |
| F4 | Write rules without a code producer | agentflow-workflow-worker.yaml:22-28 (step-ready), :49-55 (run-finished); header :7-9 attributes production to "workflow engine / execution worker"; :18 names S16-27 as the sibling producer-side review. agentflow-api.yaml:51-57 (run-cancelled). Gate pins: check-kafka-users.sh:156 (api run-cancelled Write), :164-165 (worker step-ready/run-finished Write). Matrix: kafka-kubernetes.md:169-170 |
| F5 | G2 (S16-28 handoff) — delivery identity for run-resumed/run-rejected unresolved; the publisher wiring has NO role gate | Producers: ApprovalService (API web layer) + ApprovalExpiryScheduler (worker role). OutboxPublisherLifecycle.java:69-72: gated ONLY by agentflow.kafka.producer.enabled + agentflow.database.enabled — no role condition. application-kubernetes.yml:72 hardcodes enabled: true. No per-role override in infra/helm/agentflow/templates (grep 2026-12-17 = 0); values.yaml carries no producer key (only the :292 comment); values-local.yaml:39 disables the producer for the demo overlay. The claim is topic-agnostic (OutboxPublisherService.java:199-208 — selectForClaim by age, claim by id). ACL sets: api = run-requested/run-cancelled/ingestion-requested; worker = step-ready/run-finished/run-resumed/run-rejected; ingestion = indexed. A cross-identity claim → TopicAuthorizationException → PERMANENT_FAILURE (KafkaMessageDeliverer.java:245-248, classifyFailure :258-284) → row held terminal for the DLQ |
| F6 | Precedents and infrastructure | S16-26 (consumer-side marking, no ADR) + S16-28 (ACL trim, no ADR) plans; correction record kafka-topics.md:234-254 (S16-26 + S16-28 update annotations — the annotation style precedent). Devlog insertion: directly above the S16-28 section (sprint-16 file; verify neighbors fresh at records time). CHANGELOG sections: Fixed :298 / Security :289 / Added :20 — terse one-line form. Gate venv present (VENV_OK). scripts/check-links.py is NOT in the repo (use the skill copy from native scratch). Annotation decision links: ADR-033 (DB polling of record; Option B rejected; revisit only if event-driven pickup latency becomes a requirement), S16-21 plan (Option A landed — traceparent persistence; the revisit = event-driven-worker territory) |

## 3. Decisions (CONFIRMED 2026-12-17 — one clarify batch, recommended-first)

| Gate | Decision | Consequence |
|------|----------|-------------|
| D1 — scope fork | **1: mark the declared surface** (no app code) | Catalog + mirrors + infra surfaces get explicit declared-surface annotations with decision links (ADR-033 / S16-21 revisit / S16-26 record). No producer implementation. |
| D2 — surface scope | **1: full consistency** | One PR aligns every surface carrying the same producer-claim class (the F3 list), including the small "Six topics" drift in the mirror header. The gate is touched because the Write rules change (D3=2). |
| D3 — G2 handling | **2: full resolution within S16-27** | The ACL/matrix/gate alignment for run-resumed/run-rejected (and the producerless Write rules) lands in this PR, driven by the P2 spike verdict. One PR = one problem: the ACL alignment IS the producer-side alignment. |
| D4 — ADR | derived, not asked | No ADR under D1=1 — no ADR trigger fires (precedent S16-26/S16-28). The decision record lives in the devlog section + the catalog/matrix annotations. If the spike verdict requires an app-code change, the escalation rule (§6) applies instead. |

## 4. Design contract (the changeset must satisfy)

1. Every producer claim in the catalog is either backed by code (the five F1 topics) or explicitly marked as a declared surface with a link to the decision (ADR-033 / S16-21 revisit / S16-26 record). The header note (kafka-topics.md:58-59) gains the producer-side caveat mirroring the existing consumer-side caveat.
2. Mirror parity: events/README.md rows + header match the catalog; the "Six topics" drift is corrected to the eight-topic reality (the catalog's own count).
3. module-api.md: the workflowexecution "Published event types" surface marks the three topics as declared surface; the ai-module parenthetical (:166) is corrected (the run terminal state is persisted in workflow_events — not published to a topic); the messaging "six from §7" count (:193) is verified/corrected.
4. Infra parity: infra/kafka/topics/README.md (:32-34 sentence + mapping rows), workflow-topics.yaml CR comments (:70/:90/:110), the users-yaml headers, the kafka-kubernetes.md §5 matrix, and the check-kafka-users.sh gate all reflect the final ACL state + the declared-surface story.
5. G2 resolved per the spike verdict: the delivery-identity story is documented (devlog + matrix + yaml header) and the ACL/matrix/gate reflect the aligned state.
6. No app-code edits under apps/agentflow-app/src (D1=1). Infra/config (Helm values, Strimzi CRs, gate scripts, docs) are in scope (D3=2).
7. No frozen-history edits (past-task devlog sections, old plans, tracing-walkthrough.md:336, sprint-06/15 devlogs).

## 5. Phases (workstreams → owners)

| Phase | Workstream | Owner | Parallel | Deliverable | Acceptance |
|-------|-----------|-------|----------|-------------|------------|
| P0 | Recon — fresh sweep of producers, surfaces, gates, insertion points | orchestrator | — | verified-facts table (§2) | done (this document) |
| P1 | Decision gates D1-D3 | orchestrator + user | — | decisions recorded (§3) | done (clarify form 2026-12-17) |
| P2 | G2 evidence spike — (a) effective per-role producer wiring: values.yaml full read + configmap/deployment templates; (b) classifyFailure full code for TopicAuthorizationException; (c) race reality per environment (demo overlay vs base deploy) | read-only subagent | with P3a | verdict report: A (per-role enablement exists) / B (all roles publish — race real) + the recommended alignment target | verdict cites file:line evidence; zero edits |
| P3a | Docs marking — catalog + mirror + module-api + infra topics README + CR comments (declared-surface annotations, decision links, drift corrections) | subagent (docs; NEVER runs Gradle) | with P2 | annotated surfaces per §4 items 1-3 | every producer claim backed or marked; links resolve; frozen history untouched |
| P3b | ACL/matrix/gate alignment — users-yaml headers + rules, users README, kafka-kubernetes.md §5 matrix, check-kafka-users.sh pins, (chart values + check-helm-kafka.sh only if verdict B/c requires chart changes) | subagent (infra) | after P2 + P3a | aligned ACL state per verdict | gate green; matrix ↔ yaml ↔ gate agree; declared-surface story coherent |
| P4 | Records — devlog section (directly above the S16-28 section) + CHANGELOG entry (Fixed or Security per the final changeset shape; terse one-line) + plan living record | orchestrator | — | records land | devlog anchor ↔ CHANGELOG link resolve; ordering per references/changelog-ordering.md |
| P5 | Fresh review — independent read-only pass over the full diff | read-only subagent | — | structured verdict | every §4 contract item verified; no unmarked claims; gate/matrix/yaml parity |
| P6 | Final report — honest summary + limitations | orchestrator | — | report | no commit/push/merge without an explicit user command |

## 6. Spike verdict tree + escalation rule

- **Verdict A** — the chart renders per-role producer enablement (the recon grep missed it): align the Write sets to the per-role publish reality (infra-only).
- **Verdict B** — all roles publish in a base deploy (profile default true, no override found): the cross-identity race is real. Infra-only alignment: single-publisher-role wiring (chart values — the producer enabled only where the enqueue+delivery pattern holds) + Write-set consolidation to the publishing identity(ies) + gate/matrix/README updates.
- **Escalation** — if the only correct fix requires app code (e.g. a topic-aware claim in selectForClaim), the alignment subagent STOPS before any apps/ edit: the orchestrator reports to the user — either an infra-only mitigation fully resolves the question, or a P1 follow-up is registered with the spike evidence. D1=1 (no app code) wins over D3=2 (full resolution) when they conflict.

## 7. File ownership split (no overlap between P3a and P3b)

- **P3a (docs child):** docs/architecture/kafka-topics.md; docs/architecture/events/README.md; docs/architecture/module-api.md; infra/kafka/topics/README.md; infra/kafka/topics/workflow-topics.yaml (comments only).
- **P3b (infra child):** infra/kafka/users/agentflow-api.yaml; infra/kafka/users/agentflow-workflow-worker.yaml; infra/kafka/users/README.md; docs/architecture/kafka-kubernetes.md (§5 matrix); scripts/check-kafka-users.sh; infra/helm/agentflow/values*.yaml + scripts/check-helm-kafka.sh (only if verdict B/c requires chart changes).

## 8. Dispatch context requirements (subagent briefs are self-contained)

Each child brief pastes: the verbatim task (§1), the relevant verified-facts rows (§2), the design contract (§4), its file ownership (§7), the exclusions (§9), and the verification commands (§10). Children do not share conversation state; children never commit; the docs child never runs Gradle; the spike/review children are read-only.

## 9. Exclusions

- No producer implementation for the three topics (D1=1) — that is the S16-21 revisit / event-driven-worker territory; register a follow-up only if the user asks.
- No app-code edits under apps/agentflow-app/src (escalation rule §6).
- No per-event JSON schemas under contracts/ — the envelope-only state (contracts/AGENTS.md claims "the payload of every event" while only envelope-v1.json exists) is a pre-existing gap: observation for the final report, not absorbed into this PR.
- No frozen-history edits (§4 item 7).
- No consumer implementation, no new topics, no schema changes.
- No commit/push/merge without an explicit user command (standing convention).

## 10. Verification

- P3a: grep sweep — zero unmarked producer claims across the F3 surfaces; link check with the skill copy of check-links.py (native scratch path, not the repo); no Gradle (docs-only changeset).
- P3b: scripts/check-kafka-users.sh (gate venv) green with the final pins; scripts/check-helm-kafka.sh green if chart values changed; scripts/check-kafka-topics.sh only if the CRs changed (expected: comments only → gate unaffected).
- P5: independent re-verification of §4 items 1-7 + the gate/matrix/yaml parity.
- Final: orchestrator git-diff review. ./gradlew check is NOT required (no Java/resource changes) — if any apps/ file appears in the diff, the escalation rule already fired and the check becomes mandatory.

## 11. Acceptance mapping (task Приёмка)

"Каждое producer-утверждение в каталоге подтверждено кодом или явно помечено как declared surface со ссылкой на решение" → P3a marks every F3 catalog/mirror surface; P5 verifies each claim individually; the devlog section (P4) carries the decision record with the ADR-033 / S16-21 links.

## 12. Honest limitations

- The F5 race reading is grep-based (template grep = 0, profile default true), not a live-cluster drill — the P2 spike settles it before any alignment edit.
- The demo cluster overlay disables the producer (values-local.yaml:39) — the race is not observable there today; the exposure is a base/production deploy shape.
- The S15-42/S15-48 drills are frozen history; they exercised the old wiring per identity. The new gates pin the new state; no past drill is re-run or edited.
- If the spike verdict requires app code, the scope escalates (§6) — the plan does not silently widen into apps/.

## 13. P2 spike verdict (recorded 2026-12-17, read-only spike, zero edits)

**Verdict: B** — the chart renders NO per-role producer enablement. `application-kubernetes.yml:71-72` hardcodes `agentflow.kafka.producer.enabled=true` (no env placeholder; grep for the env key under `apps/agentflow-app/src/main/resources` = 0); `infra/helm/agentflow/templates/` has 0 producer matches (configmap.yaml:11-14 renders configMap.data generically; deployment.yaml:64-103 renders role env + client-id + secretRefs only). Every kafka-wired base deploy gives all three roles a publisher loop (gates: `OutboxPublisherLifecycle.java:69-72` = producer.enabled + database.enabled, no role condition) over a topic-agnostic claim (`OutboxEventRepository.java:220-233` — selectForClaim/claim carry no topic/role filter). The cross-identity produce race is REAL in that shape.

**F5 correction (carried into P4 records):** `TopicAuthorizationException` is NOT explicitly classified — `classifyFailure` (`KafkaMessageDeliverer.java:258-292`) handles only null/Timeout→AMBIGUOUS, AuthenticationException→PERMANENT (:268-279), IAE/NPE/ISE→PERMANENT, NotEnoughReplicas→TRANSIENT; the fallback for any other Kafka fault is TRANSIENT (:290-291). Consequence chain: wrong-identity claim → TRANSIENT → bounded retry (`OutboxPublisherService.java:268-288`, max-attempts 5, `application.yml:106`) → the row stays re-claimable by ANY role (`OutboxEventRepository.java:223`) so the ACL-holding identity may eventually deliver it (delayed delivery + inflated publish_attempts); if wrong-identity claims exhaust attempts first → terminal FAILED (`next_attempt_at` NULL) held visible for DLQ pending manual redrive. Distinct path: bad SCRAM credentials (AuthenticationException) ARE permanent.

**Demo overlay:** producer OFF for ALL roles (`values-local.yaml:39`, shared configMap → envFrom) — the race is NOT observable there; runs are DB-polling driven (`values-local.yaml:35-44`; clean-room premise). Compose-local: single process, single identity — unaffected.

**app_code_required = false.** Escalation trigger for P3b: the per-role env-knob shape may require a `${AGENTFLOW_KAFKA_PRODUCER_ENABLED:true}` binding in `application-kubernetes.yml` for `check-helm-kafka.sh` Gate 6 (:367-375 — every rendered AGENTFLOW_KAFKA_* key must be bound) — an apps/ resource edit. P3b MUST first verify Gate 6's actual scan scope (read the script + run it): if a gate-clean mechanism exists (e.g. per-role Spring args rendering — command-line args outrank env/yml and are not AGENTFLOW_KAFKA_* env keys), use it; only if the binding is genuinely required and no gate-clean shape exists, escalate per §6 — do NOT edit apps/ unilaterally.

**Gate pins P3b must preserve or update in the same PR:** `check-helm-kafka.sh` Gate 4 (:217-222 pins producer "false" in the overlay render — do not flip `values-local.yaml:39`), Gate 5 (:284-288 the kafka-wired render's ConfigMap carries EXACTLY four AGENTFLOW_KAFKA_* keys — no producer key in base configMap.data), Gate 6; `check-kafka-users.sh:154-176` Write pins (update together with the Write-set change); clean-room premise "app producer OFF (demo posture)" (`clean-room-k8s.sh:20,55,691`; `scripts/README.md:2059,2073`).

**Enqueue map (delivery identities):** run-requested ← api (RunService.java:576-587 via WorkflowRunController:192); run-resumed ← api (ApprovalService.java:496-505 via ApprovalController:164); run-rejected ← api web (ApprovalController:175) + workflow-worker expiry sweep (ApprovalExpiryScheduler.java:143 — gated on agentflow.worker.approval-expiry-enabled, default false, set NOWHERE in infra/resources; only scripts/e2e-approval.sh:72-73 passes it in compose); ingestion-requested ← api (DocumentService.java:211-235/284-320 — the retry path has NO wired controller caller); indexed ← ingestion-worker (IngestionService.java:360-383 via DocumentIndexingWorker:402).

**Single-publisher target (verdict B, plan §6):** the api role is the only publisher; the api identity holds Write on all five produced topics (run-requested, run-resumed, run-rejected, ingestion-requested, indexed); the workflow-worker identity drops all four Write rules (step-ready/run-finished = declared surface per D1=1; run-resumed/run-rejected delivered by the api identity); the ingestion identity trims its Write on indexed (keeps Read ingestion-requested + group Read). Matrix §5, users README, yaml headers and the gate pins record the delivery-identity story (topic-agnostic claim + per-role SCRAM identities → single publisher).

**Stale-javadoc observations (apps/ — NOT edited under D1=1, noted for the devlog):** `OutboxPublisherLifecycle.java:39-40` claims the gate is "explicit per role in the Kubernetes values" (unbacked — no values file carries a producer key); `ApprovalExpiryScheduler.java:49-51` claims the expiry flag is "enabled explicitly by the workflow-worker role" (unbacked); `DocumentService.retryFailed` (:284-320) has no wired caller in main/java.

## 14. Living record — P3a/P3b/P4 results (orchestrator, 2026-12-17)

**P3a (docs subagent — parent-verified):** five owned files (+55/−20); every F3 surface marked or corrected per §4 items 1-3; the S16-26/S16-28 frozen text byte-identical; linkcheck 0 broken over the edited subset (the repo-wide scan's 15 unresolved links are pre-existing placeholders in frozen plans — not owned); the "Six topics" drift corrected (D2); no Gradle (docs-only changeset).

**P3b mechanism decision (Gate 6 empirical):** the env-knob shape would require an apps/-side binding (an `AGENTFLOW_KAFKA_PRODUCER_ENABLED` env key bound in `application-kubernetes.yml`) — blocked under D1=1. The gate-clean mechanism chosen: per-role Spring command-line args (`roles.<role>.args`) — args outrank env/yml property sources, are not `AGENTFLOW_KAFKA_*` keys, and render only when `kafka.enabled`. No apps/ edit anywhere in the changeset; the §6 escalation did not fire (app_code_required=false confirmed).

**P3b (infra subagent — parent-verified):** nine owned files — api identity = the five produced-topic Writes (run-cancelled removed — declared surface); workflow-worker = `acls: []` (the CR kept for SCRAM client attribution); ingestion = the indexed Write moved to api; `EXPECTED_ACLS` pins + the tenth self-test (a Write planted on the zero-ACL identity rejected); the chart `roles.<role>.args` + the schema shape; the §5 matrix rows + the wiring paragraphs; the users README. Both gates re-run by the orchestrator on the final tree: `check-kafka-users.sh` EXIT=0 (10/10 self-tests); `check-helm-kafka.sh` EXIT=0 (8/8 gates). `values-local.yaml` untouched (Gate 4 posture preserved); `check-helm-kafka.sh` untouched (Gate 5: the base configMap carries no producer key; the args are not env keys — Gate 6 unaffected).

**P4 (orchestrator):** the devlog section inserted directly above the S16-28 section + the mirrored Contents line; the CHANGELOG entry at the top of `### Security` (newest-first); the slug derived from the on-disk heading with the slugger sanity-checked 2/2 against the shipped S16-26/S16-28 anchors; `configuration.md` — the Deployment-args table row + the stale overlay clause corrected (verified against `values-local.yaml`: `kafka.enabled: true` since the S16-08 clean-room contract) + the single-publisher cross-reference.

**Tree state at P4 close:** 17 modified files + the untracked plan file on branch `feat/s16-27-producer-side-alignment`; nothing committed. P5 (fresh independent review) + P6 (final report) follow.

**P5 verdict (fresh independent review, read-only subagent, 2026-12-17):** APPROVE — all §4 items 1-7 pass on independent evidence (producer sites re-confirmed, zero-hit sweep re-run, helm template + Dockerfile ENTRYPOINT confirmation, four-surface parity programmatic, slug recomputation exact, hygiene clean); both gates green on the reviewer's own runs (EXIT=0 each — ten/ten self-tests, eight/eight gates). One minor — the partition-key table (kafka-topics.md:188-191) left without an explicit assessment record in the devlog; verified against ground truth by the orchestrator (the table states the key scheme, no producer claim; the "Applied to" column is separately stale — the workflow_run row lists 4 of 6 workflow topics, pre-existing) and applied within the same change: the devlog "Assessed" paragraph + follow-up candidate (4). P6 final report follows.