-- =====================================================================
--  db/migration/shared/V7__grant_publisher_outbox.sql
--
--  THE OUTBOX PUBLISHER'S RIGHT TO STAMP A ROW AS PUBLISHED — AND THE
--  ROLE IT NEEDS TO HOLD IT.
--
--  -------------------------------------------------------------------
--  WHY THIS IS V7 AND NOT A CHANGE TO V1
--
--  `ekyc-platform-infra/init/02-worker-roles.sql` says this in as many
--  words, and names it as an open hand-off (H4a):
--
--      "Until that grant lands the worker's publisher pool gets
--       'permission denied for table outbox' and NO event is ever
--       published. That is a known, open hand-off — tracked as H4a —
--       not a silent gap."
--
--  MEASURED, on the running local stack, on 08 Dec 2026 — the worker's
--  scheduled publisher logged, on every tick:
--
--      ERROR: permission denied for table outbox
--
--  and the table's ACL showed the gap exactly:
--
--      ekyc_shared_app        INSERT, SELECT   -- the OutboxWriter
--      ekyc_shared_publisher  (no grants)     -- the poller/publisher
--
--  **V1 IS AN APPLIED MIGRATION, AND AN APPLIED MIGRATION'S CHECKSUM
--  CANNOT CHANGE** (D88). The `shared` series' V1 was applied in task
--  5.4 and every deployed database recorded its checksum:
--
--    SELECT version, checksum FROM shared.flyway_schema_history
--     WHERE version = 1;
--
--    1 | 100324723
--
--  So this is FORWARD-ONLY: a new migration at the end of the series.
--  The same reasoning, and the same `shared/V6` shape, that corrected
--  the `ekyc_webhook_service` grant.
--
--  **THE GENERAL RULE: A GRANT TO A ROLE IS NOT THE SAME KIND OF CHANGE
--  AS A GRANT TO A TABLE.** Adding it to an applied migration is a
--  checksum break; adding it in a new migration is a no-op on databases
--  that already have it and a fix on databases that do not.
--
--  -------------------------------------------------------------------
--  WHY THE GRANT IS NOT ON `shared.outbox` FOR THE API'S OWN PUBLISHER
--
--  The API's `shared/V1__create_outbox.sql` grants UPDATE to
--  `ekyc_shared_owner`, on the reasoning that "the publisher is
--  ekyc_shared_owner, not a third role". **That premise does not hold.**
--
--  MASTER.md task 5.3 puts the OutboxPoller and the OutboxPublisher in
--  `ekyc-worker`, and the API has no publisher at all — the worker is
--  the only deployable that publishes the outbox.
--
--  So the third role is not optional, and this migration gives it the
--  powers the worker's publisher pool actually needs.
--
--  The worker's own configuration names the role explicitly, in
--  `ekyc-worker/src/main/resources/application.yml`:
--
--      publisher-username: the publisher role, defaulted to
--                           ekyc_shared_publisher
--
--  (The property's exact name is deliberately not spelled out here as a
--  `$\{...}` sequence: FLYWAY RESOLVES PLACEHOLDERS IN THE WHOLE FILE,
--  COMMENTS INCLUDED, and a placeholder with no value is a hard startup
--  failure — "No value provided for placeholder". A migration file is
--  not a place to write a variable reference.)
--
--  -------------------------------------------------------------------
--  WHAT THE PUBLISHER NEEDS, AND WHY IT IS NOT MORE
--
--    SELECT, UPDATE
--
--  UPDATE because the publisher stamps `published_at`, sets
--  `locked_until`, counts `attempts` and records `last_error`. SELECT
--  because it claims the rows it is about to publish.
--
--  **NEVER DELETE.** A role that could delete an outbox row could erase
--  the record of an event that was pending, and a deleted outbox row is
--  a deleted event with no trace that it was ever queued — the event
--  would simply never be published, and nothing would report it.
--
--  **NEVER INSERT.** The writer's role (`ekyc_shared_app`) holds
--  INSERT, SELECT and nothing else, and the publisher must not widen
--  that. The two roles are separate on purpose: the writer enqueues,
--  the publisher stamps. A role that could both would be able to
--  manufacture a row and then mark it published without ever sending
--  it.
--
--  **NEVER DELETE AND NEVER DDL.** The publisher does not own the
--  schema.
-- =====================================================================

-- ---------------------------------------------------------------------------
-- The role, created only if it is missing.
--
-- `CREATE ROLE IF NOT EXISTS` is not a thing Postgres has, so the check is
-- explicit. The role is created with EXACTLY the attributes
-- `init/02-worker-roles.sql` gives it — the same name, the same
-- capabilities, and the same NOBYPASSRLS.
--
-- The role is created HERE as well as in `init/`, because `init/` runs
-- ONCE, on the first boot of an EMPTY data directory. A deployment whose
-- database predates the role never runs that part of the script again,
-- so the role never appears — and the grant below would fail with
--
--    ERROR:  role "ekyc_shared_publisher" does not exist
--
-- This is the D152 shape: the migration that grants to a role must also
-- create it, idempotently.
-- ---------------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_shared_publisher') THEN
        CREATE ROLE ekyc_shared_publisher LOGIN PASSWORD 'ekyc_local_dev'
          NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- The schema usage, and the table grant.
--
-- The SCHEMA usage is required and not a convenience: a table grant
-- cannot be resolved without USAGE on the schema that holds the table.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA shared TO ekyc_shared_publisher;
GRANT SELECT, UPDATE ON shared.outbox TO ekyc_shared_publisher;

-- ---------------------------------------------------------------------------
-- And the properties are ASSERTED, not assumed.
--
-- The creation above is idempotent and does NOT repair a role that
-- exists with the WRONG properties — a role that exists with BYPASSRLS
-- set would be created here and then be silently wrong, and a
-- LOGIN-capable BYPASSRLS role is the dangerous case. So the migration
-- REFUSES if the role is not what it must be.
--
-- This is the D160 shape: a guard that is never fired is not a guard, so
-- the guard must be able to fail. The creation is idempotent, so the
-- assertion is what does the work.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    role_can_login boolean;
    role_bypasses_rls boolean;
BEGIN
    SELECT rolcanlogin, rolbypassrls
      INTO role_can_login, role_bypasses_rls
      FROM pg_roles WHERE rolname = 'ekyc_shared_publisher';

    IF NOT role_can_login THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must be able to LOG IN — the worker connects as it to '
            'poll and stamp the outbox.';
    END IF;

    IF role_bypasses_rls THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must NOT have BYPASSRLS — the outbox carries '
            'default-deny RLS with FORCE, and a LOGIN-capable role that bypasses it could '
            'read every tenant''s pending events directly.';
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- And the GRANT is asserted too, for the same reason: a migration that
-- creates a role and grants to it must be able to fail if the grant did
-- not land. Without this, a database where the grant was somehow
-- missing would keep the role and lose the permission, and the worker's
-- publisher would keep failing with "permission denied for table outbox"
-- while every migration reported success.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    can_select boolean;
    can_update boolean;
    can_delete boolean;
    can_insert boolean;
BEGIN
    SELECT has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'SELECT'),
           has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'UPDATE'),
           has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'DELETE'),
           has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'INSERT')
      INTO can_select, can_update, can_delete, can_insert;

    IF NOT (can_select AND can_update) THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must hold SELECT and UPDATE on shared.outbox — it '
            'claims the rows it publishes and stamps published_at, locked_until, '
            'attempts and last_error.';
    END IF;

    IF can_delete THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must NOT hold DELETE on shared.outbox — a deleted '
            'outbox row is a deleted event with no trace that it was ever queued.';
    END IF;

    IF can_insert THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must NOT hold INSERT on shared.outbox — enqueuing is '
            'the writer''s job (ekyc_shared_app); a publisher that could both enqueue '
            'and stamp could mark a row published without ever sending it.';
    END IF;
END $$;
