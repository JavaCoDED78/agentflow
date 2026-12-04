#!/usr/bin/env bash
#
# Least-privilege ServiceAccount gate (S15-12).
#
# Asserts the S15-12 acceptance criteria — one least-privilege ServiceAccount per
# role (never shared), token automount OFF, and no cluster-admin / no RBAC at all:
#
#   1. helm lint — default values + the local overlay validate the chart.
#   2. Default render — exactly one SA per enabled role (api / workflow-worker /
#      ingestion-worker) plus one for the migration Job (migrations); every SA
#      carries automountServiceAccountToken: false and a matching role label;
#      every Deployment references ITS OWN role SA; the migration Job references
#      its own migrations SA; no pod spec references a shared or another role's
#      SA; every pod spec carries automountServiceAccountToken: false.
#   3. Default render — no RBAC objects at all (Role / RoleBinding /
#      ClusterRole / ClusterRoleBinding) and no cluster-admin anywhere.
#   4. Local overlay render — the three role SAs plus the migrations Job
#      (S15-31 enables migrations there too): 4 SAs, each workload references
#      its own SA, the Job references the migrations SA.
#   5. Self-tests — the checker FAILS on a planted ClusterRoleBinding document,
#      and on a planted automountServiceAccountToken: true in a Deployment —
#      a gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-helm-service-accounts.sh
#   bash scripts/check-helm-service-accounts.sh --help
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
  sed -n '2,36p' "$0" | sed 's/^# \{0,1\}//'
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

TMP_DIR="$(mktemp -d "$ROOT/.helm-sa-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

# Structural checker: <render> <mode>. Expects the render to be split into
# Helm-marked documents. Fails (exit 1) on any contract violation.
check_render() {
  local render="$1" mode="$2"
  python3 - "$(native "$render")" "$mode" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
mode = sys.argv[2]  # "default" | "local"

docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
by_kind = {}
for src, body in docs:
    m = re.search(r'^kind:\s*(\S+)', body, flags=re.MULTILINE)
    by_kind.setdefault(m.group(1), []).append(body)

sa_docs = by_kind.get('ServiceAccount', [])
deployments = by_kind.get('Deployment', [])
jobs = by_kind.get('Job', [])

# Fullname — derived from the api Service's name (never restated).
services = by_kind.get('Service', [])
if not services and mode == 'default':
    # The default render carries the api Service; it is the only one (S15-11).
    print('FAIL: default render carries no Service — cannot derive the fullname', file=sys.stderr)
    sys.exit(1)
fullname = re.search(r'metadata:\s*\n\s*name:\s*"([^"]+)"', services[0]).group(1) if services else ''
if not fullname:
    print('FAIL: could not derive the chart fullname from the rendered Service', file=sys.stderr)
    sys.exit(1)

# The fullname is <release>-agentflow (api Service = <fullname>); the per-role
# SA is <fullname>-<role>.
expected_sa_names = []
role_sa_names = {}
for role in ('api', 'workflow-worker', 'ingestion-worker'):
    role_sa_names[role] = f'{fullname}-{role}'
    expected_sa_names.append(fullname + '-' + role)
expected_sa_names.append(fullname + '-migrations')

sa_names = [re.search(r'metadata:\s*\n\s*name:\s*"([^"]+)"', sa).group(1) for sa in sa_docs]
print(f'  default render: {len(sa_docs)} SAs: {sa_names}' if mode == 'default' else f'  local overlay: {len(sa_docs)} SAs: {sa_names}')
if sorted(sa_names) != sorted(expected_sa_names):
    print(f'FAIL: SA set is {sa_names} (expected exactly {expected_sa_names})', file=sys.stderr)
    sys.exit(1)

# Every SA: token not auto-mounted, role label present and matching the suffix.
for sa in sa_docs:
    name = re.search(r'metadata:\s*\n\s*name:\s*"([^"]+)"', sa).group(1)
    if not re.search(r'automountServiceAccountToken:\s*false\s*$', sa, flags=re.MULTILINE):
        print(f'FAIL: SA {name} does not carry automountServiceAccountToken: false', file=sys.stderr)
        sys.exit(1)
    role_label = re.search(r'app\.kubernetes\.io/role:\s*"?([^"\n]+)"?\s*$', sa, flags=re.MULTILINE)
    if not role_label:
        print(f'FAIL: SA {name} carries no app.kubernetes.io/role label', file=sys.stderr)
        sys.exit(1)
    role = role_label.group(1).strip()
    if name != f'{fullname}-{role}':
        print(f'FAIL: SA {name} does not match <fullname>-{{role}} with role {role!r}', file=sys.stderr)
        sys.exit(1)

# Every Deployment: references its own role SA, token not auto-mounted.
seen_roles = set()
for dep in deployments:
    dep_name = re.search(r'metadata:\s*\n\s*name:\s*"([^"]+)"', dep).group(1)
    role_m = re.search(r'app\.kubernetes\.io/role:\s*"([^"]+)"', dep, flags=re.MULTILINE)
    if not role_m:
        print(f'FAIL: Deployment {dep_name} carries no app.kubernetes.io/role label', file=sys.stderr)
        sys.exit(1)
    role = role_m.group(1)
    seen_roles.add(role)
    sa_m = re.search(r'serviceAccountName:\s*"([^"]+)"', dep)
    if not sa_m:
        print(f'FAIL: Deployment {dep_name} carries no serviceAccountName', file=sys.stderr)
        sys.exit(1)
    expected = f'{fullname}-{role}'
    if sa_m.group(1) != expected:
        print(f'FAIL: Deployment {dep_name} (role {role}) references SA {sa_m.group(1)!r} (expected {expected!r}) — roles must never share a SA', file=sys.stderr)
        sys.exit(1)
    if re.search(r'automountServiceAccountToken:\s*true\s*$', dep, flags=re.MULTILINE):
        print(f'FAIL: Deployment {dep_name} auto-mounts its SA token', file=sys.stderr)
        sys.exit(1)

for role in ('api', 'workflow-worker', 'ingestion-worker'):
    if role not in seen_roles:
        print(f'FAIL: Deployment for role {role!r} is missing', file=sys.stderr)
        sys.exit(1)

# The migration Job: references its own migrations SA, token not auto-mounted.
if True:
    if len(jobs) != 1:
        print(f'FAIL: default render carries {len(jobs)} Jobs (expected exactly 1 — the migration Job)', file=sys.stderr)
        sys.exit(1)
    job = jobs[0]
    job_sa = re.search(r'serviceAccountName:\s*"([^"]+)"', job)
    expected = f'{fullname}-migrations'
    if not job_sa or job_sa.group(1) != expected:
        print(f'FAIL: migration Job references SA {job_sa and job_sa.group(1)!r} (expected {expected!r})', file=sys.stderr)
        sys.exit(1)
    if re.search(r'automountServiceAccountToken:\s*true\s*$', job, flags=re.MULTILINE):
        print('FAIL: migration Job auto-mounts its SA token', file=sys.stderr)
        sys.exit(1)

# No RBAC objects anywhere — no cluster-admin, no per-role binding, nothing.
rbac_kinds = ('Role', 'RoleBinding', 'ClusterRole', 'ClusterRoleBinding')
for kind in rbac_kinds:
    if kind in by_kind:
        print(f'FAIL: render carries kind: {kind} — the chart grants no RBAC (S15-12: least-privilege = no RBAC)', file=sys.stderr)
        sys.exit(1)
if re.search(r'cluster-admin', render, flags=re.IGNORECASE):
    print('FAIL: render carries the cluster-admin identity — forbidden (S15-12)', file=sys.stderr)
    sys.exit(1)

# The bare fullname SA (pre-S15-12 shared SA) must not exist anywhere.
if re.search(r'serviceAccountName:\s*"' + re.escape(fullname) + r'"', render):
    print(f'FAIL: a pod references the shared pre-S15-12 SA {fullname!r} — SAs are per-role now', file=sys.stderr)
    sys.exit(1)

print('==> render OK: per-role SAs, own SA per workload, token not auto-mounted, no RBAC, no cluster-admin')
PYEOF
}

log "-- Gate 1/5: helm lint (default values + the local overlay)"
helm lint "$CHART_NATIVE" >/dev/null \
  || fail "helm lint failed (default values)"
helm lint "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" >/dev/null \
  || fail "helm lint failed (values-local overlay)"

DEFAULT_RENDER="$TMP_DIR/rendered-default.yaml"
LOCAL_RENDER="$TMP_DIR/rendered-local.yaml"

log "-- Gate 2/5: default render — one SA per role, own SA per workload, automount OFF"
helm template agentflow "$CHART_NATIVE" > "$DEFAULT_RENDER" \
  || die "helm template (default values) failed"
check_render "$DEFAULT_RENDER" default \
  || { echo "  FAIL: the default render violates the S15-12 contract" >&2; exit 1; }

log "-- Gate 3/5: default render — no RBAC, no cluster-admin (checked inside Gate 2)"
log "   (the default render's structural check covers Role/RoleBinding/ClusterRole/ClusterRoleBinding and cluster-admin)"

log "-- Gate 4/5: local overlay render — one SA per role plus the migrations Job (S15-31)"
helm template agentflow "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" > "$LOCAL_RENDER"   || die "helm template (values-local overlay) failed"
check_render "$LOCAL_RENDER" local   || { echo "  FAIL: the local overlay render violates the S15-12 contract" >&2; exit 1; }
# The local overlay enables the migrations Job (S15-31) — it must be rendered
# carrying its own migrations SA, exactly like the default render.
if ! grep -q 'kind: Job' "$LOCAL_RENDER"; then
  fail "the local overlay render carries no migration Job — migrations.enabled is true there (S15-31)"
fi

log "-- Gate 5/5: self-tests — the checker fails on a planted ClusterRoleBinding and on a planted automount=true"
TAMPERED_RBAC="$TMP_DIR/tampered-rbac.yaml"
cat > "$TAMPERED_RBAC" <<'RBAC_EOF'
---
# Source: agentflow/templates/sa.yaml
kind: ClusterRoleBinding
metadata:
  name: planted-cluster-admin
  labels:
    app.kubernetes.io/role: api
RBAC_EOF
cat "$DEFAULT_RENDER" "$TAMPERED_RBAC" > "$TMP_DIR/tampered-rbac-full.yaml"
if check_render "$TMP_DIR/tampered-rbac-full.yaml" default >/dev/null 2>&1; then
  fail "self-test: the checker ACCEPTED a planted ClusterRoleBinding — the gate is not fail-capable"
fi
log "self-test OK: the checker rejects a planted ClusterRoleBinding"

TAMPERED_AUTOM="$TMP_DIR/tampered-automount.yaml"
python3 - "$(native "$DEFAULT_RENDER")" "$(native "$TAMPERED_AUTOM")" <<'AUTOM_EOF'
import sys
src = open(sys.argv[1], encoding='utf-8').read()
# Plant the violation inside the FIRST Deployment (not an SA doc) so the
# gate's Deployment-level check is what fires.
marker = 'kind: Deployment'
idx = src.index(marker)
sub_idx = src.index('automountServiceAccountToken: false', idx)
src = src[:sub_idx] + 'automountServiceAccountToken: true' + src[sub_idx + len('automountServiceAccountToken: false'):]
open(sys.argv[2], 'w', encoding='utf-8', newline='').write(src)
AUTOM_EOF
if check_render "$TAMPERED_AUTOM" default >/dev/null 2>&1; then
  fail "self-test: the checker ACCEPTED a planted automountServiceAccountToken: true — the gate is not fail-capable"
fi
log "self-test OK: the checker rejects a planted automountServiceAccountToken: true"

echo
echo "==> SERVICE ACCOUNT POLICY GATE: PASS"
log "one SA per enabled role + the migration Job (S15-12)"
log "no RBAC rendered at all — no Role/ClusterRole/RoleBinding/ClusterRoleBinding, no cluster-admin"
log "SA token not auto-mounted on any workload"
log "local overlay: three role SAs + the migrations SA, one Job"
