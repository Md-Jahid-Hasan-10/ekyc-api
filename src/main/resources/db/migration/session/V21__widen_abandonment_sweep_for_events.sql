-- =====================================================================
--  db/migration/session/V21__widen_abandonment_sweep_for_events.sql
--
--  THE DELIBERATE WIDENING OF THE ABANDONMENT SWEEP.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  MASTER.md task 1.4 names four session events:
--  session.created, session.step_completed, session.submitted and
--  session.abandoned. Three of them are written by the API's own code.
--  The fourth was not, and could not be — because the sweep that
--  abandons sessions was built to return a COUNT and nothing else.
--
--  V20 said, in its own words:
--
--    "Same reason `active_session_counts()` does: a count says how
--     many, not which, and it cannot be inverted into anything. The
--     caller logs how many sessions were abandoned. If per-tenant
--     detail is ever wanted, it should be widened DELIBERATELY then,
--     with the same scrutiny — not speculatively now."
--
--  This is that widening, done deliberately, with the scrutiny.
--
--  -------------------------------------------------------------------
--  WHAT IS WIDENED, AND WHAT IS NOT
--
--  The ORIGINAL function is NOT CHANGED. `abandon_expired_sessions`
--  still returns a bigint count and still counts nothing else. It is
--  an applied migration and its checksum is locked, but more
--  importantly it is the right function for the job it does: the
--  sweep's own decision is "how many did I abandon", and the log
--  line that says so is exactly right.
--
--  A SECOND function is added alongside it, which does the same
--  sweep and ALSO returns the ids of the sessions it abandoned.
--
--  WHY A SECOND FUNCTION AND NOT A CHANGED ONE
--
--  Two reasons, and both are about the argument the count was making.
--
--    * A count is what a CALLER needs when it wants a number. The
--      original function's callers — the sweep's log line, and the
--      scenario tests — want exactly that, and a widened return
--      type would change a signature that other code depends on.
--
--    * The two callers have DIFFERENT trust requirements. The
--      original's caller is the scheduler, which needs a number. The
--      new one's caller is the event publisher, which needs the ids
--      of the sessions it must write events for. Putting both in one
--      function would give the scheduler's caller a privilege it does
--      not need, for no reason.
--
--  -------------------------------------------------------------------
--  WHY THE NEW FUNCTION IS DELIBERATELY NARROWER THAN IT COULD BE
--
--  It returns what the EVENT needs, and nothing else. Specifically:
--
--    * it returns the session's id, its tenant, and its customer
--      reference — because the event needs all three: the id is the
--      aggregate, the tenant is the row's `client_id` and the
--      envelope's tenant, and the customer reference is the one
--      customer fact PRD §15 allows out (it is the BANK's own
--      identifier for the customer, not the customer's PII);
--
--    * it does NOT return phone numbers, email addresses, step
--      results, OCR fields, scores, or reviewer comments — none of
--      those are needed to write the event, and PRD §15 puts scores
--      and internal detail on the list of things that never leave;
--
--    * it returns the sessions THIS CALL abandoned, not every
--      abandoned session — so the caller cannot use it to enumerate
--      other tenants' abandoned journeys;
--
--    * it is bounded by the same `p_limit` the original has, so one
--      pass cannot hold an unbounded number of locks.
--
--  The privacy property the count had — "a count cannot be inverted
--  into anything" — is NOT preserved, and it is not claimed to be.
--  What IS preserved is the direction of the leak: the caller is the
--  platform's own scheduler, it already has the privilege to abandon
--  sessions, and it learns only about the sessions it just
--  abandoned. It cannot learn about a session it did not touch.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS SECURITY DEFINER AND OWNED BY THE SAME ROLE
--
--  For the same reason the original is: the sweep is a cross-tenant
--  write, and the API's session role is NOBYPASSRLS, so an unscoped
--  UPDATE would match ZERO ROWS and write nothing — silently. The
--  function needs an owner that can.
--
--  And it is owned by `ekyc_session_sweeper` — the SAME role, not a
--  third one — because that role's entire purpose is "the sweep".
--  A new role would need its own init script, its own fixture
--  entry, and its own guard, and it would own exactly one function
--  anyway.
--
--  WHICH MEANS V20's GUARD MUST BE SUPERSEDED.
--
--  V20 asserts that `ekyc_session_sweeper` owns EXACTLY ONE function:
--  `abandon_expired_sessions`. This migration gives it a second.
--  So V20's assertion is now FALSE as written.
--
--  V20 is an APPLIED migration and its checksum cannot change
--  without Flyway refusing to run — so it cannot be edited. The
--  assertion is superseded FORWARD-ONLY, by this migration's own
--  guard, which asserts the WIDENED rule: exactly two functions,
--  and both named.
--
--  This is the same pattern V20 used to supersede V14's "exactly one
--  function" assertion about a DIFFERENT role.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE WIDENED SWEEP.
--
--  It is the same sweep as the original — same predicate, same
--  ordering, same SKIP LOCKED, same bound — and it returns what it
--  abandoned INSTEAD of their count.
--
--  The rows come from the UPDATE's own RETURNING clause, so they are
--  exactly the rows this call changed. A row another instance swept
--  a moment earlier is not in this result, because this UPDATE's
--  WHERE clause (`status = 'IN_PROGRESS'`) matched zero rows for it.
--
--  So two API instances running this concurrently produce DISJOINT
--  result sets — which is the property that lets each of them publish
--  events for exactly the sessions it abandoned, with no overlap and
--  no gap.
--
--  `customer_reference` is returned as it is stored: the BANK's own
--  identifier for the customer. It is the one fact PRD §15 allows
--  out, and it is what lets the bank match the event to its own
--  record.
--
--  -------------------------------------------------------------------
--  WHY THE RETURN COLUMNS ARE PREFIXED WITH `out_`
--
--  THIS IS NOT COSMETIC. It is the difference between a sweep that
--  works and a sweep that fails on every single pass.
--
--  A `RETURNS TABLE (...)` in a PL/pgSQL function does not merely
--  DESCRIBE the result — it DECLARES OUTPUT PARAMETERS. Those
--  parameters become variables in the function's scope, and an
--  unqualified column reference inside the body is then ambiguous
--  between the variable and the table column.
--
--  With the output columns named `session_id`, `client_id` and
--  `customer_reference` — the same names as the columns of
--  `session.kyc_sessions` — the body's `SELECT id, client_id,
--  customer_reference` resolves to NOTHING, and the sweep fails with:
--
--    ERROR: column reference "client_id" is ambiguous
--    DETAIL: It could refer to either a PL/pgSQL variable or a table column.
--    CONTEXT: PL/pgSQL function abandon_expired_sessions_with_ids(...)
--             line 3 at RETURN QUERY
--
--  And it fails SILENTLY, in the worst possible way: `CREATE OR
--  REPLACE FUNCTION` succeeds, because PostgreSQL does not resolve
--  the body's column references until the function is CALLED. So the
--  migration applies cleanly, Flyway records it as applied, and the
--  defect only appears at runtime — as a scheduled task that fails
--  every pass and logs a warning nobody reads, on a fresh database
--  where the sweep was supposed to work.
--
--  It is a MEASURED failure: it broke the abandonment sweep on every
--  pass of `SchemaReadyRaceIT`, and the session stayed IN_PROGRESS
--  forever.
--
--  The fix is to make the collision IMPOSSIBLE rather than to
--  disambiguate it at each reference. The output parameters are
--  renamed with an `out_` prefix, so no column of
--  `session.kyc_sessions` can ever share a name with them. The
--  table is ALSO aliased (`k`) in the inner SELECT, so every column
--  reference in the body is explicitly qualified — belt and braces,
--  because the next person to widen this function must not have to
--  rediscover the ambiguity.
--
--  V20 did not hit this because it returns a SCALAR (`bigint`), and
--  a scalar-returning function declares no output parameters at all.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS DROPPED BEFORE IT IS CREATED
--
--  `CREATE OR REPLACE FUNCTION` CANNOT CHANGE A FUNCTION'S RETURN TYPE.
--  PostgreSQL says so outright:
--
--    ERROR: cannot change return type of existing function
--    DETAIL: Row type defined by OUT parameters is different.
--    HINT: Use DROP FUNCTION ... first.
--
--  And a `RETURNS TABLE` IS the function's row type — it is defined
--  by the OUT parameters. So if this migration is ever applied with
--  the wrong output column names, `CREATE OR REPLACE` will refuse to
--  correct it, and the only way forward would be to edit an applied
--  migration — which Flyway refuses to do, because the checksum is
--  locked.
--
--  That is a dead end, and it is the reason the DROP is here. The
--  function is dropped first, so the migration is CORRECTABLE FORWARD:
--  if this migration is ever found to be wrong, the correction is a
--  new version of it, not an edit of this one.
--
--  The drop is safe here because this migration is the function's only
--  creator, so it cannot drop a function some other migration
--  depends on.
-- ---------------------------------------------------------------------
DROP FUNCTION IF EXISTS session.abandon_expired_sessions_with_ids(timestamptz, integer);

CREATE FUNCTION session.abandon_expired_sessions_with_ids(
        p_now timestamptz,
        p_limit integer)
RETURNS TABLE (out_session_id uuid, out_client_id uuid, out_customer_reference text)
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
SET search_path = pg_catalog, session
AS $$
BEGIN
    RETURN QUERY
    WITH swept AS (
        SELECT k.id, k.client_id, k.customer_reference
          FROM session.kyc_sessions k
         WHERE k.status = 'IN_PROGRESS'
           AND k.expires_at < p_now
         ORDER BY k.expires_at
         LIMIT p_limit
         FOR UPDATE SKIP LOCKED
    )
    UPDATE session.kyc_sessions s
       SET status = 'ABANDONED',
           updated_at = p_now
      FROM swept
     WHERE s.id = swept.id
    RETURNING s.id, s.client_id, s.customer_reference;
END;
$$;

ALTER FUNCTION session.abandon_expired_sessions_with_ids(timestamptz, integer)
    OWNER TO ekyc_session_sweeper;

-- The API's own session role may EXECUTE it. EXECUTE is the ONLY
-- privilege granted to the API's role — it still holds no UPDATE on
-- the table, so it can ask the function to abandon expired sessions
-- and can do nothing else.
GRANT EXECUTE ON FUNCTION session.abandon_expired_sessions_with_ids(timestamptz, integer)
    TO ekyc_session_app;

-- ---------------------------------------------------------------------
--  THE GUARD — THE WIDENED RULE.
--
--  It replaces V20's "exactly one function" assertion for this role.
--  The rule is now: exactly TWO functions, and both are named. A
--  THIRD would be a third way out of the role's UPDATE privilege, and
--  the argument for the exception is that there are exactly two
--  narrow ways out — both of them the sweep.
--
--  Everything else about the role is unchanged and is re-asserted
--  here: NOLOGIN, and exactly SELECT and UPDATE on exactly one
--  table.
--
--  -------------------------------------------------------------------
--  AND THE FUNCTION IS ACTUALLY CALLED.
--
--  This is the part that would have caught the defect this migration
--  originally shipped with.
--
--  `CREATE OR REPLACE FUNCTION` does NOT resolve the body's column
--  references. PostgreSQL parses and stores the body, and the
--  reference resolution happens on the first CALL. So a migration that
--  creates a function with an ambiguous column reference applies
--  CLEANLY, Flyway records it as applied, and the function fails on
--  every single invocation from then on — invisibly, because the
--  caller is a scheduled task that swallows its own exceptions.
--
--  That is a whole class of defect that a "does the object exist?"
--  guard cannot see, because the object DOES exist. The only way to
--  know a function works is to CALL it.
--
--  So the guard calls it, with a limit of ZERO so it sweeps nothing
--  and touches no rows. A limit of zero still executes the body —
--  which is where the ambiguity was — and it cannot abandon a
--  session, so it is safe to run against a database that already has
--  live traffic.
--
--  The call is wrapped so that the guard's own failure message says
--  what is actually wrong, rather than surfacing a bare
--  "column reference is ambiguous" with no indication of which
--  migration introduced it.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    extra_privileges text;
    role_can_login boolean;
    owned_functions text;
    probe_error text;
BEGIN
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
            'abandonment-sweep functions';
    END IF;

    -- EXACTLY TWO FUNCTIONS, AND BOTH NAMED.
    --
    -- This supersedes V20's "exactly one function" assertion, which
    -- is now false as written and cannot be edited because V20 is an
    -- applied migration with a locked checksum.
    SELECT string_agg(p.proname, ', ' ORDER BY p.proname)
      INTO owned_functions
      FROM pg_proc p
      JOIN pg_roles r ON r.oid = p.proowner
     WHERE r.rolname = 'ekyc_session_sweeper';

    IF owned_functions IS DISTINCT FROM
            'abandon_expired_sessions, abandon_expired_sessions_with_ids' THEN
        RAISE EXCEPTION
            'ekyc_session_sweeper must own exactly two functions '
            '(abandon_expired_sessions, abandon_expired_sessions_with_ids), '
            'but it owns: %',
            coalesce(owned_functions, 'none');
    END IF;

    -- THE FUNCTION MUST ACTUALLY RUN.
    --
    -- A limit of zero sweeps nothing. What it does is execute the
    -- body, which is where an ambiguous column reference is detected.
    BEGIN
        PERFORM * FROM session.abandon_expired_sessions_with_ids(now(), 0);
    EXCEPTION WHEN OTHERS THEN
        probe_error := SQLERRM;
    END;

    IF probe_error IS NOT NULL THEN
        RAISE EXCEPTION
            'session.abandon_expired_sessions_with_ids(timestamptz, integer) was created '
            'but does not run: % . A PL/pgSQL function body is not resolved until it is '
            'CALLED, so a body with an ambiguous column reference applies cleanly and then '
            'fails on every invocation. Check that no RETURNS TABLE output parameter shares '
            'a name with a column of the table the body reads.',
            probe_error;
    END IF;
END $$;
