# Demo test accounts (S16-01)

> Owner: the `identity` module and the `infra` Compose stack (Keycloak realm).
> Canonical account documentation: [`docs/security/test-users.md`](../security/test-users.md) (S04-18) —
> this file maps the existing local accounts to demo scenarios; it does not restate their setup.
> Governing docs: [`docs/security/tenant-claim.md`](../security/tenant-claim.md),
> [`docs/security/permissions.md`](../security/permissions.md),
> [`docs/runbooks/local-auth.md`](../runbooks/local-auth.md).

The demo dataset runs against the **existing local test tenants** — no new accounts, no new
passwords, nothing outside the git-ignored local scaffolding. Use this file to pick the
account for each demo step.

## Accounts and demo purposes

| Account | Tenant | Roles | Demo purpose |
|---|---|---|---|
| `tenant-a-admin` | A | all eight catalogue roles | Demo operator: uploads the demo PDFs, creates and activates the demo workflow, approves runs |
| `tenant-a-member` | A | `workflow:read`, `document:read`, `run:execute` | Least-privilege runner: starts and executes runs, reads documents; no upload, no approval |
| `tenant-b-member` | B | `workflow:read`, `document:read` | Cross-tenant isolation probe: Tenant-A resources are indistinguishable from missing (single 403/404 policy, S04-09) |
| `tenant-b-admin` | B | all eight catalogue roles | Second-tenant admin: mirrors the Tenant-A demo inside Tenant B |
| `no-tenant-member` | none | `workflow:read` | Missing-`tenant_id`-claim rejection probe |

Tenant UUIDs, the role catalogue and the realm wiring are owned by
[`docs/security/test-users.md`](../security/test-users.md) and
[`docs/security/permissions.md`](../security/permissions.md); the endpoint → role mapping lives
in [`docs/security/authentication-authorization.md`](../security/authentication-authorization.md).

## A demo run, step by step

1. **Setup — `tenant-a-admin`.** Create the demo knowledge base, upload the three PDFs from
   [`documents/`](documents/), and create and activate a workflow definition
   ([`docs/workflows/dsl-v1.md`](../workflows/dsl-v1.md) — the DSL and its closed node types).
2. **Run — `tenant-a-member`.** Start and execute a run against the activated workflow
   (`run:execute`). A `RETRIEVE_CONTEXT` step answers the questions in
   [`expected-results.md`](expected-results.md) from the indexed demo documents; a `TOOL_CALL`
   step exercises the fixtures in [`tool-fixtures.md`](tool-fixtures.md).
3. **Approve — `tenant-a-admin`.** A run with a `HUMAN_APPROVAL` step pauses; the admin
   resolves it (`run:approve`).
4. **Isolation probe — `tenant-b-member`.** The same run and knowledge-base ids render an
   identical masked denial for a foreign and a missing id: `403 authorization` where the probe
   account lacks the route permission (the gate precedes the tenant mask) and `404 not-found`
   where it holds it. Tenant B never observes Tenant-A data.
5. **Rejection probe — `no-tenant-member`.** Requests whose token carries no `tenant_id` claim
   are rejected `401 authentication` — default-deny at tenant resolution (the tenant comes only
   from the verified security context, invariant 1; [`tenant-claim.md`](../security/tenant-claim.md)).
   The 403/404 masking policy governs resource-level cross-tenant access, which this probe never reaches.

## Setup and tokens

Full walkthrough: [`docs/runbooks/local-auth.md`](../runbooks/local-auth.md).

```bash
docker compose --file infra/compose/docker-compose.yml --profile identity up -d
export KEYCLOAK_TEST_PASSWORD=<local throwaway password>   # from the git-ignored .env, never in Git
python3 scripts/create-test-users.py                        # idempotent; repairs users + seeds the two tenants
TOKEN=$(python3 scripts/get-user-token.py tenant-a-member       # Authorization Code + PKCE, headless
python3 scripts/get-user-token.py tenant-a-member --decode # print verified claims instead
```

The isolation probe (step 4) needs the tenant-B row in the `tenants` table — the same script
seeds it (via `docker exec agentflow-postgres psql`, idempotent; local bootstrap only, never a
Flyway seed). See [`docs/runbooks/local-auth.md`](../runbooks/local-auth.md).

## Safety properties

- **No new secrets.** The demo reuses the existing local realm users; the shared throwaway
  password comes only from the git-ignored local `.env` and is never printed or committed.
- **Tenant from verified claims only** (invariant 1). Every account's tenant is the `tenant_id`
  claim of the verified token — never a body, query or header value.
- **Local only.** `scripts/get-user-token.py` refuses non-local realms; the fixed tenant UUIDs
  exist only in the local scaffolding (the realm import and `scripts/create-test-users.py`,
  which seeds their `tenants`-table rows). Never point the scripts at a shared realm.
- **No PII.** Usernames and `@agentflow.local` addresses are synthetic scaffolding; the demo
  documents themselves carry no personal data (see [`README.md`](README.md)).