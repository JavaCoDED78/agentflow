# AgentFlow Kafka users — identities and ACL (S15-42)

The `KafkaUser` custom resources and the identity surface of ACL for the
Strimzi-managed Kafka (ADR-030 §7: SCRAM-SHA-512 + deny-by-default ACL). The
full access matrix lives in
**[docs/architecture/kafka-kubernetes.md §5](../../../docs/architecture/kafka-kubernetes.md)**
— this directory does not restate it. This README carries the mechanics the
manifests depend on.

## Identity ↔ role map

| CR (`infra/kafka/users/`) | Identity | Serves | Scope (one line) |
|---|---|---|---|
| `agentflow-api.yaml` | `agentflow-api` | API / outbox publisher | The single publisher (S16-27) — WRITE on every produced topic |
| `agentflow-workflow-worker.yaml` | `agentflow-workflow-worker` | workflow execution worker | Zero ACL rules — the single-publisher wiring (S16-27) pins this role's publisher off; the CR stays for SCRAM client attribution (the S16-28 Read/group trim stands) |
| `agentflow-ingestion-worker.yaml` | `agentflow-ingestion-worker` | ingestion worker | Read `ingestion-requested` + its own group — the `indexed` Write moved to the api identity (S16-27) |
| `agentflow-smoke.yaml` | `agentflow-smoke` | smoke role (the S15-48 smoke Job) | The smoke correlation topic + its own group only |
| `agentflow-operations.yaml` | `agentflow-operations` | operators (not a runtime role) | Read+Describe+DescribeConfigs on the `agentflow.` topic prefix; Read on groups |

One identity per file. Runtime and smoke identities use **literal** topic/group
names; only the operations identity uses a pattern, and it is pinned to
exactly `agentflow.` (namespace-bounded — not the `*` wildcard). A `*` ACL is
forbidden for runtime identities; `scripts/check-kafka-users.sh` enforces this
and pins the whole matrix.

## Secret contract (the client-wiring surface)

- The CRs carry **no credentials**. The User Operator generates the
  SCRAM-SHA-512 credentials and stores them in a **Secret named after the
  user** in `agentflow-kafka`, with the keys `password` and `sasl.jaas.config`
  (shape verified against strimzi-kafka-operator 1.3.1).
- Clients consume the credentials **via Secret references only** (env
  `secretKeyRef` or a mounted volume) — never copied into Git, values, logs,
  metrics or traces (invariant 8).
- The generated Secrets stay in `agentflow-kafka`. The app namespace obtains them
  through the release-namespace mirrors: `scripts/kafka-provision-k8s.sh`
  (S15-44, the S15-29 mirror pattern) copies them into the release namespace —
  per role `<prefix>-<role>-credentials` (the `sasl.jaas.config` key re-keyed to
  `AGENTFLOW_KAFKA_SASL_JAAS_CONFIG`; the source `password` key is never
  mirrored), the cluster CA's `ca.p12` truststore and its integrity password.
  Names and keys only — the script never decodes or prints a value, and the
  mirror FOLLOWS the source on rotation drift (a frozen mirror would lock the
  app out after the rotation above). S15-43 landed the listener-side half: the
  committed `scram-sha-512` listener authentication, the trust anchor
  distribution (`agentflow-kafka-cluster-ca-cert`) and the rotation drill.
  S15-42 defines the identity surface and this contract.

## Rotation — without copying credentials into values

Rotation goes through **deleting the generated Secret**, never through a
manifest edit:

1. `kubectl delete secret <username> -n agentflow-kafka` — the User Operator
   watches both the `KafkaUser` resources and the Secrets it generates; with
   the Secret gone it generates a fresh password on the next reconciliation
   and updates the broker-side SCRAM credentials.
2. The old password is invalidated once the new credentials are set: clients
   holding the old value fail authentication until they pick up the new
   Secret (env `secretKeyRef` needs a pod restart; mounted volumes refresh
   with a delay).
3. Therefore rotation = delete the Secret + roll out the affected roles. This
   is the mechanism summary; the full runbook (cadence, verification,
   rollback) lives in [`docs/runbooks/kafka-operations.md`](../../../docs/runbooks/kafka-operations.md)
   (S15-53).

Do **not** put `spec.authentication.password` (or any credential value) into
a CR — the gate rejects any password field. The BYO-password variant
(`valueFrom.secretKeyRef`) exists in Strimzi but is not adopted: generated
credentials are the single source. Note also that the `strimzi.io/force-renew`
annotation renews **TLS user certificates** — it does nothing for SCRAM
passwords.

## Apply order and verification

```bash
kubectl apply --filename infra/kafka/users/   # after the cluster exists (S15-37); needs the pinned chart's CRDs
bash scripts/check-kafka-users.sh             # static gate: identity set, ACL matrix pin, catalogue cross-check, no credentials
```

The operator runbook (rotation cadence/verification/rollback) landed with
S15-53 in [`docs/runbooks/kafka-operations.md`](../../../docs/runbooks/kafka-operations.md).
The smoke
topic declaration landed with S15-48 (infra/kafka/topics/smoke-topics.yaml and
the S15-48 smoke Job). The client wiring landed with S15-44
(the chart `kafka` block, `scripts/kafka-provision-k8s.sh`, gate
`scripts/check-helm-kafka.sh`); the listener/authentication
configuration on the Kafka CR landed with S15-43 (gate
`scripts/check-kafka-auth.sh`). The live verification — negative ACL probes and
the rotation drill — is recorded in the devlog section for S15-42.