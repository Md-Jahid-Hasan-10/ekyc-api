-- =====================================================================
--  db/migration/shared/V9__grant_audit_consumer_dedup.sql
--
--  THE AUDIT CONSUMER'S RIGHT TO WRITE THE DEDUP ROW — AND THE
--  CONSEQUENCE OF IT NOT HAVING IT.
--
--  -------------------------------------------------------------------
--  WHY THIS IS V9 AND NOT A CHANGE TO V3
--
--  `shared/V3__create_consumer_dedup.sql` is an applied migration, and an
--  applied migration's checksum cannot change (D88). It was applied in task
--  5.4 and every deployed database recorded its checksum:
--
--    SELECT version, checksum FROM shared.flyway_schema_history
--     WHERE version = 3;
--
--  So this is FORWARD-ONLY, for the same reason V7 and V8 were.
--
--  -------------------------------------------------------------------
--  THE DEFECT, MEASURED
--
--  `shared.consumer_dedup` is the table that makes at-least-once delivery
--  effectively-once. The consumer's decision IS the insert's outcome: one
--  row inserted means new, zero means already processed. The audit
--  consumer's listener reads that decision inside the same transaction as
--  the audit write, so that a failure in one rolls back the other.
--
--  **The audit consumer cannot write to that table.** It connects as its
--  OWN role — `ekyc_audit_consumer` — and that role is not the one V3
--  granted:
--
--    ekyc_shared_app        INSERT, SELECT   -- granted by V3
--    ekyc_shared_owner      SELECT, INSERT   -- granted by V3
--    ekyc_audit_consumer    (no grants)     -- the role the consumer uses
--
--  Measured on the running local stack, by connecting as the role the
--  worker actually uses for the audit consumer's datasource:
--
--    SET LOCAL ROLE ekyc_audit_consumer;
--    SET LOCAL app.client_id = '8f2a1b3c-...';
--    INSERT INTO shared.consumer_dedup (consumer_name, event_id, client_id)
--      VALUES ('ekyc-audit-consumer', gen_random_uuid(), '8f2a1b3c-...');
--
--    ERROR:  permission denied for table consumer_dedup
--
--  **AND THE CONSEQUENCE IS WORSE THAN A FAILED INSERT.** The listener's
--  exception propagates out — deliberately, because a listener that
--  swallows its own failures acknowledges messages it did not write. The
--  container's ack mode is MANUAL_IMMEDIATE, so the offset is not
--  committed, and the error handler retries and then routes the message
--  to `audit.event.dlt`. Measured:
--
--    ERROR: message dead-lettered to audit.event.dlt:
--           cause=ListenerExecutionFailedException: Listener failed
--    Caused by: BadSqlGrammarException: bad SQL grammar
--                [INSERT INTO shared.consumer_dedup (consumer_name, event_id, client_id)
--    Caused by: PSQLException: ERROR: permission denied for table consumer_dedup
--
--  So **NO AUDIT ROW IS EVER WRITTEN.** The audit trail — the platform's
--  tamper-evident record of everything that happened — is empty, and
--  every event that arrives is dead-lettered instead.
--
--  This is the same class of defect as the outbox publisher's (V7/V8): a
--  service role that the platform's own configuration names, with no
--  table grant on the table that role must write.
--
--  -------------------------------------------------------------------
--  WHY V3 GRANTED THE WRONG ROLE
--
--  **THE TEST FIXTURE ALREADY HAS THE RIGHT GRANT, AND SAYS SO.**
--
--  `ekyc-worker/src/test/resources/db/migration/shared/V3__create_consumer_dedup.sql`
--  says, in as many words:
--
--      GRANT INSERT, SELECT ON shared.consumer_dedup TO ekyc_audit_consumer;
--
--      "In PRODUCTION this grant belongs in ekyc-api's
--       V3__create_consumer_dedup.sql, because the `shared` schema's DDL
--       is Jahid's (decision D8, hand-off H4a). It is here in the test
--       fixture because the fixture stands in for that migration until
--       the two are reconciled."
--
--  The worker's `audit/V1__create_audit_events.sql` says the mirror-image
--  thing from the other side:
--
--      "The grants on `shared.consumer_dedup` that complete this picture
--       are Jahid's (the `shared` schema's DDL is his — decision D8,
--       hand-off H4a)."
--
--  So BOTH sides of the hand-off pointed at the same file, and the
--  production file granted `ekyc_shared_app` — a role the audit consumer
--  does not use — instead. The reconciliation the fixture asked for
--  never happened.
--
--  **THE TEST SUITE DID NOT CATCH IT BECAUSE THE TEST SUITE USES THE
--  FIXTURE.** The fixture grants the right thing, so the tests pass; the
--  production schema does not, so the platform fails. A green suite and a
--  broken database, from one diverged file. This migration is the
--  reconciliation, and it makes the production grant match what the
--  fixture already asserted was correct.
--
--  -------------------------------------------------------------------
--  WHAT THE AUDIT CONSUMER NEEDS, AND WHY IT IS NOT MORE
--
--    SELECT, INSERT
--
--  INSERT is the deduplication mechanism: the consumer's decision IS the
--  insert's outcome. SELECT is there so the consumer can look up what it
--  has already processed.
--
--  **NEVER UPDATE.** A dedup row is a fact — "this event was processed" —
--  and changing it would let a consumer un-mark an event as processed and
--  process it twice, which is precisely what the table exists to prevent.
--
--  **NEVER DELETE.** A deleted dedup row is a deleted memory of a
--  processed event, and the next delivery of that event would be treated
--  as new. The retention job that ages rows out is `ekyc_audit_retention`,
--  a different role with its own rights.
--
--  **NEVER DDL.** The consumer does not own the `shared` schema.
--
--  **AND NOT ON `shared.outbox`.** The audit consumer needs the dedup
--  table, not the outbox. V8 deliberately gave the cross-tenant outbox
--  read to `ekyc_shared_publisher` and to nobody else; widening it here
--  would undo that.
-- =====================================================================

-- ---------------------------------------------------------------------------
-- The role, created only if it is missing.
--
-- `CREATE ROLE IF NOT EXISTS` is not a thing Postgres has, so the check is
-- explicit. The role is created HERE as well as in `init/`, because `init/`
-- runs ONCE, on the first boot of an EMPTY data directory. A deployment whose
-- database predates the role never runs that part of the script again, so the
-- role never appears — and the grant below would fail with
--
--    ERROR:  role "ekyc_audit_consumer" does not exist
--
-- This is the D152 shape: the migration that grants to a role must also
-- create it, idempotently. The attributes are the same ones
-- `init/02-worker-roles.sql` gives the role — same name, same
-- capabilities, and the same NOBYPASSRLS.
-- ---------------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_audit_consumer') THEN
        CREATE ROLE ekyc_audit_consumer LOGIN PASSWORD 'ekyc_local_dev'
          NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- The schema usage, and the table grant.
--
-- The SCHEMA usage is required and not a convenience: a table grant cannot
-- be resolved without USAGE on the schema that holds the table. The role
-- already has USAGE in practice — `init/02-worker-roles.sql` grants it —
-- but stating it here makes this migration self-sufficient on a database
-- whose `init/` predates the role, which is the same failure mode the
-- role-creation block above covers.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA shared TO ekyc_audit_consumer;
GRANT SELECT, INSERT ON shared.consumer_dedup TO ekyc_audit_consumer;

-- ---------------------------------------------------------------------------
-- And the properties are ASSERTED, not assumed.
--
-- The creation above is idempotent and does NOT repair a role that exists
-- with the WRONG properties — a role that exists with BYPASSRLS set would
-- be created here and then be silently wrong, and a LOGIN-capable
-- BYPASSRLS role is the dangerous case. So the migration REFUSES if the
-- role is not what it must be.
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
      FROM pg_roles WHERE rolname = 'ekyc_audit_consumer';

    IF NOT role_can_login THEN
        RAISE EXCEPTION
            'ekyc_audit_consumer must be able to LOG IN — the worker connects as it to '
            'consume audit.event and write the dedup row.';
    END IF;

    IF role_bypasses_rls THEN
        RAISE EXCEPTION
            'ekyc_audit_consumer must NOT have BYPASSRLS — the dedup table carries '
            'default-deny RLS with FORCE, and a LOGIN-capable role that bypasses it could '
            'read every tenant''s processed-event ledger directly.';
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- And the GRANT is asserted too, for the same reason V7 and V8 assert theirs.
--
-- Without this, a database where the grant was somehow missing would keep
-- the role and lose the permission, and the audit consumer would keep
-- failing with "permission denied for table consumer_dedup" while every
-- migration reported success. That is exactly the failure this migration
-- exists to fix, so it must be able to fail if it does not work.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    can_select boolean;
    can_insert boolean;
    can_update boolean;
    can_delete boolean;
BEGIN
    SELECT has_table_privilege('ekyc_audit_consumer', 'shared.consumer_dedup', 'SELECT'),
           has_table_privilege('ekyc_audit_consumer', 'shared.consumer_dedup', 'INSERT'),
           has_table_privilege('ekyc_audit_consumer', 'shared.consumer_dedup', 'UPDATE'),
           has_table_privilege('ekyc_audit_consumer', 'shared.consumer_dedup', 'DELETE')
      INTO can_select, can_insert, can_update, can_delete;

    IF NOT (can_select AND can_insert) THEN
        RAISE EXCEPTION
            'ekyc_audit_consumer must hold SELECT and INSERT on shared.consumer_dedup — the '
            'insert IS the deduplication decision (one row inserted means new, zero means '
            'already processed), and it happens in the same transaction as the audit write.';
    END IF;

    IF can_update THEN
        RAISE EXCEPTION
            'ekyc_audit_consumer must NOT hold UPDATE on shared.consumer_dedup — a dedup row '
            'is a fact ("this event was processed"), and changing it would let a consumer '
            'un-mark an event and process it twice, which is what the table exists to prevent.';
    END IF;

    IF can_delete THEN
        RAISE EXCEPTION
            'ekyc_audit_consumer must NOT hold DELETE on shared.consumer_dedup — a deleted '
            'dedup row is a deleted memory of a processed event, and the next delivery of '
            'that event would be treated as new. The retention job (ekyc_audit_retention) '
            'ages rows out with its own rights.';
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- And the grant is ASSERTED TO BE NARROW.
--
-- The audit consumer needs the dedup table. It does NOT need the outbox:
-- V8 gave the cross-tenant outbox read to `ekyc_shared_publisher` and to
-- nobody else, deliberately, because the publisher is the platform's one
-- cross-tenant reader. If this migration ever widened the consumer's
-- reach to the outbox, it would undo that isolation — so the boundary is
-- asserted rather than assumed.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    consumer_can_read_outbox boolean;
BEGIN
    SELECT has_table_privilege('ekyc_audit_consumer', 'shared.outbox', 'SELECT')
      INTO consumer_can_read_outbox;

    IF consumer_can_read_outbox THEN
        RAISE EXCEPTION
            'ekyc_audit_consumer must NOT hold SELECT on shared.outbox — the outbox is the '
            'platform''s cross-tenant event path and V8 gives it exactly one reader, the '
            'publisher. The audit consumer needs the dedup table, not the outbox.';
    END IF;
END $$;
