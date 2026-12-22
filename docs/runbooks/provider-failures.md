# Runbook — AgentFlow provider failures

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Alert:** `AgentFlow provider failures` (`agentflow-provider-failures`, severity `warning`)
> **Task:** `S13-18`
> **Upstream reference:** the rule in [`infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml) (`agentflow-provider-failures`), the AI/RAG family in [`docs/observability/metrics.md`](../observability/metrics.md), the provider adapters (`ResilientChatModel` / `ResilientEmbeddingModel`) and the telemetry rules in [`docs/observability/standards.md`](../observability/standards.md).

This runbook is for the operator who receives this page. It says what the alert
means, what is affected, how to confirm the signal, what is safe to do, and when
the incident is over. It never suggests re-running a failed call by hand.

Fires when `rate(agentflow_ai_provider_chat_errors_total[5m]) + rate(agentflow_ai_provider_embedding_errors_total[5m]) > 0` — provider wrapper errors — sustained for **5 minutes** (`for: 5m`).

## Symptoms and impact

- AI-backed steps fail — a transient reason retries within the bounded policy, a permanent one
  fails the step immediately; a run that exhausts its retry budget ends `FAILED` (no silent
  success, no deterministic fallback, no automatic failover to a second provider). The
  token/latency panels stay flat with errors rising.
- The **AgentFlow / AI/RAG/Cost** dashboard provider-error and latency panels rise
  (chat and embedding legs separately, with the reason split).
- Concurrency-limited or rate-limited work degrades honestly — bounded, not
  retried into a storm.

## Expected local-dev state

The errors are emitted only by the provider wrappers (`ResilientChatModel` / `ResilientEmbeddingModel`). A local API boot emits no AI series — this rule is deliberately silent there (`noDataState: OK`). The fake-provider scenario (a scripted latency/error spike) is the intended way to exercise this alert in a dev/demo environment — see the S13-16 dashboard notes.

## Diagnostics

All commands run from the repo root against the local stack (default ports).

1. The error rate — the reason vocabulary (`rate_limit` / `server_error` / `timeout` / `connection` / `client_error` / `unknown` / `concurrency_limited`) tells you which side is misbehaving:

   ```bash
   curl -s 'http://localhost:9090/api/v1/query?query=sum+by+%28reason%29+%28rate%28agentflow_ai_provider_chat_errors_total%5B5m%5D%29%29'
   curl -s 'http://localhost:9090/api/v1/query?query=sum+by+%28reason%29+%28rate%28agentflow_ai_provider_embedding_errors_total%5B5m%5D%29%29'
   ```

2. Provider latency vs errors: the **AgentFlow / AI/RAG/Cost** dashboard — a latency spike with flat errors is degraded, a rising error count is failing.
3. Provider health: check the provider endpoint the deployment points at (e.g. the configured `agentflow.ai.*` provider) — the wrapper's classified reason is the signal, not the raw SDK error.
4. Usage: check the token/cost panel for the burst — a failure storm usually comes with flat token flow.

## Likely causes and safe mitigations

| Cause | Action |
|---|---|
| Provider-side restriction (rate limit / outage) | Throttle back / respect the `rate_limit` reason; the retry budget is bounded by design — do not bypass it. |
| Provider latency/500 spike | Check the provider health; the wrapper classifies what it sees — a `timeout` or `server_error` burst is the signature. |
| Application-side throttle (`concurrency_limited`) | The throttle is the wrapper's own guard — the application-side fallback path is correct; do not disable the throttle. |

## Re-run — and idempotency

A failed provider call is **ambiguous**: it may have taken effect, so the
executor persists the attempt before the call and marks ambiguous outcomes — it
never hides a possible repeat. AI steps retry boundedly (the idempotency/retry
metadata of the step and the tool registry), and a workflow recovery re-claims
only the work that never committed. Do **not** re-run a provider call by hand, re-publish an event, or force a step
to RE-RUN outside the state machine; let the bounded retry path work, and
escalate when it does not clear.

## Recovery criterion

The rate of chat+embedding errors returns to 0 for the `for: 5m` guard; the
dashboard error panels fall back to flat (the live state is visible via
`GET /api/prometheus/grafana/api/v1/rules`).

## Escalation

Escalate to the platform/on-call owner when a provider burst does not clear,
when the reason mix changes (e.g. `connection` → `server_error`), or when the
failure mode is not in the closed vocabulary — do not re-run calls by hand;
inspect the wrapper's classification and the provider.

## Verification

Statically verified claim-by-claim against code / config / recorded test and devlog evidence (no
live drills for this pass — Docker is off). Status is `verified — <pointer>` or
`unverified — <reason>`.

| Step / claim | Status | Evidence / reason |
|---|---|---|
| Header: alert `AgentFlow provider failures`, uid `agentflow-provider-failures`, severity `warning` | verified — `infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml:450-451` (uid / title), `:514` (`severity: warning`) |
| Fires on `rate(agentflow_ai_provider_chat_errors_total[5m]) + rate(agentflow_ai_provider_embedding_errors_total[5m]) > 0`, sustained `for: 5m` | verified — same file `:462` (expr), `:488` (evaluator `type: gt`, threshold `0`), `:508` (`for: 5m`), `:511` (description restates `> 0 for 5m`) |
| Metric names and the bounded `reason` vocabulary (`rate_limit` / `server_error` / `timeout` / `connection` / `client_error` / `unknown` / `concurrency_limited`) | verified — `TelemetryCatalogue.java:128-140` (chat) and `:144-156` (embedding) declare the counters with exactly those `reason` values |
| The errors are emitted only by the provider wrappers | verified — `ResilientChatModel.java:87,379-388` and `ResilientEmbeddingModel.java:79,348-359` are the only incrementers of the two counters (grep over `src/main/java`); the reason label is `concurrency_limited` for the throttle fault, else `classifier.apply(e).name().toLowerCase()` (`ResilientChatModel.java:386-387`) |
| The reason vocabulary matches the classifiers | verified — `ProviderFailureReason.java:18-49` (`RATE_LIMIT` / `SERVER_ERROR` / `TIMEOUT` / `CONNECTION` retryable; `CLIENT_ERROR` / `UNKNOWN` not); `docs/testing/failure-matrix.md:122` (same bounded vocabulary), `:125` (`ProviderErrorMatrixTest` — every error-space row through the production seam); `ProviderErrorMatrixTest` / `ResilientChatModelTest` / `ResilientEmbeddingModelTest` exist under `apps/agentflow-app/src/test/java/com/example/agentflow/ai/provider/` |
| Symptoms: AI-backed steps fail; no deterministic fallback, no automatic failover to a second provider | verified — `docs/testing/failure-matrix.md:122` ("An AI step that fails fails the step; the run falls to the retry budget and ends `FAILED` — no silent success"); no fallback-provider path exists: `ai/application/ChatModelPort.java:14` (provider behind a boundary, "not because a second provider is already required"), `ai/application/PlannerService.java:39` (a second provider is an S09-02 follow-up). The earlier "degrade to deterministic fallbacks" wording was corrected in this pass to match this evidence |
| Symptoms: concurrency-limited / rate-limited work degrades honestly — bounded, not retried into a storm | verified — `docs/testing/failure-matrix.md:122` (concurrency cap throttles with `concurrency_limited` rather than queuing into a storm); `ResilientChatModelTest` / `ResilientEmbeddingModelTest` (bounded attempts, never infinite) |
| Dashboard "AgentFlow / AI/RAG/Cost" provider-error and latency panels (chat and embedding legs separately, with the reason split) | verified — `infra/observability/grafana/dashboards/agentflow-ai-rag-cost.json` (title "AgentFlow / AI/RAG/Cost (S13-16)"; panels "Chat provider errors (rate/s, by reason)", "Embedding provider errors (rate/s, by reason)", chat/embedding latency panels); devlog `sprint-13-observability.md:286,294` |
| Expected local-dev state: a local API boot emits no AI series; the rule is deliberately silent (`noDataState: OK`) | verified — `agentflow-alerts.yaml:506` (`noDataState: OK`), `:511` (description); devlog `sprint-13-observability.md:305` (honest acceptance note — panels honestly empty on a local API boot) |
| The fake-provider scenario is the intended way to exercise this alert in dev/demo | verified — devlog `sprint-13-observability.md:309` (the drill is registered as the S15 deployment-sprint follow-up), `:286` (fake-provider scenario named as the panel's driver) |
| Live firing of this alert under a fake-provider latency/error spike | unverified — the drill was registered but never recorded: devlog `sprint-13-observability.md:309` registers it as an S15 follow-up, and no execution appears in the sprint-14/15/16 devlogs (the sprint-15 "provider outage drill" is a Garage scale-down, not an AI-provider spike); Docker is off for this pass. What would verify it: a controlled fake-provider error injection on the local stack, watching the error/latency panels move and the rule fire after the `for: 5m` guard |
| Diagnostics curl commands against `localhost:9090` | verified — recorded live execution in S13-18: devlog `sprint-13-observability.md:394` (every rewritten runbook's curl commands executed against the dedicated Prometheus, all `status: success`; provider-error queries honestly empty on a local boot) |
| Recovery criterion: error rate returns to 0 for the `for: 5m` guard; live state via `GET /api/prometheus/grafana/api/v1/rules` | verified — `agentflow-alerts.yaml:508` (`for: 5m`); the rules endpoint is the repo's established live-evaluation path — devlog `sprint-13-observability.md:350,383,395`; `docs/runbooks/api-error-rate.md:80` |
| Re-run section: a failed provider call is ambiguous; the attempt is persisted before the call; AI steps retry boundedly | verified — repo invariant 6 (`AGENTS.md`); `docs/testing/failure-matrix.md:122,125` (ambiguous outcome marked honestly; `ProviderErrorMatrixTest` — both failed attempts' reservations kept); bounded retry (`ResilientChatModelTest` — bounded attempts, never infinite) |
| Escalation: a failure mode outside the closed vocabulary | verified — the vocabulary is bounded by construction (`TelemetryCatalogue.java:133-140`; `docs/testing/failure-matrix.md:122`) |
| Configured `agentflow.ai.*` provider endpoint | verified — `ai/application/PlannerService.java:119` and `ai/application/LlmEvaluateStepHandler.java:110,134` read `agentflow.ai.provider.openai.model` / `agentflow.ai.provider` |
