#!/usr/bin/env bash
#
# Release image build + SBOM + manifest record (S16-16).
#
# Builds the release image from a CLEAN checkout at the target tag, stamps the
# image with its OCI release identity (revision / version / created labels via
# the Dockerfile's stage-scoped build args), READS THE LABELS BACK (the
# acceptance check — the readback is the evidence, not the build's exit code),
# then records the image config digest, the jar checksum, two CycloneDX SBOMs
# (filesystem + image) and the publication manifest under release/<TAG>/. The
# acceptance guarantee "image <-> commit" is the conjunction of the clean-tree
# guard and the recorded commit SHA.
#
# Usage:
#   bash scripts/build-release-image.sh <TAG>
#
# Run from the repo root of a clean checkout AT the target tag — the release
# build runs in a worktree at the tag, so a detached HEAD is fine; no branch
# name is assumed. The orchestrator captures stdout/stderr to its own log file
# at run time; the script writes no log file itself (*.log is gitignored).
#
# The trivy binary is resolved in this order:
#   1. $TRIVY_BIN — a version mismatch prints a WARNING, never fails;
#   2. trivy on PATH — the same warning rule;
#   3. pinned download — trivy_<pin>_windows-64bit.zip from the GitHub
#      release (the CI download pattern, .github/workflows/security.yml,
#      adapted to the Windows asset) into $LOCALAPPDATA/trivy (trivy's own
#      home layout — the vuln-DB cache already lives there). The downloaded
#      version MUST equal the pin — the pin is the contract.
# A native (Windows-style) path is used for the binary and its extraction —
# never an MSYS /tmp path, which native tools do not resolve.
#
# Exit codes:
#   0  image built, labels verified, SBOMs + manifest recorded
#   1  preflight / build / verification / SBOM failure
#   2  usage error
#
# Contract limits (S16-16, D2): no registry push, no CI workflow change, no
# git write, no push, no tag creation. The recorded digest is the image
# CONFIG digest (docker inspect .Id) — with no registry push there is no
# registry manifest digest, and the manifest field is named image_config_digest
# for exactly that reason.
set -euo pipefail

TRIVY_PIN="0.76.2"
IMAGE_NAME="agentflow"
JAR_PATH="/app/agentflow-app.jar"
SBOM_SIZE_WARN_BYTES=$((10 * 1024 * 1024))
MANIFEST_GENERATED_BY="scripts/build-release-image.sh"

usage() {
  cat <<'USAGE'
usage: bash scripts/build-release-image.sh <TAG>

Builds the release image agentflow:<TAG> from a CLEAN checkout at the target
commit, stamps the OCI release identity labels (revision / version / created),
reads them back with docker inspect, and records the image config digest, the
jar sha256, two CycloneDX SBOMs and the publication manifest under
release/<TAG>/. The tree must be clean (git status --porcelain empty) — the
clean-tree guard plus the recorded SHA are the "image <-> commit" acceptance
guarantee. The full procedure lives in docs/deployment/release.md.
USAGE
}

info() { printf '==> %s\n' "$*"; }
fail() { printf 'error: %s\n' "$*" >&2; }

# ---- argument parsing -------------------------------------------------------
if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
  usage
  exit 0
fi
if (( $# != 1 )) || [[ -z "${1:-}" ]]; then
  fail "exactly one argument required: the release tag (e.g. v0.9.4-rc.1)"
  usage >&2
  exit 2
fi
TAG="$1"

# ---- repo root + preflight --------------------------------------------------
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
cd "$REPO_ROOT"

if ! command -v docker >/dev/null 2>&1; then
  fail "docker is not installed or not on PATH"
  exit 1
fi
if ! docker info >/dev/null 2>&1; then
  fail "the docker daemon is not reachable (is Docker Desktop running?)"
  exit 1
fi
if ! git rev-parse --git-dir >/dev/null 2>&1; then
  fail "not a git checkout — the release image must be built from a git worktree at the tag"
  exit 1
fi
DIRTY="$(git status --porcelain)"
if [[ -n "$DIRTY" ]]; then
  fail "the working tree is NOT clean — the release image must be built from a clean checkout at the tag"
  printf '%s\n' "$DIRTY" | sed 's/^/       /' >&2
  exit 1
fi

COMMIT="$(git rev-parse HEAD)"
VCS_CREATED="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
info "release build: tag=${TAG} commit=${COMMIT} created=${VCS_CREATED}"

# ---- image build ------------------------------------------------------------
# The recorded build_command is the canonical (unquoted) command line — every
# value is hex/sha/tag/timestamp, so no quoting and no JSON escaping is needed.
BUILD_CMD="docker build -t ${IMAGE_NAME}:${TAG} -f infra/docker/Dockerfile --build-arg VCS_REVISION=${COMMIT} --build-arg VCS_VERSION=${TAG} --build-arg VCS_CREATED=${VCS_CREATED} ."
info "building ${IMAGE_NAME}:${TAG}"
info "build command: ${BUILD_CMD}"
if ! docker build -t "${IMAGE_NAME}:${TAG}" \
  -f infra/docker/Dockerfile \
  --build-arg "VCS_REVISION=${COMMIT}" \
  --build-arg "VCS_VERSION=${TAG}" \
  --build-arg "VCS_CREATED=${VCS_CREATED}" \
  .; then
  fail "docker build failed — no image, no manifest"
  exit 1
fi

# ---- image identity read-back (the acceptance check) -------------------------
# No registry push exists in this task: the recorded digest is the image
# CONFIG digest (docker inspect .Id), never a registry manifest digest.
IMAGE_CONFIG_DIGEST="$(docker inspect --format '{{.Id}}' "${IMAGE_NAME}:${TAG}")"

LABEL_REVISION="$(docker inspect --format '{{ index .Config.Labels "org.opencontainers.image.revision" }}' "${IMAGE_NAME}:${TAG}")"
LABEL_VERSION="$(docker inspect --format '{{ index .Config.Labels "org.opencontainers.image.version" }}' "${IMAGE_NAME}:${TAG}")"
LABEL_CREATED="$(docker inspect --format '{{ index .Config.Labels "org.opencontainers.image.created" }}' "${IMAGE_NAME}:${TAG}")"

if [[ "$LABEL_REVISION" != "$COMMIT" ]]; then
  fail "label read-back mismatch: org.opencontainers.image.revision is '${LABEL_REVISION}', expected '${COMMIT}'"
  exit 1
fi
if [[ "$LABEL_VERSION" != "$TAG" ]]; then
  fail "label read-back mismatch: org.opencontainers.image.version is '${LABEL_VERSION}', expected '${TAG}'"
  exit 1
fi
info "OCI labels verified: revision=${LABEL_REVISION} version=${LABEL_VERSION} created=${LABEL_CREATED}"

# ---- jar checksum -----------------------------------------------------------
if ! JAR_SHA_LINE="$(docker run --rm --entrypoint sha256sum "${IMAGE_NAME}:${TAG}" "$JAR_PATH")"; then
  fail "could not run sha256sum inside ${IMAGE_NAME}:${TAG} for ${JAR_PATH}"
  exit 1
fi
JAR_SHA="$(printf '%s\n' "$JAR_SHA_LINE" | awk '{print $1}')"
if [[ ! "$JAR_SHA" =~ ^[0-9a-f]{64}$ ]]; then
  fail "could not parse a sha256 for ${JAR_PATH} from the built image (got '${JAR_SHA}')"
  exit 1
fi

# ---- trivy resolution -------------------------------------------------------
trivy_version_of() { # trivy_version_of BINARY — prints the detected version, or nothing
  local out
  out="$("$1" --version 2>/dev/null || true)"
  printf '%s\n' "$out" | head -1 | awk '{for (i = 1; i <= NF; i++) if ($i ~ /^[0-9]+(\.[0-9]+)*$/) { print $i; exit }}' || true
}

extract_trivy() { # extract_trivy ZIP DEST_DIR — tar first, then unzip, then PowerShell
  local zip="$1" dest="$2" zip_win dest_win
  # tar -xf first: bsdtar reads zip; GNU tar does not (this host's tar is GNU
  # 1.35), so the RESULT is verified after every attempt, never assumed.
  if tar -xf "$zip" -C "$dest" >/dev/null 2>&1 && [[ -f "$dest/trivy" || -f "$dest/trivy.exe" ]]; then
    return 0
  fi
  if command -v unzip >/dev/null 2>&1 && unzip -o "$zip" -d "$dest" >/dev/null 2>&1 && [[ -f "$dest/trivy" || -f "$dest/trivy.exe" ]]; then
    return 0
  fi
  if command -v powershell.exe >/dev/null 2>&1; then
    zip_win="$(cygpath -w "$zip" 2>/dev/null || printf '%s' "$zip")"
    dest_win="$(cygpath -w "$dest" 2>/dev/null || printf '%s' "$dest")"
    if powershell.exe -NoProfile -Command "Expand-Archive -LiteralPath '${zip_win}' -DestinationPath '${dest_win}' -Force" >/dev/null 2>&1 \
      && [[ -f "$dest/trivy" || -f "$dest/trivy.exe" ]]; then
      return 0
    fi
  fi
  return 1
}

TRIVY_RESOLVED=""
TRIVY_SOURCE=""
if [[ -n "${TRIVY_BIN:-}" ]]; then
  if [[ ! -f "$TRIVY_BIN" ]]; then
    fail "TRIVY_BIN='${TRIVY_BIN}' does not exist"
    exit 1
  fi
  TRIVY_RESOLVED="$TRIVY_BIN"
  TRIVY_SOURCE="TRIVY_BIN"
elif command -v trivy >/dev/null 2>&1; then
  TRIVY_RESOLVED="$(command -v trivy)"
  TRIVY_SOURCE="PATH"
else
  # Pinned download — the CI pattern (.github/workflows/security.yml) adapted
  # to the Windows asset. Native paths only — never an MSYS /tmp path.
  if [[ -z "${LOCALAPPDATA:-}" ]]; then
    fail "LOCALAPPDATA is not set — the pinned trivy download has no target; set TRIVY_BIN or install trivy on PATH"
    exit 1
  fi
  if command -v cygpath >/dev/null 2>&1; then
    TRIVY_HOME="$(cygpath -u "$LOCALAPPDATA")/trivy"        # POSIX form — bash builtins
    TRIVY_HOME_NATIVE="$(cygpath -m "$LOCALAPPDATA")/trivy" # C:/-slash form — native tools
  else
    TRIVY_HOME="$LOCALAPPDATA/trivy"
    TRIVY_HOME_NATIVE="$TRIVY_HOME"
  fi
  ASSET="trivy_${TRIVY_PIN}_windows-64bit.zip"
  URL="https://github.com/aquasecurity/trivy/releases/download/v${TRIVY_PIN}/${ASSET}"
  if ! command -v curl >/dev/null 2>&1; then
    fail "curl is not available — cannot run the pinned trivy download"
    exit 1
  fi
  mkdir -p "$TRIVY_HOME"
  info "downloading trivy ${TRIVY_PIN} (${ASSET}) into ${TRIVY_HOME}"
  if ! curl -sSfL -o "${TRIVY_HOME_NATIVE}/${ASSET}" "$URL"; then
    fail "the pinned trivy download failed: ${URL}"
    exit 1
  fi
  if ! extract_trivy "${TRIVY_HOME_NATIVE}/${ASSET}" "$TRIVY_HOME"; then
    fail "trivy extraction produced neither trivy nor trivy.exe in ${TRIVY_HOME}"
    exit 1
  fi
  # A bare `trivy` entry is not executable by Windows — normalize to trivy.exe
  # (the download path is Windows-only by asset name).
  if [[ ! -f "${TRIVY_HOME}/trivy.exe" && -f "${TRIVY_HOME}/trivy" ]]; then
    mv "${TRIVY_HOME}/trivy" "${TRIVY_HOME}/trivy.exe"
  fi
  TRIVY_RESOLVED="${TRIVY_HOME}/trivy.exe"
  TRIVY_SOURCE="pinned download"
fi

TRIVY_VERSION_DETECTED="$(trivy_version_of "$TRIVY_RESOLVED")"
if [[ "$TRIVY_SOURCE" == "pinned download" ]]; then
  if [[ "$TRIVY_VERSION_DETECTED" != "$TRIVY_PIN" ]]; then
    fail "the downloaded trivy reports '${TRIVY_VERSION_DETECTED:-unknown}', the pin is ${TRIVY_PIN} — the pin is the contract"
    exit 1
  fi
elif [[ "$TRIVY_VERSION_DETECTED" != "$TRIVY_PIN" ]]; then
  printf 'WARNING: trivy from %s reports version %s — the CI pin is %s (the override is honored; the pin is enforced only for the pinned download)\n' \
    "$TRIVY_SOURCE" "${TRIVY_VERSION_DETECTED:-unknown}" "$TRIVY_PIN" >&2
fi
info "trivy: ${TRIVY_SOURCE} (${TRIVY_VERSION_DETECTED:-unknown}) -> ${TRIVY_RESOLVED}"

# ---- CycloneDX SBOMs --------------------------------------------------------
mkdir -p "release/${TAG}"
SBOM_FS="release/${TAG}/sbom-fs.cdx.json"
SBOM_IMAGE="release/${TAG}/sbom-image.cdx.json"

info "generating the filesystem SBOM: ${SBOM_FS}"
if ! "$TRIVY_RESOLVED" fs --format cyclonedx --output "$SBOM_FS" .; then
  fail "trivy fs SBOM generation failed"
  exit 1
fi
info "generating the image SBOM: ${SBOM_IMAGE}"
if ! "$TRIVY_RESOLVED" image --format cyclonedx --output "$SBOM_IMAGE" "${IMAGE_NAME}:${TAG}"; then
  fail "trivy image SBOM generation failed"
  exit 1
fi

# Oversized SBOM: the size is recorded in the manifest + a follow-up warning —
# never a build failure (the pinned contract).
for SBOM_FILE in "$SBOM_FS" "$SBOM_IMAGE"; do
  SBOM_FILE_SIZE="$(stat -c %s "$SBOM_FILE")"
  if (( SBOM_FILE_SIZE > SBOM_SIZE_WARN_BYTES )); then
    printf 'WARNING: %s is %s bytes (over the ~10 MB threshold) — the size is recorded in the manifest; SBOM scope trimming is a follow-up\n' \
      "$SBOM_FILE" "$SBOM_FILE_SIZE" >&2
  fi
done

# ---- manifest record (OVERWRITES the pending-build template) ----------------
MANIFEST="release/${TAG}/manifest.json"
FS_SHA="$(sha256sum "$SBOM_FS" | awk '{print $1}')"
FS_SIZE="$(stat -c %s "$SBOM_FS")"
IMAGE_SBOM_SHA="$(sha256sum "$SBOM_IMAGE" | awk '{print $1}')"
IMAGE_SBOM_SIZE="$(stat -c %s "$SBOM_IMAGE")"

# Hand-assembled: every value is hex/sha/path/tag/timestamp — no escaping.
{
  printf '{\n'
  printf '  "status": "built",\n'
  printf '  "tag": "%s",\n' "$TAG"
  printf '  "commit": "%s",\n' "$COMMIT"
  printf '  "image": "%s:%s",\n' "$IMAGE_NAME" "$TAG"
  printf '  "image_config_digest": "%s",\n' "$IMAGE_CONFIG_DIGEST"
  printf '  "oci_labels": {\n'
  printf '    "revision": "%s",\n' "$LABEL_REVISION"
  printf '    "version": "%s",\n' "$LABEL_VERSION"
  printf '    "created": "%s"\n' "$LABEL_CREATED"
  printf '  },\n'
  printf '  "jar_sha256": "%s",\n' "$JAR_SHA"
  printf '  "sbom_files": [\n'
  printf '    {\n'
  printf '      "path": "%s",\n' "$SBOM_FS"
  printf '      "target": "fs",\n'
  printf '      "sha256": "%s",\n' "$FS_SHA"
  printf '      "size_bytes": %s\n' "$FS_SIZE"
  printf '    },\n'
  printf '    {\n'
  printf '      "path": "%s",\n' "$SBOM_IMAGE"
  printf '      "target": "image",\n'
  printf '      "sha256": "%s",\n' "$IMAGE_SBOM_SHA"
  printf '      "size_bytes": %s\n' "$IMAGE_SBOM_SIZE"
  printf '    }\n'
  printf '  ],\n'
  printf '  "trivy_version": "%s",\n' "$TRIVY_VERSION_DETECTED"
  printf '  "build_command": "%s",\n' "$BUILD_CMD"
  printf '  "created_utc": "%s",\n' "$VCS_CREATED"
  printf '  "generated_by": "%s"\n' "$MANIFEST_GENERATED_BY"
  printf '}\n'
} > "$MANIFEST"

# ---- final summary ----------------------------------------------------------
info "release build recorded — ${MANIFEST}"
printf '    tag:            %s\n' "$TAG"
printf '    commit:         %s\n' "$COMMIT"
printf '    image:          %s\n' "${IMAGE_NAME}:${TAG}"
printf '    config digest:  %s\n' "$IMAGE_CONFIG_DIGEST"
printf '    jar sha256:     %s\n' "$JAR_SHA"
printf '    sbom fs:        %s (%s bytes)\n' "$SBOM_FS" "$FS_SIZE"
printf '    sbom image:     %s (%s bytes)\n' "$SBOM_IMAGE" "$IMAGE_SBOM_SIZE"
printf '    trivy:          %s (%s)\n' "$TRIVY_SOURCE" "${TRIVY_VERSION_DETECTED:-unknown}"
