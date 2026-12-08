# Kafka network surface — AgentFlow (S15-45)

> **Status:** Landed (S15-45)
> **Owner:** `messaging` (the Kafka cluster surface) — the policy file is Git-owned
> infrastructure, applied like every other manifest under `infra/kafka/`.
> **Contract:** [`network-policy.yaml`](network-policy.yaml) — the single ingress
> contract on the broker pods. Flow schema below.

This directory owns the **Kafka network surface** — who may reach the broker at
the network layer, and on which port. It is the landing of the plan's S15-45 and
the commitment the operator chart already made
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
| Kafka pods (this cluster) | Kafka pods | **9090** | TCP | KRaft control-plane: controller quorum + broker→controller |
| Kafka pods (this cluster) | Kafka pods | **9091** | TCP | replication: inter-broker replica fetch |
| Strimzi cluster operator (`strimzi-system`) | broker pod | **9090** | TCP | KafkaRoller addresses the controllers directly |
| Strimzi cluster operator (`strimzi-system`) | broker pod | **9091** | TCP | the operator administers the brokers on the replication listener |
| Strimzi cluster operator (`strimzi-system`) | broker pod | **8443** | TCP | the operator collects broker metrics/health on the metrics agent |
| entity operator (`agentflow-kafka`, same ns) | broker pod | **9091** | TCP | **verified:** `STRIMZI_KAFKA_BOOTSTRAP_SERVERS = <bootstrap>:9091` — the mTLS replication listener, NOT the SCRAM client listener |
| Prometheus scrape identity (`monitoring` ns) | broker pod | **8443** | TCP | the S15-46 monitoring contract — **matches nothing today** (no monitoring stack), documented, never live state |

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
```

The policy is `Ingress`-only (`policyTypes: [Ingress]`) — broker egress is
deliberately unrestricted (the broker dials out to nothing the app side governs).
The **app-side egress** contract (DNS 53 + the declared dependency ports, kafka
pinned to the `agentflow-kafka` namespace) lives in the chart's `networkPolicy`
block and is checked by `scripts/check-helm-network-policies.sh`.

## Extension points (future tasks, fail-closed until they land)

- **S15-46 (monitoring):** the scrape shape (jmx-exporter sidecar vs operator vs
  direct broker scrape) decides the final metrics endpoint; if it differs from
  8443, S15-46 adjusts the monitoring rule. Data ports are never opened to a
  monitoring identity.
- **S15-48 (smoke):** the `agentflow-smoke` identity (reserved KafkaUser) gets a
  9093 rule when the in-cluster smoke workload lands; the reserved correlation
  topic stays fail-closed until then.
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
  rollout (S15-48 and the full-stack deploy).
- **No ADR decision changed** — ADR-030 §7 already covered the target (no
  plaintext listener, deny-by-default); this task lands the network-layer
  restriction.