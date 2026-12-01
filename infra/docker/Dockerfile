# Multi-stage OCI build for the AgentFlow modular monolith (S15-01).
#
# Stage 1 (build) compiles the executable Spring Boot jar. Stage 2 (runtime)
# carries only that jar — no sources, no Gradle home, no dependency caches,
# no .env or any local secret. All configuration is read at runtime from the
# environment; nothing is baked in at build time and no secrets are passed
# through build args or layers.
#
# The base images are pinned by digest (the tag is kept for readability) so
# the build is reproducible and never floats on a mutable tag; upgrades are
# PRs, not silent tag drift. The non-root runtime user is a separate task
# (S15-02) and is intentionally not wired here.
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

# Runtime stage: the JRE plus the single executable jar.
FROM eclipse-temurin:25-jre@sha256:4ed132f6832e9804b123e89a849a7b4502756ae64a4ee08ebab939d9d5d0a9fa

LABEL org.opencontainers.image.title="agentflow-app" \
      org.opencontainers.image.description="AgentFlow modular monolith: api / workflow-worker / ingestion-worker roles from one image" \
      org.opencontainers.image.source="https://github.com/JavaCoDED78/agentflow"

WORKDIR /app

# The jar name is the project name (no version suffix): keep the exact name so
# a rename fails the build loudly instead of copying a stale or empty layer.
COPY --from=build /workspace/apps/agentflow-app/build/libs/agentflow-app.jar /app/agentflow-app.jar

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/agentflow-app.jar"]
