-- =====================================================================
--  db/migration/session/V14__create_session_metrics_function.sql
--
--  THE PLATFORM-WIDE SESSION COUNT — task 9.13b.
--
--  -------------------------------------------------------------------
--  WHY THIS IS V14 AND NOT V10
--
--  This was written as V10. Jahid's task 8.3 and 8.4 landed a
--  V10__create_otp_challenges, a V11, a V12 and a V13 in the same
--  directory while this file was in flight, so the two V10s collided.
--
--  A duplicate version number is not a warning -- Flyway refuses to run
--  the migration set, and the API cannot start. And the collision is
--  invisible until somebody runs the migrations: both files are
--  individually valid.
--
--  So this is V14, above everything Jahid has. It stays a MIGRATION
--  rather than being folded into an existing one, and it renumbers its
--  own name in the filename AND in this header -- a migration whose
--  header says V10 while its filename says V14 is a lie somebody will
--  believe later.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  Task 9.13's "PLATFORM OVERVIEW" dashboard has a panel that answers
--  "how many KYC journeys are in flight right now?". The answer is a
--  COUNT over session.kyc_sessions across every tenant — and the
--  platform's RLS model refuses to give that away to any role that
--  can log in:
--
--    SELECT count(*) FROM session.kyc_sessions;
--
--  returns ZERO ROWS, not an error, for ekyc_session_app. The table
--  carries a default-deny RLS policy over client_id with FORCE ROW
--  LEVEL SECURITY, and every LOGIN role in the platform is
--  NOSUPERUSER NOBYPASSRLS. A statement with no tenant context
--  matches nothing.
--
--  Without this function the dashboard panel is permanently empty, and
--  an empty panel and a broken panel look identical to whoever is on
--  call.
--
--  -------------------------------------------------------------------
--  WHY THE ROLE IS NOT THE API'S OWN SESSION ROLE
--
--  ekyc_session_app reads and writes session rows for every tenant's
--  live journey — names, phone ciphertexts, session token hashes.
--  Giving it BYPASSRLS would mean one missing tenant context turns a
--  query into a cross-tenant data leak, instead of into an empty
--  result set. The platform's rule is that a role with power beyond
--  its own tenant's data must not be able to CONNECT.
--
--  So the function is owned by ekyc_session_metrics: a NOLOGIN role
--  with BYPASSRLS, created by ekyc-platform-infra/init/03-api-metrics-roles.sql.
--  It cannot be logged in to, so its SELECT privilege is only usable
--  through this function.
--
--  The reasoning, the measured failures and the pattern are the same
--  ones the audit retention job's discovery role went through (task
--  5.10). This is the second instance of that pattern, not a new one.
--
--  -------------------------------------------------------------------
--  WHAT THE FUNCTION RETURNS: COUNTS, NOT ROWS, NOT IDENTIFIERS
--
--  The audit discovery function returns DISTINCT client_ids — an
--  IDENTIFIER, which is one step away from a row. This one returns
--  COUNTS, which is not: a count says how many, not which, and it
--  cannot be inverted into anything.
--
--  The function takes NO parameters. There is no way to ask it a
--  question about a row's contents, and no way to use it to reach a
--  row.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS STABLE, NOT VOLATILE
--
--  STABLE means the function sees a consistent snapshot of the
--  database for the length of the calling statement. That is what a
--  COUNT wants: a count that changed halfway through would be a count
--  of nothing in particular. VOLATILE would also be WRONG for a
--  different reason — it would forbid the planner from using the
--  result in a larger query's estimate, and a COUNT does not belong
--  in a planner's estimate anyway.
--
--  -------------------------------------------------------------------
--  WHY THE SEARCH PATH IS PINNED
--
--  A SECURITY DEFINER function with an unpinned search_path is a
--  well-known hazard: a caller who can create objects in a schema
--  earlier in the path could shadow a table name and have the
--  function's elevated privileges applied to THEIR object. Pinning
--  it to pg_catalog, session removes the possibility entirely.
-- =====================================================================

-- ---------------------------------------------------------------------
-- The count of sessions, broken down by status.
--
-- The breakdown is what makes the dashboard useful. "142 sessions in
-- flight" is a number; "142 in flight, 3 pending maker review, 1
-- rejected" is a picture. The grouping costs nothing and the extra
-- columns answer questions the platform overview panel is going to be
-- asked anyway.
--
-- The status list is the table's own CHECK constraint, so a status
-- outside this set cannot occur — but the function does not filter on
-- status, because a count of every status is what the caller needs and
-- letting the table's own constraint define the set means the two
-- cannot drift.
-- ---------------------------------------------------------------------
CREATE OR REPLACE FUNCTION session.active_session_counts()
RETURNS TABLE (
    status text,
    sessions bigint
)
LANGUAGE sql
SECURITY DEFINER
STABLE
SET search_path = pg_catalog, session
AS $$
    SELECT s.status, count(*)::bigint
    FROM session.kyc_sessions s
    GROUP BY s.status;
$$;

ALTER FUNCTION session.active_session_counts() OWNER TO ekyc_session_metrics;

-- The API's own session role may EXECUTE it.
--
-- EXECUTE is the ONLY privilege granted. The API's role still holds no
-- SELECT on the table that lets it read a row across tenants — it can
-- ask the function for a count, and that is the entire extent of what
-- it can do.
GRANT EXECUTE ON FUNCTION session.active_session_counts() TO ekyc_session_app;

-- The function's owner needs SELECT on the table it counts.
--
-- A function's body executes with the privileges of its OWNER, so the
-- owner must be able to read the table. Without this the function
-- fails at runtime with "permission denied for table kyc_sessions" —
-- for EVERY caller, including the API's own session role.
GRANT SELECT ON session.kyc_sessions TO ekyc_session_metrics;

-- ---------------------------------------------------------------------
-- THE EXCEPTION CANNOT SILENTLY WIDEN.
--
-- This block FAILS the migration if the discovery role has gained
-- anything beyond SELECT on this one table. The role is NOLOGIN, so
-- the only way it could be used is through a function it owns — and
-- the more functions it owns, the wider the hole. This check makes
-- sure there is exactly one.
--
-- It also asserts the role is still NOLOGIN. If somebody made it
-- LOGIN, the whole safety argument collapses: a BYPASSRLS role that
-- can connect could read every tenant's session rows directly, and
-- this function's narrowness would be a promise rather than a fact.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    extra_privileges text;
    role_can_login boolean;
    owned_functions text;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_session_metrics') THEN
        RAISE EXCEPTION
            'the ekyc_session_metrics role does not exist — it is created by '
            'ekyc-platform-infra/init/03-api-metrics-roles.sql, which runs before the '
            'migrations';
    END IF;

    -- Exactly SELECT on session.kyc_sessions. Nothing else, anywhere.
    SELECT string_agg(format('%s on %s', privilege_type, table_schema || '.' || table_name), ', ')
      INTO extra_privileges
      FROM information_schema.table_privileges
     WHERE grantee = 'ekyc_session_metrics'
       AND privilege_type <> 'SELECT'
       AND table_schema = 'session';

    IF extra_privileges IS NOT NULL THEN
        RAISE EXCEPTION
            'ekyc_session_metrics must hold nothing but SELECT on session tables, but it also holds: %',
            extra_privileges;
    END IF;

    -- And no privilege at all on any OTHER schema.
    SELECT string_agg(format('%s on %s.%s', privilege_type, table_schema, table_name), ', ')
      INTO extra_privileges
      FROM information_schema.table_privileges
     WHERE grantee = 'ekyc_session_metrics'
       AND table_schema <> 'session';

    IF extra_privileges IS NOT NULL THEN
        RAISE EXCEPTION
            'ekyc_session_metrics must hold no table privilege outside the session schema, but it holds: %',
            extra_privileges;
    END IF;

    -- NOLOGIN. The load-bearing property.
    SELECT rolcanlogin INTO role_can_login
      FROM pg_roles WHERE rolname = 'ekyc_session_metrics';

    IF role_can_login THEN
        RAISE EXCEPTION
            'ekyc_session_metrics must be NOLOGIN — it exists only to own the '
            'session-count function';
    END IF;

    -- Exactly one function. A second one would be a second way out of the
    -- role's SELECT privilege, and the argument for the exception is that
    -- there is exactly one narrow way out.
    SELECT string_agg(p.proname, ', ')
      INTO owned_functions
      FROM pg_proc p
      JOIN pg_roles r ON r.oid = p.proowner
     WHERE r.rolname = 'ekyc_session_metrics';

    IF owned_functions IS DISTINCT FROM 'active_session_counts' THEN
        RAISE EXCEPTION
            'ekyc_session_metrics must own exactly one function (active_session_counts), but it owns: %',
            coalesce(owned_functions, 'none');
    END IF;
END $$;
