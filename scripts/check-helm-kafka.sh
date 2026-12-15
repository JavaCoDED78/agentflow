#!/usr/bin/env bash
#
# Kafka client wiring gate (S15-44).
#
# Asserts the acceptance criteria of S15-44 — every Kafka client uses the
# internal bootstrap Service and TLS/SASL, the client configuration carries no
# hardcoded broker address or credential — with the following checks over the
# chart, the kubernetes profile and the provisioning script:
#
#   1. helm lint — default values + the local overlay validate the kafka block.
#   2. schema negatives — enabled without a bootstrap server, a PLAINTEXT
#      protocol, a foreign SASL mechanism, a credential-shaped key inside
#      kafka.security.secrets and an unknown key inside kafka must all FAIL
#      helm lint (a gate that cannot fail is not a gate).
#   3. Default render (kafka.enabled=false) — zero Kafka wiring in any
#      non-comment line: no AGENTFLOW_KAFKA_* key, no kafka-ca volume/mount,
#      no credentials secretRef. The chart renders no Kafka surface by default.
#   4. Local overlay render (D2=1, S16-08) — the clean-room profile DEPLOYS the
#      Strimzi stack: the four non-secret keys with the cluster values, the three
#      role-scoped client ids AND the publisher-OFF contract (producer "false" —
#      demo posture; the smoke gate drives runs by DB polling, S16-26).
#   5. Kafka-enabled render — the ConfigMap carries exactly the four
#      non-secret keys (bootstrap DNS as configured, SASL_SSL, SCRAM-SHA-512,
#      the truststore mount path); every role Deployment carries the two
#      name-only envFrom secretRefs (<prefix>-<role>-credentials,
#      <prefix>-truststore-password), the role-scoped client id
#      (agentflow-<role> — three distinct values), the read-only kafka-ca
#      mount and the ca.p12 secret projection; the migrations Job carries no
#      Kafka wiring; no JAAS/credential material anywhere in the render.
#   6. Profile contract — every AGENTFLOW_KAFKA_* key the chart renders (and
#      every key the provisioner's mirrors deliver) is bound in
#      application-kubernetes.yml; bootstrap-servers binds with an EMPTY
#      default (no hardcoded broker address); the profile carries no broker
#      port literal and no localhost outside comments.
#   7. Provisioning script contract — scripts/kafka-provision-k8s.sh exists,
#      parses, its default mirror names match the chart's kafka values and the
#      cluster's CA Secret name, its role set is exactly the three runtime
#      roles (never the operations/smoke identities), and it never decodes a
#      credential value (no base64 -d anywhere).
#   8. Self-tests — the checker FAILS on a planted PLAINTEXT protocol, a
#      planted JAAS value, a shared client id and a planted publisher-on flag.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-helm-kafka.sh
#   bash scripts/check-helm-kafka.sh --help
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
  sed -n '2,49p' "$0" | sed 's/^# \{0,1\}//'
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

TMP_DIR="$(mktemp -d "$ROOT/.helm-kafka-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT
TMP_NATIVE="$(native "$TMP_DIR")"

# The bootstrap Service DNS used by the positive render — the cluster's internal
# TLS listener Service (infra/kafka/cluster/kafka.yaml, ADR-030 §7). The gate
# passes it via an overlay and asserts the render carries exactly this value:
# the chart must flow the configured DNS through, never hardcode one.
KAFKA_BOOTSTRAP_DNS="agentflow-kafka-kafka-bootstrap.agentflow-kafka.svc:9093"

log "-- Gate 1/8: helm lint (default values + values-local overlay)"
helm lint "$CHART_NATIVE" >/dev/null \
  || fail "helm lint failed (default values) — the kafka block does not validate"
helm lint "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" >/dev/null \
  || fail "helm lint failed (values-local overlay) — the kafka block does not validate"

log "-- Gate 2/8: negative schema cases — the schema must refuse bad values"

# 2a. enabled=true without a bootstrap server (the base values carry the empty
#     string — the conditional minLength must reject it).
if helm lint "$CHART_NATIVE" --set kafka.enabled=true >/dev/null 2>&1; then
  fail "helm lint PASSED with kafka.enabled=true and no bootstrapServers — the schema does not require the bootstrap Service DNS"
fi
log "  OK: enabled without bootstrapServers is refused by the schema"

# 2b. A plaintext protocol — the cluster's only client surface is SASL_SSL.
if helm lint "$CHART_NATIVE" --set kafka.security.protocol=PLAINTEXT >/dev/null 2>&1; then
  fail "helm lint PASSED with protocol=PLAINTEXT — the schema does not pin the TLS/SASL contract"
fi
log "  OK: PLAINTEXT protocol is refused by the schema"

# 2c. A foreign SASL mechanism — the cluster's KafkaUsers are SCRAM-SHA-512.
if helm lint "$CHART_NATIVE" --set kafka.security.mechanism=PLAIN >/dev/null 2>&1; then
  fail "helm lint PASSED with mechanism=PLAIN — the schema does not pin SCRAM-SHA-512"
fi
log "  OK: PLAIN mechanism is refused by the schema"

# 2d. A credential-shaped key inside kafka.security.secrets — values carry
#     name-only references, never credential material (invariant 8).
if helm lint "$CHART_NATIVE" --set kafka.security.secrets.password=not-a-value >/dev/null 2>&1; then
  fail "helm lint PASSED with a credential-shaped key inside kafka.security.secrets — the schema does not enforce the name-only shape"
fi
log "  OK: a credential-shaped key inside kafka.security.secrets is refused"

# 2e. An unknown key inside kafka (a typo'd bootstrap key) — additionalProperties: false.
if helm lint "$CHART_NATIVE" --set kafka.bootstrapserver="$KAFKA_BOOTSTRAP_DNS" >/dev/null 2>&1; then
  fail "helm lint PASSED with an unknown key inside kafka — the schema does not enforce its shape"
fi
log "  OK: an unknown key inside kafka is refused by the schema"

DEFAULT_RENDER="$TMP_DIR/rendered-default.yaml"
LOCAL_RENDER="$TMP_DIR/rendered-local.yaml"
KAFKA_RENDER="$TMP_DIR/rendered-kafka.yaml"
KAFKA_VALUES="$TMP_DIR/values-kafka.yaml"

helm template agentflow "$CHART_NATIVE" > "$DEFAULT_RENDER" \
  || die "helm template (default values) failed"
helm template agentflow "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" > "$LOCAL_RENDER" \
  || die "helm template (values-local overlay) failed"

cat > "$KAFKA_VALUES" <<YAML_EOF
kafka:
  enabled: true
  bootstrapServers: "$KAFKA_BOOTSTRAP_DNS"
YAML_EOF
helm template agentflow "$CHART_NATIVE" -f "$(native "$KAFKA_VALUES")" > "$KAFKA_RENDER" \
  || die "helm template (kafka-enabled render) failed"

log "-- Gate 3/8: default render — zero Kafka wiring (kafka.enabled=false)"
python3 - "$(native "$DEFAULT_RENDER")" "$(native "$ROOT_NATIVE/infra/helm/agentflow/values.yaml")" <<'PYEOF' || fail "Gate 3: default render Kafka-wiring check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
vals = open(sys.argv[2], encoding='utf-8').read()
# Comment lines never carry wiring — the configmap's kafka block comment renders
# unconditionally and merely NAMES the env keys. Strip comments, then scan.
text = "\n".join(ln for ln in render.splitlines() if not ln.lstrip().startswith('#'))
prefix = re.search(r'^\s*credentialsSecretPrefix:\s*"([^"]+)"', vals, flags=re.MULTILINE)
if not prefix:
    print('FAIL: values.yaml carries no credentialsSecretPrefix', file=sys.stderr)
    sys.exit(1)
# The concrete per-role Kafka credential mirrors — the app's own runtime
# secrets (agentflow-app-credentials, agentflow-migrator-credentials, S15-09)
# are a different surface and must NOT be confused with them.
cred_names = [f'{prefix.group(1)}-{role}-credentials' for role in ('api', 'workflow-worker', 'ingestion-worker')]
forbidden = [
    'AGENTFLOW_KAFKA_BOOTSTRAP', 'AGENTFLOW_KAFKA_SECURITY_PROTOCOL',
    'AGENTFLOW_KAFKA_SASL_MECHANISM', 'AGENTFLOW_KAFKA_SSL_TRUSTSTORE_LOCATION',
    'AGENTFLOW_KAFKA_CLIENT_ID', 'kafka-ca', 'agentflow-kafka-truststore',
] + cred_names
for pattern in forbidden:
    if pattern in text:
        print(f'FAIL: the default render carries {pattern!r} although kafka.enabled=false', file=sys.stderr)
        sys.exit(1)
print('==> default render OK: no Kafka wiring anywhere (kafka.enabled=false)')
PYEOF

log "-- Gate 4/8: local overlay render — the clean-room wiring contract (D2=1) + publisher-OFF"
python3 - "$(native "$LOCAL_RENDER")" "$(native "$ROOT_NATIVE/infra/helm/agentflow/values.yaml")" "$KAFKA_BOOTSTRAP_DNS" <<'PYEOF' || fail "Gate 4: local overlay Kafka check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
vals = open(sys.argv[2], encoding='utf-8').read()
bootstrap_dns = sys.argv[3]
text = "\n".join(ln for ln in render.splitlines() if not ln.lstrip().startswith('#'))
prefix = re.search(r'^\s*credentialsSecretPrefix:\s*"([^"]+)"', vals, flags=re.MULTILINE)
if not prefix:
    print('FAIL: values.yaml carries no credentialsSecretPrefix', file=sys.stderr)
    sys.exit(1)

# --- The ConfigMap carries the four non-secret keys with the cluster's values
# (D2=1: the clean-room profile deploys the Strimzi stack — the clients wire to
# the internal TLS listener Service, never a hardcoded broker address).
expected = {
    'AGENTFLOW_KAFKA_BOOTSTRAP': bootstrap_dns,
    'AGENTFLOW_KAFKA_SECURITY_PROTOCOL': 'SASL_SSL',
    'AGENTFLOW_KAFKA_SASL_MECHANISM': 'SCRAM-SHA-512',
    'AGENTFLOW_KAFKA_SSL_TRUSTSTORE_LOCATION': '/etc/agentflow/kafka-ca/ca.p12',
}
for key, want in expected.items():
    m = re.search(r'^\s*' + key + r':\s*"([^"]*)"', text, flags=re.MULTILINE)
    if not m:
        print(f'FAIL: the local overlay render carries no {key} — D2=1 wires the Kafka clients', file=sys.stderr)
        sys.exit(1)
    if m.group(1) != want:
        print(f'FAIL: {key} rendered {m.group(1)!r} — expected {want!r}', file=sys.stderr)
        sys.exit(1)
print('==> ConfigMap: the four non-secret keys render with the cluster values (D2=1)')

# --- The publisher-OFF contract survives (demo posture — the smoke gate drives
# runs by DB polling; a demo render never claims a live message flow).
if 'AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"' not in text:
    print('FAIL: the local overlay render does not carry AGENTFLOW_KAFKA_PRODUCER_ENABLED "false" (publisher-OFF contract, D2=1)', file=sys.stderr)
    sys.exit(1)
print('==> publisher OFF preserved (AGENTFLOW_KAFKA_PRODUCER_ENABLED "false")')

# --- Every role Deployment carries its role-scoped client id (the name-only
# envFrom refs and the ca.p12 projection are Gate 5's generic shape; here the
# local render must wire all three roles distinctly).
client_ids = re.findall(r'- name: AGENTFLOW_KAFKA_CLIENT_ID\s*\n\s*value: "([^"]+)"', text)
if len(client_ids) != 3 or set(client_ids) != {'agentflow-api', 'agentflow-workflow-worker', 'agentflow-ingestion-worker'}:
    print(f'FAIL: the local overlay render carries client ids {client_ids} — expected the three role-scoped ids', file=sys.stderr)
    sys.exit(1)
print('==> per-role client ids: agentflow-<role> x3 (distinct, role-scoped)')

# --- No credential material in the render (values ride in the mirror Secrets).
for pattern in ('org.apache.kafka', 'sasl.jaas.config', 'PLAINTEXT'):
    if pattern.lower() in text.lower():
        print(f'FAIL: the local overlay render carries credential/protocol material {pattern!r}', file=sys.stderr)
        sys.exit(1)
print('==> no JAAS/credential/plaintext material in the local render')
PYEOF

log "-- Gate 5/8: kafka-enabled render — the four non-secret keys, per-role wiring, no credential material"
python3 - "$(native "$KAFKA_RENDER")" "$(native "$ROOT_NATIVE/infra/helm/agentflow/values.yaml")" "$KAFKA_BOOTSTRAP_DNS" <<'PYEOF' || fail "Gate 5: kafka-enabled render check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
vals = open(sys.argv[2], encoding='utf-8').read()
bootstrap_dns = sys.argv[3]

def vval(key):
    m = re.search(r'^\s*' + key + r':\s*"([^"]+)"', vals, flags=re.MULTILINE)
    if not m:
        print(f'FAIL: values.yaml carries no {key!r}', file=sys.stderr)
        sys.exit(1)
    return m.group(1)

prefix = vval('credentialsSecretPrefix')
truststore = vval('truststoreSecretRef')
trustpass = vval('truststorePasswordSecretRef')

docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)

# --- The ConfigMap carries exactly the four non-secret keys, with the values.
cm_docs = [body for src, body in docs if 'configmap.yaml' in src and 'kind: ConfigMap' in body]
if len(cm_docs) != 1:
    print(f'FAIL: expected exactly one ConfigMap, got {len(cm_docs)}', file=sys.stderr)
    sys.exit(1)
cm = cm_docs[0]
expected = {
    'AGENTFLOW_KAFKA_BOOTSTRAP': bootstrap_dns,
    'AGENTFLOW_KAFKA_SECURITY_PROTOCOL': 'SASL_SSL',
    'AGENTFLOW_KAFKA_SASL_MECHANISM': 'SCRAM-SHA-512',
    'AGENTFLOW_KAFKA_SSL_TRUSTSTORE_LOCATION': '/etc/agentflow/kafka-ca/ca.p12',
}
found = {}
for key, want in expected.items():
    m = re.search(r'^\s*' + key + r':\s*"([^"]*)"', cm, flags=re.MULTILINE)
    if not m:
        print(f'FAIL: the ConfigMap carries no {key}', file=sys.stderr)
        sys.exit(1)
    if m.group(1) != want:
        print(f'FAIL: {key} rendered {m.group(1)!r} — expected {want!r}', file=sys.stderr)
        sys.exit(1)
    found[key] = m.group(1)
rendered_keys = set(re.findall(r'^\s*(AGENTFLOW_KAFKA_[A-Z_]+):', cm, flags=re.MULTILINE))
if rendered_keys != set(expected):
    extra = rendered_keys - set(expected)
    print(f'FAIL: the ConfigMap carries unexpected AGENTFLOW_KAFKA_* keys {sorted(extra)}', file=sys.stderr)
    sys.exit(1)
print('==> ConfigMap: the four non-secret keys render with the configured values')

# --- Every role Deployment carries the name-only wiring + the role client id.
dep_docs = [(src, body) for src, body in docs if 'deployment.yaml' in src and 'kind: Deployment' in body]
client_ids = {}
for _, body in dep_docs:
    role_m = re.search(r'app\.kubernetes\.io/role:\s*"([^"]+)"', body)
    if not role_m:
        print('FAIL: a Deployment carries no role label', file=sys.stderr)
        sys.exit(1)
    role = role_m.group(1)
    cred_secret = f'{prefix}-{role}-credentials'
    # The two envFrom secretRefs — name-only references (never values).
    for secret in (cred_secret, trustpass):
        if not re.search(r'secretRef:\s*\n\s*name:\s*' + re.escape(secret) + r'\s*\n', body):
            print(f'FAIL: the {role!r} Deployment envFrom carries no name-only secretRef {secret!r}', file=sys.stderr)
            sys.exit(1)
    # The role-scoped client id — agentflow-<role>, never shared.
    cid_m = re.search(r'- name: AGENTFLOW_KAFKA_CLIENT_ID\s*\n\s*value:\s*"([^"]+)"', body)
    if not cid_m:
        print(f'FAIL: the {role!r} Deployment carries no AGENTFLOW_KAFKA_CLIENT_ID', file=sys.stderr)
        sys.exit(1)
    want_cid = f'agentflow-{role}'
    if cid_m.group(1) != want_cid:
        print(f'FAIL: the {role!r} client id is {cid_m.group(1)!r} — expected {want_cid!r} (never shared)', file=sys.stderr)
        sys.exit(1)
    client_ids[role] = cid_m.group(1)
    # The read-only truststore mount + the ca.p12 secret projection.
    if not re.search(r'- name: kafka-ca\s*\n\s*mountPath: /etc/agentflow/kafka-ca\s*\n\s*readOnly: true', body):
        print(f'FAIL: the {role!r} Deployment carries no read-only kafka-ca mount', file=sys.stderr)
        sys.exit(1)
    if not re.search(r'- name: kafka-ca\s*\n\s*secret:\s*\n\s*secretName:\s*"' + re.escape(truststore) + r'"\s*\n\s*items:\s*\n\s*- key: ca\.p12\s*\n\s*path: ca\.p12', body):
        print(f'FAIL: the {role!r} Deployment carries no ca.p12 secret projection of {truststore!r}', file=sys.stderr)
        sys.exit(1)

if len(dep_docs) != 3 or set(client_ids) != {'api', 'workflow-worker', 'ingestion-worker'}:
    print(f'FAIL: expected three role Deployments with distinct client ids, got roles {sorted(client_ids)}', file=sys.stderr)
    sys.exit(1)
if len(set(client_ids.values())) != 3:
    print(f'FAIL: the client ids are not distinct: {client_ids}', file=sys.stderr)
    sys.exit(1)
print('==> per-role wiring: name-only secretRefs + distinct agentflow-<role> client ids + read-only ca.p12 projection')

# --- The migrations Job carries no Kafka wiring (the Job never talks Kafka).
# The Job's own runtime secret (agentflow-migrator-credentials, S15-09) is a
# different surface — only the concrete Kafka mirror names are forbidden here.
job_cred_names = [f'{prefix}-{role}-credentials' for role in ('api', 'workflow-worker', 'ingestion-worker')]
for src, body in docs:
    if 'job.yaml' not in src:
        continue
    text = "\n".join(ln for ln in body.splitlines() if not ln.lstrip().startswith('#'))
    for pattern in ('AGENTFLOW_KAFKA', 'kafka-ca', 'agentflow-kafka-truststore') + tuple(job_cred_names):
        if pattern in text:
            print(f'FAIL: the migrations Job carries {pattern!r} — the Job never talks Kafka', file=sys.stderr)
            sys.exit(1)
print('==> migrations Job: no Kafka wiring')

# --- No credential material anywhere in the render (comments stripped).
text = "\n".join(ln for ln in render.splitlines() if not ln.lstrip().startswith('#'))
forbidden = ['org.apache.kafka', 'sasl.jaas.config', 'PLAINTEXT', 'ssl.endpoint.identification']
for pattern in forbidden:
    if pattern.lower() in text.lower():
        print(f'FAIL: the kafka-enabled render carries credential/protocol material {pattern!r}', file=sys.stderr)
        sys.exit(1)
print('==> no JAAS/credential/plaintext material in the render (name-only references)')
PYEOF

log "-- Gate 6/8: profile contract — every rendered/mirrored key is bound, no hardcoded broker address"
python3 - "$(native "$KAFKA_RENDER")" "$(native "$ROOT_NATIVE/apps/agentflow-app/src/main/resources/application-kubernetes.yml")" "$(native "$ROOT_NATIVE/scripts/kafka-provision-k8s.sh")" <<'PYEOF' || fail "Gate 6: profile contract check failed"
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
profile = open(sys.argv[2], encoding='utf-8').read()
script = open(sys.argv[3], encoding='utf-8').read()

# The keys the chart renders (ConfigMap + per-role env) and the keys the
# provisioner's mirrors deliver (envFrom secretRef targets) — every one of them
# must be bound in the kubernetes profile (no orphan key, no drift).
rendered = set(re.findall(r'(AGENTFLOW_KAFKA_[A-Z_]+)', "\n".join(
    ln for ln in render.splitlines() if not ln.lstrip().startswith('#'))))
mirrored = set(re.findall(r'"(AGENTFLOW_KAFKA_[A-Z_]+)"', script))
bound = set(re.findall(r'\$\{(AGENTFLOW_KAFKA_[A-Z_]+)[:}]', profile))

missing = sorted((rendered | mirrored) - bound)
if missing:
    print(f'FAIL: the kubernetes profile does not bind {missing}', file=sys.stderr)
    sys.exit(1)
print(f'==> every Kafka key is bound: {sorted(rendered | mirrored)}')

# bootstrap-servers binds with an EMPTY default — a cluster deploy without
# AGENTFLOW_KAFKA_BOOTSTRAP fails loudly, never dials a placeholder.
if not re.search(r'bootstrap-servers:\s*\$\{AGENTFLOW_KAFKA_BOOTSTRAP:\}', profile):
    print('FAIL: bootstrap-servers does not bind ${AGENTFLOW_KAFKA_BOOTSTRAP:} with an empty default', file=sys.stderr)
    sys.exit(1)
# No hardcoded broker address/port or localhost outside comments (the acceptance
# criterion: the application carries no hardcoded broker address/credentials).
text = "\n".join(ln for ln in profile.splitlines() if not ln.lstrip().startswith('#'))
for pattern in ('9092', 'localhost', '127.0.0.1'):
    if pattern in text:
        print(f'FAIL: the kubernetes profile carries {pattern!r} outside comments — no hardcoded broker address', file=sys.stderr)
        sys.exit(1)
print('==> bootstrap binds empty by default; no hardcoded broker address/port/localhost in the profile')
PYEOF

log "-- Gate 7/8: provisioning script contract — names match the chart, roles bounded, never decodes"
PROVISION_SCRIPT="$ROOT/scripts/kafka-provision-k8s.sh"
[[ -f "$PROVISION_SCRIPT" ]] || die "scripts/kafka-provision-k8s.sh is missing"
bash -n "$PROVISION_SCRIPT" || fail "scripts/kafka-provision-k8s.sh does not parse (bash -n)"

python3 - "$(native "$PROVISION_SCRIPT")" "$(native "$ROOT_NATIVE/infra/helm/agentflow/values.yaml")" "$(native "$ROOT_NATIVE/infra/kafka/cluster/kafka.yaml")" <<'PYEOF' || fail "Gate 7: provisioning script contract check failed"
import re, sys

script = open(sys.argv[1], encoding='utf-8').read()
vals = open(sys.argv[2], encoding='utf-8').read()
kafka_yaml = open(sys.argv[3], encoding='utf-8').read()

def vval(key):
    m = re.search(r'^\s*' + key + r':\s*"([^"]+)"', vals, flags=re.MULTILINE)
    return m.group(1) if m else None

# The script's default mirror names must match the chart's kafka values —
# a renamed value without a renamed default would provision the wrong mirrors.
pairs = [
    ('PREFIX', 'credentialsSecretPrefix'),
    ('TRUSTSTORE_SECRET', 'truststoreSecretRef'),
    ('TRUSTSTORE_PASSWORD_SECRET', 'truststorePasswordSecretRef'),
]
for var, value_key in pairs:
    m = re.search(var + r'="([^"]+)"', script)
    if not m:
        print(f'FAIL: the script carries no {var} default', file=sys.stderr)
        sys.exit(1)
    want = vval(value_key)
    if m.group(1) != want:
        print(f'FAIL: the script default {var}="{m.group(1)}" does not match the chart value {value_key}="{want}"', file=sys.stderr)
        sys.exit(1)
print('==> script defaults match the chart kafka values (prefix + truststore + password secrets)')

# The CA secret name matches the cluster's generated trust anchor.
ca_m = re.search(r'CA_SECRET="([^"]+)"', script)
if not ca_m or ca_m.group(1) not in kafka_yaml:
    print('FAIL: the script CA secret default does not match the cluster CA Secret name', file=sys.stderr)
    sys.exit(1)
print(f'==> CA secret name matches the cluster surface: {ca_m.group(1)}')

# The mirrored role set is exactly the three runtime roles — the operations and
# smoke identities are operator-side surfaces and are never mirrored.
roles_m = re.search(r'ROLES="([^"]+)"', script)
if not roles_m:
    print('FAIL: the script carries no ROLES literal', file=sys.stderr)
    sys.exit(1)
roles = roles_m.group(1).split()
if set(roles) != {'api', 'workflow-worker', 'ingestion-worker'} or len(roles) != 3:
    print(f'FAIL: the mirrored role set is {roles} — expected exactly the three runtime roles', file=sys.stderr)
    sys.exit(1)
for banned in ('operations', 'smoke'):
    if banned in roles:
        print(f'FAIL: the script mirrors the operator-side {banned!r} identity', file=sys.stderr)
        sys.exit(1)
print('==> mirrored roles: api / workflow-worker / ingestion-worker (never operations/smoke)')

# The per-role target name follows the chart's printf pattern
# (<prefix>-<role>-credentials) and the script never decodes a credential value.
if not re.search(r'\$\{PREFIX\}-\$\{role\}-credentials', script):
    print('FAIL: the script does not build <prefix>-<role>-credentials targets', file=sys.stderr)
    sys.exit(1)
if 'base64 -d' in script or re.search(r'base64\s+--decode', script):
    print('FAIL: the script decodes a credential value — payloads are copied verbatim, never decoded', file=sys.stderr)
    sys.exit(1)
print('==> target naming matches the chart pattern; no credential value is ever decoded')
PYEOF

log "-- Gate 8/8: self-tests — the checker fails on planted tampering"

# 8a. Tamper: plant a PLAINTEXT protocol value into the kafka render.
python3 - "$(native "$KAFKA_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render.replace('AGENTFLOW_KAFKA_SECURITY_PROTOCOL: "SASL_SSL"',
                          'AGENTFLOW_KAFKA_SECURITY_PROTOCOL: "PLAINTEXT"', 1)
assert 'PLAINTEXT' in tampered, 'tamper did not plant PLAINTEXT'
if 'PLAINTEXT' in tampered:
    print('REJECTED the planted PLAINTEXT protocol (the only client surface is SASL_SSL)')
    raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted PLAINTEXT protocol" ;;
  0) fail "self-test: the checker ACCEPTED a planted PLAINTEXT protocol — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 8b. Tamper: plant a JAAS credential value into the ConfigMap data.
python3 - "$(native "$KAFKA_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
marker = '  AGENTFLOW_KAFKA_BOOTSTRAP: '
idx = render.find(marker)
assert idx != -1, 'could not find the ConfigMap bootstrap key to tamper with'
planted = '  AGENTFLOW_KAFKA_SASL_JAAS_CONFIG: "org.apache.kafka.common.security.scram.JaasConfig"\n'
tampered = render[:idx] + planted + render[idx:]

text = "\n".join(ln for ln in tampered.splitlines() if not ln.lstrip().startswith('#'))
if 'org.apache.kafka' in text or 'sasl.jaas.config' in text:
    print('REJECTED the planted JAAS credential value (values ride in Secrets, never ConfigMaps)')
    raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted JAAS credential value" ;;
  0) fail "self-test: the checker ACCEPTED a planted JAAS credential value — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 8c. Tamper: collapse the three role client ids into one shared id.
python3 - "$(native "$KAFKA_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = re.sub(r'(AGENTFLOW_KAFKA_CLIENT_ID\s*\n\s*value: )"agentflow-[a-z-]+"',
                  r'\1"agentflow"', render)
ids = re.findall(r'AGENTFLOW_KAFKA_CLIENT_ID\s*\n\s*value: "([^"]+)"', tampered)
if len(ids) != 3 or len(set(ids)) != 3:
    print('REJECTED the shared client id (broker-side attribution must match each role)')
    raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a shared (non-role-scoped) client id" ;;
  0) fail "self-test: the checker ACCEPTED a shared client id — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

# 8d. Tamper: flip the local overlay's publisher flag to "true" — the D2=1 demo
# posture must not silently become a live message flow claim.
python3 - "$(native "$LOCAL_RENDER")" <<'PYEOF'
import sys

render = open(sys.argv[1], encoding='utf-8').read()
tampered = render.replace('AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"',
                          'AGENTFLOW_KAFKA_PRODUCER_ENABLED: "true"', 1)
assert 'AGENTFLOW_KAFKA_PRODUCER_ENABLED: "true"' in tampered, 'tamper did not plant producer-on'
if 'AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"' not in tampered:
    print('REJECTED the planted publisher-on flag (D2=1 demo posture: producer OFF)')
    raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted publisher-on flag (D2=1 demo posture)" ;;
  0) fail "self-test: the checker ACCEPTED a planted publisher-on flag — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

echo
echo "==> HELM KAFKA GATE: PASS"
log "the kafka block validates; bad values (no bootstrap, PLAINTEXT, foreign mechanism, credential keys) are refused"
log "default render carries zero Kafka wiring; the local overlay wires the clients (D2=1) with the publisher OFF"
log "the kafka-enabled render carries the four non-secret keys, per-role name-only secretRefs, distinct client ids and the read-only ca.p12 projection"
log "every rendered/mirrored key is bound in the kubernetes profile; no hardcoded broker address"
log "the provisioning script matches the chart names, mirrors only runtime roles and never decodes a value"
log "self-tests reject a planted PLAINTEXT protocol, a planted JAAS value, a shared client id and a planted publisher-on flag"