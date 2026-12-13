-- =====================================================================
--  db/migration/workflow/V15__add_application_face_result.sql
--
--  THE SELFIE'S RESULT ONTO THE CASE.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  The nine-step journey (13 Dec 2026) put FACE_VERIFICATION between the
--  identity card and the customer's particulars:
--
--      NID_VERIFICATION      front and back of the identity card
--      FACE_VERIFICATION     the customer's selfie
--
--  `workflow/V13__add_application_step_facts.sql` copied the NID result
--  onto the application, and `workflow/V14__add_application_account_step_facts.sql`
--  copied the five account-opening answers. The same argument applies to
--  the selfie, and it is the SAME argument:
--
--    * the selfie step's result lives in `session.step_results.result`, and
--      the record role holds NO privilege on that table, so the case cannot
--      read it live;
--    * a reviewer deciding the case has to be able to see that a selfie was
--      taken, and whether the face check was VERIFIED or BYPASSED — that is
--      a fact about the case, not a step name.
--
--  -------------------------------------------------------------------
--  WHY THE IMAGES THEMSELVES ARE NOT HERE
--
--  The photographs live in `session.step_images`, which the record role
--  cannot read and which the workflow role has no business copying. What
--  the case carries is the STEP'S RESULT — the same jsonb payload the
--  customer submitted and the same shape `session.step_results.result`
--  holds, including the server's own `status` and `bypassed` flags.
--
--  So the case carries the VERDICT and the image identifiers, and the
--  reviewer fetches the bytes through the staff endpoint that is allowed
--  to serve them. A case that carried the image BYTES would be a second
--  copy of a photograph the platform already holds, in a schema the
--  platform's role-per-schema rule says should not hold it.
--
--  -------------------------------------------------------------------
--  WHY EXISTING APPLICATIONS ARE NOT TOUCHED
--
--  The column is NULLABLE and has NO DEFAULT, so every application that
--  already exists keeps NULL in it — which reads on the dashboard as
--  "this application was submitted before the selfie step existed", and
--  that is TRUE. The migration does not backfill, because backfilling
--  would have to invent a selfie result for a customer who never took one.
--
--  NO EXISTING COLUMN IS CHANGED OR DROPPED. `nid_result` and the five
--  account-opening columns keep their names, their types and their
--  contents.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE COLUMN.
--
--  `face_result` is the FACE_VERIFICATION step's result payload, verbatim
--  — the same shape the customer submitted and the same shape
--  `session.step_results.result` holds.
-- ---------------------------------------------------------------------
ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS face_result jsonb;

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
--  accidentally dropped `nid_result` would leave the dashboard with no
--  identity card result and no error anywhere, and the old applications'
--  data would be GONE. The check below is what makes that loud.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    expected text;
    actual text;
BEGIN
    FOREACH expected IN ARRAY ARRAY[
        'face_result',
        'nid_result',
        'customer_information',
        'account_type',
        'account_information',
        'nominee_information',
        'service_enrollment',
        'questionnaire_answers'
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
