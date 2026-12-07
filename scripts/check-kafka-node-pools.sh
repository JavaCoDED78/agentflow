#!/usr/bin/env bash
#
# Kafka node pools gate (S15-37).
#
# Asserts the acceptance criteria of S15-37 against the committed KafkaNodePool
# manifests (infra/kafka/cluster/, ADR-030 §4):
#
#   1. Namespace — the agentflow-kafka namespace exists as a Git-managed
#      manifest (dedicated namespace, never the app namespace).
#   2. Schema shape — every document is a kafka.strimzi.io/v1 KafkaNodePool in
#      agentflow-kafka carrying the strimzi.io/cluster: agentflow-kafka
#      association label and its profile label; roles are a non-empty
#      duplicate-free subset of {controller, broker}; storage is jbod with
#      persistent-claim volumes, deleteClaim EXPLICITLY false on every volume
#      and exactly one kraftMetadata: shared volume; the kind profiles pin
#      class: standard; every pool carries bounded resources and a JVM heap.
#   3. Profile contracts — local: exactly one dual-role node, explicitly
#      non-HA (quorum 1, majority 1, tolerates 0 failures), no anti-affinity
#      (the single-node kind cluster must be able to schedule it); ha-test:
#      three dual-role nodes (quorum 3, majority 2, tolerates one failure),
#      no hard anti-affinity; prod-like: dedicated controller pool (3 voters)
#      + broker pool (>=3 brokers), hard per-node anti-affinity and zone
#      topology spread on every pool, selectors matching the pool's own pod
#      label. The controller-voter count is odd in every profile, and every
#      profile covers both roles across its pools (KRaft requirement).
#   4. Forbidden material — no ZooKeeper anywhere (KRaft-only since Strimzi
#      1.0), no external exposure (Service/Ingress/LoadBalancer/NodePort/
#      hostNetwork), no credential material, no v1beta API versions.
#   5. Self-tests — planted tampering (deleteClaim flipped to true, the
#      strimzi.io/cluster label removed, an invalid role planted, the
#      prod-like anti-affinity downgraded, the local profile scaled to 2
#      replicas) must be REJECTED by the checker — a gate that cannot fail is
#      not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a manifest cannot be read.
#
# Usage:
#   bash scripts/check-kafka-node-pools.sh
#   bash scripts/check-kafka-node-pools.sh --help
set -uo pipefail

CLUSTER="agentflow-kafka"
# The app namespace must NEVER appear in these manifests (dedicated namespace).
APP_NAMESPACE="agentflow-local"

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
# Checker — one python process over a cluster directory (namespace.yaml +
# node-pools/*.yaml). Self-tests pass a planted copy; the real gate passes the
# real directory.
# --------------------------------------------------------------------------
run_pool_checks() {
  "$GATE_PYTHON" - "$1" "$CLUSTER" "$APP_NAMESPACE" <<'PYEOF' || return 1
import re
import sys
import yaml

cluster_dir, cluster, app_ns = sys.argv[1:4]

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

def read_text(path):
    try:
        with open(path, encoding='utf-8') as f:
            return f.read()
    except FileNotFoundError:
        die('%s is missing' % path)

# --- Gate 1: the namespace manifest ---
ns_docs = read_docs(cluster_dir + '/namespace.yaml')
if len(ns_docs) != 1:
    die('namespace.yaml must carry exactly one document, got %d' % len(ns_docs))
ns = ns_docs[0]
if ns.get('apiVersion') != 'v1' or ns.get('kind') != 'Namespace':
    die('namespace.yaml must be a core/v1 Namespace')
if ns.get('metadata', {}).get('name') != cluster:
    die('namespace.yaml must create the %r namespace' % cluster)
ns_labels = ns.get('metadata', {}).get('labels', {})
if ns_labels.get('app.kubernetes.io/part-of') != 'agentflow':
    die('namespace.yaml must carry app.kubernetes.io/part-of: agentflow')
if ns_labels.get('agentflow.io/component') != 'messaging':
    die('namespace.yaml must carry agentflow.io/component: messaging')
if app_ns in '\n'.join(line for line in read_text(cluster_dir + '/namespace.yaml').splitlines() if not line.lstrip().startswith('#')):
    die('namespace.yaml references the app namespace %r - the Kafka namespace is dedicated' % app_ns)

# --- Gate 2+3: per-profile pool contracts ---
# Expected shape per file. 'replicas' pins the exact count; 'min_replicas' a
# lower bound. 'class' is the pinned StorageClass for the kind profiles
# (None = the target cluster supplies its own default).
EXPECTED = {
    'local.yaml': {
        'profile': 'local-non-ha',
        'pools': {
            'dual-role': {'replicas': 1, 'roles': {'controller', 'broker'}},
        },
        'class': 'standard',
        'forbid_anti_affinity': True,
    },
    'ha-test.yaml': {
        'profile': 'ha-test',
        'pools': {
            'dual-role': {'replicas': 3, 'roles': {'controller', 'broker'}},
        },
        'class': 'standard',
        'forbid_anti_affinity': True,
    },
    'prod-like.yaml': {
        'profile': 'prod-like',
        'pools': {
            'controller': {'replicas': 3, 'roles': {'controller'}},
            'broker': {'min_replicas': 3, 'roles': {'broker'}},
        },
        'class': None,
        'forbid_anti_affinity': False,
    },
}

VALID_ROLES = {'controller', 'broker'}

def check_storage(pool_name, spec, require_class):
    storage = spec.get('storage')
    if not isinstance(storage, dict):
        die('pool %r: spec.storage is required' % pool_name)
    if storage.get('type') != 'jbod':
        die('pool %r: storage.type must be jbod (the official Strimzi 1.3.1 single-volume layout)' % pool_name)
    if require_class:
        if storage.get('class') != require_class:
            die('pool %r: storage.class must be %r for the kind profiles (ADR-030 §5)' % (pool_name, require_class))
    volumes = storage.get('volumes')
    if not isinstance(volumes, list) or not volumes:
        die('pool %r: storage.volumes must be a non-empty list' % pool_name)
    seen_ids = set()
    shared = 0
    for vol in volumes:
        vid = vol.get('id')
        if not isinstance(vid, int):
            die('pool %r: every jbod volume needs an integer id' % pool_name)
        if vid in seen_ids:
            die('pool %r: duplicate jbod volume id %s' % (pool_name, vid))
        seen_ids.add(vid)
        if vol.get('type') != 'persistent-claim':
            die('pool %r: volume %s must be persistent-claim (broker data never ephemeral)' % (pool_name, vid))
        if not isinstance(vol.get('size'), str) or not vol.get('size'):
            die('pool %r: volume %s needs an explicit size' % (pool_name, vid))
        # ADR-030 §5: the PVC must survive CR deletion/rollback. The 1.3.1
        # schema default is already false - require the EXPLICIT pin.
        if vol.get('deleteClaim') is not False:
            die('pool %r: volume %s must pin deleteClaim: false explicitly (ADR-030 §5)' % (pool_name, vid))
        if vol.get('kraftMetadata') == 'shared':
            shared += 1
        elif 'kraftMetadata' in vol:
            die('pool %r: volume %s kraftMetadata must be "shared" or absent' % (pool_name, vid))
    if shared != 1:
        die('pool %r: exactly one volume must carry kraftMetadata: shared (got %d)' % (pool_name, shared))

def check_sizing(pool_name, spec):
    resources = spec.get('resources')
    if not isinstance(resources, dict):
        die('pool %r: spec.resources is required (kind-feasibility envelope)' % pool_name)
    for side in ('requests', 'limits'):
        block = resources.get(side)
        if not isinstance(block, dict) or 'cpu' not in block or 'memory' not in block:
            die('pool %r: resources.%s must carry cpu and memory' % (pool_name, side))
    jvm = spec.get('jvmOptions')
    if not isinstance(jvm, dict) or '-Xmx' not in jvm:
        die('pool %r: jvmOptions must pin -Xmx (heap sized against the pod memory)' % pool_name)

def check_separation(pool_name, doc):
    pod = doc.get('spec', {}).get('template', {}).get('pod', {})
    labels = pod.get('metadata', {}).get('labels', {})
    if labels.get('agentflow.io/pool') != pool_name:
        die('pool %r: template.pod.metadata.labels must carry agentflow.io/pool: %s (the anti-affinity/spread selector relies on it)' % (pool_name, pool_name))
    selector = {'matchLabels': {'agentflow.io/pool': pool_name}}
    anti = pod.get('affinity', {}).get('podAntiAffinity', {})
    required = anti.get('requiredDuringSchedulingIgnoredDuringExecution')
    if not isinstance(required, list) or not required:
        die('pool %r: prod-like requires HARD podAntiAffinity (requiredDuringScheduling...)' % pool_name)
    for term in required:
        if term.get('topologyKey') != 'kubernetes.io/hostname':
            die('pool %r: podAntiAffinity must spread per worker node (topologyKey kubernetes.io/hostname)' % pool_name)
        if term.get('labelSelector') != selector:
            die('pool %r: podAntiAffinity labelSelector must match agentflow.io/pool: %s' % (pool_name, pool_name))
    spread = pod.get('topologySpreadConstraints')
    if not isinstance(spread, list) or not spread:
        die('pool %r: prod-like requires topologySpreadConstraints (zone balance)' % pool_name)
    zone_found = False
    for tsc in spread:
        if tsc.get('topologyKey') != 'topology.kubernetes.io/zone':
            continue
        zone_found = True
        if tsc.get('maxSkew') != 1:
            die('pool %r: zone spread maxSkew must be 1' % pool_name)
        if tsc.get('whenUnsatisfiable') != 'ScheduleAnyway':
            die('pool %r: zone spread must be ScheduleAnyway (soft - single-zone clusters stay schedulable)' % pool_name)
        if tsc.get('labelSelector') != selector:
            die('pool %r: topology spread labelSelector must match agentflow.io/pool: %s' % (pool_name, pool_name))
    if not zone_found:
        die('pool %r: topology spread must use topologyKey topology.kubernetes.io/zone' % pool_name)

def check_no_anti_affinity(pool_name, doc):
    pod = doc.get('spec', {}).get('template', {}).get('pod', {})
    anti = pod.get('affinity', {}).get('podAntiAffinity', {})
    if anti.get('requiredDuringSchedulingIgnoredDuringExecution'):
        die('pool %r: the single-node kind profiles must NOT carry hard anti-affinity (pods must schedule on one node)' % pool_name)
    if pod.get('topologySpreadConstraints'):
        die('pool %r: the single-node kind profiles must NOT carry topology spread constraints' % pool_name)

for filename, expectation in EXPECTED.items():
    path = cluster_dir + '/node-pools/' + filename
    docs = read_docs(path)
    raw = read_text(path)

    # --- Gate 4 (text level): forbidden material ---
    # Scan the declared code, not the prose: comment lines are inert at apply
    # time, and a comment naming the app namespace or ZooKeeper is documentation.
    code = '\n'.join(line for line in raw.splitlines() if not line.lstrip().startswith('#'))
    lowered = code.lower()
    if 'zookeeper' in lowered:
        die('%s references ZooKeeper - KRaft-only since Strimzi 1.0, never deploy ZooKeeper' % filename)
    if 'v1beta' in code:
        die('%s references a v1beta API version - Strimzi 1.3.1 CRs are v1-only' % filename)
    if app_ns in code:
        die('%s references the app namespace %r - the Kafka namespace is dedicated' % (filename, app_ns))
    for bad in ('type: LoadBalancer', 'type: NodePort', 'hostNetwork: true',
                'kind: Service', 'kind: Ingress', 'BEGIN PRIVATE',
                'hunter2', 'requirepass'):
        if bad in code:
            die('%s carries forbidden material %r' % (filename, bad))
    if re.search(r'\b(password|credential)\b', code, flags=re.IGNORECASE):
        die('%s carries credential-bearing material' % filename)

    # --- Gate 2: schema shape + profile contracts ---
    if len(docs) != len(expectation['pools']):
        die('%s must carry exactly %d pool document(s), got %d' % (filename, len(expectation['pools']), len(docs)))
    seen_pools = {}
    controller_voters = 0
    roles_union = set()
    for doc in docs:
        if doc.get('apiVersion') != 'kafka.strimzi.io/v1' or doc.get('kind') != 'KafkaNodePool':
            die('%s: every document must be a kafka.strimzi.io/v1 KafkaNodePool' % filename)
        meta = doc.get('metadata', {})
        pool_name = meta.get('name')
        if pool_name not in expectation['pools']:
            die('%s: unexpected pool name %r (expected %s)' % (filename, pool_name, sorted(expectation['pools'])))
        if pool_name in seen_pools:
            die('%s: duplicate pool name %r' % (filename, pool_name))
        seen_pools[pool_name] = doc
        if meta.get('namespace') != cluster:
            die('%s: pool %r must live in the %r namespace' % (filename, pool_name, cluster))
        labels = meta.get('labels', {})
        if labels.get('strimzi.io/cluster') != cluster:
            die('%s: pool %r must carry the strimzi.io/cluster: %s association label (Strimzi 1.x pool->cluster association)' % (filename, pool_name, cluster))
        if labels.get('agentflow.io/profile') != expectation['profile']:
            die('%s: pool %r must carry agentflow.io/profile: %s' % (filename, pool_name, expectation['profile']))
        for key, value in (('app.kubernetes.io/name', 'agentflow'),
                           ('app.kubernetes.io/part-of', 'agentflow'),
                           ('app.kubernetes.io/component', 'messaging')):
            if labels.get(key) != value:
                die('%s: pool %r must carry %s: %s' % (filename, pool_name, key, value))

        spec = doc.get('spec', {})
        exp_pool = expectation['pools'][pool_name]
        roles = spec.get('roles')
        if not isinstance(roles, list) or not roles:
            die('%s: pool %r must declare explicit roles (S15-37 action)' % (filename, pool_name))
        if len(set(roles)) != len(roles):
            die('%s: pool %r has duplicate roles' % (filename, pool_name))
        if not set(roles) <= VALID_ROLES:
            die('%s: pool %r roles %s outside %s' % (filename, pool_name, roles, sorted(VALID_ROLES)))
        if set(roles) != exp_pool['roles']:
            die('%s: pool %r roles must be %s (got %s)' % (filename, pool_name, sorted(exp_pool['roles']), roles))
        roles_union |= set(roles)

        replicas = spec.get('replicas')
        if not isinstance(replicas, int) or replicas < 1:
            die('%s: pool %r needs a positive integer replicas' % (filename, pool_name))
        if 'replicas' in exp_pool and replicas != exp_pool['replicas']:
            die('%s: pool %r must have exactly %d replicas (got %d)' % (filename, pool_name, exp_pool['replicas'], replicas))
        if 'min_replicas' in exp_pool and replicas < exp_pool['min_replicas']:
            die('%s: pool %r needs >= %d replicas (got %d)' % (filename, pool_name, exp_pool['min_replicas'], replicas))
        if 'controller' in roles:
            controller_voters += replicas

        check_storage(pool_name, spec, expectation['class'])
        check_sizing(pool_name, spec)
        if expectation['forbid_anti_affinity']:
            check_no_anti_affinity(pool_name, doc)
        else:
            check_separation(pool_name, doc)

    if seen_pools and set(seen_pools) != set(expectation['pools']):
        die('%s: pool set %s != expected %s' % (filename, sorted(seen_pools), sorted(expectation['pools'])))
    # KRaft requirement: every profile runs controllers AND brokers.
    if roles_union != VALID_ROLES:
        die('%s: roles across pools must cover %s (got %s)' % (filename, sorted(VALID_ROLES), sorted(roles_union)))
    # Quorum math: an odd controller-voter count never splits ties worse.
    if controller_voters % 2 == 0:
        die('%s: controller voter count %d is even - an odd count is required for a clean majority (ADR-030 §4)' % (filename, controller_voters))

print('==> namespace + 3 profile files: v1 KafkaNodePool shape, association labels, roles/replica contracts, odd quorum, jbod storage with explicit deleteClaim: false, kind-pinned class, bounded resources + heap, prod-like separation, no ZooKeeper/external exposure/credential material: OK')
PYEOF
}

echo "kafka-node-pools-gate (S15-37)"

log "-- Gate 1/5: namespace manifest (agentflow-kafka, dedicated)"
log "-- Gate 2/5: schema shape — v1 KafkaNodePool, association labels, storage durability pins"
log "-- Gate 3/5: profile contracts — local non-HA / ha-test quorum / prod-like separation"
log "-- Gate 4/5: forbidden material — no ZooKeeper, no external exposure, no credentials"

TMP_DIR="$(mktemp -d "$ROOT/.kafka-nodepools-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

run_pool_checks "$CLUSTER_DIR" || fail "Gates 1-4: pool manifest check failed"

log "-- Gate 5/5: self-tests — planted tampering must FAIL"

plant_and_expect_rejection() {
  # $1 = planted cluster dir, $2 = description
  local plant="$1" desc="$2"
  if run_pool_checks "$plant" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

plant_cluster_dir() {
  # $1 = plant name — copies the real cluster dir into a fresh plant dir.
  # Echoes the NATIVE (Windows) path: the plant scripts and the checker are
  # native binaries, which do not resolve MSYS paths like /d/Project/...
  local name="$1"
  local dir="$TMP_DIR/$name"
  mkdir -p "$dir/node-pools"
  cp "$CLUSTER_DIR/namespace.yaml" "$dir/namespace.yaml"
  for f in local.yaml ha-test.yaml prod-like.yaml; do
    cp "$CLUSTER_DIR/node-pools/$f" "$dir/node-pools/$f"
  done
  cygpath -w "$dir" 2>/dev/null || echo "$dir"
}

# 5a. Plant deleteClaim: true in the ha-test profile (durability pin broken).
PLANT="$(plant_cluster_dir plant-deleteclaim)"
"$GATE_PYTHON" - "$PLANT/node-pools/ha-test.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        deleteClaim: false\n'
assert text.count(old) == 1, 'plant: expected exactly one deleteClaim field line'
text = text.replace(old, '        deleteClaim: true\n', 1)
assert '        deleteClaim: true\n' in text, 'plant: expected the deleteClaim field to flip'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "deleteClaim flipped to true (ha-test)"

# 5b. Plant removal of the strimzi.io/cluster association label (local).
PLANT="$(plant_cluster_dir plant-no-cluster-label)"
"$GATE_PYTHON" - "$PLANT/node-pools/local.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    strimzi.io/cluster: agentflow-kafka\n'
assert text.count(old) == 1, 'plant: expected exactly one strimzi.io/cluster label line'
text = text.replace(old, '', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "strimzi.io/cluster label removed (local)"

# 5c. Plant an invalid role (zookeeper) in the prod-like controller pool.
PLANT="$(plant_cluster_dir plant-invalid-role)"
"$GATE_PYTHON" - "$PLANT/node-pools/prod-like.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '  roles:\n    - controller\n'
assert text.count(old) == 1, 'plant: expected exactly one controller roles block'
text = text.replace(old, '  roles:\n    - zookeeper\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "zookeeper role planted (prod-like)"

# 5d. Plant downgrade of the prod-like hard anti-affinity (both pools).
PLANT="$(plant_cluster_dir plant-no-antiaffinity)"
"$GATE_PYTHON" - "$PLANT/node-pools/prod-like.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = 'requiredDuringSchedulingIgnoredDuringExecution'
assert text.count(old) == 2, 'plant: expected two required anti-affinity blocks'
text = text.replace(old, 'preferredDuringSchedulingIgnoredDuringExecution')
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "prod-like anti-affinity downgraded to preferred"

# 5e. Plant scaling the local profile to 2 replicas (non-HA shape broken).
PLANT="$(plant_cluster_dir plant-local-replicas)"
"$GATE_PYTHON" - "$PLANT/node-pools/local.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '  replicas: 1\n'
assert text.count(old) == 1, 'plant: expected exactly one replicas line'
text = text.replace(old, '  replicas: 2\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "local profile scaled to 2 replicas"

echo
echo "==> KAFKA NODE POOLS GATE: PASS"
log "namespace agentflow-kafka (Git-managed, dedicated)"
log "3 profile files: local (1 dual-role node, explicitly non-HA), ha-test (3 dual-role nodes, quorum 3/majority 2), prod-like (3 dedicated controllers + 3 dedicated brokers, hard anti-affinity + zone spread)"
log "v1 KafkaNodePool shape, strimzi.io/cluster association, odd controller-voter count, jbod storage with explicit deleteClaim: false, kind-pinned class: standard, bounded resources + JVM heap"
log "no ZooKeeper, no external exposure, no credential material, no v1beta"
log "self-tests reject planted deleteClaim flip, planted label removal, planted invalid role, planted anti-affinity downgrade, planted replica scaling"