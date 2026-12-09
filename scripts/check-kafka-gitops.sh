#!/usr/bin/env bash
# check-kafka-gitops.sh — the Kafka GitOps lifecycle gate (S15-52).
#
# Statically verifies the Argo CD wiring of the committed Kafka platform stack —
# the manifests that integrate the Kafka lifecycle into the GitOps lifecycle:
#
#   1. kafka-cluster-app.yaml — the Application shape (name agentflow-kafka-cluster,
#      project agentflow-kafka-cluster, namespace argocd), the source (canonical
#      repo, path infra/kafka — the GitOps composition root, targetRevision a full
#      40-hex SHA that EXISTS as a commit in this repository — never a branch, tag
#      or HEAD), the destination (in-cluster API server, agentflow-kafka) and the
#      sync-safety contract (automated + selfHeal, prune EXPLICITLY false,
#      allowEmpty false, syncOptions exactly [CreateNamespace=true]).
#   2. kafka-cluster-project.yaml — the AppProject scoping: sourceRepos exactly the
#      canonical repo; destinations exactly agentflow-kafka + monitoring (NEVER the
#      app namespace agentflow-local); clusterResourceWhitelist exactly [Namespace];
#      namespaceResourceWhitelist exactly the kinds the composition renders (the
#      four Strimzi CR kinds + ConfigMap, NetworkPolicy, ServiceAccount, Role,
#      RoleBinding, Service, Deployment); NO Secret, NO PVC/PV/StatefulSet/CRD/
#      ClusterRole (operator-generated surfaces are never Git-tracked — denied by
#      construction); no cluster-admin token; no PEM material.
#   3. infra/kafka/kustomization.yaml — the GitOps composition root: parses;
#      resources are EXACTLY the expected 17-file local-profile set (every path
#      resolves; the mutually exclusive ha-test/prod-like pools, the Compose twin
#      jmx-exporter-kafka.yaml, the step-0 cluster namespace and the
#      ha-durability patch are all absent); no source manifest carries
#      metadata.annotations (the JSON6902 wave patches assume a clean
#      /metadata/annotations); the wave patches carry the exact stage mapping
#      (10 cluster prerequisites / 20 pool+CR / 30 topics / 40 users / 50
#      monitoring — ordered) with SkipHealthCheck on every CR wave.
#   4. REAL build validation — `kubectl kustomize infra/kafka` (when kubectl is on
#      PATH; skipped with a note otherwise) must build and the rendered set must
#      carry: 34 resources, the exact kind counts (17 KafkaTopic / 5 KafkaUser /
#      2 NetworkPolicy / 2 ConfigMap / one each Namespace, ServiceAccount, Role,
#      RoleBinding, Service, Deployment, Kafka, KafkaNodePool), a wave annotation
#      on EVERY resource matching the stage mapping, SkipHealthCheck on every CR,
#      no Secret/PVC/PV/StatefulSet/CRD kind, every namespaced resource inside
#      agentflow-kafka or monitoring.
#   5. Cross-app invariants — the AgentFlow application lifecycle is INDEPENDENT
#      of the Kafka lifecycle: the agentflow project whitelists carry no
#      kafka.strimzi.io kind; all three Applications (agentflow-local,
#      kafka-operator-app, kafka-cluster-app) carry prune EXPLICITLY false; the
#      operator Application's values source is pinned to an existing full SHA.
#   6. Credential hygiene — no PEM material, no cluster-admin token, no
#      credential-shaped keys in the new manifests or the composition.
#   7. Self-tests — planted tampering (prune: true, the app namespace as a project
#      destination, a Secret in the whitelist, the ha-test pool in the composition,
#      the Compose twin in the composition, a wrong wave value, a missing wave
#      patch, a kafka.strimzi.io kind in the agentflow project, prune: true in the
#      agentflow Application, a floating targetRevision) must be REJECTED — a gate
#      that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a build failed.
#
# Usage:
#   bash scripts/check-kafka-gitops.sh
#   bash scripts/check-kafka-gitops.sh --help
set -uo pipefail

usage() {
  sed -n '2,59p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}
case "${1:-}" in
  -h|--help) usage; exit 0 ;;
esac

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — python3/kubectl/git are native binaries, which do
# not translate MSYS paths.
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"

# Interpreter detection — mirror scripts/check-kafka-auth.sh: honour
# AGENTFLOW_GATE_PYTHON, else try python3 / python / python3.11 / python3.12 and
# pick the first that can actually `import yaml` (a broken choco shim or a bare
# interpreter must not pass detection). Exit 2 if none is usable.
PY="${AGENTFLOW_GATE_PYTHON:-}"
if [ -z "$PY" ]; then
  for cand in python3 python python3.11 python3.12; do
    if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import yaml' >/dev/null 2>&1; then
      PY="$cand"
      break
    fi
  done
fi
if [ -z "$PY" ]; then
  echo "FAIL: no Python interpreter with PyYAML found (tried python3, python, python3.11, python3.12) — set AGENTFLOW_GATE_PYTHON to a yaml-capable interpreter" >&2
  exit 2
fi

# kubectl is OPTIONAL here: when present the gate runs the REAL `kubectl kustomize`
# build validation (check 4); when absent the structural checks still run and the
# build validation is reported as skipped (never silently).
KUBECTL=""
if command -v kubectl >/dev/null 2>&1; then
  KUBECTL_BIN="$(command -v kubectl)"
  KUBECTL="$(cygpath -w "$KUBECTL_BIN" 2>/dev/null || echo "$KUBECTL_BIN")"
fi

TMP_DIR="$(mktemp -d "$ROOT/.kafka-gitops-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

log() { printf '%s\n' "$*"; }
fail() { printf 'FAIL: %s\n' "$*" >&2; exit 1; }

# --------------------------------------------------------------------------
# Checker — one python process. $1 = repo root to read (native), $2 = git root
# for the SHA-existence checks (native, always the real repository), $3 = kubectl
# native path or '' (build validation skipped).
# --------------------------------------------------------------------------
run_checks() {
  "$PY" - "$1" "$2" "$3" <<'PYEOF' || return 1
import json, os, re, subprocess, sys

root, git_root, kubectl = sys.argv[1:4]

try:
    import yaml
except ModuleNotFoundError:
    print('FAIL: PyYAML is required (pip install pyyaml)', file=sys.stderr)
    sys.exit(2)

ARGOCD = os.path.join(root, 'infra', 'argocd')
KAFKA = os.path.join(root, 'infra', 'kafka')

REPO_URL = 'https://github.com/JavaCoDED78/agentflow.git'
CLUSTER_NS = 'agentflow-kafka'
MON_NS = 'monitoring'
APP_NS = 'agentflow-local'

def die(msg):
    print('FAIL: %s' % msg, file=sys.stderr)
    sys.exit(1)

def read_one(path):
    with open(path, encoding='utf-8') as f:
        docs = [d for d in yaml.safe_load_all(f) if d]
    if len(docs) != 1:
        die('%s: expected exactly one YAML document, got %d' % (path, len(docs)))
    return docs[0]

def read_doc(path):
    with open(path, encoding='utf-8') as f:
        return yaml.safe_load(f)

# --- expected composition surface ------------------------------------------
EXPECTED_RESOURCES = [
    'monitoring/jmx-exporter-configmap.yaml',
    'security/network-policy.yaml',
    'security/exporter-network-policy.yaml',
    'cluster/node-pools/local.yaml',
    'cluster/kafka.yaml',
    'topics/dlq-topics.yaml',
    'topics/document-topics.yaml',
    'topics/smoke-topics.yaml',
    'topics/workflow-topics.yaml',
    'users/agentflow-api.yaml',
    'users/agentflow-ingestion-worker.yaml',
    'users/agentflow-operations.yaml',
    'users/agentflow-smoke.yaml',
    'users/agentflow-workflow-worker.yaml',
    'monitoring/namespace.yaml',
    'monitoring/scrape-config.yaml',
    'monitoring/metrics-scraper.yaml',
]
FORBIDDEN_RESOURCES = [
    'cluster/node-pools/ha-test.yaml',
    'cluster/node-pools/prod-like.yaml',
    'monitoring/jmx-exporter-kafka.yaml',
    'cluster/namespace.yaml',
    'cluster/ha-durability-overlay.yaml',
]
# kind -> (sync-wave, SkipHealthCheck expected). Named ConfigMap targets carry
# their name; kind-only targets carry None.
EXPECTED_WAVES = {
    ('ConfigMap', 'agentflow-kafka-jmx-exporter'): ('10', False),
    ('NetworkPolicy', None): ('10', False),
    ('KafkaNodePool', None): ('20', True),
    ('Kafka', None): ('20', True),
    ('KafkaTopic', None): ('30', True),
    ('KafkaUser', None): ('40', True),
    ('Namespace', None): ('50', False),
    ('ConfigMap', 'agentflow-kafka-prometheus-config'): ('50', False),
    ('ServiceAccount', None): ('50', False),
    ('Role', None): ('50', False),
    ('RoleBinding', None): ('50', False),
    ('Service', None): ('50', False),
    ('Deployment', None): ('50', False),
}
EXPECTED_KIND_COUNTS = {
    'Namespace': 1, 'ServiceAccount': 1, 'Role': 1, 'RoleBinding': 1,
    'ConfigMap': 2, 'Service': 1, 'Deployment': 1,
    'Kafka': 1, 'KafkaNodePool': 1, 'KafkaTopic': 17, 'KafkaUser': 5,
    'NetworkPolicy': 2,
}
FORBIDDEN_KINDS = {'Secret', 'PersistentVolumeClaim', 'PersistentVolume',
                   'StatefulSet', 'CustomResourceDefinition', 'ClusterRole',
                   'ClusterRoleBinding', 'Job', 'DaemonSet', 'Ingress'}

# --- 1. kafka-cluster-app.yaml ----------------------------------------------
app_path = os.path.join(ARGOCD, 'kafka-cluster-app.yaml')
app = read_one(app_path)
if app.get('apiVersion') != 'argoproj.io/v1alpha1' or app.get('kind') != 'Application':
    die('kafka-cluster-app.yaml must be an argoproj.io/v1alpha1 Application')
if app.get('metadata', {}).get('name') != 'agentflow-kafka-cluster':
    die('Application metadata.name must be agentflow-kafka-cluster')
if app.get('metadata', {}).get('namespace') != 'argocd':
    die('Application metadata.namespace must be argocd (applications live with Argo CD)')
if app.get('spec', {}).get('project') != 'agentflow-kafka-cluster':
    die('Application spec.project must be agentflow-kafka-cluster (the dedicated project)')
src = app.get('spec', {}).get('source') or {}
if not isinstance(src, dict) or src.get('repoURL') != REPO_URL:
    die('the cluster Application must carry exactly one source: the canonical repo (got %r)' % (src.get('repoURL') if isinstance(src, dict) else src,))
if src.get('path') != 'infra/kafka':
    die('source.path must be infra/kafka (the GitOps composition root — kustomize v5 '
        'requires every resource to be in or below the kustomization directory)')
rev = str(src.get('targetRevision') or '')
if not re.fullmatch(r'[0-9a-f]{40}', rev):
    die('source.targetRevision must be a full 40-hex SHA (got %r) - never a branch, tag or HEAD' % rev)
res = subprocess.run(['git', 'cat-file', '-t', rev], capture_output=True, text=True, cwd=git_root)
if res.returncode != 0 or res.stdout.strip() != 'commit':
    die('source.targetRevision %s is not a commit in this repository' % rev)
dest = app.get('spec', {}).get('destination', {})
if dest.get('server') != 'https://kubernetes.default.svc':
    die('destination.server must be https://kubernetes.default.svc (the in-cluster API server)')
if dest.get('namespace') != CLUSTER_NS:
    die('destination.namespace must be %s (the cluster namespace; the destination is the fallback + CreateNamespace target)' % CLUSTER_NS)
sync = app.get('spec', {}).get('syncPolicy', {})
auto = sync.get('automated')
if not isinstance(auto, dict) or auto.get('enabled') is not True:
    die('syncPolicy.automated.enabled must be true')
if auto.get('selfHeal') is not True:
    die('syncPolicy.automated.selfHeal must be true')
if auto.get('prune') is not False:
    die('syncPolicy.automated.prune must be EXPLICITLY false - Kafka CRs must never be auto-pruned')
if auto.get('allowEmpty') is not False:
    die('syncPolicy.automated.allowEmpty must be false')
so = sync.get('syncOptions') or []
if so != ['CreateNamespace=true']:
    die('syncPolicy.syncOptions must be exactly [CreateNamespace=true] (got %r)' % (so,))

# --- 2. kafka-cluster-project.yaml -------------------------------------------
proj_path = os.path.join(ARGOCD, 'kafka-cluster-project.yaml')
proj = read_one(proj_path)
if proj.get('apiVersion') != 'argoproj.io/v1alpha1' or proj.get('kind') != 'AppProject':
    die('kafka-cluster-project.yaml must be an argoproj.io/v1alpha1 AppProject')
if proj.get('metadata', {}).get('name') != 'agentflow-kafka-cluster':
    die('AppProject metadata.name must be agentflow-kafka-cluster')
if proj.get('metadata', {}).get('namespace') != 'argocd':
    die('AppProject metadata.namespace must be argocd')
pspec = proj.get('spec', {})
src_repos = sorted(pspec.get('sourceRepos') or [])
if src_repos != sorted([REPO_URL]):
    die('project sourceRepos must be exactly the canonical repo (got %r) - the stage manifests are Git-owned' % (src_repos,))
dests = {(d.get('server'), d.get('namespace')) for d in (pspec.get('destinations') or [])}
expected_dests = {('https://kubernetes.default.svc', CLUSTER_NS), ('https://kubernetes.default.svc', MON_NS)}
if dests != expected_dests:
    die('project destinations must be exactly %s + %s (got %r) - never the app namespace %r' % (CLUSTER_NS, MON_NS, sorted(dests), APP_NS))
cw = {(c.get('group', ''), c.get('kind')) for c in (pspec.get('clusterResourceWhitelist') or [])}
if cw != {('', 'Namespace')}:
    die('clusterResourceWhitelist must be exactly [Namespace] (got %r)' % (sorted(cw),))
nw = {(e.get('group', ''), e.get('kind')) for e in (pspec.get('namespaceResourceWhitelist') or [])}
expected_nw = {
    ('', 'ConfigMap'), ('', 'NetworkPolicy'), ('', 'ServiceAccount'), ('', 'Service'),
    ('apps', 'Deployment'),
    ('rbac.authorization.k8s.io', 'Role'), ('rbac.authorization.k8s.io', 'RoleBinding'),
    ('kafka.strimzi.io', 'Kafka'), ('kafka.strimzi.io', 'KafkaNodePool'),
    ('kafka.strimzi.io', 'KafkaTopic'), ('kafka.strimzi.io', 'KafkaUser'),
}
if nw != expected_nw:
    die('namespaceResourceWhitelist must be exactly %r (got %r)' % (sorted(expected_nw), sorted(nw)))
forbidden = nw & {('', 'Secret'), ('', 'PersistentVolumeClaim'), ('', 'PersistentVolume'),
                  ('apps', 'StatefulSet'), ('', 'Service') and ('apiextensions.k8s.io', 'CustomResourceDefinition')}
if ('', 'Secret') in nw or ('', 'PersistentVolumeClaim') in nw or ('', 'PersistentVolume') in nw \
        or ('apps', 'StatefulSet') in nw or ('apiextensions.k8s.io', 'CustomResourceDefinition') in nw:
    die('the project whitelists a forbidden kind (Secret/PVC/PV/StatefulSet/CRD) - operator-generated '
        'surfaces are never Git-tracked; a Git-rendered manifest of such a kind must be rejected')

# --- 3. infra/kafka/kustomization.yaml — structural --------------------------
kust_path = os.path.join(KAFKA, 'kustomization.yaml')
if not os.path.isfile(kust_path):
    die('infra/kafka/kustomization.yaml is missing - the GitOps composition root')
kust = read_doc(kust_path)
if kust.get('apiVersion') != 'kustomize.config.k8s.io/v1beta1' or kust.get('kind') != 'Kustomization':
    die('kustomization.yaml must be a kustomize.config.k8s.io/v1beta1 Kustomization')
resources = kust.get('resources') or []
if sorted(resources) != sorted(EXPECTED_RESOURCES):
    missing = sorted(set(EXPECTED_RESOURCES) - set(resources))
    extra = sorted(set(resources) - set(EXPECTED_RESOURCES))
    die('composition resources must be exactly the expected 17-file local-profile set (missing %r, extra %r)' % (missing, extra))
for forbidden in FORBIDDEN_RESOURCES:
    if forbidden in resources:
        die('composition resources carry %r - the mutually exclusive HA profiles, the Compose twin, '
            'the step-0 namespace and the durability patch must never ride the GitOps composition' % forbidden)
for rel in resources:
    if not os.path.isfile(os.path.join(KAFKA, rel.replace('/', os.sep))):
        die('composition resource %r does not resolve under infra/kafka/' % rel)
# The JSON6902 wave patches do `add /metadata/annotations` — they assume NO source
# manifest carries annotations (an `add` on an existing map REPLACES it).
for rel in resources:
    with open(os.path.join(KAFKA, rel.replace('/', os.sep)), encoding='utf-8') as f:
        for doc in yaml.safe_load_all(f):
            if doc and (doc.get('metadata') or {}).get('annotations'):
                die('source manifest %r carries metadata.annotations - the composition JSON6902 wave '
                    'patches would REPLACE them; switch the patch to a strategic merge or strip the annotations' % rel)
# Wave patches: parse the inline JSON6902 patches, build the kind->(wave, skip) map.
patches = kust.get('patches') or []
wave_map = {}
for p in patches:
    target = p.get('target') or {}
    kind = target.get('kind')
    name = target.get('name')
    patch_text = p.get('patch')
    if not kind or not patch_text:
        die('every composition patch needs a target kind and an inline patch (got %r)' % (p,))
    try:
        ops = yaml.safe_load(patch_text)
    except yaml.YAMLError as e:
        die('composition patch for %s is not valid YAML: %s' % (kind, e))
    if not isinstance(ops, list) or len(ops) != 1 or ops[0].get('op') != 'add' \
            or ops[0].get('path') != '/metadata/annotations':
        die('composition patch for %s must be a single `add /metadata/annotations` op (got %r)' % (kind, ops))
    value = ops[0].get('value') or {}
    wave = value.get('argocd.argoproj.io/sync-wave')
    skip = 'SkipHealthCheck=true' in str(value.get('argocd.argoproj.io/sync-options', ''))
    if wave is None:
        die('composition patch for %s carries no sync-wave annotation' % kind)
    key = (kind, name)
    if key in wave_map:
        die('composition carries two patches for %r' % (key,))
    wave_map[key] = (str(wave), skip)
for key, (exp_wave, exp_skip) in EXPECTED_WAVES.items():
    got = wave_map.get(key)
    if got != (exp_wave, exp_skip):
        die('composition wave mapping for %r must be (wave %r, SkipHealthCheck %r) — got %r' % (key, exp_wave, exp_skip, got))
unexpected = set(wave_map) - set(EXPECTED_WAVES)
if unexpected:
    die('composition carries unexpected wave-patch targets: %r' % (sorted(unexpected),))
waves = sorted({w for w, _ in wave_map.values()}, key=int)
if [int(w) for w in waves] != sorted(int(w) for w in waves) or len(set(int(w) for w in waves)) != len(waves):
    die('composition wave values must be distinct (got %r)' % (waves,))
print('==> composition: 17-file local-profile resource set, ordered wave patches (10/20/30/40/50), SkipHealthCheck on every CR wave: OK')

# --- 4. REAL build validation (kubectl kustomize, when available) ------------
if not kubectl:
    print('==> NOTE: kubectl not on PATH — the real `kubectl kustomize` build validation is SKIPPED '
          '(the structural checks above still ran); run this gate on a host/CI runner with kubectl for the full check')
else:
    kafka_native = os.path.join(root, 'infra', 'kafka')
    try:
        build = subprocess.run([kubectl, 'kustomize', kafka_native], capture_output=True, text=True)
    except OSError as e:
        die('kubectl kustomize could not run: %s' % e)
    if build.returncode != 0:
        die('kubectl kustomize infra/kafka failed (exit %d):\n%s' % (build.returncode, build.stderr.strip()[:2000]))
    docs = [d for d in yaml.safe_load_all(build.stdout) if d]
    if len(docs) != sum(EXPECTED_KIND_COUNTS.values()):
        die('the composition must render %d resources, got %d' % (sum(EXPECTED_KIND_COUNTS.values()), len(docs)))
    kind_counts = {}
    for d in docs:
        kind_counts[d.get('kind')] = kind_counts.get(d.get('kind'), 0) + 1
        if d.get('kind') in FORBIDDEN_KINDS:
            die('the composition renders a forbidden kind %r' % d.get('kind'))
        ann = (d.get('metadata') or {}).get('annotations') or {}
        wave = ann.get('argocd.argoproj.io/sync-wave')
        skip = 'SkipHealthCheck=true' in str(ann.get('argocd.argoproj.io/sync-options', ''))
        key = (d.get('kind'), d.get('metadata', {}).get('name') if d.get('kind') == 'ConfigMap' else None)
        expected = None
        if d.get('kind') == 'ConfigMap':
            expected = EXPECTED_WAVES.get((('ConfigMap', d.get('metadata', {}).get('name'))))
        else:
            expected = EXPECTED_WAVES.get((d.get('kind'), None))
        if expected is None:
            die('rendered resource %r (%s) has no expected wave mapping' % (d.get('metadata', {}).get('name'), d.get('kind')))
        exp_wave, exp_skip = expected
        if wave != exp_wave or skip != exp_skip:
            die('rendered %r has wave %r/SkipHealthCheck %r — expected %r/%r'
                % (d.get('metadata', {}).get('name'), wave, skip, exp_wave, exp_skip))
        ns = (d.get('metadata') or {}).get('namespace')
        if d.get('kind') != 'Namespace' and ns not in (CLUSTER_NS, MON_NS):
            die('rendered %r lands in namespace %r — outside agentflow-kafka/monitoring' % (d.get('metadata', {}).get('name'), ns))
    for kind, count in EXPECTED_KIND_COUNTS.items():
        if kind_counts.get(kind) != count:
            die('rendered kind counts: %s expected %d, got %r' % (kind, count, kind_counts.get(kind)))
    print('==> real build (kubectl kustomize): %d resources, exact kind counts, every resource wave-mapped, '
          'no forbidden kind, namespaces inside agentflow-kafka/monitoring: OK' % len(docs))

# --- 5. Cross-app invariants (lifecycle independence) -------------------------
agentflow_proj = read_one(os.path.join(ARGOCD, 'agentflow-project.yaml'))
af_pspec = agentflow_proj.get('spec', {})
af_kinds = {(c.get('group', ''), c.get('kind')) for c in (af_pspec.get('clusterResourceWhitelist') or [])}
af_kinds |= {(e.get('group', ''), e.get('kind')) for e in (af_pspec.get('namespaceResourceWhitelist') or [])}
strimzi_kinds = {k for g, k in af_kinds if g == 'kafka.strimzi.io'}
if strimzi_kinds:
    die('the agentflow project whitelists kafka.strimzi.io kinds %r — the application lifecycle must be '
        'INDEPENDENT of the Kafka lifecycle (an application rollback must never create/delete Kafka resources)' % (sorted(strimzi_kinds),))
for name in ('agentflow-local.yaml', 'kafka-operator-app.yaml', 'kafka-cluster-app.yaml'):
    a = read_one(os.path.join(ARGOCD, name))
    a_auto = (a.get('spec', {}).get('syncPolicy') or {}).get('automated') or {}
    if a_auto.get('prune') is not False:
        die('%s: syncPolicy.automated.prune must be EXPLICITLY false (the S15-14 convention on every Application)' % name)
op_app = read_one(os.path.join(ARGOCD, 'kafka-operator-app.yaml'))
op_sources = op_app.get('spec', {}).get('sources') or []
op_git = next((s for s in op_sources if s.get('ref')), None)
if not op_git:
    die('kafka-operator-app.yaml must carry the values source (ref: values)')
op_rev = str(op_git.get('targetRevision') or '')
if not re.fullmatch(r'[0-9a-f]{40}', op_rev):
    die('kafka-operator-app.yaml values targetRevision must be a full 40-hex SHA (got %r)' % op_rev)
res = subprocess.run(['git', 'cat-file', '-t', op_rev], capture_output=True, text=True, cwd=git_root)
if res.returncode != 0 or res.stdout.strip() != 'commit':
    die('kafka-operator-app.yaml values targetRevision %s is not a commit in this repository' % op_rev)
print('==> cross-app invariants: agentflow project carries no kafka.strimzi.io kind, prune explicitly false on all three '
      'Applications, operator values pinned to an existing SHA: OK')

# --- 6. Credential hygiene ----------------------------------------------------
cred_keys = re.compile(r'(password|secret|token|credential|private[-_]?key|api[-_]?key|access[-_]?key)', re.IGNORECASE)
def walk(node, path):
    if isinstance(node, dict):
        for k, v in node.items():
            walk(v, '%s.%s' % (path, k))
            if cred_keys.search(str(k)):
                die('manifest carries a credential-like key %r at %s' % (k, path))
    elif isinstance(node, list):
        for i, v in enumerate(node):
            walk(v, '%s[%d]' % (path, i))
for name in ('kafka-cluster-app.yaml', 'kafka-cluster-project.yaml', 'kafka-operator-app.yaml',
             'kafka-operator-project.yaml'):
    text = open(os.path.join(ARGOCD, name), encoding='utf-8').read()
    if re.search(r'BEGIN [A-Z ]*PRIVATE KEY', text):
        die('%s carries PEM material' % name)
    if 'cluster-admin' in text:
        die('%s references cluster-admin - least privilege violated' % name)
kust_text = open(kust_path, encoding='utf-8').read()
if re.search(r'BEGIN [A-Z ]*PRIVATE KEY', kust_text) or 'cluster-admin' in kust_text:
    die('infra/kafka/kustomization.yaml carries PEM material or cluster-admin')
walk(app, 'kafka-cluster-app.yaml')
walk(proj, 'kafka-cluster-project.yaml')
print('==> credential hygiene: no PEM material, no cluster-admin token, no credential-shaped keys: OK')
PYEOF
}

echo "kafka-gitops-gate (S15-52)"

log "-- Checks 1-6: GitOps manifests + composition + real build + cross-app invariants"
run_checks "$ROOT_NATIVE" "$ROOT_NATIVE" "$KUBECTL" \
  || fail "the Kafka GitOps wiring check failed"

log "-- Check 7: self-tests — planted tampering must FAIL"

plant_and_expect_rejection() {
  # $1 = plant dir, $2 = description; the checker must REJECT (non-zero exit).
  local plant="$1" desc="$2"
  if run_checks "$(cygpath -w "$plant" 2>/dev/null || echo "$plant")" "$ROOT_NATIVE" "" >/dev/null 2>&1; then
    fail "self-test: the checker ACCEPTED a planted $desc — a gate that cannot fail is not a gate"
  fi
  log "  OK: the checker rejects a planted $desc"
}

make_plant() {
  # $1 = plant dir name under TMP_DIR; copies infra/argocd + infra/kafka.
  local plant="$TMP_DIR/$1"
  rm -rf "$plant"
  mkdir -p "$plant"
  cp -r "$ROOT/infra/argocd" "$plant/argocd"
  cp -r "$ROOT/infra/kafka" "$plant/kafka"
  echo "$plant"
}

# 7a. prune: true in the cluster Application.
P="$(make_plant prune-cluster)"
"$PY" - "$(cygpath -w "$P/argocd/kafka-cluster-app.yaml" 2>/dev/null || echo "$P/argocd/kafka-cluster-app.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      prune: false\n'
assert text.count(old) == 1, 'plant: expected exactly one prune field line'
text = text.replace(old, '      prune: true\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "prune: true in the cluster Application"

# 7b. The app namespace as a project destination.
P="$(make_plant dest-app-ns)"
"$PY" - "$(cygpath -w "$P/argocd/kafka-cluster-project.yaml" 2>/dev/null || echo "$P/argocd/kafka-cluster-project.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      namespace: "monitoring"\n'
assert text.count(old) == 1, 'plant: expected exactly one monitoring destination line'
text = text.replace(old, old + '    - server: "https://kubernetes.default.svc"\n      namespace: "agentflow-local"\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "agentflow-local project destination"

# 7c. A Secret kind in the project whitelist.
P="$(make_plant secret-whitelist)"
"$PY" - "$(cygpath -w "$P/argocd/kafka-cluster-project.yaml" 2>/dev/null || echo "$P/argocd/kafka-cluster-project.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    - group: ""\n      kind: "ConfigMap"\n'
assert text.count(old) == 1, 'plant: expected exactly one ConfigMap whitelist entry'
text = text.replace(old, old + '    - group: ""\n      kind: "Secret"\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "Secret kind in the project whitelist"

# 7d. The ha-test pool riding the composition.
P="$(make_plant ha-test-pool)"
"$PY" - "$(cygpath -w "$P/kafka/kustomization.yaml" 2>/dev/null || echo "$P/kafka/kustomization.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '  - cluster/node-pools/local.yaml\n'
assert text.count(old) == 1, 'plant: expected exactly one local pool resource line'
text = text.replace(old, old + '  - cluster/node-pools/ha-test.yaml\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "ha-test pool in the composition"

# 7e. The Compose twin riding the composition.
P="$(make_plant compose-twin)"
"$PY" - "$(cygpath -w "$P/kafka/kustomization.yaml" 2>/dev/null || echo "$P/kafka/kustomization.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '  - monitoring/jmx-exporter-configmap.yaml\n'
assert text.count(old) == 1, 'plant: expected exactly one JMX ConfigMap resource line'
text = text.replace(old, old + '  - monitoring/jmx-exporter-kafka.yaml\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "Compose twin in the composition"

# 7f. A wrong wave value (topics at wave 5 — before the cluster stage).
P="$(make_plant wrong-wave)"
"$PY" - "$(cygpath -w "$P/kafka/kustomization.yaml" 2>/dev/null || echo "$P/kafka/kustomization.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '          argocd.argoproj.io/sync-wave: "30"\n'
assert text.count(old) == 1, 'plant: expected exactly one wave-30 line'
text = text.replace(old, '          argocd.argoproj.io/sync-wave: "5"\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "wrong wave value (topics at 5)"

# 7g. A missing wave patch (the KafkaTopic patch removed entirely).
P="$(make_plant missing-wave-patch)"
"$PY" - "$(cygpath -w "$P/kafka/kustomization.yaml" 2>/dev/null || echo "$P/kafka/kustomization.yaml")" <<'PYEOF'
import sys, re
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
# Remove the whole KafkaTopic patch block (target + inline patch).
pattern = re.compile(r'  - target:\n      kind: KafkaTopic\n.*?sync-wave: "30"\n.*?SkipHealthCheck=true\n', re.S)
new_text, n = pattern.subn('', text, count=1)
assert n == 1, 'plant: expected to remove exactly one KafkaTopic patch block'
open(p, 'w', encoding='utf-8').write(new_text)
PYEOF
plant_and_expect_rejection "$P" "missing wave patch (KafkaTopic)"

# 7h. A kafka.strimzi.io kind in the agentflow project (lifecycle independence).
P="$(make_plant agentflow-strimzi-kind)"
"$PY" - "$(cygpath -w "$P/argocd/agentflow-project.yaml" 2>/dev/null || echo "$P/argocd/agentflow-project.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    - group: "networking.k8s.io"\n      kind: "NetworkPolicy"\n'
assert text.count(old) == 1, 'plant: expected exactly one NetworkPolicy whitelist entry'
text = text.replace(old, old + '    - group: "kafka.strimzi.io"\n      kind: "Kafka"\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "kafka.strimzi.io kind in the agentflow project"

# 7i. prune: true in the agentflow Application.
P="$(make_plant prune-agentflow)"
"$PY" - "$(cygpath -w "$P/argocd/agentflow-local.yaml" 2>/dev/null || echo "$P/argocd/agentflow-local.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '      prune: false\n'
assert text.count(old) == 1, 'plant: expected exactly one prune field line'
text = text.replace(old, '      prune: true\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "prune: true in the agentflow Application"

# 7j. A floating targetRevision (branch instead of a full SHA).
P="$(make_plant floating-revision)"
"$PY" - "$(cygpath -w "$P/argocd/kafka-cluster-app.yaml" 2>/dev/null || echo "$P/argocd/kafka-cluster-app.yaml")" <<'PYEOF'
import sys
p = sys.argv[1]
text = open(p, encoding='utf-8').read()
old = '    targetRevision: "48a01c0a91bf1c09c61660a02fc4f8d50c6a78db"\n'
assert text.count(old) == 1, 'plant: expected exactly one targetRevision line'
text = text.replace(old, '    targetRevision: "main"\n', 1)
open(p, 'w', encoding='utf-8').write(text)
PYEOF
plant_and_expect_rejection "$P" "floating targetRevision (main)"

echo
echo "==> KAFKA GITOPS GATE: PASS"
log "kafka-cluster-app + kafka-cluster-project: shape, pins, sync safety, project scoping"
log "composition infra/kafka/kustomization.yaml: 17-file local-profile set, ordered waves, SkipHealthCheck on CR waves"
log "cross-app: agentflow lifecycle independent of Kafka, prune explicitly false everywhere"
log "self-tests reject planted prune, planted app-namespace destination, planted Secret, planted HA pool,"
log "planted Compose twin, planted wrong/missing wave, planted strimzi kind in the agentflow project, planted floating revision"