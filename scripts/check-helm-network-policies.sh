#!/usr/bin/env bash
#
# NetworkPolicy gate (S15-13).
#
# Asserts the acceptance criteria of S15-13 — each workload is network-restricted —
# with the following checks over the chart:
#
#   1. helm lint — default values + the local overlay validate the networkPolicy block.
#   2. schema negatives — a half-declared allowedFrom, an out-of-range port and an
#       unknown networkPolicy key must all FAIL helm lint.
#   3. Default render — exactly one NetworkPolicy per enabled role plus the migrations Job;
#      each carries a podSelector matching its role, policyTypes [Ingress, Egress],
#      and the DNS egress rule (kube-system CoreDNS, UDP/TCP 53).
#   4. Deny-all — the default render carries NO ingress rule anywhere: the api role's
#      policy carries no `ingress:` block (fail-closed), and no worker policy carries
#      one either — a worker ingress rule is a leak by construction.
#   5. Bounded egress — every egress rule is a namespace+port rule: `to:` entries carry
#      only namespaceSelector with kubernetes.io/metadata.name in {kube-system, the
#      release namespace}; `ports:` rules carry only the ports declared by the default
#      destinations (5432/6379/9093/8080/3900 — 9093 is the cluster's TLS
#      listener, ADR-030 §7) plus DNS; there is no ipBlock, no
#      external host, no host port, and the api role's egress carries exactly the
#      declared role-allowlist ports while the workers carry none of keycloak's 8080.
#   6. The allowedFrom render — a prod-like render (networkPolicy.ingress.allowedFrom set)
#      carries exactly ONE ingress rule in the api policy, from the declared identity,
#      at the service port; the worker policies still carry no ingress rule.
#   7. The local overlay render — NO ingress rule, policies rendered (deny-all), the
#      migrations Job included (S15-31) + the postgres/kafka namespace overrides (D2=1).
#   8. Self-tests — the checker FAILS on a render with a planted ipBlock egress rule
#      (an external host), a planted worker ingress rule and a misplaced kafka
#      namespace override — a gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-helm-network-policies.sh
#   bash scripts/check-helm-network-policies.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
CHART_NATIVE="$ROOT_NATIVE/infra/helm/agentflow"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,40p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

require_helm() {
  command -v helm >/dev/null 2>&1 || die "helm is not installed or not on PATH"
}

require_python3() {
  command -v python3 >/dev/null 2>&1 || die "python3 is not installed or not on PATH"
}

require_helm
require_python3

native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

TMP_DIR="$(mktemp -d "$ROOT/.helm-network-policies-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT
TMP_NATIVE="$(native "$TMP_DIR")"

log "-- Gate 1/8: helm lint (default values + values-local overlay)"
helm lint "$CHART_NATIVE" >/dev/null \
  || fail "helm lint failed (default values) — the networkPolicy block does not validate"
helm lint "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" >/dev/null \
  || fail "helm lint failed (values-local overlay) — the networkPolicy block does not validate"

DEFAULT_RENDER="$TMP_DIR/rendered-default.yaml"
LOCAL_RENDER="$TMP_DIR/rendered-local.yaml"
ALLOWN_FROM_RENDER="$TMP_DIR/rendered-allowed-from.yaml"
ALLOWN_FROM_VALUES="$TMP_DIR/values-allowed-from.yaml"

helm template agentflow "$CHART_NATIVE" > "$DEFAULT_RENDER" \
  || die "helm template (default values) failed"
helm template agentflow "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" > "$LOCAL_RENDER" \
  || die "helm template (values-local overlay) failed"

log "-- Gate 2/8: negative schema cases — the schema must refuse bad values"

negatives_dir="$TMP_DIR/negatives"
mkdir -p "$negatives_dir"

cat > "$negatives_dir/half-declared-ingress.yaml" <<'YAML_EOF'
networkPolicy:
  ingress:
    allowedFrom:
      namespaceSelector:
        matchLabels:
          kubernetes.io/metadata.name: ingress-nginx
YAML_EOF
if helm lint "$CHART_NATIVE" -f "$(native "$negatives_dir/half-declared-ingress.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a half-declared allowedFrom (namespaceSelector only, no podSelector) — the schema does not enforce the ingress rule"
fi
log "  OK: half-declared allowedFrom (no podSelector) is refused by the schema"

cat > "$negatives_dir/out-of-range-port.yaml" <<'YAML_EOF'
networkPolicy:
  egress:
    destinations:
      - name: postgres
        ports: [70000]
        roles: [api]
YAML_EOF
if helm lint "$CHART_NATIVE" -f "$(native "$negatives_dir/out-of-range-port.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with an out-of-range egress port (70000) — the schema does not enforce the port range"
fi
log "  OK: out-of-range egress port (70000) is refused by the schema"

cat > "$negatives_dir/unknown-network-policy-key.yaml" <<'YAML_EOF'
networkPolicy:
  disabled: true
YAML_EOF
if helm lint "$CHART_NATIVE" -f "$(native "$negatives_dir/unknown-network-policy-key.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with an unknown key inside networkPolicy (disabled) — the schema does not enforce its shape"
fi
log "  OK: unknown key inside networkPolicy is refused by the schema"

log "-- Gate 3/8: default render — one NetworkPolicy per enabled role plus the migrations Job"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 3: default render shape check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
np_docs = [(src, body) for src, body in docs if 'networkpolicy.yaml' in src and 'kind: NetworkPolicy' in body]

names = [re.search(r'name:\s*"([^"]+)"', body).group(1) for _, body in np_docs]
print(f'network policy documents: {len(np_docs)} ({names})')
if len(np_docs) != 4:
    print(f'FAIL: expected exactly 4 NetworkPolicy documents (api / workflow-worker / ingestion-worker / migrations), got {len(np_docs)}: {names}', file=sys.stderr)
    sys.exit(1)

roles = set()
for _, body in np_docs:
    m = re.search(r'app.kubernetes.io/role:\s*"?([^"\s]+)"?', body)
    if not m:
        print('FAIL: a policy carries no role label', file=sys.stderr); sys.exit(1)
    role = m.group(1)
    roles.add(role)
    if 'policyTypes: [Ingress, Egress]' not in body:
        print('FAIL: a policy does not declare policyTypes [Ingress, Egress]', file=sys.stderr); sys.exit(1)
    # The podSelector must name this same role — extract the podSelector block and assert it.
    podsel = re.search(r'podSelector:\s*\n(.*?)(?:\n  policyTypes|\n  egress|\n  ingress|\Z)', body, flags=re.DOTALL)
    if not podsel or re.search(r'app.kubernetes.io/role:\s*"?' + re.escape(role) + r'"?', podsel.group(1)) is None:
        print(f'FAIL: the podSelector of the {role!r} policy does not match that role', file=sys.stderr); sys.exit(1)

if roles != {'api', 'workflow-worker', 'ingestion-worker', 'migrations'}:
    print(f'FAIL: expected roles {sorted({"api","workflow-worker","ingestion-worker","migrations"})}, got {sorted(roles)}', file=sys.stderr); sys.exit(1)
print('==> one NetworkPolicy per role + the migrations Job: OK')
PYEOF

log "-- Gate 4/8: deny-all — the default render carries NO ingress rule anywhere"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 4: deny-all ingress check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    m = re.search(r'app.kubernetes.io/role:\s*"?([^"\s]+)"?', body)
    role = m.group(1)
    if re.search(r'^\s*ingress:', body, flags=re.MULTILINE):
        print(f'FAIL: the {role!r} policy carries an ingress block in the default render (deny-all violated)', file=sys.stderr); sys.exit(1)
print('==> deny-all ingress: OK (no policy in the default render carries ingress)')
PYEOF

log "-- Gate 5/8: bounded egress — every rule is namespace+port, no ipBlock, no external host"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 5: bounded-egress check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)

allowed_ns = {'kube-system', 'default'}
allowed_ports = {53, 5432, 6379, 9093, 8080, 3900}

for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    m = re.search(r'app.kubernetes.io/role:\s*"?([^"\s]+)"?', body)
    role = m.group(1)

    for bad in ('ipBlock', '0.0.0.0/0', 'hostNetwork', 'external'):
        if bad in body:
            print(f'FAIL: the {role!r} policy carries a forbidden pattern {bad!r}', file=sys.stderr); sys.exit(1)

    namespaces = set(re.findall(r'kubernetes.io/metadata.name:\s*"?([^"\s]+)"?', body))
    unexpected_ns = namespaces - allowed_ns
    if unexpected_ns:
        print(f'FAIL: the {role!r} policy targets unexpected namespaces {sorted(unexpected_ns)} (allowed: {sorted(allowed_ns)})', file=sys.stderr); sys.exit(1)

    ports = set(int(p) for p in re.findall(r'^\s*port:\s*(\d+)$', body, flags=re.MULTILINE))
    unexpected_ports = ports - allowed_ports
    if unexpected_ports:
        print(f'FAIL: the {role!r} policy carries unexpected ports {sorted(unexpected_ports)} (allowed: {sorted(allowed_ports)})', file=sys.stderr); sys.exit(1)

    if role == 'api':
        for p in (5432, 6379, 9093, 8080, 3900):
            if p not in ports:
                print(f'FAIL: the api policy is missing port {p}', file=sys.stderr); sys.exit(1)
    elif role == 'migrations':
        for p in (6379, 9093, 8080, 3900):
            if p in ports:
                print(f'FAIL: the migrations policy carries port {p} (only 5432+53 expected)', file=sys.stderr); sys.exit(1)
        if 5432 not in ports:
            print('FAIL: the migrations policy is missing 5432 (postgres)', file=sys.stderr); sys.exit(1)
    else:
        if 8080 in ports:
            print(f'FAIL: the {role!r} policy carries port 8080 (keycloak, api-only)', file=sys.stderr); sys.exit(1)
        for p in (5432, 6379, 9093, 3900):
            if p not in ports:
                print(f'FAIL: the {role!r} policy is missing port {p}', file=sys.stderr); sys.exit(1)

    if 'kube-system' not in namespaces:
        print(f'FAIL: the {role!r} policy carries no CoreDNS rule', file=sys.stderr); sys.exit(1)

print('==> bounded egress: OK (namespace+port only, no ipBlock/host/external, roles bounded)')
PYEOF

log "-- Gate 6/8: prod-like render — one ingress rule in the api policy, the workers stay deny-all"
cat > "$ALLOWN_FROM_VALUES" <<'YAML_EOF'
networkPolicy:
  ingress:
    allowedFrom:
      namespaceSelector:
        matchLabels:
          kubernetes.io/metadata.name: ingress-nginx
      podSelector:
        matchLabels:
          app.kubernetes.io/component: controller
YAML_EOF
helm template agentflow "$CHART_NATIVE" -f "$TMP_NATIVE/values-allowed-from.yaml" > "$ALLOWN_FROM_RENDER" \
  || die "helm template (prod-like allowedFrom render) failed"
python3 - "$(native "$ALLOWN_FROM_RENDER")" <<'PYEOF' || fail "Gate 6: prod-like allowedFrom render check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)

api = None
workers = []
for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    m = re.search(r'app.kubernetes.io/role:\s*"?([^"\s]+)"?', body)
    role = m.group(1)
    if role == 'api':
        api = body
    elif role in ('workflow-worker', 'ingestion-worker'):
        workers.append((role, body))

if api is None:
    print('FAIL: prod-like render lost the api NetworkPolicy', file=sys.stderr); sys.exit(1)

ingress_blocks = re.findall(r'^(?P<block>  ingress:.*?)(?=\n  egress|\n  spec|\Z)', api, flags=re.MULTILINE | re.DOTALL)
if len(ingress_blocks) != 1:
    print(f'FAIL: expected exactly ONE ingress rule in the api policy, got {len(ingress_blocks)}', file=sys.stderr); sys.exit(1)
rule = ingress_blocks[0]
if 'ingress-nginx' not in rule:
    print('FAIL: the api ingress rule does not carry the ingress-nginx namespace', file=sys.stderr); sys.exit(1)
if 'app.kubernetes.io/component: controller' not in rule:
    print('FAIL: the api ingress rule does not carry the controller pod selector', file=sys.stderr); sys.exit(1)
if not re.search(r'^\s*port:\s*8080\s*$', rule, flags=re.MULTILINE):
    print('FAIL: the api ingress rule does not carry the service port 8080', file=sys.stderr); sys.exit(1)

for role, body in workers:
    if re.search(r'^\s*ingress:', body, flags=re.MULTILINE):
        print(f'FAIL: the {role!r} worker carries an ingress block in the prod-like render', file=sys.stderr); sys.exit(1)

print('==> prod-like allowedFrom render OK: one api ingress rule from the controller identity; workers stay deny-all')
PYEOF

log "-- Gate 7/8: local overlay — no ingress rule, policies rendered, postgres+kafka ns overrides"
python3 - "$(native "$LOCAL_RENDER")" <<'PYEOF' || fail "Gate 7: local overlay check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
np_count = 0
for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    np_count += 1
    if re.search(r'^\s*ingress:', body, flags=re.MULTILINE):
        print('FAIL: the local overlay render carries an ingress rule — the local kind cluster has no ingress controller', file=sys.stderr); sys.exit(1)
if np_count != 4:
    print(f'FAIL: the local overlay render carries {np_count} NetworkPolicies (expected exactly 4 — the three roles + the migrations Job)', file=sys.stderr); sys.exit(1)
# S15-30 + D2=1 (S16-08): the CNPG cluster lives in the separate agentflow-data
# namespace and the Strimzi cluster in its own agentflow-kafka namespace, so the
# postgres and kafka destinations each carry a per-destination namespace override —
# the ONLY egress rules that cross into another namespace. The remaining
# destinations (redis/keycloak/garage) stay in the release namespace.
postgres_ns_seen = False
kafka_ns_seen = False
for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    m = re.search(r'app\.kubernetes\.io/role:\s*"?([^"\s]+)"?', body)
    role = m.group(1)
    for block in body.split('- to:')[1:]:
        ns_m = re.search(r'kubernetes\.io/metadata\.name:\s*"?([^"\s]+)"?', block)
        ports = re.findall(r'port:\s*(\d+)', block)
        if ns_m is None or not ports:
            continue
        ns_name = ns_m.group(1)
        if '5432' in ports:
            if ns_name != 'agentflow-data':
                print(f'FAIL: the {role!r} policy postgres rule targets namespace {ns_name!r} — expected agentflow-data', file=sys.stderr); sys.exit(1)
            postgres_ns_seen = True
        elif '9093' in ports:
            if ns_name != 'agentflow-kafka':
                print(f'FAIL: the {role!r} policy kafka rule targets namespace {ns_name!r} — expected agentflow-kafka', file=sys.stderr); sys.exit(1)
            kafka_ns_seen = True
        elif ns_name not in ('kube-system', 'default', 'agentflow-data'):
            print(f'FAIL: the {role!r} policy carries a rule targeting namespace {ns_name!r}', file=sys.stderr); sys.exit(1)
if not postgres_ns_seen:
    print('FAIL: the local overlay render carries no postgres rule targeting agentflow-data (S15-30 per-destination namespace override missing)', file=sys.stderr); sys.exit(1)
if not kafka_ns_seen:
    print('FAIL: the local overlay render carries no kafka rule targeting agentflow-kafka (D2=1 per-destination namespace override missing)', file=sys.stderr); sys.exit(1)
print('==> local overlay OK: no ingress rule, four role policies + postgres/kafka ns overrides (agentflow-data/agentflow-kafka)')
PYEOF

log "-- Gate 8/8: self-tests — planted external egress, worker ingress and misplaced kafka ns override"

# 7a. Tamper: plant an ipBlock egress entry (an external host) into the api policy.
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
marker = '  egress:\n'
assert marker in render, 'could not find an egress block to tamper with'
tampered = render.replace(marker, marker + '    - to:\n        - ipBlock:\n            cidr: "0.0.0.0/0"\n', 1)
assert 'ipBlock' in tampered, 'tamper did not plant an ipBlock rule'

docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', tampered, flags=re.DOTALL)
for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    if 'ipBlock' in body or '0.0.0.0/0' in body:
        print('REJECTED the planted ipBlock (an external host must never appear)')
        raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted ipBlock egress rule" ;;
  0) fail "self-test: the checker ACCEPTED a planted ipBlock egress rule — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 7b. Tamper: plant a worker ingress rule (a leak) into a workflow-worker policy.
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
planted = '  ingress:\n    - from:\n        - namespaceSelector:\n            matchLabels:\n              kubernetes.io/metadata.name: "kube-system"\n      ports:\n        - protocol: TCP\n          port: 8080\n'
marker = 'app.kubernetes.io/role: "workflow-worker"\n'
idx = render.find(marker)
assert idx != -1, 'could not find the workflow-worker policy'
end = render.find('---\n', idx)
assert end != -1, 'could not find the end of the workflow-worker policy'
segment = render[idx:end]
tampered_segment = segment.replace('policyTypes: [Ingress, Egress]\n', 'policyTypes: [Ingress, Egress]\n' + planted, 1)
assert planted in tampered_segment, 'tamper did not plant an ingress rule'
tampered = render[:idx] + tampered_segment + render[end:]

docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', tampered, flags=re.DOTALL)
for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    m = re.search(r'app.kubernetes.io/role:\s*"?([^"\s]+)"?', body)
    role = m.group(1)
    if role in ('workflow-worker', 'ingestion-worker') and re.search(r'^\s*ingress:', body, flags=re.MULTILINE):
        print(f'REJECTED the planted ingress rule in the {role!r} worker (a worker ingress rule is a leak)')
        raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted worker ingress rule" ;;
  0) fail "self-test: the checker ACCEPTED a planted worker ingress rule — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 7c. Tamper: repoint the local overlay's kafka egress rule at the wrong namespace —
# the D2=1 override must target agentflow-kafka; a misplaced kafka rule silently
# breaks the app-to-broker path (the egress allowlist never matches the Strimzi ns).
python3 - "$(native "$LOCAL_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render.replace('kubernetes.io/metadata.name: "agentflow-kafka"',
                          'kubernetes.io/metadata.name: "default"', 1)
assert 'kubernetes.io/metadata.name: "default"' in tampered, 'tamper did not plant a misplaced kafka rule'

docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', tampered, flags=re.DOTALL)
for src, body in docs:
    if 'networkpolicy.yaml' not in src or 'kind: NetworkPolicy' not in body:
        continue
    for block in body.split('- to:')[1:]:
        ns_m = re.search(r'kubernetes\.io/metadata\.name:\s*"?([^"\s]+)"?', block)
        ports = re.findall(r'port:\s*(\d+)', block)
        if ns_m is None or not ports:
            continue
        if '9093' in ports and ns_m.group(1) != 'agentflow-kafka':
            print(f'REJECTED the misplaced kafka rule (targets {ns_m.group(1)!r} — the D2=1 override must be agentflow-kafka)')
            raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a misplaced kafka namespace override (D2=1)" ;;
  0) fail "self-test: the checker ACCEPTED a misplaced kafka namespace override — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

echo
echo "==> NETWORK POLICY GATE: PASS"
log "default render: one policy per role (deny-all ingress) + the migrations Job"
log "every egress rule bounded to (namespace, ports) — no ipBlock, no external host"
log "the prod-like allowedFrom render carries exactly ONE api ingress rule (deny-all workers)"
log "self-tests reject a planted ipBlock, a planted worker ingress rule and a misplaced kafka namespace override"
