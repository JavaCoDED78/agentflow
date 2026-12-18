# API and persistence conventions — developer reference — AgentFlow

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S03-17`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 3, `S03-06`…`S03-16`) ·
> `contracts/openapi/openapi.json` (the contract, generated deterministically) ·
> `docs/architecture/error-taxonomy.md`, `engineering-conventions.md`,
> `database-conventions.md`, `database-migrations.md` · `docs/adr/ADR-008` (Flyway) and
> `ADR-009` (Spring Data JDBC) · root `AGENTS.md` (invariants 1, 11)
> **Purpose:** a single, runnable reference for the `/api/v1` REST API and the
> PostgreSQL persistence it reads from. It explains pagination, idempotency, RFC
> 9457 Problem Details, optimistic locking, tenant-scoped lookup and how to
> change the OpenAPI contract — with anonymized examples that match the committed
> contract.

---

## Scope

This reference documents the `/api/v1` API and the PostgreSQL persistence it
reads from. It began in **Sprint 3** — the workflow-definition endpoints
(`S03-13`, `S03-14`), the global error handler (`S03-11`), the OpenAPI contract
(`S03-12`), pagination and tenant scope (`S03-14`), optimistic locking
(`S03-10`), and the Flyway migration setup (`S03-01`…`S03-07`) — and tracks the
current state: later sprints added the remaining endpoint groups (runs,
approvals, knowledge bases, documents, the operator DLQ), the OIDC resource
server (`S04`) and more tables. The committed contract is the endpoint
catalogue; this document is the conventions reference and points to the sources
that describe the rest.

The workflow-definition API is served by one controller
(`WorkflowDefinitionController`, `com.example.agentflow.workflowdefinition.web`),
whose public use cases live in `WorkflowDefinitionService`
(`workflowdefinition.application`) and whose tenant-scoped store is the
`WorkflowDefinitionRepository` (`workflowdefinition.persistence`). Other modules
reach this API only through the HTTP contract — never by importing the controller
(`module-api.md`).

---

## Base contract

- **Base path.** Every endpoint is served under `/api/v1`.
- **Authentication.** Requests carry an OIDC access token from Keycloak as
  `Authorization: Bearer <jwt>` (`bearerAuth` security scheme, `bearerFormat: JWT`).
  The issuer and audience are established by the OIDC resource server (**S04**):
  the token is verified for signature, issuer, audience and expiry before the
  request reaches any controller, and a missing, expired, tampered or mis-issued
  token is rejected with `401` — the API is default-deny; only the actuator
  health/info probes and the OpenAPI description are public.
- **Tenant is not client-controlled.** The tenant comes only from the verified
  `TenantContext` resolved through `identity.application.TenantContextResolver`
  (HTTP) or the stored run re-checked against PostgreSQL (worker), never from the
  request body, query or headers — invariant 1. Every business endpoint resolves
  the tenant from that resolver (recorded as
  [`ADR-026`](../adr/ADR-026-tenant-context-http-edges.md)); the S03-13/S03-14
  `agentflow.local.tenant-id` default is gone. A call that cannot resolve a verified
  tenant is answered with `401` (default-deny) — there is no tenant fallback, no
  zero-UUID default and no local-skeleton shim.
- **Content type.** JSON (`application/json`), `camelCase` API fields.

---

## Endpoints

Beyond the workflow-definition API, the committed contract also carries runs
(status, steps, attempts, result, cancellation, approvals), knowledge bases,
documents (upload and status) and the operator DLQ — every endpoint secured by
the same `bearerAuth` scheme. The contract file is the catalogue; this section
stays a conventions reference. The workflow-definition group — the endpoints the
examples below use — is:

| Method + path | Purpose | Success | Client errors |
|---|---|---|---|
| `POST /api/v1/workflows` | Build a DRAFT definition | `201 Created`, `WorkflowDefinitionDto` | `400 validation` — a blank `name`; `409 conflict` — a duplicate `(tenant_id, name)`; `503` — no database |
| `GET /api/v1/workflows` | List one tenant's definitions (paginated) | `200 OK`, `WorkflowDefinitionPageDto` | `400 validation` — `page`/`size` out of range; `503` — no database |
| `GET /api/v1/workflows/{workflowId}` | Get one definition by `(tenant_id, id)` | `200 OK`, `WorkflowDefinitionDto` | `400` — non-UUID path value; `404 not_found` — missing or foreign tenant; `503` — no database |

### Pagination (`GET`)

`page` and `size` are zero-based integer query parameters. `page` defaults to
`0`; `size` defaults to `20`, and a size above the maximum (`MAX_PAGE_SIZE =
100` — the same cap every list endpoint enforces) is clamped down to `100` by
the service, so one call cannot pull the whole collection. A negative page or a
non-positive size is a `400 validation`.

The list is ordered by a *total* order — `created_at DESC, id DESC` (the
`workflow_definitions_tenant_created_at_idx` backs `created_at`, `id` is the
unique tie-breaker) — so every page is stable and pages do not overlap when rows
are inserted concurrently.

The response is `WorkflowDefinitionPageDto`: `items[]`, `page`, `size`,
`totalElements`, `totalPages`, `hasNext`, `hasPrevious`.

### Idempotency (`Idempotency-Key`)

Starting a run (`POST /api/v1/runs`) is idempotent under a client key
(`S06-06`). The key is the `Idempotency-Key` request header when present,
otherwise the body's `idempotencyKey`; it must be a UUID, and a non-UUID header
is a `400 validation` Problem Details — never a silent unkeyed create:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "error_class": "validation",
  "detail": "Idempotency-Key must be a UUID",
  "instance": "/api/v1/runs",
  "correlation_id": "3fa85f64-5717-4562-b3fc-2c663009d669",
  "retryable": false
}
```

A repeat with the **same** payload under the key returns the original run; a
repeat with a **different** payload under the same key is a `409 conflict` —
neither is a silent overwrite. The request fingerprint is the SHA-256 of the
canonical request, stored opaque and never an authorization source (invariant
8). An unkeyed create (no header, no body key) is not deduplicated. The
approval decision endpoint (`POST /api/v1/runs/{runId}/approvals/{approvalId}`)
carries the same header: a repeat replays the recorded decision (`S11-04`).

### Problem Details (`S03-11`)

Every error is rendered by the cross-cutting `GlobalExceptionHandler`
(`common.error`) as a stable RFC 9457 envelope — never a stack trace or an
internals leak:

```json
{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "error_class": "validation",
  "detail": "name: name is required",
  "instance": "/api/v1/workflows",
  "correlation_id": "3fa85f64-5717-4562-b3fc-2c663009d669",
  "retryable": false
}
```

`error_class` is the identifier shared by the handler and the taxonomy
(`error-taxonomy.md`); `detail` is handler-supplied and safe — a
field-validation message (as above), a fixed fallback, or the reason the owning
module threw, never internals; `correlation_id` is the request's correlation id
— the filter-seeded id, the trace id when tracing is wired (`S13`), or a fresh
UUID. The status → `error_class` mapping across the `/api/v1` surface:

| Status | `error_class` | When |
|---|---|---|
| `400` | `validation` | blank/invalid field, non-UUID path value, malformed JSON, non-UUID `Idempotency-Key` |
| `403` | `authorization` | a verified caller lacks the endpoint's required permission — the detail never names the resource or the permission |
| `404` | `not_found` | missing id, foreign-tenant id, or a route that matched nothing |
| `409` | `conflict` | stale optimistic-lock version, a duplicate `(tenant_id, name)`, or a reused `Idempotency-Key` with a different payload |
| `429` | `api_rate_limited` | a `(tenant, principal)` group budget is exceeded — S04-16, with a `Retry-After` header |
| `500` | `internal` | catch-all; the raw cause goes to the structured log, not the client |
| `503` | `transient_infra` | no database connection is configured — a retryable dependency failure |

### Rate limiting (`S04-16`)

The `RateLimiter` port and the per-group budgets are the S04-16 contract; the actual per-key
counting lives in a storage-agnostic adapter — the in-memory adapter (S04-17) and the Redis
adapter (S12-19) — which the `RateLimiter` interface abstracts. The budgets are typed, validated
configuration (`agentflow.ratelimit.*`, bound to `RateLimitProps`); a value below
the per-group minimum is a startup failure, never a silent no-op, so a misconfiguration is loud.
The Redis adapter is switched by configuration alone, and a Redis outage degrades to the
in-memory limiter rather than dropping a run (invariant 2 — correctness never depends on the
cache; `ADR-021`).

#### In-memory adapter (`S04-17`)

The shipped adapter is a fixed-window, in-memory store (`InMemoryRateLimiter`). This is the default
when Redis is disabled (`agentflow.redis.enabled=false`) and the fail-open fallback when Redis is
unavailable (S12-19, `ADR-021`). It is
storage-agnostic — no database or Redis dependency — so the app boots and throttles even in the
skeleton state. Each key is counted against a one-minute window derived from an injected `Clock`
(frozen in the time-dependent tests), and the number of live keys is bounded by an access-ordered
eviction (least-recently-used keys are dropped past a fixed cap), so memory stays bounded as
traffic fans out across tenants and actors. The port stays a pure read of limiter state and never
throws the rejection: the interceptor owns the reject decision because it also knows the policy.

The adapter is wired as a Spring MVC `HandlerInterceptor`, registered after authentication, for
`/api/v1/**`. The interceptor resolves the `(tenant, principal)` from the trusted security
context — never from the request body or headers (invariant 1) — and builds the key from the
tenant, the verified `Jwt` subject (never the token), and the endpoint group. Health,
liveness and readiness endpoints are excluded, as are every `GET`, documentation and unknown
path. When the group's budget is exceeded the request is rejected with `429 Too Many
Requests` using the same RFC 9457 envelope, classified as `api_rate_limited`
(retryable) and carrying a `Retry-After` header (`RFC 8594`):

```json
{
  "type": "about:blank",
  "title": "Too Many Requests",
  "status": 429,
  "error_class": "api_rate_limited",
  "detail": "rate limit exceeded for group create-run",
  "instance": "/api/v1/runs",
  "correlation_id": "3fa85f64-5717-4562-b3fc-2c663009d669",
  "retryable": true
}
```

The status comes from the thrown exception, not the request body, so a client
cannot forge it. A `429` is a protective throttle at the API edge — it is **not**
an authentication or authorization decision (invariant 1): it never accepts or
rejects a principal, and it never substitutes for the request size limit and the
timeout from §9, which bound resource use independently.

With several replicas running, the counters are stored in Redis (`agentflow.redis.enabled=true`,
the `RedisRateLimiter` adapter, S12-19), so the per-minute budget applies **per group across the
fleet**: the effective fleet-wide allowance is the configured budget, not `N ×` it — the cost is
that the throttle now depends on a helper component, and a Redis outage degrades to the
per-instance in-memory limiter (fail open, invariant 2), where the budget applies per replica as
before. The limiter does not count concurrent runs, budgets or durable usage state — it throttles
the endpoint rate only; a per-group budget is never a spend or quota (S12-20).

#### Redis adapter (`S12-19`)

When `agentflow.redis.enabled=true`, the same `RateLimiter` port is satisfied by `RedisRateLimiter`:
the counter lives in Redis under `agentflow:{env}:ratelimit:{tenantId}:{group}:{windowSeconds}:
{windowIndex}:{hashedPrincipal}`, written atomically (`INCR` + first-writer `PEXPIRE` of two windows)
with a mandatory TTL of two windows. A Redis failure fails open — the adapter increments
`agentflow.redis.rate_limit.fallback_open` and delegates the decision to the in-memory limiter — so
the budget is per-replica during an outage, never a blanket 429. See
`docs/architecture/redis-usage.md`.

The operator DLQ surface (`GET /api/v1/ops/dlq`, `GET /api/v1/ops/dlq/*`, `POST /api/v1/ops/dlq/*/redrive`) shares its own `ops` budget group (`RateLimitGroup.OPS`, default 300/min,
`agentflow.ratelimit.limits.ops.max-per-minute`), distinct from the business groups — an operator
cannot exhaust the run API or the inbox it feeds by hammering redrive (S12-13).

### Optimistic locking (`S03-10`)

The mutable `workflow_definitions` row carries an application-managed
`version INTEGER NOT NULL DEFAULT 0` (migration `V3_3_4`). It is kept distinct
from the monotonic business `version` that addresses an immutable
`workflow_definition_versions` row. A metadata update is a conditional update
(`AND version = :expectedVersion`) that bumps `version = version + 1` in the same
statement; a zero-rows outcome (stale version, cross-tenant, wrong status, or
missing) is a `409 conflict`. Two writers cannot silently overwrite each other.

### Tenant-scoped lookup (invariant 1)

`GET /api/v1/workflows/{workflowId}` reads the resource by the pair
`(tenant_id, id)`; the `tenant_id` is filtered in the SQL itself, not applied as
a post-filter. A foreign tenant's definition is indistinguishable from a missing
one: it is reported as a permanent `404 not_found`, never a `403`, so the
existence of another tenant's resource cannot be probed through the error
message (404`/`403 policy).

### Child resources carry the tenant too

A resource's children are looked up by the *owning* tenant, never by their own id in
isolation. A child lookup is scoped by the pair `(tenant_id, child_id)` as well, so a
guessed child id from another tenant is again indistinguishable from a missing one
(`404 not_found`). The parent's tenant is the trust anchor: a child id is never an
authorization on its own (invariant 1 / `S04-07`). When a module owns child resources
(a workflow definition's runs, a knowledge base's documents), the child repository
applies the same tenant predicate it applies to the parent.

---

## Changing the OpenAPI contract

The contract is generated **from the running application** by
`./gradlew generateOpenApiContract` (the `OpenApiContractTool` boots on the
default profile — no database required — waits for the live
`/api/v1/v3/api-docs` and writes a *normalized* copy: the volatile ephemeral-port
`servers` entry is dropped, so the committed baseline is byte-for-byte
reproducible).

**Never edit `contracts/openapi/openapi.json` by hand.** Regenerate it instead;
the generation order is stable, so the committed file is the source of truth,
not a merge target.

The contract gate (`OpenApiContractCheckTest`, run by `./gradlew check`)
compares the baseline against the freshly generated spec and fails the build on
any *breaking* change: a removed path or HTTP method, a removed required
property, a property `type` change, or a removed `enum` value. Compatible
changes (added path/method, added property, added response) are reported but do
not fail.

When a change is intended — including an intentional breaking one — approve it
deliberately rather than letting the gate fail silently:

1. Regenerate the baseline: `./gradlew generateOpenApiContract`.
2. Review the diff of `contracts/openapi/openapi.json`.
3. Record the change in `CHANGELOG.md` (`Unreleased` → `Added`/`Changed`) and an
   ADR if the contract shape changed in a way the team should remember.
4. Open the PR; the gate is green on the refreshed baseline.

`contracts/openapi/README.md` documents this in full.

---

## Examples (anonymized)

> Values below are placeholders. Never put real tenant ids, secrets or data in a
> request or an example.

### Create a DRAFT definition

```bash
curl -i --request POST 'http://localhost:8080/api/v1/workflows' \
  --header 'Authorization: Bearer <jwt>' \
  --header 'Content-Type: application/json' \
  --data '{
    "name": "support-triage",
    "description": "Route inbound tickets by category."
  }'
```

`201 Created`:

```json
{
  "id": "123e4567-e89b-12d3-a456-426614174000",
  "tenantId": "00000000-0000-0000-0000-000000000000",
  "name": "support-triage",
  "description": "Route inbound tickets by category.",
  "status": "DRAFT",
  "version": 0,
  "createdBy": "user-1",
  "createdAt": "2026-10-23T10:00:00Z"
}
```

A blank `name` fails bean validation and is rendered as `400 validation`
Problem Details (see above).

### List one tenant's definitions

```bash
curl -i --request GET \
  'http://localhost:8080/api/v1/workflows?page=0&size=20' \
  --header 'Authorization: Bearer <jwt>'
```

`200 OK`:

```json
{
  "items": [
    {
      "id": "123e4567-e89b-12d3-a456-426614174000",
      "tenantId": "00000000-0000-0000-0000-000000000000",
      "name": "support-triage",
      "description": "Route inbound tickets by category.",
      "status": "DRAFT",
      "version": 0,
      "createdBy": "user-1",
      "createdAt": "2026-10-23T10:00:00Z"
    }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 1,
  "totalPages": 1,
  "hasNext": false,
  "hasPrevious": false
}
```

### Get one definition

```bash
curl -i --request GET \
  'http://localhost:8080/api/v1/workflows/123e4567-e89b-12d3-a456-426614174000' \
  --header 'Authorization: Bearer <jwt>'
```

A foreign-tenant id returns `404 not_found`:

```json
{
  "type": "about:blank",
  "title": "Not Found",
  "status": 404,
  "error_class": "not_found",
  "detail": "workflow definition 123e4567-e89b-12d3-a456-426614174000 was not found for this tenant",
  "instance": "/api/v1/workflows/123e4567-e89b-12d3-a456-426614174000",
  "correlation_id": "3fa85f64-5717-4562-b3fc-2c663009d669",
  "retryable": false
}
```

### Start a run

```bash
curl -i --request POST 'http://localhost:8080/api/v1/runs' \
  --header 'Authorization: Bearer <jwt>' \
  --header 'Content-Type: application/json' \
  --header 'Idempotency-Key: <uuid>' \
  --data '{
    "workflowId": "123e4567-e89b-12d3-a456-426614174000"
  }'
```

`202 Accepted` — the workflow is *starting*, not complete (invariant 11):

```json
{
  "id": "4b6f5a12-3c7d-4e8f-9a21-5c8e7f3b6d09",
  "workflowVersionId": "7d2e9f41-6a83-4b5c-8e17-2f4a6b9c8d35",
  "status": "QUEUED",
  "attempt": 1,
  "createdAt": "2026-12-17T10:00:00Z"
}
```

The `workflowId` is the definition to run; the run is pinned to the tenant's
active version, and a workflow with no active version owned by the tenant is a
`404 not_found`. A malformed `Idempotency-Key` is a `400` Problem Details (see
*Idempotency*); a repeat with a different payload under the same key is a
`409 conflict`.

---

## Persistence (PostgreSQL)

The API reads and writes PostgreSQL through one persistence approach — Spring Data JDBC
with explicit, tenant-filtered SQL via `JdbcTemplate` (`ADR-009`). The workflow-definition
table (`workflow_definitions`) is the `workflowdefinition`-owned tenant-scoped
container of a definition; its `tenant_id` foreign key scopes every row to one
isolated organization. See `database-migrations.md` for how the schema is
changed and applied, and `database-conventions.md` for the column/index/
versioning conventions.

Migrations are forward-only Flyway SQL under `classpath:migrations`, applied as
one controlled step — **not** on startup (`spring.flyway.enabled=false`):

```bash
./gradlew flywayMigrate          # apply classpath:migrations to the configured DB
```

Override the connection with `-Dflyway.url`, `-Dflyway.username`,
`-Dflyway.password`, or the `FLYWAY_*` env vars (falling back to the Compose
`local` defaults). Rollback is a new forward migration or a backup restore, not
`flyway rollback` (see `database-migrations.md`).

### Migrations added in Sprint 3

| Migration | Version | Owner | Task |
|---|---|---|---|
| `V3_3_0__create_tenants.sql` | 3.3.0 | `identity` | `S03-03` |
| `V3_3_1__create_workflow_definitions.sql` | 3.3.1 | `workflowdefinition` | `S03-04` |
| `V3_3_2__create_workflow_definition_versions.sql` | 3.3.2 | `workflowdefinition` | `S03-05` |
| `V3_3_3__index_tenant_queries.sql` | 3.3.3 | `workflowdefinition` | `S03-07` |
| `V3_3_4__add_workflow_definitions_version.sql` | 3.3.4 | `workflowdefinition` | `S03-10` |

---

## Related

- [`contracts/openapi/openapi.json`](../../contracts/openapi/openapi.json) — the contract the examples above match.
- [`contracts/openapi/README.md`](../../contracts/openapi/README.md) — generation and the baseline-approval flow.
- [`database-migrations.md`](./database-migrations.md) — the single process for changing the schema.
- [`database-conventions.md`](./database-conventions.md) — tables, columns, indexes, optimistic versioning.
- [`engineering-conventions.md`](./engineering-conventions.md) — `UUID`, `timestamptz`, naming.
- [`error-taxonomy.md`](./error-taxonomy.md) — the full `error_class` set and retry decisions.
- [`ADR-008`](../adr/ADR-008-database-migrations.md) — Flyway as the single migration tool.
- [`ADR-009`](../adr/ADR-009-single-persistence-spring-data-jdbc.md) — Spring Data JDBC as the single persistence approach.
- [`domain-glossary.md`](../domain-glossary.md) — canonical names (concept — one name).
