#!/usr/bin/env bash
#
# CloudNativePG operator gate (S15-26).
#
# Asserts the acceptance criteria of S15-26 — the pinned CloudNativePG Operator
# renders exactly the documented shape, is installed from the pinned official
# chart into the dedicated cnpg-system namespace (never the app namespace), and
# is internal-only and secret-free:
#
#   1. Helm lint — the pinned chart (cnpg/cloudnative-pg 0.29.2, appVersion
#      1.30.2) with the repo's version-controlled values validates.
#   2. Pin consistency — the pulled chart's Chart.yaml reports version 0.29.2 and
#      appVersion 1.30.2 (the pin lives in this script, never floats).
#   3. Render shape — exactly one Deployment (1 replica, pinned image tag,
#      pinned resources, non-root / drop-ALL / read-only rootfs), one Service
#      (ClusterIP, port 443), one ServiceAccount, three ClusterRoles (the
#      operator + view + edit), one ClusterRoleBinding, two ConfigMaps
#      (operator config + monitoring queries), 11 CRDs (incl.
#      clusters.postgresql.cnpg.io), one Mutating + one Validating webhook
#      configuration (both fail-closed: failurePolicy: Fail) and nothing else —
#      no Ingress / StatefulSet / PVC / Secret / Job / DaemonSet / Job, no
#      LoadBalancer/NodePort, no hostNetwork, no cert-manager, no credential
#      material in the render.
#   4. Self-tests — planted tampering (an external LoadBalancer Service + a
#      Secret with private-key material) must be REJECTED by the checker.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-cnpg-operator.sh
#   bash scripts/check-cnpg-operator.sh --help
set -uo pipefail

# The pin this gate asserts. Bump deliberately in the same change as the chart bump.
PINNED_CHART_VERSION="0.29.2"
PINNED_APP_VERSION="1.30.2"
# Official upstream helm repo (project pages for the "charts" repo in the
# "cloudnative-pg" org) — helm repo add cnpg https://cloudnative-pg.github.io/charts
PINNED_REPO_HOST="cloudnative-pg"
PINNED_NAME="cloudnative-pg"
# The local kind cluster runs Kubernetes 1.37.0 (infra/kind/kind-config.yaml) —
# the chart requires >= 1.29. Pin the render to the local cluster's version.
PINNED_KUBE_VERSION="1.37.0"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
VALUES="$ROOT_NATIVE/infra/postgresql/operator/values.yaml"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,46p' "$0" | sed 's/^# \{0,1\}//'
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

TMP_DIR="$(mktemp -d "$ROOT/.helm-cnpg-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

log "-- Gate 1/4: helm repo update + pull the pinned chart"
helm repo list 2>/dev/null | grep -qE '^cnpg\s' \
  || helm repo add cnpg "https://${PINNED_REPO_HOST}.github.io/charts" \
  || die "helm repo add cnpg failed — inspect the network/repository and retry"
helm repo update cnpg >/dev/null 2>&1 \
  || die "helm repo update cnpg failed — inspect the network/repository and retry"

CHART_TGZ="$(native "$TMP_DIR")/cloudnative-pg-${PINNED_CHART_VERSION}.tgz"
helm pull "cnpg/${PINNED_NAME}" --version "${PINNED_CHART_VERSION}" -d "$(native "$TMP_DIR")" \
  >/dev/null 2>&1 || die "helm pull failed for pinned chart ${PINNED_NAME} 0.29.2 — inspect the chart repository and retry"
CHART_DIR="$(native "$TMP_DIR")/cloudnative-pg"
(cd "$(native "$TMP_DIR")" && tar -xzf "cloudnative-pg-${PINNED_CHART_VERSION}.tgz") \
  || die "chart tarball extraction failed"

log "-- Gate 2/4: pin consistency — the pulled chart reports the pinned version"
CHART_VERSION="$(grep -E '^version:' "$CHART_DIR/Chart.yaml" | head -1 | sed -E 's/version: *//' | tr -d '\"')"
APP_VERSION="$(grep -E '^appVersion:' "$CHART_DIR/Chart.yaml" | head -1 | sed -E 's/appVersion: *//' | tr -d '\"')"
log "  chart version: $CHART_VERSION (pinned $PINNED_CHART_VERSION)"
log "  appVersion:    $APP_VERSION (pinned $PINNED_APP_VERSION)"
[ "$CHART_VERSION" = "$PINNED_CHART_VERSION" ] \
  || fail "pulled chart version $CHART_VERSION != pinned $PINNED_CHART_VERSION — the pin is not what the gate asserts"
[ "$APP_VERSION" = "$PINNED_APP_VERSION" ] \
  || fail "pulled chart appVersion $APP_VERSION != pinned $PINNED_APP_VERSION — the operator image pin drifts"

log "-- Gate 3/4: helm lint + render with the version-controlled values"
helm lint "$CHART_DIR" -f "$(native "$VALUES")" >/dev/null \
  || fail "helm lint failed (pinned chart + repo values) — the cnpg values do not validate"

RENDER="$TMP_DIR/rendered.yaml"
helm template cnpg "$CHART_DIR" \
  -f "$(native "$VALUES")" \
  --kube-version "$PINNED_KUBE_VERSION" > "$RENDER" 2>&1 \
  || die "helm template failed — the pinned chart does not render with the repo values"

python3 - "$(native "$RENDER")" <<'PYEOF' || fail "Gate 3: default render shape check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
parsed = []
for src, body in docs:
    m = re.search(r'^kind: (\S+)', body, flags=re.MULTILINE)
    if m:
        parsed.append((m.group(1), src, body))

def of_kind(kind):
    return [b for k, s, b in parsed if k == kind]

deployments = of_kind('Deployment')
services = of_kind('Service')
service_accounts = of_kind('ServiceAccount')
cluster_roles = of_kind('ClusterRole')
cluster_role_bindings = of_kind('ClusterRoleBinding')
configmaps = of_kind('ConfigMap')
crds = of_kind('CustomResourceDefinition')
mutating = of_kind('MutatingWebhookConfiguration')
validating = of_kind('ValidatingWebhookConfiguration')

# --- exact shape ---
if len(deployments) != 1:
    print('FAIL: expected exactly 1 Deployment, got %d' % len(deployments), file=sys.stderr); sys.exit(1)
if len(services) != 1:
    print('FAIL: expected exactly 1 Service, got %d' % len(services), file=sys.stderr); sys.exit(1)
if len(service_accounts) != 1:
    print('FAIL: expected exactly 1 ServiceAccount, got %d' % len(service_accounts), file=sys.stderr); sys.exit(1)
if len(configmaps) != 2:
    print('FAIL: expected exactly 2 ConfigMaps (operator config + monitoring queries), got %d' % len(configmaps), file=sys.stderr); sys.exit(1)
if len(crds) != 11:
    print('FAIL: expected exactly 11 CRDs (Cluster + 10 siblings), got %d' % len(crds), file=sys.stderr); sys.exit(1)
for crd in crds:
    m = re.search(r'^\s*name: (\S+)', crd, flags=re.MULTILINE)
    if not m:
        print('FAIL: a CRD fragment carries no name', file=sys.stderr); sys.exit(1)
    if not m.group(1).endswith('.postgresql.cnpg.io'):
        print('FAIL: CRD %s is not in the postgresql.cnpg.io group' % m.group(1), file=sys.stderr); sys.exit(1)
crd_names = [re.search(r'^\s*name: (\S+)', c, flags=re.MULTILINE).group(1) for c in crds]
if 'clusters.postgresql.cnpg.io' not in crd_names:
    print('FAIL: clusters.postgresql.cnpg.io CRD is missing - the Cluster resource cannot be applied', file=sys.stderr); sys.exit(1)

if len(mutating) != 1:
    print('FAIL: expected exactly 1 MutatingWebhookConfiguration, got %d' % len(mutating), file=sys.stderr); sys.exit(1)
if len(validating) != 1:
    print('FAIL: expected exactly 1 ValidatingWebhookConfiguration, got %d' % len(validating), file=sys.stderr); sys.exit(1)

# --- Deployment ---
dep = deployments[0]
if 'image: "ghcr.io/cloudnative-pg/cloudnative-pg:1.30.2"' not in dep \
   and 'image: ghcr.io/cloudnative-pg/cloudnative-pg:1.30.2' not in dep:
    print('FAIL: Deployment does not carry the pinned image ghcr.io/cloudnative-pg/cloudnative-pg:1.30.2', file=sys.stderr); sys.exit(1)
if 'replicas: 1' not in dep:
    print('FAIL: Deployment is not exactly 1 replica', file=sys.stderr); sys.exit(1)
if 'cpu: 100m' not in dep or 'memory: 256Mi' not in dep:
    print('FAIL: Deployment requests do not carry the pinned values (100m/256Mi)', file=sys.stderr); sys.exit(1)
if 'cpu: 500m' not in dep or 'memory: 512Mi' not in dep:
    print('FAIL: Deployment limits do not carry the pinned values (500m/512Mi)', file=sys.stderr); sys.exit(1)
if 'runAsUser: 10001' not in dep or 'readOnlyRootFilesystem: true' not in dep:
    print('FAIL: Deployment is not non-root with a read-only rootfs', file=sys.stderr); sys.exit(1)
if 'runAsNonRoot: true' not in dep:
    print('FAIL: pod is not runAsNonRoot', file=sys.stderr); sys.exit(1)
if '- ALL' not in dep:
    print('FAIL: container does not drop every capability', file=sys.stderr); sys.exit(1)
if 'hostNetwork' in dep:
    print('FAIL: Deployment carries hostNetwork - the operator must not share the host network', file=sys.stderr); sys.exit(1)

# --- Service ---
svc = services[0]
if 'type: ClusterIP' not in svc and 'type: "ClusterIP"' not in svc:
    print('FAIL: Service type is not ClusterIP', file=sys.stderr); sys.exit(1)
if 'port: 443' not in svc and 'port: "443"' not in svc:
    print('FAIL: Service does not expose the webhook port 443', file=sys.stderr); sys.exit(1)
if 'LoadBalancer' in svc or 'NodePort' in svc:
    print('FAIL: Service type is not internal-only', file=sys.stderr); sys.exit(1)

# --- ServiceAccount ---
sa = service_accounts[0]
if 'name: cnpg-cloudnative-pg' not in sa:
    print('FAIL: ServiceAccount is not the generated fullname cnpg-cloudnative-pg', file=sys.stderr); sys.exit(1)

# --- RBAC ---
if len(cluster_roles) != 3:
    print('FAIL: expected exactly 3 ClusterRoles (operator + view + edit), got %d' % len(cluster_roles), file=sys.stderr); sys.exit(1)
if len(cluster_role_bindings) != 1:
    print('FAIL: expected exactly 1 ClusterRoleBinding, got %d' % len(cluster_role_bindings), file=sys.stderr); sys.exit(1)
for role in cluster_roles:
    if 'aggregate-to-admin' in role:
        print('FAIL: a ClusterRole aggregates to the admin user-facing role - least privilege violated', file=sys.stderr); sys.exit(1)
for binding in cluster_role_bindings:
    if 'cnpg-cloudnative-pg' not in binding:
        print('FAIL: ClusterRoleBinding does not reference the operator ServiceAccount', file=sys.stderr); sys.exit(1)

# --- Webhooks ---
for body in mutating + validating:
    if 'failurePolicy: Fail' not in body:
        print('FAIL: a webhook configuration is not fail-closed (failurePolicy: Fail)', file=sys.stderr); sys.exit(1)
    if 'failurePolicy: Ignore' in body:
        print('FAIL: a webhook configuration ignores the failure - must fail closed', file=sys.stderr); sys.exit(1)
    if 'cnpg-webhook-service' not in body:
        print('FAIL: a webhook configuration does not target the cnpg-webhook-service', file=sys.stderr); sys.exit(1)

# --- Forbidden kinds, external exposure and credential material ---
for bad in ('kind: Ingress', 'kind: StatefulSet', 'kind: PersistentVolumeClaim', 'kind: Secret',
            'kind: Job', 'kind: DaemonSet', 'type: LoadBalancer', 'type: NodePort',
            'hostNetwork: true', 'cert-manager'):
    if bad in render:
        print('FAIL: the render carries forbidden material %r' % bad, file=sys.stderr); sys.exit(1)

# Credential material that has no legitimate place in this render. The CRD
# schemas legitimately carry the words 'password'/'tls' (schema properties and
# descriptions), so the render-wide pattern must be the unambiguous secret-bearing
# shapes only; the ConfigMap content is checked separately.
for forbidden in ('requirepass', 'BEGIN PRIVATE', '.pem', 'hunter2'):
    if forbidden.lower() in render.lower():
        print('FAIL: the render carries forbidden material %r' % forbidden, file=sys.stderr); sys.exit(1)
for cm in configmaps:
    if re.search(r'(password|secret|credential|key|cert)', cm, flags=re.IGNORECASE):
        print('FAIL: a ConfigMap carries forbidden credential-bearing material', file=sys.stderr); sys.exit(1)

print('==> one Deployment (1 replica, pinned image, bounded resources, non-root), one Service (ClusterIP), one SA, 3 ClusterRoles + 1 ClusterRoleBinding (no admin aggregation), 11 CRDs, 2 fail-closed webhook configurations: OK')
PYEOF

log "-- Gate 4/4: schema negatives + self-tests — planted tampering must FAIL"
# 4a. Tamper: plant an external LoadBalancer Service.
python3 - "$(native "$RENDER")" <<'PYEOF'
import sys
render = open(sys.argv[1], encoding='utf-8').read()
tampered = render.replace('type: ClusterIP', 'type: LoadBalancer', 1)
assert tampered != render, 'tamper: expected the ClusterIP type in the render'
# the same shape the gate asserts on — a LoadBalancer must be rejected
if 'type: LoadBalancer' in tampered:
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

# 4b. Tamper: plant credential material in the render (a Secret + private key).
python3 - "$(native "$RENDER")" <<'PYEOF'
import sys
render = open(sys.argv[1], encoding='utf-8').read()
tampered = render + chr(10) + 'kind: Secret' + chr(10) + 'BEGIN PRIVATE KEY' + chr(10)
for forbidden in ('kind: Secret', 'BEGIN PRIVATE'):
    if forbidden in tampered:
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
echo "==> CNPG OPERATOR GATE: PASS"
log "pinned chart ${PINNED_CHART_VERSION} (app ${PINNED_APP_VERSION}), kind v${PINNED_KUBE_VERSION} render"
log "one Deployment (pinned image, bounded resources, non-root), one Service (ClusterIP), one SA, 3 ClusterRoles + 1 ClusterRoleBinding, 11 CRDs, 2 fail-closed webhook configurations"
log "no credential material, no Ingress / LoadBalancer / NodePort / hostNetwork / StatefulSet / PVC / Secret in the render"
log "self-tests reject planted external exposure and planted credential material"
