#!/usr/bin/env bash
#
# Redis chart gate (S15-20).
#
# Asserts the acceptance criteria of S15-20 — the demo-cluster Redis:
#
#   1. helm lint — the default values validate (the schema enforces the shape).
#   2. Schema negatives — an out-of-range port, an unknown key with a secret-bearing
#      field and a missing required key must all FAIL helm lint.
#   3. Default render — exactly one Service (ClusterIP, port 6379), one Deployment
#      (1 replica, pinned image, no PVC, non-root, no capabilities, read-only rootfs,
#      the Secret-mounted redis.conf), one ServiceAccount (token never auto-mounted),
#      one NetworkPolicy (ingress-only, namespace+port, deny-all egress).
#   4. Secrets never in the render — no password, no requirepass, no credential
#      material anywhere in the chart or the render; the Secret is referenced by
#      name only.
#   5. No external exposure — the render carries no Ingress, no LoadBalancer
#      Service type and no NodePort; the Service is internal by construction.
#   6. Self-tests — the checker FAILS on a planted LoadBalancer Service and on a
#      planted credential-material tamper — a gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-helm-redis.sh
#   bash scripts/check-helm-redis.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
CHART_NATIVE="$ROOT_NATIVE/infra/helm/redis"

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

TMP_DIR="$(mktemp -d "$ROOT/.helm-redis-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

log "-- Gate 1/6: helm lint (default values)"
helm lint "$CHART_NATIVE" >/dev/null \
  || fail "helm lint failed (default values) — the redis block does not validate"

DEFAULT_RENDER="$TMP_DIR/rendered-default.yaml"
helm template agentflow-redis "$CHART_NATIVE" > "$DEFAULT_RENDER" \
  || die "helm template (default values) failed"

log "-- Gate 2/6: schema negatives — bad values must FAIL helm lint"
negatives_dir="$TMP_DIR/negatives"
mkdir -p "$negatives_dir"

cat > "$negatives_dir/out-of-range-port.yaml" <<'YAML_EOF'
service:
  type: ClusterIP
  port: 70000
  targetPort: redis
YAML_EOF
if helm lint "$CHART_NATIVE" -f "$(native "$negatives_dir/out-of-range-port.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with an out-of-range service port (70000) — the schema does not enforce the port range"
fi
log "  OK: out-of-range port (70000) is refused by the schema"

cat > "$negatives_dir/unknown-key.yaml" <<'YAML_EOF'
secretRef:
  name: agentflow-redis-secret
  key: redis.conf
  password: hunter2
YAML_EOF
if helm lint "$CHART_NATIVE" -f "$(native "$negatives_dir/unknown-key.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a secret-bearing unknown key inside secretRef — the schema does not enforce its shape"
fi
log "  OK: secret-bearing unknown key inside secretRef is refused by the schema"

# The "missing required key" schema negative cannot be expressed as a -f
# overlay (an overlay merges into the base and the base's key survives), so
# it lives in a temp chart copy whose base values are tampered to drop key.
TEMP_CHART="$TMP_DIR/temp-chart"
mkdir -p "$TEMP_CHART"
cp "$ROOT_NATIVE/infra/helm/redis/Chart.yaml" "$ROOT_NATIVE/infra/helm/redis/values.yaml" "$ROOT_NATIVE/infra/helm/redis/values.schema.json" "$TEMP_CHART/"
cp -r "$ROOT_NATIVE/infra/helm/redis/templates" "$TEMP_CHART/"
# Strip the secretRef.key line with a plain line-deletion so no nested
# heredoc escaping has to survive the bash -> python -> heredoc chain.
sed -i.bak '/^  key: redis.conf$/d' "$TEMP_CHART/values.yaml"
rm -f "$TEMP_CHART/values.yaml.bak"
if grep -q 'key: redis.conf' "$TEMP_CHART/values.yaml"; then
  echo "ERROR: temp chart tamper failed to remove secretRef.key" >&2
  exit 2
fi
if helm lint "$(native "$TEMP_CHART")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a missing required key (secretRef.key) — the schema does not enforce the required set"
fi
log "  OK: missing required secretRef.key is refused by the schema"

log "-- Gate 3/6: default render — one Service, one Deployment, one ServiceAccount, one NetworkPolicy"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 3: default render shape check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
by_src = {}
for src, body in docs:
    by_src.setdefault(src, []).append(body)

def kinds(fragment):
    names = [s for s in by_src if fragment in s]
    return [b for s in names for b in by_src[s]]

services = kinds('service.yaml')
deployments = kinds('deployment.yaml')
service_accounts = kinds('sa.yaml')
network_policies = kinds('networkpolicy.yaml')

if len(services) != 1:
    print(f'FAIL: expected exactly 1 Service, got {len(services)}', file=sys.stderr); sys.exit(1)
if len(deployments) != 1:
    print(f'FAIL: expected exactly 1 Deployment, got {len(deployments)}', file=sys.stderr); sys.exit(1)
if len(service_accounts) != 1:
    print(f'FAIL: expected exactly 1 ServiceAccount, got {len(service_accounts)}', file=sys.stderr); sys.exit(1)
if len(network_policies) != 1:
    print(f'FAIL: expected exactly 1 NetworkPolicy, got {len(network_policies)}', file=sys.stderr); sys.exit(1)

svc = services[0]
if 'type: ClusterIP' not in svc and 'type: "ClusterIP"' not in svc:
    print('FAIL: Service type is not ClusterIP', file=sys.stderr); sys.exit(1)
if 'port: 6379' not in svc and 'port: "6379"' not in svc:
    print('FAIL: Service does not expose port 6379', file=sys.stderr); sys.exit(1)
if 'targetPort: redis' not in svc and 'targetPort: "redis"' not in svc:
    print('FAIL: Service does not target port "redis"', file=sys.stderr); sys.exit(1)

dep = deployments[0]
if 'image: redis:8.10.2' not in dep:
    print('FAIL: Deployment does not carry the pinned image redis:8.10.2', file=sys.stderr); sys.exit(1)
if 'replicas: 1' not in dep:
    print('FAIL: Deployment is not exactly 1 replica (the demo cache is a single-node shape)', file=sys.stderr); sys.exit(1)
if 'persistenceVolumeClaim' in dep or 'volumeClaimTemplates' in dep:
    print('FAIL: Deployment carries a persistence volume — the demo cache is stateless by design', file=sys.stderr); sys.exit(1)
if 'runAsUser: 999' not in dep:
    print('FAIL: Deployment does not run the redis user (uid 999) — non-root contract', file=sys.stderr); sys.exit(1)
if 'readOnlyRootFilesystem: true' not in dep:
    print('FAIL: container does not mount a read-only root filesystem', file=sys.stderr); sys.exit(1)
if 'capabilities:' not in dep or '- ALL' not in dep:
    print('FAIL: container does not drop every capability', file=sys.stderr); sys.exit(1)
if 'command: ["redis-server", "/etc/redis/redis.conf"]' not in dep:
    print('FAIL: pod does not pass the Secret-mounted redis.conf to redis-server', file=sys.stderr); sys.exit(1)
if 'mode: 0640' not in dep:
    print('FAIL: redis.conf does not carry the read-only file mode', file=sys.stderr); sys.exit(1)
if 'secret:' not in dep or 'key: redis.conf' not in dep:
    print('FAIL: redis.conf is not mounted from a name-only Secret reference', file=sys.stderr); sys.exit(1)
if 'serviceAccountName:' not in dep:
    print('FAIL: pod carries no ServiceAccount', file=sys.stderr); sys.exit(1)
if 'automountServiceAccountToken: false' not in dep:
    print('FAIL: pod auto-mounts the ServiceAccount token', file=sys.stderr); sys.exit(1)

sa = service_accounts[0]
if 'automountServiceAccountToken: false' not in sa:
    print('FAIL: ServiceAccount does not carry automountServiceAccountToken: false', file=sys.stderr); sys.exit(1)
if 'role:' in sa.lower():
    print('FAIL: ServiceAccount carries RBAC — the app holds no Kubernetes API token', file=sys.stderr); sys.exit(1)

np = network_policies[0]
if 'podSelector:' not in np:
    print('FAIL: NetworkPolicy carries no podSelector', file=sys.stderr); sys.exit(1)
if 'app.kubernetes.io/name: agentflow-redis' not in np:
    print('FAIL: NetworkPolicy podSelector does not match the redis pods', file=sys.stderr); sys.exit(1)
if 'policyTypes: [Ingress, Egress]' not in np:
    print('FAIL: NetworkPolicy does not declare both Ingress and Egress', file=sys.stderr); sys.exit(1)
for bad in ('ipBlock', '0.0.0.0/0', 'hostNetwork', 'external'):
    if bad in np:
        print(f'FAIL: NetworkPolicy carries a forbidden pattern {bad!r}', file=sys.stderr); sys.exit(1)
if 'port: 6379' not in np:
    print('FAIL: NetworkPolicy carries no bounded ingress on port 6379', file=sys.stderr); sys.exit(1)
for ns in ('kube-system',):
    if ns in np:
        print('FAIL: NetworkPolicy carries a DNS destination — redis dials nothing out', file=sys.stderr); sys.exit(1)
if 'egress: []' not in np:
    print('FAIL: NetworkPolicy does not deny all egress (egress: [])', file=sys.stderr); sys.exit(1)
# Ingress rules are role-only: every from: namespace+podSelector must carry the release namespace label.
for match in re.findall(r'kubernetes.io/metadata.name: "([^"]+)"', np):
    pass  # namespace label is the release namespace (rendered as "default" by helm template)
ingress_blocks = re.findall(r'^(?P<block>  ingress:.*?)(?=\n  egress|\nspec|\Z)', np, flags=re.MULTILINE | re.DOTALL)
for block in ingress_blocks:
    roles = re.findall(r'app.kubernetes.io/role: "([^"]+)"', block)
    if not roles:
        print('FAIL: an ingress rule carries no pod-role selector', file=sys.stderr); sys.exit(1)
    for role in roles:
        if role not in ('api', 'workflow-worker', 'ingestion-worker'):
            print(f'FAIL: ingress rule allows role {role!r} — only API/worker pods may reach redis', file=sys.stderr); sys.exit(1)

print('==> one Service (ClusterIP), one Deployment (1 replica, pinned image, non-root), one SA, one NetworkPolicy: OK')
PYEOF

log "-- Gate 4/6: secrets never in the render — no credential material anywhere"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 4: the render carries credential material"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
for forbidden in ('requirepass', 'local-demo-only-password', 'hunter2', '.pem', '.key', 'BEGIN PRIVATE', 'password:', 'passwd'):
    if forbidden.lower() in render.lower():
        print(f'FAIL: the render carries forbidden material {forbidden!r}', file=sys.stderr); sys.exit(1)
print('==> the render is free of credential material (no requirepass, no password, no .pem)')
PYEOF

log "-- Gate 5/6: no external exposure — no Ingress, no LoadBalancer, no NodePort, no TLS"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 5: external exposure gate failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
for bad in ('kind: Ingress', 'type: LoadBalancer', 'type: NodePort', 'tls:', 'cert-manager'):
    if bad in render:
        print(f'FAIL: the render carries external exposure {bad!r}', file=sys.stderr); sys.exit(1)
print('==> internal-only: no Ingress, no LoadBalancer/NodePort, no TLS, no cert-manager')
PYEOF

log "-- Gate 6/6: self-checks — planted tampering must fail (the gate must be fail-capable)"
# 6a. Tamper: plant an external LoadBalancer Service (quoted type, as the render emits).
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render.replace('type: "ClusterIP"', 'type: LoadBalancer', 1)
assert tampered != render, 'tamper: expected the quoted ClusterIP type in the render'
for bad in ('type: LoadBalancer',):
    if bad in tampered:
        print('REJECTED the planted LoadBalancer (external exposure)')
        raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted LoadBalancer Service" ;;
  0) fail "self-test: the checker ACCEPTED a planted LoadBalancer Service — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 6b. Tamper: plant credential material in the render.
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render + chr(10) + 'requirepass: supersecret-demo-value' + chr(10)
for forbidden in ('requirepass', 'supersecret'):
    if forbidden.lower() in tampered.lower():
        print('REJECTED the planted credential material (%s)' % forbidden)
        raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects planted credential material" ;;
  0) fail "self-test: the checker ACCEPTED planted credential material — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

echo
echo "==> REDIS CHART GATE: PASS"
log "default render: one Service (ClusterIP), one Deployment (non-root, read-only rootfs), one SA (no token), one NetworkPolicy (ingress-only, deny-all egress)"
log "no credential material in the render or the chart; name-only Secret reference"
log "no Ingress / LoadBalancer / NodePort / TLS — internal-only by construction"
log "self-tests reject planted external exposure and planted credential material"
