-- ---------------------------------------------------------------------
--  `ekyc_webhook_service` — THE WORKER'S WEBHOOK RUNNER.
--
--  WHY THIS IS A NEW MIGRATION AND NOT PART OF V1.
--
--  V1 created `ekyc_session_metrics` and `ekyc_session_sweeper`. This
--  role was added to V1 by task 8.15's follow-up (commit `e992aa7`) —
--  and THAT WAS A D88 VIOLATION, because V1 had already been applied to
--  every database by then. This file is the FORWARD-ONLY correction:
--  V1 keeps the bytes it was designed with, and the role arrives here.
--
--  **A MIGRATION THAT HAS RUN ANYWHERE OUTSIDE A DISPOSABLE
--  TESTCONTAINERS VOLUME IS A FACT ABOUT A DATABASE, AND ITS CHECKSUM
--  IS PART OF THAT FACT** (D88). Editing it in place takes every
--  deployment down at once, because Flyway validates the checksums of
--  applied migrations on every start and the API cannot start when
--  validation fails.
--
--  Created by `ekyc-platform-infra/init/02-worker-roles.sql` — the
--  WORKER's roles script — and this migration creates it too, for the
--  same reason it creates the two roles in V1: **the init script runs
--  ONCE**, on the first boot of an EMPTY data directory, so a deployment
--  whose database predates the role never runs that part of it again.
--
--  **WHY THE API'S MIGRATIONS DEPEND ON A WORKER ROLE AT ALL.**
--
--  The API owns the `shared` schema's DDL (decision D8), so the GRANT on
--  `shared.outbox` — the dead letter — lives in the API's
--  `shared/V6__grant_webhook_outbox.sql`. And that grant names a role the
--  WORKER uses. So the API's shared series depends on a role the API
--  does not otherwise create.
--
--  **MEASURED, NOT ASSUMED.** Against the deployed database:
--
--    SELECT rolname FROM pg_roles WHERE rolname LIKE 'ekyc_webhook%';
--
--    ekyc_webhook_app
--
--  — `ekyc_webhook_service` is NOT there, and the grant fails with:
--
--    ERROR:  role "ekyc_webhook_service" does not exist
--
--  which fails the whole `shared` schema, and the API's startup with it.
--
--  The creation is idempotent, so this is a no-op where the role already
--  exists and a fix where it does not.
-- ---------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_webhook_service') THEN
        CREATE ROLE ekyc_webhook_service LOGIN PASSWORD 'ekyc_local_dev'
          NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

-- **THE GRANT IS NOT MADE HERE, AND THAT IS A RULE, NOT AN OMISSION.**
--
--  `GRANT USAGE ON SCHEMA shared` and `GRANT INSERT, SELECT ON
--  shared.outbox` are made by `shared/V6__grant_webhook_outbox.sql`,
--  which owns the `shared` schema and runs AFTER this location. A
--  grant on a schema belongs to the migration that owns that schema
--  (D43), and this location owns no schema at all — it creates
--  cluster-wide roles and nothing else.
--
--  There is also an ORDER reason, and it is the reason this grant was
--  moved out of the roles location in the first place: **the roles
--  location is applied FIRST**, before any schema exists, so a grant on
--  `shared` here fails with `ERROR: schema "shared" does not exist`.
--  That failure was MEASURED, against a fresh database.
--
--  A role that exists but has no grant on the schema is not a broken
--  role — it is a role whose grants have not been made yet, and they
--  are made by the series that owns the table.

-- ---------------------------------------------------------------------
--  AND THE PROPERTIES ARE ASSERTED, NOT ASSUMED.
--
--  The creation above is idempotent and does NOT repair a role that
--  exists with the WRONG properties — a role that exists with LOGIN
--  unset, or with BYPASSRLS set, would be created here and then be
--  silently wrong. So the load-bearing properties are checked
--  explicitly, and the migration REFUSES if the role is not what it
--  must be.
--
--  **THE OPPOSITE SHAPE TO THE TWO ROLES IN V1, AND THAT IS THE
--  POINT.**
--
--  `ekyc_session_metrics` and `ekyc_session_sweeper` are NOLOGIN and
--  BYPASSRLS: they exist only to OWN a function, and the function is the
--  only door to their privilege. This one is the opposite of both — it
--  LOGs IN, and it does NOT bypass RLS.
--
--  IT MUST LOG IN, because it is an ordinary application role: the
--  worker connects as it to write a delivery and to park a dead letter.
--  A NOLOGIN version of it would be a role nobody could use.
--
--  IT MUST NOT BYPASS RLS, and this is the property worth asserting
--  rather than assuming. Every webhook table carries default-deny RLS
--  with FORCE, and the worker's delivery tables are among them. A
--  BYPASSRLS version of this role could read and write EVERY tenant's
--  deliveries directly, with no tenant context at all — and because it
--  is a LOGIN-capable role, that privilege would be reachable by anyone
--  holding the credential.
--
--  So: a role that can LOG IN must NOT bypass RLS, and a role that
--  bypasses RLS must NOT be able to LOG IN. The platform holds exactly
--  one of each shape, and this guard keeps it that way.
-- ---------------------------------------------------------------------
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
