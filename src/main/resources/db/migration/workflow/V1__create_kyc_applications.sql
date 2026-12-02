-- =====================================================================
--  db/migration/workflow/V1__create_kyc_applications.sql
--
--  THE APPLICATION — THE BRANCH OF THE JOURNEY THAT IS UNDER REVIEW.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS, AND WHY IT IS NOT `session.kyc_sessions`
--
--  A KYC session is the CUSTOMER's journey: the steps, the OTP
--  attempts, the resume tokens. It lives in the `session` schema,
--  because it belongs to the customer-facing half of the platform.
--
--  An application is the same journey AFTER it has been submitted for
--  a decision. It carries the review model, the risk grade, the branch
--  it was routed to, and the completed step set — everything a
--  REVIEWER needs and the customer never sees.
--
--  They are separate tables because they have different lives:
--
--    * A session is created, worked on, and ends the moment it is
--      submitted. It is write-heavy and read-rarely.
--    * An application is created at submission and read constantly for
--      days or weeks, by several people, while it is worked.
--
--  Merging them would mean the customer's live journey table also
--  holds the bank's case file, and the case file would then have to be
--  excluded from every customer-facing query. The separation is what
--  keeps the customer-facing read path simple.
--
--  -------------------------------------------------------------------
--  WHY `session_id` IS UNIQUE
--
--  One session produces at most ONE application. If a session could
--  produce two, the bank's queue would show the same customer twice
--  and a reviewer could approve one and reject the other.
--
--  The UNIQUE constraint is the database's half of that rule, and it
--  is what makes a concurrent double-submit impossible rather than
--  merely unlikely.
--
--  -------------------------------------------------------------------
--  WHY `customer_reference` IS HERE AND NOT DERIVED
--
--  It is copied from the session at submission time, for the same
--  reason `session_steps` copies the step order: the reference must
--  not change under the reviewer. The bank's own identifier for the
--  customer is what the reviewer reads, and it is what the decision
--  is recorded against.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43): without FORCE, the table's
--  OWNER bypasses its own policy — and the owner is the role the
--  migrations run as. The NULLIF(current_setting('app.client_id',
--  true), '') expression is load-bearing in both halves: the `true`
--  for a fresh connection where the setting was never set, the
--  NULLIF for a reused connection where it was reset to '' (which
--  would otherwise raise — a fail-OPEN failure dressed as a
--  fail-closed one).
--
--  A request with no tenant context sees ZERO rows. Fail-closed.
-- =====================================================================

CREATE TABLE workflow.kyc_applications (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this application belongs to.
    client_id uuid NOT NULL,

    -- The session that produced it. UNIQUE — one session, one
    -- application.
    session_id uuid NOT NULL,

    -- The bank's identifier for the customer, copied from the session
    -- at submission time.
    customer_reference text,

    -- The application's status.
    --
    -- The unified status set — the same seven values as
    -- `session.kyc_sessions.status` — plus the two states that only
    -- exist after submission:
    --
    --    * IN_PROGRESS     — still the customer's journey; not yet
    --                        submitted.
    --    * PENDING_MAKER   — awaiting the first reviewer.
    --    * PENDING_CHECKER — the maker has decided; awaiting the
    --                        second reviewer (the four-eyes rule).
    --    * ACCEPTED        — approved.
    --    * REJECTED        — refused.
    --    * FAILED          — the journey could not complete.
    --    * ABANDONED       — the customer walked away.
    --
    -- TEXT, not the enum's ordinal: an enum's ordinal is an
    -- implementation detail of the Java declaration, and reordering
    -- that declaration would silently rewrite every stored row.
    status text NOT NULL CHECK (status IN (
            'IN_PROGRESS', 'PENDING_MAKER', 'PENDING_CHECKER',
            'ACCEPTED', 'REJECTED', 'FAILED', 'ABANDONED')),

    -- THE REVIEW MODEL — HOW MANY PEOPLE MUST DECIDE.
    --
    -- The value set is the contracts' ReviewModel: SINGLE | FOUR_EYES
    -- | RISK_BASED. It is copied from the client's compliance policy
    -- at submission time, for the same reason the step order is
    -- copied: the rule the case was admitted under must not change
    -- while it is being worked.
    --
    -- A case that was admitted under FOUR_EYES must not be decidable
    -- by one person just because the bank later changed its policy —
    -- that would be an approval nobody authorised.
    review_model text NOT NULL CHECK (review_model IN (
            'SINGLE', 'FOUR_EYES', 'RISK_BASED')),

    -- The risk score and grade the risk module produced. NULL when
    -- the bank does not run risk scoring.
    risk_score numeric,
    risk_grade text,

    -- The branch the application was routed to. NULL when the bank
    -- does not use branch routing.
    branch_code text,

    -- The steps that completed successfully, as a jsonb array of step
    -- types.
    --
    -- WHY THIS IS COPIED RATHER THAN DERIVED FROM session_steps
    --
    -- The application is the BANK's record and the session's steps are
    -- the PLATFORM's record. The bank may be served a merged view
    -- that reads from `workflow` through the `ekyc_record_view` role,
    -- and a view cannot reach across schemas. So the completed step
    -- set is copied at submission, and the application is
    -- self-contained.
    --
    -- The cost is that the copy can disagree with the session's
    -- steps. It is copied ONCE, at the moment of submission, at which
    -- point the journey is finished — so there is no window in which
    -- they could differ, and the copy is a fact rather than a cache.
    completed_steps jsonb NOT NULL DEFAULT '[]'::jsonb,

    -- The step the journey failed at, if it failed. NULL otherwise.
    failed_at_step text,

    submitted_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- A submitted application must say WHEN it was submitted, and an
    -- unsubmitted one must not. The timestamp is what distinguishes
    -- "in the customer's hands" from "in the reviewer's queue".
    CONSTRAINT ck_kyc_applications_submitted_at
        CHECK (submitted_at IS NOT NULL OR status = 'IN_PROGRESS'),

    -- An application under review cannot have failed at a step — it
    -- got past the steps. Storing both would mean a case in the
    -- review queue that also claims the journey failed, and the two
    -- statements contradict each other.
    CONSTRAINT ck_kyc_applications_not_failed_under_review
        CHECK (failed_at_step IS NULL OR status IN ('FAILED', 'ABANDONED'))
);

-- The submission reference: "which session produced this
-- application?" — the UNIQUE constraint's index.
CREATE UNIQUE INDEX idx_kyc_applications_session
    ON workflow.kyc_applications (session_id);

-- The review queue: "this tenant's cases awaiting a decision". This
-- is the query the reviewer's dashboard makes on every page load.
CREATE INDEX idx_kyc_applications_queue
    ON workflow.kyc_applications (client_id, status, submitted_at);

-- The branch queue: "this branch's cases" (task 10.2 — the pilot
-- bank's staff see their own branch's cases).
CREATE INDEX idx_kyc_applications_branch
    ON workflow.kyc_applications (client_id, branch_code, status)
    WHERE branch_code IS NOT NULL;

-- The customer lookup: "this customer's applications" — by the bank's
-- own reference.
CREATE INDEX idx_kyc_applications_customer_reference
    ON workflow.kyc_applications (client_id, customer_reference)
    WHERE customer_reference IS NOT NULL;

-- The tenant-scoped listing.
CREATE INDEX idx_kyc_applications_client
    ON workflow.kyc_applications (client_id, created_at DESC);

ALTER TABLE workflow.kyc_applications ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.kyc_applications FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.kyc_applications
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT, INSERT, UPDATE ON workflow.kyc_applications TO ekyc_workflow_app;
