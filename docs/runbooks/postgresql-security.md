# Runbook — PostgreSQL network access and TLS (S15-33)

Operational procedure for the network/TLS security of the CloudNativePG database in the
local/demo kind cluster: the ingress boundary, the TLS contract, the secret split and
rotation, and the secret-scan posture. The manifest contract lives in
[`infra/postgresql/networkpolicy/README.md`](../../infra/postgresql/networkpolicy/README.md)
(plus the S15-29 bootstrap contract — roles/credentials); the design record is
[ADR-028](../adr/ADR-028-postgresql-kubernetes.md) (§6 services/access, §8 secrets).

Scope: the `agentflow-data` namespace and the `agentflow` cluster (`agentflow-rw` read-write
Service). This runbook covers connection security — **who may exist** is the
[bootstrap runbook](postgresql-bootstrap.md), **where the database runs** is the
[cluster README](../../infra/postgresql/cluster/README.md), **recovery** is the
[backup/restore runbook](postgresql-backup-restore.md).

## The boundary, in one page

- All CNPG services (`agentflow-rw` / `agentflow-ro` / `agentflow-r`) are **ClusterIP** — no
  Ingress, no NodePort, no LoadBalancer, no external IP, no published ports. The database is
  not routable from outside the cluster; the only external path would be a port-forward
  (kubectl), which is an operator action and never a deployment contract.
- The `agentflow-postgresql` NetworkPolicy (`infra/postgresql/networkpolicy/`) admits ingress
  **only** from: the API / workflow-worker / ingestion-worker pods and the migration Job pod
  (release namespace `agentflow-local`, chart identity `app.kubernetes.io/name|instance:
  agentflow`, role from `api` / `workflow-worker` / `ingestion-worker` / `migrations`) on
  `5432`, and the monitoring scraper (future — the `:9187` metrics endpoint, no live target in
  the local cluster today). Everything else is denied by default.
- TLS is on **server-side** by the operator (`ssl: on`, self-signed CA, `CN=agentflow-rw`,
  SAN covering the three Services) and **client-side** by verify-full (the app and the
  migration Job verify the server certificate against the operator-generated CA and the
  hostname). Plain HTTP is never a supported shape.

## Verification

Read-only gate (no cluster access, no changes):

```bash
bash scripts/check-cnpg-network-policy.sh
# -> PASS — manifest shape, bounded ingress, no credential material, self-tests reject
#    planted tampering (ipBlock, wildcard, external namespace)
```

Live checks (kind cluster `agentflow-local`):

```bash
# The boundary is applied and shows the expected shape:
kubectl get networkpolicy -n agentflow-data -o yaml | head -40

# Services are ClusterIP-only (nothing published):
kubectl get svc -n agentflow-data -o jsonpath='{range .items[*]}{.metadata.name}{" "}{.spec.type}{" external="}{.spec.externalIPs}{"\n"}{end}'
# -> agentflow-rw ClusterIP external= ; agentflow-r ClusterIP external= ; agentflow-ro ClusterIP external=

# Server-side TLS — the handshake carries the operator-generated CA:
kubectl exec -n agentflow-data agentflow-1 -- openssl s_client -connect agentflow-rw:5432 -servername agentflow-rw </dev/null 2>/dev/null | openssl x509 -noout -subject -issuer
# -> subject=CN=agentflow-rw ; issuer=OU=agentflow-data, CN=agentflow

# Client-side verify-full through the read-write Service — temp pod with envFrom on the
# release-namespace mirrors (never printed):
#   - envFrom secretRef agentflow-app-credentials (runtime credential)
#   - the mounted CA at /etc/agentflow/db-ca/ca.crt
#   - psql -h agentflow-rw.agentflow-data -tAc 'SELECT version()'
# -> PostgreSQL 18.7 ...
```

## Failure diagnosis

| Symptom | Likely cause | Recovery |
|---|---|---|
| App/Job boots but fails the handshake (`SSL handshake failed`) | CA mount missing / wrong CA / wrong host | Check the mirror CA Secret (`agentflow-postgresql-ca-secret`) in the release namespace and the mounted file; verify the host is `agentflow-rw.agentflow-data` |
| `wrong identity` from an expected workload | The pod does not carry the expected labels (e.g. a re-render dropped `app.kubernetes.io/role`) | Check the rendered Pod labels (`kubectl get pod -o jsonpath='{.metadata.labels}'`); the ingress rule's podSelector is the same identity contract |
| `connection refused` from an allowed role | The policy got applied but the pod does not match the selector, or the service endpoint is down | `kubectl get svc,endpoints -n agentflow-data`; check the pod's own labels; check the policy applies to the current pod (podSelector labels) |
| A rotation changed the password but the app still works with the old one | Hikari pool hasn't re-established yet | The pool re-connects on the next acquire (S15-30); a restart is not required; verify with a temp pod |
| `openssl s_client` shows an impostor certificate | The cluster is mid-reconcile or a non-CNPG server is answering | Check `kubectl get cluster agentflow -n agentflow-data` and the pod name — the fail-closed contract is the operator's own |

## Rotation

### Application / migrator credential rotation

Secret replacement (never the bootstrap script — it creates only missing Secrets): see
[`docs/runbooks/postgresql-bootstrap.md`](postgresql-bootstrap.md) §2. In brief:

1. Generate a fresh password **out of band** (never on the command line).
2. Rewrite the role Secret's password key — same name, same username, same labels; never delete
   or recreate the Secret.
3. Wait for the operator to re-apply (`PasswordSecretChange` condition).
4. Replace the release-namespace mirror's password key too (same discipline — the bootstrap
   script re-populates the mirror only for a Secret it created; for a rotation, replace the
   mirror's key by hand): `agentflow-app-credentials` (app) / `agentflow-migrator-credentials` (Job).
5. Verify: a temp client pod using the rotated mirror credential answers `SELECT 1`.

### CA / server certificates

The CA and the server certificate are **operator-managed** — the operator issues, renews
and replaces them automatically (`agentflow-ca` / `agentflow-server`, `kubernetes.io/tls`).
Never hand-edit a certificate, never delete the CA Secret, never rotate the CA by hand.
The app mounts only the `ca.crt` from the mirror — never the private key. If the CA Secret
is lost, the recovery path is: re-apply the Cluster (the operator regenerates the CA), then
re-mirror the `ca.crt` (`scripts/bootstrap-roles.sh --release-namespace agentflow-local`).
Never bypass the operator by hand-rolling a CA.

### Backup credential rotation

The Garage key (`agentflow-backup`) is rotated per
[`docs/runbooks/garage-backup-restore.md`](garage-backup-restore.md); the CNPG-side
`ObjectStore` and its `agentflow-backup-credentials` Secret are untouched by the app rotation.

## Secret-scan posture

The contract, verified by the two gates (`scripts/check-cnpg-network-policy.sh`,
`scripts/check-helm-secrets.sh`) and the bootstrap gate (`scripts/check-cnpg-bootstrap.sh`):

- The NetworkPolicy and the other database manifests carry **no credential material** — a
  literal high-entropy value, a private-key literal or an API-key shape in the tree fails the gate.
- The chart renders only Secret **names** (`postgresql.tls.caSecretRef`), never values.
- The bootstrap script never puts a password on argv, in logs or on stdout — the password
  rides only in an ephemeral subprocess environment, and 0600 temp files are deleted on exit.
- Logs never carry a password or a connection string — the connection contract
  (`docs/deployment/postgresql.md`) documents the redacted-logging rule (host/username/name
  logged, password never).
- Rendered artifacts (`helm template`) carry no credential material — the render gate fails
  on a planted credential.

Never commit or log: passwords, connection strings with credentials, `ca.key`, backup
credentials, `PGPASSWORD` values, `agentflow-backup-credentials` material. If credential
material ever appears in a rendered artifact, a log or a manifest, treat it as a secret
leak: rotate the affected credential immediately (Secret replacement) and report the leak.

## Honest limits (not done, deliberately)

- **kindnet does not enforce NetworkPolicy at the packet level.** The rules are rendered,
  applied and gate-checked; the *live* denial of an unauthorized pod is provable only on a
  policy-enforcing CNI (Cilium/Calico). The demo cluster remains kind — the policy is the
  contract for the production topology.
- **The monitoring scraper is a contract, not live state.** No monitoring stack is installed
  (the operator's `monitoring.podMonitorEnabled` is `false`); the `:9187` rule matches nothing.
- **Egress is unrestricted by the policy** — a deny-all egress would break the WAL archiver
  plugin. Egress bounding is a separate, measured decision.
- **The external-exposure claim is by construction** — all services are ClusterIP, nothing is
  published, the namespace renders no Ingress — never by a probe from outside the cluster.

## Never do

- Never create an Ingress, NodePort or LoadBalancer for the database, and never publish
  the database ports to the host.
- Never bypass the NetworkPolicy by adding an ipBlock, a host or a CIDR to the ingress rules.
- Never hand-rotate the CA or the server certificate — the operator renews them.
- Never reference the admin (`agentflow-app` initdb-owner) credential from any app role or Job.
- Never copy the `agentflow-app` bootstrap-owner Secret into a consumer role.
- Never put a password in a manifest, a Helm value, a log line, a command line or an
  environment variable visible to untrusted processes.
- Never commit `.env` or any credential-bearing artifact — the repo carries only
  `.env.example` with placeholders.

## Ownership

Design record: [ADR-028](../adr/ADR-028-postgresql-kubernetes.md). Manifest contract:
[`infra/postgresql/networkpolicy/README.md`](../../infra/postgresql/networkpolicy/README.md).
Role/credential contract: [`infra/postgresql/bootstrap/README.md`](../../infra/postgresql/bootstrap/README.md)
(+ the [bootstrap runbook](postgresql-bootstrap.md)). Deployment reference:
[`docs/deployment/postgresql.md`](../deployment/postgresql.md).
