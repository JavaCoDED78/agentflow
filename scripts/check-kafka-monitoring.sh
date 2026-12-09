#!/usr/bin/env bash
#
# AgentFlow Kafka monitoring gate (S15-46; the disk-pressure surface added
# by S15-55).
#
# Asserts the acceptance criteria of S15-46 — the Kubernetes metrics path is
# version-controlled, digest-pinned, least-privilege and bounded at the source,
# without ever carrying a credential or opening an external path — plus the
# S15-55 node-disk signal (node-exporter source + in-cluster alert rules):
#
#   1. kafka.yaml monitoring surface — spec.kafka.metricsConfig (the
#      broker-side javaagent: type jmxPrometheusExporter + the ConfigMap ref)
#      and spec.kafkaExporter (the client-side exporter: SPEC level — the 1.3.1
#      CRD strict-decodes it there, NOT under spec.kafka; digest-pinned image,
#      topic/group regexes bounded to ^agentflow., showAllOffsets pinned,
#      resources pinned). NO floating-tag image anywhere in the CR
#      (ADR-030 §2 posture).
#   2. JMX twin consistency — the ConfigMap ruleset (jmx-exporter-configmap.yaml)
#      is the Kubernetes twin of the Compose ruleset (jmx-exporter-kafka.yaml):
#      IDENTICAL rules + lowercaseOutputName, no drift; the ConfigMap carries
#      NO hostPort/jmxUrl (the javaagent runs inside the broker JVM), the twin
#      keeps its hostPort (the standalone sidecar needs it).
#   3. Scrape config — ConfigMap agentflow-kafka-prometheus-config (monitoring
#      ns): the job set is exactly {kafka-jmx-exporter, kafka-exporter,
#      node-exporter}, 15s interval, SD role: pod scoped to agentflow-kafka
#      ONLY for the Kafka jobs (the node-exporter job discovers via dns_sd —
#      a non-Kafka job must not widen the pod-discovery RBAC surface), relabel
#      keeps the Strimzi pod labels + the tcp-prometheus port name, bounded
#      identity labels (cluster fixed, broker = pod-set name), NO
#      metric_relabel_configs (series bounded at the SOURCE), rule_files pinned
#      to /etc/prometheus/rules/*.yaml (the in-cluster rules mount, S15-55).
#   4. Scraper workload + RBAC — Namespace monitoring; ServiceAccount; the SD
#      Role lives in the TARGET namespace with pods get/list/watch ONLY;
#      cross-namespace RoleBinding subject; ClusterIP Service; Deployment with
#      the SAME digest pin as the Compose Prometheus (cross-checked between the
#      two files), pinned resources, probes, runAsNonRoot. No ClusterRole/
#      ClusterRoleBinding, no Ingress/NodePort/LoadBalancer in the directory.
#   5. Node-exporter manifest (S15-55) — headless Service + DaemonSet in
#      monitoring: digest-pinned image, non-root, drop ALL, read-only rootfs,
#      read-only hostPath mounts, no privileged/hostNetwork/hostPort, pinned
#      resources + probes, and the collector exclusions that bound the label
#      surface (no sandbox/pod UUIDs — invariant 9).
#   6. Alert rules (S15-55) — ConfigMap agentflow-kafka-prometheus-rules:
#      the disk-pressure rule shape (alert name, node_filesystem expr,
#      sustained for >= 1m, severity in the allowed set, summary/description/
#      runbook_url annotations) + the cross-check that the scraper mounts the
#      ConfigMap at the rule_files directory.
#   7. No credential material in infra/kafka/monitoring/ or kafka.yaml.
#   8. Self-tests — planted tampering (a floating tag, an unbounded regex, a
#      metricsConfig type flip, a wrong-level kafkaExporter, twin drift, a
#      hostPort plant, an SD namespace widening, a job rename, a verbs
#      wildcard, a planted ClusterRole, a scraper image flip, a planted
#      credential, a planted NodePort, a node-exporter floating tag /
#      privileged plant / writable hostPath, a rules severity flip / missing
#      for / wrong runbook / renamed alert, an RBAC-widening node-exporter
#      job, a wrong dns name, a rule_files path flip, a rules-volume rename)
#      must ALL be rejected. A gate that cannot fail is not a gate.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a manifest is missing or a required tool is absent.
#
# Usage:
#   bash scripts/check-kafka-monitoring.sh
#   bash scripts/check-kafka-monitoring.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — python3 reads native paths, not MSYS paths.
win() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

KAFKA_CR="$ROOT/infra/kafka/cluster/kafka.yaml"
MON_DIR="$ROOT/infra/kafka/monitoring"
JMX_CM="$MON_DIR/jmx-exporter-configmap.yaml"
JMX_TWIN="$MON_DIR/jmx-exporter-kafka.yaml"
SCRAPE_CM="$MON_DIR/scrape-config.yaml"
SCRAPER="$MON_DIR/metrics-scraper.yaml"
NODE_EXPORTER="$MON_DIR/node-exporter.yaml"
RULES_CM="$MON_DIR/alert-rules.yaml"
NS_MANIFEST="$MON_DIR/namespace.yaml"
COMPOSE="$ROOT/infra/compose/docker-compose.yml"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,65p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

# Interpreter detection: the CI runner's python3 ships PyYAML (the sibling
# gates' yaml checkers run under it). This development host's python3 may NOT
# (documented environment gap — Sprint 15 devlog), so fall back through the
# candidates and allow an explicit override (same chain as the sibling gates).
GATE_PYTHON="${AGENTFLOW_GATE_PYTHON:-}"
if [ -z "$GATE_PYTHON" ]; then
  for cand in python3 python python3.11 python3.12; do
    if command -v "$cand" >/dev/null 2>&1 && "$cand" -c 'import yaml' >/dev/null 2>&1; then
      GATE_PYTHON="$cand"
      break
    fi
  done
fi
[ -n "$GATE_PYTHON" ] \
  || die "no Python interpreter with PyYAML found (tried python3, python, python3.11, python3.12) — set AGENTFLOW_GATE_PYTHON to a yaml-capable interpreter"
log "interpreter: $GATE_PYTHON ($("$GATE_PYTHON" -c 'import yaml; print("PyYAML", yaml.__version__)' 2>/dev/null))"

for f in "$KAFKA_CR" "$JMX_CM" "$JMX_TWIN" "$SCRAPE_CM" "$SCRAPER" "$NODE_EXPORTER" "$RULES_CM" "$NS_MANIFEST" "$COMPOSE"; do
  [ -f "$f" ] || die "required file $f is missing"
done

# The kafka.yaml monitoring-surface validator, shared by Gate 1 and the
# self-tests. Exactly one checker — the self-tests plant into the SAME code.
read -r -d '' V_KAFKA <<'PYV1' || true
import yaml

def validate_kafka(text):
    errors = []
    try:
        doc = yaml.safe_load(text)
    except Exception as e:
        return ['kafka.yaml is not valid YAML: %s' % e]
    if not isinstance(doc, dict):
        return ['kafka.yaml is not a mapping']
    spec = doc.get('spec') or {}
    kafka = spec.get('kafka') or {}
    # 1. metricsConfig — the broker-side JMX surface (javaagent, in-process).
    mc = kafka.get('metricsConfig')
    if not isinstance(mc, dict):
        errors.append('spec.kafka.metricsConfig is missing — the broker-side JMX surface (S15-46) is not declared')
    else:
        if mc.get('type') != 'jmxPrometheusExporter':
            errors.append('spec.kafka.metricsConfig.type must be jmxPrometheusExporter (got %r)' % mc.get('type'))
        ref = ((mc.get('valueFrom') or {}).get('configMapKeyRef')) or {}
        if ref.get('name') != 'agentflow-kafka-jmx-exporter':
            errors.append('metricsConfig ConfigMap must be agentflow-kafka-jmx-exporter (got %r)' % ref.get('name'))
        if ref.get('key') != 'jmx-exporter-kafka.yaml':
            errors.append('metricsConfig key must be jmx-exporter-kafka.yaml (got %r)' % ref.get('key'))
    # 2. kafkaExporter — SPEC level: the 1.3.1 CRD strict-decodes it there
    #    (observed live: "unknown field spec.kafka.kafkaExporter" under spec.kafka).
    if 'kafkaExporter' in kafka:
        errors.append('spec.kafka.kafkaExporter is the WRONG level — the 1.3.1 CRD strict-decodes kafkaExporter at the spec level (the API server rejects it under spec.kafka)')
    ke = spec.get('kafkaExporter')
    if not isinstance(ke, dict):
        errors.append('spec.kafkaExporter is missing — the client-side exporter (S15-46) is not declared')
    else:
        img = ke.get('image') or ''
        if '@sha256:' not in img:
            errors.append('spec.kafkaExporter.image must be digest-pinned (got %r) — the operator default is a floating tag' % img)
        for key in ('topicRegex', 'groupRegex'):
            val = ke.get(key) or ''
            if not val.startswith('^agentflow'):
                errors.append('spec.kafkaExporter.%s must be bounded to the agentflow namespace (got %r)' % (key, val))
        if ke.get('showAllOffsets') is not True:
            errors.append('spec.kafkaExporter.showAllOffsets must be true (pinned — a future operator-default change must not silently hide the lag of a group whose members are all gone)')
        if not isinstance(ke.get('resources'), dict):
            errors.append('spec.kafkaExporter.resources must be pinned')
    # 3. No floating-tag image anywhere in the CR (ADR-030 §2 posture).
    def walk_images(node, path):
        found = []
        if isinstance(node, dict):
            for k, v in node.items():
                if k == 'image' and isinstance(v, str):
                    found.append((path, v))
                else:
                    found.extend(walk_images(v, path + '/' + str(k)))
        elif isinstance(node, list):
            for i, item in enumerate(node):
                found.extend(walk_images(item, path + '[%d]' % i))
        return found
    for path, img in walk_images(doc, ''):
        if '@sha256:' not in img:
            errors.append('image %r at %s is not digest-pinned (floating tag)' % (img, path))
    return errors
PYV1

# The JMX twin-consistency validator, shared by Gate 2 and the self-tests.
read -r -d '' V_TWINS <<'PYV2' || true
import yaml

def validate_twins(cm_text, twin_text):
    errors = []
    try:
        cm = yaml.safe_load(cm_text)
    except Exception as e:
        return ['ConfigMap is not valid YAML: %s' % e]
    try:
        twin = yaml.safe_load(twin_text)
    except Exception as e:
        return ['compose twin is not valid YAML: %s' % e]
    md = cm.get('metadata') or {}
    if md.get('name') != 'agentflow-kafka-jmx-exporter':
        errors.append('ConfigMap name must be agentflow-kafka-jmx-exporter (the name kafka.yaml references; got %r)' % md.get('name'))
    if md.get('namespace') != 'agentflow-kafka':
        errors.append('ConfigMap namespace must be agentflow-kafka (the cluster namespace the operator reads; got %r)' % md.get('namespace'))
    data = cm.get('data') or {}
    if 'jmx-exporter-kafka.yaml' not in data:
        errors.append('ConfigMap data must carry the key jmx-exporter-kafka.yaml (got %r)' % sorted(data))
        return errors
    try:
        inner = yaml.safe_load(data['jmx-exporter-kafka.yaml'])
    except Exception as e:
        return ['ConfigMap ruleset is not valid YAML: %s' % e]
    # The javaagent runs in-process: no hostPort/jmxUrl (those are the
    # standalone sidecar's way of reaching the broker's JMX endpoint).
    for forbidden in ('hostPort', 'jmxUrl'):
        if forbidden in inner:
            errors.append('ConfigMap ruleset must NOT carry %s — the javaagent runs inside the broker JVM (local MBeanServer)' % forbidden)
    # Cross-file consistency: rules identical to the compose twin.
    if inner.get('rules') != twin.get('rules'):
        errors.append('ConfigMap rules drifted from the compose twin (jmx-exporter-kafka.yaml) — the two stores must serve the same bounded rule set')
    if inner.get('lowercaseOutputName') != twin.get('lowercaseOutputName'):
        errors.append('lowercaseOutputName differs between the ConfigMap and the compose twin')
    if 'hostPort' not in twin:
        errors.append('compose twin lost its hostPort — the standalone sidecar cannot reach the broker JMX endpoint')
    return errors
PYV2

# The scrape-config validator, shared by Gate 3 and the self-tests.
read -r -d '' V_SCRAPE <<'PYV3' || true
import yaml

EXPECTED_JOBS = {'kafka-jmx-exporter', 'kafka-exporter', 'node-exporter'}
KAFKA_JOBS = {'kafka-jmx-exporter', 'kafka-exporter'}
COMPONENT_BY_JOB = {'kafka-jmx-exporter': 'kafka', 'kafka-exporter': 'kafka-exporter'}
NE_DNS_NAME = 'agentflow-kafka-node-exporter.monitoring.svc.cluster.local'
RULES_GLOB = '/etc/prometheus/rules/*.yaml'

def validate_scrape(text):
    errors = []
    try:
        cm = yaml.safe_load(text)
    except Exception as e:
        return ['scrape config is not valid YAML: %s' % e]
    md = cm.get('metadata') or {}
    if md.get('name') != 'agentflow-kafka-prometheus-config':
        errors.append('ConfigMap name must be agentflow-kafka-prometheus-config (got %r)' % md.get('name'))
    if md.get('namespace') != 'monitoring':
        errors.append('ConfigMap namespace must be monitoring (got %r)' % md.get('namespace'))
    data = cm.get('data') or {}
    if 'prometheus.yml' not in data:
        errors.append('ConfigMap data must carry the key prometheus.yml (got %r)' % sorted(data))
        return errors
    try:
        cfg = yaml.safe_load(data['prometheus.yml'])
    except Exception as e:
        return ['prometheus.yml is not valid YAML: %s' % e]
    glob = cfg.get('global') or {}
    if glob.get('scrape_interval') != '15s':
        errors.append('global.scrape_interval must be 15s (the repo-wide convention; got %r)' % glob.get('scrape_interval'))
    # rule_files (S15-55): the in-cluster alert rules mount — the scraper's
    # rules volume must land on the same directory (cross-checked in Gate 6).
    rf = cfg.get('rule_files')
    if not isinstance(rf, list) or rf != [RULES_GLOB]:
        errors.append('rule_files must be exactly [%r] (the in-cluster rules mount; got %r)' % (RULES_GLOB, rf))
    jobs = cfg.get('scrape_configs') or []
    names = [j.get('job_name') for j in jobs]
    if set(names) != EXPECTED_JOBS:
        errors.append('job set must be exactly %s (got %r)' % (sorted(EXPECTED_JOBS), sorted(names)))
    for job in jobs:
        jn = job.get('job_name')
        if 'metric_relabel_configs' in job:
            errors.append('job %s: metric_relabel_configs must stay absent — series are bounded at the SOURCE (closed rule set + exporter filters)' % jn)
        if jn in KAFKA_JOBS:
            sds = job.get('kubernetes_sd_configs') or []
            if len(sds) != 1 or sds[0].get('role') != 'pod':
                errors.append('job %s: exactly one kubernetes_sd_configs with role: pod expected' % jn)
                continue
            ns = ((sds[0].get('namespaces') or {}).get('names')) or []
            if ns != ['agentflow-kafka']:
                errors.append('job %s: SD must be scoped to the agentflow-kafka namespace only (got %r)' % (jn, ns))
            keeps = {}
            targets = {}
            for r in (job.get('relabel_configs') or []):
                if r.get('action') == 'keep':
                    keeps[(r.get('source_labels') or [''])[0]] = r.get('regex')
                elif r.get('target_label'):
                    targets[r.get('target_label')] = r
            if keeps.get('__meta_kubernetes_pod_label_strimzi_io_cluster') != 'agentflow-kafka':
                errors.append('job %s: must keep only strimzi.io/cluster=agentflow-kafka pods' % jn)
            if keeps.get('__meta_kubernetes_pod_label_strimzi_io_component_type') != COMPONENT_BY_JOB.get(jn):
                errors.append('job %s: component-type keep must be %r (got %r)' % (jn, COMPONENT_BY_JOB.get(jn), keeps.get('__meta_kubernetes_pod_label_strimzi_io_component_type')))
            if keeps.get('__meta_kubernetes_pod_container_port_name') != 'tcp-prometheus':
                errors.append('job %s: must keep only the tcp-prometheus container port (9404)' % jn)
            if (targets.get('cluster') or {}).get('replacement') != 'agentflow-kafka':
                errors.append('job %s: cluster label must be replaced with the fixed agentflow-kafka value' % jn)
            if (targets.get('broker') or {}).get('source_labels') != ['__meta_kubernetes_pod_name']:
                errors.append('job %s: broker label must come from __meta_kubernetes_pod_name (the bounded pod-set name)' % jn)
        elif jn == 'node-exporter':
            # S15-55: dns_sd over the headless Service — deliberately NOT
            # kubernetes_sd: a non-Kafka job must not widen the scraper's
            # pod-discovery RBAC surface, and DNS needs no token at all.
            if 'kubernetes_sd_configs' in job:
                errors.append('job node-exporter: kubernetes_sd_configs planted — a non-Kafka job must not widen the scraper\'s pod-discovery RBAC surface (dns_sd over the headless Service needs none)')
            sds = job.get('dns_sd_configs') or []
            if len(sds) != 1:
                errors.append('job node-exporter: exactly one dns_sd_configs expected (got %d)' % len(sds))
            else:
                d = sds[0]
                if d.get('names') != [NE_DNS_NAME]:
                    errors.append('job node-exporter: dns_sd names must be exactly [%r] (the headless Service FQDN; got %r)' % (NE_DNS_NAME, d.get('names')))
                if d.get('port') != 9100:
                    errors.append('job node-exporter: dns_sd port must be 9100 (got %r)' % d.get('port'))
    return errors
PYV3

# The node-exporter manifest validator (S15-55), shared by Gate 5 and the
# self-tests: the disk-pressure source shape — headless Service + DaemonSet,
# least privilege, bounded label surface.
read -r -d '' V_NODE_EXPORTER <<'PYNE' || true
import re, yaml

def validate_node_exporter(text):
    errors = []
    try:
        docs = [d for d in yaml.safe_load_all(text) if isinstance(d, dict)]
    except Exception as e:
        return ['node-exporter manifest is not valid YAML: %s' % e]
    kinds = {}
    for d in docs:
        kinds.setdefault(d.get('kind'), []).append(d)
    svcs = kinds.get('Service') or []
    dss = kinds.get('DaemonSet') or []
    if len(svcs) != 1 or len(dss) != 1:
        errors.append('exactly one headless Service + one DaemonSet expected (got %d/%d)' % (len(svcs), len(dss)))
        return errors
    svc, ds = svcs[0], dss[0]
    for doc, kind in ((svc, 'Service'), (ds, 'DaemonSet')):
        md = doc.get('metadata') or {}
        if md.get('name') != 'agentflow-kafka-node-exporter':
            errors.append('%s name must be agentflow-kafka-node-exporter (the dns_sd target; got %r)' % (kind, md.get('name')))
        if md.get('namespace') != 'monitoring':
            errors.append('%s namespace must be monitoring (got %r)' % (kind, md.get('namespace')))
    # Headless Service — dns_sd resolves one A record per DaemonSet pod.
    sp = svc.get('spec') or {}
    if sp.get('clusterIP') != 'None':
        errors.append('the Service must be headless (clusterIP: None — dns_sd resolves one A record per pod; got %r)' % sp.get('clusterIP'))
    if (sp.get('type') or 'ClusterIP') in ('NodePort', 'LoadBalancer'):
        errors.append('Service/%s planted — the node metrics surface is in-cluster only' % sp.get('type'))
    ports = sp.get('ports') or []
    if not ports or ports[0].get('port') != 9100 or ports[0].get('targetPort') != 'http-metrics':
        errors.append('the Service must expose port 9100 -> http-metrics (got %r)' % ports)
    # Selector must match the DaemonSet pod labels (dns_sd finds the pods).
    pod_labels = ((((ds.get('spec') or {}).get('template') or {}).get('metadata') or {}).get('labels')) or {}
    sel = sp.get('selector') or {}
    if not sel or any(v != pod_labels.get(k) for k, v in sel.items()):
        errors.append('the Service selector must match the DaemonSet pod labels (got %r vs %r)' % (sel, pod_labels))
    dsp = ds.get('spec') or {}
    ds_sel = (dsp.get('selector') or {}).get('matchLabels') or {}
    if not ds_sel or any(v != pod_labels.get(k) for k, v in ds_sel.items()):
        errors.append('the DaemonSet selector must match the pod labels (got %r vs %r)' % (ds_sel, pod_labels))
    pod_spec = (dsp.get('template') or {}).get('spec') or {}
    containers = pod_spec.get('containers') or []
    if len(containers) != 1:
        errors.append('the DaemonSet must carry exactly one container')
        return errors
    c = containers[0]
    img = c.get('image') or ''
    if not re.fullmatch(r'prom/node-exporter@sha256:[0-9a-f]{64}', img):
        errors.append('node-exporter image must be prom/node-exporter@sha256:<64-hex> (got %r) — never a floating tag' % img)
    # Least privilege (the S15-45/46 posture).
    if pod_spec.get('hostNetwork'):
        errors.append('hostNetwork planted — the exporter reads the node mount table through hostPath mounts, not the node network namespace')
    psc = pod_spec.get('securityContext') or {}
    if psc.get('runAsNonRoot') is not True:
        errors.append('the pod securityContext must pin runAsNonRoot: true')
    csc = c.get('securityContext') or {}
    if csc.get('privileged'):
        errors.append('privileged: true planted — the exporter reads the mount table through read-only hostPath mounts')
    if csc.get('allowPrivilegeEscalation') is not False:
        errors.append('the container securityContext must pin allowPrivilegeEscalation: false')
    if csc.get('readOnlyRootFilesystem') is not True:
        errors.append('the container securityContext must pin readOnlyRootFilesystem: true')
    if (csc.get('capabilities') or {}).get('drop') != ['ALL']:
        errors.append('the container must drop ALL capabilities')
    # hostPath mounts: the node root/proc/sys, read-only in the container.
    vols = {v.get('name'): v for v in (pod_spec.get('volumes') or [])}
    expected_paths = {'root': '/', 'proc': '/proc', 'sys': '/sys'}
    for name, path in expected_paths.items():
        if (vols.get(name, {}).get('hostPath') or {}).get('path') != path:
            errors.append('volume %s must be the hostPath %s (got %r)' % (name, path, vols.get(name, {}).get('hostPath')))
    mounts = {m.get('name'): m for m in (c.get('volumeMounts') or [])}
    for name in expected_paths:
        if (mounts.get(name) or {}).get('readOnly') is not True:
            errors.append('the %s hostPath mount must be readOnly in the container' % name)
    if any('hostPort' in p for p in (c.get('ports') or [])):
        errors.append('hostPort planted — the node metrics surface is in-cluster only')
    # Resources + probes.
    res = c.get('resources') or {}
    if 'limits' not in res or 'requests' not in res:
        errors.append('the node-exporter container resources must be pinned (requests + limits)')
    if not c.get('readinessProbe') or not c.get('livenessProbe'):
        errors.append('the node-exporter container must carry readiness + liveness probes')
    # Bounded label surface (invariant 9): the collector exclusions must drop
    # the containerd/kubelet mount trees (sandbox/pod UUIDs would reach label
    # values — measured on the kind node) and the pseudo filesystems.
    args = c.get('args') or []
    mpe = [a for a in args if a.startswith('--collector.filesystem.mount-points-exclude=')]
    fte = [a for a in args if a.startswith('--collector.filesystem.fs-types-exclude=')]
    if not mpe:
        errors.append('--collector.filesystem.mount-points-exclude missing — the containerd/kubelet mount trees (sandbox/pod UUIDs) would reach label values')
    elif 'var/lib/kubelet' not in mpe[0] or 'run/containerd' not in mpe[0]:
        errors.append('the mount-points exclusion must cover var/lib/kubelet and run/containerd (the UUID-bearing trees; got %r)' % mpe[0])
    if not fte:
        errors.append('--collector.filesystem.fs-types-exclude missing — pseudo filesystems would reach label values')
    elif 'overlay' not in fte[0]:
        errors.append('the fs-types exclusion must cover overlay (got %r)' % fte[0])
    return errors
PYNE

# The alert-rules validator (S15-55), shared by Gate 6 and the self-tests:
# the disk-pressure rule shape + the scraper/rules cross-checks.
read -r -d '' V_RULES <<'PYRULES' || true
import re, yaml

ALLOWED_SEVERITIES = {'info', 'warning', 'critical'}
ALERT_NAME = 'AgentFlowKafkaNodeDiskPressure'

def _duration_seconds(val):
    """Parse a Prometheus duration string ('5m') to seconds; None if invalid."""
    if not isinstance(val, str):
        return None
    m = re.fullmatch(r'(\d+)([smhdwy])', val.strip())
    if not m:
        return None
    mult = {'s': 1, 'm': 60, 'h': 3600, 'd': 86400, 'w': 604800, 'y': 31536000}
    return int(m.group(1)) * mult[m.group(2)]

def validate_rules(rules_text, scrape_text, scraper_text):
    errors = []
    try:
        cm = yaml.safe_load(rules_text)
    except Exception as e:
        return ['alert-rules manifest is not valid YAML: %s' % e]
    md = cm.get('metadata') or {}
    if md.get('name') != 'agentflow-kafka-prometheus-rules':
        errors.append('ConfigMap name must be agentflow-kafka-prometheus-rules (the name the scraper mounts; got %r)' % md.get('name'))
    if md.get('namespace') != 'monitoring':
        errors.append('ConfigMap namespace must be monitoring (got %r)' % md.get('namespace'))
    data = cm.get('data') or {}
    if 'disk-pressure-rules.yaml' not in data:
        errors.append('ConfigMap data must carry the key disk-pressure-rules.yaml (got %r)' % sorted(data))
        return errors
    try:
        rules = yaml.safe_load(data['disk-pressure-rules.yaml'])
    except Exception as e:
        return ['the rules file is not valid YAML: %s' % e]
    groups = rules.get('groups') or []
    if len(groups) != 1 or groups[0].get('name') != 'agentflow-kafka-disk-pressure':
        errors.append('exactly one group agentflow-kafka-disk-pressure expected (got %r)' % [g.get('name') for g in groups])
        return errors
    by_name = {}
    for r in (groups[0].get('rules') or []):
        an = r.get('alert')
        if an in by_name:
            errors.append('duplicate alert name %r' % an)
        by_name[an] = r
    if ALERT_NAME not in by_name:
        errors.append('the disk-pressure alert %s must exist (got %r)' % (ALERT_NAME, sorted(by_name)))
        return errors
    r = by_name[ALERT_NAME]
    expr = r.get('expr') or ''
    if 'node_filesystem' not in expr:
        errors.append('the alert expr must consume node_filesystem_* (the node filesystem source; got %r)' % expr[:80])
    fs = _duration_seconds(r.get('for'))
    if fs is None:
        errors.append('the alert must carry a sustained for: duration (got %r)' % r.get('for'))
    elif fs < 60:
        errors.append('the alert for: duration must be >= 1m (sustained pressure, not a spike; got %r)' % r.get('for'))
    sev = (r.get('labels') or {}).get('severity')
    if sev not in ALLOWED_SEVERITIES:
        errors.append('severity must be one of %s (got %r)' % (sorted(ALLOWED_SEVERITIES), sev))
    ann = r.get('annotations') or {}
    for key in ('summary', 'description', 'runbook_url'):
        if not ann.get(key):
            errors.append('the alert annotations must carry %s (the triage + response entry point)' % key)
    if 'docs/runbooks/kafka-operations.md' not in (ann.get('runbook_url') or ''):
        errors.append('runbook_url must point at docs/runbooks/kafka-operations.md (got %r)' % ann.get('runbook_url'))
    # Cross-check 1: the directories the scrape config's rule_files globs live in.
    try:
        cfg = yaml.safe_load((yaml.safe_load(scrape_text).get('data') or {}).get('prometheus.yml'))
        rf = cfg.get('rule_files') or []
    except Exception:
        rf = []
    rule_dirs = {e.rsplit('/', 1)[0] if '/' in e else '.' for e in rf if isinstance(e, str)}
    # Cross-check 2: the scraper mounts THIS ConfigMap on those directories.
    try:
        sdocs = [d for d in yaml.safe_load_all(scraper_text) if isinstance(d, dict)]
    except Exception:
        sdocs = []
    rules_vols = set()
    deploys = []
    for d in sdocs:
        if d.get('kind') != 'Deployment':
            continue
        deploys.append(d)
        ps = ((d.get('spec') or {}).get('template') or {}).get('spec') or {}
        for v in (ps.get('volumes') or []):
            if (v.get('configMap') or {}).get('name') == 'agentflow-kafka-prometheus-rules':
                rules_vols.add(v.get('name'))
    if not rules_vols:
        errors.append('the scraper must mount the agentflow-kafka-prometheus-rules ConfigMap (the rules volume)')
    else:
        mounted = set()
        for d in deploys:
            ps = ((d.get('spec') or {}).get('template') or {}).get('spec') or {}
            for cont in (ps.get('containers') or []):
                for m in (cont.get('volumeMounts') or []):
                    if m.get('name') in rules_vols:
                        mounted.add(m.get('mountPath'))
        for rd in rule_dirs:
            if rd not in mounted:
                errors.append('the rules volume must be mounted at the rule_files directory %s (the ConfigMap must land where the glob reads; got mounts %r)' % (rd, sorted(mounted)))
    return errors
PYRULES

# The scraper-workload + RBAC validator, shared by Gate 4 and the self-tests.
# Cross-checks the Prometheus digest pin against the Compose store.
read -r -d '' V_SCRAPER <<'PYV4' || true
import re, yaml

def validate_scraper(text, ns_text, compose_text):
    errors = []
    try:
        ns_doc = yaml.safe_load(ns_text)
    except Exception as e:
        return ['namespace manifest is not valid YAML: %s' % e]
    if ns_doc.get('kind') != 'Namespace' or (ns_doc.get('metadata') or {}).get('name') != 'monitoring':
        errors.append('namespace manifest must declare Namespace monitoring')
    try:
        docs = [d for d in yaml.safe_load_all(text) if isinstance(d, dict)]
    except Exception as e:
        return ['scraper manifest is not valid YAML: %s' % e]
    kinds = {}
    for d in docs:
        kinds.setdefault(d.get('kind'), []).append(d)
    # No cluster-scoped bindings (SD least privilege is a namespaced Role).
    for forbidden in ('ClusterRole', 'ClusterRoleBinding'):
        if forbidden in kinds:
            errors.append('%s planted — SD least privilege is a namespaced Role in agentflow-kafka only' % forbidden)
    # No exposure kinds in this manifest (the directory scan covers the rest).
    for d in docs:
        if d.get('kind') == 'Ingress':
            errors.append('Ingress planted — the scraper is ClusterIP-only')
        if d.get('kind') == 'Service' and (d.get('spec') or {}).get('type') in ('NodePort', 'LoadBalancer'):
            errors.append('Service/%s planted — the scraper is ClusterIP-only' % (d.get('spec') or {}).get('type'))
    sas = kinds.get('ServiceAccount') or []
    if len(sas) != 1 or (sas[0].get('metadata') or {}).get('name') != 'agentflow-kafka-metrics' or (sas[0].get('metadata') or {}).get('namespace') != 'monitoring':
        errors.append('exactly one ServiceAccount agentflow-kafka-metrics in monitoring expected')
    roles = kinds.get('Role') or []
    if len(roles) != 1:
        errors.append('exactly one Role expected (got %d)' % len(roles))
    else:
        role = roles[0]
        if (role.get('metadata') or {}).get('namespace') != 'agentflow-kafka':
            errors.append('the SD Role must live in the TARGET namespace agentflow-kafka (got %r)' % (role.get('metadata') or {}).get('namespace'))
        rules = role.get('rules') or []
        if len(rules) != 1:
            errors.append('the SD Role must carry exactly one rule (got %d)' % len(rules))
        else:
            r = rules[0]
            if r.get('resources') != ['pods']:
                errors.append('the SD Role must allow pods only (got %r)' % r.get('resources'))
            verbs = set(r.get('verbs') or [])
            if not verbs or not verbs <= {'get', 'list', 'watch'}:
                errors.append('the SD Role verbs must be a non-empty subset of get/list/watch (got %r)' % sorted(verbs))
    rbs = kinds.get('RoleBinding') or []
    if len(rbs) != 1:
        errors.append('exactly one RoleBinding expected')
    else:
        subj = ((rbs[0].get('subjects') or [{}])[0])
        if not (subj.get('kind') == 'ServiceAccount' and subj.get('name') == 'agentflow-kafka-metrics' and subj.get('namespace') == 'monitoring'):
            errors.append('the RoleBinding subject must be the agentflow-kafka-metrics SA in monitoring')
    svcs = kinds.get('Service') or []
    if len(svcs) != 1 or (svcs[0].get('spec') or {}).get('type') != 'ClusterIP':
        errors.append('exactly one ClusterIP Service expected')
    deps = kinds.get('Deployment') or []
    if len(deps) != 1:
        errors.append('exactly one Deployment expected')
    else:
        pod_spec = (((deps[0].get('spec') or {}).get('template') or {}).get('spec')) or {}
        containers = pod_spec.get('containers') or []
        if len(containers) != 1:
            errors.append('the Deployment must carry exactly one container')
        else:
            c = containers[0]
            img = c.get('image') or ''
            m = re.fullmatch(r'prom/prometheus@sha256:([0-9a-f]{64})', img)
            if not m:
                errors.append('scraper image must be prom/prometheus@sha256:<64-hex> (got %r) — never a floating tag' % img)
            else:
                cm = re.search(r'prom/prometheus@sha256:([0-9a-f]{64})', compose_text or '')
                if not cm:
                    errors.append('compose Prometheus pin not found — cannot cross-check the digest')
                elif cm.group(1) != m.group(1):
                    errors.append('scraper Prometheus digest drifted from the Compose pin (%s vs %s) — the two stores must run the same version' % (m.group(1)[:12], cm.group(1)[:12]))
            if pod_spec.get('serviceAccountName') != 'agentflow-kafka-metrics':
                errors.append('the Deployment must run as the agentflow-kafka-metrics ServiceAccount')
            res = c.get('resources') or {}
            if 'limits' not in res or 'requests' not in res:
                errors.append('the scraper container resources must be pinned (requests + limits)')
            if not c.get('readinessProbe') or not c.get('livenessProbe'):
                errors.append('the scraper container must carry readiness + liveness probes')
            if (pod_spec.get('securityContext') or {}).get('runAsNonRoot') is not True:
                errors.append('the scraper pod securityContext must pin runAsNonRoot: true')
    return errors
PYV4

# The credential scanner, shared by Gate 5 and the self-tests (sibling-gate
# pattern: file or tree walk, forbidden literal shapes).
read -r -d '' CRED_SCANNER <<'PYCRED' || true
import os, re

FORBIDDEN = [
    r'password\s*[:=]\s*["\']?[A-Za-z0-9+/=_-]{20,}',
    r'BEGIN\s+(RSA|OPENSSH|EC|DSA)\s+PRIVATE\s+KEY',
    r'sk-[A-Za-z0-9_-]{16,}',
    r'ghp_[A-Za-z0-9]{20,}',
    r'AKIA[0-9A-Z]{16}',
]

def scan_cred(path):
    """Return [(path, pattern)] hits for a file or a tree (yaml/json/sh/txt)."""
    targets = []
    if os.path.isfile(path):
        targets = [path]
    else:
        for dirpath, _dirnames, filenames in os.walk(path):
            for fn in filenames:
                if fn.endswith(('.yaml', '.yml', '.json', '.sh', '.txt', '.properties')):
                    targets.append(os.path.join(dirpath, fn))
    hits = []
    for t in targets:
        try:
            with open(t, encoding='utf-8') as fh:
                text = fh.read()
        except Exception:
            continue
        for pat in FORBIDDEN:
            if re.search(pat, text, flags=re.I):
                hits.append((t, pat))
    return hits
PYCRED

# The external-exposure scanner (directory tree), shared by Gate 4 and the
# self-tests — the scraper store is ClusterIP-only by construction.
read -r -d '' EXPOSURE_SCANNER <<'PYEXP' || true
import os

def scan_exposure(root):
    hits = []
    for dirpath, _dirnames, filenames in os.walk(root):
        for fn in filenames:
            if not fn.endswith(('.yaml', '.yml')):
                continue
            path = os.path.join(dirpath, fn)
            try:
                import yaml
                docs = list(yaml.safe_load_all(open(path, encoding='utf-8').read()))
            except Exception:
                continue
            for doc in docs:
                if not isinstance(doc, dict):
                    continue
                kind = doc.get('kind')
                if kind == 'Ingress':
                    hits.append((path, 'Ingress'))
                if kind == 'Service':
                    svc_type = ((doc.get('spec') or {}).get('type'))
                    if svc_type in ('NodePort', 'LoadBalancer'):
                        hits.append((path, 'Service/%s' % svc_type))
    return hits
PYEXP

log "-- Gate 1/8: kafka.yaml monitoring surface — metricsConfig + spec-level kafkaExporter, digest pins, bounded filters"
"$GATE_PYTHON" - "$(win "$KAFKA_CR")" <<PYEOF || fail "Gate 1: kafka.yaml monitoring surface check failed"
$V_KAFKA

import sys

with open(sys.argv[1], encoding='utf-8') as f:
    errors = validate_kafka(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> kafka.yaml: metricsConfig (javaagent) + spec.kafkaExporter (bounded, digest-pinned), no floating tag: OK')
PYEOF

log "-- Gate 2/8: JMX twin consistency — ConfigMap ruleset == compose twin, no hostPort in the ConfigMap"
"$GATE_PYTHON" - "$(win "$JMX_CM")" "$(win "$JMX_TWIN")" <<PYEOF || fail "Gate 2: JMX twin consistency check failed"
$V_TWINS

import sys

with open(sys.argv[1], encoding='utf-8') as f:
    cm_text = f.read()
with open(sys.argv[2], encoding='utf-8') as f:
    twin_text = f.read()
errors = validate_twins(cm_text, twin_text)
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> JMX twin: identical bounded rules in both stores, javaagent shape (no hostPort): OK')
PYEOF

log "-- Gate 3/8: scrape config — job set + node-exporter dns_sd, 15s, SD scoped to agentflow-kafka, rule_files glob, bounded relabeling"
"$GATE_PYTHON" - "$(win "$SCRAPE_CM")" <<PYEOF || fail "Gate 3: scrape config check failed"
$V_SCRAPE

import sys

with open(sys.argv[1], encoding='utf-8') as f:
    errors = validate_scrape(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> scrape config: jobs {kafka-jmx-exporter, kafka-exporter, node-exporter}, dns_sd node job (no RBAC widening), rule_files glob, SD scoped, source-bounded series: OK')
PYEOF

log "-- Gate 4/8: scraper workload + RBAC + compose-pin cross-check + no exposure kinds"
"$GATE_PYTHON" - "$(win "$SCRAPER")" "$(win "$NS_MANIFEST")" "$(win "$COMPOSE")" "$(win "$MON_DIR")" <<PYEOF || fail "Gate 4: scraper workload check failed"
$V_SCRAPER
$EXPOSURE_SCANNER

import sys

with open(sys.argv[1], encoding='utf-8') as f:
    text = f.read()
with open(sys.argv[2], encoding='utf-8') as f:
    ns_text = f.read()
with open(sys.argv[3], encoding='utf-8') as f:
    compose_text = f.read()
errors = validate_scraper(text, ns_text, compose_text)
hits = scan_exposure(sys.argv[4])
for path, what in hits:
    errors.append('%s in %s — the monitoring directory is ClusterIP-only by construction' % (what, path))
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> scraper: Namespace/SA/Role(pods get/list/watch)/RoleBinding/ClusterIP Service, digest pin == compose pin, no ClusterRole/exposure: OK')
PYEOF

log "-- Gate 5/8: node-exporter manifest — headless Service + DaemonSet, least privilege, bounded label surface"
"$GATE_PYTHON" - "$(win "$NODE_EXPORTER")" <<PYEOF || fail "Gate 5: node-exporter manifest check failed"
$V_NODE_EXPORTER

import sys

with open(sys.argv[1], encoding='utf-8') as f:
    errors = validate_node_exporter(f.read())
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> node-exporter: headless Service + DaemonSet, digest-pinned, non-root, read-only hostPaths, collector exclusions bound the labels: OK')
PYEOF

log "-- Gate 6/8: alert rules — disk-pressure rule shape + rules-volume/rule_files cross-checks"
"$GATE_PYTHON" - "$(win "$RULES_CM")" "$(win "$SCRAPE_CM")" "$(win "$SCRAPER")" <<PYEOF || fail "Gate 6: alert rules check failed"
$V_RULES

import sys

with open(sys.argv[1], encoding='utf-8') as f:
    rules_text = f.read()
with open(sys.argv[2], encoding='utf-8') as f:
    scrape_text = f.read()
with open(sys.argv[3], encoding='utf-8') as f:
    scraper_text = f.read()
errors = validate_rules(rules_text, scrape_text, scraper_text)
if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> alert rules: AgentFlowKafkaNodeDiskPressure (node_filesystem expr, sustained for, severity, runbook), rules volume mounted at the rule_files dir: OK')
PYEOF

log "-- Gate 7/8: no credential material in the monitoring tree or kafka.yaml"
"$GATE_PYTHON" - "$(win "$MON_DIR")" "$(win "$KAFKA_CR")" <<PYEOF || fail "Gate 7: credential scan failed"
$CRED_SCANNER

import sys

hits = scan_cred(sys.argv[1]) + scan_cred(sys.argv[2])
if hits:
    for path, pat in hits:
        print('FAIL: credential-like material %r in %s' % (pat, path), file=sys.stderr)
    sys.exit(1)
print('==> no credential literals, no private-key material, no API-key shapes in infra/kafka/monitoring/ or kafka.yaml: OK')
PYEOF

log "-- Gate 8/8: self-tests — planted tampering must FAIL (in memory, never a file edit)"
"$GATE_PYTHON" - "$(win "$KAFKA_CR")" "$(win "$JMX_CM")" "$(win "$JMX_TWIN")" "$(win "$SCRAPE_CM")" "$(win "$SCRAPER")" "$(win "$NODE_EXPORTER")" "$(win "$RULES_CM")" "$(win "$NS_MANIFEST")" "$(win "$COMPOSE")" <<PYEOF || fail "Gate 8: self-tests rejected (the gate cannot fail — worse than no gate)"
$V_KAFKA
$V_TWINS
$V_SCRAPE
$V_SCRAPER
$V_NODE_EXPORTER
$V_RULES
$CRED_SCANNER
$EXPOSURE_SCANNER

import os, sys, tempfile

kafka_path, cm_path, twin_path, scrape_path, scraper_path, ne_path, rules_path, ns_path, compose_path = sys.argv[1:10]
with open(kafka_path, encoding='utf-8') as f:
    kafka_original = f.read()
with open(cm_path, encoding='utf-8') as f:
    cm_original = f.read()
with open(twin_path, encoding='utf-8') as f:
    twin_original = f.read()
with open(scrape_path, encoding='utf-8') as f:
    scrape_original = f.read()
with open(scraper_path, encoding='utf-8') as f:
    scraper_original = f.read()
with open(ne_path, encoding='utf-8') as f:
    ne_original = f.read()
with open(rules_path, encoding='utf-8') as f:
    rules_original = f.read()
with open(ns_path, encoding='utf-8') as f:
    ns_original = f.read()
with open(compose_path, encoding='utf-8') as f:
    compose_original = f.read()

def planted(src, old, new):
    assert old in src, 'anchor missing: %r' % old
    return src.replace(old, new, 1)

cases = []

# 6a. floating tag — the broker image downgraded to a tag (the operator-default
#     shape observed in the drill).
planted_tag = planted(kafka_original,
    'quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a',
    'quay.io/strimzi/kafka:1.3.1-kafka-4.3.2')
cases.append(('floating image tag', validate_kafka(planted_tag)))

# 6b. unbounded exporter filters — topicRegex opened to every topic.
planted_regex = planted(kafka_original, r"topicRegex: '^agentflow\.'", "topicRegex: '.*'")
cases.append(('unbounded topicRegex', validate_kafka(planted_regex)))

# 6c. metricsConfig type flip.
planted_type = planted(kafka_original, 'type: jmxPrometheusExporter', 'type: JmxExporter')
cases.append(('metricsConfig type flip', validate_kafka(planted_type)))

# 6d. wrong-level kafkaExporter (under spec.kafka — the strict-decoding trap).
planted_level = planted(kafka_original, '  kafkaExporter:\n    image:', '  kafkaExporterX:\n    image:')
cases.append(('kafkaExporter key renamed (missing)', validate_kafka(planted_level)))

# 6e. twin drift — the ConfigMap ruleset diverges from the compose twin.
planted_drift = planted(cm_original, 'lowercaseOutputName: true', 'lowercaseOutputName: false')
cases.append(('twin drift (lowercaseOutputName)', validate_twins(planted_drift, twin_original)))

# 6f. hostPort planted into the ConfigMap (javaagent shape violation).
planted_hostport = planted(cm_original, '    rules:', '    hostPort: 9997\n    rules:')
cases.append(('hostPort plant in ConfigMap', validate_twins(planted_hostport, twin_original)))

# 6g. SD namespace widening — kube-system joins the scrape scope.
planted_ns = planted(scrape_original, 'names:\n                - agentflow-kafka', 'names:\n                - agentflow-kafka\n                - kube-system')
cases.append(('SD namespace widening', validate_scrape(planted_ns)))

# 6h. job rename — the job set no longer matches the declared surfaces.
planted_job = planted(scrape_original, '- job_name: kafka-exporter', '- job_name: kafka-exporterX')
cases.append(('job set mutation', validate_scrape(planted_job)))

# 6i. verbs wildcard — the SD Role stops being least privilege.
planted_verbs = planted(scraper_original, 'verbs: ["get", "list", "watch"]', 'verbs: ["*"]')
cases.append(('Role verbs wildcard', validate_scraper(planted_verbs, ns_original, compose_original)))

# 6j. planted ClusterRole — cluster-scoped SD privilege.
planted_cr = scraper_original + '\n---\napiVersion: rbac.authorization.k8s.io/v1\nkind: ClusterRole\nmetadata:\n  name: planted\nrules: []\n'
cases.append(('planted ClusterRole', validate_scraper(planted_cr, ns_original, compose_original)))

# 6k. scraper image flipped to a floating tag.
planted_img = planted(scraper_original,
    'prom/prometheus@sha256:76947e7ef22f8a698fc638f706685909be425dbe09bd7a2cd7aca849f79b5f64',
    'prom/prometheus:v3.8.0')
cases.append(('scraper floating image tag', validate_scraper(planted_img, ns_original, compose_original)))

# 6l. planted credential — the scanner must find it (temp tree, never a file edit).
with tempfile.TemporaryDirectory() as td:
    with open(os.path.join(td, 'planted-secret.yaml'), 'w') as fh:
        fh.write('apiVersion: v1\nkind: Secret\nmetadata:\n  name: planted\ndata:\n  pw: U3VwZXJTZWNyZXQxMjM0NTY=\nstringData:\n  password: Sup3rS3cretValue1234567890\n')
    cred_hits = scan_cred(td)
if not cred_hits:
    print('  %-38s — SCANNER MISSED (self-test failure!)' % 'planted credential')
    sys.exit(1)
print('  %-38s — REJECTED (scanner finds %d hit(s))' % ('planted credential', len(cred_hits)))

# 6m. planted NodePort — the exposure scanner must find it (temp tree).
planted_np = scraper_original + '\n---\napiVersion: v1\nkind: Service\nmetadata:\n  name: planted\n  namespace: monitoring\nspec:\n  type: NodePort\n'
with tempfile.TemporaryDirectory() as td:
    with open(os.path.join(td, 'planted-nodeport.yaml'), 'w') as fh:
        fh.write(planted_np)
    hits = scan_exposure(td)
if not hits:
    print('  %-38s — SCANNER MISSED (self-test failure!)' % 'planted NodePort')
    sys.exit(1)
print('  %-38s — REJECTED (scanner finds %d hit(s))' % ('planted NodePort', len(hits)))

# --- S15-55 plantings: the node-exporter source + the in-cluster rules. ---

# 6n. node-exporter floating tag.
planted_ne_tag = planted(ne_original,
    'prom/node-exporter@sha256:dbb30baa213b9a8c9aff7fe00c124ec371752c92215f014ec6f26159e9c55ff3',
    'prom/node-exporter:v1.10.0')
cases.append(('node-exporter floating tag', validate_node_exporter(planted_ne_tag)))

# 6o. privileged plant in the node-exporter container.
planted_ne_priv = planted(ne_original, 'allowPrivilegeEscalation: false', 'allowPrivilegeEscalation: false\n            privileged: true')
cases.append(('node-exporter privileged plant', validate_node_exporter(planted_ne_priv)))

# 6p. writable hostPath mount (the first readOnly: true is the root mount).
planted_ne_ro = planted(ne_original, 'readOnly: true', 'readOnly: false')
cases.append(('node-exporter writable hostPath', validate_node_exporter(planted_ne_ro)))

# 6q. rules severity flip.
planted_sev = planted(rules_original, '              severity: warning', '              severity: bogus')
cases.append(('rules severity flip', validate_rules(planted_sev, scrape_original, scraper_original)))

# 6r. rules for: removed — an instant alert would page on a spike.
planted_for = planted(rules_original, '            for: 5m', '            forX: 5m')
cases.append(('rules missing for:', validate_rules(planted_for, scrape_original, scraper_original)))

# 6s. rules runbook_url pointing elsewhere.
planted_rb = planted(rules_original, 'docs/runbooks/kafka-operations.md', 'docs/runbooks/wrong.md')
cases.append(('rules wrong runbook_url', validate_rules(planted_rb, scrape_original, scraper_original)))

# 6t. rules alert renamed — the pinned disk-pressure alert missing.
planted_an = planted(rules_original, 'alert: AgentFlowKafkaNodeDiskPressure', 'alert: AgentFlowKafkaNodeDiskPressureX')
cases.append(('rules alert renamed', validate_rules(planted_an, scrape_original, scraper_original)))

# 6u. node-exporter scrape job widened with kubernetes_sd (RBAC posture).
planted_sd = planted(scrape_original, '      - job_name: node-exporter\n        dns_sd_configs:', '      - job_name: node-exporter\n        kubernetes_sd_configs:\n          - role: pod\n        dns_sd_configs:')
cases.append(('node-exporter job RBAC widening', validate_scrape(planted_sd)))

# 6v. node-exporter dns name pointing elsewhere.
planted_dns = planted(scrape_original, 'agentflow-kafka-node-exporter.monitoring.svc.cluster.local', 'agentflow-kafka-node-exporterX.monitoring.svc.cluster.local')
cases.append(('node-exporter wrong dns name', validate_scrape(planted_dns)))

# 6w. rule_files glob path flipped — the rules would never load.
planted_rf = planted(scrape_original, '- /etc/prometheus/rules/*.yaml', '- /etc/prometheus/wrong/*.yaml')
cases.append(('rule_files path flip', validate_scrape(planted_rf)))

# 6x. scraper rules volume renamed — the ConfigMap would never mount.
planted_rv = planted(scraper_original, 'name: agentflow-kafka-prometheus-rules', 'name: agentflow-kafka-prometheus-rulesX')
cases.append(('scraper rules volume renamed', validate_rules(rules_original, scrape_original, planted_rv)))

for name, errors in cases:
    if errors:
        print('  %-38s — REJECTED (%s)' % (name, '; '.join(errors[:1])))
    else:
        print('  %-38s — CHECKER ACCEPTED (self-test failure!)' % name)
        sys.exit(1)

print('==> self-tests reject floating tags, unbounded filters, type/level flips, twin drift, hostPort plants, SD widening, job mutation, verbs wildcards, planted ClusterRole/credential/NodePort, node-exporter tag/privileged/writable-mount plants, rules severity/for/runbook/alert-name flips, RBAC-widening node job, wrong dns name, rule_files flip, rules-volume rename: OK')
PYEOF

echo
echo "==> KAFKA MONITORING GATE: PASS"
log "kafka.yaml surface, JMX twin consistency, scrape config, scraper RBAC + compose pin, node-exporter manifest, alert rules, no credential material, self-tests reject planted tampering"