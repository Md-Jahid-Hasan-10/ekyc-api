-- =====================================================================
--  db/migration/workflow/V3__create_case_comments.sql
--
--  THE CONVERSATION ON A CASE.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  A case is worked by several people over several days, and most of
--  what they say to each other is not a decision. It is context:
--  "the customer sent a clearer photo", "I have asked the branch for
--  the source of funds", "the address on the NID does not match the
--  utility bill".
--
--  Those notes are not decisions, so they are not in `case_reviews`.
--  They are not the outcome, so they are not in `final_verdicts`.
--  They are comments, and they are a first-class part of the case
--  file.
--
--  -------------------------------------------------------------------
--  WHY `internal` DEFAULTS TO TRUE, AND WHY THAT IS THE SAFE DEFAULT
--
--  THIS IS RISK R11, AND THE DEFAULT IS THE RESTRICTIVE ONE.
--
--  An INTERNAL comment is for the bank's staff. It may contain
--  anything a reviewer would write to a colleague — including
--  speculation about the applicant, notes about a suspected fraud,
--  or an opinion that would be damaging if the customer read it.
--
--  An EXTERNAL comment is a message to the customer. It is shown to
--  the customer, so it may not contain internal reasoning.
--
--  The rule: **internal comments NEVER appear in a customer
--  notification or a bank-facing rejection.** If the default were
--  `false`, then every comment written without thinking about
--  visibility would be EXTERNAL — and a reviewer writing an internal
--  note would have to remember to set the flag. That is the wrong
--  direction for a mistake to go, because the mistake is invisible
--  until the customer reads it.
--
--  So `internal` defaults to TRUE: a comment is private unless its
--  author deliberately makes it public. The cost is that a customer
--  message must explicitly opt in — which is one deliberate act by
--  somebody whose job is to write to the customer, and that is the
--  right place for the deliberation.
--
--  -------------------------------------------------------------------
--  WHY `author_id` IS NULLABLE
--
--  A SYSTEM comment — one written by an automated process rather than
--  a person — has no human author. Refusing to store those would mean
--  the trail could not record that the system did something, which is
--  exactly the kind of event an operator most wants in the trail.
--
--  A comment WITH an author is a person's; a comment WITHOUT one is
--  the platform's.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE workflow.case_comments (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this comment belongs to.
    client_id uuid NOT NULL,

    -- The application the comment is on.
    application_id uuid NOT NULL,

    -- WHO wrote it. NULL for a SYSTEM comment — see the header note.
    author_id uuid,

    -- The comment text. NOT NULL: an empty comment is not a comment.
    body text NOT NULL CHECK (length(btrim(body)) > 0),

    -- WHAT KIND of comment it is.
    --
    -- The set is richer than the internal/external flag because the
    -- KIND is a different fact from the VISIBILITY. A note to a
    -- colleague and a note to the customer are both internal by
    -- default, but they are different kinds of comment, and a
    -- notification module needs to know which kind it is sending.
    --
    --    * NOTE         — context for the team.
    --    * INFORMATION_REQUESTED — asked the customer for something.
    --    * INFORMATION_PROVIDED   — the customer provided it.
    --    * DECISION_REASON — the reasoning behind a decision.
    --    * SYSTEM       — written by the platform, not a person.
    comment_type text NOT NULL CHECK (comment_type IN (
            'NOTE', 'INFORMATION_REQUESTED', 'INFORMATION_PROVIDED',
            'DECISION_REASON', 'SYSTEM')),

    -- IS THIS VISIBLE TO THE CUSTOMER?
    --
    -- TRUE means internal. Defaults to TRUE — see the header note for
    -- why the safe direction is the default.
    internal boolean NOT NULL DEFAULT true,

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The case's comment thread, oldest first. This is what a reviewer
-- reads when they open a case.
CREATE INDEX idx_case_comments_application
    ON workflow.case_comments (application_id, created_at);

-- The tenant-scoped listing.
CREATE INDEX idx_case_comments_client
    ON workflow.case_comments (client_id, created_at DESC);

-- The customer-visible comments only. A partial index, because the
-- notification module reads only the external ones and the internal
-- ones are the larger set. A query that forgot the `internal = false`
-- filter would return internal comments — the index makes the
-- correct query the cheap one.
CREATE INDEX idx_case_comments_external
    ON workflow.case_comments (application_id, created_at)
    WHERE internal = false;

ALTER TABLE workflow.case_comments ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.case_comments FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.case_comments
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT, INSERT ON workflow.case_comments TO ekyc_workflow_app;
