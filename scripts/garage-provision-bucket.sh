#!/usr/bin/env bash
#
# Garage bucket provisioning (S10-02A).
#
# Idempotently ensures the private Garage bucket AgentFlow stores objects in,
# and verifies the result. This is the admin/provisioning path: it runs the
# Garage CLI inside the garage container (`docker exec ... /garage`), which is
# the sanctioned admin path per ADR-024 rule 5 — the RPC secret lives in the
# container and never touches the app, its runtime credential or Git. The app's
# runtime credential is NEVER used here.
#
# The bucket is private by construction: Garage grants access at the key level,
# so every object is reachable only through the S3 API with a credentials-holding
# key — the bucket script adds no public-access toggle and refuses to continue
# if the bucket is configured with website (public) access. No public URL is ever
# minted. Re-running the script is always safe: an existing, correctly-configured
# bucket is left untouched (no duplicate operations, no destructive changes).
#
# Usage:
#   bash scripts/garage-provision-bucket.sh [--container NAME] [--bucket NAME]
#
# Defaults (match the local compose stack):
#   --container agentflow-garage
#   --bucket    agentflow
#
# Exit codes:
#   0  bucket exists (or was created) and is verified private
#   1  provisioning/verification failed — the message and the recovery note below are printed
set -uo pipefail

CONTAINER="agentflow-garage"
BUCKET="agentflow"

usage() {
  sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --container) CONTAINER="${2:?--container needs a value}"; shift 2 ;;
    --container=*) CONTAINER="${1#*=}"; shift ;;
    --bucket) BUCKET="${2:?--bucket needs a value}"; shift 2 ;;
    --bucket=*) BUCKET="${1#*=}"; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

info() { printf '==> %s\n' "$*"; }
fail() { printf 'error: %s\n' "$*" >&2; }

# 1) Docker is reachable.
if ! command -v docker >/dev/null 2>&1; then
  fail "docker is not installed or not on PATH"
  exit 1
fi
if ! docker info >/dev/null 2>&1; then
  fail "the docker daemon is not reachable (is Docker Desktop running?)"
  exit 1
fi

# 2) The garage container exists and is running.
if ! docker inspect "$CONTAINER" >/dev/null 2>&1; then
  fail "container '$CONTAINER' does not exist"
  echo "       hint: bring the stack up first — docker compose --file infra/compose/docker-compose.yml --profile core up -d" >&2
  exit 1
fi
STATUS="$(docker inspect --format '{{.State.Status}}' "$CONTAINER" 2>/dev/null)"
if [[ "$STATUS" != "running" ]]; then
  fail "container '$CONTAINER' is '$STATUS', not running"
  echo "       hint: start it — docker compose --file infra/compose/docker-compose.yml --profile core up -d" >&2
  exit 1
fi

# 3) Is the bucket already present? A NoSuchBucket error means it is not. We
# deliberately do not rely on the exit code of `bucket create` alone: the
# info-first check makes the script idempotent and lets the verify step decide
# what to do with an existing bucket.
BUCKET_INFO=""
if BUCKET_INFO="$(docker exec "$CONTAINER" /garage bucket info "$BUCKET" 2>/dev/null)"; then
  :
else
  BUCKET_INFO=""
fi

created=0
if [[ -z "$BUCKET_INFO" ]]; then
  info "bucket '$BUCKET' not found — creating it (admin path, container-local RPC)"
  if ! BUCKET_INFO="$(docker exec "$CONTAINER" /garage bucket create "$BUCKET" 2>/dev/null)"; then
    fail "could not create bucket '$BUCKET'"
    echo "       recovery: check that the garage cluster is healthy (docker inspect --format '{{.State.Health.Status}}' $CONTAINER)," >&2
    echo "                 then re-run this script — it is idempotent, a partially created bucket is left alone." >&2
    exit 1
  fi
  created=1
fi

# 4) Verify: the bucket exists and is private (website access disabled). Garage
# grants access at the key level only, so every object stays reachable through
# the S3 API with a credentials-holding key — anonymous or public addressing is
# not possible; the website toggle is the one public knob, so it must be off.
if [[ -z "$BUCKET_INFO" ]]; then
  fail "bucket '$BUCKET' was not created and could not be inspected after creation"
  echo "       recovery: re-run this script; if it keeps failing, inspect the garage cluster with" >&2
  echo "                 'docker exec $CONTAINER /garage bucket list' and re-check the bucket by hand." >&2
  exit 1
fi

website_line="$(printf '%s\n' "$BUCKET_INFO" | grep -E '^Website access:' | head -1)"
if [[ -z "$website_line" ]]; then
  fail "could not read the 'Website access' line from 'garage bucket info' output"
  printf '%s\n' "$BUCKET_INFO" >&2
  echo "       recovery: the output format of the Garage CLI differs from what this script expects;" >&2
  echo "                 inspect 'docker exec $CONTAINER /garage bucket info $BUCKET' by hand and verify website access is off." >&2
  exit 1
fi
if [[ "$website_line" == *true* ]]; then
  fail "bucket '$BUCKET' has website (public) access enabled — refusing to continue (ADR-024 rule 4: no public buckets)"
  echo "       recovery: an operator must run 'docker exec $CONTAINER /garage bucket info $BUCKET', see that website access" >&2
  echo "                 is on, and disable it (Garage: bucket website access is an opt-in toggle — do not enable it)," >&2
  echo "                 then re-run this script." >&2
  exit 1
fi
if [[ "$website_line" != *false* ]]; then
  fail "could not determine website access ('$website_line') — refusing to continue, failing closed"
  exit 1
fi

# 5) Report.
if [[ "$created" == "1" ]]; then
  info "bucket '$BUCKET' created and verified (private: website access off)"
else
  info "bucket '$BUCKET' already present and verified (private: website access off) — no changes made"
fi
cat <<'NOTE'

Notes (S10-02A):
  - This script is the admin/provisioning path. The app's runtime credential
    (AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY / ..._SECRET_KEY) is never used here.
  - The app reads/writes objects only through the S3 API with that runtime
    credential — objects are never served through a public URL, and the
    bucket grants access at the key level (no anonymous / web-hosted reads).
  - Re-running this script is always safe: an existing, correctly configured
    bucket is left untouched.
NOTE
