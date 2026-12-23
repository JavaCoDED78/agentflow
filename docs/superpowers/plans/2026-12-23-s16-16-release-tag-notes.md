# Plan — S16-16 release tag and release notes

**Status:** COMPLETE — all phases executed 2026-12-23 under explicit user commands: the task PR #373 merged; the P6 release cycle ran (annotated tag `v0.9.4-rc.1` on the merge commit, tag-point build recorded, GitHub Release published as prerelease); this follow-up record commit carries the filled manifest and both SBOMs. Gates D1-D4 as confirmed during execution (D1 `v0.9.4-rc.1`, D2 build + record without registry push, D3 trivy 0.76.2, D4 committed doc + CHANGELOG promotion). The tag is immutable; the promotion path is recorded in `docs/deployment/release.md`. See the execution log.
**Task:** S16-16 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2647-2650`)
**Prepared:** 2026-12-23 (read-only analysis session, skill `agentflow-sprint-execution` + `references/plan-task-analysis.md` + `references/subagent-workstream-orchestration.md`)
**Branch at execution:** `feat/s16-16-release-tag-notes` — created 2026-12-23 from `main@e20bebf` (verified via `git branch --show-current`; `feat/s16-16-` prefix per S16-13/S16-14/S16-15 precedent)

## Task (verbatim)

> ### S16-16 — подготовить release tag и release notes (P0)
> Действия: записать features, known limitations, breaking changes и security notes; создать immutable image tag; приложить SBOM к релизным артефактам.
> Результат: release candidate.
> Приёмка: image однозначно соответствует commit и build artifacts.

Sprint 16 context (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2727`): the release gate is another developer starting from a clean state, reproducing the scenario, verifying security/recovery and seeing an end-to-end trace. The S16-15 plan (`docs/superpowers/plans/2026-12-22-s16-15-readme-quickstart.md:15`) names S16-16 (release tag/notes), S16-18 (release readiness) and S16-19 (docs verification gate) as downstream consumers of the final README. Siblings S16-17 (roadmap v2, P1/P2), S16-18 (P0) and S16-19 (P0) are NOT landed; S16-16 does not depend on them — the release candidate tag is what S16-18 reviews and S16-19 gates. Plan target pipeline context: §14.2 steps 8-9 (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:640-641`) — CycloneDX SBOM as an artifact, and image publish with an immutable tag for main/tag — describe the target CI pipeline, neither is implemented today (see the fact base).

## Fact base (verified 2026-12-23, read-only; re-derive at landing)

### Tree and environment

| Fact | Value | Evidence |
|---|---|---|
| Git | `main` @ `e20bebf` (merge PR #372, S16-15), clean tree | `git status --short` empty; `git log --oneline -3` |
| Git tags | **ZERO — none local, none on origin** (`git tag -l` empty; `git ls-remote --tags origin` empty; `git describe` → "No names found") — this task creates the FIRST tag in repo history; the tag format sets the precedent | this session |
| Docker daemon | **DOWN** (`docker version` fails: npipe not found) — Docker Desktop must be started before the live image build (S16-15 P3a precedent) | `docker version` |
| gh CLI | logged in as JavaCoDED78; token scopes: gist, read:org, repo, workflow — sufficient for tag push and release creation, but both are EXTERNAL side effects gated on explicit user command | `gh auth status` |
| trivy / gitleaks / syft | **NOT in PATH**; `$LOCALAPPDATA/trivy` holds only the vulnerability-db directory, no binary — a local SBOM step needs a pinned download (the CI pattern at `.github/workflows/security.yml:780`) or CI-side generation; Windows native tools do not see MSYS `/tmp` paths — use the native scratch/cache dir | `which`, dir listing |
| Java / Gradle | Temurin 25.0.4.1 in PATH; Gradle wrapper 9.8.1 | prior session records (S16-15 fact base) |
| Release directories | `release/` and `docs/release-notes/` do NOT exist; no release-related script in `scripts/` (grep for release/version/tag names → no hits) | `ls`, `ls scripts/` |

### Versioning state (the D1 fact base — sources contradict each other)

| Fact | Value | Evidence |
|---|---|---|
| CHANGELOG conventions | Keep a Changelog 1.1.0 + Semantic Versioning declared in the header | `CHANGELOG.md:5-7` |
| CHANGELOG structure | `## Unreleased` at :18 (`### Added` :20, `### Security` :292, `### Fixed` :303, `### Changed` :320); `## Archived releases (≤ 0.9.3)` at :338 | grep of headings |
| Archive line | `docs/changelog/README.md:1-3` — "Archive (detailed changelog, ≤ 0.9.3)", releases up to and including 0.9.3 (tasks S01-S05) | read |
| Helm chart | `infra/helm/agentflow/Chart.yaml:27` `version: 0.9.0`; `:29` `appVersion: "0.1.0"` with the comment "bump with the app, never floats on latest" — the two chart fields contradict each other AND the ≤0.9.3 archive line | read |
| Gradle artifact | the jar is `agentflow-app.jar` — project name with NO version suffix, deliberate ("a rename fails the build loudly", Dockerfile comment); no `version =` set in any build file | `infra/docker/Dockerfile` COPY block; grep of build files |
| GitHub Releases | none exist | `gh release list` empty |

Conclusion: NO version number is defined anywhere for the upcoming release; D1 resolves it and the same change aligns Chart `appVersion` (and the CHANGELOG section header).

### Image and CI state (the D2 fact base)

| Fact | Value | Evidence |
|---|---|---|
| Dockerfile | multi-stage, digest-pinned bases, non-root, read-only-rootfs design; OCI LABEL block carries `title`, `description`, `source` ONLY — **no `revision`, no `version`, no `created`** labels today | `infra/docker/Dockerfile` LABEL block |
| CI image build | `.github/workflows/security.yml:810` — `docker build -t agentflow:ci -f infra/docker/Dockerfile .` (mutable `ci` tag, no commit association); the container-scan job then runs the trivy image scan + waiver gate | read |
| Tag-parameterized build precedent | `scripts/clean-room-k8s.sh:56-58` and `:701-705` — builds `agentflow:${APP_TAG}` (default `local`) then `kind load` | read |
| Workflows | exactly ONE workflow file exists: `security.yml` (push to main) — no release workflow, no image push, no SBOM generation anywhere in CI | `ls .github/workflows` |
| Plan target pipeline | §14.2 step 8 (`:640`) "Generate CycloneDX SBOM and save as artifact"; step 9 (`:641`) "For main/tag — publish image with immutable tag" — target state, NOT implemented | read |
| infra rule | `infra/AGENTS.md:56` — "image security scan and SBOM in CI; the artifact is built from the same commit that passed the tests" — the SBOM half of this rule is unimplemented | read |
| Build time budget | the S16-15 in-Docker Gradle build took **5222 s (~87 min)** cold — the services.gradle.org distribution-download segment dominated (recorded in the S16-15 execution log); a release build from a clean checkout faces the same cold path | S16-15 plan execution log |

### SBOM state (the D3 fact base)

| Fact | Value | Evidence |
|---|---|---|
| Recorded deferrals | "SBOM (CycloneDX) is not in this task's scope" — `docs/security/scan-policy.md:142`; "CycloneDX SBOM is not in this task's scope" — `docs/devlog/sprint-14-resilience.md:372`; "CycloneDX SBOM remains out of scope" — `docs/devlog/sprint-15-containers-helm-kubernetes-gitops.md:839` — three recorded deferrals; S16-16 is the task that lands it | read |
| Tooling | NO SBOM tool in the build or on the host (no syft, no CycloneDX Gradle plugin — grep of `gradle/libs.versions.toml` and build files → no hits) | grep |
| trivy pin | trivy 0.76.2 is pinned in CI (`security.yml:113`) and trivy emits CycloneDX (`--format cyclonedx`) for both `fs` and `image` targets — zero new dependencies if trivy is the tool | read |

### Release-notes content sources (verified to exist)

| Section | Source material | Evidence |
|---|---|---|
| Features | `CHANGELOG.md` `## Unreleased` (Added/Changed/Fixed/Security sections, S06-S16 entries); devlog sprint-16 sections | grep of headings |
| Known limitations | devlog "Honest limits" blocks (e.g. S16-11 at `docs/devlog/sprint-16-e2e-documentation-release-candidate.md:219` — no mermaid gate until S16-19; declared-surface events without producers, S16-27; DB-polling run journey, S16-26; no JDBC spans, S16-22); `docs/product-scope.md` v1 boundaries and explicit v2 exclusions; registered follow-ups; the S16-15 clean-room-k8s non-strict-clean-room note; dev-host tool absence (trivy/gitleaks not in PATH) | read |
| Breaking changes | NO prior tagged release exists (zero tags) — the honest statement is "no breaking changes against any tagged version; the ≤0.9.3 archive line predates tagging"; API/event contract surface finalized in S16-10 (`contracts/`) | fact base + `contracts/` |
| Security notes | `docs/security/scan-policy.md` (empty waiver registry; the 24 CRITICAL/HIGH findings fixed via ADR-027, not waived); CVE-2026-118028 tomcat-embed bounded constraint (devlog follow-up section at `:897`); CVE-2026-136270 temporary glibc remediation layer in the Dockerfile; tenant-isolation E2E posture (S16-05); dev-bypass audit zero unplanned bypasses (S16-09) | read |

### Record anchors (verified 2026-12-23; re-derive at landing)

- **Devlog** `docs/devlog/sprint-16-e2e-documentation-release-candidate.md`: no S16-16 section exists. Highest-id sibling section = `## S16-31` at :321; `## S16-15` sits at :301 directly above it (the S16-15 precedent) → the new `## S16-16` heading goes **directly above the S16-31 section** (after the S16-15 block ends). `## Contents` TOC at :5 — the new Contents line anchors to the adjacent `- [S16-15` entry line, NEVER to the first `^## ` match (that is the Contents heading itself — the recorded pitfall). `docs/devlog/README.md:7` range line already reads "S16-01 … S16-31" — covers S16-16, verify no change.
- **CHANGELOG.md**: `## Unreleased` :18. Terse one-line shape `- **S16-16 — Title** — [detailed](devlog#anchor)`; the anchor derived from the devlog heading with the slugger recipe (`references/changelog-ordering.md`), sanity-checked against two shipped sprint-16 anchors. If D4=1, the `## Unreleased` → version-section promotion is a structural edit in the same change (Keep a Changelog convention declared in the file header; the `## Archived releases (≤ 0.9.3)` heading at :338 is the precedent shape for closed version lines).
- **docs/README.md**: index lines for the new release-notes doc and the release procedure land HERE via the orchestrator (P4) — neither child touches the index (collision guard). Current structure: "Where things live" :25, "Document type → location" :126.
- **Stale-marker sweep**: `docs/security/scan-policy.md:142` is a LIVE doc saying SBOM is out of scope → updated in the same change when the SBOM lands. The devlog sprint-14/sprint-15 mentions are FROZEN history → never rewritten.

## P1 content inventory (re-derived at execution, 2026-12-23)

Fact base above is the analysis-session snapshot; this section is the
execution-time re-derivation ("Fact base re-derived at landing").

### Environment re-derivation
- Branch `feat/s16-16-release-tag-notes` created from `main@e20bebf`
  (verified `git branch --show-current`).
- **Docker daemon UP** (Server 29.10.2 via `docker version` + `docker info`) —
  the fact base's "DOWN" line is stale. `docker buildx` v0.39.0. Image
  `agentflow:local` exists (~10 h old, S16-15 clean-room) — but the tag
  worktree's `COPY . .` layer hash differs from every earlier build, so the
  gradle layer re-runs: the 1.5–2 h build budget stands.
- trivy: absent from PATH; `$LOCALAPPDATA/trivy/db` (vuln-DB cache) present,
  no binary. Windows asset verified via `gh release view v0.76.2 --repo
  aquasecurity/trivy`: `trivy_0.76.2_windows-64bit.zip` (lowercase
  `windows`); sigstore sidecar exists — CI does not verify signatures, the
  script will not either.
- `core.fileMode=false` on this host → a new script's exec bit may not be
  recorded by git; if the commit phase sees 100644, fix with `git
  update-index --chmod=+x` (P6 duty). Sibling scripts are 100755 (only 100644:
  `mint-scrape-token.sh`, `observability-clean-start-test.sh`).
- No gate pins the agentflow Chart `appVersion` (the `appVersion` pins in
  `check-cnpg-operator.sh` / `check-strimzi-operator.sh` are for their own
  charts) → the appVersion bump is gate-safe.
- `.dockerignore` (41 lines) does not exclude `release/` — fine: the tagged
  tree carries only the small manifest template; SBOMs land post-tag.
  `.gitignore` excludes neither `release/` nor `docs/release-notes/` (both
  committable); `*.log` is gitignored (build logs stay out of the repo).
- Existing `release-notes` mentions (`docs/architecture/kafka-kubernetes.md:474`,
  `docs/runbooks/kafka-upgrade.md:263`, sprint-15 devlog) are about upstream
  Strimzi release notes — no convention conflict; `docs/release-notes/` is a
  new directory.
- Devlog heading map re-derived (`grep -n '^## '`): `## S16-15` at :301,
  `## S16-31` at :321 (highest task ID in the file) → the new `## S16-16`
  section goes directly above the `## S16-31` heading (lines shift at
  landing; re-derive). File order is historical, NOT sorted — report as-is.
- The plan file itself is untracked; precedent is that every sprint plan file
  is committed → include it in the P6 commit set.

### Content sources for the release notes (WS-A)
- **Features:** `CHANGELOG.md` `## Unreleased` (heading :18; `### Added` :20,
  `### Security` :292, `### Fixed` :303, `### Changed` :320) — thematic digest
  by sprint theme; devlog link anchors copied byte-exact from the matching
  CHANGELOG `[detailed]` links (verified strings; never hand-derive).
- **Known limitations (product-level selection):** devlog Honest-limits
  blocks — :140 (S16-08: kindnet does not enforce NetworkPolicy; no in-cluster
  embedding provider → full in-cluster happy path is a registered follow-up;
  demo render has the producer OFF), :315 (S16-15: clean-room-k8s is
  non-strict — phase-3 retry uses --reuse-cluster; gitleaks/trivy absent on
  this host, CI covers; Ollama pull internet-dependent), :343 (S16-31: IT
  tier could not run on the host at the time), :362 (S16-30: three
  declared-surface events have no producer), :379 (S16-29: asyncapi
  static-only verification), :420 (S16-26: run journey is DB polling — no
  in-app @KafkaListener for workflow), :219 (S16-11: no mermaid gate until
  S16-19), :297 (S16-14: benchmark dataset drifts; fixture workerless;
  targets 3–5 test-scoped), :56 (S16-05: single-host gate; denial SHAPE not
  full ACL matrix); plus RC status: S16-17 (roadmap v2), S16-18 (readiness
  review), S16-19 (doc gate) are unlanded siblings.
- **Breaking changes:** zero prior tags (`git tag -l` empty, verified twice);
  the ≤0.9.3 archive line predates tagging (`docs/changelog/README.md`);
  frozen public surface = `contracts/` (OpenAPI S16-10, events json-schema,
  AsyncAPI S16-29/S16-30); invariant 13 (published contracts never change).
- **Security notes:** `docs/security/scan-policy.md` :132-142 (empty waiver
  registry; 24 CRITICAL/HIGH fixed via ADR-027; "SBOM (CycloneDX) is not in
  this task's scope" ← stale marker P4 refreshes);
  `docs/adr/ADR-027-dependency-cve-fixes.md`; CVE-2026-118028 (devlog
  :897-905, tomcat-embed 11.0.29 bounded constraint, fix-not-waiver);
  CVE-2026-136270 (Dockerfile :50-61 glibc remediation layer, temporary);
  tenant isolation E2E (devlog :38, S16-05); dev-bypass audit zero-unplanned
  (devlog :148, S16-09); image hardening (Dockerfile: non-root uid 10001,
  read-only rootfs, digest-pinned bases, no secrets in layers :5-7); CI
  security workflow (trivy fs + image + waiver gate + gitleaks).

### Tooling facts for the release script (WS-B)
- Dockerfile: LABEL block :46-48 (title/description/source) in the runtime
  stage (FROM :44); jar `/app/agentflow-app.jar` (:71-73); glibc CVE layer
  :50-61 (do not touch); CI build command (security.yml :810: `docker build
  -t agentflow:ci -f infra/docker/Dockerfile .` — must keep working with
  empty build-arg defaults); TRIVY_VERSION "0.76.2" (security.yml :113) +
  download pattern (:778-782); clean-room phase-7 precedent
  (clean-room-k8s.sh :701-710); Chart appVersion "0.1.0" (Chart.yaml :29;
  chart `version` 0.9.0 at :27 — do NOT touch).
- Script contract pins (parent-owned): `bash scripts/build-release-image.sh
  <TAG>` from a clean checkout at the target commit; refuses a dirty tree;
  records the commit SHA; injects OCI labels revision/version/created via
  `--build-arg` (stage-scoped Dockerfile ARGs, empty defaults); digest =
  image config digest (`.Id`) — honest label, no registry push (D2=1); label
  read-back verification inside the script; jar sha256 via `docker run
  --rm --entrypoint sha256sum`; trivy resolution TRIVY_BIN → PATH → pinned
  download (`trivy_0.76.2_windows-64bit.zip` → `$LOCALAPPDATA/trivy`, never
  an MSYS /tmp path); two CycloneDX SBOMs (`sbom-fs.cdx.json`,
  `sbom-image.cdx.json`); >10MB → record + follow-up, not a fail; manifest
  `release/<TAG>/manifest.json` (pinned schema); no git writes, no push, no
  tag creation.
- Manifest schema (pinned; WS-B template = nulls + `"status":
  "pending-build"`; the script overwrites with real values, `"status":
  "built"`): keys `status, tag, commit, image, image_config_digest,
  oci_labels{revision, version, created}, jar_sha256, sbom_files[{path,
  target, sha256, size_bytes}], trivy_version, build_command, created_utc,
  generated_by`.
- Version-string pins: git tag / OCI `version` label / notes filename =
  `v0.9.4-rc.1` byte-exact; Chart `appVersion` = `0.9.4-rc.1` (Helm
  convention, no `v`); the mapping is documented in
  `docs/deployment/release.md`.

## Decision gates — CONFIRMED (one clarify form, 2026-12-23; all recommended options taken)

### D1. Version number and tag format — CONFIRMED: option 1, `v0.9.4-rc.1`

Decision (2026-12-23): the version string `v0.9.4-rc.1` is the parent-owned cross-workstream constant; pin it verbatim into both child briefs. Promotion path: after S16-18/S16-19 land, a final `v0.9.4` tag (or `rc.2` if changes land).

No tag exists; the version sources contradict (archive ≤0.9.3 vs chart version 0.9.0 vs chart appVersion 0.1.0 vs no Gradle version). The version string is the ONE cross-workstream constant — the parent owns it and pins it verbatim into both child briefs.

1. **`v0.9.4-rc.1` (RECOMMENDED)** — continues the only documented release line (≤0.9.3); the RC suffix matches the task result "release candidate" honestly (S16-18 readiness and S16-19 docs gate have NOT landed — a plain `v0.9.4` tag would claim a finished release the sprint has not reviewed); promotion path: after S16-18/19, a final `v0.9.4` tag (or `rc.2` if changes land).
2. `v0.9.4` — plain continuation, no RC suffix.
3. `v0.10.0-rc.1` — minor bump acknowledging the scale of S06-S16 (durable execution, K8s, E2E).
4. `v1.0.0-rc.1` — claims GA proximity; the readiness review has not run.

Verdict tree: whichever string is chosen → WS-A uses it in the notes file name and title and in the CHANGELOG section header; WS-B uses it in the OCI `version` label and the Chart `appVersion` bump; P3 tags it; P6 pushes it (on command). Chart `version` (0.9.0) is the CHART's own line and is NOT bumped by the app release unless the user says so.

### D2. Scope of "immutable image tag" — CONFIRMED: option 1, build + record, NO registry push

Decision (2026-12-23): the image is built FROM the tagged commit with OCI revision/version/created labels; digest + jar sha256 + SBOM hashes land in the committed manifest under `release/v0.9.4-rc.1/`; GHCR publish is registered as a follow-up task (new CI workflow + registry credentials = new external surface, one-PR-one-problem). No CI workflow changes in this task.

The acceptance criterion is correspondence ("image unambiguously matches the commit and build artifacts"), not distribution. Plan §14.2 step 9 (registry publish) is target-pipeline state.

1. **Build + record, NO registry push (RECOMMENDED)** — `scripts/build-release-image.sh` builds the image FROM the tagged commit with OCI `revision`/`version`/`created` labels injected via build args; the digest, jar sha256 and SBOM hashes land in a committed manifest under `release/<tag>/`; a GHCR-publish follow-up task is registered (new CI workflow + registry credentials = a new external surface, one-PR-one-problem). The acceptance criterion is fully satisfied by labels + digest + manifest + build log.
2. Build + GHCR push in this task — adds a CI workflow (actionlint-verified) and registry auth (external side effect); wider scope.
3. Documentation-only (procedure without a build script) — weakest: no live image evidence, the acceptance criterion cannot be proven → the task could only report Partial.

### D3. SBOM tool — CONFIRMED: option 1, trivy 0.76.2

Decision (2026-12-23): trivy 0.76.2 (the CI pin) emits CycloneDX for both `fs` and `image`; the build script downloads the pinned release into a native cache dir (CI curl pattern, never an MSYS `/tmp` path) or honors `TRIVY_BIN`/PATH when present. No new dependencies.

1. **trivy 0.76.2 (RECOMMENDED)** — already pinned in CI; emits CycloneDX for both `fs` (dependency graph) and `image` (OS layers); zero new dependencies. Local binary: the script downloads the pinned release into a native cache dir (the CI curl pattern; never an MSYS `/tmp` path — the recorded native-tool quirk) or honors `TRIVY_BIN`/PATH when present.
2. syft — a purpose-built SBOM tool; a NEW binary dependency to pin and download.
3. Gradle CycloneDX plugin — build-time SBOM from the dependency graph only (no OS layer); a NEW plugin dependency (version-catalog + dependency-locking churn, AGENTS.md: versions change only through a PR); and it makes the tooling child a GRADLE-OWNING child (host Gradle serialization constraint) — strictly worse for this task.

Storage (plan-level, not a gate): the manifest (`release/<tag>/manifest.json` — commit SHA, image tag, image digest, jar sha256, SBOM sha256, build command, timestamp) + the SBOM JSON itself are COMMITTED under `release/<tag>/` (docs-as-code, diff-verifiable); GitHub Release assets mirror them when the release is commanded. If the SBOM JSON proves large (over ~10 MB), record the size and register a follow-up rather than bloating the repo silently.

### D4. Release-notes shape and CHANGELOG handling — CONFIRMED: option 1, committed doc + CHANGELOG promotion

Decision (2026-12-23): `docs/release-notes/v0.9.4-rc.1.md` is the canonical release notes (four sections, every claim sourced); `## Unreleased` is promoted to `## [v0.9.4-rc.1] - <date>` in the same change; a GitHub Release (when commanded) uses the committed doc as its body.

1. **Committed doc + CHANGELOG promotion (RECOMMENDED)** — `docs/release-notes/<tag>.md` is the canonical release notes (four sections: features / known limitations / breaking changes / security notes, every claim sourced); `## Unreleased` is promoted to `## [<tag>] - <date>` in the same change (Keep a Changelog convention declared in the file header); a GitHub Release (when commanded) uses the committed doc as its body.
2. Committed doc only; the CHANGELOG stays `Unreleased` — the tag would point at a commit whose changelog still says "Unreleased" (awkward for a release candidate).
3. GitHub Release only — external publication; violates Documentation-as-Code (release notes must live in git).

## Gaps (what was missing for execution — all classified)

### Decision gates — D1-D4 CONFIRMED 2026-12-23 (above). No open gates remain; the remaining gaps are verification constraints with recorded remedies only.

### Verification constraints (recorded, not blockers)

1. **Docker daemon DOWN on this host** — start Docker Desktop before the live build (S16-15 P3a precedent: daemon-ready check before the tracked job).
2. **In-Docker build is slow** — the ~87-min cold precedent (S16-15 phase 7, 5222 s; the services.gradle.org download segment) — budget 1.5-2 h; tracked background job with the log at an absolute native path; no concurrent host Gradle while it runs (it builds inside the container with its own daemon, but the standing rule holds for host invocations).
3. **trivy binary absent locally** — pinned download into a native cache dir (CI pattern) or `TRIVY_BIN`; never an MSYS path for the native binary.
4. **Zero existing tags** — the first tag sets the repo precedent; the D1 format is binding for every later tag (document the convention in the release procedure doc).
5. **External side effects** — commit, push, merge, tag push, GitHub Release: explicit user command ONLY (standing convention; the `agentflow-git-workflow` skill owns the full cycle at execution). The gh token scopes (repo, workflow) are sufficient when commanded.

### Hard blockers — none. Every gap is a decision (D1-D4) or an environment constraint with a recorded remedy.

## Acceptance criteria → evidence paths

| Criterion (verbatim) | Evidence path |
|---|---|
| Приёмка: «image однозначно соответствует commit и build artifacts» | P3 record: the image is built FROM the tagged commit (build log + `git rev-parse` of the tag); OCI labels carry `revision` = the commit SHA and `version` = the tag (read back via `docker inspect`); the committed manifest records commit SHA, image tag, image digest (sha256), jar sha256, SBOM sha256, build command, timestamp |
| Действия: «записать features, known limitations, breaking changes и security notes» | P2a: `docs/release-notes/<tag>.md` with the four sections, every claim sourced (CHANGELOG entries, devlog sections, product-scope, contract docs); WS-C re-derives the citations against the tree |
| Действия: «создать immutable image tag» | P2b: the versioned image-tag convention (never re-tagged; the digest is the identity) landed in the build script + procedure doc; P6: the annotated git tag (push only on explicit command) |
| Действия: «приложить SBOM к релизным артефактам» | P2b+P3: the CycloneDX SBOM (tool per D3) generated for the release image and the dependency tree, committed under `release/<tag>/` with its hash in the manifest; GitHub Release assets mirror when commanded |
| Результат: «release candidate» | all of the above + records (devlog/CHANGELOG/index) + the WS-C review verdict; S16-18/S16-19 consume the RC (downstream, reported as context) |

## Decomposition — phase table

Child-count rationale (per `references/subagent-workstream-orchestration.md`): two genuinely independent artifact domains — (A) release-notes prose (docs-only) and (B) release tooling (Dockerfile labels + build/SBOM script + manifest) — with disjoint allowlists and NEITHER child running host Gradle → they run in parallel. The live build, the tag, the records and every external side effect stay orchestrator-owned (live-environment phases never dispatch; records are orchestrator-owned by default). One fresh reviewer. Total: THREE subagents (WS-A authoring, WS-B tooling, WS-C review).

| Phase | Workstream | Owner | Parallel | Deliverable | Acceptance |
|---|---|---|---|---|---|
| P0 | Analysis, decisions, this plan | orchestrator | — | this file | gates CONFIRMED (done 2026-12-23; the clarify form answered all four) |
| P1 | Content inventory + fact re-derivation | orchestrator (read-only) | ∥ P2a | inventory appended to this plan: CHANGELOG Unreleased sections → feature list; devlog Honest-limits blocks → known-limitations list; product-scope exclusions; security-notes sources (scan-policy, ADR-027, the two CVE records); trivy-binary check; Chart line re-derivation | every fact file:line; the WS-A and WS-B briefs carry it verbatim |
| P2a | Release notes + CHANGELOG promotion | **subagent WS-A** (docs-only) | ∥ P2b | `docs/release-notes/<tag>.md` (four sections) + CHANGELOG `## Unreleased` → version section (D4=1) | four sections present; every claim sourced; English; links resolve; the version string byte-exact from the brief |
| P2b | Release tooling | **subagent WS-B** | ∥ P2a | Dockerfile build-arg OCI labels (`revision`/`version`/`created`, backward-compatible empty defaults so `agentflow:ci` keeps building unchanged); `scripts/build-release-image.sh` (build → digest → jar sha256 → trivy SBOM → manifest); `release/<tag>/manifest.json` template; `docs/deployment/release.md` procedure; Chart `appVersion` alignment (single line) | `bash -n` clean; actionlint ONLY if a workflow is touched (D2=2 — otherwise no workflow changes); no secrets; exec bit on the script; zero-hit pre-checks in the brief |
| P3 | Live release build + acceptance evidence | orchestrator | sequential after P2 AND the user-commanded merge/tag | Docker Desktop up → merge (command) → annotated tag on the merge commit (command) → build FROM the tag checkout (worktree at the tag; tracked background, 1.5-2 h budget) → `docker inspect` label read-back → manifest filled with digest/checksums/SBOM | the acceptance evidence complete; labels match the tagged commit SHA |
| P4 | Records | orchestrator | after P3 | devlog `## S16-16` section above S16-31 (:321, re-derive); Contents line anchored to the S16-15 entry; `docs/README.md` index lines (release-notes doc + release procedure); stale-marker sweep (scan-policy.md:142 updated — LIVE; devlog sprint-14/15 mentions — FROZEN, never rewritten); the GHCR-publish follow-up registered in the plan's standard shape | anchors verified byte-for-byte; slugger sanity against two shipped sprint-16 anchors; `git diff --check` clean |
| P5 | Fresh review | **subagent WS-C** (read-only) | after P4 | verdict + severity-graded findings | the reviewer re-derives every claim against the tree, not the records |
| P6 | Tag/release execution + final gate | orchestrator, EXPLICIT USER COMMAND ONLY | after P5 | annotated tag push; GitHub Release with assets (if commanded); final Russian report | external actions only on command; honest report |

### WS-A dispatch brief (P2a) — required contents (self-contained; the child sees nothing of this session)

- Repo root, task id, the verbatim task quote, the CONFIRMED D1 version string and the D4 shape.
- The P1 inventory (feature/limitation/breaking/security source lists with file:line).
- Hard constraints: English; allowlist = `docs/release-notes/<tag>.md` (new) + `CHANGELOG.md` ONLY; do NOT touch `docs/README.md` (the orchestrator owns the index lines), do NOT touch devlogs (frozen history), no Gradle, no Docker, no commits; every claim sourced to a landed artifact (CHANGELOG entry, devlog section, product-scope line, contract doc) — never invented; the breaking-changes section states the zero-prior-tags fact honestly; no secrets; no `latest` tags.
- Verification the child runs: link resolution of every relative link in the new doc (the skill's `scripts/check-links.py` with explicit file paths), `git diff --check`, corruption grep on the written file.
- Report schema: files changed, section checklist (four task areas → line ranges), citation table (claim → source file:line), follow-ups discovered.

### WS-B dispatch brief (P2b) — required contents

- Repo root, task id, the verbatim task quote, the CONFIRMED D1 version string, the D2 scope and the D3 tool choice.
- VERIFIED FACTS: the Dockerfile LABEL block as it stands today (title/description/source only — the child ADDS, never removes); the CI build command (`security.yml:810`, `agentflow:ci` — must keep working unchanged, hence empty-default build args); the clean-room tag-parameterized build precedent (`scripts/clean-room-k8s.sh:701-705`); the trivy pin (0.76.2, `security.yml:113`) and the CI download pattern (`:780`); the jar name `agentflow-app.jar` (no version suffix — the sha256 target); Chart `appVersion` line (:29).
- EXCLUSION: no registry push code unless D2=2; no CI workflow changes unless D2=2 (actionlint required then — the recorded install recipe); the fix must not depend on trivy being in PATH (pinned-download fallback).
- Allowlist: `infra/docker/Dockerfile` (label build-args only), `scripts/build-release-image.sh` (new), `release/<tag>/manifest.json` (template), `docs/deployment/release.md` (new), `infra/helm/agentflow/Chart.yaml` (appVersion line ONLY). Do-not-touch: everything else; no host Gradle; no commits; no tag creation.
- Conventions: script header comment in the house style (the clean-room scripts); the script records commit SHA, digest, jar sha256, SBOM sha256, build command, timestamp; `set -euo pipefail`; native-path download cache for trivy (never MSYS `/tmp`); exec bit on the script (`git ls-files -s` sibling modes: 100755).
- Verification the child runs: `bash -n` on the script, byte-count check (CR/EOF), corruption grep, exec-bit check, a `docker build --check`-class dry validation if available (the full build is P3's, not the child's).
- Report schema: files changed, gate results, byte counts, follow-ups discovered.

### WS-C dispatch brief (P5)

- The expected changeset (`git status --short` at dispatch — any deviation is itself a finding); this plan file (the review contract); the invariants checklist (no secrets, no `latest`, labels vs Dockerfile, citations vs sources, manifest hashes vs the actual files, the version string consistency across notes/CHANGELOG/labels/Chart).
- Hard constraints: read-only (no file edits, no Gradle, no commits, no Docker); re-derive every claim against the tree/code, not the records under review.
- Context only (not re-derivable statically): the P3 build log location, the gate results — the reviewer verifies the records do not CONTRADICT anything checkable in the tree.
- Output schema: `verdict` enum (SHIP / SHIP_WITH_FIXES / NEEDS_WORK) + findings `[{severity: BLOCKER|MAJOR|MINOR, location, issue, suggestion}]`.

## Publication sequence (the chicken-and-egg resolution — recorded)

The image must be built FROM the tagged commit, but the manifest with the digest cannot exist before the build. Resolution:

1. The PR carries: release notes + CHANGELOG promotion + tooling + the devlog section (with the build PROCEDURE and the manifest structure; the digest fields are filled post-build).
2. User commands: commit → push → PR → merge → annotated tag on the merge commit.
3. P3: build the image from the tag checkout; fill the manifest; commit the manifest + SBOM under `release/<tag>/` as a FOLLOW-UP commit on main (user commands it) — the tag stays immutable; the manifest is a publication record, not part of the tagged tree.
4. Optional (user commands): GitHub Release with the manifest + SBOM as assets, body = the committed release-notes doc.

The alternative (build from the pre-merge branch HEAD, prove tree-identity with the merge commit) is recorded but NOT preferred: the acceptance criterion names the commit, and the tagged commit is the release's identity.

## Risks / scope notes

- **One PR = one problem:** S16-16 scope only. GHCR publish, a CI release workflow, S16-17/18/19 work are OUT — findings register as follow-up tasks in the plan's standard shape.
- **The version-source contradiction must be resolved by D1 and aligned in the SAME change** (Chart appVersion, CHANGELOG section header, notes title, OCI version label) — a half-aligned version surface is two truths.
- **Frozen history:** the devlog sprint-14/sprint-15 "SBOM out of scope" mentions are never rewritten; `docs/security/scan-policy.md:142` is live and updates in the same change.
- **Build time:** budget 1.5-2 h for the P3 live build (the ~87-min cold precedent); tracked background job, absolute native log path, no concurrent host Gradle.
- **Token-corruption quirk:** every generated file (notes, script, manifest, records) is grep-scanned for `***` and truncation ellipses after writing; repair via chr()-assembled splices, never by re-patching masked content.
- **No commits/pushes/tags/releases without an explicit user command** (standing convention); the tree stays dirty between phases for review.
- **SBOM size:** if the CycloneDX JSON exceeds ~10 MB, record the size honestly and register a follow-up rather than bloating the repo silently.

## Execution log

- **2026-12-23 (analysis session):** task located (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2647-2650`); repo-wide id sweep (the only live mention: the S16-15 plan's downstream-consumer line at :15); versioning state verified (ZERO tags local+remote; the ≤0.9.3 archive line; Chart version 0.9.0 vs appVersion 0.1.0 contradiction; no Gradle version; jar without version suffix); image/CI state verified (Dockerfile labels lack revision/version/created; CI builds the mutable `agentflow:ci` tag; no release workflow, no image push, no SBOM anywhere; plan §14.2 steps 8-9 are target state); SBOM state verified (three recorded deferrals; no tooling; trivy 0.76.2 pinned in CI, binary absent locally); release-notes sources inventoried (CHANGELOG Unreleased, devlog Honest-limits blocks, product-scope, scan-policy, the two CVE records); environment verified (Docker daemon DOWN, gh authenticated with repo+workflow scopes, no release scripts/dirs); four decision gates batched into one clarify form (D1-D4, recommended first); this plan written. No implementation dispatched (scope: analysis + decomposition + plan). Next: on the explicit execute command — P1 inventory, then P2a (WS-A) ∥ P2b (WS-B).
- **2026-12-23 (decision round):** all four gates answered in one clarify form — D1 `v0.9.4-rc.1`; D2 build + record WITHOUT registry push (GHCR publish registered as follow-up; no CI workflow changes in this task); D3 trivy 0.76.2; D4 committed release-notes doc + CHANGELOG promotion (all recommended options taken). Plan status PLANNED → CONFIRMED; the version string is now the parent-owned constant pinned into the WS-A/WS-B briefs. No implementation dispatched — awaiting the explicit execute command.
- **2026-12-23 (execution — P1):** user commanded execution; branch `feat/s16-16-release-tag-notes` created from `main@e20bebf` (verified); inventory re-derived at execution and landed above (section "P1 content inventory"); key re-derivations: Docker daemon UP (29.10.2 — the analysis fact base's "DOWN" is stale), buildx v0.39.0, trivy Windows asset `trivy_0.76.2_windows-64bit.zip` verified via gh, `core.fileMode=false` (exec-bit fix is a P6 duty), no gate pins the agentflow Chart appVersion, devlog heading map confirmed (`## S16-15` :301, `## S16-31` :321 → the new `## S16-16` goes directly above `## S16-31`).
- **2026-12-23 (execution — P2 dispatch):** WS-A (release notes + CHANGELOG promotion) ∥ WS-B (Dockerfile labels + build script + manifest template + release.md + Chart appVersion) dispatched with self-contained briefs (scratch copies `s16-16-wsA-brief.md` / `s16-16-wsB-brief.md`, parent-maintained; corrections folded back before the next child reads). Allowlists disjoint; the plan file is read-only for both children. Parent-approved allowlist adjustment: WS-B may append one section to `scripts/README.md` (repo convention: every script is indexed); `.dockerignore` NOT changed (analysis in the inventory); `docs/README.md` + `docs/deployment/README.md` index lines stay P4-owned. Receipt: delegation `deleg_72809f92` — WS-A = `sa-0-2bc9dad4`, WS-B = `sa-1-d0a49b14`; briefs at scratch `s16-16-wsA-brief.md` / `s16-16-wsB-brief.md`.
- **2026-12-23 (execution — P2a/P2b verified):** both children returned; parent re-verified independently (self-reports are not facts): change set = exactly the 8 allowlisted entries + the pre-existing plan file; CHANGELOG promotion = ONE hunk (:17-22), `### Added` down byte-identical (diff-verified); Dockerfile 14/0 pure addition, the three existing label lines byte-identical in the diff, stage-scoped ARGs with empty defaults; Chart.yaml one line pair; scripts/README.md 29/0 append-only at :2138; script contract points verified by grep (clean-tree guard :97, label read-back :129-138, TRIVY_PIN 0.76.2 :45, pinned download :208, jar sha256sum :144, LOCALAPPDATA cygpath handling :197-205) + `bash -n` 0 + the ONLY git invocations are read-only (`rev-parse`, `status` — the `git checkout/worktree` hit at :94 is fail-message text); manifest template = the pinned schema, `python -m json.tool` 0; anchor copy-rule re-checked programmatically (15 unique anchored devlog links in the notes, ALL byte-present in the CHANGELOG; the child's "27" counts occurrences); link checks re-run by the parent: notes 62 links 0 broken, release.md 6 links 0 broken; CR=0 + EOF `\n` on all 8 files; `***` scan clean. UNVERIFIED UNTIL P3 (honest): the script's live build path (trivy pinned download, label read-back, SBOM generation, manifest overwrite) — the child live-tested only --help / no-args / dirty-tree-guard; the Dockerfile layer-cache-invalidation note is structural, not measured. P2 verdict: BOTH WORKSTREAMS PASS. Next: P4 orchestrator records.
- **2026-12-23 (execution — P4 records):** orchestrator records written pre-merge per the publication sequence step 1 (the PR carries the devlog section) — the phase table's P4 "after P3" is superseded there; the records do not depend on build evidence (their acceptance is anchor/slugger/diff checks). Devlog: the `## S16-16` section inserted directly above `## S16-31` and the Contents line after the S16-15 line (body order S16-15 → S16-16 → S16-31, Contents mirrors); the anchor derived from the on-disk heading by the slugger and sanity-checked against the two shipped sprint-16 anchors (S16-14, S16-15 — both byte-equal) before composing; the entry title drops the `(P0)` marker, the anchor keeps it (`-p0`). CHANGELOG: the entry at the top of `### Added` under `## [v0.9.4-rc.1]` (above S16-14, the section head — S16-16 is the in-flight newest). Index: docs/README.md tree (the release-notes/ line, description column 39 matched to the siblings, plus the deployment line's release.md mention) and the Document-type table (two rows); the deployment README References line for release.md; the scan-policy.md SBOM sentence updated (LIVE — the SBOM is now produced by the release build; the devlog sprint-14/15 SBOM mentions left FROZEN per the plan). GHCR-publish follow-up registered (devlog Registered follow-ups + this log; the root-plan id registration is a separate user-commanded act, the S16-31 precedent). Splice via the scratch scripts `s16-16-p4-splice.py` and `s16-16-p4-readme-index.py` (idempotency-guarded, chr()-assembled special characters); `git diff --check` clean; CR=0 on the record files.
- **2026-12-23 (execution — P5 dispatch):** WS-C fresh review dispatched (delegation `deleg_05dcffbb`, child `sa-0-a89bcd0b`, read-only): re-derives every recorded claim against the working tree — version alignment across the Chart appVersion, the CHANGELOG version header, the notes doc title and the OCI label source; anchor byte-equality (devlog heading, CHANGELOG entry, Contents line); the Dockerfile pure-addition; the build script's read-only-git contract; allowlist/scope; link resolution; the frozen devlog history; release.md consistency with the publication sequence. The recorded honest limits (P3 build path, GHCR follow-up, structural cache-invalidation note) are pre-declared non-defects. Output schema: verdict SHIP / SHIP_WITH_FIXES / NEEDS_WORK + severity-graded findings; verdict application and any fixes follow the result.
- **2026-12-23 (execution — gate):** final pre-PR gate on the completed change set: `./gradlew :apps:agentflow-app:check --rerun-tasks` → exit 0, BUILD SUCCESSFUL in 2m 3s, every actionable task executed (log shows the full chain: verifyWrapper, spotlessJava + spotlessJavaCheck + spotlessCheck, compileJava, compileTestJava, test, check; zero FAILED). The change set is unchanged by the run: 8 tracked modifications + 5 untracked artifacts = exactly the allowlist; diff stat 68 insertions / 4 deletions; `git diff --check` clean; the EOF-newline byte verified on all 13 changed files (`tail -c 1 | od -c`). Link resolver (`check-links.py`, the 8 changed docs passed explicitly): 558 relative links checked, 0 broken in deliverable files; the single hit (plan :76, the terse-entry shape template in backticks) is the established template-in-backticks class — the committed sibling plan 2026-12-22-s16-15 carries the same hits as committed precedent — classified per the resolver's known behavior, prose not edited. Should a P5 verdict require fixes, the gate re-runs after them.
- **2026-12-23 (execution — P5 verdict):** WS-C returned SHIP with zero findings (delegation `deleg_05dcffbb`, child `sa-0-a89bcd0b`, 511 s, 15 API calls). The parent confirmed the review was substantive before applying it (self-reports are not facts): the transcript shows real verification across every brief zone — tree inspection (`git diff` / `git status`), anchor + slugger byte-equality, version alignment (`v0.9.4-rc.1` across the Chart appVersion, the CHANGELOG header, the notes title and the OCI label source), the Dockerfile pure-addition, the build-script contract (`bash -n` exit 0, manifest schema == the plan pin True, numstats), an independent corruption scan (star-token hits classified harmless with the same reasoning as the parent — rule-text quotes plus pre-existing lines) and a citation-membership analysis (the S16-02 multi-section appearance resolved as the legitimate follow-up entry under `[v0.9.4-rc.1]` Added). No findings to apply; no gate re-run needed (the gate was green on this exact tree). Task S16-16 is complete up to the publication boundary; the P3/P6 cycle (commit → push → PR → merge → tag → build → manifest follow-up → optional GitHub Release) awaits the explicit user command per the standing convention.
- **2026-12-23 (execution — P6 release cycle, user-commanded):** the user commanded the P6 release cycle (tag, tag-point build, manifest fill, GitHub Release) and then the follow-up record commit. Annotated tag `v0.9.4-rc.1` created on the merge commit `0a09df7d0d472f3b0bb956e054d0a562aad4aa3d` (PR #373) with a scanned-clean message file; tag object `a565566c5cb900c096c39d288742e42a1136f85`; pushed to origin and verified via `git ls-remote --tags`. The build ran in a git worktree at the tag (detached HEAD, `git status --porcelain` empty — the script's dirty-tree preflight satisfied): `scripts/build-release-image.sh v0.9.4-rc.1` exit 0 in about 5 minutes warm (the only cold part: the 973 MiB trivy-java-db download). Independent acceptance evidence (the parent re-verified everything, never the script's self-report): `docker inspect` `.Id` equals the manifest `image_config_digest` `sha256:4ca352acf620cd0bf75641d5a980e1a2afaacd4e3f1da8c081d1deeaebefb032`; the OCI labels read back as revision = the tagged commit, version = `v0.9.4-rc.1` (byte-exact), created `2026-12-23T07:55:08Z`; the parent's own `sha256sum` of both SBOM files matches the manifest's recorded shas and sizes (242947 B fs, 513618 B image — both under the 10 MiB warning threshold). The manifest is rewritten from `pending-build` to `built` with the jar sha256, the full build command and `generated_by`. The GitHub Release `v0.9.4-rc.1` was published as a prerelease (the honest RC status) with the three files as assets and the committed release-notes doc as the body, verified via `gh release view` (tag, prerelease flag, three assets with matching sizes, body quoted from the file). No registry push — D2 honored; the image identity is the local config digest and the GHCR publish remains a registered follow-up. Pre-commit CI risk check: `trivy fs --scanners vuln` over `release/` detects 0 language-specific files (a CycloneDX `.cdx.json` is not a filesystem-scan component source), so the committed SBOMs add no dependency-scan surface and the CI full-repo scan is unchanged. This follow-up commit carries the filled manifest and both SBOMs under `release/v0.9.4-rc.1/` plus the Status/log update; per the publication sequence the tag stays immutable — the manifest is the publication record, not part of the tagged tree.
