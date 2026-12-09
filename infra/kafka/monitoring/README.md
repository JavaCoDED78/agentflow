# `infra/kafka/monitoring/` — Kafka broker/cluster monitoring (S13-24, S15-46, S15-55)

Configuration as code for the local KRaft broker's monitoring pair — in BOTH
stores: the Compose profile (`messaging`/`full`) and the Kubernetes/Strimzi
path (S15-46). The Compose services themselves live in
`infra/compose/docker-compose.yml` (the profiles where the broker lives);
everything they consume lives in this directory, alongside the Kubernetes
manifests (JMX ConfigMap, scrape config, in-cluster scraper, node-exporter,
alert rules, namespace).

## The two surfaces

| Surface | Compose service | Image (pinned by digest) | What it answers |
|---|---|---|---|
| Client-side view | `kafka-exporter` (`:9308`) | `danielqsj/kafka-exporter` v1.12.0 | Consumer-group **lag** (the task's deliverable signal), topic/partition offsets and replication shape, broker count. |
| Broker-side view | `kafka-jmx-exporter` (`:5556`) | `bitnami/jmx-exporter` 1.7.0 (standalone jar) | The broker's own JMX surface: controller/quorum health, KRaft (Raft) quorum state, replication health, produce/fetch latency, byte/message throughput, request-queue depth, network idle. |

Why two tools instead of one: `kafka-exporter` speaks the Kafka protocol like a
client and is the only practical source for **consumer-group lag** (it lists
groups, fetches committed offsets and log-end offsets); the broker's JMX surface
carries no lag data at all. Conversely, lag says nothing about **broker/KRaft
health** — that lives in the broker's MBeans (controller role, Raft quorum,
ISR, latencies), which only a JMX scrape can reach. The split keeps each
signal at its source instead of forcing one tool to fake the other's.

## Bounded namespace (label discipline)

`kafka-exporter` runs with `--topic.filter=^agentflow\.` and
`--group.filter=^agentflow\.` — only the `agentflow.*` topic/group namespace
from `docs/architecture/kafka-topics.md` is collected, so the
`topic`/`partition`/`consumergroup` label space stays enumerable from Git
(invariant 9; a topic or group outside the namespace is invisible to the
exporter by design, not by filtering-after-the-fact).

The JMX sidecar's rule set (`jmx-exporter-kafka.yaml`) is a closed enumeration:
every rule maps one bounded MBean attribute to one series. Its only labels are
`request` (the closed Produce/Fetch pair) and `quantile` (the closed percentile
set). Deliberate exclusions — `RequestsPerSec` (unbounded `version` property),
`KafkaRequestHandlerPool`/`Acceptor` idle ratios (4.x exposes only ambiguous
Meter-style attributes, no plain Value gauge), per-topic aggregate MBeans (the
`topic` label is out of the bounded set) — are documented in that file's header
with the verification evidence.

## How the broker exposes JMX

The `kafka` service sets `KAFKA_JMX_PORT=9997` and `KAFKA_JMX_HOSTNAME=kafka`
(the `apache/kafka` launch script turns those into `jmxremote` flags: plaintext,
no auth). Port 9997 is **container-network-only** — never host-published — and
the advertised hostname is the stable compose DNS name, so the sidecar resolves
the RMI stubs after any broker restart. Plaintext JMX is the local-dev posture
for an internal-only port; the Kubernetes/Strimzi path configures its own JMX
surface — the in-process javaagent on the broker pod's 9404 (S15-46, see below).

## Network topology

Both exporters sit on the internal `agentflow` network (to reach the broker)
and the `observability` network (to be scraped by the dedicated Prometheus,
jobs `kafka-exporter` / `kafka-jmx-exporter` in
`infra/observability/prometheus/prometheus.yml`). Neither publishes a host
port: metrics never require external access. They gate on
`depends_on: kafka: condition: service_healthy` — `kafka-exporter` fatals at
startup when the broker is unreachable, and the `observability` profile must
stay self-contained (the clean-start script's invocation), so the exporters
live in the broker's profiles instead. With the `observability` profile alone,
the two Prometheus targets are simply unreachable — the honest DOWN posture,
the same as `agentflow-api` while the app is not running.

## Kubernetes path (S15-46)

The same two signals, shipped for the kind/GitOps store — plus the node-filesystem
disk surface and its alert rule (S15-55). The manifests live in this
directory next to the Compose assets:

| File | What it is |
|---|---|
| `namespace.yaml` | Namespace `monitoring` — the scraper's home (the SD identity's namespace) |
| `jmx-exporter-configmap.yaml` | ConfigMap `agentflow-kafka-jmx-exporter` (ns `agentflow-kafka`) — the JMX rule set as the Kubernetes twin of `jmx-exporter-kafka.yaml` above: identical rules + `lowercaseOutputName`, NO `hostPort` (the javaagent runs inside the broker JVM — local MBeanServer) |
| `scrape-config.yaml` | ConfigMap `agentflow-kafka-prometheus-config` (ns `monitoring`) — the three scrape jobs (`kafka-jmx-exporter`, `kafka-exporter`, `node-exporter` since S15-55), 15s, pod SD bounded to `agentflow-kafka` + the Strimzi labels, bounded `cluster`/`broker` identity labels, no `metric_relabel_configs` (series bounded at the source); `rule_files` points at the Git rule file (S15-55) |
| `metrics-scraper.yaml` | The in-cluster Prometheus scraper: ServiceAccount + namespaced Role (`pods` get/list/watch in the target namespace) + cross-namespace RoleBinding + ClusterIP Service + Deployment (`prom/prometheus@sha256:...` — the SAME digest pin as the Compose Prometheus, cross-checked by the gate); mounts the rule file from `alert-rules.yaml` (S15-55) |
| `node-exporter.yaml` | DaemonSet `agentflow-kafka-node-exporter` (S15-55) — the node-filesystem disk source: digest-pinned `prom/node-exporter` v1.10.0, hostPath `/` + `/proc` mounts, collector exclusions for the containerd/kubelet trees (invariant 9), no RBAC beyond the dns_sd headless Service |
| `alert-rules.yaml` | The in-cluster Prometheus rule file (S15-55): `AgentFlowKafkaNodeDiskPressure` — >80% node-filesystem usage sustained for 5m, severity warning, bounded labels, runbook link |

Topology (drill-verified 2026-12-08, kind + Strimzi 1.3.1, Kafka 4.3.1 — the cluster pin
per ADR-030 §2; the operator's default exporter image line is 4.3.2, deliberately not used):

- **Broker-side:** `spec.kafka.metricsConfig` attaches the Prometheus JMX Exporter
  **javaagent in-process**, serving the ConfigMap's rule set on the broker pod's
  `9404/tcp-prometheus`. No sidecar; the operator's own `8443` metrics agent stays
  operator-only.
- **Client-side:** `spec.kafkaExporter` (SPEC level — the 1.3.1 CRD strict-decodes it
  there, NOT under `spec.kafka`; observed live as a hard API-server rejection) lands the
  built-in Strimzi Kafka Exporter pod: digest-pinned image, `^agentflow\.` topic/group
  filters, dialing `<bootstrap>:9091` with an operator-generated mTLS client certificate
  (`CN=agentflow-kafka-kafka-exporter`), serving `kafka_exporter` on its pod's `9404`.
- **Scrape:** the scraper Deployment discovers the two pods via SD (role: pod, namespace
  `agentflow-kafka`, keep on `strimzi.io/cluster=agentflow-kafka` + component-type + the
  `tcp-prometheus` port name) and scrapes at `15s`.
- **Node disk (S15-55):** the node-exporter DaemonSet serves `:9100` on the kind
  node; the scraper discovers it via `dns_sd` over the headless
  `agentflow-kafka-node-exporter` Service (DNS resolution only — no RBAC) and the
  Prometheus evaluates `alert-rules.yaml` from its mounted Git file.

Measured on the drill: both Prometheus jobs `up` (the broker pod's 9404 via
`kafka-jmx-exporter`, the exporter pod's 9404 via `kafka-exporter`);
`kafka_consumergroup_lag = 7` on partition 1 of the REAL `agentflow.workflow-worker`
group (topic `agentflow.workflow.run-requested.v1`) — a real committed-offset group
measured through the scrape pipeline, no synthetic resource;
`kafka_controller_activecontrollercount = 1`; JMX rule-mapped series flowing from the
broker's 9404.

Measured on S15-55 (2026-12-09, same live cluster): all three scrape jobs `up`
(node-exporter resolved via dns_sd — re-resolution verified across a DaemonSet
pod restart: the old pod IP dropped, the new IP `up` within one scrape cycle);
`node_filesystem_size_bytes{fstype="ext4",mountpoint="/var"}` ≈ 1007G with a
~9.9% rule-expr baseline; zero `device_error`/sandbox-UUID series after the
collector exclusions; the disk-pressure drill (disposable loopback ext4 volume
filled to 90%) drove `AgentFlowKafkaNodeDiskPressure` pending → firing →
resolved with rendered annotations. Full record: devlog S15-55.

Version note: the K8s exporter binary (danielqsj `kafka_exporter` **v1.11.0** — measured
via `--version` inside the pod) ships inside the Strimzi kafka image
(`/opt/kafka-exporter`); the CR pins the exporter image to the digest-pinned cluster
image — the operator's own default is a floating tag, deliberately not used (ADR-030
§2 posture; one audited image on the node). v1.11.0 is one minor behind the Compose
v1.12.0 — the bounded signals' series names/labels verified identical; a bump is a
coordinated PR.

Network + gate: the scraper reaches the two `9404` surfaces only (NetworkPolicy —
`infra/kafka/security/`; kindnet does not enforce policies, so on kind the path works
regardless — the policy is the contract for a policy-enforcing CNI). The node-exporter
needs no NetworkPolicy admission at all: it reads the node's own filesystem and is
scraped from inside `monitoring` — the broker policy is untouched. Gate:
`scripts/check-kafka-monitoring.sh` (CI `kafka-monitoring-gate`) — surface shape, twin
consistency, SD scope, RBAC least privilege, the Compose pin cross-check, the
node-exporter and rule-file contracts (S15-55), no credentials, no exposure,
self-tests against planted tampering.

Apply order: `namespace.yaml` → `jmx-exporter-configmap.yaml` (before the broker
rollout that mounts it) → `node-exporter.yaml` → `alert-rules.yaml` →
`scrape-config.yaml` → `metrics-scraper.yaml` (the scraper mounts both the scrape
config and the rule file); the NetworkPolicies from `infra/kafka/security/`
independently.

## Verifying (measured on 2026-12-06)

All claims below were exercised against the live stack
(`apache/kafka:4.3.1`, KRaft single combined node, Docker Engine 29.10.1):

1. **Startup and health.** `bash scripts/smoke-local.sh --profile messaging`
   brings up `kafka` + both exporters; all three reach `healthy`
   (exporter healthchecks: `kafka-exporter` probes its own `/metrics` over
   `wget`; the JMX sidecar probes `:5556` over `/dev/tcp` — the image ships
   bash but no wget/curl). Result: **PASS**.
2. **Consumer lag end-to-end.** With a throwaway `agentflow.s1324-lagverify`
   topic/group (produced 5, consumed 5, produced 7 more):
   `kafka_consumergroup_lag{consumergroup="agentflow.s1324-lagverify-group",
   partition="0",topic="agentflow.s1324-lagverify"} = 7` — matching
   `kafka-consumer-groups.sh --describe` (CURRENT-OFFSET 5, LOG-END-OFFSET 12,
   LAG 7) — and the same value came back from the Prometheus query API.
   A hyphen-named topic (`agentflow-s1324-...`, outside the namespace) was
   correctly invisible to the filtered exporter. Test topic/group deleted
   afterwards; the series disappeared on the next scrape.
3. **JMX rule set.** Every pattern in `jmx-exporter-kafka.yaml` was matched
   against the broker's real MBean surface via a throwaway standalone probe
   (`pattern: ".*"` plus object-name capture) — 44 bounded series exported:
   4 controller/quorum, 17 Raft, 12 latency percentiles, 3 throughput,
   4 replication, 3 request-queue, 1 network-idle. Prometheus reports both
   jobs `up`.
4. **Teardown.** `docker compose down` removes the exporters cleanly; the
   Prometheus jobs go unreachable (DOWN), not error-spamming.

## Disk pressure source and rule (S15-55)

The broker PVCs are local-path volumes = directories on the kind node's
filesystem, so the node filesystem IS the disk holding the broker data. S15-55
therefore wired the node-filesystem layer for the Kubernetes path: the
node-exporter DaemonSet (above) + the in-cluster rule
`AgentFlowKafkaNodeDiskPressure` (>80% used sustained for 5m, severity
warning, labels `device`/`instance`/`severity` only, `runbook_url` into
`docs/runbooks/kafka-operations.md`).

Measured design facts (live kind cluster, 2026-12-09):

- No RBAC, no privilege expansion: `dns_sd` over the headless
  `agentflow-kafka-node-exporter` Service resolves the pod IPs (re-resolution
  verified across a pod restart), and the broker NetworkPolicy is untouched
  (the exporter reads the node, not the brokers). The rejected alternative —
  kubelet/cAdvisor from the scraper — would need node-proxy RBAC (an ADR per
  the task); it stays registered as a follow-up for a true per-PVC signal.
- Label discipline (invariant 9): the node's mount table is
  containerd/kubelet-heavy; `--path.rootfs=/host/root` + the collector
  exclusions keep the sandbox/pod UUID trees out — measured zero
  `device_error`/UUID series after the exclusions.
- Threshold derivation: ~1007G node disk, ~9.9% baseline under the rule expr
  (`1 - avail/size` counts the ext4 root reservation as used — a few points
  above `df`'s Use%, conservative by design); at 80% a 1TB disk still has
  ~200G free = 20x the 10Gi broker envelope. The local-path provisioner does
  not enforce the PVC envelope, so the rule is the backstop that catches
  envelope-exceeding writes.
- Drill verified (2026-12-09): a disposable 200M loopback ext4 volume on the
  node, filled to 90% → pending → firing within the 5m `for` window with
  rendered annotations (`summary`, `description`, `runbook_url`) → cleanup →
  resolved within one evaluation window; the loop series disappeared with the
  mount. Full record: devlog S15-55.

Scope notes: the six broker-surface rules (`kafka-alerts.yaml`) stay in the
Compose provisioning store — in-cluster parity for them is a registered gap,
not an S15-55 deliverable (ADR-030 §11 recorded "no alerts" for the
in-cluster scraper until this task added the disk rule). Certificate expiry
on the K8s path was measured in the same task (1-year Strimzi certs generated
at cluster creation, internal-only 9093 TLS endpoint, renewal-on-rollout)
and closed as N/A for this stack with a registered production follow-up —
details in `docs/runbooks/kafka-operations.md`.

## Known gaps (deliberate, not omissions)

- **Per-PVC disk utilization** is not a broker JMX metric — it stays a
  host/node-level concern (S15-47). S15-54 closed the local Compose profile as
  an explicit N/A (node-exporter reads no filesystem on the Docker Desktop /
  WSL2 dev host). **S15-55 wired the Kubernetes node-filesystem layer**
  (`node-exporter.yaml` + `AgentFlowKafkaNodeDiskPressure`, drill-verified —
  see above): it catches envelope-exceeding writes on the node disk, the
  surface the local-path PVCs actually live on. A true per-PVC signal still
  has no source on this stack (`kubelet_volume_stats_*` absent, no CSI
  sidecar; kube-state-metrics carries no capacity; the kubelet/cAdvisor
  endpoint exists but wiring it expands the scraper's privilege surface —
  ADR required first). The retention-headroom rule remains the enforced
  pressure signal; the manual per-PVC diagnostics stay in the runbook.
- **`election-latency-avg/max` are NaN** until the first leader election
  (a fresh single-node cluster never elects); comparison-based alerts simply
  never fire on NaN — the safe direction.
- **Kubernetes dashboards and alert rules as code** landed with **S15-47**: the
  `agentflow-kafka-cluster` dashboard + the six rules in
  `infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml`
  (thresholds follow the measured baseline, never copied universal numbers);
  runbook `docs/runbooks/kafka-operations.md`. The K8s
  instrumentation/scrape path itself landed with S15-46 (below).