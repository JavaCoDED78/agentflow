# AgentFlow Kafka broker storage contract (S15-39, ADR-030 §5)

The reviewed storage decision for the Strimzi-managed Kafka cluster. The
`KafkaNodePool` manifests in `../node-pools/` carry the contract; this document
is the decision behind it and the place where capacity, lifecycle and expansion
are recorded. `scripts/check-kafka-storage.sh` (CI job `kafka-storage-gate`)
enforces both the document and the manifests — a size or lifecycle change must
land here together with the manifests, or the gate fails.

Live evidence: the S15-39 storage drill (kind, Strimzi operator 1.3.1, Kafka
4.3.1, `local` profile) recorded in the Sprint 15 devlog. Claims below are
marked **verified** (observed in that drill) or **documented** (CSI/Strimzi
semantics not drilled on kind — stated honestly).

## StorageClass decision

| Profile | StorageClass | Verified |
|---|---|---|
| `local`, `ha-test` (kind) | `standard` — provisioner `rancher.io/local-path` | yes (drill) |
| `prod-like` (target) | none pinned — a real cluster supplies its own fast class as default | no (target envelope) |

- The kind profiles pin `class: standard` — the same StorageClass PostgreSQL
  uses on kind (ADR-030 §5). Observed live: reclaim policy `Delete`,
  `allowVolumeExpansion: false`. `rancher.io/local-path` provisions host-path
  volumes: the size is an **accounting envelope, not a quota** — the real
  capacity ceiling is the Docker VM's disk.
- `prod-like` deliberately pins no class: the target environment's StorageClass
  requirements are recorded below (fast, RWO, expansion-capable), and pinning a
  kind-only class there would be a lie about the target.
- **One JBOD volume per pool** (`kraftMetadata: shared`) — the official Strimzi
  1.3.1 single-volume layout: one PVC hosts both the data logs and the KRaft
  metadata log. Verified in the drill: `log.dirs` and `metadata.log.dir` both
  resolve inside the single mounted volume.
- **No shared RWX volume, structurally enforced.** Broker log storage must
  never be a shared RWX claim. The pinned 1.3.1 jbod volume schema has **no
  `existingClaim` field** (verified against the CRD: volume keys are
  `class`, `deleteClaim`, `id`, `kraftMetadata`, `selector`, `size`, `type`),
  so two pools/volumes cannot point at one claim — every volume gets its own
  PVC. The gate rejects `type: ephemeral` (broker data would be lost on pod
  restart) and any volume without an explicit `deleteClaim: false`.

## Capacity, headroom and filesystem

Reviewed size envelope (gate-enforced; a change must land with this table):

| Profile | Pool | Volume | Size |
|---|---|---|---|
| `local` | `dual-role` | 0 (data + metadata, shared) | 10Gi |
| `ha-test` | `dual-role` ×3 | 0 (data + metadata, shared) | 10Gi each |
| `prod-like` | `controller` ×3 | 0 (metadata only) | 10Gi each |
| `prod-like` | `broker` ×3 | 0 (data logs) | 50Gi each |

- Floor: 1Gi per volume (gate-enforced). The envelope sizes are kind-feasible
  demo sizes (`local`/`ha-test`) and target sizes (`prod-like`, not
  kind-verified).
- **Retention headroom rule:** the retention budgets of the topics (S15-41
  owns the topic catalogue) must be sized so the per-broker log volume stays
  below ~70% used at full retention. The KRaft metadata log is small (metadata
  only) and shares the volume on the kind profiles without meaningful impact.
  The disk-pressure signal must fire before the volume fills — a full broker
  volume turns writes into broker errors, not into a clean backlog. S15-47
  established the honest posture and S15-54 closed it: there is no broker-side
  disk metric and the signal is an explicit N/A for the local profile (the
  host-level disk is abstracted by the Docker runtime; the Kubernetes path has
  no clean per-PVC source), so the retention-headroom rule plus the manual
  diagnostics in `docs/runbooks/kafka-operations.md` carry the signal; the
  Kubernetes/production metric sources are follow-up task S15-55.
- **Filesystem assumptions:** ext4, mounted rw by the kubelet (verified in the
  drill: the JBOD volume mounts at `/var/lib/kafka/data-0`, ext4; Kafka writes
  `kafka-log0/` inside it). On a real cluster the CSI provisioner's default
  filesystem applies (ext4/xfs typical) — the broker needs no special fs
  features and no mount options beyond the provisioner default. Do not assume
  project quotas or DAX.
- **I/O:** broker logs are sequential write + sequential read. `local-path`
  (host-path) has no I/O isolation — acceptable for the demo profiles only.
  `prod-like` requires storage with IOPS/throughput headroom for the expected
  write load (documented requirement of the target class, not kind-verified).
- Client-side memory note (drill finding, not a broker contract): the drill
  client JVM was OOM-killed at a 512Mi pod limit while producing; the
  broker/limits envelope itself (S15-40) is unaffected.

## PVC lifecycle (CR deletion / rollback)

- `deleteClaim: false` is **explicitly pinned on every volume** (the 1.3.1
  schema default is already `false`; pinning keeps a future default change from
  silently altering the durability contract). The gate rejects a flip.
- **The PVC lifecycle never depends on an ordinary application release.** All
  of the following were verified live in the S15-39 drill:

  | Event | PVC outcome |
  |---|---|
  | broker pod deleted | StrimziPodSet recreates the pod; the **same PVC/PV** re-attaches; data intact |
  | `Kafka` CR deleted | PVC survives (`Bound`, same PV). The StrimziPodSet and pods **also survive** — in Strimzi 1.x the PodSet is owned by the `KafkaNodePool`, not the `Kafka` CR (verified: PodSet `ownerReferences` → the pool). The bootstrap/brokers Services are deleted and recreated. |
  | `KafkaNodePool` deleted | PodSet + pods are garbage-collected; the PVC survives (the PVC carries **no** `ownerReference` — verified) |
  | cluster recreated from the committed manifests | the **same volume** is reused; the same records consume back |

- Consequence for GitOps: an ArgoCD rollback/prune of the `Kafka` CR or of the
  app release cannot delete broker claims. Only an explicit PVC deletion or a
  namespace deletion removes them — both are deliberate operations, never a
  side effect of a deploy.
- **Certificate caveat (drill finding).** Deleting and recreating the `Kafka`
  CR regenerates the cluster CA and broker certificate secrets. A broker pod
  that was never rolled keeps the OLD certificates in memory: the operator then
  reports `NotReady` (`SSL handshake failed` — it trusts the new CA while the
  broker presents the old cert) until the pods are rolled, and client CA copies
  must be refreshed too. Operationally: after a full CR deletion + recreate,
  roll the broker pods and refresh client trust material before declaring the
  cluster healthy.
- Broker data has **no backup** in the local profiles (recorded limitation,
  ADR-030). PostgreSQL remains the source of truth; Kafka is the transport.

## Expansion procedure

- **kind profiles (`local`, `ha-test`):** the `standard`
  (`rancher.io/local-path`) StorageClass reports `allowVolumeExpansion:
  false` (verified live) — the API rejects a PVC resize. The 10Gi envelope is
  accounting; the real ceiling is the Docker VM's disk. Growing the envelope on
  kind means recreating the cluster with a larger size — a conscious contract
  change that must land with the envelope table above (the gate enforces the
  pairing).
- **`prod-like` / real cluster:** choose the target StorageClass with
  `allowVolumeExpansion: true` (a recorded requirement). Documented procedure
  (CSI semantics — **not** drill-verified on kind, whose class rejects
  expansion; the rejection itself is verified):
  1. Update the volume `size` in the `KafkaNodePool` CR so the contract and
     future claims stay in sync (the operator does **not** resize existing
     PVCs by itself).
  2. Patch the claim: `kubectl -n agentflow-kafka patch pvc
     data-<idx>-<pool>-<pod> -p
     '{"spec":{"resources":{"requests":{"storage":"<new-size>"}}}}'`.
  3. The CSI expands the volume and the filesystem resizes online (ext4/xfs
     online growth); the running broker sees the new capacity without a
     restart (Kafka re-checks free space at write time).
  4. Verify: `df` inside the broker pod shows the grown filesystem and the PVC
     `FileSystemResizePending` condition clears.
- **If the chosen class does not support expansion**, the only path is claim
  recreation: drain the broker, delete the PVC, let the pool recreate it, and
  let replication rebalance. That is destructive and needs the runbook — never
  an ad-hoc step.

## Scheduling and pod replacement

- **RWO access mode** (verified live): one pod per claim. StrimziPodSet keeps
  the pod identity (`<pool>-<n>`), so a replacement pod re-attaches the same
  claim — verified across a pod deletion and across the full CR-delete/recreate
  cycle (same PV every time).
- **Pod restart / replacement on the same node** — verified live: the same PVC
  re-attaches and records written before the restart consume back unchanged.
- **Node loss:** on kind's `local-path`, claims are node-local (host-path) — a
  pod rescheduled to a *different* node cannot mount them. That is inherent to
  `local-path`; the single-node kind cluster makes node loss moot. On a real
  cluster with network-attached RWO storage, cross-node re-attachment is
  supported by the CSI; `prod-like`'s hard anti-affinity spreads the pods, and
  claim placement follows the provisioner.
- **Volume unavailable:** the pod stays `Pending` on volume attachment — no
  silent data loss, and the operator/pod events surface the cause. (Documented
  Kubernetes behavior; not drilled — the drill covers the replacement happy
  path.)
- No `existingClaim`, no storage-class overrides in pod templates: the operator
  owns the storage wiring (the gate rejects template volumes/mounts over
  `/var/lib/kafka`).

## Verification

- **Static gate:** `scripts/check-kafka-storage.sh` (CI job
  `kafka-storage-gate`) — the five contract sections above, persistent-claim
  volumes only with explicit `deleteClaim: false`, the reviewed size envelope,
  no template storage overrides, and five self-tests proving the gate fails on
  planted tampering (deleteClaim flip, size change outside the envelope,
  ephemeral volume, data-path mount, deleted document).
- **Live drill (S15-39, recorded in the Sprint 15 devlog):** PVC Bound/RWO/
  `standard`; JBOD volume mounted at `/var/lib/kafka/data-0` (ext4) carrying
  `log.dirs` + `metadata.log.dir`; TLS produce/consume round trip (acks=all)
  from a separate namespace; data survives a broker pod restart; the PVC
  survives `Kafka` CR deletion and `KafkaNodePool` deletion; cluster recreation
  reuses the same volume and reads the same records back.