# Kafka network surface — AgentFlow (S15-45, extended by S15-46 and S15-48)

> **Status:** Landed (S15-45; S15-46 extended the topology — the flow table,
> the exporter policy and the drill-verified facts below; S15-48 added the
> in-cluster smoke Job's 9093 rule)
> **Owner:** `messaging` (the Kafka cluster surface) — the policy files are Git-owned
> infrastructure, applied like every other manifest under `infra/kafka/`.
> **Contract:** [`network-policy.yaml`](network-policy.yaml) (broker pods) +
> [`exporter-network-policy.yaml`](exporter-network-policy.yaml) (the Kafka
> exporter pod) — the single ingress contracts on the cluster's pods. Flow
> schema below.

This directory owns the **Kafka network surface** — who may reach the broker
(and the exporter pod) at the network layer, and on which port. It is the
landing of the plan's S15-45 (extended by S15-46) and the commitment the
operator chart already made
(`infra/kafka/operator/values.yaml`: *"the real Kafka network surface is owned by
S15-45 (infra/kafka/security/), not by this chart"*).

## The flow schema (схема потоков)

Every row was verified against the **actual Strimzi 1.3.1 topology** on the pinned
operator (live drill, 2026-12-08), not against a generic document. The broker pod
labels, the listener ports and the entity-operator connection path below are
observed facts.

| Source identity | Destination | Port | Protocol | Why |
|---|---|---|---|---|
| `api` role pod (release ns `agentflow-local`) | broker pod | **9093** | TCP | the outbox publisher — the client TLS listener (`tls`, ADR-030 §7) |
| `workflow-worker` role pod (release ns) | broker pod | **9093** | TCP | consumes the workflow topics, produces the engine events |
| `ingestion-worker` role pod (release ns) | broker pod | **9093** | TCP | consumes `ingestion-requested`, produces `indexed` |
| Kafka smoke Job pod (`agentflow-kafka`, same ns — S15-48) | broker pod | **9093** | TCP | the correlation round-trip probe (`infra/kafka/smoke/job.yaml`) — TLS+SASL publish/consume on the dedicated smoke topic under the restricted `agentflow-smoke` identity |
| Kafka pods (this cluster) | Kafka pods | **9090** | TCP | KRaft control-plane: controller quorum + broker→controller |
| Kafka pods (this cluster) | Kafka pods | **9091** | TCP | replication: inter-broker replica fetch |
| Strimzi cluster operator (`strimzi-system`) | broker pod | **9090** | TCP | KafkaRoller addresses the controllers directly |
| Strimzi cluster operator (`strimzi-system`) | broker pod | **9091** | TCP | the operator administers the brokers on the replication listener |
| Strimzi cluster operator (`strimzi-system`) | broker pod | **8443** | TCP | the operator collects broker metrics/health on the metrics agent — **operator-only since S15-46** (the drill moved the scrape identity to 9404) |
| entity operator (`agentflow-kafka`, same ns) | broker pod | **9091** | TCP | **verified:** `STRIMZI_KAFKA_BOOTSTRAP_SERVERS = <bootstrap>:9091` — the mTLS replication listener, NOT the SCRAM client listener |
| Kafka exporter pod (`agentflow-kafka`, same ns — S15-46) | broker pod | **9091** | TCP | **drill-verified:** the exporter dials `<bootstrap>:9091` with an operator-generated client certificate (`CN=agentflow-kafka-kafka-exporter`) — mTLS, no SCRAM |
| in-cluster metrics scraper (`monitoring` ns — S15-46, **LIVE**) | broker pod | **9404** | TCP | the Prometheus JMX Exporter javaagent listens INSIDE the broker container (`tcp-prometheus`); rule-mapped broker JMX — richer than the operator's 8443 agent |
| in-cluster metrics scraper (`monitoring` ns — S15-46, **LIVE**) | exporter pod | **9404** | TCP | the `kafka_exporter` HTTP endpoint (consumer lag) — bounded by [`exporter-network-policy.yaml`](exporter-network-policy.yaml) |

**Denied by construction:** every other namespace, every other pod, the whole
outside world. There is no Ingress, NodePort or LoadBalancer anywhere in
`infra/kafka/` — the bootstrap and brokers Services are ClusterIP-only, so there
is no external path to the broker at all.

### Observed Strimzi 1.3.1 facts (the evidence behind the table)

- Broker pod labels (combined `dual-role` pool): `strimzi.io/cluster=agentflow-kafka`,
  `strimzi.io/component-type=kafka`, `strimzi.io/kind=Kafka`,
  `strimzi.io/name=agentflow-kafka-kafka`, `strimzi.io/pool-name=dual-role`.
  The policy selects on `strimzi.io/cluster` + `strimzi.io/component-type: kafka`
  — the pool-agnostic, role-agnostic Kafka-pod pair (broker and controller pods
  both carry it; the entity operator carries `entity-operator` and is excluded).
- Broker container ports: `8443` (tcp-kafkaagent, metrics), `9090` (tcp-ctrlplane),
  `9091` (tcp-replication), `9093` (tcp-clientstls).
- Services: `agentflow-kafka-kafka-bootstrap` (ClusterIP, 9091+9093) and
  `agentflow-kafka-kafka-brokers` (headless, 9090/9091/8443/9093). No Ingress,
  no NodePort, no LoadBalancer.
- Entity operator pod: `app.kubernetes.io/name=entity-operator`,
  `strimzi.io/component-type=entity-operator`,
  `strimzi.io/name=agentflow-kafka-entity-operator`; its Kafka bootstrap is
  `agentflow-kafka-kafka-bootstrap:9091` (observed env).
- Cluster operator pod (`strimzi-system`): `strimzi.io/kind=cluster-operator`.
- Kafka exporter pod (S15-46 drill): `strimzi.io/name=agentflow-kafka-kafka-exporter`,
  `strimzi.io/component-type=kafka-exporter`; env
  `KAFKA_EXPORTER_KAFKA_SERVER=agentflow-kafka-kafka-bootstrap:9091` (the mTLS
  replication listener) + `KAFKA_EXPORTER_TOPIC_REGEX=^agentflow\.` /
  `KAFKA_EXPORTER_GROUP_REGEX=^agentflow\.` (the bounded namespace); listens on
  `9404/tcp` only (`kafka_exporter "Listening on HTTP :9404"`); its client
  certificate is operator-generated (`CN=agentflow-kafka-kafka-exporter`,
  signed by the cluster CA).
- Broker container metrics port (S15-46): `9404/tcp-prometheus` — the
  Prometheus JMX Exporter **javaagent runs inside the broker container**
  (`spec.kafka.metricsConfig`, no sidecar); `8443` stays the operator's own
  metrics agent.

## Why the operator must NOT generate this policy

`infra/kafka/operator/values.yaml` pins `generateNetworkPolicy: false`. Verified
against the pinned 1.3.1 chart (live drill): with the chart default (`true`) the
operator generates a listener policy whose **9093 rule carries no `from:` clause**
— an allow-all ingress that every pod in every namespace matches. Network Policies
are **additive**: that single allow-all rule would silently void every bounded rule
in this manifest (one allow-all wins over all bounded rules). Disabling generation
is the supported chart switch (*"can be disabled if the cluster uses an alternative
network security mechanism"*); it changes no reconciliation behaviour, only the
additive resources the operator creates. The repo-owned manifest here is then the
only ingress contract on the broker pods.

### Migration note (one-time cleanup for pre-S15-45 clusters)

The operator does **not** delete a policy it generated earlier when generation is
switched off (observed live: `networkPolicyGeneration=false`, the generated
`agentflow-kafka-network-policy-kafka` and `agentflow-kafka-entity-operator`
policies persist). A cluster installed **before** this switch therefore keeps the
orphaned generated policies until a one-time cleanup:

```bash
kubectl -n agentflow-kafka delete networkpolicy \
  agentflow-kafka-network-policy-kafka agentflow-kafka-entity-operator
```

Why deleting BOTH is safe: the broker orphan is the dangerous one (its 9093
rule carries no `from:` — the allow-all that would void the bounded contract).
The entity-operator orphan covers only the entity operator's health-check ports
(8080/8081 — the only ports that pod listens on, observed) and carries the same
`from:`-less shape, so removing it is posture-neutral: with no policy selecting
the pod, those health ports are equally reachable, and the entity operator's
data path (its 9091 connection to the broker) is egress — an ingress-policy
removal does not touch it.

A cluster installed **after** the switch (generation off from the start — every
fresh `scripts/kind-cluster.sh` drill and every fresh GitOps install) never
generates them, so there is nothing to clean up. The cleanup is idempotent and
touches nothing but the two orphaned generated resources.

## Apply order

```bash
kubectl apply -f infra/kafka/cluster/namespace.yaml      # the namespace exists first
kubectl apply -f infra/kafka/security/network-policy.yaml
kubectl apply -f infra/kafka/security/exporter-network-policy.yaml
```

The monitoring manifests (namespace `monitoring`, the JMX ConfigMap, the
scrape config and the scraper Deployment) are applied from
`infra/kafka/monitoring/` — see that directory's README (S15-46 section) for
the order; the JMX ConfigMap lands in the `agentflow-kafka` namespace (the
operator reads it from there) before the broker rollout that mounts it.

The policy is `Ingress`-only (`policyTypes: [Ingress]`) — broker egress is
deliberately unrestricted (the broker dials out to nothing the app side governs).
The **app-side egress** contract (DNS 53 + the declared dependency ports, kafka
pinned to the `agentflow-kafka` namespace) lives in the chart's `networkPolicy`
block and is checked by `scripts/check-helm-network-policies.sh`.

## Extension points (future tasks, fail-closed until they land)

- **S15-46 (monitoring) — LANDED:** the drill decided the scrape shape: the
  broker-side javaagent (in-process, `9404/tcp-prometheus`, rule-mapped via the
  `agentflow-kafka-jmx-exporter` ConfigMap) + the built-in Strimzi Kafka
  Exporter pod (`9404`, bounded `^agentflow\.` filters). The scraper consumes
  the 9404 surfaces only — **8443 stays operator-only**, and no data port
  (9093/9090/9091) is ever opened to a monitoring identity. The exporter pod's
  own 9404 is bounded by `exporter-network-policy.yaml`.
- **S15-48 (smoke) — LANDED:** the `agentflow-smoke` identity (KafkaUser) has its
  9093 rule via the same-namespace `agentflow.io/component: kafka-smoke` podSelector
  — the in-cluster smoke Job (`infra/kafka/smoke/job.yaml`) round-trips a unique
  correlation marker on the dedicated `agentflow.smoke.correlation.v1` topic. Its
  ACLs confine it to that one topic + group, so admitting it on 9093 cannot widen
  the data surface; it is the only non-runtime client on the client listener.
- **HA / prod-like topology:** the committed policy targets the local profile
  (`agentflow-kafka`, combined pool). A split controller/broker topology in a
  separate namespace extends the kafka-pod source with that namespace's selector —
  the pool-agnostic `component-type: kafka` selector already covers split pools
  within one namespace.

## Honest limits

- **kindnet does not enforce NetworkPolicy.** The local kind cluster's CNI
  (kindnet) is not a policy-enforcing CNI, so a live "deny" cannot be observed at
  the packet level on kind — the same honest note as the CNPG policy (S15-33).
  The contract is proven at the manifest level (the gate + the planted self-tests)
  and the topology at the Strimzi level (the observed labels/ports/paths above);
  enforcement requires a policy-enforcing CNI (Cilium/Calico) in a real cluster.
- **The app is not deployed on kind** (only the Kafka cluster is), so the 9093
  app-role rules match nothing live today; they are the contract for the app
  rollout (the full-stack deploy). The S15-48 smoke Job's 9093 rule is the same
  story on kind: the Job runs and round-trips (kindnet does not enforce the
  policy), so the rule is proven at the manifest + gate level, not as a live deny.
- **The monitoring path IS live on kind** (S15-46 drill: the in-cluster scraper
  scrapes both 9404 surfaces, `kafka_consumergroup_lag` flows end-to-end) — but
  note the same kindnet caveat applies in reverse: because kindnet does not
  enforce NetworkPolicy, the live scrape works *regardless* of the policy. The
  policy is the contract for a policy-enforcing CNI; on kind it is proven at the
  manifest + gate level only.
- **No ADR decision changed** — ADR-030 §7 already covered the target (no
  plaintext listener, deny-by-default); this task lands the network-layer
  restriction. The S15-46 monitoring shape (in-cluster scraper) is recorded as
  an implementation note in ADR-030 §11 (the "existing Prometheus stack"
  assumption does not hold inside kind/CI — see the note).