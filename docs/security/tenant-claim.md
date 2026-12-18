# Trusted tenant claim (S04-05)

> Owner: the `identity` module. Implementation: `com.example.agentflow.identity.application.TenantClaimExtractor`.
> Governing invariant: `ADR-007` (tenant isolation by default).

The **tenant** is the unit of data separation. S04-05 decides which value carries the tenant in an
authenticated request and, critically, **which sources are not allowed to**. This contract is the
"S04-05 result — tenant claim contract" the plan asks for; `S04-06` builds the `TenantContext`
abstraction that threads this value through the application, and `S04-13` proves the behaviour with
the security regression suite.

## The decision

1. **Claim.** The tenant id is carried in the Keycloak `tenant_id` claim — a mapped claim present
   **only** when the authenticated user has a tenant membership. It is a `UUID`, matching the
   `tenants.id` column and the `tenant_id` fields in [`docs/domain-glossary.md`](../domain-glossary.md).
2. **Trust.** The claim is trusted **implicitly**: it lives inside an OAuth 2.0 access token whose
   signature, issuer, audience and expiry the Resource Server validates (`S04-03`) before any
   application code sees it. `TenantClaimExtractor` reads the claim from that already-verified
   `Jwt`; it never re-derives, re-signs, or independently verifies the value.
3. **No membership.** A verified token without a `tenant_id` claim — the caller has no tenant
   membership — yields **no tenant**. The request is **denied**; it is never defaulted to a fallback
   tenant and never assigned the first tenant the caller happens to name.
4. **Never from input.** `tenant_id` is **never** taken from the request body, query parameter, or
   Kafka header (invariant 1 / `ADR-007`). Those are untrusted. The only accepted source is the
   verified security context.

## How `tenant_id` reaches the token

`tenant_id` is not a standard OIDC claim. Keycloak injects it with a **Mapped Claim** bound to
tenant membership, so a user who is not a member of any tenant simply gets no `tenant_id` claim.
The realm import
[`infra/compose/keycloak/realm-agentflow.json`](../../infra/compose/keycloak/realm-agentflow.json)
already commits that mapper: the shared `agentflow` client scope carries a protocol mapper named
`tenant-id` (`oidc-usermodel-attribute-mapper`) that maps the user attribute `tenant_id` to the
claim `tenant_id` — the hyphenated name is the Keycloak-internal mapper config, the claim name is
what the application reads — so the realm stays declarative and reproducible. The scope maps the
user-property mappers (`preferred-username`, `email`), `full-name`, the `tenant-id` attribute
mapper, the `realm-access-roles` role mapper and the `fixed-audience` audience mapper; the
`realm-access-roles` mapper carries the eight `Permission`-catalogue roles (realm-level
definitions, attached onto the token per user); the two issuing clients (`agentflow-web`,
`agentflow-service`) add the `subject-sub` subject mapper.

## Behaviour table

| Verified JWT | `tenant_id` claim | Tenant row | Result |
|---|---|---|---|
| member of a tenant | present, valid UUID | exists, `ACTIVE` | tenant resolved, request continues scoped to that tenant |
| member of a tenant | present, not a UUID | — | **deny** (malformed — treated as absent) |
| not a member of any tenant | absent | — | **deny** — no authorized tenant |
| member of a tenant | present, valid UUID | absent | **deny** — unknown tenant (S04-19) |
| member of a tenant | present, valid UUID | exists, non-`ACTIVE` | **deny** — disabled / not live (S04-19) |

### Membership is confirmed by claim, existence/status by table (S04-19)

Membership is confirmed by the `tenant_id` claim in the verified token — **not** by Keycloak groups.
The realm maps the claim from the user's `tenant_id` attribute on the shared `agentflow` client scope
(`oidc-usermodel-attribute-mapper`); a user without that attribute gets no claim. The claim says
*who* the caller is allowed to be; the `tenants` table (`S03-03`) is a second, independent gate on the
same id — it says whether that tenant may be used *right now*. Both are checked in
`TenantContextResolver` before the tenant is threaded through application services; the worker path
(`S04-06`) applies the same gate to the stored run's tenant.

Any failure of the gate — no claim, malformed claim, unknown tenant, non-`ACTIVE` tenant, or no
database — answers the **identical** `401` with an identical tenant-agnostic body. The answer
never reveals whether the tenant exists or is disabled; it cannot be used to probe the `tenants`
table or to distinguish "no row" from "disabled row". See
[`authentication-authorization.md`](./authentication-authorization.md#tenant-resolution-s04-05--s04-06--s04-19)
for the full contract.

## Relation to the other Sprint 4 tasks

- **`S04-03` Resource Server** — verifies the token the claim rides on (signature/issuer/audience/expiry).
- **`S04-06` `TenantContext`** — the `TenantContextResolver` bean reads the `Jwt` from the
  `SecurityContext`, extracts the tenant with `TenantClaimExtractor`, and returns an immutable
  `TenantContext` threaded explicitly through application services; for async workers the
  same resolver reads the tenant of the stored run/event against PostgreSQL.
- **`S04-07` tenant-scoped access** — resolves resources by `(tenant_id, resource_id)`; another
  tenant's resource is indistinguishable from a missing one.
- **`S04-10` remove the local auth bypass** — the permissive mock-auth chain (the temporary local
  {@code test}-profile {@code SecurityFilterChain}) was moved out of the production artifact into a
  test-only config, so the production/kubernetes profile can never start with a permissive
  principal (the S04-10 acceptance criterion). The criterion is pinned by `ProductionProfileSecurityTest`
  (`com.example.agentflow.security`) — a boot regression test on the default (production-like) profile
  that asserts exactly one `SecurityFilterChain` bean is registered (the secured `securityFilterChain`,
  never a permissive one), that an anonymous request to a business endpoint is rejected with
  `401` (default-deny — never permitAll), and that the health probes stay reachable without a token.
  The {@code ${agentflow.local.tenant-id}} default (S03-13/S03-14 local-skeleton) — the
  *separate* tenant-isolation bypass of "tenant not from a non-verified source" — is **removed**:
  every business endpoint resolves the tenant from the verified `TenantContext` through
  `identity.application.TenantContextResolver` (the new HTTP edges `workflowdefinition → identity`,
  `workflowexecution → identity`, `knowledgebase → identity`, `messaging → identity` and the
  `common → identity` / `common → workflowexecution` edges, recorded as
  [`ADR-026`](../adr/ADR-026-tenant-context-http-edges.md)). A request that cannot resolve a verified
  tenant is answered with `401` (default-deny) — there is no tenant fallback, no zero-UUID default
  and no local-skeleton shim.
- **`S04-13` security regression** — `body tenant spoofing` and `cross-tenant read/write` are the
  acceptance proof for this contract: substituting another tenant's id does not change the access
  scope. Proven through the live bearer-token `SecurityFilterChain` on the `secured-test` profile —
  `SecurityFilterChainTest.bodyTenantSpoofingIsNotScopedThroughTheSecuredChain` (a
  `workflow:write` caller whose request body carries a different `tenant_id` is scoped to the
  verified tenant, not the spoofed one) and `SecurityFilterChainTest.crossTenantReadIsIndistinguishableFromMissingThroughTheSecuredChain`
  (a valid `workflow:read` caller reading another tenant's `{workflowId}` gets `404`, the same
  response a missing resource returns).

## Acceptance

> Substituting another tenant's id does not change the access scope.

Holds by construction: the tenant comes only from the verified `tenant_id` claim, so a caller-supplied
`tenant_id` in the body/query/headers is never consulted. Proven by the `S04-13` HTTP-boundary
suite; the extraction primitive is unit-tested in `TenantClaimExtractorTest`.

### Acceptance (S04-19)

> По ответу нельзя отличить несуществующий tenant от отключённого.

Holds by construction: every gate failure — no claim, malformed claim, unknown tenant, non-`ACTIVE`
tenant, or a missing database — returns the identical `401` with the identical tenant-agnostic body,
asserted by `TenantContextResolverTest` (unknown/disabled/no-membership/no-DB cases) and the
integration path in `TenantRepositoryIT` (ACTIVE / non-ACTIVE / absent-row read-back).
