#!/usr/bin/env python3
"""R1 broken-link check for the S16-19 documentation gate.

Stdlib only. Resolves every relative markdown link in the enumerated
markdown files against the gate root and validates heading-slug fragments.

Enumeration (--enum):
  git   -- ``git ls-files -z -- '*.md'`` under --root (real-tree mode;
          requires a git repository; NUL-delimited as the contract says).
  find  -- filesystem walk of --root (self-test mode; the scratch root is
          NOT a git repository).

Scope assertion: zero enumerated markdown files FAILS the rule -- a
silently zeroed pathspec must never pass (S16-34 lesson).

Exemption: docs/superpowers/plans/** is EXEMPT from link checking. Living
plan records quote template shapes and verbatim lines by design, so their
inline links are not authoritative doc links. S16-15 recorded the same
class (17 hits); WS-A recon 2026-12-24: 23 raw hits in plans, 22
code-span artifacts + 1 verbatim-quote class. Exempt files are counted,
never checked.

Inline code spans are stripped BEFORE link matching (run-based: a run of N
backticks opens a span closed by the next run of exactly N; an unterminated
run stays literal, per CommonMark). This covers the single- and
double-backtick spans the WS-A odd-backtick heuristic counted; the
heuristic is subsumed for balanced spans.

Fenced code blocks are fence-aware for the same reason: a fenced example
that shows a link or template shape (the checklist's CHANGELOG-entry and
ADR-register templates) is illustrative, not a live link, so links inside
fences are not matched. Fence tracking mirrors heading_slugs: the closing
fence needs the same marker character, a run at least as long as the
opening run, and nothing but whitespace after it.

Fragment validation reproduces GitHub heading slugs, verified against the
two shipped Sprint-16 [detailed] anchors in CHANGELOG.md byte-for-byte:
lowercase; strip punctuation but keep unicode word chars, hyphens and
spaces; every space becomes one hyphen (so an em-dash removal leaves a
double hyphen); links/code inside headings are unwrapped; duplicate
headings get -1, -2, ... suffixes.

Exit 0 -- no broken links. Exit 1 -- violations (each printed as
'FAIL R1: <file>:<line>: ...'). Exit 2 -- usage/environment error.
"""

import argparse
import os
import re
import subprocess
import sys
import urllib.parse

EXEMPT_PREFIX = 'docs/superpowers/plans/'

LINK_RE = re.compile(r'\[[^\]]*\]\(\s*([^)\s]+?)\s*\)')
HEADING_RE = re.compile(r'^#{1,6}\s+(.*?)\s*#*\s*$')
FENCE_LINE_RE = re.compile(r'^ {0,3}(`{3,}|~{3,})')


def enumerate_git(root):
    """Root-relative posix paths of tracked markdown, via git ls-files -z.

    Returns None when git is unavailable or root is not a repository --
    the caller turns that into a scope failure.
    """
    proc = subprocess.run(
        ['git', 'ls-files', '-z', '--', '*.md'],
        cwd=root, capture_output=True,
    )
    if proc.returncode != 0:
        return None
    parts = proc.stdout.split(b'\0')
    return sorted(p.decode('utf-8', 'replace') for p in parts if p)


def enumerate_find(root):
    """Filesystem walk (find-based) for self-test scratch trees."""
    found = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d != '.git']
        for name in filenames:
            if name.endswith('.md'):
                full = os.path.join(dirpath, name)
                found.append(os.path.relpath(full, root).replace(os.sep, '/'))
    return sorted(found)


def read_lines(path):
    with open(path, encoding='utf-8', errors='replace') as handle:
        return handle.read().splitlines()


def strip_code_spans(line):
    """Blank out inline code spans so their contents are not link-matched."""
    out = []
    i = 0
    n = len(line)
    while i < n:
        if line[i] != '`':
            out.append(line[i])
            i += 1
            continue
        j = i
        while j < n and line[j] == '`':
            j += 1
        run_len = j - i
        k = j
        closed = False
        while k < n:
            if line[k] != '`':
                k += 1
                continue
            m = k
            while m < n and line[m] == '`':
                m += 1
            if m - k == run_len:
                out.append(' ' * (m - i))
                i = m
                closed = True
                break
            k = m
        if not closed:
            out.append(line[i:])
            i = n
    return ''.join(out)


def unwrap_inline(text):
    """Heading text may contain links and code; GitHub slugs the rendered text."""
    text = re.sub(r'`+', '', text)
    text = re.sub(r'!?\[([^\]]*)\]\([^)]*\)', r'\1', text)
    return text


def github_slug(text):
    text = text.strip().lower()
    text = re.sub(r'[^\w\s-]', '', text, flags=re.UNICODE)
    text = text.replace(' ', '-')
    return text


_SLUG_CACHE = {}


def heading_slugs(root, rel):
    """GitHub-style slugs for every ATX heading of root/rel, fence-aware."""
    key = (root, rel)
    if key in _SLUG_CACHE:
        return _SLUG_CACHE[key]
    slugs = set()
    seen = {}
    in_fence = False
    fence_char = ''
    fence_len = 0
    for line in read_lines(os.path.join(root, rel)):
        m = FENCE_LINE_RE.match(line)
        if m:
            mark = m.group(1)
            if not in_fence:
                in_fence = True
                fence_char = mark[0]
                fence_len = len(mark)
            elif mark[0] == fence_char and len(mark) >= fence_len \
                    and not line[m.end():].strip():
                in_fence = False
            continue
        if in_fence:
            continue
        hm = HEADING_RE.match(line)
        if hm:
            slug = github_slug(unwrap_inline(hm.group(1)))
            count = seen.get(slug, 0)
            seen[slug] = count + 1
            slugs.add(slug if count == 0 else '%s-%d' % (slug, count))
    _SLUG_CACHE[key] = slugs
    return slugs


def is_external(target):
    if target.startswith('//'):
        return True  # protocol-relative: absolute by definition
    return bool(re.match(r'^[a-zA-Z][a-zA-Z0-9+.-]*:', target))


def check_file(root, rel):
    """Returns (matches, checked, violations) for one non-exempt file."""
    lines = read_lines(os.path.join(root, rel))
    violations = []
    matches = 0
    checked = 0
    own_dir = os.path.dirname(rel)  # posix-style directory of the file
    own_slugs = heading_slugs(root, rel)
    in_fence = False
    fence_char = ''
    fence_len = 0
    for lineno, raw in enumerate(lines, 1):
        fm = FENCE_LINE_RE.match(raw)
        if fm:
            mark = fm.group(1)
            if not in_fence:
                in_fence = True
                fence_char = mark[0]
                fence_len = len(mark)
            elif mark[0] == fence_char and len(mark) >= fence_len \
                    and not raw[fm.end():].strip():
                in_fence = False
            continue
        if in_fence:
            continue  # fenced examples are templates, not live links
        for m in LINK_RE.finditer(strip_code_spans(raw)):
            matches += 1
            target = m.group(1)
            if is_external(target):
                continue
            checked += 1
            frag = ''
            path_part = target
            if '#' in target:
                path_part, frag = target.split('#', 1)
            if not path_part:
                # in-page fragment
                if frag and frag not in own_slugs \
                        and urllib.parse.unquote(frag) not in own_slugs:
                    violations.append(
                        (lineno, target, 'no heading with that slug in this file'))
                continue
            if path_part.startswith('/'):
                resolved = os.path.normpath(path_part.lstrip('/'))
            else:
                resolved = os.path.normpath(
                    os.path.join(own_dir, urllib.parse.unquote(path_part))
                    if own_dir else urllib.parse.unquote(path_part))
            if not os.path.exists(os.path.join(root, resolved)):
                violations.append((lineno, target, 'target not found: ' + resolved))
                continue
            if frag and resolved.lower().endswith('.md'):
                target_slugs = heading_slugs(root, resolved)
                if frag not in target_slugs \
                        and urllib.parse.unquote(frag) not in target_slugs:
                    violations.append(
                        (lineno, target, 'no heading with that slug in ' + resolved))
    return matches, checked, violations


def main(argv=None):
    parser = argparse.ArgumentParser(
        description='R1 broken-link check (S16-19 documentation gate).')
    parser.add_argument('--root', required=True,
                        help='gate root directory (native path on Windows)')
    parser.add_argument('--enum', choices=('git', 'find'), required=True,
                        help="git = 'git ls-files' (real tree); "
                             'find = filesystem walk (self-test scratch)')
    args = parser.parse_args(argv)

    root = os.path.abspath(args.root)
    if not os.path.isdir(root):
        print('FAIL R1: root not found or not a directory: ' + args.root)
        return 1

    if args.enum == 'git':
        files = enumerate_git(root)
        if files is None:
            print('FAIL R1: git ls-files failed under root '
                  '(not a git repository?) -- scope assertion')
            return 1
    else:
        files = enumerate_find(root)

    if not files:
        print('FAIL R1: empty scope: 0 markdown files enumerated '
              '(enum=%s) -- scope assertion' % args.enum)
        return 1

    total_matches = 0
    total_checked = 0
    total_violations = 0
    exempt_files = 0
    for rel in files:
        if rel.startswith(EXEMPT_PREFIX):
            exempt_files += 1
            continue
        matches, checked, violations = check_file(root, rel)
        total_matches += matches
        total_checked += checked
        for lineno, target, reason in violations:
            print('FAIL R1: %s:%d: %s -- %s' % (rel, lineno, target, reason))
            total_violations += 1

    print('INFO R1: %d md files (enum=%s), %d link matches, %d relative '
          'checked, %d broken, %d exempt files under %s'
          % (len(files), args.enum, total_matches, total_checked,
             total_violations, exempt_files, EXEMPT_PREFIX))
    return 1 if total_violations else 0


if __name__ == '__main__':
    sys.exit(main())
