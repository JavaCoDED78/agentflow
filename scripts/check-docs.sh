#!/usr/bin/env bash
#
# Documentation verification gate (S16-19).
#
# Automated checks over the tracked markdown tree and the contract, ADR,
# changelog and runbook surfaces. Rules (contract amended 2026-12-24,
# facts re-derived from the tree by WS-B before coding):
#
#   R1  links      scripts/check-links.py -- relative links resolve and
#                  heading-slug fragments validate (GitHub slugs, verified
#                  against the shipped Sprint-16 CHANGELOG anchors).
#                  docs/superpowers/plans/** is EXEMPT (living plan records
#                  quote template shapes and verbatim lines by design).
#   R2  fences     fenced code blocks balanced. Opening fences anchored at
#                  up to 3-space indent; closing fence same character, at
#                  least the opening length, bare (CommonMark). Inline
#                  triple-backtick spans are not fences (the line-start
#                  anchor excludes them, e.g. docs/AGENTS.md diagrams bullet).
#   R3  mermaid    blocks whose info string is exactly 'mermaid'
#                  (case-insensitive) start with an allowed diagram type:
#                  flowchart, graph, sequenceDiagram, classDiagram,
#                  stateDiagram, stateDiagram-v2, C4Context, C4Container,
#                  C4Component, C4Dynamic.
#   R5  changelog  CHANGELOG.md shape: first '## ' section is bare
#                  'Unreleased'; every '## [v...]' header matches
#                  '## [v<version>] - <YYYY-MM-DD>'; '## Archived releases'
#                  allowed as a non-version section; '### ' subsections use
#                  the Keep a Changelog vocabulary (Added, Changed, Fixed,
#                  Security, Removed, Deprecated); real-tree mode also
#                  cross-checks that every local v* git tag has a section.
#   R6  contracts  contracts/openapi/openapi.json parses, its openapi key
#                  starts with '3.', every path starts with /api/v1; every
#                  contracts/**/*.json parses; every json-schema file has
#                  its .example.json; contracts/asyncapi/asyncapi.json
#                  parses; envelope-v1.json required/properties/
#                  additionalProperties exactly as the schema says.
#                  SCHEMA-DRIVEN: the contracts/AGENTS.md prose is NOT a
#                  gate input (causationId is optional in the schema).
#   R7  catalog    contracts/events/README.md table rows <-> json-schema
#                  files <-> asyncapi channels consistent: every row's
#                  literal maps to <literal>.payload.json and
#                  <literal>.payload.example.json (mixed dot/hyphen spelling
#                  is deliberate catalog literal -- never normalize), links
#                  resolve, and row count == channel count == payload
#                  schema count. Channel-to-literal linkage goes through
#                  each channel's publish message 'title': the naive
#                  'agentflow.' + eventType prefix rule does NOT hold
#                  (3 of 8 topics kebab-case the dots, e.g.
#                  agentflow.workflow.run-requested.v1 carries eventType
#                  workflow.run.requested.v1 -- S16-30 D1, documented in
#                  contracts/asyncapi/README.md).
#   R8  adr        every docs/adr/*.md except README.md is referenced by
#                  its basename in the docs/adr/README.md register. The
#                  register format (a markdown table of ADR links) supports
#                  this directly; no adaptation was needed.
#   R9  runbooks   both provisioned alert YAMLs exist (scope anchor); every
#                  runbook_url: line in them resolves to an existing
#                  repo-relative path after stripping the GitHub blob
#                  prefix; at least one URL per file. Line-based and
#                  stdlib only -- no pyyaml anywhere in this gate.
#
# R4 (mermaid captions) is deliberately NOT a gate rule: the strict form
# flags all 29 blocks and the nearest-non-empty form fails 14 heading-only
# blocks on day one. Caption placement is a manual checklist item
# (docs/documentation-checklist.md, WS-C).
#
# Non-automatable checks (quickstart walkthrough, runbook freshness,
# CHANGELOG final-version completeness) live in the manual checklist; this
# script is the automatable gate only.
#
# Usage:
#   scripts/check-docs.sh [ROOT]        real-tree mode (default): ROOT
#                                       defaults to script-dir/..; markdown
#                                       enumerated via git ls-files.
#   scripts/check-docs.sh --self-test   plant one violation per rule in a
#                                       scratch fixture tree (never inside
#                                       the real tree), assert the gate
#                                       detects each by rule id, then
#                                       re-assert the real tree is green.
#   scripts/check-docs.sh --help
#
# Exit codes: 0 = all rules pass; 1 = any rule fails (FAIL lines name the
# rule id and file:line); 2 = usage/environment error.
#
# Environment:
#   AGENTFLOW_GATE_PYTHON   python interpreter (default: python3, then
#                           python). Standard library only.
#   TMPDIR                  scratch root for --self-test (default /tmp).

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
RULE_IDS=(R1 R2 R3 R5 R6 R7 R8 R9)
EXEMPT_PREFIX="docs/superpowers/plans/"

die() {
    printf 'docs-gate: %s\n' "$*" >&2
    exit 2
}

[[ -f "$SCRIPT_DIR/check-links.py" ]] \
    || die "scripts/check-links.py not found next to check-docs.sh"

# ---------------------------------------------------------------------------
# Python interpreter: stdlib only, so python3 (or python) is enough.
# ---------------------------------------------------------------------------
PY=""
if [[ -n "${AGENTFLOW_GATE_PYTHON:-}" ]]; then
    PY="$AGENTFLOW_GATE_PYTHON"
elif command -v python3 >/dev/null 2>&1; then
    PY="python3"
elif command -v python >/dev/null 2>&1; then
    PY="python"
else
    die "no python interpreter found (set AGENTFLOW_GATE_PYTHON)"
fi

# python3 on this host is a native (Win32) binary and does not resolve MSYS
# paths such as /d/Project/... or /tmp/... -- convert before passing as argv
# (same discipline as scripts/check-kafka-topics.sh).
to_native() {
    if command -v cygpath >/dev/null 2>&1; then
        cygpath -w "$1" 2>/dev/null || printf '%s' "$1"
    else
        printf '%s' "$1"
    fi
}

usage() {
    cat <<'USAGE_EOF'
Usage: scripts/check-docs.sh [ROOT]          real-tree mode (default)
       scripts/check-docs.sh --self-test     fixture self-test + real tree
       scripts/check-docs.sh --help

ROOT defaults to script-dir/.. . Rules: R1 links, R2 fences, R3 mermaid
types, R5 changelog, R6 contracts, R7 event catalog, R8 ADR register,
R9 alert runbook targets. Exit 0 pass, 1 fail, 2 usage/environment error.
USAGE_EOF
}

# ---------------------------------------------------------------------------
# run_gate <base-dir> <git|find>
# Runs every rule against <base-dir>. 'git' enumerates tracked markdown via
# git ls-files (real tree); 'find' walks the tree (self-test scratch, which
# is not a git repository -- git-dependent assertions are skipped there).
# Prints per-rule INFO lines and FAIL lines (rule id + file:line), then a
# SUMMARY line with per-rule counts. Returns 0 only when every rule passes.
# ---------------------------------------------------------------------------
run_gate() {
    local base="$1" enum="$2"
    local base_native script_native out rc1 out2 rc2
    base_native="$(to_native "$base")"
    # The script path itself is an argv too: native python3 resolves
    # '/d/...' as '<current-drive>:\d\...', so hand it the Win32 form.
    script_native="$(to_native "$SCRIPT_DIR")"

    out="$("$PY" "$script_native/check-links.py" --root "$base_native" --enum "$enum" 2>&1)"
    rc1=$?

    out2="$("$PY" - "$base_native" "$enum" <<'PYEOF' 2>&1
import json
import os
import re
import subprocess
import sys

BASE = sys.argv[1]
ENUM = sys.argv[2]
REALTREE = (ENUM == 'git')

FENCE_RE = re.compile(r'^ {0,3}(`{3,}|~{3,})(.*)$')
MERMAID_ALLOWED = {
    'flowchart', 'graph', 'sequenceDiagram', 'classDiagram',
    'stateDiagram', 'stateDiagram-v2',
    'C4Context', 'C4Container', 'C4Component', 'C4Dynamic',
}


def to_rel(path):
    return os.path.relpath(path, BASE).replace(os.sep, '/')


def md_files():
    if REALTREE:
        proc = subprocess.run(['git', 'ls-files', '-z', '--', '*.md'],
                              cwd=BASE, capture_output=True)
        if proc.returncode != 0:
            return None
        parts = proc.stdout.split(b'\0')
        return sorted(p.decode('utf-8', 'replace') for p in parts if p)
    found = []
    for dirpath, dirnames, filenames in os.walk(BASE):
        dirnames[:] = [d for d in dirnames if d != '.git']
        for name in filenames:
            if name.endswith('.md'):
                found.append(to_rel(os.path.join(dirpath, name)))
    return sorted(found)


def read_lines(rel):
    with open(os.path.join(BASE, rel), encoding='utf-8',
              errors='replace') as handle:
        return handle.read().splitlines()


def check_fences(rel, lines):
    """One pass: unbalanced-fence detection + mermaid type checking.

    Returns (unbalanced, mermaid_bad, mermaid_count) where unbalanced is
    (open_line, fence_mark) or None, and mermaid_bad is a list of
    (open_line, first_token) violations.
    """
    in_fence = False
    open_len = 0
    open_char = ''
    open_line = 0
    is_mermaid = False
    mermaid_line = 0
    first_content = None
    unbalanced = None
    mermaid_bad = []
    mermaid_count = 0
    for i, line in enumerate(lines, 1):
        m = FENCE_RE.match(line)
        if m:
            mark, info = m.group(1), m.group(2)
            if not in_fence:
                # CommonMark: a backtick fence whose info string contains a
                # backtick is not a fence at all.
                if mark[0] == '`' and '`' in info:
                    continue
                in_fence = True
                open_len = len(mark)
                open_char = mark[0]
                open_line = i
                is_mermaid = info.strip().lower() == 'mermaid'
                mermaid_line = i
                first_content = None
                if is_mermaid:
                    mermaid_count += 1
            else:
                if mark[0] == open_char and len(mark) >= open_len \
                        and not info.strip():
                    if is_mermaid and first_content:
                        token = first_content.split()[0]
                        if token not in MERMAID_ALLOWED:
                            mermaid_bad.append((mermaid_line, token))
                    in_fence = False
                    is_mermaid = False
            continue
        if in_fence and is_mermaid and first_content is None and line.strip():
            first_content = line.strip()
    if in_fence:
        unbalanced = (open_line, open_char * open_len)
    return unbalanced, mermaid_bad, mermaid_count


def check_changelog():
    rel = 'CHANGELOG.md'
    path = os.path.join(BASE, rel)
    if not os.path.isfile(path):
        print('FAIL R5: %s not found at repo root -- scope assertion' % rel)
        return 1
    lines = read_lines(rel)
    sections = []     # (lineno, text) for '## ' headings
    subsections = []  # (lineno, text) for '### ' headings
    in_fence = False
    open_len = 0
    open_char = ''
    for i, line in enumerate(lines, 1):
        m = FENCE_RE.match(line)
        if m:
            mark, info = m.group(1), m.group(2)
            if not in_fence:
                if mark[0] == '`' and '`' in info:
                    continue
                in_fence = True
                open_len = len(mark)
                open_char = mark[0]
            elif mark[0] == open_char and len(mark) >= open_len \
                    and not info.strip():
                in_fence = False
            continue
        if in_fence:
            continue
        if line.startswith('## '):
            sections.append((i, line[3:].strip()))
        elif line.startswith('### '):
            subsections.append((i, line[4:].strip()))
    problems = 0
    if not sections:
        print('FAIL R5: %s has no ## sections -- scope assertion' % rel)
        return 1
    first_no, first_text = sections[0]
    if first_text != 'Unreleased':
        print('FAIL R5: %s:%d: first ## section is %r, expected bare '
              'Unreleased' % (rel, first_no, first_text))
        problems += 1
    vocabulary = {'Added', 'Changed', 'Fixed', 'Security', 'Removed',
                  'Deprecated'}
    for no, text in subsections:
        if text not in vocabulary:
            print('FAIL R5: %s:%d: subsection %r not in Keep a Changelog '
                  'vocabulary %s' % (rel, no, text, sorted(vocabulary)))
            problems += 1
    version_headers = 0
    for no, text in sections:
        if text == 'Unreleased' or text.startswith('Archived releases'):
            continue
        if text.startswith('['):
            version_headers += 1
            if not re.match(r'^\[v.+\] - \d{4}-\d{2}-\d{2}$', text):
                print('FAIL R5: %s:%d: version header %r does not match '
                      '[v<version>] - <YYYY-MM-DD>' % (rel, no, text))
                problems += 1
        else:
            print('FAIL R5: %s:%d: unexpected ## section %r (expected '
                  'Unreleased, [v...] - date, or Archived releases)'
                  % (rel, no, text))
            problems += 1
    # (e) tag cross-check: real-tree mode only (the scratch root is not a
    # git repository, so this cannot run there).
    tag_note = 'skipped (find enum)'
    if REALTREE:
        proc = subprocess.run(['git', 'tag', '-l', 'v*'], cwd=BASE,
                              capture_output=True, text=True)
        tags = sorted(t for t in proc.stdout.split() if t)
        if proc.returncode != 0 or not tags:
            print('FAIL R5: git tag -l v* returned no tags (rc=%d) -- '
                  'scope assertion (at least 1 tag expected)'
                  % proc.returncode)
            problems += 1
        else:
            section_tags = set()
            for _no, text in sections:
                m = re.match(r'^\[([^\]]+)\]', text)
                if m:
                    section_tags.add(m.group(1))
            missing = [t for t in tags if t not in section_tags]
            for tag in missing:
                print('FAIL R5: git tag %s has no ## [%s] section in %s'
                      % (tag, tag, rel))
            problems += len(missing)
            tag_note = '%d tag(s) checked' % len(tags)
    print('INFO R5: %d ## sections, %d ### subsections, %d version '
          'headers, tag cross-check: %s, problems: %d'
          % (len(sections), len(subsections), version_headers, tag_note,
             problems))
    return 1 if problems else 0


def check_contracts():
    problems = 0
    contracts_dir = os.path.join(BASE, 'contracts')
    json_files = []
    if os.path.isdir(contracts_dir):
        for dirpath, _dirnames, filenames in os.walk(contracts_dir):
            for name in filenames:
                if name.endswith('.json'):
                    json_files.append(to_rel(os.path.join(dirpath, name)))
    if not json_files:
        print('FAIL R6: no *.json files under contracts/ -- scope assertion')
        return 1
    parsed = {}
    for jf in json_files:
        try:
            with open(os.path.join(BASE, jf), encoding='utf-8') as handle:
                parsed[jf] = json.load(handle)
        except Exception as exc:
            print('FAIL R6: %s: unparsable JSON: %s' % (jf, exc))
            problems += 1
    # openapi
    oa_rel = 'contracts/openapi/openapi.json'
    n_paths = 0
    if oa_rel in parsed:
        oa = parsed[oa_rel]
        version = str(oa.get('openapi', ''))
        if not version.startswith('3.'):
            print('FAIL R6: %s: openapi key %r does not start with 3.'
                  % (oa_rel, version))
            problems += 1
        paths = oa.get('paths', {})
        if not paths:
            print('FAIL R6: %s: no paths -- scope assertion' % oa_rel)
            problems += 1
        else:
            n_paths = len(paths)
            bad = [p for p in paths if not p.startswith('/api/v1')]
            if bad:
                print('FAIL R6: %s: paths not under /api/v1: %s'
                      % (oa_rel, bad[:5]))
                problems += len(bad)
    else:
        print('FAIL R6: %s missing -- scope assertion' % oa_rel)
        problems += 1
    # schema/example pairs (mixed dot/hyphen spelling is deliberate catalog
    # literal -- filenames are compared verbatim, never normalized)
    js_rel = 'contracts/events/json-schema'
    js_dir = os.path.join(BASE, js_rel)
    schemas = []
    if os.path.isdir(js_dir):
        schemas = sorted(name for name in os.listdir(js_dir)
                         if name.endswith('.json')
                         and not name.endswith('.example.json'))
    if not schemas:
        print('FAIL R6: %s: no schemas -- scope assertion' % js_rel)
        problems += 1
    for name in schemas:
        stem = name[:-len('.json')]
        if not os.path.isfile(os.path.join(js_dir, stem + '.example.json')):
            print('FAIL R6: %s/%s: no matching %s.example.json'
                  % (js_rel, name, stem))
            problems += 1
    # asyncapi
    aa_rel = 'contracts/asyncapi/asyncapi.json'
    if aa_rel not in parsed:
        print('FAIL R6: %s missing -- scope assertion' % aa_rel)
        problems += 1
    # envelope shape, schema-driven (contracts/AGENTS.md prose is NOT an
    # input; causationId is optional in the schema and stays out of the
    # required list)
    env_rel = 'contracts/events/json-schema/envelope-v1.json'
    if env_rel in parsed:
        env = parsed[env_rel]
        expected_required = {
            'eventId', 'eventType', 'schemaVersion', 'occurredAt',
            'tenantId', 'aggregateType', 'aggregateId', 'correlationId',
            'payload',
        }
        expected_props = expected_required | {'causationId'}
        required = set(env.get('required') or [])
        props = set((env.get('properties') or {}).keys())
        if required != expected_required:
            print('FAIL R6: %s: required mismatch: missing %s, unexpected %s'
                  % (env_rel, sorted(expected_required - required),
                     sorted(required - expected_required)))
            problems += 1
        if props != expected_props:
            print('FAIL R6: %s: properties mismatch: missing %s, '
                  'unexpected %s' % (env_rel, sorted(expected_props - props),
                                     sorted(props - expected_props)))
            problems += 1
        if env.get('additionalProperties') is not False:
            print('FAIL R6: %s: additionalProperties must be false, got %r'
                  % (env_rel, env.get('additionalProperties')))
            problems += 1
    else:
        print('FAIL R6: %s missing -- scope assertion' % env_rel)
        problems += 1
    print('INFO R6: %d json files, %d openapi paths, %d schemas (+examples), '
          'problems: %d' % (len(json_files), n_paths, len(schemas), problems))
    return 1 if problems else 0


def check_catalog():
    problems = 0
    readme_rel = 'contracts/events/README.md'
    if not os.path.isfile(os.path.join(BASE, readme_rel)):
        print('FAIL R7: %s missing -- scope assertion' % readme_rel)
        return 1
    lines = read_lines(readme_rel)
    header_no = None
    for i, line in enumerate(lines, 1):
        if line.strip().startswith('| Event | Schema | Example |'):
            header_no = i
            break
    if header_no is None:
        print('FAIL R7: %s: no table header "| Event | Schema | Example |" '
              '-- scope assertion' % readme_rel)
        return 1
    rows = []
    for i in range(header_no, len(lines)):
        line = lines[i].strip()
        if not line.startswith('|'):
            break
        if re.match(r'^\|[\s:|-]+\|$', line):
            continue  # separator row
        cells = [c.strip() for c in line.strip('|').split('|')]
        if len(cells) < 3:
            print('FAIL R7: %s:%d: table row has %d cells, expected at '
                  'least 3' % (readme_rel, i + 1, len(cells)))
            problems += 1
            continue
        event_cell, schema_cell, example_cell = cells[0], cells[1], cells[2]
        m = re.match(r'^`([^`]+)`$', event_cell)
        if not m:
            print('FAIL R7: %s:%d: event cell %r is not a backtick literal'
                  % (readme_rel, i + 1, event_cell))
            problems += 1
            continue
        literal = m.group(1)
        for cell, kind, suffix in (
                (schema_cell, 'schema', '.payload.json'),
                (example_cell, 'example', '.payload.example.json')):
            lm = re.search(r'\]\(([^)]+)\)', cell)
            if not lm:
                print('FAIL R7: %s:%d: %s cell %r has no link'
                      % (readme_rel, i + 1, kind, cell))
                problems += 1
                continue
            target = lm.group(1)
            resolved = os.path.normpath(
                os.path.join('contracts/events', target)).replace(os.sep, '/')
            if not os.path.isfile(os.path.join(BASE, resolved)):
                print('FAIL R7: %s:%d: %s link target missing: %s'
                      % (readme_rel, i + 1, kind, resolved))
                problems += 1
            expected_name = literal + suffix
            base_name = os.path.basename(resolved)
            if base_name != expected_name:
                print('FAIL R7: %s:%d: %s file %r does not match naming '
                      'convention %r for literal %r'
                      % (readme_rel, i + 1, kind, base_name, expected_name,
                         literal))
                problems += 1
        rows.append(literal)
    if not rows:
        print('FAIL R7: %s: table has 0 rows -- scope assertion' % readme_rel)
        return 1
    if len(set(rows)) != len(rows):
        print('FAIL R7: %s: duplicate event literals in the table'
              % readme_rel)
        problems += 1
    # asyncapi channels: linkage goes through publish message 'title' (the
    # naive agentflow.-prefix rule does not hold for 3 of 8 events)
    aa_rel = 'contracts/asyncapi/asyncapi.json'
    if not os.path.isfile(os.path.join(BASE, aa_rel)):
        print('FAIL R7: %s missing -- scope assertion' % aa_rel)
        return 1
    with open(os.path.join(BASE, aa_rel), encoding='utf-8') as handle:
        aa = json.load(handle)
    channels = aa.get('channels', {})
    if not channels:
        print('FAIL R7: %s: no channels -- scope assertion' % aa_rel)
        return 1
    titles = set()
    for cname, channel in channels.items():
        # AsyncAPI 3.0 shape used by this contract: each channel carries a
        # 'messages' map whose entries hold the eventType literal in
        # 'title' (verified against all 8 channels; there is no
        # channel-level 'publish.message').
        messages = channel.get('messages') or {}
        if not messages:
            print('FAIL R7: %s: channel %s has no messages' % (aa_rel, cname))
            problems += 1
            continue
        for mname, message in messages.items():
            title = (message or {}).get('title')
            if not title:
                print('FAIL R7: %s: channel %s message %s has no title'
                      % (aa_rel, cname, mname))
                problems += 1
            else:
                titles.add(title)
    if len(rows) != len(channels):
        print('FAIL R7: count mismatch: %d table rows vs %d asyncapi '
              'channels' % (len(rows), len(channels)))
        problems += 1
    missing_titles = sorted(set(rows) - titles)
    extra_titles = sorted(titles - set(rows))
    if missing_titles:
        print('FAIL R7: table literals without an asyncapi channel message '
              'title: %s' % missing_titles)
        problems += 1
    if extra_titles:
        print('FAIL R7: asyncapi message titles not in the event table: %s'
              % extra_titles)
        problems += 1
    js_dir = os.path.join(BASE, 'contracts/events/json-schema')
    payload_schemas = []
    if os.path.isdir(js_dir):
        payload_schemas = sorted(name for name in os.listdir(js_dir)
                                 if name.endswith('.payload.json'))
    if len(rows) != len(payload_schemas):
        print('FAIL R7: count mismatch: %d table rows vs %d *.payload.json '
              'schema files' % (len(rows), len(payload_schemas)))
        problems += 1
    print('INFO R7: %d table rows / %d channels / %d payload schemas, '
          'problems: %d'
          % (len(rows), len(channels), len(payload_schemas), problems))
    return 1 if problems else 0


def check_adr():
    problems = 0
    readme_rel = 'docs/adr/README.md'
    adr_dir = os.path.join(BASE, 'docs/adr')
    if not os.path.isfile(os.path.join(BASE, readme_rel)):
        print('FAIL R8: %s (register) missing -- scope assertion'
              % readme_rel)
        return 1
    if not os.path.isdir(adr_dir):
        print('FAIL R8: docs/adr/ missing -- scope assertion')
        return 1
    others = sorted(name for name in os.listdir(adr_dir)
                    if name.endswith('.md') and name != 'README.md')
    if not others:
        print('FAIL R8: no ADR files in docs/adr/ besides README.md -- '
              'scope assertion')
        return 1
    with open(os.path.join(BASE, readme_rel), encoding='utf-8') as handle:
        register = handle.read()
    for name in others:
        if name not in register:
            print('FAIL R8: %s is not referenced by its basename in %s '
                  '(register)' % (name, readme_rel))
            problems += 1
    print('INFO R8: %d ADR files, %d missing from register'
          % (len(others), problems))
    return 1 if problems else 0


def check_runbooks():
    problems = 0
    yamls = [
        'infra/observability/grafana/provisioning/alerting/'
        'agentflow-alerts.yaml',
        'infra/observability/grafana/provisioning/alerting/'
        'kafka-alerts.yaml',
    ]
    url_re = re.compile(r'runbook_url:\s*["\']?([^"\'\s#]+)')
    blob_re = re.compile(r'^.*/blob/[^/]+/')
    total_urls = 0
    for yrel in yamls:
        ypath = os.path.join(BASE, yrel)
        if not os.path.isfile(ypath):
            print('FAIL R9: %s missing -- scope anchor' % yrel)
            problems += 1
            continue
        urls = 0
        with open(ypath, encoding='utf-8', errors='replace') as handle:
            for i, line in enumerate(handle, 1):
                m = url_re.search(line)
                if not m:
                    continue
                urls += 1
                total_urls += 1
                url = m.group(1)
                bm = blob_re.match(url)
                if not bm:
                    print('FAIL R9: %s:%d: runbook_url %r is not a GitHub '
                          'blob URL -- cannot derive a repo-relative path'
                          % (yrel, i, url))
                    problems += 1
                    continue
                relpath = url[bm.end():]
                if not os.path.exists(os.path.join(BASE, relpath)):
                    print('FAIL R9: %s:%d: runbook target missing: %s'
                          % (yrel, i, relpath))
                    problems += 1
        if urls == 0:
            print('FAIL R9: %s: no runbook_url: lines -- scope assertion '
                  '(at least 1 per file)' % yrel)
            problems += 1
    print('INFO R9: %d alert files, %d runbook urls, problems: %d'
          % (len(yamls), total_urls, problems))
    return 1 if problems else 0


def main():
    if len(sys.argv) != 3 or ENUM not in ('git', 'find'):
        print('usage: python3 - <base-dir-native> <git|find>',
              file=sys.stderr)
        return 2
    if not os.path.isdir(BASE):
        print('checker: base directory not found: %s' % BASE, file=sys.stderr)
        return 2
    files = md_files()
    unbalanced_total = 0
    mermaid_total = 0
    mermaid_files = set()
    mermaid_bad_total = 0
    if files is None:
        print('FAIL R2: git ls-files failed under base (not a git '
              'repository?) -- scope assertion')
        print('FAIL R3: git ls-files failed under base (not a git '
              'repository?) -- scope assertion')
        files = []
    elif not files:
        print('FAIL R2: empty scope: 0 markdown files enumerated (enum=%s) '
              '-- scope assertion' % ENUM)
        print('FAIL R3: empty scope: 0 markdown files enumerated (enum=%s) '
              '-- scope assertion' % ENUM)
    for rel in (files or []):
        try:
            lines = read_lines(rel)
        except OSError as exc:
            print('FAIL R2: %s: unreadable: %s' % (rel, exc))
            unbalanced_total += 1
            continue
        unbalanced, mermaid_bad, mermaid_count = check_fences(rel, lines)
        if unbalanced:
            open_line, mark = unbalanced
            print('FAIL R2: %s:%d: unbalanced fence opened here (%s), never '
                  'closed' % (rel, open_line, mark))
            unbalanced_total += 1
        if mermaid_count:
            mermaid_files.add(rel)
        mermaid_total += mermaid_count
        for open_line, token in mermaid_bad:
            print('FAIL R3: %s:%d: mermaid block starts with disallowed '
                  'type %r' % (rel, open_line, token))
            mermaid_bad_total += 1
    print('INFO R2: %d md files, %d unbalanced fences'
          % (len(files or []), unbalanced_total))
    print('INFO R3: %d mermaid blocks / %d files, %d disallowed types'
          % (mermaid_total, len(mermaid_files), mermaid_bad_total))
    r5 = check_changelog()
    r6 = check_contracts()
    r7 = check_catalog()
    r8 = check_adr()
    r9 = check_runbooks()
    failed = (unbalanced_total or mermaid_bad_total or r5 or r6 or r7 or r8
              or r9)
    return 1 if failed else 0


sys.exit(main())
PYEOF
)"
    rc2=$?

    [[ -n "$out" ]] && printf '%s\n' "$out"
    [[ -n "$out2" ]] && printf '%s\n' "$out2"

    local combined="${out}${out:+$'\n'}${out2}"
    local total=0 rule n summary=""
    for rule in "${RULE_IDS[@]}"; do
        n="$(printf '%s\n' "$combined" | grep -c "^FAIL ${rule}:" || true)"
        summary="${summary}${rule}=${n} "
        total=$((total + n))
    done
    printf 'SUMMARY: %sroot=%s enum=%s\n' "$summary" "$base" "$enum"
    if (( total == 0 && rc1 == 0 && rc2 == 0 )); then
        printf '==> DOCS GATE: PASS\n'
        return 0
    fi
    if (( total == 0 )); then
        printf 'FAIL: checker process(es) exited non-zero without FAIL lines (check-links rc=%d, checker rc=%d)\n' "$rc1" "$rc2"
    fi
    printf '==> DOCS GATE: FAIL (%d violation line(s); checker rc: check-links=%d R2-R9=%d)\n' "$total" "$rc1" "$rc2"
    return 1
}

# ---------------------------------------------------------------------------
# Self-test fixtures: a minimal VALID tree mirroring the real shapes, so
# each plant adds exactly one violation and the gate must name that rule.
# Fixtures live under the mktemp scratch root only -- never inside the real
# tree.
# ---------------------------------------------------------------------------
plant_valid_base() {
    local dir="$1"
    mkdir -p \
        "$dir/docs/adr" \
        "$dir/docs/runbooks" \
        "$dir/contracts/openapi" \
        "$dir/contracts/asyncapi" \
        "$dir/contracts/events/json-schema" \
        "$dir/infra/observability/grafana/provisioning/alerting"

    cat > "$dir/README.md" <<'FIXTURE_EOF'
# Selftest fixture

Valid base tree for the S16-19 documentation gate self-test.

[Section One](#section-one)
[Guide](docs/guide.md)

## Section One

Fixture content.
FIXTURE_EOF

    cat > "$dir/docs/guide.md" <<'FIXTURE_EOF'
# Guide

## Usage

Fixture content.
FIXTURE_EOF

    cat > "$dir/CHANGELOG.md" <<'FIXTURE_EOF'
# Changelog

## Unreleased

### Added

- Selftest fixture item.

## [v0.0.1] - 2026-01-01

### Fixed

- Selftest fixture item.
FIXTURE_EOF

    cat > "$dir/contracts/openapi/openapi.json" <<'FIXTURE_EOF'
{"openapi": "3.1.0", "info": {"title": "selftest", "version": "0.0.1"}, "paths": {"/api/v1/selftest": {"get": {"responses": {"200": {"description": "ok"}}}}}}
FIXTURE_EOF

    cat > "$dir/contracts/asyncapi/asyncapi.json" <<'FIXTURE_EOF'
{"asyncapi": "3.0.0", "channels": {"agentflow.test.event.v1": {"address": "agentflow.test.event.v1", "messages": {"TestEvent": {"name": "TestEvent", "title": "test.event.v1"}}}}}
FIXTURE_EOF

    cat > "$dir/contracts/events/README.md" <<'FIXTURE_EOF'
# Events (selftest)

| Event | Schema | Example |
|---|---|---|
| `test.event.v1` | [`test.event.v1.payload.json`](json-schema/test.event.v1.payload.json) | [`test.event.v1.payload.example.json`](json-schema/test.event.v1.payload.example.json) |
FIXTURE_EOF

    cat > "$dir/contracts/events/json-schema/test.event.v1.payload.json" <<'FIXTURE_EOF'
{"$schema": "https://json-schema.org/draft/2020-12/schema", "$id": "https://example.com/selftest/test.event.v1.payload.json", "title": "test.event.v1 payload", "type": "object", "additionalProperties": false, "properties": {"selftest": {"type": "string"}}, "required": ["selftest"]}
FIXTURE_EOF

    cat > "$dir/contracts/events/json-schema/test.event.v1.payload.example.json" <<'FIXTURE_EOF'
{"eventType": "test.event.v1", "selftest": "ok"}
FIXTURE_EOF

    cat > "$dir/contracts/events/json-schema/envelope-v1.json" <<'FIXTURE_EOF'
{"$schema": "https://json-schema.org/draft/2020-12/schema", "$id": "https://example.com/selftest/envelope-v1.json", "title": "AgentFlow event envelope (selftest)", "type": "object", "additionalProperties": false, "properties": {"eventId": {"type": "string"}, "eventType": {"type": "string"}, "schemaVersion": {"type": "string"}, "occurredAt": {"type": "string"}, "tenantId": {"type": "string"}, "aggregateType": {"type": "string"}, "aggregateId": {"type": "string"}, "correlationId": {"type": "string"}, "causationId": {"type": ["string", "null"]}, "payload": {}}, "required": ["eventId", "eventType", "schemaVersion", "occurredAt", "tenantId", "aggregateType", "aggregateId", "correlationId", "payload"]}
FIXTURE_EOF

    cat > "$dir/contracts/events/json-schema/envelope-v1.example.json" <<'FIXTURE_EOF'
{"eventId": "00000000-0000-0000-0000-000000000001", "eventType": "test.event.v1", "schemaVersion": "1", "occurredAt": "2026-01-01T00:00:00Z", "tenantId": "selftest", "aggregateType": "run", "aggregateId": "00000000-0000-0000-0000-000000000002", "correlationId": "00000000-0000-0000-0000-000000000003", "payload": {"selftest": "ok"}}
FIXTURE_EOF

    cat > "$dir/docs/adr/README.md" <<'FIXTURE_EOF'
# ADR index (selftest)

| ADR | Title | Status |
|---|---|---|
| [ADR-001-selftest](ADR-001-selftest.md) | Selftest fixture | Accepted |
FIXTURE_EOF

    cat > "$dir/docs/adr/ADR-001-selftest.md" <<'FIXTURE_EOF'
# ADR-001: Selftest fixture

## Context

Selftest fixture for the documentation gate.

## Decision

Use the fixture tree shape.
FIXTURE_EOF

    cat > "$dir/docs/runbooks/selftest.md" <<'FIXTURE_EOF'
# Selftest runbook

Fixture content.
FIXTURE_EOF

    cat > "$dir/infra/observability/grafana/provisioning/alerting/agentflow-alerts.yaml" <<'FIXTURE_EOF'
groups:
  - name: selftest-agentflow
    rules:
      - alert: SelftestDown
        expr: up == 0
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: selftest
          runbook_url: "https://github.com/example/selftest/blob/main/docs/runbooks/selftest.md"
FIXTURE_EOF

    cat > "$dir/infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml" <<'FIXTURE_EOF'
groups:
  - name: selftest-kafka
    rules:
      - alert: SelftestKafka
        expr: up == 0
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: selftest
          runbook_url: "https://github.com/example/selftest/blob/main/docs/runbooks/selftest.md"
FIXTURE_EOF
}

# Global scratch root for --self-test. The EXIT trap must still see it
# after run_self_test returns -- a 'local' would be unbound at that point
# (set -u). Pattern mirrors scripts/check-access-matrix.sh.
SCRATCH_DIR=""
cleanup_scratch() {
    # Only the MAIN shell cleans up: subshells (command substitution,
    # pipeline) can inherit the EXIT trap and would delete the scratch
    # dir mid-run.
    [[ "${BASH_SUBSHELL:-0}" -eq 0 ]] || return 0
    if [[ -n "$SCRATCH_DIR" && -d "$SCRATCH_DIR" ]]; then rm -rf "$SCRATCH_DIR"; fi
}
trap cleanup_scratch EXIT

run_self_test() {
    SCRATCH_DIR="$(mktemp -d "${TMPDIR:-/tmp}/agentflow-docs-selftest.XXXXXXXX")" \
        || die "could not create scratch root"

    local logs="$SCRATCH_DIR/_logs"
    mkdir -p "$logs"
    local plants_failed=0

    # expect_fail <plant-name> <rule-id> <fixture-dir>
    expect_fail() {
        local name="$1" rule="$2" dir="$3"
        local log="$logs/${name}.log"
        if run_gate "$dir" find > "$log" 2>&1; then
            printf 'plant %-8s (%s): NOT DETECTED (gate exited 0)\n' \
                "$name" "$rule"
            plants_failed=$((plants_failed + 1))
        elif grep -q "^FAIL ${rule}:" "$log"; then
            printf 'plant %-8s (%s): DETECTED (exit 1, %s named)\n' \
                "$name" "$rule" "$rule"
        else
            printf 'plant %-8s (%s): gate exited 1 but %s not named\n' \
                "$name" "$rule" "$rule"
            plants_failed=$((plants_failed + 1))
        fi
    }

    # R1: broken relative link outside the exempt dir
    plant_valid_base "$SCRATCH_DIR/r1"
    printf '\n[broken](nowhere.md)\n' >> "$SCRATCH_DIR/r1/docs/guide.md"
    expect_fail r1 R1 "$SCRATCH_DIR/r1"

    # R1 exempt class: a link that would be a hit inside
    # docs/superpowers/plans/** must NOT fail the gate
    plant_valid_base "$SCRATCH_DIR/exempt"
    mkdir -p "$SCRATCH_DIR/exempt/docs/superpowers/plans"
    cat > "$SCRATCH_DIR/exempt/docs/superpowers/plans/2026-01-01-selftest.md" <<'FIXTURE_EOF'
# Living plan (selftest)

[detailed](../../devlog/nonexistent-devlog.md#s16-99--selftest)
FIXTURE_EOF
    if run_gate "$SCRATCH_DIR/exempt" find > "$logs/exempt.log" 2>&1; then
        printf 'plant %-8s (R1-exempt): PASS AS EXPECTED (plans exemption honoured)\n' \
            exempt
    else
        printf 'plant %-8s (R1-exempt): FALSE POSITIVE (exempt link failed)\n' \
            exempt
        plants_failed=$((plants_failed + 1))
    fi

    # R2: unbalanced fence (opened, never closed)
    plant_valid_base "$SCRATCH_DIR/r2"
    printf '\n```python\nx = 1\n' >> "$SCRATCH_DIR/r2/docs/guide.md"
    expect_fail r2 R2 "$SCRATCH_DIR/r2"

    # R3: mermaid block whose first token is not a diagram type
    plant_valid_base "$SCRATCH_DIR/r3"
    cat >> "$SCRATCH_DIR/r3/docs/guide.md" <<'FIXTURE_EOF'

```mermaid
htmlLabels
flowchart TD
```
FIXTURE_EOF
    expect_fail r3 R3 "$SCRATCH_DIR/r3"

    # R5: bogus subsection inside a release section
    plant_valid_base "$SCRATCH_DIR/r5"
    printf '\n### Bogus\n\n- Bogus item.\n' >> "$SCRATCH_DIR/r5/CHANGELOG.md"
    expect_fail r5 R5 "$SCRATCH_DIR/r5"

    # R6: orphan schema without its example file
    plant_valid_base "$SCRATCH_DIR/r6"
    printf '{"title": "orphan"}\n' \
        > "$SCRATCH_DIR/r6/contracts/events/json-schema/orphan.json"
    expect_fail r6 R6 "$SCRATCH_DIR/r6"

    # R7: table row whose schema/example files are missing (note: this also
    # breaks R1 for the same row -- the assertion is that R7 is named)
    plant_valid_base "$SCRATCH_DIR/r7"
    printf '| `test.orphan-event.v1` | [`test.orphan-event.v1.payload.json`](json-schema/test.orphan-event.v1.payload.json) | [`test.orphan-event.v1.payload.example.json`](json-schema/test.orphan-event.v1.payload.example.json) |\n' \
        >> "$SCRATCH_DIR/r7/contracts/events/README.md"
    expect_fail r7 R7 "$SCRATCH_DIR/r7"

    # R8: ADR file absent from the register
    plant_valid_base "$SCRATCH_DIR/r8"
    cat > "$SCRATCH_DIR/r8/docs/adr/ADR-002-orphan.md" <<'FIXTURE_EOF'
# ADR-002: Orphan

## Context

Not referenced by the register.

## Decision

Nothing.
FIXTURE_EOF
    expect_fail r8 R8 "$SCRATCH_DIR/r8"

    # R9: runbook_url pointing at a nonexistent path
    plant_valid_base "$SCRATCH_DIR/r9"
    printf 'groups:\n  - name: selftest-kafka\n    rules:\n      - alert: SelftestKafka\n        expr: up == 0\n        for: 5m\n        labels:\n          severity: warning\n        annotations:\n          summary: selftest\n          runbook_url: "https://github.com/example/selftest/blob/main/docs/runbooks/missing.md"\n' \
        > "$SCRATCH_DIR/r9/infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml"
    expect_fail r9 R9 "$SCRATCH_DIR/r9"

    # scope: an empty tree must fail every rule's scope assertion (the
    # S16-34 lesson: a silently zeroed scope must never pass)
    mkdir -p "$SCRATCH_DIR/scope"
    if run_gate "$SCRATCH_DIR/scope" find > "$logs/scope.log" 2>&1; then
        printf 'plant %-8s (scope): NOT DETECTED (empty tree exited 0)\n' scope
        plants_failed=$((plants_failed + 1))
    elif grep -q "^FAIL R1:" "$logs/scope.log"; then
        printf 'plant %-8s (scope): DETECTED (empty tree, R1 scope named)\n' scope
    else
        printf 'plant %-8s (scope): gate exited 1 but R1 not named\n' scope
        plants_failed=$((plants_failed + 1))
    fi

    # re-assert the real tree is GREEN (git enumeration)
    printf '\nre-asserting real tree (enum=git)...\n'
    if run_gate "$ROOT" git; then
        printf 'real tree: GREEN\n'
    else
        printf 'real tree: RED -- violations above\n'
        plants_failed=$((plants_failed + 1))
    fi

    if (( plants_failed > 0 )); then
        printf '==> DOCS GATE SELF-TEST: FAIL (%d plant(s) not as expected)\n' \
            "$plants_failed"
        return 1
    fi
    printf '==> DOCS GATE SELF-TEST: PASS (all plants detected, real tree green)\n'
    return 0
}

# ---------------------------------------------------------------------------
# Entry point
# ---------------------------------------------------------------------------
main() {
    local mode="real" root_arg=""
    while (( $# > 0 )); do
        case "$1" in
            --self-test) mode="self-test"; shift ;;
            --help|-h)   usage; return 0 ;;
            -*)          die "unknown option: $1 (see --help)" ;;
            *)           root_arg="$1"; shift ;;
        esac
    done

    local root="${SCRIPT_DIR}/.."
    if [[ -n "$root_arg" ]]; then
        [[ -d "$root_arg" ]] || die "root not found: $root_arg"
        root="$root_arg"
    fi
    ROOT="$(cd "$root" && pwd)"

    if [[ "$mode" == "self-test" ]]; then
        run_self_test
    else
        run_gate "$ROOT" git
    fi
}

main "$@"
