# Tracing walkthrough (S16-06)

The S16-06 result artifact: an honest, reproducible guide to the trace surface of a run journey —
how to find a run's trace, which spans exist on each leg, how the legs link (and where they do
not), and how a single failure is investigated without temporary instrumentation.

- **Task:** `S16-06` (P0) — launch a run; find the trace by correlation ID; verify API, outbox,
  consumer, step, model/tool and persistence spans; attach screenshot/query links. Result: a
  tracing walkthrough. Acceptance: a single failure can be investigated without temporary
  println statements. (Task text verbatim: [`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md),
  Sprint 16, task S16-06; the plan of record:
  [`docs/superpowers/plans/2026-12-14-s16-06-tracing-walkthrough.md`](../superpowers/plans/2026-12-14-s16-06-tracing-walkthrough.md),
  decisions D1–D5 confirmed 2026-12-14.)
- **Evidence base:** the live spike report
  [`docs/superpowers/plans/2026-12-14-s16-06-spike-report.md`](../superpowers/plans/2026-12-14-s16-06-spike-report.md)
  (WS0, 2026-12-14) — every trace fact below was verified against the live stack by direct Tempo
  HTTP API queries. Citations of the form "spike §N" point into that report; code citations were
  re-read against the current tree.
- **Reproducible gate:** `bash scripts/e2e-trace.sh` — see [§2 Running it](#2-running-it).
- **Update (S16-21, 2026-12-14):** true single-trace continuity has since **landed** — the worker
  leg now joins the run-create trace under one trace ID
  ([`ADR-033`](../adr/ADR-033-single-trace-continuity.md), Accepted at the 2026-12-21 user gate); the D5
  attribute-linked model is superseded and survives only as the NULL-traceparent fallback. The
  S16-06 evidence base below is kept as history; every section that described the worker leg as
  attribute-linked now states the current single-trace model.

## 1. Purpose and acceptance

The task (plan §1, verbatim translation): *"launch a run; find the trace by correlation ID; verify
API, outbox, consumer, step, model/tool and persistence spans; attach screenshot/query links.
Result: a tracing walkthrough. Acceptance: a single failure can be investigated without temporary
println statements."*

What "done" means for this task, per the confirmed decisions (plan §6):

| # | Decision | Choice |
|---|---|---|
| D1 | Scope | **C — hybrid**: add the two cheap missing spans (step + tool) with attribute-linked continuity (no schema migration), then the walkthrough; true single-trace continuity is registered as a follow-up with an ADR candidate |
| D2 | Walkthrough location | this file + a handbook link from [`README.md`](README.md) |
| D3 | Reproducible script | `scripts/e2e-trace.sh` (e2e-* precedent) |
| D4 | Evidence format | query links + recorded trace IDs (reproducible, lives in git) — no browser screenshots |
| D5 | Worker-leg continuity | attribute-linked: a root span per handler invocation carrying `correlation_id` = the run id; cross-leg link via logs; no schema migration |

> **Update (S16-21):** D5 is the S16-06 scope only. True single-trace continuity has since landed
> ([`ADR-033`](../adr/ADR-033-single-trace-continuity.md)): the run persists its **effective**
> request traceparent (`workflow_runs.request_traceparent`, migration `V3_3_34` — the incoming
> header, else the fold-in of the active server span) and the worker restores it as the step-span
> parent via `MessagingTracing.parentContext`, so one run yields **one trace**. D5's root-span
> shape survives only as the fallback for a run whose stored traceparent is NULL, blank or
> malformed (legacy rows included).

The spike confirmed gaps G1–G7 against live data (spike §5) and produced findings F1–F6 (spike
§8). This walkthrough is honest about every gap: each absent or partial signal is stated as
absent or partial, with its registered follow-up task.

## 2. Running it

Prerequisites (the same live-stack recipe as the sibling E2E gates — `scripts/e2e-trace.sh`
header and its [`scripts/README.md`](../../scripts/README.md) section, `## e2e-trace.sh (S16-06)`):

```bash
# 1. stack: core + messaging + identity + ai-local + observability (collector :4318, Tempo :3200)
docker compose --file infra/compose/docker-compose.yml \
  --profile core --profile messaging --profile identity --profile ai-local \
  --profile observability up -d

# 2. schema (explicit step, never on startup) and the demo users/tenants (both idempotent)
./gradlew flywayMigrate
python3 scripts/create-test-users.py

# 3. the embedding model the demo journey uses
docker exec agentflow-ollama ollama pull nomic-embed-text

# 4. the app with the S16-02 demo property set (the exact boot command is the header of
#    scripts/e2e-happy-path.sh; KEYCLOAK_TEST_PASSWORD lives in the git-ignored repo-root .env)
```

Tracing export needs no extra flag: the local profile points the OTLP exporter at the full
endpoint `http://localhost:4318/v1/traces` (`management.tracing.export.otlp.endpoint` in
`application-local.yml`, overridable via `AGENTFLOW_OTLP_ENDPOINT`) and head sampling is 1.0
(landed with S13-03; handbook §2). The live gate (WS4) fixed this property: the profile used to
carry the endpoint under a nonexistent common key (`management.opentelemetry.*`), which no Boot
property reads — the app exported nothing until the tracing-specific key with the full URL
(Boot appends no path) replaced it.

The gate itself:

```bash
bash scripts/e2e-trace.sh          # non-zero exit on any FAIL
```

Phases (script header): **0** preflight → **1** knowledge base + upload (INDEXED wait is best
effort) → **2** workflow pin/activate → **3** happy run with a **client-generated W3C
`traceparent`** and a fresh UUID `Idempotency-Key` → **4** run-create-trace assertions by trace
ID → **5** worker-leg spans **inside the run-create trace** (S16-21 single-trace model: phase 4's
trace is re-fetched by ID until `WorkflowWorker#executeStep` and `BoundedToolExecutor#execute`
appear in it with `correlation_id` == the run id — the old D5 tag-search discovery is superseded)
→ **6** ingestion leg
(secondary, skip-able — a miss is an honest SKIP) → **7** deterministic failure probe (the
failure run's in-trace worker-leg spans are reported as informational evidence — soft, never a
gate) → **8** PASS/FAIL table + D4 evidence block (exact curl-able queries + recorded trace ids). Polling
budgets are overridable via env: `DOC_POLL_BUDGET` (300 s), `RUN_POLL_BUDGET` (90 s),
`TRACE_POLL_BUDGET` (90 s), `WORKER_SCAN_BUDGET` (150 s), `INGESTION_SCAN_BUDGET` (90 s).

**Evidence status (live-verified).** The script was verified statically first (`bash -n` exit 0
plus the offline fixture tests), then executed against the live stack — **all eight phases PASS**
(2026-12-14, run suffix 1797251484, `bash scripts/e2e-trace.sh` exit 0). The gate run found and
fixed four defects on the way (a dead OTLP config key, window-search discovery losing leg traces
in a scheduler-flooded window, a run-create shape race with the outbox deliver hop, and a
phantom-failure grep in the phase-7 verdict); the full record with the run history and the
recorded evidence trace ids is in the devlog
([`sprint-16-e2e-documentation-release-candidate.md`](../devlog/sprint-16-e2e-documentation-release-candidate.md),
S16-06 section). Its phase 5 asserts the two WS1 span names, so a pre-WS1 app still fails phase
5 by design.

## 3. Discovery path (pinned — spike §2, finding G7)

"Find the trace by correlation ID" has two verified paths — by trace ID (the client `traceparent`
is known before the run starts) and by attribute (Tempo's tag search). The deterministic path,
pinned live by the spike and the WS4 gate:

1. **The client supplies its own `traceparent`.** `POST /api/v1/runs` accepts an optional
   `traceparent` request header (`WorkflowRunController.java:176-177`), and `RunService` threads
   the incoming request's trace context into the run-requested event (`RunService.java:576-586`;
   the event's `correlation_id` is the run id — `CorrelationHeaders.of(runId.toString(), null,
   effectiveTraceparent)`). The client therefore **knows the trace ID before the run starts** — a UUID it
   generated itself. Since S16-21 the same **effective** traceparent is also persisted on the run
   row (`workflow_runs.request_traceparent` — the header when present, else the fold-in of the
   active server span), and the worker restores it: the whole run, worker leg included, lives
   under that one trace ID (§6 item 5, [`ADR-033`](../adr/ADR-033-single-trace-continuity.md)).
2. **Look the trace up by ID:**

   ```bash
   curl -sS "http://localhost:3200/api/traces/<traceID>"
   ```

   Returns a JSON tree `batches` → `scopeSpans` → `spans` (array of spans). The `spanId`/`parentSpanId` values in
   the response are **base64-encoded** — decode to hex before comparing with a `traceparent`
   header (spike §2 verified example: `base64.b64decode("1ZFRuWQF5GI=")` → `d59151b96405e462`).
3. **Window search** (inventory only — NOT for leg discovery):

   ```bash
   curl -sS "http://localhost:3200/api/search?start=<epochSeconds>&end=<epochSeconds>&limit=<N>"
   ```

   `start`/`end` are **epoch seconds** (spike §2). Each returned trace entry carries `traceID`,
   `rootServiceName`, `rootTraceName`, `startTimeUnixNano` and `durationMs`. The results are
   newest-first with a result cap, so in a busy window the traces you care about can still fall
   past the cap: the WS4 live gate measured 55 window candidates and 0 leg traces while the
   spans were in Tempo. The historical driver was finding F1 — the lease-recovery scheduler
   emitted one root trace per 5 s tick (72.3% of the spike window); S16-23 suppressed
   scheduled-task observations by default on 2026-12-16, so window searches are no longer
   flooded by scheduler ticks — but this stays inventory-only, NOT the leg discovery path.
4. **Attribute (tag) search — the leg discovery path** (pinned live by the WS4 gate; the spike's
   §2 claim that the plain API has no attribute search was wrong —
   [`infra/observability/README.md`](../../infra/observability/README.md) documents tag search
   all along):

   ```bash
   curl -sS "http://localhost:3200/api/search?tags=correlation_id=<id>&start=<epoch>&end=<epoch>&limit=100"
   ```

   The tag search is attribute-indexed and returns exactly the traces carrying the attribute
   value. The E2E script uses it for the ingestion leg keyed on the document id (phase 6) and
   filters spans client-side by name + `correlation_id`. Since S16-21 the **worker leg is no
   longer discovered this way**: its spans join the run-create trace, and phase 5 re-fetches that
   trace by ID (the tag search remains the discovery path for a legacy run whose
   `request_traceparent` is NULL — §4 worker row). Arbitrary span-attribute queries beyond tags
   would need traceQL.

**Why the client `traceparent` is the join key.** Success responses do not return a correlation
id (only error responses carry it, via `GlobalExceptionHandler`), and on the HTTP leg
`correlationId == traceId` (`CorrelationIdFilter.java:41-43` — seeded from the active trace, or a
fresh UUID when tracing is not wired; S13-09). A client-supplied `traceparent` removes the guess.

**Worked example — the spike's recorded IDs** (spike §12; all queries below are curl-able against
a stack that still holds the 2026-12-14 window, otherwise re-run the gate to record fresh ones):

| Journey | Trace ID | Spans |
|---|---|---|
| happy run-create | `a5a0ba0be6d9be3ba59ab52c360ba944` | 7 |
| ingestion leg | `f99ef16024bd31f1e49ab632c28f9272` | 10 |
| isolated worker embed (pre-WS1 evidence) | `cd2670276c999bb62bb4d9cf97a88d4f` | 1 |
| failure run-create | `f31a6d151de42e3a197a226501c0b285` | 7 |
| malformed Idempotency-Key 500 (F3) | `c8efa357efdddec5ec3d3c9d163aba20` | 6 |

```bash
curl -sS "http://localhost:3200/api/traces/a5a0ba0be6d9be3ba59ab52c360ba944"
curl -sS "http://localhost:3200/api/traces/f31a6d151de42e3a197a226501c0b285"
curl -sS "http://localhost:3200/api/traces/f99ef16024bd31f1e49ab632c28f9272"
curl -sS "http://localhost:3200/api/search?start=1797237000&end=1797242400&limit=500"
```

## 4. Span inventory per leg

The honest map. The closed span-name vocabulary is six names
(`TelemetryCatalogue.ALLOWED_SPAN_NAMES`, `TelemetryCatalogue.java:322`): the four pre-existing
(`ResilientChatModel#chat`, `ResilientEmbeddingModel#embed`, `KafkaMessageDeliverer#deliver`,
`DocumentIndexingWorker#handle`) plus the two S16-06 additions (`WorkflowWorker#executeStep`,
`BoundedToolExecutor#execute`).

| Leg | Spans (live-verified) | Linkage |
|---|---|---|
| API / run-create | `http post /api/v1/runs` root + the Spring Security chain (`security filterchain before` → `authenticate bearertoken` / `authorize request` → `secured request` → `security filterchain after`) + `KafkaMessageDeliverer#deliver` (spike §3 leg 1) | the server chain continues the client `traceparent`; the deliver span hangs off the **same client span** — for a non-exporting caller (curl) the trace shows **two sibling roots under the client parent: expected, not a defect** (finding F6; spike §3/§7) |
| Async outbox | `KafkaMessageDeliverer#deliver`, parented on the record's stored `traceparent` (`KafkaMessageDeliverer.java:160-166`; `MessagingTracing.java:82`) | the caller's `traceparent` always wins; `null` folds in the active span (`OutboxService.java:67-85`) — see §6 |
| Worker (run execution) | **NEW (S16-06), re-parented by S16-21:** `WorkflowWorker#executeStep` — one span per handler invocation, parented on the run's persisted request traceparent (`WorkflowWorker.startStepSpan`, S16-21) and made current around the handler invocation so nested spans auto-parent; `BoundedToolExecutor#execute` — child of the enclosing step span (`BoundedToolExecutor.java:316`, `379-386`) | **SINGLE TRACE since S16-21** ([`ADR-033`](../adr/ADR-033-single-trace-continuity.md)): the worker restores the run's persisted `request_traceparent` via `MessagingTracing.parentContext`, so the step span — and with it the tool span — joins the run-create trace under the **same trace ID**. The D5 attribute-linked model (a root span per invocation, `correlation_id` discovery) is superseded; it survives only as the fallback for a run whose stored traceparent is NULL, blank or malformed (legacy rows, creates without a trace context) — such a root carries `correlation_id` = the run id and is found by the `correlation_id` tag search. Discovery for normal runs: the run-create trace by trace ID. Never `rootTraceName` — the historical driver was finding F1 (the lease-recovery scheduler emitted one root trace per 5 s tick, 72.3% of all traces in the spike's 411-trace window — spike §6; the same flood defeated the plain window search — WS4 gate); S16-23 suppressed scheduled-task observations by default on 2026-12-16, but the in-trace discovery design (S16-21) stands regardless. |
| Ingestion | fully linked: `http post /api/v1/knowledge-bases/{knowledgeBaseId}/documents` root → `KafkaMessageDeliverer#deliver` + `DocumentIndexingWorker#handle` → `ResilientEmbeddingModel#embed` + a second `deliver` carrying `causation_id` (spike §3 leg 2, trace `f99ef16024bd31f1e49ab632c28f9272`, 10 spans) | the one place cross-component continuity is complete: the ingestion producers pass `traceparent = null` (`IngestionService.java:380-382`, `DocumentService.java:221` and `:317`), the write-time server span is folded in (`OutboxService.java:77`), the consumer restores it (`DocumentIndexingWorker.java:362-363`) |
| Model | `ResilientEmbeddingModel#embed` fires in the demo journey (RETRIEVE_CONTEXT); `ResilientChatModel#chat` **never fires** — the demo graph has no chat step (finding G6, spike §5) | the embed span is built without an explicit parent (`ResilientEmbeddingModel.java:323`); on the worker leg it lands under the step span via the current context (WS1) |
| Persistence | **ABSENT BY DECISION (S16-22, 2026-12-15)** — zero db/jdbc spans across all 411 window traces; no JDBC instrumentation in code or config (finding G5, spike §5/§6); the absence is a deliberate decision recorded in [standards.md §Trace attributes](standards.md#trace-attributes): Boot 4.1.x ships no built-in JDBC spans, adoption would mean a third-party starter outside the BOM or an image-level javaagent, and SQL text/parameters conflict with the closed-attribute discipline | n/a |
| Consumer | the run journey has **no in-app Kafka consumer** — the worker drives runs by DB polling (`WorkflowWorker.pollOnce` → `findClaimableRuns`, `WorkflowWorker.java:465`/`473`); consumer spans exist only on the ingestion leg (finding G3, spike §5). The `kafka-topics.md` consumer-group table has been corrected to match this code reality — `S16-26` landed 2026-12-16 (§7, §8) | n/a |

Step-span attributes (WS1): `agentflow.step.type` — the closed `WorkflowNodeTypeRegistry`
vocabulary (`RETRIEVE_CONTEXT` / `LLM_PLAN` / `TOOL_CALL` / `HUMAN_APPROVAL` / `LLM_EVALUATE` /
`FINALIZE`); `agentflow.step.status` (`succeeded` / `failed` / `retry_wait`); `correlation_id` =
the run id. Tool-span attributes: `agentflow.tool.name`, `agentflow.tool.risk_class`
(`READ_ONLY` / `WRITE` / `EXTERNAL_SIDE_EFFECT`), `agentflow.tool.outcome` (`succeeded` /
`throttled` / `timed_out` / `faulted` — the same closed vocabulary as the tool-duration meter's
`outcome` label), `correlation_id` when the call context carries one. The closed vocabularies are
documented in [`standards.md`](standards.md) §Trace attributes.

**Tool-policy denial shows as a failed step span, no tool span.** The denial is thrown in
`ToolCallStepHandler` (`ToolCallStepHandler.java:110`/`:116`) **before** the executor is reached,
so `BoundedToolExecutor#execute` never starts. Fault events on both spans carry only classified
and redacted tokens — never raw exception text (invariant 8).

## 5. Failure investigation story (the acceptance criterion)

The spike executed one deterministic failure scenario live (spike §4): a workflow whose
`TOOL_CALL` node references tool `definitely_not_registered_tool`, run `30dfc889-1542-468f-ba4d-7796f9997b0b`
started with client `traceparent` `00-f31a6d151de42e3a197a226501c0b285-d59151b96405e462-01`,
terminal `FAILED`. The investigation below used **only** API state, `workflow_events`, logs,
traces and the step/tool DTOs — no temporary instrumentation.

1. **API state.** `GET /api/v1/runs/{id}` → `FAILED`. `GET /api/v1/runs/{id}/steps` → `tool-1` = `FAILED`,
   attempt 1, `errorCode = tool_policy_denial`, `errorSummary = "ToolPolicyDenialException: tool
   call refused by the invocation policy: unknown_tool"`; `finalize-1` = `SKIPPED` (unreachable).
   `GET /api/v1/runs/{id}/attempts` → exactly 1 attempt, outcome `FAILED`. `GET /api/v1/runs/{id}/result` → **409** RFC 9457
   ("the result is available only once the run has SUCCEEDED") — a clean error, no trace leakage.
2. **DB events — the six-event state-machine trail** (`workflow_events`, verbatim timestamps from
   spike §4, UTC):

   ```text
   run.started   | step_run=-                                | 2026-12-14 08:52:36.393587
   step.ready    | step_run=010c829c-2237-426d-b269-ab7460b9fc56 | 2026-12-14 08:52:36.416034
   step.running  | step_run=010c829c-2237-426d-b269-ab7460b9fc56 | 2026-12-14 08:52:36.424509
   step.failed   | step_run=010c829c-2237-426d-b269-ab7460b9fc56 | 2026-12-14 08:52:36.436277
   step.skipped  | step_run=f041f190-764f-4c80-a5c8-3d7b0d79ce54 | 2026-12-14 08:52:36.443598
   run.failed    | step_run=-                                | 2026-12-14 08:52:36.452001
   ```

   The polling worker picked the run up ~3 s after commit (next poll cycle); the entire failure
   chain — denial, step failure, skip of the unreachable finalize step, run termination —
   completed in **58 ms** after pickup.
3. **App log.** the classifier line exists — `StepFailureClassifier`, DEBUG: "step failure
   classified as tool_policy_denial (retryable=false)" — but it carries **no run/step identifier**
   (finding F4); the only log line containing the run ID is the outbox-delivery DEBUG line. A
   permanent failure produces no WARN/ERROR line with identifiers. Registered as follow-up
   `S16-25`. **Since S16-25** the failure journey carries the identifiers in the message body
   (the worker's "run {} step {} …" convention; the classifier line is gone — the classifier is
   log-free): a permanent fault, a decided domain failure and a limit breach each log WARN with
   the run/step ids and the redacted reason, a transient park logs INFO, and the run-level
   `run.failed` closure logs WARN with the runId — every line of one failed run is findable by
   its identifier.
4. **Traces.** `GET /api/traces/f31a6d151de42e3a197a226501c0b285` → 7 spans — request leg only
   (the http post root + the security chain + the delivery span parented to the external client
   span). The worker leg produced **no spans at all in the spike's evidence** (G1/G2 — the spans
   did not exist yet): the tool was never invoked (the policy denial happens before execution —
   §4), and step execution was uninstrumented. **Since S16-06 WS1**, the same failure produces a
   failed `WorkflowWorker#executeStep` span on the worker leg (status `failed`,
   `agentflow.step.type` `TOOL_CALL`, `correlation_id` = the run id) — and since **S16-21** that
   span is **inside the run-create trace itself** (single trace,
   [`ADR-033`](../adr/ADR-033-single-trace-continuity.md)): phase 5 finds it by re-fetching the
   trace by ID, not by tag search.
5. **Root cause reconstruction.** the graph references an unregistered tool → the invocation
   policy denies with reason `unknown_tool` → non-retryable classification → step `FAILED` → run
   `FAILED` terminally. Every link is backed by a persisted signal (API DTO, event row, log line,
   trace); nothing required temporary instrumentation.

**Acceptance verdict (spike §4).** met for the state/event/log signals, with two registered
weaknesses **at the time of the verdict**: the worker leg was attribute-linked, not single-trace
(D5 — since resolved for new runs by `S16-21` /
[`ADR-033`](../adr/ADR-033-single-trace-continuity.md); legacy runs without a stored traceparent
keep the root-span fallback), and the failure-path log lines lack identifiers (F4 — resolved by
`S16-25` on 2026-12-16: the failure-path lines carry the run/step ids in the message body). The
task text also asked for "screenshot/query links"; decision D4 replaced screenshots with query
links + recorded trace IDs (reproducible, lives in git).

## 6. Trace-context propagation mechanism

The summary of spike §7, code-verified against the current tree:

1. **`OutboxService.threadTraceContext`** (`OutboxService.java:67-85`): "the caller's own
   traceparent always wins"; correlation/causation IDs are preserved verbatim; when the caller
   passes `null`, the **currently active span's** traceparent is folded in
   (`MessagingTracing.currentTraceparent()`, line 77).
2. **`RunService`** (`RunService.java:576-586`): the run-requested event threads the **incoming
   HTTP request's** `traceparent` through (the S06-12 design) — so the async leg carries the
   caller's trace context, not the server span's. Since S16-21 `RunService.createAndPin` also
   persists the **effective** traceparent on the run row (`workflow_runs.request_traceparent` —
   the incoming header when present, else item 1's fold-in), so the run row and the event carry
   the SAME value (item 5).
3. **Ingestion producers pass `traceparent = null`** (`IngestionService.java:380-382`,
   `DocumentService.java:221`/`:317`) → the write-time server span (`secured request`) is folded
   in → the whole ingestion chain links (spike §3 leg 2).
4. **Consumers restore the stored context**: `KafkaMessageDeliverer.java:160-166` and
   `DocumentIndexingWorker.java:362-363` both call `MessagingTracing.parentContext(traceparent)`
   (`MessagingTracing.java:82`).
5. **The workflow worker restores the run's trace context (S16-21).** The run row persists the
   effective request traceparent (`workflow_runs.request_traceparent`, migration
   [`V3_3_34`](../../apps/agentflow-app/src/main/resources/migrations/V3_3_34__add_workflow_runs_request_traceparent.sql)
   — the incoming header when present, else item 1's fold-in; [`ADR-033`](../adr/ADR-033-single-trace-continuity.md));
   `WorkflowWorker.startStepSpan` restores it as the step-span parent via
   `MessagingTracing.parentContext` (item 4's mechanism), so the worker leg **joins the
   run-create trace under one trace ID**. NULL/blank/malformed → `Context.root()` — the D5
   root-span fallback for legacy rows and creates without a trace context. The DB-polling drive
   model is unchanged (G3 still stands: no in-app consumer for the run topics).

**Design consequence (not a bug)** — spike §7: when the caller does not export spans (curl), the
run-create trace contains two parentless spans — the server chain (parent = the client span) and
the delivery span (parent = the same client span) — as siblings under an external parent. Tempo
then reports an empty `rootTraceName` (the spike's quirk note, §2; the three `?` traces in the
411-trace window are exactly the three run-create requests — F6). With an exporting client, the
chain links through the client span. The WS1 worker-leg spans do not change this structure;
since S16-21 the worker step span joins the same trace as well — a third sibling under the
external client parent when the client supplied the traceparent (same trace ID, later timestamps).

## 7. Plan-vs-code divergences (plan §4 — report, never silently fix)

1. **The deferred worker span — resolved by S16-06.** S13-10 deferred `WorkflowWorker` spans to
   "a later observability task" (devlog `sprint-13-observability.md`); no plan task ever picked
   it up, yet S16-06's action list names step and tool spans. **S16-06 WS1 has now landed both
   spans** (D1 = C): `WorkflowWorker#executeStep` and `BoundedToolExecutor#execute`. The
   divergence note stays on record: the plan text assumed instrumentation that no earlier task
   built.
2. **`docs/architecture/kafka-topics.md` consumer-group table vs code — resolved by S16-26.**
   The table documented `agentflow.workflow-worker` consuming `run-requested` / `step-ready` /
   `run-cancelled` / `run-finished`; in code nothing consumes those topics in-app — the run
   journey is DB-polling driven (the topics are produced by the outbox and exercised only by IT
   test consumers). The divergence was real. Live proof: the spike's failure run reached terminal
   state while the delivery span proves publish-only Kafka activity, and the pickup timing aligned
   with the poll cycle, not event arrival (spike §9.2). Fixing the table was out of S16-06 scope
   (D1 = C) → registered follow-up `S16-26`, which has now landed (2026-12-16): the consumer-group
   table — and the events catalog mirror plus the main catalogue's Consumer column — now state the
   code reality. The divergence note stays on record: the catalogue had described a consumer the
   code never had.

## 8. Registered follow-ups

Registered in [`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md)
(Sprint 16, after S16-20, before the release gate) — sources: spike §10 + plan §11:

| Id | Priority | Follow-up | Source |
|---|---|---|---|
| `S16-21` | P1 | **LANDED (S16-21, 2026-12-14):** true single-trace continuity across the worker boundary — the run persists its effective request traceparent (`workflow_runs.request_traceparent`, migration `V3_3_34`) and the worker restores it as the step-span parent via `MessagingTracing.parentContext` ([`ADR-033`](../adr/ADR-033-single-trace-continuity.md), Accepted at the 2026-12-21 user gate). D5 attribute-linking covered WS1 only and now survives as the NULL-traceparent fallback | spike G4 / plan §11 |
| `S16-22` | P2 | **DECIDED (S16-22, 2026-12-15):** document the absence — no JDBC instrumentation is adopted; the decision record lives in [standards.md §Trace attributes](standards.md#trace-attributes); the adopt-JDBC-spans branch stays on record as the revisit path | spike G5 / plan §11 |
| `S16-23` | P1 | **LANDED (S16-23, 2026-12-16):** scheduled-task observations suppressed by default — `management.observations.enable.tasks.scheduled.execution: false` in the base `application.yml` (all profiles, config-as-code); one observation name covers all four `@Scheduled` schedulers; window searches no longer flooded by scheduler ticks (P3: task-root share 54.0% → 0%); diagnostics re-enable with `=true` | spike F1 / §6 |
| `S16-24` | P1 | **LANDED (S16-24, 2026-12-16):** a malformed (non-UUID) `Idempotency-Key` header on create-run renders 400 Problem Details (`error_class: validation`, `retryable: false`) instead of an unclassified 500 — guarded parse in `WorkflowRunController.resolveKey`; a blank header stays absent (body-key fallback); the valid UUID path is unchanged (live probes: 400 / 202 / 202) | spike F3 / §4 |
| `S16-25` | P1 | **LANDED (S16-25, 2026-12-16):** failure-path log lines carry the run/step identifiers in the message body (the worker's "run {} step {} …" convention; the pinned five-key MDC whitelist untouched) — WARN for permanent faults (throwing, decided domain outcomes, execution-limit breaches) and the run-level `run.failed` closure, INFO for transient RETRY_WAIT parks; the log-free `StepFailureClassifier`'s DEBUG line is replaced by the caller-side superset lines; never raw exception text, never `tenantId` | spike F4 / §4 |
| `S16-26` | P2 | **LANDED (S16-26, 2026-12-16):** the `kafka-topics.md` consumer-group table (and the events catalog mirror + the main catalogue's Consumer column) corrected to the code reality — no in-app consumer for the four `agentflow.workflow.*` topics; the run journey is DB-polling driven, the surface is declared/provisioned, decision links recorded | plan §4.2 / spike §9.2 |

Findings F2 (unnamed error-path spans), F5 (the graph validator does not check tool-registry
membership at pin/activate time) and F6 (empty `rootTraceName` on run-create traces) are recorded
by the spike with **no follow-up unless a decision says otherwise** (spike §10).

## 9. Telemetry privacy and vocabulary

- **Closed span-name vocabulary — now six:** the four pre-existing names plus `WorkflowWorker#executeStep`
  and `BoundedToolExecutor#execute`, enforced by `TelemetryCatalogue.ALLOWED_SPAN_NAMES`
  (`TelemetryCatalogue.java:322`) and the closed-vocabulary scan in `TelemetryPrivacyTest`
  (`TelemetryPrivacyTest.java:338`, S13-19 — run by `./gradlew :apps:agentflow-app:check`).
- **Closed attribute vocabularies** ([`standards.md`](standards.md) §Trace attributes — the
  authority): `agentflow.step.type` (the six `WorkflowNodeTypeRegistry` node types),
  `agentflow.step.status` (`succeeded` / `failed` / `retry_wait`), `agentflow.tool.name`,
  `agentflow.tool.risk_class` (`READ_ONLY` / `WRITE` / `EXTERNAL_SIDE_EFFECT`),
  `agentflow.tool.outcome` (`succeeded` / `throttled` / `timed_out` / `faulted`),
  `correlation_id` / `causation_id`. No content, no raw error text, no tenant id in any attribute.
- **No high-cardinality metric labels** (invariant 9): the two new spans add no metric and no
  label; identifiers live only in trace attributes and logs.
- **Wiring, not a new module edge:** both spans use the direct `io.opentelemetry` Tracer API;
  `ToolExecutionConfiguration` threads an `ObjectProvider<SdkTracerProvider>` into the executor
  bean (`ToolExecutionConfiguration.java:69`), and the worker takes the provider the same
  optional way. Observability never changes behaviour: a disabled tracer yields no span, and
  every span call is null-safe — a step or a tool call can never fail because of tracing.
- The full signal rules (homes, naming, bounded labels, redaction) live in
  [`standards.md`](standards.md); the machine-checked metric catalogue in [`metrics.md`](metrics.md);
  the stack operation guide in the [handbook](README.md).