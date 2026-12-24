# `scripts/` — operational scripts

Small, reproducible scripts for local verification: smoke and health checks that
run the base stack from a clean checkout, dependency readiness checks and CI
helpers.

Scaffolded in **S01-03**. The smoke/health script is added in **S01-20**.

## `smoke-local.sh` (S01-20)

The Sprint 1 smoke test. Starts a Compose profile (default `core`), waits for
every service in that profile to become `healthy` through its compose healthcheck,
probes the Garage S3 endpoint from the Compose network (for profiles that run
Garage), prints a per-service summary and tears the stack down. Verify the base
stack from a clean checkout:

```bash
bash scripts/smoke-local.sh                       # core, then down
bash scripts/smoke-local.sh --profile full        # all services, then down
bash scripts/smoke-local.sh --keep                # leave the stack running
bash scripts/smoke-local.sh --help
```

Defaults to the `core` profile (PostgreSQL + pgvector, Redis, Garage) — the
minimum runtime stack. `messaging`/`full` need a one-time `KAFKA_CLUSTER_ID`,
which the local `infra/compose/.env` provides. The script exits non-zero when any
service does not become healthy, so it is a CI smoke gate.

For profiles that run Garage the gate additionally probes the S3 endpoint from the
Compose network: a probe container on the `agentflow` network (pinned
`alpine:3.21`, `busybox wget`) asks `garage:3900` and the probe passes only when
the API answers with an HTTP status line — anonymous root requests are expected
to be denied with `403 Forbidden` (the bucket is private, `S10-02`), so `403` is
the pass shape; a connection failure fails the gate. The probe is the `S01-15`
readiness contract: the in-container `/garage health` healthcheck proves the
cluster, this probe proves a Compose-network client can reach the S3 API. A real
S3 client (list/put/get, signing) is the `S10-03` / Sprint 7 deliverable, not
this smoke gate.

## `garage-provision-bucket.sh` (S10-02A)

The Garage bucket provisioning gate. Idempotently creates (or verifies) the
private object-storage bucket for a running compose stack — the provisioning
contract behind the `core` profile's `--default-bucket` convenience:

```bash
bash scripts/garage-provision-bucket.sh                      # default: agentflow-garage / agentflow
bash scripts/garage-provision-bucket.sh --container agentflow-garage --bucket agentflow
bash scripts/garage-provision-bucket.sh --help
```

It is the admin/provisioning path (`ADR-024` rule 5): it shells into the Garage
container over the container-local RPC (the RPC secret lives in the container)
and never sees or uses the app's runtime credential
(`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `..._SECRET_KEY`). The app reaches the
bucket only through its runtime key over the S3 API. Bucket/key creation, rotation
and policies are operator-driven, out of the app process.

Behaviour:

- bucket **absent** — it creates it, then re-verifies;
- bucket **present** — it changes nothing and re-verifies;
- either way it then asserts the bucket exists and that **website (public) access
  is off** — a public bucket is refused with a non-zero exit and a manual recovery
  note, never silently "fixed" or silently accepted;
- if provisioning fails partway (container down, cluster not healthy, RPC error,
  insufficient RPC privilege), it exits non-zero with a recovery note naming the
  next safe step — re-running it is always safe, and a partially created bucket is
  left alone for the operator to inspect (`docker exec agentflow-garage /garage
  bucket list` / `bucket info <name>`);
- repeated runs are safe (a no-op verify on a correctly configured bucket).

What it never does: enable website access, mint a public URL, create or modify S3
keys, or touch the runtime credential. The `GarageS3AdapterIT` suite proves the
same contract before any test runs (`verifyBucketPrivacy()`).

## `garage-provision-k8s.sh` (S15-23)

The Kubernetes storage provisioning gate — the admin/provisioning path for the
demo cluster's Garage. Idempotently ensures the private bucket and the **runtime
access key** the app's storage roles (api / workflow-worker / ingestion-worker)
read, and writes the runtime credentials into the runtime Secret:

```bash
bash scripts/garage-provision-k8s.sh                                          # defaults: agentflow-local / agentflow / agentflow-runtime
bash scripts/garage-provision-k8s.sh --namespace agentflow-local --bucket agentflow --key agentflow-runtime --secret agentflow-garage-runtime-secret
bash scripts/garage-provision-k8s.sh --new-key agentflow-runtime-2            # rotation: re-point the runtime Secret at a NEW key
bash scripts/garage-provision-k8s.sh --help
```

It is the admin/provisioning path (`ADR-024` rule 5): it shells into the Garage
StatefulSet pod over the container-local RPC (the RPC secret lives in the pod) and
never sees or uses the runtime credential beyond the Key ID (a public identifier).
The bucket + key are created with least privilege by construction:

- the bucket is private (website access refused if enabled — a public bucket is
  refused with a non-zero exit and a recovery note, never silently "fixed");
- the runtime key is granted `read` + `write` on the bucket only — never `--owner`
  (bucket configuration, website, quotas, deletion) and never `--create-bucket`;
  the script re-verifies the grant and removes drift instead of trusting the
  first grant;
- the runtime Secret (`agentflow-garage-runtime-secret`) is **distinct** from the
  demo bootstrap Secret (`agentflow-garage-secret`) — different Secret references,
  never the same object; the bootstrap key (admin-ish demo contract) is never
  reused as the runtime credential;
- every credential value is carried only by temp files (600, deleted at exit) and
  the `kubectl` stdin pipe — never on a command line, never printed, never in Git.

Behaviour:

- bucket **absent** — it creates it, then re-verifies;
- bucket **present** — it changes nothing and re-verifies the privacy and the
  key grant;
- key **absent** — it creates it, grants read+write, verifies, captures the secret
  (creation output is the only place it exists) and writes the runtime Secret by
  name-only reference;
- key **present** — it verifies the grant and never re-writes the Secret (the
  secret is only available at creation time and is never re-printed);
- `--new-key <name>` — rotation: creates/grants a NEW key under the given name,
  re-points the runtime Secret at it, and leaves the old key alone — the operator
  verifies the app with the new credentials and deletes the old key by hand (an
  interrupted rotation must never lock the app out of the bucket).

What it never does: enables website access, mints a public URL, deletes the old
runtime key, or touches anything outside the storage provisioning contract. The
runtime Secret is name-only everywhere in the app chart — no value ever rides in
values, ConfigMap, Git or logs.

## `kafka-provision-k8s.sh` (S15-44)

The Kafka client-wiring provisioning script — the release-namespace mirror path
for the Strimzi cluster's client credentials and trust material (the S15-29
mirror pattern, the same one `bootstrap-roles.sh` carries for the database
side). Idempotent: run it BEFORE the release deploy — the chart references the
mirrors as REQUIRED secretRefs when `kafka.enabled=true`, and a missing mirror
leaves the pod in `CreateContainerConfigError` (the fail-loud posture for a
persistent config error).

```bash
bash scripts/kafka-provision-k8s.sh                                   # defaults: agentflow-local / agentflow-kafka
bash scripts/kafka-provision-k8s.sh --namespace <release> --kafka-namespace agentflow-kafka
bash scripts/kafka-provision-k8s.sh --help
```

Three mirror surfaces (all name-only in the chart — values never ride in Git,
values, logs or traces, invariant 8):

1. **per runtime role** (api / workflow-worker / ingestion-worker):
   `<prefix>-<role>-credentials` ← the User Operator-generated KafkaUser Secret
   in the cluster namespace, the `sasl.jaas.config` key re-keyed to
   `AGENTFLOW_KAFKA_SASL_JAAS_CONFIG` (the source `password` key is NEVER
   mirrored — the app consumes the ready-made JAAS config);
2. **truststore**: `<truststore-secret>` ← the cluster CA Secret's `ca.p12`
   (the ready PKCS12 truststore built from the PUBLIC cluster CA — the S15-43
   distribution contract); the CA key pair is NEVER mirrored;
3. **truststore password**: `<truststore-password-secret>` ← the CA Secret's
   `ca.password` re-keyed to `AGENTFLOW_KAFKA_TRUSTSTORE_PASSWORD` (the
   integrity password of PUBLIC CA material — not a Kafka credential).

Security properties: no value is ever decoded (the base64 payload is copied
verbatim — rename only), never printed or carried on a command line (the
manifest goes to a 600 temp file, deleted at exit, applied via
`kubectl apply -f`); the verification phase reports Secret NAMES and KEY names
only. The operations and smoke identities are NOT mirrored — they are
operator-side surfaces, never app-runtime roles.

Rotation semantics — unlike the database mirror (which never overwrites), this
mirror FOLLOWS the source: the SCRAM credentials are re-derivable (deleting
the generated source Secret makes the User Operator regenerate it), so a
frozen mirror would silently lock the app out after a rotation. Same content →
untouched; drift → updated (the base64 payload compare — the value is never
decoded), completed by a rollout restart.

## `observability-clean-start-test.sh` (S13-20)

The observability clean-start test. Drops the observability stack's state volumes
(Grafana sqlite, Prometheus TSDB, Loki chunks/index, Tempo blocks), brings the
stack back up and verifies over the Grafana API that everything is re-provisioned
from Git — every datasource, dashboard and alert rule is present, read-only /
file-provenance, and a manual UI edit of a provisioned dashboard is refused:

```bash
bash scripts/observability-clean-start-test.sh
```

The expected surfaces are read from the Git files (`infra/observability/grafana/`),
never hardcoded, so a new dashboard/datasource/rule added to Git is automatically
checked. Exits non-zero on any failure. It wipes and recreates the named volumes
(`agentflow-observability`, `agentflow-prometheus`, `agentflow-loki`,
`agentflow-tempo`) — the dev/demo stack carries no durable data. See
[`infra/observability/README.md`](../infra/observability/README.md) for the S13-20
acceptance record.

## `smoke-shutdown.sh` (S15-03)

The container lifecycle test for the hardened runtime image — the SIGTERM /
graceful-shutdown gate for the `agentflow` image (`api` and `workflow-worker`
roles). It boots the built image, sends SIGTERM, and asserts a bounded, clean
exit:

```bash
bash scripts/smoke-shutdown.sh                     # build + test both roles
bash scripts/smoke-shutdown.sh --image agentflow:s15-03   # reuse an image
bash scripts/smoke-shutdown.sh --help
```

It runs the image exactly the way the runtime ships it (non-root user
`agentflow`, read-only rootfs plus the `/app/tmp` tmpfs, structured JSON logs on
stdout). For the **API role** it boots the default (DB-less) profile and asserts
the bounded exit + the graceful-shutdown path. For the **workflow-worker role** it
brings the compose `core` stack up only if it is not already running (and tears it
down only if it started it), boots the container against it with the worker poll
loop enabled and the loop draining within the bounded budget, and asserts the
same bounded clean exit. It is a **container-level probe**: the working set is
empty by construction (no tenant, no run), so the run-level durability half of
the `S07-13` contract — no infinite `RUNNING` state, no lost result — is proven
by the `WorkflowWorkerCrashRecoveryIT` suite and the shutdown unit tests, not by
this smoke test. Exits non-zero on any failure and removes every container it
created either way.

## `smoke-resources.sh` (S15-07)

The container resource-budget test for the hardened runtime image — the
per-role budget gate for the `agentflow` image (`api` and `workflow-worker`
roles). It proves the chart's declared budgets hold under Docker's own enforcement,
not just that they render.

```bash
bash scripts/smoke-resources.sh                        # build + test both roles
bash scripts/smoke-resources.sh --image agentflow:s15-07   # reuse an image
bash scripts/smoke-resources.sh --help
```

**What it proves.** The budgets are read from the **rendered chart** (`helm template`),
never restated in the script, so a values.yaml change cannot drift the probe away from
the deployment. It boots the **API role** (default DB-less profile) and the
**workflow-worker role** (local profile, compose `core` stack — PostgreSQL + Redis,
brought up only if not already running and torn down only if the script started it)
under their declared limits (`--cpus` / `--memory`), holds each container 20 s, samples
`docker stats` every 4 s, and asserts:

- the container is still running and was **never OOM-killed** during the hold (a restart
  loop or an OOM means the limit is too small),
- peak usage stays **below 90 % of the limit** (bounded heap + headroom),
- the bounded clean exit (SIGTERM → exit 0 or 143 within the grace period, the
  graceful-shutdown log path present).

It also asserts the image's container-aware heap pin (`-XX:MaxRAMPercentage=50.0`), so the
JVM sizes its heap from the container limit — not the host's — at runtime.

**Not run (honest).** The ingestion-worker role is verified at the render level only — it
needs the messaging profile to exercise; it is not smoke-run here. The held memory caps
are a single-sample bound, not an SLO — the per-role budgets are starting envelopes
(S15-07), re-tuned from real measurements once a live database-backed deployment exists. The image is built in the
normal way (`docker build -f infra/docker/Dockerfile .`) unless `--image` is passed.

## `smoke-probes.sh` (S15-08)

The container probe-robustness test for the hardened runtime image — the
startup/readiness/liveness gate for the `agentflow` image (`api` role). It proves the
probes survive a short provider outage, not just that they render.

```bash
bash scripts/smoke-probes.sh                        # build + test
bash scripts/smoke-probes.sh --image agentflow:s15-08   # reuse an image
bash scripts/smoke-probes.sh --help
```

**What it proves.** The probe paths are read from the **rendered chart** (`helm template`),
never restated in the script, so a values.yaml change cannot drift the probe away from the
deployment. It boots the **API role** (default DB-less profile) with Redis enabled and healthy on
the compose `agentflow` network — the redis service only, never the whole core profile — then
stops Redis for a bounded outage window and asserts:

- the startup/readiness/liveness paths stay `200` every sample (process-level, never provider-dependent),
- the bare `/actuator/health` aggregate reports the outage (`503` — the operator's "something is down" signal),
- the container stays up (never exits, never restarts) through every sample,
- once Redis is back, the aggregate returns `200` again (recovery).

**Not run (honest).** The probe paths come from the rendered chart, so the smoke proves the chart's
probes — not the full three-role deployment (the workers need the messaging profile to exercise).
The aggregate's `503` is a bounded single-sample bound, not an SLO; the outage window is short
(~12 s) by design. The image is built in the normal way (`docker build -f infra/docker/Dockerfile .`)
unless `--image` is passed. Redis is stopped and restarted in place — the script never deletes the
compose volume or data, and always restarts Redis + tears down whatever it started on exit.

## `check-helm-secrets.sh` (S15-09)

The secret-safe deployment gate — it proves no credential material reaches the chart's
render path. It is read-only over the repository except for its own temp directory
(deleted on exit).

```bash
bash scripts/check-helm-secrets.sh
```

Walks the acceptance criterion end to end:

1. `helm lint` (default + local overlay) — the schema rejects missing/extra/mistyped values keys;
2. Values files carry only name-only `secretRef` entries — no credential-shaped key or env value anywhere in `roles.*.secretRefs`;
3. The default rendered manifests carry name-only `envFrom` entries;
4. The packaged release artifact (`helm package` — which excludes the local overlay via `.helmignore`) is free of credential-shaped values;
5. `.env.example` is placeholders-only (`CHANGEME` / `<...>` / `${...}` shapes, the pinned `sha256` digest and the documented key names excepted);
6. Any tracked `.env` carries nothing (plain-text values are forbidden — the template uses key-names-only placeholders).

Fails at the first gate with a diagnostic, and the artifact + temp dir are deleted on exit.
The same gate runs in the CI `helm-secret-gate` job (`.github/workflows/security.yml`).

## `check-helm-ingress.sh` (S15-11)

The ingress-exposure gate — it proves infrastructure services never reach the external surface and only the API is published. It is read-only over the repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-helm-ingress.sh
```

Walks the acceptance criterion end to end:

1. `helm lint` (default + local overlay) — the schema validates the ingress block;
2. the default rendered manifests carry exactly **one** Ingress — one host (the placeholder API host), one path (`/`, Prefix), the backend Service and port are the API Service's (the api role's ClusterIP Service);
3. the rendered set carries exactly one **Service** (the API) and no worker Service, and no rendered document carries an infra-flavoured host (kafka / redis / postgres / garage / keycloak / admin / console / …);
4. the prod-like TLS render (`ingress.tls.enabled=true` + a secretRef) carries a `tls:` block with every host and the named Secret — and a render with `tls.enabled=true` but no `secretRef` fails loudly (the schema refuses it);
5. the local overlay renders **no Ingress at all** (the local kind cluster carries no ingress controller) while the API Service still renders;
6. a self-test proves the gate fails on a tampered render carrying a second host (a planted Keycloak admin host) — a gate that cannot fail is not a gate.

The Keycloak token endpoint is the one documented exception to "only the API": it is reached through a documented `kubectl port-forward` (local demo) or a separate ingress host owned by the Keycloak chart (S15-21, `infra/helm/keycloak`) — never this chart's Ingress. The admin console is never published by any profile, in any chart.

## `check-helm-service-accounts.sh` (S15-12)

The least-privilege ServiceAccount policy gate — it proves one least-privilege SA per role (never shared, never cluster-admin), token never auto-mounted, and zero RBAC in the render. It is read-only over the repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-helm-service-accounts.sh
```

Walks the acceptance criterion end to end:

1. `helm lint` (default + local overlay) — the schema validates the `serviceAccount` block (no `name` override — names are derived per role);
2. the default rendered manifests carry **one SA per enabled role** (api / workflow-worker / ingestion-worker) plus the **migrations** SA, each carrying `automountServiceAccountToken: false` and a matching `app.kubernetes.io/role` label;
3. each Deployment references **its own** role SA (`<fullname>-<role>`) and the migration Job references its own (`<fullname>-migrations`) — no workload ever references a shared or another role's SA; every pod spec carries `automountServiceAccountToken: false`;
4. the rendered set carries **zero RBAC** — no `Role` / `ClusterRole` / `RoleBinding` / `ClusterRoleBinding` and no `cluster-admin` anywhere — and no pod references the bare pre-S15-12 shared SA;
5. the local overlay renders the four SAs (the three roles + the migrations Job — the overlay enables the Job) and exactly one `kind: Job`;
6. a self-test proves the gate fails on a planted `ClusterRoleBinding` document and on a planted `automountServiceAccountToken: true` in a Deployment — a gate that cannot fail is not a gate.

The chart never renders RBAC at all: the app holds no Kubernetes API token, it never runs under the cluster-admin identity, and the SA token is never auto-mounted (the render is hard-coded `automountServiceAccountToken: false` — no knob). `serviceAccount.create: false` is the only switch — the chart then renders no SA manifests and the workloads reference pre-created external SAs.

## `check-helm-network-policies.sh` (S15-13)

The network-restriction gate — it proves every workload is network-restricted (deny-all ingress, bounded namespace+port egress, no ipBlock/host/external), the API is the one workload that may declare ingress, and the local overlay stays deny-all. It is read-only over the repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-helm-network-policies.sh
```

Walks the acceptance criterion end to end:

1. `helm lint` (default + local overlay) — the schema validates the `networkPolicy` block (the allowedFrom ingress rule only on the API);
2. the schema refuses a half-declared `allowedFrom` (namespaceSelector without podSelector), an out-of-range egress port (70000) and an unknown key inside `networkPolicy` — a gate that cannot fail is not a gate;
3. the default rendered manifests carry exactly **one NetworkPolicy per enabled workload** (api / workflow-worker / ingestion-worker) plus the **migrations** Job policy — each carrying `policyTypes: [Ingress, Egress]`, a podSelector matching its own role, and the CoreDNS egress rule;
4. the default render carries **no ingress rule anywhere** — the default profile is fail-closed;
5. every egress rule is **namespace+port only** — `to:` entries carry only `namespaceSelector` with `kubernetes.io/metadata.name` in `{kube-system, <release namespace>}`; `ports:` rules carry only the declared ports (53 / 5432 / 6379 / 8080 / 9093 / 3900 — 9093 is the Kafka cluster's internal `tls` listener, S15-44); the gate rejects `ipBlock`, `0.0.0.0/0`, `hostNetwork` or `external` anywhere in the render, and per-role drift — the API carries the full default set (postgres/redis/Kafka/Keycloak), the workers carry no Keycloak, the Job carries only postgres;
6. a prod-like render (`networkPolicy.ingress.allowedFrom` set on the api role) carries **exactly one** ingress rule — from the declared identity at the service port — and the workers stay deny-all;
7. the local overlay renders policy-free **ingress** (deny-all) with four role policies (the three roles + the migrations Job — the overlay enables it);
8. self-tests prove the gate fails on a planted `ipBlock` egress rule and a planted worker ingress rule — a gate that cannot fail is not a gate.

Every NetworkPolicy the chart renders is fail-closed by construction: `policyTypes: [Ingress, Egress]` on every workload, no ingress rule by default, and the egress rules are additive on top of the default set — `networkPolicy.egress.destinations` is the only knob, declaring extra in-namespace destinations (e.g. an internal S3 endpoint), never a CIDR or a host.

## `check-argocd-gitops.sh` (S15-14)

The GitOps gate — it proves the Argo CD manifests carry the desired state from Git, pinned versions, the least-privilege boundary and the sync-safety contract. It is read-only over the repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-argocd-gitops.sh
```

Walks the acceptance criterion end to end:

1. `helm lint` + `helm template` (default + local overlay) — the manifest-selectable chart is still clean;
2. manifest shape — both manifests parse as YAML, carry `argoproj.io/v1alpha1`, the right kinds, the name/namespace pairing, and the Application references the AppProject;
3. source pinning — the canonical repo URL, a full 40-hex `targetRevision` that must resolve in the repo (`git cat-file -t`), `path: infra/helm/agentflow`, `releaseName: agentflow` (keeps the rendered resource names), `valueFiles: [values-local.yaml]` (the local environment, selected in the Application), destination in-cluster + `agentflow-local`;
4. sync safety — `automated.enabled` + `selfHeal` on, `prune` **explicitly** `false` (never auto-delete resources), `allowEmpty` `false`, and the only sync option `CreateNamespace=true`;
5. whitelist — the AppProject's `namespaceResourceWhitelist` covers every kind the chart renders in both overlays and every whitelisted kind is in the stateless allowlist (ConfigMap / ServiceAccount / Service / Deployment / Job / Ingress / NetworkPolicy) — no StatefulSet, no PVC, no RBAC, no Secret;
6. version pins — `infra/argocd/README.md` pins Argo CD `v3.6.4` and Helm `4.3.2` (the render line Argo CD 3.5+/3.6.x uses), the install command references the pinned tag, and `.github/workflows/security.yml` carries `HELM_VERSION: "4.3.2"`;
7. secrets hygiene — no credential-like key and no PEM material anywhere in the manifests;
8. self-tests prove the gate fails on a planted `prune: true`, a planted `targetRevision: main` and a planted `PersistentVolumeClaim` in the whitelist — a gate that cannot fail is not a gate.

The same gate runs in the CI `argocd-gitops-gate` job (`.github/workflows/security.yml`).

## `kind-cluster.sh` (S15-04)

The local kind cluster setup/teardown gate. Creates (or reuses) the single-node,
digest-pinned `agentflow-local` cluster — Kubernetes 1.37.0, `kindest/node:v1.37.0`
— from `infra/kind/kind-config.yaml`, waits for the node to become `Ready`, and
deletes it again:

```bash
bash scripts/kind-cluster.sh up       # create the cluster and wait for the node to be Ready
bash scripts/kind-cluster.sh status   # print the cluster list and nodes
bash scripts/kind-cluster.sh down     # delete the cluster (idempotent)
```

`up` is idempotent (existing cluster left untouched, exit 0), `down` is idempotent
(missing cluster exit 0), `status` prints the cluster list and nodes without
changing anything. The script fails loudly with a recovery note when a required
tool is missing (`kind` v0.33.0 and `kubectl` must be on PATH, `docker` reachable)
or the node does not become Ready. The kind node is a plain Docker container with
no hard resource cap — the host must provide at least ~2 vCPU and ~4 GiB of free
RAM (see `README.md` §4); the app pod budgets are `S15-07`. The cluster is local-
only and carries **no ingress controller** — the local overlay renders no Ingress
(`S15-11`); the API is published through ingress only in a prod-like profile. No extra
worker nodes — the API and workers deploy from the one application image (`S15-06`). `kind` is not bundled; install
the pinned binary once (see `README.md`). If the cluster fails to come up with an
unhealthy-kubelet error, Docker Desktop exposes cgroup v1 — the remedy is the
`cgroup v2` WSL2 kernel command line in `README.md` §4. Requires a host where the
Docker daemon reports `Cgroup Version: 2`.

## `smoke-k8s.sh` (S15-17)

The live Kubernetes release smoke gate — the last check before a release is allowed
to proceed. It proves a deployed release actually works, and blocks the release with
diagnostics when it does not. It needs a deployed release (a kind/local cluster —
`scripts/kind-cluster.sh up`, then the Helm install — or a prod-like cluster), and
`kubectl` + `helm` + `curl` on PATH.

```bash
bash scripts/smoke-k8s.sh                                   # release=agentflow, namespace=agentflow-local
bash scripts/smoke-k8s.sh --namespace agentflow-prod --release agentflow
bash scripts/smoke-k8s.sh --token $AGENTFLOW_SMOKE_TOKEN --workflow $AGENTFLOW_SMOKE_WORKFLOW_ID
bash scripts/smoke-k8s.sh --acquire-token                   # fetch the m2m token from the in-cluster Keycloak first
bash scripts/smoke-k8s.sh --help
```

`--acquire-token` fetches the machine-to-machine token from the in-cluster Keycloak
(via `scripts/get-service-token.sh`) before any check — `AGENTFLOW_SERVICE_CLIENT_SECRET`
comes from the environment (never from kubectl, never from Git). The token is never
printed; the run header reports only "present"/"absent".

Walks the acceptance criterion end to end:

1. the release exists and is deployed (`helm status`);
2. **every role Deployment is Ready** (`kubectl rollout status`, bounded by `--timeout`) — this is the discriminator: a deployment that is not ready within the timeout is a **failed release**, and the service/pod-level checks for that role are skipped, never fake-passed (a stale ReplicaSet may still be serving — helm does not roll a revision back by itself);
3. the **API serves the process-level probes** (readiness and liveness → 200, via a bounded port-forward);
4. the **API answers through the secured chain** (`401` unauthenticated);
5. every **worker pod is up and past the application startup marker** (`Started AgentflowApplication` in the logs, `poll loop started` when present);
6. a **migration Job** (when the release carries one) completed (`kubectl wait --for=condition=complete`; absent → SKIP — reported, never faked);
7. **DB access** — only with a bearer token: the authenticated `GET /api/v1/workflows` answers 200 (skipped honestly when `AGENTFLOW_SMOKE_TOKEN` is absent);
8. a **simple deterministic workflow** — only with a bearer token and a pinned workflow id: create (202) → drive to a terminal state within a bounded budget → end SUCCEEDED (skipped honestly when `AGENTFLOW_SMOKE_TOKEN` / `AGENTFLOW_SMOKE_WORKFLOW_ID` is absent).

On any failure the script prints the failing workload's pod logs (current and
`--previous`), pod state and namespace events, and exits 1. `--token` / `--workflow`
read `AGENTFLOW_SMOKE_TOKEN` / `AGENTFLOW_SMOKE_WORKFLOW_ID` from the environment; the
token value is never printed (the run header reports only "present"/"absent").

**Not run (honest).** This gate is not a CI job — the release pipeline does not exist
in this repository yet, so the script is the deliverable and a CI wiring is a follow-up
(the local demo cluster — no database, no broker by design — reports the DB access and
deterministic-workflow checks as SKIP). The migration Job's `kubectl wait` path is
exercised against a release that carries a Job (both the default overlay and the local
overlay, which enables it since S15-31); a release that carries no Job reports SKIP,
never faked. No resource-envelope re-tune — the budgets stay as rendered.

## `get-service-token.sh` (S15-21)

Fetch a machine-to-machine access token from the in-cluster Keycloak — the smoke
job's identity (`agentflow-service`, confidential service-account client,
`aud=agentflow-api`). It is the **only** token source for the smoke gate: it
port-forwards the Keycloak Service, posts the `client_credentials` grant with the
m2m secret from the environment (`AGENTFLOW_SERVICE_CLIENT_SECRET` — never from
kubectl, never from Git), decodes the token's `iss`/`aud` to the stderr log, and
prints the token to stdout for the caller to capture. The secret is never printed,
never echoed, never logged.

```bash
bash scripts/get-service-token.sh [--namespace agentflow-local] [--release agentflow-keycloak] [--realm agentflow] [--port 18443] [--timeout 90]
```

Exit 0 — token on stdout. Exit 1 — a check failed (bad input, port-forward timeout,
token endpoint error). Exit 2 — usage error or a missing tool.

## `check-helm-keycloak.sh` (S15-21)

The demo-cluster Keycloak chart gate — lint plus schema negatives plus the default
render plus the prod-like escape hatch, with self-tests. It is read-only over the
repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-helm-keycloak.sh
```

The gate verifies: `helm lint` (chart + values schema); schema negatives (out-of-range
port, hostname without a scheme, missing required `secretRef.name`, unknown key — all
refused); the default render (one ConfigMap realm **byte-identical** to the canonical
`infra/compose/keycloak/realm-agentflow.json`, one Service ClusterIP, one Deployment
non-root pinned image with an emptyDir-only data mount, one ServiceAccount with no
auto-mounted token, one NetworkPolicy ingress from the API role only); no credential
material in the render or the chart; **no external exposure** (no Ingress /
LoadBalancer / NodePort / TLS / admin-console path); and self-tests proving the gate
fails on planted external exposure, planted credential material and a planted
admin-console Ingress — a gate that cannot fail is not a gate.

## `check-helm-redis.sh` (S15-20)

The demo-cluster Redis chart gate — lint, schema negatives, the rendered shape,
no credential material, no external exposure, and two self-tests proving the gate
is fail-capable.

```bash
bash scripts/check-helm-redis.sh
```

The gate verifies: `helm lint`; schema negatives (out-of-range port, secret-bearing
unknown key inside `secretRef`, missing required key — refused); the rendered shape
(one Service ClusterIP, one Deployment with 1 replica, non-root uid 999, read-only
rootfs, drop ALL, Secret-mounted `redis.conf` mode 0640, tcpSocket probes); no
credential material in the render or the chart; no external exposure (no Ingress /
LoadBalancer / NodePort / TLS / cert-manager); and a planted LoadBalancer Service
and a planted credential material must each be rejected by the gate.

## `check-helm-garage.sh` (S15-22)

The demo-cluster Garage chart gate — lint, schema negatives, the rendered shape,
no credential material, no external exposure, and self-tests proving the gate is
fail-capable.

```bash
bash scripts/check-helm-garage.sh
```

The gate verifies: `helm lint` (chart + values schema); schema negatives (out-of-range
port, secret-bearing unknown key inside `secretRef`, missing required key — refused);
the default render (one StatefulSet with 1 replica, meta+data volumeClaimTemplates
1Gi/5Gi, pinned image digest `dxflrs/garage@sha256:9c96...`, `--single-node --default-bucket`
`command: ["/garage"]` args, non-root uid 999, read-only rootfs, drop ALL,
`checksum/config` annotation, startup/readiness/liveness probes via `/garage health`,
`envFrom` with `optional: false` and a Secret referenced by **name only**, one
Service ClusterIP on 3900, one ServiceAccount with no auto-mounted token, one ConfigMap
with no `rpc_secret`/`[admin]` section, one NetworkPolicy ingress-only from the
API/worker roles on 3900 with deny-all egress); no credential material in the render
or the chart; **no external exposure** (no Ingress / LoadBalancer / NodePort / TLS /
cert-manager / admin API — the admin API is not bound by construction); and self-tests
proving the gate fails on planted external exposure and planted credential material —
a gate that cannot fail is not a gate.

## `check-cnpg-operator.sh` (S15-26)

The CloudNativePG operator gate — the acceptance check for S15-26 (the operator
installed in Kubernetes). It is read-only over the repository except for its own
temp directory (deleted on exit).

```bash
bash scripts/check-cnpg-operator.sh
```

The gate verifies: `helm lint` + `helm template` of the pinned chart
(`cnpg/cloudnative-pg` 0.29.2, appVersion 1.30.2) with the version-controlled values;
pin consistency (the pulled chart reports the pinned version and appVersion); the
render shape (exactly one Deployment — pinned image, 1 replica, bounded resources
100m/256Mi requests + 500m/512Mi limits, non-root, read-only rootfs, drop-ALL —
one ClusterIP Service on port 443, one ServiceAccount, 3 ClusterRoles + 1
ClusterRoleBinding with no admin aggregation, 11 CRDs including
`clusters.postgresql.cnpg.io`, exactly 2 fail-closed webhook configurations with
`failurePolicy: Fail`); no forbidden material (no Ingress / StatefulSet / PVC /
Secret / LoadBalancer / NodePort / hostNetwork / cert-manager, no credential
material in the ConfigMap bodies); and self-tests proving the gate fails on a
planted `LoadBalancer` (external exposure) and planted credential material
(a `Secret` + private key). It is the local S15-26 acceptance check; see
`infra/postgresql/operator/README.md` for the install/verify contract.

## `bootstrap-roles.sh` (S15-29)

The database bootstrap — roles, credentials, grants. Makes the declarative
`infra/postgresql/bootstrap/` resources effective and verifiable, idempotently.

```bash
bash scripts/bootstrap-roles.sh
bash scripts/bootstrap-roles.sh --namespace agentflow-data --cluster agentflow
bash scripts/bootstrap-roles.sh --skip-verify    # provision without the behavioral probe
```

Creates the two role Secrets (`agentflow-migrator-credentials` /
`agentflow-app-credentials` — `kubernetes.io/basic-auth`, `cnpg.io/reload: "true"`) when
missing (a fresh random password, never printed, never in Git); leaves existing Secrets
untouched (the Secret is the source of truth). Applies the three manifests (database +
two roles), polls the operator for the roles with the expected attributes (login, no
superuser/createdb/createrole), applies `grants.sql` in-pod (schema `USAGE + CREATE` for
the migrator, `USAGE` for the app, existing-table DML, default privileges for future
tables/sequences), and behaviorally verifies: migrator DDL succeeds, the app's DML succeeds,
the app's DDL/superuser/cross-role access is denied. The app credential is never on the command
line — the behavioral probe pod reads only its own Secret via `envFrom`.

With `--release-namespace NS` (S15-31) the script also mirrors the three release-namespace
Secrets into the release namespace — `agentflow-app-credentials` (runtime),
`agentflow-migrator-credentials` (the Flyway Job) and `agentflow-postgresql-ca-secret` (the
operator-generated CA the Job mounts for `verify-full` TLS). The CNPG-side Secret is the
operator-consumed source of truth; the mirror is created only when missing (never
overwritten), never printed, never written into Git. See
`infra/postgresql/bootstrap/README.md` for the manifest contract and the rotation runbook
`docs/runbooks/postgresql-bootstrap.md`.

## `check-cnpg-bootstrap.sh` (S15-29)

The read-only bootstrap acceptance gate — no cluster access, no changes.

```bash
bash scripts/check-cnpg-bootstrap.sh
```

Four gates, fail-closed:
1. **Manifest shape** — the three manifests carry the documented shape: a `Database` for
   `agentflow` (owner `agentflow`, `vector` extension, reclaim `retain`), two `DatabaseRole`s
   (login, no superuser/createdb/createrole, `databaseRoleReclaimPolicy: retain`, passwordSecret
   references exactly the documented Secret names) and scoped `grants.sql` (never `GRANT ALL`).
2. **No credential material** — no password/token/key literals, no private-key shapes, no
   API-key shapes anywhere in `infra/postgresql/bootstrap/` or the bootstrap script.
3. **Script hygiene** — the bootstrap never puts a password on argv or in a command line
   (PGPASSWORD only in the environment).
4. **Self-tests** — planted tampering (a private-key literal, a `GRANT ALL`, a `superuser: true`
   role) must be rejected.

It is the local S15-29 acceptance check, wired as the `cnpg-bootstrap-gate` job in
`.github/workflows/security.yml` — it does not apply anything to the cluster (that is the
operator's job, run by `scripts/bootstrap-roles.sh`).

## `check-cnpg-migration.sh` (S15-31)

The read-only migration-Job acceptance gate — no cluster access beyond the render, no changes.

```bash
bash scripts/check-cnpg-migration.sh
```

Four gates, fail-closed:
1. **Schema + render gates** — `helm lint` (default + local overlay — the values schema
   validates the `migrations` block, no credential values anywhere) and `helm template`
   both renders carry the Job.
2. **Rendered Job contract** — the Job is the self-sufficient release step:
   `pre-install,pre-upgrade` hook (`hook-weight: "-10"`), `hook-delete-policy:
   before-hook-creation`, bounded (`backoffLimit` / `activeDeadlineSeconds` /
   `ttlSecondsAfterFinished`), the app image with the in-repo `FlywayMigrate` entry point,
   the read-only CA mount, the read-only tmpfs mount, the 10001 non-root contract. The
   envFrom carries **only** the `migrations.secretRef` (name only, never a value) — the
   Job never renders an app ConfigMap (it is not guaranteed to exist at pre-install time).
3. **Local overlay wiring** — the local overlay enables the Job (`migrations.enabled: true`)
   plus the `agentflow-migrator-credentials` secretRef (`optional: false`), the read-write Service
   host, the `AGENTFLOW_DB_TLS_VERIFY_FULL=true` verification, the CA mount and the
   `agentflow-data` postgres egress destination.
4. **Self-test** — planted tampering must FAIL (the same predicate Gate 1 uses, replayed
   on a mutated Job): a hook narrowed to `pre-install` only, a rendered `ca.key`, the
   migrator secretRef renamed to the app credential. A gate that cannot fail is not a gate.

It is the local S15-31 acceptance check, wired as the `cnpg-migration-gate` job in
`.github/workflows/security.yml` — it never applies anything to the cluster. The migration
actually runs in the release (`pre-install`/`pre-upgrade` hook), and the release deploy is
the live proof.

## `check-cnpg-network-policy.sh` (S15-33)

The read-only PostgreSQL NetworkPolicy acceptance gate — no cluster access, no changes.

```bash
bash scripts/check-cnpg-network-policy.sh
```

Four gates, fail-closed:
1. **Shape** — `infra/postgresql/networkpolicy/networkpolicy.yaml` is a
   `networking.k8s.io/v1` NetworkPolicy in the `agentflow-data` namespace, selecting the
   CNPG pods (`cnpg.io/cluster: agentflow`), carrying `policyTypes: [Ingress]` only (no
   egress rule — the WAL archiver plugin needs egress).
2. **Bounded ingress** — every rule admits exactly one (namespaceSelector + podSelector)
   identity: the release namespace (`agentflow-local`) with the chart identity
   (`app.kubernetes.io/name` + `app.kubernetes.io/instance`) and role
   {`api`, `workflow-worker`, `ingestion-worker`, `migrations`} on port 5432, or the
   documented `monitoring` namespace with the Prometheus scrape identity on port 9187.
   No ipBlock, no host, no CIDR, no external namespace, no wildcard selector, no port
   outside {5432, 9187}.
3. **Credential scan** — no password/private-key/API-key shapes anywhere in
   `infra/postgresql/networkpolicy/`.
4. **Self-test** — planted tampering (an ipBlock rule, a wildcard rule, an external
   namespace) must ALL be rejected. A gate that cannot fail is not a gate.

It is the local S15-33 acceptance check, wired as the `cnpg-network-policy-gate` job in
`.github/workflows/security.yml` — it never applies anything to the cluster (the manifest
is applied via `kubectl apply -f`, not by the gate).

## `check-strimzi-operator.sh` (S15-36)

The Strimzi Kafka operator gate — the acceptance check for S15-36 (the operator
installed in Kubernetes). It is read-only over the repository except for its own
temp directory (deleted on exit).

```bash
bash scripts/check-strimzi-operator.sh
```

The gate verifies: `helm lint` + `helm template` of the pinned chart
(`strimzi/strimzi-kafka-operator` 1.3.1, appVersion 1.3.1) with the
version-controlled values; pin consistency (the pulled chart reports the pinned
version and appVersion); the render shape (exactly one Deployment — pinned image
`quay.io/strimzi/operator:1.3.1`, 1 replica, bounded resources 200m/384Mi
requests + 1000m/384Mi limits, non-root, read-only rootfs, drop-ALL,
`automountServiceAccountToken: false`, `STRIMZI_NAMESPACE` =
`agentflow-kafka,strimzi-system` (watch scope + release namespace — never `*`),
leader election enabled — one ServiceAccount, one ConfigMap (log4j2 only, no
secrets), 7 ClusterRoles + 3 ClusterRoleBindings + 7 RoleBindings with no admin
aggregation and no `cluster-admin` reference, 10 v1-only CRDs incl.
`kafkas.kafka.strimzi.io` / `kafkanodepools` / `kafkatopics` / `kafkausers`);
no forbidden material (no Service / Ingress / LoadBalancer / NodePort /
hostNetwork / StatefulSet / PVC / Secret / Job / DaemonSet / PDB / NetworkPolicy
in the render, no credential material); the GitOps manifest checks (chart pinned
1.3.1, values pinned to an existing repo SHA, `prune: false` explicit,
`allowEmpty: false`, the project scoped to `strimzi-system` + `agentflow-kafka`
only — the app namespace is never a destination; the GitOps manifests live with
the other Argo CD applications under `infra/argocd/` — moved out of
`infra/kafka/operator/` in S15-52); and five self-tests proving the
gate fails on a planted `LoadBalancer` Service (external exposure), planted
credential material (a `Secret` + private key), a planted `cluster-admin`
ClusterRoleBinding, a planted `prune: true` and a planted app-namespace project
destination. It is the local S15-36 acceptance check; see
`infra/kafka/operator/README.md` for the install/verify contract. The same gate
runs in the CI `strimzi-operator-gate` job (`.github/workflows/security.yml`).

## `check-kafka-node-pools.sh` (S15-37)

The Kafka node pools gate — the acceptance check for S15-37 (the KRaft topology
and `KafkaNodePool` profiles). It is read-only over the repository except for
its own temp directory (deleted on exit).

```bash
bash scripts/check-kafka-node-pools.sh
```

The gate verifies: the `agentflow-kafka` namespace manifest (dedicated
namespace, never the app namespace); every committed pool document is a
`kafka.strimzi.io/v1` `KafkaNodePool` carrying the `strimzi.io/cluster:
agentflow-kafka` association label and its `agentflow.io/profile` label;
explicit `roles` within `{controller, broker}`; the profile contracts —
`local` is exactly one dual-role node (explicitly non-HA, quorum 1, no
anti-affinity so the single-node kind cluster can schedule it), `ha-test` is
three dual-role nodes (quorum 3, majority 2, tolerates one failure),
`prod-like` is a dedicated controller pool (3 voters) + broker pool (>=3) with
hard per-node anti-affinity and zone topology spread on every pool, selectors
matching the pool's own pod label; an odd controller-voter count in every
profile; jbod storage with `persistent-claim` volumes, `deleteClaim: false`
explicitly pinned on every volume and exactly one `kraftMetadata: shared`
volume; the kind profiles pin `class: standard`; bounded resources and a JVM
heap on every pool; no ZooKeeper, no external exposure (Service / Ingress /
LoadBalancer / NodePort / hostNetwork), no credential material, no v1beta; and
five self-tests proving the gate fails on a planted `deleteClaim: true`, a
planted label removal, a planted `zookeeper` role, a planted anti-affinity
downgrade and a planted local replica scaling. It is the local S15-37
acceptance check; see `infra/kafka/cluster/node-pools/README.md` for the
topology contract. The same gate runs in the CI `kafka-node-pools-gate` job
(`.github/workflows/security.yml`).

Interpreter note: the checker needs PyYAML. The CI runner's `python3` ships it;
on a development host whose `python3` lacks it, the script falls back through
`python3` / `python` / `python3.11` / `python3.12` candidates and honours
`AGENTFLOW_GATE_PYTHON` for an explicit interpreter.

## `check-kafka-cluster.sh` (S15-38)

The Kafka cluster gate — the acceptance check for S15-38 (the `Kafka` CR:
cluster identity, version/image pins, the internal TLS listener, the entity
operators and the broker config baseline). It is read-only over the repository
except for its own temp directory (deleted on exit).

```bash
bash scripts/check-kafka-cluster.sh
```

It asserts the committed `infra/kafka/cluster/kafka.yaml` (plus the
`node-pools/` profiles for the cross-file association check): exactly one
`kafka.strimzi.io/v1` `Kafka` document named `agentflow-kafka` in the
`agentflow-kafka` namespace carrying the standard labels; `version: 4.3.1`
(the Compose pin) + `metadataVersion: 4.3-IV0` + the broker image pinned to
the official 1.3.1 release-notes digest — never a floating tag, never
`latest` (the source-of-truth decision lives in
`infra/kafka/cluster/README.md`); exactly one listener with all four required
keys (`name` matching the CRD pattern, `port` >= 9092 and not 9404/9999,
`type: internal`, `tls: true`), no plaintext listener, no authentication block
yet (SCRAM-SHA-512 is S15-42/S15-43), no listener NetworkPolicy peers (S15-45),
the bootstrap Service never disabled and the advertised endpoint templates never
overridden (the default DNS names are the client contract — never Pod IPs);
`entityOperator` pins `topicOperator` + `userOperator` (the official 1.3.1
example shape — presence IS the enablement); the five replication keys pinned
to the local baseline (1/1/1/1/1 — S15-40 owns the durability split); every
`node-pools/*.yaml` pool carries the `strimzi.io/cluster` association label;
and no ZooKeeper, no `v1beta`, no app-namespace reference, no external
exposure, no credential material. Five self-tests prove the gate fails on a
planted `tls: false`, a planted `loadbalancer` type, a floating-tag image
swap, a removed `userOperator` pin and a planted RF-3 config baseline. It is
the local S15-38 acceptance check; the CR contract lives in
`infra/kafka/cluster/README.md`, the topology contract in
`infra/kafka/cluster/node-pools/README.md`. The same gate runs in the CI
`kafka-cluster-gate` job (`.github/workflows/security.yml`).

Interpreter note: same as the sibling gates — the checker needs PyYAML; the CI
runner's `python3` ships it, and a development host whose `python3` lacks it
falls back through the same candidates and honours `AGENTFLOW_GATE_PYTHON`.

## `check-kafka-storage.sh` (S15-39)

The Kafka broker storage gate — the acceptance check for S15-39 (the broker
storage contract: StorageClass decision, capacity envelope, PVC lifecycle,
expansion procedure, scheduling). It is read-only over the repository except
for its own temp directory (deleted on exit).

```bash
bash scripts/check-kafka-storage.sh
bash scripts/check-kafka-storage.sh --help
```

It asserts the storage contract document `infra/kafka/cluster/storage/README.md`
exists and carries the five contract sections (StorageClass decision,
capacity/headroom/filesystem, PVC lifecycle, expansion procedure, scheduling
and pod replacement) plus the actual decisions (`standard`,
`rancher.io/local-path`, `allowVolumeExpansion`, `deleteClaim: false`); and
over every committed `node-pools/*.yaml` profile: every jbod volume is
`persistent-claim` with an integer id and an explicit `deleteClaim: false`
(the v1 jbod schema has no `existingClaim`, so a shared RWX claim is
structurally impossible — ephemeral volumes are rejected because they lose
broker data on pod restart), exactly one volume per pool carries
`kraftMetadata: shared`, the sizes match the reviewed envelope (local 10Gi,
ha-test 10Gi, prod-like controller 10Gi / broker 50Gi — a size change must
land together with the envelope document), every size is a valid Kubernetes
quantity at or above the 1Gi floor, and the pod template never re-declares
volumes or mounts over the broker data path `/var/lib/kafka` (the operator
owns the storage wiring). Five self-tests prove the gate fails on a planted
`deleteClaim: true`, a planted size change outside the envelope, a planted
ephemeral volume, a planted template mount over the data path and a deleted
storage document. It is the local S15-39 acceptance check; the contract
lives in `infra/kafka/cluster/storage/README.md`, the topology contract in
`infra/kafka/cluster/node-pools/README.md`. The same gate runs in the CI
`kafka-storage-gate` job (`.github/workflows/security.yml`).

Interpreter note: same as the sibling gates — the checker needs PyYAML; the CI
runner's `python3` ships it, and a development host whose `python3` lacks it
falls back through the same candidates and honours `AGENTFLOW_GATE_PYTHON`.

## `check-kafka-durability.sh` (S15-40)

The Kafka broker durability/replication gate — the acceptance check for S15-40
(the durability split: the `local` non-HA baseline vs the HA replication policy,
the shared safety/limit keys, and the JVM heap vs the pod memory limit). It is
read-only over the repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-kafka-durability.sh
bash scripts/check-kafka-durability.sh --help
```

It asserts the durability configuration has landed. Over the `Kafka` CR
(`infra/kafka/cluster/kafka.yaml`): the `local` baseline pins the five
replication keys to 1 (RF/min-ISR `1/1/1/1/1` — on a single-node local profile an
internal topic with RF > 1 cannot form) plus the shared safety/limit keys
(`unclean.leader.election.enable=false`, a bounded `message.max.bytes`, pinned
network/io thread counts). Over `infra/kafka/cluster/ha-durability-overlay.yaml`:
a JSON Merge Patch (RFC 7386) carrying exactly the five replication keys
(RF 3 / `min.insync.replicas` 2) and nothing else, so the shared keys survive the
merge untouched. Over the HA profiles: RF/min-ISR consistent with the broker
counts (min ISR < RF and >= 2, never above the broker count). Over every
`node-pools/*.yaml` profile: the JVM heap (`-Xmx`) fits inside the pod memory
limit. Five self-tests prove the gate fails on a planted
`unclean.leader.election.enable: true`, a planted removal of the
`message.max.bytes` limit, a planted overlay min-ISR drop to 1, a planted
`ha-test` pool scaled below the replication factor, and a planted JVM heap
raised above the pod memory limit. It is the local S15-40 acceptance check; the
durability design lives in ADR-030 §9 and `docs/architecture/kafka-kubernetes.md`
§6, the overlay contract in `infra/kafka/cluster/README.md`. The same gate runs
in the CI `kafka-durability-gate` job (`.github/workflows/security.yml`).

Interpreter note: same as the sibling gates — the checker needs PyYAML; the CI
runner's `python3` ships it, and a development host whose `python3` lacks it
falls back through the same candidates and honours `AGENTFLOW_GATE_PYTHON`.

## `check-kafka-topics.sh` (S15-41)

The Kafka declared-topic-surface gate — the acceptance check for S15-41 (the
topic catalogue as `KafkaTopic` CRs, the 1:1 DLQ mirror and the no-auto-creation
contract). It is read-only over the repository except for its own temp directory
(deleted on exit).

```bash
bash scripts/check-kafka-topics.sh
bash scripts/check-kafka-topics.sh --help
```

It asserts the topic surface has landed. Over `infra/kafka/topics/*.yaml`: the
eight catalogue topics (the plan §7 six plus the S11-05 `run-resumed`/
`run-rejected` additions) each have exactly one v1 `KafkaTopic` CR whose
`spec.topicName` matches the catalogue name, plus the 1:1 DLQ mirror (one
`.dlq` counterpart per catalogue topic), no extra CRs, DNS-1123-safe unique
`metadata.name`s, the `agentflow-kafka` namespace + `strimzi.io/cluster`
association labels, pinned partitions (event 3 / DLQ 1), `spec.replicas` and
per-topic `min.insync.replicas` absent (RF/min ISR inherit the profile broker
config), and the config carrying exactly `retention.ms` / `retention.bytes` /
`cleanup.policy` / `max.message.bytes` at the catalogue values (event 7 days /
512 MiB, DLQ 30 days / 128 MiB — strictly longer window, strictly smaller cap;
`delete`; 256 KiB). Over `docs/architecture/kafka-topics.md`: every pinned name
still appears (a catalogue/manifest drift fails). Over the `Kafka` CR:
`auto.create.topics.enable: false` and the per-topic cap strictly below the
broker `message.max.bytes`. Six self-tests prove the gate fails on a planted
auto-create flip, an undocumented re-partition, a planted per-topic `min.insync.replicas`, a deleted DLQ CR, a shrunk EVENT retention window and a
planted `spec.replicas`. It is the local S15-41 acceptance check; the topic
design lives in ADR-030 §8 and `docs/architecture/kafka-topics.md` /
`kafka-kubernetes.md` §6, the catalogue mapping in `infra/kafka/topics/README.md`.
The same gate runs in the CI `kafka-topics-gate` job
(`.github/workflows/security.yml`).

Interpreter note: same as the sibling gates — the checker needs PyYAML; the CI
runner's `python3` ships it, and a development host whose `python3` lacks it
falls back through the same candidates and honours `AGENTFLOW_GATE_PYTHON`.

## `check-kafka-users.sh` (S15-42)

The Kafka identity gate — the acceptance check for S15-42 (the `KafkaUser`
identities, the pinned ACL matrix and the no-credentials-in-Git contract). It
is read-only over the repository except for its own temp directory (deleted on
exit).

```bash
bash scripts/check-kafka-users.sh
bash scripts/check-kafka-users.sh --help
```

It asserts the identity surface has landed. Over `infra/kafka/users/*.yaml`:
exactly the five S15-42 identities (`agentflow-api`,
`agentflow-workflow-worker`, `agentflow-ingestion-worker`, `agentflow-smoke`,
`agentflow-operations`), each a v1 `KafkaUser` in namespace `agentflow-kafka`
with the standard labels + the `strimzi.io/cluster` association,
`authentication.type: scram-sha-512`, the `simple` authorizer, and NO
credential material (a planted `spec.authentication.password` fails); the ACL
matrix is pinned per identity (resource type/name/pattern + operation set +
allow/deny) — a missing, extra or widened rule fails. Boundaries: no `*`
wildcard ACL; runtime/smoke identities literal-only; the operations identity
pinned to the `agentflow.` prefix and read-only; no DLQ access for runtime
identities; no topic-creation or mutation operations for runtime identities.
Cross-file: every literal topic/group name exists in the catalogue
(`docs/architecture/kafka-topics.md`) or is the pinned S15-48 reservation
(`agentflow.smoke.correlation.v1` / `agentflow.smoke`); every identity and the
reservation appear in the matrix (`docs/architecture/kafka-kubernetes.md` §5);
the `Kafka` CR enables the User Operator in the users' namespace. Nine
self-tests prove the gate fails on a planted wildcard, auth flip, password,
DLQ write, group ACL on the API identity, runtime prefix pattern, deleted
identity, widened operations prefix and `Create` operation. It is the local
S15-42 acceptance check; the matrix lives in `docs/architecture/kafka-kubernetes.md`
§5, the mechanics in `infra/kafka/users/README.md`. The same gate runs in the
CI `kafka-users-gate` job (`.github/workflows/security.yml`).

Interpreter note: same as the sibling gates — the checker needs PyYAML; the CI
runner's `python3` ships it, and a development host whose `python3` lacks it
falls back through the same candidates and honours `AGENTFLOW_GATE_PYTHON`.

## `check-kafka-auth.sh` (S15-43)

The Kafka client authentication gate — the acceptance check for S15-43 (the
committed listener security surface: TLS + SASL authentication, trust
distribution and the no-credential-material contract). It is read-only over
the repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-kafka-auth.sh
bash scripts/check-kafka-auth.sh --help
```

It asserts the committed security surface has landed. Over
`infra/kafka/cluster/kafka.yaml`: exactly ONE listener with `tls: true`, the
`authentication` block pinned to `scram-sha-512` carrying exactly the type key
(no credential-bearing or mechanism-widening fields), the `simple`
authorization enabler (deny by default) and the User Operator (it generates
the SCRAM credentials the listener demands). Tree-wide over
`infra/kafka/**/*.yaml`: no plaintext surface (every Kafka CR listener keeps
`tls: true` + `type: internal`; no plaintext-named listener) and no credential
material — credential-shaped keys (`password`/`passwd`/`jaas`), PEM key
material and LITERAL password/JAAS-property assignment shapes fail (invariant
8: Secrets only; credentials never through command-line args or ConfigMaps).
Structural refinement (S15-48 follow-up): the RHS decides material vs
runtime — a `$`-prefixed RHS (`password="$(cat secret)"`, `password=${VAR}`)
is assembly from a mounted Secret file, the Secrets-only idiom the smoke Job
uses, and a bare `sasl.jaas.config` token without an assignment is a name
reference (a Secret items key, a mount path, a `$(cat ...)` argument); the
key name is fixed by the Strimzi User Operator and the client property names
by the Kafka client API, so neither can be renamed away without evading the
check. Both are allowed; literals are still rejected tree-wide.
Cross-file: every `KafkaUser` authenticates the way the listener demands
(`scram-sha-512`). Documentation contract: `kafka-kubernetes.md` §5 carries
the trust anchor Secret (`agentflow-kafka-cluster-ca-cert`), the `SASL_SSL`
client protocol and the Keycloak-OIDC-is-not-broker-OAuth statement; the
cluster README carries the committed authentication + the trust anchor; the
users README carries the generated-Secret keys + the rotation mechanics.
Nine self-tests prove the gate fails on a planted plaintext listener, auth
flip, auth removal, authorizer removal, credential ConfigMap, user `jaas`
key, removed trust-anchor token, quoted literal password assignment and
literal JAAS-property assignment; a tenth control proves a `$`-expansion
assignment (runtime assembly from a mounted Secret) is ACCEPTED — the
refinement must not over-block. It is the local S15-43 acceptance check;
the same gate runs in the CI `kafka-auth-gate` job
(`.github/workflows/security.yml`).

Interpreter note: same as the sibling gates — the checker needs PyYAML; the CI
runner's `python3` ships it, and a development host whose `python3` lacks it
falls back through the same candidates and honours `AGENTFLOW_GATE_PYTHON`.

## `check-helm-kafka.sh` (S15-44)

The Kafka client-wiring gate — the acceptance check for S15-44 (the Spring
Kafka clients connect to the Kubernetes Kafka Service through the internal
bootstrap DNS with TLS/SCRAM; no hardcoded broker address, no credential in
the client configuration). It is read-only over the repository except for its
own temp directory (deleted on exit).

```bash
bash scripts/check-helm-kafka.sh
bash scripts/check-helm-kafka.sh --help
```

Eight checks: (1) `helm lint` — default values + the local overlay validate the
`kafka` block; (2) schema negatives — enabled without a bootstrap server, a
PLAINTEXT protocol, a foreign SASL mechanism, a credential-shaped key and an
unknown key inside `kafka` must all FAIL lint (a gate that cannot fail is not
a gate); (3) the default render carries zero Kafka wiring in any non-comment
line; (4) the local overlay render (D2=1) carries the clean-room wiring
contract — the four non-secret ConfigMap keys with cluster values (bootstrap =
internal TLS listener Service DNS, SASL_SSL, SCRAM-SHA-512, truststore path),
the three role-scoped client ids, no credential/protocol material — AND keeps
the publisher-OFF contract (`AGENTFLOW_KAFKA_PRODUCER_ENABLED "false"`, demo
posture); (5) the kafka-enabled
render carries exactly the four non-secret ConfigMap keys, the two name-only
`envFrom` secretRefs per role, the three distinct role-scoped client ids
(`agentflow-<role>`), the read-only `kafka-ca` mount + `ca.p12` projection —
and the migrations Job carries no Kafka wiring; (6) the profile contract —
every `AGENTFLOW_KAFKA_*` key the chart renders (and every key the provisioner
delivers) is bound in `application-kubernetes.yml`, `bootstrap-servers` binds
with an EMPTY default, no broker port literal, no localhost outside comments;
(7) the provisioning script contract — default mirror names match the chart's
`kafka` values and the cluster's CA Secret name, the role set is exactly the
three runtime roles, and it never decodes a credential value (no
`base64 -d`); (8) self-tests — the gate FAILS on a planted PLAINTEXT protocol,
a planted JAAS credential value, a shared (non-role-scoped) client id and a
planted publisher-on flag.

It is the local S15-44 acceptance check; the same gate runs in the CI
`helm-kafka-gate` job (`.github/workflows/security.yml`).

Interpreter note: needs `helm` + `python3` (stdlib only — no PyYAML, unlike
the infra-kafka gates that parse CR manifests).

## `check-kafka-network-policy.sh` (S15-45)

The Kafka broker NetworkPolicy gate — the acceptance check for S15-45 (the
broker ingress contract: bounded per-port ingress from the observed Strimzi
topology, no allow-all, no external exposure, no credential material). It is
read-only over the repository except for its own temp directory (deleted on
exit).

```bash
bash scripts/check-kafka-network-policy.sh
bash scripts/check-kafka-network-policy.sh --help
```

Six gates, fail-closed:
1. **Manifest shape** — `infra/kafka/security/network-policy.yaml` is a
   `networking.k8s.io/v1` NetworkPolicy named `agentflow-kafka` in the
   `agentflow-kafka` namespace, selecting the broker pods with
   `strimzi.io/cluster: agentflow-kafka` + `strimzi.io/component-type: kafka`
   (the pool-agnostic, role-agnostic Kafka-pod pair — the entity operator is
   not selected), `policyTypes: [Ingress]` only (broker egress is deliberately
   unrestricted; the app-side egress contract is the chart's `networkPolicy`
   block — `check-helm-network-policies.sh`).
2. **Bounded ingress** — every rule is a (source identity, port) pair from the
   observed Strimzi 1.3.1 topology (the flow table in
   `infra/kafka/security/README.md`): 9093 (client TLS) only from the three
   runtime roles (api / workflow-worker / ingestion-worker — the migrations
   role carries no Kafka wiring and is refused); 9090 (control-plane) from the
   Kafka pods + the `strimzi-system` cluster operator; 9091 (replication) from
   the Kafka pods + the cluster operator + the entity operator (its bootstrap
   is `<bootstrap>:9091` — verified live); 8443 (metrics agent) from the
   cluster operator + the monitoring scrape identity (the S15-46 contract).
   No ipBlock, no CIDR, no wildcard selector, no `from:`-less (allow-all)
   rule, no external namespace, no port outside {9090, 9091, 9093, 8443}, and
   every observed surface port must carry a rule.
3. **Operator generation OFF** — `infra/kafka/operator/values.yaml` pins
   `generateNetworkPolicy: false`: with the chart default the operator
   generates a listener policy whose 9093 rule carries no `from:` clause — an
   allow-all that would silently void every bounded rule (Network Policies
   are additive).
4. **No credential material** in the security tree.
5. **No external exposure** — no Ingress / NodePort / LoadBalancer document
   anywhere under `infra/kafka/` (the broker is ClusterIP-only by construction).
6. **Self-tests** — eight plantings must ALL be rejected: an ipBlock source,
   a wildcard rule, an external namespace, a port flip (9093 → 9092), a
   migrations role on 9093, an allow-all 9093 rule, a `generateNetworkPolicy`
   flip and a planted Ingress/NodePort. A gate that cannot fail is not a gate.

It is the local S15-45 acceptance check, wired as the `kafka-network-policy-gate`
job in `.github/workflows/security.yml` — it never applies anything to the
cluster (the manifest is applied via `kubectl apply -f`, the Git-owned
convention of `infra/kafka/`).

Interpreter note: same as the sibling gates — the checker needs PyYAML; the CI
runner's `python3` ships it, and a development host whose `python3` lacks it
falls back through the same candidates and honours `AGENTFLOW_GATE_PYTHON`.

## `check-kafka-smoke.sh` (S15-48)

The static Kafka smoke Job contract gate — the CI check for S15-48 (the
promotion gate's manifest side: the correlation smoke Job must stay bounded,
pinned, credential-free by construction and confined to the one smoke topic).
Read-only over the repository except for its own temp directory (deleted on
exit).

```bash
bash scripts/check-kafka-smoke.sh
bash scripts/check-kafka-smoke.sh --help
```

What it pins over `infra/kafka/smoke/job.yaml`:
1. **Shape** — a `batch/v1` Job in the Kafka namespace, labelled
   `agentflow.io/component: kafka-smoke` (the broker NetworkPolicy 9093
   identity), digest-pinned to the SAME Strimzi Kafka image the brokers run
   (no second unpinned pull).
2. **Bounds** — `backoffLimit: 1`, `activeDeadlineSeconds: 240`,
   `ttlSecondsAfterFinished: 600`, `restartPolicy: Never`: a broken smoke
   fails loudly fast and never accumulates.
3. **The one client surface** — the bootstrap address is the internal Service
   DNS on TLS+SASL `:9093` only (no plaintext, no broker-pod direct address).
4. **Credentials by reference only** — `sasl.jaas.config` mounted from the
   generated `agentflow-smoke` Secret (the ready-made JAAS config carries the
   password; the raw `password` key is never mounted) plus the PUBLIC
   cluster-CA truststore (`ca.p12` + `ca.password`); no credential literal
   anywhere in the manifest or the embedded script.
5. **Hardened pod** — `runAsNonRoot` 1001, no privilege escalation, all
   capabilities dropped, seccomp `RuntimeDefault`.
6. **Round-trip proof** — the embedded script produces a unique correlation
   marker, consumes it back within a bounded window, requires the `SMOKE OK`
   marker, never echoes credential material and removes its tmpfs config.
7. **Cross-file consistency** — the topic CR name + `spec.topicName`
   (`agentflow-smoke-correlation-v1` / `agentflow.smoke.correlation.v1`), the
   user name/Secret and the netpol pod label all agree with their owner files.
8. **Self-tests** — six plantings must ALL be rejected: a plaintext port flip,
   a credential literal, an unbounded Job, a production-topic reference,
   `runAsNonRoot` off and a raw password mount. A gate that cannot fail is not
   a gate.

It is wired as the `kafka-smoke-gate` job in `.github/workflows/security.yml`
(reads only the checkout — no `${{ github.event.* }}` input). Interpreter
note: same as the sibling gates — PyYAML with the `AGENTFLOW_GATE_PYTHON`
fallback chain.

## `kafka-smoke.sh` (S15-48)

The live Kafka provisioning + publish/consume promotion gate — the script side
of S15-48. It blocks a release that depends on Kafka when the cluster is not
Ready, the declared topics/users are not provisioned, or the publish/consume
path does not work. It is NOT wired into CI (it needs a live cluster); run it
against the deployed Strimzi stack before promoting a Kafka-dependent release.

```bash
bash scripts/k8s/kafka-smoke.sh
bash scripts/k8s/kafka-smoke.sh --kafka-namespace agentflow-kafka --timeout 300
bash scripts/k8s/kafka-smoke.sh --skip-job          # readiness only
bash scripts/k8s/kafka-smoke.sh --help
```

Two gates, run in order:
- **GATE A — provisioning readiness** (read-only kubectl probes): A1 Strimzi
  CRDs Established · A2 operator Deployment Ready · A3 Kafka CR Ready · A4
  every KafkaNodePool at desired replicas (broker count — counted through the
  pool's Ready pods; Strimzi 1.3.x pool status carries no `readyReplicas`) ·
  A5 KRaft
  quorum (proxy: CR Ready + pools Ready — the deep failover drill is S15-49) ·
  A6 bootstrap Service exposes 9093 · A7 the client listener pins TLS +
  SCRAM-SHA-512 (no plaintext — ADR-030 §7) · A8 every KafkaTopic Ready + the
  smoke topic pinned to 1 partition (matched by `spec.topicName`, not the CR
  name) · A9 every KafkaUser Ready + the smoke identity's generated Secret
  exists · A10 broker/controller PVCs Bound.
- **GATE B — the publish/consume proof**: applies `infra/kafka/smoke/job.yaml`
  (idempotent — drops a previous run first), waits for completion (bailing
  early on the Job's `Failed` condition instead of burning the full timeout)
  and requires
  its `SMOKE OK` marker: a unique correlation marker round-tripped over
  TLS+SASL on the dedicated smoke topic under the restricted `agentflow-smoke`
  identity.

On ANY failure it collects the Kafka CR `status.conditions`, node-pool status,
pod state, recent events and the smoke pod's logs (redaction: names/keys and
the marker only — never credential values), then exits 1. Exit 0 — both gates
passed (skipped checks reported, never faked); exit 2 — usage error / missing
tool / unreachable cluster.

Honest scope boundary (recorded in the script header too): the
application-level workflow launch (API → outbox → worker → terminal result) is
`scripts/smoke-k8s.sh` check 8 (S15-17) — this gate proves the Kafka TRANSPORT
the release depends on, the release smoke proves the app path; the static
contract checks live in `scripts/check-kafka-*.sh`; and kindnet does not
enforce NetworkPolicy, so the broker netpol smoke rule is validated by
`check-kafka-network-policy.sh`, never asserted live here.

## `check-kafka-gitops.sh` (S15-52)

The Kafka GitOps gate — the acceptance check for S15-52 (the Kafka platform
stack integrated into the Argo CD GitOps lifecycle). It is read-only over the
repository except for its own temp directory (deleted on exit).

```bash
bash scripts/check-kafka-gitops.sh
```

It verifies the committed GitOps wiring of the Kafka stack end to end:

1. the cluster Application (`infra/argocd/kafka-cluster-app.yaml`) — shape
   (name `agentflow-kafka-cluster`, project `agentflow-kafka-cluster`,
   namespace `argocd`), the source (canonical repo, path `infra/kafka` — the
   GitOps composition root, `targetRevision` a full 40-hex SHA that must
   resolve in the repo — never a branch, tag or HEAD), the destination
   (`agentflow-kafka`) and the sync-safety contract (automated + selfHeal,
   `prune` **explicitly** `false`, `allowEmpty` `false`, only
   `CreateNamespace=true`);
2. the cluster AppProject (`infra/argocd/kafka-cluster-project.yaml`) —
   `sourceRepos` exactly the canonical repo; destinations exactly
   `agentflow-kafka` + `monitoring` (never the app namespace
   `agentflow-local`); `clusterResourceWhitelist` exactly `[Namespace]`;
   `namespaceResourceWhitelist` exactly the kinds the composition renders (the
   four Strimzi CR kinds + ConfigMap, NetworkPolicy, ServiceAccount, Role,
   RoleBinding, Service, Deployment); no Secret, no PVC/PV/StatefulSet/CRD —
   operator-generated surfaces are never Git-tracked; no `cluster-admin`, no
   PEM material;
3. the composition root (`infra/kafka/kustomization.yaml`) — the 17-file
   local-profile resource set (every path resolves; the mutually exclusive
   HA profiles, the Compose twin, the step-0 namespace and the durability
   patch are all absent); no source manifest carries `metadata.annotations`
   (the JSON6902 wave patches assume a clean `/metadata/annotations`); the
   wave patches carry the exact stage mapping (10 cluster prerequisites /
   20 pool+CR / 30 topics / 40 users / 50 monitoring — ordered) with
   `SkipHealthCheck` on every CR wave;
4. the REAL build — `kubectl kustomize infra/kafka` (when kubectl is on PATH;
   reported as a NOTE and skipped, never silently, when it is absent) must
   build and the rendered set must carry 34 resources, the exact kind counts
   (17 KafkaTopic / 5 KafkaUser / 2 NetworkPolicy / 2 ConfigMap / one each
   Namespace, ServiceAccount, Role, RoleBinding, Service, Deployment, Kafka,
   KafkaNodePool), a wave annotation on every resource matching the stage
   mapping, `SkipHealthCheck` on every CR, no forbidden kind, every
   namespaced resource inside `agentflow-kafka` or `monitoring`;
5. the cross-app invariants — the agentflow application lifecycle is
   INDEPENDENT of the Kafka lifecycle (no `kafka.strimzi.io` kind in the
   agentflow project's whitelists; an application rollback must never
   create/delete Kafka resources); `prune` explicitly `false` on all three
   Applications (`agentflow-local`, `kafka-operator-app`,
   `kafka-cluster-app`); the operator Application's values source pinned to
   an existing full SHA;
6. credential hygiene — no PEM material, no `cluster-admin` token, no
   credential-shaped keys in the new manifests or the composition;
7. self-tests — planted tampering (a planted `prune: true`, a planted
   app-namespace project destination, a planted `Secret` in the whitelist, a
   planted HA pool / Compose twin in the composition, a planted wrong wave
   value, a planted missing wave patch, a planted `kafka.strimzi.io` kind in
   the agentflow project, a planted floating `targetRevision`) must be
   REJECTED — a gate that cannot fail is not a gate.

Interpreter note: the checker needs PyYAML (the CI runner's `python3` ships
it; the gate honours `AGENTFLOW_GATE_PYTHON` for hosts whose `python3` lacks
it — the sibling gates' convention). The same gate runs in the CI
`kafka-gitops-gate` job (`.github/workflows/security.yml`).

## `smoke-storage-k8s.sh` (S15-25)

The live in-cluster storage smoke — the proof that the storage path actually works
in the deployed cluster, driven per role through the same adapter and the same
bounded clients the application uses. It needs a deployed release (the demo cluster,
`scripts/kind-cluster.sh up` + the Helm install), `kubectl` (+ `helm` not required)
and `curl` on PATH. It is the runtime counterpart of the S15-22 chart gate.

```bash
bash scripts/smoke-storage-k8s.sh                                  # namespace=agentflow-local, release=agentflow
bash scripts/smoke-storage-k8s.sh --namespace agentflow-prod --release agentflow
bash scripts/smoke-storage-k8s.sh --help
```

Walks the acceptance criterion end to end:

1. **CRUD smoke per role** — the one-shot runner (`com.example.agentflow.tooling.StorageSmokeRunner`,
   `verify` mode) driven per enabled storage role (api / workflow-worker / ingestion-worker):
   put → head (size + checksum) → get (bytes + checksum) → delete → head (absent), with
   bounded cleanup on failure. The runner shares the exact bounded-client construction
   with the app (`StorageClientConfiguration.buildClient`, now `public static` — same body,
   same defaults; no duplicate builder).
2. **Garage pod-restart persistence probe** — `put` a fixed `smoke/persist-<stamp>.txt`,
   delete the Garage pod (same PVC + PV), wait for the rescheduled pod to reach Running
   (bounded retry of the `get` — the pod comes up fast but Garage is not serving until
   the pod is healthy), verify the object survived (bytes + checksum), then `delete`
   (idempotent, honestly reported). Deleting the StatefulSet pod triggers a reschedule —
   the StatefulSet keeps the same `agentflow-garage-agentflow-garage-0` identity and
   re-attaches the same PVC + PV.
3. **Provider outage drill** — scale Garage to 0 → wait until the bare
   `/actuator/health` reports `status: DOWN` (not merely until it answers — a stale UP
   is not evidence) → cache group stays UP (the DOWN is storage, not cache) → liveness
   stays 200 (no restart loop) → api pod restartCount unchanged → scale back to 1 →
   wait until the bare health reports UP again → the CRUD re-passes. An `EXIT` trap
   scales Garage back to 1 and kills any live port-forward even on failure — a mid-drill
   failure can never leave the cluster with Garage at 0.
4. **In-cluster egress probe** — one busybox pod in the same namespace (arbitrary pod,
   no role labels): the admin/meta port 3903 must be refused (by construction the Garage
   Service exposes only the S3 port 3900 — nothing else is routable at the Service level —
   genuinely provable), the S3 port 3900 from the arbitrary pod is **reported, never
   asserted green** (the local `kindnet` CNI cannot enforce the NetworkPolicy at the
   packet level — the S15-22 gate-checked policy remains the correct contract for
   policy-enforcing clusters), and the Garage Service must stay `ClusterIP` with no
   Ingress (no external exposure — genuinely provable). The authorized roles'
   reachability of the S3 port is proven by the per-role CRUD smoke (the app cannot work
   without it). The NetworkPolicy is unchanged and already landed with S15-22 (gate-
   checked by `scripts/check-helm-garage.sh`); this smoke proves the runtime boundary.
   **Honest limitation:** the local kind cluster (`kindnet` CNI) does not enforce
   NetworkPolicy at the packet level — the probe proves the Service-level boundary and
   the no-external-exposure contract, not the policy-enforcing behavior (the policy
   remains the correct contract for policy-enforcing clusters; a CNI with NetworkPolicy
   enforcement is the upgrade path).
5. **Credential redaction** — the access/secret keys never appear in the captured smoke
   output (they are read server-side by the runner and never printed — only the
   bounded step/key/checksum lines + the pass/fail report).

Every check is fail-closed: a probe that does not pass fails the gate, never a SKIP
or an equivalent fake-pass. On any failure the script prints the failing role's
runner output and the pod state, and exits 1.

**Not run (honest).** The smoke is operator-driven, not a CI job — the release pipeline
does not exist in this repository yet. The destructive steps (pod deletion, scale 0/1)
are scoped to the Garage StatefulSet + one busybox ephemeral pod; the app pods are
never deleted, never restarted, never scaled. The demo cluster's storage roles are
api / workflow-worker / ingestion-worker only (the mcp-lab role is intentionally
absent — no storage path, ADR-019).

## `recovery-restart.sh` — single-instance Pod restart recovery (S15-34)

**What it is.** Recovery drill 1 (S15-34, P0): verifies that the live single-instance
`agentflow` Cluster survives a primary Pod restart, with the committed data preserved on
the same PVC, and reconnects through the stable RW service with the least-privilege app
credential.

**What it does.**
- Pre-flight: the Cluster is `in healthy state`; the primary Pod is `agentflow-1`; Flyway
  history has the expected rows (32 — read via peer auth on the primary).
- Seeds a scratch `s15_34_recovery_control` table (1 row) via peer auth on the primary.
- Deletes the primary Pod and measures the recovery time (T0 → healthy + Pod Ready).
- Verifies: the scratch row survived on the same PVC, Flyway history is unchanged.
- Reconnects through the RW service (`agentflow-rw`) with the `agentflow-app-credentials`
  credential (TLS `verify-full`, `agentflow_app` role) via a temp pod — `SELECT count(*)
  FROM flyway_schema_history WHERE success=true` must match the pre-restart value.
- Cleans up: the scratch table is dropped (the live database returns to its pre-drill
  state), the reconnect probe is deleted.

**Exit 0 — PASS** (`RECOVERY DRILL 1 (single-instance pod restart): PASS`). Any other
exit is a FAIL with a named step (pre-flight, seed, restart, verify, reconnect) and a
non-zero exit. The script refuses to run against a multi-instance Cluster.

**Honest limits.** RTO/RPO are measured once on a warm kind cluster — a target, not a
production guarantee. The app is not deployed on this cluster; the reconnect check uses a
stand-in client pod carrying the app role's credential (the same path the app would take).
Not a claim of multi-node HA — the live profile is a single instance.

## `recovery-failover.sh` — controlled HA failover (S15-34)

**What it is.** Recovery drill 2 (S15-34, P0): verifies the promotion/failover contract of
CloudNativePG with a **scratch 3-instance Cluster** — never the live single-instance
profile. The scratch Cluster is created and deleted by the script; nothing is left behind.

**What it does.**
- Creates a scratch `agentflow-ha-drill` Cluster (3 instances, `bootstrap.initdb`, 10 Gi
  `standard` PVC) and waits for `Cluster in healthy state`.
- Seeds a scratch `s15_34_ha_control` table through the RW service (a temp pod, TLS
  `verify-full`) — the row is committed via the stable RW endpoint, not in-pod.
- Verifies both replicas carry the row (async replication, bounded poll) and are in
  recovery mode.
- Deletes the primary Pod, waits for a new primary (RTO = T0 → healthy + new primary),
  and verifies the RW service endpoints now include the new primary.
- **Fencing** — waits for the old primary to reappear as a replica, then attempts an
  `INSERT` on it; the insert must be rejected (`cannot execute INSERT in a read-only
  transaction`) — the no-split-brain check.
- Verifies the new primary carries the committed row.
- **Negative path** — deletes all instances, verifies the RW service goes empty while zero
  instances are healthy (fail-closed), then waits for the Cluster to recover — then
  verifies the row is still intact.
- Cleans up: the probe pod, the scratch Cluster, and verifies no leftover PVC/Secret/
  Pod/Cluster remains.

**Exit 0 — PASS.** Any other exit is a FAIL with a named step (Cluster creation, healthy
wait, seed, replication, failover, fencing, negative path, recovery) and a non-zero exit.
The script refuses a multi-instance live profile.

**Honest limits.** RTO/RPO are measured once on a warm kind cluster — a target, not a
production guarantee. kind does not simulate correlated failures or real network
partitions; the fencing check runs only when the old primary re-appears as a replica.

## `recovery-restore.sh` — PVC loss → backup/PITR restore (S15-34)

**What it is.** Recovery drill 3 (S15-34, P0): verifies the recovery path after a PVC loss —
never a volume-snapshot assumption. A scratch `agentflow-restored` Cluster is rebuilt
**from the verified object-store backup** (the `agentflow-backups` bucket, the same backup
path as S15-32) and compared against the source live Cluster.

**What it does.**
- Pre-flight: the source `agentflow` Cluster is healthy; its `status.systemID` is recorded.
- Creates the scratch recovery Cluster from the source backup (`bootstrap.recovery.source`
  → `barmanObjectName: agentflow-backups`, `externalClusters` → the Barman Cloud Plugin,
  `serverName: agentflow`) and waits for healthy.
- Verifies — **compared**, not just present: System ID match, schema identical (table set),
  Flyway history identical (row count).
- Reconnects through the RW service (`agentflow-restored-rw`) with the
  `agentflow-app-credentials` credential (`agentflow_app` role, TLS `verify-full`) via a
  temp pod — `SELECT count(*) FROM flyway_schema_history WHERE success=true` must match.
- Cleans up: the scratch Cluster and probe are deleted; the script verifies no leftover
  Cluster, Pod, PVC or Secret remains.

**Exit 0 — PASS.** Any other exit is a FAIL with a named step (pre-flight, recovery
creation, healthy wait, identity verification, RW reconnect) and a non-zero exit. The
restore does **not** create a fresh backup (the demo backup path supports exactly one
server name per bucket — a second server cannot write WAL to the shared ObjectStore) and
**never** a snapshot — the recovery is through the verified backup/PITR path.

**Honest limits.** RTO/RPO are measured once on a warm kind cluster — a target, not a
production guarantee. The drill does not delete the live Cluster's PVC; it verifies the
recovery path (a fresh Cluster rebuilt from the backup lands on identical committed data
and is reachable through the RW service with the app credential), not the PVC-loss
mechanical restart itself.

## `kafka-failure-drill.sh` (S15-49)

The Kafka failure drill — the deep quorum/failover counterpart of `kafka-smoke.sh`
(S15-48's gate reserved it explicitly). Against the committed `ha-test` profile it
runs the task's injections plus the lag-drain measurement: S1 single-broker pod
restart (volume identity via the PVC uid, ISR repair, zero acknowledged loss),
S2 controller-leader loss (raft epoch advance, leader re-election with 0
leaderless partitions, `acks=all` write continuity at ISR=2, live consumer group
unaffected), S3 two-of-three quorum loss (fail-closed: no acknowledgement while
ISR<minISR, recovery re-forms the quorum, zero acknowledged loss), S4 the
single-node `local`-profile contrast on a throwaway scratch cluster (full
downtime, PVC survival, complete teardown with the PVC GC'd), and D the
post-recovery consumer-lag drain against real consumer-group offsets (LAG 10 → 0).
Observation channels: the deterministic produce/consume assertions (a marker
ledger re-read after every injection), the topic `--describe` ISR/leader state and
the JMX-exporter raft gauges; `kafka-metadata-quorum` over the drill identity is
attempted and recorded as denied (the simple authorizer grants no cluster-level
read) — never assumed.

```bash
bash scripts/k8s/kafka-failure-drill.sh
bash scripts/k8s/kafka-failure-drill.sh --help
```

Everything it creates is scratch (the drill KafkaTopic CR, the drill KafkaUser +
generated Secret, the hardened digest-pinned client pod, and for S4 a whole
scratch single-node cluster) and is deleted by an EXIT trap on every exit path;
the committed stack is never torn down, and no catalogue topic or runtime
identity is touched at any point. Exit 0 — PASS (38 checks in the recorded run);
any other exit is a FAIL with the named failed checks listed by the summary.

**Honest limits.** Single-node kind cluster — a pod-level quorum demo, never a
production-HA claim; the measured recovery windows (26–49 s) are warm-kind,
measured once, recorded as targets. The full evidence, the raw run output and the
per-scenario honest record live in
[`docs/testing/kafka-kubernetes-failure-tests.md`](../docs/testing/kafka-kubernetes-failure-tests.md).

## `kafka-recovery-drill.sh` (S15-50)

The Kafka disaster-recovery + replay drill — the loss scenarios the failure drill
(S15-49) deliberately did NOT cover: S15-49 proved restart / leader-loss /
quorum-loss recovery WITH the volumes intact; this script proves what happens when
the VOLUMES themselves are lost and when the whole demo cluster must be rebuilt
from Git. Two scenarios against the committed `ha-test` profile:

**R1 — single broker PVC loss.** Deletes ONE non-controller broker's PVC + pod
together (the volume is destroyed; on kind/local-path the PV's Delete reclaim
policy wipes the host directory). Proves: the cluster survives the 1-of-3 loss
(`acks=all` writes keep succeeding while ISR=2 — minISR=2 is met by the
survivors); the podset controller re-provisions an EMPTY volume (new PVC/PV uid —
the old data is gone, not restored); replication rebuilds the lost replica from
the survivors (ISR repairs to 3 — the measured window); zero acknowledged markers
are lost (the ledger re-read).

**R2 — full demo-cluster recreation from Git.** Two-phase deletion of the whole
`agentflow-kafka` namespace: phase A finalizes the KafkaTopic/KafkaUser CRs while
the namespace is still Active (a bare namespace delete deadlocks on their
`strimzi.io/*` finalizers — the entity operators get 403 on their watches of the
Terminating namespace; the runbook carries the emergency escape hatch), phase B
deletes the namespace (brokers, PVCs, topics, users, secrets, netpols — everything
Strimzi generated). Then rebuilds from the committed Git surface in the
documented order: namespace → **pinned Helm re-apply of the operator release**
(the chart renders the operator's in-namespace RoleBindings INTO the watched
namespace — the deletion destroyed them and the committed manifests do not
carry them; without them the operator is 403-forbidden on every resource in the
namespace and cannot reconcile — found by the first live run) → operator
restart (deterministic watch recovery) → JMX ConfigMap → node pool → Kafka CR →
HA durability overlay → topics → users → NetworkPolicies. Proves: the cluster becomes Ready
again and the committed surface is restored exactly (topic set + user set equal to
the pre-disaster snapshot, overlay effective, PVCs Bound); broker data is NOT
restored (all 3 PV uids changed — fresh empty local-path volumes); the repo's own
promotion gate (`kafka-smoke.sh`, GATE A + GATE B) passes on the recreated
cluster; and a fresh drill-identity TLS+SASL round-trip works against the
REGENERATED cluster CA (old trust material is stale after a rebuild — clients must
re-mount the new Secret).

```bash
bash scripts/k8s/kafka-recovery-drill.sh
bash scripts/k8s/kafka-recovery-drill.sh --skip-recreate   # R1 only
bash scripts/k8s/kafka-recovery-drill.sh --help
```

The pre-flight (P1–P12) requires the committed `ha-test` stack applied and Ready
BEFORE anything is destroyed — the drill never starts against an unhealthy cluster;
P12 additionally requires the helm CLI, the `strimzi` repo and the live operator
release at the pinned chart version (the R2 recreation re-applies it; `--skip-recreate`
does not need helm).
Observation channels: the per-partition Leader/Replicas/Isr `--describe` over a
dedicated recovery identity (the narrowest scratch ACLs: Write/Read/Describe/
DescribeConfigs on one topic, Read/Describe on one group prefix), the broker JMX
exporter (localhost:9404 inside each broker pod; `ActiveControllerCount`
identifies the controller-leader victim without any Kafka ACL) and the Kafka CR
Ready condition (logged; the deterministic claims are the ISR/produce/PV-uid
assertions, never the condition-flip timing). Everything scratch (the drill
KafkaTopic CR, the KafkaUser + generated Secret, the hardened digest-pinned client
pod) is deleted by an EXIT trap on every exit path; R2's namespace deletion is by
design (the committed demo surface lives entirely inside it) and the Strimzi
operator + CRDs in `strimzi-system` are never touched. No credential material is
ever printed: the client config is assembled inside the pod from mounted Secret
files. Exit 0 — all executed scenarios passed (skips reported, never faked);
exit 1 — a scenario (or the pre-flight) failed, diagnostics printed; exit 2 —
usage / missing tool / unreachable cluster. Safe to re-run: R2 recreates the
namespace from Git by design.

**Honest limits.** kind is a SINGLE node: "full cluster loss" is a pod-level
disaster, not a zone/region disaster; the RTO numbers are warm-kind observations,
targets — never production guarantees. local-path provisioning has no snapshots
at all; on a real cluster a PVC snapshot is a crash-consistent log COPY — still
not a backup (logical corruption/deletion replicates into it). Git recreation
restores SHAPE + IDENTITIES, never DATA: SCRAM credentials and the cluster CA are
REGENERATED, and broker logs come back empty. Events published but not yet
consumed are LOST from Kafka on a full cluster loss — delivery recovery is the
outbox republish + the workflow recovery scheduler over PostgreSQL state
(ADR-030 §12); the drill proves the mechanism boundary, not a business replay.
The policy, the runbook and the recorded evidence live in
[`docs/runbooks/kafka-recovery.md`](../docs/runbooks/kafka-recovery.md).

## `kafka-upgrade-drill.sh` (S15-51)

The rolling-upgrade rehearsal + the supported-rollback drill — the "change it"
surface the failure drill (S15-49) and the recovery drill (S15-50) deliberately
did not cover. It proves the upgrade procedure in
[`docs/runbooks/kafka-upgrade.md`](../docs/runbooks/kafka-upgrade.md) is
repeatable: a 4.3.1 -> 4.3.2 rolling upgrade with `metadataVersion` held at
4.3-IV0 (a verified no-op for a same-series pair), then the binary-only rollback
to the recorded committed pins — the officially supported downgrade path (no
metadata changes between the two versions inside the series; a cross-series
downgrade is refused, never attempted).

Phases: **P** pre-flight (node/K8s floor, operator Ready + the live supported
version map, CR Ready at the committed pins — pins recorded as the rollback
target, target supported + digest verified, HA overlay in effect, baseline
surface counts, smoke gate green) -> **B** baseline drill surface + ledger
(scratch topic/user/client pod on the CURRENT image; acks=all produce +
consume-verify on the current pair; the stability consumer group starts,
bounded 1800s, spanning the whole run) -> **U** rolling upgrade (version+image
merge patch ONLY; per-pod replacement monitoring — new uid + target image +
Ready; mid-roll probes inside the non-ready window: ISR >= minISR, zero
leaderless, an acks=all batch acknowledged, the stability group described;
post-roll assertions; the ledger on the mixed pair — current tools <-> target
brokers) -> **C** client upgrade (the client pod moves to the target image;
ledger on the new pair) -> **R** rollback (R1 downgrade guard: REFUSES when
`metadataVersion` drifted — a cross-series downgrade is not automatic; patch
back to the recorded pins; the same monitoring; the ledger on the reverse
mixed pair; smoke gate; the client pod restored) -> **X** finalize (final
health at the committed pins, pin-restoration assertion, explicit scratch
cleanup + zero-residue counts).

Every stage runs the committed promotion gate (`kafka-smoke.sh`) after the
baseline, after the upgrade and after the rollback. The drill never touches the
committed topics/users: a dedicated scratch surface
(`agentflow.s15-51-upgrade-drill.v1`), a hardened digest-pinned client pod and
the narrowest scratch ACLs (Write/Read/Describe/DescribeConfigs on one topic,
Read/Describe on one group prefix); the client config is assembled inside the
pod (no credential material is ever printed). Everything scratch is deleted by
an EXIT trap on every exit path plus the asserted cleanup in finalize. Exit 0 —
all phases passed (skips reported, never faked); exit 1 — a phase failed,
diagnostics printed; exit 2 — usage / missing tool / unreachable cluster.
Safe to re-run: the rollback restores the committed pins and finalize asserts
zero residue.

```bash
bash scripts/k8s/kafka-upgrade-drill.sh
bash scripts/k8s/kafka-upgrade-drill.sh --target-version 4.3.1 --target-image-digest <sha256>  # custom target
bash scripts/k8s/kafka-upgrade-drill.sh --help
```

**Honest limits.** kind is a SINGLE node: the 3-broker roll is a pod-level
demonstration on one host; the timings are warm-kind observations — an
accounting envelope, never production guarantees. The rehearsed pair is
4.3.1 <-> 4.3.2 (same metadata series); a cross-series upgrade changes
`metadataVersion` and loses the automatic rollback (runbook §5) — the drill
refuses that shape by design (the R1 guard). ISR/leaderless observations are
sampled on a bounded probe cadence (~every 20s), not continuously — a violation
between samples would be missed; the deterministic claims are the post-roll
assertions and the ledgers. The measured evidence lives in
[`docs/runbooks/kafka-upgrade.md`](../docs/runbooks/kafka-upgrade.md) §7.

## `e2e-happy-path.sh` (S16-02)

The demo-workflow E2E gate against the live local stack — the retrieval/ingestion
counterpart of `e2e-approval.sh` (same phase structure and helpers; that script is
the approval-lifecycle gate). It drives the whole S16-02 demo path over real HTTP
with real Keycloak tokens — no DB access at all — and proves the journey end to
end:

```bash
bash scripts/e2e-happy-path.sh          # stack + app must already be up (the script header carries the exact boot property set)
APP_BASE_URL=http://localhost:8081 bash scripts/e2e-happy-path.sh   # non-default app port
APP_LOG=/path/to/app.log bash scripts/e2e-happy-path.sh             # a failing phase dumps the app-log tail
```

Phases: **0** preflight (compose containers healthy, app reachable, test tokens
acquired) → **1** setup (ADMIN creates a knowledge base, 201) → **2** upload (the
three demo PDFs, 202 each; the ingestion pipeline with Ollama embeddings brings
them to INDEXED) → **3** workflow (ADMIN creates a definition, pins a draft version
from the demo graph, activates it) → **4** run (MEMBER starts a run with an
Idempotency-Key, 202; the worker drives it to SUCCEEDED) → **5** verify (MEMBER
reads `GET /runs/{runId}/steps` — 3 SUCCEEDED steps, calculator result 4200,
grounded retrieve citations, finalize summary — and `GET /runs/{runId}/result`,
the FINALIZE answer) → **6** isolation (the tenant-B member sees Tenant-A run/
document ids denied identically to unknown-id requests — 403 authorization where
the probe lacks the route permission, the gate preceding the tenant mask, and 404
not_found where it holds it; the no-tenant member is rejected non-2xx) → **7**
summary (phase results table with timings on success; a FAIL exits non-zero at the
failing phase).

Prerequisites (the script header carries the exact boot property set): the core +
messaging + identity + ai-local compose profiles up (the Kafka EXTERNAL listener
reachable at `localhost:10092`), Flyway applied explicitly (`./gradlew
flywayMigrate` — never on startup), test users + demo tenants seeded
(`scripts/create-test-users.py`), `KEYCLOAK_TEST_PASSWORD` in the git-ignored
repo-root `.env` (parsed, never sourced, never printed), the `nomic-embed-text`
model pulled into the Ollama container, and the app running with the S16-02 demo
property set — worker loops enabled, `agentflow.worker.tenants` listing the
tenant-a UUID (otherwise the run stays QUEUED forever), `storage.enabled=true`,
Kafka producer bootstrap `localhost:10092`, embeddings via the Ollama endpoint.
The booting shell must export the `AGENTFLOW_*` endpoints from `.env` with the
carriage returns stripped — a stray `\r` inside a URL fails URI parsing at boot.

**Honest limits.** Single-host local stack — a demo-journey gate, never a
production claim. Run artifacts (KB, definitions, versions, runs, documents) are
left behind by design; every run uses a unique suffix, so re-running is safe. The
isolation phase asserts the denial SHAPE (known-vs-unknown ids indistinguishable),
not the full ACL matrix — the security test suites own that. `phase_fail` exits at
the first failing phase, so the summary table renders only on a full pass.

## `e2e-approval.sh` (S16-03)

The HUMAN_APPROVAL lifecycle E2E gate against the live local stack — the
approval-side counterpart of `e2e-happy-path.sh` (same phase structure and
helpers; that script is the retrieval/ingestion demo journey). It drives real
HTTP with real Keycloak tokens, API-based approval discovery and read-only
audit-row observation, and proves the S16-03 acceptance over the full
lifecycle:

```bash
bash scripts/e2e-approval.sh          # stack + app must already be up (the script header carries the exact boot property set)
```

Phases: **0** preflight (containers healthy, app reachable, 3 tokens, read-only
psql audit observation live, the Ollama embedding model present) → **1** KB create (ADMIN, 201) →
**2** upload (the Q1 demo PDF as a content-unique per-run copy, 202, then the
ingestion pipeline brings it to INDEXED via Ollama embeddings) → **3** workflow
(two definitions activated: RETRIEVE_CONTEXT → HUMAN_APPROVAL → TOOL_CALL
(calculator 3400 + 800 = 4200) → FINALIZE, the second gate carrying
`expirySeconds: 20`) → **4** approve (MEMBER starts the run with an
Idempotency-Key; WAITING_FOR_APPROVAL; the approval is discovered via
`GET /runs/{runId}/approvals` (id, status, action and expiry over HTTP); the
MEMBER decision is denied 403 — no `run:approve`; the ADMIN approves; SUCCEEDED with the gate SUCCEEDED, the tool
result 4200, one APPROVE audit row; a repeat decision with the SAME key replays
200 without a second decision) → **5** reject (the ADMIN rejects; FAILED, the
gated side effect never executes, one REJECT audit row) → **6** expiry (no
decision; the 2 s sweep expires the 20 s gate and fails the run within a 120 s
budget; one EXPIRE audit row under the stable service principal) → **7**
isolation (the tenant-B member deciding on / reading the tenant-A approval
renders denials identical to unknown-id requests — the single 403/404 policy) →
**8** summary (phase results table on success; a FAIL exits non-zero at the failing phase).

Prerequisites (the script header carries the exact boot property set): the
core + messaging + identity + ai-local compose profiles up, Flyway applied,
test users created (`scripts/create-test-users.py`), `KEYCLOAK_TEST_PASSWORD`
in `.env`, the `nomic-embed-text` model pulled into the Ollama container, and
the app running with the demo property set PLUS the approval-expiry sweep keys
(`--agentflow.worker.approval-expiry-enabled=true
--agentflow.worker.approval-expiry-fixed-rate-ms=2000` — without them the
expiry journey times out by design). The preflight fails fast with the remedy
when a prerequisite is missing — including the model check, because a missing
model otherwise dead-letters the ingestion event and stalls phase 2.

**Approval discovery + read-only audit observation.** The approval id, its
status, its action summary and its expiry deadline are discovered through
`GET /runs/{runId}/approvals` (the S16-03 follow-up endpoint; plan D2's
read-only psql discovery is gone). The audit rows remain read-only DB
observation — no audit read surface exists (D5: the run-read family, this
endpoint included, is not audited), so the script reads the `audit_events`
rows via `docker exec agentflow-postgres psql` with SELECT-only statements
(the helper refuses outright anything else). Credentials come from the
postgres container's own environment / the compose `.env` / the compose
defaults; the in-container unix socket needs no password, so no secret is ever
read, passed or printed.

**Honest limits.** Single-host local stack — a demo-journey gate, never a
production claim. Run artifacts (KB, definitions, versions, runs, documents,
DLQ rows from failed attempts) are left behind by design; every run uses a
unique name suffix (`date +%s`), so re-running is safe. The isolation phase
asserts the denial SHAPE (known-vs-unknown ids indistinguishable), not the full
ACL matrix — the security test suites own that. The EXPIRE audit actor is the
stable service principal `agentflow-worker` (the sweep's fencing identity), not
a human account.

## `e2e-recovery.sh` (S16-04)

The crash-recovery E2E gate against the live local stack — the recovery-side
counterpart of `e2e-happy-path.sh` / `e2e-approval.sh` (same phase structure and
helpers). It proves the S16-04 acceptance (ADR-031) over real HTTP, real
Keycloak tokens and read-only psql observation: start a run with enough steps
to stretch its `RUNNING` window, **kill the app/worker JVM mid-step**, restart
it, and observe that the run re-claims, re-queues the orphaned step
(`step.requeued`), concludes the killed attempt `INCOMPLETE`, and **reaches
`SUCCEEDED`** — with the pre-death checkpoints intact and no duplicate
transitions. Two valid passes (kill landed mid-step + every recovery assertion
held) are required; degenerate attempts (the kill missed the mid-step window)
are retried within a bounded per-pass budget.

```bash
bash scripts/e2e-recovery.sh          # stack + app must already be up (the script header carries the exact boot property set)
APP_BASE_URL=http://localhost:8081 bash scripts/e2e-recovery.sh   # non-default app port
APP_LOG=/path/to/app.log bash scripts/e2e-recovery.sh             # a failing phase dumps the app-log tail
```

Phases: **0** preflight (compose containers healthy, app reachable, the app
JVM locatable for the kill/restart, 2 tokens, read-only psql observation live)
→ **1** workflow (ADMIN creates + activates the demo graph: `N_STEPS` chained
`TOOL_CALL` (calculator) steps + 1 `FINALIZE` — dependency-free, repeatable
node types; the chain stretches the run's `RUNNING` window so the kill lands
mid-step) → **2** recovery passes (per pass: MEMBER starts a run with an
Idempotency-Key → psql poll until a step is observed **mid-step** (`RUNNING`
with the `attempt_started_at` crash-window marker; the kill fires on that
observation, inside step execution, never between steps) → **kill the
app/worker JVM immediately, without a grace period** (force-kill — `taskkill`
on Windows with both git-bash flag forms tried, `kill -9` elsewhere — a crash,
not a graceful shutdown) and verify the process is gone → snapshot the state
at death (the authoritative snapshot: no writes are possible after the kill)
→ restart the app, wait for health → observe within one shared
deadline: `lease_epoch` incremented (re-claim), a `step.requeued`
`workflow_events` row, an `INCOMPLETE` `workflow_step_attempt_history` row →
the run reaches `SUCCEEDED` (the re-queued step is re-driven by the PENDING-only
readiness resolver) → verify the G5 facts: pre-death checkpoints intact, no
duplicate `(step_key, attempt)` pairs, the killed step's journey `INCOMPLETE`
then `SUCCEEDED` on consecutive attempts → API observation: `GET /steps` all
SUCCEEDED, `GET /attempts` shows the `INCOMPLETE` record, `GET /result` reads
back) → **3** summary (phase results table; exit 0 only when
`VALID_PASSES_REQUIRED` valid passes were completed).

Prerequisites (the script header carries the exact boot property set): the
core + messaging + identity compose profiles up (the demo graph needs no
KB/LLM — the `ai-local` profile is not required), Flyway applied explicitly
(`./gradlew flywayMigrate` — never on startup), test users created
(`scripts/create-test-users.py`), `KEYCLOAK_TEST_PASSWORD` in `.env`, and the
app running with the worker loop + recovery enabled and the tuned
lease/recovery bounds: `--agentflow.worker.lease.duration-seconds=5`,
`--agentflow.worker.lease.heartbeat-interval-seconds=1`,
`--agentflow.worker.recovery-fixed-rate-ms=1000` (the real recovery-scan knob —
`lease.recovery-interval-seconds` is javadoc-only),
`--agentflow.worker.poll-interval-ms=500`, `--agentflow.storage.enabled=true`,
Kafka producer bootstrap `localhost:10092`. The script's restart reuses the
same property set. Tuning lives in one block at the top of the script
(`N_STEPS=80`, poll cadence, budgets, `MAX_ATTEMPTS_PER_PASS`) — spike-derived
values, calibrated against the live stack (2026-12-13: ~27 ms/step chain,
~270 ms per `docker exec` psql round-trip → the kill fires immediately on the
observation), overridable via environment variables.

**Single-process kill/restart model (D2=a).** The local profile runs the API
and the workflow worker in ONE JVM (bootRun); killing it also takes the API
down for the kill window. The recovery path under test is identical because
ALL run state lives in PostgreSQL (invariant 2) — the lease, the step
checkpoints and the attempt history are in the database, not in the process.
PostgreSQL is a container and is never touched: the psql access is SELECT-only
observation (the helper refuses outright anything else), over the
in-container unix socket with no password, so no secret is ever read, passed
or printed.

**What the live demo proves vs what the ITs prove.** The fix's live
stale-writer behaviour — a stale/non-lease owner's writes refused (`409`), a
duplicate re-claim / repeat reconcile pass a no-op, a foreign tenant's step
404-indistinguishable-from-missing — needs two live JVMs and is asserted by the
integration tests (`WorkflowWorkerCrashRecoveryIT`, `RunLeaseClaimIT`,
`RunLeaseHeartbeatIT`, `WorkflowWorkerConcurrencyIT`). The demo's live
equivalents: the dead owner's JVM process is verified gone, the epoch fence
increments on the re-claim, and no post-death write by the old owner is
observable (checkpoints intact, no duplicates). At-least-once (invariant 3): a
killed step may execute twice; the `INCOMPLETE` history row makes the killed
attempt visible, never a fabricated success (invariant 6).

**Honest limits.** Single-host local stack — a demo-journey gate, never a
production claim. Run artifacts (definitions, versions, runs) are left behind
by design; every run uses a unique name suffix (`date +%s`), so re-running is
safe. The only destructive act is the intentional mid-run JVM kill (the demo's
subject). Degenerate attempts leave their run behind in whatever state it
reached (a fresh run is started for the retry). If the script dies while the
app is down, the cleanup trap prints the reminder to bring it back with the
header property set.

## `e2e-tenant-isolation.sh` (S16-05)

The tenant-isolation E2E gate against the live local stack — the isolation-side
counterpart of `e2e-happy-path.sh` / `e2e-approval.sh` / `e2e-recovery.sh`
(same phase structure and helpers). It builds the full journey in BOTH seeded
demo tenants and proves the S16-05 acceptance over real HTTP with real
Keycloak tokens: no Tenant-A resource is observable from Tenant B (and vice
versa) through every surface the task names — ids, results, citations and
approvals — through the nested run sub-resources (`/steps`, `/result`,
`/approvals`, `/attempts`), the definitions and documents, the workflows list,
a foreign-KB upload, a foreign-workflow run start, RAG retrieval (the
two-`RETRIEVE_CONTEXT` graph: the own-KB node grounds with citations, the
foreign-KB node grounds false with empty citations and leaks no q1 fact — the
symmetric q1/q2-unique indicator scan) and the approval decision/list surfaces,
with the no-tenant-member control (401 — the tenant comes only from the
verified context). Every denial is paired with the unknown-id request under the
same token (the single 403/404 policy); the positive controls (both tenants'
own journeys complete SUCCEEDED with grounded citations) prove the denials are
tenant-scoped masking, not blanket failure.

```bash
bash scripts/e2e-tenant-isolation.sh          # stack + app must already be up (the script header carries the exact boot property set)
APP_BASE_URL=http://localhost:8081 bash scripts/e2e-tenant-isolation.sh   # non-default app port
APP_LOG=/path/to/app.log bash scripts/e2e-tenant-isolation.sh             # a failing phase dumps the app-log tail
```

Phases: **0** preflight (compose containers healthy, app reachable, FIVE tokens
acquired — tenant-a-admin, tenant-a-member, tenant-b-admin, tenant-b-member,
no-tenant-member — read-only psql observation live, both seeded tenant rows
present, the Ollama embedding model present) → **1** tenant-A journey (KB-A,
the q1 demo PDF to INDEXED, definition-A `RETRIEVE_CONTEXT → FINALIZE`
activated, run-A1 by a-member with an Idempotency-Key to SUCCEEDED — grounded
citations in steps/result, positive control A) → **2** tenant-B journey (KB-B,
the q2 PDF, definition-B with TWO `RETRIEVE_CONTEXT` nodes — retrieve-own
(KB-B, q2 query) and retrieve-foreign (KB-A's id, q1 query) — activated,
run-B1 by b-admin to SUCCEEDED; the foreign node renders `grounded=false` with
empty citations and none of the q1-unique facts (3,400 / 1,100 / 26.2% / 3,100
/ 1,650) anywhere in the step outputs or the result; the symmetric check: no
q2-unique facts (4,650 / 3,900 / 1,350 / 10.7% / 29.0%) in run-A1's output;
run-B1 fully readable by tenant-B's admin, positive control B) → **3** probes
A→B (a-member and a-admin hit every Tenant-B surface — the run-read family,
`GET /workflows/{def-B}`, `GET /documents/{doc-B}`, the workflows list (def-B
absent), the upload into KB-B, the run start against def-B; every probe paired
with the unknown-id request under the SAME token) → **4** probes B→A (the
mirror for b-member and b-admin, plus the no-tenant-member control — 401, the
tenant comes only from the verified context, invariant 1) → **5** approval
surfaces (the gated definition-A2 — `RETRIEVE_CONTEXT → HUMAN_APPROVAL →
TOOL_CALL(calculator) → FINALIZE` — run-A2 parked in WAITING_FOR_APPROVAL, the
approval discovered via `GET /runs/{run-A2}/approvals`, the Tenant-B callers
probing the decision POST and the approvals list; cleanup: a-admin approves and
run-A2 reaches SUCCEEDED) → **6** summary (phase results table with timings on
success; a FAIL exits non-zero at the failing phase). Runtime: ~80-90 s for a
green run (the recorded 2026-12-14 runs: ~77 s and ~88 s).

Prerequisites (the script header carries the exact boot property set): the boot
recipe is the `e2e-happy-path.sh` section's recipe PLUS BOTH tenant UUIDs in
the worker loop set — `--agentflow.worker.tenants=11111111-1111-4111-8111-111111111111,22222222-2222-4222-8222-222222222222`
(otherwise Tenant B's runs never complete) — with the core + messaging +
identity + ai-local compose profiles up (the Kafka EXTERNAL listener reachable
at `localhost:10092`), Flyway applied explicitly (`./gradlew flywayMigrate` —
never on startup), test users + the two demo tenants seeded
(`python3 scripts/create-test-users.py`), `KEYCLOAK_TEST_PASSWORD` in the
git-ignored repo-root `.env` (parsed, never sourced, never printed), the
`nomic-embed-text` model pulled into the Ollama container
(`docker exec agentflow-ollama ollama pull nomic-embed-text`), and the app
running with the S16-02 demo property set — worker loops enabled,
`storage.enabled=true`, Kafka producer bootstrap `localhost:10092`, embeddings
via the Ollama endpoint. The booting shell must export the `AGENTFLOW_*`
endpoints from `.env` with the carriage returns stripped — a stray `\r` inside
a URL fails URI parsing at boot.

**Known caveats.** Run artifacts (knowledge bases, definitions, versions, runs,
documents in both tenants) are left behind by design — there are no delete
endpoints; every run uses a unique name suffix (`date +%s`) and the demo PDFs
are uploaded as content-unique per-run copies (a trailing marker after
`%%EOF`), because the upload idempotency key is `(tenant_id, sha256)` — so
re-running is safe. The psql access is SELECT-only observation via
`docker exec agentflow-postgres psql` (the helper refuses outright anything
else; the in-container unix socket needs no password, so no secret is ever read,
passed or printed). Beyond the journeys' own writes the script never touches
the stack; the tokens live in files under the mktemp directory (removed by the
EXIT trap) and are never printed.

**Honest limits.** Single-host local stack — a demo-journey gate, never a
production claim. The isolation probes assert the denial SHAPE
(known-vs-unknown ids indistinguishable) and the single-policy SET, not the
full ACL matrix — the security test suites own that. The route-permission gate
fires BEFORE the tenant mask, so a caller without the route permission renders
403 authorization and a caller holding it the masked 404 (cross-tenant and
unknown-id render identically either way — the S16-02 round-2 lesson). The
positive controls keep the probe honest: both tenants' own journeys complete
SUCCEEDED with grounded citations, and the own-KB retrieval asserts the
citations NON-EMPTY, so a blanket denial cannot pass vacuously. `phase_fail`
exits at the first failing phase, so the summary table renders only on a full
pass.

## `e2e-trace.sh` (S16-06; phase 5 rewritten by S16-21)

The trace-verification E2E gate against the live local stack — the
observability-side counterpart of `e2e-happy-path.sh` / `e2e-approval.sh` /
`e2e-recovery.sh` / `e2e-tenant-isolation.sh` (same phase structure and
helpers). It proves the S16-06 acceptance over real HTTP, real Keycloak tokens
and read-only Tempo API queries: start a run with a **client-generated W3C
`traceparent`**, find its trace in Tempo **by trace id**
(`GET /api/traces/<traceID>`), assert span presence per leg — run-create leg
(`http post /api/v1/runs` root + the Spring Security chain +
`KafkaMessageDeliverer#deliver`, the latter carrying
`correlation_id` = the run id, both parented to the external client span, the
two sibling roots under the client traceparent being legitimate) — worker leg
(S16-21 single-trace model: `WorkflowWorker#executeStep` +
`BoundedToolExecutor#execute` are asserted **inside the same run-create trace**
by trace id, each carrying `correlation_id` = the run id — the worker restores
the run's persisted `request_traceparent`; the old D5 tag-search discovery of
root spans in fresh traces is superseded), ingestion leg
(`DocumentIndexingWorker#handle` + `ResilientEmbeddingModel#embed` under the
upload request's own trace, discovered by `correlation_id` = the document id —
secondary, skip-able) — then run one deterministic failure probe (an
unregistered tool → permanent `tool_policy_denial` → run FAILED, steps/
attempts shape asserted, result endpoint 409, the failure run's trace found by
its own client traceparent), print the PASS/FAIL table with per-phase timings
and the D4 evidence block (exact curl-able queries + recorded trace ids for
every asserted leg — reproducible evidence, no browser), and exit non-zero on
any FAIL.

```bash
bash scripts/e2e-trace.sh          # stack + app must already be up (the script header carries the exact boot property set)
APP_BASE_URL=http://localhost:8081 bash scripts/e2e-trace.sh   # non-default app port
TEMPO_BASE_URL=http://localhost:3201 bash scripts/e2e-trace.sh # non-default Tempo query-API port
APP_LOG=/path/to/app.log bash scripts/e2e-trace.sh             # a hard-failing phase dumps the app-log tail
```

Phases: **0** preflight (compose containers healthy — core stack plus the
observability profile's collector and Tempo — app `/actuator/health` UP, Tempo
queryable via a real `/api/search` probe, 2 tokens via
`scripts/get-user-token.py`, never printed) → **1** knowledge base (ADMIN
creates a KB, uploads the q1 demo PDF as a content-unique per-run copy — 202;
the INDEXED wait is best effort, a slow ingestion pipeline never blocks the
trace gate) → **2** workflow (create + pin + activate the demo graph
RETRIEVE_CONTEXT → TOOL_CALL(calculator) → FINALIZE) → **3** happy run (MEMBER
starts a run with a client-generated traceparent `00-<32 hex>-<16 hex>-01` and
a fresh UUID Idempotency-Key — 202 — and polls `GET /api/v1/runs/<id>` to
`SUCCEEDED`) → **4** run-create-trace (poll `GET /api/traces/<traceID>` until
the OTLP export lands; assert the leg shape: the `http post` span and the
deliver span parented to the client span, deliver `correlation_id` = the run
id, security-chain spans present, span count ≥ 5) → **5** worker-leg-spans
(S16-21 single-trace model: re-poll `GET /api/traces/<traceID>` — the
run-create trace — until ≥1 `executeStep` and ≥1 `toolExecute` span appear
**inside it** with `correlation_id` = the run id; the wait reuses
`WORKER_SCAN_BUDGET` because worker pickup is a ~3-4 s poll cycle plus OTLP
export lag; the worker spans are ADDITIVE and never invalidate phase 4's shape
checks; `ResilientChatModel#chat` is reported N/A, not asserted — the demo
graph has no chat step) → **6** ingestion-leg (tag search keyed on the document id; a
miss is SKIP, never a fabricated PASS) → **7** failure-probe (deterministic denial workflow pinned +
activated, fresh traceparent, run FAILED, step `tool_policy_denial` /
finalize SKIPPED / attempts FAILED / result 409, failure trace by id + its
informational in-trace worker-leg evidence) → **8**
evidence + summary table (non-zero exit on any FAIL).

Overridable budgets (seconds): `DOC_POLL_BUDGET` (default 300),
`RUN_POLL_BUDGET` (90), `TRACE_POLL_BUDGET` (90), `WORKER_SCAN_BUDGET` (150),
`INGESTION_SCAN_BUDGET` (90).

Prerequisites: the same live-stack recipe as `e2e-happy-path.sh` — profiles
core + messaging + identity + ai-local **plus observability** (the OTel
collector on 4318, Tempo's query API on 3200, the Kafka EXTERNAL listener on
10092), `./gradlew flywayMigrate`, `python3 scripts/create-test-users.py`,
`KEYCLOAK_TEST_PASSWORD` in the git-ignored repo-root `.env` (parsed, never
sourced or echoed), the `nomic-embed-text` model pulled into Ollama — and the
app booted with the S16-02 demo property set. Tracing export needs no extra
flag: the local profile points the OTLP exporter at the full endpoint
`http://localhost:4318/v1/traces` (`management.tracing.export.otlp.endpoint` in
`application-local.yml`, overridable via `AGENTFLOW_OTLP_ENDPOINT`) and sampling is
1.0 — the live gate fixed this property from a dead common key (WS4 record in the
devlog).

**Failure semantics.** A deliberate deviation from the sibling gates:
journey-blocking setup errors (preflight, KB, workflow, run creation, terminal
state) use `phase_fail` — the script exits at the first one, like the
precedent. Trace-ASSERTION failures use `phase_fail_soft` — they are recorded
in the table and the run continues, so the PASS/FAIL table always renders and
the exit code reflects every failing assertion, not just the first. SKIP rows
(the secondary ingestion leg) never affect the exit code.

**Known caveats.** Same artifact policy as the sibling gates: created knowledge
bases, documents, definitions, versions and runs stay in the local database
(there are no delete endpoints); unique name suffixes (`date +%s`) and
content-unique uploads make re-running safe. The worker-leg span names
(`WorkflowWorker#executeStep`, `BoundedToolExecutor#execute`) land with WS1 and
join the run-create trace with S16-21 (the single-trace model) — this script
asserts them in-trace, so a pre-S16-21 app fails phase 5 by design (the gate
requires the single-trace continuity). **Live-verified 2026-12-14 under the old
D5 model: all eight phases PASS** (`bash scripts/e2e-trace.sh` exit 0, run
suffix 1797251484 — the WS4 record in the devlog carries the run history and
the four defects the gate found); the S16-21 phase-5 rewrite is now
**live-verified 2026-12-14 under the single-trace model: all eight phases
PASS** (`bash scripts/e2e-trace.sh` exit 0, run suffix 1797275496 — phase 5
found the worker step/tool spans INSIDE the run-create trace). The Tempo
query surface: trace-by-id (`/api/traces/<id>` — the run-create AND worker-leg
assertion path), the attribute-indexed tag search
(`/api/search?tags=correlation_id=<id>` — the ingestion-leg discovery path,
pinned live by the gate; the spike §2 claim that attribute search was unavailable
was wrong) and the plain window search (inventory only — newest-first with a
result cap; it historically lost leg traces to the lease-recovery scheduler's
noise — finding F1: one root trace per 5 s tick, ~72% of all traces in the
spike window — but S16-23 suppresses that observation by default since
2026-12-16, so the flood is gone; the cap and the inventory-only role remain).
Every worker-leg
assertion keys on span name + the `correlation_id` attribute INSIDE the
run-create trace, never on `rootTraceName`.

## `clean-room-compose.sh` (S16-07)

The clean-room Compose gate (S16-07, P0): prove the local stack comes up from EMPTY Docker volumes using only Git plus explicitly documented local inputs — the acceptance "the launch does not depend on hidden local state". Phases 0–10 in the only safe order:

| Phase | What it runs |
|---|---|
| 0 preflight | docker daemon; `docker compose --file infra/compose/docker-compose.yml --profile core --profile messaging --profile identity --profile ai-local config` valid; env-file presence (values NEVER printed); S3 key coupling (MATCH/MISMATCH only); `KAFKA_CLUSTER_ID` presence; host ports incl. the Windows reserved-range cross-check (`netsh interface ipv4 show excludedportrange protocol=tcp`) — BEFORE the wipe |
| 1 wipe | ONLY with `--wipe`: prints the exact `agentflow-*` volume list from `docker-compose.yml` (11 volumes), then `docker compose down` + an explicit `docker volume rm` per volume; refuses to touch anything outside the printed list |
| 2 bring-up | `docker compose up -d` (the same four profiles); waits until all 8 containers report healthy |
| 3 smoke | `bash scripts/smoke-local.sh --profile core --keep` — `--keep` is mandatory: the default smoke teardown would remove the stack the later phases need |
| 4 migrations | `./gradlew flywayMigrate` (Flyway is an explicit step, never on startup) |
| 5 seeding | `python3 scripts/create-test-users.py` with `KEYCLOAK_TEST_PASSWORD` parsed per-command from the root `.env` — never sourced, never printed |
| 6 model | `nomic-embed-text` presence (`docker exec agentflow-ollama ollama list`), bounded-retry pull (~274 MB, internet-bound), then the embedding probe asserting the 768-dimension width |
| 7 storage | `bash scripts/garage-provision-bucket.sh` (idempotent) |
| 8 app | prints the exact `.env` export recipe + the bootRun command, then polls `http://localhost:8080/actuator/health` until UP — the script NEVER starts or kills the JVM (the operator owns it) |
| 9 happy path | `APP_BASE_URL=http://localhost:8080 bash scripts/e2e-happy-path.sh` (`--skip-happy` to omit) |
| 10 summary | the PASS/FAIL table with phase timings; non-zero exit at the failing phase; the evidence-log location printed |

`--wipe` contract: without it, phase 1 REFUSES (the destructive phase is skipped and the existing state kept — the run then prints "not a strict clean-room run" in its summary); with it, exactly the 11 named volumes are removed after their list is printed. The app is not part of compose: phase 8 only waits for the operator-started JVM.

Prerequisites: the git-ignored root `.env` (app keys; see [`.env.example`](../.env.example)) and `infra/compose/.env` (`KAFKA_CLUSTER_ID` + port overrides — [`infra/compose/README.md`](../infra/compose/README.md)); Docker Desktop.

Flags: `--wipe` · `--skip-smoke` · `--skip-happy` · `--app-base-url URL` (default `http://localhost:8080`) · `--wait-app-secs N` (phase-8 health budget, default 120) · `-h/--help`.

Known caveats (full list in the report): the ~274 MB Ollama pull is internet-bound after EVERY wipe; Windows reserved-port ranges are cross-checked before the wipe (this host overrides `KAFKA_PORT=10091`); the two-env-files split (`AGENTFLOW_SERVICE_CLIENT_SECRET` must be set in both files); the smoke `--keep` sequencing; run artifacts are left behind by design (no delete endpoints); the image-pull reproducibility is only re-exercised when images are not cached.

Live record: three rounds on 2026-12-15 — the wipe run (phases 0–7 green from wiped volumes; phase 8 orchestration-miss timeout), the port-attribution defect round (fixed forward) and the green full chain (happy path `E2E_EXIT=0`). The acceptance proof is the conjunction of the wipe-to-green run and the full-chain re-run against that same from-zero stack. Details: [`docs/testing/compose-clean-room-report.md`](../docs/testing/compose-clean-room-report.md).

## `clean-room-k8s.sh` (S16-08)

The clean-room Kubernetes gate (S16-08, P0): prove the Kubernetes target deploys from an EMPTY host — no kind cluster, no pre-existing Secrets, no cached deploy state — using only the repository's manifests, charts, scripts and the documented local inputs. The acceptance: "manifests and README are sufficient for a new deployment". The procedure doc is the single source of truth: [the Kubernetes clean-room runbook](../docs/runbooks/kubernetes-clean-room.md) — this script encodes it. Phases 0–10 in the only safe order:

| Phase | What it runs |
|---|---|
| 0 preflight | docker daemon; tools (docker/kind/kubectl/helm + versions); `infra/kind/kind-config.yaml` present; the root `.env` required keys (presence per key — grep/cut, never source, never echo), incl. `AGENTFLOW_SERVICE_CLIENT_SECRET` (the smoke `--acquire-token` identity path); cluster-absent or `--reuse-cluster` — BEFORE the wipe |
| 1 wipe | ONLY with `--wipe`: `kind delete cluster --name agentflow-local` — the cluster IS the state; no docker volume is touched; any broader removal is refused |
| 2 cluster | `bash scripts/kind-cluster.sh up` (single control-plane, digest-pinned node image; node Ready gate) |
| 3 out-of-band Secrets | the consolidated creation commands (`agentflow-local-secrets` redis password, `agentflow-redis-secret` redis conf, `agentflow-garage-secret` bootstrap, `agentflow-keycloak-secret` chart) — create-if-missing, values generated locally or read per-command from the root `.env`, never printed; presence checks only |
| 4 infra charts | redis → keycloak → garage (`helm upgrade --install` per chart, each with its pinned values) → `bash scripts/garage-provision-k8s.sh` (bucket + runtime key + the runtime Secret) — BEFORE the data platform: the backup provisioning in phase 5 shells into the running Garage StatefulSet |
| 5 data platform | CNPG operator (helm, pinned chart 0.29.2, `cnpg-system`) → Ready → cert-manager (v1.21.3) + the Barman plugin (chart 0.9.0, `cnpg-system`) → `infra/postgresql/cluster/namespace.yaml` → the backup credential chain (`garage-provision-k8s.sh` backup call + ObjectStore + ScheduledBackup) → `cluster-local.yaml` → `kubectl wait` the cluster → `bash scripts/bootstrap-roles.sh --release-namespace agentflow-local` (it creates the role Secrets + the CA mirror itself) |
| 6 kafka | the step-0 namespace → Strimzi operator (helm, pinned 1.3.1, `strimzi-system`) → `kubectl kustomize infra/kafka \| kubectl apply -f -` → `kubectl -n agentflow-kafka wait --for=condition=Ready kafka/agentflow-kafka` → `bash scripts/k8s/kafka-smoke.sh` → `bash scripts/kafka-provision-k8s.sh` (mirrors — idempotent parity; the app producer stays OFF, demo posture) |
| 7 image | `docker build -f infra/docker/Dockerfile . -t agentflow:<tag>` → `kind load docker-image agentflow:<tag> --name agentflow-local` (a host-side retag alone never reaches the node) |
| 8 app release | the live Argo CD path (default): the pin bumps are already committed+pushed (orchestrator-owned prerequisite) → install Argo CD v3.6.4 (the documented command) → apply `agentflow-project.yaml` (+ the kafka projects/apps per D2/D3) → `kubectl -n argocd get applications -w` to Healthy/Synced. The kubectl/helm drill fallback: `helm upgrade --install agentflow infra/helm/agentflow -n agentflow-local -f infra/helm/agentflow/values-local.yaml` (the pre-install hooks run the SA + the migrations Job; the release fails loudly if a Secret is missing). The script NEVER fights `selfHeal` — the Secrets and the image exist BEFORE the sync (the ordering is a contract) |
| 9 rollout | `kubectl rollout status` on all three role Deployments (label-discovered) + the migrations Job completion wait (`kubectl wait --for=condition=complete`) — the discriminator |
| 10 smoke + diagnostics | `bash scripts/smoke-k8s.sh --acquire-token` (+ `--workflow <id>` — the runner seeds the tenant row and creates + activates the smoke workflow through the API first); on success capture the positive diagnostics too (`kubectl get pods -A`, `helm list -A`, the CNPG surface, the Kafka surface, the migrations Job tail, `kubectl get events`); on failure the smoke script's own log/event collection runs; everything lands in the evidence log under the native temp dir |

After phase 10 the runner prints the PASS/FAIL summary (not a numbered phase): per-phase results with timings, the non-zero exit at the failing phase, the evidence-log location (native path).

`--wipe` contract: without it, phase 1 REFUSES (the destructive phase is skipped and the existing cluster kept — the run then prints "not a strict clean-room run" in its summary); with it, exactly `kind delete cluster --name agentflow-local` runs — the cluster name is pinned, the cluster IS the state, and no docker volume is touched; any broader docker removal is refused.

Prerequisites: Docker Desktop with cgroup v2 (the `scripts/kind-cluster.sh` contract); kind/kubectl/helm/docker on PATH; the git-ignored root `.env` carrying `AGENTFLOW_SERVICE_CLIENT_SECRET` (presence check only — see [`.env.example`](../.env.example)); internet pulls (chart repos, images, the Argo CD install manifest + the Application sources at the pushed pins). The live Argo CD path carries a commit+push prerequisite (the Applications pull from GitHub) — an explicit user command at that phase; the kubectl/helm drill path does not.

Flags: `--wipe` (required for the clean-room mode; kind delete refuses without it) · `--reuse-cluster` · `--skip-kafka` (only if D2 allows a reduced run) · `--skip-smoke-token` · `--app-tag` (default `local`) · `--wait-*-secs` budgets · `--help`.

Known caveats (full list in the runbook + the report): a single-host kind gate, never a production claim; kindnet does not enforce NetworkPolicy (the rendered policies are gate-validated, never asserted live); the producer-OFF posture (the Kafka transport is proven by `scripts/k8s/kafka-smoke.sh`, the app never publishes — runs are DB-polling driven); cached images are not a reproducibility proof (the report records re-pulled vs cached); the happy-path RAG/indexing is a registered follow-up (no in-cluster embedding provider exists; the fake provider is forbidden in kubernetes profiles); single-node kind resource pressure — budgets are envelopes, never silently raised; Windows host quirks (port-forward/exec, cgroup v2, native temp paths).

Live record: the round-6 (2026-12-15) green run — [`docs/testing/kubernetes-clean-room-report.md`](../docs/testing/kubernetes-clean-room-report.md): CLEAN-ROOM KUBERNETES: PASS (run suffix 1797337483), 12 passed / 0 skipped / 0 failed, run d8917917-e1ed-4431-9824-eb334910c851 reached SUCCEEDED. Every number there traced to the evidence logs.

## `check-dev-bypasses.sh` (S16-09)

The development-bypass audit gate — the CI pin of the S16-09 audit outcome
(zero unplanned review markers, zero development bypasses in prod-like
profiles). It is a deterministic grep gate over the tracked tree: no live
stack, no Gradle, no network. It is read-only over the repository except for
its own scratch dir under the native temp dir (deleted on exit).

```bash
bash scripts/check-dev-bypasses.sh              # normal mode: assert all four rules GREEN on the real tree
bash scripts/check-dev-bypasses.sh --self-test  # plant one synthetic violation per rule, prove the gate fails on it, re-assert the real tree GREEN
bash scripts/check-dev-bypasses.sh --help
```

Four rules, fail-closed:

1. **Review markers** — the four review-marker tokens — todo / fixme / hack
   / xxx (the gate matches their UPPERCASE tokens, case-sensitively and
   word-bounded) — over every tracked file under `apps/`, `infra/` and
   `scripts/` (`git grep` semantics — tracked files only, `.gitignore`
   honored). Word boundaries are required: a non-boundary xxx matches
   mktemp `XXXXXX` templates; case-insensitivity matches `withAcks` in test
   code. The inline allowlist (file + rationale comment) is expected EMPTY —
   every future exemption is a deliberate, commented decision. (This
   section spells the tokens lowercase on purpose — the gate scans
   `scripts/` itself, and this file lives there.)
2. **Bypass shapes in production code** — over the `src/main` trees of both
   Gradle subprojects (`apps/agentflow-app`, `apps/agentflow-mcp-lab`):
   custom trust managers (`X509TrustManager`), `HostnameVerifier`,
   `@CrossOrigin`, `allowedOrigin(Patterns)`, `sslmode=disable`,
   `verify=false` / `verify_false`, `skip-tls` / `skip_tls` and
   mock/test/fake-principal shapes. The patterns target structural positions
   so javadoc prose cannot trip them; the allowlist is expected EMPTY.
3. **Compose credential defaults are local-only** — every credential-shaped
   `${VAR:-default}` in `infra/compose/docker-compose.yml` (`PASSWORD` |
   `SECRET` | `TOKEN` | `ACCESS_KEY` | `PRIVATE_KEY` in the var name) must
   carry a `local` marking comment (case-insensitive) within the 14 lines
   above — the per-entry blocks the file already carries; the file header
   states the file-level rule. Usernames, database names and ports are not
   credential material and are out of scope; `${VAR:?required}` shapes (no
   default — e.g. `KAFKA_CLUSTER_ID`) never match.
4. **Helm values carry name-only references** — over `infra/helm/**/values*.yaml`:
   credential-shaped keys (password / passwd / secret / token / apikey /
   api_key / access_key) never carry a non-empty literal value — only
   name-only references (`secretRef(s)`, `caSecretRef`,
   `credentialsSecretPrefix`, `migrations.secretRef`, …), empty values or
   placeholder shapes (`CHANGEME` / `<...>` / `${...}`); the known
   local-default literals (`agentflow-dev`, `local-dev-m2m-secret-rotate-me`,
   standalone `admin`) never appear as values. This is a fast values-file
   shape check — it COMPLEMENTS the full-render credential scan of
   `check-helm-secrets.sh` (S15-09, the `helm-secret-gate` job) and never
   duplicates it.

The `--self-test` mode plants one synthetic violation per rule under a
scratch dir (NEVER in the real tree; removed on exit), proves each rule
detects its planting, then re-asserts the real tree is GREEN — a gate that
cannot fail is not a gate. In normal mode the same plantings run after the
real-tree rules (detect-only), so a green run proves both directions. Rules
1, 2 and 4 additionally assert a non-empty scope (S16-34): zero files
enumerated by a rule's pathspec fails the gate with exit 1, and `--self-test`
plants one empty-pathspec probe per rule (empty stdin) to pin that assert.

Exit codes: 0 — all four rules green (normal mode) / every planting detected
and the real tree green (`--self-test`); 1 — a violation (normal mode prints
file:line + the rule + a one-line remediation hint; self-test mode prints the
failed expectation); 2 — usage error. The same gate runs in the CI
`dev-bypass-gate` job (`.github/workflows/security.yml`).

## `build-release-image.sh` (S16-16)

The release image build + SBOM + manifest record — the S16-16 release tooling. It builds
`agentflow:<TAG>` from a **clean checkout at the tag** (the clean-tree guard plus the recorded
commit SHA are the "image <-> commit" acceptance guarantee), stamps the image with the OCI
release identity labels (`revision`/`version`/`created` via the Dockerfile's stage-scoped build
args — empty defaults keep every other build command unchanged), reads the labels back with
`docker inspect` inside the script (the readback is the acceptance evidence, not the build's
exit code), and records the publication manifest + two CycloneDX SBOMs under `release/<TAG>/`:

```bash
bash scripts/build-release-image.sh v0.9.4-rc.1
```

Prerequisites: the Docker daemon up; a clean git checkout at the target tag (a worktree at the
tag — detached HEAD fine, no branch name assumed); no trivy installation required — the binary
is resolved from `$TRIVY_BIN`, then PATH, then a pinned download
(`trivy_0.76.2_windows-64bit.zip` into `$LOCALAPPDATA/trivy`, the downloaded version must equal
the pin — the pin is the contract).

What it produces: the labeled image `agentflow:<TAG>`; `release/<TAG>/manifest.json` (commit,
image **config** digest — no registry push exists, so there is no registry manifest digest —
jar sha256, per-SBOM sha256 + size, build command, timestamps); `sbom-fs.cdx.json` +
`sbom-image.cdx.json`. An SBOM over ~10 MB is recorded with its size + a follow-up warning,
never a failure. The script performs no git write, no push, no tag creation, no registry push,
and writes no log file (the orchestrator captures stdout/stderr). The full procedure —
publication order, immutability rules, the manifest schema — is
[docs/deployment/release.md](../docs/deployment/release.md).
