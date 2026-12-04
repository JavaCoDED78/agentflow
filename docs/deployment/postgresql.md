# PostgreSQL connectivity — API and workers (S15-30)

> **Status:** Accepted
> **Owner:** engineering
> **Task:** `S15-30` (P0)
> **Upstream reference:** `AGENTFLOW_ARCHITECTURE_AND_PLAN.md` (Sprint 15, `S15-30`) ·
> [`ADR-028`](../adr/ADR-028-postgresql-kubernetes.md) (CloudNativePG) ·
> [`ADR-029`](../adr/ADR-029-postgresql-bootstrap-roles-credentials.md) (bootstrap roles/credentials) ·
> [`postgresql-kubernetes.md`](../architecture/postgresql-kubernetes.md) ·
> [`database-configuration.md`](../architecture/database-configuration.md) ·
> [`bootstrap README`](../../infra/postgresql/bootstrap/README.md) ·
> `infra/helm/agentflow/` (S15-30 wiring) · `infra/postgresql/cluster/README.md`
> **Purpose:** the single reference for how the API and the workflow/ingestion workers connect to
> the CloudNativePG read-write Service — host/port/database, role credentials, TLS verification,
> the connection-pool budget, the liveness/readiness split and the reconnect contract.

---

## 1. What this owns

The three app roles — **api**, **workflow-worker**, **ingestion-worker** — are the only consumers
of the `agentflow` database in the Kubernetes profile. The PostgreSQL contract this task
establishes:

- JDBC host/port/database and the runtime role credential arrive via the **chart** (non-secret
  wiring in the ConfigMap) and the **runtime Secret** (password via `envFrom` — never in Git, never
  in the ConfigMap, never in a rendered manifest);
- the host is the CNPG **read-write Service DNS** (`<cluster>-rw`) — never Pod names, IP addresses
  or the primary Service name;
- the connection is **TLS-verified**: `sslmode=verify-full` against the operator-generated
  self-signed CA of the cluster;
- the Hikari pool limits are reconciled against PostgreSQL's `max_connections` and the total
  replica count (§4);
- the probes are split: a short DB outage removes the pod from rotation without restarting it —
  readiness only, never liveness (§5);
- only workloads in the release namespace may reach the cluster (§6).

The **migration Job** is a separate consumer of the same cluster (S15-10, wired by S15-31) —
it runs the same connection contract (read-write Service, verify-full TLS, one-shot pool)
against the migrator credential and is gated by the same release ordering (S15-31, landed).
This document covers the three long-running app roles; the Job's own ordering/credentials are
documented in the [helm README](../../infra/helm/README.md) and the [migration-job gate](../../scripts/check-cnpg-migration.sh).

---

## 2. The connection contract (chart → app)

The chart renders, per enabled postgresql block, from `infra/helm/agentflow/templates/configmap.yaml`:

| ConfigMap key | Value (local profile) | Source |
|---|---|---|
| `AGENTFLOW_DB_ENABLED` | `"true"` | `postgresql.enabled` |
| `AGENTFLOW_DB_HOST` | `agentflow-rw` (read-write Service, never Pod/IP) | `postgresql.host` (schema-enforced, required when enabled) |
| `AGENTFLOW_DB_PORT` | `5432` | `postgresql.port` |
| `AGENTFLOW_DB_NAME` | `agentflow` | `postgresql.name` |
| `AGENTFLOW_DB_USERNAME` | `agentflow_app` (the least-privilege role, ADR-029) | `postgresql.username` |
| `AGENTFLOW_DB_TLS_ENABLED` | `"true"` | `postgresql.tls.enabled` |
| `AGENTFLOW_DB_CA_CERT_PATH` | `/etc/agentflow/db-ca/ca.crt` | fixed by the chart (the mount path below) |

The app reads these through the kubernetes profile (`application-kubernetes.yml`):
`${AGENTFLOW_DB_ENABLED:false}`, `${AGENTFLOW_DB_HOST:}` / `port` / `name` / `username`, `${AGENTFLOW_DB_PASSWORD:}`
for the password (never committed, never in Git — `spring.datasource.password`, fail-loud when
missing) and `${AGENTFLOW_DB_TLS_ENABLED:true}` / `${AGENTFLOW_DB_CA_CERT_PATH:/etc/agentflow/db-ca/ca.crt}`.

**The password never rides in the ConfigMap.** It is delivered via `envFrom` per-role
`secretRefs` (`roles.<role>.secretRefs[]` — each role names its own Secret, never a shared one),
carrying the single key `AGENTFLOW_DB_PASSWORD`. In the local profile the secret is the
release-namespace mirror `agentflow-app-credentials` (provisioned by `scripts/bootstrap-roles.sh
--release-namespace <release>` — the CNPG-side Secret is the operator-consumed source of truth; the
mirror carries only the one key the app reads). A missing password fails boot loudly.

**The typed contract carries no credential field** (`AgentFlowProperties.Database`) — the URL
and the password are composed by `DatabaseConfiguration` at runtime; a missing host / name /
username / password fails startup with the exact missing-value message, never a silent fallback
to a local/embedded database.

**Bootstrap and rotation are not the connection contract.** `scripts/bootstrap-roles.sh`
creates (or reuses) the roles and the CNPG-side Secrets; it never writes the app's password into
Git, rendered manifests or logs. See [`docs/runbooks/postgresql-bootstrap.md`](../runbooks/postgresql-bootstrap.md).

---

## 3. TLS verification

The CNPG contract (ADR-028) is: plain HTTP is not a supported connection shape. The
kubernetes profile therefore:

- sets `AGENTFLOW_DB_TLS_ENABLED=true` (default in that profile; a deliberate plain-HTTP profile
  must set it to `false` explicitly — it is not a supported shape);
- mounts the operator-generated self-signed CA (`ca.crt`) read-only from the `caSecretRef` Secret
  (`agentflow-postgresql-ca-secret` by default) into every workload at
  `/etc/agentflow/db-ca`;
- renders the JDBC URL as `jdbc:postgresql://<host>:<port>/<name>?sslmode=verify-full&sslcert=<ca-path>`.

**`verify-full` semantics** (the Postgres driver): the server certificate is verified against the
CA **and** the hostname/FQDN is verified against the certificate's `CN`/`SAN`. An impostor
endpoint inside or outside the cluster fails the handshake — this is the property that makes the
trust boundary real, not a "trust everyone on the network" shape.

A dedicated cert-manager-managed server TLS (issuer, not self-signed) is a future hardening step,
never an ad-hoc override. The CA is the operator-generated self-signed CA of the cluster — it is
**created out of band by the operator and never written by the app**; the chart renders only the
Secret **name** (via `postgresql.tls.caSecretRef`) — never the certificate material.

---

## 4. The connection-pool budget

The defaults (base + kubernetes profiles):

| Knob | Default | Source |
|---|---|---|
| `pool.max-size` | `10` | `agentflow.database.pool.max-size` |
| `pool.min-idle` | `2` | `agentflow.database.pool.min-idle` |
| `pool.max-lifetime-seconds` | `1800` | `agentflow.database.pool.max-lifetime-seconds` |
| `pool.connection-timeout-seconds` | `30` | `agentflow.database.pool.connection-timeout-seconds` |
| `pool.validation-timeout-seconds` | `5` | `agentflow.database.pool.validation-timeout-seconds` |
| `connect-timeout-seconds` | `10` (kubernetes) / 5 (local) | `agentflow.database.connect-timeout-seconds` |

The budget against the cluster's `max_connections` (local profile: **100** — see
`infra/postgresql/cluster/cluster-local.yaml`) is the same formula the architecture doc records —
the pool size is reconciled with the max replica count, **not** raised in isolation:

```
total_app_connections = max_pool_size × (max API replicas + max workflow/ingestion replicas)
budget = total_app_connections
       + reserve for the migration job (1 × one-time pool — S15-31, enabled by the chart)
       + reserve for monitoring/operator (psql, admin sessions) — suggested 5–10
```

| Component | Default chart (3 roles × 1 replica) | Connections |
|---|---|---|
| API role | 1 × 10 | 10 |
| Workflow-worker role | 1 × 10 | 10 |
| Ingestion-worker role | 1 × 10 | 10 |
| **Total app** | 3 replicas | **30** |
| Migration job | ~1–2 (one-time, enabled in the chart) | ~1–2 |
| Monitoring + operator | psql / admin / ad-hoc | 5–10 |
| **Budget** | | **~46** (of 100) |

The shared architectural rule (see
[`database-configuration.md`](../architecture/database-configuration.md)): **if a deployment scales
beyond 3 replicas, the per-role pool must be re-derived before the rollout** — never raise
`pool.max-size` in isolation. `roles.*.replicaCount` is the input; the
`application-kubernetes.yml` pool block is the knob.

---

## 5. Liveness vs readiness (S15-30)

The two groups answer two different questions and are intentionally **not** the same probe:

| Group | What it proves | Probe (chart) |
|---|---|---|
| **liveness** | the process is up and making progress (availability state) | `/actuator/health/liveness` |
| **readiness** | the process is ready to serve — i.e. the database is reachable | `/actuator/health/readiness` |

**Liveness never depends on the database.** A short database outage must not restart the pod and
must not restart-loop it: the liveness group is the process-level availability state (declared in
the base profile as `availabilityState`), unchanged by this task.

**Readiness does depend on the database** — the `database` contributor (the
`DatabaseHealthIndicator` bean, created by `DatabaseConfiguration` whenever the database contract
is enabled) is registered into the readiness group at runtime by
`DatabaseReadinessGroupPostProcessor`: the base profile declares the readiness group with the
process-level `readinessState`; the post-processor adds the `database` contributor to it whenever
the database is enabled. A broken database moves the pod out of rotation (Kubernetes stops
routing traffic to it) without restarting it — the process stays up and the pod recovers as soon
as the database is back.

Verified by unit tests (no cluster required):
- `DatabaseReadinessGroupTest` — with the database pointed at a refused connection,
  `/health/readiness` reports DOWN while `/health/liveness` stays UP;
- the database contributor itself: `DatabaseHealthIndicatorTest`/`DatabaseHealthIndicator-*`
  — the indicator reports the exact DB failure (bounded, no stack trace / connection string in the
  status payload) when the database is unreachable.

Probes in the chart are wired to the health groups: startup/readiness/liveness → the
`probes` values block (httpGet against `/actuator/health/<group>`).

---

## 6. Reconnect and failure behavior

**After a primary switch or a pod restart:** the application connects through the read-write
Service DNS (`agentflow-rw`), which tracks the primary — no Pod IP, no primary-specific name.
The pool re-establishes its connections through the Service; stale pooled connections are
validated (bounded by `pool.validation-timeout-seconds`) and replaced (`pool.max-lifetime-seconds`).

**Failure semantics are bounded, never infinite:**
- a down database surfaces as a bounded connection failure (`connect-timeout-seconds` 10s,
  `pool.connection-timeout-seconds` 30s) — never a hung request or a crash-loop;
- the readiness probe fails (bounded by the probe's own `timeoutSeconds`), the pod leaves
  rotation — and when the database recovers, the pool re-establishes and readiness returns to UP;
- a rejected handshake (wrong/expired/impostor certificate) surfaces as a connection failure with
  a bounded timeout, never a silent plain-HTTP fallback.

**What is deliberately not claimed:** no end-to-end "exactly-once" connection semantics — a
healthy-looking process may still hold a stale connection until the pool validates it; the
readiness/probe split and the pool validation are the honest guarantees.

**Namespace access:** only the release namespace may reach the database — the chart's NetworkPolicy
records the `postgres` egress destination with `dependencies.postgres.namespace: agentflow-data`
(the data namespace denies ingress except the release namespace on port 5432). The network-policy
gate (`scripts/check-helm-network-policies.sh`, Gate 7) verifies the local overlay egress: the
app role reaches the read-write Service, not any other namespace or external endpoint.

---

## 7. Verification (live, the deployment-level drill)

The chart and code are verified statically (unit tests + gates); the cluster-level checks landed with
S15-34 (2026-12-04 — `bash scripts/recovery-restart.sh` / `recovery-failover.sh` / `recovery-restore.sh`; see
[`docs/testing/postgresql-kubernetes-recovery.md`](../testing/postgresql-kubernetes-recovery.md)):

1. **Authenticated query from API and worker** — a client pod in the release namespace (envFrom)
   runs `psql -h agentflow-rw -d agentflow` with the app credential → succeeds.
2. **Stop/recreate the PostgreSQL Pod** — readiness goes DOWN (traffic leaves rotation); the pod
   keeps running (no restart loop); once the database is back, readiness returns UP — no manual
   intervention.
3. **Unauthorized pod** — a client pod in a different namespace is denied by the NetworkPolicy
   (connection refused); a cross-tenant/cross-namespace client never reaches the server, and an
   impostor endpoint fails the TLS handshake.

The behavioral verification of the in-cluster contract (S15-34) landed 2026-12-04 — the restart,
failover and restore cluster-level contracts are verified live with measured RTO/RPO (see the recovery
doc); the live app-deploy drill (the actual API/Worker pods running the service, stop/recreate + reconnect)
remains unlanded.

---

## 8. Honest limits (not done, deliberately)

- **The migration Job is documented here, not re-validated here** — its wiring, ordering and
  lifecycle are S15-31's own contract (`infra/postgresql/bootstrap/` + the chart Job, gated
  by `scripts/check-cnpg-migration.sh`) and is landed (see the S15-31 devlog section).
- **Kubernetes readiness/liveness under live failover** — the S15-34 failover drill landed 2026-12-04
  (measured RTO on the scratch 3-instance Cluster — see the recovery doc); the readiness/liveness split
  and the pool behavior remain verified by unit tests, not by a live cutover (the app is not deployed
  on this cluster).
- **NetworkPolicy enforcement depends on the CNI** — the database-side ingress contract landed
  in S15-33 (`infra/postgresql/networkpolicy/` + `scripts/check-cnpg-network-policy.sh`); the
  render/self-test gate is the check, and live enforcement still depends on the CNI — on kind's
  `kindnet` the rules are applied and gate-checked but packet-level denial is not exercised. See
  `docs/runbooks/postgresql-security.md`. The Garage-side sidecar admission (WAL archiver in
  `agentflow-data` reaching Garage in `agentflow-local`) remains open — see
  `infra/postgresql/backup/README.md`.
- **The CA is the operator-generated self-signed one** — a cert-manager-issued server TLS is a
  future hardening step, never an ad-hoc override.
- **No credentials in Git** — the chart renders only secret **names**; the bootstrap script and the
  mirror never write values into Git, rendered manifests or logs.
