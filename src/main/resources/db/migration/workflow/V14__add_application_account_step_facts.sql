-- =====================================================================
--  db/migration/workflow/V14__add_application_account_step_facts.sql
--
--  THE ACCOUNT-OPENING STEPS' ANSWERS ONTO THE CASE.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  The nine-step journey (11 Dec 2026) added five steps between the
--  identity check and the questionnaire:
--
--      CUSTOMER_INFORMATION     the customer's particulars
--      ACCOUNT_TYPE             which account they are opening
--      ACCOUNT_INFORMATION      the money side of it
--      NOMINEE_INFORMATION      who inherits the balance
--      SERVICE_ENROLLMENT       the services, and the terms
--
--  `workflow/V13__add_application_step_facts.sql` already copied the
--  BRANCH, the QUESTIONNAIRE ANSWERS and the NID RESULT onto the
--  application, because the record role holds no privilege on
--  `session.step_results` and a case that did not carry its own facts
--  would show a reviewer a list of step NAMES and nothing else.
--
--  The same argument applies to these five. A maker asked to approve an
--  account-opening application cannot judge it from "NOMINEE_INFORMATION
--  completed" — the whole question is whether the nomination is legally
--  sound, whether the shares add up, whether the customer is of age.
--  Those are answers, and they have to reach the person deciding.
--
--  -------------------------------------------------------------------
--  WHY FIVE COLUMNS AND NOT ONE BLOB
--
--  The same reasoning as V13's two columns, applied again: these are
--  SEPARATE FACTS, read SEPARATELY, and a bank that does not ask for
--  nominations gets a NULL in the nomination column and does not get
--  the customer's income in it.
--
--  They are also separate because they are separately optional. A tenant
--  that enables four of the five steps and disables the fifth must have
--  a case that carries four facts and a NULL — not a case that carries a
--  blob with a null member in it, because a blob with a null member is
--  indistinguishable from a blob that was never filled in.
--
--  -------------------------------------------------------------------
--  WHY EXISTING APPLICATIONS ARE NOT TOUCHED
--
--  All five columns are NULLABLE with NO DEFAULT, so every application
--  that already exists keeps NULL in all five. That reads on the
--  dashboard as "this application was submitted before these steps
--  existed", which is TRUE. The migration does not backfill, because
--  backfilling would have to guess what a customer's income was.
--
--  NO EXISTING COLUMN IS CHANGED OR DROPPED. `questionnaire_answers`
--  and `nid_result` keep their names, their types and their contents.
--  An application submitted before this migration and one submitted
--  after it are both valid, and neither breaks.
--
--  -------------------------------------------------------------------
--  WHY THE NID STATUS IS NOT A COLUMN HERE
--
--  The dashboard must show whether the identity check was VERIFIED or
--  BYPASSED, and that is a fact about the NID STEP, not a fact about
--  the case. It is read out of `nid_result` — the NID step's own
--  payload carries the flag — so it lives in the same column it
--  always did, and there is no second copy of it to disagree with.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE FIVE COLUMNS.
--
--  Each is the step's result payload, verbatim — the same shape the
--  customer submitted and the same shape `session.step_results.result`
--  holds.
-- ---------------------------------------------------------------------
ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS customer_information jsonb;

ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS account_type jsonb;

ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS account_information jsonb;

ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS nominee_information jsonb;

ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS service_enrollment jsonb;

-- ---------------------------------------------------------------------
--  AND THE COLUMNS ARE ASSERTED TO EXIST AND TO BE jsonb.
--
--  `ADD COLUMN IF NOT EXISTS` is idempotent, so a re-run is a no-op —
--  but it is ALSO silent about a column that was added with the WRONG
--  TYPE, and a silent wrong type is a wrong type the Java code will
--  discover at runtime, in a reviewer's session, as a deserialisation
--  error.
--
--  So the shape is checked here, where the failure can still be loud.
--
--  **AND THE EXISTING COLUMNS ARE ASSERTED TOO.** A migration that
--  accidentally dropped `questionnaire_answers` would leave the
--  dashboard with no questionnaire answers and no error anywhere, and
--  the old applications' data would be GONE. The check below is what
--  makes that loud.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    expected text;
    actual text;
BEGIN
    FOREACH expected IN ARRAY ARRAY[
        'customer_information',
        'account_type',
        'account_information',
        'nominee_information',
        'service_enrollment',
        'questionnaire_answers',
        'nid_result'
    ]
    LOOP
        SELECT data_type INTO actual
          FROM information_schema.columns
         WHERE table_schema = 'workflow'
           AND table_name = 'kyc_applications'
           AND column_name = expected;

        IF actual IS NULL THEN
            RAISE EXCEPTION
                'workflow.kyc_applications.% must exist — the reviewer''s dashboard reads '
                'the customer''s own facts from it.', expected;
        END IF;

        IF actual <> 'jsonb' THEN
            RAISE EXCEPTION
                'workflow.kyc_applications.% must be jsonb, is %', expected, actual;
        END IF;
    END LOOP;
END $$;
