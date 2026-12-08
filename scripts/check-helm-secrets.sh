#!/usr/bin/env bash
#
# Secret-safe deployment config gate (S15-09).
#
# Asserts the acceptance criterion — "Git and rendered manifests contain no real
# credentials" — with six checks over the chart:
#
#   1. helm lint (values schema — the values files must parse and validate).
#   2. values files (values.yaml, values-local.yaml) carry only name-only
#      references: no credential-like key, no credential-shaped value.
#   3. rendered manifests (helm template — default + values-local overlay)
#      contain no credential material: ConfigMap data is non-secret-shaped,
#      role env carries no credential keys, envFrom secretRefs are name-only.
#   4. the packaged release artifact (helm package) — every shipped file
#      re-scanned with the same rules.
#   5. the Git tree: no .env or credential file is tracked (.env* ignored
#      except .env.example), and .env.example carries only placeholders (with
#      one documented local-only exception).
#   6. self-test: the scanner actually fails on a planted credential — a gate
#      that cannot fail is not a gate.
#
# The full-history secret scan (gitleaks) is a separate CI gate (docs/security/
# scan-policy.md); this script checks the deployment-config surface — values,
# rendered manifests, the release artifact, .env.example, tracked .env files —
# and is the local S15-09 acceptance check.
#
#   Exit 0 — all checks pass.
#            Exit 1 — any check fails.
#            Exit 2 — a tool is missing or a render/package failed.
#
# Usage:
#   bash scripts/check-helm-secrets.sh
#   bash scripts/check-helm-secrets.sh --help
#
# The scanner is text-level and zero-dependency (stdlib python3): it does not
# need a YAML parser, so it runs anywhere the repo can be checked out.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — helm and python3 are native binaries, which do
# not resolve MSYS paths like /d/Project/AI/AGENTFLOW/...
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"
CHART_NATIVE="$ROOT_NATIVE/infra/helm/agentflow"

native() { cygpath -w "$1" 2>/dev/null || echo "$1"; }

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

# ---- the scanner ──────────────────────────────────────────────────────────
# scan <mode> <label> <path> — prints every finding on stderr, exits 1 when the
# file carries any, 0 when clean. Modes:
#   yaml   — a values/manifest file: no credential-like key at any level, no
#            credential-shaped value anywhere (placeholders and the pinned
#            sha256 digest are sanctioned).
#   text   — a shipped artifact file (templates are not parseable YAML):
#            the same shape checks; template syntax is not a finding.
#   dotenv — .env.example (KEY=VALUE): credential-ish keys are allowed only with
#            placeholder values (one documented local-only exception);
#            credential-shaped values are never allowed.
#
# The rules are narrow and documented inline; the full-history scan belongs to
# CI (gitleaks). A placeholder value (CHANGEME / <...> / ${...} / empty) is a
# pass, never a finding — a placeholder is the sanctioned shape.
scan() {
  python3 - "$1" "$2" "$3" <<'PYEOF'
import re, sys

mode, label, path = sys.argv[1], sys.argv[2], sys.argv[3]

CRED_KEY_RE = re.compile(r'(?i)(password|passwd|secret|token|api[_-]?key|private[_-]?key|credential|client[_-]?secret|access[_-]?key|refresh[_-]?token|signing[_-]?key|auth[_-]?token|mnemonic|seed|passphrase)')
PEM_RE = re.compile(r'-----BEGIN [A-Z0-9 ]+-----')
TOKEN_SHAPES = [
    re.compile(r'sk-[A-Za-z0-9_-]{16,}'),          # OpenAI-style project key
    re.compile(r'ghp_[A-Za-z0-9]{36,}'),          # GitHub personal access token
    re.compile(r'github_pat_[A-Za-z0-9_]{22,}'),   # GitHub fine-grained PAT
    re.compile(r'AKIA[0-9A-Z]{16}'),              # AWS access key id
    re.compile(r'xox[bap]-[A-Za-z0-9-]{10,}'),     # Slack token
    re.compile(r'AIza[0-9A-Za-z_-]{35}'),          # Google API key
    re.compile(r'[A-Za-z0-9+/=_-]{48,}'),          # generic high-entropy run
]
DIGEST_RE = re.compile(r'^sha256:[0-9a-f]{64}$')  # pinned image digest is not a secret
PLACEHOLDER_RE = re.compile(r'^(CHANGEME|<[^>]+>|\$\{[^}]+\}|\[[^\]]+\]|\s*)$', re.IGNORECASE)
SAFE_KEYS = {  # keys whose VALUE is a name by design — never scanned for a shape
    'secretrefs', 'secretref', 'pullsecrets', 'pullsecretname',
    'imagepullsecret', 'imagepullsecrets',
    'name', 'fullnameoverride', 'nameoverride',
    # k8s flags whose name contains "token"/"secret" but whose value is a boolean
    'automountserviceaccounttoken',
    # the Ingress TLS Secret reference (S15-11) — a rendered Ingress must carry
    # the literal `secretName:` field; its value is by design the NAME of the
    # cert-manager-issued Secret, never the certificate material.
    'secretname',
    # the CNPG TLS CA Secret reference (S15-30) — the value is by design the NAME of
    # the Secret holding the operator-generated CA certificate, never the
    # certificate bytes themselves (never read into Git).
    'casecretref', 'ca_secret_ref', 'ca-secret-ref',
    # the Kafka client-wiring name-only references (S15-44) — every value is by
    # design a Secret NAME (or a name prefix), never credential material: the
    # SCRAM JAAS config and the truststore password arrive via envFrom secretRef
    # from the mirrors scripts/kafka-provision-k8s.sh creates (invariant 8).
    'secrets', 'credentialssecretprefix', 'truststoresecretref',
    'truststorepasswordsecretref',
    # the bare k8s volume `secret:` field (S15-30) — structural, k8s-manifest-level —
    # its value is a map (secretName + items), structurally equivalent to a `name:`
    # reference, never credential material. The gate's value-shape scan still sees
    # every key/value inside it.
    'secret',
}
# .env.example is the one sanctioned place for a local-only default: the
# compose-file keycloak admin password (clearly marked as local-only in the file).
DOTENV_ALLOWLIST = {'KEYCLOAK_ADMIN_PASSWORD': 'admin'}
# Block-style or inline flow mapping: `key: value`, `{key: value, ...}`, KEY=VALUE.
KEY_LINE_RE = re.compile(r'(?:^\s*\{?\s*)([A-Za-z_][A-Za-z0-9_.-]*)\s*[:=]\s*([^,}]*?)(?:\s*[,}]|\s*$)')
# `name: <ENVVAR>` style env entries (UPPER_SNAKE only — a kebab-case string is
# a k8s reference, not an env var).
ENV_VAR_RE = re.compile(r'(?:^|[:\s"\'=-])(?:name|key|variable|env|var)\s*[:=]\s*"?([A-Z][A-Z0-9_]{1,})"?', re.IGNORECASE)

def placeholder(v):
    if v is None:
        return True
    return bool(PLACEHOLDER_RE.match(str(v).strip()))

def shapes(v):
    s = str(v).strip().strip('"\'')
    if not s or placeholder(s) or DIGEST_RE.match(s):
        return None
    # URLs/paths are not credentials — the generic 48+ run matches the path of a
    # schema/id URL, which is legal and not a secret.
    if '://' in s or s.lower().startswith('www.') or s.startswith('/') or s.startswith('./'):
        return None
    for rx in TOKEN_SHAPES:
        if rx.search(s):
            return rx.pattern
    if PEM_RE.search(s):
        return 'PEM block'
    return None

findings = []
try:
    with open(path, 'r', encoding='utf-8') as fh:
        text = fh.read()
except Exception as exc:
    print(f'{label}: unreadable: {exc}', file=sys.stderr)
    sys.exit(1)

for line_no, line in enumerate(text.splitlines(), 1):
    line_s = line.strip()
    if not line_s:
        continue
    if PEM_RE.search(line_s):
        findings.append(f'{label}:L{line_no}: PEM block')
        continue
    if line_s.startswith('#'):  # comment — never scanned for shapes
        continue

    allow = False
    m = KEY_LINE_RE.match(line_s)
    if m:
        key, val = m.group(1), m.group(2).strip().strip('"\'')
        allow = (mode == 'dotenv' and DOTENV_ALLOWLIST.get(key) == val)
        # structural rule for yaml/text modes: no credential-like key at any level
        if mode in ('yaml', 'text') and CRED_KEY_RE.search(key) and key.lower() not in SAFE_KEYS and not allow:
            findings.append(f'{label}:L{line_no}: credential-like key {key!r}')
        # Structural names (SAs, Services, Jobs, NetworkPolicies, ConfigMaps) are exempt
        # from the value-shape check, exactly as the SAFE_KEYS comment documents — their
        # value is a name by design, never credential material.
        if val and not placeholder(val) and key.lower() not in SAFE_KEYS and shapes(val) and not allow:
            findings.append(f'{label}:L{line_no}: credential-shaped value for {key!r}')

    if mode == 'dotenv':
        # .env.example: credential-ish keys are allowed only with placeholder
        # values or the documented local-only default.
        for m2 in re.finditer(r'^([A-Za-z_][A-Za-z0-9_.-]*)\s*=\s*(.*)$', line_s, re.MULTILINE):
            key, val = m2.group(1), m2.group(2).strip().strip('"\'')
            if DOTENV_ALLOWLIST.get(key) == val:
                continue
            if CRED_KEY_RE.search(key) and key.lower() not in SAFE_KEYS and not placeholder(val):
                findings.append(f'{label}:L{line_no}: non-placeholder value for credential key {key!r}')
            if val and not placeholder(val) and shapes(val):
                findings.append(f'{label}:L{line_no}: credential-shaped value for {key!r}')

    # env vars are often carried as `name: <ENVVAR>` — the value is the key,
    # not the credential value. Only UPPER_SNAKE names count: a kebab-case
    # string is a k8s reference (e.g. a secret name), never an env var.
    env_m = ENV_VAR_RE.search(line_s)
    if env_m and env_m.group(1):
        env_var = env_m.group(1)
        if CRED_KEY_RE.search(env_var) and not allow:
            findings.append(f'{label}:L{line_no}: credential-like env var name {env_var!r}')

    # whole-line shape (inline flow values, raw secrets, a stray token)
    if not m and shapes(line_s):
        findings.append(f'{label}:L{line_no}: credential-shaped content')

seen, uniq = set(), []
for f in findings:
    if f not in seen:
        seen.add(f)
        uniq.append(f)
for f in uniq:
    print(f, file=sys.stderr)
sys.exit(1 if uniq else 0)
PYEOF
}

# ---- checks ────────────────────────────────────────────────────────────────

log "-- Gate 1/6: helm lint (values schema)"
require_helm
require_python3
helm lint "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" >/dev/null \
  || fail "helm lint failed (values-local overlay) — the chart does not render"
helm lint "$CHART_NATIVE" >/dev/null \
  || fail "helm lint failed (default values) — the chart does not render"

TMP_DIR="$(mktemp -d "$ROOT/.helm-scan-XXXXXXXX")"
trap 'rm -rf "$TMP_DIR"' EXIT

log "-- Gate 2/6: values files carry only name-only references"
scan yaml "values.yaml" "$(native "$ROOT/infra/helm/agentflow/values.yaml")" \
  || fail "values.yaml contains credential material (findings above)"
scan yaml "values-local.yaml" "$(native "$ROOT/infra/helm/agentflow/values-local.yaml")" \
  || fail "values-local.yaml contains credential material (findings above)"

log "-- Gate 3/6: rendered manifests contain no credential material"
RENDER_DEFAULT="$TMP_DIR/rendered-default.yaml"
RENDER_LOCAL="$TMP_DIR/rendered-local.yaml"
helm template agentflow "$CHART_NATIVE" > "$RENDER_DEFAULT" \
  || die "helm template (default values) failed"
helm template agentflow "$CHART_NATIVE" -f "$ROOT_NATIVE/infra/helm/agentflow/values-local.yaml" > "$RENDER_LOCAL" \
  || die "helm template (values-local overlay) failed"

scan yaml "rendered-default.yaml" "$(native "$RENDER_DEFAULT")" \
  || fail "rendered manifests (default values) contain credential material (findings above)"
scan yaml "rendered-local.yaml" "$(native "$RENDER_LOCAL")" \
  || fail "rendered manifests (values-local overlay) contain credential material (findings above)"

log "-- Gate 4/6: the packaged release artifact is clean"
helm package "$CHART_NATIVE" -d "$(native "$TMP_DIR")" >/dev/null \
  || die "helm package failed — the chart cannot be packaged"
TARBALL="$(ls "$TMP_DIR"/*.tgz 2>/dev/null | head -1)"
[[ -n "$TARBALL" ]] || die "helm package produced no tarball"
PKG_DIR="$TMP_DIR/pkg"
mkdir -p "$PKG_DIR"
tar -xzf "$TARBALL" -C "$PKG_DIR" || die "failed to unpack the release artifact"

# The chart extracts into a subdirectory named like the chart — locate it.
VALUES_PATH="$(find "$PKG_DIR" -type f -name values.yaml | head -1)"
[[ -n "$VALUES_PATH" ]] || die "release artifact does not contain values.yaml"
ARTIFACT_DIR="$(dirname "$VALUES_PATH")"

# The artifact ships the default values file — scan it with the same rules.
scan yaml "artifact/values.yaml" "$(native "$VALUES_PATH")" \
  || fail "release artifact values.yaml contains credential material (findings above)"
# Every other shipped file — text-level scan (templates are not parseable YAML).
ARTIFACT_FAIL=0
while IFS= read -r f; do
  if ! scan text "artifact:$(basename "$f")" "$(native "$f")"; then
    ARTIFACT_FAIL=1
  fi
done < <(find "$ARTIFACT_DIR" -type f ! -name 'values.yaml' | sort)
[[ "$ARTIFACT_FAIL" -eq 0 ]] \
  || fail "release artifact contains credential material (findings above)"

log "-- Gate 5/6: no tracked .env or credential files; .env.example is placeholder-only"
TRACKED_ENV="$(git ls-files | grep -E '(^|/)\.env(\.|$)' | grep -v -E '^\.env\.example$' || true)"
[[ -z "$TRACKED_ENV" ]] \
  || fail "tracked .env file(s) beyond .env.example: $TRACKED_ENV"

TRACKED_CRED_FILES="$(git ls-files | grep -iE '\.(pem|key|keystore|jks|p12|pfx|crt)$' || true)"
[[ -z "$TRACKED_CRED_FILES" ]] \
  || fail "tracked credential file(s): $TRACKED_CRED_FILES"

scan dotenv ".env.example" "$(native "$ROOT/.env.example")" \
  || fail ".env.example carries credential material (findings above)"

log "-- Gate 6/6: self-test — the scanner fails on a planted credential"
SELF_DIR="$TMP_DIR/self-test"
mkdir -p "$SELF_DIR"
cat > "$SELF_DIR/planted.yaml" <<'PLANTED'
roles:
  api:
    secretRefs:
      - name: agentflow-local-secrets
    env:
      AGENTFLOW_SERVICE_CLIENT_SECRET: super-secret-value-1234567890abcdef
      AGENTFLOW_WORKER_LOOP_ENABLED: "true"
configMap:
  data:
    AGENTFLOW_REDIS_PASSWORD: hunter2
PLANTED
if scan yaml "planted" "$(native "$SELF_DIR/planted.yaml")" >/dev/null 2>"$SELF_DIR/out"; then
  fail "self-test: the scanner PASSED a planted credential — the gate is not fail-capable"
fi
grep -qE 'credential-like|credential-shaped|non-placeholder' "$SELF_DIR/out" \
  || fail "self-test: the planted credential was not reported as a finding"

echo
echo "==> SECRET-SAFE DEPLOYMENT CONFIG GATE: PASS"
log "values files, rendered manifests, release artifact, Git tree and .env.example: clean"
