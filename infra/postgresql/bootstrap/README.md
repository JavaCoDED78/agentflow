# PostgreSQL Bootstrap — AgentFlow roles, credentials, grants (S15-29)

Declarative database and role bootstrap for the local/demo CloudNativePG profile
(`agentflow-data` namespace, `agentflow` cluster — ADR-028). Everything here is version
controlled; the **passwords are not** — they live in Kubernetes Secrets, never in Git,
never in this directory, never in the command line.

## What is declared

| File | Kind | Purpose |
|---|---|---|
| `database.yaml` | `postgresql.cnpg.io/v1 Database` | The `agentflow` database — owner `agentflow`, `vector` extension `present`, reclaim `retain`, reconciled by the operator |
| `database-role-migrator.yaml` | `postgresql.cnpg.io/v1 DatabaseRole` | `agentflow_migrator` — login, no superuser/createdb/createrole, `databaseRoleReclaimPolicy: retain` |
| `database-role-app.yaml` | `postgresql.cnpg.io/v1 DatabaseRole` | `agentflow_app` — login, no superuser/createdb/createrole, `databaseRoleReclaimPolicy: retain` |
| `grants.sql` | (SQL, not a manifest) | Schema grants + default privileges — the `Database` CRD has no permissions field, so grants are applied by a script, idempotently |

The initdb bootstrap owner (`agentflow`, declared by the `Cluster`) is **not** re-provisioned
here — it is operator-managed and owned by the cluster. Only the two consumer roles carry a
password from the Secrets below.

## Secret contract (never in Git)

| Secret | Role | Username | Label |
|---|---|---|---|
| `agentflow-migrator-credentials` | `agentflow_migrator` (DDL/Flyway) | `agentflow_migrator` | `cnpg.io/reload: "true"` (the operator re-applies on change) |
| `agentflow-app-credentials` | `agentflow_app` (runtime) | `agentflow_app` | `cnpg.io/reload: "true"` (the operator re-applies on change) |

Both are `kubernetes.io/basic-auth` Secrets in the `agentflow-data` namespace. Each role's
password lives **only** in its Secret — the operator reads it; nothing in Git, the manifests,
the Helm values or the command line ever carries it. The `agentflow-app` Secret (the bootstrap
owner) is operator-managed and is **not** part of this contract.

**Minimal access for workloads.** The API/Workers consume only `agentflow-app-credentials`
(via `envFrom`/`secretRef`). The Flyway Job consumes only `agentflow-migrator-credentials`.
No workload references both. The app-side connectivity (S15-30) and the migration Job wiring
(S15-31) are landed: the chart renders the `postgresql` block and the app connects with
`verify-full` TLS, and the migration Job is a self-sufficient `pre-install/pre-upgrade` hook
under the same read-write Service contract.

### Release-namespace mirrors

The CNPG-side Secrets (`agentflow-app-credentials` / `agentflow-migrator-credentials` /
`agentflow-postgresql-ca-secret`) live in the `agentflow-data` namespace — the bootstrap
owner's namespace, never the app namespace. The release namespace needs its **own copies**
(per-role `envFrom` secretRefs render by name in the app namespace, and the migration Job's
secretRef cannot reference a cross-namespace Secret). For that,
`scripts/bootstrap-roles.sh --release-namespace <ns>` performs a credential-free
**mirror**: re-reads the existing `kubernetes.io/basic-auth` Secrets and the operator-generated
CA Secret, and creates identical `agentflow-app-credentials` / `agentflow-migrator-credentials` /
`agentflow-postgresql-ca-secret` Secrets in the release namespace — never overwriting an
existing Secret, never printing or logging any value, never writing anything to Git. The
CNPG-side Secret is the source of truth; the mirror is the release-namespace projection;
rotation stays Secret-replacement per the runbook (re-run the bootstrap with the mirror flag to
propagate a rotated password).

## Apply / verify

```bash
# Idempotent — creates only the missing role Secrets, applies the three manifests,
# polls the operator for both roles, applies grants.sql, behaviorally verifies the
# app-side DDL denial + migrator DDL, and (with --release-namespace) mirrors the
# three release-namespace Secrets (S15-31).
bash scripts/bootstrap-roles.sh --release-namespace agentflow-local

# Read-only acceptance gate — no cluster access, no changes:
bash scripts/check-cnpg-bootstrap.sh
```

Verified live (S15-29): both roles reconciled with the right attributes; `vector` extension
present; schema grants in place (`migrator=UC`, `app=U` on `public`); migrator scratch-table
DDL succeeded; app DML succeeded (insert/select/update); app DDL/superuser/cross-role access
blocked (create-table, drop-table, create-database all rejected); re-run is a no-op against
existing Secrets; a rotation drill (Secret password replaced with a fresh one) verified the
operator re-applied the new hash and the rotated credential authenticated through the read-write
Service.

## Rotation (the runbook)

Rotating a role's password replaces the Secret's `password` key — nothing else changes:

1. Generate a new password out of band (never on the command line).
2. Rewrite the Secret's `password` key with `kubectl apply -f` (same `username`, same name,
   same labels — do **not** delete or recreate the Secret).
3. Wait for the operator to re-apply the new hash (the `DatabaseRole` status condition
   `PasswordSecretChange` is the signal); the app must re-establish its connections afterwards
   (its Hikari pool re-connects on the next acquire — S15-30 owns the connection contract).
4. Verify: a temp client pod using the rotated Secret authenticates through the read-write Service.

The full runbook with the exact commands and the failure-diagnosis path is in
`docs/runbooks/postgresql-bootstrap.md`.

## Honest limits

- **Grants are out-of-band, not manifest-declared.** The `Database` CRD (verified against
  operator 1.30.2) exposes no permissions field — there is no `database.spec.permissions`.
  Schema grants and default privileges live in `grants.sql`, applied by the bootstrap script.
  This is deliberate, documented, and gate-checked.
- **The app's DML covers `flyway_schema_history`.** `ALTER DEFAULT PRIVILEGES` cannot exclude a
  specific table; the app gets `SELECT/INSERT/UPDATE/DELETE` on future tables, including the
  Flyway metadata table (migration metadata, no secrets). Accepted and documented.
- **Default privileges are migrator-scoped.** Future tables are granted to the app by
  `ALTER DEFAULT PRIVILEGES FOR ROLE agentflow_migrator` — only tables *the migrator* creates
  get the app's DML. A table created by another role (e.g. a future Keycloak role) is not
  covered — but no other role should create tables in this schema.
- **Reclaim is retain.** Deleting a role resource leaves the role in the database; the role is
  never dropped by the operator.
- **The `agentflow` bootstrap owner is not managed here.** The operator owns the `agentflow-app`
  Secret and the initdb owner. This directory does not re-provision them.
- **Keycloak is out of scope.** The local profile runs Keycloak with an in-pod H2 database —
  never the application schema. A prod-like profile that gives Keycloak a database must give
  it its own database and role (never the application schema).
- **No TLS / NetworkPolicy here.** ADR-029's role/Secret contract is orthogonal to connection
  security — this bootstrap establishes *who may exist*, not *how they connect*. Connection
  security landed in S15-33 (the `agentflow-postgresql` ingress rule + verify-full TLS — see
  `infra/postgresql/networkpolicy/` and `docs/runbooks/postgresql-security.md`).

## Ownership (Git contract)

This directory is the single source of truth for the database/role lifecycle — it is applied
with `kubectl apply -f` (never `kubectl edit`, never by hand). The operator reconciles every
change; a hand-edited role is reset on the next reconcile.
