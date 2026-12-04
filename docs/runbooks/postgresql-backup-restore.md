# PostgreSQL backup / restore / PITR — AgentFlow demo profile (S15-32)

The operational runbook for the CNPG + Barman Cloud Plugin backup path.
It covers the **live demo cluster** (single-instance `agentflow` in
`agentflow-data`, WAL archiving + daily base backups + 30d retention), the
failure diagnosis paths, and the restore evidence from the S15-32 drill.

**Scope (demo profile).** One primary, one node, Garage as the S3-compatible
store, `agentflow-pitr-drill` as the ephemeral drill target. Not a
production HA story — see the limits at the bottom.

For the manifest-level reference (ObjectStore, ScheduledBackup, the plugin
configuration, the credentials handling), see
[`infra/postgresql/backup/README.md`](../../infra/postgresql/backup/README.md).

## The backup contract (operator view)

| Aspect | Value |
|---|---|
| Base backups | daily 04:00 UTC — `ScheduledBackup/agentflow-backup` (`method: plugin`) |
| On-demand base backup | `kubectl cnpg backup agentflow --namespace agentflow-data --method plugin --plugin-name barman-cloud.cloudnative-pg.io` |
| WAL archiving | Continuous — the Cluster's `spec.plugins` block (`isWALArchiver: true`, `barmanObjectName: agentflow-backups`) |
| Retention | `30d` (plugin-applied, every ~30 min; the recovery window) |
| Restore | `recovery` bootstrap into a **separate** Cluster — never in place on the primary |
| ObjectStore | `s3://agentflow-backups/` (Garage, path-style, fully-qualified endpoint) |

## RPO / RTO (targets, not guarantees)

The demo profile's targets — measured and recorded, not promised:

- **RPO (recovery point objective)** — the base backup runs daily at 04:00 UTC, but the recovery window is bounded by WAL retention (30d): a restore can land at **any point within the retained WAL window**, not only at the last base backup. The contract: target point-in-time recovery to the latest archived WAL, with the base backup as the anchor. WAL archiving is continuous (not periodic), so the effective RPO is bounded by the archiving cadence, not the 04:00 schedule — the honest statement is: **RPO target is minutes (continuous WAL archiving), not the daily base backup interval.**
- **RTO (recovery time objective)** — a fresh `recovery` bootstrap into a separate Cluster reached `Ready` in **~50 s** on the kind cluster with a 5Gi PVC (the S15-32 drill, 2026-12-04 14:14Z) and in **~88 s** on the S15-34 recovery drill (2026-12-04, scratch recovery Cluster rebuilt from the verified backup — see [`docs/testing/postgresql-kubernetes-recovery.md`](../testing/postgresql-kubernetes-recovery.md)). That is a target to re-measure, not a guarantee — the numbers were measured once on warm kind clusters; no multi-node and no production-grade PVC-loss scenario was measured (see the honest limits in the recovery doc).
- These are **targets, not guarantees**: no measured production-grade RPO/RTO exists for this demo profile. The honest record is the single measured drill (below) plus the contract.

## What "healthy" means (backup status)

```bash
kubectl cnpg status -n agentflow-data agentflow
```

Healthy = the following (verified 2026-12-04 — both rounds):

**Round 1 — S15-32, original cluster (not re-verifiable):**

```text
ObjectStore / Server name:      agentflow-backups/agentflow
First Point of Recoverability:  2026-12-04 16:53:36 +03
Last Successful Backup:         2026-12-04 16:57:37 +03
Last Failed Backup:             -
Working WAL archiving:          OK
WALs waiting to be archived:    0
Last Archived WAL:              00000001000000000000001E   @   2026-12-04T14:22:38Z
Last Failed WAL:                000000010000000000000014   @   2026-12-04T13:52:00Z  (stale display lag — see below)
```

**Round 2 — S15-35, live re-verification (2026-12-04 20:14-20:16Z, post-region-fix):**

```text
ObjectStore / Server name:      agentflow-backups/agentflow
First Point of Recoverability:  2026-12-04 23:16:58 +03
Last Successful Backup:         2026-12-04 23:16:58 +03
Last Failed Backup:             -
Working WAL archiving:          OK
WALs waiting to be archived:    0
Last Archived WAL:              000000010000000000000005.00000028.backup   @   2026-12-04T20:16:59Z
Last Failed WAL:                000000010000000000000001   @   2026-12-04T20:14:49Z  (pre-fix window — stale stamp)
```

Red flags to investigate:

| Signal | Meaning | What to check |
|---|---|---|
| `Working WAL archiving: Failing` | archive errors — usually auth, endpoint or network | plugin sidecar logs (`agentflow-1 -c plugin-barman-cloud`); the Secret (`agentflow-backup-credentials`); the `endpointURL` (must be the fully-qualified DNS name) |
| `WALs waiting to be archived: N>0` | archiving backlog | sidecar log for the last error; confirm the Garage bucket is reachable |
| `No recovery window information found` | ObjectStore status not refreshed | usually a race between an `kubectl apply` of the ObjectStore and the plugin's status update — wait one retention cycle (~30 min) or re-apply the ObjectStore; check the sidecar log for "object has been modified" |
| `Last Failed Backup` populated | backup failure | sidecar log; check the ObjectStore/Secret/endpoint |
| `Last Failed WAL` stamp | stale display lag from the mismatch windows (the endpoint fix, then the region fix — see the failure table) — the WAL was archived successfully after the fix; do not treat it as an open failure | cross-check `cnpg status` + the sidecar log for the corresponding successful archive |

## Failure diagnosis (by cause)

| Symptom | Cause | Fix |
|---|---|---|
| `Invalid header value ... Credential=<keyID>\n/...` | **trailing newline in the Secret values** — `kubectl --from-file` preserves the file content; the AWS SDK embeds the newline in the `Authorization` header | delete the Secret, re-provision — **after** the provisioning script fix (`scripts/garage-provision-k8s.sh` writes values as-is, no trailing newline). Never reuse a Secret created with the buggy script |
| `Could not connect to the endpoint URL ...` | **short service name** in `endpointURL` (the plugin runs in `agentflow-data`, Garage lives in `agentflow-local` — a short name only resolves in one namespace) | set `endpointURL` to the fully-qualified service DNS name; re-apply the ObjectStore; the sidecar caches the endpoint — let the instance reconcile |
| `Bad request when accessing bucket 'agentflow-backups'` (`unexpected scope: '<date>/us-east-1/s3/aws4_request'` — Garage expects `garage`) | **no region configured for the sidecar** — Garage pins `s3_region = "garage"`, so S3 requests must be signed with region `garage`. The ObjectStore `s3Credentials.region` reference does **not** propagate `AWS_DEFAULT_REGION` to the sidecar (upstream issue #9724) | add `instanceSidecarConfiguration.env` with `AWS_DEFAULT_REGION: "garage"` (see `objectstore.yaml`); re-apply and **restart the instance pod** so the env is injected; verify `Working WAL archiving: OK`. The stale `Last Failed WAL` stamp belongs to the pre-fix window, not an open failure |
| `No recovery window information found` / status not refreshed | a race between an `kubectl apply` of the ObjectStore and the plugin's status update (the object was modified → the plugin's status update is skipped) | re-apply the ObjectStore; wait one retention cycle (~30 min); confirm `First Point of Recoverability` / `Last Successful Backup` populate |
| `No instances are present` / Ready=False | instance not up | `kubectl -n agentflow-data get cluster agentflow -o jsonpath='{.status.conditions}'`; instance logs |
| `Restore error ... recovery target was not reached` | recovery target timestamp is in a window with **no transaction** after it — PostgreSQL stops at the first transaction after the target and fails if none exists | choose the target timestamp so that a real commit exists after it (see the drill, below) |

## Restore drill (PITR at a chosen timestamp) — evidence

**Verified 2026-12-04** (the S15-32 drill, demo cluster). The drill writes a
scratch control table, forces a WAL switch, and recovers the cluster to a
target time between two control commits — then checks that the recovery
boundary lands exactly where it should.

### 1. Control records (live cluster)

```sql
CREATE TABLE pitr_drill_control (id int PRIMARY KEY, note text,
                                 written_at timestamptz NOT NULL DEFAULT now());
INSERT INTO pitr_drill_control (id, note) VALUES (1, 'pitr-drill-control-write');    -- 14:08:54Z
CHECKPOINT;
INSERT INTO pitr_drill_control (id, note) VALUES (2, 'pitr-drill-control-write-B');   -- 14:12:11Z
SELECT pg_switch_wal();   -- force the WAL switch so segment 01C is archived
```

Wait for the WAL archive to pick up the switch:
`kubectl cnpg status -n agentflow-data agentflow` →
`Last Archived WAL: 00000001000000000000001C @ 2026-12-04T14:12:37Z`.

Control points (the anchor for the drill):
- **row A** (`id=1`) committed at `14:08:54Z`
- **row B** (`id=2`) committed at `14:12:11Z`
- target timestamp: **`2026-12-04T14:10:30Z`** — between A and B

### 2. Restore into a separate cluster

```yaml
apiVersion: postgresql.cnpg.io/v1
kind: Cluster
metadata:
  name: agentflow-pitr-drill
  namespace: agentflow-data
spec:
  instances: 1
  storage: { size: 5Gi }
  bootstrap:
    recovery:
      source: origin
      recoveryTarget:
        targetTime: "2026-12-04T14:10:30Z"
  externalClusters:
    - name: origin
      plugin:
        name: barman-cloud.cloudnative-pg.io
        parameters:
          barmanObjectName: agentflow-backups
          serverName: agentflow
```

Wait for `Ready=True`.

### 3. Evidence — the drill verified the boundary

| Check | Expected | Observed (14:14Z) |
|---|---|---|
| Cluster Ready | `Ready=True` | `Cluster is Ready` (reason `ClusterIsReady`) |
| System ID | identical to the source cluster | `7715338999497089047` — **same as the primary** |
| Extensions | `plpgsql`, `vector` | `plpgsql, vector` ✓ |
| `flyway_schema_history` rows | 32 | `32` ✓ |
| `pitr_drill_control` rows | 1 — only row A (`id=1`) | `1` row, id=`1` only ✓ (row B absent) |
| Latest flyway version | `3.3.31` | `3.3.31` ✓ |
| Tables | same 22 app tables + the scratch control table | identical list to the live DB ✓ |

The drill cluster was **deleted** after verification; the `pitr_drill_control`
table and both rows were dropped from the live DB afterwards (22 tables,
32/32 Flyway rows — the live DB is back to its pre-drill state).

### 4. What this drill proves

- the plugin **wrote a base backup** (`backup-20261204135728`, `backupId: 20261204T135728`)
- **WAL archiving** is live and continuous (`WALs waiting: 0`)
- **PITR at a chosen timestamp** restores a cluster whose state matches the
  target boundary exactly — schema, extensions and Flyway history identical,
  control record A present, control record B absent
- the recovery went through the **object store** (externalClusters →
  `agentflow-backups`), not the PVC — the backup is outside the source
  failure domain

## Honest limits

- **Single-node, demo profile.** No multi-node layout, no replication, no
  standby. The plugin sidecar lives next to the single instance.
- **Retention is 30d** — a demo default, not a production contract.
- **No Argo CD sync** — these are operator-applied manifests.
- **The drill is manual** — it is not automated in CI. Its evidence lives
  in this runbook, not in a green test.
- **`Last Failed WAL` stamp** — a stale display lag from the mismatch windows
  (the endpoint fix, and now the region fix — see the failure table), not an open failure.
  Round 2 (2026-12-04 20:14-20:16Z) shows the stamp `000000010000000000000001` from the
  pre-fix window; the WAL archived successfully after the fix.
- **The database-side NetworkPolicy landed in S15-33** (`infra/postgresql/networkpolicy/`) —
  the ingress contract admits only the chart's workload identities and the monitoring scraper.
  The remaining gap is on the **Garage side**: the Garage chart (S15-25) admits only
  `agentflow-local` app-pod identities, so the backup plugin sidecar in `agentflow-data` is not
  admitted on a real cluster — the demo works because kind's `kindnet` does not enforce
  NetworkPolicy at the packet level. See `infra/postgresql/backup/README.md` and
  `docs/runbooks/postgresql-security.md`.
- **Restore into a "separate cluster" is verified in-place** — the drill
  cluster is created and deleted with the live cluster untouched; it is not a
  standby promotion.
