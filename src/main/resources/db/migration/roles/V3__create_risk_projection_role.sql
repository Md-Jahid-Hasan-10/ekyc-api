-- ---------------------------------------------------------------------
--  `ekyc_risk_projection` — THE WORKER'S RISK-GRADE WRITER.
--
--  WHY THIS IS A NEW MIGRATION AND NOT PART OF V1.
--
--  V1 created `ekyc_session_metrics` and `ekyc_session_sweeper`. This
--  role was added to V1 by the risk-grade write-back (commit `758389b`) —
--  and THAT WAS A D88 VIOLATION, for the same reason as V2: V1 had
--  already been applied, and editing an applied migration changes the
--  checksum it resolves to, and Flyway validates that checksum on every
--  start. This file is the FORWARD-ONLY correction.
--
--  **THE ROLE'S ONE JOB.** The risk module computes a score and a grade
--  and writes them to `risk.risk_results`. The CASE the reviewer sees
--  lives in `workflow.kyc_applications`, in ANOTHER schema, owned by
--  ANOTHER module. So the grade has to cross a boundary, and the door
--  across it is this role.
--
--  Created by `ekyc-platform-infra/init/02-worker-roles.sql` — the
--  WORKER's roles script — and this migration creates it too, for the
--  same reason it creates the two roles in V1: **the init script runs
--  ONCE**, on the first boot of an EMPTY data directory, so a deployment
--  whose database predates the role never runs that part of it again.
--
--  **THE GRANT IS NOT MADE HERE.** The column-scoped UPDATE on
--  `workflow.kyc_applications(risk_grade, risk_score)` is made by
--  `workflow/V12__grant_risk_projection.sql`, which owns that table and
--  runs AFTER this location. A grant on a table belongs to the migration
--  that owns the table (D43), and this location owns no table at all.
--
--  The creation is idempotent, so this is a no-op where the role already
--  exists and a fix where it does not.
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
--  exists with the WRONG properties, so the load-bearing properties are
--  checked explicitly and the migration REFUSES if they are wrong.
--
--  **THE SAME SHAPE AS `ekyc_webhook_service`, AND THE SAME TWO
--  ASSERTIONS APPLY.**
--
--  It is an ordinary application role the worker connects as, so it must
--  be able to LOG IN — a NOLOGIN version of it would be a role nobody
--  could use, and the risk grade would never reach the case.
--
--  And it must NOT bypass RLS. The `workflow.kyc_applications` table
--  carries FORCE ROW LEVEL SECURITY, and the grade this role writes is a
--  TENANT's grade. A BYPASSRLS version of this role could write any
--  tenant's risk grade with no tenant context at all — and because it is
--  LOGIN-capable, that privilege would be reachable by anyone holding the
--  credential.
--
--  **THE GRANT SET IS NOT ASSERTED HERE.** `workflow/V12` asserts the
--  grant set itself — the two columns it has, `status` it does not, and
--  no table-level UPDATE. This location asserts only what it is
--  responsible for: that the role EXISTS and that the two properties
--  that make it safe are the ones it must have.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    role_can_login boolean;
    role_bypasses_rls boolean;
BEGIN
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
