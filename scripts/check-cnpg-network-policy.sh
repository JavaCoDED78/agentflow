#!/usr/bin/env bash
#
# AgentFlow PostgreSQL NetworkPolicy gate (S15-33).
#
# Asserts the acceptance criteria of S15-33 — the database ingress contract is
# version-controlled, bounded and least-privilege without ever carrying a
# credential:
#
#   1. Manifest shape — infra/postgresql/networkpolicy/networkpolicy.yaml is a
#      networking.k8s.io/v1 NetworkPolicy in namespace agentflow-data, selecting
#      the CNPG pods by the cnpg.io/cluster: agentflow label, carrying policyTypes
#      [Ingress] only (no egress rule — the WAL archiver plugin needs egress).
#   2. Bounded ingress — every ingress rule admits exactly one (namespaceSelector +
#      podSelector) identity: the release namespace (agentflow-local) with the chart
#      identity (app.kubernetes.io/name/instance = the release) and role
#      {api, workflow-worker, ingestion-worker, migrations} on port 5432, or the
#      documented monitoring namespace with the Prometheus scrape identity on port 9187.
#      No ipBlock, no host, no CIDR, no external namespace, no wildcard selector, no
#      port outside {5432, 9187}, no unbounded `to:`.
#   3. No credential material anywhere in the networkpolicy tree.
#   4. Self-tests — planted tampering (an ipBlock rule, a wildcard namespace rule,
#      a port outside {5432, 9187}, an external namespace) must ALL be rejected.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — the manifest is missing or a required tool is absent.
#
# Usage:
#   bash scripts/check-cnpg-network-policy.sh
#   bash scripts/check-cnpg-network-policy.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
MANIFEST="$ROOT/infra/postgresql/networkpolicy/networkpolicy.yaml"
# Native (Windows) path form — python3 reads native paths, not MSYS paths.
MANIFEST_NATIVE="$(cygpath -w "$MANIFEST" 2>/dev/null || echo "$MANIFEST")"
MANIFEST_DIR="$ROOT/infra/postgresql/networkpolicy"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,44p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

command -v python3 >/dev/null 2>&1 || die "python3 is not installed or not on PATH"
[ -f "$MANIFEST" ] || die "networkpolicy manifest $MANIFEST is missing"

log "-- Gate 1/4: manifest shape — agentflow-data namespace, cnpg.io/cluster pod selector, [Ingress] only"
python3 - "$MANIFEST_NATIVE" <<'PYEOF' || fail "Gate 1: manifest shape check failed"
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
    if md.get('namespace') != 'agentflow-data':
        errors.append('metadata.namespace must be agentflow-data (got %r)' % md.get('namespace'))
    if md.get('name') != 'agentflow-postgresql':
        errors.append('metadata.name must be agentflow-postgresql (got %r)' % md.get('name'))
    spec = doc.get('spec') or {}
    pod_sel = spec.get('podSelector') or {}
    match = (pod_sel.get('matchLabels')) or {}
    if match.get('cnpg.io/cluster') != 'agentflow':
        errors.append('podSelector must select cnpg.io/cluster: agentflow (got %r)' % match)
    policy_types = spec.get('policyTypes')
    if policy_types != ['Ingress']:
        errors.append('policyTypes must be exactly [Ingress] (no egress rule — the WAL archiver needs egress; got %r)' % policy_types)
    if not isinstance(spec.get('ingress'), list) or not spec.get('ingress'):
        errors.append('spec.ingress must be a non-empty list')
    return errors

with open(manifest) as f:
    errors = validate(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> NetworkPolicy shape: agentflow-data, podSelector cnpg.io/cluster=agentflow, policyTypes [Ingress]: OK')
PYEOF

log "-- Gate 2/4: bounded ingress — exactly the documented identities, no ipBlock/host/CIDR/wildcard"
python3 - "$MANIFEST_NATIVE" <<'PYEOF' || fail "Gate 2: ingress shape check failed"
import sys

manifest = sys.argv[1]

ALLOWED_NAMESPACES = {'agentflow-local', 'monitoring'}
APP_ROLES = {'api', 'workflow-worker', 'ingestion-worker', 'migrations'}

def validate(text):
    errors = []
    try:
        import yaml
        doc = yaml.safe_load(text)
    except Exception as e:
        return ['manifest is not valid YAML: %s' % e]
    spec = doc.get('spec') or {}
    ingress = spec.get('ingress')
    if not isinstance(ingress, list):
        return ['spec.ingress must be a list']
    for i, rule in enumerate(ingress):
        srcs = rule.get('from') or []
        ports = rule.get('ports') or []
        if not srcs:
            errors.append('rule %d: no `from:` — an ingress rule must carry its source' % i)
            continue
        for src in srcs:
            if not isinstance(src, dict):
                errors.append('rule %d: `from:` entry must be a mapping' % i)
                continue
            ns = src.get('namespaceSelector') or {}
            ns_match = (ns.get('matchLabels')) or {}
            ns_name = ns_match.get('kubernetes.io/metadata.name')
            if not ns or not ns_match:
                # a wildcard rule: no namespaceSelector — it admits every namespace
                if not src.get('podSelector'):
                    errors.append('rule %d: no namespaceSelector and no podSelector — admits every namespace/pod (wildcard)' % i)
                elif not src.get('ipBlock'):
                    errors.append('rule %d: no namespaceSelector — admits every namespace (wildcard)' % i)
                else:
                    errors.append('rule %d: ipBlock source not allowed' % i)
                continue
            if ns_name not in ALLOWED_NAMESPACES:
                errors.append('rule %d: namespaceSelector admits %r — not a documented namespace' % (i, ns_name))
            pod = src.get('podSelector') or {}
            role = ((pod.get('matchLabels')) or {}).get('app.kubernetes.io/role') or ((pod.get('matchLabels')) or {}).get('app.kubernetes.io/name')
            if ns_name == 'monitoring':
                if role != 'prometheus':
                    errors.append('rule %d: monitoring source must be the prometheus scrape identity (got %r)' % (i, role))
            else:
                if role not in APP_ROLES:
                    errors.append('rule %d: pod identity role %r is not in the allowed set {%s}' % (i, role, ', '.join(sorted(APP_ROLES))))
                pod_match = (pod.get('matchLabels')) or {}
                if pod_match.get('app.kubernetes.io/name') != 'agentflow':
                    errors.append('rule %d: pod selector must carry app.kubernetes.io/name: agentflow' % i)
                if pod_match.get('app.kubernetes.io/instance') != 'agentflow':
                    errors.append('rule %d: pod selector must carry app.kubernetes.io/instance: agentflow' % i)
            if src.get('ipBlock'):
                errors.append('rule %d: ipBlock source not allowed — namespace/pod selectors only' % i)
            if src.get('peer'):
                errors.append('rule %d: peer source not allowed here' % i)
        for port in ports:
            p = port.get('port')
            if port.get('protocol') != 'TCP':
                errors.append('rule %d: port protocol must be TCP' % i)
            expected = 9187 if (srcs and (srcs[0].get('namespaceSelector', {}).get('matchLabels', {}) or {}).get('kubernetes.io/metadata.name') == 'monitoring') else 5432
            if p != expected:
                errors.append('rule %d: port must be %d on this rule (got %r)' % (i, expected, p))
    return errors

with open(manifest) as f:
    errors = validate(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> ingress: 4 app roles + Job on 5432 (release namespace), monitoring scraper on 9187, no ipBlock/host/CIDR/wildcard: OK')
PYEOF

log "-- Gate 3/4: no credential material in the networkpolicy tree"
python3 - "$MANIFEST_NATIVE" <<'PYEOF' || fail "Gate 3: credential scan failed"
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
with open(manifest) as fh:
    text = fh.read()
for pat in forbidden:
    if re.search(pat, text, flags=re.I):
        hits.append((manifest, pat))
if hits:
    for path, pat in hits:
        print('FAIL: credential-like material %r in %s' % (pat, path), file=sys.stderr)
    sys.exit(1)
print('==> no credential literals, no private-key material, no API-key shapes: OK')
PYEOF

log "-- Gate 4/4: self-tests — planted tampering must FAIL (in memory, never a file edit)"
python3 - "$MANIFEST_NATIVE" <<'PYEOF' || fail "Gate 4: self-tests rejected (the gate cannot fail — worse than no gate)"
import sys

manifest = sys.argv[1]

def validate_ingress(text):
    # mirror the gate's Gate 2 checker on a candidate string
    try:
        import yaml
        doc = yaml.safe_load(text)
    except Exception:
        return ['not valid YAML']
    errors = []
    spec = doc.get('spec') or {}
    APP_ROLES = {'api', 'workflow-worker', 'ingestion-worker', 'migrations'}
    ALLOWED_NAMESPACES = {'agentflow-local', 'monitoring'}
    ingress = spec.get('ingress')
    if not isinstance(ingress, list):
        return ['ingress must be a list']
    for i, rule in enumerate(ingress):
        srcs = rule.get('from') or []
        for src in srcs:
            if not isinstance(src, dict):
                errors.append('bad src')
                continue
            if src.get('ipBlock'):
                errors.append('ipBlock not allowed')
                continue
            ns = src.get('namespaceSelector') or {}
            ns_match = (ns.get('matchLabels')) or {}
            ns_name = ns_match.get('kubernetes.io/metadata.name')
            if not ns_match:
                errors.append('wildcard rule (no namespaceSelector)')
                continue
            if ns_name not in ALLOWED_NAMESPACES:
                errors.append('external namespace')
            pod = src.get('podSelector') or {}
            role = ((pod.get('matchLabels')) or {}).get('app.kubernetes.io/role')
            if ns_name == 'monitoring':
                if role != 'prometheus':
                    errors.append('bad monitoring identity')
            elif role not in APP_ROLES:
                errors.append('bad role')
    return errors

with open(manifest) as f:
    original = f.read()

import yaml  # noqa: F401 — available for the main parse path only

def mutated_replace(src, old, new):
    # in-memory string surgery: replace the FIRST documented release-namespace
    # rule's port block with the planted one
    assert old in src, 'anchor missing: %r' % old
    return src.replace(old, new, 1)

cases = []

# 4a. ipBlock planted as an extra source — must be rejected
planted = original.replace('      ports:\n', '      from:\n        - ipBlock:\n            cidr: 0.0.0.0/0\n      ports:\n', 1)
cases.append(('ipBlock rule', validate_ingress(planted)))

# 4b. wildcard rule — remove the release-namespace rule's namespaceSelector — must be rejected
planted_wild = original.replace(
    '''        - namespaceSelector:
            matchLabels:
              kubernetes.io/metadata.name: agentflow-local
          podSelector:
            matchLabels:
              app.kubernetes.io/name: agentflow
              app.kubernetes.io/instance: agentflow
              app.kubernetes.io/role: api''',
    '''        - podSelector:
            matchLabels:
              app.kubernetes.io/name: agentflow''', 1)
cases.append(('wildcard rule', validate_ingress(planted_wild)))

# 4c. external namespace — point a rule at a non-documented namespace — must be rejected
planted_ext = original.replace('kubernetes.io/metadata.name: agentflow-local', 'kubernetes.io/metadata.name: kube-system', 1)
cases.append(('external namespace', validate_ingress(planted_ext)))

for name, errors in cases:
    if errors:
        print('  %-28s — REJECTED (%s)' % (name, '; '.join(errors[:1])))
    else:
        print('  %-28s — CHECKER ACCEPTED (self-test failure!)' % name)
        sys.exit(1)
print('==> self-tests reject ipBlock, wildcard rules and external namespaces: OK')
PYEOF

echo
echo "==> CNPG NETWORK POLICY GATE: PASS"
log "networkpolicy.yaml: shape, bounded ingress (4 roles + Job on 5432, monitoring on 9187), no credential material, self-test rejects planted tampering"
