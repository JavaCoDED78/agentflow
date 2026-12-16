#!/usr/bin/env bash
#
# S16-06 trace-verification E2E test (WS2): the S16-06 acceptance, end to end, against the live
# local stack.
#
# Proves the S16-06 acceptance over real HTTP with real tokens and read-only Tempo API queries:
#   0. preflight          - compose containers healthy (core stack + observability), app reachable,
#                           Tempo queryable, test tokens acquired
#   1. knowledge-base     - ADMIN creates a knowledge base (201), uploads the q1 demo PDF as a
#                           content-unique per-run copy (202); the ingestion pipeline brings it to
#                           INDEXED (best effort - the trace journey does not depend on it)
#   2. workflow           - ADMIN creates a definition, pins a draft version from the demo graph
#                           (RETRIEVE_CONTEXT -> TOOL_CALL(calculator) -> FINALIZE, 201) and
#                           activates it (200)
#   3. happy-run          - MEMBER starts a run with a CLIENT-GENERATED W3C traceparent and a
#                           UUID Idempotency-Key (202); the worker drives it to SUCCEEDED
#   4. run-create-trace   - the run's trace is found in Tempo BY TRACE ID (GET /api/traces/<id>,
#                           polled until the OTLP export lands) and the run-create leg shape is
#                           asserted: `http post /api/v1/runs` root + the Spring Security chain +
#                           `KafkaMessageDeliverer#deliver`, both parented to the EXTERNAL client
#                           span (the two sibling roots under the client traceparent are expected -
#                           spike report finding F6)
#   5. worker-leg-spans   - S16-21 single-trace model: the worker restores the run's persisted
#                           request traceparent, so the worker step/tool spans join the
#                           run-create trace UNDER THE SAME TRACE ID (the old D5 model - ROOT
#                           spans in fresh traces - is superseded). The assertion is in-trace:
#                           the run-create trace (phase 4's, GET /api/traces/<id>) is re-fetched
#                           until spans named WorkflowWorker#executeStep (>= 1) and
#                           BoundedToolExecutor#execute (>= 1) appear INSIDE it with
#                           correlation_id == the run id (RunService: correlationId = runId;
#                           ToolCallStepHandler passes the run id as the tool-call correlation).
#                           Worker pickup is a ~3-4 s DB-poll cycle plus OTLP export lag, so the
#                           wait is bounded (WORKER_SCAN_BUDGET) but patient. The window scan is
#                           NOT used for this leg anymore - the S16-21 single-trace model is the
#                           design and stays regardless (finding F1's scheduler-tick noise is
#                           suppressed by default since S16-23, so window searches are no longer
#                           flooded - but in-trace discovery is the pinned path, not the window).
#   6. ingestion-leg      - SECONDARY, skip-able: `DocumentIndexingWorker#handle` +
#                           `ResilientEmbeddingModel#embed` link under the UPLOAD request's own
#                           trace (the ingestion producers pass traceparent = null, so the write-
#                           time server span is folded in - spike report section 3 leg 2). The
#                           upload endpoint takes NO client traceparent (verified), so the leg is
#                           discovered by a tag search keyed on `correlation_id` == the document
#                           id (DocumentService passes correlationId = documentId). A miss is
#                           reported as SKIP, never as a fabricated PASS
#   7. failure-probe      - one deterministic failure: a workflow whose TOOL_CALL node references
#                           tool `definitely_not_registered_tool` -> permanent policy denial ->
#                           step FAILED with errorCode `tool_policy_denial` (errorSummary mentions
#                           `unknown_tool`), unreachable finalize step SKIPPED, run FAILED, result
#                           endpoint 409 RFC 9457, and the failure run's run-create trace found by
#                           its own client traceparent (its in-trace worker-leg spans are then
#                           reported as informational evidence - soft, never a gate)
#   8. summary            - PASS/FAIL table with phase timings + the D4 evidence block (exact
#                           curl-able queries + recorded trace ids for every asserted leg);
#                           non-zero exit on any FAIL
#
# Span vocabulary (the parent-fixed contract; WS1 lands the two NEW names in parallel, so all six
# are asserted or honestly reported):
#   existing: ResilientChatModel#chat, ResilientEmbeddingModel#embed,
#             KafkaMessageDeliverer#deliver, DocumentIndexingWorker#handle
#   new:      WorkflowWorker#executeStep, BoundedToolExecutor#execute
#   ResilientChatModel#chat is registered but NOT asserted as present: the demo graph has no chat
#   step, so the span never fires on this journey (spike report finding G6). It stays in the
#   vocabulary; the script prints the N/A note instead of fabricating a presence assertion.
#
# Prerequisites (see docs/runbooks/local-auth.md and docs/demo/test-accounts.md):
#   - the compose stack up: profiles core + messaging + identity + ai-local + observability
#       docker compose --file infra/compose/docker-compose.yml \
#         --profile core --profile messaging --profile identity --profile ai-local \
#         --profile observability up -d
#     (the local Kafka EXTERNAL listener must be reachable at localhost:10092; the OTel Collector
#     listens on 4318 and Tempo's query API on 3200)
#   - the database schema exists: Flyway is an explicit step, never on startup
#       ./gradlew flywayMigrate (idempotent; a clean no-op once the schema exists)
#   - the local realm test users and the two demo tenants exist:
#       python3 scripts/create-test-users.py (idempotent)
#   - KEYCLOAK_TEST_PASSWORD is set in the git-ignored repo-root .env (PROPERTIES-style line;
#     this script parses it, it never sources the file and never prints the password)
#   - the `nomic-embed-text` model pulled into the Ollama container:
#       docker exec agentflow-ollama ollama pull nomic-embed-text
#   - the app running with the S16-02 demo property set - see the header of scripts/e2e-happy-path.sh
#     for the exact boot command. On top of that set, tracing export needs NO extra flag: the
#     local profile already points the OTLP exporter at http://localhost:4318 (the observability
#     profile's collector; application-local.yml, overridable via AGENTFLOW_OTLP_ENDPOINT) and
#     sampling is 1.0 (landed with S13-03). The worker leg span names (WorkflowWorker#executeStep,
#     BoundedToolExecutor#execute) land with WS1 and join the run-create trace with S16-21 (the
#     single-trace model) - this script asserts them in-trace, so a pre-S16-21 app fails phase 5
#     by design (the gate requires the single-trace continuity).
#
# Optional environment:
#   APP_BASE_URL            default http://localhost:8080
#   TEMPO_BASE_URL          default http://localhost:3200
#   APP_LOG                 path to the app's log file; when set, a hard-failing phase dumps its
#                           tail (the app log is redaction-compliant by design - no secrets)
#   DOC_POLL_BUDGET         default 300 (seconds; document INDEXED wait - best effort)
#   RUN_POLL_BUDGET         default 90  (seconds; run terminal-state wait)
#   TRACE_POLL_BUDGET       default 90  (seconds; Tempo trace-by-id wait)
#   WORKER_SCAN_BUDGET      default 150 (seconds; in-trace worker-leg wait budget - worker
#                           pickup ~3-4 s + run duration + OTLP export lag)
#   INGESTION_SCAN_BUDGET   default 90  (seconds; ingestion-leg window-scan budget)
#
# Re-runnable: every run uses a unique name suffix (date +%s); knowledge base and workflow names
# are unique per tenant, so repeated runs never collide. The demo PDF is uploaded as a
# content-unique per-run copy (a trailing marker after %%EOF), because the upload idempotency key
# is (tenant_id, sha256). Run-create Idempotency-Keys are fresh UUIDs (finding F3 was fixed by
# S16-24: a non-UUID key now renders as 400 Problem Details). Created knowledge bases, documents,
# workflow definitions, versions
# and runs stay in the local database (there are no delete endpoints); the stack itself is never
# touched - this script only reads it (Tempo queries) and drives the demo business endpoints.
#
# Failure semantics (deviation from the e2e-* precedent, deliberate): journey-blocking setup
# errors (preflight, KB, workflow, run creation, terminal state) use phase_fail - the script
# exits at the first one, like the precedent. Trace-ASSERTION failures use phase_fail_soft -
# they are recorded in the table and the run continues, so the PASS/FAIL table always renders
# and the exit code reflects every failing assertion, not just the first. SKIP rows (the
# secondary ingestion leg) never affect the exit code.
set -euo pipefail

# ---- Configuration ----------------------------------------------------------
REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
APP_BASE_URL="${APP_BASE_URL:-http://localhost:8080}"
TEMPO_BASE_URL="${TEMPO_BASE_URL:-http://localhost:3200}"
APP_LOG="${APP_LOG:-}"
SUFFIX="$(date +%s)"
KB_NAME="s16-06-trace-${SUFFIX}"
WF_NAME="s16-06-trace-wf-${SUFFIX}"
FAIL_WF_NAME="s16-06-trace-fail-wf-${SUFFIX}"
DOC_DIR="$REPO_ROOT/docs/demo/documents"
DOC_Q1="$DOC_DIR/example-analytics-q1-2026-financial-summary.pdf"
ENV_FILE="$REPO_ROOT/.env"

DOC_POLL_BUDGET="${DOC_POLL_BUDGET:-300}"
RUN_POLL_BUDGET="${RUN_POLL_BUDGET:-90}"
TRACE_POLL_BUDGET="${TRACE_POLL_BUDGET:-90}"
WORKER_SCAN_BUDGET="${WORKER_SCAN_BUDGET:-150}"
INGESTION_SCAN_BUDGET="${INGESTION_SCAN_BUDGET:-90}"
POLL_INTERVAL=3
TRACE_POLL_INTERVAL=5
SCAN_RETRY_INTERVAL=10
SEARCH_LIMIT=500
SCAN_MAX_FETCHES=200

# Span vocabulary (parent-fixed contract - see the header block).
SPAN_HTTP_RUN="http post /api/v1/runs"
SPAN_DELIVER="KafkaMessageDeliverer#deliver"
SPAN_HANDLE="DocumentIndexingWorker#handle"
SPAN_EMBED="ResilientEmbeddingModel#embed"
SPAN_CHAT="ResilientChatModel#chat"
SPAN_STEP="WorkflowWorker#executeStep"
SPAN_TOOL_EXEC="BoundedToolExecutor#execute"
SPAN_VOCAB=("$SPAN_CHAT" "$SPAN_EMBED" "$SPAN_DELIVER" "$SPAN_HANDLE" "$SPAN_STEP" "$SPAN_TOOL_EXEC")

# Evidence/reporting state (initialized so set -u never trips on a skipped phase).
RUN_ID=""
TRACE_ID=""
SPAN_ID=""
TRACEPARENT=""
IDEMPOTENCY_KEY=""
KB_ID=""
DOC_ID=""
WF_ID=""
VERSION_ID=""
RUN_CREATED_EPOCH=0
RUN_FINISHED_EPOCH=0
UPLOAD_EPOCH=0
INDEXED_EPOCH=0
ingest_start=0
ingest_end=0
WORKER_SPAN_IDS=""
INGESTION_TRACE_IDS=""
FAIL_WF_ID=""
FAIL_VERSION_ID=""
FAIL_RUN_ID=""
FAIL_TRACE_ID=""
FAIL_SPAN_ID=""
FAIL_TRACEPARENT=""
FAIL_RUN_CREATED_EPOCH=0

REQUIRED_CONTAINERS=(
  agentflow-postgres agentflow-redis agentflow-garage
  agentflow-kafka agentflow-keycloak agentflow-ollama
  agentflow-otel-collector agentflow-tempo
)

TMPD="$(mktemp -d)"
RESP_BODY="$TMPD/resp.json"
TRACECHECK="$TMPD/tracecheck.py"
CHECKS_FILE="$TMPD/checks.txt"
: >"$CHECKS_FILE"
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
skip() { printf '%s %sSKIP%s  %-28s %s\n' "$(ts)" "$C_YELLOW" "$C_OFF" "$1" "$2"; }
info() { printf '%s %s\n' "$(ts)" "$*"; }
header() { printf '\n%s==> %s%s\n' "$C_BLUE" "$*" "$C_OFF"; }

# winpath PATH - MSYS paths (/c/ or /tmp/ style) -> Windows-native path. git-bash's curl and the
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
# Used for journey-blocking setup errors only (preflight, KB, workflow, run creation).
phase_fail() {
  local name=$1 detail=$2
  PHASE_LOG+=("$name|FAIL|$((SECONDS - PHASE_START))|$detail")
  fail "$name" "$detail"
  dump_diagnostics
  exit 1
}

# Record a FAILING ASSERTION without exiting: the run continues so the PASS/FAIL table renders
# with every failing assertion visible, and the exit code reflects all of them.
phase_fail_soft() {
  local name=$1 detail=$2
  PHASE_LOG+=("$name|FAIL|$((SECONDS - PHASE_START))|$detail")
  fail "$name" "$detail"
}

# Record a SKIP: an optional/secondary check that could not be exercised. Never affects the
# exit code (the honest alternative to fabricating a PASS).
phase_skip() {
  local name=$1 detail=$2
  PHASE_LOG+=("$name|SKIP|$((SECONDS - PHASE_START))|$detail")
  skip "$name" "$detail"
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
    printf '%sE2E TRACE run FAILED (exit %s). Created rows stay in the local database by design\n%s(the API has no delete endpoints); the docker stack is left untouched.%s\n' \
      "$C_RED" "$rc" "$C_YELLOW" "$C_OFF"
  else
    printf '%sE2E TRACE run complete. Created rows stay in the local database by design (no delete\nendpoints); the docker stack is left untouched.%s\n' "$C_GREEN" "$C_OFF"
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

# gen_trace_id / gen_span_id - valid W3C sample ids: lowercase hex, explicitly non-zero
# (the traceparent contract in the brief; the zero vector is the invalid all-zeros id).
gen_trace_id() {
  python3 <<'PY'
import secrets, sys
while True:
    value = secrets.token_hex(16)
    if value != "0" * 32:
        print(value)
        sys.exit(0)
PY
}

gen_span_id() {
  python3 <<'PY'
import secrets, sys
while True:
    value = secrets.token_hex(8)
    if value != "0" * 16:
        print(value)
        sys.exit(0)
PY
}

# ---- HTTP helper --------------------------------------------------------------
# http METHOD TOKEN URL [extra curl args] - runs the request, stores the body in
# $RESP_BODY, sets $HTTP_CODE (000 on a connection failure). Never prints the token.
HTTP_CODE=000
http() {
  local method=$1 token=$2 url=$3
  shift 3
  HTTP_CODE=$(curl -sS -X "$method" "$url" \
      -H "Authorization: Bearer $token" \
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

add_check() { printf '%s\n' "$1" >>"$CHECKS_FILE"; }

# ---- Tempo helpers --------------------------------------------------------------
# Tempo query syntax is pinned live (spike report section 2) - use exactly these, nothing else:
#   GET /api/traces/<traceID>  -> {"batches":[{"scopeSpans":[{"spans":[<span objects>]}]}]}
#   GET /api/search?start=<epochSec>&end=<epochSec>&limit=<N>
#                                -> {"traces":[{"traceID", "rootTraceName", <other fields>}]}
# There is NO attribute search via the plain API - never use one. spanId/parentSpanId values
# are base64-encoded in the API response (tracecheck.py decodes them to hex).

# has_spans FILE - exit 0 when the trace JSON holds at least one span.
has_spans() {
  python3 - "$(winpath "$1")" <<'PY'
import json, sys
try:
    doc = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    sys.exit(1)
n = sum(len(s.get("spans") or []) for b in (doc.get("batches") or []) for s in (b.get("scopeSpans") or []))
sys.exit(0 if n > 0 else 1)
PY
}

# fetch_by_correlation OUTDIR CORRELATION START_EPOCH
# Discovers a leg's traces with a Tempo TAG search on the correlation_id attribute:
# /api/search?tags=correlation_id=<id> is attribute-indexed and returns exactly the traces
# carrying that value. The plain window search (start/end/limit) must NOT be used for leg
# discovery: it returns newest-first with a result cap, so in a busy window the leg traces
# can fall past the cap and never appear (S16-06 live gate, run3 diagnosis: 55 candidates,
# 0 leg traces found). Finding F1's scheduler-tick flood is suppressed by default since
# S16-23, but the in-trace/tag-search design stays regardless.
# Fetches each matching trace's JSON into OUTDIR (<traceID>.json; existing files are skipped,
# so retries only add new data). The caller scans OUTDIR with tracecheck.py. Since S16-21 the
# only tag-search consumer is the ingestion leg (phase 6): the worker leg is asserted in-trace
# (phase 5, by trace id).
fetch_by_correlation() {
  local outdir=$1 corr=$2 wstart=$3
  mkdir -p "$outdir"
  local wend=$(( $(date +%s) + 5 ))
  python3 - "$(winpath "$outdir")" "$corr" "$wstart" "$wend" "$TEMPO_BASE_URL" <<'FETCHCORR_EOF'
import json, os, sys, urllib.request
outdir, corr, start, end, base = sys.argv[1:6]
url = f"{base}/api/search?tags=correlation_id={corr}&start={start}&end={end}&limit=100"
try:
    doc = json.load(urllib.request.urlopen(url, timeout=30))
except Exception:
    sys.exit(0)
seen = set()
for t in doc.get("traces", []):
    tid = t.get("traceID")
    if not tid or tid in seen:
        continue
    seen.add(tid)
    path = os.path.join(outdir, tid + ".json")
    if os.path.exists(path):
        continue
    try:
        with open(path, "wb") as f:
            f.write(urllib.request.urlopen(f"{base}/api/traces/{tid}", timeout=30).read())
    except Exception:
        pass
FETCHCORR_EOF
}

# poll_run_create_shape TRACE_ID TRACE_FILE CLIENT_SPAN_HEX CORRELATION HTTP_SPAN_NAME [BUDGET_S]
# Polls the run-create leg shape check until it passes or the budget expires. The shape must
# NOT be asserted once right after the trace appears: the outbox deliver hop
# (KafkaMessageDeliverer#deliver) is exported seconds AFTER the API request completes, so a
# single immediate check races the export (run4 diagnosis: 6 spans present, the deliver span
# not yet indexed). Re-fetches the trace on every attempt; prints the final attempt's CHECK
# lines; returns 0 on pass, 1 on timeout.
poll_run_create_shape() {
  local trace_id=$1 trace_file=$2 client_span=$3 corr=$4 http_span=$5 budget=${6:-$TRACE_POLL_BUDGET}
  local deadline=$(( SECONDS + budget )) out="$TMPD/shape-last.txt" code
  while (( SECONDS < deadline )); do
    code="$(curl -sS -o "$(winpath "$trace_file")" -w '%{http_code}' --max-time 30 "$TEMPO_BASE_URL/api/traces/$trace_id" 2>/dev/null)" || code=000
    if [[ "$code" == "200" ]] && python3 "$(winpath "$TRACECHECK")" run-creation "$(winpath "$trace_file")" "$client_span" "$corr" "$http_span" >"$out" 2>&1; then
      cat "$out"
      return 0
    fi
    sleep "$TRACE_POLL_INTERVAL"
  done
  cat "$out" 2>/dev/null
  return 1
}

# ---- tracecheck.py (Tempo JSON analysis helper, written once into the scratch dir) ----
cat >"$TRACECHECK" <<'TRACECHECK_EOF'
#!/usr/bin/env python3
"""S16-06 e2e-trace helper: Tempo JSON analysis (trace ids, run-create-leg checks, window scans).

Subcommands:
  traceids SEARCH_FILE              print one traceID per line from a /api/search response
  run-creation TRACE_FILE CLIENT_SPAN_HEX RUN_ID HTTP_SPAN_NAME
                                    assert the run-create leg shape; print CHECK lines; exit 0/1
  worker-leg TRACE_FILE TRACE_ID RUN_ID STEP_NAME TOOL_NAME EMBED_NAME
                                    S16-21 in-trace worker-leg check: assert the worker
                                    step/tool spans are INSIDE the trace with correlation_id ==
                                    RUN_ID; print MATCH/CHECK/SUMMARY lines; exit 0/1
  scan TRACE_DIR NAMES_CSV CORRELATION
                                    window-scan analysis; print MATCH/ORPHAN/SUMMARY lines

Tempo API shapes (pinned live, spike report S16-06 section 2):
  GET /api/traces/<id> -> {"batches":[{"scopeSpans":[{"spans":[<span objects>]}]}]}
  spanId/parentSpanId are base64-encoded; attributes look like
  [{"key": <key>, "value": {"stringValue": <value>}}]
"""
import base64
import binascii
import json
import os
import sys


def load(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def spans_of(doc):
    out = []
    for batch in doc.get("batches") or []:
        for scope in batch.get("scopeSpans") or []:
            for span in scope.get("spans") or []:
                out.append(span)
    return out


def to_hex(value):
    """Tempo returns span/parent ids base64-encoded; decode to lowercase hex.
    Values that are already hex pass through; empty/undecodable values pass through lowercased."""
    if not value or not isinstance(value, str):
        return ""
    text = value.strip()
    if len(text) in (16, 32) and all(c in "0123456789abcdefABCDEF" for c in text):
        return text.lower()
    try:
        return base64.b64decode(text).hex()
    except (binascii.Error, ValueError):
        return text.lower()


def attr_map(span):
    out = {}
    for attribute in span.get("attributes") or []:
        if not isinstance(attribute, dict):
            continue
        key = attribute.get("key")
        value = attribute.get("value")
        if isinstance(value, dict):
            for kind in ("stringValue", "intValue", "boolValue"):
                if kind in value:
                    out[key] = str(value[kind])
                    break
            else:
                out[key] = ""
        elif value is not None:
            out[key] = str(value)
    return out


def cmd_traceids(path):
    try:
        doc = load(path)
    except Exception:
        return
    seen = set()
    for trace in doc.get("traces") or []:
        trace_id = trace.get("traceID") or trace.get("traceId")
        if trace_id and trace_id not in seen:
            seen.add(trace_id)
            print(trace_id)


def cmd_run_creation(path, client_span_hex, run_id, http_span_name):
    try:
        doc = load(path)
    except Exception as exc:
        print("CHECK trace-parse FAIL cannot parse {}: {}".format(path, exc))
        return 1
    spans = spans_of(doc)
    failures = 0

    print("Evidence: {} span(s) in the trace; dump (name | spanId | parentSpanId):".format(len(spans)))
    for span in spans:
        print("  {} | {} | {}".format(
            span.get("name", "?"),
            to_hex(span.get("spanId")) or "-",
            to_hex(span.get("parentSpanId")) or "-"))

    def report(check, ok, detail):
        nonlocal failures
        if not ok:
            failures += 1
        print("CHECK {} {} {}".format(check, "PASS" if ok else "FAIL", detail))

    # 1. The HTTP server span for POST /runs, parented to the client span.
    http_span = None
    for span in spans:
        name = span.get("name") or ""
        if name == http_span_name or (name.startswith("http post") and "/api/v1/runs" in name):
            http_span = span
            break
    if http_span is None:
        report("http-post-span", False,
               "no span named {!r} (or an http-post fallback) found".format(http_span_name))
    else:
        parent = to_hex(http_span.get("parentSpanId"))
        report("http-post-span", parent == client_span_hex,
               "found; parentSpanId={} clientSpanId={}".format(parent or "(none)", client_span_hex))

    # 2. The outbox delivery span: parented to the client span, correlation_id == the run id.
    deliver = None
    for span in spans:
        if (span.get("name") or "") == "KafkaMessageDeliverer#deliver":
            deliver = span
            break
    if deliver is None:
        report("deliver-span", False, "no KafkaMessageDeliverer#deliver span found")
    else:
        parent = to_hex(deliver.get("parentSpanId"))
        report("deliver-span", parent == client_span_hex,
               "found; parentSpanId={} clientSpanId={}".format(parent or "(none)", client_span_hex))
        correlation = attr_map(deliver).get("correlation_id", "")
        report("deliver-correlation", correlation == run_id,
               "correlation_id={} expected={}".format(correlation or "(none)", run_id))

    # 3. The Spring Security chain spans (framework spans; names per spike report section 3).
    security_names = [
        (span.get("name") or "") for span in spans
        if any(token in (span.get("name") or "").casefold()
               for token in ("security", "authenticate", "authorize", "secured"))
    ]
    report("security-chain", len(security_names) >= 1,
           "{} security-related span(s): {}".format(len(security_names), ", ".join(security_names) or "(none)"))

    # 4. The spike observed 7 spans on this leg; require at least 5 (defensive lower bound).
    report("span-count", len(spans) >= 5, "{} span(s), expected >= 5".format(len(spans)))

    return 1 if failures else 0


def cmd_worker_leg(path, trace_id, run_id, step_name, tool_name, embed_name):
    """S16-21 in-trace worker-leg check (script phase 5): the worker step/tool spans must be
    INSIDE the run-create trace (one trace id) and carry correlation_id == the run id
    (WorkflowWorker#executeStep always sets it; ToolCallStepHandler passes the run id as the
    tool-call correlation, so BoundedToolExecutor#execute carries it too). Prints MATCH
    evidence lines (name | spanId | parentSpanId) for every qualifying span, CHECK verdicts
    and a machine-readable SUMMARY|step|tool|embed for the shell loop. The embed span is
    informational (name-only, any correlation): the demo graph's RETRIEVE_CONTEXT step embeds
    inside the run's own trace and the embed wrapper carries no correlation attribute."""
    try:
        doc = load(path)
    except Exception as exc:
        print("CHECK worker-leg-parse FAIL cannot parse {}: {}".format(path, exc))
        return 1
    spans = spans_of(doc)
    step_ids = []
    tool_ids = []
    embed_ids = []
    for span in spans:
        name = span.get("name") or ""
        if name == embed_name:
            embed_ids.append(to_hex(span.get("spanId")) or "-")
            continue
        if name not in (step_name, tool_name):
            continue
        if attr_map(span).get("correlation_id", "") != run_id:
            continue
        span_id = to_hex(span.get("spanId")) or "-"
        parent_id = to_hex(span.get("parentSpanId")) or "-"
        print("MATCH|{}|{}|{}".format(name, span_id, parent_id))
        if name == step_name:
            step_ids.append(span_id)
        else:
            tool_ids.append(span_id)

    print("CHECK worker-step-spans {} {} '{}' span(s) inside trace {} with correlation_id={}{}".format(
        "PASS" if step_ids else "FAIL", len(step_ids), step_name, trace_id, run_id,
        "" if step_ids else " (expected >= 1)"))
    print("CHECK worker-tool-spans {} {} '{}' span(s) inside trace {} with correlation_id={}{}".format(
        "PASS" if tool_ids else "FAIL", len(tool_ids), tool_name, trace_id, run_id,
        "" if tool_ids else " (expected >= 1)"))
    print("CHECK worker-embed-spans INFO {} '{}' span(s) inside trace {} (informational - the "
          "RETRIEVE_CONTEXT step's embed leg; never a gate)".format(
              len(embed_ids), embed_name, trace_id))
    print("SUMMARY|{}|{}|{}".format(len(step_ids), len(tool_ids), len(embed_ids)))
    return 0 if (step_ids and tool_ids) else 1


def cmd_scan(trace_dir, names_csv, correlation):
    names = {name.strip() for name in names_csv.split(",") if name.strip()}
    if not os.path.isdir(trace_dir):
        print("SUMMARY|0|0")
        return
    files = sorted(f for f in os.listdir(trace_dir) if f.endswith(".json"))
    n_traces = 0
    n_qualifying = 0
    for file_name in files:
        trace_id = file_name[: -len(".json")]
        try:
            doc = load(os.path.join(trace_dir, file_name))
        except Exception:
            continue
        spans = spans_of(doc)
        if not spans:
            continue
        n_traces += 1
        qualifies = any(attr_map(span).get("correlation_id") == correlation for span in spans)
        if qualifies:
            n_qualifying += 1
        for span in spans:
            name = span.get("name") or ""
            if name not in names:
                continue
            own = attr_map(span).get("correlation_id", "")
            kind = "MATCH" if (qualifies or own == correlation) else "ORPHAN"
            print("{}|{}|{}|{}|{}|{}".format(
                kind, trace_id, name,
                to_hex(span.get("spanId")) or "-",
                to_hex(span.get("parentSpanId")) or "-",
                own or "-"))
    print("SUMMARY|{}|{}".format(n_traces, n_qualifying))


def main():
    if len(sys.argv) < 3:
        print(__doc__)
        return 2
    command = sys.argv[1]
    if command == "traceids":
        cmd_traceids(sys.argv[2])
        return 0
    if command == "run-creation":
        if len(sys.argv) != 6:
            print("usage: run-creation TRACE_FILE CLIENT_SPAN_HEX RUN_ID HTTP_SPAN_NAME")
            return 2
        return cmd_run_creation(sys.argv[2], sys.argv[3].lower(), sys.argv[4], sys.argv[5])
    if command == "worker-leg":
        if len(sys.argv) != 8:
            print("usage: worker-leg TRACE_FILE TRACE_ID RUN_ID STEP_NAME TOOL_NAME EMBED_NAME")
            return 2
        return cmd_worker_leg(sys.argv[2], sys.argv[3], sys.argv[4],
                              sys.argv[5], sys.argv[6], sys.argv[7])
    if command == "scan":
        if len(sys.argv) != 5:
            print("usage: scan TRACE_DIR NAMES_CSV CORRELATION")
            return 2
        cmd_scan(sys.argv[2], sys.argv[3], sys.argv[4])
        return 0
    print("unknown command: {}".format(command))
    return 2


if __name__ == "__main__":
    sys.exit(main())
TRACECHECK_EOF

# ---- Phase 0: preflight -------------------------------------------------------
phase_begin "phase0-preflight"

command -v docker >/dev/null 2>&1 || phase_fail "phase0-preflight" "docker is not on PATH"
command -v curl >/dev/null 2>&1 || phase_fail "phase0-preflight" "curl is not on PATH"
command -v python3 >/dev/null 2>&1 || phase_fail "phase0-preflight" "python3 is not on PATH"

for name in "${REQUIRED_CONTAINERS[@]}"; do
  st="$(docker inspect --format '{{.State.Health.Status}}' "$name" 2>/dev/null || echo missing)"
  [[ "$st" == "healthy" ]] || phase_fail "phase0-preflight" "container $name is '$st' (expected healthy; bring the stack up: core + messaging + identity + ai-local + observability)"
done
phase_pass "phase0-preflight" "docker: ${REQUIRED_CONTAINERS[*]} healthy"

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
(( app_up == 1 )) || phase_fail "phase0-preflight" "app not reachable/up at $APP_BASE_URL/actuator/health (start it with the S16-02 demo property set - see this script's header and scripts/e2e-happy-path.sh)"
info "app: $APP_BASE_URL/actuator/health UP"

# Tempo queryability: a real /api/search probe (not just a port check) - the script's whole
# verification path depends on the query API answering.
tempo_ok=0
for _ in $(seq 1 6); do
  probe_start=$(( $(date +%s) - 60 ))
  probe_end=$(date +%s)
  # -o must be a real file, never /dev/null: the UCRT64 curl on this host cannot
  # write MSYS's /dev/null and exits 23 after a fully received response, which
  # makes the "|| echo 000" fallback append to the captured code ("200000") and
  # fail the probe even when Tempo answered 200.
  code="$(curl -sS -o "$(winpath "$TMPD/tempo-probe.json")" -w '%{http_code}' --max-time 5 "$TEMPO_BASE_URL/api/search?start=$probe_start&end=$probe_end&limit=1" 2>/dev/null || echo 000)"
  if [[ "$code" == "200" ]]; then
    tempo_ok=1
    break
  fi
  sleep 5
done
(( tempo_ok == 1 )) || phase_fail "phase0-preflight" "Tempo not queryable at $TEMPO_BASE_URL/api/search (bring the stack up with the observability profile; the app's OTLP export must reach the collector - application-local.yml defaults to http://localhost:4318)"
info "Tempo queryable: $TEMPO_BASE_URL"

# KEYCLOAK_TEST_PASSWORD: PROPERTIES-style .env line - parse with grep/cut, NEVER source
pw_key="KEYCLOAK_TEST_""PASSWORD"
read_env_value() {  # read_env_value KEY FILE -> first match's value, CR and quotes stripped
  grep "^$1=" "$2" | head -n1 | cut -d= -f2- | tr -d '\r' | tr -d "\"'"
}
pw_raw="$(read_env_value "$pw_key" "$ENV_FILE" || true)"
printf -v "$pw_key" '%s' "$pw_raw"
export KEYCLOAK_TEST_PASSWORD
[[ -n "$KEYCLOAK_TEST_PASSWORD" ]] || phase_fail "phase0-preflight" "KEYCLOAK_TEST_PASSWORD missing from .env (see docs/runbooks/local-auth.md)"
info "KEYCLOAK_TEST_PASSWORD parsed from .env (value not shown)"

TOKEN_ADMIN="$(python3 "$(winpath "$REPO_ROOT/scripts/get-user-token.py")" tenant-a-admin 2>"$TMPD/tok.err")" || {
  cat "$TMPD/tok.err" || true
  phase_fail "phase0-preflight" "tenant-a-admin token acquisition failed"
}
TOKEN_MEMBER="$(python3 "$(winpath "$REPO_ROOT/scripts/get-user-token.py")" tenant-a-member 2>"$TMPD/tok.err")" || {
  cat "$TMPD/tok.err" || true
  phase_fail "phase0-preflight" "tenant-a-member token acquisition failed"
}
info "tokens acquired (admin=${#TOKEN_ADMIN} chars, member=${#TOKEN_MEMBER} chars; values never printed)"
info "span vocabulary (parent-fixed contract): ${SPAN_VOCAB[*]}"
info "note: ResilientChatModel#chat is registered but never fires on the demo graph (finding G6) - reported, not asserted present"
phase_pass "phase0-preflight" "containers + app + Tempo + tokens ready"

# ---- Phase 1: knowledge base + demo document ------------------------------------
phase_begin "phase1-knowledge-base"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$KB_NAME\", \"embeddingModel\": \"nomic-embed-text\"}"
expect_code "phase1-knowledge-base" 201 "knowledge-base create"
KB_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$KB_ID" ]] || phase_fail "phase1-knowledge-base" "knowledge-base create returned no id"
info "KB_ID=$KB_ID"

[[ -f "$DOC_Q1" ]] || phase_fail "phase1-knowledge-base" "demo document not found: $DOC_Q1"
run_doc="$TMPD/run-q1.pdf"
cp "$DOC_Q1" "$run_doc"
printf '%%%% s16-06-trace-run-%s\n' "$SUFFIX" >>"$run_doc"
UPLOAD_EPOCH=$(date +%s)
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/knowledge-bases/$KB_ID/documents" \
  -F "file=@$(winpath "$run_doc");type=application/pdf"
expect_code "phase1-knowledge-base" 202 "document upload"
DOC_ID="$(jget "$RESP_BODY" 'd["documentId"]')"
[[ -n "$DOC_ID" ]] || phase_fail "phase1-knowledge-base" "document upload returned no documentId"
info "DOC_ID=$DOC_ID (content-unique per-run copy)"

# INDEXED wait - BEST EFFORT: the trace journey (run-create + worker legs) does not depend on
# ingestion; a slow/failed embedding pipeline must not block the trace gate. The ingestion-leg
# phase reports honestly whatever the pipeline did.
doc_deadline=$(( SECONDS + DOC_POLL_BUDGET ))
doc_status=""
while (( SECONDS < doc_deadline )); do
  http GET "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/documents/$DOC_ID"
  doc_status="$(jget "$RESP_BODY" 'd["status"]')"
  case "$doc_status" in
    INDEXED) INDEXED_EPOCH=$(date +%s); break ;;
    FAILED) break ;;
  esac
  sleep "$POLL_INTERVAL"
done
if [[ "${doc_status:-}" == "INDEXED" ]]; then
  phase_pass "phase1-knowledge-base" "KB $KB_ID; document $DOC_ID INDEXED"
else
  info "document $DOC_ID not INDEXED within the budget (last status: ${doc_status:-unknown}) - continuing; the ingestion-leg phase reports honestly"
  phase_pass "phase1-knowledge-base" "KB $KB_ID; document $DOC_ID uploaded (INDEXED wait best effort)"
fi

# ---- Phase 2: workflow definition (demo graph) -----------------------------------
phase_begin "phase2-workflow"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$WF_NAME\", \"description\": \"S16-06 trace gate: retrieve + calculator + finalize\"}"
expect_code "phase2-workflow" 201 "workflow create"
WF_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$WF_ID" ]] || phase_fail "phase2-workflow" "workflow create returned no id"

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
        "summary": "Example Analytics' total revenue in Q1 2026 was 4,200 USD thousands."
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
expect_code "phase2-workflow" 201 "version pin"
VERSION_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$VERSION_ID" ]] || phase_fail "phase2-workflow" "version pin returned no id"

http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$WF_ID/versions/$VERSION_ID/activate"
expect_code "phase2-workflow" 200 "version activate"
info "WF_ID=$WF_ID VERSION_ID=$VERSION_ID (demo graph: RETRIEVE_CONTEXT -> TOOL_CALL(calculator) -> FINALIZE)"
phase_pass "phase2-workflow" "workflow $WF_ID version $VERSION_ID activated"

# ---- Phase 3: happy run with a CLIENT-GENERATED traceparent ----------------------
phase_begin "phase3-happy-run"

TRACE_ID="$(gen_trace_id)"
SPAN_ID="$(gen_span_id)"
TRACEPARENT="00-${TRACE_ID}-${SPAN_ID}-01"
IDEMPOTENCY_KEY="$(new_uuid)"   # finding F3 (fixed by S16-24): a non-UUID Idempotency-Key renders as 400
info "traceparent=$TRACEPARENT (trace=$TRACE_ID span=$SPAN_ID) idempotency-key=$IDEMPOTENCY_KEY"

RUN_CREATED_EPOCH=$(date +%s)
http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs" \
  -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $IDEMPOTENCY_KEY" \
  -H "traceparent: $TRACEPARENT" \
  --data-binary "{\"workflowId\": \"$WF_ID\"}"
expect_code "phase3-happy-run" 202 "run create"
RUN_ID="$(jget "$RESP_BODY" 'd["id"]')"
[[ -n "$RUN_ID" ]] || phase_fail "phase3-happy-run" "run create returned no id"
info "RUN_ID=$RUN_ID"

# Poll until terminal (SUCCEEDED / FAILED / CANCELLED - WorkflowRunState; the live spike evidence:
# terminal quickly, the worker pickup is a ~3-4 s DB-poll cycle).
run_deadline=$(( SECONDS + RUN_POLL_BUDGET ))
run_status=""
while (( SECONDS < run_deadline )); do
  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$RUN_ID"
  run_status="$(jget "$RESP_BODY" 'd["status"]')"
  case "$run_status" in
    SUCCEEDED|FAILED|CANCELLED) break ;;
  esac
  sleep "$POLL_INTERVAL"
done
RUN_FINISHED_EPOCH=$(date +%s)
[[ "$run_status" == "SUCCEEDED" ]] || phase_fail "phase3-happy-run" "run $RUN_ID did not reach SUCCEEDED within ${RUN_POLL_BUDGET}s (last status: ${run_status:-TIMEOUT})"
info "run $RUN_ID reached SUCCEEDED"
phase_pass "phase3-happy-run" "run $RUN_ID SUCCEEDED (traceparent $TRACEPARENT)"

# ---- Phase 4: run-create leg trace (found BY TRACE ID) ---------------------------
phase_begin "phase4-run-create-trace"

TRACE_FILE="$TMPD/trace-happy.json"
trace_found=0
trace_deadline=$(( SECONDS + TRACE_POLL_BUDGET ))
while (( SECONDS < trace_deadline )); do
  TEMPO_CODE="$(curl -sS -o "$(winpath "$TRACE_FILE")" -w '%{http_code}' --max-time 30 "$TEMPO_BASE_URL/api/traces/$TRACE_ID" 2>/dev/null)" || TEMPO_CODE=000
  if [[ "$TEMPO_CODE" == "200" ]] && has_spans "$TRACE_FILE"; then
    trace_found=1
    break
  fi
  sleep "$TRACE_POLL_INTERVAL"
done

if (( trace_found == 0 )); then
  phase_fail_soft "phase4-run-create-trace" "trace $TRACE_ID not found in Tempo within ${TRACE_POLL_BUDGET}s (last HTTP $TEMPO_CODE) - check the OTLP export path (app -> collector :4318 -> Tempo)"
else
  info "trace $TRACE_ID found in Tempo (HTTP 200); polling the run-create leg shape (the outbox deliver hop lands seconds after the request):"
  if poll_run_create_shape "$TRACE_ID" "$TRACE_FILE" "$SPAN_ID" "$RUN_ID" "$SPAN_HTTP_RUN"; then
    phase_pass "phase4-run-create-trace" "http post + deliver (parented to the client span) + security chain in trace $TRACE_ID"
  else
    phase_fail_soft "phase4-run-create-trace" "run-create leg shape mismatch in trace $TRACE_ID after ${TRACE_POLL_BUDGET}s - see the CHECK lines above"
  fi
fi

# ---- Phase 5: worker-leg spans INSIDE the run-create trace (S16-21 single-trace) ----
# The worker restores the run's persisted request traceparent, so WorkflowWorker#executeStep
# (and its nested BoundedToolExecutor#execute) join the run-create trace under the SAME trace
# id - they are no longer ROOTs in fresh traces (the old D5 model). The assertion is in-trace:
# re-fetch GET /api/traces/$TRACE_ID until >=1 executeStep and >=1 toolExecute span appear
# INSIDE the trace with correlation_id == the run id. Worker pickup is a ~3-4 s DB-poll cycle
# plus OTLP export lag, so the wait reuses the WORKER_SCAN_BUDGET idiom: bounded but patient.
# Phase 4's shape checks stay valid - the worker spans are ADDITIVE spans in that trace.
phase_begin "phase5-worker-leg-spans"

WORKER_TRACE_FILE="$TMPD/trace-happy-worker-leg.json"
worker_deadline=$(( SECONDS + WORKER_SCAN_BUDGET ))
worker_leg_out=""
step_matches=0
tool_matches=0
embed_matches=0
while true; do
  TEMPO_CODE="$(curl -sS -o "$(winpath "$WORKER_TRACE_FILE")" -w '%{http_code}' --max-time 30 "$TEMPO_BASE_URL/api/traces/$TRACE_ID" 2>/dev/null)" || TEMPO_CODE=000
  if [[ "$TEMPO_CODE" == "200" ]]; then
    worker_leg_out="$(python3 "$(winpath "$TRACECHECK")" worker-leg "$(winpath "$WORKER_TRACE_FILE")" "$TRACE_ID" "$RUN_ID" "$SPAN_STEP" "$SPAN_TOOL_EXEC" "$SPAN_EMBED" 2>/dev/null || true)"
    step_matches="$(printf '%s\n' "$worker_leg_out" | awk -F'|' '$1=="SUMMARY" {print $2+0; exit}')"
    tool_matches="$(printf '%s\n' "$worker_leg_out" | awk -F'|' '$1=="SUMMARY" {print $3+0; exit}')"
    embed_matches="$(printf '%s\n' "$worker_leg_out" | awk -F'|' '$1=="SUMMARY" {print $4+0; exit}')"
    step_matches="${step_matches:-0}"
    tool_matches="${tool_matches:-0}"
    embed_matches="${embed_matches:-0}"
  fi
  if (( step_matches >= 1 && tool_matches >= 1 )); then
    break
  fi
  if (( SECONDS >= worker_deadline )); then
    break
  fi
  info "worker-leg spans incomplete inside trace $TRACE_ID (executeStep=$step_matches toolExecute=$tool_matches) - worker pickup (~3-4 s) + OTLP export lag; retrying in ${SCAN_RETRY_INTERVAL}s"
  sleep "$SCAN_RETRY_INTERVAL"
done

if [[ -n "$worker_leg_out" ]]; then
  printf '%s\n' "$worker_leg_out"
fi
WORKER_SPAN_IDS="$(printf '%s\n' "$worker_leg_out" | awk -F'|' '$1=="MATCH" {print $2":"$3}' | tr '\n' ',' | sed 's/,$//')"

if (( step_matches >= 1 && tool_matches >= 1 )); then
  phase_pass "phase5-worker-leg-spans" "executeStep x$step_matches + toolExecute x$tool_matches INSIDE the run-create trace $TRACE_ID (correlation_id=$RUN_ID); embed spans: $embed_matches; worker span ids: ${WORKER_SPAN_IDS:-none}"
else
  phase_fail_soft "phase5-worker-leg-spans" "worker-leg spans missing INSIDE the run-create trace $TRACE_ID after ${WORKER_SCAN_BUDGET}s: executeStep=$step_matches toolExecute=$tool_matches (expected >=1 each with correlation_id=$RUN_ID); last fetch HTTP ${TEMPO_CODE:-000}"
fi
info "ResilientChatModel#chat: not asserted present - the demo graph has no chat step (finding G6); the name stays in the vocabulary contract"

# ---- Phase 6: ingestion leg (SECONDARY, skip-able) -------------------------------
# The upload endpoint takes NO client traceparent (verified in DocumentUploadController), so the
# ingestion chain (DocumentIndexingWorker#handle + ResilientEmbeddingModel#embed under the
# upload request's own trace) is discovered by a Tempo tag search on correlation_id == the
# document id (DocumentService passes correlationId = documentId; the window search must NOT be
# used here either - newest-first + result cap, so in a busy window the leg traces can fall
# past it. Finding F1's scheduler-tick flood is suppressed by default since S16-23, but the
# design stays regardless). A miss is SKIP, never FAIL.
phase_begin "phase6-ingestion-leg"

INGESTION_DIR="$TMPD/ingestion-traces"
mkdir -p "$INGESTION_DIR"
ingest_start=$(( UPLOAD_EPOCH - 15 ))
ingest_deadline=$(( SECONDS + INGESTION_SCAN_BUDGET ))
ingest_scan_out=""
handle_matches=0
ingest_embed_matches=0
while true; do
  fetch_by_correlation "$INGESTION_DIR" "$DOC_ID" "$ingest_start"
  ingest_scan_out="$(python3 "$(winpath "$TRACECHECK")" scan "$(winpath "$INGESTION_DIR")" "$SPAN_HANDLE,$SPAN_EMBED" "$DOC_ID" 2>/dev/null || true)"
  handle_matches="$(printf '%s\n' "$ingest_scan_out" | awk -F'|' -v n="$SPAN_HANDLE" '$1=="MATCH" && $3==n {c++} END {print c+0}')"
  ingest_embed_matches="$(printf '%s\n' "$ingest_scan_out" | awk -F'|' -v n="$SPAN_EMBED" '($1=="MATCH" || $1=="ORPHAN") && $3==n {c++} END {print c+0}')"
  if (( handle_matches >= 1 )); then
    break
  fi
  if (( SECONDS >= ingest_deadline )); then
    break
  fi
  sleep "$SCAN_RETRY_INTERVAL"
done
ingest_end=$(date +%s)
INGESTION_TRACE_IDS="$(printf '%s\n' "$ingest_scan_out" | awk -F'|' '$1=="MATCH" && $3=="'"$SPAN_HANDLE"'" {print $2}' | sort -u | tr '\n' ',' | sed 's/,$//')"

if (( handle_matches >= 1 )); then
  phase_pass "phase6-ingestion-leg" "DocumentIndexingWorker#handle found (correlation_id=$DOC_ID) in trace(s): ${INGESTION_TRACE_IDS:-none}; embed spans in window: $ingest_embed_matches (secondary leg)"
else
  phase_skip "phase6-ingestion-leg" "DocumentIndexingWorker#handle not found within ${INGESTION_SCAN_BUDGET}s (tag search since $ingest_start) - secondary leg: the upload endpoint takes no client traceparent, discovery is a tag search keyed on correlation_id=$DOC_ID; SKIP never fails the run"
fi

# ---- Phase 7: deterministic failure probe ----------------------------------------
phase_begin "phase7-failure-probe"

PROBE_OK=1

# The phase0 tokens can expire while the polling phases run (Keycloak access-token TTL is
# minutes; phases 4-6 poll for up to ~7 minutes in total). Re-acquire both before phase7's
# API calls so a slow gate run cannot turn the probe into a false 401.
TOKEN_ADMIN="$(python3 "$(winpath "$REPO_ROOT/scripts/get-user-token.py")" tenant-a-admin 2>"$TMPD/tok7.err")" || {
  cat "$TMPD/tok7.err" || true
  TOKEN_ADMIN=""
}
TOKEN_MEMBER="$(python3 "$(winpath "$REPO_ROOT/scripts/get-user-token.py")" tenant-a-member 2>"$TMPD/tok7.err")" || {
  cat "$TMPD/tok7.err" || true
  TOKEN_MEMBER=""
}
if [[ -z "$TOKEN_ADMIN" || -z "$TOKEN_MEMBER" ]]; then
  PROBE_OK=0
  phase_fail_soft "phase7-failure-probe" "token re-acquisition failed (phase0 tokens expired during the polling phases?)"
fi

# 7a. Setup: a workflow whose TOOL_CALL references an unregistered tool. The graph validator
# checks structure, not tool-registry membership (finding F5): the version pin accepts the
# unknown tool (201) and activation succeeds (200) - the denial happens at execution.
http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows" \
  -H 'Content-Type: application/json' \
  --data-binary "{\"name\": \"$FAIL_WF_NAME\", \"description\": \"S16-06 trace gate: deterministic tool-policy denial\"}"
if [[ "$HTTP_CODE" != "201" ]]; then
  PROBE_OK=0
  phase_fail_soft "phase7-failure-probe" "failure workflow create: expected HTTP 201, got $HTTP_CODE"
fi
if (( PROBE_OK )); then
  FAIL_WF_ID="$(jget "$RESP_BODY" 'd["id"]')"
  FAIL_GRAPH_JSON='{
  "schemaVersion": "1.0.0",
  "nodes": [
    {
      "id": "tool-1",
      "type": "TOOL_CALL",
      "config": { "tool": "definitely_not_registered_tool", "args": {} }
    },
    {
      "id": "finalize-1",
      "type": "FINALIZE",
      "config": { "summary": "unreachable" }
    }
  ],
  "edges": [ { "from": "tool-1", "to": "finalize-1" } ]
}'
  http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$FAIL_WF_ID/versions" \
    -H 'Content-Type: application/json' \
    --data-binary "$FAIL_GRAPH_JSON"
  if [[ "$HTTP_CODE" != "201" ]]; then
    PROBE_OK=0
    phase_fail_soft "phase7-failure-probe" "failure version pin: expected HTTP 201, got $HTTP_CODE (the validator now rejects unknown tool names?)"
  fi
fi
if (( PROBE_OK )); then
  FAIL_VERSION_ID="$(jget "$RESP_BODY" 'd["id"]')"
  http POST "$TOKEN_ADMIN" "$APP_BASE_URL/api/v1/workflows/$FAIL_WF_ID/versions/$FAIL_VERSION_ID/activate"
  if [[ "$HTTP_CODE" != "200" ]]; then
    PROBE_OK=0
    phase_fail_soft "phase7-failure-probe" "failure version activate: expected HTTP 200, got $HTTP_CODE"
  fi
fi

# 7b. Run with a fresh client traceparent; expect FAILED (permanent policy denial, no retry).
if (( PROBE_OK )); then
  FAIL_TRACE_ID="$(gen_trace_id)"
  FAIL_SPAN_ID="$(gen_span_id)"
  FAIL_TRACEPARENT="00-${FAIL_TRACE_ID}-${FAIL_SPAN_ID}-01"
  FAIL_RUN_IDEMPOTENCY_KEY="$(new_uuid)"
  info "failure-probe traceparent=$FAIL_TRACEPARENT"
  FAIL_RUN_CREATED_EPOCH=$(date +%s)
  http POST "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs" \
    -H 'Content-Type: application/json' \
    -H "Idempotency-Key: $FAIL_RUN_IDEMPOTENCY_KEY" \
    -H "traceparent: $FAIL_TRACEPARENT" \
    --data-binary "{\"workflowId\": \"$FAIL_WF_ID\"}"
  if [[ "$HTTP_CODE" != "202" ]]; then
    PROBE_OK=0
    phase_fail_soft "phase7-failure-probe" "failure run create: expected HTTP 202, got $HTTP_CODE"
  fi
fi
if (( PROBE_OK )); then
  FAIL_RUN_ID="$(jget "$RESP_BODY" 'd["id"]')"
  fail_run_deadline=$(( SECONDS + RUN_POLL_BUDGET ))
  FAIL_RUN_STATUS=""
  while (( SECONDS < fail_run_deadline )); do
    http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$FAIL_RUN_ID"
    FAIL_RUN_STATUS="$(jget "$RESP_BODY" 'd["status"]')"
    case "$FAIL_RUN_STATUS" in
      SUCCEEDED|FAILED|CANCELLED) break ;;
    esac
    sleep "$POLL_INTERVAL"
  done
  if [[ "$FAIL_RUN_STATUS" != "FAILED" ]]; then
    PROBE_OK=0
    phase_fail_soft "phase7-failure-probe" "failure run $FAIL_RUN_ID did not reach FAILED within ${RUN_POLL_BUDGET}s (last status: ${FAIL_RUN_STATUS:-TIMEOUT})"
  fi
fi

# 7c. API-state assertions (the investigation story without any println: state + events shape).
if (( PROBE_OK )); then
  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$FAIL_RUN_ID/steps"
  if [[ "$HTTP_CODE" != "200" ]]; then
    PROBE_OK=0
    phase_fail_soft "phase7-failure-probe" "steps read: expected HTTP 200, got $HTTP_CODE"
  fi
fi
STEPS_FILE="$TMPD/fail-steps.json"
if (( PROBE_OK )); then
  cp "$RESP_BODY" "$STEPS_FILE"
  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$FAIL_RUN_ID/attempts"
  if [[ "$HTTP_CODE" != "200" ]]; then
    PROBE_OK=0
    phase_fail_soft "phase7-failure-probe" "attempts read: expected HTTP 200, got $HTTP_CODE"
  fi
fi
ATTEMPTS_FILE="$TMPD/fail-attempts.json"
if (( PROBE_OK )); then
  cp "$RESP_BODY" "$ATTEMPTS_FILE"
  # The CHECK lines land in CHECKS_FILE and are aggregated by the 7g verdict; the python
  # exit code only means "some CHECK failed", so it must not abort the script (set -e).
  python3 - "$(winpath "$STEPS_FILE")" "$(winpath "$ATTEMPTS_FILE")" "$FAIL_RUN_STATUS" <<'PY' >>"$CHECKS_FILE" || true
import json, sys
steps_path, attempts_path, run_status = sys.argv[1], sys.argv[2], sys.argv[3]
failures = 0

def report(check, ok, detail):
    global failures
    if not ok:
        failures += 1
    print("CHECK {} {} {}".format(check, "PASS" if ok else "FAIL", detail))

report("run-status", run_status == "FAILED",
       "run terminal status = {} (expected FAILED - permanent tool_policy_denial, never retried)".format(run_status))
try:
    steps = json.load(open(steps_path, encoding="utf-8"))
except Exception:
    steps = {}
by_key = {item.get("stepKey"): item for item in (steps.get("items") or [])}
tool = by_key.get("tool-1") or {}
finalize = by_key.get("finalize-1") or {}
summary = str(tool.get("errorSummary") or "").casefold()
report("step-tool-denial",
       tool.get("status") == "FAILED"
       and tool.get("errorCode") == "tool_policy_denial"
       and "unknown_tool" in summary,
       "tool-1 status={} errorCode={} errorSummary-mentions-unknown_tool={}".format(
           tool.get("status"), tool.get("errorCode"), "unknown_tool" in summary))
report("step-finalize-skipped", finalize.get("status") == "SKIPPED",
       "finalize-1 status={} (expected SKIPPED - unreachable after the denial)".format(finalize.get("status")))
try:
    attempts = json.load(open(attempts_path, encoding="utf-8"))
except Exception:
    attempts = []
records = attempts if isinstance(attempts, list) else (attempts.get("items") or [])
failed_attempts = [a for a in records if str(a.get("outcome")) == "FAILED"]
report("attempts-failed", len(failed_attempts) >= 1,
       "{} of {} attempt record(s) with outcome FAILED".format(len(failed_attempts), len(records)))
sys.exit(1 if failures else 0)
PY
fi

# 7d. Result endpoint: 409 RFC 9457 before SUCCEEDED (the clean-error shape, no trace leakage).
if (( PROBE_OK )); then
  http GET "$TOKEN_MEMBER" "$APP_BASE_URL/api/v1/runs/$FAIL_RUN_ID/result"
  if [[ "$HTTP_CODE" == "409" ]]; then
    add_check "CHECK result-409 PASS HTTP 409 (the result is available only once the run has SUCCEEDED)"
  else
    add_check "CHECK result-409 FAIL expected HTTP 409, got $HTTP_CODE"
    phase_fail_soft "phase7-failure-probe" "result endpoint: expected HTTP 409, got $HTTP_CODE"
  fi
fi

# 7e. The failure run's run-create trace, found BY TRACE ID (same leg shape as the happy run).
FAIL_TRACE_FILE="$TMPD/trace-fail.json"
fail_trace_found=0
if (( PROBE_OK )); then
  fail_trace_deadline=$(( SECONDS + TRACE_POLL_BUDGET ))
  while (( SECONDS < fail_trace_deadline )); do
    TEMPO_CODE="$(curl -sS -o "$(winpath "$FAIL_TRACE_FILE")" -w '%{http_code}' --max-time 30 "$TEMPO_BASE_URL/api/traces/$FAIL_TRACE_ID" 2>/dev/null)" || TEMPO_CODE=000
    if [[ "$TEMPO_CODE" == "200" ]] && has_spans "$FAIL_TRACE_FILE"; then
      fail_trace_found=1
      break
    fi
    sleep "$TRACE_POLL_INTERVAL"
  done
  if (( fail_trace_found == 0 )); then
    add_check "CHECK fail-trace-found FAIL failure trace $FAIL_TRACE_ID not found in Tempo within ${TRACE_POLL_BUDGET}s (last HTTP $TEMPO_CODE)"
    phase_fail_soft "phase7-failure-probe" "failure trace $FAIL_TRACE_ID not found in Tempo within ${TRACE_POLL_BUDGET}s (last HTTP $TEMPO_CODE)"
  else
    info "failure trace $FAIL_TRACE_ID found in Tempo; polling its run-create leg shape:"
    if poll_run_create_shape "$FAIL_TRACE_ID" "$FAIL_TRACE_FILE" "$FAIL_SPAN_ID" "$FAIL_RUN_ID" "$SPAN_HTTP_RUN"; then
      add_check "CHECK fail-run-create-trace PASS trace $FAIL_TRACE_ID has the run-create leg shape"
    else
      add_check "CHECK fail-run-create-trace FAIL run-create leg shape mismatch in trace $FAIL_TRACE_ID"
      phase_fail_soft "phase7-failure-probe" "failure run-create leg shape mismatch - see the CHECK lines above"
    fi
  fi
fi

# 7f. Informational: the failure run's worker-leg spans INSIDE its own run-create trace
# (S16-21 single-trace model - the same in-trace check as phase 5). No assertion: the denial
# path's span wiring is reported as evidence, soft and bounded (the failure run reached FAILED
# before 7e, so the worker leg already ran; only OTLP export lag can delay the spans).
# toolExecute=0 is EXPECTED here: the policy denial fires before the bounded tool call, so the
# denied step produces the step span but no tool span. Never fails the run.
if (( PROBE_OK )); then
  FAIL_WORKER_TRACE_FILE="$TMPD/trace-fail-worker-leg.json"
  fail_worker_out=""
  fail_step_matches=0
  fail_tool_matches=0
  for fail_attempt in 1 2 3; do
    code="$(curl -sS -o "$(winpath "$FAIL_WORKER_TRACE_FILE")" -w '%{http_code}' --max-time 30 "$TEMPO_BASE_URL/api/traces/$FAIL_TRACE_ID" 2>/dev/null)" || code=000
    if [[ "$code" == "200" ]]; then
      fail_worker_out="$(python3 "$(winpath "$TRACECHECK")" worker-leg "$(winpath "$FAIL_WORKER_TRACE_FILE")" "$FAIL_TRACE_ID" "$FAIL_RUN_ID" "$SPAN_STEP" "$SPAN_TOOL_EXEC" "$SPAN_EMBED" 2>/dev/null || true)"
      fail_step_matches="$(printf '%s\n' "$fail_worker_out" | awk -F'|' '$1=="SUMMARY" {print $2+0; exit}')"
      fail_tool_matches="$(printf '%s\n' "$fail_worker_out" | awk -F'|' '$1=="SUMMARY" {print $3+0; exit}')"
      fail_step_matches="${fail_step_matches:-0}"
      fail_tool_matches="${fail_tool_matches:-0}"
    fi
    if (( fail_step_matches >= 1 || fail_attempt == 3 )); then
      break
    fi
    sleep 5
  done
  info "failure-run worker leg inside trace $FAIL_TRACE_ID (informational, no assertion): executeStep=$fail_step_matches toolExecute=$fail_tool_matches with correlation_id=$FAIL_RUN_ID (toolExecute=0 expected - the policy denial fires before the bounded tool call)"
fi

# 7g. Phase verdict - aggregate every CHECK line into ONE table row. A failure row already
# logged by a setup guard above is not logged twice.
check_total="$(grep -c '^CHECK ' "$CHECKS_FILE" || true)"
# Exact FAIL token only: a PASS detail legitimately contains the word FAILED (the expected
# terminal status), and the loose '^CHECK .*FAIL' pattern counted those as failures (run3).
check_failures="$(grep -cE '^CHECK [^ ]+ FAIL( |$)' "$CHECKS_FILE" || true)"
if [[ -s "$CHECKS_FILE" ]]; then
  info "failure-probe checks:"
  sed 's/^/  /' "$CHECKS_FILE"
fi
phase7_logged=0
for entry in "${PHASE_LOG[@]}"; do
  case "$entry" in
    "phase7-failure-probe|FAIL|"*) phase7_logged=1 ;;
  esac
done
if (( phase7_logged == 1 )); then
  : # a FAIL row for this phase is already in the log; the details above carry the story
elif (( PROBE_OK )) && [[ "$check_failures" == "0" ]]; then
  phase_pass "phase7-failure-probe" "denial shape asserted ($check_total checks) + failure trace $FAIL_TRACE_ID verified"
else
  phase_fail_soft "phase7-failure-probe" "failure probe failed ($check_failures of $check_total check(s) failed) - see the CHECK lines above"
fi

# ---- Phase 8: evidence + summary --------------------------------------------------
header "evidence (D4 - reproducible queries; no browser needed)"
info "recorded identifiers:"
info "  happy run:   RUN_ID=$RUN_ID workflow=$WF_ID version=$VERSION_ID kb=$KB_ID document=$DOC_ID"
info "  traceparent: $TRACEPARENT (trace=$TRACE_ID span=$SPAN_ID) idempotency-key=$IDEMPOTENCY_KEY"
info "  worker span ids inside the run-create trace: ${WORKER_SPAN_IDS:-none (name:spanId pairs)}"
info "  ingestion leg: DOC_ID=$DOC_ID traces=${INGESTION_TRACE_IDS:-none (skipped)}"
info "  failure probe: FAIL_RUN_ID=$FAIL_RUN_ID workflow=$FAIL_WF_ID version=$FAIL_VERSION_ID"
info "  fail traceparent: $FAIL_TRACEPARENT (trace=$FAIL_TRACE_ID span=$FAIL_SPAN_ID)"
printf '  queries:\n'
printf '    curl -sS "%s/api/traces/%s"   # the run-create trace: API + outbox + worker spans under ONE trace id (S16-21)\n' "$TEMPO_BASE_URL" "$TRACE_ID"
printf '    curl -sS "%s/api/traces/%s"   # the failure run-create trace (+ its informational in-trace worker-leg evidence)\n' "$TEMPO_BASE_URL" "$FAIL_TRACE_ID"
printf '    curl -sS "%s/api/search?tags=correlation_id=%s&start=%s&end=%s&limit=100"   # ingestion-leg tag search\n' \
  "$TEMPO_BASE_URL" "$DOC_ID" "$ingest_start" "$ingest_end"
printf '    curl -sS -H "Authorization: Bearer <member-token>" "%s/api/v1/runs/%s"\n' "$APP_BASE_URL" "$RUN_ID"
printf '    curl -sS -H "Authorization: Bearer <member-token>" "%s/api/v1/runs/%s/steps"\n' "$APP_BASE_URL" "$RUN_ID"
printf '    curl -sS -H "Authorization: Bearer <member-token>" "%s/api/v1/runs/%s/steps"\n' "$APP_BASE_URL" "$FAIL_RUN_ID"
printf '    curl -sS -H "Authorization: Bearer <member-token>" "%s/api/v1/runs/%s/attempts"\n' "$APP_BASE_URL" "$FAIL_RUN_ID"
printf '    curl -sS -H "Authorization: Bearer <member-token>" "%s/api/v1/runs/%s/result"\n' "$APP_BASE_URL" "$FAIL_RUN_ID"

header "summary"
printf '%-30s %-6s %s\n' "PHASE" "RESULT" "DETAIL / SECONDS"
exit_code=0
for entry in "${PHASE_LOG[@]}"; do
  IFS='|' read -r name result seconds detail <<<"$entry"
  case "$result" in
    PASS) result_color="$C_GREEN" ;;
    FAIL) result_color="$C_RED" ;;
    *) result_color="$C_YELLOW" ;;
  esac
  printf '%-30s %s%-6s%s %s (%ss)\n' "$name" "$result_color" "$result" "$C_OFF" "$detail" "$seconds"
  if [[ "$result" == "FAIL" ]]; then
    exit_code=1
  fi
done
printf '\n'
if (( exit_code == 0 )); then
  printf '%sE2E TRACE: PASS%s (run suffix %s)\n' "$C_GREEN" "$C_OFF" "$SUFFIX"
else
  printf '%sE2E TRACE: FAIL%s (run suffix %s)\n' "$C_RED" "$C_OFF" "$SUFFIX"
fi
exit "$exit_code"