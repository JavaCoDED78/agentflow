# Clean-room Compose test — AgentFlow (S16-07)

- **Status:** Accepted — the three-round live record of 2026-12-15 below; the acceptance is proven by the conjunction of run 1 (wipe → green phases 0–7) and run 3 (the full chain, happy path included, against that same from-zero stack).
- **Owner:** engineering
- **Task:** `S16-07` (P0) — clean-room Compose test: wipe the test containers/volumes, bring the stack up from zero, run migrations, smoke and the happy path; record the known caveats.
- **Upstream reference:** [`AGENTFLOW_ARCHITECTURE_AND_PLAN.md`](../../AGENTFLOW_ARCHITECTURE_AND_PLAN.md) §S16-07 · plan [`2026-12-15-s16-07-clean-room-compose-test.md`](../superpowers/plans/2026-12-15-s16-07-clean-room-compose-test.md) · runner [`scripts/clean-room-compose.sh`](../../scripts/clean-room-compose.sh) (section in [`scripts/README.md`](../../scripts/README.md)) · [`infra/compose/README.md`](../../infra/compose/README.md) (env files, Ollama model, the clean-room section) · [`docs/runbooks/local-auth.md`](../runbooks/local-auth.md) (the fresh-volume ordering — migrations before seeding — the live run confirmed it)
- **Purpose:** the one place that records the from-wipe Compose chain against the acceptance "the launch does not depend on hidden local state" — the consolidated procedure, the three-round live record, the hidden-state enumeration and the caveats.

**What this is not:** a production claim, and not a Kubernetes story. This is a single-host local-stack gate over the Compose profiles `core+messaging+identity+ai-local`; the Kubernetes-side clean-room test is `S16-08` (a separate task, registered in the plan). Every number below was measured by the three live runs on 2026-12-15 and re-derived from their evidence logs — never from memory.

---

## Acceptance and the proof

Task (verbatim, plan §1): "удалить тестовые containers/volumes; поднять стек с нуля; выполнить migrations, smoke и happy path; записать известные caveats." — Результат: clean-room Compose report. Приёмка: "запуск не зависит от скрытого локального state" — the launch does not depend on hidden local state.

The acceptance is proven by the CONJUNCTION of the live rounds (plan gate 4):

1. **Run 1 wiped the state and the chain came up green from zero** — the 11 named volumes removed (exact list printed first; nothing outside it touched) and phases 0–7 PASS: bring-up, smoke, migrations, seeding, model, storage.
2. **The preflight verified every required local input explicitly** — env files present (values never printed), S3 key coupling matched, `KAFKA_CLUSTER_ID` present, host ports free/owned — before anything destructive ran.
3. **Run 3 re-ran the FULL chain — the happy path included — against that same from-zero stack** (sentinel `CLEANROOM_EXIT=0`).

Run 3 alone is NOT a strict clean-room run: `--wipe` was absent, so its summary line says verbatim "the stack state was NOT wiped (not a strict clean-room run)". The report records the three rounds exactly as they happened — including run 1's phase-8 orchestration-miss timeout and run 2's script defect — because the honest split is the point.

## Environment (measured 2026-12-15)

| Item | Value |
|---|---|
| Host | Windows 11, Docker Desktop |
| Docker Engine | 29.10.1 — `docker version --format '{{.Server.Version}}'` (client and server); `docker info` reports "Docker Desktop" |
| Compose profiles under test | `core`, `messaging`, `identity`, `ai-local` — 8 containers |
| PostgreSQL | 18.6 (the Flyway log line of the migrated runs) |
| Stack state at documentation time | the 8 containers healthy (read-only `docker ps`) — left running from the live test; the app JVM is operator-owned |

Pinned images (`infra/compose/docker-compose.yml` — the tags of the 8 services under test):

| Service | Image |
|---|---|
| PostgreSQL (pgvector) | `pgvector/pgvector:0.8.6-pg18` |
| Redis | `redis:8.10.2` |
| Garage (S3) | `dxflrs/garage:v2.4.1` |
| Kafka | `apache/kafka:4.3.1` |
| kafka-exporter | `danielqsj/kafka-exporter@sha256:c3e9a1ee6bdaea3f912e59d6faf2acde71264fa6182823bdd4626dd67fbc3451` |
| kafka-jmx-exporter | `bitnami/jmx-exporter@sha256:8b9e025bce25ddfe5214e97226b7e2a8fddee9e39e6ece296957efd26ff70e67` |
| Keycloak | `quay.io/keycloak/keycloak:26.8.2` |
| Ollama | `ollama/ollama:0.40.6` |

The observability-profile images are digest-pinned in the same file but sit OUTSIDE the tested profile set; their volumes are still inside the wipe scope (see the hidden-state enumeration).

## The consolidated procedure

The runner chains the existing gates in the only safe order. Every command below is exactly what the live runs executed (the runner source plus the phase logs); the evidence logs are cited per round.

**Prerequisites (the documented local inputs only):**

- the git-ignored root `.env` — the app keys (template [`.env.example`](../../.env.example));
- `infra/compose/.env` — `KAFKA_CLUSTER_ID` and the port overrides (the generation recipe lives in [`infra/compose/README.md`](../../infra/compose/README.md)); this host runs `KAFKA_PORT=10091` against the compose default 9092;
- Docker Desktop running; the app itself is NOT part of compose (phase 8 only waits for it).

**Invocation:**

```bash
# the wipe run (run 1 — the recorded invocation; the phase-8 budget raised for the operator-started app):
bash scripts/clean-room-compose.sh --wipe --wait-app-secs 600

# the re-runs (runs 2-3 — no --wipe: phase 1 refuses and the existing stack state is kept;
# run 2 failed at phase 0 before the phase-8 budget became observable):
bash scripts/clean-room-compose.sh --wait-app-secs 300
```

**Per-phase commands, exactly as executed:**

- **phase 0 — preflight** (read-only, before anything destructive): docker daemon reachable; `docker compose --file infra/compose/docker-compose.yml --profile core --profile messaging --profile identity --profile ai-local config` valid; the env files' required keys present (values NEVER printed); the S3 key coupling app-vs-compose reported as MATCH/MISMATCH only; `KAFKA_CLUSTER_ID` present; the Windows reserved-range cross-check (`netsh interface ipv4 show excludedportrange protocol=tcp`) and the free/owned state of ports 5432, 6379, 3900, 10091, 10092, 8083, 11434 and 8080.
- **phase 1 — wipe** (only with `--wipe`): prints the exact 11-volume list from `docker-compose.yml`, then `docker compose --file infra/compose/docker-compose.yml --profile core --profile messaging --profile identity --profile ai-local down` and an explicit `docker volume rm agentflow-<name>` per volume; nothing outside the printed list is touched.
- **phase 2 — bring-up:** `docker compose --file infra/compose/docker-compose.yml --profile core --profile messaging --profile identity --profile ai-local up -d`, then wait until all 8 containers report healthy.
- **phase 3 — smoke:** `bash scripts/smoke-local.sh --profile core --keep` — `--keep` is MANDATORY: the default smoke teardown would remove the stack the later phases need.
- **phase 4 — migrations:** `./gradlew flywayMigrate` (Flyway is an explicit step, never on startup).
- **phase 5 — seeding:** `python3 scripts/create-test-users.py` with `KEYCLOAK_TEST_PASSWORD` parsed per-command from the root `.env` — never sourced, never printed (idempotent).
- **phase 6 — model:** `docker exec agentflow-ollama ollama list`; when absent, `docker exec agentflow-ollama ollama pull nomic-embed-text` (bounded retry — internet-bound); then the embedding probe `curl -sS --max-time 60 http://localhost:11434/v1/embeddings` with a one-line input, asserting the 768-dimension width (the chunks column is `vector(768)`).
- **phase 7 — storage:** `bash scripts/garage-provision-bucket.sh` (idempotent).
- **phase 8 — app (operator-owned):** the script prints the export recipe and the exact bootRun command below, then polls `http://localhost:8080/actuator/health` until UP. The script NEVER starts or kills the JVM. The recipe, byte-for-byte as the run-3 log printed it:

```bash
  # 1) export the app environment from the git-ignored root .env (mixed-format,
  #    CRLF endings — filter the env-style lines and strip the carriage returns;
  #    sourcing the raw file breaks on the properties-style lines):
  set -a; source <(sed 's/\r$//' .env | grep -E '^[A-Za-z_][A-Za-z0-9_]*='); set +a

  # 2) boot (the demo set: worker loops, recovery, the tenant-a worker, storage,
  #    the Kafka EXTERNAL listener and the Ollama embedding keys):
  ./gradlew :apps:agentflow-app:bootRun --no-daemon --args='--spring.profiles.active=local \
    --agentflow.worker.loop-enabled=true \
    --agentflow.worker.ingestion-loop-enabled=true \
    --agentflow.worker.recovery-enabled=true \
    --agentflow.worker.tenants=11111111-1111-4111-8111-111111111111 \
    --agentflow.storage.enabled=true \
    --agentflow.kafka.producer.bootstrap-servers=localhost:10092 \
    --agentflow.ai.provider.openai.embedding.enabled=true \
    --agentflow.ai.provider.openai.embedding.base-url=http://localhost:11434/v1 \
    --agentflow.ai.provider.openai.embedding.model=nomic-embed-text \
    --agentflow.ai.provider.openai.embedding.api-key=ollama'
```

(The `api-key=ollama` value is the well-known Ollama dummy — Ollama does not check it; the same literal ships in the committed [`scripts/e2e-happy-path.sh`](../../scripts/e2e-happy-path.sh) header. It is not a secret.)

- **phase 9 — happy path:** `APP_BASE_URL=http://localhost:8080 bash scripts/e2e-happy-path.sh`.
- **phase 10 — summary:** the PASS/FAIL table with phase timings; non-zero exit at the failing phase; the evidence-log location printed.

The phase order matters where the docs say it does: migrations (phase 4) BEFORE seeding (phase 5) — the fresh-volume ordering documented in [`docs/runbooks/local-auth.md`](../runbooks/local-auth.md) (`create-test-users.py` fails with `relation "tenants" does not exist` on an unmigrated database); the live run confirmed it (run 1: the empty schema was migrated first, the seeding then created everything).

## Live-run evidence — the three rounds (2026-12-15)

### Run 1 — the wipe run (`--wipe`; suffix 1797319937)

10:32:17–10:44:00 +0300. Evidence log (native): `C:\Users\andro\AppData\Local\Temp\clean-room-1797319937-eYwTYuPR\clean-room-run.log`. Phases 0–7 ALL PASS from wiped state; phase 8 timed out (orchestration miss — see below).

| Phase | Result | Seconds | Detail (from the log) |
|---|---|---|---|
| phase0-preflight | PASS | 7 | docker, compose config, env files (values not shown), S3 coupling MATCH, all 8 ports free |
| phase1-wipe | PASS | 6 | 11 volumes in scope — 11 removed, 0 absent, 0 touched outside the printed list |
| phase2-bring-up | PASS | 49 | 8 containers healthy from zero (networks + volumes re-created) |
| phase3-smoke | PASS | 3 | `SMOKE TEST: PASS` — stack kept via `--keep` |
| phase4-migrations | PASS | 13 | `flywayMigrate` exit 0 — PostgreSQL 18.6; the schema history table did not exist; 35 migrations validated; `<< Empty Schema >>` → `v3.3.34`; `BUILD SUCCESSFUL in 12s` |
| phase5-seeding | PASS | 3 | 5 users created (tenant-a-member/admin, tenant-b-member/admin, no-tenant-member); tenant-a/tenant-b inserted, both ACTIVE |
| phase6-model | PASS | 17 | `nomic-embed-text` absent after the wipe → pulled (attempt 1/3; ~274 MB, internet-bound; 18–24 MB/s as displayed); embedding width 768 verified |
| phase7-storage | PASS | 2 | bucket `agentflow` present and private |
| phase8-app | FAIL | 602 | app not UP within 600 s — the operator-owned JVM was not started in time (the script never starts the JVM): an ORCHESTRATION miss, NOT a product defect |
| phase9-happy | NOT-RUN | 0 | previous phase failed |

Sentinel: `CLEANROOM_EXIT=1`. The wipe-to-green part of the proof stands on phases 0–7 (the from-zero chain); phase 8's timeout is recorded as it happened.

Container health (run 1, all 8 healthy from zero): agentflow-postgres, agentflow-redis, agentflow-garage, agentflow-kafka, agentflow-kafka-exporter, agentflow-kafka-jmx-exporter, agentflow-keycloak, agentflow-ollama.

### Run 2 — the defect round (no `--wipe`; suffix 1797320715)

10:45:15–10:45:22 +0300. Evidence log (native): `C:\Users\andro\AppData\Local\Temp\clean-room-1797320715-u2ZDM7w3\clean-room-run.log`.

phase0-preflight FAIL (7 s): "host port 5432 (PostgreSQL host mapping) is held by a foreign process (PIDs: 10364,13644)". Root cause — a SCRIPT defect, not a real port fight: `stack_published_ports()` parsed `docker port` output with a docker-ps-style arrow pattern (`^.*:([0-9]+)->.*$`), but `docker port <container>` prints the host port LAST (`5432/tcp -> 0.0.0.0:5432`), so the stack-published list came out empty and every stack-held port mis-attributed as foreign on a re-run against a live stack. All later phases NOT-RUN; sentinel `CLEANROOM_EXIT=1`.

Fix-forward (same change set, per the fix-forward rule): `stack_published_ports()` now extracts the trailing host port (`grep -oE '[0-9]+$'`); verified live against the running stack (it prints 3900/5432/6379/8083/10091/10092/11434); the stack-tolerance message reworded (no wipe promise when `--wipe` is absent). `bash -n` exit 0. A full re-run is required after every fix-forward patch before any number is recorded → run 3.

### Run 3 — the green full chain (no `--wipe`; suffix 1797320807)

10:46:47–10:47:39 +0300. Evidence log (native): `C:\Users\andro\AppData\Local\Temp\clean-room-1797320807-nN8Nmp1E\clean-room-run.log`. Stack from run 1 + the operator-started app; the run-3 log shows a 300 s phase-8 health budget.

| Phase | Result | Seconds | Detail (from the log) |
|---|---|---|---|
| phase0-preflight | PASS | 21 | ports held by the existing agentflow stack — OK; port 8080 (AgentFlow app port): a process already listens (PIDs: 1628) — warning: the app may already be running |
| phase1-wipe | SKIP | 0 | `--wipe` not passed: destructive phase refused; existing containers/volumes kept ("this is NOT a clean-room run") |
| phase2-bring-up | PASS | 1 | 8 containers healthy |
| phase3-smoke | PASS | 3 | `SMOKE TEST: PASS` — stack kept via `--keep` |
| phase4-migrations | PASS | 2 | `flywayMigrate` exit 0 — idempotent no-op; 35 migrations validated; schema up to date at `3.3.34` |
| phase5-seeding | PASS | 1 | seeding OK — users updated, tenants already present, both ACTIVE |
| phase6-model | PASS | 1 | `nomic-embed-text` present; embedding width 768 verified |
| phase7-storage | PASS | 2 | bucket `agentflow` present and private (idempotent) |
| phase8-app | PASS | 0 | app UP at `http://localhost:8080/actuator/health` (operator-started JVM; untouched by the script) |
| phase9-happy | PASS | 21 | `e2e-happy-path.sh` PASS (`E2E_EXIT=0`) |

Summary line (verbatim): "CLEAN-ROOM COMPOSE: PASS (run suffix 1797320807) — NOTE: --wipe was NOT passed; the stack state was NOT wiped (not a strict clean-room run)". Sentinel: `CLEANROOM_EXIT=0`.

Happy path (run suffix 1797320838) — all phases PASS:

- preflight: the 6 stack containers healthy, app UP, tokens acquired admin/member/b-member/no-tenant (3 s);
- phase1-kb-create: `kbId=f034baaf-4e26-4ffc-99db-3b4c3674a401`, name `s16-02-demo-1797320838` (1 s);
- phase2-upload-index: 3 documents INDEXED (8 s) — q1 `a4ca3044-ed15-4a48-8737-594fb434da2d`, q2 `277f0b43-2edd-49a3-82e8-bcc38d1dbce3`, platform `8193c107-d766-4e63-9df3-6bdbec368019`;
- phase3-workflow: `workflowId=0f34ba51-9417-405a-be9c-8ec2760769bc`, `versionId=e6e809d9-e33e-406e-ad01-b37eadb9e759` ACTIVATED (0 s);
- phase4-run: `runId=8cf08d56-dd3b-42c7-80f7-a366549ced0f` SUCCEEDED (7 s); the create-run request carried its idempotency key `b554bb86-13a6-4165-8723-73388ea8cc3b`;
- phase5-verify: 3 SUCCEEDED steps; calculator result 4200; grounded retrieve; finalize summary+citations (1 s);
- phase6-isolation: b-member run-read and steps-read masked denial identical to unknown-id (403|authorization); b-member document-read masked 404 not_found identical to unknown-id; no-tenant `GET /api/v1/workflows` rejected HTTP 401, shape `401|authentication` (1 s).

`E2E HAPPY PATH: PASS`. "Created rows stay in the local database by design (no delete endpoints); the docker stack is left untouched."

## Hidden-state enumeration (the acceptance's proof surface)

Every item the acceptance could hide behind, and how the procedure handles it (plan gate 4c):

| Hidden-state item | How the procedure handles it | Status |
|---|---|---|
| The 11 named volumes (`agentflow-pgdata`, `agentflow-redis`, `agentflow-kafka`, `agentflow-garage-meta`, `agentflow-garage-data`, `agentflow-keycloak-data`, `agentflow-ollama`, `agentflow-observability`, `agentflow-loki`, `agentflow-prometheus`, `agentflow-tempo`) | phase 1 prints the exact list from `docker-compose.yml` first, removes exactly those, nothing else | ELIMINATED — run 1: 11 removed, 0 absent, 0 outside the list; the chain then came up green from zero |
| The root `.env` (app keys) | documented local input (template `.env.example`); phase 0 verifies presence WITHOUT printing a value | VERIFIED — documented input |
| `infra/compose/.env` (`KAFKA_CLUSTER_ID` + port overrides) | documented local input (recipe in `infra/compose/README.md`); phase 0 verifies presence | VERIFIED — documented input |
| The Ollama model (`nomic-embed-text`) | lives on the wiped `agentflow-ollama` volume; phase 6 re-pulls with bounded retry + the 768-dim probe | ELIMINATED by the wipe, re-established by a documented internet-bound pull (run 1: attempt 1/3, 274 MB) |
| `KAFKA_CLUSTER_ID` | phase 0 presence check only — the value is never printed | VERIFIED |
| The port overrides (this host runs `KAFKA_PORT=10091` vs the compose default 9092; the EXTERNAL listener 10092; Windows reserved ranges) | host-specific values live in the git-ignored `infra/compose/.env`; phase 0 cross-checks `netsh excludedportrange` + the free/owned state BEFORE the wipe | DOCUMENTED-CAVEAT |
| The Prometheus scrape token (observability profile) | the git-ignored file is mounted read-only per `docker-compose.yml`; the observability profile is OUTSIDE the tested profile set; its volumes are inside the wipe scope, the token file is not (it is not a volume) | DOCUMENTED-CAVEAT — posture documented, not exercised by this gate |

## Caveats

- **The Ollama pull is internet-bound** (~274 MB after EVERY wipe): run 1 pulled at 18–24 MB/s on attempt 1/3; the phase retries with a bounded count and never silently skips — a missing model fails the happy path at INDEXED with a misleading error.
- **Windows reserved-port ranges:** 9092/9090 can be Hyper-V/WSL-reserved; phase 0 cross-checks `netsh interface ipv4 show excludedportrange protocol=tcp` and the free-port state before the wipe (a port fight discovered AFTER wiping wastes the run). This host overrides `KAFKA_PORT=10091`.
- **The two-env-files split:** the root `.env` carries the app keys; `infra/compose/.env` carries the compose side (`KAFKA_CLUSTER_ID` + port overrides). The `AGENTFLOW_SERVICE_CLIENT_SECRET` dual-read is clarified in `.env.example` — a custom value must be set in BOTH files.
- **The smoke `--keep` sequencing:** phase 3 runs `smoke-local.sh --profile core --keep` — the default smoke teardown would remove the stack the later phases need.
- **Run artifacts are left behind by design:** there are no delete endpoints; the happy path's KB, documents, definition, versions and runs stay in the local database (unique run suffixes make re-runs safe).
- **The image-pull step is only re-exercised when images are not cached:** with warm caches `compose up` reuses the pulled layers, so pull reproducibility is not exercised by a re-run.

## What this is not (honest limits)

- A single-host local-stack gate — never a production claim, never an HA or multi-node statement.
- The Kubernetes-side clean-room test is `S16-08` (a separate task); nothing here covers it.
- The report records the three rounds exactly as they happened: run 1's phase-8 failure was an orchestration miss (the operator-owned JVM was not started in time), run 2's failure was a script defect (port attribution) fixed forward, and run 3's summary says verbatim "not a strict clean-room run" because `--wipe` was absent.
- The acceptance proof is the CONJUNCTION: run 1's wipe-to-green (phases 0–7 from wiped volumes) + run 3's full chain (happy path included) against that same from-zero stack. Neither round alone carries the whole acceptance.
- The app JVM is operator-owned: the script never starts or kills it; phase 8 only prints the recipe and polls health.

## How to re-run

```bash
# prerequisites: the root .env + infra/compose/.env (see infra/compose/README.md)
bash scripts/clean-room-compose.sh --wipe --wait-app-secs 600
# when phase 8 prints the recipe: start the app in a second terminal (the export
# recipe + the bootRun command above). Two orders are recorded: start the app
# BEFORE the run (phase 0 warns about the 8080 listener; phase 8 then passes
# immediately — the run-3 shape) or when phase 8 prints (the run-1 shape — mind
# the --wait-app-secs budget).
```

The full-chain re-run afterwards is the same script without `--wipe` (phase 1 refuses; the existing state is kept) — the run 2/3 shape.
