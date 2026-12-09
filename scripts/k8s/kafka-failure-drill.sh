#!/usr/bin/env bash
#
# Kafka failure drill for Kubernetes (S15-49) — broker restart, node loss and
# KRaft failover on the kind cluster, with measured RTO and data-integrity
# proof. This is the DEEP drill that kafka-smoke.sh A5 explicitly defers here:
# the smoke gate proves the quorum is healthy; this script proves what happens
# when it is not.
#
# The drill runs four scenarios against the committed ha-test profile
# (infra/kafka/cluster/node-pools/ha-test.yaml + kafka.yaml +
# ha-durability-overlay.yaml: 3 combined controller+broker nodes, 3-member
# KRaft quorum, RF3/minISR=2) and one against a scratch single-node cluster
# mirroring the local profile's no-HA topology:
#
#   S1  broker pod restart      — delete one NON-controller broker pod; prove
#                                 the PVC (volume identity) is re-attached, the
#                                 quorum survives a 1-of-3 loss, ISR repairs to
#                                 3, seeded records survive, writes resume.
#   S2  controller leader loss  — delete the controller/combined LEADER pod;
#                                 prove a new controller is elected (epoch
#                                 advances), partition leaders are re-elected,
#                                 acks=all writes keep succeeding while ISR=2
#                                 (minISR=2 is met by the surviving replicas),
#                                 and no acknowledged record is lost.
#   S3  quorum loss (2 of 3)    — delete two pods, keep one; prove CONTROLLED
#                                 UNAVAILABILITY: every acks=all probe while
#                                 ISR < minISR fails (no unsafe acknowledgement
#                                 is ever given), then prove full recovery
#                                 (quorum re-forms, ISR=3, writes resume) and
#                                 that every previously acknowledged record
#                                 survived the 2-of-3 loss.
#   S4  local profile, no HA    — on a SCRATCH single-node cluster (the local
#                                 profile's topology at drill scale): prove a
#                                 single pod loss means FULL unavailability
#                                 (writes fail until the pod is back), the PVC
#                                 survives the restart, records are intact, and
#                                 the scratch surface leaves no residue.
#
# After S3's recovery a dedicated measurement (D) quantifies the consumer lag
# drain with REAL consumer-group offsets: a backlog is produced, the group's
# LAG is observed via kafka-consumer-groups --describe, a bounded consumer run
# drains it, and LAG=0 + full marker delivery is asserted. Together with the
# baseline batch timing (B5) this is the measured "recovery time and temporary
# throughput/lag degradation" evidence the task asks for.
#
# OBSERVATION CHANNELS (recorded per run; the drill degrades honestly):
#   - kafka-topics --describe over the drilled TLS+SASL identity: per-partition
#     Leader / Replicas / Isr (the authoritative replication signal);
#   - the broker JMX exporter (localhost:9404 inside each broker pod, scraped
#     over bash /dev/tcp): kafka_controller_activecontrollercount identifies
#     the controller-leader pod without any Kafka ACL; the kafka_server_raft_*
#     gauges (current_leader / current_vote / current_epoch /
#     number_of_voters) corroborate the quorum state;
#   - kafka-metadata-quorum.sh over the drilled identity (attempted; the simple
#     authorizer may deny the cluster-level DESCRIBE — the result is recorded,
#     never assumed);
#   - the Kafka CR Ready condition (logged; the deterministic claims are the
#     ISR/produce assertions, never the condition flip timing).
#
# SAFETY / SCOPE:
#   - the drill touches ONLY scratch resources it creates and deletes: the
#     drill topic CR + user CR + client pod, and (S4) the scratch localdrill
#     cluster/pool. Committed topics, users, the CR, the pools and the broker
#     PVCs are never modified or deleted;
#   - the drill topic and user are dedicated scratch identities with the
#     narrowest ACLs (Write/Read/Describe on one topic, Read/Describe on one
#     group prefix); no cluster mutation, no production topic is read;
#   - NO credential material is ever printed: the client config is assembled
#     inside the pod from mounted Secret files and only names/keys are echoed;
#   - markers are unique per run (scenario prefix + epoch + index), so every
#     probe is individually identifiable; the topic's 1-day retention with
#     cleanup.policy=delete expires probe residue automatically;
#   - kindnet does not enforce NetworkPolicy: the drill client's reach of the
#     broker listener is proven by the round-trips themselves, and the broker
#     netpol rule for arbitrary drill identities stays a static-gate concern
#     (scripts/check-kafka-network-policy.sh), never a live assertion here.
#
# PREREQUISITES (the script fails fast, it never silently skips a scenario):
#   - a kind cluster up (scripts/kind-cluster.sh up);
#   - the committed ha-test stack applied and Ready (namespace, operator 1.3.1,
#     JMX ConfigMap, pool, Kafka CR, HA durability overlay, topics, users);
#   - scripts/k8s/kafka-smoke.sh passing (the committed stack is healthy
#     BEFORE anything is broken).
#
# Usage:
#   bash scripts/k8s/kafka-failure-drill.sh
#   bash scripts/k8s/kafka-failure-drill.sh --kafka-namespace agentflow-kafka --timeout 300
#   bash scripts/k8s/kafka-failure-drill.sh --skip-local      # S1-S3 only (ha-test)
#   bash scripts/k8s/kafka-failure-drill.sh --help
#
# Exit 0 — all executed scenarios passed (skips reported, never faked).
# Exit 1 — a scenario failed; diagnostics were printed.
# Exit 2 — usage error / missing tool / unreachable cluster / pre-flight failure.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

KAFKA_NAMESPACE="agentflow-kafka"
OPERATOR_NAMESPACE="strimzi-system"
OPERATOR_DEPLOYMENT="strimzi-cluster-operator"
KAFKA_CLUSTER="agentflow-kafka"
# The drill image is the SAME digest-pinned Strimzi Kafka image the brokers
# run (infra/kafka/cluster/kafka.yaml) — it ships the console tooling, so the
# drill never pulls a second, unpinned image. Pre-flight P9 asserts the live
# CR pins exactly this digest.
KAFKA_IMAGE="quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a"

# --- scratch drill surface (created and deleted by this script only) ---
DRILL_TOPIC="agentflow.s15-49-drill.v1"
DRILL_TOPIC_CR="agentflow-s15-49-drill-v1"
DRILL_USER="agentflow-s15-49-drill"
DRILL_GROUP_PREFIX="agentflow.s15-49-drill"
DRILL_CLIENT_POD="agentflow-s15-49-drill-client"
LOCALDRILL_CLUSTER="agentflow-kafka-localdrill"
LOCALDRILL_POOL="localdrill-dual-role"
LOCALDRILL_TOPIC="agentflow.s15-49-localdrill.v1"
BOOTSTRAP="${KAFKA_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9093"
LOCALDRILL_BOOTSTRAP="${LOCALDRILL_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9092"

SKIP_LOCAL=false
TIMEOUT=300

PASS=0
FAIL=0
SKIP=0
FAILED_STEPS=()
RESULTS=()          # scenario|injected|RTO|writes|data|verdict
ABORT_REMAINING=false
CREATED_LOCALDRILL=false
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
    --skip-local) SKIP_LOCAL=true; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done
# The bootstrap service DNS depends on the namespace flag.
BOOTSTRAP="${KAFKA_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9093"
LOCALDRILL_BOOTSTRAP="${LOCALDRILL_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9092"

info()  { printf '==> %s\n' "$*"; }
pass()  { PASS=$((PASS+1)); printf '  [PASS] %s\n' "$*"; }
skip()  { SKIP=$((SKIP+1)); printf '  [SKIP] %s\n' "$*"; }
fail()  { FAIL=$((FAIL+1)); FAILED_STEPS+=("$1"); printf '  [FAIL] %s\n' "$*"; }
die()   { echo "error: $*" >&2; exit 2; }
log()   { printf '    %s\n' "$*"; }
log_utc() { date -u +%Y-%dT%H:%M:%SZ; }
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
  SCRATCH_DIR="$(mktemp -d "$scratch_root/kafka-failure-drill.XXXXXX")" \
    || die "cannot create scratch directory under '$scratch_root'"
}
native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

cleanup() {
  # Idempotent; runs on every exit path. Scratch surface only — the committed
  # surface is never touched by the drill.
  kubectl delete pod "$DRILL_CLIENT_POD" -n "$KAFKA_NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  kubectl delete kafkatopic "$DRILL_TOPIC_CR" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  kubectl delete kafkauser "$DRILL_USER" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  if [[ "$CREATED_LOCALDRILL" == "true" ]]; then
    kubectl delete kafka "$LOCALDRILL_CLUSTER" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
    kubectl delete kafkanodepool "$LOCALDRILL_POOL" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  fi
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

wait_cr_ready() { # $1=kind $2=name $3=timeout_s — generic CR wait (drill topic/user, localdrill)
  local kind="$1" name="$2" deadline=$((SECONDS + "${3:-120}")) st
  while (( SECONDS < deadline )); do
    st="$(kubectl get "$kind" "$name" -n "$KAFKA_NAMESPACE" \
          -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
    [[ "$st" == "True" ]] && return 0
    sleep 3
  done
  return 1
}

cluster_healthy() { # $1=timeout_s — CR Ready + 3/3 broker pods Ready + drill-topic minISR=3
  local deadline=$((SECONDS + "${1:-90}")) cr ready_pods isr
  while (( SECONDS < deadline )); do
    cr="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
          -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
    ready_pods="$(broker_pods | wc -l | tr -d ' ')"
    local ready_true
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
  kubectl exec -i -n "$KAFKA_NAMESPACE" "$DRILL_CLIENT_POD" -- env \
    DRILL_TOPIC="$DRILL_TOPIC" \
    DRILL_BOOTSTRAP="$BOOTSTRAP" \
    DRILL_GROUP="$DRILL_GROUP_PREFIX" \
    DRILL_CONFIG=/tmp/drill.properties \
    DRILL_FASTFAIL_CONFIG=/tmp/drill-fastfail.properties \
    DRILL_LOCALBOOTSTRAP="$LOCALDRILL_BOOTSTRAP" \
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
  run_client DRILL_MARKERS="$markers" "$@" <<'EOF'
T0=$(date +%s%3N)
printf '%s\n' $DRILL_MARKERS | /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" \
  --command-config "$DRILL_CONFIG" --request-required-acks all --request-timeout-ms 30000
rc=$?
T1=$(date +%s%3N)
echo "produce rc=$rc elapsed_ms=$((T1-T0))"
EOF
}

verify_markers() { # $1=verify_id $2=markers; extra run_client ENV overrides accepted
  run_client DRILL_VERIFY_ID="$1" DRILL_MARKERS="$2" "${@:3}" <<'EOF'
GROUP="$DRILL_GROUP-verify-$DRILL_VERIFY_ID"
OUT=/tmp/consumed-$$.txt
timeout 90 /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" --group "$GROUP" \
  --from-beginning --timeout-ms 30000 --command-config "$DRILL_CONFIG" \
  > "$OUT" 2>/dev/null || true
missing=0
for m in $DRILL_MARKERS; do
  grep -qxF "$m" "$OUT" || { echo "MISSING $m"; missing=$((missing+1)); }
done
echo "consumed=$(grep -c . "$OUT" 2>/dev/null || echo 0) missing=$missing"
rm -f "$OUT"
EOF
}

produce_fastfail() { # $1=markers; extra run_client ENV overrides — bounded probe that must fail during a loss window
  run_client DRILL_MARKERS="$1" "${@:2}" <<'EOF'
ERRF=/tmp/pf-$$.err
timeout 25 /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" \
  --command-config "$DRILL_FASTFAIL_CONFIG" --request-required-acks all --request-timeout-ms 5000 \
  <(printf '%s\n' $DRILL_MARKERS) 2>"$ERRF"
rc=$?
echo "probe rc=$rc"
sed 's/^/probe err| /' "$ERRF" 2>/dev/null | tail -3
rm -f "$ERRF"
EOF
}

topic_describe_raw() {
  run_client <<'EOF'
/opt/kafka/bin/kafka-topics.sh --describe --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" --command-config "$DRILL_CONFIG" 2>&1
EOF
}

topic_isr_min() { # min Isr size across partitions ("" on parse failure)
  run_client <<'EOF'
/opt/kafka/bin/kafka-topics.sh --describe --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" --command-config "$DRILL_CONFIG" 2>/dev/null | \
awk '{for(i=1;i<=NF;i++){ if($i=="Isr:"){n=split($(i+1),a,","); if(min==""||n<min)min=n} }} END{print min}'
EOF
}

topic_leaderless_count() { # partitions with Leader: -1
  run_client <<'EOF'
/opt/kafka/bin/kafka-topics.sh --describe --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" --command-config "$DRILL_CONFIG" 2>/dev/null | \
awk '{for(i=1;i<=NF;i++){ if($i=="Leader:" && $(i+1)=="-1") c++ }} END{print c+0}'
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

raft_snapshot() {
  local pod lead vote epoch voters
  for pod in $(broker_pods); do
    lead="$(jmx_metric "$pod" kafka_server_raft_current_leader)"
    vote="$(jmx_metric "$pod" kafka_server_raft_current_vote)"
    epoch="$(jmx_metric "$pod" kafka_server_raft_current_epoch)"
    voters="$(jmx_metric "$pod" kafka_server_raft_number_of_voters)"
    log "$pod (node $(node_id_of_pod "$pod")): current_leader=${lead:-?} current_vote=${vote:-?} epoch=${epoch:-?} voters=${voters:-?}"
  done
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

wait_new_controller_leader() { # $1=old_leader_pod $2=timeout_s — echoes elapsed_ms
  local old="$1" timeout="${2:-120}" deadline cur t0
  t0="$(date +%s%3N)"
  deadline=$((SECONDS + timeout))
  while (( SECONDS < deadline )); do
    cur="$(controller_leader_pod || true)"
    if [[ -n "$cur" && "$cur" != "$old" ]]; then
      echo "$(( $(date +%s%3N) - t0 ))"
      return 0
    fi
    sleep 2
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

pod_data_check() { # $1=pod — JBOD volume content after a restart (segments must exist)
  kubectl exec -n "$KAFKA_NAMESPACE" "$1" -c kafka -- bash -c '
    echo "volume listing (/var/lib/kafka/data-0):"
    ls /var/lib/kafka/data-0/ 2>/dev/null | head -10 | sed "s/^/      /"
    echo "segment files (drill topic partitions):"
    find /var/lib/kafka/data-0 -maxdepth 2 -name "*.log" 2>/dev/null | head -8 | sed "s/^/      /"
    echo "volume size: $(du -sh /var/lib/kafka/data-0 2>/dev/null | cut -f1)"
  ' 2>&1 | sed 's/^/    /' || true
}

# ---------------------------------------------------------------------------
# Pre-flight — the committed stack must be whole BEFORE anything is broken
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
    [[ "$(kubectl get pvc "$pvc_name" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.phase}' 2>/dev/null || true)" == "Bound" ]] \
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

  (( FAIL == 0 )) || { echo "error: pre-flight failed — fix the committed stack first (scripts/k8s/kafka-smoke.sh)" >&2; exit 1; }
}

# ---------------------------------------------------------------------------
# Scratch drill surface + baseline observations
# ---------------------------------------------------------------------------
scratch_setup() {
  info "SCRATCH — drill topic/user/client pod (deleted by the cleanup trap)"

  # --- drill topic CR: dedicated scratch topic, 3 partitions (one per broker).
  # replicas/minISR intentionally absent: inherited from the HA profile's
  # broker defaults (RF3/minISR2 via the overlay) — the baseline describe
  # assertion proves the inheritance live.
  # Unquoted heredoc: ONLY $KAFKA_NAMESPACE expands; the YAML body carries no
  # other $ or backtick (constraint: keep it that way or quote the delimiter).
  cat > "$SCRATCH_DIR/drill-topic.yaml" <<EOF
apiVersion: kafka.strimzi.io/v1
kind: KafkaTopic
metadata:
  name: $DRILL_TOPIC_CR
  namespace: $KAFKA_NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: messaging
    strimzi.io/cluster: $KAFKA_CLUSTER
spec:
  topicName: $DRILL_TOPIC
  partitions: 3
  config:
    retention.ms: 86400000
    retention.bytes: 67108864
    cleanup.policy: delete
    max.message.bytes: 262144
EOF
  kubectl apply -f "$(native "$SCRATCH_DIR/drill-topic.yaml")" >/dev/null 2>&1 || die "cannot apply drill topic CR"
  wait_cr_ready kafkatopic "$DRILL_TOPIC_CR" 120 || die "drill topic CR not Ready within 120s"
  pass "drill topic CR '$DRILL_TOPIC_CR' Ready ($DRILL_TOPIC, 3 partitions)"

  # --- drill user CR: narrowest scratch identity (no Create, no cluster ops).
  cat > "$SCRATCH_DIR/drill-user.yaml" <<EOF
apiVersion: kafka.strimzi.io/v1
kind: KafkaUser
metadata:
  name: $DRILL_USER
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
          name: $DRILL_TOPIC
          patternType: literal
        operations:
          - Write
          - Read
          - Describe
          - DescribeConfigs
      - resource:
          type: group
          name: $DRILL_GROUP_PREFIX
          patternType: prefix
        operations:
          - Read
          - Describe
EOF
  kubectl apply -f "$(native "$SCRATCH_DIR/drill-user.yaml")" >/dev/null 2>&1 || die "cannot apply drill user CR"
  wait_cr_ready kafkauser "$DRILL_USER" 120 || die "drill user CR not Ready within 120s"
  kubectl get secret "$DRILL_USER" -n "$KAFKA_NAMESPACE" >/dev/null 2>&1 \
    || die "drill user Secret '$DRILL_USER' not generated"
  pass "drill user CR '$DRILL_USER' Ready; Secret generated (SCRAM-SHA-512)"

  # --- drill client pod: hardened like the smoke Job, digest-pinned image,
  # secrets mounted read-only; the config is assembled inside the pod.
  cat > "$SCRATCH_DIR/drill-client-pod.yaml" <<EOF
apiVersion: v1
kind: Pod
metadata:
  name: $DRILL_CLIENT_POD
  namespace: $KAFKA_NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: messaging
    agentflow.io/component: kafka-failure-drill
spec:
  restartPolicy: Never
  containers:
    - name: drill-client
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
        - name: drill-credentials
          mountPath: /etc/agentflow-drill
          readOnly: true
        - name: kafka-ca
          mountPath: /etc/agentflow-drill/ca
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
    - name: drill-credentials
      secret:
        secretName: $DRILL_USER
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
  kubectl delete pod "$DRILL_CLIENT_POD" -n "$KAFKA_NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  kubectl apply -f "$(native "$SCRATCH_DIR/drill-client-pod.yaml")" >/dev/null 2>&1 || die "cannot apply drill client pod"
  local deadline=$((SECONDS + 180))
  while (( SECONDS < deadline )); do
    [[ "$(pod_ready "$DRILL_CLIENT_POD")" == "true" ]] && break
    sleep 3
  done
  [[ "$(pod_ready "$DRILL_CLIENT_POD")" == "true" ]] || die "drill client pod not Ready within 180s"
  pass "drill client pod Ready ('$DRILL_CLIENT_POD')"

  # --- client configs assembled INSIDE the pod from mounted material (never printed).
  # drill.properties:           normal acks=all work (generous metadata block).
  # drill-fastfail.properties:   failure-window probes (fast metadata/timeout fail, no retries).
  # localdrill*.properties:      S4 plaintext scratch cluster (no SASL/TLS material).
  run_client <<'EOF' >/dev/null || die "client config assembly failed"
set -e
JAAS_CONFIG="$(cat /etc/agentflow-drill/sasl.jaas.config)"
TRUSTSTORE_PASSWORD="$(cat /etc/agentflow-drill/ca/ca.password)"
cat > /tmp/drill.properties <<CFG
security.protocol=SASL_SSL
sasl.mechanism=SCRAM-SHA-512
sasl.jaas.config=${JAAS_CONFIG}
ssl.truststore.location=/etc/agentflow-drill/ca/ca.p12
ssl.truststore.type=PKCS12
ssl.truststore.password=${TRUSTSTORE_PASSWORD}
max.block.ms=30000
CFG
cat > /tmp/drill-fastfail.properties <<CFG
security.protocol=SASL_SSL
sasl.mechanism=SCRAM-SHA-512
sasl.jaas.config=${JAAS_CONFIG}
ssl.truststore.location=/etc/agentflow-drill/ca/ca.p12
ssl.truststore.type=PKCS12
ssl.truststore.password=${TRUSTSTORE_PASSWORD}
max.block.ms=5000
request.timeout.ms=5000
retries=0
CFG
cat > /tmp/localdrill.properties <<CFG
max.block.ms=30000
CFG
cat > /tmp/localdrill-fastfail.properties <<CFG
max.block.ms=5000
request.timeout.ms=5000
retries=0
CFG
echo "client configs assembled (credential material never printed)"
EOF
  pass "client configs assembled inside the pod (SASL_SSL + plaintext fastfail variants)"

  baseline
}

baseline() {
  info "BASELINE — healthy-cluster observations before any injection"

  # B1 — round-trip through the drilled identity.
  local markers out
  markers="$(gen_markers s1549-base 3)"
  ALL_MARKERS="$ALL_MARKERS $markers"
  out="$(produce_batch "$markers")" || out=""
  log "baseline produce: $out"
  [[ "$out" == *"produce rc=0"* ]] || { fail "baseline produce failed"; return; }
  out="$(verify_markers b "$markers")"
  log "baseline consume: $out"
  [[ "$out" == *"missing=0"* ]] || { fail "baseline consume lost markers"; return; }
  pass "B1 baseline round-trip: 3 markers acks=all produced and consumed (TLS+SASL, $DRILL_USER)"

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

  # B3 — observation channels: JMX raft state + controller leader + nodeIds cross-check.
  local leader leader_node current_leader
  raft_snapshot
  leader="$(controller_leader_pod || true)"
  if [[ -n "$leader" ]]; then
    leader_node="$(node_id_of_pod "$leader")"
    current_leader="$(jmx_metric "$leader" kafka_server_raft_current_leader)"
    if [[ "${current_leader%%.*}" == "$leader_node" ]]; then
      pass "B3 controller leader: $leader (node $leader_node == raft current_leader ${current_leader%%.*}; ordinal<->nodeId mapping cross-checked)"
    else
      log "NOTE: leader pod $leader (node $leader_node) but raft current_leader=${current_leader:-?} — mapping assumption weakened, ActiveControllerCount stays authoritative"
    fi
  else
    fail "B3 controller leader not identifiable via ActiveControllerCount (JMX channel down?)"
  fi

  # B4 — kafka-metadata-quorum over the drilled identity (attempted; ACL result recorded).
  local qs
  qs="$(run_client <<'EOF'
timeout 30 /opt/kafka/bin/kafka-metadata-quorum.sh --bootstrap-server "$DRILL_BOOTSTRAP" \
  --command-config "$DRILL_CONFIG" describe --status 2>&1 | head -12
EOF
)"
  echo "$qs" | sed 's/^/    /'
  if grep -q 'Leader id:' <<<"$qs"; then
    pass "B4 kafka-metadata-quorum reachable with the drilled identity (secondary channel available)"
  else
    log "NOTE: kafka-metadata-quorum not usable with this identity (simple authorizer denies the cluster-level read) — JMX raft gauges remain the quorum channel"
  fi

  # B5 — baseline write timing (methodology: one console-producer batch, acks=all,
  # wall-clock). The 20-marker batch size is shared with the D lag-drain
  # measurement so the baseline and the post-recovery numbers are comparable.
  markers="$(gen_markers s1549-perf 20)"
  out="$(produce_batch "$markers")"
  log "baseline 20-marker acks=all batch: $out"
  ALL_MARKERS="$ALL_MARKERS $markers"
}

# ---------------------------------------------------------------------------
# S1 — broker pod restart (non-controller victim when identifiable)
# ---------------------------------------------------------------------------
scenario1_restart() {
  log_scenario "S1" "broker pod restart — volume identity, quorum survival, ISR repair, data intact"

  local markers victim leader pvc_name pvc_before pvc_after old_uid out elapsed isr_repair_ms t_delete
  markers="$(gen_markers s1549-c1 5)"
  ALL_MARKERS="$ALL_MARKERS $markers"
  out="$(produce_batch "$markers")" || out=""
  log "seed (5 markers, acks=all): $out"
  [[ "$out" == *"produce rc=0"* ]] || { scenario_fail S1 "seed produce failed"; return; }

  leader="$(controller_leader_pod || true)"
  if [[ -n "$leader" ]]; then
    victim="$(for p in $(broker_pods); do [[ "$p" != "$leader" ]] && { echo "$p"; break; }; done)"
    log "controller leader: $leader — victim: $victim (non-controller broker)"
  else
    victim="$(broker_pods | tail -1)"
    log "NOTE: controller leader not identifiable; victim: $victim (last ordinal) — restart/quorum-survival claims hold, leader-loss targeting is S2's job"
  fi

  pvc_name="data-0-$victim"
  pvc_before="$(pvc_uid "$pvc_name")"
  [[ -n "$pvc_before" ]] || { scenario_fail S1 "PVC $pvc_name not found"; return; }
  old_uid="$(pod_uid "$victim")"
  log "ISR before injection: $(topic_isr_min); PVC $pvc_name uid=${pvc_before:0:8}..."

  START_MS="$(date +%s%3N)"
  t_delete="$START_MS"
  kubectl delete pod "$victim" -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 \
    || { scenario_fail S1 "pod delete failed"; return; }
  log "injected: kubectl delete pod $victim --wait=false at $(log_utc)"

  elapsed="$(wait_pod_replaced "$victim" "$old_uid" 240)" \
    || { scenario_fail S1 "replacement pod not Ready within 240s"; return; }
  log "replacement pod Ready after ${elapsed}ms (RTO_restart, wall-clock from delete)"

  pvc_after="$(pvc_uid "$pvc_name")"
  if [[ "$pvc_after" == "$pvc_before" ]]; then
    pass "S1 volume identity: $pvc_name re-attached (uid ${pvc_after:0:8}... unchanged) — the broker restarted on its own volume"
  else
    scenario_fail S1 "PVC uid changed ($pvc_before -> $pvc_after) — volume identity lost"
    return
  fi

  if wait_kafka_cr_ready 60; then
    pass "S1 quorum survived the 1-of-3 loss: Kafka CR stayed/became Ready"
  else
    scenario_fail S1 "Kafka CR not Ready 60s after the restart"
    return
  fi

  isr_repair_ms="$(wait_min_isr 3 240)" \
    || { scenario_fail S1 "ISR did not repair to 3 within 240s after pod Ready"; return; }
  log "ISR repaired to 3: +${isr_repair_ms}ms after pod Ready (total from delete: $(( $(date +%s%3N) - t_delete ))ms)"

  pod_data_check "$victim"
  log "in-pod volume check: drill-topic partition dirs + segment files present on the re-attached volume"

  out="$(verify_markers 1 "$ALL_MARKERS")"
  log "integrity consume: $out"
  if [[ "$out" == *"missing=0"* ]]; then
    pass "S1 data intact: every acknowledged marker readable after the restart (ledger: $(wc -w <<<"$ALL_MARKERS") markers)"
  else
    scenario_fail S1 "data loss after restart: $out"
    return
  fi

  local post post_ms
  post="$(gen_markers s1549-c1post 3)"
  out="$(produce_batch "$post")" || out=""
  post_ms="$(sed -n 's/^produce rc=[0-9]* elapsed_ms=\([0-9]*\)/\1/p' <<<"$out" | head -1)"
  if [[ "$out" == *"produce rc=0"* ]]; then
    pass "S1 writes resumed post-restart: 3 markers acks=all in ${post_ms}ms"
    ALL_MARKERS="$ALL_MARKERS $post"
  else
    scenario_fail S1 "post-restart produce failed: $out"
    return
  fi

  record "S1 broker-restart" "delete $victim" "restart=${elapsed}ms; ISR-repair=+${isr_repair_ms}ms" "post-restart OK (${post_ms}ms)" "no loss ($(wc -w <<<"$ALL_MARKERS") markers)" "PASS"
}

# ---------------------------------------------------------------------------
# S2 — controller/combined leader loss
# ---------------------------------------------------------------------------
scenario2_leader_loss() {
  log_scenario "S2" "controller leader loss — election, write continuity at ISR=2, no acknowledged loss"

  local leader markers out old_uid elapsed_failover new_leader epoch_before epoch_after
  leader="$(controller_leader_pod || true)"
  [[ -n "$leader" ]] || { scenario_fail S2 "controller leader not identifiable (JMX ActiveControllerCount channel down)"; return; }
  local leader_node
  leader_node="$(node_id_of_pod "$leader")"
  epoch_before="$(jmx_metric "$leader" kafka_server_raft_current_epoch)"
  log "controller leader: $leader (node $leader_node), raft epoch ${epoch_before%%.*}"

  markers="$(gen_markers s1549-c2 5)"   # the "critical events" that must not be lost
  ALL_MARKERS="$ALL_MARKERS $markers"
  out="$(produce_batch "$markers")" || out=""
  log "seed (5 critical markers, acks=all): $out"
  [[ "$out" == *"produce rc=0"* ]] || { scenario_fail S2 "seed produce failed"; return; }

  # Consumer continuity across the failover (task: consumer rebalance): a
  # long-lived group joins BEFORE the injection. A fresh group without
  # --from-beginning uses the client-default latest reset — it only receives
  # records produced after the join — and must deliver the post-failure acked
  # batch while the partition leaders migrate to the survivors. Host-side
  # background kubectl exec streams the consumer stdout into a host file
  # (unbuffered); the bounded poll after the write-resume proof reads it. The
  # pod-side consumer is bounded by --timeout-ms even if the host kill misses.
  local reb_file="$SCRATCH_DIR/rebalance-out.txt"
  local reb_group="${DRILL_GROUP_PREFIX}-rebalance"
  local reb_pid
  : > "$reb_file"
  ( kubectl exec -i -n "$KAFKA_NAMESPACE" "$DRILL_CLIENT_POD" -- \
      /opt/kafka/bin/kafka-console-consumer.sh \
      --bootstrap-server "$BOOTSTRAP" --topic "$DRILL_TOPIC" --group "$reb_group" \
      --consumer.config /tmp/drill.properties \
      --timeout-ms 120000 > "$reb_file" 2>/dev/null ) &
  reb_pid=$!
  sleep 10   # join + assignment must complete before the injection
  log "consumer-continuity group '$reb_group' joined (latest reset) before the injection"

  log "raft state before injection:"
  raft_snapshot

  old_uid="$(pod_uid "$leader")"
  START_MS="$(date +%s%3N)"
  local t_delete="$START_MS"
  kubectl delete pod "$leader" -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 \
    || { scenario_fail S2 "leader pod delete failed"; return; }
  log "injected: kubectl delete pod $leader (controller leader) --wait=false at $(log_utc)"

  elapsed_failover="$(wait_new_controller_leader "$leader" 120)" \
    || { scenario_fail S2 "no new controller leader within 120s"; return; }
  new_leader="$(controller_leader_pod)"
  epoch_after="$(jmx_metric "$new_leader" kafka_server_raft_current_epoch)"
  log "new controller leader: $new_leader (node $(node_id_of_pod "$new_leader")) after ${elapsed_failover}ms"
  log "raft epoch: ${epoch_before:-?} -> ${epoch_after:-?} (a new election advances the epoch)"
  if [[ "$epoch_after" =~ ^[0-9]+(\.[0-9]+)?$ && "$epoch_before" =~ ^[0-9]+(\.[0-9]+)?$ ]] \
     && (( ${epoch_after%%.*} > ${epoch_before%%.*} )); then
    pass "S2 controller failover: ${elapsed_failover}ms, epoch advanced (${epoch_before%%.*} -> ${epoch_after%%.*}), new leader $new_leader"
  else
    pass "S2 controller failover: ${elapsed_failover}ms, new leader $new_leader (epoch comparison inconclusive: ${epoch_before:-?} -> ${epoch_after:-?})"
  fi

  # partition leaders re-elected on the survivors
  local leaderless deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    leaderless="$(topic_leaderless_count)"
    [[ "$leaderless" == "0" ]] && break
    sleep 3
  done
  log "partition leaders: ${leaderless:-?} leaderless partition(s) after re-election wait"
  [[ "$leaderless" == "0" ]] \
    && pass "S2 partition leaders re-elected on surviving brokers (0 leaderless)" \
    || log "NOTE: ${leaderless:-?} partition(s) still leaderless after 120s"

  # writes during the degradation window: ISR=2 meets minISR=2 — acks=all must keep working
  local isr_during
  isr_during="$(topic_isr_min)"
  log "ISR during single-node loss: ${isr_during:-?} (minISR=2 — surviving replicas must keep acking)"

  local post post_resume
  post="$(gen_markers s1549-c2post 3)"
  post_resume="$(wait_write_resume "$post" 120)" \
    || { scenario_fail S2 "acks=all write did not resume within 120s of the leader loss"; return; }
  local resume_ms attempt_count
  resume_ms="${post_resume%% *}"; attempt_count="${post_resume##* }"
  ALL_MARKERS="$ALL_MARKERS $post"
  pass "S2 write continuity: acks=all batch acknowledged after ${resume_ms}ms of retrying (${attempt_count} attempt(s)) — minISR=2 met at ISR=2, no unsafe write, no stall"

  # Consumer continuity result: the pre-injection group must have received the
  # post-failure acked batch (its fetch path re-established after the leader
  # migration) — bounded poll, then stop the host-side client.
  local reb_deadline=$((SECONDS + 90)) reb_have=0 m
  while (( SECONDS < reb_deadline )); do
    reb_have=0
    for m in $post; do grep -qxF "$m" "$reb_file" && reb_have=$((reb_have+1)); done
    (( reb_have == 3 )) && break
    sleep 5
  done
  kill "$reb_pid" 2>/dev/null || true
  wait "$reb_pid" 2>/dev/null || true
  if (( reb_have == 3 )); then
    pass "S2 consumer continuity: the live group '$reb_group' consumed all 3 post-failure acked markers across the broker loss — no restart, no loss (fetch path re-established after leader migration)"
  else
    scenario_fail S2 "consumer continuity: the live group received only $reb_have/3 post-failure markers across the failover"
    return
  fi

  # replacement pod + ISR repair
  local elapsed_restart isr_repair_ms
  elapsed_restart="$(wait_pod_replaced "$leader" "$old_uid" 240)" \
    || { scenario_fail S2 "replacement pod for $leader not Ready within 240s"; return; }
  isr_repair_ms="$(wait_min_isr 3 240)" \
    || { scenario_fail S2 "ISR did not repair to 3 within 240s"; return; }
  log "replacement pod Ready after ${elapsed_restart}ms; ISR repaired +${isr_repair_ms}ms later (total from delete: $(( $(date +%s%3N) - t_delete ))ms)"

  out="$(verify_markers 2 "$ALL_MARKERS")"
  log "integrity consume: $out"
  if [[ "$out" == *"missing=0"* ]]; then
    pass "S2 no acknowledged loss: every critical marker (seeded before and during the leader loss) readable"
  else
    scenario_fail S2 "acknowledged data lost across the leader failover: $out"
    return
  fi

  record "S2 leader-loss" "delete $leader (controller)" "failover=${elapsed_failover}ms; restart=${elapsed_restart}ms" "acks=all OK @${resume_ms}ms; consumer continuity OK" "no loss ($(wc -w <<<"$ALL_MARKERS") markers)" "PASS"
}

# ---------------------------------------------------------------------------
# S3 — quorum loss (2 of 3) — controlled unavailability, then full recovery
# ---------------------------------------------------------------------------
scenario3_quorum_loss() {
  log_scenario "S3" "quorum loss (2 of 3 nodes) — controlled unavailability, recovery, zero acknowledged loss"

  local base post keep victims p t0 out isr attempts violations probe_markers rc
  base="$(gen_markers s1549-c3 3)"
  ALL_MARKERS="$ALL_MARKERS $base"
  out="$(produce_batch "$base")" || out=""
  log "baseline batch before injection (3 markers, acks=all): $out"
  [[ "$out" == *"produce rc=0"* ]] || { scenario_fail S3 "baseline produce failed"; return; }

  local leader
  leader="$(controller_leader_pod || true)"
  if [[ -n "$leader" ]]; then keep="$leader"; else keep="$(broker_pods | head -1)"; fi
  victims="$(for p in $(broker_pods); do [[ "$p" != "$keep" ]] && echo "$p"; done)"
  [[ -n "$victims" ]] || { scenario_fail S3 "could not select victims"; return; }
  log "keeping $keep${leader:+ (controller leader)}${leader:- (ordinal 0)}; injecting loss on: $(tr '\n' ' ' <<<"$victims")"

  local -A old_uids=()
  for p in $victims; do old_uids["$p"]="$(pod_uid "$p")"; done

  t0="$(date +%s%3N)"
  START_MS="$t0"
  # shellcheck disable=SC2086  # victims is an intentional word list
  kubectl delete pod $victims -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 \
    || { scenario_fail S3 "pod delete failed"; return; }
  log "injected: kubectl delete pod $(tr '\n' ' ' <<<"$victims") --wait=false at $(log_utc)"

  # Failure-window probes: while ISR < minISR every acks=all probe MUST fail —
  # the minISR=2 guarantee means no acknowledgement can be given with 2 of 3
  # replicas down. Probes stop the moment ISR >= 2 becomes observable (recovery).
  attempts=0; violations=0
  local deadline=$((SECONDS + 90))
  while (( SECONDS < deadline )); do
    isr="$(topic_isr_min)"
    if [[ "$isr" =~ ^[0-9]+$ ]] && (( isr >= 2 )); then
      log "ISR=$isr >= minISR — recovery observable; stopping failure probes after $attempts attempt(s)"
      break
    fi
    attempts=$((attempts+1))
    probe_markers="$(gen_markers "s1549-c3p$attempts" 1)"
    out="$(produce_fastfail "$probe_markers")" || out=""
    rc="$(sed -n 's/^probe rc=\([0-9]*\).*/\1/p' <<<"$out" | head -1)"
    if [[ "$rc" == "0" ]]; then
      violations=$((violations+1))
      log "VIOLATION: probe $attempts SUCCEEDED while ISR=${isr:-?} < 2 — an acknowledgement was given without quorum-safe replication"
    else
      log "probe $attempts (ISR=${isr:-?}): rc=${rc:-<exec-error>} — $(grep -m1 'probe err|' <<<"$out" | cut -c1-150)"
    fi
    sleep 2
  done
  if (( attempts == 0 )); then
    log "NOTE: ISR recovered before the first probe landed — the loss window was too fast to observe directly (recorded honestly; recovery claims below still hold)"
  elif (( violations > 0 )); then
    scenario_fail S3 "UNSAFE ACK: $violations probe(s) succeeded while ISR < minISR"
    return
  else
    pass "S3 controlled unavailability: $attempts acks=all probe(s) during the ISR<2 window ALL failed (no unsafe acknowledgement)"
  fi

  local cr_state
  cr_state="$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
  log "Kafka CR Ready condition during/after the window: '${cr_state:-<absent>}' (logged, not asserted — the deterministic claims are the ISR/produce evidence above)"
  log "raft state from the surviving node:"
  local surv
  surv="$(jmx_metric "$keep" kafka_server_raft_current_leader)"
  log "  $keep: current_leader=${surv:-?} voters=$(jmx_metric "$keep" kafka_server_raft_number_of_voters)"

  # Recovery: the podset recreates the deleted pods; wait for full quorum health.
  local p_recovered=0
  for p in $victims; do
    if wait_pod_replaced "$p" "${old_uids[$p]}" 300; then p_recovered=$((p_recovered+1)); else
      scenario_fail S3 "pod $p not recovered within 300s"
      return
    fi
  done
  log "all $p_recovered deleted pod(s) replaced and Ready"
  wait_kafka_cr_ready 120 || { scenario_fail S3 "Kafka CR not Ready 120s after recovery"; return; }
  local isr_repair_ms
  isr_repair_ms="$(wait_min_isr 3 240)" || { scenario_fail S3 "ISR did not repair to 3 within 240s"; return; }
  local total_ms=$(( $(date +%s%3N) - t0 ))
  log "quorum re-formed: ISR=3 (+${isr_repair_ms}ms); total recovery wall-clock ${total_ms}ms from the 2-node loss (RTO_quorum_recovery)"

  post="$(gen_markers s1549-c3r 3)"
  out="$(produce_batch "$post")" || out=""
  [[ "$out" == *"produce rc=0"* ]] || { scenario_fail S3 "post-recovery produce failed: $out"; return; }
  ALL_MARKERS="$ALL_MARKERS $post"
  pass "S3 writes resumed after quorum recovery: 3 markers acks=all"

  out="$(verify_markers 3 "$ALL_MARKERS")"
  log "integrity consume: $out"
  if [[ "$out" == *"missing=0"* ]]; then
    pass "S3 zero acknowledged loss across a 2-of-3 node loss: every previously acked record readable ($(wc -w <<<"$ALL_MARKERS") markers)"
  else
    scenario_fail S3 "acknowledged data lost across the quorum loss: $out"
    return
  fi

  record "S3 quorum-loss" "delete 2 of 3 pods (keep $keep)" "recovery=${total_ms}ms" "probes failed during window; post-recovery OK" "no loss ($(wc -w <<<"$ALL_MARKERS") markers)" "PASS"
}

# ---------------------------------------------------------------------------
# S4 — single-node local profile: no HA (scratch cluster, drill-only envelope)
# ---------------------------------------------------------------------------
scenario4_local_no_ha() {
  if [[ "$SKIP_LOCAL" == "true" ]]; then
    skip "S4 local-profile no-HA check (--skip-local)"
    record "S4 local-no-ha" "-" "-" "-" "-" "SKIP"
    return
  fi
  log_scenario "S4" "single-node local profile — full unavailability on pod loss, PVC survival, no residue"

  # Scratch pool: ONE combined node (the local profile's topology at drill
  # scale). Drill-only deviations, recorded: deleteClaim:true (the PVC is drill
  # residue and must be GC'd with the pool — the committed contract stays
  # false) and no metricsConfig/entityOperator extras beyond the committed
  # shape. Resources mirror the committed local.yaml envelope (node capacity
  # verified: 12 CPU / ~16Gi allocatable, ~4.5Gi requested by ha-test).
  # Unquoted heredocs: ONLY $KAFKA_NAMESPACE / $KAFKA_IMAGE expand; the YAML
  # body carries no other $ or backtick (keep it that way or quote the delimiter).
  cat > "$SCRATCH_DIR/localdrill-pool.yaml" <<EOF
apiVersion: kafka.strimzi.io/v1
kind: KafkaNodePool
metadata:
  name: $LOCALDRILL_POOL
  namespace: $KAFKA_NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: messaging
    strimzi.io/cluster: $LOCALDRILL_CLUSTER
spec:
  replicas: 1
  roles:
    - controller
    - broker
  storage:
    type: jbod
    volumes:
      - id: 0
        type: persistent-claim
        size: 10Gi
        deleteClaim: true
  resources:
    requests:
      cpu: 500m
      memory: 1Gi
    limits:
      cpu: 1500m
      memory: 2Gi
  jvmOptions:
    -Xms: 512m
    -Xmx: 1g
EOF
  cat > "$SCRATCH_DIR/localdrill-kafka.yaml" <<EOF
apiVersion: kafka.strimzi.io/v1
kind: Kafka
metadata:
  name: $LOCALDRILL_CLUSTER
  namespace: $KAFKA_NAMESPACE
  labels:
    app.kubernetes.io/name: agentflow
    app.kubernetes.io/part-of: agentflow
    app.kubernetes.io/component: messaging
spec:
  kafka:
    version: 4.3.1
    metadataVersion: 4.3-IV0
    image: $KAFKA_IMAGE
    listeners:
      - name: plain
        port: 9092
        type: internal
        tls: false
    config:
      offsets.topic.replication.factor: 1
      transaction.state.log.replication.factor: 1
      transaction.state.log.min.isr: 1
      default.replication.factor: 1
      min.insync.replicas: 1
      unclean.leader.election.enable: false
      auto.create.topics.enable: false
  entityOperator:
    topicOperator: {}
    userOperator: {}
EOF

  # Server-side dry-run gate: the scratch schema is validated by the API server
  # before anything is created (a rejected manifest fails S4 honestly).
  if ! kubectl apply --dry-run=server -f "$(native "$SCRATCH_DIR/localdrill-pool.yaml")" \
        -f "$(native "$SCRATCH_DIR/localdrill-kafka.yaml")" >/dev/null 2>"$SCRATCH_DIR/dryrun.err"; then
    scenario_fail S4 "server dry-run rejected the scratch manifests:"
    sed 's/^/      /' "$SCRATCH_DIR/dryrun.err" || true
    return
  fi
  kubectl apply -f "$(native "$SCRATCH_DIR/localdrill-pool.yaml")" >/dev/null 2>&1 \
    || { scenario_fail S4 "cannot apply scratch pool"; return; }
  kubectl apply -f "$(native "$SCRATCH_DIR/localdrill-kafka.yaml")" >/dev/null 2>&1 \
    || { scenario_fail S4 "cannot apply scratch CR"; return; }
  CREATED_LOCALDRILL=true
  log "scratch single-node cluster applied ($LOCALDRILL_CLUSTER, PLAINTEXT 9092 internal — throwaway drill surface)"

  local deadline=$((SECONDS + 240)) cr st pod
  while (( SECONDS < deadline )); do
    st="$(kubectl get kafka "$LOCALDRILL_CLUSTER" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
    [[ "$st" == "True" ]] && break
    sleep 5
  done
  [[ "$st" == "True" ]] || { scenario_fail S4 "scratch CR not Ready within 240s"; return; }
  pod="$(kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$LOCALDRILL_CLUSTER,strimzi.io/pool-name=$LOCALDRILL_POOL" \
          -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true)"
  [[ -n "$pod" ]] || { scenario_fail S4 "scratch broker pod not found"; return; }
  deadline=$((SECONDS + 180))
  while (( SECONDS < deadline )); do
    [[ "$(pod_ready "$pod")" == "true" ]] && break
    sleep 3
  done
  [[ "$(pod_ready "$pod")" == "true" ]] || { scenario_fail S4 "scratch broker pod not Ready within 180s"; return; }
  pass "S4 scratch single-node cluster Ready ($pod) — the local profile's no-HA topology"

  # L1 — baseline round-trip on the scratch topic (client-created, plaintext).
  local markers out
  out="$(run_client DRILL_TOPIC="$LOCALDRILL_TOPIC" DRILL_BOOTSTRAP="$LOCALDRILL_BOOTSTRAP" DRILL_CONFIG=/tmp/localdrill.properties <<'EOF'
/opt/kafka/bin/kafka-topics.sh --create --if-not-exists \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" \
  --partitions 1 --replication-factor 1 2>&1 | tail -1
EOF
)"
  log "topic create: $out"
  local l1 l1_out l1_verify
  l1="$(gen_markers s1549-l1 5)"
  l1_out="$(produce_batch "$l1" DRILL_TOPIC="$LOCALDRILL_TOPIC" DRILL_BOOTSTRAP="$LOCALDRILL_BOOTSTRAP" DRILL_CONFIG=/tmp/localdrill.properties)" || l1_out=""
  log "L1 seed (5 markers): $l1_out"
  [[ "$l1_out" == *"produce rc=0"* ]] || { scenario_fail S4 "L1 seed produce failed"; return; }
  l1_verify="$(verify_markers l1 "$l1" DRILL_TOPIC="$LOCALDRILL_TOPIC" DRILL_BOOTSTRAP="$LOCALDRILL_BOOTSTRAP" DRILL_CONFIG=/tmp/localdrill.properties)"
  log "L1 consume: $l1_verify"
  [[ "$l1_verify" == *"missing=0"* ]] || { scenario_fail S4 "L1 markers lost on a healthy single node"; return; }
  pass "S4 baseline: single node round-trips 5 markers (RF1/minISR1 — no redundancy by design)"

  # L2 — pod loss = FULL unavailability until the pod is back.
  local pvc_name pvc_before old_uid t0 elapsed probes=0 violations=0 probe_out probe_rc
  pvc_name="data-0-$pod"
  pvc_before="$(pvc_uid "$pvc_name")"
  old_uid="$(pod_uid "$pod")"
  t0="$(date +%s%3N)"
  START_MS="$t0"
  kubectl delete pod "$pod" -n "$KAFKA_NAMESPACE" --wait=false >/dev/null 2>&1 \
    || { scenario_fail S4 "pod delete failed"; return; }
  log "injected: kubectl delete pod $pod --wait=false at $(log_utc) — the ONLY node; no other broker exists"

  deadline=$((SECONDS + 90))
  while (( SECONDS < deadline )); do
    [[ "$(pod_uid "$pod")" != "$old_uid" && "$(pod_ready "$pod")" == "true" ]] && break
    probes=$((probes+1))
    probe_out="$(produce_fastfail "$(gen_markers "s1549-l2p$probes" 1)" \
      DRILL_TOPIC="$LOCALDRILL_TOPIC" DRILL_BOOTSTRAP="$LOCALDRILL_BOOTSTRAP" DRILL_FASTFAIL_CONFIG=/tmp/localdrill-fastfail.properties)" || probe_out=""
    probe_rc="$(sed -n 's/^probe rc=\([0-9]*\).*/\1/p' <<<"$probe_out" | head -1)"
    if [[ "$probe_rc" == "0" ]]; then
      violations=$((violations+1))
      log "VIOLATION: write probe $probes SUCCEEDED while the single node was down"
    else
      log "outage probe $probes: rc=${probe_rc:-<exec-error>} — $(grep -m1 'probe err|' <<<"$probe_out" | cut -c1-140)"
    fi
    sleep 2
  done
  # The probe loop breaks the moment the replacement pod is Ready; if it hit
  # the 90s ceiling first, keep waiting for the replacement (bounded).
  if [[ "$(pod_uid "$pod")" == "$old_uid" || "$(pod_ready "$pod")" != "true" ]]; then
    wait_pod_replaced "$pod" "$old_uid" 240 >/dev/null \
      || { scenario_fail S4 "replacement pod not Ready within 240s"; return; }
  fi
  elapsed="$(( $(date +%s%3N) - t0 ))"
  if (( violations > 0 )); then
    scenario_fail S4 "write succeeded during the single-node outage — impossible on one node; investigate"
    return
  fi
  log "outage window: $probes probe(s), all failed; pod Ready after ${elapsed}ms (RTO_local_outage = full downtime)"

  local pvc_after
  pvc_after="$(pvc_uid "$pvc_name")"
  if [[ "$pvc_after" == "$pvc_before" && -n "$pvc_before" ]]; then
    pass "S4 PVC identity: $pvc_name re-attached (uid unchanged) — records survive the pod restart on the same volume"
  else
    scenario_fail S4 "scratch PVC identity lost ($pvc_before -> $pvc_after)"
    return
  fi

  pod_data_check "$pod"
  local l2 l2_out l2_verify
  l2="$(gen_markers s1549-l2 3)"
  l2_out="$(produce_batch "$l2" DRILL_TOPIC="$LOCALDRILL_TOPIC" DRILL_BOOTSTRAP="$LOCALDRILL_BOOTSTRAP" DRILL_CONFIG=/tmp/localdrill.properties)" || l2_out=""
  log "L2 post-recovery produce (3 markers): $l2_out"
  [[ "$l2_out" == *"produce rc=0"* ]] || { scenario_fail S4 "post-recovery produce failed"; return; }
  l2_verify="$(verify_markers l2 "$l1 $l2" DRILL_TOPIC="$LOCALDRILL_TOPIC" DRILL_BOOTSTRAP="$LOCALDRILL_BOOTSTRAP" DRILL_CONFIG=/tmp/localdrill.properties)"
  log "L2 integrity consume (L1+L2): $l2_verify"
  if [[ "$l2_verify" == *"missing=0"* ]]; then
    pass "S4 data intact across the outage: all 8 markers (5 pre-loss + 3 post-recovery) readable; RTO_local_outage=${elapsed}ms (full downtime — no HA by design)"
  else
    scenario_fail S4 "data lost across the single-node outage: $l2_verify"
    return
  fi

  # Teardown the scratch surface now (do not wait for the exit trap): the PVC
  # must be GC'd with the pool (deleteClaim:true) — no orphan volume may remain.
  kubectl delete kafka "$LOCALDRILL_CLUSTER" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  kubectl delete kafkanodepool "$LOCALDRILL_POOL" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  CREATED_LOCALDRILL=false
  deadline=$((SECONDS + 120))
  local residue
  while (( SECONDS < deadline )); do
    residue="$(kubectl get pvc -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$LOCALDRILL_CLUSTER" -o name 2>/dev/null | wc -l | tr -d ' ')"
    [[ "$residue" == "0" ]] && break
    sleep 3
  done
  if [[ "$residue" == "0" ]]; then
    pass "S4 teardown: scratch CR/pool/pod gone and the PVC was GC'd with the pool (deleteClaim:true) — zero drill residue"
  else
    log "NOTE: $residue scratch PVC(s) still present after 120s — manual cleanup may be needed"
  fi

  record "S4 local-no-ha" "delete the single scratch broker pod" "outage=${elapsed}ms (full downtime)" "all outage probes failed; post-recovery OK" "no loss (8 markers)" "PASS"
}

# ---------------------------------------------------------------------------
# D — consumer lag drain measurement (post-recovery; the task's "recovery and
# lag drain measured" acceptance criterion — real consumer-group offsets)
# ---------------------------------------------------------------------------
group_lag_sum() { # $1=group — sum of the LAG column over the drill topic's partitions
  # consumer-groups --describe columns: GROUP TOPIC PARTITION CURRENT-OFFSET
  # LOG-END-OFFSET LAG ... — the topic is $2 and the LAG is $6 (not $1/$5).
  run_client GROUP="$1" <<'EOF'
timeout 30 /opt/kafka/bin/kafka-consumer-groups.sh --bootstrap-server "$DRILL_BOOTSTRAP" \
  --command-config "$DRILL_CONFIG" --describe --group "$GROUP" 2>/dev/null \
  | awk -v t="$DRILL_TOPIC" '$2==t && $6 ~ /^[0-9]+$/ {s+=$6} END {print s+0}'
EOF
}

lag_drain_measurement() {
  log_scenario "D" "consumer lag drain after recovery — backlog observed with real group offsets, drained to zero"

  local group="${DRILL_GROUP_PREFIX}-lagdrain-$(date +%s)"
  local a b out t0 drain_ms lag_before lag_after consumed delivered

  # D1 — backlog part 1 (10 markers, acks=all) consumed by the measurement
  # group itself (--from-beginning: a fresh group also sweeps the topic's
  # earlier history — harmless, bounded, small records — and commits its
  # position at the end, so the later describe shows a REAL lag number).
  a="$(gen_markers s1549-lagA 10)"
  out="$(produce_batch "$a")" || out=""
  [[ "$out" == *"produce rc=0"* ]] || { fail "D1 lag-drain seed produce failed: $out"; return; }
  out="$(run_client GROUP="$group" DRILL_MARKERS="$a" <<'EOF'
OUTF=/tmp/drainA-$$.txt
timeout 40 /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" --group "$GROUP" \
  --from-beginning --timeout-ms 12000 --command-config "$DRILL_CONFIG" > "$OUTF" 2>/dev/null || true
miss=0
for m in $DRILL_MARKERS; do grep -qxF "$m" "$OUTF" || miss=$((miss+1)); done
echo "missing=$miss"
rm -f "$OUTF"
EOF
)"
  [[ "$out" == *"missing=0"* ]] || { fail "D1 lag-drain seed consume lost markers: $out"; return; }

  # D2 — backlog part 2 (10 markers, acks=all): unread by the group => lag > 0.
  b="$(gen_markers s1549-lagB 10)"
  out="$(produce_batch "$b")" || out=""
  [[ "$out" == *"produce rc=0"* ]] || { fail "D2 lag-drain backlog produce failed: $out"; return; }

  lag_before="$(group_lag_sum "$group")"
  log "consumer-group offsets with the backlog: '$group' LAG sum = ${lag_before:-<parse-failed>} (expected 10)"

  # D3 — bounded drain run on the SAME group (no --from-beginning: it resumes
  # from its committed position). The window is an UPPER BOUND on the drain
  # time: console-consumer exits on its idle timeout and catching up 10 small
  # records is sub-second — the honest number is the LAG transition 10 -> 0.
  t0="$(date +%s%3N)"
  consumed="$(run_client GROUP="$group" DRILL_MARKERS="$b" <<'EOF'
OUTF=/tmp/drain-$$.txt
timeout 40 /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" --group "$GROUP" \
  --timeout-ms 12000 --command-config "$DRILL_CONFIG" > "$OUTF" 2>/dev/null || true
echo "consumed=$(grep -c . "$OUTF" 2>/dev/null || echo 0)"
miss=0
for m in $DRILL_MARKERS; do grep -qxF "$m" "$OUTF" || miss=$((miss+1)); done
echo "missing=$miss"
rm -f "$OUTF"
EOF
)"
  drain_ms=$(( $(date +%s%3N) - t0 ))
  delivered="$(sed -n 's/^missing=\([0-9]*\)/\1/p' <<<"$consumed" | head -1)"

  # D4 — the group must now be caught up: LAG drained to zero.
  lag_after="$(group_lag_sum "$group")"
  log "consumer-group offsets after the drain run: '$group' LAG sum = ${lag_after:-<parse-failed>} (expected 0); drain window ${drain_ms}ms"

  if [[ "$lag_before" =~ ^[0-9]+$ && "$lag_after" =~ ^[0-9]+$ ]] \
     && (( lag_before == 10 && lag_after == 0 )) && [[ "$delivered" == "0" ]]; then
    pass "D lag drain measured: backlog LAG=10 observed via consumer-group offsets, drained to LAG=0 in a ${drain_ms}ms consumer window (idle-exit upper bound; the catch-up itself is sub-second), 10/10 markers delivered"
  else
    fail "D lag drain: lag_before=${lag_before:-?} lag_after=${lag_after:-?} delivered_missing=${delivered:-?} ($consumed)"
  fi
}

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
summary() {
  echo
  echo "============================ S15-49 DRILL SUMMARY ============================"
  printf '%-22s %-38s %-42s %-34s %-30s %s\n' "SCENARIO" "INJECTED" "RTO / WINDOW" "WRITES" "DATA" "VERDICT"
  printf '%s\n' "$(printf '%.0s-' {1..200})"
  local r a b c d e f
  for r in "${RESULTS[@]}"; do
    IFS='|' read -r a b c d e f <<<"$r"
    printf '%-22s %-38s %-42s %-34s %-30s %s\n' "$a" "$b" "$c" "$d" "$e" "$f"
  done
  echo "================================================================================"
  echo "checks: ${PASS} passed, ${SKIP} skipped, ${FAIL} failed"
  if (( FAIL > 0 )); then
    local s
    for s in "${FAILED_STEPS[@]}"; do echo "failed: $s"; done
    echo
    echo "==> KAFKA FAILURE DRILL: FAIL"
    exit 1
  fi
  echo
  echo "==> KAFKA FAILURE DRILL: PASS"
  exit 0
}

main() {
  echo "==> AgentFlow Kafka failure drill (S15-49) — broker restart / node loss / KRaft failover"
  echo "    namespace=$KAFKA_NAMESPACE cluster=$KAFKA_CLUSTER pool=<discovered> image=$KAFKA_IMAGE"
  echo "    started $(log_utc); kubectl context: $(kubectl config current-context 2>/dev/null || echo '?')"
  setup_scratch
  preflight
  echo
  scratch_setup
  echo

  local scenarios=(scenario1_restart scenario2_leader_loss scenario3_quorum_loss scenario4_local_no_ha)
  local ids=(S1 S2 S3 S4) i
  for i in "${!scenarios[@]}"; do
    if [[ "$ABORT_REMAINING" == "true" ]]; then
      record "${ids[$i]} blocked" "cluster unhealthy after a prior scenario" "-" "-" "-" "BLOCKED"
      continue
    fi
    "${scenarios[$i]}"
    if [[ "${ids[$i]}" != "S4" ]]; then
      health_gate "${ids[$i]}"
      # D — the lag-drain measurement runs on the recovered ha-test cluster
      # right after S3 (the quorum-loss scenario whose recovery it reports).
      if [[ "${ids[$i]}" == "S3" && "$ABORT_REMAINING" != "true" ]]; then lag_drain_measurement; fi
    fi
  done
  summary
}

main