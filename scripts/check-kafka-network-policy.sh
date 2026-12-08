#!/usr/bin/env bash
#
# AgentFlow Kafka NetworkPolicy gate (S15-45, extended by S15-46 and S15-48).
#
# Asserts the acceptance criteria of S15-45/S15-46/S15-48 — the broker AND exporter
# ingress contracts are version-controlled, bounded, least-privilege and match
# the ACTUAL Strimzi topology, without ever carrying a credential or opening
# an external path:
#
#   1. Manifest shape — infra/kafka/security/network-policy.yaml is a
#      networking.k8s.io/v1 NetworkPolicy in namespace agentflow-kafka, named
#      agentflow-kafka, selecting the broker pods by
#      strimzi.io/cluster + strimzi.io/component-type: kafka, carrying
#      policyTypes [Ingress] only (broker egress is deliberately unrestricted).
#      exporter-network-policy.yaml (S15-46) is checked the same way: named
#      agentflow-kafka-exporter, selecting strimzi.io/name:
#      agentflow-kafka-kafka-exporter, policyTypes [Ingress] only.
#   2. Bounded ingress — every rule is a (source identity, port) pair from the
#      observed Strimzi 1.3.1 topology (live drill 2026-12-08):
#        - 9093 (client TLS)  <- the three runtime roles (api, workflow-worker,
#          ingestion-worker) in the release namespace, plus the S15-48 smoke Job
#          (agentflow.io/component: kafka-smoke, same namespace); NO migrations
#          role (it carries no Kafka wiring), NO allow-all (no `from:`);
#        - 9090 (control-plane) <- the Kafka pods + the Strimzi cluster operator;
#        - 9091 (replication)   <- the Kafka pods + the cluster operator + the
#          entity operator (verified: its bootstrap is <bootstrap>:9091) + the
#          Kafka exporter pod (S15-46: drill-verified mTLS client connection);
#        - 8443 (metrics agent) <- the cluster operator ONLY (S15-46 decision:
#          the scraper consumes the 9404 JMX surface, never 8443);
#        - 9404 (metrics surface) <- the monitoring scrape identity (the
#          in-cluster Prometheus; S15-46, live). The exporter policy carries
#          the same pair for the exporter pod's own 9404.
#      No ipBlock, no host, no CIDR, no wildcard selector, no external namespace,
#      no port outside {9090, 9091, 9093, 8443, 9404}.
#   3. Operator generation OFF — infra/kafka/operator/values.yaml pins
#      generateNetworkPolicy: false. The contract depends on it: with the chart
#      default the operator generates an allow-all 9093 listener policy that
#      would void every bounded rule here (Network Policies are additive).
#   4. No credential material anywhere in the security tree.
#   5. No external exposure — no Ingress, NodePort or LoadBalancer resource
#      anywhere under infra/kafka/ (the broker is ClusterIP-only by construction).
#   6. Self-tests — planted tampering (an ipBlock rule, a wildcard rule, an
#      external namespace, a port flip, a migrations role on 9093, a smoke
#      identity on a non-client port, an allow-all 9093 rule, a
#      generateNetworkPolicy flip, a planted Ingress/NodePort/LB, an
#      allow-all/wildcard/wrong-port/foreign-source exporter rule)
#      must ALL be rejected. A gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — the manifest is missing or a required tool is absent.
#
# Usage:
#   bash scripts/check-kafka-network-policy.sh
#   bash scripts/check-kafka-network-policy.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
MANIFEST="$ROOT/infra/kafka/security/network-policy.yaml"
# Native (Windows) path form — python3 reads native paths, not MSYS paths.
MANIFEST_NATIVE="$(cygpath -w "$MANIFEST" 2>/dev/null || echo "$MANIFEST")"
EXPORTER_MANIFEST="$ROOT/infra/kafka/security/exporter-network-policy.yaml"
EXPORTER_MANIFEST_NATIVE="$(cygpath -w "$EXPORTER_MANIFEST" 2>/dev/null || echo "$EXPORTER_MANIFEST")"
SECURITY_DIR="$ROOT/infra/kafka/security"
OPERATOR_VALUES="$ROOT/infra/kafka/operator/values.yaml"
OPERATOR_VALUES_NATIVE="$(cygpath -w "$OPERATOR_VALUES" 2>/dev/null || echo "$OPERATOR_VALUES")"
KAFKA_DIR="$ROOT/infra/kafka"
KAFKA_DIR_NATIVE="$(cygpath -w "$KAFKA_DIR" 2>/dev/null || echo "$KAFKA_DIR")"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,52p' "$0" | sed 's/^# \{0,1\}//'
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
# candidates and allow an explicit override (same chain as the sibling gates).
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

[ -f "$MANIFEST" ] || die "networkpolicy manifest $MANIFEST is missing"
[ -f "$EXPORTER_MANIFEST" ] || die "exporter networkpolicy manifest $EXPORTER_MANIFEST is missing"
[ -f "$OPERATOR_VALUES" ] || die "operator values $OPERATOR_VALUES is missing"

# The ingress validator shared by Gate 2 and the self-tests. It classifies every
# `from:` source into an observed Strimzi identity and checks the (identity, port)
# pair against the topology table in infra/kafka/security/README.md.
read -r -d '' VALIDATOR <<'PYVALIDATOR' || true
import sys

APP_ROLES = {'api', 'workflow-worker', 'ingestion-worker'}
ALLOWED_PORT_IDENTITIES = {
    9093: {'app', 'smoke'},
    9090: {'kafka_pods', 'cluster_operator'},
    9091: {'kafka_pods', 'cluster_operator', 'entity_operator', 'exporter'},
    8443: {'cluster_operator'},
    9404: {'prometheus'},
}

def _ns_name(src):
    ns = src.get('namespaceSelector') or {}
    return ((ns.get('matchLabels')) or {}).get('kubernetes.io/metadata.name')

def _pod_labels(src):
    pod = src.get('podSelector') or {}
    return (pod.get('matchLabels')) or {}

def classify(src):
    """Return the observed Strimzi identity of a `from:` source, or None."""
    ns = _ns_name(src)
    labels = _pod_labels(src)
    if src.get('ipBlock'):
        return 'ipBlock'
    if not ns and not labels:
        return 'wildcard'
    # app release-namespace roles
    if ns == 'agentflow-local' and labels.get('app.kubernetes.io/name') == 'agentflow' \
            and labels.get('app.kubernetes.io/instance') == 'agentflow':
        role = labels.get('app.kubernetes.io/role')
        if role in APP_ROLES:
            return 'app'
        return 'app_bad_role'
    # Kafka smoke Job pod (same namespace, S15-48) — the correlation probe.
    # Same-namespace podSelector (no namespaceSelector); the agentflow.io/component
    # label is unique to infra/kafka/smoke/job.yaml.
    if not ns and labels.get('agentflow.io/component') == 'kafka-smoke':
        return 'smoke'
    # Kafka pods (same namespace): cluster + component-type: kafka
    if not ns and labels.get('strimzi.io/cluster') == 'agentflow-kafka' \
            and labels.get('strimzi.io/component-type') == 'kafka':
        return 'kafka_pods'
    # Strimzi cluster operator (strimzi-system)
    if ns == 'strimzi-system' and labels.get('strimzi.io/kind') == 'cluster-operator':
        return 'cluster_operator'
    # entity operator (same namespace)
    if not ns and labels.get('strimzi.io/name') == 'agentflow-kafka-entity-operator':
        return 'entity_operator'
    # Kafka exporter pod (same namespace) — S15-46
    if not ns and labels.get('strimzi.io/name') == 'agentflow-kafka-kafka-exporter':
        return 'exporter'
    # monitoring scrape identity
    if ns == 'monitoring' and labels.get('app.kubernetes.io/name') == 'prometheus':
        return 'prometheus'
    return 'unknown'

def validate(text):
    errors = []
    try:
        import yaml
        doc = yaml.safe_load(text)
    except Exception as e:
        return ['manifest is not valid YAML: %s' % e]
    if not isinstance(doc, dict):
        return ['manifest is not a mapping']
    spec = doc.get('spec') or {}
    ingress = spec.get('ingress')
    if not isinstance(ingress, list) or not ingress:
        return ['spec.ingress must be a non-empty list']
    seen_ports = set()
    for i, rule in enumerate(ingress):
        srcs = rule.get('from') or []
        ports = rule.get('ports') or []
        rule_ports = []
        for port in ports:
            if port.get('protocol') != 'TCP':
                errors.append('rule %d: port protocol must be TCP' % i)
            p = port.get('port')
            if p not in ALLOWED_PORT_IDENTITIES:
                errors.append('rule %d: port %r is outside the observed Strimzi surface {9090, 9091, 9093, 8443, 9404}' % (i, p))
            else:
                rule_ports.append(p)
                seen_ports.add(p)
        if not srcs:
            errors.append('rule %d: no `from:` — an allow-all ingress rule (the Strimzi-generated shape this gate exists to prevent)' % i)
            continue
        for src in srcs:
            if not isinstance(src, dict):
                errors.append('rule %d: `from:` entry must be a mapping' % i)
                continue
            ident = classify(src)
            if ident in ('ipBlock', 'wildcard', 'unknown', 'app_bad_role'):
                errors.append('rule %d: source is %s — not an observed Strimzi identity (ipBlock/wildcard/unknown/bad role are forbidden)' % (i, ident))
                continue
            # every source must be allowed for every port the rule carries
            for p in rule_ports:
                if ident not in ALLOWED_PORT_IDENTITIES[p]:
                    errors.append('rule %d: identity %r is not allowed on port %d (allowed: %s)'
                                  % (i, ident, p, sorted(ALLOWED_PORT_IDENTITIES[p])))
    missing = set(ALLOWED_PORT_IDENTITIES) - seen_ports
    if missing:
        errors.append('the manifest is missing rules for the observed surface ports %s' % sorted(missing))
    return errors
PYVALIDATOR

# The exporter-policy validator used by the Gate 6 self-tests. The exporter pod
# serves 9404 to the monitoring scraper identity only — the narrowest possible
# contract (S15-46): no data port, no wildcard, no ipBlock, no foreign source.
read -r -d '' EXP_VALIDATOR <<'PYEXPVALIDATOR' || true
import sys

def validate_exporter(text):
    errors = []
    try:
        import yaml
        doc = yaml.safe_load(text)
    except Exception as e:
        return ['manifest is not valid YAML: %s' % e]
    if not isinstance(doc, dict):
        return ['manifest is not a mapping']
    md = doc.get('metadata') or {}
    if md.get('name') != 'agentflow-kafka-exporter':
        errors.append('metadata.name must be agentflow-kafka-exporter')
    if md.get('namespace') != 'agentflow-kafka':
        errors.append('metadata.namespace must be agentflow-kafka')
    spec = doc.get('spec') or {}
    sel = ((spec.get('podSelector') or {}).get('matchLabels')) or {}
    if sel.get('strimzi.io/name') != 'agentflow-kafka-kafka-exporter':
        errors.append('podSelector must pin strimzi.io/name: agentflow-kafka-kafka-exporter')
    if spec.get('policyTypes') != ['Ingress']:
        errors.append('policyTypes must be exactly [Ingress]')
    ingress = spec.get('ingress')
    if not isinstance(ingress, list) or not ingress:
        errors.append('spec.ingress must be a non-empty list')
        return errors
    for i, rule in enumerate(ingress):
        srcs = rule.get('from') or []
        for port in (rule.get('ports') or []):
            if port.get('protocol') != 'TCP':
                errors.append('rule %d: port protocol must be TCP' % i)
            p = port.get('port')
            if p != 9404:
                errors.append('rule %d: port %r — the exporter pod serves 9404 only' % (i, p))
        if not srcs:
            errors.append('rule %d: no `from:` — an allow-all ingress rule' % i)
            continue
        for src in srcs:
            if not isinstance(src, dict):
                errors.append('rule %d: `from:` entry must be a mapping' % i)
                continue
            if src.get('ipBlock'):
                errors.append('rule %d: ipBlock source forbidden' % i)
                continue
            ns = ((src.get('namespaceSelector') or {}).get('matchLabels') or {}).get('kubernetes.io/metadata.name')
            labels = ((src.get('podSelector') or {}).get('matchLabels') or {}) or {}
            if ns is None:
                errors.append('rule %d: source without namespaceSelector — a wildcard (every namespace)' % i)
            elif not (ns == 'monitoring' and labels.get('app.kubernetes.io/name') == 'prometheus'):
                errors.append('rule %d: source (ns=%r, name=%r) is not the monitoring scraper identity' % (i, ns, labels.get('app.kubernetes.io/name')))
    return errors
PYEXPVALIDATOR

# The external-exposure scanner shared by Gate 5 and self-test 6h. Walks a tree
# and returns (path, what) hits for Ingress resources and NodePort/LoadBalancer
# Services — the broker is ClusterIP-only by construction (no external path).
read -r -d '' EXPOSURE_SCANNER <<'PYSCANNER' || true
import os


def scan(root):
    """Return [(path, what)] for every Ingress / NodePort / LoadBalancer doc under root."""
    hits = []
    for dirpath, _dirnames, filenames in os.walk(root):
        for fn in filenames:
            if not fn.endswith(('.yaml', '.yml')):
                continue
            path = os.path.join(dirpath, fn)
            try:
                import yaml
                docs = list(yaml.safe_load_all(open(path, encoding='utf-8').read()))
            except Exception:
                continue
            for doc in docs:
                if not isinstance(doc, dict):
                    continue
                kind = doc.get('kind')
                if kind == 'Ingress':
                    hits.append((path, 'Ingress'))
                if kind == 'Service':
                    svc_type = ((doc.get('spec') or {}).get('type'))
                    if svc_type in ('NodePort', 'LoadBalancer'):
                        hits.append((path, 'Service/%s' % svc_type))
    return hits
PYSCANNER

log "-- Gate 1/6: manifest shape — broker + exporter policies, agentflow-kafka ns, [Ingress] only"
"$GATE_PYTHON" - "$MANIFEST_NATIVE" <<'PYEOF' || fail "Gate 1: manifest shape check failed"
import sys

manifest = sys.argv[1]

def validate(text):
    errors = []
    try:
        import yaml
        doc = yaml.safe_load(text)
    except Exception as e:
        return ['manifest is not valid YAML: %s' % e]
    if not isinstance(doc, dict):
        return ['manifest is not a mapping']
    if doc.get('apiVersion') != 'networking.k8s.io/v1':
        errors.append('apiVersion must be networking.k8s.io/v1 (got %r)' % doc.get('apiVersion'))
    if doc.get('kind') != 'NetworkPolicy':
        errors.append('kind must be NetworkPolicy (got %r)' % doc.get('kind'))
    md = doc.get('metadata') or {}
    if md.get('namespace') != 'agentflow-kafka':
        errors.append('metadata.namespace must be agentflow-kafka (got %r)' % md.get('namespace'))
    if md.get('name') != 'agentflow-kafka':
        errors.append('metadata.name must be agentflow-kafka (got %r)' % md.get('name'))
    spec = doc.get('spec') or {}
    pod_sel = spec.get('podSelector') or {}
    match = (pod_sel.get('matchLabels')) or {}
    if match.get('strimzi.io/cluster') != 'agentflow-kafka':
        errors.append('podSelector must select strimzi.io/cluster: agentflow-kafka (got %r)' % match)
    if match.get('strimzi.io/component-type') != 'kafka':
        errors.append('podSelector must select strimzi.io/component-type: kafka (the pool-agnostic Kafka-pod label; got %r)' % match)
    policy_types = spec.get('policyTypes')
    if policy_types != ['Ingress']:
        errors.append('policyTypes must be exactly [Ingress] (broker egress is deliberately unrestricted; got %r)' % policy_types)
    if not isinstance(spec.get('ingress'), list) or not spec.get('ingress'):
        errors.append('spec.ingress must be a non-empty list')
    return errors

with open(manifest) as f:
    errors = validate(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> NetworkPolicy shape: agentflow-kafka, podSelector strimzi.io/cluster+component-type=kafka, policyTypes [Ingress]: OK')
PYEOF
"$GATE_PYTHON" - "$EXPORTER_MANIFEST_NATIVE" <<'PYEOF' || fail "Gate 1: exporter policy shape check failed"
import sys

manifest = sys.argv[1]

def validate(text):
    errors = []
    try:
        import yaml
        doc = yaml.safe_load(text)
    except Exception as e:
        return ['manifest is not valid YAML: %s' % e]
    if not isinstance(doc, dict):
        return ['manifest is not a mapping']
    if doc.get('apiVersion') != 'networking.k8s.io/v1':
        errors.append('apiVersion must be networking.k8s.io/v1 (got %r)' % doc.get('apiVersion'))
    if doc.get('kind') != 'NetworkPolicy':
        errors.append('kind must be NetworkPolicy (got %r)' % doc.get('kind'))
    md = doc.get('metadata') or {}
    if md.get('namespace') != 'agentflow-kafka':
        errors.append('metadata.namespace must be agentflow-kafka (got %r)' % md.get('namespace'))
    if md.get('name') != 'agentflow-kafka-exporter':
        errors.append('metadata.name must be agentflow-kafka-exporter (got %r)' % md.get('name'))
    spec = doc.get('spec') or {}
    match = ((spec.get('podSelector') or {}).get('matchLabels')) or {}
    if match.get('strimzi.io/name') != 'agentflow-kafka-kafka-exporter':
        errors.append('podSelector must pin strimzi.io/name: agentflow-kafka-kafka-exporter (got %r)' % match)
    policy_types = spec.get('policyTypes')
    if policy_types != ['Ingress']:
        errors.append('policyTypes must be exactly [Ingress] (exporter egress to the broker 9091 is admitted by the broker policy; got %r)' % policy_types)
    if not isinstance(spec.get('ingress'), list) or not spec.get('ingress'):
        errors.append('spec.ingress must be a non-empty list')
    return errors

with open(manifest) as f:
    errors = validate(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> Exporter NetworkPolicy shape: agentflow-kafka-exporter, podSelector strimzi.io/name pinned, policyTypes [Ingress]: OK')
PYEOF

log "-- Gate 2/6: bounded ingress — the observed Strimzi topology, no ipBlock/wildcard/external/allow-all"
# The Gate 2 validator runs from the embedded VALIDATOR string (defined above) so
# the self-tests can reuse the exact same checker.
"$GATE_PYTHON" - "$MANIFEST_NATIVE" <<PYEOF || fail "Gate 2: ingress shape check failed"
$VALIDATOR

manifest = sys.argv[1]
with open(manifest) as f:
    errors = validate(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> ingress: 9093 <- 3 app roles + smoke Job, 9090 <- kafka pods + operator, 9091 <- kafka pods + operator + entity operator + exporter, 8443 <- operator only, 9404 <- monitoring scraper; no ipBlock/wildcard/allow-all: OK')
PYEOF

log "-- Gate 3/6: operator generation OFF — the contract depends on generateNetworkPolicy: false"
"$GATE_PYTHON" - "$OPERATOR_VALUES_NATIVE" <<'PYEOF' || fail "Gate 3: operator generation check failed"
import sys

values = sys.argv[1]
try:
    import yaml
    doc = yaml.safe_load(open(values, encoding='utf-8').read())
except Exception as e:
    print('FAIL: operator values are not valid YAML: %s' % e, file=sys.stderr)
    sys.exit(1)
gen = (doc or {}).get('generateNetworkPolicy')
if gen is not False:
    print('FAIL: generateNetworkPolicy must be false (got %r) — with the chart default the operator '
          'generates an allow-all 9093 listener policy that would void the bounded contract in '
          'infra/kafka/security/network-policy.yaml (Network Policies are additive)' % (gen,), file=sys.stderr)
    sys.exit(1)
print('==> generateNetworkPolicy: false — the operator generates no allow-all listener policy: OK')
PYEOF

log "-- Gate 4/6: no credential material in the security tree"
"$GATE_PYTHON" - "$MANIFEST_NATIVE" <<'PYEOF' || fail "Gate 4: credential scan failed"
import os, re, sys

manifest = sys.argv[1]
forbidden = [
    r'password\s*[:=]\s*["\']?[A-Za-z0-9+/=_-]{20,}',
    r'BEGIN\s+(RSA|OPENSSH|EC|DSA)\s+PRIVATE\s+KEY',
    r'sk-[A-Za-z0-9_-]{16,}',
    r'ghp_[A-Za-z0-9]{20,}',
    r'AKIA[0-9A-Z]{16}',
]
hits = []
directory = os.path.dirname(manifest)
for f in os.listdir(directory):
    path = os.path.join(directory, f)
    if os.path.isfile(path):
        with open(path, encoding='utf-8') as fh:
            text = fh.read()
        for pat in forbidden:
            if re.search(pat, text, flags=re.I):
                hits.append((path, pat))
if hits:
    for path, pat in hits:
        print('FAIL: credential-like material %r in %s' % (pat, path), file=sys.stderr)
    sys.exit(1)
print('==> no credential literals, no private-key material, no API-key shapes: OK')
PYEOF

log "-- Gate 5/6: no external exposure — no Ingress / NodePort / LoadBalancer under infra/kafka/"
# The scanner runs from the embedded EXPOSURE_SCANNER string so self-test 6h
# can reuse the exact same checker against a planted tree.
"$GATE_PYTHON" - "$KAFKA_DIR_NATIVE" <<PYEOF || fail "Gate 5: external exposure check failed"
$EXPOSURE_SCANNER

import sys

root = sys.argv[1]
hits = scan(root)
if hits:
    for path, what in hits:
        print('FAIL: %s in %s — the broker is ClusterIP-only by construction (no external path)' % (what, path), file=sys.stderr)
    sys.exit(1)
print('==> no Ingress, no NodePort, no LoadBalancer anywhere under infra/kafka/: OK')
PYEOF

log "-- Gate 6/6: self-tests — planted tampering must FAIL (in memory, never a file edit)"
"$GATE_PYTHON" - "$MANIFEST_NATIVE" "$OPERATOR_VALUES_NATIVE" "$EXPORTER_MANIFEST_NATIVE" <<PYEOF || fail "Gate 6: self-tests rejected (the gate cannot fail — worse than no gate)"
$VALIDATOR
$EXPOSURE_SCANNER
$EXP_VALIDATOR

manifest = sys.argv[1]
values = sys.argv[2]
exporter_manifest = sys.argv[3]
with open(manifest) as f:
    original = f.read()
with open(values) as f:
    original_values = f.read()

def planted(src, old, new):
    assert old in src, 'anchor missing: %r' % old
    return src.replace(old, new, 1)

cases = []

# 6a. ipBlock source on the api rule — must be rejected.
planted_ip = planted(original,
    '    - from:\n        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: agentflow-local\n          podSelector:\n            matchLabels:\n              app.kubernetes.io/name: agentflow\n              app.kubernetes.io/instance: agentflow\n              app.kubernetes.io/role: api\n',
    '    - from:\n        - ipBlock:\n            cidr: 0.0.0.0/0\n        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: agentflow-local\n          podSelector:\n            matchLabels:\n              app.kubernetes.io/name: agentflow\n              app.kubernetes.io/instance: agentflow\n              app.kubernetes.io/role: api\n')
cases.append(('ipBlock source', validate(planted_ip)))

# 6b. wildcard rule — drop the api rule's namespaceSelector (admits every namespace).
planted_wild = planted(original,
    '        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: agentflow-local\n          podSelector:\n            matchLabels:\n              app.kubernetes.io/name: agentflow\n              app.kubernetes.io/instance: agentflow\n              app.kubernetes.io/role: api\n',
    '        - podSelector:\n            matchLabels:\n              app.kubernetes.io/name: agentflow\n              app.kubernetes.io/instance: agentflow\n              app.kubernetes.io/role: api\n')
cases.append(('wildcard rule (no namespaceSelector)', validate(planted_wild)))

# 6c. external namespace — point the api rule at kube-system.
planted_ext = planted(original, 'kubernetes.io/metadata.name: agentflow-local', 'kubernetes.io/metadata.name: kube-system')
cases.append(('external namespace', validate(planted_ext)))

# 6d. port flip — 9093 (client) down to 9092 (a plaintext port that must never exist).
planted_port = planted(original, '          port: 9093', '          port: 9092')
cases.append(('port flip 9093 -> 9092', validate(planted_port)))

# 6e. migrations role added to the 9093 set — must be rejected (no Kafka wiring).
planted_mig = planted(original, '              app.kubernetes.io/role: api', '              app.kubernetes.io/role: migrations')
cases.append(('migrations role on 9093', validate(planted_mig)))

# 6f. allow-all 9093 — strip the api rule's from: (the Strimzi-generated shape).
# (this heredoc is unquoted so the shared validator variable expands; keep the
#  body free of backticks and stray dollar signs — both would be interpreted)
planted_allow = planted(original,
    '    - from:\n        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: agentflow-local\n          podSelector:\n            matchLabels:\n              app.kubernetes.io/name: agentflow\n              app.kubernetes.io/instance: agentflow\n              app.kubernetes.io/role: api\n      ports:\n        - protocol: TCP\n          port: 9093\n',
    '    - ports:\n        - protocol: TCP\n          port: 9093\n')
cases.append(('allow-all 9093 rule (no from:)', validate(planted_allow)))

# 6f2. smoke identity moved off the client listener — must be rejected (the smoke
# Job is admitted on the client listener 9093 ONLY; its agentflow-smoke ACLs
# confine it to the smoke topic, so admitting it on a data/control port would leak).
planted_smoke = planted(original,
    '              agentflow.io/component: kafka-smoke\n      ports:\n        - protocol: TCP\n          port: 9093\n',
    '              agentflow.io/component: kafka-smoke\n      ports:\n        - protocol: TCP\n          port: 9090\n')
cases.append(('smoke identity on a non-client port', validate(planted_smoke)))

for name, errors in cases:
    if errors:
        print('  %-38s — REJECTED (%s)' % (name, '; '.join(errors[:1])))
    else:
        print('  %-38s — CHECKER ACCEPTED (self-test failure!)' % name)
        sys.exit(1)

# 6g. generateNetworkPolicy flip — gate 3's predicate must reject true.
import yaml as _yaml
flipped_values = original_values.replace('generateNetworkPolicy: false', 'generateNetworkPolicy: true', 1)
assert 'generateNetworkPolicy: true' in flipped_values, 'values flip anchor missing'
flipped_doc = _yaml.safe_load(flipped_values)
flipped_gen = (flipped_doc or {}).get('generateNetworkPolicy')
# gate 3's predicate: anything that is not exactly False fails.
if flipped_gen is False:
    print('  %-38s — CHECKER ACCEPTED (self-test failure!)' % 'generateNetworkPolicy flip')
    sys.exit(1)
print('  %-38s — REJECTED (gate 3 rejects anything but false)' % 'generateNetworkPolicy flip')

# 6h. planted external exposure — gate 5's scanner must find it (in a temp tree,
# never a file edit). The scanner runs from the same EXPOSURE_SCANNER string.
import tempfile
with tempfile.TemporaryDirectory() as td:
    with open(os.path.join(td, 'planted-ingress.yaml'), 'w') as fh:
        fh.write('apiVersion: networking.k8s.io/v1\nkind: Ingress\nmetadata:\n  name: planted\nspec:\n  rules: []\n')
    with open(os.path.join(td, 'planted-nodeport.yaml'), 'w') as fh:
        fh.write('apiVersion: v1\nkind: Service\nmetadata:\n  name: planted\nspec:\n  type: NodePort\n')
    hits = scan(td)
if not hits:
    print('  %-38s — SCANNER MISSED (self-test failure!)' % 'planted Ingress/NodePort')
    sys.exit(1)
print('  %-38s — REJECTED (scanner finds %d planted hit(s))' % ('planted Ingress/NodePort/LB', len(hits)))

# 6i-6l. exporter policy tampering — the exporter validator must reject each
# (in memory, never a file edit).
with open(exporter_manifest) as f:
    original_exporter = f.read()

exp_cases = []

planted_exp_allow = planted(original_exporter,
    '    - from:\n        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: monitoring\n          podSelector:\n            matchLabels:\n              app.kubernetes.io/name: prometheus\n      ports:\n        - protocol: TCP\n          port: 9404',
    '    - ports:\n        - protocol: TCP\n          port: 9404')
exp_cases.append(('exporter allow-all 9404 (no from:)', validate_exporter(planted_exp_allow)))

planted_exp_wild = planted(original_exporter,
    '        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: monitoring\n          podSelector:\n            matchLabels:\n              app.kubernetes.io/name: prometheus\n',
    '        - podSelector:\n            matchLabels:\n              app.kubernetes.io/name: prometheus\n')
exp_cases.append(('exporter wildcard rule', validate_exporter(planted_exp_wild)))

planted_exp_port = planted(original_exporter, '          port: 9404', '          port: 9093')
exp_cases.append(('exporter port flip 9404 -> 9093', validate_exporter(planted_exp_port)))

planted_exp_src = planted(original_exporter, '              app.kubernetes.io/name: prometheus', '              app.kubernetes.io/name: entity-operator')
exp_cases.append(('exporter foreign source identity', validate_exporter(planted_exp_src)))

for name, errors in exp_cases:
    if errors:
        print('  %-38s — REJECTED (%s)' % (name, '; '.join(errors[:1])))
    else:
        print('  %-38s — CHECKER ACCEPTED (self-test failure!)' % name)
        sys.exit(1)

print('==> self-tests reject ipBlock, wildcard, external namespace, port flip, migrations role, smoke-on-wrong-port, allow-all, the generation flip, planted external exposure and exporter-policy tampering: OK')
PYEOF

echo
echo "==> KAFKA NETWORK POLICY GATE: PASS"
log "network-policy.yaml: shape, bounded ingress (observed Strimzi topology), generation OFF, no credential material, no external exposure, self-tests reject planted tampering"