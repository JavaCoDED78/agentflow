#!/usr/bin/env bash
#
# Garage bucket + runtime-credential provisioning for Kubernetes (S15-23).
#
# Idempotently ensures the private Garage bucket and the runtime access key the app's
# storage role (api / workflow-worker / ingestion-worker) reads — and writes the runtime
# credentials into the runtime Secret. This is the admin/provisioning path: it shells
# into the Garage StatefulSet pod (`kubectl exec ... /garage`), which is the sanctioned
# admin path per ADR-024 rule 5 — the RPC secret lives in the pod and never touches the
# app, its runtime credential or Git. The app's runtime credential is never read by this
# script beyond the Key ID (a public identifier) and the Secret it writes.
#
# Least privilege, by construction:
#   - the bucket is private (website access off — refused otherwise);
#   - the runtime key is granted read + write on the bucket only — never --owner (bucket
#     configuration, website, quotas, deletion), never --create-bucket (the runtime key
#     cannot make buckets). A freshly created key already reads that way; the script
#     re-verifies and removes any drift instead of trusting the first grant;
#   - the app's runtime Secret (default: agentflow-garage-runtime-secret) is DISTINCT from
#     the demo bootstrap Secret (agentflow-garage-secret) — different Secret references,
#     never the same object, and the bootstrap key (admin-ish demo contract) is never
#     reused as the runtime credential;
#   - every credential value is carried only by temp files (600, deleted at exit) and the
#     kubectl stdin pipe — never on a command line, never on stdout/stderr, never in the repo.
#
# Rotation mode (--new-key <name>): creates/grants a NEW key under the given name and
# re-points the runtime Secret at it — a rotation is a documented operator procedure
# (see docs/runbooks/deployment.md), never something the app does at runtime. The old key
# is intentionally NOT deleted by this script: the operator verifies the new key serves the
# app (round-trip) and then deletes the old key by hand, so an interrupted rotation cannot
# lock the app out of the bucket.
#
# Re-running the script is always safe: an existing, correctly-configured bucket and key
# are left untouched (the Secret is never re-written — the secret is only available at
# creation time and is never re-printed). The Secret is the source of truth for what the app
# uses — when it is already provisioned, the script resolves the key it references (the
# access key ID is the public identifier) and verifies THAT key, never the --key default
# and never a re-creation of a rotated-and-deleted key. The output never carries credential
# material — only the Key ID / name and the verification summary.
#
# Usage:
#   bash scripts/garage-provision-k8s.sh [--namespace NS] [--statefulset NAME]
#                                        [--bucket NAME] [--key NAME]
#                                        [--secret NAME] [--secret-namespace NS]
#                                        [--new-key NAME]
#
# Defaults (match the local kind cluster + the app chart's storage wiring):
#   --namespace agentflow-local
#   --statefulset agentflow-garage-agentflow-garage
#   --bucket     agentflow
#   --key        agentflow-runtime
#   --secret     agentflow-garage-runtime-secret
#   --secret-namespace  (default) the same as --namespace — the Secret lands where
#                       the consumer reads it, never necessarily next to Garage.
#
# Exit codes:
#   0  bucket + runtime key + Secret verified (or created and written)
#   1  provisioning/verification failed — the message and the recovery note are printed
#   2  usage error
set -uo pipefail

NAMESPACE="agentflow-local"
STATEFULSET="agentflow-garage-agentflow-garage"
BUCKET="agentflow"
KEY="agentflow-runtime"
SECRET="agentflow-garage-runtime-secret"
SECRET_NAMESPACE=""
NEW_KEY=""

usage() {
  sed -n '2,62p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --namespace) NAMESPACE="${2:?--namespace needs a value}"; shift 2 ;;
    --namespace=*) NAMESPACE="${1#*=}"; shift ;;
    --statefulset) STATEFULSET="${2:?--statefulset needs a value}"; shift 2 ;;
    --statefulset=*) STATEFULSET="${1#*=}"; shift ;;
    --bucket) BUCKET="${2:?--bucket needs a value}"; shift 2 ;;
    --bucket=*) BUCKET="${1#*=}"; shift ;;
    --key) KEY="${2:?--key needs a value}"; shift 2 ;;
    --key=*) KEY="${1#*=}"; shift ;;
    --secret) SECRET="${2:?--secret needs a value}"; shift 2 ;;
    --secret=*) SECRET="${1#*=}"; shift ;;
    --secret-namespace) SECRET_NAMESPACE="${2:?--secret-namespace needs a value}"; shift 2 ;;
    --secret-namespace=*) SECRET_NAMESPACE="${1#*=}"; shift ;;
    --new-key) NEW_KEY="${2:?--new-key needs a value}"; shift 2 ;;
    --new-key=*) NEW_KEY="${1#*=}"; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

if [[ -z "$SECRET_NAMESPACE" ]]; then
  SECRET_NAMESPACE="$NAMESPACE"
fi

if [[ -n "$NEW_KEY" && "$NEW_KEY" == "$KEY" ]]; then
  echo "error: --new-key must differ from --key (rotation re-points the Secret at a NEW key, never the old one)" >&2
  exit 2
fi

info() { printf '==> %s\n' "$*"; }
fail() { printf 'error: %s\n' "$*" >&2; }

# Scratch directory for the temp credential files — never printed, always deleted.
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/garage-k8s-provision.XXXXXXXX")"
# Native (Windows) path form — kubectl (and python3) are native binaries that do NOT
# resolve MSYS paths like /tmp/... — convert once so every reference (kubectl --from-file,
# chmod) works the same way.
TMP_DIR="$(cygpath -w "$TMP_DIR" 2>/dev/null || echo "$TMP_DIR")"
trap 'rm -rf "$TMP_DIR"' EXIT

# 1) Kubernetes tooling is reachable.
if ! command -v kubectl >/dev/null 2>&1; then
  fail "kubectl is not installed or not on PATH"
  exit 1
fi
if ! kubectl config current-context >/dev/null 2>&1; then
  fail "kubectl has no current context (is the cluster reachable?)"
  exit 1
fi
if ! command -v python3 >/dev/null 2>&1; then
  fail "python3 is not installed or not on PATH (used to verify the runtime Secret's keys without printing them)"
  exit 1
fi

# 2) The Garage StatefulSet exists and is running.
if ! kubectl get statefulset "$STATEFULSET" -n "$NAMESPACE" >/dev/null 2>&1; then
  fail "statefulset '$STATEFULSET' not found in namespace '$NAMESPACE'"
  echo "       hint: bring the demo cluster up first — helm install agentflow-garage infra/helm/garage -n $NAMESPACE" >&2
  exit 1
fi
POD=""
POD="$(kubectl get pods -n "$NAMESPACE" -l app.kubernetes.io/name=agentflow-garage -o jsonpath='{.items[0].metadata.name}' 2>/dev/null)"
if [[ -z "$POD" ]]; then
  fail "no garage pod found in namespace '$NAMESPACE' (the StatefulSet exists but has no running pod?)"
  echo "       hint: kubectl get pods -n $NAMESPACE -l app.kubernetes.io/name=agentflow-garage" >&2
  exit 1
fi
POD_STATUS="$(kubectl get pod "$POD" -n "$NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null)"
if [[ "$POD_STATUS" != "Running" ]]; then
  fail "garage pod '$POD' is '$POD_STATUS', not Running"
  echo "       hint: kubectl describe pod $POD -n $NAMESPACE" >&2
  exit 1
fi

run_garage() {
  kubectl exec -n "$NAMESPACE" "$POD" -- /garage "$@" 2>/dev/null
}

# 3) The bucket exists — create it if not. The bootstrap (--default-bucket) normally
# creates it on first boot; this check makes the script work on a cluster where the
# bootstrap was skipped or the bucket was deleted.
BUCKET_INFO=""
BUCKET_INFO="$(run_garage bucket info "$BUCKET")"
created_bucket=0
if [[ -z "$BUCKET_INFO" ]]; then
  info "bucket '$BUCKET' not found — creating it (admin path, container-local RPC)"
  if ! run_garage bucket create "$BUCKET" >/dev/null 2>&1; then
    fail "could not create bucket '$BUCKET'"
    echo "       recovery: check the garage cluster is healthy (kubectl exec -n $NAMESPACE $POD -- /garage status)," >&2
    echo "                 then re-run this script — it is idempotent; a partially created bucket is left alone." >&2
    exit 1
  fi
  BUCKET_INFO="$(run_garage bucket info "$BUCKET")"
  created_bucket=1
fi

# 4) Verify the bucket is private — website access must be off. A website-enabled bucket is
# a public one by construction (the S3 API serves it anonymously).
if [[ -z "$BUCKET_INFO" ]]; then
  fail "bucket '$BUCKET' was not created and could not be inspected after creation"
  echo "       recovery: re-run this script; if it keeps failing, inspect the cluster with" >&2
  echo "                 'kubectl exec -n $NAMESPACE $POD -- /garage bucket list' and '/garage bucket info $BUCKET'." >&2
  exit 1
fi
website_line="$(printf '%s\n' "$BUCKET_INFO" | grep -E '^Website access:' | head -1)"
if [[ -z "$website_line" ]]; then
  fail "could not read the 'Website access' line from 'garage bucket info' output"
  echo "       recovery: the output format of the Garage CLI differs from what this script expects;" >&2
  echo "                 inspect 'kubectl exec -n $NAMESPACE $POD -- /garage bucket info $BUCKET' by hand." >&2
  exit 1
fi
if [[ "$website_line" == *true* ]]; then
  fail "bucket '$BUCKET' has website (public) access enabled — refusing to continue (ADR-024 rule 4: no public buckets)"
  echo "       recovery: an operator must disable website access on the bucket (garage bucket info $BUCKET), then re-run this script." >&2
  exit 1
fi
if [[ "$website_line" != *false* ]]; then
  fail "could not determine website access ('$website_line') — refusing to continue, failing closed"
  exit 1
fi

# 5) The runtime key — create it if absent (or rotation-create the NEW key). Capture the
# secret ONLY when the key is created — the secret is never re-derivable for an existing key.
# The secret is carried exclusively in a temp file (600) and the kubectl stdin pipe — never
# on a command line, never on stdout/stderr.
KEY_ID=""
CREATED_KEY=0
ACTIVE_KEY="$KEY"
if [[ -z "$NEW_KEY" ]] && kubectl get secret "$SECRET" -n "$SECRET_NAMESPACE" >/dev/null 2>&1; then
  # The Secret is the source of truth for what the app uses — if it is already provisioned,
  # resolve the key it references (the access key ID is the public identifier) and verify
  # THAT key, never the --key default. This keeps a re-run a verify-only pass even after the
  # default key was rotated and deleted: the Secret is never re-written, the default key is
  # never re-created.
  SECRET_ACCESS_KEY="$(
    kubectl get secret "$SECRET" -n "$SECRET_NAMESPACE" -o jsonpath='{.data.AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY}' 2>/dev/null       | python3 -c 'import sys, base64; s = sys.stdin.read().strip(); print(base64.b64decode(s).decode() if s else "")' 2>/dev/null
  )"
  if [[ -n "$SECRET_ACCESS_KEY" ]]; then
    RESOLVED="$(run_garage key list 2>/dev/null | tail -n +2 | awk -v id="$SECRET_ACCESS_KEY"       '$1 == id { line = $0; sub(/^[^ ]+ +[^ ]+ +/, "", line); sub(/ +[^ ]+$/, "", line); print line; exit }')"
    if [[ -n "$RESOLVED" ]]; then
      ACTIVE_KEY="$RESOLVED"
    fi
  fi
fi
if [[ -n "$NEW_KEY" ]]; then
  ACTIVE_KEY="$NEW_KEY"
fi

KEY_INFO=""
KEY_INFO="$(run_garage key info "$ACTIVE_KEY")"
if [[ -z "$KEY_INFO" ]]; then
  info "runtime key '$ACTIVE_KEY' not found — creating it (admin path, container-local RPC)"
  KEY_INFO="$(run_garage key create "$ACTIVE_KEY")"
  if [[ -z "$KEY_INFO" ]]; then
    fail "could not create runtime key '$ACTIVE_KEY'"
    echo "       recovery: check the garage cluster is healthy, then re-run this script." >&2
    exit 1
  fi
  CREATED_KEY=1
  # Capture the secret immediately (creation output is the only place it exists).
  SECRET_LINE="$(printf '%s\n' "$KEY_INFO" | grep -E '^Secret key:' | head -1)"
  KEY_ID_LINE="$(printf '%s\n' "$KEY_INFO" | grep -E '^Key ID:' | head -1)"
  [[ -n "$SECRET_LINE" ]] || {
    fail "could not read the 'Secret key' line from the key-creation output"
    exit 1
  }
  SECRET_VALUE="${SECRET_LINE#*:}"
  SECRET_VALUE="${SECRET_VALUE#"${SECRET_VALUE%%[![:space:]]*}"}"
  KEY_ID="${KEY_ID_LINE#*:}"
  KEY_ID="${KEY_ID#"${KEY_ID%%[![:space:]]*}"}"
  if [[ -z "$SECRET_VALUE" || -z "$KEY_ID" ]]; then
    fail "could not parse the Key ID / Secret key from the key-creation output"
    exit 1
  fi
  # No trailing newline: a newline in a key/secret value makes the AWS SDK embed
  # it in the Authorization header ("Invalid header value"), which Garage rejects.
  printf '%s' "$SECRET_VALUE" > "$TMP_DIR/secret-key"
  printf '%s' "$KEY_ID" > "$TMP_DIR/access-key"
  chmod 600 "$TMP_DIR/secret-key" "$TMP_DIR/access-key"
  # Zero the in-memory copy — the temp file is the single carrier.
  SECRET_VALUE=""
else
  KEY_ID_LINE="$(printf '%s\n' "$KEY_INFO" | grep -E '^Key ID:' | head -1)"
  KEY_ID="${KEY_ID_LINE#*:}"
  KEY_ID="${KEY_ID#"${KEY_ID%%[![:space:]]*}"}"
fi

# 6) Grant read+write on the bucket — never --owner (bucket configuration changes) and
# never create-buckets (the runtime key must not be able to make buckets). Re-granting
# the same permissions is idempotent; the deny-pass below then verifies no drift.
run_garage bucket allow --read --write "$BUCKET" --key "$ACTIVE_KEY" >/dev/null 2>&1 || {
  fail "could not grant read+write to runtime key '$ACTIVE_KEY' on bucket '$BUCKET'"
  echo "       recovery: inspect 'kubectl exec -n $NAMESPACE $POD -- /garage bucket info $BUCKET', then re-run this script." >&2
  exit 1
}

# 7) Verify no drift: the bucket shows read+write (not full owner) for this key,
# and the key cannot create buckets.
KEY_INFO="$(run_garage key info "$ACTIVE_KEY")"
can_create="$(printf '%s\n' "$KEY_INFO" | grep -E '^Can create buckets:' | head -1)"
if [[ "$can_create" != *false* ]]; then
  info "runtime key '$ACTIVE_KEY' allows bucket creation — denying it (least privilege)"
  run_garage key deny --create-bucket "$ACTIVE_KEY" >/dev/null 2>&1 || {
    fail "could not deny --create-bucket on runtime key '$ACTIVE_KEY'"
    exit 1
  }
  KEY_INFO="$(run_garage key info "$ACTIVE_KEY")"
  can_create="$(printf '%s\n' "$KEY_INFO" | grep -E '^Can create buckets:' | head -1)"
  if [[ "$can_create" != *false* ]]; then
    fail "could not confirm runtime key '$ACTIVE_KEY' cannot create buckets"
    exit 1
  fi
fi

BUCKET_INFO="$(run_garage bucket info "$BUCKET")"
key_line="$(printf '%s\n' "$BUCKET_INFO" | grep -F "$KEY_ID" | head -1)"
if [[ -z "$key_line" ]]; then
  fail "runtime key '$KEY_ID' ('$ACTIVE_KEY') is not granted on bucket '$BUCKET'"
  echo "       recovery: inspect 'kubectl exec -n $NAMESPACE $POD -- /garage bucket info $BUCKET' and re-run this script." >&2
  exit 1
fi
key_perms="${key_line%%[[:space:]]*}"
key_perms="${key_perms%$'$'}"  # no-op; keep simple parsing below
key_perms="$(printf '%s\n' "$key_line" | awk '{print $1}')"
if [[ "$key_perms" != "RW" ]]; then
  fail "runtime key '$ACTIVE_KEY' carries only '$key_perms' permissions (expected exactly RW — no owner) on bucket '$BUCKET'"
  echo "       recovery: an operator must run 'kubectl exec -n $NAMESPACE $POD -- /garage bucket deny --owner $BUCKET --key $ACTIVE_KEY' and re-run this script." >&2
  exit 1
fi

# 8) Write (or re-point) the runtime Secret — only when the key was created. The secret is
# carried by the temp files and the kubectl stdin pipe; it is never printed.
if [[ "$CREATED_KEY" == "1" ]]; then
  info "writing the runtime Secret '$SECRET' (credentials carried via temp files + stdin pipe, never printed)"
  if ! kubectl create secret generic "$SECRET" --namespace "$SECRET_NAMESPACE" \
      --from-file=AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY="$TMP_DIR/access-key" \
      --from-file=AGENTFLOW_OBJECT_STORAGE_SECRET_KEY="$TMP_DIR/secret-key" \
      --dry-run=client -o yaml | kubectl apply -f - >/dev/null 2>&1; then
    fail "could not write the runtime Secret '$SECRET'"
    echo "       recovery: inspect 'kubectl get secret $SECRET -n $SECRET_NAMESPACE' and the kubectl client, then re-run this script." >&2
    exit 1
  fi
  echo ""
  info "runtime Secret '$SECRET' written and verified"
else
  if ! kubectl get secret "$SECRET" -n "$SECRET_NAMESPACE" >/dev/null 2>&1; then
    fail "the runtime key '$ACTIVE_KEY' exists but the runtime Secret '$SECRET' is missing"
    echo "       recovery: the credential secret is only available at creation time (never re-printable)." >&2
    echo "                 Either delete the stale runtime key (kubectl exec -n $NAMESPACE $POD -- /garage key delete $ACTIVE_KEY --yes)" >&2
    echo "                 and re-run this script, or provision the Secret out of band with the original key's credentials." >&2
    exit 1
  fi
  secret_keys="$(kubectl get secret "$SECRET" -n "$SECRET_NAMESPACE" -o json 2>/dev/null \
      | python3 -c 'import json,sys; print(",".join(sorted((json.load(sys.stdin).get("data") or {}).keys())))' 2>/dev/null)"
  if [[ "$secret_keys" != "AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY,AGENTFLOW_OBJECT_STORAGE_SECRET_KEY" ]]; then
    fail "runtime Secret '$SECRET' is missing the expected credential keys"
    echo "       recovery: an operator must inspect the Secret (kubectl get secret $SECRET -n $SECRET_NAMESPACE -o jsonpath='{.data}') and re-provision it." >&2
    exit 1
  fi
fi

# 9) Verification report (never carries credential material).
info "verification — bucket '$BUCKET': exists, private (website off)"
info "verification — runtime key '$ACTIVE_KEY' ($KEY_ID, created NOW=$CREATED_KEY): read+write, no owner, cannot create buckets"
if [[ -n "$NEW_KEY" ]]; then
  info "rotation complete — the runtime Secret '$SECRET' is re-pointed at the NEW key '$ACTIVE_KEY'"
  info "next steps: restart the app roles (kubectl rollout restart deploy -n $NAMESPACE -l app.kubernetes.io/instance),"
  info "            verify the app with the new credentials, then delete the OLD key by hand:"
  info "              kubectl exec -n $NAMESPACE $POD -- /garage key delete $KEY"
fi
echo ""
cat <<'NOTE'
Notes (S15-23):
  - This script is the admin/provisioning path. The app's runtime credential is never
    used here beyond the Key ID; the app reads it only through the runtime Secret.
  - The runtime Secret is DISTINCT from the bootstrap/admin Secret (agentflow-garage-secret) —
    different Secret references, never the same object.
  - Re-running this script is always safe: an existing bucket + key are left untouched and
    the Secret is never re-written (the secret is only available at creation time).
NOTE
exit 0
