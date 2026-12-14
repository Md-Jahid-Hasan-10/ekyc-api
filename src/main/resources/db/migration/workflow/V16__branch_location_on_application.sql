-- =====================================================================
--  db/migration/workflow/V16__branch_location_on_application.sql
--
--  THE CASE CARRIES WHERE THE BRANCH IS, NOT ONLY WHICH BRANCH IT IS.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  A maker and a checker are asked to decide an application. The case
--  carried:
--
--      branch_code   the branch
--
--  and nothing else. So the reviewer's dashboard showed "BRANCH-003",
--  which is a CODE — the bank's own identifier for a place, and
--  meaningful to nobody who has not memorised the bank's branch list.
--
--  And since the customer now chooses their branch by saying where
--  they are — a district, then a thana, then the branch — the case
--  loses the two facts that made the choice legible. The customer
--  said "Dhanmondi, Dhaka" and the case kept only "BRANCH-003".
--
--  -------------------------------------------------------------------
--  WHY THE FACTS ARE COPIED AND NOT READ LIVE
--
--  The same argument the questionnaire's answers make, and the same
--  argument `branch_code` itself was always meant by. See
--  `V13__add_application_step_facts.sql`:
--
--    * `ekyc_record_view` holds NO privilege on `session.step_results`,
--      so the record view cannot project the customer's raw step
--      results;
--    * granting the bank read access to every customer's raw step
--      results is a widening the platform's role-per-schema rule
--      forbids.
--
--  So the facts are COPIED onto the application at submission, exactly
--  as `branch_code` is. The application is the BANK's record and it
--  is self-contained: the case a reviewer reads three days later
--  carries the place the customer asked for on day one.
--
--  The rules must not move under the case — the branch a customer
--  chose is a fact of their application, not a reading of the bank's
--  current branch list.
--
--  -------------------------------------------------------------------
--  WHY TWO COLUMNS AND NOT ONE
--
--  `branch_district` and `branch_thana` are separate facts, read
--  separately, and displayed separately — the dashboard shows a
--  district and a thana on their own lines. They are nullable and
--  have NO DEFAULT, so every application that already exists keeps
--  NULL in both.
--
--  -------------------------------------------------------------------
--  WHY EXISTING APPLICATIONS ARE NOT TOUCHED
--
--  The migration does not backfill, because backfilling would have to
--  guess which district a customer's branch was in, and a guessed
--  place shown to a reviewer is worse than no place at all. An
--  application submitted BEFORE this migration carries NULL in both,
--  which reads as "this application was submitted before the place
--  was captured" — which is TRUE.
--
--  -------------------------------------------------------------------
--  WHY THE OLD CASES STILL SHOW A BRANCH NAME
--
--  The reviewer reads the branch NAME, and the name is not on the
--  case. It is on the BRANCH — in the client schema, which the record
--  view cannot read either. So the name is resolved where the branch
--  list is read, by the code that already resolves a branch code to a
--  name. See `BranchDisplayNames`.
--
--  An old case that names BRANCH-001 therefore still shows its branch's
--  NAME, and shows no district and no thana — because the customer who
--  filed it never named one.
-- =====================================================================

ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS branch_district text;

ALTER TABLE workflow.kyc_applications
    ADD COLUMN IF NOT EXISTS branch_thana text;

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
    district_type text;
    thana_type text;
BEGIN
    SELECT data_type INTO district_type
      FROM information_schema.columns
     WHERE table_schema = 'workflow'
       AND table_name = 'kyc_applications'
       AND column_name = 'branch_district';

    SELECT data_type INTO thana_type
      FROM information_schema.columns
     WHERE table_schema = 'workflow'
       AND table_name = 'kyc_applications'
       AND column_name = 'branch_thana';

    IF district_type IS NULL THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.branch_district must exist — the reviewer''s '
            'dashboard reads the customer''s district from it.';
    END IF;

    IF district_type <> 'text' THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.branch_district must be text, is %', district_type;
    END IF;

    IF thana_type IS NULL THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.branch_thana must exist — the reviewer''s '
            'dashboard reads the customer''s thana from it.';
    END IF;

    IF thana_type <> 'text' THEN
        RAISE EXCEPTION
            'workflow.kyc_applications.branch_thana must be text, is %', thana_type;
    END IF;
END
$$;

-- ---------------------------------------------------------------------
--  THE REVIEWER FILTERS BY BRANCH, AND NOW MAY FILTER BY PLACE.
--
--  The index that carries the branch is already there. The place is
--  carried too, because "every case from Sylhet" is a question a
--  reviewer asks, and asking it should not be a table scan.
--
--  Partial, because the place is NULL on every case that was filed
--  before the customer chose one.
-- ---------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS idx_kyc_applications_client_branch_district
    ON workflow.kyc_applications (client_id, branch_district)
    WHERE branch_district IS NOT NULL;

-- ---------------------------------------------------------------------
--  THE RECORD VIEW PROJECTS THEM.
--
--  The bank reads its cases through `ekyc_record_view`, and a view
--  that did not project the columns would hide them from the bank
--  even though the application carries them. So the view is given the
--  two columns, and the view's own migration records it.
-- ---------------------------------------------------------------------
GRANT SELECT ON workflow.kyc_applications TO ekyc_workflow_app;
