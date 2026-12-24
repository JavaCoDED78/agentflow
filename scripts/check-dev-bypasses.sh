#!/usr/bin/env bash
#
# Dev-bypass audit gate (S16-09).
#
# Pins the S16-09 acceptance criterion — "no unplanned security bypass in
# prod-like profiles" — as a deterministic grep-based gate over the tree. The
# audit sweeps themselves landed with S16-09 (zero unplanned bypasses found);
# this gate makes that state continuously verifiable. The rule it enforces
# (infra/AGENTS.md): "Default credentials are allowed only in `local` and are
# clearly marked." Prod-like = the Spring `kubernetes` profile + the Helm chart
# default render; local surfaces may carry clearly marked local-only defaults
# but must be unreachable from the prod-like path.
#
# Four rules over the real tree, each with an inline allowlist (file +
# rationale) — EXPECTED EMPTY; a future exemption is an entry here with a
# rationale comment, never a silent pattern weakening:
#
#   1. Review markers — tracked files under apps/, infra/, scripts/ carry no
#      word-boundary, case-sensitive review marker (the spellings live in
#      R1_PATTERN below; this gate excludes its own path from its own scan —
#      the pattern definition carries the markers as data — and
#      scripts/README.md deliberately avoids the spellings). Enumeration is
#      `git ls-files` (tracked files only — the same .gitignore-aware scope
#      `git grep` carries), never a filesystem walk: build artifacts and
#      ignored scratch never trip the gate.
#   2. Security-bypass shapes — the src/main trees of both Gradle subprojects
#      carry no custom trust managers, no HostnameVerifier, no @CrossOrigin,
#      no allowed-origins assignment, no disabled-TLS/SSL-verification shapes
#      and no mock/test/fake principals. Comment lines are skipped in both
#      passes, so javadoc prose cannot trip the patterns (structural
#      positions, not prose).
#   3. Compose credential defaults — every credential-shaped ${VAR:-default}
#      in infra/compose/docker-compose.yml (VAR matching PASSWORD/SECRET/
#      TOKEN/ACCESS_KEY/PRIVATE_KEY — usernames, db names and ports are NOT
#      credential material) carries a comment line containing `local`
#      (case-insensitive) within the 14 lines above. ${VAR:?required} shapes
#      (no default — e.g. KAFKA_CLUSTER_ID) are never matched.
#   4. Helm values literals — infra/helm/**/values*.yaml carry no plaintext
#      credential values: credential-shaped keys carry only name-only
#      references, empty values, placeholders or k8s boolean feature flags,
#      and the known local-default literals never appear as values. This is a
#      fast values-file shape check that COMPLEMENTS the full-render
#      credential scan of scripts/check-helm-secrets.sh (S15-09, the
#      helm-secret-gate job) — it never duplicates it.
#
# The normal run additionally plants one synthetic violation per rule in a
# scratch directory under the system temp dir (NEVER in the real tree; removed
# by an EXIT trap) and asserts each rule detects it — a gate that cannot fail
# is not a gate. `--self-test` runs the planted-violation proof on its own and
# then re-asserts the real tree is green.
#
# Rules 1, 2 and 4 additionally assert a NON-EMPTY SCOPE (S16-34): each scan
# counts the files its pathspec enumerated - before the self-reference
# exclusion and the allowlist filter - and zero enumerated files means a
# broken pathspec silently zeroed the rule, which is a failure (exit 1),
# never a silent pass. Both self-test modes plant one empty-pathspec probe
# per rule (empty stdin) and assert the scan reports it, pinning the assert.
#
#   Exit 0 — all rules pass (and the self-test detects every planting).
#            Exit 1 — a violation, an empty-scope rule, or a self-test expectation failed.
#            Exit 2 — a usage error or a missing tool/scope.
#
# Usage:
#   bash scripts/check-dev-bypasses.sh
#   bash scripts/check-dev-bypasses.sh --self-test
#   bash scripts/check-dev-bypasses.sh --help
#
# Zero dependencies beyond bash + git + grep; no live stack, no Gradle, no
# network. Works from any cwd (the repo root is resolved from the script path).
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
# Native (Windows) path form — the git on this host is a native binary, which
# does not resolve MSYS paths like /d/Project/AI/AGENTFLOW/... (the sibling
# gates' convention for their native tools; on Linux cygpath is absent and the
# POSIX path is used as-is).
ROOT_NATIVE="$(cygpath -w "$ROOT" 2>/dev/null || echo "$ROOT")"

# The gate's own path — the rule-1 self-reference exclusion. The R1_PATTERN
# definition below carries the review markers as DATA; scanning the gate with
# the gate would be circular. The exclusion is by exact path and nothing else.
GATE_SELF="scripts/check-dev-bypasses.sh"

#
# Non-empty scope assertion (S16-34): rules 1/2/4 count the files their
# pathspec enumerated; zero enumerated files is a failure, never a silent
# pass. The scans increment these globals; the verdict paths turn a
# non-zero SCOPE_FAILURES into exit 1.
SCOPE_FAILURES=0
SCOPE_EMPTY_RULES=""

log() { printf '  %s\n' "$*"; }
fail() { printf '  FAIL: %s\n' "$*" >&2; exit 1; }
die() { echo "ERROR: $*" >&2; exit 2; }

usage() {
  sed -n '2,69p' "$0" | sed 's/^# \{0,1\}//'
  exit 0
}

MODE="normal"
while (($#)); do
  case "$1" in
    --help|-h) usage ;;
    --self-test) MODE="selftest" ;;
    *) echo "error: unknown argument '$1' (use --help)" >&2; exit 2 ;;
  esac
  shift
done

# ---- rule definitions ──────────────────────────────────────────────────────

# Rule 1 — the review-marker pattern: word-boundary, case-sensitive. The
# boundaries are REQUIRED: a non-boundary XXX matches the mktemp XXXXXX
# templates (~28 files under the rule-1 scope), and a case-insensitive HACK
# matches `withAcks` in test code.
R1_PATTERN='\b(TODO|FIXME|HACK|XXX)\b'
# Inline allowlist — EXPECTED EMPTY (the S16-09 audit found zero markers).
# Entry shape: "path/relative/to/root: rationale". An entry without a
# rationale is rejected in review.
RULE1_ALLOWLIST=()

# Rule 2 — the forbidden shapes over the src/main trees, in two passes: a
# case-sensitive pass for the structural identifiers/literals and a
# case-insensitive pass for the camelCase property and principal shapes.
# Both passes skip comment lines (javadoc prose cannot trip them).
R2_CS_PATTERN='X509TrustManager|HostnameVerifier|@CrossOrigin|sslmode=disable|verify=false|verify_false|skip[-_]tls'
R2_CI_PATTERN='allowedOrigins?[[:space:]]*[=(]|(mock|test|fake)principal'
# grep -n output shape "NN:<line content>" — a line whose content starts with
# a comment marker is skipped (line numbers survive the filter).
R2_COMMENT_RE='^[0-9]+:[[:space:]]*(//|\*|/\*|#)'
RULE2_ALLOWLIST=()

# Rule 3 — compose credential defaults.
R3_FILE="infra/compose/docker-compose.yml"
R3_DEFAULT_RE='\$\{[A-Za-z_][A-Za-z0-9_]*:-[^}]*\}'
R3_CRED_VAR_RE='PASSWORD|SECRET|TOKEN|ACCESS_KEY|PRIVATE_KEY'
R3_MARKER_WINDOW=14
# Inline allowlist — EXPECTED EMPTY. Entry shape: "VAR_NAME: rationale".
RULE3_ALLOWLIST=()

# Rule 4 — helm values literals.
R4_FILE_GLOB_RE='(^|/)values[^/]*\.yaml$'
R4_KEY_RE='^[[:space:]]*(-[[:space:]]+)?([A-Za-z0-9_.-]+):[[:space:]]*(.*)$'
R4_CRED_KEY_RE='password|passwd|secret|token|apikey|api_key|access_key'
R4_REF_KEY_RE='ref|prefix|name|store'
# The known local-default literals (the compose file's local-only defaults)
# must never appear as VALUES in a helm values file — any key.
R4_KNOWN_LITERALS=('agentflow-dev' 'local-dev-m2m-secret-rotate-me' 'admin')
# Inline allowlist — EXPECTED EMPTY. Entry shape: "path/relative/to/root: rationale".
RULE4_ALLOWLIST=()

# ---- shared helpers ────────────────────────────────────────────────────────

# allowlisted <allowlist-array-name> <key> — returns 0 when the key carries an
# inline allowlist entry (the entry's rationale is the comment above the array).
allowlisted() {
  local -n _al="$1" entry
  for entry in "${_al[@]}"; do
    if [[ "${entry%%:*}" == "$2" ]]; then return 0; fi
  done
  return 1
}

# ---- rule 1: review markers ────────────────────────────────────────────────

RULE1_CHECKED=0; RULE1_HITS=0; RULE1_ALLOWLISTED=0

rule1_scan() { # $1 = base dir; NUL-delimited base-relative paths on stdin
  local base="$1" f hit line scoped=0
  RULE1_CHECKED=0; RULE1_HITS=0; RULE1_ALLOWLISTED=0
  while IFS= read -r -d '' f; do
    [[ -n "$f" ]] || continue
    scoped=$((scoped + 1))
    # Self-reference exclusion — see GATE_SELF above (documented, by exact path).
    if [[ "$f" == "$GATE_SELF" ]]; then continue; fi
    if allowlisted RULE1_ALLOWLIST "$f"; then
      RULE1_ALLOWLISTED=$((RULE1_ALLOWLISTED + 1)); continue
    fi
    RULE1_CHECKED=$((RULE1_CHECKED + 1))
    hit="$(grep -nE "$R1_PATTERN" -- "$base/$f" || true)"
    [[ -z "$hit" ]] && continue
    while IFS= read -r line; do
      RULE1_HITS=$((RULE1_HITS + 1))
      printf 'VIOLATION [rule 1] %s:%s: review marker\n' "$f" "${line%%:*}"
      printf '  hint: fix or remove the marker, or add an inline allowlist entry with a rationale (the allowlist is expected EMPTY)\n'
    done <<< "$hit"
  done
  if ((scoped == 0)); then
    printf 'EMPTY-SCOPE [rule 1] zero files enumerated - the scope pathspec returned nothing (broken pathspec?); refusing to pass silently\n'
    SCOPE_FAILURES=$((SCOPE_FAILURES + 1))
    SCOPE_EMPTY_RULES="${SCOPE_EMPTY_RULES:+$SCOPE_EMPTY_RULES }1"
  fi
  return 0
}

rule1_over_real_tree() {
  rule1_scan "$ROOT" < <(git -C "$ROOT_NATIVE" ls-files -z -- apps infra scripts)
}

# ---- rule 2: security-bypass shapes ────────────────────────────────────────

RULE2_CHECKED=0; RULE2_HITS=0; RULE2_ALLOWLISTED=0

rule2_scan() { # $1 = base dir; NUL-delimited base-relative paths on stdin
  local base="$1" f hit line scoped=0
  RULE2_CHECKED=0; RULE2_HITS=0; RULE2_ALLOWLISTED=0
  while IFS= read -r -d '' f; do
    [[ -n "$f" ]] || continue
    scoped=$((scoped + 1))
    if allowlisted RULE2_ALLOWLIST "$f"; then
      RULE2_ALLOWLISTED=$((RULE2_ALLOWLISTED + 1)); continue
    fi
    RULE2_CHECKED=$((RULE2_CHECKED + 1))
    # Both passes, comment lines filtered, deduplicated by line number.
    hit="$(
      { grep -nE "$R2_CS_PATTERN" -- "$base/$f" || true
        grep -niE "$R2_CI_PATTERN" -- "$base/$f" || true
      } | grep -vE "$R2_COMMENT_RE" | awk -F: '!seen[$1]++' || true
    )"
    [[ -z "$hit" ]] && continue
    while IFS= read -r line; do
      RULE2_HITS=$((RULE2_HITS + 1))
      printf 'VIOLATION [rule 2] %s:%s: security-bypass shape\n' "$f" "${line%%:*}"
      printf '  hint: remove the bypass shape; permissions and trust decisions belong to the backend (invariant 7)\n'
    done <<< "$hit"
  done
  if ((scoped == 0)); then
    printf 'EMPTY-SCOPE [rule 2] zero files enumerated - the scope pathspec returned nothing (broken pathspec?); refusing to pass silently\n'
    SCOPE_FAILURES=$((SCOPE_FAILURES + 1))
    SCOPE_EMPTY_RULES="${SCOPE_EMPTY_RULES:+$SCOPE_EMPTY_RULES }2"
  fi
  return 0
}

rule2_over_real_tree() {
  rule2_scan "$ROOT" < <(git -C "$ROOT_NATIVE" ls-files -z -- \
    apps/agentflow-app/src/main apps/agentflow-mcp-lab/src/main)
}

# ---- rule 3: compose credential defaults ───────────────────────────────────

RULE3_CHECKED=0; RULE3_HITS=0; RULE3_ALLOWLISTED=0

rule3_scan() { # $1 = base dir
  local base="$1"
  local full="$base/$R3_FILE"
  local -a lines
  local ln content rest var token lo j t marked
  RULE3_CHECKED=0; RULE3_HITS=0; RULE3_ALLOWLISTED=0
  [[ -f "$full" ]] || die "rule 3: $R3_FILE not found under $base"
  RULE3_CHECKED=1
  mapfile -t lines < "$full"
  while IFS=: read -r ln content; do
    rest="$content"
    # Walk every ${ occurrence with string ops: the bash regex engine differs
    # from grep's on the \{ \} escapes, so the walk is deterministic across
    # hosts (the outer grep -n keeps GNU grep's engine for the line filter).
    while [[ "$rest" == *'${'* ]]; do
      rest="${rest#*'${'}"
      # The variable name is the token before the first ":-" — a ${VAR:?...}
      # (required, no default — e.g. KAFKA_CLUSTER_ID) or ${VAR} shape has no
      # ":-" before its closing brace; the name validation below refuses
      # those and any malformed token.
      if [[ "$rest" != *':-'* ]]; then continue; fi
      token="${rest%%:-*}"
      if [[ ! "$token" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then continue; fi
      var="$token"
      # Only credential-shaped vars are in scope (usernames/db names/ports are
      # not credential material).
      [[ "$var" =~ $R3_CRED_VAR_RE ]] || continue
      if allowlisted RULE3_ALLOWLIST "$var"; then
        RULE3_ALLOWLISTED=$((RULE3_ALLOWLISTED + 1)); continue
      fi
      # The marking: a comment line containing `local` (case-insensitive)
      # within R3_MARKER_WINDOW lines above the default.
      lo=$((ln - 1 - R3_MARKER_WINDOW)); ((lo < 0)) && lo=0
      marked=0
      for ((j = lo; j < ln - 1; j++)); do
        t="${lines[j]}"
        t="${t#"${t%%[![:space:]]*}"}"
        if [[ "$t" == '#'* && "${t,,}" == *local* ]]; then marked=1; break; fi
      done
      if ((marked)); then continue; fi
      RULE3_HITS=$((RULE3_HITS + 1))
      printf 'VIOLATION [rule 3] %s:%s: unmarked credential default ${%s:-...}\n' "$R3_FILE" "$ln" "$var"
      printf '  hint: mark the default local-only (a comment containing "local" within %d lines above) or move the value to the git-ignored .env — infra/AGENTS.md: default credentials are allowed only in local and are clearly marked\n' "$R3_MARKER_WINDOW"
    done
  done < <(grep -nE "$R3_DEFAULT_RE" -- "$full" || true)
  return 0
}

rule3_over_real_tree() { rule3_scan "$ROOT"; }

# ---- rule 4: helm values literals ──────────────────────────────────────────

RULE4_CHECKED=0; RULE4_HITS=0; RULE4_ALLOWLISTED=0

rule4_scan() { # $1 = base dir; NUL-delimited base-relative paths on stdin
  local base="$1" f line key val kl t lit i scoped=0
  local -a lines
  RULE4_CHECKED=0; RULE4_HITS=0; RULE4_ALLOWLISTED=0
  while IFS= read -r -d '' f; do
    [[ -n "$f" ]] || continue
    scoped=$((scoped + 1))
    if allowlisted RULE4_ALLOWLIST "$f"; then
      RULE4_ALLOWLISTED=$((RULE4_ALLOWLISTED + 1)); continue
    fi
    RULE4_CHECKED=$((RULE4_CHECKED + 1))
    mapfile -t lines < "$base/$f"
    for ((i = 0; i < ${#lines[@]}; i++)); do
      line="${lines[i]}"
      # Comment lines are documentation, never credential material.
      t="${line#"${line%%[![:space:]]*}"}"
      if [[ "$t" == '#'* ]]; then continue; fi
      if [[ "$line" =~ $R4_KEY_RE ]]; then
        key="${BASH_REMATCH[2]}"; val="${BASH_REMATCH[3]}"
      else
        continue
      fi
      # Trim and strip one quote layer so `key: "value"` and `key: value` agree.
      val="${val#"${val%%[![:space:]]*}"}"
      val="${val%"${val##*[![:space:]]}"}"
      if [[ "$val" == \"*\" && "${#val}" -ge 2 ]]; then
        val="${val:1:${#val}-2}"
      fi
      # (a) The known local-default literals never appear as values — any key.
      for lit in "${R4_KNOWN_LITERALS[@]}"; do
        if [[ "$val" == "$lit" ]]; then
          RULE4_HITS=$((RULE4_HITS + 1))
          printf 'VIOLATION [rule 4] %s:%d: known local-default literal as value of %s\n' "$f" "$((i + 1))" "$key"
          printf '  hint: values files carry name-only Secret references only — move the value out of band (check-helm-secrets.sh owns the full-render scan)\n'
        fi
      done
      # (b) Credential-shaped keys carry no non-empty literal value — except
      # name-only references, empties, placeholders, collections and the k8s
      # boolean feature flags (the sibling gate's SAFE_KEYS precedent:
      # automountServiceAccountToken — the flag name contains "token", its
      # value is a boolean, never credential material).
      kl="${key,,}"
      if [[ "$kl" =~ $R4_CRED_KEY_RE ]]; then
        if [[ "$kl" =~ $R4_REF_KEY_RE ]]; then continue; fi
        if [[ -z "$val" || "$val" == "CHANGEME" || "$val" == "CHANGEME-"* || "$val" == "CHANGEME_"* ]]; then continue; fi
        if [[ "$val" == "<"*">" || "$val" == '${'*"}" || "$val" == "[]" || "$val" == "{}" ]]; then continue; fi
        if [[ "$val" == "true" || "$val" == "false" ]]; then continue; fi
        RULE4_HITS=$((RULE4_HITS + 1))
        printf 'VIOLATION [rule 4] %s:%d: literal value on credential-shaped key %s\n' "$f" "$((i + 1))" "$key"
        printf '  hint: values files carry name-only Secret references only — move the value out of band (check-helm-secrets.sh owns the full-render scan)\n'
      fi
    done
  done
  if ((scoped == 0)); then
    printf 'EMPTY-SCOPE [rule 4] zero files enumerated - the scope pathspec returned nothing (broken pathspec?); refusing to pass silently\n'
    SCOPE_FAILURES=$((SCOPE_FAILURES + 1))
    SCOPE_EMPTY_RULES="${SCOPE_EMPTY_RULES:+$SCOPE_EMPTY_RULES }4"
  fi
  return 0
}

rule4_over_real_tree() {
  rule4_scan "$ROOT" < <(git -C "$ROOT_NATIVE" ls-files -- infra/helm \
    | grep -E "$R4_FILE_GLOB_RE" | tr '\n' '\0' || true)
}

# ---- summaries ─────────────────────────────────────────────────────────────

rule_summary() { # $1 = rule label, $2..$4 = checked/hits/allowlisted
  printf '  %s: files=%d hits=%d allowlisted=%d\n' "$1" "$2" "$3" "$4"
}

# ---- self-test ─────────────────────────────────────────────────────────────

SCRATCH_DIR=""
cleanup_scratch() {
  # Only the MAIN shell cleans up: subshells (command substitution, pipeline)
  # can inherit the EXIT trap and would delete the scratch dir mid-run.
  [[ "${BASH_SUBSHELL:-0}" -eq 0 ]] || return 0
  if [[ -n "$SCRATCH_DIR" && -d "$SCRATCH_DIR" ]]; then rm -rf "$SCRATCH_DIR"; fi
}
trap cleanup_scratch EXIT

ensure_scratch() {
  if [[ -z "$SCRATCH_DIR" ]]; then
    SCRATCH_DIR="$(mktemp -d "${TMPDIR:-/tmp}/agentflow-dev-bypass-selftest.XXXXXXXX")"
  fi
}

plant_fixtures() { # $1 = fixture dir — NEVER inside the real tree
  local fix="$1"
  mkdir -p "$fix/apps/selftest" \
           "$fix/apps/agentflow-app/src/main/java/com/example/agentflow/selftest" \
           "$fix/infra/compose" \
           "$fix/infra/helm/selftest"
  cat > "$fix/apps/selftest/Planted.java" <<'PLANTED_R1'
package com.example.agentflow.selftest;

// Planted for the gate self-test — a review marker; must be detected.
class Planted {
    // TODO: remove me before this ever reaches the tree.
}
PLANTED_R1
  cat > "$fix/apps/agentflow-app/src/main/java/com/example/agentflow/selftest/PlantedController.java" <<'PLANTED_R2'
package com.example.agentflow.selftest;

import org.springframework.web.bind.annotation.RestController;

// Planted for the gate self-test — a permissive CORS annotation; must be detected.
@RestController
class PlantedController {
    @CrossOrigin(origins = "*")
    void planted() {}
}
PLANTED_R2
  # The 14-line window above the default carries no marking comment at all
  # (deliberately: the word the marker rule looks for appears nowhere here).
  cat > "$fix/infra/compose/docker-compose.yml" <<'PLANTED_R3'
# Planted for the gate self-test — an UNMARKED credential default.
# The 14-line window above carries no marking comment at all.
services:
  selftest:
    image: alpine:3.21
    environment:
      SOME_PASSWORD: "${SOME_PASSWORD:-x}"
PLANTED_R3
  cat > "$fix/infra/helm/selftest/values.yaml" <<'PLANTED_R4'
# Planted for the gate self-test — a plaintext credential literal.
password: some-literal
PLANTED_R4
}

SELFTEST_FAILED=0

# run_self_test — plant one synthetic violation per rule under the scratch
# dir, assert each rule detects it (RED on the fixture), and (in "full" mode)
# re-assert the real tree is GREEN. Prints the per-rule result table.
run_self_test() { # $1 = detect-only | full
  local mode="$1" fix out probe_rule
  ensure_scratch
  fix="$SCRATCH_DIR/fixtures"
  rm -rf "$fix"
  mkdir -p "$fix"
  plant_fixtures "$fix"
  log "self-test: planted one synthetic violation per rule under the scratch dir (real tree untouched)"

  out="$(rule1_scan "$fix" < <(printf 'apps/selftest/Planted.java\0'))"
  if grep -q 'VIOLATION \[rule 1\]' <<< "$out"; then
    log "  rule 1: planted review marker DETECTED"
  else
    log "  FAIL: rule 1 did not detect its planted violation"
    SELFTEST_FAILED=1
  fi

  out="$(rule2_scan "$fix" < <(printf 'apps/agentflow-app/src/main/java/com/example/agentflow/selftest/PlantedController.java\0'))"
  if grep -q 'VIOLATION \[rule 2\]' <<< "$out"; then
    log "  rule 2: planted bypass shape DETECTED"
  else
    log "  FAIL: rule 2 did not detect its planted violation"
    SELFTEST_FAILED=1
  fi

  out="$(rule3_scan "$fix")"
  if grep -q 'VIOLATION \[rule 3\]' <<< "$out"; then
    log "  rule 3: planted unmarked credential default DETECTED"
  else
    log "  FAIL: rule 3 did not detect its planted violation"
    SELFTEST_FAILED=1
  fi

  out="$(rule4_scan "$fix" < <(printf 'infra/helm/selftest/values.yaml\0'))"
  if grep -q 'VIOLATION \[rule 4\]' <<< "$out"; then
    log "  rule 4: planted credential literal DETECTED"
  else
    log "  FAIL: rule 4 did not detect its planted violation"
    SELFTEST_FAILED=1
  fi

  # Empty-pathspec probes (S16-34): each scan fed EMPTY stdin must report
  # the EMPTY-SCOPE marker - a broken pathspec that silently zeroes a rule is
  # a failure, and this probe pins the non-empty scope assert. The scans run
  # in command substitution, so their SCOPE_FAILURES increments stay in the
  # subshell and never pollute the verdict counters.
  for probe_rule in 1 2 4; do
    case "$probe_rule" in
      1) out="$(rule1_scan "$fix" < /dev/null)" ;;
      2) out="$(rule2_scan "$fix" < /dev/null)" ;;
      4) out="$(rule4_scan "$fix" < /dev/null)" ;;
    esac
    if grep -qF "EMPTY-SCOPE [rule $probe_rule]" <<< "$out"; then
      log "  rule $probe_rule: empty-scope probe DETECTED"
    else
      log "  FAIL: rule $probe_rule empty-scope probe not detected"
      SELFTEST_FAILED=1
    fi
  done

  if [[ "$mode" == "full" ]]; then
    log "self-test: re-asserting the real tree is GREEN"
    local total=0
    rule1_over_real_tree; total=$((total + RULE1_HITS))
    rule2_over_real_tree; total=$((total + RULE2_HITS))
    rule3_over_real_tree; total=$((total + RULE3_HITS))
    rule4_over_real_tree; total=$((total + RULE4_HITS))
    if ((total > 0)); then
      log "  FAIL: the real tree is not green ($total hit(s) above)"
      SELFTEST_FAILED=1
    else
      log "  real tree: GREEN (all four rules)"
    fi
  fi
  return 0
}

# ---- main ──────────────────────────────────────────────────────────────────

if [[ "$MODE" == "selftest" ]]; then
  echo
  log "-- self-test: the gate fails on planted violations (--self-test) --"
  run_self_test "full"
  echo
  log "-- real-tree summaries (from the GREEN re-assertion above) --"
  rule_summary "rule 1 (review markers)" "$RULE1_CHECKED" "$RULE1_HITS" "$RULE1_ALLOWLISTED"
  rule_summary "rule 2 (bypass shapes)" "$RULE2_CHECKED" "$RULE2_HITS" "$RULE2_ALLOWLISTED"
  rule_summary "rule 3 (compose defaults)" "$RULE3_CHECKED" "$RULE3_HITS" "$RULE3_ALLOWLISTED"
  rule_summary "rule 4 (helm values)" "$RULE4_CHECKED" "$RULE4_HITS" "$RULE4_ALLOWLISTED"
  if ((SELFTEST_FAILED)); then
    echo
    echo "==> DEV-BYPASS AUDIT GATE: FAIL (self-test expectations)" >&2
    exit 1
  fi
  TOTAL_HITS=$((RULE1_HITS + RULE2_HITS + RULE3_HITS + RULE4_HITS))
  if ((TOTAL_HITS > 0)); then
    echo
    echo "==> DEV-BYPASS AUDIT GATE: FAIL ($TOTAL_HITS violation(s))" >&2
    exit 1
  fi
  if ((SCOPE_FAILURES > 0)); then
    echo
    echo "==> DEV-BYPASS AUDIT GATE: FAIL (empty scope on rules: $SCOPE_EMPTY_RULES)" >&2
    exit 1
  fi
  echo
  echo "==> DEV-BYPASS AUDIT GATE: PASS (self-test + real tree)"
  exit 0
fi

echo
log "-- Gate 1/4: review markers (tracked files under apps/, infra/, scripts/) --"
rule1_over_real_tree
rule_summary "rule 1 (review markers)" "$RULE1_CHECKED" "$RULE1_HITS" "$RULE1_ALLOWLISTED"

echo
log "-- Gate 2/4: security-bypass shapes (src/main of both Gradle subprojects) --"
rule2_over_real_tree
rule_summary "rule 2 (bypass shapes)" "$RULE2_CHECKED" "$RULE2_HITS" "$RULE2_ALLOWLISTED"

echo
log "-- Gate 3/4: compose credential defaults (local-only marking) --"
rule3_over_real_tree
rule_summary "rule 3 (compose defaults)" "$RULE3_CHECKED" "$RULE3_HITS" "$RULE3_ALLOWLISTED"

echo
log "-- Gate 4/4: helm values literals (name-only references) --"
rule4_over_real_tree
rule_summary "rule 4 (helm values)" "$RULE4_CHECKED" "$RULE4_HITS" "$RULE4_ALLOWLISTED"

TOTAL_HITS=$((RULE1_HITS + RULE2_HITS + RULE3_HITS + RULE4_HITS))
if ((TOTAL_HITS > 0)); then
  echo
  echo "==> DEV-BYPASS AUDIT GATE: FAIL ($TOTAL_HITS violation(s) — fix them or allowlist with a rationale)" >&2
  exit 1
fi

if ((SCOPE_FAILURES > 0)); then
  echo
  echo "==> DEV-BYPASS AUDIT GATE: FAIL (empty scope on rules: $SCOPE_EMPTY_RULES)" >&2
  exit 1
fi

echo
log "-- Gate 5/5: self-test — the gate fails on planted violations --"
run_self_test "detect-only"
if ((SELFTEST_FAILED)); then
  echo
  echo "==> DEV-BYPASS AUDIT GATE: FAIL (self-test expectations)" >&2
  exit 1
fi

echo
echo "==> DEV-BYPASS AUDIT GATE: PASS"
log "rules 1-4 green over the real tree; every planted violation detected"
