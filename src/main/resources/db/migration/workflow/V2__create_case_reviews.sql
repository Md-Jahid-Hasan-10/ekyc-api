-- =====================================================================
--  db/migration/workflow/V2__create_case_reviews.sql
--
--  A REVIEWER'S DECISION — WHO, WHICH ROLE, WHEN, AND WHY.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS, AND HOW IT DIFFERS FROM `final_verdicts`
--
--  A review is an ACTION. A final verdict is the OUTCOME.
--
--  `case_reviews` has one row per ACTION a reviewer took: an
--  approval, a rejection, a referral, a request for more information.
--  A case under FOUR_EYES has TWO review rows — the maker's and the
--  checker's — and they are two rows because they are two acts by two
--  people.
--
--  `final_verdicts` has one row per case: the outcome, and the
--  maker and checker who produced it.
--
--  They are separate because they answer different questions and have
--  different shapes. The reviews answer "what did each person DO?";
--  the verdict answers "what was the outcome, and who was
--  responsible for it?". A case where the maker approved and the
--  checker rejected is a real and important state — the verdict is
--  REJECTED, and the two review rows explain why.
--
--  -------------------------------------------------------------------
--  WHY THE FOUR-EYES RULE IS ENFORCED IN CODE, NOT HERE
--
--  The four-eyes rule says: the maker may not also be the checker.
--  It is enforced in code (tasks 9.1 and 9.2), because the rule is
--  about the SEQUENCE of two acts on one case, and a database CHECK
--  constraint can only look at one row. A constraint here could say
--  "maker_id <> checker_id" on a verdict row, but it could not stop
--  the same person making two review rows — and that is the failure
--  the rule exists to prevent.
--
--  The database's half of the rule is the `decided_at` column: it is
--  NOT NULL, so a review without a decision time cannot be stored,
--  and every action in the trail has a time.
--
--  -------------------------------------------------------------------
--  WHY `reviewer_id` IS NOT NULL
--
--  A review with no reviewer is an unattributable action, and an
--  unattributable action in a compliance trail is a hole in the
--  trail. If nobody is accountable, the decision did not happen.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE workflow.case_reviews (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this review belongs to.
    client_id uuid NOT NULL,

    -- The application being reviewed.
    application_id uuid NOT NULL,

    -- WHO decided. NOT NULL — an unattributable action is a hole in
    -- the compliance trail.
    reviewer_id uuid NOT NULL,

    -- WHICH ROLE they held: MAKER | CHECKER.
    --
    -- The role is recorded, not derived from the reviewer's current
    -- role, because a reviewer may have changed role since they
    -- acted. The trail records the role they HELD WHEN THEY ACTED,
    -- which is the only thing that makes the four-eyes check
    -- meaningful afterwards.
    role text NOT NULL CHECK (role IN ('MAKER', 'CHECKER')),

    -- WHAT they did: APPROVE | REJECT | REFER | REQUEST_INFO |
    -- ESCALATE.
    --
    -- The set is deliberately richer than approve/reject, because
    -- those are not the only things a reviewer does, and a trail that
    -- can only record two outcomes loses the intermediate steps that
    -- explain how a case reached its outcome.
    action text NOT NULL CHECK (action IN (
            'APPROVE', 'REJECT', 'REFER', 'REQUEST_INFO', 'ESCALATE')),

    -- The reason code, from the contracts' ReasonCode enum — the same
    -- 18 stable codes used everywhere else in the platform.
    --
    -- WHY A CODE AND NOT A MESSAGE: a reason code is a CONTRACT, and a
    -- decision trail that cannot be queried by reason can only be
    -- read. "How many of my customers did my reviewers reject for
    -- reason X this month?" has to be answerable.
    reason_code text,

    -- The reviewer's comment. Free text, because it is written for
    -- one human reading one case.
    comment text,

    -- WHEN they decided. NOT NULL — a decision without a time cannot
    -- be placed in the sequence of decisions, and the four-eyes check
    -- is exactly a check on that sequence.
    decided_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The case's review history: "every action taken on this case, oldest
-- first". This is the query the reviewer sees as they open a case, and
-- it is the query that proves who acted and in what order.
CREATE INDEX idx_case_reviews_application
    ON workflow.case_reviews (application_id, decided_at);

-- The tenant-scoped listing.
CREATE INDEX idx_case_reviews_client
    ON workflow.case_reviews (client_id, decided_at DESC);

-- The reviewer's own history: "what have I decided?" — used by task
-- 10.2, where the pilot bank's staff see the cases they worked.
CREATE INDEX idx_case_reviews_reviewer
    ON workflow.case_reviews (client_id, reviewer_id, decided_at DESC);

-- The compliance analysis: "how often was this reason code used?"
CREATE INDEX idx_case_reviews_reason_code
    ON workflow.case_reviews (client_id, reason_code)
    WHERE reason_code IS NOT NULL;

ALTER TABLE workflow.case_reviews ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.case_reviews FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.case_reviews
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT, INSERT ON workflow.case_reviews TO ekyc_workflow_app;
