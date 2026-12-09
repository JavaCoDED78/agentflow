# Kafka upgrades — Strimzi operator, Kafka version, metadata version (S15-51)

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S15-51` (P1)
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 15, `S15-51`) ·
> `infra/kafka/operator/README.md` (S15-36, "Upgrade path" section) ·
> [`docs/architecture/kafka-kubernetes.md`](../architecture/kafka-kubernetes.md) (§3 version pinning) ·
> [`docs/runbooks/kafka-operations.md`](kafka-operations.md) (S15-47) ·
> [`docs/runbooks/kafka-recovery.md`](kafka-recovery.md) (S15-50) ·
> [`docs/testing/kafka-kubernetes-failure-tests.md`](../testing/kafka-kubernetes-failure-tests.md) ·
> Strimzi 1.3.1 "Upgrading Kafka clusters" (official procedure module) ·
> Apache Kafka 4.3 "Upgrading" (official upgrade rules)
> **Purpose:** the procedure for changing the Kafka stack on Kubernetes — the Strimzi
> operator chart, the Kafka broker version (with its digest-pinned image) and the
> KRaft `metadataVersion` — in the only order the upstream documentation supports,
> with the compatibility matrix, the pre-upgrade checks, the maintenance-window
> guidance and the honest rollback limits. The scripted rehearsal is
> `scripts/k8s/kafka-upgrade-drill.sh`; the measured evidence is §7.

---

## Scope — three layers, one order

| Layer | What changes | Mechanism | Cadence |
|---|---|---|---|
| 1. Operator (chart + CRDs) | `strimzi-cluster-operator` image, CRD schemas | `helm upgrade` with a new pinned version | rare — always BEFORE a Kafka version change |
| 2. Kafka version + image | `spec.kafka.version` (+ `spec.kafka.image`, we always pin by digest) | merge patch on the Kafka CR → Strimzi rolling update, broker by broker | per Kafka minor release |
| 3. `metadataVersion` | `spec.kafka.metadataVersion` | merge patch AFTER every broker runs the new version | only when crossing a metadata boundary |

Out of scope here: `KafkaTopic`/`KafkaUser` content changes, storage-class changes,
node-pool topology changes (that is the recovery runbook, S15-50), Kafka Connect /
MirrorMaker2 (not deployed in AgentFlow).

The order is not a preference: the new operator must know the target Kafka version
(its live version→image map), and during a rolling update old and new brokers must
keep communicating — which is exactly why `metadataVersion` stays at the CURRENT
value until every broker is upgraded (Strimzi upgrade procedure, step 3).

## 0. Version pins and compatibility matrix

### 0.1 Pinned components (verified 2026-12-09)

| Component | Pin | Source / verification |
|---|---|---|
| Strimzi chart + operator | **1.3.1** | `infra/kafka/operator/values.yaml` (chart pin is mandatory, never `latest`); `helm list -n strimzi-system` |
| Kubernetes | **>= 1.32** — Strimzi 1.3.1 release notes: "supports only Kubernetes 1.32 and newer. Kubernetes 1.30 and 1.31 are not supported anymore" | kind control plane v1.37.0 in the rehearsal |
| Kafka — committed pin | **4.3.1**, image `quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a`, `metadataVersion=4.3-IV0` | Kafka CR spec, captured by the drill preflight (P3) |
| Kafka — rehearsed target | **4.3.2**, image `quay.io/strimzi/kafka@sha256:9cea505e434a53cea40941d2c6e9aa5896792fe9c9380feb1d7adea3867a3a0b`, `metadataVersion=4.3-IV0` (unchanged) | Strimzi 1.3.1 release-notes digest table + `docker buildx imagetools inspect` of the digest |
| App Kafka client | **kafka-clients 4.2.2** (Spring Boot 4.1.3 BOM, dependency-locked) | `gradle/libs.versions.toml` + `apps/agentflow-app/gradle.lockfile` |
| Java floor | clients 11+ (KIP-750), brokers/tools 17+ (KIP-1013) — the AgentFlow app runs Java 25 | Apache Kafka 4.0+ requirements (upgrade page, 4.0 section) |

### 0.2 Supported Kafka versions (Strimzi 1.3.1)

The authoritative runtime source is the operator's live map — the
`STRIMZI_KAFKA_IMAGES` env var on the operator Deployment (the drill preflight P2
reads it and P4 refuses a target that is not in it). Cross-checked against
`kafka-versions.yaml@1.3.1` (the `metadata` field per version) and the 1.3.1
release-notes image digest table:

| Kafka | metadata default | Strimzi image tag | Image digest (sha256, abbreviated) | Role |
|---|---|---|---|---|
| 4.2.0 | 4.2-IV1 | `1.3.1-kafka-4.2.0` | `c2b26f91…` | supported, unused |
| 4.2.1 | 4.2-IV1 | `1.3.1-kafka-4.2.1` | `dee931ec…` | supported, unused |
| 4.2.2 | 4.2-IV1 | `1.3.1-kafka-4.2.2` | `e7ef32e7…` | supported, unused |
| 4.3.0 | 4.3-IV0 | `1.3.1-kafka-4.3.0` | `733ebf3c…` | supported, unused |
| 4.3.1 | 4.3-IV0 | `1.3.1-kafka-4.3.1` | `3d3bd432…` | **committed pin** |
| 4.3.2 | 4.3-IV0 | `1.3.1-kafka-4.3.2` | `9cea505e…` | **rehearsed target** (also the Strimzi 1.3.1 `default: true` version) |

Matrix rules (enforced by the drill):

1. A target version must appear in the LIVE operator map — never only in docs.
2. Upgrade one minor step at a time within a series; a cross-series jump needs a
   metadata-boundary plan (§5) — the automatic path refuses it.
3. The image is pinned by digest, never by a floating tag (operator README rule).
4. `metadataVersion` is a string in the CR (`"4.3-IV0"`) — YAML would otherwise
   parse `4.3` as a float (Strimzi procedure note).

### 0.3 Compatibility pairs

What the 2026-12-09 drill measured (§7) and what is governed by the pins:

| Surface | Paired with | Status |
|---|---|---|
| Broker ↔ broker, rolling | 4.3.1 → 4.3.2, same `metadataVersion` 4.3-IV0 | supported (Strimzi rolling update); measured §7 |
| CLI tools (Strimzi image, 4.3.1-line) | brokers 4.3.2 (mixed pair during the roll) | measured §7 (mid-roll acks=all ledger) |
| CLI tools (Strimzi image, 4.3.2-line) | brokers 4.3.2 | measured §7 (client-upgrade phase) |
| CLI tools (4.3.2-line) | brokers 4.3.1 (reverse mixed pair after rollback) | measured §7 (rollback ledger) |
| App client `kafka-clients 4.2.2` | brokers 4.3.x | older clients are accepted by newer brokers (Apache wire-protocol compatibility); the BOM pin governs the app — NOT exercised by this drill (CLI surfaces only) |

Minimum client version: the drill/CLI surface always matches the broker image
(the client pod runs the same pinned Strimzi image). For the app, the floor is the
BOM-pinned `kafka-clients` (4.2.2): it is older than the brokers, which Apache's
compatibility promise supports. There is no separate "minimum client" pin to
maintain beyond the BOM — do not bump `kafka-clients` independently of the
Spring Boot BOM (stack rule: no version overrides on top of the BOM without an ADR).

## 1. Upgrade order (official)

1. **Operator/CRDs first**, when the Strimzi version changes: `helm upgrade` with
   the new pinned chart version (`infra/kafka/operator/README.md` "Upgrade path").
   CRDs live in the chart's `crds/` directory and survive the upgrade
   (`helm.sh/resource-policy: keep`); wait for the operator Deployment Ready, then
   re-read the live `STRIMZI_KAFKA_IMAGES` map — the target Kafka version must be
   in it. Strimzi 1.3.1 release-notes deprecations to review at every operator
   bump: PKCS12 keystore generation is deprecated (the default flips in a future
   release — our drill truststore uses `ca.p12`; plan the migration before it does),
   Kaniko is removed (irrelevant — we build no Connect images).
2. **Kafka version + image** (phase 1): merge patch `spec.kafka.version` (+
   `spec.kafka.image` when digest-pinned, which is always here) and LEAVE
   `spec.kafka.metadataVersion` at the current value. Strimzi then performs the
   rolling update broker-by-broker (one dual-role pod at a time in the ha-test
   profile); it waits for replication health before removing each pod.
3. **`metadataVersion`** (phase 2): only when the target series needs a higher
   metadata version AND every broker already runs the new version. For a
   same-series pair (4.3.1 → 4.3.2, both default to 4.3-IV0) phase 2 is a verified
   no-op — the drill asserts `metadataVersion` is unchanged end-to-end.
4. **Client applications** (Strimzi procedure, last step): verify/upgrade client
   binaries after the brokers. For AgentFlow that means the BOM-pinned
   `kafka-clients` (outbox producer, inbox consumer, smoke tooling) — and the
   upstream health check: the broker metric
   `kafka.server:type=BrokerTopicMetrics,name={Produce|Fetch}MessageConversionsPerSec`
   must stay `0` (clients already on the latest message format).

Node pools/brokers need no separate action: `KafkaNodePool` CRs describe topology;
a version change rolls the pods through the StrimziPodSet. Never scale a pool down
during an upgrade window.

## 2. Pre-upgrade checks (maintenance-window entry gate)

Every item below is automated by the drill preflight (P1–P7) — run the script, not
the checklist, when rehearsing; keep the checklist for manual/ad-hoc upgrades:

- [ ] Node Ready; Kubernetes >= 1.32 (Strimzi 1.3.1 floor)
- [ ] Operator Deployment Ready (`strimzi-system/strimzi-cluster-operator`)
- [ ] Kafka CR Ready at the committed pins — and the pins are RECORDED
      (version, image digest, metadataVersion): they are the rollback target
- [ ] Target version present in the live `STRIMZI_KAFKA_IMAGES` map; the target
      image digest resolved and verified (`docker buildx imagetools inspect`)
- [ ] HA durability overlay in effect: `min.insync.replicas=2`,
      `unclean.leader.election.enable=false` (ha-test profile)
- [ ] Baseline committed surface recorded (topic/user CR counts) for the residue check
- [ ] Smoke gate green BEFORE starting: `bash scripts/k8s/kafka-smoke.sh`
- [ ] Release notes reviewed for deprecations/breaking changes (operator AND Kafka)
- [ ] No `spec.kafka.config` option in the CR that the target Kafka version
      rejects (Strimzi prerequisite — check the target version's config changes)
- [ ] No concurrent migration, recovery drill or schema change in flight; the
      outbox backlog is within its normal envelope

## 3. Procedure — Kafka minor version (rehearsed example: 4.3.1 → 4.3.2)

```bash
# 0. Record the committed pins — the rollback target (§2)
kubectl -n agentflow-kafka get kafka agentflow-kafka \
  -o jsonpath='{.spec.kafka.version}{"\n"}{.spec.kafka.image}{"\n"}{.spec.kafka.metadataVersion}{"\n"}'

# 1. Verify the target in the LIVE operator map + resolve/verify the digest (§0.2)
kubectl -n strimzi-system get deploy strimzi-cluster-operator \
  -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="STRIMZI_KAFKA_IMAGES")].value}'
docker buildx imagetools inspect quay.io/strimzi/kafka@sha256:9cea505e434a53cea40941d2c6e9aa5896792fe9c9380feb1d7adea3867a3a0b

# 2. Phase 1 — patch version+image ONLY (merge patch; metadataVersion untouched)
kubectl -n agentflow-kafka patch kafka agentflow-kafka --type merge \
  -p '{"spec":{"kafka":{"version":"4.3.2","image":"quay.io/strimzi/kafka@sha256:9cea505e434a53cea40941d2c6e9aa5896792fe9c9380feb1d7adea3867a3a0b"}}}'

# 3. Observe the rolling update (pod-by-pod; new uid + target image + Ready per pod)
kubectl -n agentflow-kafka get pods -l strimzi.io/cluster=agentflow-kafka \
  -o custom-columns='NAME:.metadata.name,UID:.metadata.uid,IMAGE:.spec.containers[0].image,READY:.status.containerStatuses[0].ready' -w

# 4. Mid-roll verification (from the drill client pod or any SCRAM/SASL client):
#    a) ISR >= min.insync.replicas on committed topics, zero leaderless partitions:
/opt/kafka/bin/kafka-topics.sh --bootstrap-server "$BOOTSTRAP" --describe \
  --command-config /tmp/drill.properties | grep -E 'Isr|Leader'
#    b) an acks=all produce batch is acknowledged DURING the roll window
#    c) consumer groups stay alive (describe shows members + committed offsets,
#       no fatal/auth errors in the client log)

# 5. Phase 2 (metadataVersion) — a verified no-op for this same-series pair:
kubectl -n agentflow-kafka get kafka agentflow-kafka \
  -o jsonpath='{.spec.kafka.metadataVersion}{" -> "}{.status.kafkaMetadataVersion}{"\n"}'
# expect: 4.3-IV0 -> 4.3-IV0 (unchanged)

# 6. Post-upgrade: the §4 checklist, then the smoke gate
bash scripts/k8s/kafka-smoke.sh
```

The scripted equivalent of everything above (plus the baseline ledger, the
stability observer and the rollback) is:

```bash
bash scripts/k8s/kafka-upgrade-drill.sh            # defaults: target 4.3.2
bash scripts/k8s/kafka-upgrade-drill.sh --help     # flags: --target-version, --target-image-digest, ...
```

The drill never touches the committed topics/users: it creates a dedicated scratch
surface (`agentflow.s15-51-upgrade-drill.v1` topic, drill user, client pod) and
deletes it in the exit trap plus an asserted cleanup in the finalize phase.

## 4. Post-upgrade verification (every item, never a subset)

- [ ] 3/3 broker pods replaced (each pod's uid changed), running the target image, Ready
- [ ] Kafka CR Ready; `status.kafkaVersion` = target; `status.kafkaMetadataVersion`
      unchanged for a same-series upgrade
- [ ] Committed topics: `min.insync.replicas` satisfied on every partition, zero
      leaderless partitions (`Leader: -1`)
- [ ] Smoke gate green AFTER the upgrade stage (`scripts/k8s/kafka-smoke.sh`, exit 0)
- [ ] Stability consumer group: no fatal/authentication errors, offsets advancing
      across the whole roll window
- [ ] Drill ledger on the mixed pair: produce `acks=all` rc=0, consume verify missing=0
- [ ] App side (when the app is deployed against the cluster): outbox relay flowing,
      no new DLQ entries, no lease/fencing anomalies (see kafka-operations.md)

## 5. Rollback and downgrade limits (official, honest)

**Supported — the automatic path.** A binary-only rollback WITHIN one metadata
series: 4.3.1 ↔ 4.3.2, both run `metadataVersion=4.3-IV0`, and there are no
metadata changes between the two versions. The Apache rule (4.3 upgrade page):
*"a downgrade is only possible if there are no metadata changes in the versions
between"* — `IBP_4_3_IV0(30, "4.3", "IV0", true)` carries `metadataChanges=true`,
i.e. the 4.2→4.3 boundary itself is one-way. Strimzi only ever attempts a SAFE
downgrade. The drill's rollback phase (R) re-applies the recorded pins with the
same merge patch and re-verifies (§4) — that is the rehearsed recovery.

**NOT supported — never attempt automatically:**

- Downgrading `metadataVersion` across a metadata boundary (4.3-IV0 → 4.2-IV1):
  Apache states cluster metadata downgrade is not supported once a version with
  metadata changes has been run (4.3.0+ introduced the 4.3 metadata changes).
- Any downgrade whose target `metadataVersion` is higher than what the older
  broker binaries can run — Strimzi's WARNING: *"You cannot downgrade Kafka if
  the metadataVersion for the new Kafka version is higher than the Kafka version
  you wish to downgrade to."*
- The drill enforces this with a guard (R1): if `spec.kafka.metadataVersion` or
  `status.kafkaMetadataVersion` drifted from the captured value, the automatic
  rollback REFUSES and points to this section (manual procedure only).

**Procedure — revert to the recorded pins:**

```bash
kubectl -n agentflow-kafka patch kafka agentflow-kafka --type merge \
  -p '{"spec":{"kafka":{"version":"4.3.1","image":"quay.io/strimzi/kafka@sha256:3d3bd43298d606299a2ede84ffe926606d8f1ef90f32982429e0a32a8e91d85a"}}}'
# then: observe the roll like §3 step 3, mid-roll probes like §3 step 4,
# and the full §4 checklist at the reverted pins.
```

**If a roll gets stuck:** the drill prints the exact manual patch-back command on
its timeout path. Do not delete broker pods manually — StrimziPodSet ownership and
the lease/fencing rules apply; wait for the operator or follow the recovery
runbook (S15-50) for a genuine failure.

**Data note:** a rollback loses no acknowledged data — RF=3, minISR=2 and unclean
leader election disabled mean every acknowledged record survives a broker loss
during the roll. The disaster surface (volume/cluster loss) is
[`kafka-recovery.md`](kafka-recovery.md), not this runbook.

## 6. Maintenance window

- **Same-series minor upgrade (the rehearsed shape):** a rolling change window,
  no downtime for `acks=all` producers with retries enabled (spring-kafka outbox
  producer) — mid-roll batches are acknowledged during the roll window (measured
  §7). Consumer groups rebalance per replaced pod; that is expected and bounded
  (the stability observer measures it).
- **kind/ha-test rehearsal envelope:** the end-to-end drill (preflight + baseline +
  upgrade + client upgrade + rollback + finalize, including three smoke-gate runs)
  completes within the timings recorded in §7.
- **Cross-series upgrade (metadata boundary, e.g. 4.2.x → 4.3.x):** a planned
  maintenance window — it changes `metadataVersion` (phase 2 is real), the
  automatic rollback disappears (§5), and the change needs: a backup/snapshot
  first, an explicit forward-fix-only rollback plan, and the release-notes/deprecation
  review of §2 step 8. Never schedule it as an ad-hoc change.

## 7. Measured — rehearsal 2026-12-09 (kind, ha-test profile)

Source of record: full runs of `scripts/k8s/kafka-upgrade-drill.sh` against the
committed `ha-test` stack (single-control-plane kind, Kubernetes v1.37.0,
Strimzi 1.3.1, 3 dual-role brokers, RF=3 / minISR=2 overlay). Committed pins at
rehearsal time: Kafka **4.3.1**, `metadataVersion=4.3-IV0`, image
`quay.io/strimzi/kafka@sha256:3d3bd432…`; target **4.3.2**, `sha256:9cea505e…`.
Numbers are transcribed from the drill logs — never estimated; elapsed times are
clock-independent.

**Run #1 (before the status-polling fix): 31 passed / 0 skipped / 2 failed.**

| Stage | Measured |
|---|---|
| Pre-flight P1–P7 | all PASS; smoke gate green before start (exit 0, 62s) |
| Baseline ledger (current tools ↔ current brokers) | produce `acks=all` rc=0 in 9,839ms; consume-verify 8/8, missing=0 (55s phase) |
| Stability observer | consumer group started, bounded 1800s, spans the whole run |
| Upgrade roll 4.3.1 → 4.3.2 | complete in **122s**; pods replaced at +81s / +122s / +122s; roll window observed (1 non-ready pod); mid-roll ISR(min)=**2**, leaderless=**0** |
| Mid-roll acks=all batch | rc=0 acknowledged INSIDE the roll window, 13,340ms |
| U4 mixed ledger (4.3.1-line tools ↔ 4.3.2 brokers) | rc=0, 9,766ms; consumed=22, missing=0 |
| U5b stability group across the roll | consumed_lines=23, fatal/auth errors=**0**, mid-roll markers seen=**6/6** |
| Upgrade smoke gate | exit 0 (55s) |
| Client upgrade (4.3.2-line tools ↔ 4.3.2 brokers) | client pod Ready on the target image; ledger rc=0, 9,553ms; consumed=30, missing=0 (90s phase) |
| Rollback roll 4.3.2 → 4.3.1 (supported, same series) | R1 guard PASS (metadataVersion unchanged); complete in **92s**; pods +54s / +55s / +92s; mid-roll ISR(min)=**3**, leaderless=**0**; mid-roll acks=all rc=0, 8,688ms |
| R5 reverse-mixed ledger (4.3.2-line tools ↔ 4.3.1 brokers) | rc=0, 7,890ms; consumed=44, missing=0 |
| Rollback smoke gate | exit 0 (55s); client pod restored to the committed image |
| Finalize | X1 health PASS (CR Ready, 3/3 pods Ready, minISR=3); X2 pins restored PASS; X3 zero residue PASS (17 topic CRs / 5 user CRs = baseline) |
| ISR overall | min observed=2 (upgrade window), violations(<minISR)=**0**, leaderless_max=**0** |
| Total wall time | ~14 minutes end-to-end (pre-flight → finalize, incl. three smoke-gate runs) |

The 2 Run #1 FAILs (`U3`/`R4`) are drill-script artifacts, not cluster findings:
`status.kafkaVersion` lags the pod roll by one operator reconcile — measured
seconds after the last pod was Ready on the target image the status still showed
the previous version (it flips moments later; verified live: 4.3.2 with
`observedGeneration` caught up). Fixed by polling the status in
`assert_post_roll` (bounded 120s) instead of sampling once.

**Run #2 (after the fix): 31 passed / 0 skipped / 0 failed, `DRILL_EXIT=0`** —
started from the exact state Run #1's rollback restored. Warm-image-cache
comparison with Run #1: upgrade roll **90s** (pods +52s/+58s/+90s;
upgrade-phase 134s total), mid-roll ISR(min)=**3** in BOTH windows,
violations=0, leaderless=0; mid-roll acks=all rc=0 in 9,391ms (upgrade) /
9,264ms (rollback); U4 mixed ledger rc=0 in 11,774ms, consumed=22, missing=0;
U5b consumed_lines=24, fatal/auth errors=0, mid-roll markers 6/6; client phase
85s (C2 ledger rc=0, 7,543ms, consumed=30, missing=0); rollback roll **77s**
(rollback-phase 127s); R5 reverse-mixed ledger rc=0, 7,769ms, consumed=44,
missing=0; smoke gates exit 0 (65s / 62s / 55s); finalize X1–X3 PASS (health,
pins restored, zero residue). ~14 minutes end-to-end. U3/R4 passed on the
polled status (4.3.2/4.3-IV0 and 4.3.1/4.3-IV0) — the Run #1 artifacts did not
recur.

**Re-runnability:** Run #2 started from the exact committed state Run #1's
rollback restored (X2/X3 verified) — the drill is safe to re-run by design.

**Honest notes.** (a) kind is a single node: replacement timings are warm-kind
observations (the target image is node-cached after Run #1 — Run #2 skips the
pull), an accounting envelope, never production guarantees. (b) ISR/leaderless
observations are sampled on a bounded probe cadence (~20s), not continuously.
(c) The drill-log timestamps of both runs carry a cosmetic format defect
discovered mid-rehearsal (`log_utc` dropped the month segment — the printed
month field was actually the day); fixed after the runs; elapsed times and all
assertions are unaffected. (d) The rehearsal covers the same-series pair only;
the cross-series shape (§6) was NOT run — its automatic rollback does not exist
by design.

## References

- Strimzi 1.3.1 — official upgrade procedure: `documentation/assemblies/upgrading`
  (module `proc-upgrade-kafka-kraft`), `kafka-versions.yaml@1.3.1` (supported
  versions + metadata defaults), Release 1.3.1 notes (Kubernetes floor, Kafka 4.3.2
  support, image digest table, deprecations)
- Apache Kafka 4.3 — `kafka.apache.org/43/getting-started/upgrade`: rolling-upgrade
  rules, `kafka-features.sh` finalization, the metadata-downgrade rule, Java floors
- Internal: `infra/kafka/operator/README.md` ("Upgrade path", "Compatibility"),
  `docs/architecture/kafka-kubernetes.md` (§3 version pinning), ADR-030 (Kafka on
  Kubernetes), `scripts/k8s/kafka-upgrade-drill.sh` (the rehearsal),
  `scripts/k8s/kafka-smoke.sh` (the promotion gate), `scripts/k8s/kafka-failure-drill.sh`
  and `scripts/k8s/kafka-recovery-drill.sh` (adjacent drills, S15-49/S15-50)