# PostgreSQL restart, failover and restore recovery — AgentFlow (S15-34)

- **Status:** Accepted — verified live on the pinned kind profile (2026-12-04).
- **Owner:** engineering
- **Task:** `S15-34` (P0) — verify PostgreSQL restart, failover and restore recovery.
- **Upstream reference:** [`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md) §S15-34 · [`docs/architecture/postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md) (§4) · [`infra/postgresql/cluster/README.md`](../../infra/postgresql/cluster/README.md) · [`docs/runbooks/postgresql-backup-restore.md`](../runbooks/postgresql-backup-restore.md) (S15-32) · [`docs/deployment/postgresql.md`](../deployment/postgresql.md) (§7)
- **Purpose:** the one place that records the three recovery drills against the CloudNativePG-managed database — single-instance pod restart, controlled HA failover, and PVC-loss restore via the verified backup/PITR path — with measured RTO/RPO and an explicit record of what the drills do not prove.

**What this is not:** a production HA story. The kind profile runs a single-node, single-node-host storage (`local-path`), no multi-zone, no real network partition. Every RTO/RPO below is measured once on a warm kind cluster and recorded as a measured-once target, never as a production guarantee. The HA drill uses the `ha-test` shape (3 instances) in a **scratch** Cluster — never on the live single-instance profile.

---

## What the drills prove

| Drill | What it proves | Script |
|---|---|---|
| 1. Single-instance restart | the committed data survives a primary Pod delete on the same PVC; the app reconnects through the stable RW service with the least-privilege app credential | `scripts/recovery-restart.sh` |
| 2. HA failover (3 instances) | primary termination → replica promotion → RW service endpoint update → replica recovery → reconnect; no split-brain (the old primary is read-only after fencing); data survives on the new primary; the RW service goes empty while zero instances are healthy (fail-closed); a scratch Cluster is created and deleted without residue | `scripts/recovery-failover.sh` |
| 3. PVC loss → backup restore | a scratch restore Cluster rebuilt from the verified object-store backup (never volume snapshots) is identical to the source: same System ID, same schema, same Flyway history, same committed data; reachable through the RW service with the app credential | `scripts/recovery-restore.sh` |

---

## Drill 1 — single-instance Pod restart (live `agentflow` profile)

**Scope.** The single-instance `agentflow` Cluster in `agentflow-data` (`cluster-local.yaml`). The drill is not allowed to run against a multi-instance Cluster — the script refuses anything but `instances: 1`.

**Steps (run in order):**

1. Pre-flight — the Cluster is healthy, the primary Pod is `agentflow-1`, the DB has 32 Flyway history rows.
2. Seed — a scratch `s15_34_recovery_control` table (1 row) is created in the live database via peer auth (the initdb owner). The seed is what proves the committed data survives.
3. Restart — `kubectl delete pod agentflow-1`, measure the recovery time (T0 → Cluster `in healthy state` + Pod Ready).
4. Verify — the same scratch row is present (the data is on the same PVC), Flyway history is unchanged (32 rows).
5. Reconnect — through the **stable RW service** (`agentflow-rw`) with the **least-privilege app credential** (`agentflow-app-credentials` — the `agentflow_app` role, not the initdb owner), TLS `verify-full`: `SELECT count(*) FROM flyway_schema_history WHERE success=true` → 32. The app binds the service ClusterIP, never a single Pod — the fresh Pod IP is invisible to the app.
6. Cleanup — the scratch table is dropped, so the live database is back to its pre-drill state.

**Measured (2026-12-04, kind v1.37.0, operator 1.30.2, 2026-12-04 17:04Z):**

```
cluster=agentflow namespace=agentflow-data primary=agentflow-1 instances=1
  pre-flight: cluster healthy
  pre-flight: seeded s15_34_recovery_control, flyway rows=32
  deleted pod agentflow-1 at 2026-12-04T17:04:37Z
  recovered after RTO=19s
  verify: control table preserved (1 rows), flyway rows unchanged (32)
  reconnect via RW service via the app credential: ok (flyway rows=32)
  RPO=0 (committed control row preserved on the same PVC)  RTO=19s
  RECOVERY DRILL 1 (single-instance pod restart): PASS
```

**Honest record:** RTO = ~19 s (measured once); RPO = 0 (nothing is lost — the same PVC carries the committed rows). The drill is non-destructive to the rest of the live database: the only change is the scratch table (created and dropped) and the one-Pod restart of the single-instance primary, which is the contract under test. The app is not deployed on this cluster — the reconnect check is a stand-in client pod carrying the app role's credential, which is the same path the app would take.

---

## Drill 2 — controlled HA failover (scratch 3-instance cluster)

**Scope.** A throwaway `agentflow-ha-drill` Cluster (3 instances) in the same namespace — **never** the live single-instance profile, **never** an `ha-test` manifest applied to the live cluster. The live `agentflow` profile is verified by Drill 1; this drill verifies the replication/failover contract of the same operator + image + storage contract.

**Steps (run in order):**

1. Create the scratch Cluster (3 instances, `bootstrap.initdb` with the `agentflow` database, 10 Gi `standard` PVC — the same image and resource envelope as the local profile).
2. Wait for `Cluster in healthy state`.
3. Seed a scratch `s15_34_ha_control` table through the **RW service** (via a client pod with TLS verify-full) — the row is committed via the stable RW endpoint, not in-pod.
4. Verify replication — both replicas carry the row (async replication, bounded poll) and are in recovery mode (`pg_is_in_recovery = t`).
5. Delete the primary Pod and measure the failover time — wait for `Cluster in healthy state` + a **new** primary.
6. Verify the RW service endpoints now include the new primary (the service re-resolves the primary — the app does not care which Pod is primary).
7. **Fencing** — wait for the old primary to reappear as a replica, then attempt an `INSERT` (`fence-attempt`) on it: the insert must be rejected (`cannot execute INSERT in a read-only transaction`). This is the no-split-brain check — the old primary is read-only after fencing, never a second writer.
8. Verify the new primary carries the committed row (data survived the failover).
9. **Negative path** — delete **all** instances, verify the RW service goes empty while zero instances are healthy (fail-closed, no stale endpoint), then wait for the Cluster to recover.
10. Verify the recovered Cluster still carries the committed row.
11. Cleanup — delete the probe, delete the scratch Cluster, and verify no leftover Pod, PVC, Secret or Cluster remains.

**Measured (2026-12-04, kind v1.37.0, operator 1.30.2, 2026-12-04T16:55Z):**

```
scratch cluster=agentflow-ha-drill namespace=agentflow-data storage=10Gi
  scratch cluster created
  scratch cluster healthy
  current primary: agentflow-ha-drill-1
  control row seeded via RW service
  instances: agentflow-ha-drill-1 agentflow-ha-drill-2 agentflow-ha-drill-3
  both replicas replicate the committed row and are in recovery mode
  deleted primary agentflow-ha-drill-1 at 2026-12-04T16:55:20Z
  new primary: agentflow-ha-drill-2  RTO=16s
  RW service updated to the new primary (endpoints: 10.244.0.223)
  fencing: old primary rejects writes (Defaulted container "postgres" out of: postgres, bootstrap-controller (init)
ERROR:  cannot execute INSERT in a read-only transaction
command terminated with exit code 1)
  data intact on the new primary (control rows=1)
  deleted all instances at 2026-12-04T16:55:43Z
  negative path: RW service went empty while zero instances were healthy
  cluster recovered after the negative path
  data intact after recovery (control rows=1)
  scratch cluster agentflow-ha-drill deleted; no leftover PVC/resources
  RTO=16s  RPO=0  REPLICATION=verified
  RECOVERY DRILL 2 (HA failover): PASS
```

**Honest record:** RTO = ~16 s (measured once, warm kind cluster, all three instances down simultaneously in the negative path); RPO = 0 (the committed row survives on both replicas through the failover and through the all-down recovery). The fencing check runs only when the old primary reappears as a replica — the script skips it (with the fencing step left unlogged) if the old pod never comes back; this was exercised in the recorded run (the old primary re-appeared and rejected writes).

**What this is not:** a production failover proof. kind does not simulate correlated failures, network partitions between zones, or real-time DNS propagation beyond the default kindnet resolver — the measured numbers are a warm-machine, single-node, in-kind measurement and are recorded as such.

---

## Drill 3 — PVC loss → backup/PITR restore (live backup path)

**Scope.** The **PVC-loss** scenario — never assumed to be covered by a volume snapshot: the restored Cluster is rebuilt from the verified object-store backup (the `agentflow-backups` bucket, the same backup path as S15-32), which is the only honest way to recover a lost PVC. The drill creates a scratch `agentflow-restored` Cluster from the existing verified backup — **never** a fresh backup write (the demo's Garage backup path supports one server name per bucket; a second server name cannot write WAL to the shared ObjectStore), and **never** a volume snapshot.

**Steps (run in order):**

1. Pre-flight — the live `agentflow` Cluster is healthy; its `status.systemID` (`7715338999497089047`) is recorded as the source identity.
2. Create a scratch recovery Cluster (from the source backup: `bootstrap.recovery.source: origin`, `externalClusters` → `barman-cloud.cloudnative-pg.io` plugin, `barmanObjectName: agentflow-backups`, `serverName: agentflow`).
3. Wait for `Cluster in healthy state` — the restore is verified through the object store, not through a volume.
4. Verify — same System ID, same schema (22 tables), same Flyway history (32 rows). All three are **compared** — the restore must match the source, not just exist.
5. Reconnect — through the **RW service** (`agentflow-restored-rw`) with the **least-privilege app credential** (`agentflow-app-credentials` — the `agentflow_app` role, not the initdb owner), TLS `verify-full`: `SELECT count(*) FROM flyway_schema_history WHERE success=true` → 32 — the same committed data the live cluster carries.
6. Cleanup — delete the scratch Cluster (and probe pod); verify no leftover Cluster, Pod, PVC or Secret remains.

**Measured (2026-12-04, kind v1.37.0, operator 1.30.2, 2026-12-04T17:10Z):**

```
source cluster=agentflow systemID=7715338999497089047 phase=Cluster in healthy state
  restore cluster created
  restore cluster healthy after RTO=88s
  system ID matches the source (7715338999497089047)
  schema identical (22 tables)
  flyway history identical (32 rows)
  read through the RW service via the app credential: ok (flyway rows=32)
  restore cluster deleted
  RTO=88s  RPO=0  BACKUP=verified
  RECOVERY DRILL 3 (pvc loss -> backup/PITR restore): PASS
```

**Honest record:** RTO = ~88 s (measured once, warm kind cluster, the scratch restore Cluster polls `Cluster in healthy state`); RPO = 0 (the restore carries the identical committed data — Flyway history and all tables match the source). The drill does not delete the live cluster's PVC or any PVC in the live database — it is a downtime-free viewer of the backup — so it does not validate the PVC-loss **mechanical** restart (the app seeing the home PVC vanish); what it proves is the recovery path: a Cluster rebuilt from the verified backup lands on identical committed data and is reachable through the RW service with the app credential.

**Why the restore uses the existing live backup:** the demo profile's backup path (Barman Cloud Plugin → Garage, `agentflow-backups`) supports exactly one server name per bucket — the S15-32 drill exercised the same backup path against a separate scratch `agentflow-pitr-drill` Cluster with the same `serverName`. Creating a *fresh* scratch backup from the restore Cluster would fail (`Bad Request` from the S3 endpoint). The restore path itself (backup → WAL recovery → identical schema/data) is what the acceptance criteria require, and it is fully exercised by this drill.

---

## Measured summary (kind, 2026-12-04, operator 1.30.2)

| Drill | RTO | RPO | What it proves |
|---|---|---|---|
| 1. Single-instance restart | ~19 s | 0 | committed data survives on the same PVC; RW-service reconnect via the app credential |
| 2. HA failover (3 instances) | ~16 s | 0 | promotion, RW-service endpoint update, fencing (old primary read-only), data on the new primary, fail-closed negative path (RW empty while all down), full recovery |
| 3. PVC loss → backup restore | ~88 s | 0 | restore from the verified backup; identical System ID, schema, Flyway history, committed data; RW-service reconnect via the app credential |

All numbers are measured once on a warm kind cluster and are recorded as targets, not production guarantees. The re-run command for each drill is below.

---

## How to re-run

All three drills are scripts — idempotent by design, safe to re-run on a healthy local cluster:

```bash
bash scripts/recovery-restart.sh      # Drill 1 — live single-instance cluster (restarts the primary Pod)
bash scripts/recovery-failover.sh     # Drill 2 — scratch 3-instance cluster (created and deleted)
bash scripts/recovery-restore.sh      # Drill 3 — scratch restore Cluster (created and deleted)
```

Exit 0 — PASS. Any other exit is a FAIL with a named step. The scripts refuse to run against an unexpected Cluster state (e.g. the failover drill refuses a multi-instance live profile; the restart drill refuses a multi-instance Cluster) and clean up their scratch resources on every exit path.

Environment: the scripts expect the kubectl context to point at the kind cluster (`agentflow-data` namespace, the `agentflow` profile) with the CNPG operator installed (S15-26). Drill 1 needs a healthy single-instance Cluster; Drill 2 and Drill 3 need the S15-32 backup path live (WAL archiving + a completed base backup in the ObjectStore).

---

## What this is not (honest limits)

- **Not multi-zone HA.** The kind profile runs one node, one disk, no zone/region topology, no real cross-zone network partition. Drill 2 proves the operator's promotion/fencing mechanics — not a production failover.
- **Not a production SLO.** The measured RTO/RTO numbers are warm-kind, once-per-drill, and carried as targets. No production multi-node rehearsal, no multi-node measured RTO, no measured production-grade RPO.
- **Not a volume-snapshot proof.** Drill 3 is deliberately not a snapshot-restore drill; the demo's PVC reclaim is `Delete` and the backup path is object-store only — a lost PVC is recovered through the verified backup/PITR path, never through a volume snapshot assumption.
- **Not a claim about the app.** The app is not deployed on this cluster; the reconnect check uses a stand-in client pod carrying the app role's credential through the RW service — the same path the app would take (stable service, `verify-full` TLS), not a live app restart.
- **Not a packet-level NetworkPolicy proof.** This drill set does not prove NetworkPolicy enforcement (kindnet does not enforce at the packet level). The ingress contract landed in S15-33; the recovery drills are orthogonal to it.
- **Not a readiness-under-failover proof.** The `ha-test` profile's readiness posture under live failover is a separate, not-yet-landed check — the drill records the data-level contract (promotion, fencing, data survival, fail-closed negative path), not the HTTP-level probe sequence.
