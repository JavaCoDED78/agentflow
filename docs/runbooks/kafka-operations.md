# Runbook — AgentFlow Kafka cluster operations

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Alerts:** the six Kafka cluster rules in [`infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml) (S15-47): `agentflow-kafka-brokers-down` (critical), `agentflow-kafka-exporter-down` (warning), `agentflow-kafka-offline-partitions` (critical), `agentflow-kafka-under-replicated` (warning), `agentflow-kafka-consumer-lag` (warning), `agentflow-kafka-unclean-elections` (critical)
> **Task:** `S15-47`
> **Upstream reference:** the Kafka cluster dashboard (`agentflow-kafka-cluster`, [`infra/observability/grafana/dashboards/agentflow-kafka-cluster.json`](../../infra/observability/grafana/dashboards/agentflow-kafka-cluster.json)), the exporter rule sets ([`infra/kafka/monitoring/jmx-exporter-kafka.yaml`](../../infra/kafka/monitoring/jmx-exporter-kafka.yaml) and the kafka-exporter sidecar in [`infra/compose/docker-compose.yml`](../../infra/compose/docker-compose.yml)), the app-side lag runbook ([`kafka-lag.md`](kafka-lag.md)), the disaster-recovery runbook ([`kafka-recovery.md`](kafka-recovery.md), landed with S15-50) and the upgrade runbook (planned: `kafka-upgrade.md` with S15-51), the storage contract ([`infra/kafka/cluster/storage/`](../../infra/kafka/cluster/storage/)) and the architecture docs ([`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md), [`../architecture/kafka-topics.md`](../architecture/kafka-topics.md)).

This runbook is for the operator who receives a Kafka cluster page. It says what
each signal means, what is affected, how to confirm it, what is safe to do, and
when the incident is over. It never suggests a manual database edit, a raw
replay, or a volume deletion — the recovery runbooks own the data-loss scenarios.

## What this runbook covers

The **broker side** of the messaging stack: the broker itself, its KRaft quorum,
replication health, request latency/queues, throughput/headroom and the
broker-side consumer lag. It is the counterpart of the app-side rules
(`agentflow-kafka-lag`, outbox age, processing failures — they stay in
`agentflow-alerts.yaml` and their runbooks: `kafka-lag.md`, `outbox-age.md`,
`ingestion-failures.md`).

**The three surfaces — never conflate them (S13-24):**

| Surface | Signal | Meaning when high |
|---|---|---|
| Pre-Kafka | `agentflow_messaging_outbox_pending_events` / `_oldest_age_seconds` | the **publisher** is behind (outbox not drained) |
| Broker-side | `kafka_consumergroup_lag` (this runbook) | the **consumers** are behind the broker |
| Consumer-side | `agentflow_messaging_consumer_processing_failures_total` | **processing errors** drive the backlog, not a broker shortfall |

Localize the backlog before acting: outbox age high + lag low = publisher
problem; outbox age low + lag high = consumer problem; `dead_letter`
dominating = processing errors (see `ingestion-failures.md`).

## The dashboard

Open the **AgentFlow / Kafka Cluster** dashboard (uid `agentflow-kafka-cluster`,
Grafana → Dashboards, or `http://localhost:3000/d/agentflow-kafka-cluster`).
Every panel answers against the two local exporters over the dedicated
Prometheus (`agentflow-prometheus`); labels are bounded (`request`, `quantile`,
`consumergroup`, `topic`, `partition`) — no identifiers, ever.

Sections, in order: broker availability & KRaft quorum · replication health ·
request latency & saturation (Produce/Fetch) · throughput & headroom ·
consumer lag (broker-side) · disk/PVC utilization (honest gap) · app-side
backlog (pre-Kafka, mirrored so the backlog can be localized without switching
dashboards).

**Expected local-dev state (single-node KRaft profile):** broker + controller
are one combined node — `kafka_brokers = 1` is the **healthy** value; RF=1 /
min-ISR=1 (S15-40), so the replication panels read 0; `election-latency-*` is
NaN until the first leader election (a fresh single-node cluster never elects —
documented gap, not a defect). The app-side panels are honestly empty without a
running app/ingester.

## Per-rule diagnostics

All commands run from the repo root against the local stack (default ports).
The broker is `agentflow-kafka`, the exporters are `agentflow-kafka-exporter`
(:9308, client side) and `agentflow-kafka-jmx-exporter` (:5556, broker JMX).

### `agentflow-kafka-brokers-down` — critical, `max_over_time(kafka_brokers[1m]) < 1` for 1m

1. Is the broker container up? `docker ps --filter name=agentflow-kafka`.
2. Broker logs: `docker logs --tail 100 agentflow-kafka`.
3. Confirm the signal: `curl -s 'http://localhost:9090/api/v1/query?query=kafka_brokers'`
   (flips to 0 when the broker stops — measured S13-24; the rule keys on this,
   never on the exporters' `up`, because the exporters are not on the broker
   lifecycle). Expect ~2m from broker stop to firing: the 1m max window must
   slide past the last healthy sample, then the `for: 1m` guard completes.
   While the broker is down the exporter intermittently drops the
   `kafka_brokers` series for a scrape cycle ("no valid broker" path) — the
   max window tolerates those gaps by design (S15-47 drill: a bare
   `kafka_brokers < 1` reset its pending state twice inside one broker-down
   window and never fired; the max window fired on schedule).
4. Restart: `docker compose --file infra/compose/docker-compose.yml --profile
   messaging restart agentflow-kafka` (or the `full` profile, whichever is in
   use). Outbox publishing and consumer consumption are stopped while the
   broker is down — the outbox is durable and idempotent, so nothing is lost;
   the backlog drains after recovery. The alert resolves at the next evaluation
   after the exporter sees the broker again (≤30s group interval; observed 8s
   in the 2026-12-08 drill).

### `agentflow-kafka-exporter-down` — warning, `up < 1` for 5m

The monitoring exporters themselves (`kafka-exporter` :9308, `kafka-jmx-exporter`
:5556). While an exporter is dead, every `kafka_*` series goes stale and the
cluster rules silently stop seeing anything — this rule covers that blind spot.
The exporter's own health is NOT a broker-down signal (S13-24 measured: broker
stopped leaves the exporter up — that is the brokers-down rule's job). Confirm:
`curl -s 'http://localhost:9090/api/v1/targets'` (the `kafka-exporter` /
`kafka-jmx-exporter` jobs) and `docker ps --filter name=agentflow-kafka-`.
The scrape targets are static (`prometheus.yml`): with the `messaging`/`full`
profile not running, the targets are unreachable (DNS failure → `up = 0`) and
this rule fires after its `for` guard — the same honest DOWN posture as
`agentflow-scrape-target-down` (S13-06), which fires for `agentflow-api` while
the app is not running. It is not a false alarm to silence: the monitoring
surface really is down. Restart the exporter containers; they re-attach to the
broker on their own.

### `agentflow-kafka-offline-partitions` — critical, `> 0` for 2m

Partitions without an online leader — producers/consumers of those partitions
are affected. Confirm:
`curl -s 'http://localhost:9090/api/v1/query?query=kafka_controller_offlinepartitionscount'`.
Single-node local: an offline partition means the broker itself is unhealthy —
follow the brokers-down steps above. HA profiles: check the broker holding the
leader for those partitions (the dashboard's replication section), then the
broker logs; escalate per `kafka-recovery.md` if the leader does not return.

### `agentflow-kafka-under-replicated` — warning, `> 0` for 5m (persistent)

ISR smaller than the replica count. The local profile runs RF=1 / min-ISR=1
(S15-40) and reads 0 — the rule arms with HA profiles. Confirm:
`curl -s 'http://localhost:9090/api/v1/query?query=kafka_server_replicamanager_underreplicatedpartitions'`.
Sustained under-replication on HA = a broker is down or slow; check broker
health first, then the ISR shrink/expand panel (a shrinking ISR predicts the
outage). Do not "fix" it by editing replication factors by hand.

### `agentflow-kafka-consumer-lag` — warning, summed lag `> 1000` for 5m

Committed-vs-log-end backlog over the `agentflow.*` consumer groups. The unit
is the S13-17 baseline carried deliberately: the S13-24 drill measured a
7-record transient backlog (never alerted); idle groups read 0. Confirm:
`curl -s 'http://localhost:9090/api/v1/query?query=sum(kafka_consumergroup_lag)'`
and the per-group shape on the dashboard's lag section. **Localize the surface
first** (table above): if outbox age is also high, the publisher is the
problem (`outbox-age.md`); if `dead_letter` dominates, processing errors are
(`ingestion-failures.md`); only lag high alone is a consumer/broker shortfall.
The app-side rule `agentflow-kafka-lag` (S13-17, `kafka-lag.md`) covers the
ingester's own lag gauge — both can fire for different causes.

### `agentflow-kafka-unclean-elections` — critical, counter increase in 5m

An unclean election promoted a replica that was **not** in the ISR — messages
may have been lost or rolled back. This is a data-safety event: check the
broker logs (`docker logs agentflow-kafka`), the topic configurations
(`unclean.leader.election.enable`), and whether `min.insync.replicas` was ever
lowered; escalate immediately — do not ack it by restarting the broker.

## Disk / PVC pressure — honest gap

There is **no broker-side disk metric** (documented gap, S13-24/S15-46): disk
and PVC utilization are not exposed by the broker JMX surface, so no
automated disk-pressure rule exists yet (follow-up task **S15-54** — an
automated alert needs a node/PVC metrics source that neither store ships). The
storage contract (S15-39) requires the pressure signal to fire before the
volume fills: the retention-headroom rule keeps the per-broker volume below
~70% at full retention.

Manual diagnostics until the follow-up lands:

- Local Compose: `docker system df` and
  `docker exec agentflow-kafka df -h /var/lib/kafka/data` (the broker log
  volume). Capacity envelope: local 10Gi, ha-test 10Gi/node, prod-like
  controller 10Gi / broker 50Gi (`infra/kafka/cluster/storage/`).
- Kubernetes: `kubectl describe pvc -n agentflow-kafka`.

If usage approaches the envelope: raise retention limits first
(`log.retention.*` on the broker), then grow the volume — never delete the
broker log volume by hand (that is a data-loss action owned by
`kafka-recovery.md`).

## Certificate expiry — honest gap

The task-listed certificate-expiry alert has **no metric source on the local
stack**: the local broker path is plaintext JMX / no SASL (the local-dev
posture documented in `infra/kafka/monitoring/`), so there are no
certificates to expire there. The Kubernetes Strimzi cert path (entity
operator, cert rotation) is S15-46+ territory; an expiry signal there needs a
cert-expiry metric source (e.g. an x509/blackbox exporter) that neither store
ships yet — follow-up task **S15-54**, same posture as the disk-pressure gap
above. Until such a source exists, certificate rotation health is checked via
the operator/Strimzi surfaces, not via a Grafana rule.

## Safe operations

- Restarting the broker container is safe: the outbox/inbox are durable and
  idempotent, and the backlog drains after recovery (S06-11/S12-10 contract).
- Never delete a broker volume, never replay records by hand, never edit
  retention/topic configs live without recording the change (the topics are
  declared in `infra/kafka/topics/`).
- Upgrades and recovery drills belong to `kafka-upgrade.md` /
  `kafka-recovery.md`.

## Recovery criterion

- Brokers: `kafka_brokers` back to 1 (local) / the expected count (HA), and
  the rule clears (`GET /api/prometheus/grafana/api/v1/rules` shows it gone).
- Replication: offline and under-replicated partitions back to 0; the ISR
  shrink/expand panel settles.
- Lag: the summed `kafka_consumergroup_lag` drains below the threshold for the
  `for: 5m` guard; the outbox age and the consumer failure rate stay normal.
- Unclean elections: no further increase; the data-safety review is complete.

## Escalation

Escalate to the platform/on-call owner when: the broker does not come back
after a restart; offline/under-replicated partitions persist on HA profiles;
the lag does not drain after the surface is localized and fixed; or an unclean
election happened (always — data-safety review, do not ack silently).
