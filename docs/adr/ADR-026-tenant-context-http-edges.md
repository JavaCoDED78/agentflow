# ADR-026. The HTTP boundary threads the tenant from the verified TenantContext

- **Status:** Accepted
- **Date:** 2026-11-29
- **Task:** the S04-10 follow-up — the local-skeleton tenant-isolation bypass (ADR-012), recorded
  here so the final removal is a bounded, reviewable decision.
- **Supersedes:** `ADR-012` (the `agentflow.local.tenant-id` / `agentflow.local.actor` default).
- **Superseded by:** none

## Context

`ADR-012` documented the `${agentflow.local.tenant-id:...}` / `${agentflow.local.actor:local}` default
as a **temporary** tenant-isolation bypass: the tenant was read from application configuration, not
from the verified security context, because the `workflowdefinition` → `identity` edge did not yet
exist. It exempted the `workflowdefinition` skeleton (S03-13/S03-14) and, as later slices landed, the
`workflowexecution` run/approval and `knowledgebase` document-upload and `messaging` DLQ-inspection
controllers, plus the `common` rate-limit interceptor — six entry points, one bypass.

Invariant 1 (`AGENTS.md`) is non-negotiable: *"Tenant comes only from the verified SecurityContext
(HTTP) or from the stored run/event re-checked against PostgreSQL (worker). Never from body, query or
Kafka headers."* A config-derived tenant is not a verified tenant: it is a skeleton measure, not an
authorization source, and it must not outlive its purpose.

The verified path already exists and is tested: `identity/application/TenantContextResolver` turns a
verified JWT into an immutable `TenantContext` (`tenantId` + verified `actor`), gated on the
`ACTIVE` status of the `tenants` row, with a single tenant-agnostic denial body (`docs/security/tenant-claim.md`).

## Decision

**The HTTP boundary resolves every tenant — and the verified actor used for the audit trail — from
the `TenantContextResolver` (the `identity` module), never from configuration.** Concretely:

1. **New compile edges** (each recorded below in the module map, gated by `ArchitectureBoundaryTest`):
   - `workflowdefinition -> identity` (the `WorkflowDefinitionController` reads the verified context);
   - `workflowexecution -> identity` (`WorkflowRunController` / `ApprovalController`);
   - `knowledgebase -> identity` (`DocumentUploadController`);
   - `messaging -> identity` (`DlqInspectionController`).
2. **The five controllers** inject the `TenantContextResolver` and resolve the tenant per request
   from the `SecurityContext` authentication — the only HTTP-boundary path that creates a
   `TenantContext`. They delete the `@Value("${agentflow.local.tenant-id:...}")` /
   `@Value("${agentflow.local.actor:...}")` defaults and both zero-UUID fallback constants.
3. **The rate-limit interceptor** (`common`) — which sits outside any single feature module and may
   not compile-depend on `identity` (the `common -> identity` edge is not allowed and must not be:
   `identity` sits below it) — receives the tenant through a **`TenantSource` functional contract**
   owned by `common` (`common/rate_limit/TenantSource.java`, a two-line port: `UUID tenantId(Authentication)`).
   The `config` wiring produces the `TenantSource` bean from the `TenantContextResolver`: a verified
   JWT principal resolves its tenant exactly as the controllers do; any other principal (the anonymous
   request reachable only on the permitAll test profile) resolves to `null` and is **not throttled** —
   authentication remains the single enforcement point of the security filter chain, and the interceptor
   must never fabricate a tenant. The tenant is never derived from the request, the config or a default.
4. **The `${agentflow.local.tenant-id}` / `${agentflow.local.actor}` keys are deleted** — no default,
   no zero UUID, no `local` actor. The invariant is now one rule, everywhere, at every entry point.

The resolver fails closed (S04-19): no claim, unknown tenant, non-`ACTIVE` tenant, or no database all
produce the same tenant-agnostic `401 Unauthorized`, so no entry point can be scoped to a tenant it
cannot verify.

## Alternatives considered

1. **Leave the bypass in place** (status quo). Rejected: it is an undocumented, production-reachable
   violation of invariant 1 — the exact thing ADR-012 mandated to be removed.
2. **Duplicate the `tenant_id` claim extraction in `common`** (a `TenantSource` implemented there).
   Rejected: two copies of the tenant contract (S04-05) would drift; the single primitive must stay
   owned by `identity`. This is the `common -> identity` edge variant, equally wrong for the same reason.
3. **Thread the tenant via a request attribute set by a filter** (a `TenantContextFilter` in the
   security chain). Rejected for now: it adds a new cross-cutting request mutation mechanism, requires
   the controllers to read the attribute instead of the resolver (an indirection the security tests do
   not exercise), and hides the tenant from the boundary that owns it. The resolver-per-request shape
   keeps the tenant on the controller's call stack, where it is resolved, named and passed explicitly.
4. **`@Value` default with a production-only guard** (fail fast on boot when the profile is production).
   Rejected: it would ship in production a mechanism that exists only to mask an unverified tenant —
   the exact shape ADR-012 rejected.
5. **A `config`-owned resolver class that duplicates `identity` wiring.** Rejected: duplicates an
   existing, tested component instead of reusing it.

## Consequences

- **Positive:** invariant 1 is now one rule across every `/api/v1` entry point — configuration is never
  a tenant source; the architecture gate (`ArchitectureBoundaryTest`) and the module map (arrows 25–28)
  keep the four new edges explicit; SecurityFilterChainTest verifies the real HTTP boundary — a token
  without a tenant membership is never scoped to a tenant (401), and a token carrying `tenant_id`
  resolves exactly that tenant.
- **Negative / operational:** the four new compile edges couple the feature modules to `identity`.
  This is the intended shape (identity is the trusted source of tenant, the same edge the
  `audit -> identity` (arrow 10) precedent already uses): the feature modules import only the public
  `identity` root package types (`TenantContext`, `TenantContextResolver`), never `identity.persistence`.
- **Migration cost:** five controller tests and the interceptor test are reworked to resolve the tenant
  from the verified context (a `TenantContextResolver` stub over the stub status repo, or a resolver
  backed by a stub repository), and `SecurityFilterChainTest` signs tokens with a `tenant_id` claim
  while `secured-test` provides a stub `TenantRepository` so the resolver can verify the tenant. No
  database, no migration, no new configuration key is required; the `local.*` config keys are removed.
- **Follow-ups:** remove the bypass narrative from the five controller javadocs and from the docs that
  cite it (`docs/architecture/api-conventions.md`, `docs/security/tenant-claim.md`, the threat-model
  residual risk table) alongside this change; mark ADR-012 superseded; update `docs/adr/README.md`.
