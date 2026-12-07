#!/usr/bin/env bash
#
# Kafka durability gate (S15-40).
#
# Asserts the acceptance criteria of S15-40 against the committed Kafka broker
# configuration (infra/kafka/cluster/kafka.yaml + ha-durability-overlay.yaml +
# node-pools/*.yaml, ADR-030 §9):
#
#   1. Base broker config (kafka.yaml) — the LOCAL durability baseline: the
#      five replication keys pinned to 1/1/1/1/1 (an RF>1 internal topic cannot
#      form on the single-node local profile, so the local profile promises no
#      durability beyond the pod), PLUS the shared safety/limit keys correct
#      for every profile: unclean.leader.election.enable=false (never elect an
#      out-of-sync leader — it would truncate committed records), a bounded
#      message.max.bytes, and the pinned request/network/thread limits.
#   2. HA durability overlay (ha-durability-overlay.yaml) — a JSON Merge Patch
#      carrying exactly the five replication keys at the 3-broker HA values
#      (RF 3 / min.insync.replicas 2 / offsets 3 / transaction log 3 / txn
#      min ISR 2) and nothing else (the shared keys live in the base CR; a
#      merge patch must not override them).
#   3. Cross-consistency — the overlay's RF (3) must not exceed the HA
#      profiles' broker count (ha-test 3 dual-role nodes, prod-like 3 dedicated
#      brokers); min.insync.replicas (2) must stay < RF and >= 2. The RF/min
#      ISR parameters match the actual number of brokers.
#   4. JVM heap sizing — every node pool's -Xmx heap sits inside its pod memory
#      limit (heap <= memory limit), so the JVM cannot be OOMKilled by its own
#      heap.
#   5. Self-tests — planted tampering must be REJECTED: unclean leader election
#      flipped to true, the message size limit removed, the overlay min ISR
#      dropped to 1, an HA pool scaled below the replication factor, the JVM
#      heap raised above the memory limit — a gate that cannot fail is not a
#      gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a manifest cannot be read.
#
# Usage:
#   bash scripts/check-kafka-durability.sh
#   bash scripts/check-kafka-durability.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — python3 is a native binary, which does not
# resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
CLUSTER_DIR="$ROOT_NATIVE/infra/kafka/cluster"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  # Print the header comment block (everything after the shebang until the
  # first non-comment line), minus the leading '#' markers.
  awk 'NR>1 && /^#/ {sub(/^# ?/, ""); print; next} NR>1 {exit}' "$0"
  exit 0
}

while (($#)); do
  case "$1" in
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

# Interpreter detection: the CI runner's python3 ships PyYAML (the sibling
# gates' yaml checkers run under it). This development host's python3 may NOT
# (documented environment gap — Sprint 15 devlog), so fall back through the
# candidates and allow an explicit override.
GATE_PYTHON="${AGENTFLOW_GATE_PYTHON:-}"
if [ -z "$GATE_PYTHON" ]; then
  for cand in python3 python python3.11 python3.12; do
    if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import yaml' >/dev/null 2>&1; then
      GATE_PYTHON="$cand"
      break
    fi
  done
fi
[ -n "$GATE_PYTHON" ] \
  || die "no Python interpreter with PyYAML found (tried python3, python, python3.11, python3.12) — set AGENTFLOW_GATE_PYTHON to a yaml-capable interpreter"
log "interpreter: $GATE_PYTHON ($("$GATE_PYTHON" -c 'import yaml; print("PyYAML", yaml.__version__)' 2>/dev/null))"

# --------------------------------------------------------------------------
# Checker — one python process over a cluster directory (kafka.yaml +
# ha-durability-overlay.yaml + node-pools/*.yaml). Self-tests pass a planted
# copy; the real gate passes the real directory.
# --------------------------------------------------------------------------
run_durability_checks() {
  "$GATE_PYTHON" - "$1" <<'PYEOF' || return 1
import glob
import os
import sys
import yaml

cluster_dir = sys.argv[1]

def die(msg):
    print('FAIL: %s' % msg, file=sys.stderr)
    sys.exit(1)

def read_docs(path):
    try:
        with open(path, encoding='utf-8') as f:
            docs = [d for d in yaml.safe_load_all(f) if d]
    except FileNotFoundError:
        die('%s is missing' % path)
    except yaml.YAMLError as exc:
        die('%s does not parse: %s' % (path, exc))
    if not docs:
        die('%s carries no YAML documents' % path)
    return docs

def read_one(path):
    docs = read_docs(path)
    if len(docs) != 1:
        die('%s must carry exactly one document, got %d' % (path, len(docs)))
    return docs[0]

# --- JVM / Kubernetes memory size parsing (binary units) ---
JVM_SUFFIX = {'b': 1, 'k': 1024, 'm': 1024**2, 'g': 1024**3}

def parse_jvm_size(value):
    s = str(value).strip().lower()
    if s and s[-1] in JVM_SUFFIX:
        return int(s[:-1]) * JVM_SUFFIX[s[-1]]
    return int(s)

def parse_k8s_memory(value):
    s = str(value).strip()
    for suffix, mult in (('Gi', 1024**3), ('Mi', 1024**2), ('Ki', 1024),
                         ('G', 10**9), ('M', 10**6), ('K', 10**3)):
        if s.endswith(suffix):
            return int(s[:-len(suffix)]) * mult
    return int(s)

# --- Gate 1: base broker config — local baseline + shared safety/limit keys ---
kafka_doc = read_one(os.path.join(cluster_dir, 'kafka.yaml'))
kafka_spec = ((kafka_doc.get('spec') or {}).get('kafka') or {})
config = kafka_spec.get('config')
if not isinstance(config, dict):
    die('spec.kafka.config must pin the broker config, got %r' % (config,))
baseline = {
    'offsets.topic.replication.factor': 1,
    'transaction.state.log.replication.factor': 1,
    'transaction.state.log.min.isr': 1,
    'default.replication.factor': 1,
    'min.insync.replicas': 1,
}
for key, expected in baseline.items():
    if config.get(key) != expected:
        die('spec.kafka.config %s must be %d — the LOCAL baseline (an RF>1 internal topic cannot form on the single-node local profile; the local profile promises no durability; the HA profiles apply ha-durability-overlay.yaml), got %r' % (key, expected, config.get(key)))
shared = {
    'unclean.leader.election.enable': False,
    'message.max.bytes': 1048576,
    'num.network.threads': 3,
    'num.io.threads': 8,
}
for key, expected in shared.items():
    if config.get(key) != expected:
        die('spec.kafka.config %s must be %r (the shared safety/limit key, correct for every profile — S15-40), got %r' % (key, expected, config.get(key)))

# --- Gate 2: HA durability overlay — exactly the five replication keys ---
overlay_doc = read_one(os.path.join(cluster_dir, 'ha-durability-overlay.yaml'))
overlay_config = (((overlay_doc.get('spec') or {}).get('kafka') or {}).get('config'))
if not isinstance(overlay_config, dict):
    die('ha-durability-overlay.yaml must be a JSON Merge Patch carrying spec.kafka.config, got %r' % (overlay_config,))
ha_values = {
    'offsets.topic.replication.factor': 3,
    'transaction.state.log.replication.factor': 3,
    'transaction.state.log.min.isr': 2,
    'default.replication.factor': 3,
    'min.insync.replicas': 2,
}
for key, expected in ha_values.items():
    if overlay_config.get(key) != expected:
        die('ha-durability-overlay.yaml spec.kafka.config %s must be %d (the 3-broker HA durability value, ADR-030 §9), got %r' % (key, expected, overlay_config.get(key)))
extra = set(overlay_config) - set(ha_values)
if extra:
    die('ha-durability-overlay.yaml must carry ONLY the five replication keys (the shared safety/limit keys live in the base CR and a merge patch must not override them), got extra keys %r' % (sorted(extra),))

rf = overlay_config['default.replication.factor']
min_isr = overlay_config['min.insync.replicas']
if not min_isr < rf:
    die('ha-durability-overlay.yaml min.insync.replicas (%d) must be < default.replication.factor (%d)' % (min_isr, rf))
if min_isr < 2:
    die('ha-durability-overlay.yaml min.insync.replicas must be >= 2 for a meaningful HA durability policy (acks=all over a quorum), got %d' % min_isr)

# --- Gate 3 + 4: node pools — broker count vs RF, JVM heap vs memory limit ---
pool_files = sorted(glob.glob(os.path.join(cluster_dir, 'node-pools', '*.yaml')))
if not pool_files:
    die('no node-pools/*.yaml found next to kafka.yaml — the CR has no cluster to associate with')
profile_broker_count = {}   # profile label -> broker-role replicas
pool_count = 0
for pool_path in pool_files:
    for pool_doc in read_docs(pool_path):
        pool_count += 1
        pool_meta = pool_doc.get('metadata') or {}
        labels = pool_meta.get('labels') or {}
        profile = labels.get('agentflow.io/profile', '?')
        pool_spec = pool_doc.get('spec') or {}
        roles = pool_spec.get('roles') or []
        replicas = pool_spec.get('replicas')
        if not isinstance(replicas, int):
            die('%s: pool %r must pin an integer replicas count' % (pool_path, pool_meta.get('name')))
        if 'broker' in roles:
            profile_broker_count[profile] = profile_broker_count.get(profile, 0) + replicas
        # Gate 4: the JVM heap must sit inside the pod memory limit.
        resources = pool_spec.get('resources') or {}
        limits = resources.get('limits') or {}
        jvm = pool_spec.get('jvmOptions') or {}
        mem_limit = limits.get('memory')
        xmx = jvm.get('-Xmx')
        if mem_limit is None or xmx is None:
            die('%s: pool %r must pin resources.limits.memory and jvmOptions.-Xmx (the S15-40 heap sizing contract)' % (pool_path, pool_meta.get('name')))
        heap = parse_jvm_size(xmx)
        limit = parse_k8s_memory(mem_limit)
        if heap > limit:
            die('%s: pool %r JVM heap (-Xmx %s = %d bytes) exceeds the pod memory limit (%s = %d bytes) — the JVM would be OOMKilled by its own heap' % (pool_path, pool_meta.get('name'), xmx, heap, mem_limit, limit))

# Gate 3: the HA profiles must have at least RF brokers so the overlay is
# satisfiable; applying it to a profile with fewer brokers would create
# under-replicated topics.
for ha_profile in ('ha-test', 'prod-like'):
    brokers = profile_broker_count.get(ha_profile)
    if brokers is None:
        die('no broker-role pool found for the %r profile — the HA durability overlay has no brokers to replicate over' % ha_profile)
    if brokers < rf:
        die('the %r profile has %d broker(s) but the overlay requires RF %d — applying the overlay there would create under-replicated topics' % (ha_profile, brokers, rf))

print('==> kafka broker durability: local baseline (RF/ISR 1/1/1/1/1) + shared safety/limit keys (unclean=false, bounded message.max.bytes, pinned thread limits); HA overlay (RF 3 / min ISR 2) matches the HA broker counts; every pool JVM heap inside its memory limit: OK (%d pools checked)' % pool_count)
PYEOF
}

echo "kafka-durability-gate (S15-40)"

log "-- Gate 1/5: base broker config — local baseline (RF/ISR 1/1/1/1/1) + shared safety/limit keys"
log "-- Gate 2/5: HA durability overlay — exactly five replication keys at RF 3 / min ISR 2"
log "-- Gate 3/5: cross-consistency — overlay RF/min ISR match the HA profiles' broker counts"
log "-- Gate 4/5: JVM heap sizing — every pool's -Xmx sits inside its pod memory limit"

TMP_DIR="$(mktemp -d "$ROOT/.kafka-durability-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

run_durability_checks "$CLUSTER_DIR" || fail "Gates 1-4: Kafka broker durability check failed"

log "-- Gate 5/5: self-tests — planted tampering must FAIL"

plant_and_expect_rejection() {
  # $1 = planted cluster dir, $2 = description
  local plant="$1" desc="$2"
  if run_durability_checks "$plant" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

plant_cluster_dir() {
  # $1 = plant name — copies kafka.yaml + ha-durability-overlay.yaml +
  # node-pools into a fresh plant dir. Echoes the NATIVE (Windows) path: the
  # plant scripts and the checker are native binaries, which do not resolve
  # MSYS paths like /d/Project/...
  local name="$1"
  local dir="$TMP_DIR/$name"
  mkdir -p "$dir/node-pools"
  cp "$CLUSTER_DIR/kafka.yaml" "$dir/kafka.yaml"
  cp "$CLUSTER_DIR/ha-durability-overlay.yaml" "$dir/ha-durability-overlay.yaml"
  for f in local.yaml ha-test.yaml prod-like.yaml; do
    cp "$CLUSTER_DIR/node-pools/$f" "$dir/node-pools/$f"
  done
  cygpath -w "$dir" 2>/dev/null || echo "$dir"
}

# 5a. Plant unclean.leader.election.enable: true (unsafe leader election).
PLANT="$(plant_cluster_dir plant-unclean-true)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      unclean.leader.election.enable: false\n'
assert text.count(old) == 1, 'plant: expected exactly one unclean.leader.election.enable line'
text = text.replace(old, '      unclean.leader.election.enable: true\n', 1)
assert '      unclean.leader.election.enable: true\n' in text, 'plant: expected the flag to flip'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "unclean leader election flipped to true"

# 5b. Plant removal of the message size limit.
PLANT="$(plant_cluster_dir plant-no-message-limit)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      message.max.bytes: 1048576\n'
assert text.count(old) == 1, 'plant: expected exactly one message.max.bytes line'
text = text.replace(old, '', 1)
assert 'message.max.bytes' not in text, 'plant: expected the message size limit to be gone'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "message size limit removed"

# 5c. Plant dropping the overlay min ISR to 1.
PLANT="$(plant_cluster_dir plant-overlay-isr-one)"
"$GATE_PYTHON" - "$PLANT/ha-durability-overlay.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      min.insync.replicas: 2\n'
assert text.count(old) == 1, 'plant: expected exactly one overlay min.insync.replicas line'
text = text.replace(old, '      min.insync.replicas: 1\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "overlay min.insync.replicas dropped to 1"

# 5d. Plant scaling the ha-test pool below the replication factor.
PLANT="$(plant_cluster_dir plant-ha-two-brokers)"
"$GATE_PYTHON" - "$PLANT/node-pools/ha-test.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '  replicas: 3\n'
assert text.count(old) == 1, 'plant: expected exactly one replicas line in ha-test.yaml'
text = text.replace(old, '  replicas: 2\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "ha-test pool scaled below the replication factor"

# 5e. Plant raising the local JVM heap above the pod memory limit.
PLANT="$(plant_cluster_dir plant-heap-over-limit)"
"$GATE_PYTHON" - "$PLANT/node-pools/local.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    -Xmx: 1g'
assert text.count(old) == 1, 'plant: expected exactly one -Xmx line in local.yaml'
text = text.replace(old, '    -Xmx: 3g', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "JVM heap raised above the pod memory limit"

echo
echo "==> KAFKA DURABILITY GATE: PASS"
log "kafka.yaml: LOCAL baseline RF/ISR 1/1/1/1/1 (the single-node local profile promises no durability) + shared safety/limit keys (unclean.leader.election.enable=false, bounded message.max.bytes, pinned thread limits) correct for every profile"
log "ha-durability-overlay.yaml: exactly the five replication keys at RF 3 / min.insync.replicas 2 (the 3-broker HA durability contract, ADR-030 §9); the shared keys survive the merge untouched"
log "overlay RF (3) / min ISR (2) match the HA profiles' broker counts (ha-test 3, prod-like 3); min ISR < RF and >= 2"
log "every node pool's JVM heap (-Xmx) sits inside its pod memory limit"
log "self-tests reject planted unclean election, removed message limit, overlay min ISR 1, HA pool below RF, heap over limit"