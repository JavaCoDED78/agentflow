#!/usr/bin/env bash
#
# Kafka provisioning + publish/consume smoke gate for Kubernetes (S15-48).
#
# The Kafka-side promotion gate: it blocks an AgentFlow release when the Kafka
# cluster is not Ready, the declared topics/users are not provisioned, or the
# publish/consume path does not work. Two gates, run in order:
#
#   GATE A — provisioning readiness (read-only kubectl probes):
#     A1  Strimzi CRDs (kafkas / kafkanodepools / kafkatopics / kafkausers) Established
#     A2  Strimzi cluster operator Deployment Ready (strimzi-system)
#     A3  Kafka CR Ready (status.conditions[Ready] == True)
#     A4  every KafkaNodePool runs spec.replicas Ready pods (broker/controller count)
#     A5  KRaft quorum proxy — Kafka CR Ready + all pools Ready (the deep
#         broker-restart / node-loss / failover drill is S15-49, not this gate)
#     A6  bootstrap Service present with the client TLS listener port 9093
#     A7  the applied Kafka CR pins tls:true + a SCRAM authentication on 9093
#         (no plaintext client listener — ADR-030 §7)
#     A8  every KafkaTopic CR Ready; the smoke topic exists with its pinned partition
#     A9  every KafkaUser CR Ready; the smoke identity's generated Secret exists
#     A10 broker/controller PVCs all Bound
#
#   GATE B — the publish/consume proof:
#     apply infra/kafka/smoke/job.yaml (a bounded Job running in the cluster
#     namespace), wait for completion, and require its "SMOKE OK" marker — the
#     Job round-trips a unique correlation marker over TLS+SASL on the dedicated
#     smoke topic under the restricted agentflow-smoke identity. This is the
#     acceptance criterion's "publish/consume path".
#
# SCOPE — what this gate does NOT do (honest boundary):
#   - the application-level workflow launch (API -> outbox -> worker -> terminal)
#     is scripts/smoke-k8s.sh check 8 (S15-17); this gate proves the Kafka
#     TRANSPORT the release depends on, the release smoke proves the app path;
#   - static contract checks (topic ACL matrix, user ACLs, netpol shape) live in
#     scripts/check-kafka-*.sh and run in CI; this gate verifies the LIVE cluster;
#   - kindnet does not enforce NetworkPolicy, so the broker netpol smoke rule is
#     validated by scripts/check-kafka-network-policy.sh, never asserted live here.
#
# On ANY failure the script collects the Kafka CR status, the kafka-namespace pod
# state + recent events and the smoke pod's logs (redaction: only NAMES/keys and
# the smoke marker are ever printed — no credential material), then exits 1.
#
# Usage:
#   bash scripts/k8s/kafka-smoke.sh
#   bash scripts/k8s/kafka-smoke.sh --kafka-namespace agentflow-kafka --timeout 300
#   bash scripts/k8s/kafka-smoke.sh --skip-job          # readiness only
#   bash scripts/k8s/kafka-smoke.sh --help
#
# Exit 0 — both gates passed (skipped checks reported, never faked).
# Exit 1 — a check failed; diagnostics were printed.
# Exit 2 — usage error / missing tool / unreachable cluster.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"
SMOKE_JOB_MANIFEST="$ROOT/infra/kafka/smoke/job.yaml"
# kubectl is a native binary and does NOT resolve MSYS paths (/d/...) — the -f
# argument needs the native form on Git-Bash hosts (repo convention:
# kafka-provision-k8s.sh TMP_DIR, bootstrap-roles.sh ROOT_NATIVE). The fallback
# keeps Linux/macOS CI working unchanged.
SMOKE_JOB_MANIFEST_NATIVE="$(cygpath -w "$SMOKE_JOB_MANIFEST" 2>/dev/null || echo "$SMOKE_JOB_MANIFEST")"

KAFKA_NAMESPACE="agentflow-kafka"
OPERATOR_NAMESPACE="strimzi-system"
OPERATOR_DEPLOYMENT="strimzi-cluster-operator"
KAFKA_CLUSTER="agentflow-kafka"
SMOKE_TOPIC="agentflow.smoke.correlation.v1"
TIMEOUT=300
SKIP_JOB=false

PASS=0
FAIL=0
SKIP=0
FAILED_STEPS=()

usage() { awk 'NR>1 && /^#/ {sub(/^# ?/, ""); print; next} NR>1 {exit}' "$0"; exit 0; }

while (($#)); do
  case "$1" in
    --kafka-namespace) KAFKA_NAMESPACE="${2:?}"; shift 2 ;;
    --kafka-namespace=*) KAFKA_NAMESPACE="${1#*=}"; shift ;;
    --operator-namespace) OPERATOR_NAMESPACE="${2:?}"; shift 2 ;;
    --operator-namespace=*) OPERATOR_NAMESPACE="${1#*=}"; shift ;;
    --timeout) TIMEOUT="${2:?}"; shift 2 ;;
    --timeout=*) TIMEOUT="${1#*=}"; shift ;;
    --skip-job) SKIP_JOB=true; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

info() { printf '==> %s\n' "$*"; }
pass() { PASS=$((PASS+1)); printf '  [PASS] %s\n' "$*"; }
skip() { SKIP=$((SKIP+1)); printf '  [SKIP] %s\n' "$*"; }
fail() {
  FAIL=$((FAIL+1)); FAILED_STEPS+=("$1")
  printf '  [FAIL] %s\n' "$*"
}
die() { echo "error: $*" >&2; exit 2; }

# ---------------------------------------------------------------------------
# Diagnostics — Kafka CR status, pod state, events, smoke pod logs.
# Redaction: names/keys/conditions and the smoke marker only; no secret values.
# ---------------------------------------------------------------------------
collect_diagnostics() {
  echo
  echo "==> Diagnostics (kafka namespace '$KAFKA_NAMESPACE', cluster '$KAFKA_CLUSTER')"
  echo "  --- Kafka CR status.conditions:"
  kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
    -o jsonpath='{range .status.conditions[*]}{.type}={.status} ({.reason}){"\n"}{end}' 2>&1 | sed 's/^/    /' || true
  echo "  --- KafkaNodePool (spec.replicas — Strimzi 1.3.x pools carry no readyReplicas; pod state below):"
  kubectl get kafkanodepools -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" \
    -o custom-columns='NAME:.metadata.name,DESIRED:.spec.replicas' 2>&1 | sed 's/^/    /' || true
  echo "  --- kafka pods:"
  kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" 2>&1 | sed 's/^/    /' || true
  echo "  --- smoke pod (if any):"
  local spod
  spod=$(kubectl get pods -n "$KAFKA_NAMESPACE" -l agentflow.io/component=kafka-smoke \
          -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true)
  if [[ -n "$spod" ]]; then
    kubectl get pod "$spod" -n "$KAFKA_NAMESPACE" 2>&1 | sed 's/^/    /' || true
    echo "  --- smoke pod logs (tail 30 — the smoke marker only, never credentials):"
    kubectl logs -n "$KAFKA_NAMESPACE" "$spod" --tail=30 2>&1 | sed 's/^/    /' || true
  fi
  echo "  --- recent events (tail 25):"
  kubectl get events -n "$KAFKA_NAMESPACE" --sort-by=.lastTimestamp 2>&1 | tail -25 | sed 's/^/    /' || true
}

# ---------------------------------------------------------------------------
require_tools() {
  command -v kubectl >/dev/null 2>&1 || die "kubectl is not installed or not on PATH"
  kubectl config current-context >/dev/null 2>&1 || die "kubectl has no current context (is the cluster reachable?)"
  kubectl get namespace "$KAFKA_NAMESPACE" >/dev/null 2>&1 \
    || die "namespace '$KAFKA_NAMESPACE' is not reachable — is the Strimzi cluster provisioned?"
}

# ---------------------------------------------------------------------------
# GATE A — provisioning readiness
# ---------------------------------------------------------------------------
gate_readiness() {
  info "GATE A — Kafka provisioning readiness (namespace $KAFKA_NAMESPACE)"

  # A1 — Strimzi CRDs Established.
  local crds="kafkas.kafka.strimzi.io kafkanodepools.kafka.strimzi.io kafkatopics.kafka.strimzi.io kafkausers.kafka.strimzi.io"
  local crd bad=0
  for crd in $crds; do
    local est
    est=$(kubectl get crd "$crd" -o jsonpath='{.status.conditions[?(@.type=="Established")].status}' 2>/dev/null || true)
    if [[ "$est" != "True" ]]; then bad=$((bad+1)); fi
  done
  if [[ "$bad" -eq 0 ]]; then
    pass "A1 Strimzi CRDs Established (kafkas/kafkanodepools/kafkatopics/kafkausers)"
  else
    fail "A1 $bad Strimzi CRD(s) not Established — is the operator installed?"
  fi

  # A2 — operator Deployment Ready.
  local op_ready
  op_ready=$(kubectl get deploy "$OPERATOR_DEPLOYMENT" -n "$OPERATOR_NAMESPACE" \
              -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)
  if [[ -n "$op_ready" && "$op_ready" -ge 1 ]]; then
    pass "A2 Strimzi operator Ready ($OPERATOR_DEPLOYMENT, $op_ready ready)"
  else
    fail "A2 Strimzi operator not Ready ($OPERATOR_DEPLOYMENT in $OPERATOR_NAMESPACE)"
  fi

  # A3 — Kafka CR Ready.
  local kafka_ready
  kafka_ready=$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
                 -o jsonpath='{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)
  if [[ "$kafka_ready" == "True" ]]; then
    pass "A3 Kafka CR '$KAFKA_CLUSTER' Ready"
  else
    fail "A3 Kafka CR '$KAFKA_CLUSTER' not Ready (condition Ready='${kafka_ready:-<absent>}')"
  fi

  # A4 — every node pool runs spec.replicas Ready pods (broker/controller count).
  # Strimzi 1.3.x KafkaNodePool status carries NO readyReplicas field (verified in
  # the live kind drill, 2026-12-08: status = clusterId/conditions/labelSelector/
  # nodeIds/observedGeneration/replicas/roles) — the authoritative readiness signal
  # is the pool's pods, labelled strimzi.io/pool-name=<pool>.
  local pool_lines bad_pools=0 total_ready=0 total_desired=0
  local name desired pod_readys line tok ready_p pod_t all
  pool_lines=$(kubectl get kafkanodepools -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" \
                -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.replicas}{"\n"}{end}' 2>/dev/null || true)
  if [[ -z "$pool_lines" ]]; then
    fail "A4 no KafkaNodePool found for cluster '$KAFKA_CLUSTER'"
  else
    while read -r name desired; do
      [[ -z "$name" ]] && continue
      desired="${desired:-0}"
      pod_readys=$(kubectl get pods -n "$KAFKA_NAMESPACE" \
                    -l "strimzi.io/cluster=$KAFKA_CLUSTER,strimzi.io/pool-name=$name" \
                    -o jsonpath='{range .items[*]}{range .status.containerStatuses[*]}{.ready}{" "}{end}{"\n"}{end}' 2>/dev/null || true)
      ready_p=0; pod_t=0
      while read -r line; do
        [[ -z "$line" ]] && continue
        pod_t=$((pod_t+1))
        all=true
        for tok in $line; do [[ "$tok" != "true" ]] && all=false; done
        if $all; then ready_p=$((ready_p+1)); fi
      done <<< "$pod_readys"
      total_ready=$((total_ready + ready_p))
      total_desired=$((total_desired + desired))
      if [[ "$pod_t" -ne "$desired" || "$ready_p" -ne "$desired" ]]; then bad_pools=$((bad_pools+1)); fi
    done <<< "$pool_lines"
    if [[ "$bad_pools" -eq 0 ]]; then
      pass "A4 node pools Ready — broker/controller pods $total_ready/$total_desired"
    else
      fail "A4 $bad_pools node pool(s) not at desired replicas ($total_ready/$total_desired pods ready)"
    fi
  fi

  # A5 — KRaft quorum proxy: Kafka CR Ready + all pools Ready (S15-49 owns the
  # deep failover drill). Only evaluated when A3/A4 passed.
  if [[ "$kafka_ready" == "True" && "$bad_pools" -eq 0 && "$total_desired" -gt 0 ]]; then
    pass "A5 KRaft quorum healthy (proxy: CR Ready + all pools at desired replicas; deep failover = S15-49)"
  else
    skip "A5 KRaft quorum — prerequisite (CR Ready + pools Ready) not met; see A3/A4"
  fi

  # A6 — bootstrap Service with the client TLS listener port.
  local bs_port
  bs_port=$(kubectl get svc "${KAFKA_CLUSTER}-kafka-bootstrap" -n "$KAFKA_NAMESPACE" \
             -o jsonpath='{.spec.ports[?(@.port==9093)].port}' 2>/dev/null || true)
  if [[ "$bs_port" == "9093" ]]; then
    pass "A6 bootstrap Service '${KAFKA_CLUSTER}-kafka-bootstrap' exposes 9093"
  else
    fail "A6 bootstrap Service missing or no 9093 port (got '${bs_port:-<absent>}')"
  fi

  # A7 — the applied CR pins tls + SCRAM authentication on the client listener.
  local listener_json tls auth
  listener_json=$(kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
                   -o jsonpath='{.spec.kafka.listeners[?(@.port==9093)]}' 2>/dev/null || true)
  tls=$(grep -o '"tls":true' <<<"$listener_json" 2>/dev/null || true)
  auth=$(grep -o 'scram-sha-512' <<<"$listener_json" 2>/dev/null || true)
  if [[ -n "$listener_json" && -n "$tls" && -n "$auth" ]]; then
    pass "A7 client listener 9093 is TLS + SCRAM-SHA-512 (no plaintext — ADR-030 §7)"
  else
    fail "A7 client listener 9093 not pinned to tls+scram-sha-512 (tls='${tls:-?}' auth='${auth:-?}')"
  fi

  # A8 — every KafkaTopic Ready; the smoke topic present with its pinned partition.
  local topic_bad=0 topic_total=0 smoke_parts
  while read -r tname ready; do
    [[ -z "$tname" ]] && continue
    topic_total=$((topic_total+1))
    [[ "$ready" == "True" ]] || topic_bad=$((topic_bad+1))
  done < <(kubectl get kafkatopics -n "$KAFKA_NAMESPACE" \
             -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.status.conditions[?(@.type=="Ready")].status}{"\n"}{end}' 2>/dev/null || true)
  # The KafkaTopic CR's metadata.name is the DNS-1123 form of the topic name
  # (dots -> hyphens, enforced by check-kafka-topics.sh), while kubectl looks a
  # CR up by metadata.name. Identify the smoke topic by its real spec.topicName
  # from a listing instead, so the check is independent of the CR-name convention.
  smoke_parts=$(kubectl get kafkatopics -n "$KAFKA_NAMESPACE" \
                 -o jsonpath='{range .items[*]}{.spec.topicName}{" "}{.spec.partitions}{"\n"}{end}' 2>/dev/null \
                 | awk -v t="$SMOKE_TOPIC" '$1 == t {print $2}')
  if [[ "$topic_total" -gt 0 && "$topic_bad" -eq 0 && "$smoke_parts" == "1" ]]; then
    pass "A8 $topic_total KafkaTopic CRs Ready; smoke topic '$SMOKE_TOPIC' pinned to 1 partition"
  elif [[ "$topic_total" -eq 0 ]]; then
    fail "A8 no KafkaTopic CRs found in '$KAFKA_NAMESPACE' — topics not provisioned"
  else
    fail "A8 $topic_bad topic CR(s) not Ready, or smoke topic partitions='${smoke_parts:-<absent>}' (expected 1)"
  fi

  # A9 — every KafkaUser Ready; the smoke identity's generated Secret exists.
  local user_bad=0 user_total=0
  while read -r uname ready; do
    [[ -z "$uname" ]] && continue
    user_total=$((user_total+1))
    [[ "$ready" == "True" ]] || user_bad=$((user_bad+1))
  done < <(kubectl get kafkausers -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" \
             -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.status.conditions[?(@.type=="Ready")].status}{"\n"}{end}' 2>/dev/null || true)
  local smoke_secret
  smoke_secret=$(kubectl get secret agentflow-smoke -n "$KAFKA_NAMESPACE" \
                  -o jsonpath='{.metadata.name}' 2>/dev/null || true)
  if [[ "$user_total" -gt 0 && "$user_bad" -eq 0 && -n "$smoke_secret" ]]; then
    pass "A9 $user_total KafkaUser CRs Ready; smoke identity Secret 'agentflow-smoke' generated"
  elif [[ "$user_total" -eq 0 ]]; then
    fail "A9 no KafkaUser CRs found — users not provisioned"
  else
    fail "A9 $user_bad user CR(s) not Ready, or smoke Secret absent (smoke_secret='${smoke_secret:-<absent>}')"
  fi

  # A10 — broker/controller PVCs all Bound.
  local pvc_total=0 pvc_unbound=0
  while read -r pname phase; do
    [[ -z "$pname" ]] && continue
    pvc_total=$((pvc_total+1))
    [[ "$phase" == "Bound" ]] || pvc_unbound=$((pvc_unbound+1))
  done < <(kubectl get pvc -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" \
             -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.status.phase}{"\n"}{end}' 2>/dev/null || true)
  if [[ "$pvc_total" -eq 0 ]]; then
    skip "A10 PVC check — no strimzi.io/cluster-labelled PVCs (ephemeral storage profile?)"
  elif [[ "$pvc_unbound" -eq 0 ]]; then
    pass "A10 $pvc_total PVCs Bound"
  else
    fail "A10 $pvc_unbound of $pvc_total PVC(s) not Bound"
  fi
}

# ---------------------------------------------------------------------------
# GATE B — the publish/consume proof (smoke Job)
# ---------------------------------------------------------------------------
gate_smoke_job() {
  if [[ "$SKIP_JOB" == "true" ]]; then
    skip "GATE B smoke Job — skipped (--skip-job)"
    return
  fi
  info "GATE B — publish/consume proof (smoke Job)"
  [[ -f "$SMOKE_JOB_MANIFEST" ]] || { fail "GATE B smoke Job manifest missing ($SMOKE_JOB_MANIFEST)"; return; }

  # Idempotent: drop any previous run, then apply.
  kubectl delete job agentflow-kafka-smoke -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  if ! kubectl apply -f "$SMOKE_JOB_MANIFEST_NATIVE" >/dev/null 2>"$ROOT/.kafka-smoke-apply.err"; then
    fail "GATE B could not apply the smoke Job"
    sed 's/^/    /' "$ROOT/.kafka-smoke-apply.err" || true
    rm -f "$ROOT/.kafka-smoke-apply.err"
    return
  fi
  rm -f "$ROOT/.kafka-smoke-apply.err"

  # Wait for completion; bail early when the Job is already Failed (backoff limit
  # exceeded) so diagnostics arrive without burning the full timeout.
  local deadline=$((SECONDS + TIMEOUT)) job_state=running cond
  while true; do
    if kubectl wait --for=condition=complete job/agentflow-kafka-smoke \
         -n "$KAFKA_NAMESPACE" --timeout=5s >/dev/null 2>&1; then
      job_state=complete
      break
    fi
    cond=$(kubectl get job agentflow-kafka-smoke -n "$KAFKA_NAMESPACE" \
             -o jsonpath='{.status.conditions[?(@.type=="Failed")].status}' 2>/dev/null || true)
    if [[ "$cond" == "True" ]]; then job_state=failed; break; fi
    if (( SECONDS >= deadline )); then job_state=timeout; break; fi
    sleep 3
  done
  if [[ "$job_state" != "complete" ]]; then
    if [[ "$job_state" == "failed" ]]; then
      fail "GATE B smoke Job failed before completing (backoff limit exceeded)"
    else
      fail "GATE B smoke Job did not complete within ${TIMEOUT}s"
    fi
    kubectl describe job agentflow-kafka-smoke -n "$KAFKA_NAMESPACE" 2>&1 | tail -15 | sed 's/^/    /' || true
    return
  fi

  local logs
  logs=$(kubectl logs job/agentflow-kafka-smoke -n "$KAFKA_NAMESPACE" --tail=40 2>/dev/null || true)
  if grep -q "SMOKE OK" <<<"$logs"; then
    pass "GATE B smoke Job completed — correlation marker round-tripped on '$SMOKE_TOPIC' (TLS+SASL, agentflow-smoke)"
  else
    fail "GATE B smoke Job completed but no 'SMOKE OK' marker in its logs"
    printf '%s\n' "$logs" | tail -20 | sed 's/^/    /' || true
  fi
}

# ---------------------------------------------------------------------------
summary() {
  echo
  if [[ "$FAIL" -eq 0 ]]; then
    echo "==> KAFKA SMOKE GATE: PASS"
  else
    echo "==> KAFKA SMOKE GATE: FAIL"
  fi
  echo "    checks: ${PASS} passed, ${SKIP} skipped, ${FAIL} failed"
  if [[ "$FAIL" -gt 0 ]]; then
    local s
    for s in "${FAILED_STEPS[@]}"; do echo "    failed: $s"; done
    collect_diagnostics
    exit 1
  fi
  exit 0
}

main() {
  echo "==> AgentFlow Kafka provisioning + publish/consume smoke gate (S15-48)"
  echo "    kafka-namespace=$KAFKA_NAMESPACE  operator=$OPERATOR_NAMESPACE/$OPERATOR_DEPLOYMENT  cluster=$KAFKA_CLUSTER  timeout=${TIMEOUT}s"
  echo
  require_tools
  gate_readiness
  echo
  gate_smoke_job
  summary
}

main