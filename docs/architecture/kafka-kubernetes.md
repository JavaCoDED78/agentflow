# Kafka in Kubernetes — AgentFlow

> **Status:** Accepted
> **Owner:** `messaging` (the event transport: the `agentflow.*` topic namespace, the envelope,
> the publisher/consumer and the DLQ) — the cluster is owned by the `agentflow-kafka`
> infrastructure namespace, not by the app chart; per-role client identities are owned by the
> consuming modules
> **Task:** `S02-23`
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 2 `S02-23`, Sprint 15
> deployment tasks `S15-36`…`S15-53`, Sprint 13 Kafka observability `S13-24`) ·
> [`ADR-030`](../adr/ADR-030-kafka-kubernetes.md) (the decision this document anchors) ·
> `ADR-002`/`ADR-003`/`ADR-004` (PostgreSQL source of truth; at-least-once + idempotency;
> transactional outbox) · [`kafka-topics.md`](./kafka-topics.md) (the topic catalogue) ·
> `S01-12` (the Compose profile, the source of truth for the pinned stack)
> **Purpose:** the operational reference for how the Kafka event transport runs in the local
> Kubernetes profile — what is managed, what is not, how the versions are pinned, the
> clean-deployment procedure (§11) and what the local profile explicitly does **not** promise.

---

## 0. Where this sits

The runtime stacks are deliberately separate:

| Scope | What it owns | Who manages it |
|---|---|---|
| **Compose** (`infra/compose/docker-compose.yml`) | The pinned local development stack — one combined KRaft node (`apache/kafka:4.3.1`, `broker,controller` roles, PLAINTEXT listeners) | Compose (`messaging` / `full` profiles, `S01-12`) |
| **Kubernetes** (`infra/helm/agentflow/`) | The stateless workloads (api / workflow-worker / ingestion-worker) | the app Helm chart |
| **Kubernetes — event transport** (`strimzi-system` + `agentflow-kafka` namespaces, `infra/kafka/`) | The Strimzi operator, the `KafkaNodePool`/`Kafka` CRs, the broker PVCs, the `KafkaUser`/`KafkaTopic` CRs, NetworkPolicy and monitoring | the Strimzi operator + GitOps (Sprint 15) |

The app chart is **stateless** and renders no Kafka infrastructure; the cluster is owned by the
dedicated infrastructure namespaces, not the app chart. The compose profile is unchanged by this
document — `S01-12` is still the default local development path (a single PLAINTEXT node). This
document governs the Kubernetes profile: the same Kafka version (4.3.1), the stricter security
path (internal TLS + SCRAM-SHA-512 + ACL — §5) and the operator-managed lifecycle. The Sprint 15
tasks landed the broker into the kind profile (`S15-38`+ — the cluster runs on `agentflow-local`
since the S15-48/S15-52 drills); the local demo **render** still keeps the app-side publisher off
(`values-local.yaml`: `AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"` — the demo render proves the pod
contract and the rollout procedure, never a live message flow). Wiring a release to the broker is
the opt-in procedure — §11 step 8 + `docs/deployment/configuration.md` ("Kafka client wiring").

---

## 1. The operator: Strimzi

The decision, the pinned versions and the compatibility verification live in
[`ADR-030`](../adr/ADR-030-kafka-kubernetes.md) §1–§2. In short:

- **Strimzi Kafka Operator 1.3.1** (released 2026-11-04), installed from the official Helm
  chart asset `strimzi-kafka-operator-helm-3-chart-1.3.1.tgz` into the dedicated
  **`strimzi-system`** namespace (`S15-36`) — never a `latest` tag, never a floating `main`.
- Watching is scoped to the Kafka infrastructure namespace (`agentflow-kafka`) — the operator
  never watches the app namespace or all cluster namespaces.
- CRD API: **`kafka.strimzi.io/v1`** (stable since Strimzi 1.0.0). Manifests are written against
  v1 directly; the v1beta2→v1 conversion tool is not used (known field-preservation defects —
  `ADR-030` §1).
- The chart owns the CRD lifecycle: uninstall does not delete the CRDs. Operator/CRD upgrades
  are a separate path from broker upgrades (`S15-51`).
- The operator is never reachable through an external Ingress; the application workloads never
  hold cluster-admin.

---

## 2. Topology — three profiles, never mixed

| Profile | Shape | Quorum / durability | Purpose |
|---|---|---|---|
| `local` | One combined node (`roles: [controller, broker]`, `replicas: 1`) + persistent storage | RF 1 / min ISR 1 — **no quorum margin, no replication** | Development; mirrors the Compose single-node profile. Explicitly **non-HA** |
| `ha-test` | Three combined nodes (`replicas: 3`) + persistent storage | 3-member KRaft quorum (tolerates one failure), RF 3 / min ISR 2 for critical topics | Failover and replication demonstrations (`S15-37`, `S15-49`) |
| `prod-like` | Dedicated controller pool (3 controllers) + broker pool (≥ 3 brokers), anti-affinity / topology spread | 3-member controller quorum, RF 3 / min ISR 2 | The documented target topology for a real cluster |

Manifests: `infra/kafka/cluster/node-pools/` (`local.yaml`, `ha-test.yaml`,
`prod-like.yaml` — S15-37) + the cluster CR `infra/kafka/cluster/kafka.yaml`
(S15-38 — identity, version/image pins, the internal TLS listener, the entity
operators, the config baseline); gates: `scripts/check-kafka-node-pools.sh`
(CI `kafka-node-pools-gate`) + `scripts/check-kafka-cluster.sh` (CI
`kafka-cluster-gate`).

Honest limits (`ADR-030` §4, §10):

- The kind cluster is a **single control-plane node** — the `ha-test` quorum is exercised at
  pod level: a protocol demo, not a production-HA claim.
- `prod-like` is **not deployed on the single-node kind cluster** — it is the target the
  manifests describe; the local profiles never impersonate it.
- No profile mixes roles silently: the combined `[controller, broker]` shape is a compact
  profile choice (`local`, `ha-test`), the dedicated pools are the `prod-like` choice.

---

## 3. Version pinning and verification

| Component | Pin | Source / verification |
|---|---|---|
| Strimzi operator | `1.3.1` (latest stable) | strimzi.io/downloads + official GitHub release, verified 2026-12-06 |
| Operator Helm chart | `strimzi-kafka-operator-helm-3-chart-1.3.1.tgz` | official 1.3.1 release assets |
| Operator image | `quay.io/strimzi/operator@sha256:55f43849559a0d151be473c588c89e9d72649ecadf088c8b9d92d37654a5e5eb` | official 1.3.1 release notes |
| Apache Kafka | `4.3.1` | Compose pin (`apache/kafka:4.3.1`, `S01-12`) + 1.3.1 release image table (4.2.0–4.3.2) |
| Broker image | `quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a` | official 1.3.1 release notes (Apache Kafka 4.3.1) |
| Kubernetes | kind `kindest/node:v1.37.0` (`infra/kind/kind-config.yaml`) | Strimzi 1.3.1 supports Kubernetes 1.32 and newer (release notes) |

A bump is a coordinated PR: the Compose pin, the pins above and the compatibility re-check
change together — never `latest`, never one profile alone. Kafka 4.3.2 is supported by 1.3.1 but
is not adopted now (one broker version across profiles wins — `ADR-030` §2, alternative 8).

The Kafka CR transcribes these pins (`spec.kafka.version: 4.3.1`,
`metadataVersion: 4.3-IV0`, the digest-pinned `image` — S15-38). The broker image's source of
truth is the release-notes **digest**: the `1.3.1-kafka-4.3.1` tag was re-pushed after the
release and resolves to a different index, so the CR pins the immutable digest instead (decision
record: `infra/kafka/cluster/README.md`).

---

## 4. Installation and rollout order (GitOps)

The plan's order is fixed (`ADR-030` §10, `S15-52`):

```text
Strimzi Operator/CRD Ready
  → KafkaNodePool / Kafka CR Ready
  → KafkaUser / KafkaTopic provisioned
  → monitoring
  → API / worker producer-consumer rollout
```

- The Argo CD applications are separate per layer (operator → cluster → topics/users →
  monitoring → AgentFlow workloads); the Kafka infrastructure is **not** part of the app chart.
  S15-52 landed the wiring: `infra/argocd/kafka-operator-app.yaml` (stage 1) and
  `infra/argocd/kafka-cluster-app.yaml` (stages 2–4, a single source at the GitOps
  composition root `infra/kafka/kustomization.yaml`), each with its own least-privilege
  AppProject; the composition stamps the stage order with sync waves 10/20/30/40/50 and
  `SkipHealthCheck` on every Strimzi CR wave.
- Argo CD prune/delete protection covers the Kafka CRs, PVCs and Secrets: an ordinary app
  rollback never deletes stateful resources (`S15-52`) — `prune` is explicitly `false` on
  every Application, and the agentflow project whitelists no `kafka.strimzi.io` kind, so the
  application lifecycle cannot create or delete Kafka resources at all.
- The repeat sync is idempotent; the operator and CRDs are Ready before any Kafka CR is applied
  (`S15-36`; the local drill verifies convergence + idempotency through the kubectl path —
  `infra/argocd/README.md`).

---

## 5. Listeners, access, TLS, ACL and NetworkPolicy

- **One internal listener with TLS** for client traffic — the `tls` listener on port 9093
  (`infra/kafka/cluster/kafka.yaml`, S15-38; pinned by `scripts/check-kafka-cluster.sh`); no
  plaintext listener is published. Since S15-43 the listener also carries the committed
  authentication block (`authentication.type: scram-sha-512` — exactly the type key; pinned
  by `scripts/check-kafka-auth.sh`). Clients connect through the Strimzi-generated bootstrap
  Service `agentflow-kafka-kafka-bootstrap` and reach the per-broker advertised endpoints
  (`agentflow-kafka-<id>.agentflow-kafka-kafka-brokers.<namespace>.svc`) from the API/worker
  pods (`S15-38`); the advertised endpoint templates are deliberately not overridden — the
  default internal-listener DNS names are the client contract.
- **No external exposure in the MVP**: no external listener, no Ingress/NodePort/LoadBalancer;
  Pod IPs and host networking are excluded from client config.
- **Client authentication: SCRAM-SHA-512** via `KafkaUser` CRs (`S15-42`); the listener-side
  wiring (`authentication.type: scram-sha-512` on the `tls` listener) landed with `S15-43`
  (pinned by `scripts/check-kafka-auth.sh`). Clients connect with
  `security.protocol=SASL_SSL` + `sasl.mechanism=SCRAM-SHA-512`, trusting the Strimzi-generated
  `agentflow-kafka-cluster-ca-cert` Secret (the cluster CA certificate) with hostname
  verification against the internal DNS names. Keycloak OIDC authenticates users at the API
  boundary — it does **not** imply OAuth at the broker.
- **Authorization:** the `simple` authorizer, deny by default (ADR-030 §7) — least privilege per
  runtime identity. The access matrix (landed with `S15-42`; the CRs live in `infra/kafka/users/`,
  one identity per file; pinned by `scripts/check-kafka-users.sh`; the Secret contract and the
  rotation mechanics in `infra/kafka/users/README.md`):

| Identity | Role | Reads | Writes | Consumer group (read) |
|---|---|---|---|---|
| `agentflow-api` | API / outbox publisher — the single publisher (S16-27) | — | workflow `run-requested`, `run-resumed`, `run-rejected`; document `ingestion-requested`, `indexed` | — (the API role never consumes) |
| `agentflow-workflow-worker` | workflow execution worker | — (no in-app consumer — the run journey is DB-polling driven; S16-28 trimmed the unused Read rules) | — (zero rules — S16-27: the single-publisher wiring pins this role's outbox publisher off; `step-ready`/`run-finished` are declared surfaces with no in-app producer, `run-resumed`/`run-rejected` are delivered by the api identity) | — (group Read trimmed by S16-28 — no in-app consumer) |
| `agentflow-ingestion-worker` | ingestion worker | document `ingestion-requested` | — (S16-27: `indexed` is delivered by the api identity — the single publisher) | `agentflow.ingestion-worker` |
| `agentflow-smoke` | smoke role (S15-48) | the smoke topic `agentflow.smoke.correlation.v1` (+ `Describe`) | the smoke topic `agentflow.smoke.correlation.v1` | `agentflow.smoke` |
| `agentflow-operations` | operators (not a runtime role) | everything under `agentflow.` (prefix: `Read`, `Describe`, `DescribeConfigs`) | — | everything under `agentflow.` (prefix) |

  `DescribeConfigs` on the operations topic prefix is part of the investigation scope, not a
  mutation surface: the Kafka 4.x `kafka-topics --describe` tool fetches topic configs internally
  (the S15-42 live drill proved it — the broker denies `DescribeConfigs` without the rule, and the
  standard shape-check tool fails). ACL listing itself needs a cluster-level `DESCRIBE`, which no
  AgentFlow identity holds. Topic names above are abbreviated: workflow topics are
  `agentflow.workflow.<name>.v1`, document
  topics are `agentflow.document.<name>.v1`; the gate pins the full names. Boundaries the matrix
  encodes (all gate-enforced): no wildcard `*` ACL for runtime identities — only
  `agentflow-operations` holds a pattern, pinned to the namespace-bounded `agentflow.` prefix; each
  consumer role is scoped to its own group (the workflow-worker role holds no group ACL — no
  in-app consumer, trimmed by S16-28); failure events go to the `dlq_messages` DB path (no
  failure topic exists, so no runtime identity has DLQ access — the `.dlq` topics are the
  operations identity's bounded investigation scope); the smoke topic is declared by
  S15-48 (`agentflow.smoke.correlation.v1` — single partition, short retention, no DLQ
  mirror; the catalogue's "Smoke / diagnostic topic" section) and the smoke Job reads/writes
  only that topic under the `agentflow-smoke` identity; no
  runtime identity holds topic-creation or mutation operations, and broker-side
  `auto.create.topics.enable: false` (S15-41) makes a write to an undeclared topic fail with
  `UNKNOWN_TOPIC_OR_PARTITION` instead of creating one.
  Single-publisher wiring (S16-27): the outbox claim is topic-agnostic — any role with a
  publisher loop can claim any enqueued event — so a kafka-wired deploy runs exactly ONE
  publisher: the api role (the chart pins the publisher off for the worker roles via per-role
  Spring command-line args, `roles.<role>.args`). The api identity therefore holds the Write
  rule of every produced topic, whichever role enqueued it — the ingestion-worker role enqueues
  `indexed` through the outbox (IngestionService); the api identity delivers it — and the
  workflow-worker identity holds no ACL rules (the CR stays for SCRAM client attribution).
  `step-ready` / `run-cancelled` / `run-finished` are declared surfaces with no in-app
  producer (see the declared-surface annotation in [`kafka-topics.md`](./kafka-topics.md)).
- **NetworkPolicy (S15-45, landed; extended by S15-46)**: the broker ingress contract is the
  Git-owned manifest `infra/kafka/security/network-policy.yaml` (flow schema:
  `infra/kafka/security/README.md`) — deny-by-default, matched to the **observed** Strimzi
  1.3.1 topology: 9093 (client TLS) only from the three runtime-role pods (api,
  workflow-worker, ingestion-worker — the migrations role carries no Kafka wiring and is not
  admitted) plus the S15-48 in-cluster smoke Job pod (same namespace, bounded by its own
  `agentflow.io/component: kafka-smoke` rule), 9090
  (control-plane) from the Kafka pods + the cluster operator, 9091 (replication) from the Kafka
  pods + the cluster operator + the entity operator + the Kafka exporter pod (its bootstrap is
  `<bootstrap>:9091` — the mTLS replication listener, verified live; the exporter dials the same
  listener with an operator-generated client certificate, `CN=agentflow-kafka-kafka-exporter` —
  drill-verified), 8443 (metrics agent) from the cluster operator **only** (the S15-46 drill
  moved the scrape identity to 9404), 9404 (metrics surface — the in-process JMX javaagent) from
  the in-cluster metrics scraper (monitoring ns); the exporter pod's own 9404 is bounded by
  `exporter-network-policy.yaml`. No ipBlock/wildcard/external namespace; no
  Ingress/NodePort/LoadBalancer anywhere (ClusterIP-only by construction). The policy is
  Ingress-only — broker egress is deliberately unrestricted; the **app-side** egress contract
  (DNS 53 + the declared dependency ports) lives in the chart's `networkPolicy` block (S15-13,
  `scripts/check-helm-network-policies.sh`).
  **Operator generation is OFF** (`infra/kafka/operator/values.yaml`:
  `generateNetworkPolicy: false`) — with the chart default the operator generates a listener
  policy whose 9093 rule carries no `from:` (allow-all), which would void every bounded rule
  (Network Policies are additive). Gate: `scripts/check-kafka-network-policy.sh` (CI
  `kafka-network-policy-gate`), with self-tests against planted tampering. **Honest limits:**
  kind's CNI (kindnet) does not enforce NetworkPolicy, so a live deny cannot be observed on
  kind — the contract is proven at the manifest + gate level and the topology at the Strimzi
  level; enforcement needs a policy-enforcing CNI (Cilium/Calico) in a real cluster. The app
  is not deployed on kind, so the 9093 role rules match nothing live today (the contract for
  the app rollout). The S15-48 smoke Job's 9093 rule is the same story on kind: the Job runs
  and round-trips (kindnet does not enforce the policy), so the rule is proven at the manifest
  + gate level, not as a live deny.
- **Secrets**: SCRAM passwords and certificates live in Kubernetes Secret references only —
  never in Git, values, logs or traces (invariant 8). The `KafkaUser` CRs carry no credentials:
  the User Operator generates them into the Secret named after the user (landed with `S15-42`).
  Rotation goes through deleting the generated Secret — the operator regenerates the password and
  updates the broker-side SCRAM credentials, then the affected roles roll out; no manual
  credential copying. The full rotation runbook (cadence, verification, rollback) lives in
  [`kafka-operations.md`](../runbooks/kafka-operations.md) (S15-53); the mechanics are documented
  in `infra/kafka/users/README.md`.
- **Client wiring in the app chart (S15-44, landed)**: the chart's `kafka` block (default
  `enabled: false`) renders the non-secret client configuration only — the bootstrap Service DNS
  (`AGENTFLOW_KAFKA_BOOTSTRAP`, the cluster's internal `agentflow-kafka-kafka-bootstrap`
  Service on the `tls` listener 9093 — never a hardcoded broker address or a Pod IP), the
  `SASL_SSL` / `SCRAM-SHA-512` contract keys and the per-runtime-role client id
  `agentflow-<role>` (the KafkaUser identity name, so broker-side attribution matches the SCRAM
  identity and the audit trail). Credentials are name-only Secret references: per-role
  `<credentialsSecretPrefix>-<role>-credentials` mirrors of the generated KafkaUser Secrets
  (the `AGENTFLOW_KAFKA_SASL_JAAS_CONFIG` key), the shared `agentflow-kafka-truststore` mirror
  (`ca.p12` — the PKCS12 truststore built from the PUBLIC cluster CA, projected read-only at
  `/etc/agentflow/kafka-ca/ca.p12`) and its integrity-password mirror. The mirrors are created in
  the release namespace by `scripts/kafka-provision-k8s.sh` (the S15-29 mirror pattern — names
  and keys only, values never decoded); `enabled: true` means the mirrors exist — a missing
  mirror leaves the pod in `CreateContainerConfigError` (the fail-loud posture for a persistent
  config error). The local kind overlay keeps the publisher OFF; the clean-room cluster
  deploys the Strimzi stack separately (D2=1) and the chart render never contains a broker.
  The single-publisher wiring (S16-27) rides the same render: the api role is the only role
  whose outbox publisher runs in a kafka-wired deploy — the worker roles render the
  publisher-off Spring arg (`roles.<role>.args` — command-line args outrank the env/yml
  property sources, so the profile default needs no edit); the per-role client ids stay
  distinct (broker-side attribution unchanged).
  Gate: `scripts/check-helm-kafka.sh` (CI `helm-kafka-gate`); the app-side contract lives in
  `docs/deployment/configuration.md` ("Kafka client wiring").

---

## 6. Topics, users and durability policy

- Topics exist only as declared **`KafkaTopic` CRs** provisioned before the app rollout
  (`S15-41` — landed: `infra/kafka/topics/`, 16 CRs = the eight catalogue topics + the 1:1 DLQ
  mirror); runtime producers never create topics — `auto.create.topics.enable: false` in the
  `Kafka` CR. The catalogue — six workflow topics, two document topics, partition key
  `tenantId:<aggregateId>` — lives in [`kafka-topics.md`](./kafka-topics.md); partition-count
  changes require a key-ordering assessment. `scripts/check-kafka-topics.sh` (CI
  `kafka-topics-gate`) enforces the catalogue coverage, the CR shape and pinned config, the
  RF/min-ISR inheritance and the auto-creation flag.
- **DLQ topics** are separate CRs — one `.dlq` counterpart per catalogue topic (the 1:1 mirror
  rule) — with bounded access and a longer retention window (30 days / 128 MiB byte cap) —
  evidence for investigation, never an infinite retry queue (`S06-11`, `S15-41`).
- The topic CRs carry **no replication pins**: `spec.replicas` and a per-topic
  `min.insync.replicas` are deliberately absent — RF/min ISR inherit the profile broker config
  (the table below; the pinned 1.3.1 CRD documents the inheritance), so one manifest set is
  correct on every profile.
- Durability per profile (`ADR-030` §9, `S15-40`):

| Concern | `local` | `ha-test` / `prod-like` |
|---|---|---|
| Replication factor | 1 | 3 |
| `min.insync.replicas` (critical topics) | 1 | 2 |
| `offsets.topic.replication.factor`, transaction-state-log replication/min ISR | 1 | aligned with the broker count |
| `unclean.leader.election.enable` | `false` | `false` |
| Retention (workflow/document topics) | 7 days (catalogue default) | 7 days (catalogue default) |
| Retention (DLQ topics) | 30 days (catalogue default) | 30 days (catalogue default) |

- Producers use `acks=all` + idempotence + bounded retries — the outbox publisher already does
  (`S06-09`, [`kafka-topics.md`](./kafka-topics.md)); the Spring Kafka client wiring landed with
  `S15-44` (the chart `kafka` block + `scripts/check-helm-kafka.sh`, §5). JVM heap is sized
  inside the pod memory limit (`S15-40`).
- A profile never promises durability it does not have the brokers/replicas for: `local` is a
  development profile, full stop.
- The durability configuration has landed as versioned manifests and is gate-enforced: the
  `local` baseline (RF/min-ISR `1/1/1/1/1`) plus the shared safety/limit keys
  (`unclean.leader.election.enable=false`, bounded `message.max.bytes`, pinned network/io thread
  counts) live in the `Kafka` CR (`infra/kafka/cluster/kafka.yaml`); the HA profiles apply
  `infra/kafka/cluster/ha-durability-overlay.yaml` — a JSON Merge Patch (RFC 7386) carrying
  exactly the five replication keys (RF 3 / `min.insync.replicas` 2) and leaving the shared keys
  untouched. `scripts/check-kafka-durability.sh` (CI `kafka-durability-gate`) enforces the
  baseline + shared keys, the overlay shape (exactly five keys, min ISR < RF and >= 2), RF/min-ISR
  against the HA profiles' broker counts, every pool's JVM heap inside its pod memory limit, and
  self-tests against planted tampering.

---

## 7. Storage and resources

- Per-broker **`persistent-claim`** volumes — one individual PVC per JBOD volume,
  never a shared RWX volume (structurally impossible: the pinned 1.3.1 jbod schema
  has no `existingClaim`); the kind profiles use the same `standard` StorageClass
  (rancher.io/local-path) that PostgreSQL uses on kind. The full reviewed contract —
  StorageClass decision, capacity envelope, PVC lifecycle, expansion procedure,
  scheduling — lives in `infra/kafka/cluster/storage/README.md` (S15-39) and is
  gate-enforced (`scripts/check-kafka-storage.sh`, CI `kafka-storage-gate`).
- `deleteClaim: false` is set explicitly on every volume: the 1.3.1 schema default is already
  `false`, and the explicit pin means a future default change can never silently alter the
  durability contract. **Verified live (S15-39 drill):** the PVC survives a broker pod
  restart, a `Kafka` CR deletion and even a `KafkaNodePool` deletion (the PVC carries no
  `ownerReference`; the StrimziPodSet is owned by the node pool, not the CR); records
  written before the restart consume back unchanged after it.
- Capacity on kind local-path is an **accounting envelope, not a quota**; the kind
  StorageClass reports `allowVolumeExpansion: false` (verified), so in-place resize is
  rejected there — growing the envelope is a documented contract change; the online-resize
  procedure for expansion-capable classes is recorded in `storage/README.md` (S15-39).
- The JBOD volume mounts at `/var/lib/kafka/data-0` (ext4) and carries both `log.dirs` and
  `metadata.log.dir` (`kraftMetadata: shared` — the official single-volume layout).
- Requests/limits and JVM heap are sized per profile so the whole stack fits the kind node
  (`S15-37`, `S15-40`).

---

## 8. Monitoring (S15-46, landed)

- **Broker-side:** the Prometheus JMX Exporter **javaagent runs inside the broker
  container** (`spec.kafka.metricsConfig` — no sidecar), serving the rule set of the
  `agentflow-kafka-jmx-exporter` ConfigMap (the Kubernetes twin of the Compose rule set —
  identical rules + `lowercaseOutputName`, verified by the gate) on the broker pod's
  `9404/tcp-prometheus`.
- **Client-side:** the built-in Strimzi **Kafka Exporter** pod (`spec.kafkaExporter` —
  SPEC level: the 1.3.1 CRD strict-decodes it there, NOT under `spec.kafka`), image
  pinned to the digest-pinned cluster image (the kafka image ships the danielqsj
  `kafka_exporter` binary — measured v1.11.0; the operator's floating-tag default is
  deliberately not used), `^agentflow\.` topic/group filters, dialing the bootstrap on
  `9091` with an operator-generated mTLS client certificate (drill-verified), serving
  `kafka_exporter` on its pod's `9404`.
- **Scrape:** an in-cluster Prometheus scraper Deployment (`monitoring` namespace —
  `infra/kafka/monitoring/`) discovers the two surfaces via pod SD bounded to
  `strimzi.io/cluster=agentflow-kafka` + the component-type labels, relabels to the bounded
  `cluster`/`broker` identity (the pod-set name) and scrapes at `15s`. The scrape assumes
  **no Prometheus Operator/ServiceMonitor CRDs** (`S13-24`, `S15-46`); the "existing stack"
  shape is an implementation note in ADR-030 §11 (the Compose stack is unreachable from
  kind/CI).
- **Network:** the scraper reaches the two `9404` surfaces only (broker policy + exporter
  policy, `infra/kafka/security/`); `8443` stays operator-only; no data port (9093/9090/9091)
  is ever open to a monitoring identity.
- The `agentflow-kafka-lag` alert rule already exists (`S13-17`); dashboards and the rest of the
  alert set are code-provisioned (`S15-47` — landed: the `agentflow-kafka-cluster` dashboard +
  the six rules in `kafka-alerts.yaml`, runbook `kafka-operations.md`) — never a manual UI edit.
- Metrics carry `cluster`, `broker`, `topic`, `consumer_group` labels per the cardinality
  policy — never `tenantId`, `runId` or `documentId` (invariant 9); the exporter and the metrics
  endpoints are never reachable from outside (ClusterIP-only, no Ingress/NodePort/LB).
- **Drill evidence (2026-12-08, kind + Strimzi 1.3.1, Kafka 4.3.1 — the cluster pin; the
  operator's default exporter image line is 4.3.2, deliberately not used, ADR-030 §2/§8.8):**
  both Prometheus jobs
  `up` (the broker pod's 9404 via `kafka-jmx-exporter`, the exporter pod's 9404 via
  `kafka-exporter`); `kafka_consumergroup_lag = 7` on partition 1 of the REAL
  `agentflow.workflow-worker` group (topic `agentflow.workflow.run-requested.v1`; partitions
  0/2 at 0) — a real committed-offset group measured through the scrape pipeline, no
  synthetic resource; `kafka_controller_activecontrollercount = 1` (labels
  `cluster=agentflow-kafka`, `broker=agentflow-kafka-dual-role-0`); JMX rule-mapped series
  flowing from the broker's 9404.
- **Gate:** `scripts/check-kafka-monitoring.sh` (CI `kafka-monitoring-gate`) — surface shape
  (metricsConfig + spec-level kafkaExporter, digest pins, bounded filters), twin consistency,
  scrape-config scope, scraper RBAC least privilege, the Compose pin cross-check, no credential
  material, no exposure kinds, and self-tests against planted tampering.

---

## 9. DR and replay policy

The full policy is [`ADR-030`](../adr/ADR-030-kafka-kubernetes.md) §12. In short: Kafka is the
transport and a bounded event log — **never the source of truth** (`ADR-002`). Recovery is
infrastructure from Git + broker data from the surviving PVCs/replicas; delivery recovery
runs through the PostgreSQL outbox/inbox and idempotency (`ADR-003`/`ADR-004`), replaying only
from a guaranteed-retained source. PVC snapshots and the replication factor are **not
backups** — they protect against pod/node loss, not logical corruption or deletion.
Inter-cluster replication (MirrorMaker2) is adopted only under a separate, stated RPO/RTO
requirement; `S15-50` landed the `kafka-recovery` runbook and the accepted policy
(`ADR-030` §12 implementation note with the measured RPO/RTO), and `S15-51` landed the
upgrade order (CRD/operator → Kafka version → node pools/brokers, no unsupported downgrade)
as `docs/runbooks/kafka-upgrade.md` + `scripts/k8s/kafka-upgrade-drill.sh`.

---

## 10. Limits and honest non-claims

- The `local` profile is **not HA** and gives no survivability guarantee: a pod loss takes the
  broker — and with quorum 1, the whole cluster — down until the pod is replaced; the PVC
  itself survives pod loss and re-attaches to the replacement (verified in `S15-39`), but no
  second voter keeps serving. The app fails closed (the outbox retains events, the recovery
  scheduler re-publishes), never a silent fallback.
- The `ha-test` quorum on a single-node kind cluster is a **pod-level demo**, not a
  production-HA claim; `prod-like` is documented but not deployed locally.
- kind local-path PVCs are an accounting envelope, not a quota; a node-level failure takes the
  whole local profile down.
- Broker data has **no backup** beyond PVCs/replicas — by design: Kafka is not the source of
  truth, and the replay contract is the outbox/inbox + retention window.
- No exactly-once promise anywhere: delivery is at-least-once with idempotency (invariant 3).
- The Compose profile stays PLAINTEXT single-node (unchanged, `S01-12`); the Kubernetes
  profiles use the TLS + SCRAM-SHA-512 + ACL path from day one, so the security contract is
  exercised in `local`/`ha-test` — not invented at prod-like time.
- The Strimzi broker image lineage differs from Compose's upstream `apache/kafka` image — the
  same Kafka version, a different build; a bump touches both pins in one PR.
- The scrape shape assumes no Prometheus Operator CRDs; if ServiceMonitors ever appear, that is
  a documented change, not an assumption.
- The K8s Kafka Exporter binary (danielqsj `kafka_exporter` **v1.11.0** — measured via
  `--version`) ships inside the Strimzi kafka image (`/opt/kafka-exporter`) and the CR
  pins the exporter image to the digest-pinned cluster image — the operator's own
  default is a floating tag, deliberately not used (ADR-030 §2). v1.11.0 is one minor
  behind the Compose store's v1.12.0 — the drill verified the bounded signals' series
  names/labels are identical (lag/offsets/members); a version bump is a coordinated PR
  (the pin table + the Compose pin).
- The in-cluster scraper is a **kind/CI-shaped** component: it exists because the Compose
  Prometheus stack is unreachable from kind and CI cannot port-forward into it; the scrape
  ConfigMap itself is host-agnostic (any Prometheus that loads it can use the same bounded
  jobs). See ADR-030 §11's implementation note.
- The broker NetworkPolicy contract is **not enforceable on kind** (kindnet does not enforce
  NetworkPolicy): the deny is proven at the manifest + gate level and the topology at the
  Strimzi level, not by packet-level observation on kind; enforcement needs a policy-enforcing
  CNI (Cilium/Calico) (`S15-45`, `infra/kafka/security/README.md`).

---

## 11. Clean deployment — from an empty kind cluster to a verified stack (S15-53)

The reproducible local deployment path: what an operator runs to bring the whole Kafka surface up
on a disposable kind cluster, in the GitOps order (§4). This section is a **consolidation, never a
second source** — every command below is the committed one from the cited stage contracts
(`infra/kafka/operator/README.md` install/verify, `infra/argocd/README.md` "The cluster stage
without Argo CD", `scripts/k8s/kafka-smoke.sh`), verified live on a clean-room rebuild (the
devlog, S15-53). The everyday operations surface (diagnostics, lag, rotation) is
[`kafka-operations.md`](../runbooks/kafka-operations.md).

**Prerequisites:** Docker running, `kind` + `kubectl` + `helm` on PATH, cgroup v2 (the
`kind-cluster.sh` contract — a cgroup v1 Docker Desktop host cannot start a k8s ≥ 1.35 kubelet),
the repo checked out at the commit being deployed.

### Step 0 — the cluster (disposable by design)

```bash
bash scripts/kind-cluster.sh up       # idempotent: creates agentflow-local (single control-plane,
                                      # digest-pinned node image) or reuses an existing cluster
bash scripts/kind-cluster.sh status
```

Teardown is `bash scripts/kind-cluster.sh down` (also idempotent) — the cluster carries no data
platform and no unique state: Kafka is the transport, PostgreSQL is the source of truth (§9).

### Step 1 — the step-0 namespace (before the operator)

```bash
kubectl apply -f infra/kafka/cluster/namespace.yaml
```

`agentflow-kafka` must exist **before** the operator install: the chart renders the watch-scope
RBAC (`RoleBinding`s) into it. A total namespace loss destroys those bindings with it — the
operator then answers 403 on watch and no CR reconciles until this step re-renders them (the
S15-50 finding; the operator-first order is real, not decorative).

### Step 2 — the Strimzi operator (stage 1)

```bash
helm repo add strimzi https://strimzi.io/charts/
helm repo update strimzi

helm upgrade --install strimzi \
  --version 1.3.1 \
  --namespace strimzi-system \
  --create-namespace \
  -f infra/kafka/operator/values.yaml \
  strimzi/strimzi-kafka-operator
```

The `--version` pin and `-f .../values.yaml` are both mandatory; re-applying the exact same
command is a no-op (idempotent upgrade). Verify before any Kafka CR:

```bash
kubectl -n strimzi-system wait --for=condition=Available --timeout=180s \
  deployment/strimzi-cluster-operator
kubectl api-resources --api-group=kafka.strimzi.io    # the 9 kafka.strimzi.io CRDs (+ core.strimzi.io)
kubectl get ingress --all-namespaces                  # expect: no resources found
```

**CRD-first contract:** the chart installs the CRDs on install only (never upgrades them on
`helm upgrade`, never deletes them on uninstall); do not apply a `KafkaNodePool`/`Kafka` manifest
while the operator is not Ready (`infra/kafka/operator/README.md`).

### Step 3 — the whole stack from the composition root (stages 2–4)

```bash
kubectl kustomize infra/kafka | kubectl apply -f -
```

The composition root (`infra/kafka/kustomization.yaml`) selects exactly the local-profile resource
set (17 files — the mutually exclusive HA profiles and the Compose twin are excluded) and stamps
the sync waves: **10** prerequisites (JMX ConfigMap + NetworkPolicies) → **20** node pool +
`Kafka` CR → **30** topics (17 CRs) → **40** users (5 CRs) → **50** monitoring. Strimzi
reconciles the CRs with retries until Ready — convergence is the documented behavior, not a race.

### Step 4 — convergence + idempotency

```bash
kubectl -n agentflow-kafka wait --for=condition=Ready kafka/agentflow-kafka --timeout=10m
kubectl kustomize infra/kafka | kubectl diff -f -    # expect empty — a re-apply reports no change
```

Strimzi 1.3.1 reports **no** `Ready` condition on a `KafkaNodePool` — gate on the `Kafka` CR +
the StrimziPodSet pods instead (the `infra/argocd/README.md` note).

### Step 5 — the surface

```bash
kubectl -n agentflow-kafka get kafka,kafkanodepools,pods,pvc     # CR Ready, pool pods, PVCs Bound
kubectl -n agentflow-kafka get kafkatopic,kafkauser              # 17 topic CRs + 5 user CRs, all Ready
```

### Step 6 — the smoke gate (the promotion contract)

```bash
bash scripts/k8s/kafka-smoke.sh
```

Gate A (readiness: CRDs, operator, Kafka CR, pool pods, bootstrap Service, the TLS+SCRAM pins,
topics, users, PVCs) + Gate B (the correlation round-trip over TLS+SASL on the smoke topic under
the restricted `agentflow-smoke` identity). Exit 0 = the Kafka transport the release depends on is
proven on the live cluster (`scripts/k8s/kafka-smoke.sh` header — the honest scope).

### Step 7 — monitoring (wave 50 deployed it; verify the surfaces)

```bash
kubectl -n monitoring get pods,svc          # the in-cluster metrics scraper (Prometheus-shaped)
kubectl -n agentflow-kafka get pods         # the Kafka Exporter pod
```

Querying lag/health through the scraper and the tool-level diagnostics are the operations
runbook's job: [`kafka-operations.md`](../runbooks/kafka-operations.md) ("Kubernetes profile").

### Step 8 — wiring the application (opt-in)

The demo render keeps the app-side publisher off (`values-local.yaml`). A profile that wires the
app to the broker follows the S15-44 contract — the full values surface is
`docs/deployment/configuration.md` ("Kafka client wiring — the chart → app connection"):

```bash
# 1. the credential/trust mirrors into the release namespace (names/keys only, idempotent,
#    follows the source on rotation drift):
bash scripts/kafka-provision-k8s.sh --namespace <release-ns>
```

2. The wiring is a **values overlay** (Git-first — `values.schema.json` requires
   `configMap.data` values to be strings, so `--set ...=true` is refused and the quoted
   form embeds literal quote characters; both verified):

   ```yaml
   # the profile's values overlay, merged over values-local.yaml:
   kafka:
     enabled: true   # the mirrors must exist (step 1) — REQUIRED refs, fail-loud
     bootstrapServers: "agentflow-kafka-kafka-bootstrap.agentflow-kafka.svc:9093"
     # the internal Service DNS — never a hardcoded broker address, never a Pod IP
   configMap:
     data:
       AGENTFLOW_KAFKA_PRODUCER_ENABLED: "true"
   ```

   ```bash
   helm upgrade agentflow infra/helm/agentflow -n <release-ns> \
     -f infra/helm/agentflow/values-local.yaml \
     -f <the-profile-overlay>.yaml
   ```

`enabled: true` means the mirrors exist — the refs are REQUIRED, so a missing mirror leaves the
pod in `CreateContainerConfigError` (fail-loud, never a silent fallback). Run the provision
script **before** the release deploy. Under the S16-27 single-publisher wiring,
`AGENTFLOW_KAFKA_PRODUCER_ENABLED` governs the api role's publisher only: the worker roles
render the publisher-off Spring arg (the chart's `roles.<role>.args`, which outranks this key),
so the outbound path is the api role's publisher regardless of the overlay posture.

### Never (the clean-deployment surface)

- Never apply the HA profiles (`ha-test.yaml`, `prod-like.yaml`) together with the local profile
  — one explicit environment choice per composition (`node-pools/README.md`: "never apply both").
- Never hand-create/edit topics or users at the broker (`kafka-topics --create`,
  `kafka-configs --alter`) — GitOps is the only write path (§6); a hand edit is silently reverted
  by the operators and ships no evidence.
- Never delete a broker PVC to "fix" a broker — volume-loss scenarios are owned by
  [`kafka-recovery.md`](../runbooks/kafka-recovery.md).
- Never skip the operator-Ready gate (step 2) — CRs applied before the CRDs/operator exist fail
  to reconcile.

---

## 12. Trace to plan and follow-ups

- **Decision anchor:** this document and [`ADR-030`](../adr/ADR-030-kafka-kubernetes.md) close
  the Sprint 2 gate's open Kafka lifecycle decision (`S02-23`); the topic semantics stay in
  [`kafka-topics.md`](./kafka-topics.md) (link, do not restate).
- **Landing map (Sprint 15):** `S15-36` operator install · `S15-37` node pools + the three
  profiles · `S15-38` Cluster CR + internal listeners · `S15-39` persistent storage ·
  `S15-40` durability/replication/resources · `S15-41` `KafkaTopic` CRs · `S15-42`
  `KafkaUser` identities + ACL — **landed: the access matrix is §5 of this document** ·
  `S15-43` TLS/SASL + rotation · `S15-44` Spring Kafka client wiring — **landed: the chart
  `kafka` block, the mirror provisioning script and the `helm-kafka-gate`** · `S15-45` NetworkPolicy —
  **landed: the broker ingress contract (`infra/kafka/security/`), operator generation OFF and
  the `kafka-network-policy-gate`** ·
  `S15-46` broker/consumer-lag metrics — **landed: the broker javaagent + the built-in Kafka
  Exporter + the in-cluster scraper (`infra/kafka/monitoring/`) and the `kafka-monitoring-gate`** ·
  `S15-47` dashboards + alerts as code — **landed: the `agentflow-kafka-cluster` dashboard + the
  six rules in `kafka-alerts.yaml` + the `kafka-operations` runbook** · `S15-48`
  provisioning + end-to-end smoke — **landed: the smoke topic CR, the correlation smoke Job
  (`infra/kafka/smoke/job.yaml`) + `scripts/k8s/kafka-smoke.sh` and the `kafka-smoke-gate`** · `S15-49` broker restart / node loss / KRaft failover tests — **landed:
  `scripts/k8s/kafka-failure-drill.sh` + `docs/testing/kafka-kubernetes-failure-tests.md`** · `S15-50` DR/replay policy +
  `docs/runbooks/kafka-recovery.md` · `S15-51` upgrade documentation and checks — **landed:
  `docs/runbooks/kafka-upgrade.md` + `scripts/k8s/kafka-upgrade-drill.sh`** · `S15-52`
  Argo CD GitOps lifecycle — **landed: the cluster Application/project
  (`infra/argocd/kafka-cluster-app.yaml` + `kafka-cluster-project.yaml`), the GitOps
  composition root (`infra/kafka/kustomization.yaml` — 17-file local-profile set, sync waves
  10/20/30/40/50, `SkipHealthCheck` on CR waves), the operator manifests moved to
  `infra/argocd/` and the `kafka-gitops-gate`** · `S15-53` the operations guide +
  clean-deployment runbook — **landed: §11 (the clean-deployment procedure) + the
  Kubernetes operations surface and the rotation runbook in
  [`kafka-operations.md`](../runbooks/kafka-operations.md)**.
- **Version bumps** (Strimzi, Kafka, Kubernetes) are coordinated PRs updating §3's pin table,
  the Compose pin and the compatibility re-check together.

## Related

- [`ADR-030`](../adr/ADR-030-kafka-kubernetes.md) — the decision this document anchors.
- [`kafka-topics.md`](./kafka-topics.md) — the topic catalogue (names, keys, owners, retention).
- [`ADR-002`](../adr/ADR-002-postgresql-source-of-truth.md),
  [`ADR-003`](../adr/ADR-003-at-least-once-idempotency.md),
  [`ADR-004`](../adr/ADR-004-transactional-outbox.md) — why Kafka is the transport and
  PostgreSQL is the source of truth.
- [`postgresql-kubernetes.md`](./postgresql-kubernetes.md) — the sibling infrastructure
  reference (the same namespace/pinning/GitOps posture for the database).
- [`docs/deployment/configuration.md`](../deployment/configuration.md) — the app-side Kafka
  configuration surface (`AGENTFLOW_KAFKA_BOOTSTRAP`, the producer toggle).