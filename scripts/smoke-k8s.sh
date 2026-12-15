#!/usr/bin/env bash
#
# Kubernetes release smoke gate (S15-17).
#
# Verifies that a deployed Helm release actually works before a release is allowed
# to proceed — the CI/release gate behind "the smoke test blocks the progression of a
# broken release":
#
#   1.  the release exists and is deployed (helm status);
#   2.  every role Deployment is Ready (api / workflow-worker / ingestion-worker);
#   3.  the API serves the process-level probes (readiness and liveness -> 200);
#   4.  the API answers through the secured chain (401 unauthenticated);
#   5.  every worker pod is up and past the application startup marker;
#   6.  a migration Job (when the release carries one) completed;
#   7.  DB access — only when the release carries a database AND a bearer token is
#       provided: the API's persistence path answers 200 through an authenticated call;
#   8.  a simple deterministic workflow — only when the release carries a database
#       AND a bearer token AND a pinned workflow id is provided: the run is created
#       (202), driven to a terminal state within a bounded budget and ends SUCCEEDED.
#
# Checks 7 and 8 are the evidence for the release-quality contract; they are
# honestly SKIPPED (never faked) when the environment carries no token/database — the
# local demo cluster (no broker by design — the database IS wired since S15-31) reports
# the honest SKIP for the token-dependent checks. On ANY
# failure the script collects the failing workload's pod logs, pod state and namespace
# events, prints them, and exits 1.
#
# Usage:
#   bash scripts/smoke-k8s.sh                                  # release=agentflow, namespace=agentflow-local
#   bash scripts/smoke-k8s.sh --namespace prod --release agentflow
#   bash scripts/smoke-k8s.sh --token $AGENTFLOW_SMOKE_TOKEN --workflow $AGENTFLOW_SMOKE_WORKFLOW_ID
#   bash scripts/smoke-k8s.sh --acquire-token --workflow $AGENTFLOW_SMOKE_WORKFLOW_ID
#     (fetches the m2m token from the in-cluster Keycloak first — needs
#      AGENTFLOW_SERVICE_CLIENT_SECRET in the environment)
#   bash scripts/smoke-k8s.sh --help
#
# Environment:
#   AGENTFLOW_SMOKE_TOKEN      bearer token for the secured checks (check 7 and 8); never printed
#   AGENTFLOW_SMOKE_WORKFLOW_ID  workflow id for the deterministic-run check (check 8)
#   AGENTFLOW_SERVICE_CLIENT_SECRET  m2m client secret for --acquire-token (never in Git)
#
# Exit 0 — all checks passed (skipped checks are reported, never faked).
# Exit 1 — any check failed; diagnostics (logs/events) were printed.
# Exit 2 — usage error or a missing tool / unreadable cluster.
#
# NOTE: this host's curl can exit 23 even on a healthy 200, so the status is read
# from -w and the exit code is never consulted, same as smoke-probes.sh.
set -uo pipefail

RELEASE="agentflow"
NAMESPACE="agentflow-local"
TIMEOUT=300
PF_PORT=18080
TOKEN="${AGENTFLOW_SMOKE_TOKEN:-}"
WORKFLOW_ID="${AGENTFLOW_SMOKE_WORKFLOW_ID:-}"
ACQUIRE_TOKEN=false
MAX_RUN_BUDGET=120

PASS=0
FAIL=0
SKIP=0
FAILED_STEPS=()
PORT_FORWARD_PID=""
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

usage() {
  sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --release) RELEASE="${2:?--release needs a value}"; shift 2 ;;
    --release=*) RELEASE="${1#*=}"; shift ;;
    --namespace) NAMESPACE="${2:?--namespace needs a value}"; shift 2 ;;
    --namespace=*) NAMESPACE="${1#*=}"; shift ;;
    --timeout) TIMEOUT="${2:?--timeout needs a value}"; shift 2 ;;
    --timeout=*) TIMEOUT="${1#*=}"; shift ;;
    --port) PF_PORT="${2:?--port needs a value}"; shift 2 ;;
    --port=*) PF_PORT="${1#*=}"; shift ;;
    --token) TOKEN="${2:?--token needs a value}"; shift 2 ;;
    --token=*) TOKEN="${1#*=}"; shift ;;
    --workflow) WORKFLOW_ID="${2:?--workflow needs a value}"; shift 2 ;;
    --workflow=*) WORKFLOW_ID="${1#*=}"; shift ;;
    --acquire-token) ACQUIRE_TOKEN=true; shift ;;
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

log()  { printf '  %s\n' "$*"; }
pass() { PASS=$((PASS+1)); printf '  [PASS] %s\n' "$*"; }
skip() { SKIP=$((SKIP+1)); printf '  [SKIP] %s\n' "$*"; }
fail() {
  FAIL=$((FAIL+1)); FAILED_STEPS+=("$1")
  printf '  [FAIL] %s\n' "$*"
}

cleanup() {
  if [[ -n "$PORT_FORWARD_PID" ]] && kill -0 "$PORT_FORWARD_PID" >/dev/null 2>&1; then
    kill "$PORT_FORWARD_PID" >/dev/null 2>&1 || true
  fi
  wait "$PORT_FORWARD_PID" >/dev/null 2>&1 || true
}
trap cleanup EXIT

require_tools() {
  local missing=0
  for tool in kubectl helm curl; do
    if ! command -v "$tool" >/dev/null 2>&1; then
      echo "error: $tool is not installed or not on PATH" >&2
      missing=1
    fi
  done
  [[ "$missing" -eq 0 ]] || exit 2
  if ! kubectl get namespace "$NAMESPACE" >/dev/null 2>&1; then
    echo "error: namespace $NAMESPACE is not reachable (kubectl cannot read it)" >&2
    exit 2
  fi
}

# native_path: convert an MSYS-style path to a native Windows path for NATIVE
# binaries (curl/kubectl). Without it, a bare /tmp/... argument resolves
# against the CURRENT drive (D:\tmp\...), so curl -o writes where bash never
# reads. Same convention as clean-room-k8s.sh's ensure_secret and the
# bootstrap-roles.sh / check-*.sh TMP_DIR cygpath -w pattern. On non-MSYS hosts
# cygpath is absent and the path is already native — returned unchanged.
native_path() {
  if command -v cygpath >/dev/null 2>&1; then
    cygpath -w "$1" 2>/dev/null || printf '%s' "$1"
  else
    printf '%s' "$1"
  fi
}

# The HTTP status of the API endpoint, read from the body-free curl -w flag.
# NOTE: never consult the exit code — this host's curl exits 23 on healthy 200s.
api_status() {
  local path="$1" max="${2:-10}"
  if [[ -n "$TOKEN" ]]; then
    curl -s -o /dev/null -w '%{http_code}' --max-time "$max" \
      -H "Authorization: Bearer $TOKEN" \
      "http://127.0.0.1:${PF_PORT}${path}" 2>/dev/null
  else
    curl -s -o /dev/null -w '%{http_code}' --max-time "$max" \
      "http://127.0.0.1:${PF_PORT}${path}" 2>/dev/null
  fi
}

# The port-forward must be up before any curl is issued. Bounded wait.
wait_for_api() {
  local deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    local code
    code=$(api_status "/actuator/health/readiness" 5)
    if [[ "$code" != "000" && -n "$code" ]]; then
      return 0
    fi
    sleep 1
  done
  return 1
}

start_port_forward() {
  local svc
  svc=$(kubectl get svc -n "$NAMESPACE" -l app.kubernetes.io/role=api -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  [[ -n "$svc" ]] || return 1
  local port
  port=$(kubectl get svc -n "$NAMESPACE" "$svc" -o jsonpath='{.spec.ports[0].port}' 2>/dev/null)
  [[ -n "$port" ]] || port=8080
  kubectl port-forward -n "$NAMESPACE" "svc/$svc" "${PF_PORT}:${port}" \
      >/dev/null 2>&1 &
  PORT_FORWARD_PID=$!
  wait_for_api
}

# Diagnostics for a failing workload — pod logs, pod state, namespace events.
collect_diagnostics() {
  local role="$1"
  echo
  echo "==> Diagnostics for role '$role' (release $RELEASE, namespace $NAMESPACE)"
  kubectl get pods -n "$NAMESPACE" -l "app.kubernetes.io/role=$role" 2>&1 | sed 's/^/  /'
  local pod
  pod=$(kubectl get pods -n "$NAMESPACE" -l "app.kubernetes.io/role=$role" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  if [[ -n "$pod" ]]; then
    echo
    echo "  --- pod logs (tail 40):"
    kubectl logs -n "$NAMESPACE" "$pod" --tail=40 --previous 2>&1 | sed 's/^/  /'
    echo "  --- current pod logs (tail 40):"
    kubectl logs -n "$NAMESPACE" "$pod" --tail=40 2>&1 | sed 's/^/  /'
    echo "  --- pod describe (tail 25):"
    kubectl describe pod -n "$NAMESPACE" "$pod" 2>&1 | tail -25 | sed 's/^/  /'
  fi
  echo
  echo "  --- recent events (tail 25):"
  kubectl get events -n "$NAMESPACE" --sort-by=.lastTimestamp 2>&1 | tail -25 | sed 's/^/  /'
}

# ------------------------------------------------------------------------------

main() {
  if [[ "$ACQUIRE_TOKEN" == "true" && -z "$TOKEN" ]]; then
    TOKEN="$(bash "$SCRIPT_DIR/get-service-token.sh" --namespace "$NAMESPACE" 2>/tmp/smoke-keycloak-token.log)"       || { echo "ERROR: failed to fetch the machine-to-machine token (see stderr):" >&2
           tail -n 5 /tmp/smoke-keycloak-token.log >&2
           exit 2; }
    rm -f /tmp/smoke-keycloak-token.log
  fi

  echo "==> AgentFlow Kubernetes release smoke gate (S15-17)"
  echo "    release=$RELEASE  namespace=$NAMESPACE  timeout=${TIMEOUT}s  token=$(if [[ -n "$TOKEN" ]]; then echo present; else echo absent; fi)"
  [[ -n "$WORKFLOW_ID" ]] && echo "    workflow=$WORKFLOW_ID"
  echo

  require_tools

  # 1) the release exists and is deployed
  local status
  status=$(helm status "$RELEASE" -n "$NAMESPACE" 2>&1 | sed -n 's/^STATUS: //p')
  if [[ "$status" == "deployed" ]]; then
    pass "release deployed (helm status: deployed)"
  else
    fail "release not deployed (helm status: ${status:-unreadable})"
    collect_diagnostics api
    exit_summary
  fi

  # 2) every role Deployment is Ready
  # A deployment that is not ready within the timeout is a failed release, and
  # service/pod-level checks below are SKIPPED for it: a stale ReplicaSet may still
  # be serving (helm does not roll the revision back by itself), so their result
  # would be misleading evidence about the new revision.
  local roles=(api workflow-worker ingestion-worker)
  local role name
  for role in "${roles[@]}"; do
    local ready_state=false
    name=$(kubectl get deploy -n "$NAMESPACE" -l "app.kubernetes.io/role=$role" -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
    if [[ -z "$name" ]]; then
      fail "deployment '$role' — not found in namespace $NAMESPACE"
      declare -g "READY_${role//-/_}=false"
      continue
    fi
    if kubectl rollout status "deploy/$name" -n "$NAMESPACE" --timeout="${TIMEOUT}s" >/dev/null 2>&1; then
      local ready
      ready=$(kubectl get deploy -n "$NAMESPACE" "$name" -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
      pass "deployment '$role' ready ($name, ${ready} ready)"
      ready_state=true
    else
      fail "deployment '$role' not ready within ${TIMEOUT}s ($name)"
      collect_diagnostics "$role"
    fi
    declare -g "READY_${role//-/_}=$ready_state"
  done

  # 3) the API serves the process-level probes — only when the api Deployment is ready
  if [[ "${READY_api:-false}" == "true" ]]; then
    if start_port_forward; then
      local readiness liveness
      readiness=$(api_status "/actuator/health/readiness" 10)
      liveness=$(api_status "/actuator/health/liveness" 10)
      if [[ "$readiness" == "200" ]]; then
        pass "api readiness probe (200)"
      else
        fail "api readiness probe — expected 200, got $readiness"
      fi
      if [[ "$liveness" == "200" ]]; then
        pass "api liveness probe (200)"
      else
        fail "api liveness probe — expected 200, got $liveness"
      fi
    else
      fail "api service not reachable through port-forward (no api Service in namespace $NAMESPACE)"
    fi

    # 4) the API answers through the secured chain (401 unauthenticated)
    # This check is UNCONDITIONALLY tokenless: it proves the chain is CLOSED for an
    # unauthenticated caller. A token attached here (e.g. --acquire-token) would answer
    # as a valid, role-less principal and could never honestly report the unauthenticated
    # answer, so the token is never used in this check.
    if [[ -n "$PORT_FORWARD_PID" ]]; then
      local code
      code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 10 "http://127.0.0.1:${PF_PORT}/api/v1/workflows" 2>/dev/null)
      if [[ "$code" == "401" ]]; then
        pass "api secured (401 unauthenticated)"
      else
        fail "api secured chain — expected 401 unauthenticated, got $code"
      fi
    fi
  else
    skip "api probes and secured chain — deployment 'api' not ready (service may route to stale pods)"
  fi

  # 5) every worker pod is up and past the application startup marker —
  # only when the worker Deployment is ready (else the stale pods pass trivially)
  local worker_roles=(workflow-worker ingestion-worker)
  for role in "${worker_roles[@]}"; do
    local ready_var="READY_${role//-/_}"
    if [[ "${!ready_var:-false}" != "true" ]]; then
      skip "worker '$role' — deployment not ready (logs may come from a stale pod)"
      continue
    fi
    local phase
    phase=$(kubectl get pods -n "$NAMESPACE" -l "app.kubernetes.io/role=$role" \
             -o jsonpath='{.items[*].status.phase}' 2>/dev/null)
    if ! grep -q "Running" <<<"$phase"; then
      fail "worker '$role' — pods not running ($phase)"
      collect_diagnostics "$role"
      continue
    fi
    if kubectl logs -n "$NAMESPACE" -l "app.kubernetes.io/role=$role" --tail=100 2>/dev/null \
        | grep -q "Started AgentflowApplication"; then
      local poll_note=""
      if kubectl logs -n "$NAMESPACE" -l "app.kubernetes.io/role=$role" --tail=100 2>/dev/null \
          | grep -q "poll loop started"; then
        poll_note=" (poll loop started)"
      fi
      pass "worker '$role' started (pods running, app booted${poll_note})"
    else
      fail "worker '$role' — pods running but no application startup marker in the logs"
      collect_diagnostics "$role"
    fi
  done

  # 6) the migration Job (when the release carries one) completed
  local job
  job=$(kubectl get job -n "$NAMESPACE" -l app.kubernetes.io/role=migrations -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)
  if [[ -z "$job" ]]; then
    skip "migration Job — not present in namespace $NAMESPACE (the release carries no database)"
  elif kubectl wait --for=condition=complete -n "$NAMESPACE" "job/$job" --timeout="${TIMEOUT}s" >/dev/null 2>&1; then
    pass "migration Job completed ($job)"
  else
    fail "migration Job not complete within ${TIMEOUT}s ($job)"
    kubectl describe job -n "$NAMESPACE" "$job" 2>&1 | tail -30 | sed 's/^/  /'
  fi

  # 7) DB access — only when the release carries a database AND a bearer token
  # and the api Deployment is ready. The release carries a database when it
  # renders the migration Job (check 6): the Job is the release-time migration
  # step, and a release with no Job renders no Flyway run — the local overlay
  # disables it. Without that evidence the persistence path cannot be exercised
  # honestly, so the check is SKIPPED (never faked) rather than faked FAIL.
  if [[ -z "$job" ]]; then
    skip "DB access — release carries no database (no migration Job — the release is not wired to one)"
  elif [[ "${READY_api:-false}" == "true" ]] && [[ -n "$TOKEN" ]] && [[ -n "$PORT_FORWARD_PID" ]]; then
    local code
    code=$(api_status "/api/v1/workflows" 30)
    if [[ "$code" == "200" ]]; then
      pass "DB access (authenticated GET /api/v1/workflows -> 200)"
    else
      fail "DB access — authenticated GET /api/v1/workflows returned $code (expected 200)"
      kubectl get pods -n "$NAMESPACE" -l app.kubernetes.io/role=api 2>&1 | sed 's/^/  /'
      collect_diagnostics api
    fi
  elif [[ -z "$TOKEN" ]]; then
    skip "DB access — no bearer token (set AGENTFLOW_SMOKE_TOKEN)"
  else
    skip "DB access — deployment 'api' not ready or port-forward unavailable"
  fi

  # 8) a simple deterministic workflow — only with token + pinned workflow
  # and api / workflow-worker ready, and only on a release that carries a database
  # (no migration Job -> no database -> skip honestly)
  if [[ -z "$job" ]]; then
    skip "deterministic workflow — release carries no database (no migration Job — the release is not wired to one)"
  elif [[ "${READY_api:-false}" == "true" ]] && [[ "${READY_workflow_worker:-false}" == "true" ]] && [[ -n "$TOKEN" ]] && [[ -n "$WORKFLOW_ID" ]] && [[ -n "$PORT_FORWARD_PID" ]]; then
    run_deterministic_workflow
  else
    skip "deterministic workflow — no bearer token / workflow id / not ready (set AGENTFLOW_SMOKE_TOKEN and AGENTFLOW_SMOKE_WORKFLOW_ID)"
  fi

  exit_summary
}

run_deterministic_workflow() {
  local key
  # The API contract (WorkflowRunController + CreateRunRequest): the
  # Idempotency-Key header must be a UUID (resolveKey does UUID.fromString) and
  # the body's idempotencyKey field is a UUID — a free-form string in either
  # place fails the whole body parse with a 400 "not valid JSON". The proven
  # client shape (scripts/e2e-approval.sh): UUID header + a body carrying only
  # the workflowId (the header takes precedence over any body key).
  key="$(python3 -c 'import uuid; print(uuid.uuid4())')"
  local body
  body=$(cat <<JSON
{"workflowId": "$WORKFLOW_ID"}
JSON
)
  local tmpbody code run_id
  tmpbody=$(mktemp)
  # curl is a NATIVE Windows binary — the MSYS-style mktemp path (/tmp/...)
  # would resolve against the current drive. Convert for curl's -o only; the
  # bash-side reads (head/rm/python3 stdin) keep the MSYS path.
  code=$(curl -s -o "$(native_path "$tmpbody")" -w '%{http_code}' --max-time 30 \
    -H "Authorization: Bearer $TOKEN" \
    -H "Idempotency-Key: $key" \
    -H "Content-Type: application/json" \
    -d "$body" \
    "http://127.0.0.1:${PF_PORT}/api/v1/runs" 2>/dev/null)
  if [[ "$code" != "202" ]]; then
    head -5 "$tmpbody" 2>/dev/null | sed 's/^/  /'
    rm -f "$tmpbody"
    fail "deterministic workflow — POST /api/v1/runs returned $code (expected 202)"
    kubectl get pods -n "$NAMESPACE" -l app.kubernetes.io/role=workflow-worker 2>&1 | sed 's/^/  /'
    return
  fi
  run_id=$(python3 -c 'import json,sys; print(json.load(sys.stdin).get("id",""))' < "$tmpbody" 2>/dev/null)
  rm -f "$tmpbody"
  if [[ -z "$run_id" ]]; then
    fail "deterministic workflow — run id missing from the 202 payload"
    return
  fi
  local deadline=$((SECONDS + MAX_RUN_BUDGET))
  local status=""
  while (( SECONDS < deadline )); do
    local resp
    resp=$(curl -s --max-time 10 -H "Authorization: Bearer $TOKEN" \
      "http://127.0.0.1:${PF_PORT}/api/v1/runs/${run_id}" 2>/dev/null)
    status=$(python3 -c 'import json,sys; print(json.load(sys.stdin).get("status",""))' <<<"$resp" 2>/dev/null)
    if [[ "$status" == "SUCCEEDED" || "$status" == "FAILED" || "$status" == "CANCELLED" ]]; then
      break
    fi
    sleep 3
  done
  if [[ "$status" == "SUCCEEDED" ]]; then
    pass "deterministic workflow — run $run_id reached SUCCEEDED"
  elif [[ -z "$status" ]]; then
    fail "deterministic workflow — run $run_id did not reach a terminal state within ${MAX_RUN_BUDGET}s"
    kubectl get pods -n "$NAMESPACE" -l app.kubernetes.io/role=workflow-worker 2>&1 | sed 's/^/  /'
  else
    fail "deterministic workflow — run $run_id ended $status (expected SUCCEEDED)"
  fi
}

exit_summary() {
  echo
  echo "==> SMOKE TEST: $(if [[ "$FAIL" -eq 0 ]]; then echo PASS; else echo FAIL; fi)"
  echo "    checks: ${PASS} passed, ${SKIP} skipped, ${FAIL} failed"
  if [[ "$FAIL" -gt 0 ]]; then
    for step in "${FAILED_STEPS[@]}"; do
      echo "    failed: $step"
    done
  fi
  if [[ "$FAIL" -gt 0 ]]; then
    exit 1
  fi
  exit 0
}

main
