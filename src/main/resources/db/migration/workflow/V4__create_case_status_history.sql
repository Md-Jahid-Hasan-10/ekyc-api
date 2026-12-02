-- =====================================================================
--  db/migration/workflow/V4__create_case_status_history.sql
--
--  EVERY STATUS A CASE HAS EVER BEEN IN.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  An append-only log of every status transition the application has
--  made. `kyc_applications.status` holds the CURRENT status; this
--  holds the whole sequence.
--
--  It exists because the current status answers "where is this case?"
--  and the sequence answers "how did it get there?" — and for a
--  compliance question the second is the one that matters. A case that
--  went IN_PROGRESS → PENDING_MAKER → PENDING_CHECKER → PENDING_MAKER
--  has a different story from one that went straight through, even
--  though both end at PENDING_MAKER.
--
--  -------------------------------------------------------------------
--  WHY `to_status` IS NOT NULL AND `from_status` IS
--
--  A transition ALWAYS has a destination. It may not have an origin:
--  the first transition of a case's life is from IN_PROGRESS (the
--  state it was created in), which for the very first row has no
--  previous status to name.
--
--  So `from_status` is nullable and `to_status` is not. A row with a
--  NULL `from_status` is the case's ENTRY, and it is a real and
--  meaningful record — it says the case began.
--
--  -------------------------------------------------------------------
--  WHY THIS IS NOT DERIVED FROM `case_reviews`
--
--  They look similar and they are not the same thing.
--
--  `case_reviews` records DECISIONS: an act by a named reviewer with
--  a reason. `case_status_history` records TRANSITIONS: the case
--  moved from one state to another.
--
--  A transition can happen with no review behind it — a case that
--  moves from PENDING_MAKER to PENDING_CHECKER because the maker
--  approved IS a review, but a case that moves from IN_PROGRESS to
--  PENDING_MAKER because it was SUBMITTED is not a decision by
--  anybody. Recording that as a review would put a phantom reviewer
--  in the trail.
--
--  And a review can happen with no transition — a reviewer leaves a
--  REQUEST_INFO comment, and the case stays where it is.
--
--  So: transitions are in one table, decisions are in another, and
--  neither is derived from the other.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE workflow.case_status_history (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this history belongs to.
    client_id uuid NOT NULL,

    -- The application whose status changed.
    application_id uuid NOT NULL,

    -- The status it was in. NULL for the case's FIRST transition —
    -- see the header note.
    from_status text,

    -- The status it moved to. NOT NULL: a transition always has a
    -- destination.
    to_status text NOT NULL CHECK (to_status IN (
            'IN_PROGRESS', 'PENDING_MAKER', 'PENDING_CHECKER',
            'ACCEPTED', 'REJECTED', 'FAILED', 'ABANDONED')),

    -- WHO caused the transition. NULL for a system-driven transition
    -- (the submission itself) and for the case's entry.
    actor_id uuid,

    -- THE ROLE THEY ACTED IN: MAKER | CHECKER | SYSTEM.
    --
    -- Recorded alongside the actor for the same reason as in
    -- `case_reviews`: a reviewer's role may change, and the trail
    -- must record the role they held when they acted.
    actor_role text CHECK (actor_role IS NULL OR actor_role IN (
            'MAKER', 'CHECKER', 'SYSTEM')),

    -- The reason code, from the contracts' ReasonCode enum. NULL for
    -- a transition with no reason behind it — a submission has none.
    reason_code text,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- A transition with an actor must say in what role. The other
    -- direction — a role with no actor — is allowed, because the
    -- SYSTEM role exists precisely to be an actor-less role.
    CONSTRAINT ck_case_status_history_actor_has_role
        CHECK (actor_id IS NULL OR actor_role IS NOT NULL)
);

-- The case's timeline, oldest first. This is the query the reviewer
-- sees as the history of the case.
CREATE INDEX idx_case_status_history_application
    ON workflow.case_status_history (application_id, created_at);

-- The tenant-scoped listing.
CREATE INDEX idx_case_status_history_client
    ON workflow.case_status_history (client_id, created_at DESC);

-- The "how long does a case sit in each state" analysis: the state a
-- case is IN, indexed by when it entered it.
CREATE INDEX idx_case_status_history_to_status
    ON workflow.case_status_history (client_id, to_status, created_at);

ALTER TABLE workflow.case_status_history ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.case_status_history FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.case_status_history
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT, INSERT ON workflow.case_status_history TO ekyc_workflow_app;
