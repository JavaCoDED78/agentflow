# AgentFlow Kafka node pools (S15-37, ADR-030 §4)

`KafkaNodePool` manifests for the Strimzi-managed Kafka cluster, one file per
profile. The pool defines **who runs** (roles), **how many** (replicas),
**where the data lives** (storage) and **how big** (resources/JVM heap) — the
`Kafka` CR itself (S15-38) carries the cluster identity, listeners and config.

| File | Profile | Topology | Quorum voters | Majority | Tolerates | HA? |
|---|---|---|---|---|---|---|
| `local.yaml` | `local-non-ha` | 1 combined node (controller+broker) | 1 | 1 | 0 failures | **No — explicitly non-HA** |
| `ha-test.yaml` | `ha-test` | 3 combined nodes (controller+broker) | 3 | 2 | 1 failure | Pod-level demo only |
| `prod-like.yaml` | `prod-like` | 3 dedicated controllers + 3 dedicated brokers | 3 | 2 | 1 failure | Target topology, NOT deployed locally |

## Association mechanism (Strimzi 1.x)

- A pool belongs to the Kafka cluster through the **`strimzi.io/cluster:
  agentflow-kafka` label** on the pool itself. In Strimzi 1.x the `Kafka` CR
  carries **no** node-pool reference field (verified against the pinned 1.3.1
  CRDs: `kafkas.kafka.strimzi.io` spec has no `nodePools` key), and KRaft/node
  pools are the only mode — there is no `strimzi.io/kraft` annotation since
  Strimzi 1.0 (Strimzi proposal #050).
- **Node IDs are operator-assigned** and visible in each pool's
  `status.nodeIds`; they are stable across pod restarts (tied to the
  StrimziPodSet ordering). Never set node IDs by hand — the operator owns
  them (proposal #050).
- The Kafka **version/image is pinned on the `Kafka` CR** (S15-38), not on the
  pools — `KafkaNodePool` has no version field.
- **ZooKeeper is never deployed**: since Strimzi 1.0 KRaft is the only mode;
  the gate rejects any ZooKeeper reference in these manifests.

## Profile rules

- `local.yaml` and `ha-test.yaml` define the **same pool name**
  (`dual-role`) against the **same cluster** (`agentflow-kafka`) — they are
  mutually exclusive. **Never apply both**: the second apply would silently
  change `replicas` instead of failing. Switching profiles = delete the old
  pool, then apply the new one. This mirrors the PostgreSQL cluster manifests
  (`infra/postgresql/cluster/`).
- `local.yaml` is the default local/demo profile and is **explicitly non-HA**
  (label `agentflow.io/profile: local-non-ha`, single voter, zero failure
  margin). It mirrors the Compose single-node Kafka demo (S01-12).
- `ha-test.yaml` is the opt-in HA profile: a 3-member quorum on the
  single-node kind cluster is a **pod-level** demonstration — all three pods
  share one node, so a node-level failure still takes everything down
  (ADR-030 limitations). No anti-affinity, on purpose: the pods must be
  schedulable on one node.
- `prod-like.yaml` is the **documented target** for a real multi-node
  cluster: dedicated controller pool separated from the broker pool, hard
  pod anti-affinity per worker node (`kubernetes.io/hostname`) and soft
  topology spread across zones (`topology.kubernetes.io/zone`,
  `ScheduleAnyway`). It is **not deployed on the single-node kind cluster** —
  the hard anti-affinity makes the pods unschedulable there, which is the
  honest signal that prod-like needs a real cluster. The local profiles never
  impersonate this separation.
- The anti-affinity/spread selectors match the **own pod label**
  (`agentflow.io/pool`) set via `template.pod.metadata.labels` — they never
  depend on Strimzi-internal pod labels.

## Storage contract (S15-39 — the full decision lives in `../storage/README.md`)

- One JBOD volume per pool, `persistent-claim`, hosting both the data log and
  the KRaft metadata log (`kraftMetadata: shared`) — the official Strimzi
  1.3.1 single-volume layout.
- `deleteClaim: false` is **explicitly pinned on every volume** (ADR-030 §5):
  the 1.3.1 schema default is already `false`; pinning it keeps a future
  default change from silently altering the durability contract. PVCs must
  survive CR deletion/rollback — **verified live** (S15-39 drill: the PVC
  survives a Kafka CR deletion and even a KafkaNodePool deletion; the PVC
  carries no ownerReference).
- No shared RWX volume is possible: the 1.3.1 jbod schema has no
  `existingClaim` field (verified against the pinned CRDs), so every volume
  gets its own PVC.
- The kind profiles pin `class: standard` (rancher.io/local-path) — the same
  StorageClass PostgreSQL uses on kind. local-path is an **accounting
  envelope, not a quota**, and does not support in-place expansion
  (`allowVolumeExpansion: false` — verified live; the expansion procedure is
  documented in `../storage/README.md`).
- `prod-like.yaml` pins no class: a real cluster supplies its own StorageClass
  as default. Sizes there (10Gi controller / 50Gi broker) are target
  envelopes, not kind-verified. The reviewed size envelope (gate-enforced) is
  recorded in `../storage/README.md`.
- Broker data has **no backup** in the local profiles (recorded limitation,
  ADR-030).

## Kind feasibility (CPU/RAM assessment)

Measured against the local Docker VM (12 CPUs, ~15.6 GiB) on this host:

| Profile | Pods | Total requests | Total limits | JVM heap |
|---|---|---|---|---|
| `local` | 1 node + operator | 500m / 1Gi | 1500m / 2Gi | 1g |
| `ha-test` | 3 nodes + operator | 1.5 CPU / 3Gi | 4.5 CPU / 6Gi | 3 × 1g |
| `prod-like` | 6 nodes (target only) | 4.5 CPU / 9Gi | 9 CPU / 18Gi | 3 × 1g + 3 × 2g |

- `local` and `ha-test` fit the Docker VM together with the operator (384Mi,
  pinned), the kind system pods and headroom — **verified live** (the S15-37
  drill recorded in the Sprint 15 devlog).
- `prod-like` is a target envelope for a real multi-node cluster; it is not
  kind-verified and is not expected to schedule on a single-node kind cluster.
- S15-40 reviewed and finalized this tuning: the JVM heap values above are the
  landed contract (each pool's `-Xmx` fits its pod memory limit, gate-enforced),
  and the durability split (RF/min ISR) lives in `../ha-durability-overlay.yaml`
  applied by the HA profiles — the `local` baseline stays RF/min-ISR `1/1/1/1/1`.

## Verification

- **Static gate**: `scripts/check-kafka-node-pools.sh` (CI job
  `kafka-node-pools-gate`) — schema shape, labels, roles/replica contracts,
  storage pinning, no ZooKeeper, prod-like separation, planted self-tests.
- **Storage gate**: `scripts/check-kafka-storage.sh` (CI job
  `kafka-storage-gate`, S15-39) — the storage contract document sections,
  persistent-claim-only volumes with explicit `deleteClaim: false`, the
  reviewed size envelope, no template storage overrides, planted self-tests.
- **Durability gate**: `scripts/check-kafka-durability.sh` (CI job
  `kafka-durability-gate`, S15-40) — the local baseline + shared safety keys,
  the HA overlay shape (exactly five replication keys), RF/min-ISR against the
  HA broker counts, every pool's JVM heap inside its pod memory limit, planted
  self-tests.
- **Server-side validation + live drill** (S15-37, recorded in the devlog):
  every profile passes `kubectl apply --dry-run=server` against the pinned
  Strimzi 1.3.1 CRDs; the `ha-test` profile is deployed live on kind —
  quorum healthy, one-pod failure tolerated, cluster recovers.
- **Live storage drill** (S15-39, recorded in the devlog): PVC Bound/RWO on
  `standard`; JBOD volume mounted at `/var/lib/kafka/data-0` (ext4) carrying
  `log.dirs` + `metadata.log.dir`; TLS produce/consume round trip (acks=all)
  from a separate namespace; data survives a broker pod restart, a Kafka CR
  deletion and a KafkaNodePool deletion; cluster recreation reuses the same
  volume and reads the same records back.