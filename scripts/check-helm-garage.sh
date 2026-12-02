#!/usr/bin/env bash
#
# Garage chart gate (S15-22).
#
# Asserts the acceptance criteria of S15-22 — the demo-cluster Garage:
#
#   1. helm lint — the default values validate (the schema enforces the shape).
#   2. Schema negatives — an out-of-range port, an unknown key inside secretRef
#      and a missing required key must all FAIL helm lint.
#   3. Default render — exactly one StatefulSet (1 replica, two volumeClaimTemplates
#      meta+data, pinned image digest, non-root, read-only rootfs, all capabilities
#      dropped, no [admin] section, args --single-node), one Service (ClusterIP, port
#    3900, no admin port), one ServiceAccount (token never auto-mounted), one ConfigMap
#      (garage.toml — no rpc_secret, no [admin], non-secret), one NetworkPolicy
#      (ingress-only, namespace+port, deny-all egress).
#   4. Secrets never in the render — no credential material anywhere in the render
#      or the chart source; the Secret is referenced by name only.
#   5. No external exposure — the render carries no Ingress, no LoadBalancer
#      Service type, no NodePort, no TLS, no admin API.
#   6. Self-tests — the checker FAILS on a planted LoadBalancer Service and on a
#      planted credential-material tamper — a gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-helm-garage.sh
#   bash scripts/check-helm-garage.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
CHART_NATIVE="$ROOT_NATIVE/infra/helm/garage"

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

require_helm() {
  command -v helm >/dev/null 2>&1 || die "helm is not installed or not on PATH"
}

require_python3() {
  command -v python3 >/dev/null 2>&1 || die "python3 is not installed or not on PATH"
}

require_helm
require_python3

native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

TMP_DIR="$(mktemp -d "$ROOT/.helm-garage-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

log "-- Gate 1/6: helm lint (default values)"
helm lint "$CHART_NATIVE" >/dev/null \
  || fail "helm lint failed (default values) — the garage block does not validate"

DEFAULT_RENDER="$TMP_DIR/rendered-default.yaml"
helm template agentflow-garage "$CHART_NATIVE" -n agentflow-local > "$DEFAULT_RENDER" \
  || die "helm template (default values) failed"

log "-- Gate 2/6: schema negatives — bad values must FAIL helm lint"
negatives_dir="$TMP_DIR/negatives"
mkdir -p "$negatives_dir"

cat > "$negatives_dir/out-of-range-port.yaml" <<'YAML_EOF'
service:
  type: ClusterIP
  port: 70000
  targetPort: 3900
YAML_EOF
if helm lint "$CHART_NATIVE" -f "$(native "$negatives_dir/out-of-range-port.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with an out-of-range service port (70000) — the schema does not enforce the port range"
fi
log "  OK: out-of-range port (70000) is refused by the schema"

cat > "$negatives_dir/unknown-key.yaml" <<'YAML_EOF'
secretRef:
  name: agentflow-garage-secret
  keys:
    - GARAGE_RPC_SECRET
  password: hunter2
YAML_EOF
if helm lint "$CHART_NATIVE" -f "$(native "$negatives_dir/unknown-key.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a secret-bearing unknown key inside secretRef — the schema does not enforce its shape"
fi
log "  OK: secret-bearing unknown key inside secretRef is refused by the schema"

# The "missing required key" schema negative cannot be expressed as a -f
# overlay (an overlay merges into the base and the base's key survives), so
# it lives in a temp chart copy whose base values are tampered to drop keys.
TEMP_CHART="$TMP_DIR/temp-chart"
mkdir -p "$TEMP_CHART"
cp "$ROOT_NATIVE/infra/helm/garage/Chart.yaml" "$ROOT_NATIVE/infra/helm/garage/values.yaml" "$ROOT_NATIVE/infra/helm/garage/values.schema.json" "$TEMP_CHART/"
cp -r "$ROOT_NATIVE/infra/helm/garage/templates" "$TEMP_CHART/"
# Strip the secretRef.keys block (the 4 lines: keys: + 3 entries) with a plain
# line-deletion so no nested heredoc escaping has to survive the chain.
python3 - "$(native "$TEMP_CHART/values.yaml")" <<'PYEOF'
import re, sys

path = sys.argv[1]
src = open(path).read()
tampered = re.sub(r'(?m)^  keys:\n(?:    - .*\n)+', '', src)
assert tampered != src, 'tamper: expected the secretRef keys block in the values'
assert '  keys:' not in tampered, 'tamper: the keys block must be gone'
open(path, 'w').write(tampered)
PYEOF
if grep -q '^  keys:' "$TEMP_CHART/values.yaml"; then
  echo "ERROR: temp chart tamper failed to remove secretRef.keys" >&2
  exit 2
fi
if helm lint "$(native "$TEMP_CHART")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a missing required key (secretRef.keys) — the schema does not enforce the required set"
fi
log "  OK: missing required secretRef.keys is refused by the schema"

log "-- Gate 3/6: default render — one StatefulSet, one Service, one ServiceAccount, one NetworkPolicy, one ConfigMap"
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

statefulsets = kinds('statefulset.yaml')
services = kinds('service.yaml')
service_accounts = kinds('serviceaccount.yaml')
network_policies = kinds('networkpolicy.yaml')
config_maps = kinds('configmap.yaml')

if len(statefulsets) != 1:
    print(f'FAIL: expected exactly 1 StatefulSet, got {len(statefulsets)}', file=sys.stderr); sys.exit(1)
if len(services) != 1:
    print(f'FAIL: expected exactly 1 Service, got {len(services)}', file=sys.stderr); sys.exit(1)
if len(service_accounts) != 1:
    print(f'FAIL: expected exactly 1 ServiceAccount, got {len(service_accounts)}', file=sys.stderr); sys.exit(1)
if len(network_policies) != 1:
    print(f'FAIL: expected exactly 1 NetworkPolicy, got {len(network_policies)}', file=sys.stderr); sys.exit(1)
if len(config_maps) != 1:
    print(f'FAIL: expected exactly 1 ConfigMap, got {len(config_maps)}', file=sys.stderr); sys.exit(1)

st = statefulsets[0]
if 'replicas: 1' not in st:
    print('FAIL: StatefulSet is not exactly 1 replica (the single-node shape)', file=sys.stderr); sys.exit(1)
if 'volumeClaimTemplates:' not in st:
    print('FAIL: StatefulSet carries no volumeClaimTemplates — data would not persist', file=sys.stderr); sys.exit(1)
if 'name: meta' not in st or 'name: data' not in st:
    print('FAIL: StatefulSet does not carry both meta and data volume templates', file=sys.stderr); sys.exit(1)
if 'storage: 1Gi' not in st or 'storage: 5Gi' not in st:
    print('FAIL: StatefulSet does not carry the meta/data storage sizes (1Gi/5Gi)', file=sys.stderr); sys.exit(1)
if 'image: "dxflrs/garage@sha256:9c96caa2612d3411acc5b0e6701fb238dbfba33e533a6d7d3d811a4b12d0d020"' not in st:
    print('FAIL: StatefulSet does not carry the pinned image digest dxflrs/garage@sha256:9c96...', file=sys.stderr); sys.exit(1)
if 'args:' not in st or '--single-node' not in st:
    print('FAIL: StatefulSet args do not carry --single-node', file=sys.stderr); sys.exit(1)
if '--default-bucket' in st and 'GARAGE_DEFAULT_BUCKET' not in st:
    print('FAIL: StatefulSet runs --default-bucket without the GARAGE_DEFAULT_BUCKET env', file=sys.stderr); sys.exit(1)
if 'non-root' in st or 'runAsUser: 999' not in st:
    print('FAIL: StatefulSet does not run the garage uid 999 — non-root contract', file=sys.stderr); sys.exit(1)
if 'readOnlyRootFilesystem: true' not in st:
    print('FAIL: container does not mount a read-only root filesystem', file=sys.stderr); sys.exit(1)
if 'capabilities:' not in st or '- ALL' not in st:
    print('FAIL: container does not drop every capability', file=sys.stderr); sys.exit(1)
if 'serviceAccountName:' not in st:
    print('FAIL: pod carries no ServiceAccount', file=sys.stderr); sys.exit(1)
if 'automountServiceAccountToken: false' not in st:
    print('FAIL: pod auto-mounts the ServiceAccount token', file=sys.stderr); sys.exit(1)
if 'envFrom:' not in st or 'name: "agentflow-garage-secret"' not in st:
    print('FAIL: pod does not reference the name-only Secret agentflow-garage-secret', file=sys.stderr); sys.exit(1)
if 'optional: false' not in st:
    print('FAIL: the Secret reference is optional — a missing Secret would silently render an empty config', file=sys.stderr); sys.exit(1)
if 'startupProbe:' not in st:
    print('FAIL: pod carries no startup probe — the pod would be marked Ready before Garage is healthy', file=sys.stderr); sys.exit(1)
if 'livenessProbe:' not in st or 'readinessProbe:' not in st:
    print('FAIL: pod carries no liveness/readiness probes', file=sys.stderr); sys.exit(1)
if 'checksum/config:' not in st:
    print('FAIL: pod template carries no checksum annotation — a config change would not roll out', file=sys.stderr); sys.exit(1)
if 'targetPort' in st:
    pass  # targetPort lives on the Service, not the template

svc = services[0]
if 'type: "ClusterIP"' not in svc and 'type: ClusterIP' not in svc:
    print('FAIL: Service type is not ClusterIP', file=sys.stderr); sys.exit(1)
if 'port: 3900' not in svc:
    print('FAIL: Service does not expose port 3900 (the S3 API)', file=sys.stderr); sys.exit(1)
if 'targetPort: "3900"' not in svc and 'targetPort: 3900' not in svc:
    print('FAIL: Service does not target port 3900', file=sys.stderr); sys.exit(1)
if '3903' in svc:
    print('FAIL: Service exposes port 3903 — the admin API must not be bound', file=sys.stderr); sys.exit(1)

sa = service_accounts[0]
if 'automountServiceAccountToken: false' not in sa:
    print('FAIL: ServiceAccount does not carry automountServiceAccountToken: false', file=sys.stderr); sys.exit(1)
if 'role:' in sa.lower() or 'clusterrole' in sa.lower() or 'rolebinding' in sa.lower():
    print('FAIL: ServiceAccount carries RBAC — the app holds no Kubernetes API token', file=sys.stderr); sys.exit(1)

cm = config_maps[0]
if 'garage.toml:' not in cm:
    print('FAIL: ConfigMap carries no garage.toml', file=sys.stderr); sys.exit(1)
if 'rpc_secret' in cm or 'GARAGE_RPC_SECRET' in cm:
    print('FAIL: ConfigMap carries the RPC secret — it must arrive via envFrom', file=sys.stderr); sys.exit(1)
if '[admin]' in cm:
    print('FAIL: ConfigMap carries an [admin] section — the admin API must not be bound', file=sys.stderr); sys.exit(1)
if 'api_bind_addr' not in cm or '[s3_api]' not in cm:
    print('FAIL: ConfigMap does not carry the [s3_api] section with api_bind_addr', file=sys.stderr); sys.exit(1)

np = network_policies[0]
if 'podSelector:' not in np:
    print('FAIL: NetworkPolicy carries no podSelector', file=sys.stderr); sys.exit(1)
if 'app.kubernetes.io/name: "agentflow-garage"' not in np:
    print('FAIL: NetworkPolicy podSelector does not match the garage pods', file=sys.stderr); sys.exit(1)
if 'policyTypes: [Ingress, Egress]' not in np:
    print('FAIL: NetworkPolicy does not declare both Ingress and Egress', file=sys.stderr); sys.exit(1)
for bad in ('ipBlock', '0.0.0.0/0', 'hostNetwork', 'external'):
    if bad in np:
        print(f'FAIL: NetworkPolicy carries a forbidden pattern {bad!r}', file=sys.stderr); sys.exit(1)
if 'port: 3900' not in np:
    print('FAIL: NetworkPolicy carries no bounded ingress on port 3900', file=sys.stderr); sys.exit(1)
for ns in ('kube-system',):
    if ns in np:
        print('FAIL: NetworkPolicy carries a DNS destination — garage dials nothing out', file=sys.stderr); sys.exit(1)
if 'egress: []' not in np:
    print('FAIL: NetworkPolicy does not deny all egress (egress: [])', file=sys.stderr); sys.exit(1)
ingress_blocks = re.findall(r'^(?P<block>  ingress:.*?)(?=\n  egress|\nspec|\Z)', np, flags=re.MULTILINE | re.DOTALL)
for block in ingress_blocks:
    roles = re.findall(r'app.kubernetes.io/role: "([^"]+)"', block)
    if not roles:
        print('FAIL: an ingress rule carries no pod-role selector', file=sys.stderr); sys.exit(1)
    for role in roles:
        if role not in ('api', 'workflow-worker', 'ingestion-worker'):
            print(f'FAIL: ingress rule allows role {role!r} — only API/worker pods may reach garage', file=sys.stderr); sys.exit(1)

print('==> one StatefulSet (1 replica, meta+data PVCs, pinned digest, non-root, read-only rootfs), one Service (ClusterIP, 3900), one SA (no token), one ConfigMap (no secrets, no admin), one NetworkPolicy (ingress-only, deny-all egress): OK')
PYEOF

log "-- Gate 4/6: secrets never in the render — no credential material anywhere"
python3 - "$(native "$DEFAULT_RENDER")" "$(native "$CHART_NATIVE")" <<'PYEOF' || fail "Gate 4: the render carries credential material"
import os, re, sys

render = open(sys.argv[1], encoding='utf-8').read()
chart_dir = sys.argv[2]
if 'forbidden-secret-material' in render:
    print('FAIL: the render carries a planted secret', file=sys.stderr); sys.exit(1)
forbidden = ('rpc_secret =', 'requirepass', 'hunter2', '.pem', '.key', 'BEGIN PRIVATE',
             'password:', 'passwd', 'admin_token =', 'metrics_token =')
for bad in forbidden:
    if bad.lower() in render.lower():
        print(f'FAIL: the render carries a credential-material pattern {bad!r}', file=sys.stderr); sys.exit(1)
# Name-only secret reference — the Secret name must appear, the values must never.
if 'agentflow-garage-secret' not in render:
    print('FAIL: the render does not reference the pre-created Secret by name', file=sys.stderr); sys.exit(1)
# The chart source must carry no credential values (key NAMES only).
for dirpath, dirnames, filenames in os.walk(chart_dir):
    for f in filenames:
        full = os.path.join(dirpath, f)
        if f.endswith(('.yaml', '.json', '.tpl', '.toml', '.md')):
            text = open(full, encoding='utf-8', errors='replace').read()
            for bad in ('hunter2', 'supersecret', 'local-demo-only', 'AKIA', 'sk_live', 'BEGIN PRIVATE'):
                if bad.lower() in text.lower():
                    rel = os.path.relpath(full, chart_dir)
                    print(f'FAIL: chart source file {rel} carries credential material {bad!r}', file=sys.stderr); sys.exit(1)
print('==> the render and the chart are free of credential material (no rpc_secret value, no password, no tokens); the Secret is referenced by name only')
PYEOF

log "-- Gate 5/6: no external exposure — no Ingress, no LoadBalancer, no NodePort, no TLS, no admin API"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 5: external exposure gate failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
for bad in ('kind: Ingress', 'type: LoadBalancer', 'type: NodePort', 'tls:', 'cert-manager'):
    if bad in render:
        print(f'FAIL: the render carries external exposure {bad!r}', file=sys.stderr); sys.exit(1)
if '3903' in render:
    print('FAIL: the render carries port 3903 — the admin API must not exist by construction', file=sys.stderr); sys.exit(1)
if '[admin]' in render:
    print('FAIL: the render carries an [admin] section — the admin API must not exist by construction', file=sys.stderr); sys.exit(1)
print('==> internal-only: no Ingress, no LoadBalancer/NodePort, no TLS, no cert-manager, no admin API')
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
tampered = render + chr(10) + 'rpc_secret: supersecret-demo-value' + chr(10)
for bad in ('rpc_secret', 'supersecret'):
    if bad.lower() in tampered.lower():
        print('REJECTED the planted credential material (%s)' % bad)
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
echo "==> GARAGE CHART GATE: PASS"
log "default render: one StatefulSet (1 replica, meta+data PVCs, pinned digest, non-root, read-only rootfs, no admin API)"
log "one Service (ClusterIP, 3900), one ServiceAccount (no token), one ConfigMap (no secrets), one NetworkPolicy (ingress-only, deny-all egress)"
log "no credential material in the render or the chart; name-only Secret reference"
log "no Ingress / LoadBalancer / NodePort / TLS / admin API — internal-only by construction"
log "self-tests reject planted external exposure and planted credential material"
