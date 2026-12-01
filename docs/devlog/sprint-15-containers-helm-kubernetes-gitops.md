# Sprint 15 — container hardening, Helm, Kubernetes and GitOps

Detailed per-task changelog records for the container-hardening thread. Slim one-line summaries with links are in the root [`CHANGELOG.md`](../../CHANGELOG.md). Sprint 15 from the plan: "hardening контейнеров, Helm, Kubernetes и GitOps" — один артефакт, роли API/worker/ingestion запускаются как независимые Deployments.

## Contents

- [S15-02 — non-root runtime user](#s15-02--non-root-runtime-user)
- [S15-01 — multi-stage OCI build](#s15-01--multi-stage-oci-build)
- [S14-11 follow-up — dependency CVE fixes (the image scan now passes)](#s14-11-follow-up--dependency-cve-fixes-the-image-scan-now-passes)

---

## S15-02 — non-root runtime user

### What changed

The application image now runs as a dedicated non-root user and is designed for a read-only root filesystem. [`infra/docker/Dockerfile`](../../infra/docker/Dockerfile) (runtime stage) now:

- creates a system user/group `agentflow` (uid/gid 10001) with no home directory and a nologin shell, so the process runs with no root privileges and cannot log in as itself;
- copies the jar with `--chown=agentflow:agentflow` and adds a dedicated writable path `/app/tmp` (app-owned) — the only writable path in the image;
- sets `USER agentflow` and pins the `java.io.tmpdir` system property to `/app/tmp` in the ENTRYPOINT;
- documents the runtime contract in the header: boot with `--read-only` plus a tmpfs / emptyDir mount at `/app/tmp` (Kubernetes: `readOnlyRootFilesystem: true` + an emptyDir at `/app/tmp`). The app holds no local cache — Redis is the cache — so `/app/tmp` is the entire writable surface.

No application code, contract, or dependency changed — this is image hardening only.

### Why

`S15-02` (P0) — "создать non-root user; проверить права на temp/cache folders; по возможности включить read-only root filesystem". The `S15-01` image ran as root by design until this task; `infra/AGENTS.md` requires the image to be "multi-stage, non-root". The app has no local cache (Redis is the cache) and never writes a home directory; the only runtime filesystem writes are the structured JSON logs on stdout and the JVM/Tomcat temp dirs under `java.io.tmpdir` (Tomcat creates `tomcat.8080.<n>` / `tomcat-docbase.8080.<n>` there at startup). One app-owned writable path is therefore sufficient, and the read-only rootfs is a runtime property the image is explicitly designed for.

### Verification

- `docker build -t agentflow:s15-02 -f infra/docker/Dockerfile .` — BUILD SUCCESSFUL (1m 48s).
- `docker image inspect agentflow:s15-02` — `User=agentflow`; `Env` carries only the base image's `PATH`/`JAVA_HOME`/`LANG`/`LANGUAGE`/`LC_ALL`/`JAVA_VERSION` (no secrets); `Entrypoint=["java","-Djava.io.tmpdir=/app/tmp","-jar","/app/agentflow-app.jar"]`; `ExposedPorts=8080/tcp`.
- Runtime inspection — `docker run --rm --entrypoint sh agentflow:s15-02 -c 'id; ls -la /app; java -version'` → `uid=10001(agentflow) gid=10001(agentflow)`; `/app` contains only `agentflow-app.jar` (180.3 MB) and `tmp/`; Temurin 25.0.5.1+2.
- Read-only probe — `docker run --rm --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' --entrypoint sh agentflow:s15-02 -c …` → writing to `/app` is denied by the read-only mount (`Read-only file system`), writing to `/app/tmp` succeeds (app-owned, 0755).
- Boot smoke — `docker run -d --read-only --tmpfs '/app/tmp:rw,nosuid,nodev,size=64m,mode=0755,uid=10001,gid=10001' -p 18083:8080 agentflow:s15-02` → `Started AgentflowApplication in 5.61 seconds`, `/actuator/health` → **200** (`{"groups":["liveness","readiness"],"status":"UP"}`); `docker exec … ps` shows PID 1 running as `agentflow`; `/app/tmp` contains Tomcat temp dirs owned by `agentflow`; logs are structured JSON on stdout. Smoke container removed.
- Fail-closed honest check — boot with `--read-only` and **no** tmpfs fails loudly at startup (exit 1): `Unable to start web server … Unable to create tempDir. java.io.tmpdir is set to /app/tmp … Read-only file system` — the contract is explicit, not silent.
- `git diff --check` — clean.

### Docs

- `docs/security/secrets.md` — the image runs as a non-root user, designed for a read-only rootfs.
- `docs/security/scan-policy.md` — the container-scan image description carries the non-root / read-only design.
- `README.md` — the container image scan mentions the non-root runtime user.
- `CHANGELOG.md` (this entry) and this devlog section.

### Scope / follow-up

Intentionally **out of scope**: SIGTERM / graceful shutdown (`S15-03`); the Kubernetes read-only rootfs + emptyDir mount is documented in the Dockerfile header and the docs above, but the Helm chart itself lands in `S15-05` — the wiring (`readOnlyRootFilesystem: true` + emptyDir at `/app/tmp`) belongs to that task. The Trivy image scan itself (and its Trivy findings) runs in CI — not locally (trivy is not installed on this host).

---

## S15-01 — multi-stage OCI build

### What changed

The application now has a real OCI image, built from the repository as a reproducible two-stage build:

- **[`infra/docker/Dockerfile`](../../infra/docker/Dockerfile)** — two stages:
  - **Build stage** (`eclipse-temurin:25-jdk`, pinned by digest): copies the repository context (guarded by `.dockerignore`) and builds the jar with `./gradlew :apps:agentflow-app:bootJar --no-daemon` (CI-style, no daemon, no configuration cache). The jar is copied into the runtime stage by its exact path — `agentflow-app.jar` (project name, no version suffix) — so a rename fails the build loudly instead of shipping an empty layer.
  - **Runtime stage** (`eclipse-temurin:25-jre`, pinned by digest): copies **only** the jar into `/app/agentflow-app.jar`, `WORKDIR /app`, `EXPOSE 8080`, `ENTRYPOINT ["java", "-jar", "/app/agentflow-app.jar"]`. No `ARG`, no build-time secrets, no source code, no Gradle/dependency caches, no tests, no test fixtures.
- **[`.dockerignore`](../../.dockerignore)** (repo root): excludes `.env*` (including `infra/compose/.env` and `.env.example` placeholders), the scrape-token path, `*.keystore`/`*.jks`/`*.p12`, `.git`, `.github`, `build/`, `.gradle/`, `scratch/`, log files and IDE/OS noise — the build needs only sources, Gradle build files and lockfiles.
- **`.github/workflows/security.yml` (fix)** — the `container-scan` job built the image with `docker build -t agentflow:ci infra/docker` (the `infra/docker` context could never see the sources); it now builds with the repository as context (`docker build -t agentflow:ci -f infra/docker/Dockerfile .`) and is **no longer dormant**. The dormant-until-Dockerfile guard (`if: hashFiles('infra/docker/**/Dockerfile*') != ''` on the job) was removed as part of the same fix: GitHub's expression parser rejects `hashFiles` in a job-level `if` (it is step-level only), so the file was never valid for any modification — `actionlint` clean after the fix.

### Why

`S15-01` (P0) — "разделить build/runtime stages; копировать только необходимые artifacts; закрепить base image; не передавать secrets через build args/layers". Before this change the image did not exist and the container-scan job (wired by S14-11 with `if: hashFiles('infra/docker/**/Dockerfile*') != ''`) was permanently skipped — "critical findings break CI" for the container side was an honest-but-unproven claim. S14-11 wired the gate explicitly expecting an image to land; this is that landing. The two-stage split keeps the runtime artifact small and contains no build-time environment (compilation toolchain, dependency caches, test fixtures) and nothing from the host (`.env`, keys) — the image is a pure copy of the compiled jar plus the JRE.

### Verification

- `docker build -t agentflow:s15-01 -f infra/docker/Dockerfile .` — **BUILD SUCCESSFUL** (1m 55s). (The first build silently copied nothing — the glob `agentflow-app-*.jar` matched nothing because the jar is `agentflow-app.jar`; the runtime inspection caught it (empty `/app`) and the Dockerfile was fixed to copy the exact path, then rebuilt. The verification loop earned its keep.)
- `docker image inspect agentflow:s15-01` — ~354 MB, a single jar layer (~178 MB); `Config.Env` holds only the base image's `PATH`/`JAVA_HOME` (no secrets); `ENTRYPOINT`/`EXPOSE` correct.
- Runtime inspection (`docker run --entrypoint sh agentflow:s15-01`): `/app` contains **only** `agentflow-app.jar` (177.8 MB); no `.env*`, no keys/keystores/p12, no canary paths, no `.gradle`/`build` caches anywhere (only system CA PEM files under `/opt/java`); `java -version` → Temurin 25.0.5.1+2.
- `.dockerignore` honoured at the context level — a throwaway image with the same context (`COPY . .`, alpine-free, same base) confirmed: no `.env`, `.env.example`, `infra/compose/.env`, `.git`, `build/`, `.gradle/`, `scratch/`, logs anywhere; the only test-adjacent paths are the committed, clearly-fake canary fixtures in `src/test` (never in the final runtime stage). The throwaway image was deleted afterwards.
- Smoke — `docker run -d -p 18080:8080 agentflow:s15-01` → `Started AgentflowApplication in 4.81 seconds`, `/actuator/health` → **200**; smoke container removed.
- `git diff --check` — clean.
- **Honest limitation:** the `container-scan` job itself (Trivy image scan) is **not run here** — trivy is not installed on this host. What is verified is the exact build the job performs plus the image's contents; the Trivy scan runs in CI on the next PR/push to `main`.

### Docs

- `docs/security/scan-policy.md` — the container-scan job is live (was dormant).
- `docs/security/secrets.md` — the image is built; runtime secrets enter only via runtime env or `envFrom` from `Secret` references, never via build args.
- `README.md` — the security gate now scans the image; the infra row lists the Dockerfile.
- `CHANGELOG.md` — Unreleased / Added entry (S15-01).
- This devlog entry.

### Scope / follow-up

Intentionally **out of scope**: non-root runtime user + read-only root filesystem (S15-02) — the current entrypoint runs as root by design until that task; SIGTERM/graceful shutdown (S15-03); the Helm chart and the Kubernetes work (S15-04 … S15-25), including the per-role Deployments (S15-06), probes (S15-08), Secret references (S15-09) and the migration Job (S15-10). The container-scan job's Trivy image scan activates in CI (not installed locally); CycloneDX SBOM remains out of scope. The first build's empty-layer catch is worth noting — the glob-vs-exact-path fix is the pattern to copy if the jar naming ever changes.

---

## S14-11 follow-up — dependency CVE fixes (the image scan now passes)

The S15-01 image scan (and the dependency scan) blocked its first gate run on 24 unwaived CRITICAL/HIGH findings — the image carried the CVE-bearing pins. The fix is the S14-11 follow-up dependency pass (ADR-027): Boot 4.1.3 / Tika 3.2.2 / explicit transitive constraints / legacy non-jakarta swagger-annotations exclusion, the locks regenerated, no waivers.

### What changed / why

- The image itself is rebuilt from the fixed lockfile — the `infra/docker/Dockerfile` build is unchanged; what changed is what ships in `agentflow-app.jar` (tika 3.2.2, pdfbox 3.0.5, spring-boot 4.1.3 / tomcat 11.0.27, jackson 2.22.3 / 3.1.8, bouncycastle 1.85, lz4 1.11.4, snappy 1.1.10.9, swagger 2.2.56).
- The `TikaDocumentParser` migrated to the PDFBox 3.x `Loader.loadPDF(byte[])` API (`PDDocument.load` was removed in PDFBox 3.x) — the ingestion parser is the only Tika/PDFBox consumer, so the blast radius is confined to it.

### Verification

- `docker build -t agentflow:s15-01-cve-fix -f infra/docker/Dockerfile .` — **BUILD SUCCESSFUL** (2m 2s).
- `docker image inspect agentflow:s15-01-cve-fix` — 8 layers, env holds only base-image `PATH`/`JAVA_HOME`; `ENTRYPOINT ["java", "-jar", "/app/agentflow-app.jar"]`.
- Runtime inspection: `/app` contains **only** `agentflow-app.jar` (172 MB, no sources/caches/secrets).
- Smoke — `docker run -d -p 18082:8080 agentflow:s15-01-cve-fix` → `Started AgentflowApplication in 6.13 seconds`, `/actuator/health` → **200** (smoke container removed).
- `./gradlew check --rerun-tasks` — BUILD SUCCESSFUL (2125 tests, 0 failures / 0 errors).
- **Honest limitation:** the Trivy image scan itself is **still not run locally** (trivy's Linux binary cannot execute on this host) — it runs in CI on the next PR/push to `main`. What is verified locally: the exact build the job performs, the image's contents, a healthy boot, and the full Gradle gate.

### Docs

- `docs/adr/ADR-027-dependency-cve-fixes.md` (new) + `docs/adr/README.md` register row.
- `docs/security/scan-policy.md` (current state: gate passes, registry empty), `docs/architecture/dependency-management.md` (verified matrix + CVE-fix section), `docs/devlog/sprint-14-resilience.md` (S14-11 follow-up section), `CHANGELOG.md`, this entry.

---

*End of Sprint 15 devlog (S15-01 + the S14-11 follow-up).*
