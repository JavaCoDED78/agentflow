#!/usr/bin/env bash
#
# Strimzi Kafka Operator gate (S15-36).
#
# Asserts the acceptance criteria of S15-36 — the pinned Strimzi Kafka Operator
# renders exactly the documented shape, is installed from the pinned official
# chart into the dedicated strimzi-system namespace (never the app namespace),
# watches only the documented namespaces, is least-privilege (no cluster-admin,
# no admin aggregation), is internal-only and secret-free — and that the
# GitOps Application/project for the operator stage carry the same pins and
# safety contract:
#
#   1. Helm lint — the pinned chart (strimzi/strimzi-kafka-operator 1.3.1,
#      appVersion 1.3.1) with the repo's version-controlled values validates.
#   2. Pin consistency — the pulled chart's Chart.yaml reports version 1.3.1 and
#      appVersion 1.3.1 (the pin lives in this script, never floats).
#   3. Render shape — exactly one Deployment (1 replica, pinned image
#      quay.io/strimzi/operator:1.3.1, pinned resources 200m/384Mi + 1000m/
#      384Mi, non-root / drop-ALL / read-only rootfs / no privilege escalation /
#      seccomp RuntimeDefault, automounted token off, leader election on,
#      STRIMZI_NAMESPACE "agentflow-kafka,strimzi-system" — never "*", never
#      the app namespace), one ServiceAccount, one ConfigMap (log4j2, no
#      credential material), 7 ClusterRoles + 3 ClusterRoleBindings + 7
#      RoleBindings (least privilege, no admin aggregation, no cluster-admin,
#      nothing in the app namespace), 10 CRDs (9 kafka.strimzi.io incl.
#      kafkas/kafkanodepools/kafkatopics/kafkausers + 1 core.strimzi.io
#      strimzipodsets; v1 only — no v1beta) and nothing else — no Service /
#      Ingress / StatefulSet / PVC / Secret / Job / DaemonSet / PDB /
#      NetworkPolicy, no LoadBalancer/NodePort, no hostNetwork, no credential
#      material in the render.
#   4. GitOps manifests — infra/argocd/kafka-operator-app.yaml +
#      kafka-operator-project.yaml: the chart source is pinned to 1.3.1 from the
#      official repo, the values source is a full 40-hex SHA that exists in the
#      repository, the release name is "strimzi", the sync-safety contract holds
#      (automated + selfHeal, prune EXPLICITLY false, allowEmpty false, only
#      CreateNamespace=true), the project is scoped to strimzi-system +
#      agentflow-kafka (never the app namespace), its whitelists carry exactly
#      the kinds the chart renders (no Secret, no stateful kind), and every
#      rendered kind is whitelisted.
#   5. Self-tests — planted tampering (an external LoadBalancer Service, a
#      Secret with private-key material, a cluster-admin binding in the render;
#      prune: true and an agentflow-local destination in the GitOps manifests)
#      must be REJECTED by the checker — a gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-strimzi-operator.sh
#   bash scripts/check-strimzi-operator.sh --help
set -uo pipefail

# The pin this gate asserts. Bump deliberately in the same change as the chart bump.
PINNED_CHART_VERSION="1.3.1"
PINNED_APP_VERSION="1.3.1"
# Official upstream helm repo — helm repo add strimzi https://strimzi.io/charts/
PINNED_REPO_URL="https://strimzi.io/charts/"
PINNED_NAME="strimzi-kafka-operator"
PINNED_RELEASE_NAME="strimzi"
PINNED_NAMESPACE="strimzi-system"
# The Kafka infrastructure namespace the operator watches (ADR-030 §1). The chart
# always appends the release namespace, so the effective STRIMZI_NAMESPACE is
# "agentflow-kafka,strimzi-system".
WATCH_NAMESPACE="agentflow-kafka"
# The app namespace must NEVER appear in the render (watch scope, RBAC, anything).
APP_NAMESPACE="agentflow-local"
# The local kind cluster runs Kubernetes 1.37.0 (infra/kind/kind-config.yaml) —
# Strimzi 1.3.1 requires >= 1.32. Pin the render to the local cluster's version.
PINNED_KUBE_VERSION="1.37.0"

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
VALUES="$ROOT_NATIVE/infra/kafka/operator/values.yaml"
OPERATOR_DIR="$ROOT_NATIVE/infra/kafka/operator"
# The GitOps manifests live with the other Argo CD applications (S15-52 moved them
# out of infra/kafka/operator/ into infra/argocd/).
ARGOCD_DIR="$ROOT_NATIVE/infra/argocd"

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

TMP_DIR="$(mktemp -d "$ROOT/.helm-strimzi-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

# --------------------------------------------------------------------------
# Checker 1 — render shape. One python process over a rendered manifest file.
# Self-tests pass a planted copy; the real gate passes the real render.
# --------------------------------------------------------------------------
run_render_checks() {
  python3 - "$1" "$WATCH_NAMESPACE" "$APP_NAMESPACE" "$PINNED_NAMESPACE" "$PINNED_RELEASE_NAME" <<'PYEOF' || return 1
import re, sys

render_path, watch_ns, app_ns, op_ns, release = sys.argv[1:6]
render = open(render_path, encoding='utf-8').read()
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
parsed = []
for src, body in docs:
    m = re.search(r'^kind: (\S+)', body, flags=re.MULTILINE)
    if m:
        parsed.append((m.group(1), src, body))

def die(msg):
    print('FAIL: %s' % msg, file=sys.stderr)
    sys.exit(1)

def of_kind(kind):
    return [b for k, s, b in parsed if k == kind]

def doc_name(body):
    m = re.search(r'^  name: (\S+)', body, flags=re.MULTILINE)
    return m.group(1) if m else None

deployments = of_kind('Deployment')
service_accounts = of_kind('ServiceAccount')
configmaps = of_kind('ConfigMap')
cluster_roles = of_kind('ClusterRole')
cluster_role_bindings = of_kind('ClusterRoleBinding')
role_bindings = of_kind('RoleBinding')
crds = of_kind('CustomResourceDefinition')

# --- exact shape: the seven kinds and nothing else ---
allowed_kinds = {'Deployment', 'ServiceAccount', 'ConfigMap', 'ClusterRole',
                 'ClusterRoleBinding', 'RoleBinding', 'CustomResourceDefinition'}
kinds_present = {k for k, s, b in parsed}
unexpected = kinds_present - allowed_kinds
if unexpected:
    die('the render carries unexpected kind(s): %s' % sorted(unexpected))
if len(deployments) != 1:
    die('expected exactly 1 Deployment, got %d' % len(deployments))
if len(service_accounts) != 1:
    die('expected exactly 1 ServiceAccount, got %d' % len(service_accounts))
if len(configmaps) != 1:
    die('expected exactly 1 ConfigMap (log4j2 config), got %d' % len(configmaps))
if len(cluster_roles) != 7:
    die('expected exactly 7 ClusterRoles, got %d' % len(cluster_roles))
if len(cluster_role_bindings) != 3:
    die('expected exactly 3 ClusterRoleBindings, got %d' % len(cluster_role_bindings))
if len(role_bindings) != 7:
    die('expected exactly 7 RoleBindings, got %d' % len(role_bindings))
if len(crds) != 10:
    die('expected exactly 10 CRDs (9 kafka.strimzi.io + 1 core.strimzi.io), got %d' % len(crds))

# --- Deployment ---
dep = deployments[0]
if doc_name(dep) != 'strimzi-cluster-operator':
    die('the Deployment is not strimzi-cluster-operator')
if ('namespace: %s' % op_ns) not in dep:
    die('the Deployment is not in the %s namespace' % op_ns)
if 'image: "quay.io/strimzi/operator:1.3.1"' not in dep \
   and 'image: quay.io/strimzi/operator:1.3.1' not in dep:
    die('Deployment does not carry the pinned image quay.io/strimzi/operator:1.3.1')
if 'replicas: 1' not in dep:
    die('Deployment is not exactly 1 replica')
if 'cpu: 200m' not in dep or 'memory: 384Mi' not in dep:
    die('Deployment requests do not carry the pinned values (200m/384Mi)')
if 'cpu: 1000m' not in dep:
    die('Deployment limits do not carry the pinned cpu (1000m)')
if 'runAsNonRoot: true' not in dep:
    die('pod is not runAsNonRoot')
if 'readOnlyRootFilesystem: true' not in dep:
    die('container filesystem is not read-only')
if 'allowPrivilegeEscalation: false' not in dep:
    die('privilege escalation is not denied')
if '- ALL' not in dep:
    die('container does not drop every capability')
if 'type: RuntimeDefault' not in dep:
    die('seccomp profile is not RuntimeDefault')
if 'automountServiceAccountToken: false' not in dep:
    die('the service-account token is not projected-only (automount must be off)')
if 'hostNetwork: true' in dep:
    die('Deployment carries hostNetwork - the operator must not share the host network')
# Watch scope: STRIMZI_NAMESPACE must be the documented scoped list - never "*",
# never the app namespace.
m = re.search(r'- name: STRIMZI_NAMESPACE\s+value: "([^"]+)"', dep)
if not m:
    die('Deployment does not carry a STRIMZI_NAMESPACE env value')
scope = m.group(1)
expected_scope = '%s,%s' % (watch_ns, op_ns)
if scope != expected_scope:
    die('STRIMZI_NAMESPACE is %r - expected the scoped watch %r (chart appends the release namespace)' % (scope, expected_scope))
if scope == '*' or '*' in scope.split(','):
    die('STRIMZI_NAMESPACE watches all namespaces - ADR-030 rejects watchAnyNamespace')
if app_ns in dep:
    die('the app namespace %r appears in the Deployment - the operator must not watch it' % app_ns)
m = re.search(r'- name: STRIMZI_LEADER_ELECTION_ENABLED\s+value: "([^"]+)"', dep)
if not m or m.group(1) != 'true':
    die('STRIMZI_LEADER_ELECTION_ENABLED is not "true"')

# --- ServiceAccount + ConfigMap ---
if doc_name(service_accounts[0]) != 'strimzi-cluster-operator':
    die('the ServiceAccount is not strimzi-cluster-operator')
if doc_name(configmaps[0]) != 'strimzi-cluster-operator':
    die('the ConfigMap is not strimzi-cluster-operator')
if re.search(r'\b(password|secret|credential|key|cert)\b', configmaps[0], flags=re.IGNORECASE):
    die('the ConfigMap carries forbidden credential-bearing material')

# --- CRDs: the four the plan names + strimzipodsets, v1 only ---
crd_names = sorted(filter(None, (doc_name(c) for c in crds)))
kafka_crds = [n for n in crd_names if n.endswith('.kafka.strimzi.io')]
core_crds = [n for n in crd_names if n.endswith('.core.strimzi.io')]
if len(kafka_crds) != 9 or len(core_crds) != 1:
    die('CRD groups are wrong: %d kafka.strimzi.io + %d core.strimzi.io (expected 9 + 1)' % (len(kafka_crds), len(core_crds)))
for required in ('kafkas.kafka.strimzi.io', 'kafkanodepools.kafka.strimzi.io',
                 'kafkatopics.kafka.strimzi.io', 'kafkausers.kafka.strimzi.io',
                 'strimzipodsets.core.strimzi.io'):
    if required not in crd_names:
        die('CRD %s is missing - the plan names it as an acceptance check' % required)
for crd in crds:
    versions = re.findall(r'^    - name: (v\S+)\n', crd, flags=re.MULTILINE)
    if versions != ['v1']:
        die('a CRD serves versions %s - 1.3.1 must serve v1 only (no v1beta)' % versions)
    if 'v1beta' in crd:
        die('a CRD references v1beta - 1.3.1 CRDs are v1-only')

# --- RBAC: least privilege (ADR-030 §3) ---
expected_cr_roles = {
    'strimzi-cluster-operator-namespaced', 'strimzi-cluster-operator-global',
    'strimzi-cluster-operator-leader-election', 'strimzi-cluster-operator-watched',
    'strimzi-kafka-broker', 'strimzi-entity-operator', 'strimzi-kafka-client',
}
actual_cr_roles = {doc_name(r) for r in cluster_roles}
if actual_cr_roles != expected_cr_roles:
    die('ClusterRole names are %s - expected %s' % (sorted(actual_cr_roles), sorted(expected_cr_roles)))
expected_crb_names = {
    'strimzi-cluster-operator',
    'strimzi-cluster-operator-kafka-broker-delegation',
    'strimzi-cluster-operator-kafka-client-delegation',
}
actual_crb_names = {doc_name(b) for b in cluster_role_bindings}
if actual_crb_names != expected_crb_names:
    die('ClusterRoleBinding names are %s - expected %s' % (sorted(actual_crb_names), sorted(expected_crb_names)))
for body in cluster_roles + cluster_role_bindings:
    if 'aggregateTo' in body or 'aggregate-to' in body:
        die('a ClusterRole aggregates to a user-facing role - least privilege violated')
expected_rb_names = {
    'strimzi-cluster-operator': 2,                      # namespaced role, both watch namespaces
    'strimzi-cluster-operator-leader-election': 1,     # leader election, release namespace only
    'strimzi-cluster-operator-watched': 2,             # watched CRs, both watch namespaces
    'strimzi-cluster-operator-entity-operator-delegation': 2,  # entity-operator delegation
}
actual_rb = {}
for rb in role_bindings:
    name = doc_name(rb)
    ns = re.search(r'^  namespace: (\S+)', rb, flags=re.MULTILINE)
    actual_rb[name] = actual_rb.get(name, 0) + 1
    if ns and ns.group(1) == app_ns:
        die('a RoleBinding exists in the app namespace %r - the operator must hold no app-namespace permission' % app_ns)
if actual_rb != expected_rb_names:
    die('RoleBinding names/counts are %s - expected %s' % (actual_rb, expected_rb_names))
# Every ClusterRoleBinding must bind the operator ServiceAccount, never cluster-admin.
for binding in cluster_role_bindings:
    if 'strimzi-cluster-operator' not in binding:
        die('a ClusterRoleBinding does not reference the operator ServiceAccount')
if 'cluster-admin' in render:
    die('the render references cluster-admin - least privilege violated')

# --- The app namespace must not appear anywhere in the render ---
if app_ns in render:
    die('the app namespace %r appears in the render - watch scope or RBAC leaked into it' % app_ns)

# --- Forbidden kinds, external exposure and credential material ---
# Line-anchored: 'kind: Service' must not match 'kind: ServiceAccount', and CRD
# schemas legitimately carry the words 'service'/'secret' in descriptions.
for bad in ('kind: Service', 'kind: Secret', 'kind: Job', 'kind: CronJob',
            'kind: DaemonSet', 'kind: StatefulSet', 'kind: PersistentVolumeClaim',
            'kind: Ingress', 'kind: PodDisruptionBudget', 'kind: NetworkPolicy'):
    if re.search(r'^%s\s*$' % re.escape(bad), render, flags=re.MULTILINE):
        die('the render carries forbidden material %r' % bad)
for bad in ('type: LoadBalancer', 'type: NodePort', 'hostNetwork: true',
            'BEGIN PRIVATE', '.pem', 'hunter2', 'requirepass'):
    if bad.lower() in render.lower():
        die('the render carries forbidden material %r' % bad)

print('==> one Deployment (1 replica, pinned image, bounded resources, non-root, scoped watch, leader election), one SA, one ConfigMap (clean), 7 ClusterRoles + 3 ClusterRoleBindings + 7 RoleBindings (least privilege, no cluster-admin), 10 v1-only CRDs: OK')
PYEOF
}

# --------------------------------------------------------------------------
# Checker 2 — GitOps manifests. One python process over the Application +
# AppProject, the render (coverage) and the git repository (SHA existence).
# Self-tests pass a planted manifest dir; the real gate passes the real one.
# --------------------------------------------------------------------------
run_gitops_checks() {
  python3 - "$1" "$2" "$3" <<'PYEOF' || return 1
import re, subprocess, sys

manifest_dir, render_path, git_root = sys.argv[1:4]

import yaml

def die(msg):
    print('FAIL: %s' % msg, file=sys.stderr)
    sys.exit(1)

def read_one(path):
    with open(path, encoding='utf-8') as f:
        docs = [d for d in yaml.safe_load_all(f) if d]
    if len(docs) != 1:
        die('%s: expected exactly one YAML document, got %d' % (path, len(docs)))
    return docs[0]

app = read_one(manifest_dir + '/kafka-operator-app.yaml')
proj = read_one(manifest_dir + '/kafka-operator-project.yaml')

REPO_URL = 'https://github.com/JavaCoDED78/agentflow.git'
CHART_REPO = 'https://strimzi.io/charts/'
CHART_NAME = 'strimzi-kafka-operator'
CHART_VERSION = '1.3.1'
RELEASE_NAME = 'strimzi'
OP_NS = 'strimzi-system'
WATCH_NS = 'agentflow-kafka'
APP_NS = 'agentflow-local'

# --- Application shape ---
if app.get('apiVersion') != 'argoproj.io/v1alpha1' or app.get('kind') != 'Application':
    die('kafka-operator-app.yaml must be an argoproj.io/v1alpha1 Application')
if app.get('metadata', {}).get('name') != 'agentflow-kafka-operator':
    die('Application metadata.name must be agentflow-kafka-operator')
if app.get('metadata', {}).get('namespace') != 'argocd':
    die('Application metadata.namespace must be argocd (applications live with Argo CD)')
if app.get('spec', {}).get('project') != 'agentflow-kafka-operator':
    die('Application spec.project must be agentflow-kafka-operator (the dedicated project)')

sources = app.get('spec', {}).get('sources') or []
if len(sources) != 2:
    die('the Application must carry exactly 2 sources (chart + values), got %d' % len(sources))
helm_src = next((s for s in sources if s.get('chart') or s.get('helm')), None)
git_src = next((s for s in sources if s.get('ref')), None)
if not helm_src or not git_src:
    die('the Application must carry one chart source and one ref\'d values source')

# --- Chart source pinning ---
if helm_src.get('repoURL') != CHART_REPO:
    die('chart source repoURL must be the official %s' % CHART_REPO)
if helm_src.get('chart') != CHART_NAME:
    die('chart source chart must be %s' % CHART_NAME)
rev = str(helm_src.get('targetRevision') or '')
if rev != CHART_VERSION:
    die('chart source targetRevision must be the pinned chart version %r (got %r) - never latest, never a floating revision' % (CHART_VERSION, rev))
helm = helm_src.get('helm') or {}
if helm.get('releaseName') != RELEASE_NAME:
    die('helm.releaseName must be %r (keeps the rendered names identical to the render gates)' % RELEASE_NAME)
vf = helm.get('valueFiles') or []
if vf != ['$values/values.yaml']:
    die('helm.valueFiles must be exactly [$values/values.yaml] (got %r)' % (vf,))

# --- Values source pinning ---
if git_src.get('repoURL') != REPO_URL:
    die('values source repoURL must be the canonical repo')
git_rev = str(git_src.get('targetRevision') or '')
if not re.fullmatch(r'[0-9a-f]{40}', git_rev):
    die('values source targetRevision must be a full 40-hex SHA (got %r) - never a branch, tag or HEAD' % git_rev)
if git_src.get('path') != 'infra/kafka/operator':
    die('values source path must be infra/kafka/operator')
if git_src.get('ref') != 'values':
    die('values source ref must be "values" (the $values reference the helm source uses)')
res = subprocess.run(['git', 'cat-file', '-t', git_rev], capture_output=True, text=True, cwd=git_root)
if res.returncode != 0 or res.stdout.strip() != 'commit':
    die('values source targetRevision %s is not a commit in this repository' % git_rev)

# --- Destination + sync safety ---
dest = app.get('spec', {}).get('destination', {})
if dest.get('server') != 'https://kubernetes.default.svc':
    die('destination.server must be https://kubernetes.default.svc (the in-cluster API server)')
if dest.get('namespace') != OP_NS:
    die('destination.namespace must be %s (the dedicated operator namespace)' % OP_NS)
sync = app.get('spec', {}).get('syncPolicy', {})
auto = sync.get('automated')
if not isinstance(auto, dict) or auto.get('enabled') is not True:
    die('syncPolicy.automated.enabled must be true')
if auto.get('selfHeal') is not True:
    die('syncPolicy.automated.selfHeal must be true')
if auto.get('prune') is not False:
    die('syncPolicy.automated.prune must be EXPLICITLY false - never auto-delete (CRDs/RBAC/Kafka stage protection)')
if auto.get('allowEmpty') is not False:
    die('syncPolicy.automated.allowEmpty must be false')
so = sync.get('syncOptions') or []
if so != ['CreateNamespace=true']:
    die('syncPolicy.syncOptions must be exactly [CreateNamespace=true] (got %r)' % (so,))

# --- Project scoping ---
if proj.get('apiVersion') != 'argoproj.io/v1alpha1' or proj.get('kind') != 'AppProject':
    die('kafka-operator-project.yaml must be an argoproj.io/v1alpha1 AppProject')
if proj.get('metadata', {}).get('name') != 'agentflow-kafka-operator':
    die('AppProject metadata.name must be agentflow-kafka-operator')
if proj.get('metadata', {}).get('namespace') != 'argocd':
    die('AppProject metadata.namespace must be argocd')
pspec = proj.get('spec', {})
src_repos = sorted(pspec.get('sourceRepos') or [])
if src_repos != sorted([CHART_REPO, REPO_URL]):
    die('project sourceRepos must be exactly the chart repo + the canonical repo (got %r)' % (src_repos,))
dests = {(d.get('server'), d.get('namespace')) for d in (pspec.get('destinations') or [])}
expected_dests = {('https://kubernetes.default.svc', OP_NS), ('https://kubernetes.default.svc', WATCH_NS)}
if dests != expected_dests:
    die('project destinations must be exactly %s + %s (got %r) - never the app namespace %r' % (OP_NS, WATCH_NS, sorted(dests), APP_NS))
cw = {(c.get('group', ''), c.get('kind')) for c in (pspec.get('clusterResourceWhitelist') or [])}
expected_cw = {('', 'Namespace'), ('apiextensions.k8s.io', 'CustomResourceDefinition'),
               ('rbac.authorization.k8s.io', 'ClusterRole'), ('rbac.authorization.k8s.io', 'ClusterRoleBinding')}
if cw != expected_cw:
    die('clusterResourceWhitelist must be exactly %s (got %r)' % (sorted(expected_cw), sorted(cw)))
nw = {(e.get('group', ''), e.get('kind')) for e in (pspec.get('namespaceResourceWhitelist') or [])}
expected_nw = {('', 'ConfigMap'), ('', 'ServiceAccount'), ('apps', 'Deployment'),
               ('rbac.authorization.k8s.io', 'RoleBinding')}
if nw != expected_nw:
    die('namespaceResourceWhitelist must be exactly %s (got %r)' % (sorted(expected_nw), sorted(nw)))
if any(k == 'Secret' for _, k in cw | nw):
    die('the project whitelists a Secret kind - secrets are never rendered by this stage')

# --- Render coverage: every rendered kind is whitelisted ---
render = open(render_path, encoding='utf-8').read()
kinds = set(re.findall(r'^kind: (\S+)$', render, flags=re.MULTILINE))
cluster_kinds = {'CustomResourceDefinition', 'ClusterRole', 'ClusterRoleBinding'}
ns_kinds = kinds - cluster_kinds
missing_ns = ns_kinds - {k for _, k in nw}
missing_cw = (cluster_kinds & kinds) - {k for _, k in cw}
if missing_ns or missing_cw:
    die('render carries kind(s) not whitelisted by the project: ns=%r cluster=%r' % (sorted(missing_ns), sorted(missing_cw)))

# --- Credential hygiene in the manifests ---
for name in ('kafka-operator-app.yaml', 'kafka-operator-project.yaml'):
    text = open(manifest_dir + '/' + name, encoding='utf-8').read()
    if re.search(r'BEGIN [A-Z ]*PRIVATE KEY', text):
        die('%s carries PEM material' % name)
    if 'cluster-admin' in text:
        die('%s references cluster-admin - least privilege violated' % name)

print('==> GitOps manifests: chart pinned 1.3.1, values pinned to an existing SHA, release name + sync safety + project scoping + render coverage + credential hygiene: OK')
PYEOF
}

echo "strimzi-operator-gate (S15-36)"

log "-- Gate 1/5: helm repo update + pull the pinned chart"
helm repo list 2>/dev/null | grep -qE '^strimzi\s' \
  || helm repo add strimzi "$PINNED_REPO_URL" \
  || die "helm repo add strimzi failed — inspect the network/repository and retry"
helm repo update strimzi >/dev/null 2>&1 \
  || die "helm repo update strimzi failed — inspect the network/repository and retry"

helm pull "strimzi/${PINNED_NAME}" --version "${PINNED_CHART_VERSION}" -d "$(native "$TMP_DIR")" \
  >/dev/null 2>&1 || die "helm pull failed for pinned chart ${PINNED_NAME} ${PINNED_CHART_VERSION} — inspect the chart repository and retry"
# The official repo ships the tarball as strimzi-kafka-operator-helm-3-chart-<version>.tgz.
CHART_TGZ="$(native "$TMP_DIR")/${PINNED_NAME}-helm-3-chart-${PINNED_CHART_VERSION}.tgz"
[ -f "$CHART_TGZ" ] || die "pulled tarball not found at $CHART_TGZ — the chart repository layout changed"
CHART_DIR="$(native "$TMP_DIR")/${PINNED_NAME}"
(cd "$(native "$TMP_DIR")" && tar -xzf "${PINNED_NAME}-helm-3-chart-${PINNED_CHART_VERSION}.tgz") \
  || die "chart tarball extraction failed"

log "-- Gate 2/5: pin consistency — the pulled chart reports the pinned version"
CHART_VERSION="$(grep -E '^version:' "$CHART_DIR/Chart.yaml" | head -1 | sed -E 's/version: *//' | tr -d '\"')"
APP_VERSION="$(grep -E '^appVersion:' "$CHART_DIR/Chart.yaml" | head -1 | sed -E 's/appVersion: *//' | tr -d '\"')"
log "  chart version: $CHART_VERSION (pinned $PINNED_CHART_VERSION)"
log "  appVersion:    $APP_VERSION (pinned $PINNED_APP_VERSION)"
[ "$CHART_VERSION" = "$PINNED_CHART_VERSION" ] \
  || fail "pulled chart version $CHART_VERSION != pinned $PINNED_CHART_VERSION — the pin is not what the gate asserts"
[ "$APP_VERSION" = "$PINNED_APP_VERSION" ] \
  || fail "pulled chart appVersion $APP_VERSION != pinned $PINNED_APP_VERSION — the operator image pin drifts"

log "-- Gate 3/5: helm lint + render with the version-controlled values"
helm lint "$CHART_DIR" -f "$(native "$VALUES")" >/dev/null \
  || fail "helm lint failed (pinned chart + repo values) — the strimzi values do not validate"

RENDER="$(native "$TMP_DIR")/rendered.yaml"
helm template "$PINNED_RELEASE_NAME" "$CHART_DIR" \
  -f "$(native "$VALUES")" \
  --namespace "$PINNED_NAMESPACE" \
  --kube-version "$PINNED_KUBE_VERSION" \
  --include-crds > "$RENDER" 2>&1 \
  || die "helm template failed — the pinned chart does not render with the repo values"

run_render_checks "$RENDER" || fail "Gate 3: render shape check failed"

log "-- Gate 4/5: GitOps manifests — pins, sync safety, project scoping, render coverage"
run_gitops_checks "$ARGOCD_DIR" "$RENDER" "$ROOT_NATIVE" \
  || fail "Gate 4: GitOps manifest check failed"

log "-- Gate 5/5: self-tests — planted tampering must FAIL"

plant_and_expect_rejection() {
  # $1 = plant file, $2 = description, $3 = checker function, $4... = checker args
  local plant="$1" desc="$2" checker="$3"; shift 3
  if "$checker" "$@" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

# 5a. Plant an external LoadBalancer Service in the render.
PLANT_RENDER="$(native "$TMP_DIR")/plant-loadbalancer.yaml"
cp "$RENDER" "$PLANT_RENDER"
python3 - "$PLANT_RENDER" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
text += ('\n---\n# Source: plant/test.yaml\napiVersion: v1\nkind: Service\n'
         'metadata:\n  name: plant\nspec:\n  type: LoadBalancer\n')
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT_RENDER" "LoadBalancer Service (external exposure)" run_render_checks "$PLANT_RENDER" "$WATCH_NAMESPACE" "$APP_NAMESPACE" "$PINNED_NAMESPACE" "$PINNED_RELEASE_NAME"

# 5b. Plant credential material (a Secret + private key) in the render.
PLANT_RENDER="$(native "$TMP_DIR")/plant-secret.yaml"
cp "$RENDER" "$PLANT_RENDER"
python3 - "$PLANT_RENDER" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
text += ('\n---\n# Source: plant/test.yaml\napiVersion: v1\nkind: Secret\n'
         'metadata:\n  name: plant\ndata:\n  tls.key: BEGIN PRIVATE KEY\n')
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT_RENDER" "Secret with private-key material" run_render_checks "$PLANT_RENDER" "$WATCH_NAMESPACE" "$APP_NAMESPACE" "$PINNED_NAMESPACE" "$PINNED_RELEASE_NAME"

# 5c. Plant a cluster-admin ClusterRoleBinding in the render.
PLANT_RENDER="$(native "$TMP_DIR")/plant-cluster-admin.yaml"
cp "$RENDER" "$PLANT_RENDER"
python3 - "$PLANT_RENDER" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
text += ('\n---\n# Source: plant/test.yaml\napiVersion: rbac.authorization.k8s.io/v1\n'
         'kind: ClusterRoleBinding\nmetadata:\n  name: plant\n'
         'roleRef:\n  apiGroup: rbac.authorization.k8s.io\n  kind: ClusterRole\n  name: cluster-admin\n'
         'subjects:\n  - kind: ServiceAccount\n    name: plant\n    namespace: strimzi-system\n')
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT_RENDER" "cluster-admin ClusterRoleBinding" run_render_checks "$PLANT_RENDER" "$WATCH_NAMESPACE" "$APP_NAMESPACE" "$PINNED_NAMESPACE" "$PINNED_RELEASE_NAME"

# 5d. Plant prune: true in the GitOps Application.
PLANT_DIR="$(native "$TMP_DIR")/plant-prune"
mkdir -p "$PLANT_DIR"
cp "$ARGOCD_DIR/kafka-operator-app.yaml" "$PLANT_DIR/kafka-operator-app.yaml"
cp "$ARGOCD_DIR/kafka-operator-project.yaml" "$PLANT_DIR/kafka-operator-project.yaml"
python3 - "$PLANT_DIR/kafka-operator-app.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
# Target the YAML FIELD line (6-space indent), not the header comment prose.
old = '      prune: false\n'
assert text.count(old) == 1, 'plant: expected exactly one prune field line'
text = text.replace(old, '      prune: true\n', 1)
assert '      prune: true\n' in text, 'plant: expected the prune field to flip'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT_DIR" "prune: true in the Application" run_gitops_checks "$PLANT_DIR" "$RENDER" "$ROOT_NATIVE"

# 5e. Plant the app namespace as a project destination.
PLANT_DIR="$(native "$TMP_DIR")/plant-app-ns"
mkdir -p "$PLANT_DIR"
cp "$ARGOCD_DIR/kafka-operator-app.yaml" "$PLANT_DIR/kafka-operator-app.yaml"
cp "$ARGOCD_DIR/kafka-operator-project.yaml" "$PLANT_DIR/kafka-operator-project.yaml"
python3 - "$PLANT_DIR/kafka-operator-project.yaml" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
text = text.replace('      namespace: "agentflow-kafka"',
                    '      namespace: "agentflow-kafka"\n    - server: "https://kubernetes.default.svc"\n      namespace: "agentflow-local"', 1)
assert 'agentflow-local' in text, 'plant: expected the app namespace destination'
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$PLANT_DIR" "agentflow-local project destination" run_gitops_checks "$PLANT_DIR" "$RENDER" "$ROOT_NATIVE"

echo
echo "==> STRIMZI OPERATOR GATE: PASS"
log "pinned chart ${PINNED_CHART_VERSION} (app ${PINNED_APP_VERSION}), kind v${PINNED_KUBE_VERSION} render"
log "one Deployment (pinned image, bounded resources, non-root, scoped watch, leader election), one SA, one ConfigMap, 7 ClusterRoles + 3 ClusterRoleBindings + 7 RoleBindings (least privilege), 10 v1-only CRDs"
log "GitOps manifests: chart pinned 1.3.1, values pinned to an existing SHA, prune explicitly false, project scoped to strimzi-system + agentflow-kafka"
log "no credential material, no Service / Ingress / LoadBalancer / NodePort / hostNetwork / StatefulSet / PVC / Secret / Job / DaemonSet / PDB / NetworkPolicy in the render"
log "self-tests reject planted external exposure, planted credential material, planted cluster-admin, planted prune and planted app-namespace destination"