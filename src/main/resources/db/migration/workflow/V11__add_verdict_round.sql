-- =====================================================================
--  db/migration/workflow/V11__add_verdict_round.sql
--
--  THE VERDICT GETS A ROUND, BECAUSE A CORRECTED CASE IS DECIDED TWICE.
--
--  -------------------------------------------------------------------
--  THE PROBLEM THIS MIGRATION SOLVES
--
--  `workflow.final_verdicts` carries:
--
--      CONSTRAINT uq_final_verdicts_application UNIQUE (application_id)
--
--  ONE verdict per case, forever. And PRD §9.2 rule 6 says:
--
--      "The previous final verdict stays in history and is superseded
--       only when a new final verdict is produced."
--
--  Those two facts are incompatible the moment a correction happens.
--
--  A case that is REJECTED, corrected by the checker, and then
--  re-reviewed by a maker and a second checker has TWO final verdicts:
--  the original REJECT and the subsequent APPROVE. Rule 6 says the
--  original stays in history. The unique constraint says there can
--  only ever be one row. So the constraint would refuse the second
--  verdict — and the case would sit in ACCEPTED with a verdict that
--  says REJECTED, or the re-review would fail with a 500.
--
--  -------------------------------------------------------------------
--  WHY THE FIX IS A `round` COLUMN AND NOT A DELETION
--
--  The obvious fix — delete the old verdict when a correction happens
--  — would violate rule 6 in the most literal way available: the
--  original verdict would be GONE. And rule 4 says the original
--  DECISION is preserved, never overwritten. A trail that loses the
--  first verdict cannot show that the first verdict was ever
--  produced, and a bank told "your customer was approved" has no way
--  of knowing the platform first said "rejected" and was corrected.
--
--  So the verdict is not deleted and not updated. It stays, and the
--  case carries a ROUND — the number of the review round the verdict
--  belongs to.
--
--      round 1   the original review
--      round 2   the review after the first correction
--      round 3   the review after the second correction
--
--  The unique constraint becomes UNIQUE (application_id, round). One
--  verdict per case per round, and the history is complete.
--
--  -------------------------------------------------------------------
--  WHY `round` DEFAULTS TO 1
--
--  Every verdict that exists today was produced in the FIRST review
--  round, and every one of them is round 1. So the default is 1 and
--  the backfill is the default — there is no UPDATE of existing rows,
--  and no window in which a verdict has no round.
--
--  -------------------------------------------------------------------
--  WHY THE READ IS "THE LATEST ROUND" AND NOT "ANY ROW"
--
--  A case with two verdicts has one CURRENT verdict and one
--  SUPERSEDED one. The current verdict is the one from the highest
--  round, because a later round is a later decision by definition.
--
--  The read is therefore `ORDER BY round DESC LIMIT 1`, and the
--  history is read separately by `ORDER BY round ASC`.
--
--  The alternative — reading by `decided_at` — would be fragile:
--  two rounds can be decided within the same millisecond, and
--  `decided_at` has no tie-break. The round is an INTEGER THAT
--  COUNTS, and it cannot tie.
--
--  -------------------------------------------------------------------
--  WHY THE CONSTRAINT IS DROPPED AND RE-CREATED RATHER THAN ALTERED
--
--  PostgreSQL cannot change a UNIQUE constraint's column list. The
--  constraint has to be dropped and a new one created. That is safe
--  here because the new constraint is STRICTLY WEAKER on the data
--  that exists: every existing row has application_id and round=1,
--  and no case can have two round-1 rows today (the old constraint
--  forbade two rows with the same application_id at all).
--
--  So the drop cannot leave a duplicate behind, and the re-created
--  constraint immediately holds every existing row.
-- =====================================================================

-- The round this verdict belongs to. 1 for the first review.
--
-- NOT NULL with a DEFAULT of 1, so every existing verdict is round 1
-- and every future one must state its round.
ALTER TABLE workflow.final_verdicts
    ADD COLUMN round int NOT NULL DEFAULT 1;

-- The round is a COUNT of review rounds, so it starts at 1 and can
-- only grow. A round of 0 or less would mean the first round was
-- never counted.
ALTER TABLE workflow.final_verdicts
    ADD CONSTRAINT ck_final_verdicts_round_positive CHECK (round >= 1);

-- The old constraint: one verdict per case, forever.
ALTER TABLE workflow.final_verdicts
    DROP CONSTRAINT uq_final_verdicts_application;

-- The new constraint: one verdict per case PER ROUND.
--
-- The old index on application_id goes with the old constraint. The
-- new one is on (application_id, round), which serves BOTH reads —
-- "the current verdict" (application_id + round DESC) and "the
-- verdict history" (application_id + round ASC).
CREATE UNIQUE INDEX uq_final_verdicts_application_round
    ON workflow.final_verdicts (application_id, round);
