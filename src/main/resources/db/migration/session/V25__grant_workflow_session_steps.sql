-- =====================================================================
--  db/migration/session/V25__grant_workflow_session_steps.sql
--
--  THE WORKFLOW ROLE READS THE SESSION'S PINNED PLAN.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION LIVES IN THE `session` SCHEMA AND NOT IN `shared`
--
--  The grant itself is the same one the shared schema's V13 wanted to
--  make. What differs is WHO MAKES IT.
--
--  A GRANT on a schema can only be made by that schema's OWNER, or
--  by a superuser. The `session` schema is owned by `ekyc_session_app`,
--  and the `shared` schema by `ekyc_shared_owner` — two different
--  roles. So a grant statement sitting in a `shared` migration, run
--  as `ekyc_shared_owner`, cannot grant anything on `session`: the
--  shared owner holds no privilege there at all, and PostgreSQL
--  answers "permission denied for schema session".
--
--  That is not a cosmetic difference. A migration that cannot run is
--  a migration that stops the API from booting, and the failure names
--  a schema rather than the privilege that was missing — so it reads
--  as a permissions bug in the wrong place.
--
--  So the GRANT is made HERE, by the session schema's own owner, in
--  the session schema's own migration — where it is both legal and
--  obviously located next to the tables it grants on.
--
--  -------------------------------------------------------------------
--  WHY THE GRANT IS NEEDED
--
--  The `ekyc.accepted` webhook payload is assembled inside the
--  acceptance's own transaction, and it has to say which steps the
--  customer was asked for, which of them they completed, and what
--  they answered. That is the session's data: `session.session_steps`
--  (the pinned plan) and `session.step_results` (the answers).
--
--  Until now the workflow role held NO privilege on the session
--  schema at all — and that was correct for everything the workflow
--  module did. The workflow module judges cases; it did not need to
--  know how the customer's journey was built.
--
--  The acceptance payload changes that. It has to report the journey
--  AS IT WAS — the session's pinned plan — not the bank's current
--  configuration and not the session module's in-memory state. So
--  the workflow module reads those two tables.
--
--  -------------------------------------------------------------------
--  WHY THE READ IS IN THE WORKFLOW MODULE AND NOT THE SESSION MODULE
--
--  The obvious alternative is to have the session module build the
--  payload and hand it over. But the dependency runs the wrong way:
--  the session module ALREADY depends on the workflow module (the
--  submission path creates the case through `WorkflowService`). A
--  workflow-to-session dependency as well would make the two modules
--  depend on each other, and a cycle in a Spring context is a
--  startup failure.
--
--  So the reading happens where the transaction is: in the workflow
--  module, inside the acceptance's transaction, on the workflow
--  pool. That is also what makes the payload consistent with the
--  verdict — both are read in the same snapshot.
--
--  -------------------------------------------------------------------
--  WHY THE GRANT IS AS NARROW AS IT IS
--
--    ekyc_workflow_app   workflow + shared
--                        SELECT, INSERT, UPDATE (workflow tables)
--                        INSERT (shared.outbox)
--                        SELECT (session.session_steps)   <-- THIS
--                        SELECT (session.step_results)    <-- THIS
--
--  Two tables, SELECT only, and nothing else in the session schema.
--
--    * no INSERT, no UPDATE, no DELETE — the workflow module must
--      not be able to change a customer's journey. A workflow role
--      that could mark a step SUCCESS could manufacture the evidence
--      of a journey the customer never took.
--    * no rights on `session.kyc_sessions` — the session table holds
--      the customer's contact details and the masked identifiers; the
--      payload does not need them, because the case already carries
--      the branch and the customer's reference.
--    * no rights on `session.step_images` — the images are the
--      customer's photographs, and the payload does not carry them.
--
--  -------------------------------------------------------------------
--  WHY THE GRANT IS NOT ON THE `record` ROLE
--
--  `ekyc_record_view` exists to serve the merged record view, and it
--  holds SELECT on `session.kyc_sessions` and
--  `workflow.kyc_applications`. It is not granted the STEP tables,
--  and it is not granted here either: the record role's job is to
--  serve one view, and adding the step tables to it would widen a
--  role that other things connect to.
-- =====================================================================

-- The schema-level privilege. The workflow role needs USAGE on
-- `session` to resolve the two table names at all.
GRANT USAGE ON SCHEMA session TO ekyc_workflow_app;

-- The table-level privileges. SELECT and nothing else.
GRANT SELECT ON session.session_steps TO ekyc_workflow_app;
GRANT SELECT ON session.step_results TO ekyc_workflow_app;

-- ---------------------------------------------------------------------
--  THE ASSERTION.
--
--  A grant that is wider than it was meant to be is invisible from
--  the code: the code cannot tell that a role has UPDATE on a table
--  it only ever reads. So the grant is checked here, in the database,
--  where it is actually held.
--
--  The check is that the workflow role can READ the two tables and
--  can do NOTHING ELSE to them — no INSERT, no UPDATE, no DELETE,
--  and no TRUNCATE.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    privilege text;
BEGIN
    -- The read must be there.
    IF NOT EXISTS (
        SELECT 1 FROM information_schema.role_table_grants
        WHERE grantee = 'ekyc_workflow_app'
          AND table_schema = 'session'
          AND table_name = 'session_steps'
          AND privilege_type = 'SELECT'
    ) THEN
        RAISE EXCEPTION 'The workflow role cannot read session.session_steps';
    END IF;

    IF NOT EXISTS (
        SELECT 1 FROM information_schema.role_table_grants
        WHERE grantee = 'ekyc_workflow_app'
          AND table_schema = 'session'
          AND table_name = 'step_results'
          AND privilege_type = 'SELECT'
    ) THEN
        RAISE EXCEPTION 'The workflow role cannot read session.step_results';
    END IF;

    -- And nothing else must be.
    FOR privilege IN
        SELECT DISTINCT privilege_type
        FROM information_schema.role_table_grants
        WHERE grantee = 'ekyc_workflow_app'
          AND table_schema = 'session'
          AND table_name IN ('session_steps', 'step_results')
          AND privilege_type <> 'SELECT'
    LOOP
        RAISE EXCEPTION
            'The workflow role must hold SELECT and nothing else on the session step '
            'tables, but it holds %', privilege;
    END LOOP;

    -- And it must not be able to truncate them — a truncate is not
    -- tenant-scoped, so a role that could truncate this table could
    -- truncate every tenant's.
    IF EXISTS (
        SELECT 1 FROM information_schema.role_table_grants
        WHERE grantee = 'ekyc_workflow_app'
          AND table_schema = 'session'
          AND table_name IN ('session_steps', 'step_results')
          AND privilege_type = 'TRUNCATE'
    ) THEN
        RAISE EXCEPTION
            'The workflow role must NOT hold TRUNCATE on the session step tables.';
    END IF;
END $$;
