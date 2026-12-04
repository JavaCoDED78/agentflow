# Runbook — PostgreSQL bootstrap: roles, credentials, grants (S15-29)

Operational procedure for (re)bootstrapping the roles/credentials the AgentFlow profile
runs against, and for rotating the app or migrator credential. The manifests/Secret
contract live in [`infra/postgresql/bootstrap/README.md`](../../infra/postgresql/bootstrap/README.md);
the design record lives in [`ADR-029`](../adr/ADR-029-postgresql-bootstrap-roles-credentials.md).

Scripts referenced: `scripts/bootstrap-roles.sh` (apply + verify), `scripts/check-cnpg-bootstrap.sh`
(read-only acceptance gate). Both are `bash` + `kubectl` + `python3`, idempotent.

## 1. Bootstrap from a clean profile

```bash
bash scripts/bootstrap-roles.sh --release-namespace agentflow-local
```

What it does (idempotent — re-running is a safe no-op against existing objects):

1. Validates the `agentflow` cluster is in healthy state.
2. Creates `agentflow-migrator-credentials` and `agentflow-app-credentials`
   (`kubernetes.io/basic-auth`, `cnpg.io/reload: "true"`) when missing — a fresh random
   password (never printed, never in Git). Existing Secrets are left untouched.
3. Applies the three manifests (`database.yaml`, `database-role-migrator.yaml`,
   `database-role-app.yaml`) — the operator reconciles the database and both roles.
4. Polls `pg_roles` until both roles appear with the expected attributes
   (login, no superuser/createdb/createrole) and the `vector` extension is present.
5. Applies `grants.sql` in-pod (peer auth) — schema `USAGE + CREATE` for the migrator,
   schema `USAGE` for the app, existing-table DML + default privileges for future tables.
6. Behaviorally verifies: migrator creates a scratch table; a temporary client pod reads only
   `agentflow-app-credentials` and is verified to succeed on DML and to be blocked on DDL,
   DROP, CREATE DATABASE and cross-role access.
7. Mirrors the release-namespace Secrets (`agentflow-app-credentials` /
   `agentflow-migrator-credentials` / `agentflow-postgresql-ca-secret`) into the release
   namespace (S15-31) — the release's per-role `envFrom` secretRefs cannot reference a
   cross-namespace Secret. The mirror is created only when missing (never overwritten),
   never printed, never logged, never written into Git.

On a fresh cluster the first run can take 1–3 minutes while the operator reconciles.

## 2. Rotating the app or migrator credential

The rotation path is **Secret replacement**, not the bootstrap script — the script never
overwrites an existing Secret.

```bash
# 1. Generate a new password OUT OF BAND (never on the command line):
#      export AGENTFLOW_PW="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
# 2. Rewrite the Secret's password key (same name, same username, same labels — keep
#    cnpg.io/reload: "true"). Do NOT delete or recreate the Secret:
kubectl apply -f <secret-manifest.yaml>
unset AGENTFLOW_PW
# 3. Wait for the operator to re-apply the new hash:
kubectl get databaserole agentflow-app -n agentflow-data \
  -o jsonpath='{.status.conditions[?(@.type=="PasswordSecretChange")].lastTransitionTime}'
# 4. Propagate the rotated password to the release namespace — re-run the bootstrap with
#    the mirror flag: bash scripts/bootstrap-roles.sh --release-namespace agentflow-local
# 5. Verify the rotated credential authenticates through the read-write Service:
#    a temp client pod with envFrom secretRef for the rotated Secret must answer SELECT 1
```

- Rotation is **not** instantaneous (the operator re-applies within seconds — the
  `PasswordSecretChange` condition's `lastTransitionTime` is the signal).
- The app must re-establish connections after the rotation: its Hikari pool re-connects on
  the next acquire. The connection contract (S15-30) owns the liveness/readiness story —
  the rotation runbook only guarantees the password, not the connection policy.
- The app never needs the migrator password (and vice versa) — do not copy the migrator
  credential into the app Secret.

Verified in S15-29: the rotation drill replaced the app Secret's password with a fresh one,
the operator re-applied the new hash, the rotated credential authenticated through the
read-write Service, and the scratch verification artifacts were cleaned up.

## 3. Failures and recovery

| Symptom | Likely cause | Recovery |
|---|---|---|
| `cluster is not in healthy state` | Cluster not ready | `kubectl get cluster agentflow -n agentflow-data`; `kubectl cnpg status agentflow -n agentflow-data` |
| `the operator did not reconcile both roles` | Operator backlog or CRD/webhook failure | `kubectl cnpg status agentflow -n agentflow-data`; `kubectl describe databaserole ...`; check the cnpg-system logs |
| `vector extension is missing` | The operator re-applied the Database manifest but the extension is not present | `kubectl get databases.postgresql.cnpg.io agentflow -n agentflow-data -o yaml`; `kubectl exec -n agentflow-data <pod> -- psql -U postgres -d agentflow -c "\\dx"` |
| `migrator could not create a scratch table` | Schema grant missing or the operator reset the role | Re-apply `grants.sql` (the bootstrap script does it); verify `\du agentflow_migrator` and `\dn+ public` |
| `insert: DENIED` / `select: DENIED` (app role) | Schema `USAGE` or the default privileges are missing | Re-apply `grants.sql`; verify `has_schema_privilege('agentflow_app','public','USAGE')` |
| `create-table: NOT BLOCKED (bad)` | The app role somehow gained DDL rights — **a security failure** | Stop. Verify the role's attributes via `\du agentflow_app`, check the DatabaseRole spec, and inspect the migration state. Do not continue. |
| Rotation: old password still authenticating | Operator has not re-applied yet | Wait; check the `PasswordSecretChange` condition; re-check the `rolpassword` hash in `pg_authid` |
| Secret missing after a re-apply | The apply deleted/recreated the Secret (should never happen) | Do NOT recreate the password manually — the bootstrap script re-creates a Secret only when missing; after a re-apply add the new password and re-run `scripts/bootstrap-roles.sh` |

## 4. Never do

- Never put a password in: a manifest, a Helm value, a Git file, a log line, a command line
  argument, an environment variable visible to untrusted processes.
- Never hand-edit the `agentflow_migrator`/`agentflow_app` roles in SQL — the operator
  reconciles them (a hand-edit is reset on the next reconcile).
- Never delete a role resource — `reclaimPolicy: retain` is the deliberate choice.
- Never reuse the `agentflow-app` bootstrap-owner Secret as a consumer credential — the app
  consumes `agentflow-app-credentials`.

## Ownership

Design record: [ADR-029](../adr/ADR-029-postgresql-bootstrap-roles-credentials.md).
Manifest contract and the grants trade-offs:
[`infra/postgresql/bootstrap/README.md`](../../infra/postgresql/bootstrap/README.md).
Connection security (TLS / NetworkPolicy) is owned by S15-33 — see
[`docs/runbooks/postgresql-security.md`](postgresql-security.md); this runbook is about *who*
the database carries, not *how they connect*.
