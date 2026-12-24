#!/usr/bin/env bash
#
# Access-matrix completeness gate (S16-35, D2=1, D3=1).
#
# Pins the S16-35 acceptance criterion — "every endpoint of the inventory
# has an explicit AccessMatrix rule, and no rule is stale" — as a
# deterministic static gate over the tree. A new controller endpoint that
# lands without a rule (or a rule left behind when its endpoint is removed)
# fails CI instead of silently falling through to
# anyRequest().authenticated() with no permission gate.
#
# Both directions are asserted (D3=1):
#   (a) every controller mapping has a matching AccessMatrix rule
#       (same HTTP method + same normalized path pattern);
#   (b) every AccessMatrix rule matches at least one controller mapping.
#
# Sources, parsed as source text (no Gradle, no Spring boot):
#   * Controller mappings under
#     apps/agentflow-app/src/main/java/** — class-level @RequestMapping
#     base path joined with every method-level @GetMapping /
#     @PostMapping / @PutMapping / @DeleteMapping / @PatchMapping
#     (bare @PostMapping with no value -> the base path; valued forms;
#     multi-line annotations; {id} / {workflowId} / {runId} /
#     {documentId} path variables normalized to "*").
#   * EndpointRule literals in
#     identity/application/authorization/AccessMatrix.java
#     (method + API_V1 + "/pattern").
#
# Exception allowlist — EXPECTED EMPTY (D3=1): any future entry needs a
# rationale comment on the line above it, never a silent pattern
# weakening. Entry shape: "METHOD /api/v1/pattern: rationale".
#
#   Exit 0 — both directions match.
#   Exit 1 — an unmapped mapping, a stale rule, or an empty scope
#            (no controller files / no AccessMatrix found — a broken
#            pathspec must never pass silently).
#   Exit 2 — a usage error.
#
# Usage:
#   bash scripts/check-access-matrix.sh
#   bash scripts/check-access-matrix.sh --self-test
#   bash scripts/check-access-matrix.sh --help
#
# Zero dependencies beyond bash + find + grep + sed; no live stack, no
# Gradle, no network. Works from any cwd (the repo root is resolved from
# the script path). CI job: "access matrix completeness gate (S16-35)"
# in .github/workflows/security.yml.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"

# Exception allowlist — EXPECTED EMPTY (S16-35 D3=1). Any future entry
# needs a rationale comment above it, never a silent pattern weakening.
EXCEPTION_ALLOWLIST=()

usage() {
  sed -n '2,57p' "$0" | sed 's/^# \{0,1\}//'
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

# ---- helpers ---------------------------------------------------------------

# normalize_path <path> — replace every {name} path variable with "*".
normalize_path() {
  printf '%s' "$1" | sed -E 's/\{[^}]+\}/*/g'
}

# paren_delta <string> — print opens minus closes for '(' / ')' in it.
paren_delta() {
  local s="$1" d=0 i c
  for ((i = 0; i < ${#s}; i++)); do
    c="${s:i:1}"
    case "$c" in
      '(') d=$((d + 1)) ;;
      ')') d=$((d - 1)) ;;
    esac
  done
  printf '%s' "$d"
}

# is_exception <"METHOD /api/v1/pattern"> — 0 when allowlisted.
is_exception() {
  local key="$1" entry
  if (( ${#EXCEPTION_ALLOWLIST[@]} == 0 )); then return 1; fi
  for entry in "${EXCEPTION_ALLOWLIST[@]}"; do
    if [[ "${entry%%:*}" == "$key" ]]; then return 0; fi
  done
  return 1
}

# ---- controller parsing ----------------------------------------------------

# Globals filled by the parsers below; run_gate resets them per run.
MAPPINGS=()
RULES=()
CURRENT_BASE=""

# process_annotation <annotation-name> <buffer> — the buffer holds the
# whole (possibly multi-line) annotation, from "@XMapping" to its
# closing ')'. A first @RequestMapping sets the class base path; every
# other mapping appends "METHOD <joined, normalized path>" to MAPPINGS.
process_annotation() {
  local name="$1" buf="$2" path_value=""
  if [[ "$buf" =~ value[[:space:]]*=[[:space:]]*\"([^\"]*)\" ]]; then
    path_value="${BASH_REMATCH[1]}"
  elif [[ "$buf" =~ path[[:space:]]*=[[:space:]]*\"([^\"]*)\" ]]; then
    path_value="${BASH_REMATCH[1]}"
  elif [[ "$buf" =~ \"([^\"]*)\" ]]; then
    path_value="${BASH_REMATCH[1]}"
  fi
  if [[ "$name" == "RequestMapping" && -z "$CURRENT_BASE" ]]; then
    CURRENT_BASE="$path_value"
    return 0
  fi
  local method=""
  case "$name" in
    GetMapping) method="GET" ;;
    PostMapping) method="POST" ;;
    PutMapping) method="PUT" ;;
    DeleteMapping) method="DELETE" ;;
    PatchMapping) method="PATCH" ;;
    RequestMapping)
      if [[ "$buf" =~ method[[:space:]]*=[[:space:]]*RequestMethod\.([A-Z]+) ]]; then
        method="${BASH_REMATCH[1]}"
      else
        method="*"
      fi
      ;;
  esac
  local joined
  if [[ -n "$path_value" ]]; then
    if [[ -n "$CURRENT_BASE" ]]; then
      joined="$CURRENT_BASE$path_value"
    else
      joined="$path_value"
    fi
  else
    joined="$CURRENT_BASE"
  fi
  MAPPINGS+=("$method $(normalize_path "$joined")")
  return 0
}

parse_controller_file() {
  local file="$1" line trimmed buf="" depth=0 in_ann=0 ann_name=""
  CURRENT_BASE=""
  while IFS= read -r line || [[ -n "$line" ]]; do
    trimmed="${line#"${line%%[![:space:]]*}"}"
    if ((in_ann)); then
      buf+=$'\n'"$line"
      depth=$((depth + $(paren_delta "$line")))
      if ((depth == 0)); then
        process_annotation "$ann_name" "$buf"
        in_ann=0
        buf=""
      fi
      continue
    fi
    case "$trimmed" in
      '#'|'//'|'*'|'/*') continue ;;
    esac
    if [[ "$trimmed" =~ ^@([A-Za-z]+Mapping) ]]; then
      ann_name="${BASH_REMATCH[1]}"
      case "$ann_name" in
        GetMapping|PostMapping|PutMapping|DeleteMapping|PatchMapping|RequestMapping) ;;
        *) continue ;;
      esac
      buf="$line"
      depth=$(paren_delta "$line")
      if ((depth == 0)); then
        process_annotation "$ann_name" "$buf"
        buf=""
      else
        in_ann=1
      fi
    fi
  done < "$file"
}

# ---- AccessMatrix parsing --------------------------------------------------

parse_access_matrix() {
  local file="$1" line buf="" depth=0 in_rule=0
  while IFS= read -r line || [[ -n "$line" ]]; do
    if ((in_rule)); then
      buf+=$'\n'"$line"
      depth=$((depth + $(paren_delta "$line")))
      if ((depth <= 0)); then
        parse_rule_buffer "$buf"
        in_rule=0
        buf=""
      fi
      continue
    fi
    if [[ "$line" == *"new EndpointRule("* ]]; then
      buf="$line"
      depth=$(paren_delta "$line")
      if ((depth <= 0)); then
        parse_rule_buffer "$buf"
        buf=""
      else
        in_rule=1
      fi
    fi
  done < "$file"
}

parse_rule_buffer() {
  local buf="$1" rest method="" pattern=""
  [[ "$buf" =~ \"([^\"]*)\" ]] || return 0
  method="${BASH_REMATCH[1]}"
  # Strip the first quoted string, then read the second one.
  rest="${buf#*\"}"
  rest="${rest#*\"}"
  [[ "$rest" =~ \"([^\"]*)\" ]] || return 0
  pattern="${BASH_REMATCH[1]}"
  if [[ "$pattern" != /api/v1* ]]; then
    pattern="/api/v1$pattern"
  fi
  RULES+=("$method $(normalize_path "$pattern")")
}

# ---- gate -------------------------------------------------------------------

# run_gate <base-dir> — parse <base>/apps/agentflow-app/src/main/java and
# <base>/.../AccessMatrix.java, assert both directions, print one OK line
# on success. Returns 0 on match, 1 on unmapped / stale / empty scope.
run_gate() {
  local base="$1"
  MAPPINGS=()
  RULES=()
  local -a controller_files=()
  mapfile -t controller_files < <(find "$base/apps/agentflow-app/src/main/java" -type f -name '*Controller.java' 2>/dev/null | sort || true)
  if ((${#controller_files[@]} == 0)); then
    printf 'FAIL: empty scope — no *Controller.java files found under %s/apps/agentflow-app/src/main/java (broken pathspec?)\n' "$base" >&2
    return 1
  fi
  local f
  for f in "${controller_files[@]}"; do
    parse_controller_file "$f"
  done
  local matrix_file
  matrix_file="$(find "$base" -type f -name 'AccessMatrix.java' 2>/dev/null | grep -E '/identity/application/authorization/AccessMatrix\.java$' | head -n 1 || true)"
  if [[ -z "$matrix_file" ]]; then
    printf 'FAIL: empty scope — AccessMatrix.java not found under %s (broken pathspec?)\n' "$base" >&2
    return 1
  fi
  parse_access_matrix "$matrix_file"
  if ((${#MAPPINGS[@]} == 0 || ${#RULES[@]} == 0)); then
    printf 'FAIL: empty scope — %d controller mapping(s), %d AccessMatrix rule(s) parsed from %s (parser found nothing?)\n' \
      "${#MAPPINGS[@]}" "${#RULES[@]}" "$base" >&2
    return 1
  fi
  local unmapped=() stale=() m r found
  for m in "${MAPPINGS[@]}"; do
    if is_exception "$m"; then continue; fi
    found=0
    for r in "${RULES[@]}"; do
      if [[ "$r" == "$m" ]]; then found=1; break; fi
    done
    if ((found == 0)); then unmapped+=("$m"); fi
  done
  for r in "${RULES[@]}"; do
    if is_exception "$r"; then continue; fi
    found=0
    for m in "${MAPPINGS[@]}"; do
      if [[ "$m" == "$r" ]]; then found=1; break; fi
    done
    if ((found == 0)); then stale+=("$r"); fi
  done
  if ((${#unmapped[@]} > 0 || ${#stale[@]} > 0)); then
    for m in "${unmapped[@]}"; do
      printf 'FAIL: unmapped controller endpoint (no AccessMatrix rule): %s\n' "$m" >&2
    done
    for r in "${stale[@]}"; do
      printf 'FAIL: stale AccessMatrix rule (no controller mapping): %s\n' "$r" >&2
    done
    printf 'FAIL: %d unmapped, %d stale (of %d mappings, %d rules)\n' \
      "${#unmapped[@]}" "${#stale[@]}" "${#MAPPINGS[@]}" "${#RULES[@]}" >&2
    return 1
  fi
  printf 'OK: %d controller mappings, %d AccessMatrix rules — all matched in both directions (exception allowlist: %d entries)\n' \
    "${#MAPPINGS[@]}" "${#RULES[@]}" "${#EXCEPTION_ALLOWLIST[@]}"
  return 0
}

# ---- self-test --------------------------------------------------------------

SCRATCH_DIR=""
cleanup_scratch() {
  # Only the MAIN shell cleans up: subshells (command substitution,
  # pipeline) can inherit the EXIT trap and would delete the scratch
  # dir mid-run.
  [[ "${BASH_SUBSHELL:-0}" -eq 0 ]] || return 0
  if [[ -n "$SCRATCH_DIR" && -d "$SCRATCH_DIR" ]]; then rm -rf "$SCRATCH_DIR"; fi
}
trap cleanup_scratch EXIT

ensure_scratch() {
  if [[ -z "$SCRATCH_DIR" ]]; then
    SCRATCH_DIR="$(mktemp -d "${TMPDIR:-/tmp}/agentflow-access-matrix-selftest.XXXXXXXX")"
  fi
}

# Plant fixtures under $1 — NEVER inside the real tree.
plant_fixtures() {
  local fix="$1"
  # Plant 1: a controller endpoint whose rule was dropped (unmapped).
  mkdir -p "$fix/unmapped/apps/agentflow-app/src/main/java/com/example/agentflow/selftest" \
           "$fix/unmapped/apps/agentflow-app/src/main/java/com/example/agentflow/identity/application/authorization"
  cat > "$fix/unmapped/apps/agentflow-app/src/main/java/com/example/agentflow/selftest/PlantedController.java" <<'PLANTED1'
package com.example.agentflow.selftest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/selftest")
class PlantedController {
  @GetMapping("/missing")
  void missing() {}
}
PLANTED1
  cat > "$fix/unmapped/apps/agentflow-app/src/main/java/com/example/agentflow/identity/application/authorization/AccessMatrix.java" <<'PLANTED1M'
package com.example.agentflow.identity.application.authorization;

public final class AccessMatrix {
  public record EndpointRule(String method, String pathPattern) {}
  private static final String API_V1 = "/api/v1";
  public AccessMatrix() {
    this.rules = java.util.List.of();
  }
  private final java.util.List<EndpointRule> rules;
}
PLANTED1M
  # Plant 2: a stale rule whose endpoint was removed (rule -> mapping).
  mkdir -p "$fix/stale/apps/agentflow-app/src/main/java/com/example/agentflow/selftest" \
           "$fix/stale/apps/agentflow-app/src/main/java/com/example/agentflow/identity/application/authorization"
  cat > "$fix/stale/apps/agentflow-app/src/main/java/com/example/agentflow/selftest/PlantedController.java" <<'PLANTED2'
package com.example.agentflow.selftest;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/selftest")
class PlantedController {
  @GetMapping("/known")
  void known() {}
}
PLANTED2
  cat > "$fix/stale/apps/agentflow-app/src/main/java/com/example/agentflow/identity/application/authorization/AccessMatrix.java" <<'PLANTED2M'
package com.example.agentflow.identity.application.authorization;

public final class AccessMatrix {
  public record EndpointRule(String method, String pathPattern) {}
  private static final String API_V1 = "/api/v1";
  public AccessMatrix() {
    this.rules = java.util.List.of(
        new EndpointRule("GET", API_V1 + "/selftest/known"),
        new EndpointRule("GET", API_V1 + "/selftest/stale"));
  }
  private final java.util.List<EndpointRule> rules;
}
PLANTED2M
  # Plant 3: empty scope — an empty directory (no controllers, no matrix).
  mkdir -p "$fix/empty"
}

run_self_test() {
  ensure_scratch
  local fix="$SCRATCH_DIR/fixtures"
  rm -rf "$fix"
  mkdir -p "$fix"
  plant_fixtures "$fix"
  local failed=0 out
  printf '  self-test: planted fixtures under the scratch dir (real tree untouched)\n'
  if run_gate "$fix/unmapped" > "$SCRATCH_DIR/out1.log" 2>&1; then
    printf '  FAIL: unmapped plant was NOT detected (gate passed on a dropped rule)\n' >&2
    failed=1
  else
    printf '  unmapped plant (dropped rule): DETECTED (exit 1)\n'
  fi
  if run_gate "$fix/stale" > "$SCRATCH_DIR/out2.log" 2>&1; then
    printf '  FAIL: stale-rule plant was NOT detected (gate passed on a rule with no endpoint)\n' >&2
    failed=1
  else
    printf '  stale-rule plant (rule with no endpoint): DETECTED (exit 1)\n'
  fi
  if run_gate "$fix/empty" > "$SCRATCH_DIR/out3.log" 2>&1; then
    printf '  FAIL: empty-scope plant was NOT detected (gate passed on an empty scope)\n' >&2
    failed=1
  else
    printf '  empty-scope plant: DETECTED (exit 1)\n'
  fi
  if ((failed)); then
    return 1
  fi
  return 0
}

# ---- main -------------------------------------------------------------------

if [[ "$MODE" == "selftest" ]]; then
  echo
  printf -- '-- self-test: the gate fails on planted violations (--self-test) --\n'
  if ! run_self_test; then
    echo
    echo "==> ACCESS-MATRIX GATE: FAIL (self-test expectations)" >&2
    exit 1
  fi
  echo
  printf -- '-- re-asserting the real tree is GREEN --\n'
  if ! run_gate "$ROOT"; then
    echo
    echo "==> ACCESS-MATRIX GATE: FAIL (real tree)" >&2
    exit 1
  fi
  echo
  echo "==> ACCESS-MATRIX GATE: PASS (self-test + real tree)"
  exit 0
fi

if run_gate "$ROOT"; then
  echo "==> ACCESS-MATRIX GATE: PASS"
  exit 0
fi
echo "==> ACCESS-MATRIX GATE: FAIL" >&2
exit 1
