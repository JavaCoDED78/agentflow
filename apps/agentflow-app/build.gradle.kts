// Spring Boot application artifact for the AgentFlow modular monolith (S01-07).
//
// This is a single image that runs several runtime roles (api /
// workflow-worker / ingestion-worker) via different profiles; the role split is
// documented in apps/AGENTS.md. Module packages live in
// src/main/java/com/example/agentflow/<module> (see the plan Sprint 4 role
// split).
//
// On purpose this task stays minimal: only the Boot plugin and starter-web are
// wired so the artifact boots and stops on a clean machine. No Kafka consumers
// and no AI calls yet (see AGENTFLOW_ARCHITECTURE_AND_PLAN.md, Sprint 1). Versions live in the
// version catalog (gradle/libs.versions.toml, S01-06); the Spring Boot BOM is
// imported so its managed transitive versions win and nothing is re-pinned.

plugins {
    id("org.springframework.boot") version "4.1.3"
    application
}

dependencies {
    // Spring Boot BOM pins every managed transitive version; nothing re-pinned.
    implementation(platform(libs.spring.boot.bom))
    // Spring AI BOM (S01-08): consume the BOM-managed, Boot-compatible
    // transitive versions. Importing a BOM only manages versions, so it does
    // not add runtime artifacts here and no AI code is wired yet (S08+).
    // Boot 4.1.3 + Spring AI 2.0.1 verified together in S01-08 (uniform
    // Spring Framework 7.0.11, Jackson 3.1.8; 4.1.1 -> 4.1.3 in the S14-11
    // dependency-fix pass) — see dependency-management.md.
    implementation(platform(libs.spring.ai.bom))
    // Concrete AI provider adapter (S09-02): the ONLY code that imports a provider SDK. It lives
    // behind the neutral ChatModelPort (S09-01), so the domain never depends on a provider DTO.
    // The OpenAI starter is BOM-managed (version from spring-ai-bom) and opt-in: the Spring AI
    // beans are created only by a @ConditionalOnProperty config (agentflow.ai.provider=openai),
    // so the core app boots without a provider profile and without any AI key. The API key and
    // base URL come from the environment / secrets (application.yml, docs/ai/provider-configuration.md), never
    // hardcoded. See ADR-014.
    implementation(libs.spring.ai.openai) {
      // openai-java-core pulls the legacy non-jakarta swagger-annotations (2.2.31), which ships
      // the same io.swagger.v3.oas.annotations classes as swagger-annotations-jakarta but without
      // the generated $dynamic*() accessors. Left in place it silently shadows the jakarta jar at
      // runtime (split-package — the exact failure the S14-11 swagger-core 2.2.56 bump surfaces as
      // a NoSuchMethodError on Schema.$dynamicRef()). Exclude it — the app uses the jakarta line
      // exclusively; the SDK's doc annotations are compile-time metadata and never read at runtime.
      exclude(group = "io.swagger.core.v3", module = "swagger-annotations")
    }
    implementation("org.springframework.boot:spring-boot-starter-web")
    // Bean Validation (hibernate-validator) so @Validated on @ConfigurationProperties
    // actually fails startup on a missing required value (S01-17). Without it the
    // validation annotations are silently ignored.
    implementation("org.springframework.boot:spring-boot-starter-validation")
    // Actuator (S01-18): health + info endpoints for minimal runtime diagnostics.
    // Only health and info are exposed over HTTP; the sensitive endpoints (env,
    // configprops, beans, ...) are closed by the application config. Managed by
    // the Spring Boot BOM, so no version is pinned here.
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Prometheus registry (S13-02): exposes the scrape endpoint /actuator/prometheus.
    // Required for the endpoint to exist at all (the actuator autoconfiguration wires a
    // PrometheusMeterRegistry only when this artifact is on the runtime classpath). Version
    // is BOM-managed by the Spring Boot BOM (it rides the micrometer line), so no version is
    // pinned here and the registry can never diverge from the Boot-managed Micrometer.
    implementation("io.micrometer:micrometer-registry-prometheus")
    // OpenTelemetry tracing + OTLP exporter (S13-03): the Boot 4 starter pulls the Micrometer
    // Tracing OTel bridge (micrometer-tracing-bridge-otel), the OTel SDK autoconfiguration
    // (spring-boot-opentelemetry / spring-boot-micrometer-tracing-opentelemetry) and the
    // OTLP span exporter (io.opentelemetry:opentelemetry-exporter-otlp) with its proto
    // bindings. Without the starter's autoconfiguration modules on the classpath nothing reads
    // management.opentelemetry.tracing.export.otlp.* and no span exporter is ever created.
    // The exporter posts to management.opentelemetry.tracing.export.otlp.endpoint (or the
    // common management.opentelemetry.otlp.endpoint); a missing collector never fails a
    // request — export is asynchronous. Managed by the Spring Boot BOM, so no version is
    // pinned here.
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    // OAuth 2.0 Resource Server (S04-03): validates the JWT access token (signature, issuer,
    // audience, expiry) and backs the bearer/JWT security scheme. Managed by the Spring Boot BOM,
    // so no version is pinned here. It is transitive on the Nimbus JOSE library
    // (com.nimbusds:nimbus-jose-jwt, which backs NimbusJwtDecoder); the security
    // tests sign their JWTs with the same transitive library — see the
    // testImplementation comment below. No extra JOSE dependency is declared.
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    // Schema migrations (S03-01): Flyway. flyway-core is on the application
    // classpath so the migration entry point (FlywayMigrate) compiles and Spring
    // Boot's Flyway auto-configuration can run when a datasource exists. The
    // PostgreSQL dialect (flyway-database-postgresql) and the JDBC driver are on
    // this classpath too: neither of them makes Spring Boot try to auto-create a
    // DataSource — only spring-boot-starter-jdbc's DataSource auto-configuration
    // does, and that is intentionally absent until a datasource is configured
    // (S03). So the skeleton still boots without a database (S01-02). Versions
    // come from the Spring Boot BOM via the catalog; nothing is pinned inline. See
    // docs/adr/ADR-008-database-migrations.md.
    implementation(libs.flyway.core)
    implementation(libs.flyway.database.postgresql)
    implementation(libs.postgresql)
    // Persistence approach (S03-08): Spring Data JDBC is the single approach for the whole
    // monolith (ADR-009). starter-jdbc brings spring-jdbc, spring-tx and HikariCP, and — unlike
    // flyway-core alone — it auto-configures a DataSource. That auto-configuration is NOT a
    // no-op when no datasource is configured: it eagerly tries to build a HikariDataSource and
    // FAILS ("Failed to determine a suitable driver class"). It is therefore excluded in the base
    // profile (application.yml, spring.autoconfigure.exclude) so the skeleton still boots without a
    // database (S01-02), and re-enabled in the local profile once spring.datasource.* is supplied
    // from the environment.
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    // Structured JSON logging (S01-19): logstash-logback-encoder renders log
    // events as JSON on stdout and masks sensitive values before serialization
    // (see logback-spring.xml). BOM-independent library; the version is pinned in
    // gradle/libs.versions.toml (logstash-logback-encoder = 9.0).
    implementation(libs.logstash.logback.encoder)
    // OpenAPI contract generation (S03-12): springdoc-openapi v3 is compatible with the
    // Boot 4.1.3 / Spring Framework 7 / Jackson 3 stack. Provides the OpenAPI description
    // (JSON/YAML) and Swagger UI for local exploration; the generated spec is checked in under
    // contracts/openapi/. Version comes from the catalog; nothing pinned inline.
    implementation(libs.springdoc.openapi.starter.webmvc.ui)
    // Kafka client (S06-09): the bare kafka-clients library the outbound producer adapter uses to
    // forward an outbox envelope to the broker. BOM-managed by the Spring Boot BOM, so no version
    // is pinned inline and the app never pins a client version that diverges from Spring Kafka.
    implementation(libs.kafka.clients)
    // MCP client (S11-09, ADR-019): the JDK-HttpClient MCP client starter. It is inert until a
    // profile configures spring.ai.mcp.client.streamable-http.connections AND agentflow.mcp.*
    // allowlists the server/tools — the adapter (toolexecution.mcp.McpClientAdapter) refuses
    // anything outside the allowlist, and with none configured the app boots unchanged (S01-02).
    implementation(libs.spring.ai.starter.mcp.client)
    // Document extraction (S10-07): Apache Tika. tika-core drives magic-byte content-type
    // detection; tika-parser-pdf-module drives PDFBox for PDF text extraction. Text-like content
    // types are decoded directly by the parser (no text parser module needed). The DocumentParser
    // implementation compiles and the ingestion worker can extract PDF + text. Versions from the
    // catalog; nothing pinned inline (S01-06).
    implementation(libs.tika.core)
    implementation(libs.tika.parser.pdf)
    // Redis client (S12-16): the BOM-managed starter bundles the Spring Data Redis driver
    // (lettuce-core) and Spring Boot's Redis auto-configuration. It is opt-in: the connection
    // factory bean is created only when agentflow.redis.enabled=true (RedisConnectionConfiguration,
    // ADR-021), and RedisAutoConfiguration is excluded in the base profile (application.yml) so the
    // skeleton boots and passes readiness without Redis. Nothing is pinned inline — the version
    // comes from the Spring Boot BOM via the catalog.
    implementation(libs.spring.boot.starter.data.redis)
    // AWS SDK for Java v2 (S07-06A): the official BOM-managed S3 client + the Apache 5.x HTTP client
    // (Apache5HttpClient) that transports the requests — the SDK requires an explicit HTTP client
    // implementation on the classpath. The deprecated 4.x apache-client is not used (S07-06A fix). The SDK is opt-in behind agentflow.storage.enabled (StorageClientConfiguration) —
    // the skeleton boots and passes readiness with no storage endpoint and no credentials — and the
    // credentials are read from the environment, never from configuration. BOM-managed; nothing
    // pinned inline.
    implementation(platform(libs.aws.sdk.bom))
    implementation(libs.aws.sdk.s3)
    implementation(libs.aws.sdk.apache5.client)

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // Nimbus JOSE (com.nimbusds) is already on the test classpath transitively via the
    // resource-server starter (nimbus-jose-jwt). The security acceptance test uses it to sign the
    // test JWTs and to build the in-memory JWKSource the test decoder validates against.
    // No extra dependency is needed - it is only on the test classpath (S04-03).
    // JUnit Platform launcher is required on the test runtime classpath; the
    // version is managed by the Spring Boot BOM.
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Testcontainers (S03-15): a real PostgreSQL (pgvector/pgvector:0.8.6-pg18, the same image as
    // Compose) for the migration integration suite. The version is BOM-managed by the Spring Boot
    // BOM's Testcontainers import; nothing is pinned inline and no H2 is used as a stand-in for
    // PostgreSQL-specific behaviour (AGENTS.md). The 2.0.5 module coordinate is
    //   `testcontainers-postgresql` (the 1.x `postgresql` name no longer resolves).
    testImplementation("org.testcontainers:testcontainers-postgresql")
    // JUnit 5 integration (@Container / @Testcontainers) is a separate module in
    // Testcontainers 2.0.5 (the 1.x bundle is gone); managed by the Spring Boot BOM.
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    // Architecture tests (S02-08): ArchUnit JUnit 5 enforces the module boundary
    // rules (allowed module->module edges, no cross-package imports) during
    // ./gradlew check. The aggregator pulls archunit core as a compile
    // dependency (so the classes() DSL compiles) and the runtime engine that the
    // JUnit 5 platform needs to discover @ArchTest fields. Consumed through the
    // version catalog; no version pinned here.
    testImplementation(libs.archunit.junit5)
    // Testcontainers Kafka (S06-09): an in-process KRaft broker for the outbound producer
    // integration suite (KafkaMessageDelivererIT), on the same apache/kafka image as Compose. The
    // coordinate is `org.testcontainers:kafka` in the 2.x line; BOM-managed by the Spring Boot BOM.
    testImplementation(libs.testcontainers.kafka)
    // Event contract schema tests (S06-13): the networknt JSON Schema validator (draft 2020-12),
    // on the Jackson 3 (`tools.jackson`) line to match the application's Jackson 3 and avoid a
    // split package on the test classpath. Test-only; the version is pinned in the catalog (S01-06).
    // Exclude every `com.fasterxml.jackson.*` transitive (the Jackson 2.x YAML/JSR310 modules pull
    // jackson-databind 2.x) so only tools.jackson 3.x provides `com.fasterxml.jackson.databind`.
    testImplementation(libs.json.schema.validator) {
      exclude(group = "com.fasterxml.jackson")
    }
    // CVE fixes for the Kafka codec dependencies (S14-11 follow-up, ADR-027): kafka-clients
    // (even at its latest release, 4.4.0) still pins at.yawk.lz4:lz4-java 1.11.2 and
    // org.xerial.snappy:snappy-java 1.1.10.7, which carry HIGH findings (CVE-2026-106451 /
    // CVE-2026-108106 / CVE-2026-93451). Constrain both to the fixed releases so the fix is
    // explicit and reviewable instead of silently inherited from kafka-clients.
    constraints {
      implementation("at.yawk.lz4:lz4-java:1.11.4")
      implementation("org.xerial.snappy:snappy-java:1.1.10.9")
      // CVE fixes for the Jackson 2 line (S14-11 follow-up, ADR-027): springdoc 3.1.1 pins
      // swagger-core-jakarta 2.2.55, whose parent manages jackson-core/databind/dataformat-yaml/
      // jsr310 at 2.22.1 — below the 2.22.3/2.22.2 fixed versions (CVE-2026-106451, CVE-2026-89407,
      // CVE-2026-89425, CVE-2026-68497, CVE-2026-91776, CVE-2026-91777). Constrain the transitive
      // to the 2.2.56 release, whose parent manages jackson at 2.22.3.
      implementation("io.swagger.core.v3:swagger-core-jakarta:2.2.56")
      // CVE fixes for the BouncyCastle line (S14-11 follow-up, ADR-027): tika-parser-pdf-module
      // 3.2.2 pulls bcjmail 1.81 → bcpkix [1.81,1.82) → bcprov 1.81.1, which carries CRITICAL
      // findings (CVE-2026-8763) and HIGH findings (CVE-2025-14813 / CVE-2026-13506 / CVE-2026-5598)
      // whose fixed versions are 1.85 / 1.84 / 1.80.2 / 1.85. Constrain all four artifacts to the
      // 1.85 release so the whole line is at the same fixed release.
      implementation("org.bouncycastle:bcprov-jdk18on:1.85")
      implementation("org.bouncycastle:bcjmail-jdk18on:1.85")
      implementation("org.bouncycastle:bcpkix-jdk18on:1.85")
      implementation("org.bouncycastle:bcutil-jdk18on:1.85")
      // CVE fix for the Tomcat embed line (CVE-2026-118028, ADR-027 idiom): the Boot 4.1.3 BOM
      // manages tomcat-embed-core/el/websocket at 11.0.27, which carries the CRITICAL finding
      // CVE-2026-118028 (fixed in 11.0.29; the Boot-side upgrade is tracked upstream in
      // spring-boot#52970 for 4.1.4, unreleased here). Constrain all three artifacts to the
      // 11.0.29 release so the whole line sits at the same fixed release; drop these constraints
      // in the PR that first consumes a Boot BOM carrying 11.0.29+.
      implementation("org.apache.tomcat.embed:tomcat-embed-core:11.0.29")
      implementation("org.apache.tomcat.embed:tomcat-embed-el:11.0.29")
      implementation("org.apache.tomcat.embed:tomcat-embed-websocket:11.0.29")
    }
}

// The application plugin provides `run` / `bootRun`; the Boot plugin makes
// `bootRun` use the Boot classpath. The main class points at the single Spring
// Boot entry point for this artifact.
application {
    mainClass.set("com.example.agentflow.AgentflowApplication")
}

// Schema migration entry point (S03-01). Runs the Flyway Java API (FlywayMigrate)
// against the database. Connection defaults match the Compose `local` profile
// (POSTGRES_USER/POSTGRES_DB/POSTGRES_PORT/POSTGRES_PASSWORD) so the task works
// against the local Postgres out of the box; override via -Dflyway.* or the
// FLYWAY_* environment variables. The Flyway version on this runtime classpath
// is the BOM-managed one, shared with the application, so the task and the app
// can never diverge on the migration line.
tasks.register<JavaExec>("flywayMigrate") {
    group = "database"
    description = "Applies Flyway database migrations (defaults match the compose local profile)."
    dependsOn(tasks.named("classes"))
    mainClass.set("com.example.agentflow.tooling.FlywayMigrate")
    classpath = sourceSets["main"].runtimeClasspath
    // Connection from the FLYWAY_* environment variables, falling back to the
    // Compose `local` profile defaults so the task runs against the local
    // Postgres out of the box. Override FLYWAY_URL / FLYWAY_USERNAME /
    // FLYWAY_PASSWORD for any other database.
    systemProperty("flyway.url",
        providers.environmentVariable("FLYWAY_URL").orElse("jdbc:postgresql://localhost:5432/agentflow").get())
    systemProperty("flyway.username",
        providers.environmentVariable("FLYWAY_USERNAME").orElse("agentflow").get())
    systemProperty("flyway.password",
        providers.environmentVariable("FLYWAY_PASSWORD").orElse("agentflow-dev").get())
}

// Regenerate the checked-in OpenAPI contract (S03-16). Boots the app on the
// default profile (no database needed), normalizes the generated description and
// writes it to contracts/openapi/openapi.json. Never edit that file by hand:
// the CI compatibility gate compares the running app against this baseline.
tasks.register<JavaExec>("generateOpenApiContract") {
    group = "verification"
    description = "Regenerates the checked-in OpenAPI contract (contracts/openapi/openapi.json)."
    dependsOn(tasks.named("classes"))
    mainClass.set("com.example.agentflow.tooling.OpenApiContractTool")
    classpath = sourceSets["main"].runtimeClasspath
    // Quiet the Spring banner/logs so the normalized JSON is the only thing printed.
    systemProperty("logging.level.root", "WARN")
    systemProperty("logging.level.org.springframework.boot.autoconfigure", "WARN")
    // Bind port (S01-17): default 8080, overridable via -Dopenapi.contract.port for
    // environments where the default is not bindable (e.g. Windows non-privileged ports).
    val contractPort = System.getProperty("openapi.contract.port") ?: "8080"
    args(
        "--output",
        File(rootProject.projectDir, "contracts/openapi/openapi.json").absolutePath,
        "--agentflow.http.port=$contractPort"
    )
}

// Run tests through the JUnit Platform. Explicit rather than relying on plugin
// defaults, so framework selection is self-documenting and robust across
// Gradle / Spring Boot versions.
//
// JUnit version: the Boot 4.1.3 BOM manages JUnit to the 6.0.x line, and
// spring-boot-test (compiled against the JUnit Platform 6.0 Store API) is only
// compatible with it — forcing the JUnit 5 line causes NoSuchMethodError at
// Spring context startup. We keep the BOM-managed JUnit; see CHANGELOG.md.
//
// Test strategy (S02-13): two tiers, both JUnit Platform tests.
//
// `test` is the fast gate - the unit tests plus the module-boundary (S02-08)
// and no-cycles (S02-09) architecture gates - and it is the task the standard
// `check` lifecycle depends on, so a module boundary violation fails
// ./gradlew check on every PR.
//
// `integrationTest` (S03-15) is the full suite: real PostgreSQL/Kafka/Redis
// via Testcontainers instead of H2 (AGENTS.md). It is a separate task, run with
// `./gradlew integrationTest`, so the Docker-backed suite does not slow the fast
// `check` gate. It shares the unit-test classpath (integrationTestImplementation
// extends testImplementation) so the Testcontainers / JUnit dependencies are
// declared once, not duplicated.
tasks.named<Test>("test") {
    // The opt-in real-provider contract test (S09-12) is tagged `real-provider` and excluded
    // from the fast gate, so `./gradlew check` stays free, offline and deterministic — it needs
    // neither an API key nor a network. Run it on demand via `realProviderContractTest`.
    useJUnitPlatform {
        excludeTags("real-provider")
    }
    // Unit/integration split (S14-02): the fast gate must never discover an integration test —
    // a stray `*IT` class in the unit source set would otherwise run (or fail to run) here.
    // Integration tests live in the separate integrationTest source set and run via
    // `./gradlew integrationTest` only.
    filter {
        excludeTestsMatching("*IT")
    }
    // Fail the build (not silently pass) if a future change makes the platform
    // discover zero tests. This caught the silent "0 tests discovered" pass.
    failOnNoDiscoveredTests = true
    // OpenAPI contract gate (S03-16): hand the integration test the path to the
    // checked-in baseline so it can compare the live app against it.
    val contractBaseline = File(rootProject.projectDir, "contracts/openapi/openapi.json")
    systemProperty("openapi.contract.baseline", contractBaseline.absolutePath)
    // Workflow-graph topology fixtures (S05-05 / S05-06): hand the DSL-validator
    // fixtures test the path to the committed topology/valid examples so the
    // structural graph validator is verified against the checked-in fixtures, not
    // only against inline JSON.
    val graphFixtures = File(rootProject.projectDir, "contracts/workflow-graph")
    systemProperty("workflow.graph.fixtures", graphFixtures.absolutePath)
    // Event envelope contract fixtures (S06-13): hand the contract test the path to the committed
    // envelope schema and its producer fixture so the envelope contract is validated against the
    // checked-in schema, not inline JSON. The value is overridable via -Pvent.contract.dir (e.g.
    // an IDE run or a dedicated baseline), otherwise it defaults to the checked-in schema directory.
    // A Gradle project property (not a -D system property) is used on purpose: Gradle forwards
    // -D system properties only up to one dot, so a dotted key like vent.contract.dir would be
    // silently dropped; -P preserves the dotted name. The resolved value is passed to the test
    // JVM as a system property (a plain string, no dots in the key), which the test reads.
    val eventContractDir =
        providers.gradleProperty("vent.contract.dir")
            .orElse(providers.systemProperty("vent.contract.dir"))
            .getOrElse(File(rootProject.projectDir, "contracts/events/json-schema").absolutePath)
    systemProperty("vent.contract.dir", eventContractDir)
}

// The integration-test source set (S03-15). Created explicitly so Gradle makes
// its own configurations; the main output is on the classpath so
// @SpringBootTest-style suites can start the application, and the unit-test
// configurations are inherited so the Testcontainers / JUnit stack is shared.
val integrationTest: SourceSet = sourceSets.create("integrationTest") {
    compileClasspath += sourceSets["main"].output
    runtimeClasspath += sourceSets["main"].output
}
configurations.named("integrationTestImplementation") {
    extendsFrom(configurations["testImplementation"])
}
configurations.named("integrationTestRuntimeOnly") {
    extendsFrom(configurations["testRuntimeOnly"])
}

tasks.register<Test>("integrationTest") {
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    // Unit/integration split (S14-02): the Docker-backed suite never runs the opt-in real-provider
    // contract test, even if a tagged class ever lands in the integration source set — that tag
    // stays opt-in via `realProviderContractTest` (needs OPENAI_API_KEY).
    useJUnitPlatform {
        excludeTags("real-provider")
    }
    // Fail loudly if the suite is ever emptied instead of silently passing.
    failOnNoDiscoveredTests = true
}

// The opt-in real-provider contract smoke test (S09-12). The `real-provider`-tagged
// RealProviderContractTest is excluded from the standard `test` task (and therefore from
// `check`), so the every-PR gate stays free, offline and deterministic; this task runs only that
// tag and only when OPENAI_API_KEY is present, so a manual or scheduled run is explicit and an
// unconfigured environment skips with a clear reason instead of failing. The report is the
// standard JUnit XML / HTML under build/test-results/realProviderContractTest and
// build/reports/tests/realProviderContractTest; see docs/ai/real-provider-contract-test.md.
tasks.register<Test>("realProviderContractTest") {
    group = "verification"
    description = "Runs the opt-in real model provider contract test (needs OPENAI_API_KEY); never part of check."
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("real-provider")
    }
    failOnNoDiscoveredTests = true
    onlyIf("OPENAI_API_KEY is not set") {
        System.getenv("OPENAI_API_KEY")?.isNotBlank() == true
    }
}
