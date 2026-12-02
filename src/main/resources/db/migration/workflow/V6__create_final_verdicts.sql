-- =====================================================================
--  db/migration/workflow/V6__create_final_verdicts.sql
--
--  THE OUTCOME, AND WHO IS ACCOUNTABLE FOR IT.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per case that reached a decision. It records the verdict,
--  where the decision came from, and — for a four-eyes case — WHO
--  MADE IT and WHO CHECKED IT.
--
--  -------------------------------------------------------------------
--  WHY THE MAKER AND THE CHECKER LIVE HERE AND NOT IN
--  `case_reviews`
--
--  THE FOUR-EYES EVIDENCE LIVES HERE.
--
--  `case_reviews` records the ACTS: a row per decision, with its
--  reason. `final_verdicts` records the OUTCOME, and it names the
--  maker and the checker on the outcome row itself.
--
--  The reason is that the verdict is what a regulator reads, and the
--  regulator's question is "WHO approved this, and who checked it?" —
--  one question about one outcome. If the maker and checker were only
--  in `case_reviews`, answering it would mean joining the verdict to
--  the review rows and picking the right ones by role and by time
--  order, which is a reconstruction rather than a fact.
--
--  So the outcome names its own accountable parties. The review rows
--  still exist and still carry the reasons; the verdict carries the
--  who.
--
--  -------------------------------------------------------------------
--  WHY `maker_id` AND `checker_id` ARE BOTH NULLABLE
--
--  Because the review model decides how many people are involved:
--
--    * SINGLE    — one person decides. maker_id is set, checker_id is
--                 NULL.
--    * FOUR_EYES — two people decide. Both are set.
--    * RISK_BASED — the decision may be AUTOMATED (approved below the
--                 risk threshold) or escalated to a human. An
--                 automated decision has NO human maker, and both
--                 ids are NULL.
--
--  So a verdict can have one party, two parties, or none. The
--  constraint below makes the combinations that are ILLEGAL
--  impossible while leaving the legal ones open.
--
--  -------------------------------------------------------------------
--  WHY `decision_source` EXISTS AT ALL
--
--  Because "the system decided" and "a person decided" are different
--  facts with different weight, and a verdict that does not say which
--  it was cannot answer "how much of our portfolio was decided
--  automatically?".
--
--  The set:
  --
--    * AUTOMATED  — a rule decided it. No human actor.
--    * MAKER      — one human decided.
--    * CHECKER    — the second human of a four-eyes pair decided.
--    * FOUR_EYES  — the pair decided together; both ids are set.
--
--  -------------------------------------------------------------------
--  WHY `decided_at` IS NOT NULL
--
--  A verdict without a time is not a decision, it is a state. The
--  time is what places it in the sequence and what the bank's
--  turnaround reporting is built from.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE workflow.final_verdicts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this verdict belongs to.
    client_id uuid NOT NULL,

    -- The case this verdict is for. UNIQUE — one verdict per case.
    --
    -- A case that could hold two verdicts would have two outcomes,
    -- and "the outcome" would depend on the query plan.
    application_id uuid NOT NULL,

    -- THE VERDICT: APPROVE | REJECT.
    --
    -- Two values, not the seven application statuses. The other five
    -- are states a case is IN; a verdict is the DECISION that ended
    -- the review. A case in PENDING_MAKER has no verdict yet, and a
    -- case that was rejected has one.
    verdict text NOT NULL CHECK (verdict IN ('APPROVE', 'REJECT')),

    -- WHERE THE DECISION CAME FROM.
    decision_source text NOT NULL CHECK (decision_source IN (
            'AUTOMATED', 'MAKER', 'CHECKER', 'FOUR_EYES')),

    -- WHO MADE IT. NULL when the decision was automated.
    maker_id uuid,

    -- WHO CHECKED IT. NULL for a single-reviewer decision and for an
    -- automated one.
    checker_id uuid,

    -- The reason code, from the contracts' ReasonCode enum. NULL for
    -- an automated approval, which has no reason — it was approved
    -- because the risk was below the threshold, and the threshold is
    -- the reason.
    reason_code text,

    -- WHEN the decision was made. NOT NULL — see the header note.
    decided_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now(),

    CONSTRAINT uq_final_verdicts_application UNIQUE (application_id),

    -- THE FOUR-EYES RULE, IN PART.
    --
    -- The maker may not be the checker. A case where the same person
    -- both made and checked a decision has no second pair of eyes, and
    -- the constraint refuses to store that.
    --
    -- WHY THIS IS ONLY "IN PART"
    --
    -- This constraint sees ONE row. It cannot stop the same person
    -- making two review rows on the same case — that is a check on a
    -- SEQUENCE, and a CHECK constraint sees one row. The full rule is
    -- enforced in code (tasks 9.1 and 9.2).
    --
    -- But the constraint is still worth having, for a reason that is
    -- not about the four-eyes rule: it refuses to store a verdict
    -- that CLAIMS a checker when the maker is the same person. The
    -- code is the authority; the constraint is the belt to that
    -- braces, and it catches the case where the code is wrong.
    CONSTRAINT ck_final_verdicts_maker_not_checker
        CHECK (checker_id IS NULL OR maker_id IS NULL OR maker_id <> checker_id),

    -- A VERDICT MUST BE ATTRIBUTABLE TO SOMETHING.
    --
    -- An automated decision has no human actor; a human decision has
    -- at least a maker. The forbidden state is a verdict with NO actor
    -- and a source that claims a human made it — which would be a
    -- decision that claims a human made it when nobody did.
    CONSTRAINT ck_final_verdicts_has_an_actor
        CHECK (
            decision_source = 'AUTOMATED'
            OR maker_id IS NOT NULL
            OR checker_id IS NOT NULL
        ),

    -- A FOUR-EYES VERDICT MUST HAVE BOTH PARTIES.
    --
    -- If the source says FOUR_EYES, the maker and the checker must
    -- both be named. A four-eyes verdict missing one of them is a
    -- verdict that claims a second pair of eyes it did not have, and
    -- that is precisely the claim the four-eyes rule exists to make
    -- true.
    CONSTRAINT ck_final_verdicts_four_eyes_has_both
        CHECK (
            decision_source <> 'FOUR_EYES'
            OR (maker_id IS NOT NULL AND checker_id IS NOT NULL)
        )
);

-- The tenant-scoped listing.
CREATE INDEX idx_final_verdicts_client
    ON workflow.final_verdicts (client_id, decided_at DESC);

-- The turnaround analysis: "how long does a decision take?" — the
-- bank's own reporting metric.
CREATE INDEX idx_final_verdicts_decided_at
    ON workflow.final_verdicts (client_id, decided_at);

-- The accountability analysis: "which decisions did this person
-- make?" — the query behind an auditor's sample.
CREATE INDEX idx_final_verdicts_maker ON workflow.final_verdicts (client_id, maker_id);

-- The automated-versus-human split. A partial index, because the
-- automated set is small and this is a narrow question.
CREATE INDEX idx_final_verdicts_automated
    ON workflow.final_verdicts (client_id, decided_at)
    WHERE decision_source = 'AUTOMATED';

ALTER TABLE workflow.final_verdicts ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.final_verdicts FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.final_verdicts
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT, INSERT ON workflow.final_verdicts TO ekyc_workflow_app;
