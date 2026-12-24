# Development-bypass audit (S16-09)

> Owner: the whole repository (security audit + CI gate). Governing rule
> (`infra/AGENTS.md:54`): "Default credentials are allowed only in `local` and
> are clearly marked." Governing invariant: invariant 8 (secrets never land in
> Git) and the prod-like deployment contract.
>
> Date: 2026-12-15. Status: the audit is COMPLETE and the mechanical part is
> pinned continuously by the CI gate `scripts/check-dev-bypasses.sh`.

## Purpose and acceptance mapping

Task S16-09 (P0), verbatim:

> ### S16-09 — проверить TODO/FIXME и development bypasses (P0)
> Действия: найти TODO/FIXME, mock auth, permissive CORS, disabled TLS checks и hardcoded credentials; удалить или пометить оставшиеся ограничения отдельными issues.
> Результат: cleanup commit/known limitations.
> Приёмка: нет незапланированных security bypass в prod-like profiles.

Mapping each clause to what landed:

| Clause | Where it is satisfied |
|---|---|
| «найти TODO/FIXME, mock auth, permissive CORS, disabled TLS checks и hardcoded credentials» | The six audit categories below; every finding carries a classification and a byte-verified `file:line` citation. |
| «удалить или пометить оставшиеся ограничения» | Nothing needed deletion: zero unplanned bypasses were found. The remaining local-only items are MARKED in place (Phase-4 comments-only edits, 10 edits in 7 files) and inventoried below. |
| «отдельными issues» | Registration vehicle decided at the gate (D2): plan follow-up tasks + devlog «Registered follow-ups», NOT GitHub issues. This report lists every follow-up descriptively; ids are assigned at registration time by the orchestrator, never guessed here. |
| «Результат: cleanup commit/known limitations» | Cleanup = the Phase-4 markings (listed under «Local-only exception inventory»); known limitations = the «Registered follow-ups» section (one genuine known limitation: the MCP lab, listed there). |
| «Приёмка: нет незапланированных security bypass в prod-like profiles» | **Verdict: MET — zero UNPLANNED-BYPASS findings on the prod-like path** (25 WS1 findings + 52 WS2 inventory entries, every one classified; none is a violation). The acceptance is pinned continuously by the CI gate described below: a regression in any of the four rules fails CI. |

This report feeds the future S16-18 `docs/release-readiness.md`. That document
does not exist yet; this task does NOT create it (see «Honest limits»).

## Scope (decision D1)

**Prod-like path** = the Spring `kubernetes` profile
(`apps/agentflow-app/src/main/resources/application-kubernetes.yml`) + the Helm
chart default render (`infra/helm/agentflow/values.yaml` + `templates/**` +
`values.schema.json`).

**Local surfaces** — audited SEPARATELY and classified as documented local-only
exceptions, never as prod-like findings: `infra/compose/**`, `infra/kind/**`,
`infra/helm/agentflow/values-local.yaml`, `scripts/e2e-*.sh` and the local
smoke harnesses, `docs/load-tests/**`, `docs/demo/**`, the root `.env.example`.
The rule they must satisfy is the `infra/AGENTS.md:54` rule above: nothing in
them is reachable from the prod-like path, and every default is clearly marked.

Unreachability argument (applies to every local-only finding below): the Helm
chart renders ONLY app workloads (per-role Deployments, one ClusterIP Service,
one Ingress, the migration Job, per-role ServiceAccounts, ConfigMap,
NetworkPolicies — `infra/helm/agentflow/values.yaml:139-177`); it renders NO
infrastructure service (PostgreSQL is CloudNativePG, Kafka is Strimzi,
Redis/Garage/Keycloak are sibling charts). `infra/compose/docker-compose.yml`
is consumed exclusively by `docker compose` and the local smoke/e2e scripts —
no Kubernetes manifest or Helm template references it
(`grep -rn "otel-collector" infra/helm/` = zero hits is one instance of the
general check). `values-local.yaml` is the local kind overlay; the e2e/load-test
scripts run against the local compose stack only.

## Method

1. **WS1 sweep — app code and app configuration** (read-only): `apps/agentflow-app/src/**`
   (main/test/integrationTest), `apps/agentflow-mcp-lab/**`, both `build.gradle.kts`
   files, `gradle/libs.versions.toml`, `settings.gradle.kts`. Grep sweeps +
   byte-for-byte reads; every hit classified, every absence grep-proven.
   Result: 25 findings, 0 unplanned bypasses.
2. **WS2 sweep — infra and local surfaces** (read-only): `infra/**`, `scripts/**`,
   `docs/demo/**`, `docs/load-tests/**`, `docs/security/**`, `docs/runbooks/**`,
   root `.env.example`. Same method. Result: 52 inventory entries, 0 unplanned
   bypasses.
3. **Classification** — every finding received exactly one class (table below).
4. **Phase-4 markings** — comments-only local-only marking where a local default
   lacked one, plus comment/reality alignments (10 edits, 7 files; zero behavior
   change; `git diff --check` clean).
5. **Phase-5 gate** — `scripts/check-dev-bypasses.sh` (landed) encodes the
   mechanical part of the audit as four CI rules with a planted-violation
   self-test; wired into `.github/workflows/security.yml` as the
   `dev-bypass-gate` job and documented in `scripts/README.md`
   («check-dev-bypasses.sh (S16-09)», lines 2077-2143).

The audit is a point-in-time grep sweep + classification; the gate pins the
mechanical part continuously (see «Honest limits»).

## Classification schema

Every finding gets exactly one class:

| Class | Meaning | Required evidence |
|---|---|---|
| CLOSED-STRUCTURAL | impossible on the prod-like path by construction (test source set, profile gating, placeholder-only config) | the gating mechanism `file:line` + the pinning test, if any |
| LOCAL-ONLY-DOCUMENTED | exists on a local surface, marked local-only, unreachable from prod-like | the marking comment + the unreachability argument |
| UNPLANNED-BYPASS | a violation | fix in-tree OR register (D2); never silently dropped. **Current count: ZERO.** |
| ABSENT-N/A | the surface does not exist | the grep proving the absence |

## Findings by category

### 1. TODO/FIXME/HACK/XXX markers — verdict: ABSENT-N/A

Zero real review markers exist anywhere in the swept scope.

| Evidence | Class |
|---|---|
| `git grep -nE "TODO\|FIXME"` over tracked files: only prose hits — `.github/PULL_REQUEST_TEMPLATE.md:33` (checklist prose), the gate job's own rule-description comment (`.github/workflows/security.yml:755`) and the plan task text (`AGENTFLOW_ARCHITECTURE_AND_PLAN.md:2612-2613`); zero hits in `apps/`, `infra/`, `scripts/` | ABSENT-N/A |
| `apps/` case-insensitive sweep: 3 hits, ALL false positives — `KafkaProducerProps.java:211` (method name `withAcks`), `CheckpointRedactor.java:19` (the FSSN `xxx-xx-xxxx` shape being redacted), `WorkflowNodeTypeRegistryTest.java:91` (the `"HACKED"` literal in an immutability assertion) | ABSENT-N/A |
| `infra/`/`scripts/`/`docs/` word-boundary sweep: only the ADR template placeholders (`docs/adr/000-template.md:1,57` — instructs replacing `ADR-XXX`) | ABSENT-N/A |
| Gradle files (`build.gradle.kts` ×2, `libs.versions.toml`, `settings.gradle.kts`): zero marker hits | ABSENT-N/A |

The gate's Rule 1 pins this continuously (word-boundary, case-sensitive pattern
over tracked files under `apps/`, `infra/`, `scripts/`; inline allowlist
expected EMPTY — `scripts/check-dev-bypasses.sh:114-122`).

### 2. Mock auth / test principals / permissive chains — verdict: CLOSED-STRUCTURAL

| Finding | Evidence | Class |
|---|---|---|
| The permissive chain lives in the TEST source set, gated `@Profile("test")` — compiled into no production jar (the S04-10 pattern) | `apps/agentflow-app/src/test/java/com/example/agentflow/security/TestOnlySecurityConfiguration.java:25-27` (`@Configuration`, `@Profile("test")`, class), `:32` (`.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())`). Pinning test: `ProductionProfileSecurityTest.java:70` (`containsExactly("securityFilterChain")`), `:72` (`noneMatch(... "permissive")`), `:81-83` (anonymous `/api/v1/workflows` → 401), `:91-93` (`/actuator/health` → 200) | CLOSED-STRUCTURAL |
| On every non-test profile exactly ONE chain exists — the secured JWT chain; `permitAll` covers exactly four entries (health probes + the OpenAPI description); everything else is authenticated + AccessMatrix rules | `apps/agentflow-app/src/main/java/com/example/agentflow/config/SecurityConfiguration.java:285` (`@Profile("!test")`), `:313-318` (the four-entry `permitAll`), `:322-324` (AccessMatrix rules), `:329` (`anyRequest().authenticated()`). Pinning tests: `ProductionProfileSecurityTest` (above) + `SecurityFilterChainTest.java:95` (`@ActiveProfiles("secured-test")`), `:406` (401), `:479` (403) | CLOSED-STRUCTURAL |
| CSRF disabled on the secured chain — the API is a stateless OAuth 2.0 Resource Server (bearer JWT only), no cookie/session ambient credentials, so no CSRF surface exists | `SecurityConfiguration.java:297` (`http.csrf(AbstractHttpConfigurer::disable)`), `:331` (`oauth2ResourceServer`) | CLOSED-STRUCTURAL |
| No other profile-gated security behavior in main; no mock principals; no other filters/chains | `git grep -n "@Profile" -- apps/agentflow-app/src/main` → exactly 2 hits (`SecurityConfiguration.java:131`, `:285`); `git grep -n "@WithMockUser"` → zero hits; the only registered filter is `CorrelationIdFilter.java:32` (MDC correlation, not auth) | ABSENT-N/A |
| Tenant resolution is fail-closed on EVERY profile — tenant comes only from the verified JWT claim; unknown/non-ACTIVE tenant and absent authentication all throw the identical 401; no dev-mode/default-tenant fallback anywhere | `TenantContextResolver.java:108` (`extract(jwt).orElseThrow`), `:161-168` (status re-check, single `NO_TENANT_MESSAGE` 401), `:172` (principal type check) | CLOSED-STRUCTURAL |
| The rate-limit anonymous pass-through is unreachable on prod-like: none of the four throttled bindings overlaps the secured chain's `permitAll` list, so an anonymous request to a throttled endpoint is rejected 401 BEFORE the interceptor runs | `RateLimitInterceptor.java:70-73` (the `tenant == null` branch, comment: permissive test-profile path only), `RateLimitConfiguration.java:104-105`, `EndpointGroupResolver.java:49,56,59,63-64` (the four bindings) | CLOSED-STRUCTURAL |
| Test-source-set permissive fixtures (bulk): 17 `@ActiveProfiles` hits, all test/integrationTest source sets; `permitAll()` appears exactly once in test code (the row above); zero permissive TLS patterns in integrationTest | `git grep -n "permitAll()" -- src/test src/integrationTest` → 1 hit; `git grep -nE "permitAll\|trustAll\|TrustAll\|sslmode=disable\|verify=false\|insecure" -- src/integrationTest` → zero hits | CLOSED-STRUCTURAL |

### 3. CORS surfaces — verdict: ABSENT-N/A

Zero CORS configuration anywhere in scope.

| Evidence | Class |
|---|---|
| `git grep -nEi "cors\|CrossOrigin\|allowedOrigin" -- apps/agentflow-app/src/main apps/agentflow-mcp-lab <both build.gradle.kts>` → zero hits | ABSENT-N/A |
| The only `cors` hits repo-side are S3 IAM action names in the credential-scope test: `StorageCredentialsSecurityTest.java:282-283` (`putbucketcors`, `getbucketcors`) | ABSENT-N/A |

The gate's Rule 2 pins `@CrossOrigin` and allowed-origins assignments in both
`src/main` trees (`scripts/check-dev-bypasses.sh:128-132`).

### 4. Disabled TLS checks — prod-like verdict: ABSENT-N/A; local findings: LOCAL-ONLY-DOCUMENTED (marked, D4)

**Prod-like path: zero disabled-TLS patterns.** Every TLS hit in the app is
strict verification:

| Evidence | Class |
|---|---|
| `git grep -nEi "TrustAll\|X509TrustManager\|checkClientTrusted\|checkServerTrusted\|HostnameVerifier\|sslmode\|verify=false\|insecure\|trustAll" -- apps/` → 6 hits, ALL strict `sslmode=verify-full`: `DatabaseConfiguration.java:118` + `:141` (the JDBC TLS query is composed with the mounted CA), `DatabaseTlsProps.java:11` (the driver property contract), `application-kubernetes.yml:104` (the kubernetes profile turns DB TLS ON by default — `:102-109`), `DatabaseConfigurationTest.java:384-385` (they pin the composed URL) | ABSENT-N/A |
| No TrustAll manager, no empty trust check, no all-permitting HostnameVerifier, no `sslmode=disable`, no `verify=false` in Java or in any shipped profile | ABSENT-N/A |

**Local surface (the complete weak-TLS list — exhaustive sweep
`grep -rnE "sslmode=disable\|insecure: *true\|verify *= *false\|verify=false\|skip[-_]tls\|tls[-_]verify" infra/ scripts/` returns exactly these four points):**

| Finding | Marking | Reachability | Class |
|---|---|---|---|
| postgres-exporter datasource URI with `sslmode=disable` (S13-23) — `infra/compose/docker-compose.yml:603` | Phase-4 local-only marking above it: `:600-602` ("Local-only: the exporter reaches the local PostgreSQL over the internal compose network with TLS off; the Kubernetes deployment never consumes this compose file.") | compose-only; the Kubernetes monitoring path verifies the CNPG server certificate with `sslmode=verify-full` (`infra/helm/agentflow/values.yaml:249-250`, `:260-268`) | LOCAL-ONLY-DOCUMENTED |
| otel-collector `insecure: true` ×3 — the local observability stack's OTLP exporters: `collector.yaml:84` (loki, endpoint `:80`), `:94` (tempo, endpoint `:90`), `:104` (lgtm, endpoint `:100`) | Phase-4 local-only marking above each: `:82-83`, `:92-93`, `:102-103` ("Local-only plaintext: the endpoint is a loopback service on the local compose network; the Kubernetes path never mounts this collector file.") | compose-only; `grep -rn "otel-collector" infra/helm/` = zero hits — the Helm chart never mounts this file | LOCAL-ONLY-DOCUMENTED |

Zero `verify=false` / `skip-tls` / trust-all hits anywhere in `infra/` or
`scripts/` (same sweep).

### 5. Hardcoded credentials — prod-like verdict: CLOSED-STRUCTURAL; local defaults: LOCAL-ONLY-DOCUMENTED (marked)

**Prod-like path: no literal credential anywhere.**

| Finding | Evidence | Class |
|---|---|---|
| `application-kubernetes.yml`: every credential-shaped value is an `${ENV}` reference — `AGENTFLOW_REDIS_PASSWORD` with NO default (`:15`), `AGENTFLOW_DB_PASSWORD` with an intentionally EMPTY default (`:22`, comment `:16-20`), `AGENTFLOW_KEYCLOAK_ISSUER_URI` with NO default (`:35`), the Kafka truststore password (integrity material for the public CA, empty default, `:64`) | `application-kubernetes.yml:11-15,16-22,30-35,64` | CLOSED-STRUCTURAL |
| The empty `AGENTFLOW_DB_PASSWORD:` default is fail-loud in code: with `agentflow.database.enabled=true` a blank password aborts startup with a typed message naming the variable — never a silent connect without auth | `DatabaseConfiguration.java:86-90` | CLOSED-STRUCTURAL |
| Base-profile placeholder issuer default is a non-production placeholder, overridden fail-loud (no default) in the kubernetes profile; even a leaked placeholder would fail the issuer-claim validation closed | `application.yml:96-99` (comment: "MUST be overridden for a real deployment"), `application-kubernetes.yml:35`, `SecurityConfiguration.java:141` (`JwtIssuerValidator`) | CLOSED-STRUCTURAL |
| Helm: ZERO plaintext credential values — per-role `secretRefs` name-only (`values.yaml:56-59` "Only the Secret name — never a value — ever appears in a values file"; all roles `secretRefs: []` at `:65`, `:77`, `:88`), PostgreSQL `caSecretRef` (`:268`), Kafka name-only secret refs (`:307-318`), migration `secretRef` absent by default and fail-loud when absent (`:371-375`, `:384-388`); the schema accepts name-only strings only (`values.schema.json:5`, `:427`, `:433`, `:439` each "Never a value.") | as cited | CLOSED-STRUCTURAL |
| `scripts/bootstrap-roles.sh:154` GENERATES the runtime password (`secrets.token_urlsafe(32)`); it never rides argv/stdout, the manifest is chmod 0600, the env var is unset after use | verified byte-for-byte | CLOSED-STRUCTURAL |
| Realm JSONs (compose + Helm copies, byte-identical): the client secret is the `${AGENTFLOW_SERVICE_CLIENT_SECRET}` placeholder resolved from the container env at import time; the single realm user is the service account with ZERO credential entries | `infra/compose/keycloak/realm-agentflow.json:238` and `infra/helm/keycloak/realm/realm-agentflow.json:238`; `infra/kafka/users/agentflow-api.yaml:23` ("No password in this manifest: the User Operator generates the SCRAM credentials into the Secret") | CLOSED-STRUCTURAL |
| Test-source-set credential fixtures (throwaway passwords, canaries): test classpath only, never in the production jar; the canaries exist to prove secrets never leak into logs/metrics | e.g. `KeycloakRealmFixture.java:66` | CLOSED-STRUCTURAL |
| The `flywayMigrate` Gradle task carries hardcoded LOCAL compose defaults — a build-time developer tooling task, not app runtime config, documented as matching the Compose `local` profile with `FLYWAY_*` env overrides | `apps/agentflow-app/build.gradle.kts:231-236`, comments `:214-220` and `:227-230` | LOCAL-ONLY-DOCUMENTED |
| `application-local.yml` local-only defaults (Redis/DB passwords, localhost issuer, Kafka/Garage/OTLP endpoints, DB TLS off): the `local` profile is never active on the prod-like path; every entry is env-overridable and documented local-only | `application-local.yml:33,39,57,67,86,110,161` | LOCAL-ONLY-DOCUMENTED |
| `application-test.yml` ships a placeholder issuer — activated only by the `test` profile | `application-test.yml:3,25` | CLOSED-STRUCTURAL |
| Dependency level: no `latest`/SNAPSHOT/dynamic versions (`libs.versions.toml` grep = zero hits); all test libraries under `testImplementation`/`testRuntimeOnly` (`build.gradle.kts:145-178`); CVE-fixed transitive constraints block (`:186-188`) | as cited | ABSENT-N/A |

The local defaults enumerated in the inventory below are all marked; the gate's
Rules 3 and 4 pin the marking (compose) and the name-only shape (Helm values).

### 6. Repo-specific checks — verdict: CLOSED-STRUCTURAL (+ the demo/local account inventory, LOCAL-ONLY-DOCUMENTED)

| Finding | Evidence | Class |
|---|---|---|
| Actuator exposure is exactly health + info + prometheus (no env/configprops/beans/mappings/loggers/dumps); `/actuator/prometheus` is deliberately NOT permitAll — an anonymous scrape gets 401 via the default-deny chain | `application.yml:272-283` (comment `:277-278`: "It is deliberately NOT permitAll-ed"), `SecurityConfiguration.java:329`; pinning test `PrometheusMetricsEndpointTest.java:61,106,116` (anonymous scrape → 401) | CLOSED-STRUCTURAL |
| Fake AI provider: test-classpath-only AND property-gated (`matchIfMissing = false` on both real adapters); no shipped profile sets `agentflow.ai.provider`; the kubernetes profile cannot enable the fake | `FakeModelConfiguration.java:17-19,40`, `OpenAiChatModelConfiguration.java:49-53`, `OpenAiEmbeddingModelConfiguration.java:59-63` | CLOSED-STRUCTURAL |
| Kafka PLAINTEXT app-level default in the kubernetes profile (`:59`) is the documented development posture; on the prod-like path (chart default render) Kafka is not wired at all (`values.yaml:304` `enabled: false`), and the Kafka-enabled render is contract-gated: `scripts/check-helm-kafka.sh` pins SASL_SSL + SCRAM-SHA-512 renders (header `:11`, `:22`, `:40`; PLAINTEXT refused at `:113-117`; expected-key check at `:201-206`) | `application-kubernetes.yml:47-49` ("The PLAINTEXT default here is the development posture ... checked by scripts/check-helm-kafka.sh"), `:59` | CLOSED-STRUCTURAL (deployment contract) |
| Swagger UI: base-enabled for local exploration, DISABLED in the kubernetes profile; the OpenAPI description stays permitAll by explicit design and is not a write surface | `application.yml:374-382`, `application-kubernetes.yml:165-169`, `SecurityConfiguration.java:317` | CLOSED-STRUCTURAL |
| Demo/local account inventory: test users carry fixed documented UUIDs + a throwaway password from the git-ignored local `.env`; demo docs carry placeholders only; k6 tokens are minted at runtime from the local Keycloak only | `docs/security/test-users.md:12-13` ("local-development scaffolding, never production accounts"), `:53`; `docs/demo/test-accounts.md`; `docs/load-tests/README.md` + `create-run-status.k6.js` (env token only) | LOCAL-ONLY-DOCUMENTED |
| The scrape-token file is git-ignored and minted locally; the Prometheus scrape config never inlines it | `.gitignore:49`; `infra/observability/prometheus/prometheus.yml:65-66` ("Never inline the token in this file: it must not land in Git"); compose marking `docker-compose.yml:671-676` | LOCAL-ONLY-DOCUMENTED |
| Tracing sampling probability 1.0 is not overridden by the kubernetes profile — volume/perf concern only, zero security impact | `application.yml:327-330` (comment: "the kubernetes profile can lower this when the volume demands it") | observation, no action |

## Prod-like verdict per category

| Category | Verdict |
|---|---|
| 1. Review markers | ABSENT-N/A — zero real markers; pinned by gate Rule 1 |
| 2. Mock auth / permissive chains | CLOSED-STRUCTURAL — one secured chain on every non-test profile; fail-closed tenant resolution; pinning tests |
| 3. CORS | ABSENT-N/A — surface absent; pinned by gate Rule 2 |
| 4. Disabled TLS checks | ABSENT-N/A on the prod-like path (strict `sslmode=verify-full` everywhere); the four local weak-TLS points are marked LOCAL-ONLY-DOCUMENTED |
| 5. Hardcoded credentials | CLOSED-STRUCTURAL — `${ENV}`-only prod config (fail-loud), name-only Helm refs, generated passwords, placeholder-only realms; local defaults marked |
| 6. Repo-specific | CLOSED-STRUCTURAL — actuator behind default-deny, fake provider excluded from prod-like, Kafka posture contract-gated, Swagger UI off in kubernetes; demo accounts marked local-only |

**UNPLANNED-BYPASS count: ZERO.** The acceptance criterion
«нет незапланированных security bypass в prod-like profiles» is met, and the
gate keeps it met: any future regression in these categories fails CI.

## Local-only exception inventory

Every entry below is LOCAL-ONLY-DOCUMENTED: it exists on a local surface, it
carries an explicit local-only marking, and it is unreachable from the
prod-like path (the unreachability argument in «Scope»). The inventory
documents that local defaults exist BY DESIGN (`infra/AGENTS.md:54`: defaults
allowed only in `local` and clearly marked) — the audit verifies the marking;
it does not remove local convenience. Credential entries are referenced by
variable name + `file:line` only; no credential value is reproduced here.

### Compose defaults (`infra/compose/docker-compose.yml`)

File-level rule: header `:25-26` ("Secrets are never committed. Defaults below
are local-only and clearly marked; override them through a local `.env`
(git-ignored).").

| Entry | Marking | Class |
|---|---|---|
| `POSTGRES_USER` / `POSTGRES_DB` (username / db name — not credential material) `:52`, `:54`; port default `:56` | per-entry `:51` + header | LOCAL-ONLY-DOCUMENTED |
| `POSTGRES_PASSWORD:-<marked local default>` `:53` | per-entry `:51` + header | LOCAL-ONLY-DOCUMENTED |
| `GARAGE_DEFAULT_ACCESS_KEY` `:134`, `GARAGE_DEFAULT_SECRET_KEY` `:135` (64-char lowercase-hex default), `GARAGE_RPC_SECRET` `:137` (intra-node RPC, comment `:136`; the config file confirms env injection — `infra/compose/garage/garage.toml:4-5`) | per-entry `:128-132` + header | LOCAL-ONLY-DOCUMENTED |
| `KEYCLOAK_ADMIN` / `KEYCLOAK_ADMIN_PASSWORD` `:332`, `:333` | per-entry `:331` + service header `:318-319` ("Local-only defaults; production (Kubernetes) must set the admin password from a Secret.") + header | LOCAL-ONLY-DOCUMENTED |
| `AGENTFLOW_SERVICE_CLIENT_SECRET` (m2m client secret) `:339` | per-entry `:334-338` ("the default below is local-only and clearly not a production secret") + header | LOCAL-ONLY-DOCUMENTED |
| `GF_SECURITY_ADMIN_PASSWORD` (Grafana admin; interpolated from `GF_ADMIN_PASSWORD`) `:441` | per-entry `:439-440` + header | LOCAL-ONLY-DOCUMENTED |
| postgres-exporter `DATA_SOURCE_USER` / `DATA_SOURCE_PASS` `:597`, `:598` | per-entry `:586-587` + `:593-595` | LOCAL-ONLY-DOCUMENTED |
| postgres-exporter datasource URI `sslmode=disable` `:603` | Phase-4 marking `:600-602` (see category 4) | LOCAL-ONLY-DOCUMENTED |
| `KAFKA_CLUSTER_ID` `:176` — REQUIRED, NO default (`${VAR:?...}`): compose fails fast without it | fail-loud by construction | CLOSED-STRUCTURAL |
| Redis no-auth posture `:81-83` ("No auth on the trusted local network; production (Kubernetes) must enable `requirepass` from a Secret") | marked | LOCAL-ONLY-DOCUMENTED |
| Kafka plaintext JMX `:194-196` + EXTERNAL listener loopback-only `:201-203` ("PLAINTEXT local-dev posture, never published on 0.0.0.0"); the Kubernetes/Strimzi path is SASL_SSL + SCRAM-SHA-512 only (`values.yaml:307-318`; schema pins both — `values.schema.json:406-416`) | marked | LOCAL-ONLY-DOCUMENTED |
| Keycloak `user: "0"` (runs as root) `:325-329` ("Local-dev only: run as root. ... Drop privileges in production via a non-root Kubernetes SecurityContext.") | marked | LOCAL-ONLY-DOCUMENTED |

### Scripts and harnesses

| Entry | Marking | Class |
|---|---|---|
| `scripts/smoke-resources.sh:378` + `scripts/smoke-shutdown.sh:210` — the worker `docker run` carries the compose local DB password default (`SPRING_DATASOURCE_PASSWORD`) | Phase-4 markings `smoke-resources.sh:368-370` / `smoke-shutdown.sh:201-203` ("Local-only smoke stack: ... never reuse them outside local dev."); same command carries `SPRING_PROFILES_ACTIVE=local` (`:375` / `:207`) | LOCAL-ONLY-DOCUMENTED |
| `scripts/mint-scrape-token.sh:39` — same local m2m default as compose (`CLIENT_SECRET`) | `:37-38` + header `:14`; the token file itself is git-ignored (`.gitignore:49`), WARNING block `:26` | LOCAL-ONLY-DOCUMENTED |
| `scripts/create-test-users.py:48-49` — admin defaults matching compose `:332-333` | `:26` ("local only; matches the Compose default"); test password required, never printed (`:33`) | LOCAL-ONLY-DOCUMENTED |
| `scripts/get-user-token.py` — password from the env only, aborts with guidance when unset; local-only URL guard | `:22` ("REQUIRED — never stored in Git"), `:25`, `:116-120` | CLOSED-STRUCTURAL (fail-loud + local guard) |
| `scripts/get-service-token.sh:77-80` — secret required, dies when empty; never printed | `:9` ("never printed, never echoed, never logged") | CLOSED-STRUCTURAL (fail-loud) |
| e2e scripts (`scripts/e2e-*.sh`) — tokens acquired at runtime via `get-user-token.py`; password parsed from the git-ignored root `.env`, never sourced, never printed; zero literal credentials | per-script headers + inline comments | LOCAL-ONLY-DOCUMENTED |
| `scripts/check-helm-*.sh` / `check-kafka-*.sh` — planted credential-shaped literals in the gate self-test fixtures (synthetic violations proving the gates go RED) | self-test material by design | CLOSED-STRUCTURAL |

### Env templates, realms, docs

| Entry | Marking | Class |
|---|---|---|
| Root `.env.example` — `CHANGEME` placeholders for every credential-shaped key (`AGENTFLOW_DB_PASSWORD` `:35`, `AGENTFLOW_REDIS_PASSWORD` `:47`, `KEYCLOAK_TEST_PASSWORD` `:90`, `AGENTFLOW_SERVICE_CLIENT_SECRET` `:99`, storage keys `:134-135`, `OPENAI_API_KEY` `:158`); the ONE non-placeholder pair is the marked local Keycloak admin default `KEYCLOAK_ADMIN` / `KEYCLOAK_ADMIN_PASSWORD` `:86-87` | header `:5-7` ("placeholders (CHANGEME), non-secret localhost defaults, and the clearly marked local-dev Keycloak admin default further below — never a real secret"); per-key `:85`; gated by `scripts/check-helm-secrets.sh:132-134` (allowlist with rationale: "compose-file keycloak admin password (clearly marked as local-only in the file)") | LOCAL-ONLY-DOCUMENTED |
| `infra/compose/.env.example` — DOES NOT EXIST (only the git-ignored `infra/compose/.env`, untracked; `.gitignore:29-31`); the contract is documented in `infra/compose/README.md` + root `.env.example:57-70` (cluster-id recipe) | n/a | ABSENT-N/A |
| Realm JSONs (both byte-identical copies) — placeholder-only secret, zero credential entries for the single realm user | `:238` in both copies (see category 5) | CLOSED-STRUCTURAL |
| `docs/security/test-users.md`, `docs/demo/test-accounts.md`, `docs/demo/README.md`, `docs/load-tests/**` — documented local scaffolding; passwords only from the git-ignored `.env`; short-lived local-minted tokens | `test-users.md:12-13,53`; per-file framing quotes above | LOCAL-ONLY-DOCUMENTED |
| `docs/runbooks/local-auth.md:86` — quotes the already-published compose local defaults with the rotate framing ("Rotate them in your own `.env` ... never commit the real `.env`") | marked (rotate framing) | LOCAL-ONLY-DOCUMENTED |
| Helm local overlay `infra/helm/agentflow/values-local.yaml` — whole file marked local; ingress disabled; Secret example uses an angle-bracket placeholder; demo tenant UUID marked "a local-skeleton placeholder" | header `:1`, `:20`, `:41`, `:164-171` | LOCAL-ONLY-DOCUMENTED |

## The gate (landed)

`scripts/check-dev-bypasses.sh` (528 lines; bash + git + grep only — no live
stack, no Gradle, no network) pins the acceptance criterion continuously. It
encodes the audit's classification mechanically; its header documents the rule
it enforces (the `infra/AGENTS.md` marking rule) and the prod-like scope (D1).

| Rule | What it checks | Gate location |
|---|---|---|
| 1 — Review markers | word-boundary, case-sensitive `TODO`/`FIXME`/`HACK`/`XXX` over every tracked file under `apps/`, `infra/`, `scripts/` (`git ls-files` scope); inline allowlist expected EMPTY (entry = file + rationale) | `:114-122` (pattern + allowlist), `:166-200` (scan) |
| 2 — Bypass shapes in production code | over both `src/main` trees: custom trust managers, `HostnameVerifier`, `@CrossOrigin`, allowed-origins assignment, `sslmode=disable`, `verify=false`/`verify_false`, `skip-tls`/`skip_tls`, mock/test/fake principals; comment lines are skipped so javadoc prose cannot trip the patterns | `:124-133` (patterns), `:202-240` (scan) |
| 3 — Compose credential defaults | every credential-shaped `${VAR:-default}` in `infra/compose/docker-compose.yml` (var matching PASSWORD/SECRET/TOKEN/ACCESS_KEY/PRIVATE_KEY; usernames/db names/ports out of scope; `${VAR:?required}` never matched) must carry a comment containing `local` (case-insensitive) within 14 lines above | `:135-141` (constants), `:242-294` (scan) |
| 4 — Helm values literals | `infra/helm/**/values*.yaml`: credential-shaped keys carry only name-only references, empties, placeholders or k8s booleans; the known local-default literals never appear as VALUES; complements the full-render scan of `scripts/check-helm-secrets.sh` (S15-09) and never duplicates it | `:143-152` (constants), `:296-364` (scan) |

**Self-test:** the normal run plants one synthetic violation per rule in a
scratch dir under the system temp dir (NEVER in the real tree; removed by an
EXIT trap) and asserts each rule detects it — "a gate that cannot fail is not a
gate" (`:372-512`). `--self-test` runs the planting proof on its own and then
re-asserts the real tree is GREEN.

**Wiring:** the `dev-bypass-gate` job in `.github/workflows/security.yml:744-770`
(read-only over the checkout; no `${{ github.event.* }}` input reaches a
run); the operator-facing section is `scripts/README.md:2077-2143`.

**Exit codes** (gate header `:59-61`): `0` — all rules pass (and the self-test
detects every planting); `1` — a violation, or a self-test expectation failed;
`2` — a usage error or a missing tool/scope.

**Verification record (2026-12-15):** the orchestrator's re-verification ran
the landed gate with real exit codes — normal run EXIT=0 (rules GREEN over
1101/549/1/5 files, 0 hits; 4/4 planted violations DETECTED), `--self-test`
EXIT=0, `bash -n` EXIT=0, `actionlint` EXIT=0. This report's drafting session
re-ran the normal mode: EXIT=0, "DEV-BYPASS AUDIT GATE: PASS — rules 1-4 green
over the real tree; every planted violation detected". The audit plan's
execution log
(`docs/superpowers/plans/2026-12-15-s16-09-dev-bypass-audit.md`) records the
same numbers.
An independent fresh-eyes review of the landed change set (2026-12-15) re-ran
the gate (EXIT=0 twice), re-derived the mechanical core with its own greps and
spot-checked 22 citations; verdict PASS_WITH_NOTES — its two report-level
findings were applied here (the category-4 hit count corrected to the verified
6, the category-1 enumeration completed) and its gate-hardening note was
registered as a follow-up candidate (see «Registered follow-ups»).

## Registered follow-ups (descriptive; ids assigned at registration time)

Per decision D2 these register as plan follow-up tasks + the devlog
«Registered follow-ups» — NOT GitHub issues. Ids are assigned at registration
time; this section lists the items only.

**Known limitations (the task's «known limitations» half):**

1. **agentflow-mcp-lab serves `/mcp` without authentication by design.** The
   lab is the ADR-019 isolated demo (`docs/adr/ADR-019-mcp-streamable-http-transport.md`):
   a read-only fixture tool (`ticket_lookup`) over an in-memory dataset, zero
   credentials to leak — no Spring Security dependency, no JDBC, no Flyway, no
   datasource (`apps/agentflow-mcp-lab/build.gradle.kts:7` "isolation by
   absence, so a credential can never leak in through";
   `McpLabApplication.java:14-16`; `application.yml:4-5` "it must never see the
   business database"). It is NOT part of the prod-like deployment: no Helm
   chart or infra manifest references it anywhere (`git ls-files infra/helm |
   grep -iE "mcp|lab"` = zero hits), and it runs only via
   `./gradlew :apps:agentflow-mcp-lab:bootRun` (local/demo). **Limitation:**
   if the lab is ever deployed beyond local/demo surfaces, it must carry
   authentication or an explicit limitation note.

**Optional follow-up candidates (not blocking, not registered yet):**

2. **DocumentStatusController coverage in the AccessMatrix.** `GET
   /api/v1/documents/{documentId}` (`DocumentStatusController.java:37,70`) has
   no AccessMatrix rule, so it falls through to the default
   `anyRequest().authenticated()` rule (`SecurityConfiguration.java:329`): any
   valid token can read it without a specific permission. Still fully
   authenticated + tenant-scoped at the repository layer — not a bypass; a
   matrix-coverage nuance. Candidate: add the endpoint to the AccessMatrix.
3. **Helm default-render image tag.** `infra/helm/agentflow/values.yaml:26-30`:
   the comment says the tag "is pinned at the release tag / digest", yet the
   default render carries `tag: "local"` (the local render fixture is
   `values-local.yaml`). Deployment hygiene, not a security bypass: candidate
   for pinning the default tag at release time.
4. **Non-empty scope assertion in the gate.** Rules 1/2/4 of
   `scripts/check-dev-bypasses.sh` enumerate their scope via `git ls-files` but
   never assert the checked-file count is greater than zero: a future broken
   pathspec could silently zero a rule while the planted self-test (which feeds
   fixtures via explicit paths) still passes. Mitigation today: every run prints
   the per-rule file counts (a zero scope would be visible in the CI logs) and
   rule 3 dies on a missing compose file. Candidate: assert a non-empty scope
   per rule (or a minimum expected count).

**Resolved during this task (listed for traceability, NOT re-registered):**

- The kubernetes-profile DB-password comment vs the empty default (WS1 FU-1):
  comment aligned with reality in Phase 4 (`application-kubernetes.yml:16-22`;
  the fail-loud behavior was already correct — `DatabaseConfiguration.java:86-90`).
- Helm Kafka SASL_SSL render confirmation (WS1 FU-2): pinned by
  `scripts/check-helm-kafka.sh` — default render carries zero Kafka wiring
  (header `:15`), the Kafka-enabled render pins SASL_SSL + SCRAM-SHA-512
  (header `:22`, expected keys `:201-206`), PLAINTEXT is refused by the schema
  (`:113-117`) and by the checker's self-test (header `:40`).
- The stale jose4j comment in `apps/agentflow-app/build.gradle.kts` (WS1 FU-4):
  replaced in Phase 4 — the tests use the transitive Nimbus library
  (`:75-78`, `:145-148`).
- The smoke-harness markings + wording alignments (WS2 marking candidates):
  landed in Phase 4 — `smoke-resources.sh:368-370`, `smoke-shutdown.sh:201-203`,
  `.env.example:5-7` header, compose scrape-token comment `:671-676`,
  postgres-exporter marking `:600-602`, collector markings `:82-83`/`:92-93`/`:102-103`.

**Context only (named, never absorbed, never re-registered):** the S16-08
registered limitations (the live Argo CD pass, the in-cluster embedding
provider, the GitOps pin bumps) and the open sibling follow-ups S16-23…S16-26.

## Re-audit procedure

**How to re-run the mechanical check** (from the repo root, any shell):

```bash
bash scripts/check-dev-bypasses.sh              # all four rules GREEN on the real tree
bash scripts/check-dev-bypasses.sh --self-test  # planting proof + real-tree re-assertion
```

The CI job `dev-bypass-gate` (`.github/workflows/security.yml:744-770`) runs
the normal mode on every pull request and push to `main`; a RED run fails the
pipeline with `file:line` + the rule + a one-line remediation hint per
violation.

**When to re-audit:** the gate fires automatically on every change, so a full
manual re-audit is needed when the SURFACE changes, not the content — a new
module, profile, deployment target, Helm chart or local harness; after any
change to the compose file, the Helm values/schema, the security
configuration or the gate script itself; and before a release gate (the
S16-18 release-readiness pass consumes this report).

**How allowlist entries are added:** each rule's inline allowlist
(`RULE1_ALLOWLIST` … `RULE4_ALLOWLIST`, `scripts/check-dev-bypasses.sh:122,133,141,152`)
is EXPECTED EMPTY. An entry is a deliberate decision: file (or var) + a
rationale comment, reviewed like any contract change. Weakening a pattern to
make the audit pass is forbidden — the fix is the entry with a rationale, or
the code change. The sibling gates' precedent applies: a false-positive
allowlist entry documents WHY the hit is not a violation.

## Honest limits

- The audit is a **point-in-time grep sweep + classification**; the gate pins
  the mechanical part continuously, but the classification itself is a snapshot
  of 2026-12-15.
- **Semantic/logic bypasses are outside grep's reach.** They are covered by the
  security test tier — `ProductionProfileSecurityTest`, the cross-tenant
  integration tests, the S16-05 work — which this task REFERENCES but does not
  re-run (no Java change landed; if a sweep had surfaced one, the orchestrator
  would decide whether a targeted test run joins the final verification).
- **No live stack run is needed:** every category is statically verifiable. A
  finding that would require a runtime proof is registered as a follow-up (D2),
  never fudged into a PASS.
- The local-only inventory documents that local defaults exist BY DESIGN
  (`infra/AGENTS.md:54`): the audit verifies the marking; it does not remove
  local convenience.
- `docs/release-readiness.md` (S16-18) does not exist yet; this report feeds it
  but does not create it.
- The S16-08 registered limitations stay registered there; this audit names
  them as context only.

## Correction (S16-32, 2026-12-23)

The candidate-2 claim above was incorrect at writing time — the rule existed
since `6b0568d` (2026-12-11, S16-02) and was present at the audit commit
`d6fb4e1`; verified fresh by S16-32 (`AccessMatrix.java:106`;
`SecurityFilterChainTest:542`). The original candidate text is preserved
verbatim above; this note corrects the claim, not the record.
