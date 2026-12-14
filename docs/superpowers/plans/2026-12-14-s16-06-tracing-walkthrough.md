# S16-06 — Verify end-to-end tracing (tracing walkthrough) — implementation plan

Status: **CONFIRMED — decisions D1–D5 locked (user-confirmed 2026-12-14 via clarify form; see §6).**
Execution may begin: dispatch WS0 (spike) first; WS1 ∥ WS2 after the spike report lands (D1 = C).
Prepared: 2026-12-14 from a repository evidence sweep; every claim below was verified against
code/docs/stack on that date. Task source: `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 16,
line 2597).

## 1. Task (verbatim)

> ### S16-06 — проверить сквозной trace (P0)
> Действия: запустить run; найти trace по correlation ID; проверить API, outbox, consumer, step,
> model/tool и persistence spans; приложить screenshot/query ссылки.
> Результат: tracing walkthrough.
> Приёмка: один сбой можно расследовать без временных println.

(EN: launch a run; find the trace by correlation ID; verify API, outbox, consumer, step,
model/tool and persistence spans; attach screenshot/query links. Result: a tracing walkthrough.
Acceptance: a single failure can be investigated without temporary println statements.)

## 2. What exists (verified evidence)

| # | Signal / mechanism | Evidence (file:line) | Status |
|---|---|---|---|
| 1 | OTel trace export wiring: sampling probability 1.0, resource attributes, OTLP metrics push off | `application.yml:326-344`; OTLP endpoint `application-local.yml:149-157` (localhost:4318) | landed (S13-03) |
| 2 | API spans (HTTP server) via Boot auto-instrumentation — "all HTTP requests become spans" | `application.yml` management comment; devlog `sprint-13-observability.md:70` | landed |
| 3 | Correlation ID: `correlationId` seeded = active traceId when tracing is wired; JSON logs carry traceId/spanId/correlation_id | `observability/web/CorrelationIdFilter.java:81-106`; `docs/observability/standards.md` | landed (S13-09) |
| 4 | traceparent threading API → outbox → Kafka: `POST /runs` accepts a `traceparent` header; run-requested event carries it; `OutboxService` falls back to the active span's traceparent | `workflowexecution/web/WorkflowRunController.java:170-177`; `workflowexecution/application/RunService.java:549-566`; `messaging/application/OutboxService.java:207-220` | landed (S06-12, S13-10) |
| 5 | Producer/outbox leg span `KafkaMessageDeliverer#deliver`, parented on the record's traceparent | `messaging/application/MessagingTracing.java:96-125` | landed (S13-10) |
| 6 | Ingestion consumer leg span `DocumentIndexingWorker#handle`; single-trace proof across API → outbox → Kafka → consumer | `ingestion/worker/DocumentIndexingWorker.java:515`; `integrationTest/.../messaging/KafkaTraceContextIT.java:47-51` | landed (S13-10) |
| 7 | Model spans `ResilientChatModel#chat`, `ResilientEmbeddingModel#embed` | `ai/provider/ResilientChatModel.java:290`; `ai/provider/ResilientEmbeddingModel.java:262`; closed vocabulary `observability/TelemetryCatalogue.java` (ALLOWED_SPAN_NAMES = exactly these 4) | landed |
| 8 | Privacy gate: every span name/attribute literal in source must be in the closed catalogue | `test/.../observability/TelemetryPrivacyTest.java:273,364-367` | landed (S13-19) |
| 9 | Trace query path: Tempo `localhost:3200/api/search`, Grafana datasource proxy `localhost:3000/api/datasources/proxy/uid/tempo/...` | `infra/observability/README.md:93-94`; handbook `docs/observability/README.md` §2/§4 | landed (S13-04/08/21) |
| 10 | Observability compose profile (collector/Tempo/Loki/Prometheus/Grafana) | `infra/compose/docker-compose.yml` (observability services); `scripts/observability-clean-start-test.sh` EXPECTED_CONTAINERS | landed |
| 11 | Workflow/step/tool **metrics** (no spans): run.total/duration, step.duration/retry, tool.duration | devlog `sprint-13-observability.md:109-127` (S13-11/12/13) | landed |
| 12 | E2E precedents: phase structure, preflight, unique per-run suffix, polling budgets, PASS/FAIL table | `scripts/e2e-happy-path.sh` (638 L), `e2e-approval.sh` (1072 L), `e2e-recovery.sh` (1043 L), `e2e-tenant-isolation.sh` (1294 L) | landed (S16-02…05) |

## 3. Gaps (verified 2026-12-14)

| # | Gap | Evidence |
|---|---|---|
| G1 | **No step spans.** Zero `Tracer`/`spanBuilder`/`startSpan` in the whole `workflowexecution` package. `WorkflowWorker` has meters (S13-11) but no tracing. The task's "step spans" cannot be verified — they do not exist. | grep over `workflowexecution/` (empty); devlog S13-10:735 deferred: "The `WorkflowWorker` span is not added here — it is constructed with a tracer in a later observability task" — **no such task exists** in the plan (S13-11…S13-24 are metrics/dashboards/alerts/runbooks/checks/handbook). |
| G2 | **No tool spans.** `BoundedToolExecutor` holds a `MeterRegistry` (line 111) but no `Tracer`; tool calls emit metrics only (`agentflow.toolexecution.tool.duration.seconds`). | grep over `toolexecution/` (no tracer usage). |
| G3 | **No consumer leg for the run journey.** The app has no Kafka consumer for `agentflow.workflow.run-requested.v1` (no `@KafkaListener` anywhere in `src/main`; the only consumer is `DocumentIndexingWorker` for the ingestion topic). The worker drives runs by **DB polling** (`WorkflowWorker.pollOnce` → `findClaimableRuns`, lines 371-379). "Consumer spans" therefore exist only on the ingestion leg. | greps (see G1); `docs/architecture/kafka-topics.md:212` lists consumer group `agentflow.workflow-worker` — **docs-vs-code divergence** (§4). |
| G4 | **Trace discontinuity at the worker boundary.** Model spans are built without an explicit parent (`ResilientEmbeddingModel.java:262`), so during worker-driven steps (e.g. RETRIEVE_CONTEXT embeddings) they become **root spans with fresh trace IDs** on the poll thread — orphaned from the API/outbox trace. The API+producer leg is one trace; the worker leg is not linked except through logs/runId. | code reading + S13-10 devlog (ingestion leg only was proven). |
| G5 | **Persistence spans: none found** (no JDBC instrumentation in code or config). Whether Boot auto-exports JDBC spans is unverified — the spike must check live. Likely absent. | greps over `src/main` (no observation/JDBC tracing wiring). |
| G6 | **The demo journey contains no chat step.** Demo graph = RETRIEVE_CONTEXT + TOOL_CALL(calculator) + FINALIZE(deterministic answer) — so model-span coverage in the happy path is `ResilientEmbeddingModel#embed` only; `ResilientChatModel#chat` never fires. | `scripts/e2e-happy-path.sh:354-372`. |
| G7 | **Discovery path "find trace by correlation ID" is not pinned.** Success responses do not return the correlation id (only error responses carry the `correlation_id` header via `GlobalExceptionHandler`); `correlationId == traceId` on the HTTP leg (G3 filter) and lives in JSON logs. Cleanest deterministic path for an E2E script: client supplies its own `traceparent` to `POST /runs` (supported, `WorkflowRunController.java:170-177`) → known trace ID → Tempo lookup. Spike must pin the exact query (trace-ID search vs attribute search/traceQL). | code reading; `infra/observability/README.md:93-94` shows tag search only. |

## 4. Plan-vs-code divergences (report, never silently fix)

1. **Deferred worker span never landed.** S13-10 deferred `WorkflowWorker` spans to "a later
   observability task"; no plan task ever picked it up, yet S16-06's action list names step and
   tool spans. The plan text assumes instrumentation that no task builds.
2. **`kafka-topics.md` consumer-group table vs code.** The table (line 212) documents
   `agentflow.workflow-worker` consuming `run-requested`/`step-ready`/`run-cancelled`/
   `run-finished`; in code nothing consumes those topics in-app (the run journey is DB-polling
   driven; the topics are produced by the outbox and exercised only by IT test consumers).
3. Both divergences must be surfaced in the walkthrough/devlog and registered as follow-up tasks.
   Fixing them is out of S16-06 scope unless decision D1 = B.

## 5. Scope interpretations (decision D1 — CONFIRMED: C, hybrid)

- **A — verify-only.** Run the journey, walk through the traces/signals that exist, honestly
  register G1/G2/G5 (and the G4 discontinuity) as follow-up tasks. Acceptance ("a single failure
  can be investigated without temporary println") is argued via structured logs (traceId/
  correlationId), `workflow_events`, run/step state, metrics and the API/producer/consumer spans.
  No production code. Smallest scope; the action list's step/tool/persistence span checks are
  documented as "absent — registered", which leaves the P0 task visibly half-satisfied.
- **B — build full continuity, then verify.** Add step + tool spans **and** true single-trace
  continuity across the worker boundary (persist the request traceparent with the run — schema
  migration — or consume run-requested via Kafka). Heaviest: production code + migration +
  catalogue/standards/privacy-test updates + an ADR (continuity design changes the documented
  architecture); touches the DB-polling design.
- **C — hybrid (CONFIRMED).** Add the two cheap missing spans (step span in `WorkflowWorker`
  around each handler invocation; tool span in `BoundedToolExecutor`) with **attribute-linked**
  continuity (root span per work cycle carrying run/correlation attributes; no migration; the
  API leg and the worker leg stay linked through correlation_id/runId in logs+attributes), then
  produce the walkthrough. True single-trace continuity (B's part) is registered as a follow-up
  task with an ADR candidate. Makes every action-list item honestly verifiable or explicitly
  registered, without a schema change.

## 6. Decisions — CONFIRMED (2026-12-14)

| # | Decision | Confirmed choice |
|---|---|---|
| D1 | Scope | **C — hybrid**: add step + tool spans with attribute-linked continuity (no migration), then walkthrough; true single-trace continuity → follow-up task with ADR candidate |
| D2 | Walkthrough location | **`docs/observability/tracing-walkthrough.md`** + link from handbook `docs/observability/README.md` |
| D3 | Reproducible script | **Yes — `scripts/e2e-trace.sh`** (e2e-* precedent) + walkthrough |
| D4 | Evidence format | **Query links + recorded trace IDs** (reproducible, lives in git); no browser screenshots |
| D5 | Worker-leg continuity | **Attribute-linked**: root span per work cycle carrying `correlation_id`/runId attributes; cross-leg link via logs; no schema migration |

## 7. Workstreams and subagent orchestration

Dispatch rules (per `subagent-workstream-orchestration`): every brief self-contained; one
workstream per file family; parallel children only on disjoint families; reviewer never before
authors; children report evidence (commands + outputs), not claims.

### WS0 — Spike: live trace reality (PARENT-OWNED, inline — CORRECTED 2026-12-14)

> Skill rule (subagent-workstream-orchestration.md:11): the parent session owns the live stack
> run (compose up, bootRun, journey execution, the fix-forward loop) — never dispatch it.
> WS0 therefore runs inline in the parent session, not as a subagent.

- **Goal:** bring the stack to a live run journey and pin the truth the rest of the plan consumes.
- **Steps:** start the `observability` compose profile (NOT running today — verified); boot the
  app with the demo property set (header of `scripts/e2e-happy-path.sh`); create KB → upload →
  run with a **client-generated `traceparent`** on `POST /runs`; drive to terminal; query Tempo by
  trace ID; inventory the spans that actually appear per leg; verify G4 (orphan worker spans),
  G5 (JDBC spans present or not), G7 (exact working query syntax); execute **one deterministic
  failure scenario** (e.g. tool-policy denial → step FAILED) and write down the investigation
  story using only logs + events + state + traces (no println).
- **Owns:** spike report only (`docs/superpowers/plans/2026-12-14-s16-06-spike-report.md`,
  precedent: `2026-12-13-s16-20-spike-report.md`). No code changes.
- **Verification:** Tempo returns the journey trace; report contains exact queries + outputs.
- **Estimate:** 1–2 h agent time.

### WS1 — Span instrumentation (subagent 2; ACTIVE — D1 = C confirmed)

- **Owns (disjoint family):** `workflowexecution/application/WorkflowWorker.java`,
  `toolexecution/application/BoundedToolExecutor.java`, `observability/TelemetryCatalogue.java`,
  `docs/observability/standards.md`, related unit tests (incl. `TelemetryPrivacyTest` inputs).
- **Content (per D1/D5):** step span around each handler invocation and tool span around each
  tool execution; attributes from the existing allowed vocabulary (`agentflow.step.type`,
  `agentflow.step.status`, `agentflow.tool.name`, `agentflow.tool.risk_class`,
  `agentflow.tool.outcome`, `correlation_id`, `causation_id`); new span names added to
  `ALLOWED_SPAN_NAMES` + standards.md closed vocabulary (proposed: `WorkflowWorker#executeStep`,
  `BoundedToolExecutor#execute` — final names fixed in the brief, contract-first so WS2 can run
  in parallel); unit tests; no metric-label changes; no tenant/isolation behavior changes.
- **Verification:** `./gradlew :apps:agentflow-app:check --rerun-tasks` exit 0 (no `| tail`
  pipe); `TelemetryPrivacyTest` green.
- **Estimate:** ~0.5 day.

### WS2 — E2E trace script (subagent 3; parallel with WS1 ONLY if the child never invokes
### Gradle — file-only sibling rule; parent runs the script live and folds findings back)

- **Owns:** `scripts/e2e-trace.sh` (+ `scripts/README.md` section).
- **Content:** e2e-* precedent — preflight (stack + observability profile + app reachable + test
  users), journey (run with client `traceparent` → terminal), Tempo lookup by trace ID with a
  polling budget (~90 s), span-presence assertions per leg (agreed vocabulary), failure-probe
  phase (optional second scenario), PASS/FAIL table, unique per-run suffix, non-zero exit on FAIL.
- **Verification:** `bash scripts/e2e-trace.sh` exit 0 against the live stack (WS0 environment).
- **Estimate:** 2–3 h.

### WS3 — Walkthrough + docs (subagent 4; after WS0/WS1/WS2)

- **Owns:** `docs/observability/tracing-walkthrough.md` (per D2), `docs/observability/README.md`
  (handbook link), `docs/devlog/sprint-16-e2e-documentation-release-candidate.md` (new section),
  `CHANGELOG.md` (Unreleased, terse `- **S16-06 — Title** — [detailed](devlog#anchor)` shape).
- **Content:** the walkthrough itself — discovery path (D4 evidence: query links + recorded
  trace IDs), span inventory per leg (honest about what is absent/registered), failure-investigation
  story (acceptance criterion), divergences (§4) and follow-up registrations.
- **Verification:** markdown links valid; no token corruption (`grep -n '\*\*\*' file` and
  `grep -n '\.\.\.' file` clean); CHANGELOG shape conforms.
- **Estimate:** ~2 h.

### WS4 — Review + final gates (subagent 5 reviewer; parent runs gates)

- **Reviewer** on the complete diff (only after authors finish): security (tenant isolation
  untouched, no secrets), telemetry privacy (closed vocabulary, no high-cardinality metric
  labels), docs accuracy vs code, script quality.
- **Parent gates:** `./gradlew :apps:agentflow-app:check --rerun-tasks` (exit 0),
  `bash scripts/e2e-trace.sh` (exit 0), integration tests if messaging touched
  (`--tests '*KafkaTraceContextIT*'`).
- **Commit/push/merge only on explicit user command** (standing convention).

### Dispatch order

1. WS0 alone (evidence base; everything consumes it).
2. D1 is CONFIRMED (= C). After the WS0 report lands: **WS1 ∥ WS2 in one message** (disjoint
   file families; span-vocabulary contract fixed in both briefs).
3. WS3 after 1+2. 4. WS4 reviewer after WS3; parent gates last.

## 8. Environment readiness (verified 2026-12-14)

- Docker 29.10.1; stack **running**: postgres, kafka, keycloak, redis, garage, ollama, exporters
  (profiles core + messaging + identity + ai-local).
- **Observability profile NOT up** — WS0 must run
  `docker compose --file infra/compose/docker-compose.yml --profile observability up -d` and
  verify collector :4318, Tempo :3200, Grafana :3000. Do NOT run
  `observability-clean-start-test.sh` as part of this task (it wipes volumes).
- Ollama: `nomic-embed-text` present (embedding provider for the demo journey).
- `.env` exists at repo root (KEYCLOAK_TEST_PASSWORD etc. — parsed, never sourced/printed).
- App not currently running; WS0 boots it with the demo property set (see
  `scripts/e2e-happy-path.sh` header, including `agentflow.worker.tenants` for tenant-a).
- Test users/tenants: verify presence; `python3 scripts/create-test-users.py` is idempotent;
  `./gradlew flywayMigrate` is idempotent (schema should already exist).

## 9. Verification commands (gates)

- `./gradlew :apps:agentflow-app:check --rerun-tasks` → exit 0 (real only WITHOUT a `| tail`
  pipe; `--rerun-tasks` defeats the cache false-green).
- `bash scripts/e2e-trace.sh` → exit 0 + PASS table (when D3 = yes).
- `TelemetryPrivacyTest` green (span vocabulary closed) — covered by the check gate.
- If `messaging` is touched: `./gradlew :apps:agentflow-app:integrationTest --tests '*KafkaTraceContextIT*'`.

## 10. Risks and pitfalls

- **Token corruption** in generated text (known quirk): after writing any doc, grep for `***`
  and `...` truncation; fix via chr() assembly if hit.
- Tempo search by arbitrary span attribute may need traceQL — WS0 pins the exact syntax; the
  script and walkthrough must use what was proven live, not what the docs assume.
- Sampling is 1.0 by default (verified) — traces are all stored locally; the kubernetes profile
  may lower it (irrelevant here).
- The observability profile shares volumes with other tooling — never wipe them in this task.
- Do not "fix" the §4 divergences silently; they are report-and-register items unless D1 = B.

## 11. Deliverables

- `docs/observability/tracing-walkthrough.md` + handbook link (D2).
- `scripts/e2e-trace.sh` + scripts README section (D3).
- step/tool span instrumentation (D1 = C) + catalogue/standards/privacy-test updates + tests.
- Devlog section (sprint-16 file) + `CHANGELOG.md` Unreleased entry (terse shape).
- Evidence: query links + recorded trace IDs (D4; no browser screenshots per decision).
- Registered follow-ups: G1/G2 landing (if D1 = A), G4 true continuity (+ ADR candidate),
  G5 persistence-span decision, §4 divergences.
- Spike report: `docs/superpowers/plans/2026-12-14-s16-06-spike-report.md`.