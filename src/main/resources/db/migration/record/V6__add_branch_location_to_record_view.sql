-- =====================================================================
--  db/migration/record/V6__add_branch_location_to_record_view.sql
--
--  WHERE THE BRANCH IS, ON THE BANK'S RECORD.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  `workflow/V16__branch_location_on_application.sql` put the district
--  and the thana on the APPLICATION.
--
--  This migration makes the BANK'S RECORD — the view the dashboard and
--  the bank's API both read — carry them. Without this, the fact is on
--  the case and invisible to the person deciding the case, which is the
--  same defect in a different place: the reviewer still sees
--  "BRANCH-003" and not the district and thana the customer said.
--
--  -------------------------------------------------------------------
--  WHY A DROP AND A CREATE, AND NOT `CREATE OR REPLACE`
--
--  `CREATE OR REPLACE VIEW` cannot ADD a column. Postgres rejects it
--  with:
--
--      ERROR: cannot add column to view
--
--  and it cannot add columns at the END either — the column list is
--  positional and immutable for the lifetime of the view.
--
--  So the view is DROPPED and CREATED. And that has a consequence which
--  is the reason this migration is written the way it is:
--
--  **DROPPING THE VIEW DROPS ITS GRANTS.** The ACL on a view is not
--  inherited from anything; `DROP VIEW` removes the relation and every
--  privilege that named it. A view recreated without re-issuing the
--  grants is a view that `ekyc_record_view` — the role that IS allowed
--  to read it — can no longer read.
--
--  The failure is SILENT in the worst way. The API's own pool connects
--  as a role that still holds its own grants (they are on the TABLES,
--  and the tables are untouched), so the API keeps working against the
--  tables directly. Only the role that reads THROUGH the view is locked
--  out — and if nothing in the test suite reads the view as
--  `ekyc_record_view`, the lockout is not noticed until the bank's
--  integration reads it.
--
--  So the grants are re-issued at the end, and the whole thing runs in
--  ONE transaction, so a failure at any point leaves the original view
--  in place rather than no view at all.
--
--  -------------------------------------------------------------------
--  WHY `security_invoker = true` IS RESTATED, LOUDLY
--
--  `CREATE OR REPLACE VIEW` does not preserve the view's options — it
--  resets them to the ones given in the new command. A replacement that
--  omits `WITH (security_invoker = true)` restores the "runs as its
--  owner" behaviour, and a view that runs as its owner BYPASSES the
--  base tables' row-level security, because the owner owns the tables.
--
--  The failure is CATASTROPHIC AND SILENT: `pg_policies` would still
--  show an ordinary policy on each table, the view would return EVERY
--  TENANT'S ROWS to every caller, and only a reader with no tenant
--  context would notice.
--
--  This is the same hazard `record/V2` documents, and the same rule
--  applies here: the option is restated, and the scenario suite proves
--  it by BEHAVIOUR.
--
--  -------------------------------------------------------------------
--  THE COLUMN LIST IS V5's, PLUS TWO, AT THE END
--
--  The first twenty-three columns are byte-identical to V5's: same
--  names, same order, same expressions. The new two are appended, so a
--  consumer that selects by NAME is unaffected and a consumer that
--  selects by POSITION keeps reading the same values in the same
--  places.
--
--  `a.branch_district` and `a.branch_thana` are read from the
--  APPLICATION, not from the session, because the session's step
--  results live in `session.step_results` — and `ekyc_record_view`
--  holds NO privilege on that table, deliberately (see `record/V2`).
--
--  A session with no application (a journey still running, or a
--  customer who abandoned it) projects NULL — which is correct: there
--  is no case, so there are no case facts.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE DROP. `IF EXISTS` so this migration is re-runnable, and `CASCADE`
--  is deliberately NOT used: if something depends on this view, the
--  migration must FAIL and say so, rather than silently dropping the
--  dependant too.
-- ---------------------------------------------------------------------
DROP VIEW IF EXISTS workflow.kyc_record_view;

-- ---------------------------------------------------------------------
--  THE CREATE. The column list is V5's, plus the two new columns.
-- ---------------------------------------------------------------------
CREATE VIEW workflow.kyc_record_view WITH (security_invoker = true) AS
    SELECT
        s.id                    AS session_id,
        a.id                    AS application_id,
        s.client_id             AS client_id,
        s.customer_reference    AS customer_reference,
        COALESCE(a.status, s.status) AS status,
        COALESCE(a.failed_at_step, s.failed_at_step) AS failed_at_step,
        a.risk_score           AS risk_score,
        a.risk_grade           AS risk_grade,
        a.branch_code          AS branch_code,
        a.review_model         AS review_model,
        a.completed_steps      AS completed_steps,
        s.phone_masked         AS phone_masked,
        s.customer_email_masked AS customer_email_masked,
        s.created_at           AS created_at,
        s.updated_at           AS updated_at,
        COALESCE(a.submitted_at, s.created_at) AS submitted_at,
        a.questionnaire_answers AS questionnaire_answers,
        a.nid_result            AS nid_result,
        a.customer_information  AS customer_information,
        a.account_type          AS account_type,
        a.account_information   AS account_information,
        a.nominee_information   AS nominee_information,
        a.service_enrollment    AS service_enrollment,
        a.face_result           AS face_result,
        a.branch_district       AS branch_district,
        a.branch_thana          AS branch_thana
    FROM session.kyc_sessions s
    LEFT JOIN workflow.kyc_applications a
        ON a.session_id = s.id;

-- ---------------------------------------------------------------------
--  THE GRANTS, RE-ISSUED.
--
--  `ekyc_record_view` is granted SELECT on NOTHING but these two tables
--  and the view itself. It holds no write privilege on either schema,
--  and no privilege on `session.step_results` — which is exactly why
--  the facts had to be STORED on the application rather than derived.
--
--  The `CREATE INDEX idx_kyc_record_view_client` from V1 is NOT
--  re-issued: it already exists, and re-issuing it would fail.
-- ---------------------------------------------------------------------
GRANT USAGE ON SCHEMA workflow TO ekyc_record_view;
GRANT USAGE ON SCHEMA session TO ekyc_record_view;

GRANT SELECT ON session.kyc_sessions TO ekyc_record_view;
GRANT SELECT ON workflow.kyc_applications TO ekyc_record_view;

GRANT SELECT ON workflow.kyc_record_view TO ekyc_record_view;

-- ---------------------------------------------------------------------
--  AND THE GRANTS ARE ASSERTED, NOT ASSUMED.
--
--  A view that exists and cannot be read is a view that is not there as
--  far as the bank is concerned, and the symptom is a permission error
--  in the bank's integration rather than a missing feature. So the one
--  fact that matters — the view's own role can read the view — is
--  checked here, where the failure is loud and immediate.
--
--  **AND THE NEW COLUMNS ARE ASSERTED TOO.** A view that was recreated
--  without them would compile and would silently project NULL for
--  every case — the dashboard would show no district and no thana on
--  every application, and nothing anywhere would say why. So the
--  columns are named here and checked for.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    can_read boolean;
    expected text;
    found_column text;
BEGIN
    SELECT has_table_privilege('ekyc_record_view', 'workflow.kyc_record_view', 'SELECT')
      INTO can_read;

    IF NOT can_read THEN
        RAISE EXCEPTION
            'ekyc_record_view must hold SELECT on workflow.kyc_record_view — the view was '
            'dropped and recreated by this migration, and a DROP removes the view''s grants. '
            'Without this the bank''s record is unreadable through the view.';
    END IF;

    FOREACH expected IN ARRAY ARRAY[
        'face_result',
        'nid_result',
        'customer_information',
        'account_type',
        'account_information',
        'nominee_information',
        'service_enrollment',
        'branch_district',
        'branch_thana'
    ]
    LOOP
        SELECT attname INTO found_column
          FROM pg_attribute
         WHERE attrelid = 'workflow.kyc_record_view'::regclass
           AND attname = expected
           AND NOT attisdropped;

        IF found_column IS NULL THEN
            RAISE EXCEPTION
                'workflow.kyc_record_view must project % — the reviewer''s dashboard reads '
                'the customer''s own facts from it.', expected;
        END IF;
    END LOOP;
END $$;
