# `infra/compose/` — local infrastructure as code

Docker Compose files for the runtime stack: PostgreSQL (+ pgvector), Kafka
(KRaft), Redis, Garage and Keycloak, organised by Compose profiles
(`core`, `messaging`, `identity`, `ai-local`, `observability`, `full`).

Images are pinned to immutable tags. Secrets are never committed; local
credentials are kept out of the repository (see `.gitignore`).

Scaffolded in **S01-03**. The core profile's PostgreSQL (S01-12) and Redis
(S01-13) services are present now, plus the `messaging` profile's Kafka (S01-14);
Garage/Keycloak (S01-15) are added in the following tasks, and the profiles are
fully defined in **S01-16**.

Garage (S01-15) is a free, open source (AGPL-3.0) S3-compatible object store.
Unlike the upstream MinIO AIStor, its pre-built images do not require a single
node SUBNET license to unlock S3, so the `core` profile starts an S3 store out
of the box. The service auto-bootstraps a single-node cluster on first start
(`--single-node` applies the cluster layout, `--default-bucket` creates the
`agentflow` bucket and a default S3 key from the environment); the layout,
bucket and key persist in the metadata/data volumes across restarts. See
`docs/adr/ADR-013-s3-object-storage-garage.md`. The S3 API is on `:3900` (configurable
via `GARAGE_S3_API_PORT` in a local `.env`). The RPC secret is injected via
`GARAGE_RPC_SECRET` (never committed); the app's S3 credentials
(`AGENTFLOW_OBJECT_STORAGE_ACCESS_KEY` / `AGENTFLOW_OBJECT_STORAGE_SECRET_KEY`
in the root `.env`) must match the Garage bootstrap key pair here
(`GARAGE_DEFAULT_ACCESS_KEY` / `GARAGE_DEFAULT_SECRET_KEY`, interpolated from
`infra/compose/.env` or the compose defaults — the coupling trap is documented
in `.env.example`). The smoke gate (`scripts/smoke-local.sh`) probes the
S3 endpoint from the Compose network — a probe container on the `agentflow`
network asks `garage:3900` and passes only when the API answers — so a green
smoke run proves the endpoint is reachable from a Compose-network client, not
just the in-container cluster.

## Local env files

Two git-ignored `.env` files feed two different readers — keep them apart:

- **Repo-root `.env`** (copy of [`.env.example`](../../.env.example)) feeds the
  **app**: the `AGENTFLOW_*` / `KEYCLOAK_*` keys that `application-local.yml`
  binds onto the typed `agentflow.*` configuration, plus the test-user password
  the scripts read. It is mixed-format — env-style lines alongside
  properties-style lines (`spring.application.name=...`) — and on Windows it
  often carries CRLF endings, so the scripts parse it key by key and never
  `source` it: dotted keys are not shell identifiers, and a stray `\r` inside a
  value (the S3 endpoint URL is the first to hit it) fails URI parsing at boot.
  See the header of `scripts/e2e-happy-path.sh` for the parsing recipe.
- **`infra/compose/.env`** feeds **Compose interpolation** — the `${VAR:-default}`
  variables declared in `docker-compose.yml`: the required `KAFKA_CLUSTER_ID`
  for `messaging`/`full`, `KAFKA_PORT`, `PROMETHEUS_PORT`, and the `POSTGRES_*` /
  `GARAGE_*` / `KEYCLOAK_ADMIN*` overrides. The Compose project directory is the
  directory of the compose file, so the repo-root `.env` is invisible to Compose
  — keys set only there never reach the stack. `scripts/smoke-local.sh` sources
  `infra/compose/.env` automatically, so the smoke gate needs no extra export.

There is no committed template for `infra/compose/.env`; every key it can carry
is a `${VAR:-default}` interpolation declared in `docker-compose.yml`.

## Running the core profile

```bash
docker compose --file infra/compose/docker-compose.yml --profile core up -d
docker compose --file infra/compose/docker-compose.yml --profile core ps
```

The `postgres` service becomes `healthy` through its healthcheck and keeps data
across restarts via the `agentflow-pgdata` named volume. The `redis` service
(S01-13) also reaches `healthy` via `redis-cli ping`; it persists local
development data through an append-only file (AOF, `appendfsync everysec`) on the
`agentflow-redis` named volume, so it survives a restart. Redis is a cache /
short-lived coordination store, never a source of truth — workflow state lives in
PostgreSQL, so losing Redis must not lose a run. No auth is configured on the
trusted local network; production (Kubernetes) must enable `requirepass` from a
Secret. Stop and remove both with `docker compose ... down` (add `-v` to drop the
volumes too). Real credentials come from a local `.env` (git-ignored); the
defaults are local-only and clearly marked.

## Smoke test (S01-20)

[`scripts/smoke-local.sh`](../../scripts/smoke-local.sh) is the Sprint 1 smoke
test: it starts a Compose profile (default `core`), waits for every service in
that profile to become `healthy` through its compose healthcheck, prints a
per-service summary and tears the stack down. Run it from the repo root to prove
the base stack starts reproducibly from a clean checkout:

```bash
bash scripts/smoke-local.sh                       # core, then down
bash scripts/smoke-local.sh --profile full        # all services, then down
bash scripts/smoke-local.sh --keep                # leave the stack running
```

It is a smoke gate: the script exits non-zero when any service does not become
healthy, and it validates `docker compose config` for the chosen profile first.
For profiles that run Garage (`core`, `full`) the gate additionally probes the
S3 endpoint from the Compose network — a probe container on the `agentflow`
network asks `garage:3900` for a response and passes only when the API answers
with an HTTP status line (an anonymous root request is expected to be denied with
`403 Forbidden` — the bucket is private, `S10-02`; a connection failure fails the
gate). The probe is the `S01-15` readiness contract: the `/garage health`
healthcheck proves the in-container cluster is healthy, this probe proves a
Compose-network client can reach the S3 API. `messaging`/`full` need a one-time
`KAFKA_CLUSTER_ID`, which the local `infra/compose/.env` provides.

## Running the messaging profile (Kafka, S01-14)

The `kafka` service runs a single combined KRaft node (broker + controller) on
the pinned image `apache/kafka:4.3.1`, which is KRaft by default — no
Zookeeper. Start it with:

```bash
docker compose --file infra/compose/docker-compose.yml --profile messaging up -d
```

### One-time setup: cluster id

KRaft needs a cluster id to format its Raft log on the first start. It is
generated once and referenced through `KAFKA_CLUSTER_ID`; the compose file fails
fast until it is set. Generate it once and append it to `infra/compose/.env`
(git-ignored — Compose reads its `.env` from the compose file's directory, so
the repo-root `.env` never feeds interpolation; see "Local env files" above):

```bash
KAFKA_CLUSTER_ID=$(docker run --rm apache/kafka:4.3.1 \
  /opt/kafka/bin/kafka-storage.sh random-uuid)
echo "KAFKA_CLUSTER_ID=$KAFKA_CLUSTER_ID" >> infra/compose/.env
```

### Listeners and readiness

- `KAFKA_LISTENERS=INTERNAL://0.0.0.0:9092,CONTROLLER://0.0.0.0:9093` — the
  `INTERNAL` listener carries inter-broker traffic; `CONTROLLER` is required by
  KRaft.
- `KAFKA_ADVERTISED_LISTENERS=INTERNAL://kafka:9092` — peers on the compose
  network resolve the broker by the `kafka` network alias.
- `KAFKA_CONTROLLER_QUORUM_VOTERS=1@localhost:9093` — the single-node quorum
  voter must resolve to `localhost`, not the service name.
- The healthcheck runs `kafka-broker-api-versions --bootstrap-server localhost:9092`
  inside the container, so it does not depend on compose DNS resolving the
  advertised alias and gates dependents on the broker actually accepting I/O.

### Acceptance: publish and consume from the compose network

Run a producer and a consumer as separate containers on the `agentflow-messaging`
network so they resolve the advertised `kafka:9092`. Wrap the tools in `sh -c`
(so they are not the container's PID 1 — see below). The broker exposes a
single message per run here; this is the acceptance check for S01-14:

```bash
NET=agentflow-messaging
T=agentflow.acceptance.v1

# topic
docker run --rm --network $NET --entrypoint sh apache/kafka:4.3.1 -c \
  '/opt/kafka/bin/kafka-topics.sh --bootstrap-server kafka:9092 \
   --create --topic '"$T"' --partitions 1 --replication-factor 1'

# produce (acks = all)
docker run --rm --network $NET --entrypoint sh apache/kafka:4.3.1 -c \
  'printf "%s\n" "{\"eventType\":\"workflow.run.requested\",\"runId\":\"01H\",\"tenantId\":\"t-1\"}" \
   | /opt/kafka/bin/kafka-console-producer.sh --bootstrap-server kafka:9092 \
   --topic '"$T"' --sync --request-required-acks -1'

# consume from a fresh group
docker run --rm --network $NET --entrypoint sh apache/kafka:4.3.1 -c \
  '/opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 \
   --topic '"$T"' --group acceptance.s0114 --from-beginning \
   --max-messages 1 --timeout-ms 15000'
```

Note: the console **producer** run as the container's PID 1 (i.e.
`--entrypoint /opt/kafka/bin/kafka-console-producer.sh` with no `sh -c` wrapper)
silently writes nothing while the **consumer** works the same way — wrap the
producer in `sh -c` so it runs as a child of `sh`. This is a console-tool
artifact only; the Spring Kafka client is unaffected.

## Keycloak (identity profile)

The `identity` profile starts Keycloak (`quay.io/keycloak/keycloak:26.8.1`,
`start-dev --import-realm`) and imports the declarative realm from
[`keycloak/realm-agentflow.json`](keycloak/realm-agentflow.json) on startup. The
client model — the S04-02 split into a public user client (`agentflow-web`,
Authorization Code + PKCE), a confidential machine-to-machine client
(`agentflow-service`, Client Credentials, secret injected from the environment and
never in Git) and a resource-server audience (`agentflow-api`) — is documented in
[`keycloak/README.md`](keycloak/README.md).

## Ollama model (ai-local profile)

The `ai-local` profile starts Ollama (`ollama/ollama:0.40.6`, container
`agentflow-ollama`), but Compose has no model-pull step: the models live on the
`agentflow-ollama` named volume (`/models`), so after a volume wipe the
embedding model must be pulled again — internet-bound, one-time per wipe
(~274 MB for `nomic-embed-text`):

```bash
docker exec agentflow-ollama ollama list                    # presence check
docker exec agentflow-ollama ollama pull nomic-embed-text  # ~274 MB, once per wipe
```

These are the same commands the E2E scripts run in their preflight (e.g.
`scripts/e2e-approval.sh`, `scripts/e2e-tenant-isolation.sh`). The model is
pinned by the schema: `document_chunks.embedding` is `vector(768)` (migration
`V3_3_20__enable_pgvector.sql`), which rejects a mismatched width at the
database layer — see [`docs/ai/provider-configuration.md`](../../docs/ai/provider-configuration.md)
for the Ollama base URL (`http://localhost:11434/v1`) and the width guard.
Without the model, ingestion fails at the embedding step and the document never
reaches `INDEXED`. The S16-07 clean-room runner (`scripts/clean-room-compose.sh`)
repeats the presence check and probes the embedding width before the happy path.

## Clean-room test (S16-07)

The from-wipe reproducible chain — test containers and volumes removed, stack
brought up from zero, migrations, smoke and the happy path — is the clean-room
runner `scripts/clean-room-compose.sh` and its report
`docs/testing/compose-clean-room-report.md` (S16-07); it exists to prove the
launch does not depend on hidden local state.
