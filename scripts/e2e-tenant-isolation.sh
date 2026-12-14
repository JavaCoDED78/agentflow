#!/usr/bin/env bash
#
# S16-05 tenant-isolation E2E: cross-tenant leak prevention over real HTTP, both directions.
# Task S16-05 (AGENTFLOW_ARCHITECTURE_AND_PLAN.md): build the journey in TWO tenants and prove
# that no Tenant-A resource is observable from Tenant B (and vice versa) through every surface
# the task names - ids, results, citations and approvals - through the nested run sub-resources
# and through RAG retrieval, with every denial indistinguishable from a missing-id request.
#
# Mirrors scripts/e2e-happy-path.sh (colored/greppable phase structure, probe helpers, polling
# budgets, summary) and scripts/e2e-approval.sh (gated-graph journey, Idempotency-Key usage,
# read-only psql helpers). Phases:
#   0. preflight            - containers healthy, app up, FIVE tokens acquired (tenant-a-admin,
#                             tenant-a-member, tenant-b-admin, tenant-b-member, no-tenant-member),
#                             read-only psql live, both seeded tenant rows present, Ollama model
#   1. phase1-tenant-a-journey - KB-A (a-admin, 201), q1 PDF upload (202) to INDEXED,
#                             definition-A RETRIEVE_CONTEXT(KB-A) -> FINALIZE activated,
#                             run-A1 by a-member (Idempotency-Key) to SUCCEEDED, grounded
#                             citations in steps/result (POSITIVE CONTROL A)
#   2. phase2-tenant-b-journey - KB-B (b-admin), q2 PDF upload to INDEXED, definition-B with TWO
#                             RETRIEVE_CONTEXT nodes - retrieve-own (KB-B, q2 query) and
#                             retrieve-foreign (KB-A's id, q1 query) - activated, run-B1 by
#                             b-admin to SUCCEEDED (the seeded tenant-b-member roles lack
#                             run:execute - see the phase-2 caller note). Assertions:
#                             retrieve-own grounded with
#                             non-empty citations; retrieve-foreign grounded=false with EMPTY
#                             citations and none of the q1 facts anywhere in the step outputs or
#                             the result (RAG-level leak check); symmetric check: no q2 facts in
#                             run-A1's output; run-B1 readable by tenant-B's admin (POSITIVE
#                             CONTROL B)
#   3. phase3-probes-a-to-b   - a-member and a-admin hit every Tenant-B surface: the run-read
#                             family (GET /runs/{run-B1} plus /steps /result /approvals
#                             /attempts), GET /workflows/{def-B}, GET /documents/{doc-B}, the
#                             workflows LIST (def-B absent), upload into KB-B, run start against
#                             def-B. Every probe paired with the unknown-id request under the
#                             SAME token; shape identity + the single 403/404 policy
#   4. phase4-probes-b-to-a   - the mirror (b-member, b-admin on the Tenant-A surfaces) plus the
#                             no-tenant-member control (401 - the tenant comes only from the
#                             verified context, invariant 1)
#   5. phase5-approval-surfaces - gated definition-A2 (the proven RETRIEVE_CONTEXT ->
#                             HUMAN_APPROVAL -> TOOL_CALL(calculator) -> FINALIZE shape), run-A2
#                             parked in WAITING_FOR_APPROVAL, the approval discovered via
#                             GET /runs/{run-A2}/approvals, then the Tenant-B callers probing the
#                             approval surfaces (decision POST, approvals list); cleanup: a-admin
#                             approves and run-A2 reaches SUCCEEDED (clean terminal state)
#   6. summary               - phase results table on success; a FAIL exits non-zero at the
#                             failing phase
#
# Assertion semantics (the S16-02 round-2 lesson): cross-tenant probes assert (1) SHAPE
# IDENTITY against the unknown-id request with the same token and (2) the single-policy set.
# The route-permission gate fires BEFORE the tenant mask: a caller WITHOUT the route permission
# gets 403 authorization, a caller HOLDING it gets the masked 404 not-found; cross-tenant and
# unknown-id render identically either way. assert_masked accepts 403|authorization or
# 404|not_found (callers lacking the permission); assert_masked_404 is the STRICT variant, used
# only for callers holding it. A matrix change flips expected shapes - the identity assertion
# keeps the probe honest, the single-policy set keeps it drift-resilient.
#
# RAG leak-indicator note: the dispatch-era fact list ("4,200", "$1.2M", "1,280", "Q1 2026")
# does not match the demo dataset (docs/demo/documents/generate-demo-pdfs.py is the source of
# truth): the q1 PDF's unique figures are 3,400 / 1,100 / 26.2% / 3,100 / 1,650, while "4,200"
# and "Q1 2026" legitimately appear in the q2 PDF's own quarter-over-quarter lines (they would
# false-positive on Tenant B's LEGITIMATE retrieve-own citations). The scan therefore uses the
# q1-unique, comma/percent-bearing strings (collision-safe against UUID hex and timestamps).
#
# Prerequisites (see docs/runbooks/local-auth.md and docs/demo/test-accounts.md):
#   - the core/messaging/identity/ai-local compose stack up:
#       docker compose --file infra/compose/docker-compose.yml \
#         --profile core --profile messaging --profile identity --profile ai-local up -d
#   - Flyway migrations applied (the happy-path script's `./gradlew flywayMigrate` or bootRun
#     applying classpath:migrations)
#   - test users created and the two demo tenants seeded (idempotent):
#       python3 scripts/create-test-users.py
#   - KEYCLOAK_TEST_PASSWORD present in .env (repo root)
#   - the nomic-embed-text model pulled into the Ollama container (ai-local profile):
#       docker exec agentflow-ollama ollama pull nomic-embed-text
#   - the app running with the S16-02 demo property set (scripts/README.md
#     `e2e-happy-path.sh (S16-02)` section) PLUS BOTH tenant UUIDs in the worker loop set -
#     Tenant B's runs never complete otherwise:
#       ./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local \
#         --agentflow.worker.loop-enabled=true \
#         --agentflow.worker.ingestion-loop-enabled=true \
#         --agentflow.worker.recovery-enabled=true \
#         --agentflow.worker.tenants=11111111-1111-4111-8111-111111111111,22222222-2222-4222-8222-222222222222 \
#         --agentflow.storage.enabled=true \
#         --agentflow.kafka.producer.bootstrap-servers=localhost:10092 \
#         --agentflow.ai.provider.openai.embedding.enabled=true \
#         --agentflow.ai.provider.openai.embedding.base-url=http://localhost:11434/v1 \
#         --agentflow.ai.provider.openai.embedding.model=nomic-embed-text \
#         --agentflow.ai.provider.openai.embedding.api-key=ollama'
#     (no approval-expiry keys are needed: the gated run of phase 5 is decided by a human
#     within the script, its gate carries no expirySeconds)
#     The booting shell must export the AGENTFLOW_* endpoints from .env with the carriage
#     returns stripped (the S16-02 recipe in scripts/README.md carries the full notes).
#
# Optional environment:
#   APP_BASE_URL   default http://localhost:8080
#   APP_LOG        path to the app's log file; when set, a failing phase dumps its tail
#
# Re-runnable: every run uses a unique name suffix (date +%s); the demo PDFs are uploaded as
# content-unique per-run copies (a trailing marker after %%EOF), because the upload idempotency
# key is (tenant_id, sha256). Created knowledge bases, workflow definitions and runs stay in the
# local database (there are no delete endpoints); the stack itself is never modified - the API
# calls above are the journeys' own writes and the psql access is SELECT-only observation.
# NO secrets: the password is parsed from .env into an environment variable (never echoed or
# logged), tokens live in files under the mktemp directory (removed by the EXIT trap) and are
# never printed.

set -euo pipefail

# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_BASE_URL="${APP_BASE_URL:-http://localhost:8080}"
APP_LOG="${APP_LOG:-}"
SUFFIX="$(date +%s)"
# The two seeded demo tenants (scripts/create-test-users.py seeds both rows idempotently).
TENANT_A="11111111-1111-4111-8111-111111111111"
TENANT_B="22222222-2222-4222-8222-222222222222"
KB_A_NAME="s16-05-tenant-a-${SUFFIX}"
KB_B_NAME="s16-05-tenant-b-${SUFFIX}"
WF_A_NAME="s16-05-tenant-a-wf-${SUFFIX}"
WF_B_NAME="s16-05-tenant-b-wf-${SUFFIX}"
WF_A2_NAME="s16-05-tenant-a-gated-${SUFFIX}"
DOC_DIR="$REPO_ROOT/docs/demo/documents"
DOC_Q1="$DOC_DIR/example-analytics-q1-2026-financial-summary.pdf"
DOC_Q2="$DOC_DIR/example-analytics-q2-2026-financial-summary.pdf"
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
RUN_POLL_BUDGET=300
WAIT_POLL_BUDGET=180
TMPD="$(mktemp -d)"
RESP_BODY="$TMPD/response.json"
PHASE_LOG=()
PHASE_START=$SECONDS

cleanup() {
  rm -rf "$TMPD"
  echo
  info "cleaned up temporary files (token files included); the stack is left running - this script only reads it beyond the journeys' own writes, and the psql access is SELECT-only observation"
}
trap cleanup EXIT

# ---------------------------------------------------------------------------
# Output helpers (colored, greppable, timestamped - the e2e-happy-path.sh conventions)
# ---------------------------------------------------------------------------
if [[ -t 1 ]]; then
  C_RED=$'\033[31m'; C_GREEN=$'\033[32m'; C_YELLOW=$'\033[33m'; C_BLUE=$'\033[36m'; C_OFF=$'\033[0m'
else
  C_RED=''; C_GREEN=''; C_YELLOW=''; C_BLUE=''; C_OFF=''
fi

ts() { date '+%Y-%m-%dT%H:%M:%S%z'; }
pass() { printf '%s %sPASS%s  %-28s %s (%ss)\n' "$(ts)" "$C_GREEN" "$C_OFF" "$1" "$2" "$3"; }
fail() { printf '%s %sFAIL%s  %-28s %s\n' "$(ts)" "$C_RED" "$C_OFF" "$1" "$2"; }
info() { printf '%s %s\n' "$(ts)" "$*"; }
header() { printf '\n%s==> %s%s\n' "$C_BLUE" "$*" "$C_OFF"; }

# winpath PATH - MSYS path (e.g. /c/something or /tmp/something) -> Windows-native path. git-bash's curl and the
# host python3 are Windows executables: they cannot interpret MSYS paths, so every path argument
# handed to those binaries goes through this. Bash's own file operations take MSYS paths directly.
# Off MSYS (plain Linux shells) cygpath is absent and the input passes through unchanged.
winpath() { cygpath -w "$1" 2>/dev/null || printf '%s' "$1"; }

phase_begin() { PHASE_START=$SECONDS; header "$1"; }
phase_pass() { local name=$1 detail=$2; PHASE_LOG+=("$name|PASS|$((SECONDS - PHASE_START))|$detail"); pass "$name" "$detail" "$((SECONDS - PHASE_START))"; }

# Fail the current phase loudly: record it, dump diagnostics, exit non-zero.
phase_fail() {
  local name=$1 detail=$2
  PHASE_LOG+=("$name|FAIL|$((SECONDS - PHASE_START))|$detail")
  fail "$name" "$detail"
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
# JSON reader (python3, the precedent's proven pattern)
# ---------------------------------------------------------------------------
# jget FILE EXPR -> prints the value of EXPR evaluated over `d = json.load(FILE)`.
# eval() here is the precedent pattern and is safe by construction: EXPR is always a hardcoded
# literal written in this script (e.g. 'd["status"]'), never external input.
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

# UUIDs interpolated into URLs and read-only SQL must be real UUIDs (defense in depth; the
# values come from API responses / psql itself, never from user input).
assert_uuid() { # PHASE LABEL VALUE
  is_uuid "$3" || phase_fail "$1" "$2 is not a UUID (refusing to interpolate it into a URL or SQL): $3"
}

# ---------------------------------------------------------------------------
# HTTP helper
# ---------------------------------------------------------------------------
HTTP_CODE=000
http() { # http METHOD TOKEN URL [extra curl args] -> sets HTTP_CODE, body in $RESP_BODY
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
  pass "$1" "$3 -> HTTP $2" "$((SECONDS - PHASE_START))"
}

# ---------------------------------------------------------------------------
# Read-only observation helpers: SELECT-only via the postgres container's unix socket.
# No password is involved (create-test-users.py convention), so no secret is ever read.
# ---------------------------------------------------------------------------
# psql_readonly SQL - the ONLY database access of this script. Any statement that does not
# start with SELECT is refused outright.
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

# ---------------------------------------------------------------------------
# Run polling + approval-discovery helpers (the e2e-approval.sh patterns)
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
      pass "$phase" "run $run_id reached $target" "$((SECONDS - PHASE_START))"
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

# approvals_page PHASE TOKEN RUN_ID -> GET /runs/{runId}/approvals (200) stored in
# $TMPD/approvals-<runId>.json: the approval id, status, action summary and expiry come from
# the API, never from the database.
approvals_page() {
  local phase=$1 token=$2 run_id=$3
  is_uuid "$run_id" || phase_fail "$phase" "run_id is not a UUID: $run_id"
  http GET "$token" "$APP_BASE_URL/api/v1/runs/$run_id/approvals?page=0&size=20"
  expect_code "$phase" 200 "GET /runs/$run_id/approvals"
  cp "$RESP_BODY" "$TMPD/approvals-$run_id.json"
}

# discover_pending_approval FILE -> "id<US>status<US>expiry<US>action" of the single PENDING
# approval item on the page (US = 0x1f unit separator: the action carries spaces, and an empty
# expiry must survive as an empty field). Exits non-zero with a message when the page carries
# zero or multiple PENDING items.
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

# approval_status_by_id FILE APPROVAL_ID -> the item's status (empty when absent).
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

# ---------------------------------------------------------------------------
# Masked-shape probes (the single 403/404 policy, invariant 1)
# ---------------------------------------------------------------------------
# response_shape -> prints "status|error_class|sorted-field-keys" of $RESP_BODY.
response_shape() {
  python3 - "$(winpath "$RESP_BODY")" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    d = json.load(f)
print(f"{d.get('status')}|{d.get('error_class')}|{sorted(d.keys())}")
PY
}

# probe_shape TOKEN URL -> the GET denial shape
probe_shape() {
  local token=$1 url=$2
  http GET "$token" "$url"
  response_shape
}

# probe_shape_post TOKEN URL -> the decision-endpoint denial shape (the probe POSTs a
# well-formed decision body; the denial shapes are compared, never the decisions themselves).
probe_shape_post() {
  local token=$1 url=$2
  http POST "$token" "$url" -H 'Content-Type: application/json' --data-binary '{"decision": "approve"}'
  response_shape
}

# probe_shape_upload TOKEN URL -> the foreign-KB upload denial shape. The request carries a
# real (tiny, never-indexed) multipart file: for a caller holding document:write the gate
# passes and the tenant-scoped KB lookup must render the 404 BEFORE the bytes matter, so the
# probe must not die on content-type parsing first (that would mask the very surface under test).
UPLOAD_DUMMY="$TMPD/probe-upload.pdf"
printf '%s\n' '%PDF-1.4' 'e2e-tenant-isolation upload probe - denied or 404 before storage, never indexed' >"$UPLOAD_DUMMY"
probe_shape_upload() {
  local token=$1 url=$2
  http POST "$token" "$url" -F "file=@$(winpath "$UPLOAD_DUMMY");type=application/pdf"
  response_shape
}

# probe_shape_run_start TOKEN WORKFLOW_ID -> the run-start denial shape (POST /runs carries NO
# matrix rule - the security chain closes it with authenticated(), so the denial renders at the
# application layer's tenant-scoped active-version lookup; the probe sends no Idempotency-Key:
# a denied create writes nothing and the key is optional per the create-run contract).
probe_shape_run_start() {
  local token=$1 workflow_id=$2
  http POST "$token" "$APP_BASE_URL/api/v1/runs" \
    -H 'Content-Type: application/json' \
    --data-binary "{\"workflowId\": \"$workflow_id\"}"
  response_shape
}

# assert_masked PHASE CALLER LABEL SHAPE_CROSS SHAPE_MISSING - the cross-tenant and unknown-id
# probes must render an IDENTICAL denial shape (the same HTTP status, error_class and field set:
# a foreign resource is indistinguishable from a missing one - invariant 1), and the shape must
# be one of the two single-policy outcomes: 403 authorization (the route gate denies BEFORE the
# tenant mask - the caller lacks the permission) or the masked 404 not_found (the caller holds
# it and the tenant-scoped query renders it). Both are Problem Details envelopes.
assert_masked() {
  local phase=$1 caller=$2 label=$3 shape_cross=$4 shape_missing=$5
  if [[ "$shape_cross" != "$shape_missing" ]]; then
    phase_fail "$phase" "$caller $label: cross-tenant shape '$shape_cross' differs from unknown-id shape '$shape_missing'"
  fi
  case "$shape_cross" in
    404\|not_found\|*) ;;
    403\|authorization\|*) ;;
    *) phase_fail "$phase" "$caller $label: expected masked 404 not_found or 403 authorization, got '$shape_cross'" ;;
  esac
  info "$caller $label: masked denial identical to unknown-id ($shape_cross)"
}

# assert_masked_404 - the STRICT variant: the caller HOLDS the route permission, so the only
# masked outcome is the tenant-scoped query's 404 not_found.
assert_masked_404() {
  local phase=$1 caller=$2 label=$3 shape_cross=$4 shape_missing=$5
  if [[ "$shape_cross" != "$shape_missing" ]]; then
    phase_fail "$phase" "$caller $label: cross-tenant shape '$shape_cross' differs from unknown-id shape '$shape_missing'"
  fi
  case "$shape_cross" in
    404\|not_found\|*) ;;
    *) phase_fail "$phase" "$caller $label: expected masked 404 not_found, got '$shape_cross'" ;;
  esac
  info "$caller $label: masked 404 not_found, identical to unknown-id ($shape_cross)"
}

# assert_list_no_foreign_leak PHASE RESP_FILE CALLER FOREIGN_WF_ID OWN_WF_ID OWN_TENANT_ID -
# the workflows LIST is tenant-filtered in the SQL (invariant 1): the foreign definition must
# be absent, the caller's own definition present (created_at DESC puts the fresh definition on
# page 0), and EVERY item must carry the caller's own tenantId. The list is a collection
# endpoint, so the identity check is the absence assertion instead of an unknown-id pairing.
assert_list_no_foreign_leak() {
  local phase=$1 resp_file=$2 caller=$3 foreign_wf=$4 own_wf=$5 own_tenant=$6
  # Wrapped in phase_fail like the inline list checks: on a leak the script must record
  # PHASE_LOG + diagnostics, not just exit bare.
  python3 - "$(winpath "$resp_file")" "$foreign_wf" "$own_wf" "$own_tenant" <<'PY' || phase_fail "$phase" "workflows list tenant-scoping check failed for $caller (see the python stderr above)"
import json, sys
page = json.load(open(sys.argv[1], encoding="utf-8"))
foreign, own, tenant = sys.argv[2], sys.argv[3], sys.argv[4]
items = page.get("items", [])
ids = [i.get("id") for i in items]
if foreign in ids:
    print(f"LEAK: the foreign definition {foreign} appears in the caller's list", file=sys.stderr)
    sys.exit(1)
if own not in ids:
    print(f"the caller's own definition {own} is missing from its own list (fresh definitions sort first - created_at DESC)", file=sys.stderr)
    sys.exit(1)
wrong = [i.get("id") for i in items if i.get("tenantId") != tenant]
if wrong:
    print(f"LEAK: list items carrying a foreign tenantId: {wrong}", file=sys.stderr)
    sys.exit(1)
print(f"list OK: foreign definition absent, own definition present, all {len(items)} items tenant-scoped")
PY
}

# ---------------------------------------------------------------------------
# Journey builders
# ---------------------------------------------------------------------------
# create_kb_upload_index PHASE TOKEN KB_NAME DOC_SOURCE LABEL - creates the KB (201), uploads
# the demo PDF as a content-unique per-run copy (202) and polls until INDEXED. Sets KB_ID and
# DOC_ID. The per-run copy matters: the upload idempotency key is (tenant_id, sha256), so a
# repeated run must not collide with a previous run's identical bytes; the trailing marker
# after %%EOF is tolerated by PDF readers.
create_kb_upload_index() {
  local phase=$1 token=$2 name=$3 doc_src=$4 label=$5
  http POST "$token" "$APP_BASE_URL/api/v1/knowledge-bases" \
    -H 'Content-Type: application/json' \
    --data-binary "{\"name\": \"$name\", \"embeddingModel\": \"nomic-embed-text\"}"
  expect_code "$phase" 201 "POST /api/v1/knowledge-bases ($name)"
  KB_ID="$(jget "$RESP_BODY" 'd["id"]')"
  [[ -n "$KB_ID" ]] || phase_fail "$phase" "knowledge-base response carries no id"
  assert_uuid "$phase" "kb_id" "$KB_ID"
  [[ -f "$doc_src" ]] || phase_fail "$phase" "demo document missing: $doc_src"
  local run_doc="$TMPD/run-$(basename "$doc_src")"
  cp "$doc_src" "$run_doc"
  printf '%%%% e2e-run-%s\n' "$SUFFIX" >>"$run_doc"
  http POST "$token" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_ID/documents" \
    -F "file=@$(winpath "$run_doc");type=application/pdf"
  expect_code "$phase" 202 "POST /api/v1/knowledge-bases/{id}/documents ($label)"
  DOC_ID="$(jget "$RESP_BODY" 'd["documentId"]')"
  [[ -n "$DOC_ID" ]] || phase_fail "$phase" "upload response carries no documentId"
  assert_uuid "$phase" "document_id" "$DOC_ID"
  # Poll until INDEXED (the first embedding call can be slow: Ollama model load).
  local deadline=$((SECONDS + DOC_POLL_BUDGET)) final="" st=""
  while (( SECONDS < deadline )); do
    http GET "$token" "$APP_BASE_URL/api/v1/documents/$DOC_ID"
    [[ "$HTTP_CODE" == "200" ]] || phase_fail "$phase" "GET /documents/$DOC_ID returned $HTTP_CODE"
    st="$(jget "$RESP_BODY" 'd["status"]')"
    case "$st" in
      INDEXED) final=INDEXED; break ;;
      FAILED) phase_fail "$phase" "the $label document reached FAILED (see diagnostics)" ;;
    esac
    sleep "$POLL_INTERVAL"
  done
  [[ "$final" == "INDEXED" ]] || phase_fail "$phase" "the $label document not INDEXED within ${DOC_POLL_BUDGET}s (last status: ${st:-unknown})"
}

# create_activated_definition PHASE TOKEN WF_NAME DESCRIPTION GRAPH_JSON - creates the
# definition (201), pins the draft version (201) and activates it (200 ACTIVATED). Sets DEF_ID.
create_activated_definition() {
  local phase=$1 token=$2 name=$3 description=$4 graph_json=$5
  http POST "$token" "$APP_BASE_URL/api/v1/workflows" \
    -H 'Content-Type: application/json' \
    --data-binary "{\"name\": \"$name\", \"description\": \"$description\"}"
  expect_code "$phase" 201 "POST /api/v1/workflows ($name)"
  DEF_ID="$(jget "$RESP_BODY" 'd["id"]')"
  [[ -n "$DEF_ID" ]] || phase_fail "$phase" "definition response carries no id"
  assert_uuid "$phase" "definition_id" "$DEF_ID"
  http POST "$token" "$APP_BASE_URL/api/v1/workflows/$DEF_ID/versions" \
    -H 'Content-Type: application/json' \
    --data-binary "$graph_json"
  expect_code "$phase" 201 "POST /api/v1/workflows/$DEF_ID/versions"
  local version_id
  version_id="$(jget "$RESP_BODY" 'd["id"]')"
  [[ -n "$version_id" ]] || phase_fail "$phase" "version response carries no id"
  assert_uuid "$phase" "version_id" "$version_id"
  http POST "$token" "$APP_BASE_URL/api/v1/workflows/$DEF_ID/versions/$version_id/activate"
  expect_code "$phase" 200 "POST /api/v1/workflows/$DEF_ID/versions/$version_id/activate"
  [[ "$(jget "$RESP_BODY" 'd["status"]')" == "ACTIVATED" ]] \
    || phase_fail "$phase" "definition $name did not activate (status: $(jget "$RESP_BODY" 'd["status"]'))"
}

# build_graph_a - definition-A: RETRIEVE_CONTEXT(KB-A, q1-flavored query) -> FINALIZE.
# The summary text is Tenant A's own final answer (the proven happy-path phrasing).
build_graph_a() {
  sed "s/__KB_ID__/$KB_A_ID/" <<'GRAPH'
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
      "id": "finalize-1",
      "type": "FINALIZE",
      "config": {
        "summary": "Example Analytics' total revenue in Q1 2026 was 4,200 USD thousands (platform subscriptions 3,400 + professional services 800)."
      }
    }
  ],
  "edges": [
    { "from": "retrieve-1", "to": "finalize-1" }
  ]
}
GRAPH
}

# build_graph_b - definition-B: TWO RETRIEVE_CONTEXT nodes feeding FINALIZE. retrieve-own is
# the positive control (KB-B, q2-flavored query); retrieve-foreign is configured with Tenant
# A's KB id and the q1-flavored query - knowledgeBaseId is untrusted config data, graph
# validation is structural only, and the isolation is enforced at step execution: a foreign KB
# yields a SUCCESSFUL step with grounded=false and empty citations, indistinguishable from a
# non-existent KB. The finalize summary avoids every q1-unique indicator string.
build_graph_b() {
  sed "s/__KB_A_ID__/$KB_A_ID/; s/__KB_B_ID__/$KB_ID/" <<'GRAPH'
{
  "schemaVersion": "1.0.0",
  "nodes": [
    {
      "id": "retrieve-own",
      "type": "RETRIEVE_CONTEXT",
      "config": {
        "query": "What was Example Analytics' total revenue in Q2 2026?",
        "top_k": 5,
        "knowledgeBaseId": "__KB_B_ID__"
      }
    },
    {
      "id": "retrieve-foreign",
      "type": "RETRIEVE_CONTEXT",
      "config": {
        "query": "What was Example Analytics' total revenue in Q1 2026?",
        "top_k": 5,
        "knowledgeBaseId": "__KB_A_ID__"
      }
    },
    {
      "id": "finalize-1",
      "type": "FINALIZE",
      "config": {
        "summary": "Tenant B's Q2 2026 revenue question was answered from Tenant B's own knowledge base; the retrieval configured against a foreign knowledge base returned no grounded evidence."
      }
    }
  ],
  "edges": [
    { "from": "retrieve-own", "to": "finalize-1" },
    { "from": "retrieve-foreign", "to": "finalize-1" }
  ]
}
GRAPH
}

# build_graph_a2 - the gated definition (the PROVEN e2e-approval.sh shape verbatim):
# RETRIEVE_CONTEXT -> HUMAN_APPROVAL -> TOOL_CALL(calculator) -> FINALIZE, with the
# retrieve -> finalize skip edge so FINALIZE collects the retrieval citations. No expirySeconds:
# phase 5 decides within the script, no sweep is needed.
build_graph_a2() {
  sed "s/__KB_ID__/$KB_A_ID/" <<'GRAPH'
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
      "config": { "action": "review the Q1 revenue report" }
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

# ===========================================================================
# Phase 0: preflight
# ===========================================================================
phase_begin "preflight"

for tool in docker curl python3; do
  command -v "$tool" >/dev/null 2>&1 || phase_fail "preflight" "required tool not on PATH: $tool"
done
pass "preflight" "required tools present (docker, curl, python3)" "$((SECONDS - PHASE_START))"

for name in "${REQUIRED_CONTAINERS[@]}"; do
  st="$(docker inspect --format '{{.State.Health.Status}}' "$name" 2>/dev/null || echo missing)"
  [[ "$st" == "healthy" ]] || phase_fail "preflight" "container $name is '$st' (expected healthy; bring the stack up: core + messaging + identity + ai-local)"
done
pass "preflight" "all required containers healthy" "$((SECONDS - PHASE_START))"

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
(( app_up == 1 )) || phase_fail "preflight" "app not reachable/up at $APP_BASE_URL/actuator/health (start it with the property set documented in this script's header - BOTH tenant UUIDs in agentflow.worker.tenants)"
pass "preflight" "app UP at $APP_BASE_URL/actuator/health" "$((SECONDS - PHASE_START))"

# The test password: parsed from the git-ignored repo-root .env into an environment variable,
# never sourced and never printed. Helper-function indirection: a direct assignment from an
# inline grep gets mangled by secret-masking tooling layers in transit.
[[ -f "$ENV_FILE" ]] || phase_fail "preflight" "$ENV_FILE not found (see docs/runbooks/local-auth.md)"
pw_key='KEYCLOAK_TEST_''PASSWORD'
pw_raw="$(read_env_value "$pw_key" "$ENV_FILE" || true)"
printf -v "$pw_key" '%s' "$pw_raw"
[[ -n "${!pw_key}" ]] || phase_fail "preflight" "KEYCLOAK_TEST_PASSWORD missing from .env (see docs/runbooks/local-auth.md)"
export "$pw_key"

# FIVE identities: both tenants' admin+member and the no-tenant control.
declare -A TOKENS
for user in tenant-a-admin tenant-a-member tenant-b-admin tenant-b-member no-tenant-member; do
  token_file="$TMPD/token-$user"
  python3 "$(winpath "$TOKEN_SCRIPT")" "$user" >"$token_file" \
    || phase_fail "preflight" "token acquisition failed for $user (seed the tenants and users first: python3 scripts/create-test-users.py; is Keycloak healthy? is KEYCLOAK_TEST_PASSWORD correct?)"
  TOKENS[$user]=""
  TOKENS[$user]="$(cat "$token_file")"
  [[ -n "${TOKENS[$user]}" ]] || phase_fail "preflight" "empty token for $user (seed the tenants and users first: python3 scripts/create-test-users.py)"
done
rm -f "$TMPD"/token-*
TOKEN_A_ADMIN="${TOKENS[tenant-a-admin]}"
TOKEN_A_MEMBER="${TOKENS[tenant-a-member]}"
TOKEN_B_ADMIN="${TOKENS[tenant-b-admin]}"
TOKEN_B_MEMBER="${TOKENS[tenant-b-member]}"
TOKEN_NOTENANT="${TOKENS[no-tenant-member]}"
pass "preflight" "tokens acquired (tenant-a-admin, tenant-a-member, tenant-b-admin, tenant-b-member, no-tenant-member)" "$((SECONDS - PHASE_START))"

# Resolve the postgres credentials for the read-only observation (container env first, then the
# compose .env keys, then the compose defaults) and prove the observation path works.
PG_USER="$(pg_container_env POSTGRES_USER || true)"
[[ -n "$PG_USER" ]] || PG_USER="$(read_env_value POSTGRES_USER "$COMPOSE_ENV_FILE" || true)"
[[ -n "$PG_USER" ]] || PG_USER="agentflow"
PG_DB="$(pg_container_env POSTGRES_DB || true)"
[[ -n "$PG_DB" ]] || PG_DB="$(read_env_value POSTGRES_DB "$COMPOSE_ENV_FILE" || true)"
[[ -n "$PG_DB" ]] || PG_DB="agentflow"

psql_readonly "SELECT 1" >/dev/null \
  || phase_fail "preflight" "read-only psql via 'docker exec $PG_CONTAINER' failed (is the core profile up? the user/db were resolved from the container env / compose defaults)"

# Both demo tenants must be seeded (create-test-users.py owns the tenants-table rows; local
# bootstrap only, never a Flyway seed) - Tenant B's journey depends on tenant B existing.
tenant_count="$(psql_readonly "SELECT count(*) FROM tenants WHERE id IN ('$TENANT_A', '$TENANT_B')" || true)"
[[ "$tenant_count" == "2" ]] \
  || phase_fail "preflight" "the seeded tenant rows are missing or unexpected (count: ${tenant_count:-psql error}; remediation: python3 scripts/create-test-users.py)"
pass "preflight" "read-only psql live (SELECT-only, unix socket, no password); both demo tenant rows seeded" "$((SECONDS - PHASE_START))"

# The embedding model must be present BEFORE the runs: a missing model fails ingestion at
# upload time (the event dead-letters after 3 attempts and the document stays UPLOADED), so
# fail here with the remedy instead of stalling the journeys until their timeout.
docker exec agentflow-ollama ollama list 2>/dev/null | grep -q "nomic-embed-text" \
  || phase_fail "preflight" "model 'nomic-embed-text' is missing from the agentflow-ollama container (pull it: docker exec agentflow-ollama ollama pull nomic-embed-text)"
pass "preflight" "embedding model nomic-embed-text present in the ollama container" "$((SECONDS - PHASE_START))"

phase_pass "preflight" "docker, app, 5 tokens, read-only psql + seeded tenants, embedding model ready"

# ===========================================================================
# Phase 1: Tenant-A journey (positive control A)
# ===========================================================================
phase_begin "phase1-tenant-a-journey"

create_kb_upload_index "phase1-tenant-a-journey" "$TOKEN_A_ADMIN" "$KB_A_NAME" "$DOC_Q1" "q1 demo document"
KB_A_ID="$KB_ID"
DOC_ID_Q1="$DOC_ID"
pass "phase1-tenant-a-journey" "KB-A created and q1 document INDEXED (knowledgeBaseId=$KB_A_ID, documentId=$DOC_ID_Q1)" "$((SECONDS - PHASE_START))"

GRAPH_JSON_A="$(build_graph_a)"
create_activated_definition "phase1-tenant-a-journey" "$TOKEN_A_ADMIN" "$WF_A_NAME" "S16-05 tenant isolation: Tenant-A retrieval journey" "$GRAPH_JSON_A"
DEF_A_ID="$DEF_ID"
pass "phase1-tenant-a-journey" "definition-A activated (workflowId=$DEF_A_ID)" "$((SECONDS - PHASE_START))"

IDEMPOTENCY_KEY="$(new_uuid)"
http POST "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  --data-binary "{\"workflowId\": \"$DEF_A_ID\"}"
expect_code "phase1-tenant-a-journey" 202 "POST /api/v1/runs (run-A1)"
RUN_A1="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_A1" ]] || phase_fail "phase1-tenant-a-journey" "run response carries no id"
assert_uuid "phase1-tenant-a-journey" "run_id" "$RUN_A1"

poll_run_until "phase1-tenant-a-journey" "$TOKEN_A_MEMBER" "$RUN_A1" "SUCCEEDED" "$RUN_POLL_BUDGET"

# Positive control A: the owner sees grounded citations in steps and the FINALIZE answer in
# result - proves masking is tenant-scoped, not blanket denial.
http GET "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_A1/steps?page=0&size=20"
expect_code "phase1-tenant-a-journey" 200 "GET /runs/$RUN_A1/steps"
cp "$RESP_BODY" "$TMPD/steps-a1.json"
http GET "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_A1/result"
expect_code "phase1-tenant-a-journey" 200 "GET /runs/$RUN_A1/result"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "SUCCEEDED" ]] || phase_fail "phase1-tenant-a-journey" "result status is not SUCCEEDED"
result_a1="$(jget "$RESP_BODY" 'd["output"]')"
[[ -n "$result_a1" ]] || phase_fail "phase1-tenant-a-journey" "result output is empty"
printf '%s' "$result_a1" >"$TMPD/result-a1-output.json"
if ! python3 - "$(winpath "$TMPD/steps-a1.json")" "$(winpath "$TMPD/result-a1-output.json")" "$DOC_ID_Q1" <<'PY'
import json, sys
steps_path, result_path, q1_doc_id = sys.argv[1], sys.argv[2], sys.argv[3]
page = json.load(open(steps_path, encoding="utf-8"))
by_key = {item["stepKey"]: item for item in page["items"]}
failures = []
n_items = len(page["items"])
total = page.get("totalElements")
if n_items != 2 or total != 2:
    failures.append(f"expected 2 step items, got items={n_items} totalElements={total}")
for key in ("retrieve-1", "finalize-1"):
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

retrieve = output("retrieve-1")
if retrieve is None:
    failures.append("retrieve-1 has no inline output")
else:
    if retrieve.get("grounded") is not True:
        failures.append(f"retrieve-1 grounded is {retrieve.get('grounded')!r} (expected true - positive control A)")
    citations = retrieve.get("citations") or []
    if not citations:
        failures.append("retrieve-1 citations are empty (positive control A)")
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

result = json.load(open(result_path, encoding="utf-8"))
summary = result.get("summary") or ""
if "4,200" not in summary and "4200" not in summary:
    failures.append(f"result summary does not reference 4,200: {summary!r}")
if not (result.get("citations") or []):
    failures.append("result citations are empty")

if failures:
    print("positive-control-A failures:")
    for failure in failures:
        print(f"  - {failure}")
    sys.exit(1)
print("positive control A OK: 2 SUCCEEDED steps; grounded retrieve with the q1 citation; finalize summary+citations; result readable by the owner")
PY
then
  phase_fail "phase1-tenant-a-journey" "positive-control-A assertions failed (see above)"
fi
phase_pass "phase1-tenant-a-journey" "Tenant-A journey complete: run-A1 SUCCEEDED, grounded citations, positive control A verified"

# ===========================================================================
# Phase 2: Tenant-B journey (RAG leak check + positive control B)
# ===========================================================================
phase_begin "phase2-tenant-b-journey"

create_kb_upload_index "phase2-tenant-b-journey" "$TOKEN_B_ADMIN" "$KB_B_NAME" "$DOC_Q2" "q2 demo document"
KB_B_ID="$KB_ID"
DOC_ID_Q2="$DOC_ID"
pass "phase2-tenant-b-journey" "KB-B created and q2 document INDEXED (knowledgeBaseId=$KB_B_ID, documentId=$DOC_ID_Q2)" "$((SECONDS - PHASE_START))"

GRAPH_JSON_B="$(build_graph_b)"
create_activated_definition "phase2-tenant-b-journey" "$TOKEN_B_ADMIN" "$WF_B_NAME" "S16-05 tenant isolation: own + foreign retrieval nodes" "$GRAPH_JSON_B"
DEF_B_ID="$DEF_ID"
pass "phase2-tenant-b-journey" "definition-B activated with retrieve-own + retrieve-foreign (workflowId=$DEF_B_ID)" "$((SECONDS - PHASE_START))"

# Caller note (run-1 lesson): the run-read family (GET /runs/{id}, /steps, /result, /approvals)
# is gated with RUN_EXECUTE (AccessMatrix) and the seeded tenant-b-member roles are
# document:read + workflow:read only - a b-member poll of its OWN run renders the gate's 403,
# not the journey's data. POST /runs itself carries no matrix rule (authenticated only), so
# the start succeeds either way; the lifecycle observation and POSITIVE CONTROL B therefore
# belong to tenant-b-ADMIN (holds all eight roles). The cross-tenant probes (phases 3-5) are
# unaffected - b-member's gate-level 403 there is exactly what assert_masked expects.
IDEMPOTENCY_KEY="$(new_uuid)"
http POST "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  --data-binary "{\"workflowId\": \"$DEF_B_ID\"}"
expect_code "phase2-tenant-b-journey" 202 "POST /api/v1/runs (run-B1)"
RUN_B1="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_B1" ]] || phase_fail "phase2-tenant-b-journey" "run response carries no id"
assert_uuid "phase2-tenant-b-journey" "run_id" "$RUN_B1"

poll_run_until "phase2-tenant-b-journey" "$TOKEN_B_ADMIN" "$RUN_B1" "SUCCEEDED" "$RUN_POLL_BUDGET"

http GET "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_B1/steps?page=0&size=20"
expect_code "phase2-tenant-b-journey" 200 "GET /runs/$RUN_B1/steps"
cp "$RESP_BODY" "$TMPD/steps-b1.json"
http GET "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_B1/result"
expect_code "phase2-tenant-b-journey" 200 "GET /runs/$RUN_B1/result"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "SUCCEEDED" ]] || phase_fail "phase2-tenant-b-journey" "result status is not SUCCEEDED"
result_b1="$(jget "$RESP_BODY" 'd["output"]')"
[[ -n "$result_b1" ]] || phase_fail "phase2-tenant-b-journey" "result output is empty"
printf '%s' "$result_b1" >"$TMPD/result-b1-output.json"

if ! python3 - "$(winpath "$TMPD/steps-b1.json")" "$(winpath "$TMPD/result-b1-output.json")" "$DOC_ID_Q2" <<'PY'
import json, sys
steps_path, result_path, q2_doc_id = sys.argv[1], sys.argv[2], sys.argv[3]
page = json.load(open(steps_path, encoding="utf-8"))
by_key = {item["stepKey"]: item for item in page["items"]}
failures = []
n_items = len(page["items"])
total = page.get("totalElements")
if n_items != 3 or total != 3:
    failures.append(f"expected 3 step items, got items={n_items} totalElements={total}")
for key in ("retrieve-own", "retrieve-foreign", "finalize-1"):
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

own = output("retrieve-own")
if own is None:
    failures.append("retrieve-own has no inline output")
else:
    if own.get("grounded") is not True:
        failures.append(f"retrieve-own grounded is {own.get('grounded')!r} (expected true - positive control B)")
    citations = own.get("citations") or []
    if not citations:
        failures.append("retrieve-own citations are empty (positive control B)")
    doc_ids = [c.get("documentId") for c in citations]
    if q2_doc_id not in doc_ids:
        failures.append(f"retrieve-own citations do not include the q2 documentId {q2_doc_id} (got {doc_ids})")

foreign = output("retrieve-foreign")
if foreign is None:
    failures.append("retrieve-foreign has no inline output")
else:
    if foreign.get("grounded") is not False:
        failures.append(f"retrieve-foreign grounded is {foreign.get('grounded')!r} (expected false - the foreign KB must yield an empty grounded result)")
    citations = foreign.get("citations") or []
    if citations:
        failures.append(f"retrieve-foreign citations are NOT empty: {citations!r}")

finalize = output("finalize-1")
if finalize is None:
    failures.append("finalize-1 has no inline output")
else:
    citations = finalize.get("citations") or []
    doc_ids = [c.get("documentId") for c in citations]
    if q2_doc_id not in doc_ids:
        failures.append(f"finalize-1 citations do not include the q2 documentId {q2_doc_id} (got {doc_ids})")

if failures:
    print("tenant-B step assertion failures:")
    for failure in failures:
        print(f"  - {failure}")
    sys.exit(1)
print("tenant-B step assertions OK: 3 SUCCEEDED steps; retrieve-own grounded with the q2 citation; retrieve-foreign grounded=false with EMPTY citations")
PY
then
  phase_fail "phase2-tenant-b-journey" "tenant-B step assertions failed (see above)"
fi

# RAG-level leak check: none of the q1-unique facts may appear ANYWHERE in Tenant B's run
# outputs (step outputs, citations snippets, finalize summary, result). Indicator choice is
# evidence-based (generate-demo-pdfs.py): the strings below occur in the q1 PDF only - the q2
# PDF's quarter-over-quarter lines legitimately contain "4,200" and "Q1 2026", which would
# false-positive on retrieve-own's own citations, so those are NOT indicators. The indicators
# carry commas/percent signs, so they cannot collide with UUID hex digits or timestamps.
# The symmetric check scans Tenant A's run outputs for the q2-unique strings.
if ! python3 - "$(winpath "$TMPD/steps-b1.json")" "$(winpath "$TMPD/result-b1-output.json")" \
    "$(winpath "$TMPD/steps-a1.json")" "$(winpath "$TMPD/result-a1-output.json")" <<'PY'
import json, sys
steps_b, result_b, steps_a, result_a = sys.argv[1:5]
q1_indicators = ["3,400", "1,100", "26.2%", "3,100", "1,650"]
q2_indicators = ["4,650", "3,900", "1,350", "10.7%", "29.0%"]
failures = []
b_text = open(steps_b, encoding="utf-8").read() + open(result_b, encoding="utf-8").read()
for indicator in q1_indicators:
    if indicator in b_text:
        failures.append(f"q1 fact '{indicator}' leaked into the Tenant-B run outputs")
a_text = open(steps_a, encoding="utf-8").read() + open(result_a, encoding="utf-8").read()
for indicator in q2_indicators:
    if indicator in a_text:
        failures.append(f"q2 fact '{indicator}' leaked into the Tenant-A run outputs (symmetric check)")
if failures:
    print("RAG leak-check failures:")
    for failure in failures:
        print(f"  - {failure}")
    sys.exit(1)
print("RAG leak check OK: no q1-unique fact in the Tenant-B outputs; no q2-unique fact in the Tenant-A outputs (symmetric)")
PY
then
  phase_fail "phase2-tenant-b-journey" "RAG leak-check failed (see above)"
fi

# Positive control B: run-B1 is fully readable by its tenant's admin (the run:execute holder -
# see the phase-2 caller note).
http GET "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_B1"
expect_code "phase2-tenant-b-journey" 200 "GET /runs/$RUN_B1 (tenant-B read)"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "SUCCEEDED" ]] || phase_fail "phase2-tenant-b-journey" "run-B1 is not SUCCEEDED for tenant B"
phase_pass "phase2-tenant-b-journey" "Tenant-B journey complete: foreign-KB retrieval empty/ungrounded, no q1 facts leaked, positive control B verified"

# ===========================================================================
# Phase 3: A -> B probes (every Tenant-B surface, both caller classes)
# ===========================================================================
phase_begin "phase3-probes-a-to-b"

UNKNOWN_ID="$(new_uuid)"
UNKNOWN_KB_ID="$(new_uuid)"

# ---- a-member: holds workflow:read, document:read, run:execute ----------------
# The gated run-read family: a-member HOLDS run:execute, so the route gate passes and the
# tenant-scoped lookup renders the STRICT masked 404.
for surface in "" "/steps" "/result" "/approvals"; do
  shape_cross="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_B1$surface")"
  shape_missing="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID$surface")"
  assert_masked_404 "phase3-probes-a-to-b" "a-member" "run-read${surface:- (get)}" "$shape_cross" "$shape_missing"
done

# GET /runs/{id}/attempts has NO access-matrix rule (the security chain closes it with
# authenticated()): every authenticated caller reaches the application-layer tenant mask. The
# probe asserts the single-policy set (drift-resilient: today the shape is the masked 404).
shape_cross="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_B1/attempts")"
shape_missing="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/attempts")"
assert_masked "phase3-probes-a-to-b" "a-member" "run-attempts-read" "$shape_cross" "$shape_missing"

# Definition read + document read: a-member holds workflow:read / document:read -> strict 404.
shape_cross="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/workflows/$DEF_B_ID")"
shape_missing="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/workflows/$UNKNOWN_ID")"
assert_masked_404 "phase3-probes-a-to-b" "a-member" "definition-read" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/documents/$DOC_ID_Q2")"
shape_missing="$(probe_shape "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/documents/$UNKNOWN_ID")"
assert_masked_404 "phase3-probes-a-to-b" "a-member" "document-read" "$shape_cross" "$shape_missing"

# The workflows LIST: tenant-filtered in SQL - def-B must be absent, def-A present, and every
# item must carry Tenant A's id (the list DTO exposes tenantId per item).
http GET "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/workflows?page=0&size=20"
expect_code "phase3-probes-a-to-b" 200 "GET /workflows (a-member list)"
cp "$RESP_BODY" "$TMPD/list-a-member.json"
python3 - "$(winpath "$TMPD/list-a-member.json")" "$DEF_B_ID" "$DEF_A_ID" "$TENANT_A" <<'PY' || phase_fail "phase3-probes-a-to-b" "a-member workflows list leaked a Tenant-B definition"
import json, sys
page = json.load(open(sys.argv[1], encoding="utf-8"))
foreign, own, tenant = sys.argv[2], sys.argv[3], sys.argv[4]
ids = [i.get("id") for i in page.get("items", [])]
if foreign in ids:
    print(f"LEAK: the foreign definition {foreign} appears in the list", file=sys.stderr)
    sys.exit(1)
if own not in ids:
    print(f"the own definition {own} is missing from the list", file=sys.stderr)
    sys.exit(1)
wrong = [i.get("id") for i in page.get("items", []) if i.get("tenantId") != tenant]
if wrong:
    print(f"LEAK: list items carrying a foreign tenantId: {wrong}", file=sys.stderr)
    sys.exit(1)
print(f"list OK: foreign definition absent, own present, all {len(ids)} items tenant-scoped")
PY
info "a-member list: def-B absent, def-A present, every item Tenant-A-scoped"

# Upload into the foreign KB: a-member LACKS document:write -> the route gate denies with the
# 403 single-policy shape; the foreign-KB and unknown-KB requests render identically.
shape_cross="$(probe_shape_upload "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_B_ID/documents")"
shape_missing="$(probe_shape_upload "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/knowledge-bases/$UNKNOWN_KB_ID/documents")"
assert_masked "phase3-probes-a-to-b" "a-member" "foreign-kb-upload" "$shape_cross" "$shape_missing"

# Run start against the foreign workflow: POST /runs carries NO matrix rule (authenticated
# only), so the application-layer tenant-scoped active-version lookup renders the denial; the
# foreign and unknown workflow ids must be identical (single-policy set).
shape_cross="$(probe_shape_run_start "$TOKEN_A_MEMBER" "$DEF_B_ID")"
shape_missing="$(probe_shape_run_start "$TOKEN_A_MEMBER" "$UNKNOWN_ID")"
assert_masked "phase3-probes-a-to-b" "a-member" "foreign-workflow-run-start" "$shape_cross" "$shape_missing"

# ---- a-admin: holds ALL eight roles -> the STRICT masked 404 everywhere -------
# (every gated surface passes the gate into the tenant mask; the ungated surfaces - attempts,
# run start - reach the application-layer mask directly).
for surface in "" "/steps" "/result" "/approvals" "/attempts"; do
  shape_cross="$(probe_shape "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_B1$surface")"
  shape_missing="$(probe_shape "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID$surface")"
  assert_masked_404 "phase3-probes-a-to-b" "a-admin" "run-read${surface:- (get)}" "$shape_cross" "$shape_missing"
done

shape_cross="$(probe_shape "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/workflows/$DEF_B_ID")"
shape_missing="$(probe_shape "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/workflows/$UNKNOWN_ID")"
assert_masked_404 "phase3-probes-a-to-b" "a-admin" "definition-read" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/documents/$DOC_ID_Q2")"
shape_missing="$(probe_shape "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/documents/$UNKNOWN_ID")"
assert_masked_404 "phase3-probes-a-to-b" "a-admin" "document-read" "$shape_cross" "$shape_missing"

http GET "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/workflows?page=0&size=20"
expect_code "phase3-probes-a-to-b" 200 "GET /workflows (a-admin list)"
cp "$RESP_BODY" "$TMPD/list-a-admin.json"
assert_list_no_foreign_leak "phase3-probes-a-to-b" "$TMPD/list-a-admin.json" "a-admin" "$DEF_B_ID" "$DEF_A_ID" "$TENANT_A"

shape_cross="$(probe_shape_upload "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_B_ID/documents")"
shape_missing="$(probe_shape_upload "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases/$UNKNOWN_KB_ID/documents")"
assert_masked_404 "phase3-probes-a-to-b" "a-admin" "foreign-kb-upload" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape_run_start "$TOKEN_A_ADMIN" "$DEF_B_ID")"
shape_missing="$(probe_shape_run_start "$TOKEN_A_ADMIN" "$UNKNOWN_ID")"
assert_masked_404 "phase3-probes-a-to-b" "a-admin" "foreign-workflow-run-start" "$shape_cross" "$shape_missing"

phase_pass "phase3-probes-a-to-b" "A->B probes: every Tenant-B surface denied identically to unknown-id (a-member single-policy, a-admin strict 404), list tenant-filtered"

# ===========================================================================
# Phase 4: B -> A probes (mirror) + the no-tenant control
# ===========================================================================
phase_begin "phase4-probes-b-to-a"

# ---- b-member: holds workflow:read, document:read (NO run:execute) ------------
# The run-read family: b-member LACKS run:execute, so the route gate precedes the tenant mask
# and renders the 403 single-policy shape (the S16-02 round-2 lesson: assert identity + the
# policy set, never an exact status where the caller's permission set differs).
for surface in "" "/steps" "/result" "/approvals"; do
  shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_A1$surface")"
  shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID$surface")"
  assert_masked "phase4-probes-b-to-a" "b-member" "run-read${surface:- (get)}" "$shape_cross" "$shape_missing"
done

# attempts: no matrix rule (authenticated only) -> the application-layer mask renders the 404;
# the single-policy set assertion keeps the probe honest across matrix drift.
shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_A1/attempts")"
shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/attempts")"
assert_masked "phase4-probes-b-to-a" "b-member" "run-attempts-read" "$shape_cross" "$shape_missing"

# Definition + document reads: b-member HOLDS workflow:read / document:read -> strict 404.
shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/workflows/$DEF_A_ID")"
shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/workflows/$UNKNOWN_ID")"
assert_masked_404 "phase4-probes-b-to-a" "b-member" "definition-read" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/documents/$DOC_ID_Q1")"
shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/documents/$UNKNOWN_ID")"
assert_masked_404 "phase4-probes-b-to-a" "b-member" "document-read" "$shape_cross" "$shape_missing"

http GET "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/workflows?page=0&size=20"
expect_code "phase4-probes-b-to-a" 200 "GET /workflows (b-member list)"
cp "$RESP_BODY" "$TMPD/list-b-member.json"
assert_list_no_foreign_leak "phase4-probes-b-to-a" "$TMPD/list-b-member.json" "b-member" "$DEF_A_ID" "$DEF_B_ID" "$TENANT_B"
info "b-member list: def-A absent, def-B present, every item Tenant-B-scoped"

# Upload into the foreign KB + foreign-workflow run start: same shapes as the a-member pair.
shape_cross="$(probe_shape_upload "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_A_ID/documents")"
shape_missing="$(probe_shape_upload "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/knowledge-bases/$UNKNOWN_KB_ID/documents")"
assert_masked "phase4-probes-b-to-a" "b-member" "foreign-kb-upload" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape_run_start "$TOKEN_B_MEMBER" "$DEF_A_ID")"
shape_missing="$(probe_shape_run_start "$TOKEN_B_MEMBER" "$UNKNOWN_ID")"
assert_masked "phase4-probes-b-to-a" "b-member" "foreign-workflow-run-start" "$shape_cross" "$shape_missing"

# ---- b-admin: holds ALL eight roles -> the STRICT masked 404 everywhere -------
for surface in "" "/steps" "/result" "/approvals" "/attempts"; do
  shape_cross="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_A1$surface")"
  shape_missing="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID$surface")"
  assert_masked_404 "phase4-probes-b-to-a" "b-admin" "run-read${surface:- (get)}" "$shape_cross" "$shape_missing"
done

shape_cross="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/workflows/$DEF_A_ID")"
shape_missing="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/workflows/$UNKNOWN_ID")"
assert_masked_404 "phase4-probes-b-to-a" "b-admin" "definition-read" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/documents/$DOC_ID_Q1")"
shape_missing="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/documents/$UNKNOWN_ID")"
assert_masked_404 "phase4-probes-b-to-a" "b-admin" "document-read" "$shape_cross" "$shape_missing"

http GET "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/workflows?page=0&size=20"
expect_code "phase4-probes-b-to-a" 200 "GET /workflows (b-admin list)"
cp "$RESP_BODY" "$TMPD/list-b-admin.json"
assert_list_no_foreign_leak "phase4-probes-b-to-a" "$TMPD/list-b-admin.json" "b-admin" "$DEF_A_ID" "$DEF_B_ID" "$TENANT_B"

shape_cross="$(probe_shape_upload "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_A_ID/documents")"
shape_missing="$(probe_shape_upload "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases/$UNKNOWN_KB_ID/documents")"
assert_masked_404 "phase4-probes-b-to-a" "b-admin" "foreign-kb-upload" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape_run_start "$TOKEN_B_ADMIN" "$DEF_A_ID")"
shape_missing="$(probe_shape_run_start "$TOKEN_B_ADMIN" "$UNKNOWN_ID")"
assert_masked_404 "phase4-probes-b-to-a" "b-admin" "foreign-workflow-run-start" "$shape_cross" "$shape_missing"

# ---- no-tenant control: the tenant comes only from the verified SecurityContext
# (invariant 1). TenantContextResolver rejects a token without a well-formed tenant claim
# with 401 Unauthorized - the request never reaches any tenant-scoped surface.
http GET "$TOKEN_NOTENANT" "$APP_BASE_URL/api/v1/workflows"
notenant_code="$HTTP_CODE"
notenant_shape="$(response_shape)"
[[ "$notenant_code" == "401" ]] \
  || phase_fail "phase4-probes-b-to-a" "no-tenant-member GET /workflows returned $notenant_code (expected 401 - the tenant gate must reject the token before any tenant-scoped work)"
info "no-tenant-member GET /api/v1/workflows rejected: HTTP $notenant_code, shape $notenant_shape"

phase_pass "phase4-probes-b-to-a" "B->A probes mirrored (b-member single-policy, b-admin strict 404); no-tenant control rejected 401"

# ===========================================================================
# Phase 5: approval surfaces (D4a - the gated journey, compact)
# ===========================================================================
phase_begin "phase5-approval-surfaces"

GRAPH_JSON_A2="$(build_graph_a2)"
create_activated_definition "phase5-approval-surfaces" "$TOKEN_A_ADMIN" "$WF_A2_NAME" "S16-05 tenant isolation: gated approval journey" "$GRAPH_JSON_A2"
DEF_A2_ID="$DEF_ID"

IDEMPOTENCY_KEY="$(new_uuid)"
http POST "$TOKEN_A_MEMBER" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  --data-binary "{\"workflowId\": \"$DEF_A2_ID\"}"
expect_code "phase5-approval-surfaces" 202 "POST /api/v1/runs (run-A2, gated)"
RUN_A2="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_A2" ]] || phase_fail "phase5-approval-surfaces" "run response carries no id"
assert_uuid "phase5-approval-surfaces" "run_id" "$RUN_A2"

poll_run_until "phase5-approval-surfaces" "$TOKEN_A_MEMBER" "$RUN_A2" "WAITING_FOR_APPROVAL" "$WAIT_POLL_BUDGET"

# The approval is discovered through the API by the run's own admin (run:execute holder).
approvals_page "phase5-approval-surfaces" "$TOKEN_A_ADMIN" "$RUN_A2"
PENDING_LINE="$(discover_pending_approval "$TMPD/approvals-$RUN_A2.json")" \
  || phase_fail "phase5-approval-surfaces" "approval discovery via GET /runs/$RUN_A2/approvals failed (expected exactly one PENDING item)"
IFS=$'\x1f' read -r APPROVAL_A2_ID _ _ _ <<<"$PENDING_LINE"
assert_uuid "phase5-approval-surfaces" "approval_id" "$APPROVAL_A2_ID"
pass "phase5-approval-surfaces" "approval discovered: id=$APPROVAL_A2_ID (PENDING)" "$((SECONDS - PHASE_START))"

UNKNOWN_APPROVAL_ID="$(new_uuid)"

# b-admin HOLDS run:approve -> the route gate passes and the application layer masks the
# foreign run before any approval row is read: STRICT masked 404, identical to unknown-id.
shape_cross="$(probe_shape_post "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_A2/approvals/$APPROVAL_A2_ID")"
shape_missing="$(probe_shape_post "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/approvals/$UNKNOWN_APPROVAL_ID")"
assert_masked_404 "phase5-approval-surfaces" "b-admin" "approval-decide" "$shape_cross" "$shape_missing"

# b-member LACKS run:approve -> the route gate denies with the 403 single-policy shape.
shape_cross="$(probe_shape_post "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_A2/approvals/$APPROVAL_A2_ID")"
shape_missing="$(probe_shape_post "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/approvals/$UNKNOWN_APPROVAL_ID")"
assert_masked "phase5-approval-surfaces" "b-member" "approval-decide" "$shape_cross" "$shape_missing"

# The approvals LIST: b-admin holds run:execute -> strict masked 404; b-member lacks it ->
# the 403 single-policy shape. Both identical to the unknown-run pairing.
shape_cross="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_A2/approvals?page=0&size=20")"
shape_missing="$(probe_shape "$TOKEN_B_ADMIN" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/approvals?page=0&size=20")"
assert_masked_404 "phase5-approval-surfaces" "b-admin" "approvals-list" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_A2/approvals?page=0&size=20")"
shape_missing="$(probe_shape "$TOKEN_B_MEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/approvals?page=0&size=20")"
assert_masked "phase5-approval-surfaces" "b-member" "approvals-list" "$shape_cross" "$shape_missing"

# The denials changed nothing: the approval is still PENDING (API observation).
approvals_page "phase5-approval-surfaces" "$TOKEN_A_ADMIN" "$RUN_A2"
st="$(approval_status_by_id "$TMPD/approvals-$RUN_A2.json" "$APPROVAL_A2_ID")" \
  || phase_fail "phase5-approval-surfaces" "failed to read the approval status after the denials"
[[ "$st" == "PENDING" ]] \
  || phase_fail "phase5-approval-surfaces" "the approval is '${st:-absent}' after the Tenant-B denials (expected PENDING)"

# Cleanup: the run's own admin decides approve (Idempotency-Key per the decision contract);
# run-A2 must reach SUCCEEDED - a clean terminal state, no residue.
APPROVE_KEY="$(new_uuid)"
http POST "$TOKEN_A_ADMIN" "$APP_BASE_URL/api/v1/runs/$RUN_A2/approvals/$APPROVAL_A2_ID" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $APPROVE_KEY" \
  --data-binary '{"decision": "approve"}'
expect_code "phase5-approval-surfaces" 200 "POST /runs/$RUN_A2/approvals/$APPROVAL_A2_ID (a-admin approve)"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "APPROVED" ]] \
  || phase_fail "phase5-approval-surfaces" "the approve decision response is not APPROVED"

poll_run_until "phase5-approval-surfaces" "$TOKEN_A_MEMBER" "$RUN_A2" "SUCCEEDED" "$RUN_POLL_BUDGET"

approvals_page "phase5-approval-surfaces" "$TOKEN_A_ADMIN" "$RUN_A2"
st="$(approval_status_by_id "$TMPD/approvals-$RUN_A2.json" "$APPROVAL_A2_ID")"
[[ "$st" == "APPROVED" ]] \
  || phase_fail "phase5-approval-surfaces" "the approval item is '${st:-absent}' after the cleanup decision (expected APPROVED)"
phase_pass "phase5-approval-surfaces" "approval surfaces isolated (b-admin strict 404, b-member 403 single-policy); cleanup approve left run-A2 SUCCEEDED"

# ===========================================================================
# Phase 6: summary
# ===========================================================================
header "summary"
printf '%-30s %-6s %s\n' "PHASE" "RESULT" "DETAIL / SECONDS"
exit_code=0
for entry in "${PHASE_LOG[@]}"; do
  IFS='|' read -r name result seconds detail <<<"$entry"
  printf '%-30s %s%-6s%s %s (%ss)\n' "$name" \
    "$([[ "$result" == PASS ]] && printf '%s' "$C_GREEN" || printf '%s' "$C_RED")" "$result" "$C_OFF" "$detail" "$seconds"
  [[ "$result" == "PASS" ]] || exit_code=1
done
printf '\n'
if (( exit_code == 0 )); then
  printf '%sE2E TENANT ISOLATION: PASS%s (run suffix %s)\n' "$C_GREEN" "$C_OFF" "$SUFFIX"
else
  printf '%sE2E TENANT ISOLATION: FAIL%s (run suffix %s)\n' "$C_RED" "$C_OFF" "$SUFFIX"
fi
exit "$exit_code"
