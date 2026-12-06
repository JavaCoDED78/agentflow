# `infra/kafka/monitoring/` — Kafka broker/cluster monitoring (S13-24)

Configuration as code for the local KRaft broker's monitoring pair. The two
services themselves live in `infra/compose/docker-compose.yml`
(`messaging`/`full` profiles — the profiles where the broker lives); everything
they consume lives in this directory.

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
surface (S15-46).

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

## Known gaps (deliberate, not omissions)

- **Disk/PVC utilization** is not a broker JMX metric — it stays a host/node-
  level concern (S15-46/S15-47).
- **`election-latency-avg/max` are NaN** until the first leader election
  (a fresh single-node cluster never elects); comparison-based alerts simply
  never fire on NaN — the safe direction.
- **Kubernetes side**: Helm/Strimzi instrumentation, scrape intervals and
  metric relabeling for the K8s path are S15-46; Kafka dashboards and alert
  rules as code are S15-47 (thresholds follow the measured baseline, never
  copied universal numbers).