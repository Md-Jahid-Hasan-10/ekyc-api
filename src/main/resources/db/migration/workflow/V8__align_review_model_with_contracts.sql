-- =====================================================================
--  db/migration/workflow/V8__align_review_model_with_contracts.sql
--
--  THE REVIEW MODEL'S VOCABULARY — ALIGNED WITH THE CONTRACTS.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  `V1__create_kyc_applications.sql` constrained `review_model` to
--
--      'SINGLE' | 'FOUR_EYES' | 'RISK_BASED'
--
--  but the shared contract — `com.ekyc.contracts.domain.ReviewModel`,
--  built in task 2.7 — defines
--
--      SINGLE_LEVEL | MAKER_CHECKER_BANK | MAKER_CHECKER_BRANCH
--
--  The two sets DISAGREE, and they do not overlap at all: every value
--  the contracts produce is REFUSED by the column, and every value the
--  column accepts is UNKNOWN to the contracts.
--
--  This was found by RUNNING it, not by reading it. A probe inserted
--  each candidate value and the database said:
--
--      REFUSED  : SINGLE_LEVEL
--      REFUSED  : MAKER_CHECKER_BANK
--      REFUSED  : MAKER_CHECKER_BRANCH
--      ACCEPTED : SINGLE
--      ACCEPTED : FOUR_EYES
--      ACCEPTED : RISK_BASED
--
--  So task 9.1's first write — copying the tenant's review model onto
--  the application at submission — would have failed on EVERY case, with
--  a CHECK-constraint violation that names the constraint and not the
--  cause.
--
--  -------------------------------------------------------------------
--  WHY THE CONTRACTS WIN
--
--  The contracts' vocabulary is the one the rest of the platform
--  already uses, and it is the one the specifications name:
--
--    * MASTER.md task 2.7 (the contracts' own task) says
--      `ReviewModel.java — SINGLE_LEVEL | MAKER_CHECKER_BANK |
--      MAKER_CHECKER_BRANCH`.
--    * MASTER.md task 9.1's prompt — THIS MODULE's prompt — says
--      "SINGLE_LEVEL → one reviewer approves, no second pair of eyes",
--      "MAKER_CHECKER_BANK → a Maker at the bank, then a Checker at
--      the bank", "MAKER_CHECKER_BRANCH → a Maker at the branch, then
--      a Checker at the bank".
--    * MASTER.md task 10.2 maps the same three values onto the
--      reviewer's role assignment.
--    * eKYC_PRD.md §"review model" tabulates the same three.
--
--  The `SINGLE | FOUR_EYES | RISK_BASED` set is not a review model at
--  all — it is the `final_verdicts.decision_source` vocabulary
--  (`AUTOMATED | MAKER | CHECKER | FOUR_EYES`), which answers a
--  DIFFERENT question: who produced the decision, not which review
--  model the tenant admits cases under. Those two columns are both
--  text, both have a CHECK, and both are about reviewing — which is
--  exactly how one vocabulary got pasted into the other's column.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A NEW MIGRATION AND NOT AN EDIT TO V1
--
--  An applied migration is immutable: its Flyway checksum is recorded
--  in `flyway_schema_history` on every database that has run it, and
--  editing it would leave every one of those databases unable to
--  migrate at all (D88). The correction therefore grows FORWARD.
--
--  -------------------------------------------------------------------
--  WHY THE OLD VALUES ARE NOT MAPPED
--
--  A `SINGLE` row would map to `SINGLE_LEVEL`, and `FOUR_EYES` would
--  map to... nothing. `FOUR_EYES` is a decision SOURCE, and both
--  `MAKER_CHECKER_BANK` and `MAKER_CHECKER_BRANCH` produce a
--  four-eyes verdict — the source does not say WHICH. There is no
--  honest mapping, and a table that has never held a row is the
--  normal state of a module that has not shipped yet.
--
--  The constraint is therefore replaced rather than migrated, and the
--  table is asserted EMPTY before the constraint is replaced. If a row
--  ever does exist with the old vocabulary, this migration REFUSES to
--  run rather than guessing what it meant — a guess would silently
--  change the review model of a real case, and the review model decides
--  how many people must approve it.
-- =====================================================================

-- The assertion comes FIRST: if a row exists in the old vocabulary,
-- this migration must not guess what it meant.
DO $$
DECLARE
    legacy_rows bigint;
BEGIN
    SELECT count(*) INTO legacy_rows
    FROM workflow.kyc_applications
    WHERE review_model IN ('SINGLE', 'FOUR_EYES', 'RISK_BASED');

    IF legacy_rows > 0 THEN
        RAISE EXCEPTION
            'workflow.kyc_applications holds % row(s) in the legacy review_model '
            'vocabulary (SINGLE | FOUR_EYES | RISK_BASED), which cannot be mapped '
            'to the contracts'' vocabulary (SINGLE_LEVEL | MAKER_CHECKER_BANK | '
            'MAKER_CHECKER_BRANCH) without guessing. A guess would silently change '
            'the review model of a real case, and the review model decides how many '
            'people must approve it. Migrate those rows explicitly.', legacy_rows;
    END IF;
END
$$;

-- The old constraint. It is unnamed in V1, so PostgreSQL generated the
-- name `kyc_applications_review_model_check`; it is dropped by name.
ALTER TABLE workflow.kyc_applications
    DROP CONSTRAINT IF EXISTS kyc_applications_review_model_check;

-- The corrected constraint, carrying the CONTRACTS' vocabulary.
--
-- The same three values, in the same order, as
-- `com.ekyc.contracts.domain.ReviewModel`.
ALTER TABLE workflow.kyc_applications
    ADD CONSTRAINT kyc_applications_review_model_check
    CHECK (review_model IN (
            'SINGLE_LEVEL', 'MAKER_CHECKER_BANK', 'MAKER_CHECKER_BRANCH'));
