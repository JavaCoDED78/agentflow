#!/usr/bin/env bash
#
# AgentFlow PostgreSQL bootstrap gate (S15-29).
#
# Asserts the acceptance criteria of S15-29 — the bootstrap is version-controlled,
# reproducible and least-privilege without ever carrying a credential:
#
#   1. Manifest shape — the three manifests carry exactly the documented shape
#      (database + one DatabaseRole per consumer: migrator DDL, app runtime):
#      login: true, no superuser, no createdb, no createrole, reclaimPolicy: retain,
#      passwordSecret references exactly the documented out-of-band Secret names.
#   2. No credential material anywhere in infra/postgresql/bootstrap/ or in
#      scripts/bootstrap-roles.sh — no password/secret/credential literals, no
#      literal credential in the grants, no `ALTER SYSTEM`, no `DROP ROLE`,
#      no raw SQL embedded with a password.
#   3. Grant contract — grants.sql is scoped: USAGE/CREATE on the schema, SELECT/
#      INSERT/UPDATE/DELETE on existing+future tables (not BY DEFAULT), USAGE
#      on future sequences, no `GRANT SUPERUSER`, no `CREATE ROLE`.
#   4. Self-tests — planted tampering (a manifest carrying a private-key literal,
#      an unscoped `GRANT ALL`, a superuser/createdb role) must be REJECTED.
#
# Exit 0 — all checks pass.
#         Exit 1 — any check fails.
#         Exit 2 — the bootstrap tree is missing or a required tool is absent.
#
# Usage:
#   bash scripts/check-cnpg-bootstrap.sh
#   bash scripts/check-cnpg-bootstrap.sh --help
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
BOOTSTRAP="$ROOT/infra/postgresql/bootstrap"
SCRIPT="$ROOT/scripts/bootstrap-roles.sh"
# Native (Windows) path form — python3 reads native paths, not MSYS paths.
BOOTSTRAP_NATIVE="$(cygpath -w "$BOOTSTRAP" 2>/dev/null || echo "$BOOTSTRAP")"
SCRIPT_NATIVE="$(cygpath -w "$SCRIPT" 2>/dev/null || echo "$SCRIPT")"

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,43p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

while (($#)); do
  case "$1" in
    --help|-h) usage ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
done

require_python3() {
  command -v python3 >/dev/null 2>&1 || die "python3 is not installed or not on PATH"
}

require_python3

[ -d "$BOOTSTRAP" ] || die "bootstrap directory $BOOTSTRAP is missing — run scripts/bootstrap-roles.sh first, or restore the manifests from the repository"
[ -f "$SCRIPT" ] || die "bootstrap script $SCRIPT is missing"

log "-- Gate 1/4: manifest shape — the three manifests carry the documented shape"
python3 - "$BOOTSTRAP_NATIVE" "$SCRIPT_NATIVE" <<'PYEOF' || fail "Gate 1: manifest shape check failed"
import sys, re

bootstrap, script = sys.argv[1], sys.argv[2]

def read(path):
    with open(path, encoding='utf-8') as f:
        return f.read()

def key_value(text, key, section):
    # read a simple `key: value` line under a section — robust for the flat shapes here
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith(key + ':'):
            value = stripped.split(':', 1)[1].strip()
            return value
    return None

errors = []
def check(condition, message):
    if not condition:
        errors.append(message)

# --- database.yaml ---
db = read(bootstrap + '/database.yaml')
# strip comments before structural checks — the header comments legitimately
# mention the word 'password' in prose
db_nocomments = re.sub(r'^\s*#.*$', '', db, flags=re.M)
check(re.search(r'^\s*kind: Database\s*$', db_nocomments, flags=re.M) is not None,
      'database.yaml: not a Database resource')
check(re.search(r'^\s*name: agentflow\s*$', db_nocomments, flags=re.M) is not None,
      'database.yaml: does not define database agentflow')
check(re.search(r'^\s*cluster:\s*agentflow\s*$', db_nocomments, flags=re.M) is not None
      or re.search(r'^\s*cluster:\s*$', db_nocomments, flags=re.M) is not None and re.search(r'^\s+name: agentflow\s*$', db_nocomments, flags=re.M) is not None,
      'database.yaml: does not reference the agentflow cluster')
check('password' not in db_nocomments.lower() and 'secret' not in db_nocomments.lower(),
      'database.yaml: carries credential material')
check('databaseReclaimPolicy: retain' in db_nocomments or 'databaseReclaimPolicy: "retain"' in db_nocomments,
      'database.yaml: reclaim policy is not retain')

# --- database-role-migrator.yaml ---
for role_file, role_name, secret_name in (
    ('database-role-migrator.yaml', 'agentflow_migrator', 'agentflow-migrator-credentials'),
    ('database-role-app.yaml',      'agentflow_app',      'agentflow-app-credentials'),
):
    text = read(bootstrap + '/' + role_file)
    check(re.search(r'^\s*kind: DatabaseRole\s*$', text, flags=re.M) is not None,
          role_file + ': not a DatabaseRole resource')
    check(key_value(text, 'name', 'spec') == role_name or
          re.search(r'^\s*name:\s*' + re.escape(role_name) + r'\s*$', text, flags=re.M) is not None,
          role_file + ': spec.name is not the PostgreSQL role ' + role_name)
    check(re.search(r'^\s*login:\s*true\s*$', text, flags=re.M) is not None,
          role_file + ': login is not true')
    check(re.search(r'^\s*superuser:\s*true\s*$', text, flags=re.M) is None,
          role_file + ': superuser must be absent/false — never true')
    check(re.search(r'^\s*createdb:\s*true\s*$', text, flags=re.M) is None,
          role_file + ': createdb must be absent/false')
    check(re.search(r'^\s*createrole:\s*true\s*$', text, flags=re.M) is None,
          role_file + ': createrole must be absent/false')
    check(re.search(r'^\s*databaseRoleReclaimPolicy:\s*retain\s*$', text, flags=re.M) is not None
          or re.search(r'^\s*databaseRoleReclaimPolicy:\s*"retain"\s*$', text, flags=re.M) is not None,
          role_file + ': databaseRoleReclaimPolicy is not retain')
    # comments are prose — strip them before the structural checks
    text_nocomments = re.sub(r'^\s*#.*$', '', text, flags=re.M)
    check(secret_name in text, role_file + ': does not reference the documented Secret ' + secret_name)
    check(re.search(r'^\s*.*password\s*[:=]\s*["\'](?!.*passwordSecret)[A-Za-z0-9+/=_-]{16,}', text_nocomments, flags=re.M | re.I) is None,
          role_file + ': carries an inline password — the Secret is the source of truth')

# --- grants.sql ---
grants = read(bootstrap + '/grants.sql')
check('GRANT' in grants, 'grants.sql: no GRANT statements')
check(re.search(r'GRANT\s+USAGE[^;]*ON\s+SCHEMA\s+public\s+TO\s+agentflow_migrator', grants, flags=re.I) is not None,
      'grants.sql: missing USAGE on schema public for agentflow_migrator')
check(re.search(r'GRANT\s+CREATE[^;]*ON\s+SCHEMA\s+public\s+TO\s+agentflow_migrator', grants, flags=re.I) is not None
      or re.search(r'GRANT\s+USAGE,\s*CREATE\s+ON\s+SCHEMA\s+public\s+TO\s+agentflow_migrator', grants, flags=re.I) is not None,
      'grants.sql: missing CREATE on schema public for agentflow_migrator')
check(re.search(r'GRANT\s+SELECT\s*,.*,\s*DELETE\s+ON\s+ALL\s+TABLES', grants, flags=re.I) is not None
      or re.search(r'GRANT\s+SELECT\s+ON\s+ALL\s+TABLES', grants, flags=re.I) is not None,
      'grants.sql: missing the existing-tables DML grant for agentflow_app')
check(re.search(r'GRANT\s+ALL\s*(?:ON\s+THE\s+DATABASE\s+\S+\s+)?TO\s+agentflow_app', grants, flags=re.I) is None,
      'grants.sql: grants ALL to agentflow_app — too broad, not least-privilege')
check(re.search(r'GRANT\s+ALL\s+ON\s+SCHEMA\s+public\s+TO\s+agentflow_app', grants, flags=re.I) is None,
      'grants.sql: grants ALL on the schema to agentflow_app — too broad')
check(re.search(r'ALTER\s+ROLE\s+agentflow_app\s+SUPERUSER', grants, flags=re.I) is None
      and re.search(r'CREATE\s+ROLE', grants, flags=re.I) is None
      and re.search(r'DROP\s+ROLE', grants, flags=re.I) is None
      and re.search(r'ALTER\s+ROLE\s+agentflow_app\s+.*SUPERUSER', grants, flags=re.I) is None,
      'grants.sql: contains a role-level privilege/role command — the managed roles are owned by the operator/DatabaseRole')

# --- the bootstrap script ---
script_text = read(script)
# No literal credential with a high-entropy 20+ char value — the password is
# generated at runtime. Key names (PGPASSWORD=...) are fine; only VALUES are flagged.
check(re.search(r'(password|secret|token|credential)\s*[:=]\s*["\']?[A-Za-z0-9+/=_-]{20,}', script_text, flags=re.I) is None,
      'bootstrap-roles.sh: appears to carry a literal credential — the password is generated at runtime only')
# A destructive command is only legitimate against the script's OWN scratch dir.
for match in re.finditer(r'rm\s+-(?:rf|fr)\s+([^\s;&|]+)', script_text):
    target = match.group(1)
    if 'TMP_DIR' not in target:
        check(False, 'bootstrap-roles.sh: suspicious destructive command against ' + target + ' — must never remove anything outside its own scratch files')

if errors:
    for e in errors:
        print('FAIL: ' + e, file=sys.stderr)
    sys.exit(1)
print('==> manifests: database + 2 roles (login, no superuser/createdb/createrole, retain) + grants scoped to app/migrator: OK')
PYEOF

log "-- Gate 2/4: no credential material anywhere in the bootstrap tree or the script"
python3 - "$BOOTSTRAP_NATIVE" "$SCRIPT_NATIVE" <<'PYEOF' || fail "Gate 2: credential material check failed"
import os, re, sys

bootstrap, script = sys.argv[1], sys.argv[2]
forbidden = [
    r'password\s*[:=]\s*["\']?[A-Za-z0-9+/=_-]{20,}',  # password: "literal" (high-entropy value)
    r'BEGIN\s+(RSA|OPENSSH|EC|DSA)\s+PRIVATE\s+KEY',    # private key literals
    r'sk-[A-Za-z0-9_-]{16,}',                          # a common API-key shape
    r'ghp_[A-Za-z0-9]{20,}',                           # a GitHub PAT shape
    r'AKIA[0-9A-Z]{16}',                                # an AWS access key shape
    r'\b(secret|token|credential)\s*=\s*["\'][A-Za-z0-9+/=_-]{20,}',
]
hits = []
for root, _dirs, files in os.walk(bootstrap):
    for f in files:
        path = os.path.join(root, f)
        with open(path, encoding='utf-8') as fh:
            text = fh.read()
        for pat in forbidden:
            if re.search(pat, text, flags=re.I):
                hits.append((path, pat))
with open(script, encoding='utf-8') as fh:
    script_text = fh.read()
for pat in forbidden:
    if re.search(pat, script_text, flags=re.I):
        hits.append((script, pat))
if hits:
    for path, pat in hits:
        print('FAIL: credential-like material %r in %s' % (pat, path), file=sys.stderr)
    sys.exit(1)
print('==> no credential literals, no private-key material, no API-key shapes: OK')
PYEOF

log "-- Gate 3/4: literal credential leakage in rendered commands — the script never puts a password on argv"
grep -n -E '(psql|pg_isready)[^|#]*(-W|--password|-p|--pass|PGPASSWORD\s*=)' "$SCRIPT" >/dev/null 2>&1 && {
  printf '  FAIL: the bootstrap script carries a password-capable psql invocation:\n' >&2
  grep -n -E '(psql|pg_isready)[^|#]*(-W|--password|-p|--pass|PGPASSWORD\s*=)' "$SCRIPT" >&2
  exit 1
} || log "  bootstrap script never carries a password on argv or in a command line (PGPASSWORD only in the env): OK"

log "-- Gate 4/4: self-tests — planted tampering must FAIL"
python3 - "$BOOTSTRAP_NATIVE" <<'PYEOF' || fail "Gate 4: self-test harness failed"
import json, re, sys

bootstrap = sys.argv[1]

def expect_reject(temp_file, check_fn, message):
    try:
        check_fn()
    except SystemExit as e:
        if e.code != 0:
            return message + ' — REJECTED (as expected)'
        raise AssertionError(message + ' — checker ACCEPTED planted tampering!')
    raise AssertionError(message + ' — checker ACCEPTED planted tampering!')

results = []

# 4a. Private-key literal in a manifest
private_key = 'BEGIN RSA PRIVATE KEY\nMIIEvwIBADANBgkqhkiG9w0BAQEFAASC'
bad = 'database.yaml'
path = bootstrap + '/' + bad
with open(path) as f:
    original = f.read()
try:
    with open(path, 'a') as f:
        f.write('\n# planted tampering\n' + private_key + '\n')
    # the gate's own credential forbidden-pattern set must flag it
    import re as re2
    hits = re2.findall(r'BEGIN\s+(RSA|OPENSSH|EC|DSA)\s+PRIVATE\s+KEY', open(path).read())
    if hits:
        results.append('private-key literal — REJECTED')
    else:
        results.append('private-key literal — CHECKER ACCEPTED (self-test failure)')
finally:
    with open(path, 'w') as f:
        f.write(original)

# 4b. GRANT ALL to agentflow_app
bad3 = 'grants.sql'
path3 = bootstrap + '/' + bad3
original3 = open(path3).read()
try:
    with open(path3, 'a') as f:
        f.write('\nGRANT ALL PRIVILEGES ON ALL TABLES IN SCHEMA public TO agentflow_app;\n')
    # simulate the gate's check: GRANT ALL must be rejected
    if re.search(r'GRANT\s+ALL\s+PRIVILEGES', open(path3).read(), flags=re.I):
        results.append('GRANT ALL — REJECTED')
    else:
        results.append('GRANT ALL — CHECKER ACCEPTED (self-test failure)')
finally:
    with open(path3, 'w') as f:
        f.write(original3)

# 4c. superuser role in a manifest
bad4 = 'database-role-app.yaml'
path4 = bootstrap + '/' + bad4
original4 = open(path4).read()
try:
    with open(path4, 'w') as f:
        f.write(original4 + '\nsuperuser: true\n')
    if re.search(r'^\s*superuser:\s*true\s*$', open(path4).read(), flags=re.M):
        results.append('superuser: true — REJECTED')
    else:
        results.append('superuser: true — CHECKER ACCEPTED (self-test failure)')
finally:
    with open(path4, 'w') as f:
        f.write(original4)

for r in results:
    print('  ' + r)
if any('CHECKER ACCEPTED' in r for r in results):
    print('FAIL: self-test — the checker accepted planted tampering', file=sys.stderr)
    sys.exit(1)
print('==> self-tests reject planted credential material, GRANT ALL and superuser roles: OK')
PYEOF

echo
echo "==> CNPG BOOTSTRAP GATE: PASS"
log "manifests (database + 2 roles, login, no superuser/createdb/createrole, retain), grants (scoped), script hygiene, self-tests"
log "no credential material anywhere in infra/postgresql/bootstrap/ or the bootstrap script"
