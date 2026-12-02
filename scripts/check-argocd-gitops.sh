#!/usr/bin/env bash
#
# GitOps (Argo CD) gate (S15-14).
#
# Asserts the acceptance criteria of S15-14 — desired state owned by Git, pinned
# versions, least-privilege GitOps — with the following checks over the infra/argocd/
# manifests:
#
#   1. Manifest shape — both manifests parse as YAML, carry the right apiVersion/kind,
#      the project is referenced by the Application, the project/Application resources
#      pair with the filenames, and no Secret is rendered anywhere.
#   2. Source pinning — repoURL is the canonical repo, targetRevision is a full 40-hex
#      SHA (which must exist in the repo), path is infra/helm/agentflow, the Helm release
#      name is "agentflow" (keeps the rendered names), and the local environment value
#      file is selected explicitly.
#   3. Sync safety — automated sync is enabled, selfHeal is on, prune is EXPLICITLY
#      false (never auto-delete), allowEmpty is false, and the only sync option is
#      CreateNamespace=true.
#   4. Whitelist — every kind the chart renders (default + local overlay, helm template)
#      is whitelisted by the AppProject's namespaceResourceWhitelist, and NOTHING outside
#      the stateless allowlist (Deployment/Job/Ingress/NetworkPolicy/Service/ConfigMap/
#      ServiceAccount) is whitelisted — no RBAC, no stateful resource.
#   5. Version pins — infra/argocd/README.md pins Argo CD v3.6.4 and Helm v4.3.2, the
#      install command references the pinned tag, and .github/workflows/security.yml
#      pins HELM_VERSION to the same Helm line.
#   6. Secrets hygiene — no credential-like key and no PEM material anywhere in the
#      manifests.
#   7. Self-tests — the checker FAILS on a planted prune: true, a planted non-SHA
#      targetRevision and a planted stateful kind in the whitelist — a gate that cannot
#      fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render failed.
#
# Usage:
#   bash scripts/check-argocd-gitops.sh
#   bash scripts/check-argocd-gitops.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,45p' "$0" | sed 's/^# \{0,1\}//'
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

TMP_DIR_MSYS="$(mktemp -d "$ROOT/.argocd-gitops-XXXXXXXX")"
TMP_DIR="$(cygpath -w "$TMP_DIR_MSYS" 2>/dev/null || echo "$TMP_DIR_MSYS")"
trap 'rm -rf "$TMP_DIR_MSYS"' EXIT

echo "argocd-gitops-gate (S15-14)"

# --------------------------------------------------------------------------
# Core checks — one python process over the manifests of a root directory.
# Self-tests pass a planted root; the real gate passes the real root.
# --------------------------------------------------------------------------
run_checks() {
  local root_arg="$1"
  python3 - "$root_arg" <<'PYEOF'
import re
import subprocess
import sys

root = sys.argv[1]

import yaml

def die(msg):
    print(f'FAIL: {msg}', file=sys.stderr)
    sys.exit(1)

def read_yaml(path):
    with open(path, encoding='utf-8') as f:
        docs = list(yaml.safe_load_all(f))
    docs = [d for d in docs if d]
    if len(docs) != 1:
        die(f'{path}: expected exactly one YAML document, got {len(docs)}')
    return docs[0]

app_path = root + '/infra/argocd/agentflow-local.yaml'
proj_path = root + '/infra/argocd/agentflow-project.yaml'
readme_path = root + '/infra/argocd/README.md'
wf_path = root + '/.github/workflows/security.yml'

app = read_yaml(app_path)
proj = read_yaml(proj_path)

# --- Gate 1: shape
if app.get('apiVersion') != 'argoproj.io/v1alpha1':
    die('agentflow-local.yaml: apiVersion must be argoproj.io/v1alpha1')
if app.get('kind') != 'Application':
    die('agentflow-local.yaml: kind must be Application')
if app.get('metadata', {}).get('name') != 'agentflow-local':
    die('agentflow-local.yaml: metadata.name must be agentflow-local (matches the filename)')
if app.get('metadata', {}).get('namespace') != 'argocd':
    die('agentflow-local.yaml: metadata.namespace must be argocd (applications live with Argo CD)')

if proj.get('apiVersion') != 'argoproj.io/v1alpha1':
    die('agentflow-project.yaml: apiVersion must be argoproj.io/v1alpha1')
if proj.get('kind') != 'AppProject':
    die('agentflow-project.yaml: kind must be AppProject')
if proj.get('metadata', {}).get('name') != 'agentflow':
    die('agentflow-project.yaml: metadata.name must be agentflow (the Application references it)')
if proj.get('metadata', {}).get('namespace') != 'argocd':
    die('agentflow-project.yaml: metadata.namespace must be argocd')

if (app.get('spec', {}).get('project')) != proj.get('metadata', {}).get('name'):
    die('agentflow-local.yaml: spec.project must equal the AppProject name')

# --- Gate 2: source pinning
src = app.get('spec', {}).get('source', {})
if src.get('repoURL') != 'https://github.com/JavaCoDED78/agentflow.git':
    die('agentflow-local.yaml: source.repoURL must be exactly the canonical repo (no other source may sync into the namespace)')
rev = src.get('targetRevision') or ''
if not re.fullmatch(r'[0-9a-f]{40}', rev):
    die(f'agentflow-local.yaml: source.targetRevision must be a full 40-hex SHA (got {rev!r}) — never a branch, tag or HEAD')
if src.get('path') != 'infra/helm/agentflow':
    die('agentflow-local.yaml: source.path must be infra/helm/agentflow')
helm = src.get('helm', {})
if helm.get('releaseName') != 'agentflow':
    die('agentflow-local.yaml: source.helm.releaseName must be "agentflow" (the chart renders names like agentflow-agentflow)')
vf = helm.get('valueFiles') or []
if vf != ['values-local.yaml']:
    die(f'agentflow-local.yaml: source.helm.valueFiles must be exactly [values-local.yaml] (got {vf!r})')
dest = app.get('spec', {}).get('destination', {})
if dest.get('server') != 'https://kubernetes.default.svc':
    die('agentflow-local.yaml: destination.server must be https://kubernetes.default.svc (the in-cluster API server)')
if dest.get('namespace') != 'agentflow-local':
    die('agentflow-local.yaml: destination.namespace must be agentflow-local')

# --- Gate 3: sync safety
sync = app.get('spec', {}).get('syncPolicy', {})
auto = sync.get('automated')
if not isinstance(auto, dict) or auto.get('enabled') is not True:
    die('agentflow-local.yaml: syncPolicy.automated.enabled must be true')
if auto.get('selfHeal') is not True:
    die('agentflow-local.yaml: syncPolicy.automated.selfHeal must be true')
if auto.get('prune') is not False:
    die('agentflow-local.yaml: syncPolicy.automated.prune must be EXPLICITLY false — never auto-delete resources (S15-14)')
if auto.get('allowEmpty') is not False:
    die('agentflow-local.yaml: syncPolicy.automated.allowEmpty must be false — never allow an auto-sync to delete every resource')
so = sync.get('syncOptions') or []
if 'CreateNamespace=true' not in so:
    die('agentflow-local.yaml: syncPolicy.syncOptions must carry CreateNamespace=true (the demo cluster has no namespace)')
if any(not s.startswith('CreateNamespace=') for s in so):
    die(f'agentflow-local.yaml: unexpected syncOption(s) in syncOptions: {[s for s in so if not s.startswith("CreateNamespace=")]}')

# --- Gate 4a: whitelist (the render coverage check lives in run_checks-render)
proj_spec = proj.get('spec', {})
proj_source = proj_spec.get('sourceRepos') or []
if proj_source != ['https://github.com/JavaCoDED78/agentflow.git']:
    die(f'agentflow-project.yaml: sourceRepos must be exactly the canonical repo (got {proj_source!r})')
proj_dest = proj_spec.get('destinations') or []
if proj_dest != [{'server': 'https://kubernetes.default.svc', 'namespace': 'agentflow-local'}]:
    die(f'agentflow-project.yaml: destinations must be exactly the in-cluster server + agentflow-local namespace (got {proj_dest!r})')

crw = proj_spec.get('clusterResourceWhitelist') or []
cr_kinds = [(c.get('group', ''), c.get('kind')) for c in crw]
allowed_clusters = [('', 'Namespace')]
if cr_kinds != allowed_clusters:
    die(f'agentflow-project.yaml: clusterResourceWhitelist must be exactly [{{group:"", kind:"Namespace"}}] (got {cr_kinds!r})')

nw = proj_spec.get('namespaceResourceWhitelist') or []
allowed_ns_kinds = {
    ('', 'ConfigMap'), ('', 'ServiceAccount'), ('', 'Service'),
    ('apps', 'Deployment'), ('batch', 'Job'),
    ('networking.k8s.io', 'Ingress'), ('networking.k8s.io', 'NetworkPolicy'),
}
for entry in nw:
    key = (entry.get('group', ''), entry.get('kind'))
    if key not in allowed_ns_kinds:
        die(f'agentflow-project.yaml: namespaceResourceWhitelist carries a non-whitelisted kind {key!r} — the project may not deploy anything outside the stateless set')

# --- Gate 5: version pins in README + CI
readme = open(readme_path, encoding='utf-8').read()
for needle, label in [
    ('v3.6.4', 'the pinned Argo CD release (v3.6.4)'),
    ('v4.3.2', 'the pinned Helm release (Helm v4.3.2)'),
    ('v3.6.4/manifests/install.yaml', 'the pinned Argo CD install command'),
    ('HELM_VERSION', 'the CI Helm pin'),
]:
    if needle not in readme:
        die(f'infra/argocd/README.md: missing {label}')

wf = open(wf_path, encoding='utf-8').read()
m = re.search(r'HELM_VERSION:\s*"([^"]+)"', wf)
if not m or m.group(1) != '4.3.2':
    die('.github/workflows/security.yml: HELM_VERSION must be "4.3.2" (the same Helm line Argo CD 3.6.x renders with)')

# --- Gate 6: secrets hygiene
cred_keys = re.compile(r'(password|secret|token|credential|private[-_]?key|api[-_]?key|access[-_]?key)', re.IGNORECASE)
def walk(node, path):
    if isinstance(node, dict):
        for k, v in node.items():
            walk(v, f'{path}.{k}')
            if cred_keys.search(str(k)):
                die(f'manifest carries a credential-like key {k!r} at {path}')
    elif isinstance(node, list):
        for i, v in enumerate(node):
            walk(v, f'{path}[{i}]')
for name, doc in [('agentflow-local.yaml', app), ('agentflow-project.yaml', proj)]:
    walk(doc, name)
    text = open(app_path if name == 'agentflow-local.yaml' else proj_path, encoding='utf-8').read()
    for mline in re.finditer(r'BEGIN [A-Z ]*PRIVATE KEY', text):
        die(f'{name}: PEM material must never live in the manifest')

# --- Gate 2b: the pinned revision must exist in the repo
res = subprocess.run(['git', 'cat-file', '-t', rev], capture_output=True, text=True, cwd=root)
if res.returncode != 0 or res.stdout.strip() != 'commit':
    die(f'source.targetRevision {rev!s} is not a commit in this repository (git cat-file -t {rev!s} -> {res.stdout.strip() + res.stderr.strip()!r})')

print('==> manifests shape + pinning + sync safety + whitelist + README pins + secrets + pinned-SHA existence: OK')
PYEOF
}

echo "-- Gate 1/6: manifest shape, source pinning, sync safety, whitelist, pins, secrets, pinned-SHA existence"
run_checks "$ROOT_NATIVE" || fail "Gate 1/6 (core checks) failed"

echo "-- Gate 4/6: whitelist coverage — every kind the chart renders must be whitelisted"
CHART_NATIVE="$(native "$ROOT/infra/helm/agentflow")"
for overlay in default values-local; do
  if [ "$overlay" = "values-local" ]; then
    helm template agentflow "$CHART_NATIVE" -f "$(native "$ROOT/infra/helm/agentflow/values-local.yaml")" > "$TMP_DIR/render-${overlay}.yaml" \
      || die "helm template (values-local overlay) failed"
  else
    helm template agentflow "$CHART_NATIVE" > "$TMP_DIR/render-${overlay}.yaml" \
      || die "helm template (default values) failed"
  fi
done
python3 - "$ROOT_NATIVE" "$TMP_DIR" <<'PYEOF' || fail "Gate 4/6 (whitelist coverage) failed"
import sys
import yaml
root, tmp = sys.argv[1], sys.argv[2]

proj_path = root + '/infra/argocd/agentflow-project.yaml'
proj = list(yaml.safe_load_all(open(proj_path, encoding='utf-8')))[0]
whitelist = {(e.get('group', ''), e.get('kind')) for e in proj['spec']['namespaceResourceWhitelist']}
whitelist_kinds = {e[1] for e in whitelist}
cluster_kinds = {c.get('kind') for c in proj['spec']['clusterResourceWhitelist']}

for name in ('default', 'values-local'):
    with open(tmp + f'/render-{name}.yaml', encoding='utf-8') as f:
        docs = [d for d in yaml.safe_load_all(f) if d]
    kinds = sorted({d['kind'] for d in docs})
    missing = [k for k in kinds if k not in whitelist_kinds and k not in cluster_kinds]
    if missing:
        print(f'FAIL: chart renders kind(s) {missing} not whitelisted in the AppProject namespaceResourceWhitelist', file=sys.stderr)
        sys.exit(1)
    print(f'  render ({name}): {len(docs)} documents, kinds present: {", ".join(kinds)} — all whitelisted')

print('==> whitelist covers every rendered kind and nothing else: OK')
PYEOF

echo "-- Gate 7/6: self-tests — planted forbidden patterns must fail"

# Plant 1: auto-delete enabled (prune: true)
plant_root="$TMP_DIR/plant-prune"
mkdir -p "$plant_root/infra/argocd" "$plant_root/.github/workflows"
cp "$ROOT_NATIVE/infra/argocd/agentflow-project.yaml" "$plant_root/infra/argocd/agentflow-project.yaml"
cp "$ROOT_NATIVE/infra/argocd/README.md" "$plant_root/infra/argocd/README.md"
cp "$ROOT_NATIVE/.github/workflows/security.yml" "$plant_root/.github/workflows/security.yml"
cp "$ROOT_NATIVE/infra/argocd/agentflow-local.yaml" "$plant_root/infra/argocd/agentflow-local.yaml"
python3 - "$plant_root/infra/argocd/agentflow-local.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p).read()
text = text.replace('prune: false', 'prune: true')
assert 'prune: true' in text
open(p, 'w').write(text)
PYEOF
if run_checks "$plant_root" >/dev/null 2>&1; then
  fail "Gate self-test 1: the checker PASSED with a planted prune: true — a gate that cannot fail is not a gate"
fi
log "  OK: planted prune: true is rejected"

# Plant 2: float-on-branch targetRevision
plant_root="$TMP_DIR/plant-branch"
mkdir -p "$plant_root/infra/argocd" "$plant_root/.github/workflows"
cp "$ROOT_NATIVE/infra/argocd/agentflow-project.yaml" "$plant_root/infra/argocd/agentflow-project.yaml"
cp "$ROOT_NATIVE/infra/argocd/README.md" "$plant_root/infra/argocd/README.md"
cp "$ROOT_NATIVE/.github/workflows/security.yml" "$plant_root/.github/workflows/security.yml"
cp "$ROOT_NATIVE/infra/argocd/agentflow-local.yaml" "$plant_root/infra/argocd/agentflow-local.yaml"
python3 - "$plant_root/infra/argocd/agentflow-local.yaml" <<'PYEOF'
import re
import sys
p = sys.argv[1]
text = open(p).read()
text = re.sub(r'targetRevision:\s*"[0-9a-f]{40}"', 'targetRevision: main', text)
assert 'targetRevision: main' in text
open(p, 'w').write(text)
PYEOF
if run_checks "$plant_root" >/dev/null 2>&1; then
  fail "Gate self-test 2: the checker PASSED with targetRevision: main — a gate that cannot fail is not a gate"
fi
log "  OK: planted branch targetRevision is rejected"

# Plant 3: stateful kind in the whitelist
plant_root="$TMP_DIR/plant-stateful"
mkdir -p "$plant_root/infra/argocd" "$plant_root/.github/workflows"
cp "$ROOT_NATIVE/infra/argocd/agentflow-project.yaml" "$plant_root/infra/argocd/agentflow-project.yaml"
cp "$ROOT_NATIVE/infra/argocd/README.md" "$plant_root/infra/argocd/README.md"
cp "$ROOT_NATIVE/.github/workflows/security.yml" "$plant_root/.github/workflows/security.yml"
cp "$ROOT_NATIVE/infra/argocd/agentflow-local.yaml" "$plant_root/infra/argocd/agentflow-local.yaml"
python3 - "$plant_root/infra/argocd/agentflow-project.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p).read()
text = text.replace('\n  namespaceResourceWhitelist:',
                    '\n  namespaceResourceWhitelist:\n    - group: ""\n      kind: "PersistentVolumeClaim"', 1)
assert 'PersistentVolumeClaim' in text
open(p, 'w').write(text)
PYEOF
if run_checks "$plant_root" >/dev/null 2>&1; then
  fail "Gate self-test 3: the checker PASSED with a planted PersistentVolumeClaim in the whitelist — a gate that cannot fail is not a gate"
fi
log "  OK: planted PersistentVolumeClaim in the whitelist is rejected"

echo
echo "==> ARGO CD GITOPS GATE: PASS"
