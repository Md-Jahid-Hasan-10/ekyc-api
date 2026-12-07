-- =====================================================================
--  db/migration/shared/V6__grant_webhook_outbox.sql
--
--  THE WEBHOOK RUNNER'S RIGHT TO WRITE THE DEAD LETTER — AND THE ROLE IT
--  NEEDS TO WRITE IT.
--
--  -------------------------------------------------------------------
--  WHY THIS IS V6 AND NOT A CHANGE TO V1
--
--  This grant was originally added to `V1__create_outbox.sql`, and that
--  was WRONG — and it was wrong in a way that only a deployed database
--  can show.
--
--  **V1 IS AN APPLIED MIGRATION, AND AN APPLIED MIGRATION'S CHECKSUM
--  CANNOT CHANGE** (D88). The `shared` series' V1 was applied in task
--  5.4, and every deployed database recorded its checksum:
--
--    SELECT version, checksum FROM shared.flyway_schema_history
--     WHERE version = 1;
--
--    1 | 100324723
--
--  Editing V1 changed the checksum it resolves to, and Flyway validates
--  the checksums of already-applied migrations on every start. So the
--  edit broke every deployed database at once.
--
--  MEASURED, NOT ASSUMED — against the running `ekyc-postgres`, with
--  the grant sitting in V1:
--
--    Validate failed: Migrations have failed validation
--    Migration checksum mismatch for migration version 1
--    -> Applied to database : 100324723
--    -> Resolved locally    : -1113809006
--
--  **AND THE API CANNOT START WHEN VALIDATION FAILS**, which is the
--  right behaviour — a migration that cannot be applied means the API
--  cannot serve, and starting anyway would produce a service that
--  answers `/actuator/health` UP while every business query fails.
--  But it means one edit to an applied file takes down every
--  deployment.
--
--  So V1 is REVERTED to exactly the bytes task 5.4 produced, and this
--  correction is FORWARD-ONLY: a new migration, at the end of the
--  series, that adds what was added.
--
--  **THE GENERAL RULE: A GRANT TO A ROLE IS NOT THE SAME KIND OF CHANGE
--  AS A GRANT TO A TABLE.** Adding a table grant to an applied
--  migration is a checksum break; adding it in a new migration is a
--  no-op on databases that already have it and a fix on databases that
--  do not. The correction is always forward.
--
--  -------------------------------------------------------------------
--  WHY THE ROLE IS CREATED HERE AND NOT ONLY IN `init/`
--
--  The role is created by `ekyc-platform-infra/init/02-worker-roles.sql`
--  — the WORKER's roles script, because it is the WORKER's runner.
--
--  **AND `init/` RUNS ONCE, ON THE FIRST BOOT OF AN EMPTY DATA
--  DIRECTORY.** So a deployment whose database predates the role never
--  runs that part of the script again, and the role never appears.
--
--  MEASURED, against the running `ekyc-postgres` — whose data directory
--  predates the role:
--
--    SELECT rolname FROM pg_roles WHERE rolname LIKE 'ekyc_webhook%';
--
--    ekyc_webhook_app
--
--  — `ekyc_webhook_service` is NOT there. And the grant this migration
--  makes would fail with:
--
--    ERROR:  role "ekyc_webhook_service" does not exist
--
--  **AND THE SAME GAP WAS IN THE API'S OWN TEST FIXTURE**, which is how
--  it was found at all: the API's `db/test-schema-init.sql` mirrors the
--  infra `init/` script, and it did not create this role either — so
--  **75 integration tests failed** with the identical error.
--
--  So the role is created HERE, idempotently, and the API's
--  `db/migration/roles` location creates it too. Three places, one
--  shape, and they must AGREE — which is why the attributes below are
--  spelled out rather than implied.
--
--  -------------------------------------------------------------------
--  WHY THE ROLE IS LOGIN AND NOT BYPASSRLS
--
--  It is an ordinary application role: the worker connects as it to
--  write a delivery and to park a dead letter. Every webhook table
--  carries default-deny RLS with FORCE, and this role reads and writes
--  its own tenant's rows through that policy like every other worker
--  role.
--
--  It must NOT bypass RLS. A LOGIN-capable BYPASSRLS role could read
--  and write EVERY tenant's deliveries directly, with no tenant context
--  at all — and because anyone holding the credential could do it, the
--  role's narrowness would be a promise rather than a fact.
--
--  The attributes MUST match `init/02-worker-roles.sql` exactly. They
--  do:
--
--    CREATE ROLE ekyc_webhook_service LOGIN PASSWORD 'ekyc_local_dev'
--      NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
-- =====================================================================

-- ---------------------------------------------------------------------------
-- The role, created only if it is missing.
--
-- `CREATE ROLE IF NOT EXISTS` is not a thing Postgres has, so the check is
-- explicit. The role is created with EXACTLY the attributes
-- `init/02-worker-roles.sql` gives it — the same name, the same
-- capabilities, and the same NOBYPASSRLS.
-- ---------------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_webhook_service') THEN
        CREATE ROLE ekyc_webhook_service LOGIN PASSWORD 'ekyc_local_dev'
          NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- The schema usage, and the table grant.
--
-- The grant is the SAME as `ekyc_shared_app`'s, and the reasoning is the
-- same: INSERT to enqueue the dead letter, SELECT for the publisher's
-- claims.
--
-- NEVER UPDATE and NEVER DELETE. A role that could update an outbox row
-- could mark a dead letter published without it ever having been
-- published, and the whole point of the dead letter is that it is there.
--
-- The SCHEMA usage is required and not a convenience: a table grant
-- cannot be resolved without USAGE on the schema that holds the table.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA shared TO ekyc_webhook_service;
GRANT INSERT, SELECT ON shared.outbox TO ekyc_webhook_service;

-- ---------------------------------------------------------------------------
-- And the properties are ASSERTED, not assumed.
--
-- The creation above is idempotent and does NOT repair a role that
-- exists with the WRONG properties — a role that exists with BYPASSRLS
-- set would be created here and then be silently wrong, and a
-- LOGIN-capable BYPASSRLS role is the dangerous case. So the migration
-- REFUSES if the role is not what it must be.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    role_can_login boolean;
    role_bypasses_rls boolean;
BEGIN
    SELECT rolcanlogin, rolbypassrls
      INTO role_can_login, role_bypasses_rls
      FROM pg_roles WHERE rolname = 'ekyc_webhook_service';

    IF NOT role_can_login THEN
        RAISE EXCEPTION
            'ekyc_webhook_service must be able to LOG IN — it is an ordinary application '
            'role that the worker connects as to write a delivery and park a dead letter.';
    END IF;

    IF role_bypasses_rls THEN
        RAISE EXCEPTION
            'ekyc_webhook_service must NOT have BYPASSRLS — every webhook table carries '
            'default-deny RLS with FORCE, and a LOGIN-capable role that bypasses it could '
            'read and write every tenant''s deliveries directly.';
    END IF;
END $$;
