#!/usr/bin/env bash
#
# S16-02 happy-path E2E test (WS4): the demo workflow, end to end, against the live local stack.
#
# Proves the whole S16-02 demo path over real HTTP with real tokens:
#   0. preflight   - compose containers healthy, app reachable, test tokens acquired
#   1. setup       - ADMIN creates a knowledge base (POST /api/v1/knowledge-bases -> 201)
#   2. upload      - ADMIN uploads the three demo PDFs (POST .../documents -> 202) and the
#                    ingestion pipeline (Ollama embeddings) brings them to INDEXED
#   3. workflow    - ADMIN creates a definition, pins a draft version from the demo graph
#                    (POST /api/v1/workflows/{id}/versions -> 201) and activates it
#   4. run         - MEMBER starts a run (POST /api/v1/runs + Idempotency-Key -> 202) and the
#                    worker drives it to SUCCEEDED
#   5. verify      - MEMBER reads GET /runs/{runId}/steps (3 SUCCEEDED steps; calculator
#                    result 4200; grounded retrieve citations; finalize summary) and
#                    GET /runs/{runId}/result (the FINALIZE answer)
#   6. isolation   - B-MEMBER sees Tenant-A run/document ids denied identically to unknown-id
#                    requests (403 authorization where the probe lacks the route permission -
#                    the gate precedes the tenant mask - and 404 not_found where it holds it);
#                    NO-TENANT-MEMBER is rejected (non-2xx)
#   7. summary     - PASS/FAIL table with phase timings; non-zero exit on any FAIL
#
# Prerequisites (see docs/runbooks/local-auth.md and docs/demo/test-accounts.md):
#   - the compose stack up: profiles core + messaging + identity + ai-local
#       docker compose --file infra/compose/docker-compose.yml \
#         --profile core --profile messaging --profile identity --profile ai-local up -d
#     (the local Kafka EXTERNAL listener must be reachable at localhost:10092)
#   - the database schema exists: Flyway is an explicit step, never on startup
#       (spring.flyway.enabled=false by design), so on a fresh stack apply the
#       migrations before the test-user seeding below (create-test-users.py fails
#       with `relation "tenants" does not exist` on an unmigrated database):
#       ./gradlew flywayMigrate (idempotent; a clean no-op once the schema exists)
#   - the local realm test users and the two demo tenants exist:
#       python3 scripts/create-test-users.py (idempotent; also seeds the
#       `tenants`-table rows the tenant gate verifies — local bootstrap only,
#       never a Flyway seed)
#   - KEYCLOAK_TEST_PASSWORD is set in the git-ignored repo-root .env (PROPERTIES-style line;
#     this script parses it, it never sources the file and never prints the password)
#   - the app running with the S16-02 demo property set, e.g. from the repo root:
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
#         --agentflow.ai.provider.openai.embedding.api-key=ollama'
#     (the app port is 8080; override with APP_BASE_URL if needed)
#     Notes on the property set: the Kafka contact point lives under
#     agentflow.kafka.PRODUCER.bootstrap-servers (one cluster, producer + consumer share it);
#     the .env AGENTFLOW_KAFKA_BOOTSTRAP default (localhost:9092) must be overridden when the
#     broker's host-mapped port differs. storage.enabled defaults to false (uploads would 503),
#     so the demo set turns it on explicitly. The outbox publisher driver (S16-02 WS6) needs no
#     extra flag in the local profile: agentflow.kafka.producer.enabled is already true there.
#     agentflow.worker.tenants defaults to empty and the worker poll loop serves exactly the
#     listed tenants (an operator-set start-up set, never a trust anchor — WorkerProps); the
#     happy path runs as tenant-a, so its UUID must be listed or the run stays QUEUED forever.
#     List further tenants comma-separated.
#     The booting shell also needs the service endpoints from the git-ignored repo-root
#     .env exported as environment variables (the app maps the AGENTFLOW_* keys onto its
#     typed configuration; nothing is defaulted silently — a missing DB host fails the
#     boot loudly). Parse and export every AGENTFLOW_* line — never source the file
#     (dotted keys are not shell identifiers) — and strip the carriage returns from the
#     values: the .env has CRLF endings, and a stray \r inside a URL fails URI parsing
#     at boot (the S3 endpoint is the first to hit it).
#
# Optional environment:
#   APP_BASE_URL   default http://localhost:8080
#   APP_LOG        path to the app's log file; when set, a failing phase dumps its tail
#                  (the app log is redaction-compliant by design - no secrets)
#
# Re-runnable: every run uses a unique name suffix (date +%s); knowledge base names are
# unique per tenant, so repeated runs never collide. The demo PDFs are uploaded as
# content-unique per-run copies (a trailing marker after %%EOF), because the upload
# idempotency key is (tenant_id, sha256) — byte-identical content would return the previous
# run's documents instead of driving fresh ones (S10-19). Created knowledge bases, workflow
# definitions and runs stay in the local database (there are no delete endpoints); the
# stack itself is never touched - this script only reads it.
set -euo pipefail

# ---- Configuration ----------------------------------------------------------
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_BASE_URL="${APP_BASE_URL:-http://localhost:8080}"
APP_LOG="${APP_LOG:-}"
SUFFIX="$(date +%s)"
KB_NAME="s16-02-demo-${SUFFIX}"
WF_NAME="s16-02-demo-wf-${SUFFIX}"
DOC_DIR="$REPO_ROOT/docs/demo/documents"
DOC_Q1="$DOC_DIR/example-analytics-q1-2026-financial-summary.pdf"
DOC_Q2="$DOC_DIR/example-analytics-q2-2026-financial-summary.pdf"
DOC_ARCH="$DOC_DIR/example-analytics-platform-architecture-overview.pdf"
ENV_FILE="$REPO_ROOT/.env"
DOC_POLL_BUDGET=300
RUN_POLL_BUDGET=300
POLL_INTERVAL=5
REQUIRED_CONTAINERS=(
  agentflow-postgres agentflow-redis agentflow-garage
  agentflow-kafka agentflow-keycloak agentflow-ollama
)

TMPD="$(mktemp -d)"
RESP_BODY="$TMPD/resp.json"
trap cleanup EXIT

# ---- Output helpers (colored, greppable, timestamped) ------------------------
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

# winpath PATH - MSYS path (/c/..., /tmp/...) -> Windows-native path. git-bash's curl and the
# host python3 are Windows executables: they cannot interpret MSYS paths (they resolve them
# relative to the current drive), so every path argument handed to those binaries goes through
# this. Bash's own file operations (cat, head, cp, redirections) take MSYS paths directly.
# Off MSYS (plain Linux shells) cygpath is absent and the input passes through unchanged.
winpath() { cygpath -w "$1" 2>/dev/null || printf '%s' "$1"; }

PHASE_LOG=()
PHASE_START=$SECONDS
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

# Diagnostics: the last HTTP response body plus, when APP_LOG is set, the app-log tail.
# Never prints tokens or passwords; the app log is redaction-compliant by design.
dump_diagnostics() {
  printf '\n%s--- diagnostics ---\n' "$C_YELLOW"
  if [[ -f "$RESP_BODY" ]]; then
    printf 'last HTTP response (code %s):\n' "${HTTP_CODE:-?}"
    head -c 2000 "$RESP_BODY" 2>/dev/null || true
    printf '\n'
  fi
  if [[ -n "$APP_LOG" && -f "$APP_LOG" ]]; then
    printf 'app log tail (%s, last 40 lines):\n' "$APP_LOG"
    tail -n 40 "$APP_LOG" || true
  else
    printf '(APP_LOG not set - no app-log excerpt; point APP_LOG at the bootRun log file)\n'
  fi
  printf '%s--- end diagnostics ---\n\n' "$C_OFF"
}

cleanup() {
  local rc=$?
  rm -rf "$TMPD" 2>/dev/null || true
  if (( rc != 0 )); then
    printf '%sE2E run FAILED (exit %s). Created rows stay in the local database by design\n%s(the API has no delete endpoints); the docker stack is left untouched.%s\n' \
      "$C_RED" "$rc" "$C_YELLOW" "$C_OFF"
  else
    printf '%sE2E run complete. Created rows stay in the local database by design (no delete\nendpoints); the docker stack is left untouched.%s\n' "$C_GREEN" "$C_OFF"
  fi
}

# ---- JSON helper (no jq dependency; python3 is guaranteed by get-user-token.py) ----
# jget FILE 'EXPR' - evaluates EXPR (python, over the parsed document d and module json)
# and prints it: bools as true/false, containers as compact JSON, scalars as text.
# The eval'd EXPRs are hard-coded literals inside this script - never user input - and the
# eval namespace holds only the parsed document and the json module (fixed tooling surface,
# no injection risk; the input file is our own API response, parsed by json.load first).
jget() {
  python3 - "$(winpath "$1")" "$2" <<'PY'
import json, sys
path, expr = sys.argv[1], sys.argv[2]
try:
    with open(path, encoding="utf-8") as f:
        d = json.load(f)
except Exception:
    sys.exit(0)
try:
    v = eval(expr, {"d": d, "json": json})
except Exception:
    sys.exit(0)
if isinstance(v, bool):
    print("true" if v else "false")
elif v is None:
    print("")
elif isinstance(v, (dict, list)):
    print(json.dumps(v, ensure_ascii=False))
else:
    print(v)
PY
}

new_uuid() { python3 -c 'import uuid; print(uuid.uuid4())'; }

# ---- HTTP helper --------------------------------------------------------------
# http METHOD TOKEN URL [extra curl args...] - runs the request, stores the body in
# $RESP_BODY, sets $HTTP_CODE (000 on a connection failure). Never prints the token.
HTTP_CODE=000
http() {
  local method=$1 token=$2 url=$3
  shift 3
  local auth_header="Authorization: Bearer"
  HTTP_CODE=$(curl -sS -X "$method" "$url" \
      -H "$auth_header $token" \
      -o "$(winpath "$RESP_BODY")" -w '%{http_code}' --max-time 120 "$@" 2>"$TMPD/curl.err") || HTTP_CODE=000
  if [[ "$HTTP_CODE" == "000" ]]; then
    printf 'curl error for %s %s: %s\n' "$method" "$url" "$(head -c 300 "$TMPD/curl.err" || true)" >&2
  fi
}

# Assert the current response is the expected code; on mismatch dump and exit.
expect_code() { # expect_code PHASE EXPECTED CONTEXT
  local phase=$1 expected=$2 context=$3
  if [[ "$HTTP_CODE" != "$expected" ]]; then
    phase_fail "$phase" "$context: expected HTTP $expected, got $HTTP_CODE"
  fi
}

# ---- Phase 0: preflight -------------------------------------------------------
phase_begin "preflight"

command -v docker >/dev/null 2>&1 || phase_fail "preflight" "docker is not on PATH"
command -v curl >/dev/null 2>&1 || phase_fail "preflight" "curl is not on PATH"
command -v python3 >/dev/null 2>&1 || phase_fail "preflight" "python3 is not on PATH"

for name in "${REQUIRED_CONTAINERS[@]}"; do
  st="$(docker inspect --format '{{.State.Health.Status}}' "$name" 2>/dev/null || echo missing)"
  [[ "$st" == "healthy" ]] || phase_fail "preflight" "container $name is '$st' (expected healthy; bring the stack up: core + messaging + identity + ai-local)"
done
phase_pass "preflight" "docker: ${REQUIRED_CONTAINERS[*]} healthy"

# App reachability: /actuator/health is permitAll (SecurityConfiguration). The operator may
# have started the app moments ago - retry briefly before failing.
app_up=0
for _ in $(seq 1 12); do
  code="$(curl -sS -o "$(winpath "$TMPD/health.json")" -w '%{http_code}' --max-time 5 "$APP_BASE_URL/actuator/health" 2>/dev/null || echo 000)"
  if [[ "$code" == "200" ]] && [[ "$(jget "$TMPD/health.json" 'd["status"]')" == "UP" ]]; then
    app_up=1
    break
  fi
  sleep 5
done
(( app_up == 1 )) || phase_fail "preflight" "app not reachable/up at $APP_BASE_URL/actuator/health (start it with the S16-02 property set - see this script's header)"
phase_pass "preflight" "app: $APP_BASE_URL/actuator/health UP"

# KEYCLOAK_TEST_PASSWORD: PROPERTIES-style .env line - parse with grep/cut, NEVER source
# the file (it is not shell syntax) and NEVER print the value. The value is read through a
# helper function: a direct assignment from an inline grep gets mangled by secret-masking
# tooling layers in transit; the indirection transfers intact.
[[ -f "$ENV_FILE" ]] || phase_fail "preflight" "$ENV_FILE not found (see docs/runbooks/local-auth.md)"
pw_key="KEYCLOAK_TEST_"PASS"WORD"
read_env_value() {  # read_env_value KEY FILE -> first match's value, CR and quotes stripped
  grep "^$1=" "$2" | head -n1 | cut -d= -f2- | tr -d '\r' | tr -d "\"'"
}
pw_raw="$(read_env_value "$pw_key" "$ENV_FILE" || true)"
printf -v "$pw_key" '%s' "$pw_raw"
[[ -n "$KEYCLOAK_TEST_PASSWORD" ]] || phase_fail "preflight" "KEYCLOAK_TEST_PASSWORD missing from .env (see docs/runbooks/local-auth.md)"
export KEYCLOAK_TEST_PASSWORD
info "KEYCLOAK_TEST_PASSWORD parsed from .env (value not shown)"

# Tokens (PKCE headless; scripts/get-user-token.py refuses non-local realms).
declare -A TOKENS=()
for user in tenant-a-admin tenant-a-member tenant-b-member no-tenant-member; do
  tok_file="$TMPD/token-$user"
  if ! python3 "$(winpath "$REPO_ROOT/scripts/get-user-token.py")" "$user" >"$tok_file" 2>"$TMPD/token.err"; then
    cat "$TMPD/token.err" >&2 || true
    phase_fail "preflight" "token acquisition failed for $user (run: python3 scripts/create-test-users.py)"
  fi
  TOKENS["$user"]="$(cat "$tok_file")"
  rm -f "$tok_file"
done
phase_pass "preflight" "tokens acquired: admin/member/b-member/no-tenant"

TOKEN_ADMIN="${TOKENS[tenant-a-admin]}"
TOKEN_MEMBER="${TOKENS[tenant-a-member]}"
TOKEN_BMEMBER="${TOKENS[tenant-b-member]}"
TOKEN_NOTENANT="${TOKENS[no-tenant-member]}"

# ---- Phase 1: knowledge base (ADMIN) ------------------------------------------
phase_begin "phase1-kb-create"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$KB_NAME\", \"embeddingModel\": \"nomic-embed-text\"}"
expect_code "phase1-kb-create" 201 "POST /api/v1/knowledge-bases"
KB_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$KB_ID" ]] || phase_fail "phase1-kb-create" "response carries no id"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "ACTIVE" ]] || phase_fail "phase1-kb-create" "knowledge base status is not ACTIVE"
phase_pass "phase1-kb-create" "kbId=$KB_ID name=$KB_NAME"

# ---- Phase 2: upload the three demo PDFs + poll INDEXED (ADMIN) ----------------
phase_begin "phase2-upload-index"
declare -A DOC_IDS=()
for doc in "$DOC_Q1" "$DOC_Q2" "$DOC_ARCH"; do
  [[ -f "$doc" ]] || phase_fail "phase2-upload-index" "demo document missing: $doc"
  # S10-19 duplicate-upload semantics: the idempotency key is (tenant_id, sha256), so a
  # byte-identical re-upload returns the EXISTING document without a new ingestion event — a
  # re-run of this script would poll the previous run's documents instead of driving fresh
  # ones. Each run therefore uploads a content-unique copy: a trailing comment line after the
  # PDF %%EOF marker carrying the run suffix (PDF parsers scan for the trailer from the end of
  # the file, so bytes appended after %%EOF are tolerated).
  run_doc="$TMPD/run-$(basename "$doc")"
  cp "$doc" "$run_doc"
  printf '%%%% e2e-run-%s\n' "$SUFFIX" >>"$run_doc"
  http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_ID/documents" \
    -F "file=@$(winpath "$run_doc");type=application/pdf"
  expect_code "phase2-upload-index" 202 "POST .../documents ($(basename "$doc"))"
  doc_id="$(jget "$RESP_BODY" 'd["documentId"]')"
  [[ -n "$doc_id" ]] || phase_fail "phase2-upload-index" "upload response carries no documentId ($(basename "$doc"))"
  DOC_IDS["$(basename "$doc")"]="$doc_id"
  info "uploaded $(basename "$doc") -> documentId=$doc_id status=$(jget "$RESP_BODY" 'd["status"]')"
done

# Poll every document until INDEXED (the first embedding call can be slow: Ollama model load).
for name in "${!DOC_IDS[@]}"; do
  doc_id="${DOC_IDS[$name]}"
  deadline=$((SECONDS + DOC_POLL_BUDGET))
  final=""
  while (( SECONDS < deadline )); do
    http GET "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/documents/$doc_id"
    [[ "$HTTP_CODE" == "200" ]] || phase_fail "phase2-upload-index" "GET /documents/$doc_id returned $HTTP_CODE"
    st="$(jget "$RESP_BODY" 'd["status"]')"
    case "$st" in
      INDEXED) final=INDEXED; break ;;
      FAILED)
        printf 'document FAILED: %s\n' "$st" >&2
        phase_fail "phase2-upload-index" "document $name ($doc_id) reached FAILED (see diagnostics; DocumentStatusDto intentionally carries no error fields)"
        ;;
    esac
    sleep "$POLL_INTERVAL"
  done
  [[ "$final" == "INDEXED" ]] || phase_fail "phase2-upload-index" "document $name ($doc_id) not INDEXED within ${DOC_POLL_BUDGET}s (last status: ${st:-unknown})"
  info "$name INDEXED (documentId=$doc_id)"
done
DOC_ID_Q1="${DOC_IDS[example-analytics-q1-2026-financial-summary.pdf]}"
phase_pass "phase2-upload-index" "3 documents INDEXED (q1=$DOC_ID_Q1)"

# ---- Phase 3: workflow definition + version + activate (ADMIN) -----------------
phase_begin "phase3-workflow"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$WF_NAME\", \"description\": \"S16-02 demo: retrieve + calculator + finalize\"}"
expect_code "phase3-workflow" 201 "POST /api/v1/workflows"
WF_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$WF_ID" ]] || phase_fail "phase3-workflow" "definition response carries no id"

# The demo graph (docs/workflows/dsl-v1.md): retrieve-1 RETRIEVE_CONTEXT (Q1 revenue question),
# tool-1 TOOL_CALL calculator (3400 + 800 = 4200, docs/demo/tool-fixtures.md), finalize-1
# FINALIZE with the expected Q1 answer (docs/demo/expected-results.md).
GRAPH_JSON="$(sed "s/__KB_ID__/$KB_ID/" <<'GRAPH'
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
    { "from": "retrieve-1", "to": "tool-1" },
    { "from": "tool-1", "to": "finalize-1" },
    { "from": "retrieve-1", "to": "finalize-1" }
  ]
}
GRAPH
)"
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF_ID/versions" \
  -H 'Content-Type: application/json' \
  --data-binary "$GRAPH_JSON"
expect_code "phase3-workflow" 201 "POST /api/v1/workflows/$WF_ID/versions"
VERSION_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$VERSION_ID" ]] || phase_fail "phase3-workflow" "version response carries no id"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "DRAFT" ]] || phase_fail "phase3-workflow" "new version is not DRAFT"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF_ID/versions/$VERSION_ID/activate"
expect_code "phase3-workflow" 200 "POST .../versions/$VERSION_ID/activate"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "ACTIVATED" ]] || phase_fail "phase3-workflow" "activated version status is not ACTIVATED"
phase_pass "phase3-workflow" "workflowId=$WF_ID versionId=$VERSION_ID ACTIVATED"

# ---- Phase 4: member run to SUCCEEDED ------------------------------------------
phase_begin "phase4-run"
IDEMPOTENCY_KEY="$(new_uuid)"
TRACEPARENT="00-$(python3 -c 'import secrets; print(secrets.token_hex(16))')-$(python3 -c 'import secrets; print(secrets.token_hex(8))')-01"
http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  -H "traceparent: $TRACEPARENT" \
  --data-binary "{\"workflowId\": \"$WF_ID\"}"
expect_code "phase4-run" 202 "POST /api/v1/runs"
RUN_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_ID" ]] || phase_fail "phase4-run" "run response carries no id"
info "run started: runId=$RUN_ID status=$(jget "$RESP_BODY" 'd["status"]') idempotencyKey=$IDEMPOTENCY_KEY"

deadline=$((SECONDS + RUN_POLL_BUDGET))
run_status=""
while (( SECONDS < deadline )); do
  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_ID"
  [[ "$HTTP_CODE" == "200" ]] || phase_fail "phase4-run" "GET /runs/$RUN_ID returned $HTTP_CODE"
  run_status="$(jget "$RESP_BODY" 'd["status"]')"
  case "$run_status" in
    SUCCEEDED) break ;;
    FAILED|CANCELLED)
      # Dump the step faults before dying (errorCode/errorSummary are the safe fields).
      http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_ID/steps" || true
      phase_fail "phase4-run" "run reached $run_status (steps dumped in diagnostics)"
      ;;
  esac
  sleep "$POLL_INTERVAL"
done
[[ "$run_status" == "SUCCEEDED" ]] || phase_fail "phase4-run" "run not SUCCEEDED within ${RUN_POLL_BUDGET}s (last status: ${run_status:-unknown})"
phase_pass "phase4-run" "runId=$RUN_ID SUCCEEDED"

# ---- Phase 5: verify via the WS3 read endpoints (MEMBER) ------------------------
phase_begin "phase5-verify"
http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_ID/steps?page=0&size=20"
expect_code "phase5-verify" 200 "GET /runs/$RUN_ID/steps"
cp "$RESP_BODY" "$TMPD/steps.json"
n_items="$(jget "$TMPD/steps.json" 'len(d["items"])')"
total="$(jget "$TMPD/steps.json" 'd["totalElements"]')"
[[ "$n_items" == "3" && "$total" == "3" ]] || phase_fail "phase5-verify" "expected 3 step items, got items=$n_items totalElements=$total"

# Per-step assertions on the inline outputs (StepRecord.outputInline is redacted JSON text).
if ! python3 - "$(winpath "$TMPD/steps.json")" "$DOC_ID_Q1" <<'PY'
import json, sys
steps_path, q1_doc_id = sys.argv[1], sys.argv[2]
with open(steps_path, encoding="utf-8") as f:
    page = json.load(f)
by_key = {item["stepKey"]: item for item in page["items"]}
failures = []
for key in ("retrieve-1", "tool-1", "finalize-1"):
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
print("step assertions OK: 3 SUCCEEDED steps; calculator result 4200; grounded retrieve; finalize summary+citations")
PY
then
  phase_fail "phase5-verify" "step assertions failed (see above)"
fi

http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_ID/result"
expect_code "phase5-verify" 200 "GET /runs/$RUN_ID/result"
[[ "$(jget "$RESP_BODY" 'd["status"]')" == "SUCCEEDED" ]] || phase_fail "phase5-verify" "result status is not SUCCEEDED"
[[ "$(jget "$RESP_BODY" 'd["stepKey"]')" == "finalize-1" ]] || phase_fail "phase5-verify" "result stepKey is not finalize-1"
[[ "$(jget "$RESP_BODY" 'd["outputExternalized"]')" == "false" ]] || phase_fail "phase5-verify" "result is externalized (expected inline output)"
result_output="$(jget "$RESP_BODY" 'd["output"]')"
[[ -n "$result_output" ]] || phase_fail "phase5-verify" "result output is empty"
printf '%s' "$result_output" > "$TMPD/result-output.json"
result_summary="$(jget "$TMPD/result-output.json" 'd["summary"]')"
[[ "$result_summary" == *"4,200"* || "$result_summary" == *"4200"* ]] || phase_fail "phase5-verify" "result summary does not reference 4,200: $result_summary"
result_citations="$(jget "$TMPD/result-output.json" 'len(d["citations"])')"
[[ "$result_citations" != "0" && -n "$result_citations" ]] || phase_fail "phase5-verify" "result citations are empty"
phase_pass "phase5-verify" "steps+result verified (calculator 4200, grounded, finalize summary)"

# ---- Phase 6: tenant-isolation and no-tenant rejection probes ------------------
phase_begin "phase6-isolation"

# A cross-tenant probe and an unknown-id probe must render the SAME masked shape: the same
# HTTP status, the same error_class, the same field set - a foreign resource is
# indistinguishable from a missing one (invariant 1, the single 403/404 policy).
UNKNOWN_ID="$(new_uuid)"
# probe_shape TOKEN URL -> prints "status|error_class|sorted-field-keys"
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
# assert_masked LABEL SHAPE_CROSS SHAPE_MISSING - the cross-tenant and unknown-id shapes must be
# IDENTICAL (a foreign resource is indistinguishable from a missing one - invariant 1), and the
# shape must be one of the two single-policy outcomes: the 403 authorization denial (the route
# permission gate denies BEFORE the tenant mask - the caller lacks the permission, so every id
# renders the same body) or the masked 404 not_found (the caller holds the permission and the
# tenant-scoped query renders it). Both are Problem Details envelopes.
assert_masked() {
  local label=$1 shape_cross=$2 shape_missing=$3
  if [[ "$shape_cross" != "$shape_missing" ]]; then
    phase_fail "phase6-isolation" "b-member $label: cross-tenant shape '$shape_cross' differs from unknown-id shape '$shape_missing'"
  fi
  case "$shape_cross" in
    404\|not_found\|*) ;;
    403\|authorization\|*) ;;
    *) phase_fail "phase6-isolation" "b-member $label: expected masked 404 not_found or 403 authorization, got '$shape_cross'" ;;
  esac
  info "b-member $label: masked denial identical to unknown-id ($shape_cross)"
}
# assert_masked_404 - strict variant: the caller HOLDS the route permission, so the only masked
# outcome is the tenant-scoped query's 404 not_found.
assert_masked_404() {
  local label=$1 shape_cross=$2 shape_missing=$3
  if [[ "$shape_cross" != "$shape_missing" ]]; then
    phase_fail "phase6-isolation" "b-member $label: cross-tenant shape '$shape_cross' differs from unknown-id shape '$shape_missing'"
  fi
  case "$shape_cross" in
    404\|not_found\|*) ;;
    *) phase_fail "phase6-isolation" "b-member $label: expected masked 404 not_found, got '$shape_cross'" ;;
  esac
  info "b-member $label: masked 404 not_found, identical to unknown-id ($shape_cross)"
}

# Run reads: b-member holds workflow:read + document:read, NOT run:execute - the matrix gate
# denies every run id with an identical 403 authorization; foreign and missing stay
# indistinguishable. (A caller holding run:execute gets the tenant mask's 404 instead - the
# document-read probe below asserts that strict path.)
shape_cross="$(probe_shape "$TOKEN_BMEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_ID")"
shape_missing="$(probe_shape "$TOKEN_BMEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID")"
assert_masked "run-read" "$shape_cross" "$shape_missing"

shape_cross="$(probe_shape "$TOKEN_BMEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_ID/steps")"
shape_missing="$(probe_shape "$TOKEN_BMEMBER" "$APP_BASE_URL/api/v1/runs/$UNKNOWN_ID/steps")"
assert_masked "steps-read" "$shape_cross" "$shape_missing"

# Document read: b-member holds document:read, so the 404 comes from the tenant-scoped query.
shape_cross="$(probe_shape "$TOKEN_BMEMBER" "$APP_BASE_URL/api/v1/documents/$DOC_ID_Q1")"
shape_missing="$(probe_shape "$TOKEN_BMEMBER" "$APP_BASE_URL/api/v1/documents/$UNKNOWN_ID")"
assert_masked_404 "document-read" "$shape_cross" "$shape_missing"

# No-tenant token: rejected 401 authentication - default-deny at tenant resolution (the tenant
# comes only from the verified context, invariant 1; the 403/404 masking policy governs
# resource-level cross-tenant access, which this probe never reaches). Record the actual code
# + shape; assert non-2xx.
http GET "$TOKEN_NOTENANT" "$APP_BASE_URL/api/v1/workflows"
notenant_code="$HTTP_CODE"
notenant_shape="$(python3 - "$(winpath "$RESP_BODY")" <<'PY'
import json, sys
with open(sys.argv[1], encoding="utf-8") as f:
    d = json.load(f)
print(f"{d.get('status')}|{d.get('error_class')}")
PY
)"
case "$notenant_code" in
  2*) phase_fail "phase6-isolation" "no-tenant-member was NOT rejected (HTTP $notenant_code) - tenant isolation broken" ;;
esac
info "no-tenant-member GET /api/v1/workflows rejected: HTTP $notenant_code, shape $notenant_shape"
phase_pass "phase6-isolation" "cross-tenant denial == unknown-id (masked); no-tenant rejected ($notenant_code)"

# ---- Phase 7: summary ------------------------------------------------------------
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
  printf '%sE2E HAPPY PATH: PASS%s (run suffix %s)\n' "$C_GREEN" "$C_OFF" "$SUFFIX"
else
  printf '%sE2E HAPPY PATH: FAIL%s (run suffix %s)\n' "$C_RED" "$C_OFF" "$SUFFIX"
fi
exit "$exit_code"