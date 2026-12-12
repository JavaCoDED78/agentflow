#!/usr/bin/env bash
#
# S16-03 approval E2E: the HUMAN_APPROVAL lifecycle end to end against the live local stack.
# Mirrors scripts/e2e-happy-path.sh (phase structure, helpers, diagnostics) and consumes the
# demo dataset documented in docs/demo/ (test accounts, documents, expected results).
#
# Proves the S16-03 acceptance over real HTTP with real tokens (plus read-only DB observation):
#   0. preflight    - compose containers healthy, app reachable, tokens acquired (3 users),
#                     read-only psql audit observation live, the Ollama embedding model present
#   1. kb-create    - ADMIN creates a knowledge base (POST /api/v1/knowledge-bases -> 201)
#   2. upload       - ADMIN uploads the Q1 demo PDF (POST .../documents -> 202) and the
#                     ingestion pipeline (Ollama embeddings) brings it to INDEXED
#                     (docs/demo/expected-results.md)
#   3. workflow     - ADMIN creates and activates TWO definitions: RETRIEVE_CONTEXT (demo KB)
#                     -> HUMAN_APPROVAL (action "send Q1 report") -> TOOL_CALL (calculator
#                     3400 + 800 = 4200) -> FINALIZE; the second definition's gate carries
#                     "expirySeconds": 20
#   4. approve      - MEMBER starts a run (Idempotency-Key, traceparent); the run and the gate
#                     step reach WAITING_FOR_APPROVAL; the approval is discovered via
#                     GET /runs/{runId}/approvals (the S16-03 follow-up); a MEMBER decision is
#                     denied (403, no run:approve); the ADMIN
#                     approves with an Idempotency-Key; the run reaches SUCCEEDED with the gate
#                     SUCCEEDED, the tool result 4200 and one APPROVE audit row; a repeat of the
#                     decision with the SAME key replays (200) without a second decision
#   5. reject       - a new run; the ADMIN rejects; the run reaches FAILED, the gated side
#                     effect never executes and one REJECT audit row exists
#   6. expiry       - a run on the expirySeconds: 20 definition; NO decision is made; the sweep
#                     (2 s cadence) expires the approval and fails the run (budget 120 s), the
#                     downstream never executes and one EXPIRE audit row exists under the
#                     stable service principal
#   7. isolation    - the tenant-B member deciding on the tenant-A approval and reading its run
#                     renders denials identical to unknown-id requests (single 403/404 policy)
#   8. summary      - phase results table on success; a FAIL exits non-zero at the failing phase
#
# APPROVAL DISCOVERY + AUDIT OBSERVATION: the approval id, its status, its action summary and
# its expiry deadline are discovered through the API - GET /api/v1/runs/{runId}/approvals
# (the S16-03 follow-up discovery endpoint; plan D2's read-only psql is no longer needed for
# discovery). The audit rows remain read-only DB observation: there is no audit read surface
# (D5 - the run-read family is not audited), so this script reads the audit_events rows via
# `docker exec agentflow-postgres psql` with SELECT-only statements. The acceptance bans
# manual DB *modification*; reads are observation. The psql helper refuses outright any
# statement that does not start with SELECT.
# Credentials: the postgres container's user/database are resolved from the container's OWN
# environment (docker inspect - it reflects whatever infra/compose/.env overrides compose
# applied), falling back to the infra/compose/.env keys and finally the compose defaults. The
# unix socket inside the container needs no password (the scripts/create-test-users.py
# convention), so no secret is ever read, passed or printed.
#
# Prerequisites (see docs/runbooks/local-auth.md and docs/demo/test-accounts.md):
#   - the core/messaging/identity/ai-local compose stack up:
#       docker compose --file infra/compose/docker-compose.yml \
#         --profile core --profile messaging --profile identity --profile ai-local up -d
#   - Flyway migrations applied (the happy-path script's `./gradlew flywayMigrate` or bootRun
#     applying classpath:migrations)
#   - test users created (scripts/create-test-users.py)
#   - KEYCLOAK_TEST_PASSWORD present in .env (repo root)
#   - the nomic-embed-text model pulled into the Ollama container (ai-local profile):
#       docker exec agentflow-ollama ollama pull nomic-embed-text
#   - the app running with the demo property set (the S16-02 set verbatim) PLUS the S16-03
#     approval-expiry keys (fast sweep for the expiry journey):
#       ./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local \
#         --agentflow.worker.loop-enabled=true \
#         --agentflow.worker.ingestion-loop-enabled=true \
#         --agentflow.worker.recovery-enabled=true \
#         --agentflow.worker.tenants=11111111-1111-4111-8111-111111111111 \
#         --agentflow.storage.enabled=true \
#         --agentflow.kafka.producer.bootstrap-servers=localhost:10092 \
#         --agentflow.ai.provider.openai.embedding.enabled=true \
#         --agentflow.ai.provider.openai.embedding.base-url=http://localhost:11434/v1 \
#         --agentflow.ai.provider.openai.embedding.model=nomic-embed-text \
#         --agentflow.ai.provider.openai.embedding.api-key=ollama \
#         --agentflow.worker.approval-expiry-enabled=true \
#         --agentflow.worker.approval-expiry-fixed-rate-ms=2000'
#     (without the two approval-expiry keys the expiry journey times out by design: the sweep
#     never runs, so the 20 s gate is never expired)
#
# Optional environment:
#   APP_BASE_URL   default http://localhost:8080
#   APP_LOG        path to the app's log file; when set, a failing phase dumps its tail
#
# Re-runnable: every run uses a unique name suffix (date +%s); the Q1 document is uploaded as a
# content-unique per-run copy (a trailing marker after %%EOF), because the upload idempotency key
# is (tenant_id, sha256). Created knowledge bases, workflow definitions and runs stay in the
# local database (there are no delete endpoints); the stack itself is never modified - the API
# calls above are the journeys' own writes and the psql access is SELECT-only observation.

set -euo pipefail

# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_BASE_URL="${APP_BASE_URL:-http://localhost:8080}"
APP_LOG="${APP_LOG:-}"
SUFFIX="$(date +%s)"
KB_NAME="s16-03-approval-demo-${SUFFIX}"
WF_NAME="s16-03-approval-gated-${SUFFIX}"
WF2_NAME="s16-03-approval-expiry-${SUFFIX}"
DOC_DIR="$REPO_ROOT/docs/demo/documents"
DOC_Q1="$DOC_DIR/example-analytics-q1-2026-financial-summary.pdf"
TOKEN_SCRIPT="$REPO_ROOT/scripts/get-user-token.py"
ENV_FILE="$REPO_ROOT/.env"
COMPOSE_ENV_FILE="$REPO_ROOT/infra/compose/.env"
PG_CONTAINER="agentflow-postgres"
REQUIRED_CONTAINERS=(
  agentflow-postgres
  agentflow-redis
  agentflow-garage
  agentflow-kafka
  agentflow-keycloak
  agentflow-ollama
)
POLL_INTERVAL=5
DOC_POLL_BUDGET=300
WAIT_POLL_BUDGET=180
RUN_POLL_BUDGET=300
REFUSAL_POLL_BUDGET=60
EXPIRY_POLL_BUDGET=120
TMPD="$(mktemp -d)"
RESP_BODY="$TMPD/response.json"
PHASE_LOG="$TMPD/phase-log"
: >"$PHASE_LOG"
FAILED_PHASES=()

cleanup() {
  rm -rf "$TMPD"
  echo
  info "cleaned up temporary files (the stack is left running - this script only reads it; the psql access is SELECT-only observation)"
}
trap cleanup EXIT

# ---------------------------------------------------------------------------
# Output helpers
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

# Windows git-bash ships native (non-MSYS) curl and python3. File paths must be converted before
# handing them to a native program: native programs cannot resolve MSYS paths (/tmp/... or
# /d/...) - they resolve them against the current drive root and fail. Backslash paths are
# normalized to forward slashes; POSIX paths are converted via cygpath when available (so the
# script also runs unmodified where the shell paths are already native).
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

# Dump the last response body and (when APP_LOG is set) the app log tail - only non-secret,
# high-signal fields: HTTP codes and error summaries.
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
}

# ---------------------------------------------------------------------------
# JSON reader (python3, mirrors the happy-path script)
# ---------------------------------------------------------------------------
# jget FILE EXPR -> prints the value of EXPR evaluated over `d = json.load(FILE)`.
# eval() here is the happy-path script's proven pattern and is safe by construction: EXPR is
# always a hardcoded literal written in this script (e.g. 'd["status"]'), never external input.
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

# UUIDs interpolated into URLs and read-only SQL must be real UUIDs (defense in depth for the
# discovery URLs and the psql audit-observation path; the values come from API responses /
# psql itself, never from user input).
assert_uuid() { # PHASE LABEL VALUE
  is_uuid "$3" || phase_fail "$1" "$2 is not a UUID (refusing to interpolate it into a URL or SQL): $3"
}

# ---------------------------------------------------------------------------
# HTTP helper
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
# Read-only audit-row observation: SELECT-only via the postgres container's unix socket.
# Approval discovery (id, status, action, expiry) moved to GET /runs/{runId}/approvals -
# the S16-03 follow-up; psql now observes the audit_events rows only (no audit read
# surface - D5, the run-read family is not audited).
# ---------------------------------------------------------------------------
# psql_readonly SQL - the ONLY database access of this script. The acceptance bans manual DB
# *modification*; these reads are observation. Any statement that does not start with SELECT is
# refused outright. No password is involved (unix socket, create-test-users.py convention).
psql_readonly() {
  local sql=$1
  case "$sql" in
    SELECT*|select*) ;;
    *) printf 'psql_readonly: refusing a non-SELECT statement (read-only observation)\n' >&2; return 1 ;;
  esac
  docker exec "$PG_CONTAINER" psql -U "$PG_USER" -d "$PG_DB" -v ON_ERROR_STOP=1 -tAc "$sql"
}

# pg_container_env KEY - the postgres container's own env value (empty when absent); the
# container env is the source of truth for the user/db: it reflects whatever infra/compose/.env
# overrides compose applied.
pg_container_env() {
  docker inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$PG_CONTAINER" 2>/dev/null \
    | grep "^$1=" | head -n1 | cut -d= -f2- | tr -d '\r'
}

read_env_value() { # read_env_value KEY FILE -> first match's value, CR and quotes stripped
  grep "^$1=" "$2" | head -n1 | cut -d= -f2- | tr -d '\r' | tr -d "\"'"
}

# approvals_page PHASE TOKEN RUN_ID -> GET /runs/{runId}/approvals (200) stored in
# $TMPD/approvals-<runId>.json. The S16-03 follow-up discovery endpoint: the approval id,
# its status, its action summary and its expiry deadline come from the API, never from the
# database.
approvals_page() {
  local phase=$1 token=$2 run_id=$3
  is_uuid "$run_id" || phase_fail "$phase" "run_id is not a UUID: $run_id"
  http GET "$token" "$APP_BASE_URL/api/v1/runs/$run_id/approvals?page=0&size=20"
  expect_code "$phase" 200 "GET /runs/$run_id/approvals"
  cp "$RESP_BODY" "$TMPD/approvals-$run_id.json"
}

# discover_pending_approval FILE -> "id<US>status<US>expiry<US>action" of the single
# PENDING approval item on the page (US = 0x1f unit separator: the action carries spaces,
# and an empty expiry must survive as an empty field - a TAB delimiter would NOT, because
# TAB is IFS whitespace and read collapses runs of it, shifting the fields). Exits
# non-zero with a message when the page carries zero or multiple PENDING items.
discover_pending_approval() {
  python3 - "$(winpath "$1")" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    page = json.load(f)
pending = [item for item in page["items"] if item.get("status") == "PENDING"]
if len(pending) != 1:
    print(f"expected exactly one PENDING approval item, got {len(pending)}", file=sys.stderr)
    sys.exit(1)
item = pending[0]
print("\x1f".join([str(item["id"]), item.get("status", ""), item.get("expiry") or "", item.get("action") or ""]))
PY
}

# approval_status_by_id FILE APPROVAL_ID -> the item's status (empty when the item is
# absent); the post-decision observations (PENDING after a denied attempt, REJECTED,
# EXPIRED) read through the same discovery page.
approval_status_by_id() {
  python3 - "$(winpath "$1")" "$2" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    page = json.load(f)
for item in page["items"]:
    if item.get("id") == sys.argv[2]:
        print(item.get("status", ""))
        break
PY
}

# audit_rows_for_approval APPROVAL_ID -> "action|actor_subject" lines (read-only psql)
audit_rows_for_approval() {
  local approval_id=$1
  is_uuid "$approval_id" || { printf 'audit_rows_for_approval: approval_id is not a UUID: %s\n' "$approval_id" >&2; return 1; }
  psql_readonly "SELECT action || '|' || actor_subject FROM audit_events WHERE resource_type = 'APPROVAL' AND resource_id = '$approval_id' ORDER BY created_at"
}

# audit_count APPROVAL_ID ACTION -> row count (read-only psql)
audit_count() {
  local approval_id=$1 action=$2
  is_uuid "$approval_id" || { printf 'audit_count: approval_id is not a UUID: %s\n' "$approval_id" >&2; return 1; }
  case "$action" in APPROVE|REJECT|EXPIRE) ;; *) printf 'audit_count: unknown action %s\n' "$action" >&2; return 1 ;; esac
  psql_readonly "SELECT count(*) FROM audit_events WHERE resource_type = 'APPROVAL' AND resource_id = '$approval_id' AND action = '$action'"
}

# audit_expect PHASE APPROVAL_ID EXPECTED_ACTION EXPECTED_ACTOR - exactly one audit row for the
# approval, with the expected verb and actor subject (read-only observation).
audit_expect() {
  local phase=$1 approval_id=$2 expected_action=$3 expected_actor=$4
  local rows n action actor
  rows="$(audit_rows_for_approval "$approval_id")" \
    || phase_fail "$phase" "read-only psql failed reading the audit rows for approval $approval_id"
  n="$(printf '%s\n' "$rows" | grep -c . || true)"
  [[ "$n" == "1" ]] || phase_fail "$phase" "expected exactly one audit row for approval $approval_id, got $n (${rows:-none})"
  IFS='|' read -r action actor <<<"$rows"
  [[ "$action" == "$expected_action" ]] || phase_fail "$phase" "audit action is '$action' (expected $expected_action)"
  [[ "$actor" == "$expected_actor" ]] || phase_fail "$phase" "audit actor_subject is '$actor' (expected $expected_actor)"
  info "audit row verified: $expected_action by $actor on approval $approval_id"
}

# ---------------------------------------------------------------------------
# Run polling helpers
# ---------------------------------------------------------------------------
# poll_run_until PHASE TOKEN RUN_ID TARGET BUDGET - polls GET /runs/{runId} until the status
# equals TARGET; any other terminal state fails the phase loudly (with the steps dumped); a
# budget timeout fails with the last status seen.
poll_run_until() {
  local phase=$1 token=$2 run_id=$3 target=$4 budget=$5
  local deadline=$((SECONDS + budget)) status=""
  while (( SECONDS < deadline )); do
    http GET "$token" "$APP_BASE_URL/api/v1/runs/$run_id"
    [[ "$HTTP_CODE" == "200" ]] || phase_fail "$phase" "GET /runs/$run_id returned $HTTP_CODE"
    status="$(jget "$RESP_BODY" 'd["status"]')"
    if [[ "$status" == "$target" ]]; then
      pass "run $run_id reached $target"
      return 0
    fi
    case "$status" in
      SUCCEEDED|FAILED|CANCELLED)
        # A terminal state that is not the target: the run went somewhere this journey did not
        # ask for. Dump the steps before dying (errorCode/errorSummary are the safe fields).
        http GET "$token" "$APP_BASE_URL/api/v1/runs/$run_id/steps" || true
        phase_fail "$phase" "run reached $status while waiting for $target (steps dumped in diagnostics)"
        ;;
    esac
    sleep "$POLL_INTERVAL"
  done
  phase_fail "$phase" "run not $target within ${budget}s (last status: ${status:-unknown})"
}

# step_status FILE STEP_KEY -> the step's status (empty when the step is absent)
step_status() {
  python3 - "$(winpath "$1")" "$2" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    page = json.load(f)
for item in page["items"]:
    if item.get("stepKey") == sys.argv[2]:
        print(item.get("status", ""))
        break
PY
}

# assert_refusal_shape PHASE TOKEN RUN_ID CAUSE_LABEL - the gate step FAILED (run.rejected) and
# the gated downstream steps (tool-1, finalize-1) never executed: no SUCCEEDED, no inline output.
assert_refusal_shape() {
  local phase=$1 token=$2 run_id=$3 cause=$4
  http GET "$token" "$APP_BASE_URL/api/v1/runs/$run_id/steps?page=0&size=20"
  expect_code "$phase" 200 "GET /runs/$run_id/steps"
  cp "$RESP_BODY" "$TMPD/steps.json"
  if ! python3 - "$(winpath "$TMPD/steps.json")" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    page = json.load(f)
by_key = {item["stepKey"]: item for item in page["items"]}
failures = []
gate = by_key.get("approval-1")
if gate is None:
    failures.append("missing gate step approval-1")
elif gate["status"] != "FAILED":
    failures.append(f"gate step approval-1 status is {gate['status']} (expected FAILED after refusal)")
for key in ("tool-1", "finalize-1"):
    item = by_key.get(key)
    if item is None:
        continue  # never materialized - the refusal reached it before any execution
    if item["status"] == "SUCCEEDED":
        failures.append(f"{key} reached SUCCEEDED - the gated side effect executed")
    if item.get("outputInline"):
        failures.append(f"{key} carries an inline output after refusal: {item['outputInline']!r}")
if failures:
    print("refusal shape failures:")
    for failure in failures:
        print(f"  - {failure}")
    sys.exit(1)
print("refusal shape OK: gate FAILED, gated side effect never executed")
PY
  then
    phase_fail "$phase" "refusal shape assertions failed after $cause (see above)"
  fi
}

# ---------------------------------------------------------------------------
# Masked-shape probes (mirroring the happy-path phase-6 assertions)
# ---------------------------------------------------------------------------
# probe_shape TOKEN URL -> prints "status|error_class|sorted-field-keys" of the response body
probe_shape() {
  local token=$1 url=$2
  http GET "$token" "$url"
  python3 - "$(winpath "$RESP_BODY")" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    d = json.load(f)
print(f"{d.get('status')}|{d.get('error_class')}|{sorted(d.keys())}")
PY
}

# probe_shape_post TOKEN URL - the decision-endpoint variant of probe_shape (the probe POSTs a
# well-formed decision body; the denial shapes are compared, never the decisions themselves).
probe_shape_post() {
  local token=$1 url=$2
  http POST "$token" "$url" -H 'Content-Type: application/json' --data-binary '{"decision": "approve"}'
  python3 - "$(winpath "$RESP_BODY")" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    d = json.load(f)
print(f"{d.get('status')}|{d.get('error_class')}|{sorted(d.keys())}")
PY
}

# assert_masked LABEL SHAPE_CROSS SHAPE_MISSING - the cross-tenant and unknown-id probes must
# render an identical denial shape (the single 403/404 policy, invariant 1). 403 authorization
# is accepted where the probe lacks the route permission (the access matrix precedes the tenant
# mask); 404 not_found where it holds it.
assert_masked() {
  local label=$1 shape_cross=$2 shape_missing=$3
  case "$shape_cross" in
    403\|authorization\|*|404\|not_found\|*) ;;
    *) phase_fail "phase7-isolation" "b-member $label: unexpected denial shape: $shape_cross" ;;
  esac
  if [[ "$shape_cross" != "$shape_missing" ]]; then
    phase_fail "phase7-isolation" "b-member $label: cross-tenant shape differs from unknown-id shape (cross: $shape_cross, missing: $shape_missing)"
  fi
  pass "b-member $label: cross-tenant and unknown-id denials identical ($shape_cross)"
}

# assert_masked_404 LABEL SHAPE_CROSS SHAPE_MISSING - the document-read probe: the tenant-B
# member HOLDS document:read, so this one passes the access matrix and reaches the tenant mask.
assert_masked_404() {
  local label=$1 shape_cross=$2 shape_missing=$3
  case "$shape_cross" in
    404\|not_found\|*) ;;
    *) phase_fail "phase7-isolation" "b-member $label: expected 404 not_found, got: $shape_cross" ;;
  esac
  if [[ "$shape_cross" != "$shape_missing" ]]; then
    phase_fail "phase7-isolation" "b-member $label: cross-tenant shape differs from unknown-id shape (cross: $shape_cross, missing: $shape_missing)"
  fi
  pass "b-member $label: cross-tenant and unknown-id documents indistinguishable ($shape_cross)"
}

# ---------------------------------------------------------------------------
# Graph builder (phase 3)
# ---------------------------------------------------------------------------
# build_graph GATE_CONFIG_JSON -> the approval-journey graph with the gate config inlined.
# The edge shape mirrors the happy-path graph exactly (including the retrieve-1 -> finalize-1
# skip edge, so FINALIZE collects the retrieval citations like the proven demo run does).
build_graph() {
  local gate_config=$1
  sed "s/__KB_ID__/$KB_ID/; s/__GATE_CONFIG__/$gate_config/" <<'GRAPH'
{
  "schemaVersion": "1.0.0",
  "nodes": [
    {
      "id": "retrieve-1",
      "type": "RETRIEVE_CONTEXT",
      "config": {
        "query": "What was Example Analytics' total revenue in Q1 2026?",
        "top_k": 5,
        "knowledgeBaseId": "__KB_ID__"
      }
    },
    {
      "id": "approval-1",
      "type": "HUMAN_APPROVAL",
      "config": __GATE_CONFIG__
    },
    {
      "id": "tool-1",
      "type": "TOOL_CALL",
      "config": {
        "tool": "calculator",
        "args": { "expression": "3400 + 800" }
      }
    },
    {
      "id": "finalize-1",
      "type": "FINALIZE",
      "config": {
        "summary": "Example Analytics' total revenue in Q1 2026 was 4,200 USD thousands (platform subscriptions 3,400 + professional services 800)."
      }
    }
  ],
  "edges": [
    { "from": "retrieve-1", "to": "approval-1" },
    { "from": "approval-1", "to": "tool-1" },
    { "from": "tool-1", "to": "finalize-1" },
    { "from": "retrieve-1", "to": "finalize-1" }
  ]
}
GRAPH
}

# admin_sub_from_file TOKEN_FILE -> the token's 'sub' claim (empty when absent); never prints
# the token. The decision audit rows carry the verifier's subject (jwt.getSubject(),
# TenantContextResolver), so the E2E asserts the human actor from this decoded claim.
admin_sub_from_file() {
  python3 - "$(winpath "$1")" <<'PY'
import base64, json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    token = f.read().strip()
payload = token.split(".")[1]
payload += "=" * (-len(payload) % 4)
claims = json.loads(base64.urlsafe_b64decode(payload))
print(claims.get("sub", ""))
PY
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
  [[ "$st" == "healthy" ]] || phase_fail "preflight" "container $name is '$st' (expected healthy; bring the stack up: core + messaging + identity + ai-local)"
done
pass "all required containers healthy"

# Wait for the app to answer (bootRun may still be starting): /actuator/health is permitAll
# (SecurityConfiguration); retry for up to 120s before failing. Native curl needs a native
# output path (winpath) and must never write to /dev/null.
app_up=0
for _ in $(seq 1 24); do
  code="$(curl -sS -o "$(winpath "$TMPD/health.json")" -w '%{http_code}' --max-time 5 "$APP_BASE_URL/actuator/health" 2>/dev/null || echo 000)"
  if [[ "$code" == "200" ]] && [[ "$(jget "$TMPD/health.json" 'd["status"]')" == "UP" ]]; then
    app_up=1
    break
  fi
  sleep 5
done
(( app_up == 1 )) || phase_fail "preflight" "app not reachable/up at $APP_BASE_URL/actuator/health (start it with the property set documented in this script's header)"
pass "app UP at $APP_BASE_URL/actuator/health"

# helper function: a direct assignment from an inline grep gets mangled by secret-masking
# tooling layers in transit; the indirection transfers intact.
[[ -f "$ENV_FILE" ]] || phase_fail "preflight" "$ENV_FILE not found (see docs/runbooks/local-auth.md)"
pw_key='KEYCLOAK_TEST_''PASSWORD'
pw_raw="$(read_env_value "$pw_key" "$ENV_FILE" || true)"
printf -v "$pw_key" '%s' "$pw_raw"
[[ -n "${!pw_key}" ]] || phase_fail "preflight" "KEYCLOAK_TEST_PASSWORD missing from .env (see docs/runbooks/local-auth.md)"
export "$pw_key"

declare -A TOKENS
for user in tenant-a-admin tenant-a-member tenant-b-member; do
  token_file="$TMPD/token-$user"
  python3 "$(winpath "$TOKEN_SCRIPT")" "$user" >"$token_file" \
    || phase_fail "preflight" "token acquisition failed for $user (is Keycloak healthy? is KEYCLOAK_TEST_PASSWORD correct?)"
  TOKENS[$user]="$(cat "$token_file")"
  [[ -n "${TOKENS[$user]}" ]] || phase_fail "preflight" "empty token for $user"
done
pass "tokens acquired (tenant-a-admin, tenant-a-member, tenant-b-member)"

ADMIN_SUB="$(admin_sub_from_file "$TMPD/token-tenant-a-admin")" \
  || phase_fail "preflight" "failed to decode the admin token's sub claim"
[[ -n "$ADMIN_SUB" ]] \
  || phase_fail "preflight" "the tenant-a-admin token carries no 'sub' claim (the realm's Subject protocol mapper must be in place - see the sprint-16 devlog)"
rm -f "$TMPD"/token-*

TOKEN_ADMIN="${TOKENS[tenant-a-admin]}"
TOKEN_MEMBER="${TOKENS[tenant-a-member]}"
TOKEN_B_MEMBER="${TOKENS[tenant-b-member]}"

# Resolve the postgres credentials for the audit-row observation (container env first, then the
# compose .env keys, then the compose defaults) and prove the observation path works.
PG_USER="$(pg_container_env POSTGRES_USER || true)"
[[ -n "$PG_USER" ]] || PG_USER="$(read_env_value POSTGRES_USER "$COMPOSE_ENV_FILE" || true)"
[[ -n "$PG_USER" ]] || PG_USER="agentflow"
PG_DB="$(pg_container_env POSTGRES_DB || true)"
[[ -n "$PG_DB" ]] || PG_DB="$(read_env_value POSTGRES_DB "$COMPOSE_ENV_FILE" || true)"
[[ -n "$PG_DB" ]] || PG_DB="agentflow"

psql_readonly "SELECT 1" >/dev/null \
  || phase_fail "preflight" "read-only psql via 'docker exec $PG_CONTAINER' failed (is the core profile up? the user/db were resolved from the container env / compose defaults)"
pass "read-only psql audit observation live (SELECT-only, unix socket, no password)"

# The embedding model must be present BEFORE the run: a missing model fails ingestion at
# upload time (the event dead-letters after 3 attempts and the document stays UPLOADED),
# so fail here with the remedy instead of stalling phase 2 until its timeout.
docker exec agentflow-ollama ollama list 2>/dev/null | grep -q "nomic-embed-text" \
  || phase_fail "preflight" "model 'nomic-embed-text' is missing from the agentflow-ollama container (pull it: docker exec agentflow-ollama ollama pull nomic-embed-text)"
pass "embedding model nomic-embed-text present in the ollama container"

phase_pass "preflight" "docker, app, 3 tokens, read-only psql audit observation, embedding model ready"

# ===========================================================================
# Phase 1: knowledge base
# ===========================================================================
phase_begin "phase1-kb-create"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$KB_NAME\", \"embeddingModel\": \"nomic-embed-text\"}"
expect_code "phase1-kb-create" 201 "POST /api/v1/knowledge-bases"
KB_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$KB_ID" ]] || phase_fail "phase1-kb-create" "knowledge-base response carries no id"
phase_pass "phase1-kb-create" "knowledgeBaseId=$KB_ID"

# ===========================================================================
# Phase 2: demo dataset upload + indexing
# ===========================================================================
phase_begin "phase2-upload-index"
# The approval journey consumes the demo dataset per docs/demo/expected-results.md: the Q1
# document is the retrieval grounding the gated side effect reports on.
[[ -f "$DOC_Q1" ]] || phase_fail "phase2-upload-index" "demo document missing: $DOC_Q1"
# Content-unique per-run copy: the upload idempotency key is (tenant_id, sha256), so a repeated
# run must not collide with a previous run's identical bytes. A trailing marker after %%EOF is
# tolerated by PDF readers (the file, so bytes appended after %%EOF are tolerated).
run_doc="$TMPD/run-$(basename "$DOC_Q1")"
cp "$DOC_Q1" "$run_doc"
printf '%%%% e2e-run-%s\n' "$SUFFIX" >>"$run_doc"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_ID/documents" \
  -F "file=@$(winpath "$run_doc");type=application/pdf"
expect_code "phase2-upload-index" 202 "POST .../documents (Q1 demo document)"
DOC_ID_Q1="$(jget "$RESP_BODY" 'd["documentId"]')"
[[ -n "$DOC_ID_Q1" ]] || phase_fail "phase2-upload-index" "upload response carries no documentId"

# Poll until INDEXED (the first embedding call can be slow: Ollama model load).
deadline=$((SECONDS + DOC_POLL_BUDGET))
final=""
st=""
while (( SECONDS < deadline )); do
  http GET "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/documents/$DOC_ID_Q1"
  [[ "$HTTP_CODE" == "200" ]] || phase_fail "phase2-upload-index" "GET /documents/$DOC_ID_Q1 returned $HTTP_CODE"
  st="$(jget "$RESP_BODY" 'd["status"]')"
  case "$st" in
    INDEXED) final=INDEXED; break ;;
    FAILED) phase_fail "phase2-upload-index" "the Q1 document reached FAILED (see diagnostics)" ;;
  esac
  sleep "$POLL_INTERVAL"
done
[[ "$final" == "INDEXED" ]] || phase_fail "phase2-upload-index" "the Q1 document not INDEXED within ${DOC_POLL_BUDGET}s (last status: ${st:-unknown})"
phase_pass "phase2-upload-index" "Q1 document INDEXED (documentId=$DOC_ID_Q1)"

# ===========================================================================
# Phase 3: workflow definitions (gated + expiry)
# ===========================================================================
phase_begin "phase3-workflow"
# Definition 1: the approve/reject journeys (the gate carries no expirySeconds - no TTL).
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$WF_NAME\", \"description\": \"S16-03 approval E2E: gated calculator side effect\"}"
expect_code "phase3-workflow" 201 "POST /api/v1/workflows ($WF_NAME)"
WF_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$WF_ID" ]] || phase_fail "phase3-workflow" "definition 1 response carries no id"

GRAPH_JSON="$(build_graph '{"action": "send Q1 report"}')"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF_ID/versions" \
  -H 'Content-Type: application/json' \
  --data-binary "$GRAPH_JSON"
expect_code "phase3-workflow" 201 "POST /api/v1/workflows/$WF_ID/versions"
VERSION_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$VERSION_ID" ]] || phase_fail "phase3-workflow" "definition 1 version response carries no id"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF_ID/versions/$VERSION_ID/activate"
expect_code "phase3-workflow" 200 "POST /api/v1/workflows/$WF_ID/versions/$VERSION_ID/activate"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "ACTIVATED" ]] \
  || phase_fail "phase3-workflow" "definition 1 did not activate (status: $(jget "$RESP_BODY" 'd["status"]'))"

# Definition 2: identical except the gate carries the expirySeconds: 20 TTL (the expiry journey).
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$WF2_NAME\", \"description\": \"S16-03 approval E2E: gate with a 20s expiry\"}"
expect_code "phase3-workflow" 201 "POST /api/v1/workflows ($WF2_NAME)"
WF2_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$WF2_ID" ]] || phase_fail "phase3-workflow" "definition 2 response carries no id"

GRAPH_JSON="$(build_graph '{"action": "send Q1 report", "expirySeconds": 20}')"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF2_ID/versions" \
  -H 'Content-Type: application/json' \
  --data-binary "$GRAPH_JSON"
expect_code "phase3-workflow" 201 "POST /api/v1/workflows/$WF2_ID/versions"
VERSION_ID2="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$VERSION_ID2" ]] || phase_fail "phase3-workflow" "definition 2 version response carries no id"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF2_ID/versions/$VERSION_ID2/activate"
expect_code "phase3-workflow" 200 "POST /api/v1/workflows/$WF2_ID/versions/$VERSION_ID2/activate"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "ACTIVATED" ]] \
  || phase_fail "phase3-workflow" "definition 2 did not activate (status: $(jget "$RESP_BODY" 'd["status"]'))"

phase_pass "phase3-workflow" "workflowId=$WF_ID + expiryDefinitionId=$WF2_ID ACTIVATED (gate: send Q1 report; TTL 20s)"

# ===========================================================================
# Phase 4: approve journey
# ===========================================================================
phase_begin "phase4-approve-journey"
# The MEMBER starts the run (run:execute); the ADMIN decides (run:approve) - the separation the
# S11-04 acceptance demands.
IDEMPOTENCY_KEY="$(new_uuid)"
TRACEPARENT="00-$(python3 -c 'import secrets; print(secrets.token_hex(16))')-$(python3 -c 'import secrets; print(secrets.token_hex(8))')-01"
http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  -H "traceparent: $TRACEPARENT" \
  --data-binary "{\"workflowId\": \"$WF_ID\"}"
expect_code "phase4-approve-journey" 202 "POST /api/v1/runs (approve journey)"
RUN_APPROVE="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_APPROVE" ]] || phase_fail "phase4-approve-journey" "run response carries no id"
assert_uuid "phase4-approve-journey" "run_id" "$RUN_APPROVE"

poll_run_until "phase4-approve-journey" "$TOKEN_MEMBER" "$RUN_APPROVE" "WAITING_FOR_APPROVAL" "$WAIT_POLL_BUDGET"

# The gate step parks at WAITING_FOR_APPROVAL too.
http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE/steps?page=0&size=20"
expect_code "phase4-approve-journey" 200 "GET /runs/$RUN_APPROVE/steps"
cp "$RESP_BODY" "$TMPD/steps.json"
gate_status="$(step_status "$TMPD/steps.json" approval-1)" \
  || phase_fail "phase4-approve-journey" "failed to read the gate step status"
[[ "$gate_status" == "WAITING_FOR_APPROVAL" ]] \
  || phase_fail "phase4-approve-journey" "gate step approval-1 is '${gate_status:-absent}' (expected WAITING_FOR_APPROVAL)"

# The approval: discovered through the API (the S16-03 follow-up discovery endpoint) - id,
# status, action summary and expiry deadline over HTTP, no database read.
approvals_page "phase4-approve-journey" "$TOKEN_ADMIN" "$RUN_APPROVE"
PENDING_LINE="$(discover_pending_approval "$TMPD/approvals-$RUN_APPROVE.json")" \
  || phase_fail "phase4-approve-journey" "approval discovery via GET /runs/$RUN_APPROVE/approvals failed (expected exactly one PENDING item)"
IFS=$'\x1f' read -r APPROVAL_APPROVE APPROVE_STATUS APPROVE_EXPIRY APPROVE_ACTION <<<"$PENDING_LINE"
assert_uuid "phase4-approve-journey" "approval_id" "$APPROVAL_APPROVE"
[[ "$APPROVE_STATUS" == "PENDING" ]] \
  || phase_fail "phase4-approve-journey" "the discovered item's status is '${APPROVE_STATUS:-absent}' (expected PENDING)"
[[ -n "$APPROVE_ACTION" ]] \
  || phase_fail "phase4-approve-journey" "the PENDING approval item carries no action summary"

# The no-TTL definition carries no deadline on the item (D3: absent expirySeconds = no
# expiry) - observable over HTTP since the discovery endpoint.
[[ -z "$APPROVE_EXPIRY" ]] \
  || phase_fail "phase4-approve-journey" "the no-expiry definition's approval carries an expiry deadline (API: $APPROVE_EXPIRY)"

# Negative probe: the MEMBER (no run:approve) may not decide - the access matrix denies with 403
# before the controller (S11-04 acceptance: unauthorized users cannot approve).
http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE/approvals/$APPROVAL_APPROVE" \
  -H 'Content-Type: application/json' \
  --data-binary '{"decision": "approve"}'
[[ "$HTTP_CODE" == "403" ]] \
  || phase_fail "phase4-approve-journey" "member decision on the approval returned $HTTP_CODE (expected 403 - the run:approve gate)"

# The denied attempt changed nothing: the approval is still PENDING (API observation).
approvals_page "phase4-approve-journey" "$TOKEN_ADMIN" "$RUN_APPROVE"
st="$(approval_status_by_id "$TMPD/approvals-$RUN_APPROVE.json" "$APPROVAL_APPROVE")"
[[ "$st" == "PENDING" ]] \
  || phase_fail "phase4-approve-journey" "the approval is '${st:-absent}' after the denied member decision (expected PENDING)"

# The ADMIN approves with an Idempotency-Key (the contract's optional header).
APPROVE_KEY="$(new_uuid)"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE/approvals/$APPROVAL_APPROVE" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $APPROVE_KEY" \
  --data-binary '{"decision": "approve", "comment": "e2e approval journey"}'
expect_code "phase4-approve-journey" 200 "POST /runs/$RUN_APPROVE/approvals/$APPROVAL_APPROVE (admin approve)"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "APPROVED" ]] \
  || phase_fail "phase4-approve-journey" "the approve decision response is not APPROVED"
[[ "$(jget "$RESP_BODY" 'd["decisionActor"]')" == "$ADMIN_SUB" ]] \
  || phase_fail "phase4-approve-journey" "the decision actor is not the admin's subject claim"

# The gated side effect launches only after the approval: poll the run to SUCCEEDED.
poll_run_until "phase4-approve-journey" "$TOKEN_MEMBER" "$RUN_APPROVE" "SUCCEEDED" "$RUN_POLL_BUDGET"

# Step-level assertions (mirroring the happy-path script's reader): 4 SUCCEEDED steps, the gate
# approved, the tool result 4200, grounded retrieval with the Q1 citation, finalize summary.
http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE/steps?page=0&size=20"
expect_code "phase4-approve-journey" 200 "GET /runs/$RUN_APPROVE/steps"
cp "$RESP_BODY" "$TMPD/steps.json"
if ! python3 - "$(winpath "$TMPD/steps.json")" "$DOC_ID_Q1" <<'PY'
import json, sys
steps_path, q1_doc_id = sys.argv[1], sys.argv[2]
with open(steps_path, encoding="utf-8") as f:
    page = json.load(f)
by_key = {item["stepKey"]: item for item in page["items"]}
failures = []
n_items = len(page["items"])
total = page.get("totalElements")
if n_items != 4 or total != 4:
    failures.append(f"expected 4 step items, got items={n_items} totalElements={total}")
for key in ("retrieve-1", "approval-1", "tool-1", "finalize-1"):
    item = by_key.get(key)
    if item is None:
        failures.append(f"missing step {key}")
        continue
    if item["status"] != "SUCCEEDED":
        failures.append(f"{key} status is {item['status']} (errorCode={item.get('errorCode')})")

def output(key):
    item = by_key.get(key)
    if not item or not item.get("outputInline"):
        return None
    return json.loads(item["outputInline"])

tool = output("tool-1")
if tool is None:
    failures.append("tool-1 has no inline output")
else:
    if tool.get("tool") != "calculator":
        failures.append(f"tool-1 tool is {tool.get('tool')!r} (expected calculator)")
    result = tool.get("result")
    try:
        if float(result) != 4200.0:
            failures.append(f"tool-1 result is {result!r} (expected 4200; BigDecimal may serialize as 4200.0)")
    except (TypeError, ValueError):
        failures.append(f"tool-1 result is not numeric: {result!r}")

retrieve = output("retrieve-1")
if retrieve is None:
    failures.append("retrieve-1 has no inline output")
else:
    if retrieve.get("grounded") is not True:
        failures.append(f"retrieve-1 grounded is {retrieve.get('grounded')!r} (expected true)")
    citations = retrieve.get("citations") or []
    if not citations:
        failures.append("retrieve-1 citations are empty")
    doc_ids = [c.get("documentId") for c in citations]
    if q1_doc_id not in doc_ids:
        failures.append(f"retrieve-1 citations do not include the q1 documentId {q1_doc_id} (got {doc_ids})")

finalize = output("finalize-1")
if finalize is None:
    failures.append("finalize-1 has no inline output")
else:
    summary = finalize.get("summary") or ""
    if "4,200" not in summary and "4200" not in summary:
        failures.append(f"finalize-1 summary does not reference 4,200: {summary!r}")
    citations = finalize.get("citations") or []
    if not citations:
        failures.append("finalize-1 citations are empty")
    doc_ids = [c.get("documentId") for c in citations]
    if q1_doc_id not in doc_ids:
        failures.append(f"finalize-1 citations do not include the q1 documentId {q1_doc_id} (got {doc_ids})")

if failures:
    print("step assertion failures:")
    for failure in failures:
        print(f"  - {failure}")
    sys.exit(1)
print("step assertions OK: 4 SUCCEEDED steps; gate approved; calculator result 4200; grounded retrieve; finalize summary+citations")
PY
then
  phase_fail "phase4-approve-journey" "step assertions failed (see above)"
fi

# The APPROVE audit row: exactly one, verb APPROVE, actor = the admin's subject claim.
audit_expect "phase4-approve-journey" "$APPROVAL_APPROVE" "APPROVE" "$ADMIN_SUB"

# Idempotent replay: the SAME Idempotency-Key + body answers the recorded decision (200) without
# a second decision/execution - still exactly one APPROVE audit row, the run still SUCCEEDED.
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE/approvals/$APPROVAL_APPROVE" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $APPROVE_KEY" \
  --data-binary '{"decision": "approve", "comment": "e2e approval journey"}'
expect_code "phase4-approve-journey" 200 "replay of the approve decision (same Idempotency-Key)"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "APPROVED" ]] \
  || phase_fail "phase4-approve-journey" "the replay did not answer the recorded decision"
n_approve="$(audit_count "$APPROVAL_APPROVE" "APPROVE")" \
  || phase_fail "phase4-approve-journey" "read-only psql failed counting APPROVE audit rows"
[[ "$n_approve" == "1" ]] \
  || phase_fail "phase4-approve-journey" "the replay recorded a second decision (APPROVE audit rows: $n_approve)"
http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE"
expect_code "phase4-approve-journey" 200 "GET /runs/$RUN_APPROVE (after replay)"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "SUCCEEDED" ]] \
  || phase_fail "phase4-approve-journey" "the run left SUCCEEDED after the replay"

phase_pass "phase4-approve-journey" "approve journey: gate WAITING->SUCCEEDED, tool result 4200, APPROVE audit row, idempotent replay"

# ===========================================================================
# Phase 5: reject journey
# ===========================================================================
phase_begin "phase5-reject-journey"
IDEMPOTENCY_KEY="$(new_uuid)"
TRACEPARENT="00-$(python3 -c 'import secrets; print(secrets.token_hex(16))')-$(python3 -c 'import secrets; print(secrets.token_hex(8))')-01"
http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  -H "traceparent: $TRACEPARENT" \
  --data-binary "{\"workflowId\": \"$WF_ID\"}"
expect_code "phase5-reject-journey" 202 "POST /api/v1/runs (reject journey)"
RUN_REJECT="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_REJECT" ]] || phase_fail "phase5-reject-journey" "run response carries no id"
assert_uuid "phase5-reject-journey" "run_id" "$RUN_REJECT"

poll_run_until "phase5-reject-journey" "$TOKEN_MEMBER" "$RUN_REJECT" "WAITING_FOR_APPROVAL" "$WAIT_POLL_BUDGET"

approvals_page "phase5-reject-journey" "$TOKEN_ADMIN" "$RUN_REJECT"
PENDING_LINE="$(discover_pending_approval "$TMPD/approvals-$RUN_REJECT.json")" \
  || phase_fail "phase5-reject-journey" "approval discovery via GET /runs/$RUN_REJECT/approvals failed (expected exactly one PENDING item)"
IFS=$'\x1f' read -r APPROVAL_REJECT _ _ _ <<<"$PENDING_LINE"
assert_uuid "phase5-reject-journey" "approval_id" "$APPROVAL_REJECT"

# The ADMIN rejects (exercising the optional decision comment - redacted free text).
REJECT_KEY="$(new_uuid)"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_REJECT/approvals/$APPROVAL_REJECT" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $REJECT_KEY" \
  --data-binary '{"decision": "reject", "comment": "e2e reject journey"}'
expect_code "phase5-reject-journey" 200 "POST /runs/$RUN_REJECT/approvals/$APPROVAL_REJECT (admin reject)"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "REJECTED" ]] \
  || phase_fail "phase5-reject-journey" "the reject decision response is not REJECTED"
[[ "$(jget "$RESP_BODY" 'd["decisionActor"]')" == "$ADMIN_SUB" ]] \
  || phase_fail "phase5-reject-journey" "the decision actor is not the admin's subject claim"

# The refusal fails the run (the refusal commits with the decision transaction; poll defensively).
poll_run_until "phase5-reject-journey" "$TOKEN_MEMBER" "$RUN_REJECT" "FAILED" "$REFUSAL_POLL_BUDGET"

# The gate step FAILED; the gated side effect never executed.
assert_refusal_shape "phase5-reject-journey" "$TOKEN_MEMBER" "$RUN_REJECT" "the reject journey"

# The REJECT audit row: exactly one, verb REJECT, actor = the admin's subject claim.
audit_expect "phase5-reject-journey" "$APPROVAL_REJECT" "REJECT" "$ADMIN_SUB"

# The approval item is REJECTED (API observation).
approvals_page "phase5-reject-journey" "$TOKEN_ADMIN" "$RUN_REJECT"
st="$(approval_status_by_id "$TMPD/approvals-$RUN_REJECT.json" "$APPROVAL_REJECT")"
[[ "$st" == "REJECTED" ]] \
  || phase_fail "phase5-reject-journey" "the approval item is '${st:-absent}' (expected REJECTED)"

phase_pass "phase5-reject-journey" "reject journey: run FAILED, gated side effect never executed, REJECT audit row"

# ===========================================================================
# Phase 6: expiry journey
# ===========================================================================
phase_begin "phase6-expiry-journey"
IDEMPOTENCY_KEY="$(new_uuid)"
TRACEPARENT="00-$(python3 -c 'import secrets; print(secrets.token_hex(16))')-$(python3 -c 'import secrets; print(secrets.token_hex(8))')-01"
http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  -H "traceparent: $TRACEPARENT" \
  --data-binary "{\"workflowId\": \"$WF2_ID\"}"
expect_code "phase6-expiry-journey" 202 "POST /api/v1/runs (expiry journey)"
RUN_EXPIRY="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_EXPIRY" ]] || phase_fail "phase6-expiry-journey" "run response carries no id"
assert_uuid "phase6-expiry-journey" "run_id" "$RUN_EXPIRY"

poll_run_until "phase6-expiry-journey" "$TOKEN_MEMBER" "$RUN_EXPIRY" "WAITING_FOR_APPROVAL" "$WAIT_POLL_BUDGET"

approvals_page "phase6-expiry-journey" "$TOKEN_ADMIN" "$RUN_EXPIRY"
PENDING_LINE="$(discover_pending_approval "$TMPD/approvals-$RUN_EXPIRY.json")" \
  || phase_fail "phase6-expiry-journey" "approval discovery via GET /runs/$RUN_EXPIRY/approvals failed (expected exactly one PENDING item)"
IFS=$'\x1f' read -r APPROVAL_EXPIRY _ EXPIRY_DEADLINE _ <<<"$PENDING_LINE"
assert_uuid "phase6-expiry-journey" "approval_id" "$APPROVAL_EXPIRY"

# The gate's expirySeconds: 20 became a real deadline, observable over HTTP - the S16-03
# TTL write path (the production path now populates it; before S16-03 it stayed NULL).
[[ -n "$EXPIRY_DEADLINE" ]] \
  || phase_fail "phase6-expiry-journey" "the expirySeconds: 20 approval carries no expiry deadline (API: empty)"

# Decide NOTHING: the sweep (2 s cadence via approval-expiry-fixed-rate-ms) must expire the
# approval and fail the run within the budget (expiry 20 s + sweep + margin). Without the
# approval-expiry boot properties this journey times out by design.
poll_run_until "phase6-expiry-journey" "$TOKEN_MEMBER" "$RUN_EXPIRY" "FAILED" "$EXPIRY_POLL_BUDGET"

assert_refusal_shape "phase6-expiry-journey" "$TOKEN_MEMBER" "$RUN_EXPIRY" "the expiry journey"

# The EXPIRE audit row: exactly one, verb EXPIRE, actor = the stable service principal. The plan
# text names 'agentflow-approval-expiry'; ADR-023 (in the repo) replaced the per-scheduler actor
# with the stable 'agentflow-worker' subject - the script asserts the code's truth.
audit_expect "phase6-expiry-journey" "$APPROVAL_EXPIRY" "EXPIRE" "agentflow-worker"

approvals_page "phase6-expiry-journey" "$TOKEN_ADMIN" "$RUN_EXPIRY"
st="$(approval_status_by_id "$TMPD/approvals-$RUN_EXPIRY.json" "$APPROVAL_EXPIRY")"
[[ "$st" == "EXPIRED" ]] \
  || phase_fail "phase6-expiry-journey" "the approval item is '${st:-absent}' (expected EXPIRED)"

phase_pass "phase6-expiry-journey" "expiry journey: 20s TTL swept at the 2s rate, run FAILED, EXPIRE audit row under agentflow-worker"

# ===========================================================================
# Phase 7: isolation probes
# ===========================================================================
phase_begin "phase7-isolation"
UNKNOWN_ID="$(new_uuid)"
UNKNOWN_APPROVAL_ID="$(new_uuid)"

# Run read + steps read by the tenant-B member on the tenant-A run: the member lacks run:execute,
# so the access matrix denies with 403 authorization (the gate precedes the tenant mask) - the
# cross-tenant shape must still be IDENTICAL to the unknown-id shape.
shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE")"
shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID")"
assert_masked "run-read" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE/steps")"
shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/steps")"
assert_masked "steps-read" "$shape_cross" "$shape_missing"

# The decision endpoint: the tenant-B member POSTs a decision on the tenant-A approval. The
# caller lacks run:approve, so the matrix denies with 403 authorization before the controller -
# foreign and unknown ids must render the identical denial shape (the single 403/404 policy,
# invariant 1).
shape_cross="$(probe_shape_post "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_APPROVE/approvals/$APPROVAL_APPROVE")"
shape_missing="$(probe_shape_post "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/approvals/$UNKNOWN_APPROVAL_ID")"
assert_masked "approval-decide" "$shape_cross" "$shape_missing"

# The document-read probe: the tenant-B member HOLDS document:read, so this one passes the
# access matrix and reaches the tenant mask - foreign and unknown document ids must render the
# identical 404 not_found shape.
shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/documents/$DOC_ID_Q1")"
shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/documents/$UNKNOWN_ID")"
assert_masked_404 "document-read" "$shape_cross" "$shape_missing"

phase_pass "phase7-isolation" "cross-tenant and unknown-id denials identical (run-read, steps-read, approval-decide, document-read)"

# ===========================================================================
# Phase 8: summary
# ===========================================================================
phase_begin "summary"
echo
info "phase results:"
printf '  %-28s %s\n' "phase" "result"
printf '  %-28s %s\n' "---------------------------" "------"
while IFS='|' read -r phase_name phase_result; do
  printf '  %-28s %s\n' "$phase_name" "$phase_result"
done <"$PHASE_LOG"
if [[ ${#FAILED_PHASES[@]} -eq 0 ]]; then
  echo
  pass "E2E APPROVAL: PASS"
else
  echo
  fail "E2E APPROVAL: FAIL"
  info "failed phases: ${FAILED_PHASES[*]}"
  exit 1
fi