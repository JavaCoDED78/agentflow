#!/usr/bin/env bash
#
# Kafka broker storage gate (S15-39).
#
# Asserts the acceptance criteria of S15-39 against the committed KafkaNodePool
# storage blocks (infra/kafka/cluster/, ADR-030 §5) and the storage contract
# document (infra/kafka/cluster/storage/README.md):
#
#   1. Storage contract document — storage/README.md exists and carries the
#      five contract sections: StorageClass decision, capacity/headroom/
#      filesystem, PVC lifecycle, expansion procedure, scheduling/pod
#      replacement. The document is the reviewed storage decision; the gate
#      fails if a section disappears.
#   2. Volume discipline — every jbod volume across every profile is
#      persistent-claim (never ephemeral — ephemeral loses broker data on pod
#      restart; the v1 schema has no existingClaim, so a shared claim is
#      structurally impossible), deleteClaim is EXPLICITLY false on every
#      volume, and exactly one volume per pool carries kraftMetadata: shared.
#   3. Size envelope — every pool's volume sizes are pinned to the reviewed
#      envelope (local 10Gi, ha-test 10Gi, prod-like controller 10Gi / broker
#      50Gi), valid Kubernetes quantities, >= the 1Gi floor. A size change is
#      a conscious contract change: it must land together with the envelope
#      document, or the gate fails.
#   4. No storage overrides — the pod template never re-declares volumes or
#      mounts over the broker data path (/var/lib/kafka): the operator owns
#      the storage wiring, a template override is an unsupported shape.
#   5. Self-tests — planted tampering (deleteClaim flipped to true, a volume
#      size changed, a volume turned ephemeral, a template volumeMount over
#      the data path, the storage document deleted) must be REJECTED by the
#      checker — a gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a manifest cannot be read.
#
# Usage:
#   bash scripts/check-kafka-storage.sh
#   bash scripts/check-kafka-storage.sh --help
set -uo pipefail

CLUSTER="agentflow-kafka"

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
# Checker — one python process over a cluster directory (node-pools/*.yaml +
# storage/README.md). Self-tests pass a planted copy; the real gate passes the
# real directory.
# --------------------------------------------------------------------------
run_storage_checks() {
  "$GATE_PYTHON" - "$1" <<'PYEOF' || return 1
import re
import sys
import yaml

cluster_dir = sys.argv[1]

def die(msg):
    print('FAIL: %s' % msg, file=sys.stderr)
    sys.exit(1)

def read_text(path):
    try:
        with open(path, encoding='utf-8') as f:
            return f.read()
    except FileNotFoundError:
        die('%s is missing' % path)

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

# --- Gate 1: the storage contract document ---
DOC_PATH = cluster_dir + '/storage/README.md'
doc_text = read_text(DOC_PATH)
REQUIRED_SECTIONS = [
    '## StorageClass decision',
    '## Capacity, headroom and filesystem',
    '## PVC lifecycle (CR deletion / rollback)',
    '## Expansion procedure',
    '## Scheduling and pod replacement',
]
for section in REQUIRED_SECTIONS:
    if section not in doc_text:
        die('storage/README.md must carry the %r section (the reviewed storage decision)' % section)
# The document must name the actual decisions, not just the headings.
for needle in ('standard', 'rancher.io/local-path', 'allowVolumeExpansion', 'deleteClaim: false'):
    if needle not in doc_text:
        die('storage/README.md must record %r (the S15-39 decisions)' % needle)

# --- Gates 2-4: per-profile storage contracts ---
# The reviewed size envelope (storage/README.md, "Capacity, headroom and
# filesystem"): kind profiles 10Gi per node; prod-like 10Gi controller /
# 50Gi broker (target envelope). A size change must land with the document.
QUANTITY_RE = re.compile(r'^[0-9]+(\.[0-9]+)?([EPTGMK]i?)?$')
SIZE_FLOOR_GIB = 1.0

def size_to_gib(size):
    m = re.match(r'^([0-9]+(\.[0-9]+)?)([EPTGMK]i?)?$', size)
    if not m:
        return None
    value = float(m.group(1))
    unit = (m.group(3) or '').lower()
    factors = {'': 1 / (1024 ** 3), 'k': 1024 / (1024 ** 3), 'm': 1024 ** 2 / (1024 ** 3),
               'g': 1, 'gi': 1, 't': 1024, 'ti': 1024, 'p': 1024 ** 2, 'pi': 1024 ** 2,
               'e': 1024 ** 3, 'ei': 1024 ** 3}
    return value * factors[unit]

EXPECTED = {
    'local.yaml': {
        'dual-role': {'0': '10Gi'},
    },
    'ha-test.yaml': {
        'dual-role': {'0': '10Gi'},
    },
    'prod-like.yaml': {
        'controller': {'0': '10Gi'},
        'broker': {'0': '50Gi'},
    },
}

DATA_PATH_PREFIX = '/var/lib/kafka'

def check_volume(pool_name, filename, vol):
    vid = vol.get('id')
    if not isinstance(vid, int):
        die('%s: pool %r: every jbod volume needs an integer id' % (filename, pool_name))
    # Gate 2: volume discipline — persistent-claim only, explicit deleteClaim.
    vtype = vol.get('type')
    if vtype != 'persistent-claim':
        die('%s: pool %r: volume %s must be persistent-claim (got %r — ephemeral loses '
            'broker data on pod restart; a shared claim is structurally impossible: '
            'the v1 jbod schema has no existingClaim)' % (filename, pool_name, vid, vtype))
    if vol.get('deleteClaim') is not False:
        die('%s: pool %r: volume %s must pin deleteClaim: false explicitly (ADR-030 §5)'
            % (filename, pool_name, vid))
    if vol.get('kraftMetadata') not in (None, 'shared'):
        die('%s: pool %r: volume %s kraftMetadata must be "shared" or absent' % (filename, pool_name, vid))
    # Gate 3: size envelope.
    size = vol.get('size')
    if not isinstance(size, str) or not size:
        die('%s: pool %r: volume %s needs an explicit size' % (filename, pool_name, vid))
    if not QUANTITY_RE.match(size):
        die('%s: pool %r: volume %s size %r is not a valid Kubernetes quantity'
            % (filename, pool_name, vid, size))
    gib = size_to_gib(size)
    if gib is None or gib < SIZE_FLOOR_GIB:
        die('%s: pool %r: volume %s size %s is below the %gGi floor'
            % (filename, pool_name, vid, size, SIZE_FLOOR_GIB))
    return size

def check_no_storage_override(pool_name, filename, doc):
    # Gate 4: the pod template never re-declares volumes or mounts over the
    # broker data path — the operator owns the storage wiring.
    pod_spec = doc.get('spec', {}).get('template', {}).get('pod', {}).get('spec')
    if not isinstance(pod_spec, dict):
        return
    if 'volumes' in pod_spec:
        die('%s: pool %r: template.pod.spec must not re-declare volumes (the operator '
            'owns the storage wiring)' % (filename, pool_name))
    for container in pod_spec.get('containers', []) or []:
        for mount in container.get('volumeMounts', []) or []:
            mount_path = mount.get('mountPath', '')
            if mount_path == DATA_PATH_PREFIX or mount_path.startswith(DATA_PATH_PREFIX + '/'):
                die('%s: pool %r: template.pod.spec must not mount over the broker data '
                    'path %s (unsupported storage override)' % (filename, pool_name, DATA_PATH_PREFIX))

for filename, pools in EXPECTED.items():
    path = cluster_dir + '/node-pools/' + filename
    docs = read_docs(path)
    seen = {}
    for doc in docs:
        if doc.get('apiVersion') != 'kafka.strimzi.io/v1' or doc.get('kind') != 'KafkaNodePool':
            die('%s: every document must be a kafka.strimzi.io/v1 KafkaNodePool' % filename)
        pool_name = doc.get('metadata', {}).get('name')
        if pool_name not in pools:
            die('%s: unexpected pool name %r (expected %s)' % (filename, pool_name, sorted(pools)))
        if pool_name in seen:
            die('%s: duplicate pool name %r' % (filename, pool_name))
        seen[pool_name] = doc

    if set(seen) != set(pools):
        die('%s: pool set %s != expected %s' % (filename, sorted(seen), sorted(pools)))

    for pool_name, expected_sizes in pools.items():
        doc = seen[pool_name]
        spec = doc.get('spec', {})
        storage = spec.get('storage')
        if not isinstance(storage, dict):
            die('%s: pool %r: spec.storage is required' % (filename, pool_name))
        if storage.get('type') != 'jbod':
            die('%s: pool %r: storage.type must be jbod' % (filename, pool_name))
        volumes = storage.get('volumes')
        if not isinstance(volumes, list) or not volumes:
            die('%s: pool %r: storage.volumes must be a non-empty list' % (filename, pool_name))
        shared = 0
        actual = {}
        for vol in volumes:
            size = check_volume(pool_name, filename, vol)
            actual[str(vol.get('id'))] = size
            if vol.get('kraftMetadata') == 'shared':
                shared += 1
        if shared != 1:
            die('%s: pool %r: exactly one volume must carry kraftMetadata: shared (got %d)'
                % (filename, pool_name, shared))
        if actual != expected_sizes:
            die('%s: pool %r: volume sizes %s != the reviewed envelope %s (storage/README.md) '
                '— a size change must land together with the envelope document'
                % (filename, pool_name, actual, expected_sizes))
        check_no_storage_override(pool_name, filename, doc)

print('==> storage contract document + 3 profile files: persistent-claim-only volumes with explicit deleteClaim: false, '
      'reviewed size envelope (10Gi/10Gi/10Gi/50Gi), no template storage overrides over the broker data path: OK')
PYEOF
}

echo "kafka-storage-gate (S15-39)"

log "-- Gate 1/5: storage contract document (storage/README.md sections + decisions)"
log "-- Gate 2/5: volume discipline — persistent-claim only, explicit deleteClaim: false, one kraftMetadata: shared"
log "-- Gate 3/5: size envelope — reviewed capacities per profile (a size change must land with the document)"
log "-- Gate 4/5: no storage overrides — the template never mounts over /var/lib/kafka"

TMP_DIR="$(mktemp -d "$ROOT/.kafka-storage-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

run_storage_checks "$CLUSTER_DIR" || fail "Gates 1-4: storage contract check failed"

log "-- Gate 5/5: self-tests — planted tampering must FAIL"

plant_and_expect_rejection() {
  # $1 = planted cluster dir, $2 = description
  local plant="$1" desc="$2"
  if run_storage_checks "$plant" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

plant_cluster_dir() {
  # $1 = plant name — copies the real cluster dir (namespace.yaml,
  # node-pools/, storage/) into a fresh plant dir. Echoes the NATIVE (Windows)
  # path: the plant scripts and the checker are native binaries, which do not
  # resolve MSYS paths like /d/Project/...
  local name="$1"
  local dir="$TMP_DIR/$name"
  mkdir -p "$dir/node-pools" "$dir/storage"
  cp "$CLUSTER_DIR/namespace.yaml" "$dir/namespace.yaml"
  for f in local.yaml ha-test.yaml prod-like.yaml; do
    cp "$CLUSTER_DIR/node-pools/$f" "$dir/node-pools/$f"
  done
  cp "$CLUSTER_DIR/storage/README.md" "$dir/storage/README.md"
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

# 5b. Plant a size change outside the reviewed envelope (local 10Gi -> 20Gi).
PLANT="$(plant_cluster_dir plant-size-change)"
"$GATE_PYTHON" - "$PLANT/node-pools/local.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        size: 10Gi\n'
assert text.count(old) == 1, 'plant: expected exactly one size field line'
text = text.replace(old, '        size: 20Gi\n', 1)
assert '        size: 20Gi\n' in text, 'plant: expected the size field to change'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "volume size changed outside the envelope (local 10Gi -> 20Gi)"

# 5c. Plant an ephemeral volume (broker data would be lost on pod restart).
PLANT="$(plant_cluster_dir plant-ephemeral)"
"$GATE_PYTHON" - "$PLANT/node-pools/local.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        type: persistent-claim\n'
assert text.count(old) == 1, 'plant: expected exactly one persistent-claim volume type'
text = text.replace(old, '        type: ephemeral\n', 1)
assert '        type: ephemeral\n' in text, 'plant: expected the volume type to flip'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "volume turned ephemeral (local)"

# 5d. Plant a template volumeMount over the broker data path.
PLANT="$(plant_cluster_dir plant-mount-override)"
"$GATE_PYTHON" - "$PLANT/node-pools/local.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
anchor = '  jvmOptions:\n'
assert text.count(anchor) == 1, 'plant: expected exactly one jvmOptions block'
override = ('  template:\n'
            '    pod:\n'
            '      spec:\n'
            '        containers:\n'
            '          - name: kafka\n'
            '            volumeMounts:\n'
            '              - name: override\n'
            '                mountPath: /var/lib/kafka/data\n')
text = text.replace(anchor, override + anchor, 1)
assert '/var/lib/kafka/data' in text, 'plant: expected the mount override to land'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "template volumeMount over /var/lib/kafka (local)"

# 5e. Plant removal of the storage contract document.
PLANT="$(plant_cluster_dir plant-no-doc)"
rm -f "$PLANT/storage/README.md"
plant_and_expect_rejection "$PLANT" "storage contract document deleted"

echo
echo "==> KAFKA STORAGE GATE: PASS"
log "storage/README.md: StorageClass decision + capacity/headroom/filesystem + PVC lifecycle + expansion procedure + scheduling"
log "volumes: persistent-claim only (never ephemeral, no shared claim possible in the v1 jbod schema), deleteClaim: false explicit on every volume, one kraftMetadata: shared per pool"
log "size envelope: local 10Gi, ha-test 10Gi, prod-like controller 10Gi / broker 50Gi (a size change must land with the envelope document)"
log "no template storage overrides over the broker data path (/var/lib/kafka)"
log "self-tests reject planted deleteClaim flip, planted size change, planted ephemeral volume, planted data-path mount, deleted storage document"