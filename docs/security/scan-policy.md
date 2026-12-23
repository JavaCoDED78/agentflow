# Security scan policy (S14-11)

> Owner: the whole repository (security gate, CI). Governing invariant:
> invariant 8 (secrets never land in Git) plus the Sprint 14 acceptance gate —
> "critical findings break CI or have an explicit approved exception".

The platform ships a blocking security gate that runs on every pull request
and on pushes to `main`: a **secret scan** (gitleaks, full history), a
**dependency vulnerability scan** (Trivy, `fs` mode over the dependency
lockfiles) and an **OCI image scan** (Trivy, `image` mode over the
application image). Blocking severities are **CRITICAL and HIGH**; anything
at or above the blocking set fails the build unless it is covered by an
unexpired, justified waiver in `security/waivers.json`.

## Why this exists

The plan (§14.2 PR pipeline, supply-chain line) calls for CI scanning so that a
critical finding cannot merge silently. Without it, a transitive dependency
with a published CVE is only visible after a deployment. The gate is
deliberately **fail-closed**: a missing registry, a malformed registry, an
expired waiver or an unwaived blocking finding all fail the pipeline, never a
silently-green check.

## What runs, and where

| Job | Tool | Scans | Blocking severity | Gate |
|---|---|---|---|---|
| `secret-scan` | gitleaks 8.30.1 | full git history (every commit) | n/a — secret findings are never waived | hard fail on any finding |
| `dependency-scan` | Trivy 0.76.2 (`fs`) | the dependency lockfiles (`gradle.lockfile`) | CRITICAL, HIGH | the waiver gate (`scripts/security/check-waivers.py`) |
| `container-scan` | Trivy 0.76.2 (`image`) | the OCI image | CRITICAL, HIGH | the waiver gate |

The container job is live (`S15-01`): the image is a multi-stage build
(`infra/docker/Dockerfile`, context = repo root — `docker build -t agentflow:ci -f
infra/docker/Dockerfile .`) whose runtime stage carries only the executable jar,
pinned base images and no secrets, and runs as a dedicated non-root user
(`agentflow`, uid 10001, S15-02) designed for a read-only root filesystem (stdout logs plus a
dedicated app-owned `/app/tmp`, mounted via tmpfs / emptyDir). The job builds the image and scans it
with the same waiver gate. It always runs now — the earlier dormant-until-Dockerfile
guard (`if: hashFiles(...)` on the job) was removed because GitHub's expression
parser does not accept `hashFiles` in a job-level `if`; the Dockerfile is
committed and the job has no legitimate reason to skip.

Tool versions are pinned in the workflow (`TRIVY_VERSION` / `GITLEAKS_VERSION`
env at the top of `.github/workflows/security.yml`) and never float to
`latest`. Bump them deliberately, with a re-run of the local gate.

## The waiver registry

`security/waivers.json` is the single registry of accepted exceptions. It is
**empty by default**. Each entry:

```json
{
  "id": "CVE-2026-0000",
  "reason": "Why this finding may not be fixed yet — at least one sentence.",
  "approver": "<github-username>",
  "expires_at": "2027-01-01",
  "note": "Optional extra context."
}
```

Rules, enforced by the gate:

- **Required:** `id`, `reason`, `approver`, `expires_at`. A waiver missing any
  of them, with a duplicate `id`, a malformed `expires_at` or a structurally
  broken file is a hard failure (exit 2) — never a silent pass.
- `expires_at` must be an ISO date (`YYYY-MM-DD`) and must be **in the future**.
  An expired waiver fails the gate (exit 1): a waiver that quietly became
  permanent is worse than none.
- `id` must name the finding it covers (a CVE id from the report, e.g.
  `CVE-2025-66516`). Waivers match on the id only — a waiver for a CVE hides
  every finding with that id, so keep waivers few and exact.
- **Waivers cover vulnerability findings only.** Secret findings are never
  waived; the secret job fails regardless of any waiver.
- **Waivers require human approval.** A waiver is a deliberate, documented
  exception by a named approver — it is never added by an agent, by a bot, or
  silently. If a finding must be accepted for now, the human owns the waiver.
- The gate also reports waivers that cover **no current blocking finding**
  (stale waivers) as a note — remove them or they hide real findings later.

## Severity policy

- **CRITICAL and HIGH findings** block CI. They must be fixed (dependency bump,
  upgraded toolchain) or covered by an unexpired waiver.
- **MEDIUM and below** do not gate the build (they are still reported by the
  scan). The blocking set is a single constant — `--fail-severity` in
  `scripts/security/check-waivers.py` — and the workflow passes the default;
  tightening it is a one-line change with a re-run.
- **Secret findings** always fail — the secret job has no waiver mechanism, by
  design (invariant 8).

## Local verification

From the repository root, with `trivy` and `gitleaks` in PATH (or via
`TRIVY_BIN` / `GITLEAKS_BIN`):

```bash
bash scripts/security/run-local-scans.sh
```

That runs, in order:

1. **gitleaks** over the full git history (`--redact`, `--config .gitleaks.toml`) —
   fails on any leak;
2. **Trivy fs** over the lockfiles (`--exit-code 0` so the report always
   reaches the gate) — produces `trivy-vulns.json` (git-ignored);
3. **the waiver gate** (`scripts/security/check-waivers.py --report trivy-vulns.json`)
   — exit 0 only when every blocking finding is covered by an unexpired waiver.

The gate can also run directly:

```bash
trivy fs --scanners vuln --no-progress --exit-code 0 --format json --output trivy-vulns.json .
python3 scripts/security/check-waivers.py --report trivy-vulns.json
```

`check-waivers.py` is the only gate and is deterministic: it validates the
registry (fail-closed, exit 2), then evaluates the report (exit 1 on any
unwaived blocking finding), and prints exactly which findings and which
waivers were considered. It supports `--today YYYY-MM-DD` (testing aid),
`--fail-severity CRITICAL,HIGH` and `--waivers <path>`.

Exit codes: `0` pass · `1` blocking findings unwaived (or expired waivers) · `2`
unreadable input (report missing or malformed, registry broken).

The `.gitleaks.toml` exclusions are narrow and documented in the file: two
sanctioned test-fixture paths (clearly-fake dummies) and one historical commit
of `.env.example` (a local-dev-only minio placeholder, already removed from
the current file). A finding that could be a real secret is never silenced.

## Current state (as of 2026-12-01 — S14-11 follow-up, ADR-027)

The dependency and image gates pass with an **empty waiver registry** — no finding is
waived. The 24 CRITICAL/HIGH findings the first gate run reported (jackson 2.x/3.x, tomcat,
tika 2.9.2, bcprov/bcutil/bcjmail/bcpkix, lz4, snappy, swagger-core-jakarta) were fixed by the
bounded dependency pass (Boot 4.1.3, Tika 3.2.2, explicit transitive constraints, legacy
non-jakarta `swagger-annotations` excluded) rather than waived — see
`docs/adr/ADR-027-dependency-cve-fixes.md` and the dependency-management document. If a new finding
appears later, the same rule holds: fix it, or record a justified, unexpired, human-approved waiver.
An agent never adds a waiver. The container scan is live with the `S15-01` image (the job always runs;
the dormant-until-Dockerfile guard was removed as GitHub does not support
`hashFiles` in a job-level `if`). SBOM (CycloneDX) is not part of the CI scan gate; the
release build produces it (`scripts/build-release-image.sh`, S16-16 — the procedure is
documented in `docs/deployment/release.md`).
