# Load tests — k6

[`create-run-status.k6.js`](create-run-status.k6.js) is the load scenario for the
create-run + status polling path (`S14-12`, P0). It is deliberately a small,
fixed-parameter scenario — the platform's production-readiness numbers come from
`S14-13` (baseline environment) and `S14-14` (p50/p95/p99 and saturation), which
measure this scenario and record the results. `S14-13` (baseline environment) is done — see
[`s14-13-baseline-environment.md`](s14-13-baseline-environment.md); `S14-14`
(p50/p95/p99, throughput, saturation) is measured — see [`s14-14-saturation-report.md`](s14-14-saturation-report.md); `S14-15` (the
create-run bottleneck — hypothesis, fix, before/after) is done — see
[`s14-15-create-run-burst.md`](s14-15-create-run-burst.md); `S14-16` (the SLO
assessment — the section 12.3 targets walked against the measured results) is
recorded — all five targets PASS — see [`s14-16-slo-assessment.md`](s14-16-slo-assessment.md); and `S14-18` (the `GET /runs/{id}` cache decision) is recorded — **the cache is not needed** (the uncached read path meets the target with ~6.3× headroom; the "warm cache" caveat was removed from section 12.3) — see [`s14-18-cache-decision.md`](s14-18-cache-decision.md). `S16-14` (the final benchmark/SLO report — the fresh 40/60 VU confirmation run on the current tree, the frozen S14 dataset as labeled history, the formal SLO definitions, and the reproducible command set) is recorded — see [`final-report.md`](final-report.md). The evidence is the swept
export under `docs/load-tests/results/`. This
directory is the source of truth for **where the scenarios live and how to run
them**, not for any performance claim beyond those reports' recorded numbers.

## What the scenario does

Per iteration:

1. **Creates** a run — `POST /api/v1/runs` with a **unique** `Idempotency-Key`
   (RFC 4122 v4 UUID, generated in-script) and the fixed payload
   `{"workflowId": "<WORKFLOW_ID>"}`. `202 Accepted` is the success path; any other
   status is counted as a rejected create and the iteration ends.
2. **Polls** the run — `GET /api/v1/runs/{id}` every `POLL_INTERVAL_SEC` tick
   until the run reaches a terminal state (`SUCCEEDED`, `FAILED`, `CANCELLED`)
   or the **polling horizon** (`MAX_POLLS` ticks) elapses.
3. Records the outcomes as k6 metrics (see below); the machine-readable export
   carries all of them.

The fixed dataset is the scenario's own parameters — one pinned workflow id, one
fixed payload shape, fixed scenario defaults. The only per-iteration value is the
idempotency key, and it must be unique: a run whose key collides with an earlier
run would replay the original run instead of creating a new one.

**No LLM is called.** The default scenario points at an API running with the
`local` profile and no worker attached, so every run stays `QUEUED` and every
iteration ends at the polling horizon — the scenario measures the HTTP path
(create + status-read latency, error rate), not workflow duration. A run that
actually executes steps is an operator choice (a workflow-worker profile and a
worker-capable workflow); this scenario never invokes a model, and the README
commands below assume the workerless API.

## Configuration (env vars, `-e KEY=VALUE`)

| Variable | Default | Meaning |
|---|---|---|
| `BASE_URL` | `http://localhost:8080` | Target API base URL |
| `WORKFLOW_ID` | _(required)_ | UUID of the **active** workflow owned by the local tenant — the dataset |
| `TOKEN` | _(unset)_ | Bearer token for the tenant-a local user. Local dev is authenticated: with no token the security chain rejects every request and the scenario is rejected, not a smoke run — see "Get a token" below |
| `VUS` | `5` | Constant VU count |
| `DURATION` | `60s` | Scenario duration |
| `POLL_INTERVAL_SEC` | `0.5` | Poll tick (seconds) |
| `MAX_POLLS` | `120` | Polling horizon in ticks (~60s at the default tick) |

`WORKFLOW_ID` is required — the script refuses to start without it.

## Get a token

Local development is authenticated (`agentflow-web` public client, no password
grant, PKCE). A scenario run needs a token for the local `tenant-a-member` user:

```bash
# the password is read from KEYCLOAK_TEST_PASSWORD (never stored in Git — take it
# from the git-ignored local .env, e.g. `set -a; . ./.env; set +a`); the token is
# printed on stdout — capture it in a shell variable, do not echo it or paste it
TOKEN=$(python3 scripts/get-user-token.py tenant-a-member)
```

Then pass the token to k6 through the **environment** (k6 reads `__ENV.TOKEN`
from its process environment) — not via argv, not via `-e`, and never by pasting
it into a command line that could end up in a transcript:

```bash
TOKEN=$TOKEN k6 run -e BASE_URL=http://localhost:8080 \
  -e WORKFLOW_ID=<fixed workflow UUID> \
  --summary-export=docs/load-tests/results/run-1.summary.json \
  docs/load-tests/create-run-status.k6.js
```

The token is short-lived (~5 minutes) and is minted from the local Keycloak
only — never against a remote realm. Without a token the script behaves exactly
as an anonymous run: the security chain rejects every create and every poll, so
`agentflow_load_creates_rejected` would carry the full count and the checks
would all fail — that is the documented failure shape, not a pass.

## Prerequisites

- **k6** installed (`k6 version`; the scenario was verified against k6 v2.2.0).
- **The API running** with the `local` profile — see the root `README.md`
  (`./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'`).
- **An active workflow in the local database.** The API supports the full seed
  pattern — `POST /api/v1/workflows` creates the definition,
  `POST /api/v1/workflows/{workflowId}/versions` creates a draft version (`201`,
  `WORKFLOW_WRITE`), and `POST .../versions/{versionId}/activate` activates it
  (`scripts/e2e-happy-path.sh` phase 3 exercises exactly this path). Without an active
  workflow every create is a `404 not_found` (counted as a rejected create), so
  the scenario is not evidence of the happy path.

## Running

```bash
# one-time preparation: the export path's parent directory must exist,
# k6 silently skips the export otherwise
mkdir -p docs/load-tests/results

TOKEN=$(python3 scripts/get-user-token.py tenant-a-member)   # fresh token per run
TOKEN=$TOKEN k6 run \
  -e BASE_URL=http://localhost:8080 \
  -e WORKFLOW_ID=<fixed workflow UUID> \
  --summary-export=docs/load-tests/results/create-run-status.summary.json \
  docs/load-tests/create-run-status.k6.js
```

Overrides for a different load shape (reproducible only when recorded — the
defaults are the fixed dataset):

```bash
TOKEN=$TOKEN k6 run -e VUS=20 -e DURATION=2m -e MAX_POLLS=40 -e POLL_INTERVAL_SEC=0.25 \
  -e BASE_URL=http://localhost:8080 -e WORKFLOW_ID=<fixed UUID> \
  --summary-export=docs/load-tests/results/create-run-status.summary.json \
  docs/load-tests/create-run-status.k6.js
```

## Machine-readable output

`--summary-export` writes the k6 summary JSON. It carries every custom metric
below, so terminal outcomes, rejected creates and the horizon are all present:

| Metric | Type | Meaning |
|---|---|---|
| `agentflow_load_create_latency_ms` | Trend | `POST /api/v1/runs` latency (ms) |
| `agentflow_load_poll_latency_ms` | Trend | `GET /api/v1/runs/{id}` latency (ms) |
| `agentflow_load_creates_total` | Counter | Number of creates |
| `agentflow_load_creates_rejected` | Counter | Creates that were not accepted (non-202 or no run id) |
| `agentflow_load_polls_total` | Counter | Status reads issued |
| `agentflow_load_runs_succeeded` | Counter | Runs that reached `SUCCEEDED` |
| `agentflow_load_runs_failed` | Counter | Runs that reached `FAILED` |
| `agentflow_load_runs_cancelled` | Counter | Runs that reached `CANCELLED` |
| `agentflow_load_runs_horizon` | Counter | Runs that left the polling horizon or could not be read |

These are **load-test** metrics, not app telemetry — they are not part of the
`agentflow.*` catalogue (`docs/observability/metrics.md`).

One honesty note: k6's `--summary-export` **omits counters that never incremented**,
so a counter that stayed at 0 (e.g. `agentflow_load_creates_rejected` with a clean run,
or the terminal-outcome counters in a workerless run) does not appear in the JSON.
Absence of a counter means 0, not "unknown".

The `docs/load-tests/results/` directory is git-ignored (generated output); the
command above writes one file there.

## What this scenario does not prove

- **No performance claims beyond the recorded reports** — the baseline environment is `S14-13`, the p50/p95/p99/saturation numbers are `S14-14`, the create-run bottleneck fix is `S14-15`, the SLO check is `S14-16` and the cache decision is `S14-18` (not needed — the uncached read path meets the target), all measured/test-backed; see [`s14-13-baseline-environment.md`](s14-13-baseline-environment.md), [`s14-14-saturation-report.md`](s14-14-saturation-report.md), [`s14-15-create-run-burst.md`](s14-15-create-run-burst.md), [`s14-16-slo-assessment.md`](s14-16-slo-assessment.md) and [`s14-18-cache-decision.md`](s14-18-cache-decision.md). Read those reports as local-host `api`-only numbers, not a production claim; the SLO assessment records all five targets as PASS (three on recorded evidence, one test-backed, two test-backed via the follow-up), with the honest scoping of what is not claimed.
- **No workflow duration** — without a worker attached, every run stays `QUEUED`
  and the polls end at the horizon. Full workflow duration is a different
  measurement.
- **No terminal-status distribution** — a `SUCCEEDED`/`FAILED`/`CANCELLED` split
  is only observable against a worker-capable deployment whose workflows
  actually execute.
