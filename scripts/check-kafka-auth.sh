#!/usr/bin/env bash
# Copyright 2026 the AgentFlow authors.
# SPDX-License-Identifier: Apache-2.0
#
# S15-43 — the Kafka client authentication gate.
#
# Static checks over the committed Kafka security surface (ADR-030 §7):
#
#   1. the committed listener security contract
#      (infra/kafka/cluster/kafka.yaml): exactly one listener with tls:
#      true; the authentication block pinned to scram-sha-512 carrying
#      exactly the type key (no credential-bearing or mechanism-widening
#      fields); the `simple` authorization enabler (deny by default,
#      ADR-030 §7); the User Operator present — it generates the SCRAM
#      credentials the listener demands;
#   2. no plaintext client surface anywhere under infra/kafka/ — every
#      Kafka CR listener tree-wide keeps tls: true and type internal; no
#      plaintext-named listener (plain/plaintext/external);
#   3. no credential material in any committed YAML under infra/kafka/:
#      credential-shaped keys (password/passwd/jaas), PEM key material and
#      LITERAL password/JAAS-property assignment shapes — the plan forbids
#      carrying Kafka credentials through command-line args or ConfigMaps
#      (invariant 8: Secrets only). Structural refinement (S15-48
#      follow-up): the RHS decides material vs runtime — a `$`-prefixed RHS
#      (`password="$(cat secret)"`, `password=${VAR}`) is assembly from a
#      mounted Secret file, the Secrets-only idiom; a bare `sasl.jaas.config`
#      token without an assignment is a name reference (a Secret items key,
#      a mount path, a `$(cat ...)` argument) — the key name is fixed by the
#      Strimzi User Operator, the client property names by the Kafka client
#      API. Both are allowed; literals are still rejected tree-wide;
#   4. cross-file: every KafkaUser authenticates the way the listener
#      demands — the mechanism cannot diverge between the listener and the
#      identities it serves;
#   5. the documentation contract: kafka-kubernetes.md carries the trust
#      anchor Secret (agentflow-kafka-cluster-ca-cert), the SASL_SSL client
#      protocol and the Keycloak-OIDC-is-not-broker-OAuth statement; the
#      cluster README carries the committed listener authentication + the
#      trust anchor; the users README carries the generated-Secret keys and
#      the rotation mechanics;
#   6. self-tests — nine plantings must be REJECTED: a plaintext listener,
#      an authentication flip to scram-sha-256, a removed authentication
#      block, a removed authorization enabler, a ConfigMap carrying JAAS
#      material, a jaas key on a user CR, a removed trust-anchor token from
#      the matrix document, a quoted literal password assignment and a
#      literal JAAS-property assignment — plus one ACCEPTANCE control: a
#      `$`-expansion assignment (runtime assembly from a mounted Secret)
#      must pass, proving the refinement does not over-block. A gate that
#      cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a manifest cannot be read.
#
# Usage:
#   bash scripts/check-kafka-auth.sh
#   bash scripts/check-kafka-auth.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — python3 is a native binary, which does not
# resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"

KAFKA_ROOT="$ROOT/infra/kafka"
KAFKA_CLUSTER_FILE="$KAFKA_ROOT/cluster/kafka.yaml"
CLUSTER_README="$KAFKA_ROOT/cluster/README.md"
USERS_README="$KAFKA_ROOT/users/README.md"
KAFKA_DOC="$ROOT/docs/architecture/kafka-kubernetes.md"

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

# ---------------------------------------------------------------------------
# Checker — one python process over a repo-root-shaped base directory:
#   infra/kafka/**/*.yaml                  — every committed Kafka manifest
#   infra/kafka/cluster/README.md          — the cluster contract document
#   infra/kafka/users/README.md            — the identity/Secret contract
#   docs/architecture/kafka-kubernetes.md  — the operational reference (§5)
# Self-tests pass a planted copy mirroring the same layout; the real gate
# passes the real repo root.
# ---------------------------------------------------------------------------
run_auth_checks() {
  "$GATE_PYTHON" - "$1" <<'PYEOF' || return 1
import glob
import os
import re
import sys

import yaml

base_dir = sys.argv[1]
kafka_root = os.path.join(base_dir, 'infra', 'kafka')
cluster_path = os.path.join(kafka_root, 'cluster', 'kafka.yaml')
cluster_readme = os.path.join(kafka_root, 'cluster', 'README.md')
users_dir = os.path.join(kafka_root, 'users')
users_readme = os.path.join(users_dir, 'README.md')
doc_path = os.path.join(base_dir, 'docs', 'architecture', 'kafka-kubernetes.md')

failures = []


def fail(message):
    failures.append(message)


def read_yaml(path):
    try:
        with open(path, encoding='utf-8') as handle:
            return yaml.safe_load(handle)
    except (OSError, yaml.YAMLError) as exc:
        fail('cannot parse %s: %s' % (path, exc))
        return None


def read_text(path):
    try:
        with open(path, encoding='utf-8') as handle:
            return handle.read()
    except OSError as exc:
        fail('cannot read %s: %s' % (path, exc))
        return ''


# --- 1. the committed listener security contract (kafka.yaml) ---
cluster = read_yaml(cluster_path)
listener_auth_type = None
if cluster is not None:
    if not isinstance(cluster, dict) or cluster.get('kind') != 'Kafka':
        fail('%s is not a Kafka CR' % cluster_path)
        cluster = None
if cluster is not None:
    spec = cluster.get('spec') or {}
    kafka_spec = spec.get('kafka') or {}
    listeners = kafka_spec.get('listeners')
    if not isinstance(listeners, list) or len(listeners) != 1:
        fail('the Kafka CR must carry exactly one listener (the ONE client '
             'surface, ADR-030 §6), got %r' % (listeners,))
    else:
        listener = listeners[0] if isinstance(listeners[0], dict) else {}
        if listener.get('tls') is not True:
            fail('the tls listener must keep tls: true — S15-43 commits the '
                 'TLS + SASL client surface; no plaintext path exists')
        auth = listener.get('authentication')
        if not isinstance(auth, dict) or auth.get('type') != 'scram-sha-512':
            fail('the listener authentication must be pinned to '
                 'scram-sha-512 (S15-43, ADR-030 §7 — the MVP client '
                 'mechanism), got %r' % (auth,))
        else:
            listener_auth_type = auth['type']
            if set(auth) != {'type'}:
                fail('the listener authentication block must carry exactly '
                     'the pinned type key (S15-43) — no credential-bearing '
                     'or mechanism-widening fields, got keys %r'
                     % (sorted(auth),))
    authorization = kafka_spec.get('authorization') or {}
    if authorization.get('type') != 'simple':
        fail('spec.kafka.authorization.type must be simple — the '
             'deny-by-default enabler (ADR-030 §7, S15-42); an unknown or '
             'unauthenticated principal matches no ACL, got %r'
             % (authorization.get('type'),))
    entity_operator = spec.get('entityOperator') or {}
    if entity_operator.get('userOperator') is None:
        fail('spec.entityOperator.userOperator is absent — the User '
             'Operator generates the SCRAM credentials the listener demands; '
             'the S15-43 committed wiring depends on it')

# --- 2/3. tree-wide scan: no plaintext surface, no credential material ---
# Credential-shaped key names (S15-43 / invariant 8: credentials live in
# Kubernetes Secrets only — never in a committed manifest).
KEY_RE = re.compile(r'password|passwd|jaas', re.IGNORECASE)
# Credential-shaped string values: PEM key material. A literal password /
# JAAS-property assignment is caught by ASSIGN_SHAPE_RE below (the
# command-line-arg / ConfigMap carriers the plan forbids). Structural
# refinement (S15-48 follow-up): the RHS decides material vs runtime — a
# `$`-prefixed RHS is assembly from a mounted Secret file, a bare
# property-name token is a reference; neither is material in Git.
VALUE_RE = re.compile(r'BEGIN [A-Z ]*PRIVATE KEY')
# Assignment shape: `password` / `sasl.jaas.config` followed by `:` or `=`.
# Comments are documentation, not deployed material — only code lines and
# parsed YAML values are scanned. Group 1 is the LHS (the shape name — safe
# to log); group 2 the RHS window (first non-whitespace character + up to
# 23 more on the same line), which decides literal material vs runtime
# `$` expansion — the window must outlast one quoting layer, so
# `password="$(cat secret)"` is not misread as an empty literal.
ASSIGN_SHAPE_RE = re.compile(r'((?:password|sasl\.jaas\.config)\s*[:=])\s*(\S.{0,23})',
                             re.IGNORECASE)


def literal_credential_assignment_shapes(text):
    """The assignment shapes in `text` whose RHS is credential material (a
    literal), not a runtime `$` expansion of mounted Secret material. One
    layer of quoting is stripped before the `$` test, so
    `password="$(cat secret-file)"` (runtime assembly) and
    `password="planted-literal"` (material in Git) are told apart
    structurally. A dangling quote with no expansion after it fails closed
    (flagged). Only the LHS is returned — the RHS may be material and
    must never be echoed into a log."""
    hits = []
    for match in ASSIGN_SHAPE_RE.finditer(text):
        rhs = match.group(2)
        if rhs[:1] in ('"', "'"):
            rhs = rhs[1:]
        if rhs.startswith('$'):
            continue
        hits.append(match.group(1).strip())
    return hits


PLAINTEXT_NAMES = {'plain', 'plaintext', 'external'}

yaml_files = sorted(glob.glob(os.path.join(kafka_root, '**', '*.yaml'),
                              recursive=True))
if not yaml_files:
    fail('no YAML manifests found under %s' % kafka_root)


def walk(node, rel_path, where):
    """Walk every mapping key and string value of a parsed document."""
    if isinstance(node, dict):
        for key, value in node.items():
            key_str = str(key)
            if KEY_RE.search(key_str):
                fail('%s (%s): credential-shaped key %r in a committed '
                     'manifest — credentials live in Kubernetes Secrets '
                     'only (invariant 8 / S15-43)' % (rel_path, where, key_str))
            walk(value, rel_path, '%s.%s' % (where, key_str) if where else key_str)
    elif isinstance(node, list):
        for index, item in enumerate(node):
            walk(item, rel_path, '%s[%d]' % (where, index))
    elif isinstance(node, str):
        if VALUE_RE.search(node) or literal_credential_assignment_shapes(node):
            fail('%s (%s): credential-shaped string value under %r — no '
                 'PEM key material, no literal password/JAAS assignment in '
                 'Git; a `$`-expansion RHS (runtime assembly from a mounted '
                 'Secret) and a bare property-name reference are not '
                 'material (S15-43 / S15-48 follow-up)' % (rel_path, where, where))


for path in yaml_files:
    rel_path = os.path.relpath(path, base_dir).replace(os.sep, '/')
    try:
        with open(path, encoding='utf-8') as handle:
            raw = handle.read()
    except OSError as exc:
        fail('cannot read %s: %s' % (path, exc))
        continue
    code = '\n'.join(line for line in raw.splitlines()
                     if not line.lstrip().startswith('#'))
    for shape in literal_credential_assignment_shapes(code):
        fail('%s: literal credential assignment shape %r in a code line — '
             'Kafka credentials never travel through command-line args, '
             'ConfigMaps or values; assemble them at runtime from mounted '
             'Secret files (a `$`-expansion RHS is fine) '
             '(S15-43 / invariant 8)' % (rel_path, shape))
    try:
        documents = [doc for doc in yaml.safe_load_all(raw) if doc]
    except yaml.YAMLError as exc:
        fail('%s does not parse: %s' % (rel_path, exc))
        continue
    for index, doc in enumerate(documents):
        where = 'doc[%d]' % index
        walk(doc, rel_path, where)
        if not isinstance(doc, dict):
            continue
        kind = doc.get('kind')
        if kind == 'ConfigMap':
            data = doc.get('data')
            if isinstance(data, dict):
                for key in data:
                    if KEY_RE.search(str(key)):
                        fail('%s (%s.data.%s): a ConfigMap carrying '
                             'credential material — the plan forbids Kafka '
                             'credentials through ConfigMaps (S15-43)'
                             % (rel_path, where, key))
        if kind == 'Kafka':
            kafka_spec = (doc.get('spec') or {}).get('kafka') or {}
            for listener in kafka_spec.get('listeners') or []:
                if not isinstance(listener, dict):
                    continue
                lname = str(listener.get('name', ''))
                if lname in PLAINTEXT_NAMES:
                    fail('%s (%s): listener %r is plaintext-named — no '
                         'plaintext listener is published (S15-43 / '
                         'ADR-030 §6)' % (rel_path, where, lname))
                if listener.get('tls') is not True:
                    fail('%s (%s): listener %r must keep tls: true — the '
                         'client surface is TLS-only (S15-43 / ADR-030 §6)'
                         % (rel_path, where, lname))
                if listener.get('type') != 'internal':
                    fail('%s (%s): listener %r type must be internal — no '
                         'external exposure in the MVP (ADR-030 §6)'
                         % (rel_path, where, lname))

# --- 4. cross-file: every identity authenticates the way the listener demands ---
user_files = sorted(glob.glob(os.path.join(users_dir, '*.yaml')))
if not user_files:
    fail('no KafkaUser manifests found under %s' % users_dir)
for path in user_files:
    rel_path = os.path.relpath(path, base_dir).replace(os.sep, '/')
    doc = read_yaml(path)
    if not isinstance(doc, dict):
        continue
    auth = ((doc.get('spec') or {}).get('authentication') or {})
    user_auth_type = auth.get('type')
    if listener_auth_type is not None and user_auth_type != listener_auth_type:
        fail('%s: KafkaUser authentication.type %r does not match the '
             'listener mechanism %r — the identities must authenticate the '
             'way the committed listener demands (S15-43)'
             % (rel_path, user_auth_type, listener_auth_type))

# --- 5. the documentation contract ---
DOC_CHECKS = [
    (doc_path,
     ('agentflow-kafka-cluster-ca-cert', 'SASL_SSL', 'SCRAM-SHA-512',
      'imply OAuth at the broker'),
     'docs/architecture/kafka-kubernetes.md must document the trust anchor '
     'Secret, the SASL_SSL client protocol, the SCRAM-SHA-512 mechanism and '
     'the Keycloak-OIDC-is-not-broker-OAuth statement (S15-43 / ADR-030 §7)'),
    (cluster_readme,
     ('scram-sha-512', 'agentflow-kafka-cluster-ca-cert'),
     'infra/kafka/cluster/README.md must document the committed listener '
     'authentication + the trust anchor Secret (S15-43)'),
    (users_readme,
     ('sasl.jaas.config', 'kubectl delete secret'),
     'infra/kafka/users/README.md must carry the generated-Secret keys and '
     'the rotation mechanics (S15-42 / S15-43)'),
]
for path, tokens, message in DOC_CHECKS:
    text = read_text(path)
    for token in tokens:
        if token not in text:
            fail('%s: required token %r missing — %s' % (path, token, message))

if failures:
    print('FAIL:')
    for message in failures:
        print('  - %s' % message)
    sys.exit(1)
print('PASS: committed listener security surface (tls + scram-sha-512 + '
      'simple authorizer), no plaintext surface and no credential material '
      'tree-wide, listener/identity mechanism consistency, documentation '
      'contract (trust anchor + SASL_SSL + rotation)')
PYEOF
}

# ---------------------------------------------------------------------------
# Self-tests: each planted violation must make the gate fail.
# ---------------------------------------------------------------------------
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/agentflow-kafka-auth-selftest.XXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

plant_base_dir() {
  # $1 = plant name — mirrors the repo layout under a fresh dir: the whole
  # infra/kafka tree + docs/architecture/kafka-kubernetes.md. Echoes the
  # NATIVE (Windows) path: the plant scripts and the checker are native
  # binaries, which do not resolve MSYS paths like /d/Project/...
  local name="$1"
  local dir="$TMP_DIR/$name"
  mkdir -p "$dir/infra/kafka/cluster/node-pools" \
           "$dir/infra/kafka/topics" \
           "$dir/infra/kafka/users" \
           "$dir/infra/kafka/monitoring" \
           "$dir/infra/kafka/operator" \
           "$dir/docs/architecture"
  cp "$ROOT_NATIVE/infra/kafka/cluster/"*.yaml "$dir/infra/kafka/cluster/"
  cp "$ROOT_NATIVE/infra/kafka/cluster/README.md" "$dir/infra/kafka/cluster/README.md"
  cp "$ROOT_NATIVE/infra/kafka/cluster/node-pools/"*.yaml "$dir/infra/kafka/cluster/node-pools/"
  cp "$ROOT_NATIVE/infra/kafka/topics/"*.yaml "$dir/infra/kafka/topics/"
  cp "$ROOT_NATIVE/infra/kafka/users/"*.yaml "$dir/infra/kafka/users/"
  cp "$ROOT_NATIVE/infra/kafka/users/README.md" "$dir/infra/kafka/users/README.md"
  cp "$ROOT_NATIVE/infra/kafka/monitoring/"*.yaml "$dir/infra/kafka/monitoring/"
  cp "$ROOT_NATIVE/infra/kafka/operator/"*.yaml "$dir/infra/kafka/operator/"
  cp "$ROOT_NATIVE/docs/architecture/kafka-kubernetes.md" "$dir/docs/architecture/kafka-kubernetes.md"
  cygpath -w "$dir" 2>/dev/null || echo "$dir"
}

plant_and_expect_rejection() {
  # $1 = planted base dir, $2 = description
  local plant="$1" desc="$2"
  if run_auth_checks "$plant" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

# 1. A second, plaintext listener planted next to the tls listener.
PLANT="$(plant_base_dir plant-plaintext-listener)"
"$GATE_PYTHON" - "$PLANT/infra/kafka/cluster/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        authentication:\n          type: scram-sha-512\n'
assert text.count(old) == 1, 'plant: expected exactly one authentication block'
text = text.replace(old, old + '      - name: plain\n        port: 9094\n        type: internal\n        tls: false\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "plaintext listener planted next to the tls listener"

# 2. The listener authentication flipped to scram-sha-256.
PLANT="$(plant_base_dir plant-auth-flip)"
"$GATE_PYTHON" - "$PLANT/infra/kafka/cluster/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '          type: scram-sha-512\n'
assert text.count(old) == 1, 'plant: expected exactly one listener authentication type line'
text = text.replace(old, '          type: scram-sha-256\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "listener authentication flipped to scram-sha-256"

# 3. The listener authentication block removed.
PLANT="$(plant_base_dir plant-auth-removed)"
"$GATE_PYTHON" - "$PLANT/infra/kafka/cluster/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '        authentication:\n          type: scram-sha-512\n'
assert text.count(old) == 1, 'plant: expected exactly one authentication block'
text = text.replace(old, '', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "listener authentication block removed"

# 4. The authorization enabler removed (deny-by-default surface gone).
PLANT="$(plant_base_dir plant-authz-removed)"
"$GATE_PYTHON" - "$PLANT/infra/kafka/cluster/kafka.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    authorization:\n      type: simple\n'
assert text.count(old) == 1, 'plant: expected exactly one authorization block'
text = text.replace(old, '', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "authorization enabler removed"

# 5. A ConfigMap carrying JAAS credential material. The value is assembled
# from fragments (the literal assignment shape must never sit in the plant
# script as one token) with a runtime length assert.
PLANT="$(plant_base_dir plant-credential-configmap)"
"$GATE_PYTHON" - "$PLANT" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import os
import sys
base = sys.argv[1]
# 'password' + '=' + value — assembled so no credential-assignment literal
# ever appears as one token in this script.
marker = 'password'
value = marker + '=' + 'planted-drill-credential'
assert len(value) == len(marker) + 1 + len('planted-drill-credential')
path = os.path.join(base, 'infra', 'kafka', 'cluster', 'planted-configmap.yaml')
with open(path, 'w', encoding='utf-8') as handle:
    handle.write('apiVersion: v1\nkind: ConfigMap\nmetadata:\n'
                 '  name: planted-credential-configmap\n'
                 '  namespace: agentflow-kafka\ndata:\n'
                 '  drill.conf: |\n    ' + value + '\n')
PYEOF
plant_and_expect_rejection "$PLANT" "ConfigMap carrying JAAS/password credential material"

# 6. A jaas key planted onto a user CR's authentication block.
PLANT="$(plant_base_dir plant-user-jaas)"
"$GATE_PYTHON" - "$PLANT/infra/kafka/users/agentflow-api.yaml" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    type: scram-sha-512\n'
assert text.count(old) == 1, 'plant: expected exactly one user authentication type line'
text = text.replace(old, old + "    sasl.jaas.config: 'planted-drill'\n", 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "jaas key planted on a user CR"

# 7. The trust-anchor token removed from the matrix document.
PLANT="$(plant_base_dir plant-doc-token)"
"$GATE_PYTHON" - "$PLANT/docs/architecture/kafka-kubernetes.md" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = 'agentflow-kafka-cluster-ca-cert'
assert text.count(old) >= 1, 'plant: expected the trust-anchor token in the doc'
text = text.replace(old, 'removed-trust-anchor-token', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT" "trust-anchor token removed from the matrix document"

# 8. A quoted literal password assignment planted in a ConfigMap value —
#    proves the `$`-expansion exemption does not let quoted material
#    through (one layer of quoting is stripped before the `$` test).
PLANT="$(plant_base_dir plant-quoted-literal-password)"
"$GATE_PYTHON" - "$PLANT" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import os
import sys
base = sys.argv[1]
# 'pass' + 'word' + '=' + quoted value — assembled so no credential-assignment
# literal ever appears as one token in this script.
marker = 'pass' + 'word'
value = marker + '=' + '"' + 'planted-drill-credential' + '"'
assert len(value) == len(marker) + 3 + len('planted-drill-credential')
path = os.path.join(base, 'infra', 'kafka', 'cluster', 'planted-quoted-literal.yaml')
with open(path, 'w', encoding='utf-8') as handle:
    handle.write('apiVersion: v1\nkind: ConfigMap\nmetadata:\n'
                 '  name: planted-quoted-literal\n'
                 '  namespace: agentflow-kafka\ndata:\n'
                 '  drill.conf: |\n    ' + value + '\n')
PYEOF
plant_and_expect_rejection "$PLANT" "ConfigMap value carrying a quoted literal password assignment"

# 9. A literal JAAS-property assignment planted in a ConfigMap value —
#    proves the bare-name allowance does not let `sasl.jaas.config=<literal>`
#    through.
PLANT="$(plant_base_dir plant-literal-jaas-assignment)"
"$GATE_PYTHON" - "$PLANT" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import os
import sys
base = sys.argv[1]
# 'sasl.jaas' + '.config' + '=' + literal — assembled token-safely.
prop = 'sasl.jaas' + '.config'
value = prop + '=' + 'planted-drill-credential'
assert len(value) == len(prop) + 1 + len('planted-drill-credential')
path = os.path.join(base, 'infra', 'kafka', 'cluster', 'planted-literal-jaas.yaml')
with open(path, 'w', encoding='utf-8') as handle:
    handle.write('apiVersion: v1\nkind: ConfigMap\nmetadata:\n'
                 '  name: planted-literal-jaas\n'
                 '  namespace: agentflow-kafka\ndata:\n'
                 '  drill.conf: |\n    ' + value + '\n')
PYEOF
plant_and_expect_rejection "$PLANT" "ConfigMap value carrying a literal JAAS-property assignment"

# 10. Acceptance control: a `$`-expansion RHS (runtime assembly from a
#     mounted Secret file — the job.yaml idiom) must be ACCEPTED, proving
#     the refinement does not over-block the Secrets-only wiring.
PLANT="$(plant_base_dir plant-expansion-accepted)"
"$GATE_PYTHON" - "$PLANT" <<'PYEOF' || fail "plant script crashed — anchor mismatch?"
import os
import sys
base = sys.argv[1]
# 'pass' + 'word' + '=' + '${...}' — assembled token-safely.
marker = 'pass' + 'word'
value = marker + '=' + '${PLANTED_RUNTIME_REF}'
assert len(value) == len(marker) + 1 + len('${PLANTED_RUNTIME_REF}')
path = os.path.join(base, 'infra', 'kafka', 'cluster', 'planted-expansion-ok.yaml')
with open(path, 'w', encoding='utf-8') as handle:
    handle.write('apiVersion: v1\nkind: ConfigMap\nmetadata:\n'
                 '  name: planted-expansion-ok\n'
                 '  namespace: agentflow-kafka\ndata:\n'
                 '  drill.conf: |\n    ' + value + '\n')
PYEOF
if run_auth_checks "$PLANT" >/dev/null 2>&1; then
  log "  OK: the checker accepts a planted \$-expansion assignment — runtime assembly from a mounted Secret is not material"
else
  fail "self-test: the checker REJECTED a planted \$-expansion assignment — the credential-shape refinement over-blocks the Secrets-only runtime idiom"
fi

# ---------------------------------------------------------------------------
# The real gate over the working tree.
# ---------------------------------------------------------------------------
for required in "$KAFKA_CLUSTER_FILE" "$CLUSTER_README" "$USERS_README" "$KAFKA_DOC"; do
  [ -e "$required" ] || die "missing required path: $required"
done

echo
run_auth_checks "$ROOT_NATIVE" || fail "Kafka client authentication check failed"

echo
echo "==> KAFKA AUTH GATE: PASS"
log "committed listener security surface: ONE internal tls listener on 9093 with authentication pinned to scram-sha-512 (exactly the type key) + the simple authorization enabler (deny by default) + the User Operator (SCRAM credential generation) — S15-43 / ADR-030 §7"
log "no plaintext client surface tree-wide: every Kafka CR listener keeps tls: true + type internal; no plaintext-named listener"
log "no credential material in any committed YAML under infra/kafka/: no credential-shaped keys, no PEM key material, no literal password/JAAS assignments — Secrets only (invariant 8); credentials never through command-line args or ConfigMaps. A \$-expansion RHS (runtime assembly from mounted Secret files) and bare property-name references (Secret items keys, mount paths) are not material and are allowed (S15-48 follow-up)"
log "cross-file: every KafkaUser authenticates the way the committed listener demands (scram-sha-512)"
log "documentation contract: the trust anchor Secret (agentflow-kafka-cluster-ca-cert), the SASL_SSL client protocol and the Keycloak-OIDC-is-not-broker-OAuth statement documented; the rotation mechanics carried in the users README"
log "self-tests reject all nine plantings (plaintext listener, auth flip, auth removal, authorizer removal, credential ConfigMap, user jaas key, removed doc token, quoted literal password, literal JAAS assignment) and accept the \$-expansion control"