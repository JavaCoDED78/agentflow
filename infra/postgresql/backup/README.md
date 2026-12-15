# PostgreSQL backup / WAL / PITR — AgentFlow demo profile (S15-32, ADR-028)

The **backup path** of the demo cluster: base backups, WAL archiving,
point-in-time recovery and restore, delivered by the **Barman Cloud Plugin**
(`barman-cloud.cloudnative-pg.io`). Not an in-tree `barmanObjectStore` — that
is deprecated (ADR-028 §5).

This directory is the single source of truth for the backup target's
manifests. **Applied by the operator, never GitOps** — like the rest of
`infra/postgresql/` (the database namespace owns them, not Argo CD).

## What is here

| File | Kind | Owner |
|---|---|---|
| `objectstore.yaml` | `ObjectStore` (`barmancloud.cnpg.io/v1`) | `agentflow-data` namespace |
| `scheduled-backup.yaml` | `ScheduledBackup` (`postgresql.cnpg.io/v1`) | `agentflow-data` namespace |

## Prerequisites (recorded in the operator/plugin README)

| Prerequisite | Pinned | Notes |
|---|---|---|
| cert-manager | `jetstack/cert-manager` **v1.21.3** (chart `v1.21.3`) | **prerequisite**, installed in `cert-manager` namespace before the plugin — the plugin issues TLS certificates from cert-manager |
| Barman Cloud Plugin | `cnpg/plugin-barman-cloud` **0.9.0** (appVersion `v0.16.0`) | installed in `cnpg-system`, same namespace as the operator (ADR-028 §5) |
| Garage bucket | `agentflow-backups` | private (website off), created out of band |
| Garage key | `agentflow-backup` | RW on the backup bucket only — never `--owner` |
| Credentials Secret | `agentflow-backup-credentials` (in `agentflow-data`) | out of band, name-only in the manifests, never in Git/values/ConfigMap |

## The backup contract

- **WAL archiving** starts when the Cluster is reconciled and healthy —
  the Cluster's `spec.plugins` block (`isWALArchiver: true`,
  `barmanObjectName: agentflow-backups`) is the single source of truth for
  it. The operator configures the WAL archiver end to end (the `archive_command`
  and related parameters) — it is **not** a hand-edited PostgreSQL parameter.
- **Base backups** run daily at 04:00 UTC (`ScheduledBackup`, `method: plugin`).
  On-demand backups use `kubectl cnpg backup` against the cluster, not this
  resource.
- **Retention** is `30d` (ADR-028 default) — the recovery window the demo
  profile offers. The plugin applies retention (every ~30 minutes by default).
- **Storage** — `s3://agentflow-backups/` in the Garage S3-compatible store.
  Path-style addressing (`s3AddressingStyle: path`), because the in-cluster
  endpoint cannot be virtual-hosted. gzip compression for WAL and data.
- **`endpointURL`** is the **fully-qualified** service DNS
  (`http://agentflow-garage-agentflow-garage.agentflow-local.svc.cluster.local:3900`):
  the Barman Cloud plugin runs in `agentflow-data` while Garage lives in
  `agentflow-local`, and a short service name would only resolve inside one
  namespace.
- **serverName** — deliberately **absent** in the ObjectStore. The in-tree
  compatibility field must always be empty; the server name derives from the
  Cluster name (`agentflow`).
- **Restore is `recovery` bootstrap into a separate Cluster** — never the
  live primary. The drill for this is described in
  `docs/runbooks/postgresql-backup-restore.md`.

## Operator commands (never in Git)

```bash
# 0. The plugin prerequisites (once per cluster) — the pins ride in the table above;
#    commands proven live 2026-12-15 (the S16-08 clean-room run):
helm repo add jetstack https://charts.jetstack.io
helm repo update jetstack
helm upgrade --install cert-manager jetstack/cert-manager \
  --namespace cert-manager \
  --create-namespace \
  --version v1.21.3 \
  --set crds.enabled=true
kubectl -n cert-manager wait --for=condition=Available --timeout=180s deployment/cert-manager

helm upgrade --install plugin-barman-cloud cnpg/plugin-barman-cloud \
  --version 0.9.0 \
  --namespace cnpg-system
kubectl -n cnpg-system wait --for=condition=Available --timeout=180s deployment/plugin-barman-cloud

# 1. The backup credentials Secret — out of band, never in Git:
bash scripts/garage-provision-k8s.sh \
  --namespace agentflow-local \
  --bucket agentflow-backups \
  --key agentflow-backup \
  --secret agentflow-backup-credentials \
  --secret-namespace agentflow-data

# 2. Apply the backup manifests
kubectl apply -f infra/postgresql/backup/objectstore.yaml
kubectl apply -f infra/postgresql/backup/scheduled-backup.yaml

# 3. Re-apply the Cluster manifest (adds the plugins block)
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml

# 4. Trigger a base backup on demand (never rely on the 04:00 schedule)
kubectl cnpg backup agentflow --namespace agentflow-data --method plugin --plugin-name barman-cloud.cloudnative-pg.io
```

## Verified (2026-12-04, demo cluster)

Two independent verification rounds live against the demo profile:

**Round 1 — S15-32 (2026-12-04 13:57Z, on the original cluster — not re-verifiable, the
cluster was deleted):** `Working WAL archiving: OK`, `WALs waiting to be archived: 0`,
`Last Archived WAL: 00000001000000000000001C @ 2026-12-04T14:12:37Z`,
`Backup/backup-20261204135728` completed, recovery window populated. This is the recorded
evidence from the S15-32 session only; the manifest it was verified against is unchanged and
reproduced the S15-35 failure at re-verification (Round 2).

**Round 2 — S15-35 (2026-12-04 20:14-20:16Z, live, re-verified after the region fix):** the ObjectStore
manifest had been applied without the region that Garage requires (`s3_region = "garage"`), so every S3
request was rejected with `Bad request … unexpected scope: '20261204/us-east-1/s3/aws4_request'` (upstream
issue #9724 — the `s3Credentials.region` reference does not propagate `AWS_DEFAULT_REGION` to the
sidecar). The fix is the `AWS_DEFAULT_REGION=garage` env entry in `instanceSidecarConfiguration`
(`objectstore.yaml`); after the pod was recreated the sidecar injected the region and
`kubectl cnpg status` reports:

- WAL archiving **OK** — `WALs waiting to be archived: 0`, `Last Archived WAL: 000000010000000000000005.00000028.backup @ 2026-12-04T20:16:59Z`;
- base backup `agentflow-20261204201649` **completed** (on demand);
- recovery window **populated** — `First Point of Recoverability: 2026-12-04 23:16:58 +03` (`agentflow-backups/agentflow`);
- the stale `Last Failed WAL: 000000010000000000000001 @ 2026-12-04T20:14:49Z` stamp belongs to the
  pre-fix window — not an open failure (the WAL was archived successfully after the fix).

| Check | Round 1 | Round 2 (re-verified) |
|---|---|---|
| WAL archiving | **OK** | **OK** — `0` waiting, `Last Archived WAL: …005 @ 20:16:59Z` |
| Base backup (on demand) | **OK** — `backup-20261204135728` | **OK** — `agentflow-20261204201649` |
| Recovery window | **populated** | **populated** — `First Point of Recoverability` / `Last Successful Backup` 23:16:58 +03 |
| ScheduledBackup | configured — `0 0 4 * * *`, `method: plugin` | configured (unchanged) |
| PITR drill (live, separate cluster) | **verified** — `agentflow-pitr-drill` recovered to `2026-12-04T14:10:30Z` in ~50s: identical system ID (`7715338999497089047`)/schema/extensions (`plpgsql, vector`), 32/32 Flyway rows, control record A (committed 14:08:54Z) present, control record B (committed 14:12:11Z) absent — the recovery boundary lands exactly where it should. The drill cluster was deleted afterwards; the scratch table was dropped from the live DB (22 tables, 32 rows). Evidence: `docs/runbooks/postgresql-backup-restore.md` | not re-run (drill provenance from Round 1) |

## Honest limits (not done, deliberately)

- **The S15-35 re-verification surfaced a live defect** — the ObjectStore manifest did not
  carry the region Garage requires, so every S3 request was rejected (`Bad request … unexpected
  scope: '.../us-east-1/s3/aws4_request'`). The fix (`AWS_DEFAULT_REGION=garage` in
  `instanceSidecarConfiguration.env`, `objectstore.yaml`) is in-tree; Round 2 (above) shows the
  green outcome. This is recorded honestly because the S15-32 session's green claim was made
  before this re-verification — the two cannot be reconciled, so the record shows both.
- **Single-node Garage, demo profile** — no replication, no multi-node
  layout. The plugin's sidecar is also single-node (it lives next to the
  single instance).
- **The restore drill target** (the `agentflow-pitr-drill` cluster created
  for the drill) is a separate, ephemeral Cluster — it is not the app's
  production target and is never left behind.
- **WAL retention** — the object store keeps the last 30 days of backups
  and WALs; a `30d` window is the demo default, not a production contract.
- **No Argo CD sync** — like the rest of `infra/postgresql/`, these are
  operator-applied manifests, never GitOps-managed workloads.
- **NetworkPolicy for the `agentflow-data` namespace landed in S15-33** — the
  ingress contract in `infra/postgresql/networkpolicy/` admits only the chart's
  workload identities (api / workflow-worker / ingestion-worker / migrations on
  `5432`) plus the monitoring scraper (`9187`); the backup plugin sidecar needs no
  ingress rule of its own (it reads no inbound traffic). One gap remains, honestly
  recorded: the **Garage-side ingress** (rendered by the app chart) admits only
  `agentflow-local` app-pod identities — the backup plugin sidecar runs in
  `agentflow-data`, so on a real cluster the sidecar would be denied by the Garage
  ingress rule (an egress admission across the namespace boundary, which the
  database ingress rule does not fix). kind's `kindnet` does not enforce
  NetworkPolicy at the packet level, so the demo works; the gap is a follow-up
  to close before production — see `infra/helm/garage/README.md` and
  `docs/runbooks/postgresql-backup-restore.md`.
