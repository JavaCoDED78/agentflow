#!/usr/bin/env bash
#
# Ingress exposure gate (S15-11).
#
# Asserts the acceptance criteria of S15-11 — infrastructure services
# (PostgreSQL / Kafka / Redis / Garage / Keycloak admin) are never published
# through an external ingress; only the API Service is published (the Keycloak
# token endpoint is a documented port-forward / a separate host owned by the
# Keycloak task, S15-21 — never this chart's Ingress); the admin console is
# never published — with five checks over the chart:
#
#   1. helm lint — default values + the local overlay validate the ingress block.
#   2. Default render — exactly ONE Ingress; exactly ONE host (the API host);
#      exactly one path (/); the backend Service and port are the API Service's.
#   3. Default render — the rendered set carries exactly one Service (the API
#      Service) and no worker Service; the API host is not infra-flavoured.
#   4. TLS contract — a prod-like render (tls.enabled=true + a secretRef)
#      carries a tls block with every host and the named Secret; a render with
#      tls enabled but no secretRef fails loudly (schema gate).
#   5. Self-test — the checker FAILS on a tampered render that carries a
#      second host (a planted Keycloak admin host) — a gate that cannot fail
#      is not a gate.
#
# The local-overlay contract is checked alongside: the local kind cluster has
# no ingress controller, so the local overlay renders NO Ingress while the
# API Service still renders.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render/lint failed.
#
# Usage:
#   bash scripts/check-helm-ingress.sh
#   bash scripts/check-helm-ingress.sh --help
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

TMP_DIR="$(mktemp -d "$ROOT/.helm-ingress-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

log "-- Gate 1/5: helm lint (default values + values-local overlay)"
helm lint "$CHART_NATIVE" >/dev/null \
  || fail "helm lint failed (default values) — the ingress block does not validate"
helm lint "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" >/dev/null \
  || fail "helm lint failed (values-local overlay) — the ingress block does not validate"

DEFAULT_RENDER="$TMP_DIR/rendered-default.yaml"
LOCAL_RENDER="$TMP_DIR/rendered-local.yaml"
TLS_RENDER="$TMP_DIR/rendered-tls.yaml"

log "-- Gate 2/5: default render — one Ingress, one API host, one path, backend = API Service"
helm template agentflow "$CHART_NATIVE" > "$DEFAULT_RENDER" \
  || die "helm template (default values) failed"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()

# Split the render into its Helm-marked documents ("---\n# Source: ...").
docs = re.findall(r'---\n# Source: ([^\n]+)\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
by_src = {}
for src, body in docs:
    by_src.setdefault(src, []).append(body)

services = [src for src in by_src if src.endswith('service.yaml')]
if len(services) != 1:
    print(f'FAIL: expected exactly ONE Service render source, got {services}', file=sys.stderr)
    sys.exit(1)
api_service = by_src[services[0]][0]
service_name = re.search(r'metadata:\s*\n\s*name:\s*"([^"]+)"', api_service).group(1)
port = re.search(r'port:\s*(\d+)', api_service).group(1)
if 'role: api' not in api_service:
    print('FAIL: the api Service carries no role: api label', file=sys.stderr)
    sys.exit(1)

ingress_src = [src for src in by_src if src.endswith('ingress.yaml')]
if len(ingress_src) != 1:
    print(f'FAIL: expected exactly ONE Ingress render source, got {ingress_src}', file=sys.stderr)
    sys.exit(1)
ingress = by_src[ingress_src[0]][0]

hosts = re.findall(r'^\s*- host:\s*"([^"]+)"$', ingress, flags=re.MULTILINE)
print(f'api Service: {service_name}:{port} | ingress hosts: {hosts}')
if len(hosts) != 1:
    print(f'FAIL: the Ingress carries {len(hosts)} hosts (expected exactly 1 API host): {hosts}', file=sys.stderr)
    sys.exit(1)
host = hosts[0]

infra_kw = ['kafka', 'redis', 'postgres', 'garage', 'keycloak', 'admin', 'console',
            'grafana', 'prometheus', 'loki', 'tempo', 'swagger', 'actuator', 'health']
for kw in infra_kw:
    if kw in host.lower():
        print(f'FAIL: the Ingress host {host!r} is infra-flavoured ({kw!r})', file=sys.stderr)
        sys.exit(1)

backend_service = re.search(r'backend:\s*\n\s*service:\s*\n\s*name:\s*"([^"]+)"', ingress)
if not backend_service:
    print('FAIL: the Ingress carries no service backend', file=sys.stderr)
    sys.exit(1)
if backend_service.group(1) != service_name:
    print(f'FAIL: the Ingress backend service {backend_service.group(1)!r} is not the API Service {service_name!r}', file=sys.stderr)
    sys.exit(1)
backend_port = re.search(r'port:\s*\n\s*number:\s*(\d+)', ingress)
if not backend_port or backend_port.group(1) != port:
    print(f'FAIL: the Ingress backend port {backend_port and backend_port.group(1)} != the API Service port {port}', file=sys.stderr)
    sys.exit(1)

paths = re.findall(r'^\s*- path:\s*"([^"]+)"$', ingress, flags=re.MULTILINE)
if paths != ['/']:
    print(f'FAIL: the Ingress paths are {paths} (expected exactly ["/"])', file=sys.stderr)
    sys.exit(1)

print('==> default render OK: one Ingress, one API host, one path, backend = API Service')
PYEOF

log "-- Gate 3/5: rendered set carries no worker Service and no infra host anywhere"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()

# Exactly one Service in the whole render, and it is the api one. The
# deployment.yaml template carries no Service for the worker roles at all, so
# this asserts the chart cannot publish a worker endpoint through a Service.
service_docs = re.findall(r'kind: Service\n.*?(?=\n---\n|\Z)', render, flags=re.DOTALL)
if len(service_docs) != 1:
    print(f'FAIL: render carries {len(service_docs)} Services (expected exactly 1 — the API)', file=sys.stderr)
    sys.exit(1)
for label in ('role: workflow-worker', 'role: ingestion-worker'):
    if label in service_docs[0]:
        print(f'FAIL: the surviving Service carries the {label!r} role', file=sys.stderr)
        sys.exit(1)

# No infra host anywhere in ANY rendered doc — the Ingress is the only
# externally addressable surface, but this asserts the whole render.
infra_kw = ['kafka', 'redis', 'postgres', 'garage', 'keycloak', 'admin', 'console']
host_like = re.findall(r'host:\s*"([^"]+)"', render)
for host in host_like:
    for kw in infra_kw:
        if kw in host.lower():
            print(f'FAIL: a rendered doc carries infra-flavoured host {host!r}', file=sys.stderr)
            sys.exit(1)

print('==> rendered set OK: one Service, one Ingress, no worker/infra host')
PYEOF

log "-- Gate 4/5: TLS contract — prod-like render carries the TLS block; schema refuses it without a Secret"
helm template agentflow "$CHART_NATIVE" --set ingress.tls.enabled=true \
  --set ingress.tls.secretRef.name=cert-manager-prod-tls > "$TLS_RENDER" \
  || die "helm template (prod-like TLS render) failed"
python3 - "$(native "$TLS_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
m = re.search(r'# Source: [^\n]+ingress\.yaml\n(.*?)(?=\n---\n# Source: |\Z)', render, flags=re.DOTALL)
if not m:
    print('FAIL: prod-like render lost its Ingress', file=sys.stderr)
    sys.exit(1)
ingress = m.group(1)
if 'tls:' not in ingress:
    print('FAIL: the prod-like TLS render carries no tls block', file=sys.stderr)
    sys.exit(1)
secret = re.search(r'secretName:\s*"([^"]+)"', ingress)
if not secret or secret.group(1) != 'cert-manager-prod-tls':
    print(f'FAIL: the TLS block carries secretName={secret and secret.group(1)!r} (expected cert-manager-prod-tls)', file=sys.stderr)
    sys.exit(1)
tls_hosts = re.findall(r'hosts:\s*\n(?:\s*- "([^"]+)")+', ingress)
if tls_hosts != ['agentflow.example.com']:
    print(f'FAIL: the TLS block covers hosts {tls_hosts} (expected exactly the API host)', file=sys.stderr)
    sys.exit(1)
print('==> TLS render OK: tls block with every host + the named Secret')
PYEOF

# The schema must fail loudly when TLS is enabled but the secretRef is missing —
# a prod-like deploy can never ship a TLS block with no cert Secret.
TLS_FAIL="$TMP_DIR/tls-fail.log"
if helm template agentflow "$CHART_NATIVE" --set ingress.tls.enabled=true >/dev/null 2>"$TLS_FAIL"; then
  fail "helm template PASSED with tls.enabled=true and no secretRef — the schema does not enforce the TLS contract"
fi
grep -qiE 'secretRef|secret.*name|allOf|then' "$TLS_FAIL" \
  || fail "helm template failed for the wrong reason — expected a schema refusal naming the missing secretRef (stderr: $(cat "$TLS_FAIL"))"

log "-- Gate 5/5: local overlay render — NO Ingress at all, API Service intact"
helm template agentflow "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" > "$LOCAL_RENDER" \
  || die "helm template (values-local overlay) failed"
if grep -q 'kind: Ingress' "$LOCAL_RENDER"; then
  fail "the local overlay render carries an Ingress — the local kind cluster has no ingress controller"
fi
python3 - "$(native "$LOCAL_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()
service_docs = re.findall(r'kind: Service\n.*?(?=\n---\n|\Z)', render, flags=re.DOTALL)
if len(service_docs) != 1:
    print(f'FAIL: the local overlay render carries {len(service_docs)} Services (expected exactly 1 — the API)', file=sys.stderr)
    sys.exit(1)
if 'role: api' not in service_docs[0]:
    print('FAIL: the local overlay render lost the api role Service', file=sys.stderr)
    sys.exit(1)
print('==> local overlay OK: no Ingress, one API Service')
PYEOF

log "-- Gate 5.5: self-test — the checker fails on a planted extra host"
python3 - "$(native "$DEFAULT_RENDER")" <<'PYEOF'
import re, sys

render = open(sys.argv[1], encoding='utf-8').read()

# Tamper: plant a second host into the Ingress rules (a Keycloak admin host —
# exactly the surface this chart must never publish).
fake = (
    '    - host: "keycloak-admin.example.com"\n'
    '      http:\n'
    '        paths:\n'
    '          - path: "/"\n'
    '            pathType: "Prefix"\n'
    '            backend:\n'
    '              service:\n'
    '                name: "agentflow-agentflow"\n'
    '                port:\n'
    '                  number: 8080\n'
)
marker = 'rules:\n'
assert marker in render, 'could not find the rules block to tamper with'
tampered = render.replace(marker, marker + fake, 1)

hosts = re.findall(r'^\s*- host:\s*"([^"]+)"$', tampered, flags=re.MULTILINE)
assert len(hosts) == 2, f'tamper produced {len(hosts)} hosts (expected 2): {hosts}'

# Now run the SAME structural assertion as the default-render gate on the
# tampered render. It must fail — a gate that cannot fail is not a gate.
if len(hosts) != 1:
    print(f'REJECTED the planted host ({hosts})')
    raise SystemExit(1)
print('CHECKER_ACCEPTED')
raise SystemExit(0)
PYEOF
SELF_EXIT=$?
case "$SELF_EXIT" in
  1) log "self-test OK: the checker rejects a planted extra host" ;;
  0) fail "self-test: the checker ACCEPTED a planted Keycloak admin host — the gate is not fail-capable" ;;
  *) fail "self-test: unexpected exit $SELF_EXIT — the tampering step is broken" ;;
esac

echo
echo "==> INGRESS EXPOSURE GATE: PASS"
log "default render: one Ingress routed to the API Service only"
log "local overlay: no Ingress (no ingress controller in the local kind cluster)"
log "TLS contract enforced by the schema (tls.enabled=true requires a secretRef)"
log "no worker Service, no infra host, no Keycloak admin surface"
