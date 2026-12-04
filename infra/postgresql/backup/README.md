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
# 1. The backup credentials Secret — out of band, never in Git:
bash scripts/garage-provision-k8s.sh \
  --namespace agentflow-local \
  --bucket agentflow-backups \
  --key agentflow-backup \
  --secret agentf...als --new-key agentf...als \
  --namespace agentflow-data

# 2. Apply the backup manifests
kubectl apply -f infra/postgresql/backup/objectstore.yaml
kubectl apply -f infra/postgresql/backup/scheduled-backup.yaml

# 3. Re-apply the Cluster manifest (adds the plugins block)
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml

# 4. Trigger a base backup on demand (never rely on the 04:00 schedule)
kubectl cnpg backup agentflow --namespace agentflow-data   --method plugin --plugin-name barman-cloud.cloudnative-pg.io
```

## Verified (2026-12-04, demo cluster)

| Check | Status |
|---|---|
| WAL archiving | **OK** — `Working WAL archiving: OK`, `WALs waiting to be archived: 0`, `Last Archived WAL: 00000001000000000000001C @ 2026-12-04T14:12:37Z` (`kubectl cnpg status`) |
| Base backup (on demand) | **OK** — `Backup/backup-20261204135728` (`backupId: 20261204T135728`) completed |
| Recovery window | **populated** — `firstRecoverabilityPoint` / `lastSuccessfulBackupTime` in the ObjectStore status (`agentflow`) |
| ScheduledBackup | configured — `0 0 4 * * *`, `method: plugin` |
| PITR drill (live, separate cluster) | **verified** — `agentflow-pitr-drill` recovered to `2026-12-04T14:10:30Z` in ~50s: identical system ID (`7715338999497089047`)/schema/extensions (`plpgsql, vector`), 32/32 Flyway rows, control record A (committed 14:08:54Z) present, control record B (committed 14:12:11Z) absent — the recovery boundary lands exactly where it should. The drill cluster was deleted afterwards; the scratch table was dropped from the live DB (22 tables, 32 rows). Evidence: `docs/runbooks/postgresql-backup-restore.md` |

## Honest limits (not done, deliberately)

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
