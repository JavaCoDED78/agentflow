# Runbook — AgentFlow Kafka cluster operations

> **Status:** Accepted
> **Owner:** engineering (on-call)
> **Alerts:** the six Kafka cluster rules in [`infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml`](../../infra/observability/grafana/provisioning/alerting/kafka-alerts.yaml) (S15-47): `agentflow-kafka-brokers-down` (critical), `agentflow-kafka-exporter-down` (warning), `agentflow-kafka-offline-partitions` (critical), `agentflow-kafka-under-replicated` (warning), `agentflow-kafka-consumer-lag` (warning), `agentflow-kafka-unclean-elections` (critical)
> **Task:** `S15-47` — extended by `S15-53` (the Kubernetes-profile operations surface + the rotation runbook)
> **Upstream reference:** the Kafka cluster dashboard (`agentflow-kafka-cluster`, [`infra/observability/grafana/dashboards/agentflow-kafka-cluster.json`](../../infra/observability/grafana/dashboards/agentflow-kafka-cluster.json)), the exporter rule sets ([`infra/kafka/monitoring/jmx-exporter-kafka.yaml`](../../infra/kafka/monitoring/jmx-exporter-kafka.yaml) and the kafka-exporter sidecar in [`infra/compose/docker-compose.yml`](../../infra/compose/docker-compose.yml)), the app-side lag runbook ([`kafka-lag.md`](kafka-lag.md)), the disaster-recovery runbook ([`kafka-recovery.md`](kafka-recovery.md), landed with S15-50) and the upgrade runbook ([`kafka-upgrade.md`](kafka-upgrade.md), landed with S15-51), the storage contract ([`infra/kafka/cluster/storage/`](../../infra/kafka/cluster/storage/)), the clean-deployment runbook ([`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) §11, S15-53), the committed drill scripts ([`../../scripts/k8s/kafka-smoke.sh`](../../scripts/k8s/kafka-smoke.sh), [`../../scripts/k8s/kafka-failure-drill.sh`](../../scripts/k8s/kafka-failure-drill.sh)) and the architecture docs ([`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md), [`../architecture/kafka-topics.md`](../architecture/kafka-topics.md)).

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

On the **Kubernetes profile** the same six signals are read through `kubectl` +
the in-cluster metrics scraper, and the `kafka-*` tools run under the
operations identity — the "Kubernetes profile" section below carries that
command set; the clean deployment itself is
[`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) §11.

## The dashboard

Open the **AgentFlow / Kafka Cluster** dashboard (uid `agentflow-kafka-cluster`,
Grafana → Dashboards, or `http://localhost:3000/d/agentflow-kafka-cluster`).
Every panel answers against the two local exporters over the dedicated
Prometheus (`agentflow-prometheus`); labels are bounded (`request`, `quantile`,
`consumergroup`, `topic`, `partition`) — no identifiers, ever.

Sections, in order: broker availability & KRaft quorum · replication health ·
request latency & saturation (Produce/Fetch) · throughput & headroom ·
consumer lag (broker-side) · disk/PVC utilization (N/A for the local profile —
S15-54) · app-side backlog (pre-Kafka, mirrored so the backlog can be localized
without switching dashboards).

**Expected local-dev state (single-node KRaft profile):** broker + controller
are one combined node — `kafka_brokers = 1` is the **healthy** value; RF=1 /
min-ISR=1 (S15-40), so the replication panels read 0; `election-latency-*` is
NaN until the first leader election (a fresh single-node cluster never elects —
documented gap, not a defect). The app-side panels are honestly empty without a
running app/ingester.

## Per-rule diagnostics

All commands run from the repo root against the local stack (default ports) —
the Compose profile; the Kubernetes-profile surface is the section below.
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

## Disk / PVC pressure — N/A for the local profile (S15-54)

There is **no broker-side disk metric** (documented gap, S13-24/S15-46): disk
and PVC utilization are not exposed by the broker JMX surface. S15-54
investigated an automated source and closed the signal as an explicit N/A for
the local profile — the manual diagnostics below remain the fallback:

- **Local Compose — host-level disk, N/A.** The prescribed source
  (`prom/node-exporter` on the Compose stack) was tested on this Docker
  Desktop / WSL2 host and returns **zero** `node_filesystem_*` series: its
  filesystem collector cannot read the topology (`/parent-distro/...`, 9p
  Windows mounts, the Docker Desktop LinuxKit VM). The broker volume's disk is
  host-level and abstracted by the Docker runtime, so no per-volume or
  host-filesystem series is scrapeable here. node-exporter is the correct
  source on a real Linux host / Kubernetes node (follow-up **S15-55**).
- **Kubernetes path — no clean per-PVC source.** `kubelet_volume_stats_*` is
  absent on the kind cluster (the local-path provisioner ships no volume
  metrics; kind deploys no CSI sidecar), and kube-state-metrics carries PVC
  objects but no capacity. The kubelet/cAdvisor endpoint does expose node-root
  `container_fs_usage_bytes` / `container_fs_limit_bytes` (verified), but that
  is node-level, not per-PVC, and wiring it into the in-cluster scraper expands
  the scraper's privilege surface — registered as follow-up **S15-55**.

The storage contract (S15-39) requires the pressure signal to fire before the
volume fills: the retention-headroom rule keeps the per-broker volume below
~70% at full retention — that rule is the enforced pressure signal on both
profiles until a real source lands.

Manual diagnostics (fallback until S15-55):

- Local Compose: `docker system df` and
  `docker exec agentflow-kafka df -h /var/lib/kafka/data` (the broker log
  volume). Capacity envelope: local 10Gi, ha-test 10Gi/node, prod-like
  controller 10Gi / broker 50Gi (`infra/kafka/cluster/storage/`).
- Kubernetes: `kubectl describe pvc -n agentflow-kafka`.

If usage approaches the envelope: raise retention limits first
(`log.retention.*` on the broker), then grow the volume — never delete the
broker log volume by hand (that is a data-loss action owned by
`kafka-recovery.md`).

## Certificate expiry — N/A for the local profile (S15-54)

The task-listed certificate-expiry alert has **no metric source on the local
stack**: the local broker path is plaintext (no TLS listener, no SASL — the
local-dev posture documented in `infra/kafka/monitoring/`), so there are no
certificates to expire there. S15-54 closed the signal as an explicit N/A for
the local profile. The Kubernetes Strimzi cert path is different — it
terminates TLS with cluster-CA-signed certs that Strimzi renews on its own
schedule — so an expiry signal there is a real future need, not an N/A: it
requires a cert-expiry metric source (e.g. an x509/blackbox exporter over the
broker's TLS endpoint) that no current store ships. Registered as follow-up
**S15-55**. Until such a source exists, certificate rotation health on the K8s
path is checked via the operator/Strimzi surfaces, not via a Grafana rule.

## Kubernetes profile — safe commands and diagnostics (S15-53)

The Compose per-rule diagnostics above run against the local Compose stack. The
Kubernetes profile (`agentflow-local` kind cluster — the clean-deployment
procedure is
[`../architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) §11)
has its own surface: the same six signals read through `kubectl` + the in-cluster
metrics scraper, and the same `kafka-*` tools under the operations identity.
The namespaces:

| Namespace | What lives there |
|---|---|
| `strimzi-system` | the Strimzi operator (Deployment + Lease + RBAC) — never an app workload |
| `agentflow-kafka` | the `Kafka` CR, the node pool, the broker/entity-operator/exporter pods, the topic/user CRs, the generated credential Secrets, the broker PVCs, the broker NetworkPolicy |
| `monitoring` | the in-cluster metrics scraper (Prometheus-shaped, Service `agentflow-kafka-metrics`, port 9090) |

### Broker / controller health

```bash
kubectl -n agentflow-kafka get kafka agentflow-kafka            # READY column + version/metadata version
kubectl -n agentflow-kafka get kafka agentflow-kafka \
  -o jsonpath='{.status.conditions}'                            # Ready=True is the gate; conditions carry the reason
kubectl -n agentflow-kafka get kafkanodepools,pods -o wide      # pool desired vs running; pod restart counts
kubectl -n agentflow-kafka get pvc                              # every broker PVC Bound
kubectl -n agentflow-kafka get events --sort-by=.lastTimestamp | tail -n 20
kubectl -n strimzi-system get deployment strimzi-cluster-operator   # the operator itself
kubectl -n agentflow-kafka logs <broker-pod> -c kafka --tail=100    # broker log (the container is `kafka`)
```

The metrics read-out (the six rules' signals, through the in-cluster scraper):

```bash
kubectl -n monitoring port-forward svc/agentflow-kafka-metrics 9090:9090   # separate terminal
curl -s 'http://localhost:9090/api/v1/query?query=kafka_brokers'
curl -s 'http://localhost:9090/api/v1/query?query=kafka_controller_activecontrollercount'
curl -s 'http://localhost:9090/api/v1/query?query=kafka_controller_offlinepartitionscount'
curl -s 'http://localhost:9090/api/v1/query?query=kafka_server_replicamanager_underreplicatedpartitions'
```

`kafka_brokers = 1` is the healthy value on the `local` profile (one combined
node); on `ha-test` expect 3. An offline/under-replicated partition follows the
same escalation as the Compose rules above (broker health first;
`kafka-recovery.md` when the leader does not return).

### Topics

```bash
kubectl -n agentflow-kafka get kafkatopic                       # the declared surface — 17 CRs, all Ready
kubectl -n agentflow-kafka get kafkatopic \
  agentflow-workflow-run-requested-v1 -o jsonpath='{.spec}'     # partitions/retention of one topic
```

The CRs are the desired state; the Topic Operator owns the lifecycle. A topic
missing here is a Git change, not a `kafka-topics --create` (auto-creation is
off cluster-wide — the architecture doc §6). Tool-level describe
(per-partition leaders/ISR) runs under the operations identity through the
committed drill pattern (below).

### Consumer lag

Metrics path (the broker-side lag series, the same PromQL as the Compose rules):

```bash
curl -s 'http://localhost:9090/api/v1/query?query=sum(kafka_consumergroup_lag)'
curl -s 'http://localhost:9090/api/v1/query?query=kafka_consumergroup_lag'   # per group/topic/partition
```

Tool path — `kafka-consumer-groups --describe` under the operations identity
(the matrix grants it group `Read`): the committed, drill-verified shape is
[`../../scripts/k8s/kafka-failure-drill.sh`](../../scripts/k8s/kafka-failure-drill.sh)
— an in-cluster client pod whose `--command-config` file is generated from the
Secret at runtime (the value is never echoed; the tools live in
`/opt/kafka/bin`, which the Strimzi image's default PATH does not include).
Parsing caveat measured in the S15-49 drill: in the `--describe` table the topic
is column 2 and LAG is column 6. The three-surface localization (outbox age vs
broker lag vs processing failures) is unchanged on Kubernetes — the pre-Kafka
and consumer-side signals are the app's own metrics.

### Rebalance

```bash
# group state + membership under the operations identity (same drill pattern as lag):
kafka-consumer-groups.sh --bootstrap-server agentflow-kafka-kafka-bootstrap.agentflow-kafka.svc:9093 \
  --describe --state --members --group agentflow.workflow-worker --command-config <the generated client config>
```

Reading: `STATE=Stable` with the expected member count is healthy;
`CompletingRebalance`/`Empty` during a rollout is transient (the pod restart
moves membership); a recurring rebalance loop points at the app side —
`max.poll.interval.ms` exceeded by slow processing, a session timeout, or
member churn (the tuning keys and their defaults are
`docs/deployment/configuration.md`, "the app-side contract"). Safe actions: fix
the root cause and let the group settle; never hand-edit offsets or group
membership — the redrive/idempotency contract is `dlq-redrive.md` /
`kafka-lag.md`.

### The `kafka-*` tools — the committed pattern (never a new one)

The tools (`kafka-topics`, `kafka-consumer-groups`, `kafka-configs`, the console
producer/consumer) run inside the cluster under a least-privilege identity —
the operations identity for read-only investigation, the smoke identity for the
correlation probe. The committed reference implementation of the pattern is
`scripts/k8s/kafka-failure-drill.sh` (its `run_client` helper): a client pod in
`agentflow-kafka`, the `--command-config` client config generated from the
generated Secret at runtime, `--bootstrap-server` always explicit,
`/opt/kafka/bin` on PATH. Do not invent a one-off exec with credentials on a
command line (invariant 8 — the command line and the shell history are not
secret-safe).

### Secret rotation — SCRAM credentials (cadence, verification, rollback)

The mechanics (the User Operator regenerates on Secret deletion; the
release-namespace mirrors follow the source) live in
`infra/kafka/users/README.md`; the listener-side trust material landed with
S15-43. This is the operator procedure.

**Cadence — when to rotate.** No fixed cadence is enforced by the repository —
Strimzi regenerates on demand. Rotate on a trigger: suspected credential
exposure, an identity's scope changing (a runtime role or team changes), a
compromised release namespace, or policy. The generated Secret is the single
source — a BYO password (`spec.authentication.password`) is rejected by the
gate and never adopted. The cluster CA / trust anchor is a separate, heavier
surface: after a total loss it is regenerated by the rebuild
(`kafka-recovery.md` §B.5); the `strimzi.io/force-renew` annotation renews TLS
user certificates, NOT SCRAM passwords.

**Procedure (per identity).**

1. Delete the generated Secret — the User Operator regenerates it on the next
   reconciliation and updates the broker-side SCRAM credentials:

   ```bash
   kubectl delete secret agentflow-<role> -n agentflow-kafka
   ```

2. Re-run the mirror provisioning so the release-namespace mirrors follow the
   new source (names and keys only; the value is never decoded or printed):

   ```bash
   bash scripts/kafka-provision-k8s.sh --namespace <release-ns>
   ```

3. Roll out the affected roles — `envFrom` picks the new value up on the new
   pod:

   ```bash
   kubectl -n <release-ns> rollout restart deployment/<role-deployment>
   ```

   The old password is invalid from step 1's reconciliation onward: clients
   holding it fail authentication until the rollout completes — expect a short
   auth-failure window between steps 1 and 3 and schedule it like any
   credential change.

**Verification.**

- `kubectl -n agentflow-kafka get kafkauser agentflow-<role>` → `READY=True`;
  the generated Secret exists again:
  `kubectl -n agentflow-kafka get secret agentflow-<role>`.
- The provision script reports the mirrors in sync (re-running it is
  idempotent).
- The role authenticates again: the runtime role's own path is the proof
  (outbox drains, lag drains, the pod passes readiness); the cluster-wide
  proof is `bash scripts/k8s/kafka-smoke.sh` (the smoke identity round-trip).
- Never verify by echoing a password value — names and Ready states only
  (invariant 8).

**Rollback — the honest limit.** There is no rollback to the previous password:
SCRAM credentials are regenerated forward-only and the old value is
unrecoverable. A botched rotation is fixed by rotating forward again (steps
1–3) and re-syncing the mirrors. A stale mirror (step 2 skipped) locks the app
out after the rollout — the fix is re-running the provision script + restart,
never hand-editing a Secret value.

**Never.** Put a credential value into a CR, Git, values, logs or a command
line; delete a `KafkaUser` CR to "rotate" (that deletes the identity and its
ACLs — rotation is the Secret, not the CR); rotate by hand-editing the
generated Secret (the operator owns it).

## Safe operations

- Restarting the broker container is safe: the outbox/inbox are durable and
  idempotent, and the backlog drains after recovery (S06-11/S12-10 contract).
- Never delete a broker volume, never replay records by hand, never edit
  retention/topic configs live without recording the change (the topics are
  declared in `infra/kafka/topics/`).
- Upgrades and recovery drills belong to `kafka-upgrade.md` /
  `kafka-recovery.md`.
- On Kubernetes the same rules hold with `kubectl`: a broker restart is a pod
  replacement the StrimziPodSet owns (`kubectl -n agentflow-kafka delete pod
  <broker-pod>` — the controller recreates it and the PVC re-attaches,
  S15-39/S15-49 verified); on the `local` profile (quorum 1) it is a brief
  full-cluster outage by design, and the outbox keeps the events (nothing is
  lost). The never-do list is the architecture doc §11 ("Never") + the
  rotation "Never" above.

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
