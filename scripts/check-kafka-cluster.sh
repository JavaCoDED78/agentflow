#!/usr/bin/env bash
#
# Kafka cluster gate (S15-38).
#
# Asserts the acceptance criteria of S15-38 against the committed Kafka CR
# manifest (infra/kafka/cluster/kafka.yaml, ADR-030 §2/§6/§7):
#
#   1. Identity + pins — exactly one kafka.strimzi.io/v1 Kafka document named
#      agentflow-kafka in the agentflow-kafka namespace carrying the standard
#      labels; version 4.3.1 (the Compose pin) + metadataVersion 4.3-IV0; the
#      broker image pinned to the official 1.3.1 release-notes digest
#      (ADR-030 §2) — never a floating tag, never latest.
#   2. Listener contract — exactly one listener with all four required keys
#      (name/port/type/tls): name matches the CRD pattern, port >= 9092 and
#      not 9404/9999, type internal, tls true; no plaintext listener;
#      authentication pinned to scram-sha-512 with exactly the type key
#      (S15-43, ADR-030 §7 — the KafkaUser identities in ../users/
#      authenticate SCRAM-SHA-512); no listener NetworkPolicy peers
#      (S15-45); the bootstrap Service is
#      never disabled and the advertised endpoint templates are never
#      overridden (the default cluster DNS names are the client contract —
#      never Pod IPs, never host networking).
#   3. Entity operators + config baseline — spec.entityOperator pins
#      topicOperator and userOperator (the official 1.3.1 example shape; the
#      1.x schema has no enabled key — presence IS the enablement); the five
#      replication keys pinned to the local baseline (1/1/1/1/1, mirroring the
#      official kafka-single-node example — an RF>1 internal topic cannot form
#      on the single-node local profile; S15-40 owns the durability split).
#   4. Cross-file consistency + forbidden material — every node-pools/*.yaml
#      pool carries the strimzi.io/cluster: agentflow-kafka label; no ZooKeeper
#      anywhere (KRaft-only since Strimzi 1.0), no v1beta API versions, no app
#      namespace reference, no external exposure (Service/Ingress/LoadBalancer/
#      NodePort/hostNetwork), no credential material, no floating tag.
#   5. Self-tests — planted tampering must be REJECTED: tls flipped to false,
#      the listener type planted as loadbalancer, the digest image swapped for
#      a floating tag, the userOperator removed, the local config baseline
#      scaled to RF 3, the listener authentication flipped to scram-sha-256,
#      the authentication block removed — a gate that cannot fail is not a
#      gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a manifest cannot be read.
#
# Usage:
#   bash scripts/check-kafka-cluster.sh
#   bash scripts/check-kafka-cluster.sh --help
set -uo pipefail

CLUSTER="agentflow-kafka"
# The app namespace must NEVER appear in these manifests (dedicated namespace).
APP_NAMESPACE="agentflow-local"
# ADR-030 §2: the broker image digest from the official Strimzi 1.3.1 release
# notes (verified resolvable 2026-12-07). The tag 1.3.1-kafka-4.3.1 was
# re-pushed after the release and resolves to a different index — the digest
# is the source of truth (infra/kafka/cluster/README.md, "Image pin source of
# truth").
BROKER_IMAGE="quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a"
KAFKA_VERSION="4.3.1"
METADATA_VERSION="4.3-IV0"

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
# node-pools/*.yaml). Self-tests pass a planted copy; the real gate passes the
# real directory.
# --------------------------------------------------------------------------
run_cluster_checks() {
  "$GATE_PYTHON" - "$1" "$CLUSTER" "$APP_NAMESPACE" "$BROKER_IMAGE" "$KAFKA_VERSION" "$METADATA_VERSION" <<'PYEOF' || return 1
import glob
import os
import re
import sys
import yaml

cluster_dir, cluster, app_ns, broker_image, kafka_version, metadata_version = sys.argv[1:7]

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

# --- Gate 1: CR identity + version/image pins ---
path = cluster_dir + '/kafka.yaml'
docs = read_docs(path)
if len(docs) != 1:
    die('kafka.yaml must carry exactly one document, got %d' % len(docs))
doc = docs[0]
if doc.get('apiVersion') != 'kafka.strimzi.io/v1':
    die('kafka.yaml must be kafka.strimzi.io/v1 (the stable API since Strimzi 1.0.0), got %r' % doc.get('apiVersion'))
if doc.get('kind') != 'Kafka':
    die('kafka.yaml kind must be Kafka, got %r' % doc.get('kind'))
meta = doc.get('metadata') or {}
if meta.get('name') != cluster:
    die('the Kafka CR must be named %r (the name fixes the generated DNS surface, ADR-030 §6), got %r' % (cluster, meta.get('name')))
if meta.get('namespace') != cluster:
    die('the Kafka CR must live in the dedicated %r namespace, got %r' % (cluster, meta.get('namespace')))
labels = meta.get('labels') or {}
for key, expected in (('app.kubernetes.io/name', 'agentflow'),
                      ('app.kubernetes.io/part-of', 'agentflow'),
                      ('app.kubernetes.io/component', 'messaging')):
    if labels.get(key) != expected:
        die('the Kafka CR must carry the %s: %s label, got %r' % (key, expected, labels.get(key)))
spec = doc.get('spec') or {}
kafka_spec = spec.get('kafka') or {}
if kafka_spec.get('version') != kafka_version:
    die('spec.kafka.version must be %r (the Compose pin, ADR-030 §2), got %r' % (kafka_version, kafka_spec.get('version')))
if kafka_spec.get('metadataVersion') != metadata_version:
    die('spec.kafka.metadataVersion must be %r (the official 1.3.1 example shape), got %r' % (metadata_version, kafka_spec.get('metadataVersion')))
image = kafka_spec.get('image')
if image != broker_image:
    die('spec.kafka.image must be the digest-pinned release-notes image %s (never a floating tag, never latest), got %r' % (broker_image, image))
if not re.fullmatch(r'quay\.io/strimzi/kafka@sha256:[0-9a-f]{64}', str(image)):
    die('spec.kafka.image must be a quay.io/strimzi/kafka digest reference, got %r' % (image,))

# --- Gate 2: the single internal TLS listener contract ---
listeners = kafka_spec.get('listeners')
if not isinstance(listeners, list) or len(listeners) != 1:
    die('spec.kafka.listeners must be a list of exactly one listener (the ONE client surface, ADR-030 §6), got %r' % (listeners,))
listener = listeners[0]
if not isinstance(listener, dict):
    die('the listener must be a mapping, got %r' % (listener,))
for key in ('name', 'port', 'type', 'tls'):
    if key not in listener:
        die('the listener must set the required key %r (1.3.1 CRD), got %r' % (key, sorted(listener)))
name = listener['name']
if not re.fullmatch(r'[a-z0-9]{1,11}', str(name)):
    die('the listener name must match ^[a-z0-9]{1,11}$ (1.3.1 CRD), got %r' % (name,))
port = listener['port']
if isinstance(port, bool) or not isinstance(port, int) or port < 9092 or port in (9404, 9999):
    die('the listener port must be an integer >= 9092 and not 9404/9999 (1.3.1 CRD), got %r' % (port,))
if listener['type'] != 'internal':
    die('the listener type must be internal (no external exposure in the MVP, ADR-030 §6), got %r' % (listener['type'],))
if listener['tls'] is not True:
    die('the listener tls must be true (no plaintext listener is published), got %r' % (listener['tls'],))
if 'authentication' not in listener:
    die('the listener must carry an authentication block — SCRAM-SHA-512 via KafkaUser CRs is the S15-43 committed wiring (ADR-030 §7), the identities in ../users/ authenticate SCRAM-SHA-512')
auth = listener['authentication']
if not isinstance(auth, dict) or auth.get('type') != 'scram-sha-512':
    die('the listener authentication.type must be scram-sha-512 (S15-43, ADR-030 §7 — the MVP client mechanism), got %r' % (auth,))
if set(auth) != {'type'}:
    die('the listener authentication block must carry exactly the pinned type key (S15-43) — no credential-bearing or mechanism-widening fields, got keys %r' % (sorted(auth),))
if 'networkPolicyPeers' in listener:
    die('the listener must not carry networkPolicyPeers yet — listener NetworkPolicy is S15-45, got %r' % (listener['networkPolicyPeers'],))
config = listener.get('configuration') or {}
if config.get('createBootstrapService') is False:
    die('createBootstrapService must not be disabled — the bootstrap Service is the client contract (ADR-030 §6)')
for overridden in ('advertisedHostTemplate', 'advertisedPortTemplate'):
    if overridden in config:
        die('%s must not be overridden — the default internal-listener DNS names are the client contract: bootstrap Service + per-broker headless endpoints, never Pod IPs (ADR-030 §6)' % overridden)
if config.get('useServiceDnsDomain') is False:
    die('useServiceDnsDomain must not be false — the cluster DNS names carry the service DNS domain (ADR-030 §6)')

# --- Gate 3: entity operators + broker config baseline ---
entity_operator = spec.get('entityOperator')
if not isinstance(entity_operator, dict):
    die('spec.entityOperator must pin the entity operators (S15-41/S15-42 depend on them), got %r' % (entity_operator,))
for operator in ('topicOperator', 'userOperator'):
    if operator not in entity_operator:
        die('spec.entityOperator must pin %s (presence IS the enablement — the 1.3.1 schema has no enabled key; S15-41/S15-42 depend on it)' % operator)
    if not isinstance(entity_operator[operator], dict):
        die('spec.entityOperator.%s must be a mapping (the official 1.3.1 example shape is {}), got %r' % (operator, entity_operator[operator]))
config_keys = kafka_spec.get('config')
if not isinstance(config_keys, dict):
    die('spec.kafka.config must pin the broker config baseline, got %r' % (config_keys,))
baseline = {
    'offsets.topic.replication.factor': 1,
    'transaction.state.log.replication.factor': 1,
    'transaction.state.log.min.isr': 1,
    'default.replication.factor': 1,
    'min.insync.replicas': 1,
}
for key, expected in baseline.items():
    if config_keys.get(key) != expected:
        die('spec.kafka.config %s must be %d (the local baseline — an RF>1 internal topic cannot form on the single-node local profile; S15-40 owns the durability split), got %r' % (key, expected, config_keys.get(key)))

# --- Gate 4: cross-file pool consistency + forbidden material ---
pool_files = sorted(glob.glob(os.path.join(cluster_dir, 'node-pools', '*.yaml')))
if not pool_files:
    die('no node-pools/*.yaml found next to kafka.yaml — the CR has no cluster to associate with')
pool_count = 0
for pool_path in pool_files:
    for pool_doc in read_docs(pool_path):
        pool_count += 1
        pool_labels = ((pool_doc.get('metadata') or {}).get('labels') or {})
        if pool_labels.get('strimzi.io/cluster') != cluster:
            die('%s: every pool must carry the strimzi.io/cluster: %s label (the 1.x association mechanism), got %r' % (pool_path, cluster, pool_labels.get('strimzi.io/cluster')))
raw = read_text(path)
# Comments are documentation, not deployed material — scan code lines only.
code = '\n'.join(line for line in raw.splitlines() if not line.lstrip().startswith('#'))
lowered = code.lower()
if 'zookeeper' in lowered:
    die('kafka.yaml must not mention ZooKeeper anywhere (KRaft-only since Strimzi 1.0)')
if 'v1beta' in code:
    die('kafka.yaml must not use v1beta API versions (the 1.3.1 CRD serves v1 only)')
if app_ns in code:
    die('kafka.yaml must not reference the app namespace %r (dedicated namespace)' % app_ns)
for forbidden in ('type: LoadBalancer', 'type: NodePort', 'hostNetwork: true', 'kind: Service', 'kind: Ingress'):
    if forbidden in code:
        die('kafka.yaml must not carry external exposure material: %r' % forbidden)
for forbidden in ('BEGIN PRIVATE', 'hunter2', 'requirepass', ':latest'):
    if forbidden in code:
        die('kafka.yaml must not carry credential material or a floating tag: %r' % forbidden)
if re.search(r'(password|credential)', code, re.IGNORECASE):
    die('kafka.yaml must not carry password/credential material in code lines')

print('==> kafka.yaml + node-pools: v1 Kafka identity/pins (4.3.1 + metadataVersion + release-notes digest), single internal TLS listener with SCRAM-SHA-512 authentication (no plaintext, no external type, no endpoint overrides), entity operators pinned, local config baseline, pool association labels, no ZooKeeper/external exposure/credential material: OK (%d pools checked)' % pool_count)
PYEOF
}

echo "kafka-cluster-gate (S15-38)"

log "-- Gate 1/5: CR identity + pins — v1 Kafka, agentflow-kafka, 4.3.1 + 4.3-IV0 + release-notes digest"
log "-- Gate 2/5: listener contract — exactly one internal TLS listener with SCRAM-SHA-512 authentication (S15-43), no plaintext, no endpoint overrides"
log "-- Gate 3/5: entity operators pinned + local config baseline (RF/ISR 1/1/1/1/1)"
log "-- Gate 4/5: pool association labels + forbidden material (no ZooKeeper, no external exposure, no credentials)"

TMP_DIR="$(mktemp -d "$ROOT/.kafka-cluster-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

run_cluster_checks "$CLUSTER_DIR" || fail "Gates 1-4: Kafka CR manifest check failed"

log "-- Gate 5/5: self-tests — planted tampering must FAIL"

plant_and_expect_rejection() {
  # $1 = planted cluster dir, $2 = description
  local plant="$1" desc="$2"
  if run_cluster_checks "$plant" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

plant_cluster_dir() {
  # $1 = plant name — copies kafka.yaml + node-pools into a fresh plant dir.
  # Echoes the NATIVE (Windows) path: the plant scripts and the checker are
  # native binaries, which do not resolve MSYS paths like /d/Project/...
  local name="$1"
  local dir="$TMP_DIR/$name"
  mkdir -p "$dir/node-pools"
  cp "$CLUSTER_DIR/kafka.yaml" "$dir/kafka.yaml"
  for f in local.yaml ha-test.yaml prod-like.yaml; do
    cp "$CLUSTER_DIR/node-pools/$f" "$dir/node-pools/$f"
  done
  cygpath -w "$dir" 2>/dev/null || echo "$dir"
}

# 5a. Plant tls: false (plaintext listener surface).
PLANT="$(plant_cluster_dir plant-tls-false)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        tls: true\n'
assert text.count(old) == 1, 'plant: expected exactly one tls field line'
text = text.replace(old, '        tls: false\n', 1)
assert '        tls: false\n' in text, 'plant: expected the tls field to flip'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "listener tls flipped to false"

# 5b. Plant an external listener type (loadbalancer).
PLANT="$(plant_cluster_dir plant-external-type)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        type: internal\n'
assert text.count(old) == 1, 'plant: expected exactly one type field line'
text = text.replace(old, '        type: loadbalancer\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "listener type planted as loadbalancer"

# 5c. Plant a floating tag instead of the digest pin.
PLANT="$(plant_cluster_dir plant-floating-tag)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
# S15-46 added a second identical digest line (spec.kafkaExporter.image - the
# exporter deliberately pins the cluster image). Anchor on the broker image +
# its following listeners line: structurally unique (only spec.kafka.image is
# followed by listeners; the exporter block is followed by topicRegex).
old = '    image: quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a\n    listeners:\n'
assert text.count(old) == 1, 'plant: expected exactly one broker digest image + listeners anchor'
text = text.replace(old, '    image: quay.io/strimzi/kafka:1.3.1-kafka-4.3.1\n    listeners:\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "digest image swapped for a floating tag"

# 5d. Plant removal of the userOperator pin.
PLANT="$(plant_cluster_dir plant-no-user-operator)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    userOperator: {}\n'
assert text.count(old) == 1, 'plant: expected exactly one userOperator line'
text = text.replace(old, '', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "userOperator pin removed"

# 5e. Plant scaling the local config baseline to RF 3.
PLANT="$(plant_cluster_dir plant-rf-three)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      default.replication.factor: 1\n'
assert text.count(old) == 1, 'plant: expected exactly one default.replication.factor line'
text = text.replace(old, '      default.replication.factor: 3\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "local config baseline scaled to RF 3"

# 5f. Plant flipping the listener authentication to scram-sha-256.
PLANT="$(plant_cluster_dir plant-auth-flip)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '          type: scram-sha-512\n'
assert text.count(old) == 1, 'plant: expected exactly one listener authentication type line'
text = text.replace(old, '          type: scram-sha-256\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "listener authentication flipped to scram-sha-256"

# 5g. Plant removal of the listener authentication block.
PLANT="$(plant_cluster_dir plant-auth-removed)"
"$GATE_PYTHON" - "$PLANT/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        authentication:\n          type: scram-sha-512\n'
assert text.count(old) == 1, 'plant: expected exactly one listener authentication block'
text = text.replace(old, '', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "listener authentication block removed"

echo
echo "==> KAFKA CLUSTER GATE: PASS"
log "kafka.yaml: v1 Kafka agentflow-kafka in agentflow-kafka, version 4.3.1 + metadataVersion 4.3-IV0 + digest-pinned release-notes broker image (ADR-030 §2)"
log "ONE internal TLS listener on 9093 with SCRAM-SHA-512 SASL authentication (S15-43, exactly the pinned type key) — no plaintext, no external type, no advertised endpoint overrides (default DNS names are the client contract)"
log "entityOperator pins topicOperator + userOperator (the 1.3.1 example shape; presence IS the enablement)"
log "local config baseline 1/1/1/1/1 (official kafka-single-node example); every node-pools pool carries the strimzi.io/cluster association label"
log "no ZooKeeper, no v1beta, no external exposure, no credential material, no floating tag"
log "self-tests reject planted tls flip, planted external type, planted floating tag, planted operator removal, planted RF scaling, planted auth flip, planted auth removal"
