# S16-08 WS-A recon addendum — clean-room Kubernetes runner

Status: WS-A recon deliverable (2026-12-15). Companion to
`docs/superpowers/plans/2026-12-15-s16-08-clean-room-kubernetes-test.md` (§6.1 script
contract). Everything below was re-verified against the working tree at HEAD `0fee5bf`
during this session; the runner script `scripts/clean-room-k8s.sh` implements the §6.1
contract and the facts in this file.

## (a) Out-of-band Secret creation commands — verified against the chart readers

Each command below names the Secret and the exact key(s) the chart's template actually
reads (`secretRef` / `envFrom` / volume mount). The runner (phase 3) creates them only
when absent (an existing Secret is never overwritten — it is the source of truth);
values are generated locally, carried only by 600-perm temp files, and never printed.

| Secret | Reader (template + values) | Keys | Creation command (runner phase 3) |
|---|---|---|---|
| `agentflow-redis-secret` | `infra/helm/redis/templates/deployment.yaml` mounts `secretRef.name`/`secretRef.key` read-only at `/etc/redis/redis.conf`; the container command is `redis-server /etc/redis/redis.conf` — the conf file IS the whole config. Defaults in `infra/helm/redis/values.yaml`: name `agentflow-redis-secret`, key `redis.conf`. | `redis.conf` | `kubectl --namespace agentflow-local create secret generic agentflow-redis-secret --from-file=redis.conf=<tmp>` where `<tmp>` carries the contract file from `infra/helm/redis/README.md`: `bind *` / `protected-mode no` / `requirepass <local-redis-password>` / `appendonly no` / `save ""`. |
| `agentflow-local-secrets` | `infra/helm/agentflow/values-local.yaml` — every role's `secretRefs` list includes it (`optional: false`); the app consumes `AGENTFLOW_REDIS_PASSWORD` (must equal the redis `requirepass` above — same local-demo password, two surfaces). | `AGENTFLOW_REDIS_PASSWORD` | `kubectl --namespace agentflow-local create secret generic agentflow-local-secrets --from-file=AGENTFLOW_REDIS_PASSWORD=<tmp>` (the values-local.yaml comment documents the `--from-literal` variant; the runner uses `--from-file` so the value never rides in argv). |
| `agentflow-keycloak-secret` | `infra/helm/keycloak/templates/deployment.yaml` — `envFrom: secretRef: name: {{ .Values.secretRef.name }}`; `infra/helm/keycloak/values.yaml` default `secretRef.name: agentflow-keycloak-secret` (SINGULAR). Every key becomes an env var; the realm's `${AGENTFLOW_SERVICE_CLIENT_SECRET}` placeholder resolves from the Secret-mounted env at `--import-realm` time. | `AGENTFLOW_SERVICE_CLIENT_SECRET`, `KEYCLOAK_ADMIN_USER`, `KEYCLOAK_ADMIN_PASSWORD` | `kubectl --namespace agentflow-local create secret generic agentflow-keycloak-secret --from-file=AGENTFLOW_SERVICE_CLIENT_SECRET=<tmp> --from-file=KEYCLOAK_ADMIN_USER=<tmp> --from-file=KEYCLOAK_ADMIN_PASSWORD=<tmp>`. The client-secret value is read per-command from the root `.env` (the only secret source `scripts/get-service-token.sh` accepts); the two admin values are generated locally. **Doc gap (flagged for WS-B, not fixed here):** `infra/helm/keycloak/README.md` line 54 shows `agentflow-keycloak-secrets` (PLURAL) — the chart values and the deployment reader use the singular name; a plural-named Secret would silently miss the envFrom. The runner uses the singular name the chart actually reads. |
| `agentflow-garage-secret` | `infra/helm/garage/templates/statefulset.yaml` — `envFrom: secretRef: name: {{ .Values.secretRef.name }}, optional: false`; default `agentflow-garage-secret`. The bootstrap (`defaultBucket: true`) creates the demo bucket + default key from these env values at boot; `rpc_secret` arrives here as an env reference, never in `garage.toml`. | `GARAGE_DEFAULT_ACCESS_KEY`, `GARAGE_DEFAULT_SECRET_KEY`, `GARAGE_RPC_SECRET` | `kubectl --namespace agentflow-local create secret generic agentflow-garage-secret --from-file=GARAGE_DEFAULT_ACCESS_KEY=<tmp> --from-file=GARAGE_DEFAULT_SECRET_KEY=<tmp> --from-file=GARAGE_RPC_SECRET=<tmp>` (the `infra/helm/garage/README.md` command, verbatim shape). Generated shapes mirror the Compose defaults: access key 30 alphanumeric chars, secret/rpc 64 hex chars. |

Created by the existing provisioning scripts (the runner INVOKES them, never reimplements):

| Secret | Creator | Keys / notes |
|---|---|---|
| `agentflow-migrator-credentials`, `agentflow-app-credentials` (CNPG side, `agentflow-data`) + release-namespace mirrors `agentflow-app-credentials` (`AGENTFLOW_DB_PASSWORD`), `agentflow-postgresql-ca-secret` (`ca.crt`), `agentflow-migrator-credentials` (three `FLYWAY_*` keys) | `scripts/bootstrap-roles.sh --release-namespace agentflow-local` (phase 4) | Existing Secrets are never overwritten; random passwords ride only 600 temp files. The release mirrors MUST exist before the app release (the chart's per-role `secretRefs` are `optional: false` and the migration Job reads `agentflow-migrator-credentials`). |
| `agentflow-garage-runtime-secret` (`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY`, `AGENTFLOW_OBJECT_STORAGE_SECRET_KEY`) | `scripts/garage-provision-k8s.sh` (phase 6, after the Garage StatefulSet is Ready) | Least-privilege runtime key (read+write on the bucket only), DISTINCT from the demo bootstrap key; the secret is written only at key creation. |
| `agentflow-kafka-<role>-credentials` (`AGENTFLOW_KAFKA_SASL_JAAS_CONFIG`), `agentflow-kafka-truststore` (`ca.p12`), `agentflow-kafka-truststore-password` | `scripts/kafka-provision-k8s.sh` (phase 5, after the Kafka CR is Ready) | Mirror-parity run per D2=1 even though the local overlay keeps the app producer OFF (`AGENTFLOW_KAFKA_PRODUCER_ENABLED: "false"` in `values-local.yaml` — no role `secretRef` renders the kafka mirrors today); the script is idempotent and the mirrors follow the source on rotation. |

Ordering constraint: the `agentflow-local` namespace must exist before phase 3 (the
runner creates it idempotently — `bootstrap-roles.sh` also creates the release namespace
idempotently, and the app chart's Argo `CreateNamespace=true` option covers the live path).

## (b) Realm role-claim mechanics — how catalogue roles reach the m2m token

Verified chain (realm file → token → app), with the exact files:

1. **Realm role definition**: `infra/compose/keycloak/realm-agentflow.json` declares the
   eight catalogue roles as realm roles (`roles.realm[]`, lines 8-51 of the original) —
   the closed set from `Permission` (`apps/agentflow-app/src/main/java/com/example/agentflow/identity/domain/Permission.java`).
2. **Claim mapping**: the `agentflow` client scope (in every client's `defaultClientScopes`,
   including `agentflow-service`) carries the `realm-access-roles` mapper
   (`oidc-usermodel-realm-role-mapper`, `claim.name: realm_access.roles`, multivalued,
   access-token) — realm roles land in the token as `realm_access.roles[]`.
3. **App-side reading**: `ClaimsToAuthoritiesMapper` (`identity/application/`) reads every
   Map-shaped claim's inner `roles` array (so `realm_access.roles` qualifies) plus a flat
   top-level `roles` claim; only values matching a `Permission` id become authorities
   (deny-by-default, closed catalogue).
4. **Tenant claim**: the `tenant-id` mapper (`oidc-usermodel-attribute-mapper`,
   `user.attribute: tenant_id` → `claim.name: tenant_id`, String, multivalued=false) maps
   the user's `tenant_id` attribute to the `tenant_id` claim; `TenantClaimExtractor`
   requires a well-formed UUID there; `TenantContextResolver` (S04-19) additionally
   requires the id to name a LIVE `ACTIVE` row in the `tenants` table — otherwise an
   identical 401. **Consequence: the tenants row must exist in the in-cluster DB before
   any authenticated call can pass the tenant gate.**
5. **Actor/sub**: `TenantContextResolver.resolve` builds `TenantContext(tenantId,
   jwt.getSubject())`; every audited mutation (`WorkflowDefinitionService`,
   `WorkflowVersionService`, run creation) writes `audit_events.actor_subject NOT NULL`.
   `RealmSubClaimContractTest` (S16-02 WS6) documents that **Keycloak 26 no longer adds
   `sub` automatically** — it comes only from `oidc-sub-mapper`, which lives in the
   `basic` scope this realm's import does not carry. The S16-02 live E2E hit exactly the
   failure: `POST /api/v1/workflows` → 500 (`actor_subject NOT NULL`) because the
   `agentflow-web` token had no `sub`; the fix was an explicit `subject-sub` mapper on
   the web client.

**Gap found (the identity path was broken for m2m):** before this change the realm had
**zero users** and the `agentflow-service` client had **no `protocolMappers`** — so an
m2m token carried no realm roles (no authorities → every matrix-gated endpoint 403/401),
no `tenant_id` (401 at the tenant gate), and no `sub` (500 on every audited mutation —
the exact S16-02 failure mode, on the m2m client instead of the web client).

**Minimal grant the checks need** (from `AccessMatrix` + `smoke-k8s.sh` endpoints):

- check 7 `GET /api/v1/workflows` → `workflow:read`.
- check 8 `POST /api/v1/runs` (no matrix rule — `anyRequest().authenticated()`) then
  `GET /api/v1/runs/{id}` polling → `run:execute` (the run-read family).
- the runner's own creation steps: `POST /api/v1/workflows` + `POST
  /api/v1/workflows/{id}/versions` → `workflow:write`; `POST .../versions/{versionId}/activate`
  → `workflow:activate`. All three are audited → `sub` required as well.
- NOT granted: `document:read`, `document:write`, `run:approve`, `ops:dlq` (no privilege
  creep — the deterministic smoke graph touches none of them).

**Chosen path: (a) realm convergence** — implemented in this change (see the diff of
`infra/compose/keycloak/realm-agentflow.json`, mirrored byte-identically to
`infra/helm/keycloak/realm/realm-agentflow.json`; `RealmSubClaimContractTest` and
`check-helm-keycloak.sh` gate 3 both require byte-identity, and gate 4 requires the
`${AGENTFLOW_SERVICE_CLIENT_SECRET}` placeholder to stay — both hold):

1. a `users[]` entry `service-account-agentflow-service` with
   `serviceAccountClientId: agentflow-service`, `enabled: true`,
   `realmRoles: [workflow:read, workflow:write, workflow:activate, run:execute]`,
   `attributes: {tenant_id: ["11111111-1111-4111-8111-111111111111"]}` (the fixed
   TENANT_A uuid from `scripts/create-test-users.py`, slug `tenant-a`).
2. the `subject-sub` mapper (`oidc-sub-mapper`, `access.token.claim: true`,
   `introspection.token.claim: true`) on the `agentflow-service` client — a byte-shape
   mirror of the `agentflow-web` mapper the contract test already requires.

Import-mechanics evidence (Keycloak 26.8.2, `start-dev --import-realm`): the
`users[]`-entry-for-a-service-account pattern is the documented export/import shape
(`kc.sh export --users` emits service-account users with `realmRoles`; the
keycloak-config-cli issue #878 shows the importer matches the existing
`service-account-<clientId>` user and UPDATEs its roles; Keycloak core fix KEYCLOAK-8779
(PRs merged 2019) handles client-import vs pre-existing service-account-user ordering;
issue #46674 + PR #50071 confirm current-26.x importers are aware of these users).
The declarative user profile's `unmanagedAttributePolicy: ADMIN_EDIT` accepts
`tenant_id` on the import (admin) path — `create-test-users.py` already sets the same
attribute via the admin API.

**Live-run verification signature** (the parent should check this on the first live
run): the m2m token from `scripts/get-service-token.sh` decodes to a payload carrying
`realm_access.roles` = the four granted ids, `tenant_id` = the TENANT_A uuid, and `sub`
= the service-account user id. If a future Keycloak version stops merging the
`users[]` entry into the auto-created service account (the known failure mode is a
duplicate/conflicting import, not a silent skip), the documented fallback is the admin
API: `kcadm.sh add-roles` + `update` of the user's attributes — never a hand-edited
realm in the cluster.

**Compose safety:** the realm file is shared with the Compose profile
(`infra/compose/keycloak` imports the same file); the change is additive (one user, one
mapper) — no existing client, scope or role is modified. `create-test-users.py`
(password-grant demo users) is untouched; path (b) (adapted user seeding for in-cluster
CNPG) was NOT needed: the tenants row the K8s profile needs is seeded by the runner
(phase 10) via the sanctioned in-pod peer-auth path (`kubectl exec -n agentflow-data
<primary-pod> -- psql -U postgres -d agentflow`, the exact command shape the cluster
README's verify section uses), idempotent `INSERT ... ON CONFLICT (id) DO NOTHING`,
mirroring `create-test-users.py`'s demo-tenant rows (local bootstrap only, never a
Flyway seed).

## (c) CNPG + Strimzi install commands as pinned in their READMEs

CNPG (from `infra/postgresql/operator/README.md` + `infra/postgresql/cluster/README.md`):

```bash
helm repo add cnpg https://cloudnative-pg.github.io/charts   # one-time; runner adds conditionally
helm repo update cnpg
helm upgrade --install cnpg \
  --version 0.29.2 \
  --namespace cnpg-system \
  --create-namespace \
  -f infra/postgresql/operator/values.yaml \
  cnpg/cloudnative-pg
kubectl -n cnpg-system wait --for=condition=Available --timeout=120s deployment/cnpg-cloudnative-pg
kubectl apply -f infra/postgresql/cluster/namespace.yaml
kubectl apply -f infra/postgresql/cluster/cluster-local.yaml   # never cluster-ha-test.yaml in parallel
# Cluster Ready gate (the CR surfaces a Ready condition; the runner budgets it with --wait-cnpg-secs):
kubectl -n agentflow-data wait --for=condition=Ready --timeout=<budget>s cluster/agentflow
bash scripts/bootstrap-roles.sh --release-namespace agentflow-local   # defaults: --namespace agentflow-data --cluster agentflow
```

Strimzi (from `infra/kafka/operator/README.md` + `infra/kafka/cluster/README.md` +
`docs/architecture/kafka-kubernetes.md` §11):

```bash
kubectl apply -f infra/kafka/cluster/namespace.yaml            # step 0 namespace BEFORE the operator (watch-scope RBAC)
helm repo add strimzi https://strimzi.io/charts/               # one-time; runner adds conditionally
helm repo update strimzi
helm upgrade --install strimzi \
  --version 1.3.1 \
  --namespace strimzi-system \
  --create-namespace \
  -f infra/kafka/operator/values.yaml \
  strimzi/strimzi-kafka-operator
kubectl -n strimzi-system wait --for=condition=Available --timeout=180s deployment/strimzi-cluster-operator
kubectl kustomize infra/kafka | kubectl apply -f -             # stages 10/20/30/40/50 from the composition root
kubectl -n agentflow-kafka wait --for=condition=Ready kafka/agentflow-kafka --timeout=<budget>s
bash scripts/k8s/kafka-smoke.sh                                # promotion gate A+B (S15-48)
bash scripts/kafka-provision-k8s.sh                            # mirror parity (defaults match the local profile)
```

Both `--version` pins and the `-f .../values.yaml` files are mandatory per the READMEs;
re-applying the exact same command is a no-op (idempotent upgrade). The Strimzi operator
gate is CRD-first: never apply Kafka CRs before the operator is Ready.

## (d) Argo CD pin resolution (git cat-file, verified this session)

- `48a01c0a91bf1c09c61660a02fc4f8d50c6a78db` (= "Merge pull request #337 from
  JavaCoDED78/feat/s15-51-kafka-upgrade-drill"):
  - `git cat-file -e 48a01c0:infra/kafka/operator` → **resolves** (the kafka-operator
    Application's values source path exists at the pin).
  - `git cat-file -e 48a01c0:infra/kafka/kustomization.yaml` → **does NOT exist at the
    pin** (`fatal: path 'infra/kafka/kustomization.yaml' exists on disk, but not in
    '48a01c0...'`). The kafka-cluster Application's `path: infra/kafka` therefore has
    no composition root at the pin — syncing it as-is fails on a live cluster. This
    confirms the proven-broken exclusion; the pin must be bumped before any live kafka
    sync.
- `064eb5972384d5409441078e46a2f4f98e68ec37` (= "Merge pull request #279 from
  JavaCoDED78/feat/s15-13-network-policies"):
  - `git cat-file -e 064eb59:infra/helm/agentflow/values-local.yaml` → **resolves**, but
    at the pin the overlay carries `migrations.enabled: false` — the pin predates the
    DB/migrations/storage/Keycloak wiring. Syncing it as-is deploys an app with no
    Flyway Job (smoke checks 6/7/8 all skip) — the second proven-broken exclusion.
- Both pins are ancestors of HEAD (`git merge-base --is-ancestor` → true for each):
  stale, never ahead of the tree. **The runner leaves the yaml untouched** (deliverable
  4) and reads the pins as-is; with the current pins the live path is correctly
  unreachable and the documented kubectl/helm drill path is what runs.

## (e) What the GitOps gates actually validate — and the two-stage pin-bump flow

`scripts/check-argocd-gitops.sh` (S15-14) over `agentflow-local.yaml`:

- `source.repoURL` must be exactly `https://github.com/JavaCoDED78/agentflow.git`.
- `source.targetRevision` must match `[0-9a-f]{40}` (full lowercase hex, never a
  branch/tag/HEAD) AND **must exist as a commit in the local repository**
  (`git cat-file -t <rev>` must succeed — line 237-239).
- `source.path` must be `infra/helm/agentflow`; `helm.valueFiles` exactly
  `["values-local.yaml"]`; `helm.releaseName` `agentflow`; destination the in-cluster
  API server.
- Sync safety (automated + selfHeal, prune explicitly false, allowEmpty false, only
  `CreateNamespace=true`), the AppProject whitelist vs the rendered kinds, secrets
  hygiene, and self-tests (planted tampering must fail the gate).

`scripts/check-kafka-gitops.sh` (S15-52): the kafka-cluster Application's
`targetRevision` must be a full 40-hex SHA that EXISTS as a commit in this repository;
the composition root `infra/kafka/kustomization.yaml` is validated **against the current
working tree** (`kubectl kustomize infra/kafka` — 17-file local profile set, wave
mapping, 34 rendered resources), NOT against the pinned commit; the operator
Application's values source must be pinned to an existing full SHA.

**Verdict:** both gates check pin FORMAT + LOCAL commit existence only. Neither checks
GitHub resolvability, staleness vs HEAD, or whether the pinned TREE contains the paths
the Application points at. A stale pin therefore passes the gates green while a live
sync fails on content — exactly the state the two pins are in now.

**Two-stage pin-bump flow for the live-run phase (P4)** — a future SHA cannot be
hardcoded now, and the runner never edits the yaml:

1. **Stage 1 — push the changeset.** Commit + push the change set that the live run must
   deploy (realm convergence, runner script, docs) to the canonical repo; note the
   pushed commit SHA `S1`. `S1` is unknowable before the push, so it cannot be baked
   into the manifests in the same commit.
2. **Stage 2 — bump the pins to `S1`.** Update `targetRevision` in
   `infra/argocd/agentflow-local.yaml` (and `infra/argocd/kafka-cluster-app.yaml` for
   the Kafka Application) to `S1` in a follow-up commit (the deliberate-release
   convention the yaml headers describe: "the merge/release PR must bump its
   targetRevision to a commit at which the composition exists"), push it, and let
   `scripts/check-argocd-gitops.sh` + `scripts/check-kafka-gitops.sh` validate the new
   pins (format + local existence).
3. **Apply.** `kubectl apply -n argocd -f infra/argocd/<project>.yaml` then
   `<application>.yaml` (project first — the Application cannot sync without it);
   Argo CD reads the APPLIED Application manifests, so the cluster converges on `S1`
   even if the Git copy of the pin is bumped in the same PR that follows.
4. The runner's phase 8 enforces the same discipline mechanically before choosing the
   live path: pins must be 40-hex, resolve locally (`git cat-file -t`), and be FRESH —
   `git diff --quiet <pin> HEAD -- <application paths>` must be empty (the pinned tree
   must equal HEAD's tree for the synced paths) and the working tree must be clean for
   those paths. Any failure → the documented kubectl/helm drill fallback runs instead
   (with the reason printed), and a stale kafka pin additionally skips the kafka
   Applications (phase 5's kubectl drill already covers the Kafka surface). The runner
   never fights selfHeal: it picks exactly one deploy path per run.

## Flags for the parent (review before the live run)

1. **Identity path (b) above is the headline decision** — realm convergence implemented
   in-tree (additive, compose-safe, both realm copies byte-identical, `sub` mapper
   mirrors the web client). The live-run verification signature is the m2m token payload
   (roles + tenant_id + sub); the kcadm fallback is documented.
2. **Keycloak README secret-name gap** (`agentflow-keycloak-secrets` plural vs the
   chart's singular `agentflow-keycloak-secret`) — flagged, not fixed (outside the WS-A
   allowlist; WS-B territory).
3. **Both Argo CD pins are stale** (proven-broken exclusions re-verified with git
   cat-file) — the runner's live path is unreachable until the P4 two-stage bump; the
   drill path is the default for this run.
4. **`--skip-kafka`** exists as a reduced-run escape hatch only; D2=1 means the default
   run includes the full Kafka surface (the runner records the D2 deviation in the
   summary when the flag is used).
5. **The runner's phase 1 invokes `bash scripts/kind-cluster.sh down`** — the repo's
   idempotent wrapper around `kind delete cluster --name agentflow-local` (the contract
   names the kind command; the sibling `clean-room-compose.sh` convention is to invoke
   the repo script, and `kind-cluster.sh down` IS that script's delete path — no logic
   is reimplemented).
