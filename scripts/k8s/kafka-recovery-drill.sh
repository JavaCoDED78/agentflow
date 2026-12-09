#!/usr/bin/env bash
#
# Kafka disaster-recovery + replay drill for Kubernetes (S15-50) — the loss
# scenarios the failure drill (S15-49) deliberately did NOT cover: S15-49
# proved restart/leader-loss/quorum-loss recovery WITH the volumes intact;
# this script proves what happens when the VOLUMES themselves are lost and
# when the whole demo cluster must be rebuilt from Git. It is the live half
# of the DR/replay policy in docs/runbooks/kafka-recovery.md + ADR-030 §12.
#
# The drill runs two scenarios against the committed ha-test profile
# (infra/kafka/cluster/node-pools/ha-test.yaml + kafka.yaml +
# ha-durability-overlay.yaml: 3 combined controller+broker nodes, 3-member
# KRaft quorum, RF3/minISR=2):
#
#   R1  single broker PVC loss — delete ONE non-controller broker's PVC and
#       pod together (the volume is destroyed; on kind/local-path the PV's
#       Delete reclaim policy wipes the host directory). Prove:
#         - the cluster survives the 1-of-3 loss: acks=all writes keep
#           succeeding while ISR=2 (minISR=2 is met by the survivors);
#         - the podset controller re-provisions the volume (new PVC/PV uid —
#           the old data is GONE, not restored) and the broker rejoins;
#         - replication rebuilds the lost replica from the survivors
#           (ISR repairs to 3 — measured window; this is the policy proof
#           that replication, not a backup, restores the replica);
#         - zero acknowledged marker loss: every acks=all record seeded
#           before the injection is still readable after recovery.
#   R2  full demo-cluster recreation from Git — delete the whole
#       agentflow-kafka namespace in two phases (finalize the KafkaTopic/
#       KafkaUser CRs while the namespace is still Active — a bare namespace
#       delete deadlocks on their strimzi.io finalizers; the runbook carries
#       the escape hatch; then the namespace itself; brokers, PVCs, topics,
#       users, secrets, netpols — everything Strimzi generated), then rebuild
#       from the committed Git surface in order: namespace -> pinned Helm
#       re-apply of the operator release (the chart renders the operator's
#       in-namespace RoleBindings INTO the watched namespace — the namespace
#       deletion destroyed them and the committed manifests do not carry
#       them; found by the first live run) -> operator restart (deterministic
#       watch recovery) -> JMX ConfigMap (the CR's hard prerequisite) -> node
#       pool -> Kafka CR -> HA durability overlay -> topics -> users ->
#       NetworkPolicies. Prove:
#         - the cluster becomes Ready again and the committed surface is
#           restored exactly (topic set + user set equal to the pre-disaster
#           snapshot, overlay effective, PVCs Bound);
#         - broker data is NOT restored (every PV uid changed — fresh empty
#           local-path volumes; the pre-disaster markers in the scratch
#           topic are unreachable by construction: the topic itself is new);
#         - the cluster is functionally whole: the repo's own promotion gate
#           (scripts/k8s/kafka-smoke.sh, GATE A + GATE B) passes on the
#           recreated cluster, and a fresh drill-identity round-trip works
#           against the REGENERATED cluster CA (old trust material is stale
#           after a rebuild — clients must re-mount the new Secret).
#
# OBSERVATION CHANNELS (same as S15-49; the drill degrades honestly):
#   - kafka-topics --describe over the drilled TLS+SASL identity (per-
#     partition Leader / Replicas / Isr — the authoritative replication signal);
#   - the broker JMX exporter (localhost:9404 inside each broker pod, scraped
#     over bash /dev/tcp): kafka_controller_activecontrollercount identifies
#     the controller-leader pod without any Kafka ACL;
#   - the Kafka CR Ready condition (logged; the deterministic claims are the
#     ISR/produce/PV-uid assertions, never the condition flip timing).
#
# SAFETY / SCOPE:
#   - R1 touches ONLY the victim broker's PVC+pod (a committed-surface
#     injection by design — that IS the disaster) and its own scratch
#     resources; everything else committed is never modified;
#   - R2 deletes the agentflow-kafka namespace by design (the committed
#     demo surface lives entirely inside it) and recreates it from Git only;
#     the Strimzi operator (strimzi-system) and the CRDs survive and are
#     NOT touched; no application workload runs in this namespace;
#   - the drill topic and user are dedicated scratch identities with the
#     narrowest ACLs (Write/Read/Describe on one topic, Read/Describe on one
#     group prefix); no production topic is read;
#   - NO credential material is ever printed: the client config is assembled
#     inside the pod from mounted Secret files and only names/keys are echoed;
#   - markers are unique per run (scenario prefix + epoch + index); the
#     scratch topic's 1-day retention with cleanup.policy=delete expires
#     probe residue automatically;
#   - kindnet does not enforce NetworkPolicy: the drill client's reach of
#     the broker listener is proven by the round-trips themselves, and the
#     broker netpol rule stays a static-gate concern
#     (scripts/check-kafka-network-policy.sh), never a live assertion here.
#
# HONEST BOUNDARIES (recorded per run; the policy in the runbook states them):
#   - kind is a SINGLE node: "full cluster loss" is a pod-level disaster,
#     not a zone/region disaster; RTO numbers are warm-kind observations,
#     targets — never production guarantees;
#   - local-path provisioning has NO snapshots at all; on a real cluster a
#     PVC snapshot is a crash-consistent log COPY — still not a backup
#     (logical corruption/deletion replicates into it);
#   - Git recreation restores SHAPE + IDENTITIES, never DATA: SCRAM
#     credentials and the cluster CA are REGENERATED (new values), and
#     broker logs come back empty;
#   - events published but not yet consumed are LOST from Kafka on a full
#     cluster loss — delivery recovery is the outbox republish + the
#     workflow recovery scheduler over PostgreSQL state (ADR-030 §12), the
#     drill proves the mechanism boundary, not a business replay;
#   - replication factor, PVC snapshots and broker restarts are NOT backups
#     (ADR-030 §12); R1 demonstrates exactly that boundary.
#
# PREREQUISITES (the script fails fast, it never silently skips a scenario):
#   - a kind cluster up (scripts/kind-cluster.sh up);
#   - the committed ha-test stack applied and Ready (namespace, operator
#     1.3.1, JMX ConfigMap, pool, Kafka CR, HA durability overlay, topics,
#     users, netpols);
#   - scripts/k8s/kafka-smoke.sh passing (the committed stack is healthy
#     BEFORE anything is destroyed).
#
# Usage:
#   bash scripts/k8s/kafka-recovery-drill.sh
#   bash scripts/k8s/kafka-recovery-drill.sh --kafka-namespace agentflow-kafka --timeout 300
#   bash scripts/k8s/kafka-recovery-drill.sh --skip-recreate     # R1 only
#   bash scripts/k8s/kafka-recovery-drill.sh --help
#
# Exit 0 — all executed scenarios passed (skips reported, never faked).
# Exit 1 — a scenario (or the pre-flight) failed; diagnostics were printed.
# Exit 2 — usage error / missing tool / unreachable cluster.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

KAFKA_NAMESPACE="agentflow-kafka"
OPERATOR_NAMESPACE="strimzi-system"
OPERATOR_DEPLOYMENT="strimzi-cluster-operator"
# The R2 recreation re-applies the PINNED operator Helm release (the documented
# idempotent command). Keep the chart version in sync with the pin in
# infra/kafka/operator/README.md — a version mismatch is a hard pre-flight
# failure: the drill never upgrades or downgrades the operator mid-run.
OPERATOR_HELM_REPO="strimzi"
OPERATOR_HELM_RELEASE="strimzi"
OPERATOR_CHART_VERSION="1.3.1"
KAFKA_CLUSTER="agentflow-kafka"
# The drill image is the SAME digest-pinned Strimzi Kafka image the brokers
# run (infra/kafka/cluster/kafka.yaml) — it ships the console tooling, so the
# drill never pulls a second, unpinned image. Pre-flight P9 asserts the live
# CR pins exactly this digest.
KAFKA_IMAGE="quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a"

# --- scratch drill surface (created and deleted by this script only) ---
REC_TOPIC="agentflow.s15-50-recovery.v1"
REC_TOPIC_CR="agentflow-s15-50-recovery-v1"
REC_USER="agentflow-s15-50-recovery"
REC_GROUP_PREFIX="agentflow.s15-50-recovery"
REC_CLIENT_POD="agentflow-s15-50-recovery-client"
BOOTSTRAP="${KAFKA_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9093"

# --- Git recreation inputs (S15-50 R2). ORDER IS THE CONTRACT: element [0]
# (the namespace) is applied first on its own, then the pinned operator Helm
# re-apply restores the chart-rendered in-namespace RoleBindings, then the
# JMX ConfigMap must exist BEFORE the Kafka CR reconciles (the operator fails
# the reconciliation loudly when it is missing —
# infra/kafka/cluster/kafka.yaml), the pool before the CR's pods can schedule,
# the overlay on top of the CR.
GIT_RECREATE_FILES=(
  "infra/kafka/cluster/namespace.yaml"
  "infra/kafka/monitoring/jmx-exporter-configmap.yaml"
  "infra/kafka/cluster/node-pools/ha-test.yaml"
  "infra/kafka/cluster/kafka.yaml"
)
GIT_OVERLAY_FILE="infra/kafka/cluster/ha-durability-overlay.yaml"
GIT_TOPIC_FILES=(
  "infra/kafka/topics/dlq-topics.yaml"
  "infra/kafka/topics/document-topics.yaml"
  "infra/kafka/topics/smoke-topics.yaml"
  "infra/kafka/topics/workflow-topics.yaml"
)
GIT_USER_FILES=(
  "infra/kafka/users/agentflow-api.yaml"
  "infra/kafka/users/agentflow-ingestion-worker.yaml"
  "infra/kafka/users/agentflow-operations.yaml"
  "infra/kafka/users/agentflow-smoke.yaml"
  "infra/kafka/users/agentflow-workflow-worker.yaml"
)
GIT_NETPOL_FILES=(
  "infra/kafka/security/network-policy.yaml"
  "infra/kafka/security/exporter-network-policy.yaml"
)

SKIP_RECREATE=false
TIMEOUT=300

PASS=0
FAIL=0
SKIP=0
FAILED_STEPS=()
RESULTS=()          # scenario|injected|window|writes|data|verdict
ABORT_REMAINING=false
ALL_MARKERS=""      # every marker acknowledged so far (data-integrity ledger)
POOL=""             # discovered ha-test pool name
NODE_IDS=()         # pool status.nodeIds, ordinal-indexed
SCRATCH_DIR=""

usage() { awk 'NR>1 && /^#/ {sub(/^# ?/, ""); print; next} NR>1 {exit}' "$0"; exit 0; }

while (($#)); do
  case "$1" in
    --kafka-namespace) KAFKA_NAMESPACE="${2:?}"; shift 2 ;;
    --kafka-namespace=*) KAFKA_NAMESPACE="${1#*=}"; shift ;;
    --timeout) TIMEOUT="${2:?}"; shift 2 ;;
    --timeout=*) TIMEOUT="${1#*=}"; shift ;;
    --skip-recreate) SKIP_RECREATE=true; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done
# The bootstrap service DNS depends on the namespace flag.
BOOTSTRAP="${KAFKA_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9093"

info()  { printf '==> %s\n' "$*"; }
pass()  { PASS=$((PASS+1)); printf '  [PASS] %s\n' "$*"; }
skip()  { SKIP=$((SKIP+1)); printf '  [SKIP] %s\n' "$*"; }
fail()  { FAIL=$((FAIL+1)); FAILED_STEPS+=("$1"); printf '  [FAIL] %s\n' "$*"; }
die()   { echo "error: $*" >&2; exit 2; }
log()   { printf '    %s\n' "$*"; }
warn()  { printf '  [WARN] %s\n' "$*"; }
log_utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }
log_scenario() { printf '\n=== %s — %s (%s) ===\n' "$1" "$2" "$(log_utc)"; }
record() { RESULTS+=("$1|$2|$3|$4|$5|$6"); }

scenario_fail() { # $1=scenario id, $2=reason — records FAIL, prints diagnostics, continues
  fail "$1 $2"
  record "$1" "-" "-" "-" "-" "FAIL"
  echo "    --- diagnostics:"
  kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
    -o jsonpath='{range .status.conditions[*]}{.type}={.status} ({.reason}){"\n"}{end}' 2>&1 | sed 's/^/      /' || true
  kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" 2>&1 | sed 's/^/      /' || true
}

# --- scratch dir (native paths: kubectl is a native binary, MSYS paths invisible) ---
setup_scratch() {
  local scratch_root
  scratch_root="$(cygpath -u "$TMPDIR" 2>/dev/null || echo "${TMPDIR:-/tmp}")"
  SCRATCH_DIR="$(mktemp -d "$scratch_root/kafka-recovery-drill.XXXXXX")" \
    || die "cannot create scratch directory under '$scratch_root'"
}
native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

cleanup() {
  # Idempotent; runs on every exit path. Scratch surface only — R2's namespace
  # deletion removes the committed surface by design and recreates it from Git.
  kubectl delete pod "$REC_CLIENT_POD" -n "$KAFKA_NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  kubectl delete kafkatopic "$REC_TOPIC_CR" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  kubectl delete kafkauser "$REC_USER" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  [[ -n "$SCRATCH_DIR" ]] && rm -rf "$SCRATCH_DIR" 2>/dev/null || true
}
trap cleanup EXIT

# ---------------------------------------------------------------------------
# Kubernetes / pod helpers
# ---------------------------------------------------------------------------
broker_pods() { # ha-test broker pods, sorted by name (= ordinal order)
  kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER,strimzi.io/pool-name=$POOL" \
    -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null | sort
}

pod_uid() { kubectl get pod "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.metadata.uid}' 2>/dev/null || true; }
pod_ready() { kubectl get pod "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.containerStatuses[0].ready}' 2>/dev/null || true; }
pvc_uid() { kubectl get pvc "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.metadata.uid}' 2>/dev/null || true; }
pvc_phase() { kubectl get pvc "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null || true; }
pv_name_of_pvc() { kubectl get pvc "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.spec.volumeName}' 2>/dev/null || true; }
pv_uid() { kubectl get pv "$1" -o jsonpath='{.metadata.uid}' 2>/dev/null || true; }

node_id_of_pod() { # ordinal-suffix -> node id via pool status.nodeIds (operator-assigned, podset order)
  local ord="${1##*-}"
  echo "${NODE_IDS[$ord]:-?}"
}

wait_pod_replaced() { # $1=pod $2=old_uid $3=timeout_s — echoes elapsed_ms when the REPLACEMENT pod is Ready
  local name="$1" old_uid="$2" timeout="${3:-240}" uid ready deadline
  deadline=$((SECONDS + timeout))
  while (( SECONDS < deadline )); do
    uid="$(pod_uid "$name")"
    if [[ -n "$uid" && "$uid" != "$old_uid" && "$(pod_ready "$name")" == "true" ]]; then
      echo "$(( $(date +%s%3N) - START_MS ))"
      return 0
    fi
    sleep 3
  done
  return 1
}
# START_MS is set by the caller right before the injection (see scenarios).
START_MS=0

wait_kafka_cr_ready() { # $1=timeout_s — the committed cluster CR
  local deadline=$((SECONDS + "${1:-120}")) st
  while (( SECONDS < deadline )); do
    st="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
          -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
    [[ "$st" == "True" ]] && return 0
    sleep 5
  done
  return 1
}

wait_cr_ready() { # $1=kind $2=name $3=timeout_s — generic CR wait (drill topic/user)
  local kind="$1" name="$2" deadline=$((SECONDS + "${3:-120}")) st
  while (( SECONDS < deadline )); do
    st="$(kubectl get "$kind" "$name" -n "$KAFKA_NAMESPACE" \
          -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
    [[ "$st" == "True" ]] && return 0
    sleep 3
  done
  return 1
}

wait_namespace_gone() { # $1=timeout_s — the namespace is fully deleted (R2 injection)
  local deadline=$((SECONDS + "${1:-300}"))
  while (( SECONDS < deadline )); do
    kubectl get namespace "$KAFKA_NAMESPACE" >/dev/null 2>&1 || return 0
    sleep 5
  done
  return 1
}

wait_crs_gone() { # $1=kind $2=timeout_s — every CR of the kind is deleted (finalized by the operators)
  local kind="$1" deadline=$((SECONDS + "${2:-120}"))
  while (( SECONDS < deadline )); do
    [[ -z "$(kubectl get "$kind" -n "$KAFKA_NAMESPACE" -o name 2>/dev/null)" ]] && return 0
    sleep 3
  done
  return 1
}

strip_strimzi_finalizers() { # emergency escape hatch (test environment ONLY): remove the
  # finalizers from Strimzi CRs + PVCs stuck in $KAFKA_NAMESPACE so the namespace
  # GC can finish. The graceful phase A makes this unnecessary; it exists so the
  # drill never hangs on a finalizer deadlock — every use is recorded as a WARN.
  local t r
  for t in kafkas kafkatopics kafkausers strimzipodsets kafkaconnectors \
           kafkamirrormaker2s kafkabridges kafkarebalances persistentvolumeclaims; do
    kubectl get "$t" -n "$KAFKA_NAMESPACE" -o name 2>/dev/null | while read -r r; do
      kubectl patch "$r" -n "$KAFKA_NAMESPACE" --type merge \
        -p '{"metadata":{"finalizers":[]}}' >/dev/null 2>&1 || true
    done
  done
}

wait_all_cr_ready() { # $1=kind $2=expected_count $3=timeout_s — every CR of the kind is Ready
  local kind="$1" expected="$2" deadline=$((SECONDS + "${3:-300}")) total ready
  while (( SECONDS < deadline )); do
    total="$(kubectl get "$kind" -n "$KAFKA_NAMESPACE" -o name 2>/dev/null | wc -l | tr -d ' ')"
    ready="$(kubectl get "$kind" -n "$KAFKA_NAMESPACE" \
              -o jsonpath='{range .items[*]}{.status.conditions[?(@.type=="Ready")].status}{"\n"}{end}' 2>/dev/null | grep -c True || true)"
    [[ "$total" == "$expected" && "$ready" == "$expected" ]] && return 0
    sleep 5
  done
  return 1
}

cluster_healthy() { # $1=timeout_s — CR Ready + 3/3 broker pods Ready + drill-topic minISR=3
  local deadline=$((SECONDS + "${1:-90}")) cr ready_true isr
  while (( SECONDS < deadline )); do
    cr="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
          -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
    ready_true="$(kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER,strimzi.io/pool-name=$POOL" \
                  -o jsonpath='{range .items[*]}{range .status.containerStatuses[*]}{.ready}{"\n"}{end}{end}' 2>/dev/null | grep -c true || true)"
    isr="$(topic_isr_min)"
    if [[ "$cr" == "True" && "$ready_true" == "3" && "$isr" == "3" ]]; then return 0; fi
    sleep 5
  done
  return 1
}

health_gate() { # $1=scenario id — after each scenario the cluster must be whole again
  if cluster_healthy 120; then
    pass "health gate after $1: CR Ready, 3/3 broker pods Ready, drill-topic ISR=3"
  else
    fail "health gate after $1: cluster NOT healthy (CR/pods/ISR) — remaining scenarios will be blocked"
    ABORT_REMAINING=true
  fi
}

# ---------------------------------------------------------------------------
# In-pod client helpers (quoted heredocs: nothing expands on the host)
# ---------------------------------------------------------------------------
run_client() { # run_client [ENV=val ...] <<'EOF' ... EOF — runs a bash script in the drill client pod
  kubectl exec -i -n "$KAFKA_NAMESPACE" "$REC_CLIENT_POD" -- env \
    REC_TOPIC="$REC_TOPIC" \
    REC_BOOTSTRAP="$BOOTSTRAP" \
    REC_GROUP="$REC_GROUP_PREFIX" \
    REC_CONFIG=/tmp/recovery.properties \
    REC_FASTFAIL_CONFIG=/tmp/recovery-fastfail.properties \
    "$@" bash -s
}

gen_markers() { # $1=prefix $2=count — unique, individually identifiable markers
  local epoch i out=()
  epoch="$(date +%s%3N)"
  for ((i=1; i<=$2; i++)); do out+=("$1-$epoch-$i"); done
  echo "${out[*]}"
}

produce_batch() { # $1=markers; extra run_client ENV overrides accepted — echoes "produce rc=N elapsed_ms=M"
  local markers="$1"; shift
  run_client REC_MARKERS="$markers" "$@" <<'EOF'
T0=$(date +%s%3N)
printf '%s\n' $REC_MARKERS | /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server "$REC_BOOTSTRAP" --topic "$REC_TOPIC" \
  --command-config "$REC_CONFIG" --request-required-acks all --request-timeout-ms 30000
rc=$?
T1=$(date +%s%3N)
echo "produce rc=$rc elapsed_ms=$((T1-T0))"
EOF
}

verify_markers() { # $1=verify_id $2=markers; extra run_client ENV overrides accepted
  run_client REC_VERIFY_ID="$1" REC_MARKERS="$2" "${@:3}" <<'EOF'
GROUP="$REC_GROUP-verify-$REC_VERIFY_ID"
OUT=/tmp/consumed-$$.txt
timeout 90 /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server "$REC_BOOTSTRAP" --topic "$REC_TOPIC" --group "$GROUP" \
  --from-beginning --timeout-ms 30000 --command-config "$REC_CONFIG" \
  > "$OUT" 2>/dev/null || true
missing=0
for m in $REC_MARKERS; do
  grep -qxF "$m" "$OUT" || { echo "MISSING $m"; missing=$((missing+1)); }
done
echo "consumed=$(grep -c . "$OUT" 2>/dev/null || echo 0) missing=$missing"
rm -f "$OUT"
EOF
}

produce_fastfail() { # $1=markers; extra run_client ENV overrides — bounded probe that must fail during a loss window
  run_client REC_MARKERS="$1" "${@:2}" <<'EOF'
ERRF=/tmp/pf-$$.err
timeout 25 /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server "$REC_BOOTSTRAP" --topic "$REC_TOPIC" \
  --command-config "$REC_FASTFAIL_CONFIG" --request-required-acks all --request-timeout-ms 5000 \
  <(printf '%s\n' $REC_MARKERS) 2>"$ERRF"
rc=$?
echo "probe rc=$rc"
sed 's/^/probe err| /' "$ERRF" 2>/dev/null | tail -3
rm -f "$ERRF"
EOF
}

topic_describe_raw() {
  run_client <<'EOF'
/opt/kafka/bin/kafka-topics.sh --describe --bootstrap-server "$REC_BOOTSTRAP" --topic "$REC_TOPIC" --command-config "$REC_CONFIG" 2>&1
EOF
}

topic_isr_min() { # min Isr size across partitions ("" on parse failure)
  run_client <<'EOF'
/opt/kafka/bin/kafka-topics.sh --describe --bootstrap-server "$REC_BOOTSTRAP" --topic "$REC_TOPIC" --command-config "$REC_CONFIG" 2>/dev/null | \
awk '{for(i=1;i<=NF;i++){ if($i=="Isr:"){n=split($(i+1),a,","); if(min==""||n<min)min=n} }} END{print min}'
EOF
}

# --- JMX observation (broker pod localhost:9404 via bash /dev/tcp; no ACL needed) ---
jmx_metric() { # $1=pod $2=metric — value or empty
  kubectl exec -n "$KAFKA_NAMESPACE" "$1" -c kafka -- bash -c "
    exec 3<>/dev/tcp/127.0.0.1/9404 2>/dev/null || exit 1
    printf 'GET /metrics HTTP/1.0\r\n\r\n' >&3
    grep '^$2[ {]' <&3 | head -1 | awk '{print \$NF}'
    exec 3<&-
  " 2>/dev/null || true
}

controller_leader_pod() { # pod whose ActiveControllerCount == 1
  local pod ac
  for pod in $(broker_pods); do
    ac="$(jmx_metric "$pod" kafka_controller_activecontrollercount)"
    case "$ac" in 1|1.0) echo "$pod"; return 0 ;; esac
  done
  return 1
}

wait_min_isr() { # $1=target $2=timeout_s — echoes elapsed_ms once minISR >= target
  local target="$1" timeout="${2:-180}" deadline isr t0
  t0="$(date +%s%3N)"
  deadline=$((SECONDS + timeout))
  while (( SECONDS < deadline )); do
    isr="$(topic_isr_min)"
    if [[ "$isr" =~ ^[0-9]+$ ]] && (( isr >= target )); then
      echo "$(( $(date +%s%3N) - t0 ))"
      return 0
    fi
    sleep 3
  done
  return 1
}

wait_write_resume() { # $1=markers $2=timeout_s — acks=all retry loop; echoes elapsed_ms on first success
  local markers="$1" timeout="${2:-120}" deadline t0 out rc attempts=0
  t0="$(date +%s%3N)"
  deadline=$((SECONDS + timeout))
  while (( SECONDS < deadline )); do
    attempts=$((attempts+1))
    out="$(produce_batch "$markers" 2>/dev/null)" || out=""
    rc="$(sed -n 's/^produce rc=\([0-9]*\).*/\1/p' <<<"$out" | head -1)"
    if [[ "$rc" == "0" ]]; then
      echo "$(( $(date +%s%3N) - t0 )) $attempts"
      return 0
    fi
    log "write probe $attempts during loss window: rc=${rc:-<exec-error>} (retrying)"
    sleep 3
  done
  return 1
}

wait_pvc_replaced() { # $1=pvc $2=old_uid $3=timeout_s — echoes elapsed_ms when a NEW PVC is Bound
  local name="$1" old_uid="$2" timeout="${3:-300}" uid deadline
  deadline=$((SECONDS + timeout))
  while (( SECONDS < deadline )); do
    uid="$(pvc_uid "$name")"
    if [[ -n "$uid" && "$uid" != "$old_uid" && "$(pvc_phase "$name")" == "Bound" ]]; then
      echo "$(( $(date +%s%3N) - START_MS ))"
      return 0
    fi
    sleep 3
  done
  return 1
}

pod_volume_check() { # $1=pod — JBOD volume content on the (possibly fresh) volume
  kubectl exec -n "$KAFKA_NAMESPACE" "$1" -c kafka -- bash -c '
    echo "volume listing (/var/lib/kafka/data-0):"
    ls /var/lib/kafka/data-0/ 2>/dev/null | head -10 | sed "s/^/      /"
    echo "segment files (drill topic partitions):"
    find /var/lib/kafka/data-0 -maxdepth 2 -name "*.log" 2>/dev/null | head -8 | sed "s/^/      /"
    echo "volume size: $(du -sh /var/lib/kafka/data-0 2>/dev/null | cut -f1)"
  ' 2>&1 | sed 's/^/    /' || true
}

# ---------------------------------------------------------------------------
# Pre-flight — the committed stack must be whole BEFORE anything is destroyed
# ---------------------------------------------------------------------------
preflight() {
  info "PRE-FLIGHT — committed ha-test stack (namespace $KAFKA_NAMESPACE)"

  command -v kubectl >/dev/null 2>&1 || die "kubectl is not installed or not on PATH"
  kubectl config current-context >/dev/null 2>&1 || die "kubectl has no current context (is the cluster reachable?)"
  kubectl get namespace "$KAFKA_NAMESPACE" >/dev/null 2>&1 \
    || die "namespace '$KAFKA_NAMESPACE' is not reachable — is the ha-test stack provisioned?"
  pass "P1 kubectl reachable, namespace present"

  local op_ready
  op_ready="$(kubectl get deploy "$OPERATOR_DEPLOYMENT" -n "$OPERATOR_NAMESPACE" -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)"
  [[ -n "$op_ready" && "$op_ready" -ge 1 ]] \
    && pass "P2 Strimzi operator Ready ($op_ready)" \
    || fail "P2 Strimzi operator not Ready ($OPERATOR_NAMESPACE/$OPERATOR_DEPLOYMENT)"

  local cr_ready
  cr_ready="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
  [[ "$cr_ready" == "True" ]] \
    && pass "P3 Kafka CR '$KAFKA_CLUSTER' Ready" \
    || fail "P3 Kafka CR not Ready ('${cr_ready:-<absent>}')"

  # P4 — pool discovery: exactly one pool labelled for the cluster.
  POOL="$(kubectl get kafkanodepools -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" \
          -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true)"
  [[ -n "$POOL" ]] || die "no KafkaNodePool labelled strimzi.io/cluster=$KAFKA_CLUSTER"
  local replicas
  replicas="$(kubectl get kafkanodepool "$POOL" -n "$KAFKA_NAMESPACE" -o jsonpath='{.spec.replicas}' 2>/dev/null || true)"
  [[ "$replicas" == "3" ]] \
    && pass "P4 pool '$POOL' replicas=3 (ha-test profile)" \
    || fail "P4 pool '$POOL' replicas='${replicas:-?}' (expected 3 — ha-test profile?)"

  # P5 — node ids (ordinal-indexed) + all broker pods Ready.
  local ids_raw
  ids_raw="$(kubectl get kafkanodepool "$POOL" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.nodeIds}' 2>/dev/null || true)"
  ids_raw="${ids_raw#[}"; ids_raw="${ids_raw%]}"
  IFS=',' read -r -a NODE_IDS <<<"$ids_raw"
  (( ${#NODE_IDS[@]} == 3 )) || die "pool status.nodeIds not parseable: '$ids_raw'"
  local pods_ready
  pods_ready="$(kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER,strimzi.io/pool-name=$POOL" \
                -o jsonpath='{range .items[*]}{range .status.containerStatuses[*]}{.ready}{"\n"}{end}{end}' 2>/dev/null | grep -c true || true)"
  [[ "$pods_ready" == "3" ]] \
    && pass "P5 broker pods 3/3 Ready (nodeIds: ${NODE_IDS[*]})" \
    || fail "P5 broker pods ${pods_ready:-0}/3 Ready"

  # P6 — HA durability overlay effective on the CR (declarative contract; the
  # live ISR/RF behaviour is proven by the drill itself).
  local min_isr def_rf
  min_isr="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" -o jsonpath='{.spec.kafka.config.min\.insync\.replicas}' 2>/dev/null || true)"
  def_rf="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" -o jsonpath='{.spec.kafka.config.default\.replication\.factor}' 2>/dev/null || true)"
  [[ "$min_isr" == "2" && "$def_rf" == "3" ]] \
    && pass "P6 HA durability overlay: min.insync.replicas=${min_isr} default.replication.factor=${def_rf}" \
    || fail "P6 overlay not effective (minISR='${min_isr:-?}' defaultRF='${def_rf:-?}')"

  # P7 — JMX ConfigMap (hard prerequisite of the CR reconcile) + P8 PVCs Bound.
  kubectl get configmap agentflow-kafka-jmx-exporter -n "$KAFKA_NAMESPACE" >/dev/null 2>&1 \
    && pass "P7 JMX exporter ConfigMap present" \
    || fail "P7 JMX exporter ConfigMap missing (agentflow-kafka-jmx-exporter)"

  local pvc_bound=0 pvc_name
  for p in $(broker_pods); do
    pvc_name="data-0-$p"
    [[ "$(pvc_phase "$pvc_name")" == "Bound" ]] \
      && pvc_bound=$((pvc_bound+1))
  done
  [[ "$pvc_bound" == "3" ]] \
    && pass "P8 broker PVCs 3/3 Bound (data-0-<pod>)" \
    || fail "P8 broker PVCs ${pvc_bound}/3 Bound"

  # P9 — the live CR pins the same digest-pinned image this script uses.
  local cr_image
  cr_image="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" -o jsonpath='{.spec.kafka.image}' 2>/dev/null || true)"
  [[ "$cr_image" == "$KAFKA_IMAGE" ]] \
    && pass "P9 CR image digest matches the drill client image" \
    || fail "P9 CR image '${cr_image:-<absent>}' != drill image '$KAFKA_IMAGE'"

  # P10 — bootstrap Service with the client TLS listener port.
  local bs_port
  bs_port="$(kubectl get svc "${KAFKA_CLUSTER}-kafka-bootstrap" -n "$KAFKA_NAMESPACE" -o jsonpath='{.spec.ports[?(@.port==9093)].port}' 2>/dev/null || true)"
  [[ "$bs_port" == "9093" ]] \
    && pass "P10 bootstrap Service exposes 9093" \
    || fail "P10 bootstrap Service missing or no 9093 port"

  # P11 — every Git recreation input exists in the tree (R2's contract).
  local missing_git=0 f
  for f in "${GIT_RECREATE_FILES[@]}" "$GIT_OVERLAY_FILE" "${GIT_TOPIC_FILES[@]}" "${GIT_USER_FILES[@]}" "${GIT_NETPOL_FILES[@]}"; do
    [[ -f "$ROOT/$f" ]] || { fail "P11 Git recreation input missing: $f"; missing_git=1; }
  done
  (( missing_git == 0 )) && pass "P11 all Git recreation inputs present (${#GIT_RECREATE_FILES[@]}+overlay+${#GIT_TOPIC_FILES[@]} topic files+${#GIT_USER_FILES[@]} user files+${#GIT_NETPOL_FILES[@]} netpols)"

  # P12 — the recreation path (R2) needs the helm CLI, the strimzi repo and
  # the live operator release at the PINNED chart version: the namespace
  # deletion destroys the chart-rendered in-namespace RoleBindings and the
  # recreation re-applies the documented idempotent command to restore them.
  # A version mismatch is a hard fail — the drill never upgrades/downgrades
  # the operator mid-run. (--skip-recreate does not need helm.)
  if [[ "$SKIP_RECREATE" != "true" ]]; then
    if command -v helm >/dev/null 2>&1; then
      pass "P12 helm CLI available (R2 re-applies the pinned operator release)"
      helm repo list 2>/dev/null | awk '{print $1}' | grep -qx "$OPERATOR_HELM_REPO" \
        && pass "P12b helm repo '$OPERATOR_HELM_REPO' added" \
        || fail "P12b helm repo '$OPERATOR_HELM_REPO' not added — run: helm repo add $OPERATOR_HELM_REPO https://strimzi.io/charts/ && helm repo update $OPERATOR_HELM_REPO"
      local live_chart
      live_chart="$(helm list -n "$OPERATOR_NAMESPACE" -o json 2>/dev/null | grep -o '"chart":"[^"]*"' | head -1 | sed 's/^"chart":"//; s/"$//')"
      [[ "$live_chart" == "strimzi-kafka-operator-$OPERATOR_CHART_VERSION" ]] \
        && pass "P12c live operator release chart '$live_chart' matches the pin" \
        || fail "P12c live operator chart '${live_chart:-<absent>}' != pin 'strimzi-kafka-operator-$OPERATOR_CHART_VERSION' — the drill re-applies the PINNED release only"
    else
      fail "P12 helm CLI not found — the R2 recreation needs it (the chart-rendered in-namespace RBAC is restored only by the pinned re-apply); use --skip-recreate for an R1-only run"
    fi
  fi

  (( FAIL == 0 )) || { echo "error: pre-flight failed — fix the committed stack first (scripts/k8s/kafka-smoke.sh)" >&2; exit 1; }
}

# ---------------------------------------------------------------------------
# Scratch drill surface (idempotent: R2 re-runs it after the namespace rebuild)
# ---------------------------------------------------------------------------
scratch_resources() {
  info "SCRATCH — drill topic/user/client pod (deleted by the cleanup trap)"

  # --- drill topic CR: dedicated scratch topic, 3 partitions (one per broker).
  # replicas/minISR intentionally absent: inherited from the HA profile's
  # broker defaults (RF3/minISR2 via the overlay) — the baseline describe
  # assertion proves the inheritance live.
  # Unquoted heredoc: ONLY $KAFKA_NAMESPACE/$KAFKA_CLUSTER expand; the YAML
  # body carries no other $ or backtick (keep it that way).
  cat > "$SCRATCH_DIR/recovery-topic.yaml" <<EOF
apiVersion: kafka.strimzi.io/v1
kind: KafkaTopic
metadata:
  name: $REC_TOPIC_CR
  namespace: $KAFKA_NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: messaging
    strimzi.io/cluster: $KAFKA_CLUSTER
spec:
  topicName: $REC_TOPIC
  partitions: 3
  config:
    retention.ms: 86400000
    retention.bytes: 67108864
    cleanup.policy: delete
    max.message.bytes: 262144
EOF
  kubectl apply -f "$(native "$SCRATCH_DIR/recovery-topic.yaml")" >/dev/null 2>&1 || die "cannot apply drill topic CR"
  wait_cr_ready kafkatopic "$REC_TOPIC_CR" 120 || die "drill topic CR not Ready within 120s"
  pass "drill topic CR '$REC_TOPIC_CR' Ready ($REC_TOPIC, 3 partitions)"

  # --- drill user CR: narrowest scratch identity (no Create, no cluster ops).
  cat > "$SCRATCH_DIR/recovery-user.yaml" <<EOF
apiVersion: kafka.strimzi.io/v1
kind: KafkaUser
metadata:
  name: $REC_USER
  namespace: $KAFKA_NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: messaging
    strimzi.io/cluster: $KAFKA_CLUSTER
spec:
  authentication:
    type: scram-sha-512
  authorization:
    type: simple
    acls:
      # DescribeConfigs is required because the Kafka 4.x kafka-topics
      # --describe tool fetches topic configs internally (the S15-42 ops
      # user carries the same operation for the same reason).
      - resource:
          type: topic
          name: $REC_TOPIC
          patternType: literal
        operations:
          - Write
          - Read
          - Describe
          - DescribeConfigs
      - resource:
          type: group
          name: $REC_GROUP_PREFIX
          patternType: prefix
        operations:
          - Read
          - Describe
EOF
  kubectl apply -f "$(native "$SCRATCH_DIR/recovery-user.yaml")" >/dev/null 2>&1 || die "cannot apply drill user CR"
  wait_cr_ready kafkauser "$REC_USER" 120 || die "drill user CR not Ready within 120s"
  kubectl get secret "$REC_USER" -n "$KAFKA_NAMESPACE" >/dev/null 2>&1 \
    || die "drill user Secret '$REC_USER' not generated"
  pass "drill user CR '$REC_USER' Ready; Secret generated (SCRAM-SHA-512)"

  # --- drill client pod: hardened like the smoke Job, digest-pinned image,
  # secrets mounted read-only; the config is assembled inside the pod.
  cat > "$SCRATCH_DIR/recovery-client-pod.yaml" <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $REC_CLIENT_POD
  namespace: $KAFKA_NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: messaging
    agentflow.io/component: kafka-recovery-drill
spec:
  restartPolicy: Never
  containers:
    - name: recovery-client
      image: $KAFKA_IMAGE
      command:
        - /bin/bash
        - -c
        - |
          sleep infinity
      resources:
        requests:
          cpu: 100m
          memory: 256Mi
        limits:
          cpu: 500m
          memory: 512Mi
      volumeMounts:
        - name: recovery-credentials
          mountPath: /etc/agentflow-recovery
          readOnly: true
        - name: kafka-ca
          mountPath: /etc/agentflow-recovery/ca
          readOnly: true
      securityContext:
        runAsNonRoot: true
        runAsUser: 1001
        runAsGroup: 1001
        allowPrivilegeEscalation: false
        capabilities:
          drop:
            - ALL
        seccompProfile:
          type: RuntimeDefault
  volumes:
    - name: recovery-credentials
      secret:
        secretName: $REC_USER
        defaultMode: 0444
        items:
          - key: sasl.jaas.config
            path: sasl.jaas.config
    - name: kafka-ca
      secret:
        secretName: agentflow-kafka-cluster-ca-cert
        defaultMode: 0444
        items:
          - key: ca.p12
            path: ca.p12
          - key: ca.password
            path: ca.password
EOF
  kubectl delete pod "$REC_CLIENT_POD" -n "$KAFKA_NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  kubectl apply -f "$(native "$SCRATCH_DIR/recovery-client-pod.yaml")" >/dev/null 2>&1 || die "cannot apply drill client pod"
  local deadline=$((SECONDS + 180))
  while (( SECONDS < deadline )); do
    [[ "$(pod_ready "$REC_CLIENT_POD")" == "true" ]] && break
    sleep 3
  done
  [[ "$(pod_ready "$REC_CLIENT_POD")" == "true" ]] || die "drill client pod not Ready within 180s"
  pass "drill client pod Ready ('$REC_CLIENT_POD')"

  # --- client configs assembled INSIDE the pod from mounted material (never printed).
  # recovery.properties:          normal acks=all work (generous metadata block).
  # recovery-fastfail.properties:  failure-window probes (fast metadata/timeout fail, no retries).
  run_client <<'EOF' >/dev/null || die "client config assembly failed"
set -e
JAAS_CONFIG="$(cat /etc/agentflow-recovery/sasl.jaas.config)"
TRUSTSTORE_PASSWORD="$(cat /etc/agentflow-recovery/ca/ca.password)"
cat > /tmp/recovery.properties <<CFG
security.protocol=SASL_SSL
sasl.mechanism=SCRAM-SHA-512
sasl.jaas.config=${JAAS_CONFIG}
ssl.truststore.location=/etc/agentflow-recovery/ca/ca.p12
ssl.truststore.type=PKCS12
ssl.truststore.password=${TRUSTSTORE_PASSWORD}
max.block.ms=30000
CFG
cat > /tmp/recovery-fastfail.properties <<CFG
security.protocol=SASL_SSL
sasl.mechanism=SCRAM-SHA-512
sasl.jaas.config=${JAAS_CONFIG}
ssl.truststore.location=/etc/agentflow-recovery/ca/ca.p12
ssl.truststore.type=PKCS12
ssl.truststore.password=${TRUSTSTORE_PASSWORD}
max.block.ms=5000
request.timeout.ms=5000
retries=0
CFG
echo "client configs assembled (credential material never printed)"
EOF
  pass "client configs assembled inside the pod (SASL_SSL + fastfail variant)"
}

baseline() {
  info "BASELINE — healthy-cluster observations before any injection"

  # B1 — round-trip through the drilled identity.
  local markers out
  markers="$(gen_markers s1550-base 3)"
  ALL_MARKERS="$ALL_MARKERS $markers"
  out="$(produce_batch "$markers")" || out=""
  log "baseline produce: $out"
  [[ "$out" == *"produce rc=0"* ]] || { fail "baseline produce failed"; return; }
  out="$(verify_markers b "$markers")"
  log "baseline consume: $out"
  [[ "$out" == *"missing=0"* ]] || { fail "baseline consume lost markers"; return; }
  pass "B1 baseline round-trip: 3 markers acks=all produced and consumed (TLS+SASL, $REC_USER)"

  # B2 — replication contract inherited from the HA profile (RF3, 3 partitions, ISR=3).
  local describe isr
  describe="$(topic_describe_raw)"
  echo "$describe" | sed 's/^/    /'
  isr="$(topic_isr_min)"
  local parts
  parts="$(grep -c 'Partition:' <<<"$describe" || true)"
  if [[ "$isr" == "3" && "$parts" == "3" ]]; then
    pass "B2 drill topic: $parts partitions, minISR=3, RF inherited from the HA profile (describe above)"
  else
    fail "B2 drill topic: partitions=${parts:-?} minISR=${isr:-?} (expected 3/3)"
  fi

  # B3 — controller leader identification (victim selection for R1).
  local leader
  leader="$(controller_leader_pod || true)"
  if [[ -n "$leader" ]]; then
    pass "B3 controller leader: $leader (node $(node_id_of_pod "$leader")) via ActiveControllerCount"
  else
    log "NOTE: controller leader not identifiable (JMX channel down?) — R1 victim falls back to the last ordinal"
  fi
}

# ---------------------------------------------------------------------------
# R1 — single broker PVC loss (the volume IS the disaster)
# ---------------------------------------------------------------------------
scenario1_pvc_loss() {
  log_scenario "R1" "single broker PVC loss — cluster survives, volume re-provisioned empty, replication rebuilds, zero acknowledged loss"

  local markers victim leader pvc_name pvc_before pvc_after pv_before pv_after old_uid out
  markers="$(gen_markers s1550-r1 10)"
  ALL_MARKERS="$ALL_MARKERS $markers"
  out="$(produce_batch "$markers")" || out=""
  log "seed (10 markers, acks=all): $out"
  [[ "$out" == *"produce rc=0"* ]] || { scenario_fail R1 "seed produce failed"; return; }

  leader="$(controller_leader_pod || true)"
  if [[ -n "$leader" ]]; then
    victim="$(for p in $(broker_pods); do [[ "$p" != "$leader" ]] && { echo "$p"; break; }; done)"
    log "controller leader: $leader — victim: $victim (non-controller broker)"
  else
    victim="$(broker_pods | tail -1)"
    log "NOTE: controller leader not identifiable; victim: $victim (last ordinal)"
  fi

  pvc_name="data-0-$victim"
  pvc_before="$(pvc_uid "$pvc_name")"
  [[ -n "$pvc_before" ]] || { scenario_fail R1 "PVC $pvc_name not found"; return; }
  pv_before="$(pv_name_of_pvc "$pvc_name")"
  old_uid="$(pod_uid "$victim")"
  log "ISR before injection: $(topic_isr_min); PVC $pvc_name uid=${pvc_before:0:8}... pv=$pv_before uid=${pv_before:0:8}..."

  START_MS="$(date +%s%3N)"
  local t_inject="$START_MS"
  # Injection: destroy the volume AND the pod together. The PVC deletion is
  # held by the protection finalizer until the pod releases it; the podset
  # controller then re-provisions pod + PVC (Strimzi owns both).
  kubectl delete pvc "$pvc_name" -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 \
    || { scenario_fail R1 "PVC delete failed"; return; }
  kubectl delete pod "$victim" -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 \
    || { scenario_fail R1 "pod delete failed"; return; }
  log "injected: kubectl delete pvc $pvc_name + pod $victim --wait=false at $(log_utc)"

  # Write continuity during the loss window: ISR drops to 2 (the victim's
  # replicas leave), minISR=2 is still met by the survivors — acks=all must
  # keep succeeding. No unsafe acknowledgement is possible either way:
  # unclean.leader.election.enable=false is committed on the CR.
  local isr_during write_resume resume_ms attempt_count
  sleep 10   # let the ISR shrink become observable
  isr_during="$(topic_isr_min)"
  log "ISR during the loss window: ${isr_during:-?} (minISR=2 — surviving replicas must keep acking)"
  local post post_markers
  post_markers="$(gen_markers s1550-r1window 3)"
  write_resume="$(wait_write_resume "$post_markers" 120)" \
    || { scenario_fail R1 "acks=all write did not succeed during/after the loss window"; return; }
  resume_ms="${write_resume%% *}"; attempt_count="${write_resume##* }"
  ALL_MARKERS="$ALL_MARKERS $post_markers"
  pass "R1 write continuity: acks=all batch acknowledged ${resume_ms}ms into the window (${attempt_count} attempt(s)) — minISR=2 met at ISR=${isr_during:-?}, no unsafe write, no stall"

  # Recovery: the podset controller re-provisions pod + PVC.
  local elapsed_pod elapsed_pvc
  elapsed_pod="$(wait_pod_replaced "$victim" "$old_uid" 360)" \
    || { scenario_fail R1 "replacement pod not Ready within 360s"; return; }
  log "replacement pod Ready after ${elapsed_pod}ms (from injection)"
  elapsed_pvc="$(wait_pvc_replaced "$pvc_name" "$pvc_before" 300)" \
    || { scenario_fail R1 "replacement PVC not Bound within 300s of pod Ready"; return; }
  log "replacement PVC Bound after ${elapsed_pvc}ms (from injection)"

  pvc_after="$(pvc_uid "$pvc_name")"
  pv_after="$(pv_name_of_pvc "$pvc_name")"
  if [[ -n "$pvc_after" && "$pvc_after" != "$pvc_before" && -n "$pv_after" && "$pv_after" != "$pv_before" ]]; then
    pass "R1 volume identity: $pvc_name re-provisioned EMPTY (PVC uid ${pvc_before:0:8}... -> ${pvc_after:0:8}..., PV $pv_before -> $pv_after) — the old data is gone, NOT restored"
  else
    scenario_fail R1 "PVC/PV identity unexpected (pvc ${pvc_before:0:8}... -> ${pvc_after:0:8}..., pv $pv_before -> $pv_after)"
    return
  fi

  # Best-effort in-pod proof: on the fresh volume the drill-topic partitions
  # have no segments YET (replication has not caught up at this instant).
  # Timing-sensitive by nature — recorded, never asserted (the ISR-repair
  # assertion below is the deterministic proof).
  pod_volume_check "$victim"
  log "in-pod volume check on the fresh volume (timing-sensitive: segments appear as replication catches up)"

  # Replication rebuild: ISR repairs to 3 — the lost replica is rebuilt from
  # the survivors, which is the policy proof that replication (not a backup)
  # restores the replica.
  local isr_repair_ms
  isr_repair_ms="$(wait_min_isr 3 360)" \
    || { scenario_fail R1 "ISR did not repair to 3 within 360s after PVC replacement"; return; }
  local total_ms=$(( $(date +%s%3N) - t_inject ))
  log "ISR repaired to 3: +${isr_repair_ms}ms after PVC Bound (total from injection: ${total_ms}ms — RTO_pvc_loss, replication catch-up)"

  out="$(verify_markers 1 "$ALL_MARKERS")"
  log "integrity consume: $out"
  if [[ "$out" == *"missing=0"* ]]; then
    pass "R1 zero acknowledged loss: every acks=all marker readable after the PVC loss + rebuild (ledger: $(wc -w <<<"$ALL_MARKERS") markers) — acks=all + minISR=2 + unclean-election=false held"
  else
    scenario_fail R1 "acknowledged data lost across the PVC loss: $out"
    return
  fi

  local post2
  post2="$(gen_markers s1550-r1post 3)"
  out="$(produce_batch "$post2")" || out=""
  if [[ "$out" == *"produce rc=0"* ]]; then
    pass "R1 writes resumed post-recovery: 3 markers acks=all"
    ALL_MARKERS="$ALL_MARKERS $post2"
  else
    scenario_fail R1 "post-recovery produce failed: $out"
    return
  fi

  record "R1 pvc-loss" "delete pvc+pod $victim" "pod-ready=${elapsed_pod}ms; pvc-bound=${elapsed_pvc}ms; ISR-repair total=${total_ms}ms" "acks=all OK @${resume_ms}ms in window" "no loss ($(wc -w <<<"$ALL_MARKERS") markers); volume NOT restored" "PASS"
}

# ---------------------------------------------------------------------------
# R2 — full demo-cluster recreation from Git (the namespace IS the disaster)
# ---------------------------------------------------------------------------
scenario2_recreate_from_git() {
  if [[ "$SKIP_RECREATE" == "true" ]]; then
    skip "R2 full recreation (--skip-recreate)"
    record "R2 recreate" "-" "-" "-" "-" "SKIP"
    return
  fi
  log_scenario "R2" "full demo-cluster recreation from Git — namespace deleted, rebuilt from committed manifests, data NOT restored, gate green"

  # --- pre-disaster snapshot (the COMMITTED surface Git must restore exactly).
  # The scratch drill topic/user are excluded BY NAME: they are drill scratch,
  # not Git-committed — after the namespace deletion they are gone by
  # construction, and scratch_resources() re-creates them AFTER the promotion
  # gate. Counting them would compare the snapshot against a set Git never
  # restores (and wait_all_cr_ready would wait for CRs that never return).
  local topics_before users_before pvc_uids_before pv_uids_before
  topics_before="$(kubectl get kafkatopic -n "$KAFKA_NAMESPACE" -o jsonpath='{range .items[*]}{.spec.topicName}{"\n"}{end}' 2>/dev/null | grep -vx "$REC_TOPIC" | sort)"
  users_before="$(kubectl get kafkauser -n "$KAFKA_NAMESPACE" -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null | grep -vx "$REC_USER" | sort)"
  local n_topics n_users p
  n_topics="$(wc -l <<<"$topics_before" | tr -d ' ')"
  n_users="$(wc -l <<<"$users_before" | tr -d ' ')"
  pvc_uids_before=""; pv_uids_before=""
  for p in $(broker_pods); do
    pvc_uids_before+="$p=$(pvc_uid "data-0-$p");"
    pv_uids_before+="$p=$(pv_uid "$(pv_name_of_pvc "data-0-$p")");"
  done
  log "pre-disaster surface: $n_topics topics, $n_users users"
  log "pre-disaster PVC uids: $pvc_uids_before"
  log "pre-disaster PV uids:  $pv_uids_before"

  # Pre-disaster markers in the scratch topic: they die WITH the namespace —
  # recorded as the honest data boundary, never asserted as recoverable.
  local pre_markers
  pre_markers="$(gen_markers s1550-r2pre 5)"
  local out
  out="$(produce_batch "$pre_markers")" || out=""
  [[ "$out" == *"produce rc=0"* ]] || { scenario_fail R2 "pre-disaster seed produce failed"; return; }
  log "pre-disaster markers seeded (5): $pre_markers — UNREACHABLE after the disaster by construction (the topic is rebuilt new)"

  # --- injection: two-phase namespace deletion ---
  # Phase A (graceful, MUST run first): finalize the finalizer-bearing Strimzi
  # CRs (KafkaTopic, KafkaUser) while the namespace is still Active. A bare
  # `kubectl delete namespace` sweeps the Kafka CR and the topic/user CRs in
  # the same GC pass; the entity operators then receive 403 on their watches of
  # the Terminating namespace ("Watch connection error received N times without
  # progress") and can never run the cluster-side topic/user deletion that their
  # finalizers (strimzi.io/topic-operator, strimzi.io/user-operator) require —
  # the namespace deadlocks in Terminating. Found by the first live run.
  local t_inject="$START_MS"
  START_MS="$(date +%s%3N)"; t_inject="$START_MS"
  info "DELETION — two-phase: phase A finalizes the topic/user CRs (cluster still alive), phase B deletes the namespace"
  log "phase A: kubectl delete kafkatopic/kafkauser --all -n $KAFKA_NAMESPACE --wait=false at $(log_utc)"
  kubectl delete kafkatopic --all -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 || true
  kubectl delete kafkauser --all -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 || true
  local a_ms
  if wait_crs_gone kafkatopic 120 && wait_crs_gone kafkauser 60; then
    a_ms="$(( $(date +%s%3N) - t_inject ))"
    log "phase A complete in ${a_ms}ms: the entity operators finalized every topic/user CR against the live cluster"
  else
    a_ms="$(( $(date +%s%3N) - t_inject ))"
    warn "phase A stuck after ${a_ms}ms — emergency finalizer strip (test-environment escape hatch, recorded as evidence)"
    kubectl get kafkatopic,kafkauser -n "$KAFKA_NAMESPACE" -o name 2>/dev/null | sed 's/^/      /' || true
    strip_strimzi_finalizers
    wait_crs_gone kafkatopic 60 || warn "KafkaTopic CRs still present after the strip"
    wait_crs_gone kafkauser 60 || warn "KafkaUser CRs still present after the strip"
  fi
  # Phase B: the namespace deletion itself (everything else cascades via ownerRefs).
  kubectl delete namespace "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 \
    || { scenario_fail R2 "namespace delete failed"; return; }
  log "phase B: kubectl delete namespace $KAFKA_NAMESPACE --wait=false at $(log_utc)"

  local ns_gone_ms
  if wait_namespace_gone 300; then
    ns_gone_ms="$(( $(date +%s%3N) - t_inject ))"
    pass "R2 namespace fully deleted in ${ns_gone_ms}ms (phase A ${a_ms}ms + GC; brokers, PVCs, topics, users, secrets, netpols — all gone; the Strimzi operator + CRDs in strimzi-system survive)"
  else
    warn "namespace still Terminating after 300s — diagnosing; stripping stuck finalizers as the last resort"
    kubectl get namespace "$KAFKA_NAMESPACE" -o jsonpath='{.status.phase}{"\n"}' 2>/dev/null || true
    kubectl get kafkatopic,kafkauser,kafkas,persistentvolumeclaims -n "$KAFKA_NAMESPACE" --no-headers 2>/dev/null | sed 's/^/      /' || true
    strip_strimzi_finalizers
    if wait_namespace_gone 120; then
      ns_gone_ms="$(( $(date +%s%3N) - t_inject ))"
      pass "R2 namespace fully deleted in ${ns_gone_ms}ms (after the emergency finalizer strip — the WARN above is recorded evidence)"
    else
      scenario_fail R2 "namespace not gone within 420s even after the finalizer strip"
      return
    fi
  fi

  # --- recreation: from the committed Git surface, in the documented order ---
  # t_git anchors the REBUILD window at the first apply; the end-to-end window
  # (injection -> CR Ready) is measured separately from t_inject.
  START_MS="$(date +%s%3N)"; local t_git="$START_MS"
  info "RECREATE — rebuilding from the committed Git surface"
  local f rc=0
  # Step 0: the namespace itself (GIT_RECREATE_FILES[0]). It must exist BEFORE
  # the helm re-apply: the chart renders the operator's in-namespace
  # RoleBindings INTO the watched namespace.
  kubectl apply -f "$(native "$ROOT/${GIT_RECREATE_FILES[0]}")" >/dev/null 2>&1 \
    && log "applied ${GIT_RECREATE_FILES[0]}" \
    || { scenario_fail R2 "namespace apply failed"; return; }
  # Step 1: re-apply the PINNED operator Helm release — the documented
  # idempotent command (infra/kafka/operator/README.md). The namespace
  # deletion destroyed the chart-rendered in-namespace RoleBindings (the
  # operator's permissions inside the watched namespace); without them the
  # operator is 403-forbidden on every resource in it and cannot reconcile
  # the rebuilt CR (found by the first live run: the committed manifests do
  # not carry the chart-rendered RBAC — the pinned re-apply is part of the
  # recreation contract; values.yaml + the command are committed).
  if helm upgrade --install "$OPERATOR_HELM_RELEASE" --version "$OPERATOR_CHART_VERSION" \
       --namespace "$OPERATOR_NAMESPACE" --create-namespace \
       -f "$(native "$ROOT/infra/kafka/operator/values.yaml")" \
       "$OPERATOR_HELM_REPO/strimzi-kafka-operator" >"$SCRATCH_DIR/helm-reapply.log" 2>&1; then
    log "operator release re-applied ($OPERATOR_HELM_RELEASE chart $OPERATOR_CHART_VERSION) — the in-namespace RoleBindings are restored"
  else
    tail -n 5 "$SCRATCH_DIR/helm-reapply.log" 2>/dev/null | sed 's/^/      /' || true
    scenario_fail R2 "helm re-apply failed (last 5 lines above; full output was $SCRATCH_DIR/helm-reapply.log)"
    return
  fi
  # The operator's watches died with the old namespace generation; restart it
  # for a deterministic recovery instead of waiting out the watch backoff.
  kubectl -n "$OPERATOR_NAMESPACE" rollout restart "deploy/$OPERATOR_DEPLOYMENT" >/dev/null 2>&1 || true
  kubectl -n "$OPERATOR_NAMESPACE" rollout status "deploy/$OPERATOR_DEPLOYMENT" --timeout=180s >/dev/null 2>&1 \
    || warn "operator rollout status not confirmed within 180s — the CR-Ready wait below is the real gate"
  # Steps 2+: everything else, in the committed order.
  for f in "${GIT_RECREATE_FILES[@]:1}"; do
    kubectl apply -f "$(native "$ROOT/$f")" >/dev/null 2>&1 \
      && log "applied $f" \
      || { fail "R2 git apply failed: $f"; rc=1; }
  done
  (( rc == 0 )) || { scenario_fail R2 "Git apply failed before the CR"; return; }
  # The HA durability overlay ON TOP of the base CR (the committed apply command).
  kubectl patch kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" --type merge \
    --patch-file "$(native "$ROOT/$GIT_OVERLAY_FILE")" >/dev/null 2>&1 \
    && log "applied overlay $GIT_OVERLAY_FILE (kubectl patch --type merge)" \
    || { scenario_fail R2 "overlay patch failed"; return; }
  for f in "${GIT_TOPIC_FILES[@]}" "${GIT_USER_FILES[@]}" "${GIT_NETPOL_FILES[@]}"; do
    kubectl apply -f "$(native "$ROOT/$f")" >/dev/null 2>&1 \
      && log "applied $f" \
      || { fail "R2 git apply failed: $f"; rc=1; }
  done
  (( rc == 0 )) || { scenario_fail R2 "Git apply failed after the CR"; return; }

  # --- wait for the rebuilt cluster ---
  local total_ms
  if wait_kafka_cr_ready 600; then
    local cr_ms="$(( $(date +%s%3N) - t_git ))"
    total_ms="$(( $(date +%s%3N) - t_inject ))"
    pass "R2 Kafka CR Ready again ${cr_ms}ms after the first Git apply (fresh 3-broker cluster + entity operators — RTO_recreate; end-to-end from the injection: ${total_ms}ms)"
  else
    scenario_fail R2 "Kafka CR not Ready within 600s of the Git apply"
    return
  fi

  if wait_all_cr_ready kafkatopic "$n_topics" 300; then
    local topics_ms="$(( $(date +%s%3N) - t_git ))"
    pass "R2 all $n_topics KafkaTopic CRs Ready ${topics_ms}ms after the first Git apply (topic operator reconciled the committed catalogue)"
  else
    scenario_fail R2 "not all KafkaTopic CRs Ready within 300s"
    return
  fi

  if wait_all_cr_ready kafkauser "$n_users" 180; then
    local users_ms="$(( $(date +%s%3N) - t_git ))"
    pass "R2 all $n_users KafkaUser CRs Ready ${users_ms}ms after the first Git apply (user operator regenerated the SCRAM credentials)"
  else
    scenario_fail R2 "not all KafkaUser CRs Ready within 180s"
    return
  fi

  # --- surface equality: the topic/user SETS match the pre-disaster snapshot ---
  local topics_after users_after
  topics_after="$(kubectl get kafkatopic -n "$KAFKA_NAMESPACE" -o jsonpath='{range .items[*]}{.spec.topicName}{"\n"}{end}' 2>/dev/null | sort)"
  users_after="$(kubectl get kafkauser -n "$KAFKA_NAMESPACE" -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null | sort)"
  if [[ "$topics_after" == "$topics_before" && "$users_after" == "$users_before" ]]; then
    pass "R2 surface restored exactly: $n_topics topic names + $n_users user names equal to the pre-disaster snapshot"
  else
    scenario_fail R2 "surface drift: topics/users differ from the pre-disaster snapshot"
    return
  fi

  # --- data NOT restored: every PV uid changed (fresh empty local-path volumes) ---
  local pvc_uids_after pv_uids_after changed=0
  pvc_uids_after=""; pv_uids_after=""
  for p in $(broker_pods); do
    pvc_uids_after+="$p=$(pvc_uid "data-0-$p");"
    pv_uids_after+="$p=$(pv_uid "$(pv_name_of_pvc "data-0-$p")");"
  done
  for p in $(broker_pods); do
    local old_new_pair_old old_new_pair_new
    old_new_pair_old="$(sed -n "s/.*$p=\([^;]*\);.*/\1/p" <<<"$pv_uids_before")"
    old_new_pair_new="$(sed -n "s/.*$p=\([^;]*\);.*/\1/p" <<<"$pv_uids_after")"
    [[ -n "$old_new_pair_new" && "$old_new_pair_new" != "$old_new_pair_old" ]] && changed=$((changed+1))
  done
  log "post-recreation PVC uids: $pvc_uids_after"
  log "post-recreation PV uids:  $pv_uids_after"
  if (( changed == 3 )); then
    pass "R2 data NOT restored: all 3 PV uids changed (fresh empty volumes) — Git recreation restores shape + identities, never broker data (the policy boundary, proven)"
  else
    scenario_fail R2 "PV uid reuse detected ($changed/3 changed) — volume identity assumption broken"
    return
  fi

  # Best-effort in-pod proof: fresh volumes carry no pre-disaster segments.
  local first_pod
  first_pod="$(broker_pods | head -1)"
  pod_volume_check "$first_pod"
  log "in-pod volume check on the rebuilt cluster (fresh volume — best-effort, timing-sensitive)"

  # --- functional wholeness: the repo's own promotion gate on the recreated cluster ---
  info "R2 promotion gate — scripts/k8s/kafka-smoke.sh on the recreated cluster"
  local smoke_out smoke_rc
  smoke_out="$(bash "$SCRIPT_DIR/kafka-smoke.sh" --kafka-namespace "$KAFKA_NAMESPACE" --timeout 300 2>&1)"
  smoke_rc=$?
  echo "$smoke_out" | tail -15 | sed 's/^/    /'
  if (( smoke_rc == 0 )); then
    pass "R2 kafka-smoke.sh GATE A+B passed on the recreated cluster (exit 0) — the promotion gate is green after a full disaster"
  else
    scenario_fail R2 "kafka-smoke.sh failed on the recreated cluster (exit $smoke_rc)"
    return
  fi

  # --- post-recreation round-trip under the drill identity (NEW cluster CA) ---
  # The old trust material is stale after the rebuild: the client pod is
  # re-created against the regenerated Secret — the runbook's "clients must
  # re-mount the new CA/credentials" boundary, proven live. The scratch dir
  # is reused (scratch_resources overwrites its manifests).
  scratch_resources || { scenario_fail R2 "scratch surface re-creation failed after R2"; return; }

  ALL_MARKERS=""   # the pre-disaster ledger died with the namespace — fresh ledger
  local post post_markers
  post_markers="$(gen_markers s1550-r2post 3)"
  out="$(produce_batch "$post_markers")" || out=""
  [[ "$out" == *"produce rc=0"* ]] || { scenario_fail R2 "post-recreation produce failed: $out"; return; }
  ALL_MARKERS="$post_markers"
  out="$(verify_markers 2 "$ALL_MARKERS")"
  log "post-recreation consume: $out"
  if [[ "$out" == *"missing=0"* ]]; then
    pass "R2 post-recreation round-trip: 3 markers acks=all produced+consumed under the drill identity against the REGENERATED cluster CA (TLS+SASL whole)"
  else
    scenario_fail R2 "post-recreation round-trip lost markers: $out"
    return
  fi

  record "R2 recreate-from-git" "two-phase delete: topic/user CRs -> namespace $KAFKA_NAMESPACE" "delete=${ns_gone_ms}ms; rebuild=${cr_ms}ms; end-to-end=${total_ms}ms; topics=${topics_ms}ms; users=${users_ms}ms" "smoke gate OK; round-trip OK" "surface exact; data NOT restored (3/3 PV uids new)" "PASS"
}

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
summary() {
  echo
  echo "=========================== S15-50 DRILL SUMMARY ==========================="
  printf '%-22s %-38s %-52s %-34s %-40s %s\n' "SCENARIO" "INJECTED" "WINDOW / RTO" "WRITES" "DATA" "VERDICT"
  printf '%s\n' "$(printf '%.0s-' {1..200})"
  local r a b c d e f
  for r in "${RESULTS[@]}"; do
    IFS='|' read -r a b c d e f <<<"$r"
    printf '%-22s %-38s %-52s %-34s %-40s %s\n' "$a" "$b" "$c" "$d" "$e" "$f"
  done
  echo "================================================================================"
  echo "checks: ${PASS} passed, ${SKIP} skipped, ${FAIL} failed"
  if (( FAIL > 0 )); then
    local s
    for s in "${FAILED_STEPS[@]}"; do echo "failed: $s"; done
    echo
    echo "==> KAFKA RECOVERY DRILL: FAIL"
    exit 1
  fi
  echo
  echo "==> KAFKA RECOVERY DRILL: PASS"
  exit 0
}

main() {
  echo "==> AgentFlow Kafka recovery drill (S15-50) — single broker PVC loss / full recreation from Git"
  echo "    namespace=$KAFKA_NAMESPACE cluster=$KAFKA_CLUSTER pool=<discovered> image=$KAFKA_IMAGE"
  echo "    started $(log_utc); kubectl context: $(kubectl config current-context 2>/dev/null || echo '?')"
  setup_scratch
  preflight
  echo
  scratch_resources
  baseline
  echo

  local scenarios=(scenario1_pvc_loss scenario2_recreate_from_git)
  local ids=(R1 R2) i
  for i in "${!scenarios[@]}"; do
    if [[ "$ABORT_REMAINING" == "true" ]]; then
      record "${ids[$i]} blocked" "cluster unhealthy after a prior scenario" "-" "-" "-" "BLOCKED"
      continue
    fi
    "${scenarios[$i]}"
    if [[ "${ids[$i]}" == "R1" ]]; then
      health_gate "R1"
    fi
  done
  summary
}

main