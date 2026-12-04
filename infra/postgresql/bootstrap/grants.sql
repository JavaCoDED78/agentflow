-- Idempotent schema grants and default privileges for the AgentFlow database
-- roles (S15-29). Run by scripts/bootstrap-roles.sh — via kubectl exec into the
-- primary pod (peer auth as the cluster superuser, which is the only in-pod
-- admin path that needs no credentials). Re-running this file is safe:
-- every statement is a no-op when the grant is already in place.
--
-- Deliberately NOT idempotent-by-rotation: the grants cover the roles as they
-- exist at run time. Rotating the roles' passwords (see README.md) does NOT
-- re-run this file — grants are password-independent.

-- ---------------------------------------------------------------------------
-- Schema-level grants (idempotent). The public schema is owned by
-- pg_database_owner (the bootstrap owner `agentflow` — the database owner) —
-- the schema is NOT re-owned by the roles below.
--
--   agentflow_migrator: USAGE + CREATE — the ONLY role with DDL rights.
--   agentflow_app:      USAGE only — reach the schema, nothing else.
-- ---------------------------------------------------------------------------
GRANT USAGE, CREATE ON SCHEMA public TO agentflow_migrator;
GRANT USAGE ON SCHEMA public TO agentflow_app;

-- ---------------------------------------------------------------------------
-- Existing tables: the app gets minimal runtime DML on the tables that already
-- exist (today: none — the database is initialized fresh; the grant is a no-op
-- and is re-applied by the bootstrap script on every run, so it is not needed
-- to be hand-maintained).
-- ---------------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO agentflow_app;

-- ---------------------------------------------------------------------------
-- Default privileges: every table the migrator creates in the public schema in
-- the future — the Flyway migrations — carries the app's runtime DML. The
-- migrator retains its own full ownership of what it creates; the app gets only
-- SELECT/INSERT/UPDATE/DELETE (never CREATE/DROP/ALTER/TRUNCATE).
--
-- Accepted trade-off (documented in README.md): ALTER DEFAULT PRIVILEGES cannot
-- exclude a specific table, so the app's DML also covers the Flyway metadata
-- table (flyway_schema_history) — it contains migration metadata, no secrets.
-- ---------------------------------------------------------------------------
ALTER DEFAULT PRIVILEGES FOR ROLE agentflow_migrator IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO agentflow_app;
ALTER DEFAULT PRIVILEGES FOR ROLE agentflow_migrator IN SCHEMA public
    GRANT USAGE ON SEQUENCES TO agentflow_app;

-- ---------------------------------------------------------------------------
-- Sequence-level DML on existing sequences (none today — a fresh database;
-- kept symmetric with the tables grant).
-- ---------------------------------------------------------------------------
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO agentflow_app;
