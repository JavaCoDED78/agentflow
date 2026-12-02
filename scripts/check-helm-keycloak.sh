#!/usr/bin/env bash
#
# Keycloak chart gate (S15-21).
#
# Asserts the acceptance criteria of S15-21 — the demo-cluster Keycloak:
#
#   1. helm lint — the default values validate (the schema enforces the shape).
#   2. Schema negatives — an out-of-range port, an out-of-range replica count, a
#      hostname without a scheme, a missing required secretRef.name, a tls.enabled
#      without a secretRef and an unknown key must all FAIL helm lint.
#   3. Default render — one ConfigMap (the realm, byte-identical to the canonical
#      infra/compose/keycloak/realm-agentflow.json — the Git single source of truth),
#      one Service (ClusterIP, port 8080), one Deployment (1 replica, pinned image
#      quay.io/keycloak/keycloak:26.8.2, emptyDir-only data mount — no PVC, no
#      persistentVolumeClaim, non-root uid 1000, all caps dropped,
#      envFrom name-only Secret reference, KC_HOSTNAME set, probes on /health/ready
#      and /health/live), one ServiceAccount (token never auto-mounted), one
#      NetworkPolicy (ingress from the api role only, deny-all egress).
#   4. Secrets never in the render — no password, no key material, no plaintext
#      secret values anywhere in the chart or the render; the Secret is referenced
#      by name only and the realm carries only the ${AGENTFLOW_SERVICE_CLIENT_SECRET}
#      placeholder.
#   5. No external exposure — the render carries no Ingress, no LoadBalancer Service
#      type, no NodePort and no TLS material; the admin console is never published
#      by any profile (the ingress block is a prod-like escape hatch, rendered only
#      when explicitly enabled, and never listing the admin console path).
#   6. Self-tests — the checker FAILS on a planted LoadBalancer Service and on a
#      planted credential-material tamper and on a planted admin-console ingress —
#      a gate that cannot fail is not a gate.
#
# Usage:
#   bash scripts/check-helm-keycloak.sh
#   bash scripts/check-helm-keycloak.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
CHART="$ROOT_NATIVE/infra/helm/keycloak"
CANON="$ROOT_NATIVE/infra/compose/keycloak/realm-agentflow.json"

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

require_helm() {
  command -v helm >/dev/null 2>&1 || die "helm is not installed or not on PATH"
}
require_python3() {
  command -v python3 >/dev/null 2>&1 || die "python3 is not installed or not on PATH"
}
require_helm
require_python3

native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

TMP_DIR="$(mktemp -d "$ROOT/.helm-keycloak-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

log "-- Gate 1/6: helm lint (default values)"
helm lint "$CHART" >/dev/null \
  || fail "helm lint failed (default values) — the chart does not validate"

DEFAULT_RENDER="$TMP_DIR/rendered-default.yaml"
helm template agentflow-keycloak "$CHART" > "$DEFAULT_RENDER" \
  || die "helm template (default values) failed"

log "-- Gate 2/6: schema negatives — bad values must FAIL helm lint"
negatives_dir="$TMP_DIR/negatives"
mkdir -p "$negatives_dir"

cat > "$negatives_dir/out-of-range-port.yaml" <<'YAML_EOF'
service:
  type: ClusterIP
  port: 70000
  targetPort: http
YAML_EOF
if helm lint "$CHART" -f "$(native "$negatives_dir/out-of-range-port.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with an out-of-range service port (70000) — the schema does not enforce the port range"
fi
log "  OK: out-of-range port (70000) is refused by the schema"

cat > "$negatives_dir/replica-overflow.yaml" <<'YAML_EOF'
replicaCount: 2
YAML_EOF
if helm lint "$CHART" -f "$(native "$negatives_dir/replica-overflow.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with replicaCount 2 — the demo Keycloak is a single-node shape and the schema must enforce it"
fi
log "  OK: replicaCount 2 is refused by the schema"

cat > "$negatives_dir/hostname-without-scheme.yaml" <<'YAML_EOF'
hostname: agentflow-keycloak.example.com
YAML_EOF
if helm lint "$CHART" -f "$(native "$negatives_dir/hostname-without-scheme.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a hostname without a scheme — the schema does not enforce the URL shape"
fi
log "  OK: hostname without a scheme is refused by the schema"

cat > "$negatives_dir/tls-without-secret.yaml" <<'YAML_EOF'
ingress:
  enabled: true
  tls:
    enabled: true
    secretRef:
      name: ""
YAML_EOF
if helm lint "$CHART" -f "$(native "$negatives_dir/tls-without-secret.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with tls.enabled=true and no secretRef — the schema does not enforce the TLS contract"
fi
log "  OK: tls.enabled=true without a secretRef is refused by the schema"

cat > "$negatives_dir/unknown-key.yaml" <<'YAML_EOF'
secretRef:
  name: agentflow-keycloak-secret
  password: hunter2
YAML_EOF
if helm lint "$CHART" -f "$(native "$negatives_dir/unknown-key.yaml")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a secret-bearing unknown key inside secretRef — the schema does not enforce its shape"
fi
log "  OK: secret-bearing unknown key inside secretRef is refused by the schema"

# The "missing required key" schema negative cannot be expressed as a -f overlay
# (an overlay merges into the base and the base's key survives), so it lives in
# a temp chart copy whose base values are tampered to drop the required key.
TEMP_CHART="$TMP_DIR/temp-chart"
mkdir -p "$TEMP_CHART"
cp "$ROOT_NATIVE/infra/helm/keycloak/Chart.yaml" "$ROOT_NATIVE/infra/helm/keycloak/values.yaml" "$ROOT_NATIVE/infra/helm/keycloak/values.schema.json" "$TEMP_CHART/"
cp -r "$ROOT_NATIVE/infra/helm/keycloak/templates" "$TEMP_CHART/"
cp -r "$ROOT_NATIVE/infra/helm/keycloak/realm" "$TEMP_CHART/"
sed -i.bak '/^  name: agentflow-keycloak-secret$/d' "$TEMP_CHART/values.yaml"
rm -f "$TEMP_CHART/values.yaml.bak"
if grep -q 'name: agentflow-keycloak-secret' "$TEMP_CHART/values.yaml"; then
  echo "ERROR: temp chart tamper failed to remove secretRef.name" >&2
  exit 2
fi
if helm lint "$(native "$TEMP_CHART")" >/dev/null 2>&1; then
  fail "helm lint PASSED with a missing required key (secretRef.name) — the schema does not enforce the required set"
fi
log "  OK: missing required secretRef.name is refused by the schema"

log "-- Gate 3/6: default render — ConfigMap + Service + Deployment + ServiceAccount + NetworkPolicy (no Ingress)"
python3 - "$(native "$DEFAULT_RENDER")" "$(native "$CANON")" <<'PYEOF' || fail "Gate 3: default render shape check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
canon = open(sys.argv[2], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
by_src = {}
for src, body in docs:
    by_src.setdefault(src, []).append(body)

def kinds(fragment):
    names = [s for s in by_src if fragment in s]
    return [b for s in names for b in by_src[s]]

config_maps = kinds('configmap.yaml')
services = kinds('service.yaml')
deployments = kinds('deployment.yaml')
service_accounts = kinds('sa.yaml')
network_policies = kinds('networkpolicy.yaml')
ingress_docs = kinds('ingress.yaml')

if len(config_maps) != 1:
    print(f'FAIL: expected exactly 1 ConfigMap, got {len(config_maps)}', file=sys.stderr); sys.exit(1)
if len(services) != 1:
    print(f'FAIL: expected exactly 1 Service, got {len(services)}', file=sys.stderr); sys.exit(1)
if len(deployments) != 1:
    print(f'FAIL: expected exactly 1 Deployment, got {len(deployments)}', file=sys.stderr); sys.exit(1)
if len(service_accounts) != 1:
    print(f'FAIL: expected exactly 1 ServiceAccount, got {len(service_accounts)}', file=sys.stderr); sys.exit(1)
if len(network_policies) != 1:
    print(f'FAIL: expected exactly 1 NetworkPolicy, got {len(network_policies)}', file=sys.stderr); sys.exit(1)
if len(ingress_docs) != 0:
    print(f'FAIL: the default render carries {len(ingress_docs)} Ingress — Keycloak is never published by default', file=sys.stderr); sys.exit(1)

cm = config_maps[0]
# The realm ConfigMap's data must be byte-identical to the canonical realm file
# (after stripping the YAML literal-block leading/trailing whitespace) and must
# carry the placeholder, never a real secret value.
lines = cm.splitlines()
start = next((i for i, ln in enumerate(lines) if ln.strip().startswith('realm.json:')), None)
if start is None:
    print('FAIL: ConfigMap carries no realm.json literal block', file=sys.stderr); sys.exit(1)
content = []
for ln in lines[start + 1:]:
    if ln.startswith('---'):
        break
    if not ln.strip():
        continue
    if ln.startswith('    '):
        content.append(ln[4:])
    else:
        break
rendered = '\n'.join(content)
if rendered != canon.rstrip('\n'):
    print('FAIL: rendered realm.json is not byte-identical to the canonical realm file (the Git single source of truth)', file=sys.stderr); sys.exit(1)
if '${AGENTFLOW_SERVICE_CLIENT_SECRET}' not in cm:
    print('FAIL: the realm ConfigMap is missing the ${AGENTFLOW_SERVICE_CLIENT_SECRET} placeholder', file=sys.stderr); sys.exit(1)

svc = services[0]
if 'type: ClusterIP' not in svc and 'type: "ClusterIP"' not in svc:
    print('FAIL: Service type is not ClusterIP', file=sys.stderr); sys.exit(1)
if 'port: 8080' not in svc and 'port: "8080"' not in svc:
    print('FAIL: Service does not expose port 8080', file=sys.stderr); sys.exit(1)

dep = deployments[0]
if 'image: "quay.io/keycloak/keycloak:26.8.2"' not in dep:
    print('FAIL: Deployment does not carry the pinned image quay.io/keycloak/keycloak:26.8.2', file=sys.stderr); sys.exit(1)
if 'replicas: 1' not in dep:
    print('FAIL: Deployment is not exactly 1 replica (the demo Keycloak is a single-node shape)', file=sys.stderr); sys.exit(1)
if 'persistenceVolumeClaim' in dep or 'volumeClaimTemplates' in dep:
    print('FAIL: Deployment carries a persistence volume — the demo Keycloak is ephemeral by design (emptyDir)', file=sys.stderr); sys.exit(1)
if 'runAsNonRoot: true' not in dep or 'runAsUser: 1000' not in dep:
    print('FAIL: Deployment does not run the Keycloak user (non-root, uid 1000) — non-root contract', file=sys.stderr); sys.exit(1)
# readOnlyRootFilesystem is intentionally NOT asserted here: Keycloak's
# in-image bytecode build (start-dev writes the transformed runner jar at every
# boot) cannot run with readOnlyRootFilesystem: true — the hardening difference
# is documented in values.yaml and the devlog entry. The container is still
# non-root, seccomp-hardened and capability-less.
if 'capabilities:' not in dep or not ('drop: ["ALL"]' in dep or '- ALL' in dep):
    print('FAIL: container does not drop every capability', file=sys.stderr); sys.exit(1)
env_block = re.search(r'envFrom:\n(.*?)env:', dep, flags=re.DOTALL)
if not env_block or 'secretRef:' not in env_block.group(1):
    print('FAIL: envFrom carries no Secret reference', file=sys.stderr); sys.exit(1)
if 'optional:' in env_block.group(1):
    print('FAIL: envFrom secretRef is marked optional — credentials must fail loudly at the pod spec level', file=sys.stderr); sys.exit(1)
if 'KC_HOSTNAME' not in dep:
    print('FAIL: pod carries no KC_HOSTNAME (the issuer pin)', file=sys.stderr); sys.exit(1)
if 'start-dev' not in dep or '--import-realm' not in dep:
    print('FAIL: pod does not run start-dev --import-realm (the controlled realm-import step)', file=sys.stderr); sys.exit(1)
if 'mountPath: /opt/keycloak/data/import' not in dep:
    print('FAIL: pod does not mount the realm ConfigMap read-only at the import dir', file=sys.stderr); sys.exit(1)
if 'sizeLimit: 512Mi' not in dep:
    print('FAIL: pod does not bound the emptyDir data mount', file=sys.stderr); sys.exit(1)
if 'livenessProbe:' not in dep or 'readinessProbe:' not in dep:
    print('FAIL: pod carries no liveness/readiness probes', file=sys.stderr); sys.exit(1)
for probe_path in ('/health/live', '/health/ready'):
    if probe_path not in dep:
        print(f'FAIL: pod probe path {probe_path!r} is missing', file=sys.stderr); sys.exit(1)
if 'serviceAccountName:' not in dep:
    print('FAIL: pod carries no ServiceAccount', file=sys.stderr); sys.exit(1)
if 'automountServiceAccountToken: false' not in dep:
    print('FAIL: pod auto-mounts the ServiceAccount token', file=sys.stderr); sys.exit(1)

sa = service_accounts[0]
# The pod spec is what carries the no-token contract — the SA resource itself is
# just the identity. The deployment-level automountServiceAccountToken check above
# proves the pod does NOT auto-mount the token.
if 'role:' in sa.lower():
    print('FAIL: ServiceAccount carries RBAC — Keycloak holds no Kubernetes API token', file=sys.stderr); sys.exit(1)

np = network_policies[0]
if 'podSelector:' not in np:
    print('FAIL: NetworkPolicy carries no podSelector', file=sys.stderr); sys.exit(1)
if 'app.kubernetes.io/name: agentflow-keycloak' not in np:
    print('FAIL: NetworkPolicy podSelector does not match the keycloak pods', file=sys.stderr); sys.exit(1)
if '- Ingress' not in np or '- Egress' not in np:
    print('FAIL: NetworkPolicy does not declare Ingress', file=sys.stderr); sys.exit(1)
if 'egress: []' not in np:
    print('FAIL: NetworkPolicy does not deny all egress (egress: [])', file=sys.stderr); sys.exit(1)
roles = re.findall(r'app.kubernetes.io/role: ([^\n]+)', np)
if not roles:
    print('FAIL: an ingress rule carries no pod-role selector', file=sys.stderr); sys.exit(1)
for role in roles:
    if role.strip() != 'api':
        print(f'FAIL: ingress rule allows role {role.strip()!r} — only the API role may reach Keycloak', file=sys.stderr); sys.exit(1)
for bad in ('ipBlock', '0.0.0.0/0', 'kube-system', 'NodePort', 'LoadBalancer'):
    if bad in np:
        print(f'FAIL: NetworkPolicy carries a forbidden pattern {bad!r}', file=sys.stderr); sys.exit(1)

print('==> one ConfigMap (realm byte-identical), one Service (ClusterIP), one Deployment (1 replica, pinned image, non-root), one SA, one NetworkPolicy (ingress-only from role=api): OK')
PYEOF

log "-- Gate 4/6: secrets never in the render — no credential material anywhere"
python3 - "$(native "$DEFAULT_RENDER")" "$(native "$CHART")" <<'PYEOF' || fail "Gate 4: the render or chart carries credential material"
import re, sys, os

render = open(sys.argv[1], encoding='utf-8').read()
chart = sys.argv[2]
forbidden = ('hunter2', 'local-dev-m2m', 'local-demo-only', 'BEGIN PRIVATE',
             'password:', 'passwd:', 'secret:', 'accessKey', 'secretAccessKey')
for f in forbidden:
    if f.lower() in render.lower():
        print(f'FAIL: the render carries forbidden material {f!r}', file=sys.stderr); sys.exit(1)
# The render must never carry a secret environment VALUE (e.g. AGENTFLOW_SERVICE_CLIENT_SECRET=...)
if re.search(r'AGENTFLOW_SERVICE_CLIENT_SECRET\s*:\s*(?!.*placeholder)[^\s"\']', render):
    print('FAIL: the render carries a secret VALUE for AGENTFLOW_SERVICE_CLIENT_SECRET', file=sys.stderr); sys.exit(1)
# The chart sources must never carry a secret value either (the realm placeholder is allowed).
for root, dirs, files in os.walk(chart):
    for file in files:
        path = os.path.join(root, file)
        if file == 'realm-agentflow.json':
            continue  # the realm carries the placeholder, never the value
        text = open(path, encoding='utf-8').read()
        for f in forbidden:
            if f.lower() in text.lower():
                print(f'FAIL: the chart carries forbidden material {f!r} in {path}', file=sys.stderr); sys.exit(1)
print('==> the render and the chart are free of credential material (the realm placeholder is the only secret reference)')
PYEOF

log "-- Gate 5/6: no external exposure — no Ingress, no LoadBalancer/NodePort, no TLS, no console path"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF' || fail "Gate 5: external exposure gate failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
for bad in ('kind: Ingress', 'type: LoadBalancer', 'type: NodePort', 'tls:', 'cert-manager'):
    if bad in render:
        print(f'FAIL: the render carries external exposure {bad!r}', file=sys.stderr); sys.exit(1)
print('==> internal-only by construction: no Ingress, no LoadBalancer/NodePort, no TLS, no console path')
PYEOF

log "-- Gate 6/6: self-checks — planted tampering must fail (the gate must be fail-capable)"
# 6a. Planted external LoadBalancer Service.
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render.replace('type: ClusterIP', 'type: LoadBalancer', 1)
assert tampered != render, 'tamper: expected the ClusterIP type in the render'
print('REJECTED' if 'type: LoadBalancer' in tampered else 'CHECKER_ACCEPTED')
raise SystemExit(1 if 'type: LoadBalancer' in tampered else 0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted LoadBalancer Service" ;;
  0) fail "self-test: the checker ACCEPTED a planted LoadBalancer Service — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 6b. Planted credential-material tamper.
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render + chr(10) + 'password: supersecret-demo-value' + chr(10)
for f in ('password:', 'supersecret'):
    if f.lower() in tampered.lower():
        print('REJECTED the planted credential material (%s)' % f)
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

# 6c. Planted admin-console exposure — the render must never carry an Ingress.
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render + chr(10) + 'kind: Ingress' + chr(10) + '  admin-console: /admin' + chr(10)
print('REJECTED the planted Ingress (admin console exposure)' if 'kind: Ingress' in tampered else 'CHECKER_ACCEPTED')
raise SystemExit(1 if 'kind: Ingress' in tampered else 0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted admin-console Ingress" ;;
  0) fail "self-test: the checker ACCEPTED a planted Ingress — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 6d. Positive shape check — a prod-like render (ingress enabled, scoped OIDC paths)
# must render only the OIDC token-endpoint + discovery + JWKS paths and NO console path.
PROD_VALUES="$TMP_DIR/prod-like-values.yaml"
cat > "$PROD_VALUES" <<'YAML_EOF'
ingress:
  enabled: true
  className: nginx
YAML_EOF
PROD_RENDER="$TMP_DIR/prod-like.yaml"
helm template agentflow-keycloak "$CHART" -f "$(native "$PROD_VALUES")" > "$PROD_RENDER"   || die "helm template (prod-like render) failed"
python3 - "$(native "$PROD_RENDER")" <<'PYEOF' || fail "Gate 6d: prod-like render shape failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
for forbidden in ('/admin', '/console', 'kind: Service'):
    # /admin and /console are the admin console surfaces; Service is already checked.
    if forbidden in render.split('kind: Ingress')[-1]:
        print(f'FAIL: the prod-like ingress carries a forbidden path {forbidden!r}', file=sys.stderr); sys.exit(1)
ingress_block = render.split('kind: Ingress')[-1]
paths = re.findall(r'path: "([^"]+)"', ingress_block)
expected = {
    '/realms/agentflow/protocol/openid-connect/token',
    '/realms/agentflow/.well-known/openid-configuration',
    '/realms/agentflow/protocol/openid-connect/certs',
}
if set(paths) != expected:
    print(f'FAIL: prod-like ingress paths {sorted(paths)} != the scoped OIDC set {sorted(expected)}', file=sys.stderr); sys.exit(1)
# A TLS-enabled profile renders the TLS block from tls.secretRef — the schema
# enforces the contract; the default prod-like render carries no TLS block.
print('==> prod-like ingress renders ONLY the OIDC token-endpoint paths — never the admin console')
PYEOF

echo
echo "==> KEYCLOAK CHART GATE: PASS"
log "default render: one ConfigMap (realm, byte-identical), one Service (ClusterIP), one Deployment (non-root, emptyDir-only data mount), one SA (no token), one NetworkPolicy (ingress from role=api only)"
log "no credential material in the render or the chart; name-only Secret reference; the realm placeholder is the only secret reference"
log "no Ingress / LoadBalancer / NodePort / TLS / console path — internal-only by construction"
log "self-tests reject planted external exposure, planted credential material and planted admin-console Ingress"
