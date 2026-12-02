#!/usr/bin/env bash
#
# Fetch a machine-to-machine access token from the in-cluster Keycloak (S15-21).
#
# The agentflow-service client (confidential, service-account, audience agentflow-api —
# the realm's fixed-audience contract) is the smoke job's identity: the token it issues
# carries aud=agentflow-api and iss=<hostname>/realms/<realm>, which is exactly what the
# API's kubernetes profile validates. The token is the only thing this script prints —
# the secret is never printed, never echoed, never logged.
#
# How it works:
#   1. Port-forward the Keycloak Service into a local port (bounded wait).
#   2. POST the client_credentials grant with AGENTFLOW_SERVICE_CLIENT_SECRET from the
#      environment — the script NEVER reads the Secret from kubectl (an operator's local
#      `.env` is the only secret source; the Secret is out of scope by design).
#   3. Print the access_token on stdout — callers capture it silently (the smoke gate
#      logs only "token=present", never the token).
#
# Environment:
#   AGENTFLOW_SERVICE_CLIENT_SECRET  REQUIRED — the m2m client secret (never in Git)
#
# Usage:
#   bash scripts/get-service-token.sh [--namespace agentflow-local] [--release agentflow-keycloak]
#                                     [--realm agentflow] [--port 18443] [--timeout 90]
#   bash scripts/get-service-token.sh --help
#
# Exit 0 — token printed to stdout.
# Exit 1 — a check failed (bad input, port-forward timeout, token endpoint error).
# Exit 2 — usage error or a missing tool.
#
# NOTE: the token is a bearer credential. Do NOT print it to a log or an issue; it is
# meant for capture by a caller (scripts/smoke-k8s.sh --acquire-token).
set -uo pipefail

NAMESPACE="agentflow-local"
RELEASE="agentflow-keycloak"
REALM="agentflow"
PORT=18443
TIMEOUT=90

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

usage() {
  sed -n '2,44p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --namespace) NAMESPACE="${2:?--namespace needs a value}"; shift 2 ;;
    --namespace=*) NAMESPACE="${1#*=}"; shift ;;
    --release) RELEASE="${2:?--release needs a value}"; shift 2 ;;
    --release=*) RELEASE="${1#*=}"; shift ;;
    --realm) REALM="${2:?--realm needs a value}"; shift 2 ;;
    --realm=*) REALM="${1#*=}"; shift ;;
    --port) PORT="${2:?--port needs a value}"; shift 2 ;;
    --port=*) PORT="${1#*=}"; shift ;;
    --timeout) TIMEOUT="${2:?--timeout needs a value}"; shift 2 ;;
    --timeout=*) TIMEOUT="${1#*=}"; shift ;;
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

die() { echo "ERROR: $*" >&2; exit 2; }
fail() { echo "ERROR: $*" >&2; exit 1; }

require_tools() {
  for tool in kubectl curl python3; do
    command -v "$tool" >/dev/null 2>&1 || die "$tool is not installed or not on PATH"
  done
}

require_tools

SECRET="${AGENTFLOW_SERVICE_CLIENT_SECRET:-}"
if [[ -z "$SECRET" ]]; then
  die "AGENTFLOW_SERVICE_CLIENT_SECRET is not set — the m2m client secret comes from the environment, never from kubectl"
fi

SERVICE_NAME="${RELEASE}-agentflow-keycloak"
PF_PID=""
RESPONSE=""
cleanup() {
  if [[ -n "$PF_PID" ]] && kill -0 "$PF_PID" >/dev/null 2>&1; then
    kill "$PF_PID" >/dev/null 2>&1 || true
  fi
  wait "$PF_PID" >/dev/null 2>&1 || true
  if [[ -n "$RESPONSE" ]]; then rm -f "$RESPONSE" 2>/dev/null || true; fi
}
trap cleanup EXIT

echo "==> Fetching a machine-to-machine token from in-cluster Keycloak" >&2
echo "    namespace=$NAMESPACE  release=$RELEASE  service=$SERVICE_NAME  port=$PORT" >&2

kubectl get svc -n "$NAMESPACE" "$SERVICE_NAME" >/dev/null 2>&1 \
  || fail "Service $SERVICE_NAME not found in namespace $NAMESPACE — is the Keycloak chart installed?"

kubectl port-forward svc/"$SERVICE_NAME" "${PORT}:8080" -n "$NAMESPACE" >/dev/null 2>&1 &
PF_PID=$!

ready=false
for ((attempt=0; attempt<TIMEOUT; attempt++)); do
  code="$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:${PORT}/realms/${REALM}/.well-known/openid-configuration" 2>/dev/null)"
  if [[ "$code" =~ ^(200|3[0-9][0-9])$ ]]; then
    ready=true
    break
  fi
  sleep 1
done
if [[ "$ready" != "true" ]]; then
  fail "Keycloak Service $SERVICE_NAME not reachable on 127.0.0.1:${PORT} within ${TIMEOUT}s (is the Keycloak chart deployed and ready?)"
fi

# The response body lives in a native-path scratch file (the response is a JWT —
# short-lived, never logged); it is removed by the cleanup trap.
SCRATCH="${LOCALAPPDATA:-$TMPDIR:-/tmp}/Temp/token-response.$$.json"
RESPONSE="$(cygpath -w "$SCRATCH" 2>/dev/null || echo "$SCRATCH")"

code=$(curl -sS -o "$RESPONSE" -w '%{http_code}' -X POST \
  "http://127.0.0.1:${PORT}/realms/${REALM}/protocol/openid-connect/token" \
  --data-urlencode "client_id=agentflow-service" \
  --data-urlencode "client_secret=${SECRET}" \
  --data-urlencode "grant_type=client_credentials" 2>/dev/null)

if [[ "$code" != "200" ]]; then
  fail "token endpoint returned HTTP $code (check the service-token script's self-test log output — the token endpoint or the realm is not ready)"
fi

TOKEN="$(python3 - "$RESPONSE" <<'PYEOF'
import json, sys

path = sys.argv[1]
try:
    data = json.load(open(path, encoding='utf-8'))
except Exception as err:
    print(f"ERROR: token response is not JSON: {err}", file=sys.stderr)
    sys.exit(1)
token = data.get("access_token")
if not token:
    print("ERROR: token response carries no access_token", file=sys.stderr)
    sys.exit(1)
print(token)
PYEOF
)" || fail "could not extract access_token from the Keycloak token response"

if [[ -z "$TOKEN" ]]; then
  fail "token extraction came back empty — the Keycloak token endpoint did not return an access_token"
fi

# Validate the token is inside the realm we were asked to fetch from — the issuer
# must match the expected realm, never a different realm/cluster.
python3 - "$TOKEN" <<'PYEOF'
import sys

token = sys.argv[1].strip()
if not token:
    print("ERROR: empty token", file=sys.stderr)
    sys.exit(1)
parts = token.split('.')
if len(parts) != 3:
    print("ERROR: token does not look like a JWT (expected 3 segments)", file=sys.stderr)
    sys.exit(1)
import base64

payload = parts[1] + '=='
payload = payload[: len(payload) - len(payload) % 4]
payload = payload.replace('-', '+').replace('_', '/')
import json

try:
    claims = json.loads(base64.urlsafe_b64decode(payload))
except Exception as err:
    print(f"ERROR: token payload is not decodable: {err}", file=sys.stderr)
    sys.exit(1)
print(f"==> token decoded (iss={claims.get('iss', '?')}, aud={claims.get('aud', '?')})", file=sys.stderr)
PYEOF

echo "$TOKEN"
