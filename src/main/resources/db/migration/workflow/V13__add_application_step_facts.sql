-- =====================================================================
--  db/migration/workflow/V13__add_application_step_facts.sql
--
--  THE CUSTOMER'S ANSWERS ONTO THE CASE.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  A maker and a checker are asked to decide an application. Today the
--  case carries:
--
--      completed_steps   the NAMES of the steps that completed
--      branch_code       the branch
--      risk_score/grade  the risk result
--
--  and NOT:
--
--      what the customer ANSWERED the bank
--      what the NID check found
--
--  So a reviewer is asked to approve a customer on the strength of a list
--  of step names — "QUESTIONNAIRE completed" — which says the customer
--  reached a question and says nothing about the answer. The whole point
--  of the questionnaire is the answer, and the answer never reaches the
--  person who has to act on it.
--
--  And `branch_code` is NULL on every case: `SubmissionService` passes
--  `null` for it, because nothing read the BRANCH_DETAILS step's result.
--  So the dashboard's "Branch" row reads "—" for every application, and a
--  reviewer cannot tell which of the bank's branches asked for the money.
--
--  -------------------------------------------------------------------
--  WHY THE FACTS ARE COPIED AND NOT READ LIVE
--
--  The answers live in `session.step_results.result` — a jsonb column in
--  the SESSION schema. Two things make reading them from the record side
--  impossible:
--
--    * `ekyc_record_view` holds NO privilege on `session.step_results`
--      (see `record/V2__add_session_failed_at_step.sql`), and a view that
--      cannot see the table cannot project it;
--    * a VIEW cannot see another schema's tables under `security_invoker`
--      unless the view's role is granted on them, and granting the bank
--      read access to every customer's raw step results is a widening the
--      platform's role-per-schema rule forbids.
--
--  So the facts are COPIED onto the application at submission, exactly as
--  `branch_code` was always meant to be. The application is the BANK's
--  record and it is self-contained: the case a reviewer reads three days
--  later carries the answers the customer gave on day one, under the
--  configuration they were pinned to.
--
--  The same argument the workflow module already makes for the review
--  model applies here: the rules must not move under the case.
--
--  -------------------------------------------------------------------
--  WHY TWO COLUMNS AND NOT ONE BLOB
--
--  `questionnaire_answers` holds the QUESTIONNAIRE step's answers, and
--  `nid_result` holds the NID_VERIFICATION step's result. They are
--  separate facts, they are read separately, and a bank that does not ask
--  a questionnaire gets a NULL in one column and does not get the
--  other's contents in it.
--
--  Both are jsonb because both are the customer's own words and the
--  bank's own question set — free-form by nature, and shaped by the
--  tenant's configuration rather than by the platform. A fixed column set
--  would have to change every time a bank asked a new question.
--
--  -------------------------------------------------------------------
--  WHY EXISTING APPLICATIONS ARE NOT TOUCHED
--
--  Both columns are NULLABLE and have NO DEFAULT, so every application
--  that already exists keeps NULL in both — which reads on the dashboard
--  as "this application was submitted before the facts were captured",
--  which is TRUE. The migration does not backfill, because backfilling
--  would have to guess what a customer's answers were, and a guessed
--  answer shown to a reviewer is worse than no answer at all.
--
--  An application submitted BEFORE this migration and one submitted AFTER
--  it are both valid, and neither breaks: the columns are additive and
--  every reader tolerates their absence.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE TWO COLUMNS.
--
--  `questionnaire_answers` is the QUESTIONNAIRE step's result payload,
--  verbatim — the same shape the customer submitted and the same shape
--  `session.step_results.result` holds.
--
--  `nid_result` is the NID_VERIFICATION step's result payload, verbatim.
-- ---------------------------------------------------------------------
ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS questionnaire_answers jsonb;

ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS nid_result jsonb;

-- ---------------------------------------------------------------------
--  AND THE COLUMNS ARE ASSERTED TO EXIST.
--
--  `ADD COLUMN IF NOT EXISTS` is idempotent, so a re-run is a no-op —
--  but it is ALSO silent about a column that was added with the WRONG
--  TYPE, and a silent wrong type is a wrong type the Java code will
--  discover at runtime, in a reviewer's session, as a deserialisation
--  error.
--
--  So the shape is checked here, where the failure can still be loud.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    answers_type text;
    nid_type text;
BEGIN
    SELECT data_type INTO answers_type
      FROM information_schema.columns
     WHERE table_schema = 'workflow'
       AND table_name = 'kyc_applications'
       AND column_name = 'questionnaire_answers';

    SELECT data_type INTO nid_type
      FROM information_schema.columns
     WHERE table_schema = 'workflow'
       AND table_name = 'kyc_applications'
       AND column_name = 'nid_result';

    IF answers_type IS NULL THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.questionnaire_answers must exist — the reviewer''s '
            'dashboard reads the customer''s answers from it.';
    END IF;

    IF answers_type <> 'jsonb' THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.questionnaire_answers must be jsonb, is %', answers_type;
    END IF;

    IF nid_type IS NULL THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.nid_result must exist — the reviewer''s dashboard '
            'reads the NID result from it.';
    END IF;

    IF nid_type <> 'jsonb' THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.nid_result must be jsonb, is %', nid_type;
    END IF;
END $$;
