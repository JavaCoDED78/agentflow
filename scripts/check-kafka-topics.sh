#!/usr/bin/env bash
#
# Kafka topics gate (S15-41).
#
# Asserts the acceptance criteria of S15-41 against the committed topic
# surface (infra/kafka/topics/*.yaml + infra/kafka/cluster/kafka.yaml +
# docs/architecture/kafka-topics.md, ADR-030 §8):
#
#   1. Catalogue coverage and naming — the eight catalogue topics (the plan §7
#      six plus the S11-05 run-resumed/run-rejected additions) each have
#      exactly one KafkaTopic CR whose spec.topicName matches the catalogue
#      name, plus the 1:1 DLQ mirror (one `.dlq` counterpart per catalogue
#      topic — the catalogue's per-topic dead letter, S06-11) and the single
#      smoke/diagnostic topic (S15-48 — no DLQ mirror, single partition, short
#      retention); no extra CRs, no duplicate topic names, DNS-1123-safe
#      metadata names, and every pinned name still appears in the catalogue
#      document (drift in either direction fails).
#   2. CR shape and pinned config — apiVersion kafka.strimzi.io/v1, kind
#      KafkaTopic, namespace agentflow-kafka, the cluster-association label
#      `strimzi.io/cluster: agentflow-kafka` plus the standard labels;
#      partitions pinned (event 3 — the catalogue MVP range, DLQ 1 —
#      investigation-only); `spec.replicas` ABSENT and no per-topic
#      `min.insync.replicas` (RF/min ISR inherit the profile broker config —
#      local 1/1, HA overlay 3/2; a topic-level pin would bake a
#      profile-specific value into a profile-agnostic manifest); the config
#      carries exactly retention.ms / retention.bytes / cleanup.policy /
#      max.message.bytes at the catalogue values (event 7 days / 512 MiB,
#      DLQ 30 days / 128 MiB — the DLQ window strictly longer, the DLQ byte
#      cap strictly smaller), cleanup.policy delete, max.message.bytes
#      256 KiB on every topic.
#   3. Cross-file consistency — the Kafka CR pins
#      `auto.create.topics.enable: false` (a runtime producer can never
#      materialise an undeclared topic); the per-topic max.message.bytes sits
#      strictly below the broker message.max.bytes (the topic cap tightens the
#      broker cap, the ../cluster/kafka.yaml contract).
#   4. Self-tests — planted tampering must be REJECTED: auto topic creation
#      flipped to true, an event topic re-partitioned without the catalogue
#      update, a per-topic min.insync.replicas planted, a DLQ CR deleted, an
#      event retention window shrunk, spec.replicas planted — a gate that
#      cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a manifest cannot be read.
#
# Usage:
#   bash scripts/check-kafka-topics.sh
#   bash scripts/check-kafka-topics.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — python3 is a native binary, which does not
# resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"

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
# Checker — one python process over a repo-root-shaped base directory:
#   infra/kafka/topics/*.yaml      — the KafkaTopic CRs
#   infra/kafka/cluster/kafka.yaml — the Kafka CR (auto.create.topics.enable, message.max.bytes)
#   docs/architecture/kafka-topics.md — the catalogue document (drift cross-check)
# Self-tests pass a planted copy mirroring the same layout; the real gate
# passes the real repo root.
# --------------------------------------------------------------------------
run_topic_checks() {
  "$GATE_PYTHON" - "$1" <<'PYEOF' || return 1
import glob
import os
import re
import sys
import yaml

base_dir = sys.argv[1]
topics_dir = os.path.join(base_dir, 'infra', 'kafka', 'topics')
kafka_path = os.path.join(base_dir, 'infra', 'kafka', 'cluster', 'kafka.yaml')
catalog_path = os.path.join(base_dir, 'docs', 'architecture', 'kafka-topics.md')

# --- The pinned contract (docs/architecture/kafka-topics.md, S06-02) ---
EVENT_TOPICS = [
    'agentflow.workflow.run-requested.v1',
    'agentflow.workflow.step-ready.v1',
    'agentflow.workflow.run-cancelled.v1',
    'agentflow.workflow.run-finished.v1',
    'agentflow.workflow.run-resumed.v1',
    'agentflow.workflow.run-rejected.v1',
    'agentflow.document.ingestion-requested.v1',
    'agentflow.document.indexed.v1',
]
DLQ_SUFFIX = '.dlq'
EVENT_PARTITIONS = 3          # catalogue: dev/local 1-3, MVP 3-6 — the intersection
DLQ_PARTITIONS = 1            # investigation-only; a per-key order is trivially preserved
EVENT_RETENTION_MS = 604800000    # 7 days — the catalogue default window
DLQ_RETENTION_MS = 2592000000     # 30 days — the catalogue DLQ default (strictly longer)
EVENT_RETENTION_BYTES = 536870912  # 512 MiB — the ~70% headroom arithmetic (topics/README.md)
DLQ_RETENTION_BYTES = 134217728    # 128 MiB — strictly smaller than the event cap
# Smoke/diagnostic topics (S15-48) — bounded test probes, NOT business events:
# no DLQ mirror (a failed marker is not domain data), a single partition (a
# correlation round-trip has no key-ordering requirement) and a SHORT retention
# window so stale markers expire on their own.
SMOKE_TOPICS = ['agentflow.smoke.correlation.v1']
SMOKE_PARTITIONS = 1
SMOKE_RETENTION_MS = 86400000     # 1 day — the bounded test-evidence window
SMOKE_RETENTION_BYTES = 67108864  # 64 MiB — bounded log volume even under frequent re-runs
CLEANUP_POLICY = 'delete'         # an event/evidence log, never a compacted store
MAX_MESSAGE_BYTES = 262144        # 256 KiB — bounded envelope, 4x tighter than the broker cap
NAMESPACE = 'agentflow-kafka'
CLUSTER_LABEL = 'agentflow-kafka'
STANDARD_LABELS = {
    'app.kubernetes.io/name': 'agentflow',
    'app.kubernetes.io/part-of': 'agentflow',
    'app.kubernetes.io/component': 'messaging',
}
DNS1123_LABEL = re.compile(r'^[a-z0-9]([-a-z0-9]*[a-z0-9])?$')
ALLOWED_CONFIG_KEYS = {'retention.ms', 'retention.bytes', 'cleanup.policy', 'max.message.bytes'}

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

# --- Gate 1: catalogue coverage and naming ---
topic_files = sorted(glob.glob(os.path.join(topics_dir, '*.yaml')))
if not topic_files:
    die('no topics/*.yaml found — the declared topic surface is missing')

crs = []
for path in topic_files:
    for doc in read_docs(path):
        if (doc.get('apiVersion'), doc.get('kind')) != ('kafka.strimzi.io/v1', 'KafkaTopic'):
            die('%s carries a non-KafkaTopic v1 document (%r/%r) — this directory declares the topic surface only'
                % (path, doc.get('apiVersion'), doc.get('kind')))
        crs.append((path, doc))

by_topic_name = {}
meta_names = set()
for path, doc in crs:
    meta = doc.get('metadata') or {}
    spec = doc.get('spec') or {}
    name = meta.get('name')
    topic_name = spec.get('topicName')
    if not isinstance(name, str) or not DNS1123_LABEL.match(name) or len(name) > 63:
        die('%s: metadata.name %r is not a DNS-1123 label (<= 63 chars, lowercase alphanumerics and hyphens)' % (path, name))
    if name in meta_names:
        die('%s: duplicate metadata.name %r' % (path, name))
    meta_names.add(name)
    if not isinstance(topic_name, str) or not topic_name:
        die('%s (%s): spec.topicName must carry the dotted catalogue name' % (path, name))
    if topic_name in by_topic_name:
        die('duplicate topicName %r — every catalogue topic (and its DLQ mirror) appears exactly once' % topic_name)
    by_topic_name[topic_name] = (path, doc)

expected = set(EVENT_TOPICS) | {t + DLQ_SUFFIX for t in EVENT_TOPICS} | set(SMOKE_TOPICS)
missing = sorted(expected - set(by_topic_name))
extra = sorted(set(by_topic_name) - expected)
if missing:
    die('missing KafkaTopic CR(s) for the catalogue topic(s): %s' % missing)
if extra:
    die('undeclared topic CR(s) outside the catalogue + DLQ mirror: %s — a topic enters the surface only through the catalogue (a PR that updates docs/architecture/kafka-topics.md), the manifest and this gate' % extra)

# Naming convention: versioned catalogue names; DLQ mirror suffix.
for t in EVENT_TOPICS + SMOKE_TOPICS:
    if not t.endswith('.v1'):
        die('topic name %r does not follow the versioned .v<N> convention' % t)
for t, (path, doc) in by_topic_name.items():
    if t.endswith(DLQ_SUFFIX):
        source = t[:-len(DLQ_SUFFIX)]
        if source not in EVENT_TOPICS:
            die('%s (%s): a DLQ topic without its catalogue source topic' % (t, path))

# Catalogue drift cross-check — every pinned name still appears in the
# catalogue document (a rename/removal there without the manifest update fails).
try:
    with open(catalog_path, encoding='utf-8') as f:
        catalog_text = f.read()
except FileNotFoundError:
    die('%s is missing — the catalogue document is the semantic half of the mapping' % catalog_path)
for t in sorted(expected):
    if t not in catalog_text:
        die('the catalogue document no longer mentions %r — the manifest and the catalogue drifted apart' % t)

# --- Gate 2: CR shape and pinned config ---
for t, (path, doc) in sorted(by_topic_name.items()):
    meta = doc.get('metadata') or {}
    spec = doc.get('spec') or {}
    where = '%s (%s)' % (t, path)
    if meta.get('namespace') != NAMESPACE:
        die('%s: metadata.namespace must be %r (the cluster namespace)' % (where, NAMESPACE))
    labels = meta.get('labels') or {}
    for key, value in STANDARD_LABELS.items():
        if labels.get(key) != value:
            die('%s: label %s must be %r (the repo standard labels)' % (where, key, value))
    if labels.get('strimzi.io/cluster') != CLUSTER_LABEL:
        die('%s: label strimzi.io/cluster must be %r — the CR associates with the cluster through it (Strimzi 1.x)' % (where, CLUSTER_LABEL))
    is_dlq = t.endswith(DLQ_SUFFIX)
    is_smoke = t in SMOKE_TOPICS
    if is_smoke:
        want_partitions, want_ret_ms, want_ret_bytes = SMOKE_PARTITIONS, SMOKE_RETENTION_MS, SMOKE_RETENTION_BYTES
        sizing = 'the pinned smoke sizing — single partition, short retention (a test probe, not a business event)'
    elif is_dlq:
        want_partitions, want_ret_ms, want_ret_bytes = DLQ_PARTITIONS, DLQ_RETENTION_MS, DLQ_RETENTION_BYTES
        sizing = 'the pinned catalogue sizing'
    else:
        want_partitions, want_ret_ms, want_ret_bytes = EVENT_PARTITIONS, EVENT_RETENTION_MS, EVENT_RETENTION_BYTES
        sizing = 'the pinned catalogue sizing'
    partitions = spec.get('partitions')
    if partitions != want_partitions:
        die('%s: spec.partitions must be %d (%s — a change requires the catalogue + manifest + gate update in one PR after a key-ordering assessment), got %r'
            % (where, want_partitions, sizing, partitions))
    if 'replicas' in spec:
        die('%s: spec.replicas must be ABSENT — the replication factor inherits the profile broker config default.replication.factor (local 1 / HA overlay 3, the pinned 1.3.1 CRD documents the inheritance); a topic-level pin bakes a profile-specific value into a profile-agnostic manifest' % where)
    config = spec.get('config')
    if not isinstance(config, dict):
        die('%s: spec.config must be a map, got %r' % (where, config))
    config_keys = set(config)
    if config_keys != ALLOWED_CONFIG_KEYS:
        die('%s: spec.config must carry exactly %s, got %s — min.insync.replicas must stay ABSENT (the topic inherits the profile broker value: local 1 / HA overlay 2; a per-topic pin would break acks=all on the single-node local profile or weaken the HA contract)'
            % (where, sorted(ALLOWED_CONFIG_KEYS), sorted(config_keys)))
    expected_config = {
        'retention.ms': want_ret_ms,
        'retention.bytes': want_ret_bytes,
        'cleanup.policy': CLEANUP_POLICY,
        'max.message.bytes': MAX_MESSAGE_BYTES,
    }
    for key, value in expected_config.items():
        if config.get(key) != value:
            die('%s: config %s must be %r, got %r' % (where, key, value, config.get(key)))

# DLQ class consistency: strictly longer window, strictly smaller byte cap
# (bounded evidence — never an infinite retry queue, the acceptance criterion).
if not DLQ_RETENTION_MS > EVENT_RETENTION_MS:
    die('the DLQ retention window (%d ms) must be strictly longer than the event window (%d ms)' % (DLQ_RETENTION_MS, EVENT_RETENTION_MS))
if not DLQ_RETENTION_BYTES < EVENT_RETENTION_BYTES:
    die('the DLQ retention byte cap (%d) must be strictly smaller than the event cap (%d)' % (DLQ_RETENTION_BYTES, EVENT_RETENTION_BYTES))

# --- Gate 3: cross-file consistency with the Kafka CR ---
kafka_docs = read_docs(kafka_path)
if len(kafka_docs) != 1 or kafka_docs[0].get('kind') != 'Kafka':
    die('%s must carry exactly one Kafka document' % kafka_path)
broker_config = (((kafka_docs[0].get('spec') or {}).get('kafka')) or {}).get('config')
if not isinstance(broker_config, dict):
    die('%s: spec.kafka.config must be a map' % kafka_path)
if broker_config.get('auto.create.topics.enable') is not False:
    die('%s: spec.kafka.config must pin auto.create.topics.enable: false — a runtime producer must never materialise an undeclared topic (the surface is declared only, S15-41)' % kafka_path)
broker_max = broker_config.get('message.max.bytes')
if not isinstance(broker_max, int):
    die('%s: spec.kafka.config message.max.bytes must pin an integer broker cap (the durability gate owns its value; this gate compares it), got %r' % (kafka_path, broker_max))
if not MAX_MESSAGE_BYTES < broker_max:
    die('the per-topic max.message.bytes (%d) must sit strictly below the broker message.max.bytes (%d) — the topic cap tightens the broker cap (../cluster/kafka.yaml contract)' % (MAX_MESSAGE_BYTES, broker_max))

print('OK: %d KafkaTopic CRs (%d catalogue + %d DLQ mirror + %d smoke) match the catalogue; config pinned; auto topic creation disabled'
      % (len(crs), len(EVENT_TOPICS), len(EVENT_TOPICS), len(SMOKE_TOPICS)))
PYEOF
}

echo "kafka-topics-gate (S15-41)"

log "-- Gate 1/4: catalogue coverage — 8 catalogue topics + the 1:1 DLQ mirror + the smoke topic, one CR each, catalogue drift cross-check"
log "-- Gate 2/4: CR shape — v1 KafkaTopic, namespace, cluster-association label, pinned partitions/config, replicas + min ISR absent"
log "-- Gate 3/4: cross-file — auto.create.topics.enable=false in the Kafka CR; per-topic cap below the broker cap"

run_topic_checks "$ROOT_NATIVE" || fail "Gates 1-3: Kafka topics check failed"

log "-- Gate 4/4: self-tests — planted tampering must FAIL"

TMP_DIR="$(mktemp -d "$ROOT/.kafka-topics-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

plant_base_dir() {
  # $1 = plant name — mirrors the repo layout under a fresh dir:
  # infra/kafka/topics/*.yaml + infra/kafka/cluster/kafka.yaml +
  # docs/architecture/kafka-topics.md. Echoes the NATIVE (Windows) path: the
  # plant scripts and the checker are native binaries, which do not resolve
  # MSYS paths like /d/Project/...
  local name="$1"
  local dir="$TMP_DIR/$name"
  mkdir -p "$dir/infra/kafka/topics" "$dir/infra/kafka/cluster" "$dir/docs/architecture"
  cp "$ROOT_NATIVE"/infra/kafka/topics/*.yaml "$dir/infra/kafka/topics/"
  cp "$ROOT_NATIVE/infra/kafka/cluster/kafka.yaml" "$dir/infra/kafka/cluster/kafka.yaml"
  cp "$ROOT_NATIVE/docs/architecture/kafka-topics.md" "$dir/docs/architecture/kafka-topics.md"
  cygpath -w "$dir" 2>/dev/null || echo "$dir"
}

plant_and_expect_rejection() {
  # $1 = planted base dir, $2 = description
  local plant="$1" desc="$2"
  if run_topic_checks "$plant" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

# Structural plants go through a YAML round trip (the CRs repeat identical
# lines, so a text anchor is not unique). $3 is a ONE-LINE python statement
# executed against the parsed `docs` list — a non-matching selector raises
# (StopIteration/ValueError), which is the anchor assertion: the plant script
# crashes instead of silently planting nothing.
plant_yaml_edit() {
  # $1 = plant base dir, $2 = topics file, $3 = one-line python statement
  "$GATE_PYTHON" - "$1" "$2" "$3" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
import yaml

base_dir, filename, stmt = sys.argv[1], sys.argv[2], sys.argv[3]
path = base_dir + '/infra/kafka/topics/' + filename
with open(path, encoding='utf-8') as f:
    docs = [d for d in yaml.safe_load_all(f) if d]
exec(stmt)
with open(path, 'w', encoding='utf-8') as f:
    yaml.safe_dump_all(docs, f, sort_keys=False)
PYEOF
}

# 4a. Plant auto topic creation enabled in the Kafka CR.
PLANT="$(plant_base_dir plant-auto-create-true)"
"$GATE_PYTHON" - "$PLANT/infra/kafka/cluster/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      auto.create.topics.enable: false\n'
assert text.count(old) == 1, 'plant: expected exactly one auto.create.topics.enable line'
text = text.replace(old, '      auto.create.topics.enable: true\n', 1)
assert '      auto.create.topics.enable: true\n' in text, 'plant: expected the flag to flip'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "auto topic creation enabled in the Kafka CR"

# 4b. Plant an undocumented partition-count change on an event topic.
PLANT="$(plant_base_dir plant-repartition-event)"
plant_yaml_edit "$PLANT" workflow-topics.yaml "next(d for d in docs if d['spec']['topicName'] == 'agentflow.workflow.run-requested.v1')['spec']['partitions'] = 6"
plant_and_expect_rejection "$PLANT" "event topic re-partitioned without the catalogue update"

# 4c. Plant a per-topic min.insync.replicas on a DLQ topic.
PLANT="$(plant_base_dir plant-topic-min-isr)"
plant_yaml_edit "$PLANT" dlq-topics.yaml "next(d for d in docs if d['spec']['topicName'].endswith('.dlq'))['spec']['config']['min.insync.replicas'] = 2"
plant_and_expect_rejection "$PLANT" "per-topic min.insync.replicas planted"

# 4d. Plant deleting a DLQ CR (the 1:1 mirror broken).
PLANT="$(plant_base_dir plant-dlq-deleted)"
plant_yaml_edit "$PLANT" dlq-topics.yaml "docs.remove(next(d for d in docs if d['spec']['topicName'] == 'agentflow.document.indexed.v1.dlq'))"
plant_and_expect_rejection "$PLANT" "DLQ mirror CR deleted"

# 4e. Plant shrinking the event retention window.
PLANT="$(plant_base_dir plant-retention-shrunk)"
plant_yaml_edit "$PLANT" workflow-topics.yaml "next(d for d in docs if d['spec']['topicName'] == 'agentflow.workflow.step-ready.v1')['spec']['config']['retention.ms'] = 86400000"
plant_and_expect_rejection "$PLANT" "event retention window shrunk"

# 4f. Plant spec.replicas on an event topic (a profile value baked in).
PLANT="$(plant_base_dir plant-replicas-planted)"
plant_yaml_edit "$PLANT" document-topics.yaml "next(d for d in docs if d['spec']['topicName'] == 'agentflow.document.indexed.v1')['spec']['replicas'] = 1"
plant_and_expect_rejection "$PLANT" "spec.replicas planted on an event topic"

# 4g. Plant an undocumented partition change on the smoke topic.
PLANT="$(plant_base_dir plant-smoke-repartition)"
plant_yaml_edit "$PLANT" smoke-topics.yaml "next(d for d in docs if d['spec']['topicName'] == 'agentflow.smoke.correlation.v1')['spec']['partitions'] = 3"
plant_and_expect_rejection "$PLANT" "smoke topic re-partitioned without the catalogue update"

# 4h. Plant deleting the smoke topic CR (the declared surface broken).
PLANT="$(plant_base_dir plant-smoke-deleted)"
plant_yaml_edit "$PLANT" smoke-topics.yaml "docs.clear()"
plant_and_expect_rejection "$PLANT" "smoke topic CR deleted"

echo
echo "==> KAFKA TOPICS GATE: PASS"
log "the eight catalogue topics + the 1:1 DLQ mirror + the smoke topic are declared as v1 KafkaTopic CRs (namespace agentflow-kafka, strimzi.io/cluster association); partitions pinned (event 3 / DLQ 1 / smoke 1); spec.replicas and per-topic min.insync.replicas absent — RF/min ISR inherit the profile broker config (local 1/1, HA overlay 3/2)"
log "config pinned per class: event retention 7 days / 512 MiB, DLQ 30 days / 128 MiB (strictly longer window, strictly smaller cap — bounded evidence, never an infinite retry queue), smoke 1 day / 64 MiB (bounded test probe, no DLQ mirror); cleanup.policy delete; max.message.bytes 256 KiB below the broker 1 MiB cap"
log "the Kafka CR pins auto.create.topics.enable: false — the declared surface is the only topic surface"
log "self-tests reject all eight plantings (auto-create flip, re-partition, topic min ISR, DLQ deletion, retention shrink, replicas plant, smoke re-partition, smoke deletion)"