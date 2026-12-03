# Garage backup/restore — the local demo cluster (S15-24)

This runbook covers the single-node local kind cluster (`agentflow-local`) and the Garage chart
(`infra/helm/garage`, S15-22) with the runtime-credential wiring of S15-23. It describes what is
backed up, in what order, and how to restore after a simulated PVC loss.

## The PVC is not a backup

A PersistentVolumeClaim is a **data holder, not a backup**. The meta directory (`db.sqlite`, the
cluster/data layout and the node key) and the object blocks live inside the two PVCs the StatefulSet
creates (`meta-…-0` 1Gi, `data-…-0` 5Gi). Deleting those PVCs, losing the node or losing the disk
takes both with them. The PVC alone therefore **cannot** be the recovery source — every backup below
is taken **off the PVC** (and, in a real environment, off the storage device).

This is a deliberate, minimal backup strategy for a local demo profile — not a production HA story.
See [Limits](#limits).

## What is backed up

Three parts, each with a distinct role:

| Part | Content | Taken by | Frequency | Stored |
|---|---|---|---|---|
| **PostgreSQL references** | the `documents` / checkpoint rows whose `object_key` points at a Garage object (the durable source of truth for what exists) | `pg_dump` of the app database | before every Garage backup | outside the PVC (artifact store / object storage) |
| **Garage metadata** | the `meta` dir — `db.sqlite`, the cluster/data layout files, `node_key` / `node_key.pub`, `peer_list`, `lifecycle_worker_state`, `scrub_info`, `cluster_layout`, `data_layout` | `garage meta snapshot` + the layout/key files copied out of the PVC | every backup | outside the PVC |
| **Object content** | every object in the configured bucket(s), re-downloaded over the S3 API with a SHA-256 of each | an S3 client (`curl --aws-sigv4 aws:amz:garage:s3` + the operator's credential, or `aws s3 sync` / `rclone`) | every backup | outside the PVC |

The meta snapshot alone is **not** an object backup — it records which objects exist but not their
bytes. The object-level export alone is not a metadata backup — it has no layout/node key. Neither is
valid alone; both, plus the PostgreSQL dump, are the minimum restore set.

## Backup order (live, bounded, no app freeze)

Run this from a workstation against the cluster (the operator's own toolchain, never the app's runtime
credential):

1. **PostgreSQL dump** first (the durable source of truth) — `pg_dump` of the app database, checksum
   the dump file. The dump is taken before the Garage metadata is, because the rows in the database
   are the record of what the objects must resolve to.
2. **`garage meta snapshot`** — `kubectl exec … -- /garage meta snapshot` — a snapshot of the metadata
   DB file. Garage performs the copy of the file while the node is live and serving requests,
   without risk of corruption or inconsistencies (the documented semantics since Garage v0.9.4).
   Copy out the snapshot directory **and** the sibling metadata files (`cluster_layout`,
   `data_layout`, `node_key`, `node_key.pub`, `peer_list`, `lifecycle_worker_state`, `scrub_info`,
   `db.sqlite`) — with an ephemeral busybox helper pod mounting the meta PVC, or the documented
   snapshot path under `/var/lib/garage/meta/snapshots/<timestamp>/`. Hash every file
   (`sha256sum`) into the manifest.
3. **Object-level export** — stream each object out with the S3 API (`curl --aws-sigv4 aws:amz:garage:s3`
   against the in-cluster endpoint, or an S3 client pointed at it), hash each download
   (`sha256sum`), and record sizes + hashes in the manifest. The runtime credential is **never** used
   for the backup — the backup path is operator-driven (S15-23).
4. **A second metadata snapshot** after the object export — so the snapshot reflects the same
   state the export observed. The drill used two snapshots (06:01:29 before the test objects,
   06:10:08 after) for exactly this reason.
5. **Off-PVC storage** — the dump, the metadata set, the object files and the manifest must all live
   **outside the PVC and outside the cluster** (e.g. an artifact store, a separate storage device, or
   a workstation scratch dir deleted after the upload). If the backup lives anywhere derived from the
   same PVC or the same node, it is not a backup.

**Retention:** keep at least the current and the most recent two daily sets (the demo cluster carries
no SLO — this is the operator's minimum, not a production contract). Purge older sets once a newer
verified set exists.

**Consistency note:** the meta snapshot and the object export are not atomic with each other. The
set is consistent *up to the object version that each upload observed at export time* — the object
download is taken after the snapshot in the same pass to tighten the window; there is no Garage
built-in "frozen" mode. For a single-node demo with no SLO this is acceptable; in a production
environment you would freeze writes (a deploy-time quiesce) before the export.

## Restore procedure

Given the three backup parts, restore in this order. The app is expected to be out of the data path
for the duration (this is a demo runbook; not a zero-downtime procedure).

1. **Preconditions.** A known-good backup set (PostgreSQL dump + metadata files + object files +
   manifest) exists and its checksums verify. The cluster's Garage pod is identified and can be
   stopped (the StatefulSet can be scaled to 0 and back).
2. **Stop Garage.** Scale the StatefulSet to 0 replicas so no writer holds the PVCs
   (`kubectl patch statefulset agentflow-garage-agentflow-garage --type=merge -p '{"spec":{"replicas":0}}'`),
   and wait for the pod to terminate. The volumes are still mounted by the (now deleted) pod — the
   PVCs still exist. Do **not** delete the PVCs.
3. **Restore the metadata** — mount the (still-present) meta PVC with an ephemeral busybox helper pod
   and copy the backup metadata files into the meta dir, preserving names:
   `db.sqlite`, `cluster_layout`, `data_layout`, `node_key`, `node_key.pub`, `peer_list`,
   `lifecycle_worker_state`, `scrub_info` (and any snapshot directory). `chmod 666` the files and
   `chown 999:999` them (the Garage runtime user). Verify the restored `db.sqlite` sha256 matches the
   manifest.
4. **Restore the PostgreSQL dump** — restore the app database from the dump. This is the durable
   source of truth for the document/checkpoint rows; it must exist before the verification step.
5. **Restore the data-directory marker (conditional).** A restored data layout carries a
   `garage-marker` UUID that Garage checks at boot — a fresh/empty data dir fails with `Could not
   find expected marker file garage-marker in data directory` (the documented marker check; not an
   S15-24 invention). If the data dir is fresh (blocks lost), recreate the marker file with the exact
   hex UUID from the restored `data_layout` — `echo -n <hex> > /mnt/data/garage-marker`, `chmod 666`,
   `chown 999:999` — **before** bringing Garage up. This restores the data-dir identity, not the
   blocks; the object bytes are restored by the object-level export (step 7).
6. **Bring Garage up** — scale the StatefulSet back to 1. The restored metadata (`db.sqlite`, layout,
   node key) is now in place, the pod comes up, and the node serves the restored bucket.
7. **Re-upload the objects** — stream every object from the manifest back to the bucket through the
   S3 API (the Garage pod is back up; the upload is an S3 call, not a filesystem write). Every
   upload must return HTTP 200.
8. **Verify everything** — see [Verification](#verification).

## Verification

All of the following must pass before the restore is declared complete:

- `garage status` — one healthy node, the **same node ID** as pre-backup (the node identity comes
  back from the restored `node_key`, not from a fresh init), same capacity, same RPC secret.
- `garage bucket info` — the configured bucket(s) exist, with the expected object count and size,
  and `website: false`.
- `garage key list` — the runtime/bootstrap keys referenced by the deployment are present.
- **Checksums** — for every object in the manifest, download it through the S3 API and compare
  SHA-256 against the manifest. A mismatch means the restore failed — do not report success.
- **PostgreSQL references** — every `documents.object_key` / checkpoint `output_ref` row resolves to
  an existing Garage object (a head/get of the object key, and a checksum match where applicable).
  A row that points at an object that is absent is a dangling reference — it must be either
  re-uploaded or explicitly marked and reported, never silently ignored.
- The app's health endpoint is UP (`/actuator/health`).

## Limits

- **No zero-downtime restore.** The app is out of the data path during the restore; the demo runbook
  is not a production migration story.
- **No replication, no HA, no SLO.** The demo is the local single-node profile by design (S15-22);
  it carries no failover.
- **No filesystem backup of the PVC contents.** File-system-level snapshots of the data PVC are not
  part of the strategy; only the object-level export and the metadata snapshot are. (The metadata
  snapshot is a *documented, live-safe* metadata-db copy; filesystem-level snapshots of the meta
  partition would be the second option in a production topology.)
- **No secrets.** Backups never contain the credential values; the runtime Secret and the bootstrap
  Secret are restored by re-applying the operator's own provisioning (S15-22/S15-23), not by the
  restore runbook.
- **No Garage HA / production topology.** A real deployment needs a multi-node Garage with explicit
  layout management (and, for a corrupted-metadata recovery, the documented `garage repair -a
  --yes tables` path) — not this runbook.
- **The demo cluster ships no PostgreSQL.** The namespace carries the three app deployments,
  Keycloak, Redis and Garage — no PostgreSQL pod, no document rows. The PostgreSQL part of the
  strategy (dump → restore → references resolve) is documented here as the strategy for the real
  deployment shape, not as a live-verified step in this drill. When a PostgreSQL workload is added
  to the demo cluster (or the operator runs this against the compose stack), the PostgreSQL restore
  step is exercised the same way and the references-resolution check is binding.
- The meta snapshot and the object export are not atomic with each other (see the consistency note
  above) — the drill tightens the window by snapshot-then-export within one pass, but does not
  quiesce writes.

## Evidence (live drill, S15-24)

A full PVC-loss drill was run live in this session (2026-12-03) against the local kind cluster
(namespace `agentflow-local`, kind node `agentflow-local-control-plane`):

- **Backup** — `garage meta snapshot` (06:01:29 before the test objects, then a second one at
  06:10:08 after them, so the snapshot covers the full state) + the layout/key files copied out of
  the meta PVC (`db.sqlite` sha256 `a6b7b3256da50a3daf4376168fd2662b2e26e738395925ccead0df833029e946`),
  object-level export of three synthetic objects (27.8 kB, verified).
- **Loss** — helm uninstall + PVC deletion (`meta-…-0` and `data-…-0` gone; the PVs were garbage
  collected by the local-path provisioner).
- **Restore** — fresh PVCs re-created; metadata copied into the restored meta PVC (byte-identical,
  sha256 verified); fresh data PVC + the marker restored from the `data_layout` marker (64 bytes,
  verified); StatefulSet scaled 0 → 1; the Garage pod reached Running with 0 restarts (`1/1`), and
  `garage status` reported the same node (`f7cbf4ae6405d741`) and capacity, `garage bucket list`
  both buckets (`agentflow` and `agentflow-backup-test`), `garage key list` the bootstrap and
  runtime keys.
- **Objects** — all three objects re-uploaded (HTTP 200) and re-downloaded (HTTP 200), sha256
  byte-identical to the manifest (`6b50b47c…`, `c0147d05…`, `8c9f15c5…`), and the bucket settles to
  exactly 3 objects under the original keys (`documents/test/…`). Note: the pre-loss ETags were
  never captured by the drill, so the post-restore ETags are not evidence of byte-identity — the
  SHA-256 of the restored bytes is. (The pre-loss HEAD did not return the ETag headers either.)
- **Cluster** — all pods Running; `/actuator/health` **UP**; `/actuator/health/storage` correctly
  404s (no dedicated storage group is pinned by the kubernetes profile — S15-23's recorded honest
  limit, unchanged).
- **Scratch cleanup** — the credential-bearing scratch directory was deleted at the end.

The synthetic test bucket (`agentflow-backup-test`) is a drill artifact, not a product surface.
Its deletion is safe and is the operator's choice; it is left in place so the "restored" state is
visible for the operator to inspect.
