# ADR-030. Kafka in Kubernetes: Strimzi and KRaft

- **Status:** Accepted
- **Date:** 2026-12-06
- **Task:** S02-23 (Sprint 2 — bounded contexts and automated architecture constraints)
- **Supersedes:** none. Extends `ADR-002` (PostgreSQL is the source of truth), `ADR-003`
  (at-least-once + idempotency) and `ADR-004` (transactional outbox) by fixing *how* the Kafka
  event transport is operated in the local Kubernetes profile; none of those decisions is
  touched by this record.
- **Superseded by:** none

## Context

Kafka is the platform's event transport: the transactional outbox publishes domain events to
the topics catalogued in [`kafka-topics.md`](../architecture/kafka-topics.md), workers consume
them, and PostgreSQL stays the source of truth (`ADR-002`…`ADR-004`). The Compose profile runs
a single combined KRaft node — `apache/kafka:4.3.1` with `broker,controller` roles and
PLAINTEXT listeners (`infra/compose/docker-compose.yml`, `S01-12`) — as the local development
path. The Kubernetes profile needs the same transport at the same pinned Kafka version,
managed declaratively. The local kind demo has no broker today: "the local demo has no broker,
so the overlay disables the publisher bean" (`docs/deployment/configuration.md`,
`AGENTFLOW_KAFKA_PRODUCER_ENABLED`).

The plan fixes the direction: the Sprint 15 goal states "PostgreSQL управляется CloudNativePG,
Kafka — Strimzi Operator", and §21 fixes the GitOps order — the Strimzi Operator/CRD is
installed before the Kafka `KafkaNodePool`/`Kafka` CRs, and the Kafka cluster, PVCs,
`KafkaUser`s and `KafkaTopic`s belong to a separate infrastructure release that must not be
deleted when the AgentFlow application chart rolls back.

The forces on the decision:

- The managed lifecycle — KRaft quorum management, rolling updates, TLS certificate issuance
  and rotation, topic/user reconciliation, PVC lifecycle — is more than a hand-rolled
  StatefulSet can safely deliver; the plan fixed Strimzi for exactly that surface.
- Apache Kafka 4.x is KRaft-only (ZooKeeper was removed in Kafka 4.0); the operator and the
  cluster must be KRaft-native. No ZooKeeper is deployed anywhere.
- The local kind cluster (`agentflow-local`, `S15-04`) is a single control-plane node
  (`kindest/node:v1.37.0`), kindnet-enforced — it is the *local/demo* profile, not production.
  The topology decision must not bake HA into the default.
- Broker access is event-transport access: the security path (TLS + SCRAM-SHA-512 + ACL) and
  the tenant-isolation / at-least-once invariants (`AGENTS.md` 1, 3, 8) must hold at the
  transport boundary; Kafka credentials are secrets like any other.
- The Sprint 2 gate requires the Kafka Kubernetes decision to reach `Accepted` — this ADR is
  the artifact.

## Decision

**1. Operator (pinned, dedicated namespace).**

Strimzi Kafka Operator **1.3.1** — the latest stable release, released 2026-11-04 (verified
2026-12-06 against strimzi.io/downloads and the official GitHub release) — installed via the
official Helm chart asset **`strimzi-kafka-operator-helm-3-chart-1.3.1.tgz`** in the dedicated
**`strimzi-system`** namespace (`S15-36`), with watching scoped to the Kafka infrastructure
namespace (`agentflow-kafka`, §10) — the operator never watches the app namespace or all
cluster namespaces. Never installed via a `latest` tag or a floating `main`. CRD API:
**`kafka.strimzi.io/v1`** — the stable API introduced in Strimzi 1.0.0 (proposal 113); every
manifest is written against v1 directly. The v1beta2→v1 conversion tool is not used: it has
known field-preservation defects (a reported issue silently dropped
`spec.storage.volumes[].deleteClaim` during conversion), so conversion is never part of the
path. The chart owns the CRD lifecycle — uninstall does not delete the CRDs (`S15-36`) — and
operator upgrades follow the CRD/operator path documented there and in
`docs/runbooks/kafka-upgrade.md` (S15-51), separately from broker upgrades (§12).

**2. Kafka version and image pinning.**

Apache Kafka **4.3.1** — the version the Compose profile already pins (`apache/kafka:4.3.1`,
`S01-12`), and a version the official 1.3.1 release notes publish a broker image for (the
release publishes images for Apache Kafka 4.2.0–4.3.2). The broker image is the Strimzi-built
`quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a`
(Apache Kafka 4.3.1 — digest from the official 1.3.1 release notes, verified 2026-12-06); the
operator image is pinned the same way
(`quay.io/strimzi/operator@sha256:55f43849559a0d151be473c588c89e9d72649ecadf088c8b9d92d37654a5e5eb`).
The Strimzi image lineage differs from Compose's upstream `apache/kafka` image — the same
Kafka version, protocol-level parity. A version bump changes the Compose pin and this pin
together in one PR (the fixed-stack rule). Kafka 4.3.2 is supported by 1.3.1 but is not
adopted now — one broker version across profiles wins; 4.3.2 is the candidate for the next
coordinated bump. Kubernetes compatibility: Strimzi 1.3.1 supports Kubernetes 1.32 and newer
(release notes, verified 2026-12-06); the kind cluster runs `kindest/node:v1.37.0` — inside
the supported range.

**3. KRaft without ZooKeeper; roles.**

KRaft mode only — no ZooKeeper is deployed anywhere: Apache Kafka 4.0 removed ZooKeeper, and
the pinned stack (Kafka 4.3.1 + Strimzi 1.3.1) is KRaft-native. Roles are declared per
`KafkaNodePool.spec.roles`: `controller`, `broker`, or the combined `[controller, broker]` for
compact profiles (`S15-37`).

**4. Topology — three profiles, never mixed.**

- `local` — one combined node (`roles: [controller, broker]`, `replicas: 1`) with persistent
  storage. Explicitly **non-HA**: no quorum margin, no replication; it mirrors the Compose
  single-node profile and is never presented as production.
- `ha-test` — three combined nodes (`replicas: 3`) with persistent storage: a 3-member KRaft
  quorum (tolerates one failure) and real replication, for failover demonstrations
  (`S15-37`, `S15-49`). The kind cluster is a single control-plane node, so the quorum is
  exercised at pod level — a protocol demo, not a production-HA claim.
- `prod-like` — the documented target topology for a real cluster: a dedicated controller pool
  (3 controllers) plus a broker pool (at least 3 brokers) with anti-affinity / topology spread
  across worker nodes and zones. It is **not deployed on the single-node kind cluster** — it
  is the target the manifests describe, and the local profiles never impersonate it.

**5. Storage contract (PVC / StorageClass).**

Per-broker `persistent-claim` volumes — one individual PVC per JBOD volume, never a shared RWX
volume (structurally impossible: the pinned 1.3.1 jbod schema has no `existingClaim`)
(`S15-39`); the kind profiles use the same `standard` StorageClass (rancher.io/local-path)
that PostgreSQL uses on kind. `deleteClaim: false` is set explicitly on every volume — the
1.3.1 schema default is already `false`, and pinning it explicitly means a future default
change can never silently alter the durability contract. **Verified live (S15-39 drill):**
PVCs survive a broker pod restart, a Kafka CR deletion and a KafkaNodePool deletion (the PVC
carries no `ownerReference`; the StrimziPodSet is owned by the node pool, not the CR) — an
ordinary app rollback never touches them (the GitOps prune protection adds the second layer,
§10). Capacity on kind local-path is an accounting envelope, not a quota — recorded as a
limitation, not a promise; the kind class reports `allowVolumeExpansion: false` (verified),
so in-place resize is rejected there. Expansion follows the CSI/StorageClass online-resize
procedure where the class supports it; the full procedure and the reviewed size envelope are
recorded in `infra/kafka/cluster/storage/README.md` and gate-enforced
(`scripts/check-kafka-storage.sh`, CI `kafka-storage-gate`) (`S15-39`).

**6. Listeners and access — internal only.**

One internal listener with TLS for client traffic; clients connect through the Strimzi-generated
bootstrap Service `<cluster>-kafka-bootstrap` (cluster name `agentflow-kafka`) and reach the
per-broker advertised endpoints (`<cluster>-kafka-<id>.<cluster>-kafka-brokers.<namespace>.svc`)
from the API/worker pods (`S15-38`). No external listener, no Ingress/NodePort/LoadBalancer in
the MVP; Pod IPs and host networking are excluded from client config. Listener certificates and
the trust chain are distributed via Secret references (§7).

**7. Security path — TLS + SCRAM-SHA-512 + ACL, deny by default.**

- TLS on the client listener (encryption in transit); Strimzi-generated certificates and the
  trust chain distributed via Secret references (`S15-43`).
- Client authentication: **SCRAM-SHA-512** via `KafkaUser` CRs (`S15-42`, `S15-43`) — the MVP
  mechanism. Keycloak OIDC authenticates users at the API boundary; it does not imply OAuth at
  the broker, and no broker-side IdP integration is added for the MVP.
- Authorization: ACLs via the `simple` authorizer, least privilege per runtime identity
  (API/outbox publisher, workflow worker, ingestion worker, smoke, operations); each consumer
  role scoped to its own consumer groups; no wildcard `*` ACL for runtime identities. The full
  access matrix lands in
  [`kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) with `S15-42`.
- SCRAM passwords and certificates live in Kubernetes Secrets only — never in Git, values,
  logs or traces (invariant 8). No plaintext listener is published; credentials never travel
  in command-line args or ConfigMaps.

**8. Topic and user lifecycle — declarative CRs, no runtime auto-creation.**

Topics exist only as declared `KafkaTopic` CRs provisioned before the app rollout (`S15-41`):
the six workflow topics and two document topics of the catalogue (`kafka-topics.md`) plus the
DLQ topics (bounded access, longer retention — evidence for investigation, never an infinite
retry queue). Runtime producers never create topics; partition-count changes require a key
ordering assessment. Users exist only as `KafkaUser` CRs (§7). The event contract stays
JSON + JSON Schema validated in tests (`contracts/events/`).

**9. Durability and replication per profile.**

`local`: replication factor 1 / `min.insync.replicas` 1 — no durability promise beyond the pod
and its PVC. `ha-test`/`prod-like`: RF 3 with `min.insync.replicas=2` for the critical event
topics; `offsets.topic.replication.factor`, transaction-state-log replication/min ISR aligned
with the broker count; `unclean.leader.election.enable=false`; retention per the catalogue's
defaults (7 days for workflow/document topics, 30 days for DLQ — `kafka-topics.md`); producers
use `acks=all` + idempotence + bounded retries (the outbox publisher already does — `S06-09`).
JVM heap is sized inside the pod memory limit (`S15-40`). A profile never promises durability
it does not have the brokers/replicas for. S15-40 landed this configuration as versioned
manifests — the `local` baseline + shared safety/limit keys in the `Kafka` CR
(`infra/kafka/cluster/kafka.yaml`), HA RF 3 / `min.insync.replicas` 2 in
`infra/kafka/cluster/ha-durability-overlay.yaml` (JSON Merge Patch, RFC 7386) — enforced by
`scripts/check-kafka-durability.sh` (CI `kafka-durability-gate`); the per-topic settings of the
S15-41 catalogue build on this baseline.

**10. GitOps order and stateful-resource protection.**

The plan's order is fixed and restated here: Strimzi Operator/CRD Ready →
`KafkaNodePool`/`Kafka` CR Ready → `KafkaUser`/`KafkaTopic` provisioned → monitoring →
API/worker producer/consumer rollout (`S15-52`). The Kafka infrastructure lives in its own
release/namespaces — `strimzi-system` for the operator, `agentflow-kafka` for the cluster,
topics and users — and is never rendered by the app chart; Argo CD prune/delete protection
covers the Kafka CRs, PVCs and Secrets; an ordinary app rollback never touches them.

**Implementation note (S15-52, 2026-12-09).** The wiring above landed as: the cluster stage
Application + dedicated AppProject (`infra/argocd/kafka-cluster-app.yaml` +
`kafka-cluster-project.yaml` — destinations `agentflow-kafka` + `monitoring` only, whitelists
exactly the composition's kinds, no Secret/PVC/StatefulSet/CRD), the operator-stage pair moved
into `infra/argocd/` with the other Applications (`kafka-operator-app.yaml` +
`kafka-operator-project.yaml`), and the stage manifests composed by a kustomize composition
root at `infra/kafka/kustomization.yaml` — at the `infra/kafka/` root rather than a
sub-directory overlay because kustomize v5 requires every resource to be in or below the
kustomization's directory (root containment) and the stage manifests live in sibling
directories. The composition selects exactly the local-profile resource set (17 files — the
mutually exclusive HA profiles, the Compose twin and the step-0 namespace are excluded) and
stamps the §10 order with sync waves 10 (cluster prerequisites) / 20 (pool + CR) / 30 (topics)
/ 40 (users) / 50 (monitoring); every Strimzi CR wave carries `SkipHealthCheck=true` because
CR health is version-dependent at the wave gate — the real health gate is the readiness of the
operator-managed StatefulSets, verified by the drills, never by a wave. `prune` is explicitly
`false` on every Application and the agentflow project whitelists no `kafka.strimzi.io` kind,
so the application lifecycle is independent of the Kafka lifecycle by construction. Honest
scope: Argo CD is still not live in the local kind cluster — the S15-52 drill exercises the
same composition through the documented kubectl path (`infra/argocd/README.md`); the Argo CD
sync itself is verified structurally (`scripts/check-kafka-gitops.sh`, CI
`kafka-gitops-gate`), not live.

**11. Monitoring and NetworkPolicy.**

Strimzi/Kafka JMX metrics plus a Kafka Exporter for consumer-group lag, scraped by the existing
Prometheus stack through explicitly declared internal Service/Pod endpoints — no assumption of
Prometheus Operator/ServiceMonitor CRDs (`S13-24`, `S15-46`); the `agentflow-kafka-lag` alert
rule already exists (`S13-17`). NetworkPolicy: client-listener ingress only from the API,
workflow-worker and ingestion-worker pods (plus the bounded smoke/monitoring identities);
controller/broker internal ports only between Kafka pods and the operator components;
Prometheus scrape only to the metrics endpoints; nothing exposed through
Ingress/NodePort/LoadBalancer (`S15-45`, `S15-13`). Metric labels carry no tenant/run/document
ids (invariant 9).

**Implementation note (S15-46, 2026-12-08).** The landing shaped the scrape differently from
this section's wording, for an environment reason: the "existing Prometheus stack" (the
Compose observability profile) is unreachable from a kind cluster, and CI cannot port-forward
into it. S15-46 therefore lands an **in-cluster Prometheus scraper**
(`infra/kafka/monitoring/`: Namespace `monitoring`, least-privilege pod SD bounded to the
Kafka cluster, ClusterIP Service, digest-pinned image — the same pin as the Compose Prometheus,
cross-checked between the two files by `scripts/check-kafka-monitoring.sh`) plus the two `9404`
surfaces: the broker-side JMX **javaagent (in-process**, rule set identical to the Compose
twin — the operator's 8443 metrics agent stays operator-only) and the built-in Strimzi **Kafka
Exporter** (bounded `^agentflow\.` filters, mTLS client connection to the bootstrap on 9091).
Every decision this section made still holds: **no Prometheus Operator/ServiceMonitor CRDs**,
explicitly declared scrape endpoints, nothing exposed through Ingress/NodePort/LoadBalancer, no
tenant/run/document ids in metric labels. The `agentflow-kafka-lag` alert rule stays S13-17's;
dashboards and the remaining alert set as code stay S15-47.

**Implementation note (S15-55, 2026-12-09).** The disk-pressure half of the monitoring surface
landed for the Kubernetes path: a node-exporter DaemonSet
(`infra/kafka/monitoring/node-exporter.yaml` — digest-pinned, host mounts with collector
exclusions, dns_sd headless Service, no RBAC, no NetworkPolicy admission) and the in-cluster
rule `AgentFlowKafkaNodeDiskPressure` (`infra/kafka/monitoring/alert-rules.yaml`, >80%
node-filesystem usage sustained for 5m, severity warning, bounded labels, runbook link),
loaded by the in-cluster scraper through `rule_files`. The node filesystem is the disk
holding the local-path broker PVCs; the rule is drill-verified live (pending → firing →
resolved, devlog S15-55). The kubelet/cAdvisor alternative was rejected for this task: it
would expand the scraper's privilege surface (node-proxy RBAC — an ADR per the task) for a
node-level signal the node-exporter already provides without it; a true per-PVC signal stays
a registered follow-up. Certificate expiry on the K8s path was measured and closed as N/A
for this stack (1-year Strimzi certs generated at cluster creation, internal-only 9093 TLS
endpoint, renewal-on-rollout) with a registered production follow-up. The six broker-surface
rules stay in the Compose provisioning store — in-cluster parity for them is a registered
gap, not this task's deliverable.

**12. DR and replay policy.**

Kafka is the transport and a bounded event log — never the source of truth (`ADR-002`). The MVP
recovery policy: **infrastructure from Git** (operator, CRs, topics, users) + broker data from
the surviving PVCs/replicas; delivery recovery through the PostgreSQL outbox/inbox and
idempotency (`ADR-003`/`ADR-004`) — replay only from a guaranteed-retained source (the event
log inside retention + the outbox state), and the recovery scheduler re-publishes for expired
leases (durable execution). **Inter-cluster replication (MirrorMaker2) is rejected for the
MVP** — it is adopted only under a separate, stated RPO/RTO requirement; `S15-50` lands the
`kafka-recovery` runbook and records the accepted DR/replay policy against this section.
Upgrade order (CRD/operator → Kafka version → node pools/brokers; no unsupported downgrade) is
`S15-51`. PVC snapshots and the replication factor are **not backups**: they protect against
pod/node loss, not logical corruption or deletion. No exactly-once promise is made anywhere
(invariant 3).

**Implementation note (S15-50).** The accepted policy above is recorded with measured evidence in
[`docs/runbooks/kafka-recovery.md`](../runbooks/kafka-recovery.md) (scenario A/B procedures, the
scripted drill `scripts/k8s/kafka-recovery-drill.sh`, the RPO/RTO reconciliation). The live drill
on kind (2026-12-09, `ha-test`: 38 checks, 0 failed) measured **RPO = 0 for acknowledged
(`acks=all`) events** under `min.insync.replicas=2` and **RTO ≈ 2.5 min** (single-volume loss, ISR
fully repaired) / **≈ 3.1 min end-to-end** (total namespace loss, rebuild from Git + promotion gate
green) — test-environment envelopes, not SLAs. Two operational findings are now part of the
runbook: (1) a bare namespace delete deadlocks on the Strimzi topic/user finalizers — the
two-phase deletion (finalize the CRs while the namespace is still Active, then delete the
namespace) is the documented procedure; (2) the chart renders the operator's in-namespace
RoleBindings INTO the watched namespace, so a namespace-only loss destroys them too — the rebuild
re-applies the pinned Helm release first. The replay boundary is unchanged: broker-side replay is
bounded by retention (7 days); after a total-loss rebuild the window is empty by construction and
delivery recovery runs through the PostgreSQL outbox/inbox (the runnable check is the messaging
reliability IT).

**13. Out of MVP scope.**

Kafka Connect, MirrorMaker2 and Schema Registry are not added without a separate use case: a
Schema Registry is a later increment after a stable envelope (`kafka-topics.md`).

## Alternatives considered

1. **Hand-rolled StatefulSet + PVC + Service (no operator).** Full control, but KRaft quorum
   management, rolling updates, TLS rotation, topic/user lifecycle and PVC lifecycle all become
   hand-operated — exactly the surface the plan fixed Strimzi to cover. Rejected.
2. **Confluent for Kubernetes (CFK).** A vendor operator that deploys Confluent Platform only
   (not upstream Apache Kafka), under an enterprise license after trial — vendor lock-in and
   license cost for a transport the platform already models with upstream Kafka + Strimzi CRs.
   Rejected.
3. **kOperator (Banzai Cloud/Cisco).** Apache 2.0, but independent comparisons (2026) note
   slowing development activity and extra networking complexity; its KRaft operations story is
   less mature than Strimzi's. Rejected.
4. **KubeDB / KubeBlocks (general-purpose database operators with a Kafka engine).** The
   Kafka-specific CRD surface (topics, users, ACL) and the KRaft operations story are secondary
   to their database-operator core. Rejected.
5. **Strimzi with ZooKeeper.** Not an option: Apache Kafka 4.0 removed ZooKeeper, and the
   pinned stack is KRaft-native. Rejected.
6. **HA in the default profile (3 nodes everywhere).** Mirrors production-like thinking but is
   dishonest for a single-node kind profile: it doubles the local resources, adds quorum/
   replication machinery to every demo, and bakes the demo into a non-demo claim. Rejected for
   the default; kept as the opt-in `ha-test` overlay.
7. **One release namespace (app + Kafka together).** Simpler render, but violates the plan's
   "separate infrastructure release" gate, makes app rollback touch stateful resources, and
   breaks Argo CD wave ordering. Rejected.
8. **Kafka 4.3.2 instead of 4.3.1.** Supported by Strimzi 1.3.1, but it diverges from the
   Compose pin (`apache/kafka:4.3.1`); one broker version across profiles wins. 4.3.2 is the
   candidate for the next coordinated bump. Rejected for now.
9. **OAuth/OIDC (Keycloak) at the broker instead of SCRAM-SHA-512.** Strimzi supports OAuth
   listeners, but that adds a broker-side IdP integration surface the MVP does not need;
   Keycloak stays at the API user-auth boundary. SCRAM-SHA-512 + ACL is the bounded baseline
   (`S15-43` revisits only if this ADR's choice is outweighed with justification — it is not).
   Rejected for the MVP.
10. **MirrorMaker2 / inter-cluster replication for DR now.** Only justified under a separate
    RPO/RTO requirement; the MVP DR policy is Git restore + replay from guaranteed-retained
    sources. Rejected for now (`S15-50`).

## Consequences

- **Positive:** one pinned Kafka stack across profiles (4.3.1 everywhere, digest-pinned broker
  image); a managed lifecycle (quorum, rolling updates, TLS rotation, topic/user reconciliation)
  instead of hand-held operations; a security path (internal TLS + SCRAM-SHA-512 +
  deny-by-default ACL) exercised from day one in `local`/`ha-test`, not invented at prod-like
  time; Kafka as a separate infrastructure release — an app rollback never touches stateful
  resources; an honest DR policy: Kafka is the transport, PostgreSQL + outbox/inbox is the
  recovery contract.
- **Negative / operational:**
  - The `local` profile is **not HA** and gives no survivability guarantee: a pod loss takes
    the broker (and its PVC) with it. The app fails closed — the outbox retains events and the
    recovery scheduler re-publishes — never a silent fallback.
  - The `ha-test` quorum on a single-node kind cluster is a pod-level demo, not a production-HA
    claim; `prod-like` is documented but not deployed locally.
  - kind local-path PVCs are an accounting envelope, not a quota; broker data has no backup
    beyond PVCs/replicas (by design — Kafka is not the source of truth).
  - The operator adds a control-plane component with a chart-owned CRD lifecycle; upgrades
    follow the CRD/operator path separately from brokers (`S15-51`); uninstall does not delete
    the CRDs.
  - The Strimzi broker image lineage differs from Compose's upstream `apache/kafka` image — the
    same Kafka version, but a different build; a bump touches both pins in one PR.
  - SCRAM credential and certificate rotation needs runbook procedures (`S15-42`/`S15-43`);
    secret material never leaves Secret references.
  - kind is a single control-plane node — a node-level failure takes the whole local profile
    down; recorded, not mitigated locally.
- **Follow-ups:**
  - The Sprint 15 deployment tasks land this decision: `S15-36`…`S15-53` (operator install,
    node pools + profiles, Cluster CR + internal listeners, storage, durability, topics,
    users/ACL, TLS/SASL, Spring Kafka client wiring, NetworkPolicy, metrics, dashboards/alerts,
    smoke, failover tests, DR policy + runbook, upgrades, Argo CD, operations guide).
  - The access matrix (per-identity ACLs) lands in `kafka-kubernetes.md` with `S15-42`; the
    failure-test doc landed with `S15-49` (`docs/testing/kafka-kubernetes-failure-tests.md`); the
    runbooks landed incrementally — `kafka-operations` with `S15-47` (extended by `S15-53`:
    the Kubernetes-profile operations surface + the rotation runbook), `kafka-recovery` with
    `S15-50`, `kafka-upgrade` with `S15-51` — and the operations-guide extension of
    `kafka-kubernetes.md` landed with `S15-53` (§11, the clean-deployment runbook).
  - Version bumps (Strimzi, Kafka, Kubernetes) are coordinated PRs updating the Compose pin,
    this ADR's pin table and the compatibility re-check together — never `latest`.