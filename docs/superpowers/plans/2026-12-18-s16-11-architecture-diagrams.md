# S16-11 — Refresh architecture diagrams against runtime code

**Status:** COMPLETE — P0–P6 done. Gates CONFIRMED (D1–D4, user 2026-12-18); P2a–P2e landed (five parallel docs-only subagents, batch `deleg_91890ece`); P3 parent verification passed; P4 records landed; P5 fresh independent review verdict PASS (0 critical / 0 major / 2 minor — both wording-precision, fixed in P6); P6 verdict fixes applied + re-verified. HEAD `d9f4b77` unmoved — nothing committed; changeset docs-only + the DoD-mandated root CHANGELOG.md record, so the conditional build gate stayed untriggered. Tree dirty, awaiting the explicit commit/merge command.

## Task (verbatim, AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2622-2625)

> ### S16-11 — актуализировать архитектурные диаграммы (P0)
> Действия: сверить context/module/deployment diagrams, state machine, lease/outbox/inbox/RAG/security boundaries с runtime code; убрать устаревшие flows.
> Результат: architecture docs.
> Приёмка: диаграммы описывают реализованную, а не только запланированную систему.

Reading: every named diagram surface is diffed against the runtime code; stale flows are corrected or removed; planned-only surfaces are marked as such or removed. The acceptance criterion is the evidence bar: each diagram element must trace to implemented code, or carry an explicit honest marking. Docs-only task (Результат: architecture docs) — no runtime behavior change is expected; the `check --rerun-tasks` insurance run is conditional (see §Verification).

## Fact base (verified 2026-12-18; tree at `d9f4b77`; every claim re-derivable at the cited file:line)

### Diagram surface inventory (23 mermaid blocks / 20 files)

| Surface (task wording) | File:line of the mermaid block | Task-named | Scope per D4 |
|---|---|---|---|
| context | `docs/architecture/system-context.md:16` | yes | in |
| module | `docs/architecture/module-map.md:40` | yes | in |
| deployment | **absent — gap G1; CREATED per D1=Option 1 (WS-E)** | yes | in |
| state machine (run) | `docs/architecture/run-state-machine.md:41` | yes | in |
| state machine (step) | `docs/architecture/step-state-machine.md:44` | yes | in |
| lease/outbox/inbox | `docs/architecture/durable-execution.md:75` (compact run diagram), `:240` (lease/recovery sequence) | yes | in |
| RAG | `docs/rag/pipeline.md:21`, `:195`; `docs/rag/README.md` (1 block) | yes | in |
| security boundaries | `docs/security/agent-actions.md:26`; `docs/security/authentication-authorization.md:27`; `docs/threat-model/agent-execution.md:47` | yes | in |
| document lifecycle | `docs/architecture/document-lifecycle.md` (1) | adjacent (index-promised) | in (D4=Option 1, WS-C) |
| event surface | `docs/architecture/events/README.md` (1) | adjacent | in (D4=Option 1, WS-B) |
| module API | `docs/architecture/module-api.md` (1) | adjacent | in (D4=Option 1, WS-A) |
| ai / tools / storage / error-taxonomy / database-migrations | `docs/ai/README.md`, `docs/ai/provider-configuration.md`, `docs/tools/README.md`, `docs/storage/garage-s3.md` (2), `docs/architecture/error-taxonomy.md`, `docs/architecture/database-migrations.md` | out | observations only (D4=Option 1) |

Index context: `docs/architecture/README.md:70` — "The two Mermaid diagrams are the navigational anchors" (system-context + module-map); the "Execution diagrams" paragraph names run/step state machines, document-lifecycle and durable-execution. No deployment diagram is promised anywhere.

### Confirmed divergence candidates (evidence; the full diff is P2 work)

1. **module-map diagram vs the enforced boundary map.** The mermaid (`module-map.md:40-109`) has 13 nodes, no `common`, and the caption (`:111-122`) claims "the thirteen packages" and "The solid arrows are the only allowed compile-time dependencies between modules". But `ArchitectureBoundaryTest` (root test pkg) enforces module→`common` edges — ALLOW-map entries at `:73, :85, :94, :104, :115, :122, :126, :127` (workflowdefinition, agentcatalog, audit, identity, knowledgebase, messaging, observability, workflowexecution → `common`; S12-09 widened the map), and the responsibility table (`module-map.md:133-147`) already lists the `common` deps per module (ADR-035). The code has 15 top-level packages: 13 business modules + `tooling` (FlywayMigrate, OpenApiContractTool, StorageSmokeRunner — dev/maintenance CLIs) + `config` (Spring wiring) + `AgentflowApplication.java`. → D2.
2. **system-context vs MCP.** No MCP mention in `system-context.md` or `module-map.md` (grep zero hits). Code: `toolexecution/mcp/` (McpClientAdapter, McpAllowlist, McpServerPolicy, OutboundDestinationPolicy, McpAccessDeniedException, OutboundPolicyViolationException) + `config/McpClientConfiguration.java` + `config/props/McpProps.java`, `McpServerProps.java`; separate artifact `apps/agentflow-mcp-lab` (S11-08, ADR-019 Streamable-HTTP, port 8081). The "External tools" node (`system-context.md:23,45-46`) is the only possible umbrella. → D3.
3. **Run-level RETRY_WAIT semantics vs the S16-20 step-level re-drive.** `run-state-machine.md:50,83` (guard 6) documents `RETRY_WAIT → RUNNING: run.retry-due` ("the scheduler fires on `next_action_at`"), and `durable-execution.md:75` repeats it in the compact diagram. S16-20/ADR-032 implemented the re-drive at STEP level (`step-state-machine.md:96` guard 5: the worker's `reconcileDueRetries` pass on poll/re-claim; `next_action_at` column, migration V3_3_33). The plan's own S16-20 text (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2668`) says a retryable step fault "parkет run в `RUNNING` навсегда" pre-fix — i.e. the run may stay `RUNNING` while the step parks. Whether the run-level `RETRY_WAIT` state/edge exists as documented is unverified against `WorkflowRunState`, the transition service and the worker loop. Also `run-state-machine.md:91` guard 14 (`RUNNING → FAILED: run.limit-exceeded`, S11-13 `RunExecutionMonitor`) is absent from the compact `durable-execution.md` diagram. → WS-B verifies every edge against the enums + transition service + worker.
4. **system-context internal-infra paragraph.** `system-context.md:79-85` claims "the **rate limiter** (S12-19) is the one Redis consumer, and it connects to Redis — never the worker role". `module-map.md:106` draws `usage -.-> redis`. Verify against code (`config/RateLimitConfiguration.java`, `config/RedisConnectionConfiguration.java`, redis-usage.md, any cache consumers) — the "one consumer" claim is a candidate stale flow. → WS-A.
5. **module-map runtime edge `audit -.-> kc` (`module-map.md:103`).** A dashed "runtime dependency: module → one external system" edge audit→Keycloak is suspicious (audit owns append-only events; it does not call the IdP). Verify every dashed runtime edge (`:101-108`) against code before keeping it. → WS-A.
6. **Caption counts.** "thirteen packages" (`module-map.md:111`) vs 15 top-level packages (see 1); the wording fix belongs to the D2 verdict (tooling/config are non-business packages — the root AGENTS.md module table lists the 13 business modules only). → WS-A.

### Inherited honesty constraints (sprint-16 devlog "Honest limits" — bind EVERY workstream verbatim)

- `step-ready`, `run-cancelled`, `run-finished` are declared surface with **no producer in code** (S16-27 correction record, `kafka-topics.md:258-269`; S16-30 markings). No diagram may draw them as live producer flows; where they appear, the honest marking stays.
- The **run journey is DB polling**: Kafka topics are produced via the outbox only; in-app consumption is exercised solely by IT test consumers (S16-26 fixed the `kafka-topics.md:212` consumer table). No diagram may show Kafka-driven run flows.
- The worker leg is **attribute-linked, not one trace** (S16-21 pending, + ADR candidate). No single-trace continuity claims.
- The **local-skeleton tenant bypass** is a documented local-profile fact (S16-09, `docs/security/dev-bypass-audit.md`). Security-boundary diagrams must stay consistent with it (diagram = architecture; the bypass is documented where it lives).
- **Persistence (JDBC) spans are absent by decision** (S16-22). No db/jdbc spans in any diagram.

### What is missing to execute (gaps)

- **G1** — no deployment diagram exists anywhere: zero diagram/mermaid mentions in `docs/deployment/README.md`, root `README.md`, `infra/`, `contracts/`, `scripts/` (all greps empty 2026-12-18). The task names the surface → D1. **RESOLVED — D1=Option 1: WS-E creates it.**
- **G2** — module-map diagram omits the enforced `common` edges its own caption claims are exhaustive → D2. **RESOLVED — D2=Option 1: add the `common` node + edges, fix the caption.**
- **G3** — MCP is implemented in code but absent from the context diagram → D3. **RESOLVED — D3=Option 1: add MCP servers as an external actor.**
- **G4** — the scope boundary (which of the 23 blocks are in) is undefined → D4. **RESOLVED — D4=Option 1: named + index-promised adjacent surfaces.**
- **G5** — no mermaid lint/render gate exists in the repo (S16-19 is the planned documentation-verification gate). Verification for this task is therefore the manual procedure in §Verification (cross-check table + link resolver + diff review + fresh reviewer) — recorded as the evidence bar, not a blocker.
- The full diagram↔code diff has not been performed — that IS phase P2; the analysis supplies the candidate list above with evidence.

No hard blockers remain — all four gates CONFIRMED (2026-12-18). Prerequisites are satisfied: S16-26/27/30 landed (consumer table, declared-surface markings), S16-04/S16-20 updated the step machine (ADR-031/ADR-032), S16-09 landed the bypass audit, dev-bypass docs current.

## Decisions — CONFIRMED (user, 2026-12-18, one clarify form, all four answered with the recommended option)

**D1 — deployment diagram (gap G1): CONFIRMED — CREATE (Option 1).** The task names the surface; it does not exist.
- Option 1 (RECOMMENDED): **create** a compact deployment diagram in `docs/deployment/README.md` — compose profiles + Kubernetes topology (separate Deployments for api / workflow-worker / ingestion-worker from one image; PostgreSQL, Kafka, Redis, Garage, Keycloak, observability stack; migrations Job). Source of truth: `infra/AGENTS.md` prose + committed manifests (`infra/compose/`, `infra/helm/`). Rationale: the acceptance criterion requires diagrams to describe the implemented system, and deployment topology IS implemented and prose-documented; a diagram over existing prose is low-risk.
- Option 2: **N/A** — record the rationale in `docs/deployment/README.md` (topology is prose-documented; no diagram), register a follow-up task id for a future deployment diagram.
- Verdict tree: Option 1 → WS-E runs (subagent, parallel). Option 2 → WS-E drops; the N/A rationale + follow-up registration land in P4 (orchestrator). **VERDICT: Option 1 — WS-E active.**

**D2 — module-map `common` edges (gap G2): CONFIRMED — ADD node + edges, fix caption (Option 1).**
- Option 1 (RECOMMENDED): **add** the `common` node + the enforced edges to the diagram; fix the caption ("thirteen business modules"; note `tooling`/`config` as non-module packages outside the module map). Rationale: the diagram caption claims the arrows are "the only allowed compile-time dependencies" — the ArchUnit ALLOW map and the doc's own responsibility table (ADR-035) already include the `common` edges; a diagram that lies by omission is exactly what the acceptance criterion targets.
- Option 2: keep the 13-node simplification + an explicit note ("common-kernel edges intentionally omitted — see the dependency table / `ArchitectureBoundaryTest`"), fix the caption counts.
- Verdict tree: the notation chosen here is a PARENT-OWNED contract — it goes verbatim into every brief that touches module-map or references the edges (WS-A owner; WS-B/WS-C/WS-D follow it in prose). **VERDICT: Option 1 — the `common` node + the ALLOW-map-enforced edges land in the diagram; the caption reads "thirteen business modules" with `tooling`/`config` noted as non-module packages. Parent-owned notation — pinned into WS-A's brief verbatim at dispatch.**

**D3 — MCP in system-context (gap G3): CONFIRMED — ADD MCP servers as an external actor (Option 1).**
- Option 1 (RECOMMENDED): **add MCP servers as an external actor** (allowlisted, Streamable-HTTP, ADR-019; untrusted tool results; outbound policy + allowlist enforced by `toolexecution/mcp`). Rationale: an implemented external dependency missing from the C4 L1 diagram is the "planned vs implemented" class the task exists to remove.
- Option 2: keep the "External tools" umbrella node + a caption/legend note that allowlisted external tools include MCP servers reached through the toolexecution MCP adapter.
- Verdict tree: the notation is parent-owned contract (as D2) — verbatim into WS-A's brief. **VERDICT: Option 1 — MCP servers drawn as an external actor (allowlisted, Streamable-HTTP, ADR-019, untrusted results, outbound policy enforced by `toolexecution/mcp`). Parent-owned notation — pinned into WS-A's brief verbatim at dispatch.**

**D4 — scope of diagram surfaces (gap G4): CONFIRMED — named + index-promised adjacent (Option 1).**
- Option 1 (RECOMMENDED): **task-named surfaces + index-promised adjacent** — system-context, module-map, deployment (per D1), run/step state machines, durable-execution, rag/pipeline + rag/README, security/agent-actions, security/authentication-authorization, threat-model/agent-execution, PLUS document-lifecycle, events/README, module-api (the `docs/architecture/README.md` index promises them as the navigational/execution anchors; they share the same honesty constraints). Out of scope: ai/, tools/, storage/garage-s3, error-taxonomy, database-migrations diagrams — divergences found there are REGISTERED as observations/follow-ups, never silently fixed (one PR = one problem).
- Option 2: strictly the task-named surfaces only.
- Option 3: all 23 mermaid blocks in `docs/` (full sweep — widest scope, longest diff, drags ai/tools/storage surfaces with their own conventions).
- Verdict tree: the per-WS file allowlists below are built from the verdict; Option 3 adds a WS-F (ai/tools/storage sweep child). **VERDICT: Option 1 — WS-A includes `module-api.md`; WS-C includes `document-lifecycle.md`; `events/README.md` joins WS-B; ai/tools/storage/error-taxonomy/database-migrations stay out (observations only). No WS-F.**

## Phases

| Phase | Workstream | Owner | Parallelism | Deliverable + acceptance |
|---|---|---|---|---|
| P0 | Recon + fact base | orchestrator | done | This plan; every claim carries file:line; tree clean at `d9f4b77` |
| P1 | Decision gates D1-D4 | user | done | CONFIRMED 2026-12-18 — all four answered with the recommended option; recorded in §Decisions |
| P2a | WS-A: C4 context + module map — `system-context.md`, `module-map.md` (+`module-api.md` per D4) | subagent #1 (docs-only) | ∥ P2b-P2e (docs-only children never run Gradle → parallel-safe) | Divergence candidates 1,2,4,5,6 + full edge/actor diff resolved: each fixed or registered with evidence; D2/D3 notations honored byte-consistently; caption counts fixed |
| P2b | WS-B: state machines + durable execution + event surface — `run-state-machine.md`, `step-state-machine.md`, `durable-execution.md`, `events/README.md` | subagent #2 (docs-only) | ∥ | Candidate 3 + every run/step edge, guard and the lease/recovery sequence verified against `WorkflowRunState`/`WorkflowStepState` enums, `canTransitionTo`, the transition service, `RunLeaseService` SQL, `reconcileDueRetries` (S16-20/ADR-032), `RunExecutionMonitor` (S11-13), worker loop + recovery scheduler; the event-surface diagram carries the declared-surface markings; DB-polling honesty enforced |
| P2c | WS-C: RAG + document lifecycle — `rag/pipeline.md`, `rag/README.md`, `document-lifecycle.md` | subagent #3 (docs-only) | ∥ | Pipeline diagrams match ingestion/knowledgebase code (extract→chunk→embed→index; tenant/ACL filter BEFORE top-k; citations only from real chunks; ingestion idempotency `tenant_id+sha256+pipeline_version`); declared-surface event honesty; document lifecycle states vs code |
| P2d | WS-D: security boundaries — `security/agent-actions.md`, `security/authentication-authorization.md`, `threat-model/agent-execution.md` | subagent #4 (docs-only) | ∥ | Boundary diagrams match `SecurityConfiguration`, the identity permission catalogue, tool risk classes, the MCP allowlist/outbound policy; consistent with `dev-bypass-audit.md` (local-profile bypass documented where it lives); trust-boundary claims vs invariants |
| P2e | WS-E: deployment diagram — `docs/deployment/README.md` (D1=Option 1 CONFIRMED) | subagent #5 (docs-only) | ∥ | Compact deployment diagram (compose profiles + K8s roles/topology) matching committed manifests (`infra/compose/docker-compose.yml`, `infra/helm/`); diagram types per `docs/AGENTS.md` rules (flowchart/C4 only); caption above the block |
| P3 | Parent verification | orchestrator | after P2 | `git status` vs the per-WS allowlists; spot re-derive of each child's divergence verdicts against the tree; link resolver (skill copy `scripts/check-links.py`) over edited markdown; `git diff --check`; byte/EOL/corruption checks; HEAD unmoved; no commits |
| P4 | Records | orchestrator | after P3 | Index wording (`docs/architecture/README.md:70` "two Mermaid diagrams" + the diagrams paragraph — updated if D1 adds a diagram anchor); devlog section `## S16-11` in `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` (newest-first placement, re-grep `'^## '` at record time) + Contents line + `docs/devlog/README.md` range; CHANGELOG terse entry with slugger-derived anchor; registered observations/follow-ups; this plan's execution log |
| P5 | Independent review | subagent #6 (fresh, read-only) | after P4 | Structured verdict (pass/fail + severity-graded findings); re-derives EVERY claim against tree/code — the cross-check tables are claims to verify, not evidence; no edits, no Gradle, no commits |
| P6 | Apply verdict + final gate | orchestrator | after P5 | Fix findings (re-derived citations only); conditional `./gradlew :apps:agentflow-app:check --rerun-tasks` (see §Verification); final report in Russian |

Why 5 implementation children and not fewer or more: the deliverable is a set of INDEPENDENT documents (unlike S16-30's one cohesive contract family) — the orchestration reference splits by surface, and docs-only children that never invoke Gradle are parallel-safe. The cross-cutting shapes (honesty markings, D2/D3 notations, caption vocabulary) are PARENT-OWNED contracts pinned verbatim into every brief, so siblings cannot renegotiate them mid-flight. Shared files (index, devlog, CHANGELOG, domain-glossary) are orchestrator-owned; children get explicit allowlists. Both conditionals resolved: D1=Option 1 keeps WS-E (five children); D4=Option 1 adds no WS-F.

## Cross-workstream contract (parent-owned — verbatim into every brief)

1. Honesty markings (from §Inherited constraints): declared-surface events (`step-ready`, `run-cancelled`, `run-finished`) carry "no producer in code (S16-27)" wherever they appear; the run journey is DB polling (Kafka topics are outbox-produces; in-app consumers are IT-only, S16-26); no single-trace continuity claim (S16-21 pending); persistence spans absent by decision (S16-22); the local-profile tenant bypass stays documented in `dev-bypass-audit.md`, not redrawn into architecture diagrams.
2. D2/D3 notations (CONFIRMED): the exact node/edge/caption wording for `common` and MCP — byte-consistent across every file that references them. D2: the `common` node + the ALLOW-map-enforced edges are drawn; the caption reads "thirteen business modules" with `tooling`/`config` noted as non-module packages outside the module map. D3: MCP servers are drawn as an external actor — allowlisted, Streamable-HTTP (ADR-019), results untrusted, outbound policy enforced by `toolexecution/mcp`. The final wording is pinned verbatim into WS-A's brief at dispatch.
3. Diagram conventions (`docs/AGENTS.md`): mermaid in fenced blocks; only `flowchart`, `sequenceDiagram`, `classDiagram`, `stateDiagram`, C4; a plain-language caption above each block; small annotated diagrams; never describe as done what is not in the code; no `⚠ planned` marker without a task id.
4. Frozen files (never edit): past devlog sections, past plan files under `docs/superpowers/plans/`, the root plan task text, ADR decision texts (an ADR change is S16-12's scope, not this task's).
5. No child commits, pushes, or merges; the tree stays dirty for the parent.

## Verification (the evidence bar — G5: no mermaid gate exists, S16-19 is planned)

- **Per-surface cross-check table** (each child's report): every diagram element (node, edge, state, transition, guard, actor) → code `file:line` or an explicit honest marking. The reviewer re-derives the table against the tree.
- **Link resolver**: the skill copy of `scripts/check-links.py` (the repo has no link checker of its own until S16-19) over every edited markdown file; in-page `#anchor` fragments derived with the slugger recipe and verified byte-for-byte.
- **Diff hygiene**: `git diff --check`; byte/EOL checks on edited files (LF preserved, `newline=''` discipline); corruption grep (`***`, mid-token `...`) with per-hit classification.
- **Scope adherence**: `git status --short` vs the per-WS allowlists; HEAD unmoved (`git log --oneline -1` unchanged).
- **Final gate**: docs-only changeset → the build gate is NOT required (repo convention: a documentation-only change has no build gate). The `check --rerun-tasks` insurance run is conditional: run it ONLY if the changeset unexpectedly touches any path outside `docs/` (e.g. a child edits a contract or code file) — then it is mandatory, solo, no pipe, exit code captured.
- **Acceptance mapping** (final report): each Приёмка clause → PASS/PARTIAL with the cross-check-table evidence; registered observations listed with their follow-up status.

## Execution log

- 2026-12-18 P0 recon: six rounds — task located (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2622`); repo-wide id search (one hit: the plan itself; no devlog section yet); diagram inventory (23 blocks / 20 files); deployment-diagram absence proven (zero greps in docs/deployment, root README, infra/, contracts/, scripts/); divergence candidates 1-6 gathered with file:line; inherited honesty constraints from the sprint-16 devlog; plan precedent format read (`2026-12-18-s16-30-...md`). Tree clean at `d9f4b77`.
- 2026-12-18 P1: gates D1-D4 submitted as one clarify form; all four answered with the recommended option (D1 create, D2 add `common`, D3 add MCP actor, D4 named+index-adjacent). Recorded in §Decisions — CONFIRMED.
- 2026-12-18 P2: five self-contained briefs dispatched in parallel (batch `deleg_91890ece`, WS-A..WS-E) — each brief carried the parent-owned contract (honesty markings, D2/D3 notations, diagram conventions, frozen files, per-WS allowlist) + the fact base verbatim; no child committed. All five reported completion (~2.5h wall).
- 2026-12-18 P3 (parent verification): tree = the exact 13-file union of the five allowlists + this plan file; HEAD `d9f4b77` unmoved; `git diff --check` exit 0; CR=0 on every edited file; corruption grep classified per hit (one legitimate `***` masker description, six legitimate `...` notations — the `...` line count was corrected at P6: seven, see the P6 entry); link resolver over the 13 files: 240 relative links, 0 broken; spot re-derivations all confirmed (six `common` edges byte-match the ALLOWED map; zero `@KafkaListener` in `src/main/java`; `reconcileDueRetries` at `WorkflowWorker`:568/:655; `ChunkingConfig`:75; realm = eight catalogue roles, no `tenant:admin`; ADR-012 superseded by ADR-026; Compose ships no app service; NetworkPolicy matrix `values.yaml`:455-486; `CheckpointObjectKey`:29; claim CTE `WorkflowRunRepository`:223-231; audit wiring `WorkflowDefinitionService`:3/:43/:92; exporter profiles compose :278/:312/:636; `redis-usage.md`:19/:42 worker-never-connects).
- 2026-12-18 P4 (records): eight parent-fix patches across four files (deployment Roles-table Consumes cell + Local URLs API row + profile-table exporter rows ×2; `tenant-claim.md` realm role list; `module-api.md` agentcatalog blockquote + identity internal-packages line; architecture index deployment-topology bullet); devlog section + Contents line + CHANGELOG entry inserted by one slugger-gated python script (slugger sanity-checked against the shipped S16-30/S16-29 anchors before any write; one masked token in the scratch section repaired via a chr()-assembled line-splice before the splice ran; splice verified: heading order S16-10→S16-11→S16-30, Contents adjacent, entry top of `### Changed`, id exactly once, `git diff --check` exit 0, CR=0). This plan's log + observations updated.
- 2026-12-18 P5: fresh read-only reviewer dispatched (batch `deleg_58b517cf` — self-contained brief: 25 citation groups + 6 parent fixes + placement + hygiene + scope; read-only constraints, no shared context). Verdict **PASS** — 0 critical, 0 major, 2 minor (both wording-precision in the devlog P3-checkpoint paragraph; neither a false final-state claim). All 25 citation groups independently confirmed (zero divergent/unverifiable); all six parent fixes landed verbatim; anchor slug byte-match (302 chars); hygiene reproduced independently (745/0 links over 18 files, 240/0 over the 13-file subset, zero mid-token corruption, CR=0, diff-check exit 0).
- 2026-12-18 P6: verdict fixes applied (re-derived only): devlog Verification paragraph — checkpoint-scope clarification (13-file P3 union vs the 18+1 final changeset) and corruption counts re-derived at the stated 13-file scope (seven `...` lines, not six — the P3 pass was off by one; every hit re-classified legitimate); P5 placeholder filled with the verdict. Post-fix re-verification: `git diff --check` exit 0, devlog CR=0, no mid-token corruption (alnum-dot-alnum regex: no matches), heading/anchor untouched (line count stable). Conditional final gate NOT triggered — changeset is docs-only + the DoD-mandated root CHANGELOG.md record (no code/contract path; repo convention: documentation-only changes carry no build gate). Final report delivered in Russian (2026-12-18). Task complete.

## Observations (registered — not fixed in this docs-only change)

- (a) `ArchitectureBoundaryTest`'s javadoc still says "arrows 1-28"; the map now runs to arrow 35. A code comment outside the docs-only changeset — fixing it in-tree would put a non-docs path in the changeset and trigger the conditional build gate; rides with the next test-file change.
- (b) The claim CTE has no self-owner fast path — a due re-drive can wait up to the lease duration when the scheduler races the poll loop (marked honestly in `durable-execution.md`:158/:265-273). Code-behavior decision for the next `workflowexecution` task.
- (c) The `V3_3_18` migration comment describes lease columns the document model does not persist. Code-side comment fix candidate.
- (d) `DocumentTransitionService#releaseToQueued` has no production caller. Dead-code decision for the next `knowledgebase` task (the docs now mark it honestly).
- (e) `tenant-claim.md`'s mapper clause ("the `tenant_id` mapper is added there") vs the realm's `tenant-id` mapper name — a pre-existing ambiguity, not re-derived this pass.
- Non-reproducing: the WS-B `kafka-topics.md` observation — the canonical table (`kafka-topics.md`:66-74) carries the run-resumed/run-rejected rows with their partition keys (`tenantId:runId`); nothing registered.

All five observations were registered as S16-31 (2026-12-18, user command — a bounded maintenance sweep task: fix each one or record an explicit decision at its owning module). No ADR (docs-only; no trigger fires).

## Next

Task complete (P0–P6, 2026-12-18). The tree holds the full changeset — 18 modified files (17 under docs/ + the root CHANGELOG.md DoD record) + this plan — nothing committed; per the standing convention the commit/push/merge cycle waits for an explicit user command (skill `agentflow-git-workflow`). The registered observations (below) ride with their owning modules' next changes; none blocks acceptance. The five observations were registered as S16-31 (2026-12-18, user command — bounded maintenance sweep); no ADR needed.