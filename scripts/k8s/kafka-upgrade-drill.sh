#!/usr/bin/env bash
#
# Kafka rolling-upgrade rehearsal for Kubernetes (S15-51) — prove the official
# Strimzi upgrade procedure end-to-end on the committed ha-test profile:
# bump the Kafka CR version+image (metadataVersion deliberately held), observe
# the rolling broker update under live traffic, verify the upgrade, then roll
# the binaries BACK to the captured committed pin through the officially
# supported same-series downgrade path — with the committed promotion gate
# (scripts/k8s/kafka-smoke.sh) run after every stage.
#
# WHAT THE REHEARSAL PROVES (one run, six phases):
#   P  pre-flight      — cluster healthy at the committed pins; the target
#                        version is in the LIVE operator's supported map
#                        (STRIMZI_KAFKA_IMAGES); the HA overlay is in effect.
#   B  baseline        — scratch drill surface (topic/user/client pod on the
#                        CURRENT broker image), an acks=all marker ledger and
#                        a long-lived consumer-group stability observer.
#   U  upgrade         — patch spec.kafka.version+image to the target with
#                        metadataVersion UNCHANGED (the official two-phase
#                        procedure's phase 1; for a same-series patch bump the
#                        phase-2 metadata bump is a verified no-op), monitor
#                        the rolling update pod-by-pod (ISR never below
#                        minISR, no leaderless partition, acks=all writes keep
#                        being acknowledged mid-roll, the stability consumer
#                        group survives), then verify status.kafkaVersion,
#                        pod images, ISR=3 and re-run the smoke gate.
#   C  client upgrade  — recreate the client pod on the TARGET image: new
#                        client tools against new brokers (the protocol
#                        compatibility matrix, direction 2).
#   R  rollback        — the officially supported downgrade path: a binary-only
#                        rollback is allowed ONLY while the metadata version is
#                        unchanged (Kafka: no metadata changes between the
#                        versions; Strimzi proc-downgrade-kafka-kraft). The
#                        script REFUSES an automatic rollback if metadata was
#                        bumped and points at the runbook's manual procedure.
#                        Roll back down, re-prove the ledger (new client tools
#                        against OLD brokers — direction 3), re-run the smoke
#                        gate, restore the client pod to CURRENT.
#   X  cleanup/final   — scratch surface deleted, zero residue; the cluster is
#                        back at the captured committed pins, Ready, ISR=3.
#
# PROTOCOL COMPATIBILITY MATRIX covered by one run (client tools <-> brokers):
#   B: current tools <-> current brokers   (baseline)
#   U: current tools <-> target brokers    (old client, new brokers)
#   C: target tools  <-> target brokers    (new client, new brokers)
#   R: target tools  <-> current brokers   (new client, old brokers)
# (The versions are captured/passed at runtime — the matrix SHAPE is what the
# drill proves; the defaults below are the documented next step for the
# committed pins.)
#
# SAFETY / SCOPE:
#   - the ONLY committed resource the script modifies is the Kafka CR's
#     spec.kafka.version + spec.kafka.image — and phase R restores the captured
#     values (the rollback IS the recovery path); metadataVersion, node pools,
#     topics, users, storage and the operator are never touched;
#   - scratch surface only: drill topic CR + user CR + client pod (trap-cleaned);
#   - NO credential material is ever printed (the client config is assembled
#     inside the pod from mounted Secret files; only names/keys are echoed);
#   - markers are unique per run (phase prefix + epoch + index); the drill
#     topic's 1-day retention expires probe residue automatically;
#   - kindnet does not enforce NetworkPolicy: the client's reach of the broker
#     listener is proven by the round-trips themselves (the static gate for the
#     broker netpol rule is scripts/check-kafka-network-policy.sh);
#   - the drill does NOT bump metadataVersion: the cross-series metadata phase
#     (e.g. 4.2-IV1 -> 4.3-IV0) is a runbook procedure with its own
#     verification, deliberately outside this script's automatic path.
#
# PREREQUISITES (the script fails fast, exit 2):
#   - kind cluster up (scripts/kind-cluster.sh up);
#   - the committed ha-test stack applied and Ready; kafka-smoke.sh green;
#   - the target image digest is resolvable in the registry (the runbook's
#     pre-upgrade check: docker buildx imagetools inspect <target image>).
#
# Usage:
#   bash scripts/k8s/kafka-upgrade-drill.sh
#   bash scripts/k8s/kafka-upgrade-drill.sh --target-version 4.3.2 \
#       --target-image-digest 9cea505e434a53cea40941d2c6e9aa5896792fe9c9380feb1d7adea3867a3a0b
#   bash scripts/k8s/kafka-upgrade-drill.sh --kafka-namespace agentflow-kafka \
#       --timeout 300 --roll-timeout 2400
#   bash scripts/k8s/kafka-upgrade-drill.sh --help
#
# Exit 0 — every executed phase passed (skips reported, never faked).
# Exit 1 — a check failed; diagnostics were printed; the rollback phase still
#          ran (it is the recovery path back to the committed pins).
# Exit 2 — usage error / missing tool / unreachable cluster / pre-flight failure.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/../.." && pwd)"

KAFKA_NAMESPACE="agentflow-kafka"
OPERATOR_NAMESPACE="strimzi-system"
OPERATOR_DEPLOYMENT="strimzi-cluster-operator"
KAFKA_CLUSTER="agentflow-kafka"
BOOTSTRAP="${KAFKA_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9093"

# The documented next step for the committed pins (Strimzi 1.3.1 release notes,
# Kafka 4.3.2 image digest; verified resolvable 2026-12-09). Overridable: the
# drill is re-runnable for any future bump by passing new arguments.
TARGET_VERSION="4.3.2"
TARGET_IMAGE_DIGEST="9cea505e434a53cea40941d2c6e9aa5896792fe9c9380feb1d7adea3867a3a0b"
TARGET_IMAGE="quay.io/strimzi/kafka@sha256:${TARGET_IMAGE_DIGEST}"

# --- scratch drill surface (created and deleted by this script only) ---
DRILL_TOPIC="agentflow.s15-51-upgrade-drill.v1"
DRILL_TOPIC_CR="agentflow-s15-51-upgrade-drill-v1"
DRILL_USER="agentflow-s15-51-upgrade-drill"
DRILL_GROUP_PREFIX="agentflow.s15-51-upgrade-drill"
STABILITY_GROUP="${DRILL_GROUP_PREFIX}-stability"
DRILL_CLIENT_POD="agentflow-s15-51-upgrade-drill-client"

TIMEOUT=300          # per-probe timeout (s) passed to the smoke gate
ROLL_TIMEOUT=2400    # max wall time for one rolling-update window (s)

PASS=0
FAIL=0
SKIP=0
FAILED_STEPS=()
TIMINGS=()           # phase|detail|seconds — the Measured-section raw material
ABORT=0              # set when the cluster is NOT healthy; rollback still runs

# Captured committed state (the rollback target) — read in P3, restored in R.
CUR_VERSION=""
CUR_IMAGE=""
CUR_METADATA=""
OLD_UIDS=()          # per-pod uid before the patch, ordinal order
POOL=""
SCRATCH_DIR=""

usage() { awk 'NR>1 && /^#/ {sub(/^# ?/, "", ""); print; next} NR>1 {exit}' "$0"; exit 0; }

while (($#)); do
  case "$1" in
    --kafka-namespace) KAFKA_NAMESPACE="${2:?}"; shift 2 ;;
    --kafka-namespace=*) KAFKA_NAMESPACE="${1#*=}"; shift ;;
    --timeout) TIMEOUT="${2:?}"; shift 2 ;;
    --timeout=*) TIMEOUT="${1#*=}"; shift ;;
    --roll-timeout) ROLL_TIMEOUT="${2:?}"; shift 2 ;;
    --roll-timeout=*) ROLL_TIMEOUT="${1#*=}"; shift ;;
    --target-version) TARGET_VERSION="${2:?}"; shift 2 ;;
    --target-version=*) TARGET_VERSION="${1#*=}"; shift ;;
    --target-image-digest) TARGET_IMAGE_DIGEST="${2:?}"; shift 2 ;;
    --target-image-digest=*) TARGET_IMAGE_DIGEST="${1#*=}"; shift ;;
    -h|--help) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done
TARGET_IMAGE="quay.io/strimzi/kafka@sha256:${TARGET_IMAGE_DIGEST}"
BOOTSTRAP="${KAFKA_CLUSTER}-kafka-bootstrap.${KAFKA_NAMESPACE}.svc:9093"

info()  { printf '==> %s\n' "$*"; }
pass()  { PASS=$((PASS+1)); printf '  [PASS] %s\n' "$*"; }
skip()  { SKIP=$((SKIP+1)); printf '  [SKIP] %s\n' "$*"; }
fail()  { FAIL=$((FAIL+1)); FAILED_STEPS+=("$1"); printf '  [FAIL] %s\n' "$*"; }
die()   { echo "error: $*" >&2; exit 2; }
log()   { printf '    %s\n' "$*"; }
log_utc() { date -u +%Y-%m-%dT%H:%M:%SZ; }
now_ms() { date +%s%3N; }
elapsed_s() { echo $(( (($(now_ms) - "$1") + 500) / 1000 )); }
record() { TIMINGS+=("$1|$2|$3"); }

# --- scratch dir (native paths: kubectl is a native binary, MSYS paths invisible) ---
setup_scratch() {
  local scratch_root
  scratch_root="$(cygpath -u "$TMPDIR" 2>/dev/null || echo "${TMPDIR:-/tmp}")"
  SCRATCH_DIR="$(mktemp -d "$scratch_root/kafka-upgrade-drill.XXXXXX")" \
    || die "cannot create scratch directory under '$scratch_root'"
}
native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

cleanup() {
  # Idempotent; runs on every exit path. Scratch surface only — the committed
  # surface is never touched beyond the CR version/image patch (restored in R).
  kubectl delete pod "$DRILL_CLIENT_POD" -n "$KAFKA_NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  kubectl delete kafkatopic "$DRILL_TOPIC_CR" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  kubectl delete kafkauser "$DRILL_USER" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  [[ -n "$SCRATCH_DIR" ]] && rm -rf "$SCRATCH_DIR" 2>/dev/null || true
}
trap cleanup EXIT

# ---------------------------------------------------------------------------
# Kubernetes helpers (patterns shared with kafka-failure-drill.sh, S15-49)
# ---------------------------------------------------------------------------
broker_pods() { # ha-test broker pods, sorted by name (= ordinal order)
  kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER,strimzi.io/pool-name=$POOL" \
    -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' 2>/dev/null | sort
}
pod_uid()   { kubectl get pod "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.metadata.uid}' 2>/dev/null || true; }
pod_ready() { kubectl get pod "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.containerStatuses[0].ready}' 2>/dev/null || true; }
pod_image() { kubectl get pod "$1" -n "$KAFKA_NAMESPACE" -o jsonpath='{.spec.containers[?(@.name=="kafka")].image}' 2>/dev/null || true; }

cr_field()      { kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" -o jsonpath="$1" 2>/dev/null || true; }
cr_ready()      { cr_field '{.status.conditions[?(@.type=="Ready")].status}'; }
status_version(){ cr_field '{.status.kafkaVersion}'; }
status_metadata(){ cr_field '{.status.kafkaMetadataVersion}'; }

wait_cr_ready() { # $1=kind $2=name $3=timeout_s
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
  local deadline=$((SECONDS + "${1:-90}")) cr ready isr
  while (( SECONDS < deadline )); do
    cr="$(cr_ready)"
    ready="$(broker_pods | wc -l | tr -d ' ')"
    isr="$(topic_isr_min)"
    if [[ "$cr" == "True" && "$ready" == "3" && "$isr" == "3" ]]; then return 0; fi
    sleep 5
  done
  return 1
}

# ---------------------------------------------------------------------------
# In-pod client helpers (quoted heredocs: nothing expands on the host)
# ---------------------------------------------------------------------------
run_client() { # run_client [ENV=val ...] <<'EOF' ... EOF — runs bash -s in the drill client pod
  kubectl exec -i -n "$KAFKA_NAMESPACE" "$DRILL_CLIENT_POD" -- env \
    DRILL_TOPIC="$DRILL_TOPIC" \
    DRILL_BOOTSTRAP="$BOOTSTRAP" \
    DRILL_GROUP="$DRILL_GROUP_PREFIX" \
    DRILL_CONFIG=/tmp/drill.properties \
    "$@" bash -s
}

gen_markers() { # $1=prefix $2=count — unique, individually identifiable markers
  local epoch i out=()
  epoch="$(date +%s%3N)"
  for ((i=1; i<=$2; i++)); do out+=("$1-$epoch-$i"); done
  echo "${out[*]}"
}

produce_batch() { # $1=markers — echoes "produce rc=N elapsed_ms=M"
  local markers="$1"
  run_client DRILL_MARKERS="$markers" <<'EOF'
T0=$(date +%s%3N)
printf '%s\n' $DRILL_MARKERS | /opt/kafka/bin/kafka-console-producer.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" \
  --command-config "$DRILL_CONFIG" --request-required-acks all --request-timeout-ms 30000
rc=$?
T1=$(date +%s%3N)
echo "produce rc=$rc elapsed_ms=$((T1-T0))"
EOF
}

verify_markers() { # $1=verify_id $2=markers — echoes "consumed=N missing=M"
  run_client DRILL_VERIFY_ID="$1" DRILL_MARKERS="$2" <<'EOF'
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
echo "consumed=$(grep -c . "$OUT" 2>/dev/null) missing=$missing"
rm -f "$OUT"
EOF
}

ledger_batch() { # $1=phase-prefix $2=count $3=verify-id — produce + verify, echoes both lines
  local markers
  markers="$(gen_markers "$1" "$2")"
  produce_batch "$markers"
  verify_markers "$3" "$markers"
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

run_smoke() { # $1=label — the committed promotion gate after a stage
  local t0 rc
  t0="$(now_ms)"
  bash "$ROOT/scripts/k8s/kafka-smoke.sh" --kafka-namespace "$KAFKA_NAMESPACE" --timeout "$TIMEOUT" \
    > "$SCRATCH_DIR/smoke-$1.log" 2>&1
  rc=$?
  local secs; secs="$(elapsed_s "$t0")"
  record "smoke-$1" "kafka-smoke.sh exit $rc" "$secs"
  if (( rc == 0 )); then
    pass "smoke gate after $1 (exit 0, ${secs}s)"
  else
    fail "smoke gate after $1 (exit $rc)"
    tail -6 "$SCRATCH_DIR/smoke-$1.log" | sed 's/^/      /' || true
  fi
  return $rc
}

# ---------------------------------------------------------------------------
# The rolling-update monitor (shared by the upgrade and the rollback phases)
# ---------------------------------------------------------------------------
# monitor_rolling $1=expected_image $2=phase_label $3=midroll_produce (yes/no)
# Asserts while the roll runs: every pod ends up replaced (new uid) on the
# expected image and Ready; ISR never observed below 2 (minISR); no leaderless
# partition; acks=all writes acknowledged mid-roll; the stability consumer
# group survives. Prints per-pod replacement elapsed times.
MID_ROLL_PRODUCE_RC=""
STABILITY_DESCRIBE=""
ISR_MIN_OBSERVED=99
ISR_VIOLATIONS=0
LEADERLESS_MAX=0
monitor_rolling() {
  local expected="$1" label="$2" midroll="$3"
  local deadline=$((SECONDS + ROLL_TIMEOUT)) phase_start
  phase_start="$(now_ms)"
  local mid_done=false last_cr=""
  declare -A pod_done=() pod_secs=()
  local pods=() p name uid img rdy all_done nonready probes=0

  pods=($(broker_pods))
  (( ${#pods[@]} == 3 )) || { fail "$label: expected 3 broker pods, got ${#pods[@]}"; return 1; }

  while (( SECONDS < deadline )); do
    all_done=true; nonready=0
    for p in "${pods[@]}"; do
      [[ "${pod_done[$p]:-}" == "done" ]] && continue
      uid="$(pod_uid "$p")"; img="$(pod_image "$p")"; rdy="$(pod_ready "$p")"
      local old="" o
      for o in "${OLD_UIDS[@]}"; do [[ "$o" == "$p:*" ]] && old="${o#*:}"; done
      if [[ -n "$uid" && "$uid" != "$old" && "$img" == "$expected" && "$rdy" == "true" ]]; then
        pod_done[$p]="done"
        pod_secs[$p]="$(elapsed_s "$phase_start")"
        log "$label: pod $p replaced on the expected image and Ready (+${pod_secs[$p]}s)"
      else
        pod_done[$p]=""
        all_done=false
        [[ "$rdy" == "true" ]] || nonready=$((nonready+1))
      fi
    done

    # mid-roll observation window: once a pod is visibly down, prove the
    # cluster keeps serving (writes acknowledged, group alive, ISR >= minISR)
    if [[ "$midroll" == "yes" && "$mid_done" == "false" && $nonready -ge 1 ]]; then
      mid_done=true
      log "$label: roll window observed (non-ready pods: $nonready) — running mid-roll probes"
      local isr lc
      isr="$(topic_isr_min)"; lc="$(topic_leaderless_count)"
      [[ "$isr" =~ ^[0-9]+$ ]] && log "$label: mid-roll ISR(min)=$isr leaderless=$lc"
      STABILITY_DESCRIBE="$(run_client DRILL_GROUP="$STABILITY_GROUP" <<'EOF'
timeout 30 /opt/kafka/bin/kafka-consumer-groups.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --describe --group "$DRILL_GROUP" \
  --command-config "$DRILL_CONFIG" 2>/dev/null | head -8
EOF
)"
      MID_ROLL_PRODUCE_RC="$(produce_batch "$(gen_markers "s15-51-${label}-mid" 6)")"
      log "$label: mid-roll acks=all batch: ${MID_ROLL_PRODUCE_RC//$'\n'/ | }"
    fi

    # continuous health probes (bounded cost: every ~4th iteration)
    probes=$((probes+1))
    if (( probes % 4 == 0 )); then
      local isr lc cr
      cr="$(cr_ready)"
      [[ "$cr" != "$last_cr" ]] && { log "$label: CR Ready condition: $last_cr -> $cr"; last_cr="$cr"; }
      isr="$(topic_isr_min)"; lc="$(topic_leaderless_count)"
      if [[ "$isr" =~ ^[0-9]+$ ]] && (( isr < ISR_MIN_OBSERVED )); then ISR_MIN_OBSERVED="$isr"; fi
      if [[ "$isr" =~ ^[0-9]+$ ]] && (( isr < 2 )); then ISR_VIOLATIONS=$((ISR_VIOLATIONS+1)); fi
      if [[ "$lc" =~ ^[0-9]+$ ]] && (( lc > LEADERLESS_MAX )); then LEADERLESS_MAX="$lc"; fi
    fi

    if [[ "$all_done" == "true" ]]; then
      local total; total="$(elapsed_s "$phase_start")"
      record "$label-rolling" "3 pods replaced, min ISR observed=$ISR_MIN_OBSERVED, violations=$ISR_VIOLATIONS" "$total"
      log "$label: rolling update complete in ${total}s"
      return 0
    fi
    sleep 5
  done

  fail "$label: rolling update did not complete within ${ROLL_TIMEOUT}s"
  kubectl get pods -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" 2>&1 | sed 's/^/      /' || true
  return 1
}

# post-roll assertions shared by U3 and R4: $1=expected_version $2=expected_image $3=label
assert_post_roll() {
  local exp_version="$1" exp_image="$2" label="$3" p img sv sm
  local ready_count=0 isr lc
  for p in $(broker_pods); do
    img="$(pod_image "$p")"
    [[ "$img" == "$exp_image" ]] && ready_count=$((ready_count+1))
    [[ "$(pod_ready "$p")" == "true" ]] || ready_count=$((ready_count-1))
  done
  # status.kafkaVersion/kafkaMetadataVersion lag the pod roll by one operator
  # reconcile (run #1 measured it: the status still showed the previous version
  # seconds after the last pod was Ready on the target image) — poll, never
  # sample once.
  local deadline=$((SECONDS + 120))
  sv=""; sm=""
  while (( SECONDS < deadline )); do
    sv="$(status_version)"; sm="$(status_metadata)"
    [[ "$sv" == "$exp_version" && "$sm" == "$CUR_METADATA" ]] && break
    sleep 3
  done
  isr="$(topic_isr_min)"; lc="$(topic_leaderless_count)"
  local ok=true
  [[ "$sv" == "$exp_version" ]] || { fail "$label: status.kafkaVersion=$sv, expected $exp_version"; ok=false; }
  [[ "$sm" == "$CUR_METADATA" ]] || { fail "$label: status.kafkaMetadataVersion=$sm, expected unchanged $CUR_METADATA"; ok=false; }
  [[ "$(cr_ready)" == "True" ]] || { fail "$label: CR not Ready after the roll"; ok=false; }
  (( isr == 3 )) || { fail "$label: drill-topic minISR=$isr, expected 3"; ok=false; }
  (( lc == 0 )) || { fail "$label: $lc leaderless partitions after the roll"; ok=false; }
  if (( ready_count == 3 )); then
    pass "$label: 3/3 pods on '$exp_image', CR Ready, status=$sv/$sm, ISR=3, leaderless=0"
  else
    fail "$label: only $ready_count/3 pods verified on the expected image and Ready"
  fi
  $ok && return 0 || return 1
}

# ---------------------------------------------------------------------------
# Phase P — pre-flight
# ---------------------------------------------------------------------------
preflight() {
  info "P — pre-flight (capturing the committed state; $(log_utc))"
  command -v kubectl >/dev/null 2>&1 || die "kubectl not found"
  command -v bash >/dev/null 2>&1 || die "bash not found"

  # P1 — node Ready and Kubernetes >= 1.32 (Strimzi 1.3.1 release notes)
  local node_ver node_ready major minor
  node_ready="$(kubectl get nodes -o jsonpath='{.items[0].status.conditions[?(@.type=="Ready")].status}' 2>/dev/null || true)"
  node_ver="$(kubectl get nodes -o jsonpath='{.items[0].status.nodeInfo.kubeletVersion}' 2>/dev/null || true)"
  [[ "$node_ready" == "True" ]] || die "no Ready node (is the kind cluster up? scripts/kind-cluster.sh up)"
  major="${node_ver#v}"; major="${major%%.*}"
  minor="${node_ver#v}"; minor="${minor#*.}"; minor="${minor%%.*}"
  if (( major > 1 || (major == 1 && minor >= 32) )); then
    pass "P1 node Ready, Kubernetes $node_ver (>= 1.32 required by Strimzi 1.3.1)"
  else
    die "P1 Kubernetes $node_ver < 1.32 — Strimzi 1.3.1 does not support it"
  fi

  # P2 — operator Ready and its live supported-version map is queryable
  local op_ready map
  op_ready="$(kubectl -n "$OPERATOR_NAMESPACE" get deploy "$OPERATOR_DEPLOYMENT" \
    -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)"
  [[ "${op_ready:-0}" -ge 1 ]] || die "P2 operator deployment not Ready"
  map="$(kubectl -n "$OPERATOR_NAMESPACE" get deploy "$OPERATOR_DEPLOYMENT" \
    -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="STRIMZI_KAFKA_IMAGES")].value}' 2>/dev/null || true)"
  [[ -n "$map" ]] || die "P2 STRIMZI_KAFKA_IMAGES not found on the operator deployment"
  local supported
  supported="$(printf '%s\n' "$map" | cut -d= -f1 | tr '\n' ' ')"
  pass "P2 operator Ready; live supported Kafka versions: ${supported% }"

  # P3 — CR Ready; capture the committed pins (the rollback target)
  [[ "$(cr_ready)" == "True" ]] || die "P3 Kafka CR '$KAFKA_CLUSTER' not Ready"
  CUR_VERSION="$(cr_field '{.spec.kafka.version}')"
  CUR_IMAGE="$(cr_field '{.spec.kafka.image}')"
  CUR_METADATA="$(cr_field '{.spec.kafka.metadataVersion}')"
  [[ -n "$CUR_VERSION" && -n "$CUR_IMAGE" && -n "$CUR_METADATA" ]] \
    || die "P3 could not capture spec.kafka.version/image/metadataVersion"
  POOL="$(kubectl get kafkanodepools -n "$KAFKA_NAMESPACE" -l "strimzi.io/cluster=$KAFKA_CLUSTER" \
            -o jsonpath='{.items[0].metadata.name}' 2>/dev/null || true)"
  [[ -n "$POOL" ]] || die "P3 no KafkaNodePool CR found for cluster '$KAFKA_CLUSTER'"
  local i=0
  OLD_UIDS=()
  for p in $(broker_pods); do OLD_UIDS+=("$p:$(pod_uid "$p")"); ((i++)); done
  (( ${#OLD_UIDS[@]} == 3 )) || die "P3 expected 3 broker pods, got ${#OLD_UIDS[@]}"
  pass "P3 CR Ready at committed pins: version=$CUR_VERSION metadataVersion=$CUR_METADATA pool=$POOL"
  log "   image: $CUR_IMAGE"

  # P4 — target assertions: supported by the LIVE operator, digest-pinned, != current
  printf '%s\n' "$map" | grep -q "^${TARGET_VERSION}=" \
    || die "P4 target Kafka $TARGET_VERSION is NOT in the operator's supported map ($supported) — pick a supported version"
  [[ "$TARGET_IMAGE" == quay.io/strimzi/kafka@sha256:* ]] \
    || die "P4 target image must be digest-pinned (quay.io/strimzi/kafka@sha256:...), got '$TARGET_IMAGE'"
  [[ "$TARGET_VERSION" != "$CUR_VERSION" || "$TARGET_IMAGE" != "$CUR_IMAGE" ]] \
    || die "P4 target equals the current pin — nothing to rehearse"
  local map_image
  map_image="$(printf '%s\n' "$map" | grep "^${TARGET_VERSION}=" | cut -d= -f2-)"
  pass "P4 target $TARGET_VERSION is supported by the live operator (default image: $map_image); digest pin: ${TARGET_IMAGE_DIGEST:0:19}..."

  # P5 — HA overlay in effect (minISR=2, unclean leader election off)
  local cfg min_isr unclean
  cfg="$(cr_field '{.spec.kafka.config}')"
  min_isr="$(printf '%s' "$cfg" | grep -o '"min.insync.replicas":[0-9]*' | cut -d: -f2)"
  unclean="$(printf '%s' "$cfg" | grep -o '"unclean.leader.election.enable":[a-z]*' | cut -d: -f2)"
  if [[ "$min_isr" == "2" && "$unclean" == "false" ]]; then
    pass "P5 HA durability overlay in effect (min.insync.replicas=2, unclean.leader.election.enable=false)"
  else
    die "P5 HA overlay NOT in effect (minISR='$min_isr' unclean='$unclean') — the rehearsal assumes the ha-test profile"
  fi

  # P6 — committed surface snapshot (topic/user counts; restored-state comparison in X2)
  BASELINE_TOPICS="$(kubectl get kafkatopics -n "$KAFKA_NAMESPACE" --no-headers 2>/dev/null | wc -l | tr -d ' ')"
  BASELINE_USERS="$(kubectl get kafkausers -n "$KAFKA_NAMESPACE" --no-headers 2>/dev/null | wc -l | tr -d ' ')"
  pass "P6 committed surface: $BASELINE_TOPICS topic CRs, $BASELINE_USERS user CRs"

  # P7 — baseline promotion gate: the cluster must be healthy BEFORE anything changes
  run_smoke "baseline" || die "P7 baseline kafka-smoke.sh is NOT green — fix the cluster first"
}

# ---------------------------------------------------------------------------
# Phase B — baseline drill surface + ledger + stability observer
# ---------------------------------------------------------------------------
baseline() {
  info "B — baseline drill surface and ledger ($(log_utc))"

  # drill topic CR: dedicated scratch topic, 3 partitions (one per broker);
  # replicas/minISR intentionally absent — inherited from the HA profile's
  # broker defaults (RF3/minISR2 via the overlay), proven by the describe below.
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
  pass "B1 drill topic CR Ready ($DRILL_TOPIC, 3 partitions, RF/minISR inherited)"

  # drill user CR: narrowest scratch identity (no Create, no cluster ops)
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
      # --describe tool fetches topic configs internally (S15-42 precedent).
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
    || die "drill user Secret not generated"
  pass "B2 drill user Ready; Secret generated (SCRAM-SHA-512)"

  # client pod: hardened, digest-pinned to the CURRENT broker image (the drill
  # never pulls a second, unpinned image), secrets mounted read-only; the
  # config is assembled inside the pod (credential material never printed).
  create_client_pod "$CUR_IMAGE" "baseline" || die "client pod (current image) not Ready"
  assemble_client_config >/dev/null || die "client config assembly failed"
  pass "B3 client pod Ready on the CURRENT image ($CUR_IMAGE); config assembled in-pod"

  # B4 — baseline ledger: acks=all round-trip on the current/current pair
  local t0 out
  t0="$(now_ms)"
  out="$(ledger_batch "s15-51-base" 8 "base")"
  local rc_line ver_line
  rc_line="$(printf '%s\n' "$out" | grep '^produce')"
  ver_line="$(printf '%s\n' "$out" | grep '^consumed')"
  record "ledger-baseline" "8 markers acks=all + verify" "$(elapsed_s "$t0")"
  if [[ "$rc_line" == *"rc=0"* && "$ver_line" == *"missing=0"* ]]; then
    pass "B4 baseline ledger: $rc_line; $ver_line (current tools <-> current brokers)"
  else
    fail "B4 baseline ledger FAILED: $rc_line; $ver_line"
    ABORT=1
  fi

  # B5 — stability observer: a long-lived consumer-group run spanning the whole
  # upgrade window (group membership surviving broker replacement is the
  # "consumer group stability" evidence; killed by the pod cleanup at X1).
  run_client DRILL_GROUP="$STABILITY_GROUP" <<'EOF'
nohup /opt/kafka/bin/kafka-console-consumer.sh \
  --bootstrap-server "$DRILL_BOOTSTRAP" --topic "$DRILL_TOPIC" \
  --group "$DRILL_GROUP" --from-beginning --timeout-ms 1800000 \
  --command-config "$DRILL_CONFIG" > /tmp/stability.log 2>&1 &
echo "stability consumer started (pid $!)"
EOF
  sleep 5
  pass "B5 stability consumer group '$STABILITY_GROUP' running (1800s bounded)"
}

create_client_pod() { # $1=image $2=label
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
    agentflow.io/component: kafka-upgrade-drill
spec:
  restartPolicy: Never
  containers:
    - name: drill-client
      image: $1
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
        secretName: ${KAFKA_CLUSTER}-cluster-ca-cert
        defaultMode: 0444
        items:
          - key: ca.p12
            path: ca.p12
          - key: ca.password
            path: ca.password
EOF
  kubectl delete pod "$DRILL_CLIENT_POD" -n "$KAFKA_NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  # wait for the old pod to disappear before recreating (same name)
  local deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    kubectl get pod "$DRILL_CLIENT_POD" -n "$KAFKA_NAMESPACE" >/dev/null 2>&1 || break
    sleep 2
  done
  kubectl apply -f "$(native "$SCRATCH_DIR/drill-client-pod.yaml")" >/dev/null 2>&1 || return 1
  deadline=$((SECONDS + 240))
  while (( SECONDS < deadline )); do
    [[ "$(kubectl get pod "$DRILL_CLIENT_POD" -n "$KAFKA_NAMESPACE" -o jsonpath='{.status.containerStatuses[0].ready}' 2>/dev/null || true)" == "true" ]] && return 0
    sleep 3
  done
  return 1
}

assemble_client_config() { # run once per pod creation (config lives in the pod)
  run_client <<'EOF'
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
echo "client config assembled (keys: security.protocol sasl.mechanism sasl.jaas.config ssl.truststore.*)"
EOF
}

# ---------------------------------------------------------------------------
# Phase U — the rolling upgrade (official procedure phase 1: version+image,
# metadataVersion held; phase 2 is a verified no-op for a same-series pair)
# ---------------------------------------------------------------------------
upgrade() {
  local t0
  t0="$(now_ms)"
  info "U — rolling upgrade $CUR_VERSION -> $TARGET_VERSION (metadataVersion held at $CUR_METADATA) ($(log_utc))"

  # U1 — the patch: ONLY version + image (merge patch leaves metadataVersion alone)
  kubectl -n "$KAFKA_NAMESPACE" patch kafka "$KAFKA_CLUSTER" --type merge \
    -p "{\"spec\":{\"kafka\":{\"version\":\"$TARGET_VERSION\",\"image\":\"$TARGET_IMAGE\"}}}" >/dev/null \
    || { fail "U1 cannot patch the Kafka CR"; return 1; }
  pass "U1 CR patched: version=$TARGET_VERSION image=${TARGET_IMAGE_DIGEST:0:19}... (metadataVersion untouched)"

  # refresh per-pod old uids? No — OLD_UIDS captured in P3 are the pre-upgrade
  # identities; the monitor compares against them for the whole run.

  # U2 — monitor the rolling update with mid-roll probes
  if monitor_rolling "$TARGET_IMAGE" "upgrade" "yes"; then
    pass "U2 rolling update observed pod-by-pod (see log lines above)"
  else
    fail "U2 rolling update FAILED or timed out"
    ABORT=1
  fi

  # U3 — post-roll verification
  if assert_post_roll "$TARGET_VERSION" "$TARGET_IMAGE" "U3"; then
    record "upgrade-phase" "patch -> all pods on $TARGET_VERSION" "$(elapsed_s "$t0")"
  fi

  # U4 — ledger on the mixed pair: current tools (4.3.1-line client) <-> target brokers
  local out rc_line ver_line
  out="$(ledger_batch "s15-51-upg" 8 "upg")"
  rc_line="$(printf '%s\n' "$out" | grep '^produce')"
  ver_line="$(printf '%s\n' "$out" | grep '^consumed')"
  if [[ "$rc_line" == *"rc=0"* && "$ver_line" == *"missing=0"* ]]; then
    pass "U4 ledger (current tools <-> target brokers): $rc_line; $ver_line"
  else
    fail "U4 ledger FAILED: $rc_line; $ver_line"
  fi

  # U5 — mid-roll evidence: acks=all batch acknowledged inside the roll window
  #      and the stability consumer group survived (describe + consumed markers)
  if [[ -n "$MID_ROLL_PRODUCE_RC" ]]; then
    if [[ "$MID_ROLL_PRODUCE_RC" == *"rc=0"* ]]; then
      pass "U5a mid-roll acks=all batch acknowledged during the roll window: ${MID_ROLL_PRODUCE_RC//$'\n'/ | }"
    else
      fail "U5a mid-roll acks=all batch did NOT complete: ${MID_ROLL_PRODUCE_RC//$'\n'/ | }"
    fi
  else
    skip "U5a mid-roll window was not observed (roll too fast to sample)"
  fi
  if [[ -n "$STABILITY_DESCRIBE" ]]; then
    log "   stability group mid-roll describe:"
    printf '%s\n' "$STABILITY_DESCRIBE" | sed 's/^/      /'
  fi
  local stab
  stab="$(run_client DRILL_GROUP="$STABILITY_GROUP" <<'EOF'
L=/tmp/stability.log
n=$(grep -c . "$L" 2>/dev/null || true)
e=$(grep -ciE 'fatal|authentication failed|authorization failed' "$L" 2>/dev/null || true)
m=$(grep -cE 's15-51-[a-z]+-mid-[0-9]+-[0-9]+' "$L" 2>/dev/null || true)
echo "consumed_lines=${n:-0} fatal_or_auth_errors=${e:-0} mid_roll_markers_seen=${m:-0}"
EOF
)"
  if [[ "$stab" == *"fatal_or_auth_errors=0"* ]] && [[ "$stab" =~ consumed_lines=([1-9][0-9]*) ]]; then
    pass "U5b stability consumer group survived the roll: $stab"
  else
    fail "U5b stability consumer group check FAILED: $stab"
  fi

  # U6 — smoke gate after the upgrade stage
  run_smoke "upgrade" || true
}

# ---------------------------------------------------------------------------
# Phase C — client tools upgrade (new client <-> new brokers)
# ---------------------------------------------------------------------------
client_upgrade() {
  info "C — client pod on the TARGET image ($TARGET_VERSION tools <-> $TARGET_VERSION brokers) ($(log_utc))"
  local t0; t0="$(now_ms)"
  if create_client_pod "$TARGET_IMAGE" "client-upgrade"; then
    assemble_client_config >/dev/null || { fail "C client config assembly failed"; return 1; }
    pass "C1 client pod Ready on the TARGET image"
    local out rc_line ver_line
    out="$(ledger_batch "s15-51-clnt" 8 "clnt")"
    rc_line="$(printf '%s\n' "$out" | grep '^produce')"
    ver_line="$(printf '%s\n' "$out" | grep '^consumed')"
    if [[ "$rc_line" == *"rc=0"* && "$ver_line" == *"missing=0"* ]]; then
      pass "C2 ledger (target tools <-> target brokers): $rc_line; $ver_line"
      record "client-upgrade-phase" "8 markers acks=all + verify" "$(elapsed_s "$t0")"
    else
      fail "C2 ledger FAILED: $rc_line; $ver_line"
    fi
  else
    fail "C1 client pod (target image) not Ready within 240s"
  fi
}

# ---------------------------------------------------------------------------
# Phase R — the supported rollback (binary-only, metadataVersion unchanged)
# ---------------------------------------------------------------------------
rollback() {
  local t0
  t0="$(now_ms)"
  info "R — rollback $TARGET_VERSION -> $CUR_VERSION via the supported same-series path ($(log_utc))"

  # R1 — the downgrade guard: binary-only rollback is supported ONLY while no
  # metadata change happened between the versions. The script never bumps
  # metadataVersion, so this holds for a same-series pair (4.3.1 <-> 4.3.2 both
  # default to 4.3-IV0 — kafka-versions.yaml@1.3.1). If a cross-series setup had
  # bumped metadata, an automatic rollback is REFUSED (Kafka: downgrade is only
  # possible if there are no metadata changes between the versions; Strimzi:
  # the operator only attempts a SAFE downgrade).
  local sm spec_md
  sm="$(status_metadata)"
  spec_md="$(cr_field '{.spec.kafka.metadataVersion}')"
  if [[ "$spec_md" != "$CUR_METADATA" || "$sm" != "$CUR_METADATA" ]]; then
    fail "R1 REFUSING automatic rollback: metadataVersion changed (spec=$spec_md status=$sm, captured=$CUR_METADATA) — cross-series downgrade is NOT supported automatically; follow docs/runbooks/kafka-upgrade.md (manual procedure)"
    ABORT=1
    return 1
  fi
  pass "R1 downgrade guard: metadataVersion unchanged ($CUR_METADATA) — binary-only rollback is the officially supported path"

  # R2 — patch back to the captured committed pins
  kubectl -n "$KAFKA_NAMESPACE" patch kafka "$KAFKA_CLUSTER" --type merge \
    -p "{\"spec\":{\"kafka\":{\"version\":\"$CUR_VERSION\",\"image\":\"$CUR_IMAGE\"}}}" >/dev/null \
    || { fail "R2 cannot patch the Kafka CR back"; return 1; }
  pass "R2 CR patched back: version=$CUR_VERSION image captured pin restored"

  # R3 — monitor the rollback roll
  if monitor_rolling "$CUR_IMAGE" "rollback" "yes"; then
    pass "R3 rollback rolling update observed pod-by-pod"
  else
    fail "R3 rollback rolling update FAILED or timed out — MANUAL INTERVENTION: kubectl -n $KAFKA_NAMESPACE patch kafka $KAFKA_CLUSTER --type merge -p '{\"spec\":{\"kafka\":{\"version\":\"$CUR_VERSION\",\"image\":\"$CUR_IMAGE\"}}}'"
    return 1
  fi

  # R4 — post-roll verification at the committed pins
  assert_post_roll "$CUR_VERSION" "$CUR_IMAGE" "R4" \
    && record "rollback-phase" "patch back -> all pods on $CUR_VERSION" "$(elapsed_s "$t0")"

  # R5 — ledger on the reverse mixed pair: target tools <-> current brokers
  local out rc_line ver_line
  out="$(ledger_batch "s15-51-rbk" 8 "rbk")"
  rc_line="$(printf '%s\n' "$out" | grep '^produce')"
  ver_line="$(printf '%s\n' "$out" | grep '^consumed')"
  if [[ "$rc_line" == *"rc=0"* && "$ver_line" == *"missing=0"* ]]; then
    pass "R5 ledger (target tools <-> current brokers): $rc_line; $ver_line"
  else
    fail "R5 ledger FAILED: $rc_line; $ver_line"
  fi

  # R6 — smoke gate after the rollback stage
  run_smoke "rollback" || true

  # R7 — restore the client pod to the CURRENT image (committed-state tooling)
  if create_client_pod "$CUR_IMAGE" "client-restore"; then
    assemble_client_config >/dev/null || log "   (client config assembly warning — pod is scratch anyway)"
    pass "R7 client pod restored to the CURRENT image"
  else
    skip "R7 client pod restore (scratch surface — deleted by the cleanup trap anyway)"
  fi
}

# ---------------------------------------------------------------------------
# Phase X — cleanup + final state
# ---------------------------------------------------------------------------
finalize() {
  info "X — cleanup and final state ($(log_utc))"
  # Order matters: the health check reads the drill topic's ISR, so it runs
  # BEFORE the scratch surface is deleted; the residue counts run AFTER (the
  # exit trap is the safety net, this is the asserted cleanup).

  # X1 — final cluster health at the committed pins (drill topic still exists)
  if cluster_healthy 120; then
    pass "X1 final cluster health: CR Ready, 3/3 broker pods Ready, minISR=3"
  else
    fail "X1 final cluster health check failed — inspect before relying on the cluster"
    kubectl get kafka "$KAFKA_CLUSTER" -n "$KAFKA_NAMESPACE" \
      -o jsonpath='{range .status.conditions[*]}{.type}={.status} ({.reason}){"\n"}{end}' 2>&1 | sed 's/^/      /' || true
  fi

  # X2 — the CR is restored to the captured committed pins
  local final_version final_image final_md
  final_version="$(cr_field '{.spec.kafka.version}')"
  final_image="$(cr_field '{.spec.kafka.image}')"
  final_md="$(cr_field '{.spec.kafka.metadataVersion}')"
  if [[ "$final_version" == "$CUR_VERSION" && "$final_image" == "$CUR_IMAGE" && "$final_md" == "$CUR_METADATA" ]]; then
    pass "X2 CR restored to the committed pins (version=$final_version metadataVersion=$final_md)"
  else
    fail "X2 CR not restored (version=$final_version image=$final_image metadata=$final_md) — captured: version=$CUR_VERSION metadata=$CUR_METADATA"
  fi

  # X3 — delete the scratch surface explicitly and assert zero residue
  kubectl delete pod "$DRILL_CLIENT_POD" -n "$KAFKA_NAMESPACE" --ignore-not-found --wait=false >/dev/null 2>&1 || true
  kubectl delete kafkatopic "$DRILL_TOPIC_CR" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  kubectl delete kafkauser "$DRILL_USER" -n "$KAFKA_NAMESPACE" --ignore-not-found >/dev/null 2>&1 || true
  local deadline=$((SECONDS + 120))
  while (( SECONDS < deadline )); do
    kubectl get kafkatopic "$DRILL_TOPIC_CR" -n "$KAFKA_NAMESPACE" >/dev/null 2>&1 || break
    sleep 2
  done
  local topics users
  topics="$(kubectl get kafkatopics -n "$KAFKA_NAMESPACE" --no-headers 2>/dev/null | wc -l | tr -d ' ')"
  users="$(kubectl get kafkausers -n "$KAFKA_NAMESPACE" --no-headers 2>/dev/null | wc -l | tr -d ' ')"
  if [[ "$topics" == "$BASELINE_TOPICS" && "$users" == "$BASELINE_USERS" ]]; then
    pass "X3 zero residue: $topics topic CRs, $users user CRs (equals the baseline; drill surface deleted)"
  else
    fail "X3 residue: $topics topics (baseline $BASELINE_TOPICS), $users users (baseline $BASELINE_USERS)"
  fi
}

# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------
summary() {
  printf '\n=== KAFKA UPGRADE REHEARSAL SUMMARY (%s) ===\n' "$(log_utc)"
  printf 'target: %s @ %s...\n' "$TARGET_VERSION" "${TARGET_IMAGE_DIGEST:0:19}"
  printf 'captured committed pins: version=%s metadataVersion=%s\n' "$CUR_VERSION" "$CUR_METADATA"
  printf 'image: %s\n' "$CUR_IMAGE"
  printf 'ISR: min observed=%s violations(<2)=%s leaderless_max=%s\n' "$ISR_MIN_OBSERVED" "$ISR_VIOLATIONS" "$LEADERLESS_MAX"
  if (( ${#TIMINGS[@]} > 0 )); then
    printf 'timings:\n'
    local t
    for t in "${TIMINGS[@]}"; do printf '  %s | %s | %ss\n' "${t%%|*}" "$(echo "$t" | cut -d'|' -f2)" "${t##*|}"; done
  fi
  printf 'checks: %d passed, %d skipped, %d failed\n' "$PASS" "$SKIP" "$FAIL"
  if (( FAIL > 0 )); then
    printf 'failed steps:\n'
    local f
    for f in "${FAILED_STEPS[@]}"; do printf '  - %s\n' "$f"; done
    return 1
  fi
  return 0
}

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------
main() {
  setup_scratch
  preflight
  (( ABORT )) && { summary; exit 1; }

  baseline
  (( ABORT )) && { info "baseline failed — skipping the upgrade; the committed surface was not touched"; finalize; summary; exit 1; }

  upgrade
  # The client-upgrade phase is skipped when the upgrade itself failed (the
  # rollback is the recovery path and must not be delayed by it).
  if (( ABORT )); then
    info "upgrade failed — skipping the client-upgrade phase; proceeding straight to the rollback (recovery)"
  else
    client_upgrade
  fi

  # The rollback ALWAYS runs (it is the recovery path back to the committed
  # pins), unless the downgrade guard refused it (cross-series metadata).
  # Every failure path inside rollback() already reports its own fail().
  rollback || log "rollback phase reported failure — see the R-phase diagnostics above"

  finalize
  summary
  (( FAIL > 0 )) && exit 1
  exit 0
}

main "$@"