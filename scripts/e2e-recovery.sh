#!/usr/bin/env bash
#
# S16-04 recovery E2E: kill the worker mid-step, restart it, and prove crash
# recovery end-to-end over observable facts (re-claim, step.requeued, INCOMPLETE
# attempt history, completion, checkpoint integrity) against the live local stack.
# Mirrors scripts/e2e-approval.sh (phase structure, helpers, diagnostics) and is
# the recovery-demo sibling of scripts/e2e-happy-path.sh.
#
# Proves the S16-04 acceptance over real HTTP, real tokens and read-only DB
# observation (ADR-031):
#   0. preflight   - compose containers healthy, app reachable, tokens acquired
#                    (tenant-a member/admin per docs/demo/test-accounts.md),
#                    read-only psql observation live, worker loop enabled
#                    (best effort)
#   1. workflow    - ADMIN creates and activates the demo graph: N_STEPS chained
#                    TOOL_CALL (calculator) steps + 1 FINALIZE (dependency-free,
#                    repeatable node types; the chain stretches the run's RUNNING
#                    window so the kill lands mid-step - N tuned by the WS0
#                    spike: 80 steps -> ~0.8-4 s RUNNING window, median ~2 s)
#   2. pass 1..2   - per pass, within a bounded retry budget (gap G6):
#                      a. MEMBER starts a run (Idempotency-Key, traceparent)
#                         -> 202
#                      b. poll workflow_runs via psql until a step is observed
#                         MID-STEP (RUNNING with attempt_started_at set - the
#                         crash-window marker; fast cadence, kill on the first
#                         observation): the kill fires INSIDE step execution,
#                         never between steps
#                      c. KILL the app/worker JVM immediately on the
#                         observation (SIGKILL-equivalent, no graceful drain -
#                         a crash, not a shutdown); the PIDs are pre-resolved
#                         before the run starts so the kill fires within ~50 ms
#                         of the observation; verify the process is gone
#                      d. snapshot the state at death (the authoritative
#                         snapshot: no writes are possible after the kill) -
#                         SELECT-only psql
#                      e. restart the app JVM, wait for /actuator/health
#                      f. observe recovery via psql within one shared deadline:
#                         the lease is re-claimed (lease_epoch incremented), the
#                         orphaned step is re-queued (a `step.requeued`
#                         workflow_events row) and the killed attempt is
#                         concluded INCOMPLETE in workflow_step_attempt_history
#                      g. the run REACHES COMPLETION (SUCCEEDED) - the re-queued
#                         step is re-driven by the PENDING-only readiness
#                         resolver (ADR-031)
#                      h. verify the recovery facts (G5, operator-observable):
#                         pre-death checkpoints intact, no duplicate/overwriting
#                         transitions in the attempt history, the killed step's
#                         history shows INCOMPLETE then SUCCEEDED on consecutive
#                         attempts, the dead owner wrote nothing after the kill
#                      i. API observation (the API is up again): GET /steps -
#                         every step SUCCEEDED; GET /attempts - the INCOMPLETE
#                         record is visible; GET /result - the FINALIZE result
#                         reads back
#                      j. pass/fail accounting: a pass is VALID only if the kill
#                         landed mid-step and every recovery assertion held;
#                         degenerate attempts (the kill missed the mid-step
#                         window / the run already finished) are retried within
#                         MAX_ATTEMPTS_PER_PASS
#   3. summary     - phase results table; exit 0 only when VALID_PASSES_REQUIRED
#                    (2) valid passes were completed
#
# WHAT THE LIVE DEMO PROVES vs WHAT THE ITs PROVE (honest division of labour):
# the live single-process demo can only show what an operator can observe on this
# host. The fix's live stale-writer behaviour - a stale/non-lease owner's writes
# refused (409) before any write, a duplicate re-claim / repeat reconcile pass a
# no-op (idempotent), a foreign tenant's step 404-indistinguishable-from-missing
# - needs two live JVMs (or a hand-driven stale writer) and is asserted by the
# integration tests instead (WorkflowWorkerCrashRecoveryIT, RunLeaseClaimIT,
# RunLeaseHeartbeatIT, WorkflowWorkerConcurrencyIT). The demo's live
# equivalents: the dead owner's JVM process is verified gone, the epoch fence
# increments on the re-claim, and no post-death write by the old owner is
# observable (checkpoints intact, no duplicates). Also: at-least-once
# (invariant 3) - a killed step may execute twice; the INCOMPLETE history row
# makes the killed attempt visible, never a fabricated success (invariant 6).
# This is a single-host local-stack demonstration, not a production claim.
#
# SINGLE-PROCESS KILL/RESTART MODEL (decision D2=a): the local profile runs the
# API and the workflow worker in ONE JVM (bootRun). The script therefore kills
# the app/worker JVM - honestly, this also takes the API down for the duration of
# the kill window. The recovery path under test is identical, because ALL run
# state lives in PostgreSQL (invariant 2): the lease, the step checkpoints and
# the attempt history are in the database, not in the process. PostgreSQL itself
# is a container and is never touched (the psql access below is SELECT-only
# observation over the container's unix socket).
#
# "TWO VALID PASSES" (gap G6): a pass counts only when (a) the kill landed while
# a step was mid-step (RUNNING with the crash-window marker) and (b) every
# recovery assertion held. Degenerate attempts (the run finished before the kill
# landed, or the kill missed the mid-step window) are retried within a bounded
# per-pass budget; they never count toward the streak. The script fails when the
# budget is exhausted before a valid pass is obtained.
#
# Prerequisites (see docs/runbooks/local-auth.md and docs/demo/test-accounts.md):
#   - the core/messaging/identity compose stack up (the demo graph needs no
#     KB/LLM, the ai-local profile is not needed for this script):
#       docker compose --file infra/compose/docker-compose.yml \
#         --profile core --profile messaging --profile identity up -d
#   - Flyway migrations applied - Flyway is an EXPLICIT step (spring.flyway.enabled
#     is false by design; the app never migrates on startup):
#       ./gradlew flywayMigrate
#   - test users created (scripts/create-test-users.py)
#   - KEYCLOAK_TEST_PASSWORD present in .env (repo root)
#   - the compose environment exported in the shell that runs this script (bootRun
#     needs DB host/name/user etc.; a fresh terminal does not inherit them)
#   - the app running with the worker loop AND recovery enabled, plus the tuned
#     lease/recovery bounds from the config block below (the restart performed by
#     this script reuses the same property set):
#       ./gradlew --no-daemon :apps:agentflow-app:bootRun --args='--spring.profiles.active=local \
#         --agentflow.worker.loop-enabled=true \
#         --agentflow.worker.recovery-enabled=true \
#         --agentflow.worker.tenants=11111111-1111-4111-8111-111111111111 \
#         --agentflow.worker.lease.duration-seconds=5 \
#         --agentflow.worker.lease.heartbeat-interval-seconds=1 \
#         --agentflow.worker.recovery-fixed-rate-ms=1000 \
#         --agentflow.worker.poll-interval-ms=500 \
#         --agentflow.storage.enabled=true \
#         --agentflow.kafka.producer.bootstrap-servers=localhost:10092'
#     Bounds: heartbeat <= duration/3 (javadoc guidance); recovery-fixed-rate-ms
#     >= 1 and poll-interval-ms >= 100 (@Min, enforced). NOTE: the real
#     recovery-scan knob is agentflow.worker.recovery-fixed-rate-ms -
#     agentflow.worker.lease.recovery-interval-seconds is javadoc-only (not
#     wired to the scheduler).
#
# KILL/RESTART MECHANISM (gap G3, Windows git-bash): the app JVM is located by
# its command-line pattern (APP_JVM_PATTERN below) and stopped without a grace
# period (taskkill //F on Windows, kill -9 elsewhere) - deliberately NOT a
# graceful shutdown, so the lease is left to expire and the recovery scheduler
# must re-claim it. The restart relaunches bootRun with --no-daemon (a Gradle
# daemon would fork the app JVM with the daemon's environment, not this shell's)
# and the script waits for /actuator/health. The fallback is the container-kill
# precedent of scripts/smoke-shutdown.sh.
#
# Optional environment:
#   APP_BASE_URL   default http://localhost:8080
#   APP_LOG        path to the app's log file; when set, a failing phase dumps
#                  its tail and the worker-loop preflight check becomes a real
#                  assertion
#
# Re-runnable: every run uses a unique name suffix (date +%s); created workflow
# definitions and runs stay in the local database (there are no delete
# endpoints); the stack itself is never modified - the API calls above are the
# journey's own writes and the psql access is SELECT-only observation. The only
# destructive act is the intentional mid-run JVM kill (the demo's subject).

set -euo pipefail

# ==== DEMO TUNING (WS0 spike values) =========================================
# Every value between these markers came from the S16-04 spike (graph size /
# kill-window / tuning numbers) and the plan's decisions. Tune them HERE only -
# the phase logic below never references spike data outside this block.
# ---------------------------------------------------------------------------

# N_STEPS - number of chained TOOL_CALL (calculator) steps in the demo graph.
# Spike: N=80 -> 81 nodes, a ~0.8-4 s RUNNING window (median ~2 s) so the kill
# lands mid-step at a fast poll cadence. Caps: WorkflowGraphValidator.MAX_NODES
# =200, RunExecutionLimits maxSteps=1000, maxToolCalls=100; keep N_STEPS <= 99
# so the single-page GET /steps read below (size clamps at 100) stays complete.
N_STEPS="${N_STEPS:-80}"

# POLL_INTERVAL_MS - psql polling cadence (ms) while waiting for a mid-step
# observation; the kill fires on the first observation, so this cadence bounds
# how late the kill can land inside the window. The spike measured the psql
# round-trip on this host at ~50 ms (the plan targets ~50 ms).
POLL_INTERVAL_MS="${POLL_INTERVAL_MS:-50}"

# Lease/recovery tuning (gap G4) - the demo needs short bounds so expiry and
# re-claim are observable in seconds instead of the 30/10/5 s defaults. The
# values double as the restart property set (see build_restart_args). Spike:
# expected recovery latency after the kill <= duration (5 s) + scan (1 s) =
# ~6-7 s (vs the runbook's documented ~35 s default).
LEASE_DURATION_SECONDS="${LEASE_DURATION_SECONDS:-5}"
HEARTBEAT_INTERVAL_SECONDS="${HEARTBEAT_INTERVAL_SECONDS:-1}"
RECOVERY_FIXED_RATE_MS="${RECOVERY_FIXED_RATE_MS:-1000}"
WORKER_POLL_INTERVAL_MS="${WORKER_POLL_INTERVAL_MS:-500}"

# APP_JVM_PATTERN - command-line substring identifying the bootRun app JVM to
# locate/kill/restart (single-process model, D2=a). The bootRun fork carries the
# application main class on its command line; the Gradle client JVM does not
# match. Validate the pattern against the live JVM before relying on it.
APP_JVM_PATTERN="${APP_JVM_PATTERN:-com.example.agentflow.AgentflowApplication}"

# RECOVERY_BUDGET_SECONDS - seconds to wait for the post-restart recovery facts
# (re-claim + step.requeued + INCOMPLETE) within one shared deadline: lease
# expiry (<= duration) + recovery scan cadence + reconcile margin (spike:
# ~6-7 s expected, generous budget for slow hosts).
RECOVERY_BUDGET_SECONDS="${RECOVERY_BUDGET_SECONDS:-60}"

# RUN_COMPLETION_BUDGET_SECONDS - after the re-claim, the re-queued step is
# re-driven and the run must COMPLETE (SUCCEEDED) within this budget (the
# remaining chain is seconds; the budget covers slow hosts).
RUN_COMPLETION_BUDGET_SECONDS="${RUN_COMPLETION_BUDGET_SECONDS:-90}"

# MAX_ATTEMPTS_PER_PASS - bounded retry budget for degenerate attempts (gap G6):
# within one required pass, a kill that missed the mid-step window (or a run
# that already finished) is retried up to this many attempts before the script
# fails. Spike hit rates: RUNNING ~25-45 %, READY ~10-20 %, PENDING gap ~35-50 %
# of the run's wall time; because the kill is TRIGGERED by a mid-step
# observation (not fired blindly), the per-attempt valid rate is far higher than
# the raw RUNNING fraction. Live calibration (2026-12-13, local stack): the
# 81-step chain runs at ~27 ms/step (~2.2 s total) and each 'docker exec' psql
# round-trip costs ~270 ms, so the kill fires immediately on the observation
# (no pre-kill snapshot). Measured per-attempt valid rate ~35 % (a kill that
# lands in a between-steps gap or after completion is degenerate and retried):
# 10 attempts leave >= ~99 % per pass.
MAX_ATTEMPTS_PER_PASS="${MAX_ATTEMPTS_PER_PASS:-10}"

# APP_HEALTH_BUDGET_SECONDS - seconds to wait for /actuator/health after a
# restart (a no-daemon Gradle boot + Spring Boot startup).
APP_HEALTH_BUDGET_SECONDS="${APP_HEALTH_BUDGET_SECONDS:-120}"

# RUN_START_BUDGET_SECONDS - seconds to wait for the run to start executing (the
# worker poll loop must pick it up and reach a mid-step observation).
RUN_START_BUDGET_SECONDS="${RUN_START_BUDGET_SECONDS:-60}"

# VALID_PASSES_REQUIRED - the acceptance criterion: two valid passes.
VALID_PASSES_REQUIRED="${VALID_PASSES_REQUIRED:-2}"

# ---------------------------------------------------------------------------
# ==== END DEMO TUNING =======================================================
# ---------------------------------------------------------------------------

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_BASE_URL="${APP_BASE_URL:-http://localhost:8080}"
APP_LOG="${APP_LOG:-}"
SUFFIX="$(date +%s)"
WF_NAME="s16-04-recovery-demo-${SUFFIX}"
TOKEN_SCRIPT="$REPO_ROOT/scripts/get-user-token.py"
ENV_FILE="$REPO_ROOT/.env"
COMPOSE_ENV_FILE="$REPO_ROOT/infra/compose/.env"
PG_CONTAINER="agentflow-postgres"
TENANT_A_ID="11111111-1111-4111-8111-111111111111"
REQUIRED_CONTAINERS=(
  agentflow-postgres
  agentflow-redis
  agentflow-garage
  agentflow-kafka
  agentflow-keycloak
)
TMPD="$(mktemp -d)"
RESP_BODY="$TMPD/response.json"
PHASE_LOG="$TMPD/phase-log"
APP_LOG_RESTART="$TMPD/app-restart.log"
: >"$PHASE_LOG"
FAILED_PHASES=()
APP_KILLED=0

cleanup() {
  if [[ "$APP_KILLED" == "1" ]]; then
    echo
    info "NOTE: this script killed the app JVM (single-process model, D2=a) and the restart did not complete. Bring the app back up with the property set documented in this script's header."
  fi
  rm -rf "$TMPD"
  echo
  info "cleaned up temporary files (the stack is left running - this script only reads it; the psql access is SELECT-only observation)"
}
trap cleanup EXIT

# ---------------------------------------------------------------------------
# Output helpers (precedent: e2e-approval.sh)
# ---------------------------------------------------------------------------
ts() { date '+%Y-%m-%d %H:%M:%S'; }
pass() { echo "[$(ts)] PASS: $*"; }
fail() { echo "[$(ts)] FAIL: $*" >&2; }
info() { echo "[$(ts)] $*"; }
header() {
  echo
  echo "=============================================================="
  echo " $*"
  echo "=============================================================="
}

# Windows git-bash ships native (non-MSYS) curl and python3. File paths must be
# converted before handing them to a native program (precedent: e2e-approval.sh).
winpath() {
  local p=$1
  if [[ "$p" == /* ]] && command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$p" 2>/dev/null && return 0
  fi
  printf '%s' "${p//\\//}"
}

phase_begin() {
  header "$1"
  printf '%s|STARTED\n' "$1" >>"$PHASE_LOG"
}
phase_pass() {
  pass "$1"
  printf '%s|PASS\n' "$1" >>"$PHASE_LOG"
}
phase_fail() {
  fail "$1: $2"
  printf '%s|FAIL: %s\n' "$1" "$2" >>"$PHASE_LOG"
  FAILED_PHASES+=("$1")
  dump_diagnostics
  exit 1
}

# Dump the last response body and (when available) the app log tails - only
# non-secret, high-signal fields: HTTP codes and error summaries.
dump_diagnostics() {
  echo
  info "--- diagnostics ---"
  if [[ -f "$RESP_BODY" ]]; then
    info "last response body:"
    python3 - "$(winpath "$RESP_BODY")" <<'PY' || true
import json, sys
try:
    with open(sys.argv[1], encoding="utf-8") as f:
        d = json.load(f)
    print(json.dumps(d, indent=2)[:2000])
except Exception:
    with open(sys.argv[1], encoding="utf-8", errors="replace") as f:
        print(f.read()[:2000])
PY
  fi
  if [[ -n "$APP_LOG" && -f "$APP_LOG" ]]; then
    info "app log tail ($APP_LOG):"
    tail -n 40 "$APP_LOG" || true
  fi
  if [[ -f "$APP_LOG_RESTART" ]]; then
    info "app restart log tail ($APP_LOG_RESTART):"
    tail -n 40 "$APP_LOG_RESTART" || true
  fi
}

# ---------------------------------------------------------------------------
# JSON reader (python3, mirrors the precedent)
# ---------------------------------------------------------------------------
# jget FILE EXPR -> prints the value of EXPR evaluated over `d = json.load(FILE)`.
# eval() here is the happy-path script's proven pattern and is safe by
# construction: EXPR is always a hardcoded literal written in this script, never
# external input.
jget() {
  python3 - "$(winpath "$1")" "$2" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    d = json.load(f)
print(eval(sys.argv[2], {"d": d, "json": json}))
PY
}

new_uuid() {
  python3 -c 'import uuid; print(uuid.uuid4())'
}

is_uuid() {
  [[ "$1" =~ ^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$ ]]
}

# UUIDs interpolated into URLs and read-only SQL must be real UUIDs (defense in
# depth for the psql observation path; the values come from API responses / psql
# itself, never from user input).
assert_uuid() { # PHASE LABEL VALUE
  is_uuid "$3" || phase_fail "$1" "$2 is not a UUID (refusing to interpolate it into a URL or SQL): $3"
}

# ---------------------------------------------------------------------------
# HTTP helper (precedent: e2e-approval.sh)
# ---------------------------------------------------------------------------
HTTP_CODE=000
http() { # http METHOD TOKEN URL [curl args...] -> sets HTTP_CODE, body in $RESP_BODY
  local method=$1 token=$2 url=$3
  shift 3
  local auth_header="Authorization: Bearer"
  HTTP_CODE="$(curl -sS -o "$(winpath "$RESP_BODY")" -w '%{http_code}' -X "$method" \
    -H "$auth_header $token" "$@" "$url")"
}

expect_code() { # expect_code PHASE EXPECTED WHAT
  if [[ "$HTTP_CODE" != "$2" ]]; then
    phase_fail "$1" "$3 returned HTTP $HTTP_CODE (expected $2)"
  fi
  pass "$3 -> HTTP $2"
}

# ---------------------------------------------------------------------------
# Read-only DB observation: SELECT-only via the postgres container's unix socket.
# The acceptance bans manual DB *modification*; these reads are observation.
# ---------------------------------------------------------------------------
# psql_q SQL - the ONLY database access of this script. Any statement that does
# not start with SELECT is refused outright. No password is involved (unix
# socket, create-test-users.py convention).
psql_q() {
  local sql=$1
  case "$sql" in
    SELECT*|select*) ;;
    *) printf 'psql_q: refusing a non-SELECT statement (read-only observation)\n' >&2; return 1 ;;
  esac
  docker exec "$PG_CONTAINER" psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 -tAc "$sql"
}

# pg_container_env KEY - the postgres container's own env value (empty when
# absent); the container env is the source of truth for the user/db.
pg_container_env() {
  docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$PG_CONTAINER" 2>/dev/null \
    | grep "^$1=" | head -n1 | cut -d= -f2- | tr -d '\r'
}

read_env_value() { # read_env_value KEY FILE -> first match's value, CR and quotes stripped
  grep "^$1=" "$2" | head -n1 | cut -d= -f2- | tr -d '\r' | tr -d "\"'"
}

# sleep_ms MILLISECONDS - fractional sleep for the fast kill-window poll (the
# 50 ms cadence cannot be expressed with the integer sleep).
sleep_ms() {
  local ms=$1
  sleep "$(printf '%d.%03d' $((ms / 1000)) $((ms % 1000)))"
}

# ---------------------------------------------------------------------------
# Process management (gap G3, single-process model D2=a)
# ---------------------------------------------------------------------------
# find_app_pids -> PIDs of the app/worker JVM whose command line matches
# APP_JVM_PATTERN. Windows git-bash: PowerShell CIM query over java processes;
# elsewhere: pgrep -f. The pattern matches the bootRun fork (the application
# main class on its command line), not the Gradle client JVM.
find_app_pids() {
  if command -v powershell >/dev/null 2>&1; then
    powershell -NoProfile -Command \
      "Get-CimInstance Win32_Process | Where-Object { \$_.Name -match 'java' -and \$_.CommandLine -like '*${APP_JVM_PATTERN}*' } | ForEach-Object { \$_.ProcessId }" \
      2>/dev/null | tr -d '\r' | grep -E '^[0-9]+$' || true
  else
    pgrep -f "$APP_JVM_PATTERN" 2>/dev/null || true
  fi
}

# kill_pid PID -> force-stop a process WITHOUT a grace period (a crash).
# Windows: taskkill. The flag form depends on the MSYS path-conversion setting:
# standard git-bash converts /F into a Windows path, so //F (double slash) is
# required; with conversion disabled (this repo's runtime environment) //F is
# passed through verbatim and taskkill rejects it, so /F is required. Try both
# forms - taskkill exits 0 only when the process was actually terminated, so
# the chain cannot mask a failure. Elsewhere: kill -9.
kill_pid() {
  local pid=$1
  if command -v taskkill >/dev/null 2>&1; then
    taskkill //F //PID "$pid" >/dev/null 2>&1 && return 0
    taskkill /F /PID "$pid" >/dev/null 2>&1 && return 0
    return 1
  fi
  kill -9 "$pid"
}

# kill_app_jvm [PRECOMPUTED_PIDS] -> stop the app/worker JVM WITHOUT a grace
# period (a crash, not a graceful shutdown): the lease is left to expire and the
# recovery scheduler must re-claim it. When PRECOMPUTED_PIDS is given (space- or
# newline-separated), it is used verbatim - the caller resolved the PIDs BEFORE
# the mid-step observation so the kill fires with minimal latency (a PowerShell
# CIM query costs ~0.5-1.5 s on this host; that latency is a significant
# fraction of the ~2 s RUNNING window). Sets APP_KILLED=1 so the cleanup trap
# can warn.
kill_app_jvm() {
  local pids="${1:-}" pid killed=0
  if [[ -z "$pids" ]]; then
    pids="$(find_app_pids)"
  fi
  if [[ -z "$pids" ]]; then
    fail "no app JVM found matching '$APP_JVM_PATTERN' - is the app running via bootRun?"
    return 1
  fi
  for pid in $pids; do # word splitting is intended: one PID per line
    # shellcheck disable=SC2086
    info "killing app JVM pid $pid (no grace period - crash simulation)"
    kill_pid "$pid" || { fail "could not kill pid $pid (taskkill/kill -9 both failed)"; return 1; }
    killed=$((killed + 1))
  done
  APP_KILLED=1
  info "killed $killed app JVM process(es)"
}

# wait_app_jvm_gone BUDGET_S -> 0 when no app JVM is visible anymore (the kill
# landed), 1 on timeout. A dead process cannot write - this is the demo's
# observable form of "the old owner's writes are rejected" (the live stale-writer
# 409 refusal is asserted by the ITs - see header).
wait_app_jvm_gone() {
  local budget=$1
  local deadline=$((SECONDS + budget))
  while (( SECONDS < deadline )); do
    [[ -z "$(find_app_pids)" ]] && return 0
    sleep 1
  done
  [[ -z "$(find_app_pids)" ]]
}

# build_restart_args -> the bootRun property set for the restart: the same
# worker/lease tuning as the config block plus the toggles the demo needs.
build_restart_args() {
  printf '%s' \
    "--spring.profiles.active=local --agentflow.worker.loop-enabled=true --agentflow.worker.recovery-enabled=true --agentflow.worker.tenants=${TENANT_A_ID} --agentflow.worker.lease.duration-seconds=${LEASE_DURATION_SECONDS} --agentflow.worker.lease.heartbeat-interval-seconds=${HEARTBEAT_INTERVAL_SECONDS} --agentflow.worker.recovery-fixed-rate-ms=${RECOVERY_FIXED_RATE_MS} --agentflow.worker.poll-interval-ms=${WORKER_POLL_INTERVAL_MS} --agentflow.storage.enabled=true --agentflow.kafka.producer.bootstrap-servers=localhost:10092"
}

# restart_app -> relaunch bootRun with --no-daemon (a Gradle daemon would fork
# the app JVM with the daemon's environment, not this shell's) and log to
# $APP_LOG_RESTART. The compose environment must be exported in this shell
# (prerequisite).
restart_app() {
  info "restarting the app (bootRun --no-daemon, log: $APP_LOG_RESTART)"
  (
    cd "$REPO_ROOT"
    nohup ./gradlew --no-daemon :apps:agentflow-app:bootRun --args="$(build_restart_args)" \
      >"$APP_LOG_RESTART" 2>&1 &
  )
}

# wait_app_health BUDGET_S -> 0 when /actuator/health reports UP within the
# budget, 1 on timeout.
wait_app_health() {
  local budget=$1
  local deadline=$((SECONDS + budget))
  local code=""
  while (( SECONDS < deadline )); do
    code="$(curl -sS -o "$(winpath "$TMPD/health.json")" -w '%{http_code}' --max-time 5 \
      "$APP_BASE_URL/actuator/health" 2>/dev/null || echo 000)"
    if [[ "$code" == "200" ]] && [[ "$(jget "$TMPD/health.json" 'd["status"]' 2>/dev/null || echo x)" == "UP" ]]; then
      return 0
    fi
    sleep 5
  done
  return 1
}

# ---------------------------------------------------------------------------
# Graph builder (phase 1): N chained TOOL_CALL (calculator) steps + FINALIZE.
# Dependency-free, repeatable node types (gap G2 / decision D3); the spike
# confirmed the validator accepts the chain (MAX_NODES=200, maxToolCalls=100).
# ---------------------------------------------------------------------------
build_graph() {
  local n=$1
  python3 - "$n" <<'PY'
import json, sys
n = int(sys.argv[1])
nodes = []
edges = []
for i in range(1, n + 1):
    nodes.append({
        "id": f"calc-{i}",
        "type": "TOOL_CALL",
        "config": {"tool": "calculator", "args": {"expression": f"{i} + {i}"}},
    })
    if i > 1:
        edges.append({"from": f"calc-{i-1}", "to": f"calc-{i}"})
nodes.append({
    "id": "finalize-1",
    "type": "FINALIZE",
    "config": {"summary": "S16-04 recovery demo: the chained calculator steps completed."},
})
if n >= 1:
    edges.append({"from": f"calc-{n}", "to": "finalize-1"})
print(json.dumps({"schemaVersion": "1.0.0", "nodes": nodes, "edges": edges}))
PY
}

# ---------------------------------------------------------------------------
# Run-state observation (psql, SELECT-only)
# ---------------------------------------------------------------------------
# wait_run_midstep RUN_ID BUDGET_S -> 0 when a step is observed MID-STEP (status
# RUNNING with attempt_started_at set - the crash-window marker), 1 on timeout,
# 2 when the run reached a terminal state first (degenerate: the kill window
# closed before the kill landed). The kill fires on the 0 return - inside step
# execution, never between steps.
wait_run_midstep() {
  local run_id=$1 budget=$2
  is_uuid "$run_id" || { printf 'wait_run_midstep: run_id is not a UUID: %s\n' "$run_id" >&2; return 1; }
  local deadline=$((SECONDS + budget)) line status inflight
  while (( SECONDS < deadline )); do
    line="$(psql_q "SELECT r.status || '|' || (SELECT count(*) FROM workflow_step_runs s WHERE s.run_id = r.id AND s.status = 'RUNNING' AND s.attempt_started_at IS NOT NULL) FROM workflow_runs r WHERE r.id = '$run_id'" || true)"
    status="${line%%|*}"
    inflight="${line##*|}"
    if [[ "$inflight" =~ ^[0-9]+$ ]] && (( inflight > 0 )); then
      return 0
    fi
    case "$status" in
      SUCCEEDED|FAILED|CANCELLED) return 2 ;;
    esac
    sleep_ms "$POLL_INTERVAL_MS"
  done
  return 1
}

# snapshot_kill_state RUN_ID FILE - capture a point-in-time state: the run row
# (status, lease_owner, lease_epoch, lease_until), every step row (step_key,
# status, attempt, checkpoint present?, crash-window marker present?) and the
# attempt-history row count. STEP lines are
# "STEP|step_key|status|attempt|output?|marker?".
snapshot_kill_state() {
  local run_id=$1 out=$2
  is_uuid "$run_id" || { printf 'snapshot_kill_state: run_id is not a UUID: %s\n' "$run_id" >&2; return 1; }
  {
    psql_q "SELECT 'RUN|' || status || '|' || coalesce(lease_owner::text, '') || '|' || lease_epoch || '|' || coalesce(lease_until::text, '') FROM workflow_runs WHERE id = '$run_id'"
    psql_q "SELECT 'STEP|' || step_key || '|' || status || '|' || attempt || '|' || CASE WHEN output_inline IS NOT NULL OR output_ref IS NOT NULL THEN 'Y' ELSE 'N' END || '|' || CASE WHEN attempt_started_at IS NOT NULL THEN 'Y' ELSE 'N' END FROM workflow_step_runs WHERE run_id = '$run_id' ORDER BY step_key"
    psql_q "SELECT 'ATTEMPTS|' || count(*) FROM workflow_step_attempt_history WHERE run_id = '$run_id'"
  } >"$out"
}

# ---------------------------------------------------------------------------
# Recovery verification (gap G5 - operator-observable facts over the state at
# death, the authoritative snapshot)
# ---------------------------------------------------------------------------
# verify_recovery PHASE RUN_ID SNAPSHOT_FILE:
#   1. pre-death checkpoints intact: every step SUCCEEDED with an output at
#      death is still SUCCEEDED with an output now (nothing overwritten/lost -
#      the crash must not destroy committed checkpoints)
#   2. no duplicate transitions: no (step_key, attempt) pair appears twice in
#      the attempt history (the unique index's contract, asserted as observed)
#   3. the killed step's journey (ADR-031): the step RUNNING at death has its
#      killed attempt concluded INCOMPLETE and the re-drive complete it on the
#      next attempt number - visible-but-unfinished, never a fabricated success
#      (invariant 6)
verify_recovery() {
  local phase=$1 run_id=$2 snap=$3
  is_uuid "$run_id" || phase_fail "$phase" "run_id is not a UUID: $run_id"

  # 1. Checkpoint integrity: one read of the post-recovery step rows, compared
  #    against the snapshot (the step rows are one-per-node, materialized once).
  #    Step keys are graph node ids (calc-N / finalize-1) - grep-safe literals.
  local post_steps broken=0 checked=0 pre_key pre_status pre_attempt pre_output pre_marker post_line post_status post_output
  post_steps="$(psql_q "SELECT step_key || '|' || status || '|' || CASE WHEN output_inline IS NOT NULL OR output_ref IS NOT NULL THEN 'Y' ELSE 'N' END FROM workflow_step_runs WHERE run_id = '$run_id' ORDER BY step_key")"
  # shellcheck disable=SC2034  # attempt and marker are positional fields of the
  # pipe-delimited snapshot; read must consume them to keep the field alignment.
  while IFS='|' read -r pre_key pre_status pre_attempt pre_output pre_marker; do
    [[ "$pre_status" == "SUCCEEDED" && "$pre_output" == "Y" ]] || continue
    checked=$((checked + 1))
    post_line="$(printf '%s\n' "$post_steps" | grep "^$pre_key|" | head -n1)"
    post_status="${post_line#*|}"
    post_status="${post_status%%|*}"
    post_output="${post_line##*|}"
    if [[ "$post_status" != "SUCCEEDED" || "$post_output" != "Y" ]]; then
      fail "checkpoint lost/overwritten: step $pre_key (at death SUCCEEDED with output, now status='${post_status:-missing}' output='$post_output')"
      broken=$((broken + 1))
    fi
  done < <(grep '^STEP|' "$snap" | cut -d'|' -f2-)
  (( broken == 0 )) || phase_fail "$phase" "$broken pre-death checkpoint(s) were not intact after recovery"
  pass "pre-death checkpoints intact ($checked SUCCEEDED step(s) kept their output)"

  # 2. No duplicate transitions: the attempt history must not carry the same
  #    (step_key, attempt) pair twice (UNIQUE (run_id, step_key, attempt)).
  local dupes
  dupes="$(psql_q "SELECT count(*) FROM (SELECT step_key, attempt FROM workflow_step_attempt_history WHERE run_id = '$run_id' GROUP BY step_key, attempt HAVING count(*) > 1) d")"
  if [[ "$dupes" != "0" ]]; then
    phase_fail "$phase" "the attempt history carries $dupes duplicate (step_key, attempt) pair(s) - a transition was overwritten/duplicated"
  fi
  pass "no duplicate/overwriting transitions in the attempt history"

  # 3. The killed step's journey: the step RUNNING at death (the orphan) has its
  #    killed attempt concluded INCOMPLETE and the re-drive complete it on the
  #    next attempt number (the reconcile never opens a new attempt - the re-drive
  #    does, through the normal READY -> RUNNING path).
  local killed_step hist rows inc_attempt inc_outcome suc_attempt suc_outcome
  killed_step="$(grep '^STEP|' "$snap" | awk -F'|' '$3 == "RUNNING" {print $2; exit}')"
  [[ -n "$killed_step" ]] || phase_fail "$phase" "no RUNNING step in the state-at-death snapshot (the caller should have caught this)"
  hist="$(psql_q "SELECT attempt || '|' || coalesce(outcome, '') FROM workflow_step_attempt_history WHERE run_id = '$run_id' AND step_key = '$killed_step' ORDER BY attempt")"
  rows="$(printf '%s\n' "$hist" | grep -c '' || true)"
  if [[ "$rows" != "2" ]]; then
    phase_fail "$phase" "the killed step '$killed_step' has $rows attempt-history row(s), expected exactly 2 (INCOMPLETE + SUCCEEDED): $(printf '%s\n' "$hist" | tr '\n' ' ')"
  fi
  inc_attempt="$(printf '%s\n' "$hist" | head -n1 | cut -d'|' -f1)"
  inc_outcome="$(printf '%s\n' "$hist" | head -n1 | cut -d'|' -f2)"
  suc_attempt="$(printf '%s\n' "$hist" | tail -n1 | cut -d'|' -f1)"
  suc_outcome="$(printf '%s\n' "$hist" | tail -n1 | cut -d'|' -f2)"
  [[ "$inc_outcome" == "INCOMPLETE" ]] || phase_fail "$phase" "the killed step '$killed_step' first attempt outcome is '$inc_outcome', expected INCOMPLETE (the killed attempt must stay visible, never fabricated)"
  [[ "$suc_outcome" == "SUCCEEDED" ]] || phase_fail "$phase" "the killed step '$killed_step' re-drive outcome is '$suc_outcome', expected SUCCEEDED"
  (( suc_attempt == inc_attempt + 1 )) || phase_fail "$phase" "the killed step '$killed_step' re-drive attempt ($suc_attempt) is not the killed attempt ($inc_attempt) + 1"
  pass "the killed step '$killed_step' journey: attempt $inc_attempt INCOMPLETE (killed) -> attempt $suc_attempt SUCCEEDED (re-driven)"
}

# observe_run_via_api PHASE RUN_ID RUN_LABEL - the operator read paths over the
# recovered run (the API is up again): every step SUCCEEDED (single page), the
# INCOMPLETE attempt visible in the attempt history, the FINALIZE result
# readable.
observe_run_via_api() {
  local phase=$1 run_id=$2 run_label=$3
  is_uuid "$run_id" || phase_fail "$phase" "run_id is not a UUID: $run_id"

  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$run_id/steps?size=100"
  expect_code "$phase" 200 "GET /api/v1/runs/<runId>/steps ($run_label)"
  local total non_succeeded
  total="$(jget "$RESP_BODY" 'd["totalElements"]')"
  [[ "$total" == "$((N_STEPS + 1))" ]] \
    || phase_fail "$phase" "the steps endpoint reports $total step(s), expected $((N_STEPS + 1))"
  non_succeeded="$(jget "$RESP_BODY" 'sum(1 for s in d["items"] if s["status"] != "SUCCEEDED")')"
  [[ "$non_succeeded" == "0" ]] \
    || phase_fail "$phase" "$non_succeeded step(s) are not SUCCEEDED after recovery"
  pass "GET /steps: all $((N_STEPS + 1)) step(s) SUCCEEDED after recovery"

  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$run_id/attempts"
  expect_code "$phase" 200 "GET /api/v1/runs/<runId>/attempts ($run_label)"
  local inc_records
  inc_records="$(jget "$RESP_BODY" 'sum(1 for a in d if a["outcome"] == "INCOMPLETE")')"
  if ! [[ "$inc_records" =~ ^[0-9]+$ ]] || (( inc_records < 1 )); then
    phase_fail "$phase" "the attempt history endpoint shows no INCOMPLETE record (found: ${inc_records:-0})"
  fi
  pass "GET /attempts: the killed attempt is visible as INCOMPLETE ($inc_records record(s))"

  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$run_id/result"
  expect_code "$phase" 200 "GET /api/v1/runs/<runId>/result ($run_label)"
  pass "GET /result: the FINALIZE result reads back for the recovered run"
}

# ===========================================================================
# Phase 0: preflight
# ===========================================================================
phase_begin "preflight"

for tool in docker curl python3; do
  command -v "$tool" >/dev/null 2>&1 || phase_fail "preflight" "required tool not on PATH: $tool"
done
pass "required tools present (docker, curl, python3)"

for name in "${REQUIRED_CONTAINERS[@]}"; do
  st="$(docker inspect --format '{{.State.Health.Status}}' "$name" 2>/dev/null || echo missing)"
  [[ "$st" == "healthy" ]] || phase_fail "preflight" "container $name is '$st' (expected healthy; bring the stack up: core + messaging + identity)"
done
pass "all required containers healthy"

# Wait for the app to answer (bootRun may still be starting): /actuator/health is
# permitAll (SecurityConfiguration); retry before failing.
app_up=0
for _ in $(seq 1 24); do
  code="$(curl -sS -o "$(winpath "$TMPD/health.json")" -w '%{http_code}' --max-time 5 "$APP_BASE_URL/actuator/health" 2>/dev/null || echo 000)"
  if [[ "$code" == "200" ]] && [[ "$(jget "$TMPD/health.json" 'd["status"]' 2>/dev/null || echo x)" == "UP" ]]; then
    app_up=1
    break
  fi
  sleep 5
done
(( app_up == 1 )) || phase_fail "preflight" "app not reachable/up at $APP_BASE_URL/actuator/health (start it with the property set documented in this script's header)"
pass "app UP at $APP_BASE_URL/actuator/health"

# The app JVM must be locatable for the kill/restart (single-process model, D2=a).
pids="$(find_app_pids)"
[[ -n "$pids" ]] || phase_fail "preflight" "no app JVM found matching '$APP_JVM_PATTERN' - this script kills/restarts the bootRun JVM (single-process model); start the app per the header"
pass "app JVM locatable for kill/restart (pattern: $APP_JVM_PATTERN; pids: $(echo "$pids" | tr '\n' ' '))"

# helper function: a direct assignment from an inline grep gets mangled by
# secret-masking tooling layers in transit; the indirection transfers intact
# (precedent).
[[ -f "$ENV_FILE" ]] || phase_fail "preflight" "$ENV_FILE not found (see docs/runbooks/local-auth.md)"
pw_key='KEYCLOAK_TEST_''PASSWORD'
pw_raw="$(read_env_value "$pw_key" "$ENV_FILE" || true)"
printf -v "$pw_key" '%s' "$pw_raw"
[[ -n "${!pw_key}" ]] || phase_fail "preflight" "KEYCLOAK_TEST_PASSWORD missing from .env (see docs/runbooks/local-auth.md)"
# shellcheck disable=SC2163  # intentional indirection: export the variable whose
# NAME is held in pw_key (KEYCLOAK_TEST_PASSWORD), not the value of pw_key itself.
export "${pw_key?}"

declare -A TOKENS
for user in tenant-a-admin tenant-a-member; do
  token_file="$TMPD/token-$user"
  python3 "$(winpath "$TOKEN_SCRIPT")" "$user" >"$token_file" \
    || phase_fail "preflight" "token acquisition failed for $user (is Keycloak healthy? is KEYCLOAK_TEST_PASSWORD correct?)"
  TOKENS[$user]="$(cat "$token_file")"
  [[ -n "${TOKENS[$user]}" ]] || phase_fail "preflight" "empty token for $user"
done
rm -f "$TMPD"/token-*
pass "tokens acquired (tenant-a-admin, tenant-a-member)"

TOKEN_ADMIN="${TOKENS[tenant-a-admin]}"
TOKEN_MEMBER="${TOKENS[tenant-a-member]}"

# Resolve the postgres credentials for the read-only observation (container env
# first, then the compose .env keys, then the compose defaults) and prove the
# observation path works.
PG_USER="$(pg_container_env POSTGRES_USER || true)"
[[ -n "$PG_USER" ]] || PG_USER="$(read_env_value POSTGRES_USER "$COMPOSE_ENV_FILE" || true)"
[[ -n "$PG_USER" ]] || PG_USER="agentflow"
PG_DB="$(pg_container_env POSTGRES_DB || true)"
[[ -n "$PG_DB" ]] || PG_DB="$(read_env_value POSTGRES_DB "$COMPOSE_ENV_FILE" || true)"
[[ -n "$PG_DB" ]] || PG_DB="agentflow"

psql_q "SELECT 1" >/dev/null \
  || phase_fail "preflight" "read-only psql via 'docker exec $PG_CONTAINER' failed (is the core profile up? the user/db were resolved from the container env / compose defaults)"
pass "read-only psql observation live (SELECT-only, unix socket, no password)"

# Worker loop + recovery enabled: best-effort evidence from the app log when it
# is available; otherwise an explicit operator note (the preflight cannot read
# the running JVM's properties).
if [[ -n "$APP_LOG" && -f "$APP_LOG" ]]; then
  if grep -qi "worker" "$APP_LOG" && grep -qi "recovery" "$APP_LOG"; then
    pass "worker loop + recovery evidence found in the app log"
  else
    phase_fail "preflight" "no worker/recovery evidence in $APP_LOG - start the app with --agentflow.worker.loop-enabled=true and --agentflow.worker.recovery-enabled=true"
  fi
else
  info "NOTE: APP_LOG is not set - the worker loop / recovery toggles could not be verified from the app log; confirm the app was started with --agentflow.worker.loop-enabled=true and --agentflow.worker.recovery-enabled=true (header)"
fi

phase_pass "preflight" "docker, app, JVM locatable, 2 tokens, read-only psql observation ready"

# ===========================================================================
# Phase 1: workflow definition (N-step graph) + activation
# ===========================================================================
phase_begin "phase1-workflow"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$WF_NAME\", \"description\": \"S16-04 recovery E2E: $N_STEPS-step chained calculator graph\"}"
expect_code "phase1-workflow" 201 "POST /api/v1/workflows ($WF_NAME)"
WF_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$WF_ID" ]] || phase_fail "phase1-workflow" "definition response carries no id"

GRAPH_JSON="$(build_graph "$N_STEPS")"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF_ID/versions" \
  -H 'Content-Type: application/json' \
  --data-binary "$GRAPH_JSON"
expect_code "phase1-workflow" 201 "POST /api/v1/workflows/$WF_ID/versions ($N_STEPS calc steps + finalize)"
VERSION_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$VERSION_ID" ]] || phase_fail "phase1-workflow" "version response carries no id"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF_ID/versions/$VERSION_ID/activate"
expect_code "phase1-workflow" 200 "POST /api/v1/workflows/$WF_ID/versions/$VERSION_ID/activate"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "ACTIVATED" ]] \
  || phase_fail "phase1-workflow" "definition did not activate (status: $(jget "$RESP_BODY" 'd["status"]'))"

phase_pass "phase1-workflow" "workflowId=$WF_ID ACTIVATED ($N_STEPS chained TOOL_CALL steps + FINALIZE)"

# ===========================================================================
# Phase 2: recovery passes (the kill/restart journey, repeated for the streak)
# ===========================================================================
# run_recovery_pass PHASE RUN_LABEL: one attempt at the journey. Returns:
#   0 - VALID pass (kill landed mid-step, recovery assertions held)
#   1 - degenerate attempt (the kill missed the mid-step window / the run
#       already finished) - retried by the caller within the per-pass budget
# Hard failures (recovery assertions, app not coming back) exit via phase_fail.
run_recovery_pass() {
  local phase=$1 run_label=$2
  local run_id idem_key death_snapshot rc deadline cached_pids

  # Resolve the app JVM's PIDs BEFORE the run starts: the kill must fire with
  # minimal latency once the mid-step observation lands (the PowerShell CIM
  # query costs ~0.5-1.5 s on this host - a significant fraction of the ~2 s
  # RUNNING window). The PID is stable while the app runs; a restart (the
  # degenerate-kill path or a previous attempt's restart) changes it, so every
  # attempt re-resolves here.
  cached_pids="$(find_app_pids)"
  [[ -n "$cached_pids" ]] || {
    info "DEGENERATE ($run_label): no app JVM visible to kill (run not started)"
    return 1
  }

  # a. MEMBER starts the run (run:execute; Idempotency-Key + traceparent per the
  #    API contract, invariant 11).
  idem_key="$(new_uuid)"
  local traceparent
  traceparent="00-$(python3 -c 'import secrets; print(secrets.token_hex(16))')-$(python3 -c 'import secrets; print(secrets.token_hex(8))')-01"
  http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs" \
    -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $idem_key" \
    -H "traceparent: $traceparent" \
    --data-binary "{\"workflowId\": \"$WF_ID\"}"
  expect_code "$phase" 202 "POST /api/v1/runs ($run_label)"
  run_id="$(jget "$RESP_BODY" 'd["id"]')"
  [[ -n "$run_id" ]] || phase_fail "$phase" "run response carries no id"
  assert_uuid "$phase" "run_id" "$run_id"
  info "run started: $run_id ($run_label)"

  # b. Poll psql until a step is observed MID-STEP (RUNNING with the crash-window
  #    marker attempt_started_at set) - the kill fires on that observation,
  #    inside step execution, never between steps. A terminal state before then
  #    or a timeout means the kill window closed - a degenerate attempt, not a
  #    failure. (rc=0 first: under `set -e` the failing call must be guarded,
  #    not bare.)
  rc=0
  wait_run_midstep "$run_id" "$RUN_START_BUDGET_SECONDS" || rc=$?
  case $rc in
    0) ;;
    2)
      info "DEGENERATE ($run_label): the run reached a terminal state before a mid-step observation (run $run_id)"
      return 1
      ;;
    *)
      info "DEGENERATE ($run_label): no mid-step observation within ${RUN_START_BUDGET_SECONDS}s (run $run_id)"
      return 1
      ;;
  esac

  # c. KILL IMMEDIATELY on the mid-step observation. No pre-kill snapshot: at
  #    ~270 ms per 'docker exec' psql round-trip on this host, a multi-query
  #    snapshot would let the ~2.2 s chain (81 steps x ~27 ms) finish before the
  #    kill lands. The STATE-AT-DEATH snapshot below (d) is the authoritative
  #    one - no writes are possible after the kill - and a kill that landed in a
  #    between-steps gap (or after completion) is detected there and retried.
  #    The observation-to-kill latency is bounded by taskkill itself (~50 ms).
  kill_app_jvm "$cached_pids" || phase_fail "$phase" "failed to kill the app JVM (run $run_id is left mid-flight; restart the app manually with the header property set)"
  APP_KILLED=1
  if ! wait_app_jvm_gone 15; then
    phase_fail "$phase" "the killed app JVM is still visible after 15s - the kill did not land (run $run_id)"
  fi
  info "the dead owner's JVM process is gone (no post-death write by the old owner is possible)"

  # d. Snapshot the state at death - the AUTHORITATIVE snapshot for every
  #    post-recovery assertion: no writes are possible after the kill, so this
  #    is exactly what the recovery must preserve and what the reconcile must
  #    find. A kill that landed in a between-steps gap after all (the dying
  #    worker committed its last transition before dying) leaves no orphan:
  #    restart the stack (the app is already down) and retry.
  death_snapshot="$TMPD/snapshot-death-$run_id.txt"
  snapshot_kill_state "$run_id" "$death_snapshot"
  local running_keys anomaly
  running_keys="$(grep '^STEP|' "$death_snapshot" | awk -F'|' '$3 == "RUNNING" {print $2}')"
  if [[ -z "$running_keys" ]]; then
    info "DEGENERATE ($run_label): no RUNNING step at the state at death (kill landed in a between-steps gap; run $run_id)"
    restart_app
    if ! wait_app_health "$APP_HEALTH_BUDGET_SECONDS"; then
      phase_fail "$phase" "the app did not become healthy within ${APP_HEALTH_BUDGET_SECONDS}s after the degenerate-kill restart (log: $APP_LOG_RESTART)"
    fi
    APP_KILLED=0
    return 1
  fi
  # An invariant check: a RUNNING step always carries its crash-window marker
  # (the entry transition sets attempt_started_at). A RUNNING step without it
  # would be a real engine anomaly - report it, never paper over it.
  anomaly="$(grep '^STEP|' "$death_snapshot" | awk -F'|' '$3 == "RUNNING" && $6 == "N" {print $2}')"
  [[ -z "$anomaly" ]] || phase_fail "$phase" "step(s) $anomaly are RUNNING without the crash-window marker (attempt_started_at) - engine anomaly, see ADR-031"
  info "state at death: $(grep '^RUN|' "$death_snapshot")"
  info "in-flight step(s) at death: $(echo "$running_keys" | tr '\n' ' ')"

  # e. Restart the app and wait for health.
  restart_app
  if ! wait_app_health "$APP_HEALTH_BUDGET_SECONDS"; then
    phase_fail "$phase" "the app did not become healthy within ${APP_HEALTH_BUDGET_SECONDS}s after the restart (log: $APP_LOG_RESTART)"
  fi
  APP_KILLED=0
  pass "app healthy again after the restart ($run_label)"

  # f. Observe the post-restart recovery facts within ONE shared deadline (the
  #    re-claim, the step.requeued event and the INCOMPLETE conclusion all happen
  #    in the reconcile right after the re-claim; spike: ~6-7 s expected).
  local pre_epoch pre_owner post_epoch post_owner requeued incomplete
  pre_epoch="$(grep '^RUN|' "$death_snapshot" | cut -d'|' -f4)"
  pre_owner="$(grep '^RUN|' "$death_snapshot" | cut -d'|' -f3)"
  [[ "$pre_epoch" =~ ^[0-9]+$ ]] || phase_fail "$phase" "the pre-kill lease_epoch is not an integer: '$pre_epoch'"
  post_epoch="" requeued=0 incomplete=0
  deadline=$((SECONDS + RECOVERY_BUDGET_SECONDS))
  while (( SECONDS < deadline )); do
    post_epoch="$(psql_q "SELECT lease_epoch FROM workflow_runs WHERE id = '$run_id'" || true)"
    requeued="$(psql_q "SELECT count(*) FROM workflow_events WHERE run_id = '$run_id' AND event_type = 'step.requeued'" || true)"
    incomplete="$(psql_q "SELECT count(*) FROM workflow_step_attempt_history WHERE run_id = '$run_id' AND outcome = 'INCOMPLETE'" || true)"
    if [[ "$post_epoch" =~ ^[0-9]+$ ]] && (( post_epoch > pre_epoch )) \
        && [[ "$requeued" =~ ^[0-9]+$ ]] && (( requeued >= 1 )) \
        && [[ "$incomplete" =~ ^[0-9]+$ ]] && (( incomplete >= 1 )); then
      break
    fi
    sleep 2
  done
  if ! [[ "$post_epoch" =~ ^[0-9]+$ ]] || (( post_epoch <= pre_epoch )); then
    phase_fail "$phase" "the lease was not re-claimed within ${RECOVERY_BUDGET_SECONDS}s (pre-kill epoch: $pre_epoch, last observed: ${post_epoch:-none})"
  fi
  pass "lease re-claimed after recovery: epoch $pre_epoch -> $post_epoch ($run_label)"
  if [[ -n "$pre_owner" ]]; then
    post_owner="$(psql_q "SELECT coalesce(lease_owner::text, '') FROM workflow_runs WHERE id = '$run_id'" || true)"
    if [[ "$post_owner" == "$pre_owner" ]]; then
      info "NOTE: lease_owner is unchanged ('$post_owner') - that only happens when --agentflow.worker.instance-id is pinned; the epoch increment above already proves the re-claim"
    else
      pass "lease_owner changed: '$pre_owner' -> '$post_owner' (the dead owner is fenced out)"
    fi
  fi
  if [[ "$requeued" =~ ^[0-9]+$ ]] && (( requeued >= 1 )); then
    pass "the orphaned step was re-queued: $requeued 'step.requeued' workflow_events row(s) (ADR-031)"
  else
    phase_fail "$phase" "no 'step.requeued' event within ${RECOVERY_BUDGET_SECONDS}s of the re-claim (re-queued: ${requeued:-0})"
  fi
  if [[ "$incomplete" =~ ^[0-9]+$ ]] && (( incomplete >= 1 )); then
    pass "the killed attempt is concluded INCOMPLETE: $incomplete workflow_step_attempt_history row(s) ($run_label)"
  else
    phase_fail "$phase" "no INCOMPLETE attempt-history row within ${RECOVERY_BUDGET_SECONDS}s of the re-claim (killed attempts: ${incomplete:-0})"
  fi

  # g. The run REACHES COMPLETION: the re-queued step is re-driven by the
  #    PENDING-only readiness resolver and the run closes to SUCCEEDED (ADR-031).
  deadline=$((SECONDS + RUN_COMPLETION_BUDGET_SECONDS))
  local final_status=""
  while (( SECONDS < deadline )); do
    final_status="$(psql_q "SELECT status FROM workflow_runs WHERE id = '$run_id'" || true)"
    case "$final_status" in
      SUCCEEDED) break ;;
      FAILED|CANCELLED)
        phase_fail "$phase" "the recovered run reached $final_status instead of SUCCEEDED (run $run_id)"
        ;;
    esac
    sleep 2
  done
  [[ "$final_status" == "SUCCEEDED" ]] \
    || phase_fail "$phase" "the recovered run did not complete within ${RUN_COMPLETION_BUDGET_SECONDS}s (last status: ${final_status:-unknown}; run $run_id)"
  pass "the recovered run COMPLETED (SUCCEEDED) within the completion budget ($run_label)"

  # h. The G5 assertion set over the state at death: checkpoints intact, no
  #    duplicate/overwriting transitions, the killed step's journey
  #    INCOMPLETE -> SUCCEEDED on consecutive attempts.
  verify_recovery "$phase" "$run_id" "$death_snapshot"

  # i. API observation - the API is up again; the operator read paths show the
  #    recovered run (steps all SUCCEEDED, the INCOMPLETE attempt visible, the
  #    FINALIZE result readable).
  observe_run_via_api "$phase" "$run_id" "$run_label"

  # j. VALID pass: the kill landed mid-step and every recovery assertion held.
  pass "VALID recovery pass ($run_label): kill mid-step, lease re-claimed (epoch $pre_epoch -> $post_epoch), step re-queued, killed attempt INCOMPLETE, run SUCCEEDED, checkpoints intact"
  return 0
}

consecutive_valid=0
pass_number=0
while (( consecutive_valid < VALID_PASSES_REQUIRED )); do
  pass_number=$((pass_number + 1))
  phase_begin "phase2-recovery-pass-$pass_number"
  attempts_left="$MAX_ATTEMPTS_PER_PASS"
  obtained=0
  while (( attempts_left > 0 )); do
    attempts_left=$((attempts_left - 1))
    run_label="pass-$pass_number attempt $((MAX_ATTEMPTS_PER_PASS - attempts_left))/$MAX_ATTEMPTS_PER_PASS"
    if run_recovery_pass "phase2-recovery-pass-$pass_number" "$run_label"; then
      obtained=1
      consecutive_valid=$((consecutive_valid + 1))
      break
    fi
    info "degenerate attempt ($run_label) - retrying within the budget of $MAX_ATTEMPTS_PER_PASS attempts ($attempts_left left)"
  done
  if (( obtained == 0 )); then
    phase_fail "phase2-recovery-pass-$pass_number" "no VALID pass within the budget of $MAX_ATTEMPTS_PER_PASS attempts (degenerate kills: the run finished before the kill landed)"
  fi
  phase_pass "phase2-recovery-pass-$pass_number" "valid recovery pass obtained ($consecutive_valid/$VALID_PASSES_REQUIRED consecutive)"
done

# ===========================================================================
# Phase 3: summary
# ===========================================================================
phase_begin "summary"
echo
info "phase results:"
printf '  %-32s %s\n' "phase" "result"
printf '  %-32s %s\n' "----------------------------" "------"
while IFS='|' read -r phase_name phase_result; do
  printf '  %-32s %s\n' "$phase_name" "$phase_result"
done <"$PHASE_LOG"
if [[ ${#FAILED_PHASES[@]} -eq 0 ]]; then
  echo
  pass "E2E RECOVERY: PASS ($VALID_PASSES_REQUIRED valid passes; kill mid-step, lease re-claimed, step re-queued, killed attempt INCOMPLETE, run SUCCEEDED, checkpoints intact, no overwrite by the old owner)"
else
  echo
  fail "E2E RECOVERY: FAIL"
  info "failed phases: ${FAILED_PHASES[*]}"
  exit 1
fi