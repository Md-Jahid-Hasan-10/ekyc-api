-- =====================================================================
--  db/migration/roles/V1__create_session_roles.sql
--
--  THE CLUSTER-WIDE ROLES THE API'S MIGRATIONS DEPEND ON.
--
--  FOUR of them, and they are of TWO DIFFERENT SHAPES:
--
--    - `ekyc_session_metrics`   NOLOGIN, BYPASSRLS — owns a function.
--    - `ekyc_session_sweeper`   NOLOGIN, BYPASSRLS — owns a function.
--    - `ekyc_webhook_service`   LOGIN,   NOBYPASSRLS — an ordinary role
--                                    the WORKER connects as.
--    - `ekyc_risk_projection`   LOGIN,   NOBYPASSRLS — an ordinary role
--                                    the WORKER connects as, holding a
--                                    COLUMN-SCOPED UPDATE.
--
--  The first two are the API's own. The third and the fourth are the
--  WORKER's, and they are here because the API's `shared` and `workflow`
--  series grant to them — see the blocks further down.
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
--  `ekyc_webhook_service` — the WORKER's webhook runner, and the THIRD
--  reason this location exists.
--
--  Created by `ekyc-platform-infra/init/02-worker-roles.sql` — the
--  WORKER's roles script — and this migration creates it too, for the
--  same reason it creates the two above: **the init script runs ONCE**,
--  on the first boot of an EMPTY data directory, so a deployment whose
--  database predates the role never runs that part of it again.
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
--  — `ekyc_webhook_service` is NOT there, because that container's data
--  directory predates the role. And the grant fails with:
--
--    ERROR:  role "ekyc_webhook_service" does not exist
--
--  which fails the whole `shared` schema, and the API's startup with
--  it. The same trap, one link further along the chain than the sweeper's.
--
--  **AND THE TEST FIXTURE HAD THE SAME GAP**, which is how it was
--  found: the API's `db/test-schema-init.sql` mirrors the infra `init/`
--  script, and it did not create this role either — so 75 integration
--  tests failed with the same error. **A fixture that disagrees with
--  the deployment is a test that passes for the wrong reason, or fails
--  for the wrong one.**
--
--  **THE ATTRIBUTES MUST MATCH `init/02-worker-roles.sql` EXACTLY.**
--  The role is LOGIN (the worker connects as it), NOT superuser, NOT
--  a role-creator, and — importantly — **NOT BYPASSRLS**. It is an
--  ordinary application role with ordinary application rights, and it
--  reads its tables through the same default-deny RLS policies as every
--  other worker role.
--
--  **AND THE `shared` SCHEMA USAGE IS GRANTED HERE, NOT BY THE
--  WORKER'S SCRIPT.** The worker owns the `webhook` schema; the API owns
--  `shared`. The `shared` grant the API's own V6 makes is
--  `GRANT INSERT, SELECT ON shared.outbox` — the TABLE grant. The
--  SCHEMA grant is what lets the role resolve `shared.outbox` at all,
--  so the API grants it here, in the location that runs FIRST.
--
--  **AND V6 CREATES THE ROLE TOO.** It is a second line of defence for a
--  database where the `shared` series runs on its own — the shared
--  series is migrated by its own instance, and the role must not depend
--  on another location having run first. Both are idempotent, and both
--  create the role with the SAME attributes, so whichever runs first
--  wins and the other is a no-op.
-- ---------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_webhook_service') THEN
        CREATE ROLE ekyc_webhook_service LOGIN PASSWORD 'ekyc_local_dev'
          NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

-- The SCHEMA usage, for the reason stated above: the API's own
-- `shared/V1__create_outbox.sql` grants this role rights ON
-- `shared.outbox`, and a table grant cannot be resolved without USAGE
-- on the schema that holds it.
GRANT USAGE ON SCHEMA shared TO ekyc_webhook_service;

-- ---------------------------------------------------------------------
--  `ekyc_risk_projection` — the WORKER's risk-grade writer, and the
--  FOURTH reason this location exists.
--
--  THE ROLE'S ONE JOB. The risk module computes a score and a grade and
--  writes them to `risk.risk_results`. The CASE the reviewer sees lives
--  in `workflow.kyc_applications`, which carries `risk_grade` and
--  `risk_score` columns — and those columns were only ever set at
--  INSERT, by the API, so the grade the risk engine computed never
--  reached the case.
--
--  **THE GRADE MUST BE PUSHED, NOT PULLED.** The obvious shape is for
--  the API to read the grade when it serves the case. It cannot: the
--  API holds no grant on the `risk` schema at all, and the schema
--  boundary is enforced by Postgres — `USAGE` on `schema` is what lets
--  a role resolve a table's name — so a cross-schema read is refused
--  by the database, not by a convention.
--
--  So the worker writes it, at the moment it is computed, through the
--  same transaction as the evaluation. **A writer that cannot see its
--  own input cannot be trusted with the output** — if the grade were
--  computed in one place and written in another, the case could carry
--  a grade no risk result supports, and in a regulated product a HIGH
--  grade is the thing that STOPS an auto-reject.
--
--  WHY A THIRD ROLE AND NOT THE EXISTING ONES. The platform's rule is
--  one role per schema, and the worker's roles are:
--
--    ekyc_risk_service       risk only          SELECT, INSERT, UPDATE(active)
--    ekyc_audit_consumer    audit+shared+workflow  INSERT (workflow.audit_projection)
--
--  `ekyc_risk_service` holds no privilege on `workflow` at all, and
--  widening it would give the risk module a cross-schema write into
--  the workflow's authority. `ekyc_audit_consumer` holds INSERT on ONE
--  workflow table and no UPDATE anywhere — and **a whole-row UPDATE on
--  `kyc_applications` would let the worker change `status`**, which is
--  the workflow's authority. A worker that can move a case from
--  `PENDING_MAKER` to `APPROVED` is not a worker writing a risk grade.
--
--  So this is a NEW role with a COLUMN-SCOPED UPDATE. The grant itself
--  lives in `workflow/V12__grant_risk_projection.sql`, because
--  `workflow.kyc_applications` is the API's table, in the API's schema,
--  migrated by the API's own Flyway instance — and a GRANT belongs to
--  the migration that OWNS the table (decision D43).
--
--  **THE ATTRIBUTES MUST MATCH `init/02-worker-roles.sql` EXACTLY.**
--  LOGIN (the worker connects as it), NOT superuser, NOT a
--  role-creator, and — importantly — **NOT BYPASSRLS**. It is an
--  ordinary application role with ordinary application rights: it
--  writes through the same default-deny RLS policies as every other
--  worker role, with a tenant context set for the transaction.
-- ---------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_risk_projection') THEN
        CREATE ROLE ekyc_risk_projection LOGIN PASSWORD 'ekyc_local_dev'
          NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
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

    -- -------------------------------------------------------------------
    --  `ekyc_webhook_service` — THE OPPOSITE SHAPE, AND THAT IS THE POINT.
    --
    --  The two roles above are NOLOGIN and BYPASSRLS: they exist only to
    --  OWN a function, and the function is the only door to their
    --  privilege. This one is the opposite of both — it LOGs IN, and it
    --  does NOT bypass RLS.
    --
    --  IT MUST LOG IN, because it is an ordinary application role: the
    --  worker connects as it to write a delivery and to park a dead
    --  letter. A NOLOGIN version of it would be a role nobody could use.
    --
    --  IT MUST NOT BYPASS RLS, and this is the property worth asserting
    --  rather than assuming. Every webhook table carries default-deny
    --  RLS with FORCE, and the worker's delivery tables are among them.
    --  A BYPASSRLS version of this role could read and write EVERY
    --  tenant's deliveries directly, with no tenant context at all — and
    --  because it is a LOGIN-capable role, that privilege would be
    --  reachable by anyone holding the credential.
    --
    --  So: a role that can LOG IN must NOT bypass RLS, and a role that
    --  bypasses RLS must NOT be able to LOG IN. The platform holds
    --  exactly one of each shape, and this guard keeps it that way.
    -- -------------------------------------------------------------------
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

    -- -------------------------------------------------------------------
    --  `ekyc_risk_projection` — THE SAME SHAPE AS `ekyc_webhook_service`,
    --  AND THE SAME TWO ASSERTIONS APPLY.
    --
    --  It is an ordinary application role the worker connects as, so it
    --  must be able to LOG IN — a NOLOGIN version of it would be a role
    --  nobody could use, and the risk grade would never reach the case.
    --
    --  And it must NOT bypass RLS. The `workflow.kyc_applications` table
    --  carries FORCE ROW LEVEL SECURITY, and the grade this role writes
    --  is a TENANT's grade. A BYPASSRLS version of this role could write
    --  any tenant's risk grade with no tenant context at all — and
    --  because it is LOGIN-capable, that privilege would be reachable
    --  by anyone holding the credential.
    --
    --  THE GRANT SET IS NOT ASSERTED HERE. The column-scoped UPDATE on
    --  `workflow.kyc_applications(risk_grade, risk_score)` is made by
    --  `workflow/V12__grant_risk_projection.sql`, which runs AFTER this
    --  location, and that migration asserts the grant set itself — the
    --  two columns it has, `status` it does not, and no table-level
    --  UPDATE. This location asserts only what it is responsible for:
    --  that the role EXISTS and that the two properties that make it
    --  safe are the ones it must have.
    -- -------------------------------------------------------------------
    SELECT rolcanlogin, rolbypassrls
      INTO role_can_login, role_bypasses_rls
      FROM pg_roles WHERE rolname = 'ekyc_risk_projection';

    IF NOT role_can_login THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must be able to LOG IN — it is an ordinary application '
            'role that the worker connects as to write the risk grade onto the case.';
    END IF;

    IF role_bypasses_rls THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT have BYPASSRLS — the risk grade is a tenant''s '
            'grade, and a LOGIN-capable role that bypasses RLS could write any tenant''s '
            'grade directly.';
    END IF;
END $$;
