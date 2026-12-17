#!/usr/bin/env bash
# Copyright 2026 the AgentFlow authors.
# SPDX-License-Identifier: Apache-2.0
#
# S15-42 — the Kafka identity gate.
#
# Static checks over infra/kafka/users/ (the KafkaUser CRs) plus the catalogue
# and matrix documents they are derived from:
#
#   1. the identity set is exactly the five S15-42 identities — missing,
#      extra, wrong apiVersion/kind rejected; every CR is v1 KafkaUser in
#      namespace `agentflow-kafka` with the standard label set and the
#      `strimzi.io/cluster: agentflow-kafka` association label;
#   2. every identity authenticates SCRAM-SHA-512 and authorizes via the
#      `simple` authorizer; NO credential material anywhere in Git — a
#      `spec.authentication.password` field (or quotas, out of scope here)
#      fails the gate;
#   3. the ACL matrix is PINNED per identity (resource type/name/pattern,
#      operation set, allow/deny) — a missing rule, an extra rule or a
#      widened operation set fails. S16-27: the workflow-worker identity
#      pins an EMPTY rule set (the single-publisher wiring — the CR stays
#      for SCRAM client attribution); an empty acls list passes only for
#      an identity whose pinned set is empty;
#   4. the S15-42 boundaries: no `*` wildcard ACL; runtime/smoke identities
#      literal-only (a prefix pattern fails); operations pinned to the
#      `agentflow.` prefix; no DLQ access for runtime identities; no
#      topic-creation or cluster-mutation operations for runtime identities;
#   5. cross-file: every literal topic/group name exists in the catalogue
#      (docs/architecture/kafka-topics.md) — S15-48 declared the smoke
#      topic/group there, so they are cross-checked like any other name (the
#      reservation sets are now empty); every identity name appears in
#      docs/architecture/kafka-kubernetes.md §5; the Kafka CR enables the
#      User Operator and lives in the users' namespace.
#
# The self-tests plant each violation and assert that the gate REJECTS it —
# including a wildcard ACL, a flipped authentication type, a planted password,
# a DLQ write, a group ACL on the API identity, a prefix pattern on a runtime
# identity, a deleted identity, a wildcard prefix on operations, a planted
# Create operation and a Write rule on the zero-ACL workflow-worker identity.
# A gate that cannot fail is not a gate.
#
# Usage:
#   bash scripts/check-kafka-users.sh
#   bash scripts/check-kafka-users.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — python3 is a native binary, which does not
# resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"

USERS_DIR="$ROOT/infra/kafka/users"
KAFKA_CLUSTER_FILE="$ROOT/infra/kafka/cluster/kafka.yaml"
KAFKA_DOC="$ROOT/docs/architecture/kafka-kubernetes.md"
CATALOG="$ROOT/docs/architecture/kafka-topics.md"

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
#   infra/kafka/users/*.yaml                    — the KafkaUser CRs
#   infra/kafka/cluster/kafka.yaml              — the Kafka CR (User Operator)
#   docs/architecture/kafka-kubernetes.md       — the access matrix document
#   docs/architecture/kafka-topics.md           — the catalogue document
# Self-tests pass a planted copy mirroring the same layout; the real gate
# passes the real repo root.
# --------------------------------------------------------------------------
run_user_checks() {
  "$GATE_PYTHON" - "$1" <<'PYEOF' || return 1
import glob
import os
import re
import sys

import yaml

base_dir = sys.argv[1]
users_dir = os.path.join(base_dir, 'infra', 'kafka', 'users')
cluster_path = os.path.join(base_dir, 'infra', 'kafka', 'cluster', 'kafka.yaml')
doc_path = os.path.join(base_dir, 'docs', 'architecture', 'kafka-kubernetes.md')
catalog_path = os.path.join(base_dir, 'docs', 'architecture', 'kafka-topics.md')

failures = []


def fail(message):
    failures.append(message)


# The five S15-42 identities. RUNTIME = the identities a running role uses;
# operations is the only pattern-allowed identity (pinned to `agentflow.`).
EXPECTED_IDENTITIES = {
    'agentflow-api',
    'agentflow-workflow-worker',
    'agentflow-ingestion-worker',
    'agentflow-smoke',
    'agentflow-operations',
}
RUNTIME_IDENTITIES = EXPECTED_IDENTITIES - {'agentflow-operations'}

# Reservations (documented in the manifests + matrix, declared by later
# tasks). S15-48 DECLARED the smoke identity's topic and its group in the
# catalogue (docs/architecture/kafka-topics.md — the "Smoke / diagnostic
# topic" section), so the pre-declaration reservation is lifted: both names
# are now cross-checked against the catalogue like any other declared topic /
# group. The sets remain the extension point for any future pre-declared
# reservation (a topic referenced by an identity ACL before it is catalogued).
RESERVED_TOPICS = set()
RESERVED_GROUPS = set()

# The pinned ACL matrix. Rule key: (resource type, name, pattern, ops, type).
# Pattern defaults to `literal`, type defaults to `allow` (CRD defaults).
# Derived from docs/architecture/kafka-topics.md (the topic catalogue is the
# source of truth) — see the matrix in docs/architecture/kafka-kubernetes.md §5.
def rule(rtype, name, ops, pattern='literal', acls_type='allow'):
    return (rtype, name, pattern, frozenset(ops), acls_type)


TOPIC = 'topic'
GROUP = 'group'
EXPECTED_ACLS = {
    # API / outbox publisher — the SINGLE publisher (S16-27): the api role is
    # the only role whose outbox publisher loop runs in a kafka-wired deploy
    # (the chart pins the publisher off for the worker roles), and the outbox
    # claim is topic-agnostic — so this identity holds the Write rule of every
    # produced topic, whichever role enqueued it. run-cancelled is a declared
    # surface with no in-app producer (kafka-topics.md) — no rule. The API role
    # never consumes, never creates topics, never touches the DLQ.
    'agentflow-api': {
        rule(TOPIC, 'agentflow.workflow.run-requested.v1', ['Write']),
        rule(TOPIC, 'agentflow.workflow.run-resumed.v1', ['Write']),
        rule(TOPIC, 'agentflow.workflow.run-rejected.v1', ['Write']),
        rule(TOPIC, 'agentflow.document.ingestion-requested.v1', ['Write']),
        rule(TOPIC, 'agentflow.document.indexed.v1', ['Write']),
    },
    # Workflow execution worker: ZERO ACL rules (S16-27, the single-publisher
    # wiring) — the chart pins this role's outbox publisher off, so no Write
    # rules: step-ready / run-finished are declared surfaces with no in-app
    # producer (kafka-topics.md), run-resumed / run-rejected are delivered by
    # the api identity. The CR stays: the role still authenticates via SCRAM
    # under this identity (broker-side client attribution + audit trail).
    # (S16-28 trimmed the unused Read rules + the group Read rule — no in-app
    # Kafka consumer; the run journey is DB-polling driven.)
    'agentflow-workflow-worker': set(),
    # Ingestion worker: Read ingestion-requested + its own group. The indexed
    # Write rule moved to the api identity (S16-27 — the single publisher
    # delivers the event this role enqueues through the outbox). Failure
    # events go to the dlq_messages DB path — no failure topic exists, so no
    # DLQ access for this identity.
    'agentflow-ingestion-worker': {
        rule(TOPIC, 'agentflow.document.ingestion-requested.v1', ['Read']),
        rule(GROUP, 'agentflow.ingestion-worker', ['Read']),
    },
    # Smoke identity (consumed by the S15-48 smoke Job): the correlation topic
    # (write/read/describe) + its own group. Fail-closed on everything else
    # (auto-creation is off, no Create ACL); S15-48 declared the topic.
    'agentflow-smoke': {
        rule(TOPIC, 'agentflow.smoke.correlation.v1', ['Write', 'Read', 'Describe']),
        rule(GROUP, 'agentflow.smoke', ['Read']),
    },
    # Operations (investigation scope, not a runtime role): read-only over the
    # bounded `agentflow.` prefix — topics and groups. Never mutates anything.
    # DescribeConfigs on the topic prefix: the Kafka 4.x `kafka-topics
    # --describe` tool fetches topic configs internally (S15-42 live drill).
    'agentflow-operations': {
        rule(TOPIC, 'agentflow.', ['Read', 'Describe', 'DescribeConfigs'], pattern='prefix'),
        rule(GROUP, 'agentflow.', ['Read'], pattern='prefix'),
    },
}

# Operations a runtime identity must NEVER hold: topic creation/deletion/
# mutation and cluster-level actions. Read/Write/Describe are legitimate for
# runtime identities — the pinned matrix decides which identity holds which.
RUNTIME_FORBIDDEN_OPS = {'Create', 'Delete', 'Alter', 'AlterConfigs',
                         'ClusterAction', 'All'}
# The operations identity is investigation-only: read/describe/describe-configs,
# nothing mutating (no Write/Create/Delete/Alter/ClusterAction).
OPERATIONS_ALLOWED_OPS = {'Read', 'Describe', 'DescribeConfigs'}

# --- 1. parse every manifest; the set must be exactly the five identities ---
files = sorted(glob.glob(os.path.join(users_dir, '*.yaml')))
if not files:
    fail('no KafkaUser manifests found under %s' % users_dir)

documents = []
for path in files:
    try:
        with open(path, encoding='utf-8') as handle:
            parsed = yaml.safe_load(handle)
    except (OSError, yaml.YAMLError) as exc:
        fail('%s cannot be parsed: %s' % (path, exc))
        continue
    if not isinstance(parsed, dict):
        fail('%s does not contain a YAML mapping' % path)
        continue
    if parsed.get('apiVersion') != 'kafka.strimzi.io/v1':
        fail('%s: apiVersion must be kafka.strimzi.io/v1, got %r'
             % (path, parsed.get('apiVersion')))
    if parsed.get('kind') != 'KafkaUser':
        fail('%s: kind must be KafkaUser, got %r' % (path, parsed.get('kind')))
    documents.append((path, parsed))

names = []
for doc_path_entry, doc in documents:
    name = (doc.get('metadata') or {}).get('name')
    if not isinstance(name, str) or not name:
        fail('%s: metadata.name is missing' % doc_path_entry)
    else:
        names.append(name)

missing = EXPECTED_IDENTITIES - set(names)
extra = set(names) - EXPECTED_IDENTITIES
if missing:
    fail('missing identity CR(s): %s' % ', '.join(sorted(missing)))
if extra:
    fail('unexpected identity CR(s) — the S15-42 identity set is pinned: %s'
         % ', '.join(sorted(extra)))

# --- 2/3/4. per-identity checks --------------------------------------------
try:
    with open(catalog_path, encoding='utf-8') as handle:
        catalog_text = handle.read()
except OSError as exc:
    fail('cannot read the catalogue (%s): %s' % (catalog_path, exc))
    catalog_text = ''
try:
    with open(doc_path, encoding='utf-8') as handle:
        doc_text = handle.read()
except OSError as exc:
    fail('cannot read the matrix document (%s): %s' % (doc_path, exc))
    doc_text = ''

catalog_topics = set(re.findall(r'`(agentflow\.[A-Za-z0-9.\-]+\.v\d+)`', catalog_text))
# Consumer groups: every `agentflow.<role>` token the catalogue names in
# backticks (the group table rows and the consumer-group section use exactly
# this shape). The pinned matrix's group names must be traceable to it.
catalog_groups = set(re.findall(r'`(agentflow\.[a-z\-]+)`', catalog_text))

for path, doc in documents:
    name = (doc.get('metadata') or {}).get('name')
    if name not in EXPECTED_IDENTITIES:
        continue  # already reported as unexpected
    metadata = doc.get('metadata') or {}
    labels = metadata.get('labels') or {}
    if metadata.get('namespace') != 'agentflow-kafka':
        fail('%s (%s): namespace must be agentflow-kafka' % (path, name))
    for label, expected in (
        ('app.kubernetes.io/name', 'agentflow'),
        ('app.kubernetes.io/part-of', 'agentflow'),
        ('app.kubernetes.io/component', 'messaging'),
        ('strimzi.io/cluster', 'agentflow-kafka'),
    ):
        if labels.get(label) != expected:
            fail('%s (%s): label %s must be %r' % (path, name, label, expected))

    spec = doc.get('spec') or {}
    auth = spec.get('authentication') or {}
    if auth.get('type') != 'scram-sha-512':
        fail('%s (%s): authentication.type must be scram-sha-512, got %r'
             % (path, name, auth.get('type')))
    if 'password' in auth:
        fail('%s (%s): credential material in Git is forbidden — the User '
             'Operator generates the SCRAM credentials into the Secret named '
             'after the user; remove spec.authentication.password' % (path, name))
    if 'quotas' in spec:
        fail('%s (%s): spec.quotas is out of scope for S15-42 — drop it or '
             'give it its own task + gate update' % (path, name))

    authorization = spec.get('authorization') or {}
    if authorization.get('type') != 'simple':
        fail('%s (%s): authorization.type must be simple, got %r'
             % (path, name, authorization.get('type')))
    acls = authorization.get('acls')
    # S16-27: an EMPTY acls list is legitimate for an identity whose pinned set
    # is empty (the workflow-worker identity under the single-publisher wiring —
    # the CR stays for SCRAM client attribution). The pin comparison below is
    # the enforcement: a non-empty pinned set with an empty list fails as
    # missing rules; a rule planted on the zero-ACL identity fails as an
    # unexpected ACL.
    if not isinstance(acls, list):
        fail('%s (%s): authorization.acls must be a list (possibly empty — '
             'only for an identity whose pinned set is empty)' % (path, name))
        continue

    actual = set()
    for index, acl in enumerate(acls):
        if not isinstance(acl, dict):
            fail('%s (%s) acls[%d]: not a mapping' % (path, name, index))
            continue
        resource = acl.get('resource') or {}
        rtype = resource.get('type')
        if rtype not in (TOPIC, GROUP):
            fail('%s (%s) acls[%d]: resource.type must be topic or group, '
                 'got %r (runtime/operations identities hold no cluster or '
                 'transactionalId ACL)' % (path, name, index, rtype))
            continue
        rname = resource.get('name')
        pattern = resource.get('patternType', 'literal')
        if pattern not in ('literal', 'prefix'):
            fail('%s (%s) acls[%d]: resource.patternType must be literal or '
                 'prefix, got %r' % (path, name, index, pattern))
            continue
        if not isinstance(rname, str) or not rname:
            fail('%s (%s) acls[%d]: resource.name is required' % (path, name, index))
            continue
        if rname == '*':
            fail('%s (%s) acls[%d]: the `*` wildcard is forbidden — runtime '
                 'identities use literal names, operations the pinned '
                 '`agentflow.` prefix' % (path, name, index))
            continue
        if name != 'agentflow-operations' and pattern != 'literal':
            fail('%s (%s) acls[%d]: runtime/smoke identities are '
                 'literal-only; patternType=%r widens the surface' % (path, name, index, pattern))
            continue
        if name == 'agentflow-operations' and pattern == 'prefix' and rname != 'agentflow.':
            fail('%s (%s) acls[%d]: the operations pattern is pinned to the '
                 '`agentflow.` prefix, got %r' % (path, name, index, rname))
            continue
        ops = acl.get('operations')
        if not isinstance(ops, list) or not ops:
            fail('%s (%s) acls[%d]: operations must be a non-empty list'
                 % (path, name, index))
            continue
        if name == 'agentflow-operations':
            bad = set(ops) - OPERATIONS_ALLOWED_OPS
            if bad:
                fail('%s (agentflow-operations) acls[%d]: the investigation '
                     'identity is read-only — forbidden operations %s'
                     % (path, index, ', '.join(sorted(bad))))
                continue
        else:
            bad = set(ops) & RUNTIME_FORBIDDEN_OPS
            if bad:
                fail('%s (%s) acls[%d]: runtime identities hold no topic '
                     'creation/mutation/cluster operations — forbidden %s'
                     % (path, name, index, ', '.join(sorted(bad))))
                continue
        atype = acl.get('type', 'allow')
        if atype not in ('allow', 'deny'):
            fail('%s (%s) acls[%d]: type must be allow or deny, got %r'
                 % (path, name, index, atype))
            continue
        actual.add(rule(rtype, rname, ops, pattern=pattern, acls_type=atype))

    expected = EXPECTED_ACLS.get(name, set())
    missing_rules = expected - actual
    extra_rules = actual - expected
    # Sort by (type, name, sorted ops) — never compare the frozensets directly.
    sort_key = lambda r: (r[0], r[1], tuple(sorted(r[3])))  # noqa: E731
    for rtype, rname, _pattern, ops, _t in sorted(missing_rules, key=sort_key):
        fail('%s (%s): pinned ACL missing — %s %r with operations %s'
             % (path, name, rtype, rname, ' '.join(sorted(ops))))
    for rtype, rname, pattern, ops, _t in sorted(extra_rules, key=sort_key):
        fail('%s (%s): unexpected ACL — %s %r pattern=%r operations %s '
             '(the matrix is pinned; update EXPECTED_ACLS + the matrix doc '
             'in the same PR)'
             % (path, name, rtype, rname, pattern, ', '.join(sorted(ops))))

    # DLQ boundary: runtime identities never touch the .dlq topics.
    for rtype, rname, _pattern, _ops, _t in actual:
        if rtype == TOPIC and rname.endswith('.dlq') and name in RUNTIME_IDENTITIES:
            fail('%s (%s): runtime identity holds ACL on DLQ topic %r — the '
                 'DLQ is the operations identity\'s bounded investigation '
                 'scope only' % (path, name, rname))

    # Catalogue cross-check (literal names must exist in the catalogue, or be
    # a pinned reservation that the matrix documents).
    for rtype, rname, pattern, _ops, _t in actual:
        if rtype != TOPIC or pattern != 'literal':
            continue
        if rname in RESERVED_TOPICS:
            if rname not in doc_text:
                fail('%s (%s): reserved topic %r must be documented in '
                     'kafka-kubernetes.md (the reservation contract)' % (path, name, rname))
            continue
        if rname not in catalog_topics:
            fail('%s (%s): topic %r is not in the catalogue '
                 '(docs/architecture/kafka-topics.md) — declare it there + '
                 'in the topic manifest first' % (path, name, rname))
    for rtype, rname, pattern, _ops, _t in actual:
        if rtype != GROUP or pattern != 'literal':
            continue
        if rname in RESERVED_GROUPS:
            if rname not in doc_text:
                fail('%s (%s): reserved group %r must be documented in '
                     'kafka-kubernetes.md' % (path, name, rname))
            continue
        if rname not in catalog_groups:
            fail('%s (%s): consumer group %r is not in the catalogue '
                 '(docs/architecture/kafka-topics.md)' % (path, name, rname))

# --- 5. cross-file: the matrix documents every identity; the cluster file ---
for identity in sorted(EXPECTED_IDENTITIES):
    if identity not in doc_text:
        fail('docs/architecture/kafka-kubernetes.md: identity %r is not '
             'documented in the access matrix (§5)' % identity)
for reserved in sorted(RESERVED_TOPICS | RESERVED_GROUPS):
    if reserved not in doc_text:
        fail('docs/architecture/kafka-kubernetes.md: reservation %r is not '
             'documented in the matrix' % reserved)

try:
    with open(cluster_path, encoding='utf-8') as handle:
        cluster = yaml.safe_load(handle)
except (OSError, yaml.YAMLError) as exc:
    fail('cannot read the Kafka CR (%s): %s' % (cluster_path, exc))
    cluster = None
if cluster is not None:
    if not isinstance(cluster, dict) or cluster.get('kind') != 'Kafka':
        fail('%s is not a Kafka CR' % cluster_path)
    else:
        cluster_ns = (cluster.get('metadata') or {}).get('namespace')
        if cluster_ns != 'agentflow-kafka':
            fail('%s: the Kafka CR namespace is %r — KafkaUser resources '
                 'must live in the cluster\'s namespace (agentflow-kafka)'
                 % (cluster_path, cluster_ns))
        entity_operator = (cluster.get('spec') or {}).get('entityOperator') or {}
        if entity_operator.get('userOperator') is None:
            fail('%s: spec.entityOperator.userOperator is absent — the User '
                 'Operator would never reconcile the KafkaUser CRs' % cluster_path)

if failures:
    print('FAIL:')
    for message in failures:
        print('  - %s' % message)
    sys.exit(1)
print('PASS: %d KafkaUser identities, ACL matrix pinned, catalogue '
      'cross-check clean' % len(documents))
PYEOF
}

# ---------------------------------------------------------------------------
# Self-tests: each planted violation must make the gate fail.
# ---------------------------------------------------------------------------
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/agentflow-kafka-users-selftest.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

plant_base_dir() {
  # $1 = plant name — mirrors the repo layout under a fresh dir:
  # infra/kafka/users/*.yaml + infra/kafka/cluster/kafka.yaml +
  # docs/architecture/kafka-kubernetes.md + docs/architecture/kafka-topics.md.
  # Echoes the NATIVE (Windows) path: the plant scripts and the checker are
  # native binaries, which do not resolve MSYS paths like /d/Project/...
  local name="$1"
  local dir="$TMP_DIR/$name"
  mkdir -p "$dir/infra/kafka/users" "$dir/infra/kafka/cluster" "$dir/docs/architecture"
  cp "$ROOT_NATIVE/infra/kafka/users/"*.yaml "$dir/infra/kafka/users/"
  cp "$ROOT_NATIVE/infra/kafka/cluster/kafka.yaml" "$dir/infra/kafka/cluster/kafka.yaml"
  cp "$ROOT_NATIVE/docs/architecture/kafka-kubernetes.md" "$dir/docs/architecture/kafka-kubernetes.md"
  cp "$ROOT_NATIVE/docs/architecture/kafka-topics.md" "$dir/docs/architecture/kafka-topics.md"
  cygpath -w "$dir" 2>/dev/null || echo "$dir"
}

plant_user_edit() {
  # $1 = plant base dir, $2 = user file, $3 = a ONE-LINE python statement
  # executed against the parsed `doc` — a non-matching selector raises, which
  # is the anchor assertion: the plant script crashes instead of silently
  # planting nothing.
  "$GATE_PYTHON" - "$1" "$2" "$3" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys

import yaml

base_dir, filename, stmt = sys.argv[1], sys.argv[2], sys.argv[3]
path = base_dir + '/infra/kafka/users/' + filename
with open(path, encoding='utf-8') as f:
    doc = yaml.safe_load(f)
exec(stmt)
with open(path, 'w', encoding='utf-8') as f:
    yaml.safe_dump(doc, f, sort_keys=False)
PYEOF
}

plant_and_expect_rejection() {
  # $1 = planted base dir, $2 = description
  local plant="$1" desc="$2"
  if run_user_checks "$plant" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

# 1. Wildcard topic ACL on the API identity.
PLANT="$(plant_base_dir plant-wildcard)"
plant_user_edit "$PLANT" agentflow-api.yaml \
  "doc['spec']['authorization']['acls'].append({'resource': {'type': 'topic', 'name': '*', 'patternType': 'literal'}, 'operations': ['Read', 'Write']})"
plant_and_expect_rejection "$PLANT" "wildcard topic ACL on a runtime identity"

# 2. Authentication type flipped away from SCRAM.
PLANT="$(plant_base_dir plant-auth-flip)"
plant_user_edit "$PLANT" agentflow-api.yaml \
  "doc['spec']['authentication']['type'] = 'tls'"
plant_and_expect_rejection "$PLANT" "authentication type flipped from scram-sha-512"

# 3. Credential material planted into the CR.
PLANT="$(plant_base_dir plant-password)"
plant_user_edit "$PLANT" agentflow-api.yaml \
  "doc['spec']['authentication']['password'] = 'planted-credential'"
plant_and_expect_rejection "$PLANT" "password field in the CR"

# 4. DLQ write planted on the workflow worker.
PLANT="$(plant_base_dir plant-dlq-write)"
plant_user_edit "$PLANT" agentflow-workflow-worker.yaml \
  "doc['spec']['authorization']['acls'].append({'resource': {'type': 'topic', 'name': 'agentflow.workflow.step-ready.v1.dlq', 'patternType': 'literal'}, 'operations': ['Write']})"
plant_and_expect_rejection "$PLANT" "DLQ write on a runtime identity"

# 5. A consumer-group ACL on the API identity (the API role never consumes).
PLANT="$(plant_base_dir plant-api-group)"
plant_user_edit "$PLANT" agentflow-api.yaml \
  "doc['spec']['authorization']['acls'].append({'resource': {'type': 'group', 'name': 'agentflow.workflow-worker', 'patternType': 'literal'}, 'operations': ['Read']})"
plant_and_expect_rejection "$PLANT" "group ACL on the API identity"

# 6. Prefix pattern on a runtime identity.
PLANT="$(plant_base_dir plant-runtime-prefix)"
plant_user_edit "$PLANT" agentflow-ingestion-worker.yaml \
  "doc['spec']['authorization']['acls'][0]['resource']['patternType'] = 'prefix'"
plant_and_expect_rejection "$PLANT" "prefix pattern on a runtime identity"

# 7. A deleted identity.
PLANT="$(plant_base_dir plant-deleted-identity)"
rm "$PLANT/infra/kafka/users/agentflow-operations.yaml"
plant_and_expect_rejection "$PLANT" "deleted identity CR"

# 8. The operations prefix widened to the wildcard.
PLANT="$(plant_base_dir plant-ops-wildcard)"
plant_user_edit "$PLANT" agentflow-operations.yaml \
  "doc['spec']['authorization']['acls'][0]['resource']['name'] = '*'"
plant_and_expect_rejection "$PLANT" "operations prefix widened to *"

# 9. Topic-creation operation planted on a runtime identity.
PLANT="$(plant_base_dir plant-create-op)"
plant_user_edit "$PLANT" agentflow-api.yaml \
  "doc['spec']['authorization']['acls'][0]['operations'].append('Create')"
plant_and_expect_rejection "$PLANT" "Create operation on a runtime identity"

# 10. A Write rule planted on the zero-ACL workflow-worker identity (S16-27 —
#     the empty pin must stay fail-capable).
PLANT="$(plant_base_dir plant-zero-acl-write)"
plant_user_edit "$PLANT" agentflow-workflow-worker.yaml \
  "doc['spec']['authorization']['acls'].append({'resource': {'type': 'topic', 'name': 'agentflow.workflow.run-requested.v1', 'patternType': 'literal'}, 'operations': ['Write']})"
plant_and_expect_rejection "$PLANT" "Write rule on the zero-ACL workflow-worker identity"

# ---------------------------------------------------------------------------
# The real gate over the working tree.
# ---------------------------------------------------------------------------
for required in "$USERS_DIR" "$KAFKA_CLUSTER_FILE" "$KAFKA_DOC" "$CATALOG"; do
  [ -e "$required" ] || die "missing required path: $required"
done
ls "$USERS_DIR"/*.yaml >/dev/null 2>&1 || die "no KafkaUser manifests under $USERS_DIR"

echo
run_user_checks "$ROOT_NATIVE" || fail "Kafka users check failed"

echo
echo "==> KAFKA USERS GATE: PASS"
log "five KafkaUser identities (api / workflow-worker / ingestion-worker / smoke / operations) — SCRAM-SHA-512 + the simple authorizer, namespace agentflow-kafka, strimzi.io/cluster association; no credential material in Git"
log "the ACL matrix is pinned per identity — S16-27 single publisher: the api identity holds the Write rule of every produced topic, the workflow-worker identity pins an empty rule set (the CR stays for SCRAM client attribution); runtime/smoke identities literal-only; operations pinned to the agentflow. prefix; no wildcard ACL, no DLQ access for runtime identities, no topic-creation or mutation operations for runtime identities"
log "every literal topic/group name cross-checked against the catalogue (docs/architecture/kafka-topics.md) — S15-48 declared the smoke topic/group there (the reservation sets are now empty); the Kafka CR enables the User Operator"
log "self-tests reject all ten plantings (wildcard, auth flip, planted password, DLQ write, group on API, runtime prefix, deleted identity, ops wildcard, Create op, Write on the zero-ACL workflow-worker identity)"