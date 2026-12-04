#!/usr/bin/env bash
#
# AgentFlow controlled migration-Job gate (S15-31).
#
# Asserts the acceptance criteria of S15-31 — the Flyway Job is wired to the
# CloudNativePG lifecycle and nothing else:
#
#   1. Chart wiring — the rendered Job is exactly one controlled pre-deploy step:
#      hooks (pre-install/pre-upgrade, weight -10, before-hook-creation delete policy),
#      bounded attempts/deadline/TTL, the app image with the FlywayMigrate entrypoint,
#      the TLS CA mounted read-only at /etc/agentflow/db-ca/ca.crt (the same contract
#      the app uses), the migrations envFrom with exactly one secretRef (the name, never
#      a value), and no credential material anywhere. The Job is self-sufficient
#      by construction: it carries only the migrator secretRef (the migration never
#      reads the app ConfigMap, which does not exist when a pre-install hook runs).
#   2. Local overlay wiring — values-local.yaml enables the Job against the CNPG
#      read-write Service (cross-namespace short name, NEVER the bare cluster-local
#      service name), pins the migrator credential by name with optional: false, points
#      tls.caSecretRef at the CA Secret, and declares the postgres egress destination
#      with the migrations role.
#   3. Bootstrap script hygiene — scripts/bootstrap-roles.sh mirrors the three
#      release-namespace Secrets (app, CA, migrator), and: the CA mirror carries ONLY
#      the ca.crt key (never the private key), the migrator mirror carries exactly the
#      three FLYWAY_* keys (URL/USERNAME/PASSWORD), the URL is derived from the
#      read-write Service path (<cluster>-rw.<data-namespace>, verify-full TLS, the CA
#      mount) and no credential material appears as a literal in the script.
#   4. Self-tests — planted tampering on a COPY of the render must be REJECTED (a
#      gate that cannot fail is not a gate).
#
# The gate is read-only over the checkout — it applies nothing to any cluster.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — a tool is missing or a render failed.
#
# Usage:
#   bash scripts/check-cnpg-migration.sh
#   bash scripts/check-cnpg-migration.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
CHART_NATIVE="$ROOT_NATIVE/infra/helm/agentflow"
VALUES_NATIVE="$CHART_NATIVE/values-local.yaml"
SCRIPT_NATIVE="$ROOT_NATIVE/scripts/bootstrap-roles.sh"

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

command -v helm >/dev/null 2>&1 || die "helm is not installed or not on PATH"
command -v python3 >/dev/null 2>&1 || die "python3 is not installed or not on PATH"

[ -d "$CHART_NATIVE" ] || die "chart directory $CHART_NATIVE is missing"
[ -f "$VALUES_NATIVE" ] || die "local overlay $VALUES_NATIVE is missing"
[ -f "$SCRIPT_NATIVE" ] || die "bootstrap script $SCRIPT_NATIVE is missing"

log "-- Gate 1/4: render the migrations Job through the local overlay"
RENDER="$(helm template agentflow "$CHART_NATIVE" -n agentflow-local -f "$VALUES_NATIVE" 2>/dev/null)" \
  || die "helm template failed — run: helm template agentflow $CHART_NATIVE -n agentflow-local -f $VALUES_NATIVE"
[ -n "$RENDER" ] || die "helm template produced no output"

python3 - "$RENDER" <<'PYEOF' || fail "Gate 1: chart render check failed"
import re, sys

raw = sys.argv[1]

def doc_name(doc):
    m = re.search(r'^metadata:\s*$\n(\s+)name:\s*"?([^"\n]+)"?', doc, flags=re.M)
    return m.group(2).strip() if m else doc.splitlines()[0]

docs = [d for d in raw.split('\n---\n') if d.strip()]
jobs = [d for d in docs if re.search(r'^kind: Job\s*$', d, flags=re.M)]
errs = []
if len(jobs) != 1:
    errs.append('expected exactly one Job document, got %d' % len(jobs))
    sys.exit('FAIL: %s' % '; '.join(errs))
job = jobs[0]

# The hook contract: exactly pre-install/pre-upgrade, early weight, delete-before-create.
if 'helm.sh/hook: pre-install,pre-upgrade' not in job:
    errs.append('Job is missing the pre-install,pre-upgrade hook annotation')
if re.search(r'helm\.sh/hook-weight: "-10"', job) is None:
    errs.append('Job hook-weight is not -10 (the rollout must order ahead of the workloads)')
if 'helm.sh/hook-delete-policy: before-hook-creation' not in job:
    errs.append('Job is missing the before-hook-creation delete policy')

# The bounds: bounded attempts / deadline / retention — never an unbounded Job.
if re.search(r'backoffLimit:\s*1[0-9]\b', job):
    errs.append('backoffLimit is above the schema ceiling (10)')
if not re.search(r'backoffLimit:\s*\d+', job):
    errs.append('backoffLimit is missing')
if not re.search(r'activeDeadlineSeconds:\s*\d+', job):
    errs.append('activeDeadlineSeconds is missing')
if not re.search(r'ttlSecondsAfterFinished:\s*\d+', job):
    errs.append('ttlSecondsAfterFinished is missing')
m = re.search(r'activeDeadlineSeconds:\s*(\d+)', job)
if m and (int(m.group(1)) < 1 or int(m.group(1)) > 3600):
    errs.append('activeDeadlineSeconds %s is outside the schema ceiling (1..3600)' % m.group(1))

# The same image line and the FlywayMigrate entrypoint — one tool, one image.
if '/app/agentflow-app.jar' not in job:
    errs.append('Job image is not the AgentFlow app image (FlywayMigrate must run from /app/agentflow-app.jar)')
if 'com.example.agentflow.tooling.FlywayMigrate' not in job:
    errs.append('Job is not wired to the FlywayMigrate entrypoint')
if 'PropertiesLauncher' not in job:
    errs.append('Job is not wired to the spring-boot PropertiesLauncher')

# The TLS CA: mounted read-only at the fixed path from the caSecretRef Secret (name only).
if 'mountPath: /etc/agentflow/db-ca' not in job:
    errs.append('Job does not mount the TLS CA at /etc/agentflow/db-ca')
if 'secretName: "agentflow-postgresql-ca-secret"' not in job:
    errs.append('Job CA volume references the wrong Secret (expected agentflow-postgresql-ca-secret)')
if '- key: ca.crt' not in job:
    errs.append('Job CA volume is not scoped to the ca.crt key')
if re.search(r'- key: ca\.key', job):
    errs.append('Job CA volume mounts the private key — never render it')
if 'readOnly: true' not in job.split('mountPath: /etc/agentflow/db-ca', 1)[1][:160]:
    errs.append('Job CA mount is not readOnly')

# The migrations envFrom: exactly one secretRef (name only) — the Job is self-sufficient
# (the app ConfigMap is intentionally not wired; the migration never reads the app config).
if 'secretRef:' not in job:
    errs.append('Job is missing the migrations secretRef envFrom')
if 'name: agentflow-migrator-credentials' not in job:
    errs.append('Job secretRef does not name agentflow-migrator-credentials')
if 'name: agentflow-app-credentials' in job:
    errs.append('Job must never reference the app runtime credential')
if 'optional: false' not in job:
    errs.append('Job secretRef must be optional: false (a missing secret must fail loudly)')
if 'secretData' in job or 'data:' in job.split('envFrom', 1)[1].split('spec:', 1)[0]:
    errs.append('Job carries credential material — Secrets never ride in the Job')
if 'ca.key' in job:
    errs.append('Job renders the private key material — never allowed')

# One role SA, never a shared one.
if 'serviceAccountName: "agentflow-agentflow-migrations"' not in job:
    errs.append('Job must run with the migrations role ServiceAccount (agentflow-agentflow-migrations)')

if errs:
    for e in errs:
        print('FAIL: %s' % e, file=sys.stderr)
    sys.exit(1)
print('==> one Job: hooks + bounds + app image + FlywayMigrate + read-only CA mount + migrations envFrom + no material: OK')
PYEOF

log "-- Gate 2/4: local overlay wiring (values-local.yaml)"
python3 - "$VALUES_NATIVE" <<'PYEOF' || fail "Gate 2: local overlay wiring check failed"
import re, sys

raw = open(sys.argv[1], encoding='utf-8').read()

def section(name):
    m = re.search(r'(?ms)^' + re.escape(name) + r'\s*:\s*\n(.*?)(?=^[a-z][a-zA-Z0-9_\-]*\s*:|\Z)', raw)
    return m.group(1) if m else ''

def key_value(block, key):
    for pattern in ('"([^"]+)"', "'([^']+)'", '([^\\s#]+)'):
        m = re.search(r'(?m)^\s*' + re.escape(key) + r'\s*:\s*' + pattern, block)
        if m:
            return m.group(1)
    return None

errs = []

# The Job is enabled and pointed at the release-namespace mirror credential.
mig = section('migrations')
m = re.search(r'(?m)^\s*enabled:\s*(true|false)', mig)
if not m or m.group(1) != 'true':
    errs.append('migrations.enabled must be true (S15-31 wires the Job)')
secret_name = key_value(mig, 'name')
if secret_name != 'agentflow-migrator-credentials':
    errs.append('migrations.secretRef.name must be agentflow-migrator-credentials (got %r)' % secret_name)
m = re.search(r'(?m)^\s*optional:\s*(true|false)', mig)
if not m or m.group(1) != 'false':
    errs.append('migrations.secretRef.optional must be false (never optional — the Job must fail loudly)')

# The PostgreSQL connection: cross-namespace read-write Service, TLS, CA Secret.
pg = section('postgresql')
m = re.search(r'(?m)^\s*enabled:\s*(true|false)', pg)
if not m or m.group(1) != 'true':
    errs.append('postgresql.enabled must be true')
host = key_value(pg, 'host')
if host != 'agentflow-rw.agentflow-data':
    errs.append('postgresql.host must be the cross-namespace read-write Service "agentflow-rw.agentflow-data" (got %r) — the bare "agentflow-rw" does NOT resolve from the release namespace (S15-31 probe)' % host)
if not ('.' in (host or '') and not host.endswith('.svc.cluster.local')):
    errs.append('postgresql.host must be the short cross-namespace Service name (FQDN not needed, never the bare name)')
port = key_value(pg, 'port')
if port != '5432':
    errs.append('postgresql.port must be 5432 (got %r)' % port)
if key_value(pg, 'name') != 'agentflow':
    errs.append('postgresql.name must be agentflow (got %r)' % key_value(pg, 'name'))
if key_value(pg, 'username') != 'agentflow_app':
    errs.append('postgresql.username must be agentflow_app (got %r)' % key_value(pg, 'username'))
tls = re.search(r'(?ms)^\s*tls:\s*\n(.*?)(?=^[a-z][a-zA-Z0-9_\-]*\s*:|\Z)', pg)
tls_text = tls.group(1) if tls else ''
m = re.search(r'(?m)^\s*enabled:\s*(true|false)', tls_text)
if not m or m.group(1) != 'true':
    errs.append('postgresql.tls.enabled must be true (verify-full TLS)')
ca = key_value(tls_text, 'caSecretRef')
if ca != 'agentflow-postgresql-ca-secret':
    errs.append('postgresql.tls.caSecretRef must be agentflow-postgresql-ca-secret (got %r)' % ca)

# The postgres egress destination declares the migrations role.
np_block = section('networkPolicy')
postgres_m = re.search(r'(?ms)- name: postgres\s*\n(.*?)(?=\n\s*- name:|\Z)', np_block)
if postgres_m is None:
    errs.append('networkPolicy.egress.destinations carries no postgres destination')
else:
    block = postgres_m.group(1)
    for pattern in (r'(?m)^\s*namespace:\s*"([^"]+)"', r"(?m)^\s*namespace:\s*'([^']+)'", r'(?m)^\s*namespace:\s*([^\s#]+)'):
        namespace_m = re.search(pattern, block)
        if namespace_m:
            break
    if not namespace_m or namespace_m.group(1) != 'agentflow-data':
        errs.append('the postgres egress destination must carry namespace agentflow-data (got %r)' % (namespace_m.group(1) if namespace_m else None))
    roles_m = re.search(r'(?m)^\s*roles:\s*\[([^\]]+)\]', block)
    if not roles_m or 'migrations' not in roles_m.group(1):
        errs.append('the postgres egress destination must carry the migrations role (got %r)' % (roles_m.group(1).strip() if roles_m else None))

# No credential literals anywhere in the local overlay.
forbidden = [
    r'password\s*[:=]\s*["\']?[A-Za-z0-9+/=_-]{20,}',
    r'BEGIN\s+(RSA|OPENSSH|EC|DSA)\s+PRIVATE\s+KEY',
    r'sk-[A-Za-z0-9_-]{16,}',
    r'ghp_[A-Za-z0-9]{20,}',
]
for pat in forbidden:
    if re.search(pat, raw, flags=re.I):
        errs.append('local overlay carries credential-like material matching %r' % pat)

if errs:
    for e in errs:
        print('FAIL: %s' % e, file=sys.stderr)
    sys.exit(1)
print('==> overlay: Job enabled + agentflow-migrator-credentials (optional: false) + cross-namespace rw host + TLS + migrations egress role: OK')
PYEOF

log "-- Gate 3/4: bootstrap script mirrors (app / CA / migrator)"
python3 - "$SCRIPT_NATIVE" <<'PYEOF' || fail "Gate 3: bootstrap script hygiene check failed"
import re, sys

text = open(sys.argv[1], encoding='utf-8').read()

errs = []

# The three release-namespace mirrors must exist.
for fn in ('mirror_app_secret', 'mirror_ca_secret', 'mirror_migrator_secret'):
    if re.search(r'^' + fn + r'\(\)\s*\{', text, flags=re.M) is None:
        errs.append('missing %s() function' % fn)

# app mirror: single key AGENTFLOW_DB_PASSWORD
app_fn = re.search(r'mirror_app_secret\(\)\s*\{.*?\n\}\n', text, flags=re.S)
if app_fn and 'AGENTFLOW_DB_PASSWORD' not in app_fn.group(0):
    errs.append('mirror_app_secret does not carry AGENTFLOW_DB_PASSWORD')

# CA mirror: carries ONLY ca.crt — never the private key.
ca_fn = re.search(r'mirror_ca_secret\(\)\s*\{.*?\n\}\n', text, flags=re.S)
if ca_fn is None:
    errs.append('mirror_ca_secret() body not found')
else:
    body = ca_fn.group(0)
    if 'ca.key' in body:
        errs.append('mirror_ca_secret carries ca.key (the private key) — never allowed')
    data_keys = set(re.findall(r'"([a-zA-Z0-9._-]+)":', body))
    data_keys = {k for k in data_keys if k in ('ca.crt', 'ca.key')}
    if data_keys != {'ca.crt'}:
        errs.append('mirror_ca_secret data carries %s — exactly ca.crt is allowed' % sorted(data_keys))
    if '${CLUSTER}-ca' not in body:
        errs.append('mirror_ca_secret must read the operator-generated CA secret (${CLUSTER}-ca) — never a hand-written CA')

# migrator mirror: exactly FLYWAY_URL/USERNAME/PASSWORD, URL from the rw path.
mig_fn = re.search(r'mirror_migrator_secret\(\)\s*\{.*?\n\}\n', text, flags=re.S)
if mig_fn is None:
    errs.append('mirror_migrator_secret() body not found')
else:
    body = mig_fn.group(0)
    for key in ('FLYWAY_URL', 'FLYWAY_USERNAME', 'FLYWAY_PASSWORD'):
        if key not in body:
            errs.append('mirror_migrator_secret is missing the %s key' % key)
    other_keys = re.findall(r'"(FLYWAY_[A-Z_]+)"\s*:', body)
    if set(other_keys) != {'FLYWAY_URL', 'FLYWAY_USERNAME', 'FLYWAY_PASSWORD'}:
        errs.append('mirror_migrator_secret carries %s — exactly the three FLYWAY_* keys are allowed' % sorted(set(other_keys)))
    if '-rw.' not in body:
        errs.append('mirror_migrator_secret must derive the host from the <cluster>-rw.<namespace> read-write Service')
    if 'verify-full' not in body:
        errs.append('mirror_migrator_secret must use verify-full TLS (the app connection contract)')
    if 'sslrootcert=/etc/agentflow/db-ca/ca.crt' not in body:
        errs.append('mirror_migrator_secret must point the CA at /etc/agentflow/db-ca/ca.crt')
    if '"agentflow-migrator-credentials"' not in body:
        errs.append('mirror_migrator_secret does not name agentflow-migrator-credentials')

# The migrator mirror must run AFTER the app mirror and BEFORE the manifest apply — the
# lifecycle contract (bootstrap before the release).
pos_app = text.find('mirror_app_secret')
pos_ca = text.find('mirror_ca_secret')
pos_mig = text.find('mirror_migrator_secret')
pos_apply = text.find('Apply the three declarative manifests')
if not (pos_app != -1 and pos_ca != -1 and pos_mig != -1 and pos_apply != -1):
    errs.append('mirror call sites not found in the script')
else:
    if not (pos_app < pos_apply and pos_ca < pos_apply and pos_mig < pos_apply):
        errs.append('release-namespace mirrors must run BEFORE the manifest apply')

if errs:
    for e in errs:
        print('FAIL: %s' % e, file=sys.stderr)
    sys.exit(1)
print('==> mirrors: app (single key) + CA (ca.crt only, never the key) + migrator (3 FLYWAY_* keys, rw-path URL): OK')
PYEOF

log "-- Gate 4/4: self-tests — planted tampering must FAIL"
python3 - "$CHART_NATIVE" "$VALUES_NATIVE" <<'PYEOF' || fail "Gate 4: self-test harness failed"
import re, sys, subprocess

raw = subprocess.check_output(
    ['helm', 'template', 'agentflow', sys.argv[1], '-n', 'agentflow-local', '-f', sys.argv[2]],
    text=True)

# Extract the Job document only — the self-test must replay the predicate on the Job,
# not on a render where another document may carry the same hook string.
docs = [d for d in raw.split('\n---\n') if d.strip()]
jobs = [d for d in docs if re.search(r'^kind: Job\s*$', d, flags=re.M)]
if len(jobs) != 1:
    print('FAIL: expected exactly one Job document, found %d' % len(jobs), file=sys.stderr)
    sys.exit(1)
job = jobs[0]

def rejects(doc):
    """The same predicate Gate 1 uses, replayed on (possibly tampered) Job text."""
    if re.search(r'^kind: Job\s*$', doc, flags=re.M) is None:
        return False
    errs = []
    if 'helm.sh/hook: pre-install,pre-upgrade' not in doc:
        errs.append('hook contract missing')
    if 'helm.sh/hook-weight: "-10"' not in doc:
        errs.append('hook weight missing')
    if 'before-hook-creation' not in doc:
        errs.append('delete-policy missing')
    if 'secretName: "agentflow-postgresql-ca-secret"' not in doc:
        errs.append('CA volume missing')
    if '- key: ca.crt' not in doc:
        errs.append('CA key missing')
    if re.search(r'- key: ca\.key', doc):
        errs.append('private key rendered')
    if 'name: agentflow-migrator-credentials' not in doc:
        errs.append('wrong migrator secretRef')
    if 'optional: false' not in doc:
        errs.append('optional flag missing')
    if '/app/agentflow-app.jar' not in doc:
        errs.append('image is not the AgentFlow app image')
    if 'com.example.agentflow.tooling.FlywayMigrate' not in doc:
        errs.append('FlywayMigrate entrypoint missing')
    return bool(errs)

results = []

# 4a. Hook narrowed to pre-install only -> must be rejected
tampered = job.replace('helm.sh/hook: pre-install,pre-upgrade', 'helm.sh/hook: pre-install', 1)
results.append(('hook narrowed to pre-install', tampered != job and rejects(tampered)))

# 4b. Private key rendered -> must be rejected
tampered = job + chr(10) + '# planted tampering' + chr(10) + '  - key: ca.key' + chr(10)
results.append(('ca.key rendered', tampered != job and rejects(tampered)))

# 4c. Migrator secretRef renamed to the app credential -> must be rejected
tampered = job.replace('name: agentflow-migrator-credentials', 'name: agentflow-app-credentials', 1)
results.append(('migrator secretRef renamed', tampered != job and rejects(tampered)))

# 4d. The clean Job -> must be ACCEPTED by the checker
results.append(('clean Job accepted', not rejects(job)))

for label, ok in results:
    if not ok:
        print('  ' + label + ' — SELF-TEST FAILURE')
        sys.exit(1)
    print('  ' + label + ' — OK')

print('==> self-tests reject hook narrowing, ca.key rendering and the app-credential secretRef: OK')
PYEOF

echo
echo "==> CNPG MIGRATION GATE: PASS"
log "one controlled Job: hooks + bounds + app image + FlywayMigrate + read-only CA mount + self-sufficient envFrom (migrator secretRef only)"
