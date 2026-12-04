# ADR-029. PostgreSQL bootstrap: distinct roles, credentials and grants

- **Status:** Accepted
- **Date:** 2026-12-04
- **Task:** S15-29 (Sprint 15 — container hardening, Helm, Kubernetes and GitOps)
- **Supersedes:** none. Extends `ADR-028` (PostgreSQL in Kubernetes: CloudNativePG) by
  fixing *how* the database, its roles and their credentials come into existence; ADR-028's
  topology decision (operator in `cnpg-system`, database in the `agentflow-data` namespace,
  single-instance local profile) is unchanged.
- **Superseded by:** none

## Context

ADR-028 (S02-22) decided *where* PostgreSQL runs in Kubernetes. Until S15-29 the `agentflow`
database had no owner, no roles and no grants: the initdb bootstrap owner (`agentflow`) was the
only database principal, and nothing proved that the application could run under a least-privilege
identity. The app chart's migration Job is deliberately disabled in the local profile
(`infra/helm/agentflow/values-local.yaml`), so there is no consumer today — but the
bootstrap/roles contract is the load-bearing piece every later task depends on:

- S15-30 (connection) will point the API/Workers at the read-write Service as `agentflow_app`.
- S15-31 (Flyway Job) will run as `agentflow_migrator` via the migrator Secret.

The forces on the decision:

- **Two consumers with different privileges.** The migration path needs DDL (`CREATE TABLE`,
  `DROP`, `ALTER`, `CREATE EXTENSION` semantics); the API/worker path needs only runtime DML
  and sequence `USAGE`. One shared superuser role would make both consumers indistinguishable
  and would make the boundary unenforceable.
- **Credentials never in Git.** Password values must live in a Kubernetes Secret the operator
  reads; nothing in `Cluster` YAML, Helm values or manifests may carry a password.
- **Two ways to bootstrap:** declarative CNPG resources (`Cluster` already declared;
  `Database` + `DatabaseRole`) vs. a bespoke bootstrap Job that runs SQL. The S15-29 plan
  names *either*, recorded in this ADR.
- **The Database CRD has no permissions field** (verified 2026-12-04 against the pinned
  operator 1.30.2 CRD schema: `databases.postgresql.cnpg.io` spec exposes `allowConnections`,
  `builtinLocale`, `cluster`, `collationVersion`, `connectionLimit`, `databaseReclaimPolicy`,
  `extensions`, `ensure`, `name`, `owner`, `reclaimPolicy`, `template`, `version` — no grants).
  Schema grants and default privileges cannot be declared in the manifests.
- **Idempotency.** Re-running the bootstrap must not break existing objects; the roles must be
  re-applied (right attributes), not re-created or reset.

## Decision

**1. Declarative CloudNativePG Database + DatabaseRole, no bespoke bootstrap Job.**

The database and both roles are declared as version-controlled CNPG resources
(`infra/postgresql/bootstrap/`), reconciled by the operator — the same declarative path as the
`Cluster` (ADR-028). The rejected alternative (a hand-rolled SQL bootstrap Job) was rejected for
the reasons ADR-028 already established for the Cluster: it would re-create what the operator
already owns (password reconciliation, role reconciliation, reclaim policy), be a second
mechanism to drift, and would embed the credential handling logic in a Job that must be deleted
after it runs — exactly the kind of bespoke step the declarative path avoids.

**2. Distinct roles, never one shared superuser.**

| Role | Consumer | Privileges | Credential |
|---|---|---|---|
| `agentflow` | initdb bootstrap owner (the database owner, CNPG `spec.owner`) | database owner (`CREATE` implicitly) | operator-managed `agentflow-app` Secret — **not** a consumer, never used by workloads |
| `agentflow_migrator` | Flyway Job (S15-31) | `LOGIN`, **no** superuser/createdb/createrole; schema `USAGE + CREATE`; default privileges for app on future tables/sequences | out-of-band Secret `agentflow-migrator-credentials` |
| `agentflow_app` | API/Workers (S15-30) | `LOGIN`, **no** superuser/createdb/createrole; schema `USAGE`; existing+future tables `SELECT/INSERT/UPDATE/DELETE`; sequences `USAGE` | out-of-band Secret `agentflow-app-credentials` |

The initdb bootstrap owner stays `agentflow` (it is the database owner, not a consumer).
Nothing in this decision grants the app role DDL rights.

**3. Credentials live out of band, in Kubernetes Secrets.**

Each role's password lives in a `kubernetes.io/basic-auth` Secret (`cnpg.io/reload: "true"`)
that the operator reads — never in Git, in the manifests, in Helm values, or in logs. The
bootstrap script creates the Secret only when missing and never overwrites it (re-running is a
no-op against a Secret that exists). The `agentflow-app` Secret (the bootstrap owner) is
**not** re-provisioned or re-created by this task — it is operator-managed and owned by the
cluster.

**4. Grants are applied out of band — `grants.sql` — because the Database CRD cannot declare them.**

The `Database` CRD (verified on the pinned operator 1.30.2) has no permissions/grants field.
Schema grants and default privileges for future tables/sequences therefore live in
`infra/postgresql/bootstrap/grants.sql` — an idempotent provisioning step run in-pod (peer auth
as the cluster superuser) by `scripts/bootstrap-roles.sh`. The app never gets `CREATE`,
`DROP`, `ALTER`, `TRUNCATE`, `Superuser`, `CREATE DATABASE` or role privileges; the migrator
gets `CREATE` on the schema (DDL) but no `CREATE DATABASE` and no superuser.

**5. Rotation is a runbook, not a script.**

Rotating a role's password = replacing the Secret's `password` key (same `username`). The
operator re-applies on the next reconcile — verified in the drill (the `rolpassword` hash
changed and the rotated credential authenticated through the read-write Service). The rotation
runbook (`docs/runbooks/postgresql-bootstrap.md`) spells out the procedure; the bootstrap
script is deliberately *not* the rotation path (it never overwrites an existing Secret).

## Consequences

- The bootstrap is declarative, gate-checked (`scripts/check-cnpg-bootstrap.sh`) and
  behaviorally verified (DDL for the migrator, DML-only for the app, negative probes for
  superuser/DDL/cross-role access) — see the devlog for the full evidence.
- The `agentflow-migrator-credentials` / `agentflow-app-credentials` Secrets are the single
  source of truth for the two roles' passwords; they are never in Git and never in the
  rendered manifests.
- Workloads (S15-30) read **only** the app Secret via `envFrom`/`secretRef` — the migrator
  Secret is consumed by the Flyway Job (S15-31) and nowhere else.
- The default-privilege boundary covers the *schema*: table-level ACLs for future tables are
  governed by `ALTER DEFAULT PRIVILEGES`, so every table created by the migrator in `public`
  automatically carries the app's DML + sequences USAGE — without per-table hand-maintaining.
  The accepted trade-off (documented in `infra/postgresql/bootstrap/README.md`): the app's DML
  also covers the Flyway metadata table (`flyway_schema_history`) — migration metadata, no secrets.
- The app role remains unable to reach any table it was never granted — cross-role access is
  not enforced by the app role but by the schema/default-privilege ACLs, which is the
  correct layer for a single-database profile.
- Not in scope: Keycloak credentials (the local profile runs Keycloak with an in-pod H2 — no
  database role for it), TLS (S15-33), NetworkPolicy (S15-33), the Flyway Job (S15-31),
  the app connectivity wiring (S15-30). Keycloak, if given a database in a prod-like profile,
  gets its own database and role — never the application schema.

## Status

Accepted 2026-12-04 (S15-29). Operator 1.30.2, chart `cloudnative-pg` 0.29.2 — re-verify the
compatibility matrix before any upgrade.
