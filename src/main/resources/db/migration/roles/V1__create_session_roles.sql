-- =====================================================================
--  db/migration/roles/V1__create_session_roles.sql
--
--  THE TWO NOLOGIN BYPASSRLS ROLES THE SESSION MIGRATIONS DEPEND ON.
--
--  -------------------------------------------------------------------
--  THE PROBLEM THIS SOLVES
--
--  Two of the session schema's migrations need a role that is NOT the
--  session app role:
--
--    - V14 creates `session.active_session_counts()`, owned by
--      `ekyc_session_metrics` — a NOLOGIN BYPASSRLS role, because the
--      count must cross tenants and the app role is NOBYPASSRLS.
--
--    - V20 creates `session.abandon_expired_sessions()`, owned by
--      `ekyc_session_sweeper` — the same shape, but it WRITES.
--
--  Both migrations ASSUME the role already exists, and both raise
--  "the role does not exist" if it does not. The roles were created
--  by `ekyc-platform-infra/init/03-api-metrics-roles.sql`.
--
--  AND THAT IS THE TRAP.
--
--  `init/` is mounted into Postgres's `docker-entrypoint-initdb.d`, and
--  Postgres runs everything in it ONCE — on the first boot of an EMPTY
--  data directory. A deployment whose database was created BEFORE a
--  role was added to `init/` will NEVER run that part of the script
--  again, so the role never appears.
--
--  Measured, not assumed. A database created from the init script as
--  it stood BEFORE `ekyc_session_sweeper` was added:
--
--    SELECT rolname FROM pg_roles
--     WHERE rolname IN ('ekyc_session_metrics','ekyc_session_sweeper');
--
--    ekyc_session_metrics
--
--  — one row, not two. And applying V20 to that database verbatim:
--
--    psql:<stdin>:226: ERROR:  role "ekyc_session_sweeper" does not exist
--
--  The deployment cannot be fixed by `docker compose down -v`: that
--  DROPS THE DATABASE, and a real deployment's database holds the
--  bank's customers' sessions. The platform-infra README documents
--  `down -v` as the recovery for a changed init script, and that
--  recovery is unusable in production for exactly this reason.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A MIGRATION LOCATION, NOT A MIGRATION IN `session`
--
--  Because of the ORDER. This migration has to run BEFORE V14 and
--  BEFORE V20, and a migration in the `session` series cannot: Flyway
--  applies a location's migrations in version order, and `V14` and
--  `V20` are in the `session` series, so any `session` migration
--  numbered above 20 runs after them.
--
--  A separate LOCATION is applied FIRST — the same mechanism the
--  merged-records view already uses for exactly this kind of
--  ordering constraint (`db/migration/record`, applied LAST because
--  the view spans two schemas). The location here is applied FIRST
--  because the roles must exist before the migrations that use them.
--
--  And the roles DO NOT BELONG TO THE `session` SERIES, which is the
--  deeper reason this is the right shape rather than a workaround:
--  a role is a CLUSTER-WIDE object. It is not owned by a schema, it
--  is not a table in it, and it has no schema to live in. Putting it
--  in the `session` series was always a category error — it worked
--  only because the `session` migrations happened to be the first
--  ones that needed it, and because the roles' own creation was
--  pushed off to `init/` where the series could not reach it.
--
--  -------------------------------------------------------------------
--  WHY CREATING THEM HERE IS SAFE, AND NOT A WIDENING
--
--  `CREATE ROLE IF NOT EXISTS` is not a thing Postgres has, so this
--  does the existence check explicitly. The role is created ONLY if
--  it is missing, and with EXACTLY the properties the two guards
--  assert:
--
--    - NOLOGIN — it exists only to own a function. A role that can
--      CONNECT could read (or write) every tenant's rows directly,
--      and the narrowness of the function would be a promise rather
--      than a fact. This is the load-bearing property.
--
--    - BYPASSRLS — the whole reason the role exists. The table
--      carries FORCE ROW LEVEL SECURITY, so a role without it
--      matches zero rows and the sweep would report "swept 0
--      sessions" forever, silently.
--
--    - NOSUPERUSER NOCREATEDB NOCREATEROLE — a BYPASSRLS role with
--      CREATEROLE could mint more BYPASSRLS roles.
--
--  AND NOTHING ELSE IS GRANTED HERE. The grants the two functions
--  need — USAGE on the `session` schema, SELECT on
--  `session.kyc_sessions` for the metrics role, SELECT and UPDATE for
--  the sweeper — are granted by V14 and V20 themselves, immediately
--  after they take ownership of the functions. Those grants are
--  applied by the migration that needs them, so a role that exists
--  but has not yet been granted anything is a role that can do
--  nothing at all.
--
--  The `init/` script still creates the roles, and still asserts
--  their properties. The two must AGREE, and they do: this
--  migration creates the role with the same attributes, and both
--  guards then assert the properties on whatever exists. If they
--  ever disagree, the guard refuses — which is the point of a guard.
-- =====================================================================

-- ---------------------------------------------------------------------
--  `ekyc_session_metrics` — the READ-ONLY discovery role.
--
--  Created by `ekyc-platform-infra/init/03-api-metrics-roles.sql` as
--  well, and asserted by V14's guard: NOLOGIN, BYPASSRLS, SELECT on
--  `session.kyc_sessions` and nothing else, owning exactly one
--  function.
-- ---------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_session_metrics') THEN
        CREATE ROLE ekyc_session_metrics NOLOGIN
          NOSUPERUSER NOCREATEDB NOCREATEROLE BYPASSRLS;
    END IF;
END $$;

-- ---------------------------------------------------------------------
--  `ekyc_session_sweeper` — the role that WRITES.
--
--  Created by `ekyc-platform-infra/init/03-api-metrics-roles.sql` as
--  well, and asserted by V20's guard: NOLOGIN, BYPASSRLS, exactly
--  SELECT and UPDATE on `session.kyc_sessions`, owning exactly one
--  function.
-- ---------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_session_sweeper') THEN
        CREATE ROLE ekyc_session_sweeper NOLOGIN
          NOSUPERUSER NOCREATEDB NOCREATEROLE BYPASSRLS;
    END IF;
END $$;

-- ---------------------------------------------------------------------
--  AND THE PROPERTIES ARE ASSERTED, NOT ASSUMED.
--
--  The creation above is idempotent and does NOT repair a role that
--  exists with the WRONG properties — a role that exists with
--  LOGIN set, or without BYPASSRLS, would be created here and then
--  be silently wrong. So the load-bearing properties are checked
--  explicitly, and the migration REFUSES if either role is not what
--  it must be.
--
--  This is deliberately narrower than V14's and V20's guards, which
--  also assert the GRANT set and the owned functions — those belong
--  to the migrations that make the grants, and they run after this
--  one. This migration asserts only what it is responsible for: that
--  the roles EXIST and that the two properties that make them safe
--  are the ones they must have.
--
--  A role that exists but is LOGIN-able is the dangerous case, and it
--  is the one worth refusing on: a BYPASSRLS role that can CONNECT
--  can read or write every tenant's sessions directly, and the
--  narrowness of the function that owns it becomes a promise rather
--  than a fact.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    role_can_login boolean;
    role_bypasses_rls boolean;
BEGIN
    SELECT rolcanlogin, rolbypassrls
      INTO role_can_login, role_bypasses_rls
      FROM pg_roles WHERE rolname = 'ekyc_session_metrics';

    IF role_can_login THEN
        RAISE EXCEPTION
            'ekyc_session_metrics must be NOLOGIN — it exists only to own the '
            'session-count function, and a role that can CONNECT can read every '
            'tenant''s session rows directly.';
    END IF;

    IF NOT role_bypasses_rls THEN
        RAISE EXCEPTION
            'ekyc_session_metrics must have BYPASSRLS — the table carries FORCE ROW '
            'LEVEL SECURITY, so a role without it matches zero rows and the count '
            'would silently report zero.';
    END IF;

    SELECT rolcanlogin, rolbypassrls
      INTO role_can_login, role_bypasses_rls
      FROM pg_roles WHERE rolname = 'ekyc_session_sweeper';

    IF role_can_login THEN
        RAISE EXCEPTION
            'ekyc_session_sweeper must be NOLOGIN — it exists only to own the '
            'abandonment-sweep function, and a role that can CONNECT can update '
            'every tenant''s sessions directly.';
    END IF;

    IF NOT role_bypasses_rls THEN
        RAISE EXCEPTION
            'ekyc_session_sweeper must have BYPASSRLS — the table carries FORCE ROW '
            'LEVEL SECURITY, so a role without it matches zero rows and the sweep '
            'would silently sweep nothing.';
    END IF;
END $$;
