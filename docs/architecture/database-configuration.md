# Database Configuration — PostgreSQL DataSource & Connection Pool — AgentFlow

> **Status:** Accepted
> **Owner:** engineering (cross-cutting — the DataSource is the single source of truth for
> persistence; every module reaches it only through its owning module's repository)
> **Task:** `S03-18`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 3, `S03-18`) ·
> `docs/architecture/database-conventions.md` (schema conventions) ·
> `docs/architecture/database-migrations.md` (migrations) · root `AGENTS.md`
> (invariants 1, 8, 10) · `ADR-009` (single persistence approach) ·
> `ADR-028` (PostgreSQL in Kubernetes)
> **Purpose:** the single, typed contract for the PostgreSQL DataSource and its
> connection pool — how the host/port/name/username are bound, how the password is
> supplied, the pool limits and the connection budget, and the Compose / Testcontainers /
> Kubernetes endpoint distinction.

---

## Why this document

The schema is built from scratch in Sprint 3 and every later module reaches the
database through repositories. Before S03-18 the DataSource was wired by the
generic `DataSourceAutoConfiguration` with `spring.datasource.*` keys and no typed
contract: the host was a raw string, the pool was Boot's default, and there was
no single place that said *what the pool budget is* or *why a missing value
fails the boot*. This document fixes that contract — one typed config, one
password rule, one budget calculation, one environment distinction. It is the
single source of truth; the profiles and the code are the implementation.

---

## The contract

### Shape

The typed contract is split into top-level records under `config/props/` —
`DatabaseProps` (host/port/name/username/timeouts), `DatabasePoolProps` (the pool limits) and
`DatabaseTlsProps` (TLS verification) — aggregated by the root `AgentFlowProperties` record.
`AgentFlowProperties` is the single `agentflow.*` binding holder (`@ConfigurationProperties(
prefix = "agentflow")`); the props records are its components, bound through its nested binding —
they carry `@Validated` but no `@ConfigurationProperties` of their own and are not separate
bindings. Every component carries `@DefaultValue` so a missing group falls back to its defaults,
and the required database components are validated at startup and fail boot explicitly.

### Identity

| Key | Bound from (profile → env) | Required | Default | Notes |
|---|---|---|---|---|
| `agentflow.database.enabled` | profile (base / local / kubernetes) | no | `false` | Opt-in. `true` wires the pool; `false` boots with no database |
| `agentflow.database.host` | profile → `AGENTFLOW_DB_HOST` | **yes, when enabled** | `null` (unset) | Never a localhost default — local/kubernetes profiles set it explicitly |
| `agentflow.database.port` | profile → `AGENTFLOW_DB_PORT` | no | `5432` | Bounded to the TCP port range (1–65535) |
| `agentflow.database.name` | profile → `AGENTFLOW_DB_NAME` | **yes, when enabled** | `null` (unset) | The database (schema) name |
| `agentflow.database.username` | profile → `AGENTFLOW_DB_USERNAME` | **yes, when enabled** | `null` (unset) | The database user |
| `spring.datasource.password` | profile → `AGENTFLOW_DB_PASSWORD` | **yes, when enabled** | `${AGENTFLOW_DB_PASSWORD:}` | Never a typed field — see below |
| `agentflow.database.connect-timeout-seconds` | profile | no | `10` | JDBC-driver `connectTimeout`; bounded ≥ 1 |
| `agentflow.database.pool.max-size` | profile | no | `10` | Maximum connections in the pool |
| `agentflow.database.pool.min-idle` | profile | no | `2` | Minimum idle connections |
| `agentflow.database.pool.max-lifetime-seconds` | profile | no | `1800` | Max connection lifetime; must exceed the validation timeout |
| `agentflow.database.pool.connection-timeout-seconds` | profile | no | `30` | Max time to wait for an available connection |
| `agentflow.database.pool.validation-timeout-seconds` | profile | no | `5` | Max time for a borrow-validation check |

### The password rule

The password is **never** a field in the typed configuration. It is read from
`spring.datasource.password` — the standard Spring Boot key — which each profile
binds from the environment (`AGENTFLOW_DB_PASSWORD`). This is deliberate and
structural:

- the password never travels in the `agentflow.database.*` typed tree, so it
  cannot appear in the configprops endpoint, in the logs, in any toString, or
  in telemetry;
- it is never committed — the git-ignored `.env` and the Kubernetes Secret are
  the only homes for it;
- the local profile reads it from `.env`; the kubernetes profile binds it from
  the runtime Secret via `envFrom` (name-only, never a value).

### The connection string

The JDBC URL is composed at bean creation time as:

```
jdbc:postgresql://<host>:<port>/<name>?connectTimeout=<connect-timeout-seconds>
```

The composed string is never stored in configuration or in Git; the URL is a
use-site only value and never reaches the configprops endpoint.

### Hikari pool defaults

`HikariDataSource` is the pool (managed by `spring-boot-starter-jdbc` — no
version override). The safe starting values, applied everywhere until a
measurement tightens them:

| Setting | Default | Why |
|---|---|---|
| `max-size` | 10 | The starting budget — see the connection budget below |
| `min-idle` | 2 | Warm pool without holding a large number of idle connections |
| `max-lifetime-seconds` | 1800 (30 min) | Well below PostgreSQL `idle_in_transaction_session_timeout`-adjacent server recycle; must exceed the validation timeout |
| `connection-timeout-seconds` | 30 | A bounded wait — the app fails rather than hangs forever |
| `validation-timeout-seconds` | 5 | A bounded borrow-validation check; strictly below max-lifetime |
| `connect-timeout-seconds` | 10 | The driver-level connect timeout; bounded ≥ 1 |
| `pool-name` | `agentflow` | A single static tag on the `hikaricp.*` meters (no identifier) |
| `driver-class-name` | `org.postgresql.Driver` | The official PostgreSQL driver — managed by the BOM, never overridden |

These defaults are intentionally conservative. They are starting points, not
guarantees: a real measurement (S14-15 smoke / a load test) may tighten them,
and any change is a PR.

### Connection budget

The pool budget is a **resource-allocation decision**, not a magic number. The
total number of connections the application can hold against one PostgreSQL
instance is bounded by:

```
total_app_connections = max_pool_size × (max number of API replicas + max number of worker replicas)
budget  = total_app_connections
        + reserve for the migration job (1)
        + reserve for monitoring/operator (psql, admin sessions) — suggest 5–10
```

Against PostgreSQL's `max_connections` (default 100):

| Component | Default chart (S15) | Connections |
|---|---|---|
| API role | 1 replica × `pool.max-size` = 10 | 10 |
| Workflow-worker role | 1 replica × 10 | 10 |
| Ingestion-worker role | 1 replica × 10 | 10 |
| **Total app** | 3 replicas | **30** |
| Migration job | 1 × (Job's own pool — `migrations.secretRef`, one-time) | ~1–2 |
| Monitoring + operator | psql / admin / ad-hoc | 5–10 |
| **Budget** | | **~46** |

The default pool (10) leaves comfortable headroom against the 100-connection
default, while still bounding the app's worst case if the chart scales beyond
the current 3 roles. If a deployment scales beyond 3 replicas, the per-role
pool must be re-derived **before** the rollout — never by raising
`max-size` in isolation. The chart's `roles.*.replicaCount` is the input to this
calculation, and the `application-kubernetes.yml` pool block is the knob.

> **A worker role never connects in parallel with the API on the same run**, but
> the budget is deliberately conservative (it does not assume the workers and the
> API are serialized) — a scaling bump in either direction must re-check the
> budget before rolling out.

---

## The single transaction manager

The pool above is wrapped by exactly **one** `PlatformTransactionManager` — a
`DataSourceTransactionManager` — created in `DatabaseConfiguration` and shared
by every module. It is declared explicitly next to the pool it wraps rather
than left to Boot's auto-configuration, so the selection is pinned in code and
visible in the diff; the auto-configuration stands aside when this bean exists.
It is conditional on the same `agentflow.database.enabled=true` guard as the
pool, so an application booting without a database has no transaction manager at
all. The full transaction-boundary contract — where `@Transactional` is
declared, what commits atomically with what, read-only queries, and what never
happens inside a transaction — lives in [`database-transactions.md`](./database-transactions.md)
(`S03-20`).

---

## Fail-fast and no fallback

There is **no silent fallback** to a local, embedded or otherwise-defaulted
database. When `agentflow.database.enabled=true`:

- a missing/blank `host`, `name`, `username` → startup fails with a message
  naming the missing key and the `AGENTFLOW_DB_*` env var;
- a missing `spring.datasource.password` → startup fails with a message naming
  the missing key (never a silent empty password — invariant 8);
- `min-idle > max-size` → startup fails naming both values;
- `max-lifetime-seconds <= validation-timeout-seconds` → startup fails naming
  both values;
- a missing/empty `spring.datasource.password` in a profile that sets
  `enabled=true` (e.g. local or kubernetes) fails the boot loudly.

When `agentflow.database.enabled=false` (the default), no `DataSource` bean
exists, no connection is attempted, and the app boots and passes readiness — the
skeleton contract (S01-02). This is the only "fallback" and it is a deliberate,
explicitly opt-in configuration, not a retry.

The same `enabled` flag guards every `DataSource`-dependent repository and
worker, so an enabled flag without a reachable database is a boot failure,
never a mid-flight surprise.

## Environments

| Environment | Enabled? | Host source | Credentials | Notes |
|---|---|---|---|---|
| **Compose** (`core` + `messaging` profiles) | local profile | `AGENTFLOW_DB_HOST` → `localhost` (`.env`) | `AGENTFLOW_DB_PASSWORD` (`.env`) | Local dev + the `full` profile |
| **Testcontainers** (`integrationTest`) | test-only | the container URL injected per-test | `spring.datasource.password` from the test environment | Real PostgreSQL 18 (same major image as Compose); see `S03-21` |
| **Kubernetes** (chart) | via `AGENTFLOW_DB_ENABLED` (default `false`) | `AGENTFLOW_DB_HOST` (runtime Secret via `envFrom`) | runtime Secret, name-only | The local demo overlay carries no database by design; the ADR-028 CloudNativePG wiring is a follow-up |
| **Test** (`test` profile) | `false` | — | — | Typed validation test only, no connection |

The Compose `core` profile still does **not** start a database (the skeleton
boots without one); the local profile is opt-in per developer. The connection
budget above assumes a real PostgreSQL is reachable in the compose `full` profile
or in Kubernetes.

---

## Verification

| Check | Command |
|---|---|
| Compile + unit + architecture + spotless | `./gradlew check` |
| The typed contract + guard wiring | `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.config.*'` |
| The local profile wiring | `./gradlew :apps:agentflow-app:test --tests 'ConfigurationLocalProfileTest'` |
| The local profile boots with the pool | `./gradlew :apps:agentflow-app:bootRun --args='--spring.profiles.active=local'` (with `.env` in place) |
| No credentials in logs | `./gradlew :apps:agentflow-app:test --tests 'com.example.agentflow.config.DatabaseConfigurationTest'` (the canary assertion) |

## References

- [`database-conventions.md`](./database-conventions.md) — schema conventions (`timestamptz`, naming)
- [`database-migrations.md`](./database-migrations.md) — forward-only Flyway migrations
- [`../deployment/configuration.md`](../deployment/configuration.md) — the required-vs-optional matrix
- [`../runbooks/deployment.md`](../runbooks/deployment.md) — deployment procedure
- [`ADR-009`](../adr/ADR-009-single-persistence-spring-data-jdbc.md) ·
  [`ADR-028`](../adr/ADR-028-postgresql-kubernetes.md)
- `apps/agentflow-app/AGENTS.md` — the typed contract's owning module
