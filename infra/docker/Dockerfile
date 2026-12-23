# Multi-stage OCI build for the AgentFlow modular monolith (S15-01, S15-02).
#
# Stage 1 (build) compiles the executable Spring Boot jar. Stage 2 (runtime)
# carries only that jar — no sources, no Gradle home, no dependency caches,
# no .env or any local secret. All configuration is read at runtime from the
# environment; nothing is baked in at build time and no secrets are passed
# through build args or layers.
#
# The base images are pinned by digest (the tag is kept for readability) so
# the build is reproducible and never floats on a mutable tag; upgrades are
# PRs, not silent tag drift.
#
# S15-02 — non-root runtime user + read-only-rootfs design. The runtime stage runs
# as a dedicated non-root user (`agentflow`, uid 10001) and never writes to the
# filesystem outside one writable path: structured JSON logs go to stdout, and
# java.io.tmpdir points at /app/tmp (a dedicated, app-owned directory). The app
# holds no local cache (Redis is the cache), so /app/tmp is the only writable
# path. The read-only root filesystem is a RUNTIME contract, not a build-time
# one — the image is designed to boot with it:
#
#   docker run --read-only --tmpfs /app/tmp … agentflow-app
#   (Kubernetes equivalent: readOnlyRootFilesystem: true + an emptyDir mount
#    at /app/tmp)
#
# Without that tmpfs mount /app/tmp is read-only too and the JVM's hsperfdata
# file or any library temp write fails loudly at startup or on first use.
#
# CI builds this with: docker build -t agentflow:ci -f infra/docker/Dockerfile .

FROM eclipse-temurin:25-jdk@sha256:ce2ef9d2d67a68de5e196d4de9d743327c44a10b57fe02ec39f572c652cacfd3 AS build

WORKDIR /workspace

# The .dockerignore at the repository root keeps secrets, caches and local
# files out of the build context before any layer is written.
COPY . .

# Assemble the executable jar. The fast gates (unit tests, architecture,
# formatting, OpenAPI contract) are ./gradlew check's job and run in CI before
# this build; the jar — not the test suite — is the artifact this stage produces.
RUN ./gradlew :apps:agentflow-app:bootJar --no-daemon

# Runtime stage: the JRE plus the single executable jar, run as a non-root user.
FROM eclipse-temurin:25-jre@sha256:4ed132f6832e9804b123e89a849a7b4502756ae64a4ee08ebab939d9d5d0a9fa

# Release identity (S16-16): scripts/build-release-image.sh injects the commit
# SHA, the release tag and the build timestamp through these stage-scoped build
# args, so a release image carries its own image <-> commit correspondence as
# OCI labels. The empty defaults keep every non-release build (CI's
# agentflow:ci, local builds, clean-room scripts) building with the SAME
# command — the LABEL line itself changes, so a one-time layer-cache
# invalidation for this stage is expected; the build COMMAND stays compatible.
ARG VCS_REVISION=""
ARG VCS_VERSION=""
ARG VCS_CREATED=""

LABEL org.opencontainers.image.title="agentflow-app" \
      org.opencontainers.image.description="AgentFlow modular monolith: api / workflow-worker / ingestion-worker roles from one image" \
      org.opencontainers.image.revision="${VCS_REVISION}" \
      org.opencontainers.image.version="${VCS_VERSION}" \
      org.opencontainers.image.created="${VCS_CREATED}" \
      org.opencontainers.image.source="https://github.com/JavaCoDED78/agentflow"

# Temporary CVE remediation (CVE-2026-136270, HIGH): the digest-pinned Temurin
# base below was built 2026-11-20 and predates the libc fix that is now in the
# Ubuntu archive (2.43-2ubuntu2.8). Upgrade the four glibc source packages at
# build time so the shipped image carries the fix immediately — the CI image
# scan fails closed on unwaived HIGH findings. This layer is deliberate and
# temporary: when a Temurin rebuild carries the fixed libc, bump the base
# digest to that build and remove this layer in the same PR.
RUN apt-get update \
      && apt-get install -y --no-install-recommends \
           libc6 libc-bin locales libc-gconv-modules-extra \
      && apt-get clean \
      && rm -rf /var/lib/apt/lists/*

# Non-root runtime user: a dedicated, system-scoped user/group (uid/gid 10001)
# with no home directory and a nologin shell — the process runs with no root
# privileges and cannot log in as itself. The app never writes a home directory.
RUN groupadd --system --gid 10001 agentflow \
      && useradd --system --uid 10001 --gid agentflow --no-create-home --shell /usr/sbin/nologin agentflow

WORKDIR /app

# The jar name is the project name (no version suffix): keep the exact name so
# a rename fails the build loudly instead of copying a stale or empty layer.
COPY --from=build --chown=agentflow:agentflow /workspace/apps/agentflow-app/build/libs/agentflow-app.jar /app/agentflow-app.jar

# The one writable path: /app/tmp, app-owned, mounted via tmpfs / emptyDir at
# runtime under a read-only rootfs. No cache directory exists — the only
# cache is Redis (external), never a local directory. chown -R also makes /app
# itself owned by the app user (it is not writable at all under --read-only).
RUN mkdir -p /app/tmp && chown -R agentflow:agentflow /app

USER agentflow

EXPOSE 8080

# S15-07 — container-aware heap sizing. The JVM must size its heap from the
# container's memory limit, never the host's. Java 25 is container-aware by
# default, but the default MaxRAMPercentage (25.0) leaves the heap at only a
# quarter of the limit — tight for the measured footprint (S14-14: ~200 MB
# committed, threads peak ~936) — so the fraction is pinned explicitly: 50.0
# of the container memory limit. The remainder of the limit is reserved for
# the JDK, Tomcat, off-heap buffers, threads and the /app/tmp tmpfs — the
# split is deliberate, not arbitrary: a 1 GiB limit gives a 512 MiB heap max,
# leaving ~50 % headroom. Re-tune the fraction (or the chart's requests/limits)
# from a measured build — never from a guessed number.
ENTRYPOINT ["java", "-Djava.io.tmpdir=/app/tmp", "-XX:MaxRAMPercentage=50.0", "-jar", "/app/agentflow-app.jar"]
