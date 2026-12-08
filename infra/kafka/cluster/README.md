# AgentFlow Kafka cluster (S15-38, ADR-030 §2/§6/§7)

The Kafka cluster stage of the Strimzi-managed Kubernetes profile: the
dedicated namespace, the `KafkaNodePool` profiles and the `Kafka` CR itself.
The design lives in [ADR-030](../../../docs/adr/ADR-030-kafka-kubernetes.md)
and the operational reference in
[`docs/architecture/kafka-kubernetes.md`](../../../docs/architecture/kafka-kubernetes.md);
this directory owns the manifests.

| File | What it is |
|---|---|
| `namespace.yaml` | The `agentflow-kafka` namespace — the operator's watch-scope prerequisite (it must exist BEFORE the operator install; S15-37) |
| `node-pools/` | The `KafkaNodePool` profiles — `local` (explicitly non-HA), `ha-test` (3-member quorum), `prod-like` (target topology, never deployed on single-node kind); contract in `node-pools/README.md` (S15-37) |
| `storage/` | The broker storage contract — StorageClass decision, capacity envelope, PVC lifecycle, expansion procedure, scheduling (`README.md`, S15-39) |
| `kafka.yaml` | The `Kafka` CR — cluster identity, version/image pins, the internal TLS + SASL listener surface (S15-43), the entity operators, the broker config baseline (S15-38) |
| `ha-durability-overlay.yaml` | JSON Merge Patch (RFC 7386) — the five HA replication keys (RF 3 / `min.insync.replicas` 2) that `ha-test`/`prod-like` apply on top of the CR baseline; the shared safety keys survive the merge untouched (S15-40) |

## The Kafka CR contract (S15-38)

- **Identity** — `metadata.name: agentflow-kafka` in the `agentflow-kafka`
  namespace. The name fixes the Strimzi-generated DNS surface: the bootstrap
  Service `agentflow-kafka-kafka-bootstrap` and the per-broker endpoints
  `agentflow-kafka-<id>.agentflow-kafka-kafka-brokers.agentflow-kafka.svc`
  (ADR-030 §6). The node pools associate with this name through their
  `strimzi.io/cluster` label — the CR carries no node-pool reference (Strimzi
  1.x, verified against the pinned 1.3.1 CRD schema).
- **API version** — `kafka.strimzi.io/v1`, the stable API since Strimzi 1.0.0
  (the chart serves v1 only; no `v1beta*` versions exist in 1.3.1).
- **Version pins** — `version: 4.3.1` (the Compose pin, S01-12) +
  `metadataVersion: 4.3-IV0` (the official 1.3.1 example shape) + the
  digest-pinned broker image (below). A bump is a coordinated PR: the Compose
  pin, these pins and the compatibility re-check change together (ADR-030 §2).
- **Listener surface** — exactly ONE listener, `tls` on port 9093,
  `type: internal`, `tls: true`, carrying the committed authentication block
  `authentication.type: scram-sha-512` (S15-43 — exactly the type key, no
  credential-bearing fields). No plaintext listener, no external listener,
  no Ingress/NodePort/LoadBalancer (the MVP excludes external exposure by
  construction). The `KafkaUser` identities + the ACL matrix landed with
  S15-42 (`infra/kafka/users/`); the listener SASL wiring landed with S15-43
  (ADR-030 §7); listener NetworkPolicy peers land with S15-45.
- **Client trust + protocol (S15-43)** — clients connect with
  `security.protocol=SASL_SSL` + `sasl.mechanism=SCRAM-SHA-512`, trusting the
  Strimzi-generated `agentflow-kafka-cluster-ca-cert` Secret (the cluster CA
  certificate) with hostname verification against the internal DNS names.
  Credentials come from the per-user generated Secrets only
  (`infra/kafka/users/README.md`) — never from Git, values or command-line
  args.
- **Entity operators** — `entityOperator.topicOperator: {}` +
  `entityOperator.userOperator: {}`, pinned explicitly: the 1.3.1 schema has
  no `enabled` switch (presence IS the enablement), and the official 1.3.1
  examples ship exactly this shape. S15-41 (`KafkaTopic` CRs) and S15-42
  (`KafkaUser` CRs) depend on them; the watched namespace defaults to the
  cluster's namespace.
- **Broker config baseline** — the five replication keys pinned to the local
  baseline (all 1), mirroring the official `kafka-single-node` example: on the
  single-node local profile an internal topic with RF > 1 cannot form, so
  `__consumer_offsets` and the transaction state log must be RF 1. The shared
  safety/limit keys (`unclean.leader.election.enable=false`,
  `auto.create.topics.enable=false` — the declared topic surface is the only
  surface, S15-41, bounded `message.max.bytes`, pinned network/io thread
  counts) sit alongside them and are correct for every profile. **The
  durability split landed with S15-40**: the HA profiles apply
  `ha-durability-overlay.yaml` (RF 3 / `min.insync.replicas` 2); the per-topic
  settings of the catalogue **landed with S15-41** in the sibling
  `infra/kafka/topics/` — the `KafkaTopic` CRs build on this baseline and
  inherit RF/min ISR from it (`spec.replicas` / per-topic `min.insync.replicas`
  deliberately absent there).

## Image pin source of truth (the S15-38 decision)

`infra/kafka/operator/README.md` recorded (2026-12-06) that the registry
resolution of the pinned tags differs from the ADR-030 §2 release-notes
record — the tags were re-pushed after the release — and left the broker
image's source of truth to this task. The decision:

**The `Kafka` CR pins the broker image by the official 1.3.1 release-notes
digest** — `quay.io/strimzi/kafka@sha256:3d3bd432...` (ADR-030 §2), verified
resolvable 2026-12-07 (the index and both child manifests still resolve).
Rationale:

- **Immutable** — the tag `1.3.1-kafka-4.3.1` is mutable (proven: it now
  resolves to index `sha256:a15f05b5...`, whose child manifests match no
  release-notes child); a digest pull can never silently change under a
  re-push. The repository's pinning convention is "stable tags or digests,
  never `latest`", and the kind node image is digest-pinned the same way.
- **Official provenance** — the digest is published in the official 1.3.1
  release notes (auditable against the source); the current tag index digest
  is published nowhere.
- **The CR field supports it** — `spec.kafka.image` is a free-form string in
  the 1.3.1 CRD schema (no tag-only restriction). The operator chart's pin
  surface (`defaultImageTag`) is tag-only — that asymmetry is a chart
  limitation, not a policy: the operator stays pinned by chart version + tag
  (S15-36), the broker by digest.
- **ADR-030 §2 already records this digest** as the broker image pin — the CR
  transcribes the accepted decision instead of re-litigating it.

The consequence is recorded, not hidden: pulling by the digest today yields
the release-time artifact, while the same tag today resolves to a different
(re-pushed) image. A coordinated bump updates the digest, the Compose pin and
the compatibility re-check together (ADR-030 §2, S15-51).

## Verification

- **Static gate** — `scripts/check-kafka-cluster.sh` (CI job
  `kafka-cluster-gate`): CR identity + version/image pins (the release-notes
  digest, never a floating tag), the single-internal-TLS-listener contract
  (no plaintext, no external type, no bootstrap-service disable, no advertised
  endpoint override), the entity-operator pins, the local config baseline,
  pool-to-cluster name consistency, forbidden material, and five planted
  self-test rejections.
- **Server-side validation + live drill** (S15-38, recorded in the Sprint 15
  devlog): the committed `kafka.yaml` + `local.yaml` pass
  `kubectl apply --dry-run=server` and deploy live on kind — Kafka CR Ready,
  bootstrap DNS + per-broker advertised endpoints resolvable, a client metadata
  test from a pod outside the Kafka namespace, no external Service/Ingress.
- **Storage gate** — `scripts/check-kafka-storage.sh` (CI job
  `kafka-storage-gate`, S15-39): the storage contract document sections and
  decisions, persistent-claim-only volumes with explicit `deleteClaim: false`,
  the reviewed size envelope, no template storage overrides, planted
  self-test rejections.
- **Live storage drill** (S15-39, recorded in the Sprint 15 devlog): PVC
  Bound/RWO on `standard`; the JBOD volume carries `log.dirs` +
  `metadata.log.dir`; a TLS produce/consume round trip (acks=all) from a
  separate namespace; data survives a broker pod restart, a Kafka CR deletion
  and a KafkaNodePool deletion; cluster recreation reuses the same volume and
  reads the same records back.
- **Durability gate** — `scripts/check-kafka-durability.sh` (CI job
  `kafka-durability-gate`, S15-40): the local baseline + shared safety/limit
  keys, the overlay shape (exactly five replication keys, min ISR < RF and
  >= 2), RF/min-ISR against the HA profiles' broker counts, every pool's JVM
  heap inside its pod memory limit, and five planted self-test rejections.
- **Auth gate** — `scripts/check-kafka-auth.sh` (CI job
  `kafka-auth-gate`, S15-43): the committed listener security surface (ONE
  internal `tls` listener with the `scram-sha-512` authentication block, the
  `simple` authorizer enabler, the User Operator), no plaintext surface and no
  credential material tree-wide under `infra/kafka/`, listener ↔ identity
  mechanism consistency, the documentation contract (trust anchor + SASL_SSL +
  rotation mechanics), and seven planted self-test rejections.

## Not in this directory

- **Topics** — landed with S15-41 in the sibling `infra/kafka/topics/` (the
  `KafkaTopic` CRs + the catalogue mapping; gate `scripts/check-kafka-topics.sh`).
  **Users / ACLs** — S15-42 (`infra/kafka/users/`).
- **TLS/SASL client hardening + rotation** — landed with S15-43 (the listener
  authentication block, the trust distribution, the rotation drill); **Spring
  Kafka client wiring** — S15-44; **NetworkPolicy** — S15-45 (`infra/kafka/security/`);
  **monitoring** — S15-46/47; **Argo CD GitOps wiring for this stage** —
  S15-52 (the manifests here are design artifacts + gate targets until then).
