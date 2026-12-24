# AgentFlow release procedure

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S16-16`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 16, `S16-16`) ·
> [`README.md`](README.md) (the deployment guide) · [`scripts/build-release-image.sh`](../../scripts/build-release-image.sh) (the build runner) ·
> [`release/v0.9.4-rc.1/manifest.json`](../../release/v0.9.4-rc.1/manifest.json) (the publication record)
> **Purpose:** the release procedure end to end — the versioning convention, the version-string
> mapping, the image build + SBOM + manifest record, the publication order and the immutability
> rules. The deployment side is [`README.md`](README.md); the operator procedure (image update,
> migration ordering, rollback limitations) is the
> [deployment/upgrade runbook](../runbooks/deployment.md).

---

## Versioning convention

- Versions are SemVer (`MAJOR.MINOR.PATCH`); git tags are `v`-prefixed (e.g. `v0.9.4-rc.1`) and
  **immutable** — a tag is never re-tagged or moved (see [Immutability rules](#immutability-rules)).
- A `-rc.N` suffix marks a **pre-release** of the version it names: `v0.9.4-rc.1` is a release
  candidate of 0.9.4 — the documentation gate (S16-19) landed 2026-12-24; S16-18 landed
  2026-12-23 (CONDITIONAL). An RC tag never claims a reviewed release the sprint has not done.
- First-tag precedent: `v0.9.4-rc.1` is the first tag in the repository's history (the repo
  carried no tags before 2026-12-23); it sets the format precedent every later tag follows.
- Promotion path: after S16-19 landed (2026-12-24), a final `v0.9.4` tag — or `v0.9.4-rc.2` if
  changes land in between. Always a NEW tag; never move an existing one.
  The pre-release documentation gate (S16-19) is [documented in the documentation checklist](../documentation-checklist.md).

## Version-string mapping

One version, one byte-exact string, four surfaces:

| Surface | Value for the first release | Convention |
|---|---|---|
| git tag | `v0.9.4-rc.1` | `v`-prefixed SemVer |
| OCI `org.opencontainers.image.version` label | `v0.9.4-rc.1` | byte-exact git tag |
| release notes file | `docs/release-notes/v0.9.4-rc.1.md` | byte-exact git tag |
| Helm `appVersion` ([`infra/helm/agentflow/Chart.yaml`](../../infra/helm/agentflow/Chart.yaml)) | `0.9.4-rc.1` | Helm convention: no `v` prefix |

The chart's own `version` line (0.9.0) tracks the CHART, not the app — an app release never
bumps it unless the user says so.

## Build procedure

Prerequisites:

- the Docker daemon up (`docker info` answers);
- a **clean checkout at the tag** — `git status --porcelain` empty. The release build runs in a
  worktree at the tag; a detached HEAD is fine, no branch name is assumed;
- no trivy installation required — the script resolves the pinned binary itself (below).

Run, from the repo root of that checkout:

```bash
bash scripts/build-release-image.sh v0.9.4-rc.1
```

What it produces:

1. the image `agentflow:v0.9.4-rc.1` carrying the OCI release identity labels — `revision`
   (commit SHA), `version` (the tag), `created` (the build timestamp) — injected through the
   Dockerfile's stage-scoped build args and **read back** with `docker inspect` inside the
   script. The readback is the acceptance evidence, not the build's exit code;
2. `release/v0.9.4-rc.1/manifest.json` — the publication record (the pinned schema: commit,
   image config digest, jar sha256, per-SBOM sha256 + size, build command, timestamps). The
   script OVERWRITES the committed template;
3. two CycloneDX SBOMs — `release/v0.9.4-rc.1/sbom-fs.cdx.json` (the filesystem) and
   `release/v0.9.4-rc.1/sbom-image.cdx.json` (the image). An SBOM over ~10 MB is recorded with
   its size + a follow-up warning, never a build failure.

The trivy binary is resolved in this order: `$TRIVY_BIN` (a version mismatch prints a WARNING,
never fails) → `trivy` on PATH (the same rule) → the pinned download
`trivy_0.76.2_windows-64bit.zip` from the GitHub release into `$LOCALAPPDATA/trivy` (trivy's own
home layout — the vuln-DB cache already lives there; the downloaded version must equal the pin —
the pin is the contract). The script writes no log file — the orchestrator captures its
stdout/stderr.

The script refuses a dirty tree, and performs **no git write, no push, no tag creation, no
registry push**. The recorded digest is the image **config** digest (`docker inspect .Id`): with
no registry push there is no registry manifest digest, and the manifest field is named
`image_config_digest` for exactly that reason.

## Record convention + publication order

The chicken-and-egg rule: evidence ABOUT the build of a commit (digest, hashes, SBOMs) cannot
live inside the tree the tag points at — the tag is immutable and names a commit. The sequence:

1. the PR carries everything that exists pre-build: the release notes, the CHANGELOG promotion,
   the build tooling, this procedure doc and the `release/<tag>/manifest.json` **template**
   (`"status": "pending-build"`, measured values null);
2. commit → push → PR → merge → **annotated tag at the merge commit**;
3. build the image FROM the tag's checkout (worktree at the tag; `git rev-parse` proves the
   commit) — the script overwrites the template with the real values (`"status": "built"`);
4. carry the manifest + SBOMs back to main as a **FOLLOW-UP commit** — `release/<tag>/` is the
   publication record; the tag stays immutable. The real values never ride inside the tagged
   tree.

## Immutability rules

- A tag is **never** re-tagged or moved.
- The image config digest is the image identity — with no registry push yet, that digest is the
  honest identity record (see [Honest limits](#honest-limits)).
- An ambiguous build result is **recorded**, never silently rebuilt.

## Optional GitHub Release (user-commanded)

Only on an explicit user command:

- assets: `release/<tag>/manifest.json` + both SBOM files;
- body: the committed release-notes doc — `docs/release-notes/v0.9.4-rc.1.md` (the release-notes
  workstream owns that file; it is referenced here as inline code on purpose — the body is
  quoted from the file at release time, never linked from this doc).

## Honest limits

- **No registry push yet** — the image identity is the local config digest; there is no registry
  manifest digest to record. GHCR publish is a registered follow-up, not this task's scope.
- **Single-arch local build host** — the image is built on one host for one architecture; no
  multi-arch manifest exists.
- **trivy vuln-DB cache dependency** — the SBOM output itself does not require a fresh DB, but
  if trivy tries to update the cached vuln DB and the network is down, the failure is honest and
  loud (the script never swallows it).
