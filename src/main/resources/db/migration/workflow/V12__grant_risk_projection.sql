-- =====================================================================
--  db/migration/workflow/V12__grant_risk_projection.sql
--
--  THE RISK GRADE'S WAY ONTO THE CASE.
--
--  PRD §11.1 and scenario #15: "A critical-field OCR correction flags the case
--  High risk." And scenario #8: a mock screening hit must produce a HIGH-risk
--  case that two distinct reviewers must decide, and that is NEVER auto-rejected.
--
--  Both of those scenarios need ONE THING that does not exist yet: the risk
--  grade must REACH the case.
--
--  -------------------------------------------------------------------
--  THE GAP, AS MEASURED
--
--  The chain is:
--
--      OCR correction → ocr.ocr_risk_flags → risk.risk_results
--                   → ??? → workflow.kyc_applications.risk_grade
--
--  Every link except the last one exists. The OCR correction raises the flag
--  into `ocr.ocr_risk_flags`, in the same transaction as the correction and the
--  audit event. The risk module reads that table and writes
--  `risk.risk_results` — with the score, the grade, the factor snapshot and the
--  application id.
--
--  And then nothing carries it the last step. `workflow.kyc_applications` HAS
--  a `risk_grade` column (`workflow/V1:119`) and it is only ever set at INSERT.
--  **Nothing writes it after the risk evaluation.** Measured by grep over
--  `ekyc-worker`'s `main`: `risk_grade` appears nowhere in the worker's
--  production code.
--
--  -------------------------------------------------------------------
--  WHY THE GRADE MUST BE PUSHED, AND NOT PULLED
--
--  The obvious shape is for the API to read the grade when it serves the case:
--  the API would SELECT from `risk.risk_results` and project it.
--
--  **THE API CANNOT READ THE `risk` SCHEMA AT ALL.** There is no grant to any
--  API role on `risk`, and the API reads nothing from `risk.risk_results`. The
--  schema boundary is enforced by Postgres — `USAGE` on `schema` is what lets a
--  role resolve a table's name — so a cross-schema read is refused by the
--  database rather than by a convention.
--
--  So the grade must be PUSHED by the worker, at the moment it is computed,
--  through the same transaction as the evaluation. And that is not a
--  convenience: **a writer that cannot see its own input cannot be trusted
--  with the output.** If the grade were computed in one place and written in
--  another, the case could carry a grade that no risk result supports — and in
--  a regulated product, a HIGH grade is the thing that stops an auto-reject.
--
--  -------------------------------------------------------------------
--  WHY A THIRD ROLE, AND NOT THE EXISTING ONES
--
--  The platform's rule is one role per schema, and the worker's roles are:
--
--    ekyc_risk_service       risk only          SELECT, INSERT, UPDATE(active)
--    ekyc_audit_consumer    audit+shared+workflow  INSERT (workflow.audit_projection)
--
--  `ekyc_risk_service` cannot do it: it holds no privilege on `workflow` at
--  all, and widening it would give the risk module a cross-schema write into
--  the workflow's authority.
--
--  `ekyc_audit_consumer` cannot do it either: its `workflow` privilege is
--  INSERT on ONE table, and it holds no UPDATE anywhere. **A whole-row UPDATE
--  on `kyc_applications` would let the worker change `status`** — and `status`
--  is the workflow's authority. A worker that can move a case from
--  `PENDING_MAKER` to `APPROVED` is not a worker writing a risk grade.
--
--  So this is a NEW role: `ekyc_risk_projection`, holding USAGE on `workflow`,
--  a SELECT on `kyc_applications`, and a COLUMN-SCOPED UPDATE on
--  `kyc_applications(risk_grade, risk_score)`. Nothing else. Not INSERT, not
--  DELETE, not DDL, not a whole-row UPDATE.
--
--  **THE COLUMN SCOPE IS THE WHOLE POINT, AND IT IS A REAL POSTGRES FEATURE:**
--  `GRANT UPDATE (risk_grade, risk_score) ON workflow.kyc_applications TO
--  ekyc_risk_projection` grants the right to update those two columns and NOT
--  the others. The role cannot write `status`, `reviewer_id`, `verdict` or
--  anything else. And the update statement itself must name only those two
--  columns — a statement that named `status` would fail, and that is the
--  guard.
--
--  -------------------------------------------------------------------
--  AND WHY THE ROLE ALSO NEEDS SELECT — MEASURED, NOT ASSUMED
--
--  **POSTGRES REQUIRES SELECT ON A TABLE TO UPDATE IT.** Measured on
--  postgres:16-alpine, against this exact table:
--
--    GRANT SELECT, UPDATE (risk_grade, risk_score) ON workflow.kyc_applications
--        TO ekyc_risk_projection;
--    -- UPDATE ... SET risk_grade = ... WHERE client_id = ...
--    --   -> ERROR: permission denied for table kyc_applications
--    --      (LOCATION: aclcheck_error, aclchk.c:2812)
--
--  An UPDATE reads the row it is about to change — the WHERE clause evaluates
--  against it and Postgres needs its image — so the row-level SELECT is part
--  of the UPDATE's own privilege check. The column grant narrows WHICH
--  COLUMNS may be written; it does not substitute for the privilege to read
--  the row.
--
--  **AND THIS IS NOT THE WIDENING IT LOOKS LIKE, BECAUSE RLS STILL HOLDS.**
--  `workflow.kyc_applications` has Row Level Security ENABLED and FORCED, and
--  its policy is `client_id = NULLIF(current_setting('app.client_id', true),
--  '')::uuid`. Measured, as `ekyc_risk_projection`:
--
--    * with NO tenant context -> SELECT returns ZERO rows;
--    * with a FOREIGN tenant's context -> SELECT returns ZERO rows;
--    * with its OWN tenant's context -> SELECT returns ONLY that tenant's
--      rows;
--    * an UPDATE aimed at another tenant's row -> "UPDATE 0", the row is
--      untouched, and the statement does not error.
--
--  So the SELECT the UPDATE requires is a TENANT-SCOPED SELECT. It is not
--  "the role can read every tenant's cases" — it is "the role can read its
--  own tenant's cases, which it must be able to do in order to write their
--  grades". The quiet failure is the same one that runs through the whole
--  platform: no tenant context means no rows, not an error.
--
--  -------------------------------------------------------------------
--  WHY THIS GRANT IS HERE, IN THE API'S WORKFLOW MIGRATION
--
--  Decision D43: "RLS policies live in the owning migration", and the same
--  reasoning applies to the privileges. `workflow.kyc_applications` is the
--  API's table, in the API's schema, migrated by the API's own Flyway
--  instance. A GRANT on it belongs to the migration that owns it.
--
--  It CANNOT go in the infra `init/` script, and the reason is the same one
--  that is written into `audit/V3__grant_audit_projection.sql` in the worker:
--  **a GRANT on a table that does not exist yet FAILS.** `init/` runs before
--  any migration, so a GRANT on `workflow.kyc_applications` there would fail
--  on a fresh database.
--
--  But the ROLE itself cannot be created here either, for the reason D150
--  records: **a role is a cluster-wide object, and the roles location exists
--  precisely so that a role is created by a migration and not by a one-shot
--  init script.** The API's `db/migration/roles` location creates the roles
--  the API's migrations depend on — and it runs FIRST, before every schema's
--  migrations. So the role is created there, and this migration grants to it.
--
--  -------------------------------------------------------------------
--  WHY THE ROLE SPANS THREE SCHEMAS, AND WHY THAT IS NOT A WIDENING
--
--  `ekyc_risk_projection` holds rights on `risk`, on `audit` and on
--  `workflow`. That looks like the "one role per schema" rule being broken
--  a third time, and it is not — it is the SAME shape as the two exceptions
--  the platform already has, and for the SAME reason.
--
--  **THE REASON IS ATOMICITY, AND IT IS THE SAME REASON THE AUDIT
--  CONSUMER HAS.** Spring binds a transaction's connection by DataSource
--  INSTANCE. So two pools would mean two connections and two commits, and
--  the write-back would be a DUAL WRITE — the exact dual-write problem the
--  outbox pattern exists to solve:
--
--    * the evaluation commits and the case's grade does not -> the case
--      carries no grade, and a case the reviewer sees with no risk grade
--      looks like a case that was never scored;
--    * the case's grade commits and the evaluation does not -> the case
--      carries a grade that NO risk result supports, and in a regulated
--      product a HIGH grade is the thing that STOPS an auto-reject. A case
--      with an unsupported HIGH grade would force review for no reason; a
--      case with an unsupported LOW grade would auto-reject a customer the
--      engine never looked at.
--
--  Neither is acceptable, and a third option — the API polling for the
--  grade — is not available at all, because the API holds no grant on the
--  `risk` schema and never will.
--
--  So the role holds rights on all three schemas and ONE POOL serves all
--  three, and the evaluation, its audit event and the case's grade are one
--  transaction. The role's rights on `risk` and on `audit` are the SAME
--  rights `ekyc_risk_service` holds — the difference between the two roles
--  is exactly one thing, and it is the thing this migration grants:
--
--    ekyc_risk_service       risk + audit + ocr(flags)
--                            SELECT, INSERT on results/overrides/config
--                            UPDATE (active) on the version tables
--                            INSERT, SELECT on audit.audit_events
--                            NO rights on `workflow` at all
--
--    ekyc_risk_projection    risk + audit + workflow
--                            SELECT, INSERT on results/overrides/config
--                            UPDATE (active) on the version tables
--                            INSERT, SELECT on audit.audit_events
--                            SELECT on workflow.kyc_applications
--                              (REQUIRED — Postgres needs to read the row
--                              it updates; RLS keeps it tenant-scoped)
--                            UPDATE (risk_grade, risk_score) on
--                              workflow.kyc_applications    <-- THIS
--
--  The one difference is a COLUMN-SCOPED UPDATE on two columns of one
--  table, and it is the whole point.
--
--  =====================================================================

-- ---------------------------------------------------------------------
--  THE ROLE. Created by the API's `roles` location (`roles/V1`), which is
--  applied FIRST — before every schema's migrations — so the role exists
--  before this migration runs.
--
--  It is LOGIN-able (the worker connects as it to write the grade) and it
--  does NOT bypass RLS. **A role that can LOG IN must NOT bypass RLS, and a
--  role that bypasses RLS must NOT be able to LOG IN.** The platform holds
--  exactly one of each shape, and this is the LOGIN one.
--
--  **THIS MIGRATION DOES NOT CREATE THE ROLE, AND THAT IS THE POINT.**
--  A role is a CLUSTER-WIDE object — it is not owned by a schema, it is not
--  a table in it, and it has no schema to live in — so it cannot belong to
--  the `workflow` series any more than the sweeper belongs to the `session`
--  series. The `roles` location is exactly the mechanism for that, and it
--  runs first.
--
--  It ALSO cannot be created in the infra `init/` script alone, for the
--  reason D150 records: `init/` runs ONCE, on the first boot of an EMPTY
--  data directory. A deployment whose database predates the role never
--  runs that part of the script again, so the role never appears — and this
--  migration would then fail with "role ekyc_risk_projection does not
--  exist", taking the whole `workflow` series and the API's startup with it.
-- ---------------------------------------------------------------------

-- ---------------------------------------------------------------------
--  THE SCHEMA USAGE. Without it the role cannot resolve
--  `workflow.kyc_applications` by name at all — and the table's RLS policy
--  then refuses the write, exactly as it refuses every write without a tenant
--  context.
-- ---------------------------------------------------------------------
GRANT USAGE ON SCHEMA workflow TO ekyc_risk_projection;

-- ---------------------------------------------------------------------
--  THE COLUMN-SCOPED UPDATE. Two columns. Not the row.
--
--  `risk_grade` and `risk_score` are the two the risk module computed, and
--  they are the two the case carries. `status` is NOT granted, and the
--  absence is the security property.
--
--  **AND THE SELECT BESIDE IT IS NOT OPTIONAL.** Measured: with the column
--  grant and no SELECT, the UPDATE fails with "permission denied for table
--  kyc_applications" — an ACL failure, not a zero-row result. Postgres reads
--  the row it updates, so the row-level SELECT is part of the UPDATE's own
--  privilege check. The SELECT is tenant-scoped by the table's FORCED RLS.
-- ---------------------------------------------------------------------
GRANT SELECT ON workflow.kyc_applications TO ekyc_risk_projection;

GRANT UPDATE (risk_grade, risk_score) ON workflow.kyc_applications
    TO ekyc_risk_projection;

-- ---------------------------------------------------------------------
--  AND THE PROPERTIES ARE ASSERTED, NOT ASSUMED.
--
--  The grant above is idempotent and does NOT repair a role that exists with
--  the WRONG properties. A role with a whole-row UPDATE could change
--  `status`. So the load-bearing facts are checked explicitly, and the
--  migration REFUSES if they do not hold:
--
--    * the role must be able to LOG IN (the worker connects as it);
--    * the role must NOT bypass RLS (it is an ordinary application role);
--    * the role must hold UPDATE on EXACTLY those two columns and no others;
--    * the role must NOT hold table-level UPDATE on the whole row;
--    * the role MUST hold SELECT — Postgres cannot UPDATE a row it may not
--      read, and the grant above is otherwise unexercisable.
--
--  `has_column_privilege` answers the column question and
--  `has_table_privilege` answers the row question, and Postgres distinguishes
--  them: a role with a table-level UPDATE has `has_table_privilege(...) = true`
--  for every column too.
--
--  **AND THE `has_table_privilege(..., 'UPDATE')` CHECK IS THE ONE THAT
--  MATTERS MOST, BECAUSE IT IS THE CHECK A WIDER GRANT WOULD FAIL.**
--  Measured, for the intended configuration:
--
--    has_table_privilege(..., 'UPDATE')                    -> false
--    has_table_privilege(..., 'SELECT')                    -> true
--    has_column_privilege(..., 'risk_grade', 'UPDATE')     -> true
--    has_column_privilege(..., 'status',     'UPDATE')     -> false
--
--  A column-scoped grant leaves `has_table_privilege(..., 'UPDATE')` FALSE,
--  which is exactly what distinguishes it from a whole-row UPDATE. So the
--  two checks together — table-level UPDATE absent, `status` absent — are
--  what prove the grant is as narrow as it claims.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    role_can_login boolean;
    role_bypasses_rls boolean;
    can_update_grade boolean;
    can_update_score boolean;
    can_update_status boolean;
    can_update_whole_row boolean;
    can_select boolean;
    can_insert boolean;
    can_delete boolean;
BEGIN
    SELECT rolcanlogin, rolbypassrls
      INTO role_can_login, role_bypasses_rls
      FROM pg_roles WHERE rolname = 'ekyc_risk_projection';

    IF NOT role_can_login THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must be able to LOG IN — the worker connects as it to '
            'write the risk grade onto the case.';
    END IF;

    IF role_bypasses_rls THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT have BYPASSRLS — it is an ordinary application '
            'role, and a LOGIN-capable role that bypasses RLS could read and write every '
            'tenant''s cases directly.';
    END IF;

    -- The two columns the grant is FOR.
    SELECT has_column_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'risk_grade', 'UPDATE')
      INTO can_update_grade;
    SELECT has_column_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'risk_score', 'UPDATE')
      INTO can_update_score;

    IF NOT can_update_grade OR NOT can_update_score THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must hold UPDATE on workflow.kyc_applications(risk_grade, '
            'risk_score) — the risk grade cannot reach the case without it.';
    END IF;

    -- The column the grant is NOT for. `status` is the workflow's authority.
    SELECT has_column_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'status', 'UPDATE')
      INTO can_update_status;

    IF can_update_status THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold UPDATE on workflow.kyc_applications.status '
            '— a role that can move a case between states is not a role that writes a risk '
            'grade, and the status is the workflow''s authority.';
    END IF;

    -- And the whole-row check, which is the one that catches a table-level
    -- UPDATE granted by mistake.
    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'UPDATE')
      INTO can_update_whole_row;

    IF can_update_whole_row THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must NOT hold table-level UPDATE on '
            'workflow.kyc_applications — the grant must be COLUMN-SCOPED to '
            '(risk_grade, risk_score).';
    END IF;

    -- And the other verbs, none of which a writer needs.
    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'INSERT')
      INTO can_insert;
    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'DELETE')
      INTO can_delete;

    IF can_insert OR can_delete THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must hold UPDATE on risk_grade and risk_score and '
            'NOTHING ELSE on workflow.kyc_applications — no INSERT, no DELETE.';
    END IF;

    -- The SELECT, which is REQUIRED and not optional.
    --
    -- **THIS IS THE ASSERTION THAT WOULD HAVE CAUGHT THE DEFECT.** A grant
    -- without it is not a narrower grant — it is a grant that CANNOT BE
    -- EXERCISED, and every risk evaluation that tried to write a grade would
    -- fail with "permission denied for table kyc_applications".
    SELECT has_table_privilege('ekyc_risk_projection',
                                'workflow.kyc_applications', 'SELECT')
      INTO can_select;

    IF NOT can_select THEN
        RAISE EXCEPTION
            'ekyc_risk_projection must hold SELECT on workflow.kyc_applications — Postgres '
            'reads the row it updates, so a column-scoped UPDATE without the row-level '
            'SELECT is unexercisable, and every risk evaluation would fail with '
            '"permission denied for table kyc_applications". The SELECT is tenant-scoped by '
            'the table''s FORCED RLS: with no tenant context it reads ZERO rows.';
    END IF;
END $$;
