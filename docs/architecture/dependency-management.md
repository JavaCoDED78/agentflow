# Dependency management

<!-- Owner: build (S01-06, S01-08). One source of truth — do not duplicate versions. -->

This document records how versions are chosen and verified for the AgentFlow
build. It is the counterpart to the version catalog
(`gradle/libs.versions.toml`, task `S01-06`) and the dependency insight report
(`docs/architecture/dependency-insight.txt`, task `S01-08`).

## Policy

- **One version per dependency.** All plugin and dependency versions live in the
  version catalog (`gradle/libs.versions.toml`). Modules reference entries through
  the `libs` accessor; no module pins a version inline.
- **Prefer BOMs for Spring-managed dependencies.** The Spring Boot BOM
  (`spring-boot-dependencies`) and the Spring AI BOM (`spring-ai-bom`) are
  imported with `platform(...)` so their managed transitive versions win. Nothing
  is re-pinned elsewhere.
- **No manual overrides without an ADR.** Do not override `spring-framework`,
  `jackson`, `spring-security`, or any other Spring-managed version on top of the
  BOM unless an architecture decision record (ADR) documents the trade-off. This
  keeps the dependency graph predictable and reproducible.
- **Stable releases only.** No `latest`, `snapshot`, milestone, or deprecated
  API without a documented reason. Versions change only through a PR.
- **Verify, do not assume.** A catalog entry that parses is not proven. Every
  meaningful change is verified with a real `dependencies --configuration`
  resolution plus a build/test, and the resulting graph is saved. See the
  verification procedure below.

## Verified matrix (Sprint 1, `S01-08`)

Verified against the published artifacts (Gradle `dependencies` resolution):

| Artifact | Version | Managed by | Notes |
|---|---|---|---|
| `org.springframework.boot:spring-boot-dependencies` | `4.1.1` | Spring Boot BOM | |
| `org.springframework.ai:spring-ai-bom` | `2.0.1` | Spring AI BOM | Added in `S01-08`; Boot-compatible release train |
| `org.springframework` (core/context/beans/aop/web/webmvc/expression) | `7.0.11` | Boot BOM | Uniform across the tree — no conflict |
| `tools.jackson.core` (databind/core) | `3.1.8` | Spring AI BOM | Jackson 3.x group (ADR-027: bumped from 3.1.5 to fix HIGH findings CVE-2026-89407 / -89425 / -68497 / -91776 / -91777) |
| `com.fasterxml.jackson.core:jackson-annotations` | `2.21` | Boot BOM | Retained for binary compatibility |
| `org.apache.tomcat.embed` | `11.0.29` | constraint (Boot BOM pins 11.0.27) | (CVE-2026-118028 follow-up: constrained 11.0.27 → 11.0.29 for the CRITICAL finding; the ADR-027 pass bumped 11.0.24 → 11.0.27 for CVE-2026-65182 / -65637 / -65905 / -68525; drop the constraint when the Boot BOM carries the fix) |
| `org.yaml:snakeyaml` | `2.6` | Boot BOM | |
| `jakarta.annotation:jakarta.annotation-api` | `3.0.0` | Boot BOM | |
| `software.amazon.awssdk:s3` | `2.59.6` | AWS SDK v2 BOM (`software.amazon.awssdk:bom`) | Added in `S07-06A`; pinned via `gradle/libs.versions.toml`, `platform(...)` import |
| `software.amazon.awssdk:apache5-client` | `2.59.6` | AWS SDK v2 BOM | Added in `S07-06A`; the Apache 5.x (Apache5HttpClient) HTTP client behind the singleton S3 client — the deprecated 4.x `apache-client` is deliberately not used |

The AWS SDK for Java v2 (`software.amazon.awssdk:s3` + `apache5-client`, 2.59.6) is
managed by the AWS SDK BOM (`platform(...)`), **not** by the Spring Boot BOM — it is a
third-party S3-client dependency with its own release train, so it does not participate in the
Boot-managed Spring/Jackson/Tomcat graph. (The deprecated 4.x `apache-client` is not used; the
singleton client builds through `Apache5HttpClient` and the `StandardRetryStrategy` API, both
non-deprecated.) Every `software.amazon.awssdk` artifact in the
resolution converges to `2.59.6` (169 artifacts, zero forced `x -> y` overrides); the
`docs/architecture/dependency-insight.txt` report is a Sprint 1 snapshot and is not regenerated per
task — the `S07-06A` verification is the lockfile diff (`apps/agentflow-app/gradle.lockfile`) and a
`dependencies --configuration compileClasspath` walk, both green. See `gradle/libs.versions.toml`
(`aws-sdk-v2`) and `apps/agentflow-app/gradle.lockfile`.

Spring AI 2.0.1 adds version constraints only for the artifacts it manages
(notably Jackson 3.x). It does not pin Spring Framework, so the Boot 4.1.1 BOM
keeps Spring Framework uniformly at `7.0.11`. The `(c)` lines in the insight
report are BOM constraints, not duplicate versions.

## CVE-fix pass (S14-11 follow-up, ADR-027)

The S14-11 security gate (`.github/workflows/security.yml`) blocked on unwaived
CRITICAL/HIGH findings in the dependency and image scans. The fix is a bounded
dependency pass, **not** a blanket waiver (the registry in `security/waivers.json`
stays empty by design — findings are fixed, not waived):

- Boot `4.1.1 → 4.1.3` (Jackson 2.x line at `2.21.8`, Tomcat at `11.0.27`,
  Spring Framework at `7.0.11`), via `gradle/libs.versions.toml` — no inline pins.
- Tika `2.9.2 → 3.2.2` (new, minimal fix for CVE-2025-66516 / CVE-2025-54988);
  `TikaDocumentParser` migrated to the PDFBox 3.x `Loader.loadPDF(byte[])` API
  (`PDDocument.load` was removed in PDFBox 3.x).
- Explicit `constraints { implementation(...) }` in `apps/agentflow-app/build.gradle.kts` for
  the transitive-only lines Boot does not cover: `swagger-core-jakarta 2.2.56`
  (parent manages Jackson 2.22.1 → 2.2.56 manages 2.22.3), `at.yawk.lz4:lz4-java 1.11.4`,
  `org.xerial.snappy:snappy-java 1.1.10.9`, `org.bouncycastle:{bcprov,bcjmail,bcpkix,bcutil}-jdk18on 1.85`.
- Non-jakarta `io.swagger.core.v3:swagger-annotations` (2.2.31) is excluded from
  `spring-ai-openai` — it is the same package as the jakarta artifact, splits
  `io.swagger.v3.oas.annotations.*`, and silently shadows the jakarta jar at
  runtime (NoSuchMethodError on `Schema.$dynamicRef()`).

Follow-up (2026-12-22, CVE-2026-118028): the Tomcat embed line (`tomcat-embed-core` /
`-el` / `-websocket`) is constrained to `11.0.29` in **both** `apps/agentflow-app/build.gradle.kts`
and `apps/agentflow-mcp-lab/build.gradle.kts` — the Boot 4.1.3 BOM pins `11.0.27`, which carries
the CRITICAL finding CVE-2026-118028 (fixed in 11.0.29; the Boot-side upgrade is tracked in
spring-boot#52970). Same ADR-027 idiom (explicit, reviewable constraint; no waiver — the registry
stays untouched); drop the constraints in the PR that first consumes a Boot BOM carrying 11.0.29+.

See `docs/adr/ADR-027-dependency-cve-fixes.md` for the full decision. Regenerate the locks after any
change: `./gradlew --write-locks generateLockFiles` and review the diff.

## Known follow-up (not a blocker)

No `JavaTimeModule` is on the runtime classpath, so `LocalDate` / `LocalDateTime`
do not round-trip through the Boot-configured `ObjectMapper`. This is a Jackson 3.x
ecosystem question (module availability and Boot auto-detection), **not** a Spring
BOM incompatibility. Before persisting or serializing 8.x time values, add the
appropriate Jackson 3.x time module (if/when it exists and is Boot-detectable) and
register it. Do not add without verifying the module exists. See
`docs/architecture/dependency-insight.txt`.

## Java formatter (S01-10)

- **One formatter, part of `check`.** Java sources are standardized with Google
  Java Format through the Spotless Gradle plugin
  (`com.diffplug.spotless:8.10.4`), pinned in the root `plugins {}` block. The
  `spotlessCheck` task is wired into `./gradlew check`, so a formatting violation
  fails the build; `./gradlew spotlessApply` reformats every Java source under
  `src/`. `googleJavaFormat()` enforces braces, spacing and import order; combined
  with `.editorconfig` (LF, no trailing whitespace, final newline) it also
  standardizes line endings. The target is every Java source under `src/`
  (main + test). Build scripts and other DSLs are intentionally out of scope for
  this Java-focused gate.

## Dependency locking & wrapper (S01-09)

Reproducibility is enforced two ways:

- **Wrapper integrity.** The Gradle wrapper checksum is committed in
  `gradle/wrapper/gradle-wrapper.sha256` and validated on every invocation by the
  `verifyWrapper` task (which fails fast if the distribution was altered).
  Regenerate it with `./gradlew updateWrapperChecksum`.
- **Dependency locking.** `lockAllConfigurations()` pins every resolved version to
  the committed lock file `apps/agentflow-app/gradle.lockfile` (the main app
  dependency lock), and generates the placeholder locks `settings-gradle.lockfile`
  and `apps/gradle.lockfile` for the settings and `apps` projects. Plugin versions
  are pinned explicitly in `pluginManagement` (the catalog), so the root buildscript
  has no version-range dependencies to lock and produces no lock file. A build that
  would resolve to a different graph fails instead of silently drifting. Regenerate
  after a version change with `./gradlew --write-locks generateLockFiles`, which
  yields a small, reviewable per-version diff. The lock files are tracked in Git and
  are plain text.

To update a dependency:

1. Change the version in `gradle/libs.versions.toml` (a PR; never an inline pin).
2. Regenerate the locks and review the diff:
   `./gradlew --write-locks generateLockFiles`.
3. Run `./gradlew check` (compile, unit, architecture, tests) and keep it green
   before merging — a graph change is only accepted once the full gate passes.

## Verification procedure

```bash
# 1. Toolchain + build entry point
./gradlew --version            # confirms the pinned JVM (Java 25) and Gradle 9.x
./gradlew help                 # parses root build, configures subprojects
./gradlew verifyWrapper        # checks the wrapper distribution checksum

# 2. Resolve and inspect the dependency graph for both classpaths
./gradlew :apps:agentflow-app:dependencies --configuration compileClasspath --console=plain
./gradlew :apps:agentflow-app:dependencies --configuration runtimeClasspath --console=plain

# 3. Exercise the managed graph at runtime (compile + unit tests)
./gradlew :apps:agentflow-app:test --rerun-tasks
./gradlew :apps:agentflow-app:check
```

When resolving, confirm:

- every Spring artifact converges to a single version (no forced
  `x -> y` overrides),
- transitive versions are explainable from the two BOMs, and
- the graph is re-captured and saved whenever it changes.
