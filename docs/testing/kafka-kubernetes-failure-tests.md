# Kafka broker restart, node loss and KRaft failover — AgentFlow (S15-49)

- **Status:** Accepted — verified live on the pinned kind profile (2026-12-09).
- **Owner:** engineering
- **Task:** `S15-49` (P0) — verify broker restart, node loss and KRaft failover.
- **Upstream reference:** [`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md) §S15-49 · [`docs/architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) (§2 topology, §10 limits) · [`ADR-030`](../adr/ADR-030-kafka-kubernetes.md) · [`infra/kafka/cluster/README.md`](../../infra/kafka/cluster/README.md) · [`infra/kafka/cluster/node-pools/ha-test.yaml`](../../infra/kafka/cluster/node-pools/ha-test.yaml) · [`scripts/k8s/kafka-smoke.sh`](../../scripts/k8s/kafka-smoke.sh) (S15-48 — the promotion gate; the deep quorum/failover drill was explicitly reserved for this task)
- **Purpose:** the one place that records the Kafka failure drills against the Strimzi-managed `ha-test` profile — single-broker pod restart, controller-leader loss, two-of-three quorum loss, the single-node `local`-profile contrast, and the post-recovery consumer-lag drain — with measured RTO/recovery windows and an explicit record of what the drills do not prove.

**What this is not:** a production HA story. The kind cluster is a single control-plane node — the quorum is exercised at **pod level** on one host, never across zones or real network partitions. Every number below is measured once on a warm kind cluster and recorded as a measured-once target, never as a production guarantee. The application-level delivery contract (outbox/inbox, at-least-once, DLQ) lives in [`failure-matrix.md`](failure-matrix.md) and the Testcontainers suites — this drill set is the **infrastructure** layer: broker/quorum/ISR/PVC behavior under injection.

---

## What the drills prove

| Drill | What it proves | Injection |
|---|---|---|
| S1. Broker pod restart | the committed data survives on the same PVC (volume uid unchanged); the 3-member quorum survives a 1-of-3 loss; ISR re-forms; acknowledged markers stay readable | delete one non-controller broker pod |
| S2. Controller-leader loss | a new controller election advances the raft epoch; partition leaders re-elect on the survivors (0 leaderless); `acks=all` writes keep succeeding at ISR=2 (minISR met — no unsafe write, no stall); a live consumer group keeps consuming across the loss (no restart) | delete the controller-leader pod |
| S3. Quorum loss (2 of 3) | the cluster fails **closed**: writes during the ISR<minISR window are not acknowledged; recovery re-forms the quorum; zero acknowledged loss across the whole window | delete two of the three broker pods |
| S4. Single-node contrast (`local` profile shape) | the one-node profile has **no HA by design**: pod loss = full downtime until the pod is replaced; the PVC survives and re-attaches; the scratch cluster and its PVC are GC'd with zero residue | delete the only scratch broker pod |
| D. Consumer lag drain | the task's "recovery and lag drain measured" criterion against **real consumer-group offsets**: a 10-marker backlog observed as LAG=10 via `kafka-consumer-groups`, drained to LAG=0 | none (post-recovery measurement) |

The observation channels, in order of authority: the deterministic produce/consume assertions (acknowledged markers always readable), the topic `--describe` ISR/leader state, the JMX-exporter raft gauges (`current_leader`/`current_vote`/`current_epoch`/`number_of_voters` — no Kafka ACL needed), and the Kafka CR Ready condition (logged, never the claim). `kafka-metadata-quorum.sh` over the drilled identity is attempted and **recorded as denied** (the simple authorizer grants no cluster-level read) — the JMX gauges are the quorum channel, never the assumption.

---

## Measured (2026-12-09, kind node v1.37.0, Strimzi operator 1.3.1, Kafka 4.3.1 / metadata 4.3-IV0, `ha-test` profile)

Raw run output — `bash scripts/k8s/kafka-failure-drill.sh` (run 07:25:49Z–07:38Z, context `kind-agentflow-local`):

```text
checks: 38 passed, 0 skipped, 0 failed

============================ S15-49 DRILL SUMMARY ============================
SCENARIO               INJECTED                               RTO / WINDOW                               WRITES                             DATA                           VERDICT
--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------
S1 broker-restart      delete agentflow-kafka-dual-role-0     restart=26135ms; ISR-repair=+7807ms        post-restart OK (7665ms)           no loss (31 markers)           PASS
S2 leader-loss         delete agentflow-kafka-dual-role-1 (controller) failover=4855ms; restart=32834ms           acks=all OK @8386ms; consumer continuity OK no loss (39 markers)       PASS
S3 quorum-loss         delete 2 of 3 pods (keep agentflow-kafka-dual-role-0) recovery=48684ms                           probes failed during window; post-recovery OK no loss (45 markers)           PASS
S4 local-no-ha         delete the single scratch broker pod   outage=27118ms (full downtime)             all outage probes failed; post-recovery OK no loss (8 markers)            PASS
================================================================================
```

Per-scenario detail (selected raw lines):

```text
S1 — broker pod restart (victim: dual-role-0, non-controller; controller leader: dual-role-1)
    injected: kubectl delete pod agentflow-kafka-dual-role-0 --wait=false at 07:28:00Z
    [PASS] S1 volume identity: data-0-agentflow-kafka-dual-role-0 re-attached (uid e67deac9... unchanged)
    [PASS] S1 quorum survived the 1-of-3 loss: Kafka CR stayed/became Ready
    ISR repaired to 3: +7807ms after pod Ready (total from delete: 34224ms)
    in-pod volume check: drill-topic partition dirs + segment files present on the re-attached volume
    integrity consume: consumed=28 missing=0   -> ledger 31 markers at scenario end
    [PASS] S1 writes resumed post-restart: 3 markers acks=all in 7665ms

S2 — controller leader loss (victim: dual-role-1 = controller leader, raft epoch 6)
    injected at 07:30:02Z
    raft epoch: 6.0 -> 7.0 (a new election advances the epoch)
    [PASS] S2 controller failover: 4855ms, epoch advanced (6 -> 7), new leader agentflow-kafka-dual-role-0
    [PASS] S2 partition leaders re-elected on surviving brokers (0 leaderless)
    ISR during single-node loss: 2 (minISR=2 — surviving replicas must keep acking)
    [PASS] S2 write continuity: acks=all batch acknowledged after 8386ms of retrying (1 attempt(s))
    [PASS] S2 consumer continuity: the live group consumed all 3 post-failure acked markers
           across the broker loss — no restart, no loss
    integrity consume: consumed=39 missing=0

S3 — quorum loss (deleted dual-role-1 + dual-role-2 at 07:31:44Z; dual-role-0 survives)
    probe 1 (ISR=1): rc=<exec-error> — the acks=all write FAILED during the ISR<2 window
    [PASS] S3 controlled unavailability: 1 acks=all probe(s) during the ISR<2 window ALL failed
           (no unsafe acknowledgement)
    all 2 deleted pod(s) replaced and Ready
    quorum re-formed: ISR=3 (+8153ms); total recovery wall-clock 48684ms (RTO_quorum_recovery)
    [PASS] S3 writes resumed after quorum recovery: 3 markers acks=all
    integrity consume: consumed=49 missing=0  -> zero acknowledged loss (45 critical markers)

D — consumer lag drain (post-recovery, real group offsets)
    consumer-group offsets with the backlog: LAG sum = 10 (expected 10)
    consumer-group offsets after the drain run: LAG sum = 0 (expected 0); drain window 23606ms
    [PASS] D lag drain measured: 10/10 markers delivered

S4 — single-node local-profile contrast (scratch cluster agentflow-kafka-localdrill, PLAINTEXT 9092)
    injected at 07:36:40Z — the ONLY node; no other broker exists
    outage window: 1 probe(s), all failed; pod Ready after 27118ms (RTO_local_outage = full downtime)
    [PASS] S4 PVC identity: data-0-... re-attached (uid unchanged) — records survive on the same volume
    [PASS] S4 data intact across the outage: all 8 markers (5 pre-loss + 3 post-recovery) readable
    [PASS] S4 teardown: scratch CR/pool/pod gone and the PVC was GC'd with the pool — zero drill residue
```

---

## How the drill is built (and why it is safe to re-run)

`scripts/k8s/kafka-failure-drill.sh` is a single idempotent script; everything it creates is scratch and deleted by an EXIT trap on every exit path (verified: zero residue after the recorded run — no drill pod, KafkaTopic CR, KafkaUser CR, or scratch Kafka CR/PVC left behind):

1. **Preflight (P1–P10)** against the committed `ha-test` stack: namespace, operator Ready, Kafka CR Ready, pool replicas=3 with nodeIds 0/1/2, the HA durability overlay (`min.insync.replicas=2`, `default.replication.factor=3`), the JMX-exporter ConfigMap, broker PVCs Bound, the CR image digest matching the drill client image, and the bootstrap Service exposing 9093.
2. **Scratch surface**: a dedicated drill topic (`agentflow.s15-49-drill.v1`, 3 partitions, inheriting the HA profile's RF3/minISR2), a dedicated drill KafkaUser (SCRAM-SHA-512, ACLs: topic Write/Read/Describe/**DescribeConfigs** — the Kafka 4.x `kafka-topics --describe` tool fetches topic configs internally, the same shape the S15-42 ops identity documents; group Read/Describe under a drill-prefix), and a hardened client pod (digest-pinned image, secrets mounted read-only, configs assembled inside the pod — credential values never leave it).
3. **Baseline (B1–B5)** before any injection: TLS+SASL round-trip under the drill identity, topic describe (partitions/ISR), controller leader via the JMX gauges cross-checked against `ActiveControllerCount`, the `kafka-metadata-quorum` attempt (recorded, denied as expected), and the 20-marker baseline batch timing shared with the D measurement.
4. **S1–S3** inject against the live `ha-test` cluster, each followed by a health gate (CR Ready, 3/3 pods Ready, ISR=3) — a scenario only proceeds on a recovered cluster; every acknowledged marker is carried in a ledger and re-read after each injection (the zero-loss claim).
5. **D** measures the lag drain on the recovered cluster right after S3 (the quorum-loss scenario whose recovery it reports), then **S4** builds the single-node contrast on a throwaway scratch cluster and tears it down completely.

Markers are unique per phase (`timestamp+pid+random`), the drill topic is scratch (delete retention, drill-only ACLs), and no committed catalogue topic or runtime identity is touched at any point.

---

## Measured summary (kind, 2026-12-09, operator 1.3.1, Kafka 4.3.1)

| Drill | RTO / window | Data | What it proves |
|---|---|---|---|
| S1 broker restart | pod Ready 26.1 s; ISR=3 +7.8 s after Ready (34.2 s total from delete) | 28/28 at check (31 at scenario end) | volume identity (uid unchanged), quorum survives 1-of-3, ISR re-forms, acked data readable |
| S2 leader loss | controller failover 4.9 s (epoch 6→7); broker restart 32.8 s | 39/39 | election advances the epoch, 0 leaderless partitions, `acks=all` survives at ISR=2, live consumer group unaffected |
| S3 quorum loss (2/3) | full recovery 48.7 s (ISR=3 +8.2 s after pods Ready) | 45/45 critical (49 consumed) | fail-closed under ISR<minISR (no unsafe ack), recovery re-forms the quorum, zero acknowledged loss |
| S4 local contrast | full downtime 27.1 s | 8/8 | the one-node profile has no HA by design; PVC survives and re-attaches; scratch GC'd with zero residue |
| D lag drain | LAG 10 → 0 in a 23.6 s consumer window (idle-exit upper bound; the catch-up itself is sub-second) | 10/10 | the backlog is observable through real group offsets and drains to zero |

All numbers are measured once on a warm kind cluster and are recorded as targets, not production guarantees.

---

## How to re-run

```bash
bash scripts/k8s/kafka-failure-drill.sh                 # full drill: preflight, S1–S4, D
bash scripts/k8s/kafka-failure-drill.sh --help          # flags (namespace, timeouts)
```

Preconditions: the kind cluster up (`bash scripts/kind-cluster.sh up`), the committed `ha-test` stack deployed (operator 1.3.1 + the JMX ConfigMap + `node-pools/ha-test.yaml` + `cluster/kafka.yaml` + the HA durability overlay + topics/users — the S15-36…S15-48 bring-up order in `infra/kafka/cluster/README.md`), and `kafka-smoke.sh` green as the pre-flight gate. Exit 0 — PASS; any other exit is a FAIL with the named failed checks listed by the summary. The script refuses nothing by flag — it is a drill, its injections are the point — but every injection is bounded, every scratch resource is trap-deleted, and the committed stack is never torn down.

---

## What this is not (honest limits)

- **Not multi-zone HA.** One kind node, one host: the 3-member quorum and RF3 replication are exercised at pod level on a single machine. A host-level or zone-level failure is not simulated; `prod-like` stays a documented target (ADR-030 §4).
- **Not a production SLO.** The RTO/recovery numbers (26–49 s) are warm-kind, measured once, dominated by pod replacement scheduling and ISR re-election on a single host — recorded as targets, never as guarantees.
- **The S3 window probe is a single data point.** The first acks=all probe landed in the ISR<2 window and failed (no unsafe acknowledgement); the bounded probe loop then stopped once recovery became observable. The fail-closed contract is additionally constrained by configuration (minISR=2 + `acks=all`), which S2 proves keeps acknowledging at ISR=2 — but the "unsafe write" negative is one observed probe, not a sustained probe campaign.
- **Consumer rebalance is a bounded observation.** S2's live group kept consuming across the controller/broker loss (no restart, no loss) — one group, three post-failure markers; not a full rebalance-protocol trace under sustained churn.
- **`kafka-metadata-quorum` is not an available channel** under the least-privilege drill identity (the simple authorizer denies the cluster-level read — recorded as a NOTE, never assumed). The quorum state comes from the JMX-exporter gauges and the topic describe state.
- **No exactly-once claim.** Delivery is at-least-once with idempotency (invariant 3); the drills prove acknowledged records survive, not deduplication — that is the application layer (`failure-matrix.md`, the Testcontainers suites).
- **NetworkPolicy enforcement is out of scope.** kindnet does not enforce netpol (S15-45/S15-46 honest note); the drill's client pod and scratch cluster run inside the namespace without claiming any packet-level policy proof.
- **The S4 scratch cluster is plaintext by design** (the `local` profile shape: PLAINTEXT 9092 internal, throwaway surface, torn down with its PVC) — it contrasts the no-HA topology, not the production security posture (which the `ha-test` drills exercise over TLS+SASL).