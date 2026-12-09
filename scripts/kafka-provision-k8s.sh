#!/usr/bin/env bash
#
# Kafka client wiring provisioning for Kubernetes (S15-44).
#
# Idempotently mirrors the Kafka client credentials + trust material from the
# Strimzi cluster's namespace (agentflow-kafka) into the release namespace, where
# the app workloads render and Kubernetes envFrom / volume mounts are
# namespace-scoped (the S15-29 release-namespace mirror pattern, the same one
# bootstrap-roles.sh carries for the database side). Three mirror surfaces, all
# name-only in the chart — the values never ride in Git, values, logs or traces
# (invariant 8):
#
#   1. per runtime role (api / workflow-worker / ingestion-worker):
#      '<prefix>-<role>-credentials' ← the User Operator-generated KafkaUser
#      Secret 'agentflow-<role>' in the cluster namespace (the Secret carries
#      the KafkaUser/CR name), single key `sasl.jaas.config`
#      re-keyed to AGENTFLOW_KAFKA_SASL_JAAS_CONFIG — the ready-made SCRAM JAAS
#      config the kubernetes profile binds (application-kubernetes.yml). The
#      source `password` key is NEVER mirrored (the app consumes the
#      ready-made JAAS config; the minimal surface is the JAAS key alone).
#   2. truststore: '<truststore-secret>' ← the cluster CA Secret
#      (agentflow-kafka-cluster-ca-cert), single key `ca.p12` — the ready PKCS12
#      truststore built from the PUBLIC cluster CA (the S15-43 distribution
#      contract). The chart mounts it read-only at /etc/agentflow/kafka-ca/ca.p12.
#      The CA key pair is NEVER mirrored (public trust material only).
#   3. truststore password: '<truststore-password-secret>' ← the CA Secret's
#      `ca.password` re-keyed to AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD — the
#      integrity password of PUBLIC CA material (not a Kafka credential).
#
# Rotation semantics — WHY this script updates a drifted mirror (unlike the
# database mirror, which never overwrites): the SCRAM credentials are
# re-derivable — deleting the generated source Secret makes the User Operator
# regenerate it (infra/kafka/users/README.md). A frozen mirror would silently
# lock the app out after a rotation. The mirror therefore FOLLOWS the source:
# same content → untouched; drift → updated (the rotation is then completed by
# a rollout restart — envFrom picks the new value up on the new pod). The
# comparison is a base64 payload compare — the value is never decoded here.
#
# Security properties (invariant 8):
#   - no value is ever decoded in this script — the base64 payload is copied
#     verbatim from the source key to the target key (rename only);
#   - no value is ever printed, echoed or carried on a command line — the
#     manifest is written to a 600 temp file (deleted at exit) and applied via
#     `kubectl apply -f`;
#   - the verification phase reports Secret NAMES and KEY names only;
#   - the operations identity (agentflow-operations) and the smoke identity
#     (agentflow-smoke — the cluster-internal S15-48 probe) are NOT mirrored —
#     they are operator-side surfaces, never app-runtime roles.
#
# Re-running is always safe: in-sync mirrors are left untouched, a partially
# provisioned set is completed on the next run. Run it BEFORE the release deploy
# (the chart references the mirrors as REQUIRED secretRefs — a missing mirror
# leaves the pod in CreateContainerConfigError, the fail-loud posture).
#
# Usage:
#   bash scripts/kafka-provision-k8s.sh [--namespace NS] [--kafka-namespace NS]
#                                       [--prefix NAME] [--truststore-secret NAME]
#                                       [--truststore-password-secret NAME]
#                                       [--ca-secret NAME]
#
# Defaults (match the local kind cluster + the app chart's kafka block):
#   --namespace                  agentflow-local   (the release namespace)
#   --kafka-namespace            agentflow-kafka   (the cluster's namespace)
#   --prefix                     agentflow-kafka   (kafka.security.secrets.credentialsSecretPrefix)
#   --truststore-secret          agentflow-kafka-truststore
#   --truststore-password-secret agentflow-kafka-truststore-password
#   --ca-secret                  agentflow-kafka-cluster-ca-cert
#
# Exit codes:
#   0  mirrors created/updated/in sync and verified (names + keys only)
#   1  provisioning/verification failed — the message and the recovery note are printed
#   2  usage error
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

NAMESPACE="agentflow-local"
KAFKA_NAMESPACE="agentflow-kafka"
PREFIX="agentflow-kafka"
# The KafkaUser names (infra/kafka/users/) — the User Operator generates the
# credential Secret under the CR name, so the SOURCE secrets are
# 'agentflow-<role>' (NOT the bare role name). Pinned by
# scripts/check-kafka-users.sh; no flag on purpose — the identity set is a
# committed surface, not a knob.
IDENTITY_PREFIX="agentflow"
TRUSTSTORE_SECRET="agentflow-kafka-truststore"
TRUSTSTORE_PASSWORD_SECRET="agentflow-kafka-truststore-password"
CA_SECRET="agentflow-kafka-cluster-ca-cert"
# The three runtime roles the chart renders (api / workflow-worker /
# ingestion-worker). The smoke + operations identities are operator-side and
# are never mirrored (header).
ROLES="api workflow-worker ingestion-worker"

usage() {
  sed -n '2,72p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --namespace) NAMESPACE="${2:?--namespace needs a value}"; shift 2 ;;
    --namespace=*) NAMESPACE="${1#*=}"; shift ;;
    --kafka-namespace) KAFKA_NAMESPACE="${2:?--kafka-namespace needs a value}"; shift 2 ;;
    --kafka-namespace=*) KAFKA_NAMESPACE="${1#*=}"; shift ;;
    --prefix) PREFIX="${2:?--prefix needs a value}"; shift 2 ;;
    --prefix=*) PREFIX="${1#*=}"; shift ;;
    --truststore-secret) TRUSTSTORE_SECRET="${2:?--truststore-secret needs a value}"; shift 2 ;;
    --truststore-secret=*) TRUSTSTORE_SECRET="${1#*=}"; shift ;;
    --truststore-password-secret) TRUSTSTORE_PASSWORD_SECRET="${2:?--truststore-password-secret needs a value}"; shift 2 ;;
    --truststore-password-secret=*) TRUSTSTORE_PASSWORD_SECRET="${1#*=}"; shift ;;
    --ca-secret) CA_SECRET="${2:?--ca-secret needs a value}"; shift 2 ;;
    --ca-secret=*) CA_SECRET="${1#*=}"; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

info() { printf '==> %s\n' "$*"; }
fail() { printf 'error: %s\n' "$*" >&2; }

# Scratch directory for the temp manifests — they carry base64 credential
# material, so: 600 mode, never printed, deleted at exit. Native (Windows)
# path form — kubectl and python3 are native binaries that do NOT resolve MSYS
# paths; convert once (the garage-provision-k8s.sh pattern).
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/kafka-k8s-provision.XXXXXXXX")"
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
  fail "python3 is not installed or not on PATH (used to build/compare the mirror manifests without printing values)"
  exit 1
fi

# 2) The cluster namespace exists and carries the trust anchor. The CA Secret
#    must carry BOTH public keys the mirrors consume (ca.p12 + ca.password);
#    a missing key means the cluster/CA has not reconciled — fail with a hint,
#    never mirror a half surface.
if ! kubectl get namespace "$KAFKA_NAMESPACE" >/dev/null 2>&1; then
  fail "namespace '$KAFKA_NAMESPACE' not found — is the Strimzi cluster provisioned?"
  echo "       hint: kubectl apply --filename infra/kafka/cluster/ (S15-37/S15-38), then re-run." >&2
  exit 1
fi
CA_KEYS="$(kubectl get secret "$CA_SECRET" -n "$KAFKA_NAMESPACE" -o jsonpath='{.data}' 2>/dev/null \
  | python3 -c 'import json,sys
raw = sys.stdin.read().strip()
if not raw:
    print("")
else:
    # The jsonpath {.data} IS the data map — parse it directly (no .get("data")).
    print(",".join(sorted(json.loads(raw))))' 2>/dev/null)"
if [[ -z "$CA_KEYS" ]]; then
  fail "CA secret '$CA_SECRET' not found in namespace '$KAFKA_NAMESPACE'"
  echo "       hint: the Strimzi cluster generates it with the Kafka CR — check 'kubectl get secret -n $KAFKA_NAMESPACE'." >&2
  exit 1
fi
for required_key in ca.p12 ca.password; do
  if ! printf ',%s,' "$CA_KEYS" | grep -qF ",$required_key,"; then
    fail "CA secret '$CA_SECRET' carries no '$required_key' key (found: $CA_KEYS)"
    echo "       recovery: the trust distribution contract (S15-43) expects ca.p12 + ca.password —" >&2
    echo "                 inspect 'kubectl get secret $CA_SECRET -n $KAFKA_NAMESPACE -o jsonpath={.data}'." >&2
    exit 1
  fi
done
info "CA secret '$CA_SECRET' ($KAFKA_NAMESPACE): trust material present (ca.p12 + ca.password)"

# 3) The release namespace — create it idempotently so the mirrors can land
#    (the bootstrap-roles.sh pattern: the mirrors are provisioned BEFORE the
#    release deploy, the namespace may not exist yet).
if ! kubectl get namespace "$NAMESPACE" >/dev/null 2>&1; then
  if ! kubectl create namespace "$NAMESPACE" >/dev/null 2>&1; then
    fail "could not create release namespace '$NAMESPACE'"
    exit 1
  fi
  info "release namespace '$NAMESPACE' created (idempotent)"
else
  info "release namespace '$NAMESPACE' is ready"
fi

# 4) Mirror one secret: source key → target key, base64 payload copied verbatim
#    (never decoded). Prints the action: SAME (untouched) / DRIFT (updated) /
#    ABSENT (created). The manifest lands in the 600 temp dir.
#    $1 source secret, $2 source key, $3 target secret, $4 target key, $5 role label
mirror_secret() {
  local src="$1" src_key="$2" tgt="$3" tgt_key="$4" role="$5"
  local src_json tgt_json
  src_json="$(kubectl get secret "$src" -n "$KAFKA_NAMESPACE" -o json 2>/dev/null)"
  if [[ -z "$src_json" ]]; then
    fail "source secret '$src' not found in namespace '$KAFKA_NAMESPACE'"
    echo "       hint: apply the identity surface first — kubectl apply --filename infra/kafka/users/ —" >&2
    echo "             then wait for the User Operator to generate the credentials (S15-42)." >&2
    return 1
  fi
  tgt_json="$(kubectl get secret "$tgt" -n "$NAMESPACE" -o json 2>/dev/null || true)"
  export SRC_JSON="$src_json" TGT_JSON="$tgt_json" SRC_KEY="$src_key"
  export TGT_NS="$NAMESPACE" TGT_NAME="$tgt" TGT_KEY="$tgt_key" LABEL_ROLE="$role"
  local manifest="$TMP_DIR/mirror-$tgt.yaml"
  local status
  status="$(python3 - "$manifest" <<'PY'
import json, os, sys

manifest_path = sys.argv[1]
src = json.loads(os.environ["SRC_JSON"])
src_data = src.get("data") or {}
src_key = os.environ["SRC_KEY"]
value = src_data.get(src_key)
if not value:
    # Fail closed — never mirror an absent/empty credential surface.
    raise SystemExit(f"source secret carries no '{src_key}' key — refusing to mirror")

tgt_raw = (os.environ.get("TGT_JSON") or "").strip()
tgt_key = os.environ["TGT_KEY"]
if tgt_raw:
    tgt = json.loads(tgt_raw)
    current = (tgt.get("data") or {}).get(tgt_key)
    status = "SAME" if current == value else "DRIFT"
else:
    status = "ABSENT"

if status != "SAME":
    # The base64 payload is copied verbatim — never decoded, never printed.
    manifest = {
        "apiVersion": "v1",
        "kind": "Secret",
        "metadata": {
            "name": os.environ["TGT_NAME"],
            "namespace": os.environ["TGT_NS"],
            "labels": {
                "app.kubernetes.io/part-of": "agentflow",
                "agentflow.io/component": "messaging",
                "agentflow.io/role": os.environ["LABEL_ROLE"],
            },
        },
        "type": "Opaque",
        "data": {tgt_key: value},
    }
    with open(manifest_path, "w") as f:
        json.dump(manifest, f)
    os.chmod(manifest_path, 0o600)
print(status)
PY
)"
  local rc=$?
  unset SRC_JSON TGT_JSON SRC_KEY TGT_NS TGT_NAME TGT_KEY LABEL_ROLE
  if [[ $rc -ne 0 || -z "$status" ]]; then
    fail "could not mirror '$src' (key '$src_key') into '$NAMESPACE/$tgt' (key '$tgt_key')"
    return 1
  fi
  case "$status" in
    SAME)
      info "mirror '$NAMESPACE/$tgt' (key $tgt_key) is in sync with the source — leaving it UNTOUCHED"
      ;;
    DRIFT)
      info "mirror '$NAMESPACE/$tgt' (key $tgt_key) drifted from the source (rotation?) — updating it"
      ;;
    ABSENT)
      info "mirror '$NAMESPACE/$tgt' (key $tgt_key) missing — creating it"
      ;;
    *)
      fail "unexpected mirror status '$status' for '$tgt'"
      return 1
      ;;
  esac
  if [[ "$status" != "SAME" ]]; then
    if ! kubectl apply -f "$manifest" >/dev/null 2>"$TMP_DIR/apply.log"; then
      fail "could not apply the mirror '$NAMESPACE/$tgt'"
      cat "$TMP_DIR/apply.log" >&2
      echo "       recovery: kubectl describe secret $tgt -n $NAMESPACE, then re-run this script." >&2
      rm -f "$manifest"
      return 1
    fi
    rm -f "$manifest"
  fi
  return 0
}

# 5) Mirror the three runtime-role credentials (the per-role SCRAM JAAS config).
#    The source Secret carries the KafkaUser name ('agentflow-<role>') — the
#    User Operator generates it under the CR name.
for role in $ROLES; do
  if ! mirror_secret "$IDENTITY_PREFIX-$role" "sasl.jaas.config" "${PREFIX}-${role}-credentials" "AGENTFLOW_KAFKA_SASL_JAAS_CONFIG" "$role"; then
    exit 1
  fi
done

# 6) Mirror the trust material: the public CA truststore (ca.p12) and its
#    integrity password (ca.password — public CA material, not a Kafka
#    credential). The CA key pair is never in scope (header).
if ! mirror_secret "$CA_SECRET" "ca.p12" "$TRUSTSTORE_SECRET" "ca.p12" "truststore"; then
  exit 1
fi
if ! mirror_secret "$CA_SECRET" "ca.password" "$TRUSTSTORE_PASSWORD_SECRET" "AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD" "truststore-password"; then
  exit 1
fi

# 7) Verification — the target Secrets carry exactly the expected key (names
#    only, never values): the chart's envFrom secretRef + volume projection
#    reference these names, a wrong key surface would fail the pod at start.
verify_keys() {
  local secret="$1" expected="$2"
  local keys
  keys="$(kubectl get secret "$secret" -n "$NAMESPACE" -o jsonpath='{.data}' 2>/dev/null \
    | python3 -c 'import json,sys
raw = sys.stdin.read().strip()
# The jsonpath {.data} IS the data map — parse it directly (no .get("data")).
print(",".join(sorted(json.loads(raw))) if raw else "")' 2>/dev/null)"
  if [[ "$keys" != "$expected" ]]; then
    fail "mirror '$NAMESPACE/$secret' carries keys '$keys' — expected exactly '$expected'"
    echo "       recovery: delete the mirror (kubectl delete secret $secret -n $NAMESPACE) and re-run this script." >&2
    return 1
  fi
  return 0
}

for role in $ROLES; do
  if ! verify_keys "${PREFIX}-${role}-credentials" "AGENTFLOW_KAFKA_SASL_JAAS_CONFIG"; then
    exit 1
  fi
done
if ! verify_keys "$TRUSTSTORE_SECRET" "ca.p12"; then
  exit 1
fi
if ! verify_keys "$TRUSTSTORE_PASSWORD_SECRET" "AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD"; then
  exit 1
fi

# 8) Report (names + keys only — never a value).
echo ""
info "kafka client wiring provisioned (S15-44) — release namespace '$NAMESPACE'"
for role in $ROLES; do
  info "  ${PREFIX}-${role}-credentials  (key AGENTFLOW_KAFKA_SASL_JAAS_CONFIG)"
done
info "  $TRUSTSTORE_SECRET  (key ca.p12 — mounted at /etc/agentflow/kafka-ca/ca.p12)"
info "  $TRUSTSTORE_PASSWORD_SECRET  (key AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD)"
echo ""
cat <<'NOTE'
Notes (S15-44):
  - The chart references these mirrors as REQUIRED secretRefs (kafka.enabled=true
    means the mirrors exist) — deploy the release AFTER this script.
  - Rotation (infra/kafka/users/README.md): delete the source Secret in
    $KAFKA_NAMESPACE (the User Operator regenerates it), re-run THIS script (the
    mirror follows the source), then roll out the affected roles — envFrom picks
    the new credential up on the new pod:
        kubectl rollout restart deploy -n $NAMESPACE -l app.kubernetes.io/part-of=agentflow
  - The trust material is PUBLIC CA material (ca.p12 + its integrity password);
    the SCRAM JAAS config is the only credential surface mirrored, one key per
    role — the source `password` key never leaves the cluster namespace.
NOTE
exit 0