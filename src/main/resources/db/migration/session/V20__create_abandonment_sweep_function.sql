-- =====================================================================
--  db/migration/session/V20__create_abandonment_sweep_function.sql
--
--  THE ABANDONMENT SWEEP — WHO WRITES `ABANDONED`.
--
--  -------------------------------------------------------------------
--  THE PROBLEM THIS SOLVES
--
--  PRD §24.7 scenario #10: "An abandoned session is visible to the bank
--  as ABANDONED."
--
--  And the platform had NO WRITER for that status. `ABANDONED` was
--  read by the uniqueness rule and projected by the merged view, and
--  nothing ever set it — `UniquenessProperties`' own javadoc said so:
--  "nothing in the codebase sets ABANDONED today — would be a column
--  with no writer."
--
--  So a customer who walked away had a session that stayed IN_PROGRESS
--  forever, until it aged out of the uniqueness rule's `IN_PROGRESS`
--  index and blocked nobody while still claiming to be live.
--
--  -------------------------------------------------------------------
--  THE RULE, IN ONE SENTENCE
--
--  A session past its `expires_at` is ABANDONED. An ABANDONED session
--  does NOT block a new session — the customer may start a fresh
--  journey immediately, and may also return to the abandoned one and
--  resume it if the link is still live.
--
--  WHY EXPIRY AND NOT "THE CUSTOMER STOPPED"
--
--  Because "the customer stopped" has NO SIGNAL. There is no
--  heartbeat, no "last seen" column, and `updated_at` moves on ANY
--  write — including the OTP module writing the phone number onto the
--  row. There is no way to distinguish "the customer is here but
--  idle" from "the customer walked away", and a rule that guesses
--  would abandon customers who are merely thinking.
--
--  Expiry is the only observable, defensible signal, and it is the
--  one the PRD itself names: "customer stops, or session expired".
--
--  WHY ABANDONED DOES NOT BLOCK — PRD §13.4
--
--  §13.4: "`FAILED`, `ABANDONED`, `EXPIRED` → Yes, immediately. A
--  failed attempt is not a customer relationship."
--
--  "Immediately" is the load-bearing word. The platform previously
--  made an ABANDONED session block a new one for 24 hours
--  (`abandonedRetryWindow`), which contradicts §13.4 outright.
--
--  And the two rules were MUTUALLY EXCLUSIVE: if a session is swept
--  to ABANDONED at expiry, the customer has already been away for the
--  full session TTL and is then blocked for ANOTHER 24 hours — a
--  48-hour total block that no reading of the PRD supports.
--
--  So the window is removed and this rule is implemented literally.
--  The removal is recorded as a decision in MASTER.md, and it
--  supersedes D112 (whose rationale — "the window matches the resume
--  link's TTL" — is moot, because blocking and resumability are now
--  separate questions).
--
--  -------------------------------------------------------------------
--  WHY THE SWEEP IS NOT TENANT-SCOPED
--
--  It touches many tenants' rows at once. Three reasons it cannot be
--  scoped:
--
--    1. `set_config('app.client_id', ?, true)` sets ONE tenant per
--       transaction. A single transaction cannot be scoped to N.
--    2. DISCOVERING which tenants have sessions is itself a
--       cross-tenant read, which RLS forbids.
--    3. One transaction per tenant is an N+1 over the tenant table.
--
--  And a plain `UPDATE` with no tenant set is worse than an error: the
--  table has `FORCE ROW LEVEL SECURITY` and the app role is
--  NOBYPASSRLS, so the statement matches ZERO ROWS and writes
--  nothing, silently. The sweep would log "swept 0 sessions" forever
--  and nobody would notice. That is the D73-class defect.
--
--  So this is a SECURITY DEFINER function owned by a NOLOGIN
--  BYPASSRLS role — the same pattern as
--  `session.active_session_counts()` (V14).
--
--  -------------------------------------------------------------------
--  WHY A NEW ROLE AND NOT `ekyc_session_metrics`
--
--  `ekyc_session_metrics` is documented as a READ-ONLY discovery role
--  — "COUNTS, not rows and not identifiers" — and V14's guard asserts
--  that it holds nothing but SELECT on session tables and owns exactly
--  ONE function.
--
--  This function WRITES. Giving the metrics role UPDATE would change
--  the character of a role whose entire safety argument is that it
--  cannot do anything but count, and it would make V14's "exactly one
--  function" assertion false — and V14 is an APPLIED migration, which
--  cannot be edited: a checksum change makes Flyway refuse to run.
--
--  So the correction is FORWARD-ONLY: a new role, with its own guard
--  in this migration.
--
--  V14's "exactly one function" assertion is SUPERSEDED by this
--  migration — but it is superseded for a different role, so V14's
--  assertion still holds as written. V14 asserts about
--  `ekyc_session_metrics`; this migration's guard asserts about
--  `ekyc_session_sweeper`. Neither is edited.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION RETURNS A COUNT
--
--  Same reason `active_session_counts()` does: a count says how many,
--  not which, and it cannot be inverted into anything. The caller logs
--  how many sessions were abandoned. If per-tenant detail is ever
--  wanted, it should be widened DELIBERATELY then, with the same
--  scrutiny — not speculatively now.
--
--  -------------------------------------------------------------------
--  WHY `FOR UPDATE SKIP LOCKED`
--
--  Multiple API instances run this sweep concurrently. Without the
--  lock, two instances would select the same expired sessions and both
--  try to update them, and the second would block on the first's row
--  lock for the length of the first's transaction — turning a sweep
--  into a convoy.
--
--  `SKIP LOCKED` makes each instance take a DISJOINT set. The
--  `WHERE status = 'IN_PROGRESS'` predicate then makes the update
--  itself idempotent: if two instances somehow reach the same row, the
--  second's UPDATE matches zero rows and the row is unchanged.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS VOLATILE
--
--  Unlike V14's count, this one WRITES, so it must be VOLATILE —
--  PostgreSQL will not let a VOLATILE function be called from a
--  parallel-safe context it cannot be, and a function that modifies
--  data MUST be declared VOLATILE. Declaring it otherwise would be
--  a lie about what it does.
--
--  -------------------------------------------------------------------
--  WHY THE SEARCH PATH IS PINNED
--
--  A SECURITY DEFINER function with an unpinned search_path is a
--  well-known hazard: a caller who can create objects in a schema
--  earlier in the path could shadow a table name and have the
--  function's elevated privileges applied to THEIR object.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE SWEEP.
--
--  `p_limit` bounds one pass, so the sweep cannot hold locks on an
--  unbounded number of rows in a single transaction. A sweep that
--  swept everything at once would take a long lock and grow with the
--  table; a sweep that takes a bounded number per pass and runs
--  again a minute later converges, and the intermediate state is
--  invisible — a session that is one minute past expiry is
--  indistinguishable from one that is one second past it.
--
--  `p_now` is a parameter rather than `now()` so that the caller
--  controls the clock. The test calls the function with a fixed
--  instant; `now()` would be the database's clock, which the test
--  cannot place.
--
--  The `ORDER BY expires_at` means the OLDEST expired sessions are
--  swept first — the ones that have been waiting longest, and the ones
--  whose uniqueness-rule index entry is most stale.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS PLPGSQL AND NOT SQL
--
--  The function has to return the NUMBER OF ROWS IT CHANGED, and the
--  natural SQL body — `UPDATE ... RETURNING 1` — does not give that.
--
--  A `LANGUAGE sql` function whose body is `UPDATE ... RETURNING 1`
--  returns a SET OF that column. Declaring the return type as
--  `integer` does NOT turn it into a count — it makes PostgreSQL
--  return the FIRST ROW of the set, and to raise "query returned more
--  than one row" if there is more than one.
--
--  So an unswept-count function would report 1 for a pass that
--  abandoned 500 sessions, and would ERROR on the second pass. The
--  caller logs that number, so the error would be in the log rather
--  than in the data — and the sweep would be retried, hitting the
--  same error again.
--
--  Wrapping the UPDATE in `SELECT count(*) FROM ( ... )` is not
--  available either: a data-modifying statement cannot be nested in
--  a subquery that way ("syntax error at or near UPDATE").
--
--  So the function is PLPGSQL and uses `GET DIAGNOSTICS ROW_COUNT`
--  — the standard way to learn how many rows an UPDATE affected. The
--  count is then returned exactly as claimed.
-- ---------------------------------------------------------------------
CREATE OR REPLACE FUNCTION session.abandon_expired_sessions(p_now timestamptz, p_limit integer)
RETURNS bigint
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
SET search_path = pg_catalog, session
AS $$
DECLARE
    abandoned bigint;
BEGIN
    WITH swept AS (
        SELECT id
          FROM session.kyc_sessions
         WHERE status = 'IN_PROGRESS'
           AND expires_at < p_now
         ORDER BY expires_at
         LIMIT p_limit
         FOR UPDATE SKIP LOCKED
    )
    UPDATE session.kyc_sessions s
       SET status = 'ABANDONED',
           updated_at = p_now
      FROM swept
     WHERE s.id = swept.id;

    GET DIAGNOSTICS abandoned = ROW_COUNT;

    RETURN abandoned;
END;
$$;

ALTER FUNCTION session.abandon_expired_sessions(timestamptz, integer)
    OWNER TO ekyc_session_sweeper;

-- The API's own session role may EXECUTE it. EXECUTE is the ONLY
-- privilege granted to the API's role — it still holds no UPDATE on
-- the table, so it can ask the function to abandon expired sessions
-- and can do nothing else.
GRANT EXECUTE ON FUNCTION session.abandon_expired_sessions(timestamptz, integer)
    TO ekyc_session_app;

-- The definer needs USAGE on the `session` schema.
--
-- A SECURITY DEFINER function's body executes with its OWNER's privileges,
-- so the body's `session.kyc_sessions` reference must be resolvable against
-- the `session` schema BY THE OWNER. Without this the function fails at
-- runtime with "permission denied for schema session" — for EVERY caller,
-- including the API's own session role, which does have USAGE itself and
-- therefore does not reveal whose privilege is missing.
--
-- The grant lives in the platform's init script
-- (`ekyc-platform-infra/init/03-api-metrics-roles.sql`) because the role
-- itself lives there, and it lives in the test fixture's
-- `db/test-schema-init.sql` for the same reason. Both must grant it, or
-- the fixture and the deployment disagree.
GRANT USAGE ON SCHEMA session TO ekyc_session_sweeper;

-- The function's owner needs SELECT and UPDATE on the table it sweeps.
--
-- A function's body executes with the privileges of its OWNER, so the
-- owner must be able to read the rows it selects AND write the rows it
-- updates. Without this the function fails at runtime with
-- "permission denied for table kyc_sessions" — for EVERY caller.
GRANT SELECT, UPDATE ON session.kyc_sessions TO ekyc_session_sweeper;

-- ---------------------------------------------------------------------
--  THE EXCEPTION CANNOT SILENTLY WIDEN.
--
--  The same discipline as V14's guard, applied to the new role. This
--  role WRITES, so its guard is tighter in one way (it must hold
--  exactly SELECT and UPDATE, and on exactly one table) and looser in
--  another (it may own one function — this one).
--
--  It also asserts the role is NOLOGIN. That is the load-bearing
--  property: a BYPASSRLS role that can CONNECT could update every
--  tenant's sessions directly, and this function's narrowness would be
--  a promise rather than a fact.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    extra_privileges text;
    role_can_login boolean;
    owned_functions text;
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_session_sweeper') THEN
        RAISE EXCEPTION
            'the ekyc_session_sweeper role does not exist — it is created by '
            'ekyc-platform-infra/init/03-api-metrics-roles.sql, which runs before the '
            'migrations';
    END IF;

    -- Exactly SELECT and UPDATE on session.kyc_sessions. Nothing else.
    SELECT string_agg(format('%s on %s', privilege_type, table_schema || '.' || table_name), ', ')
      INTO extra_privileges
      FROM information_schema.table_privileges
     WHERE grantee = 'ekyc_session_sweeper'
       AND NOT (privilege_type IN ('SELECT', 'UPDATE')
                AND table_schema = 'session'
                AND table_name = 'kyc_sessions');

    IF extra_privileges IS NOT NULL THEN
        RAISE EXCEPTION
            'ekyc_session_sweeper must hold only SELECT and UPDATE on session.kyc_sessions, '
            'but it also holds: %',
            extra_privileges;
    END IF;

    -- NOLOGIN. The load-bearing property.
    SELECT rolcanlogin INTO role_can_login
      FROM pg_roles WHERE rolname = 'ekyc_session_sweeper';

    IF role_can_login THEN
        RAISE EXCEPTION
            'ekyc_session_sweeper must be NOLOGIN — it exists only to own the '
            'abandonment-sweep function';
    END IF;

    -- Exactly one function. A second one would be a second way out of
    -- the role's UPDATE privilege, and the argument for the exception is
    -- that there is exactly one narrow way out.
    SELECT string_agg(p.proname, ', ')
      INTO owned_functions
      FROM pg_proc p
      JOIN pg_roles r ON r.oid = p.proowner
     WHERE r.rolname = 'ekyc_session_sweeper';

    IF owned_functions IS DISTINCT FROM 'abandon_expired_sessions' THEN
        RAISE EXCEPTION
            'ekyc_session_sweeper must own exactly one function (abandon_expired_sessions), '
            'but it owns: %',
            coalesce(owned_functions, 'none');
    END IF;
END $$;
