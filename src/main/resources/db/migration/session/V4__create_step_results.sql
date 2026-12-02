-- =====================================================================
--  db/migration/session/V4__create_step_results.sql
--
--  THE RESULT OF ONE ATTEMPT AT ONE STEP — task 8.14.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS, AND WHY IT IS NOT THE SAME TABLE AS
--  session_steps
--
--  `session_steps` holds the session's PINNED PLAN: which steps exist,
--  in what order, and whether each one succeeded. It has ONE row per
--  step.
--
--  `step_results` holds the EVIDENCE: what happened when a step was
--  attempted, who did it, what the provider said, and why it was
--  refused. It has ONE ROW PER ATTEMPT.
--
--  They are different because a step can be attempted more than once.
--  A customer who mistypes an OTP three times has attempted the
--  PHONE_OTP step three times, and the operator needs to see all
--  three. If the attempts were collapsed onto the step row, the
--  history would be lost — and the attempt COUNT is exactly what an
--  operator looks at when deciding whether a customer is being
--  attacked or is simply struggling.
--
--  So the plan is a row and the evidence is an append-only log, and
--  neither can do the other's job.
--
--  -------------------------------------------------------------------
--  WHY THE PROVIDER FIELDS ARE HERE AND NOT IN THE `audit` SCHEMA
--
--  `provider_name` and `model_version` record WHICH provider produced
--  a result. Two reasons they live here:
--
--    1. A result must be REPRODUCIBLE. "The OCR passed" is not a
--       complete answer; "the OCR passed on provider X model Y" is.
--       Six months later, when the bank asks why a customer was
--       approved, the answer includes the model that decided it.
--    2. The provider's response is NOT stored here — the response can
--       contain the customer's face, their document, their name. The
--       EVIDENCE lives in the `document`/`face`/`ocr` schemas, which
--       the API cannot read; what lands here is the OUTCOME plus the
--       pointers to it.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE session.step_results (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this result belongs to.
    client_id uuid NOT NULL,

    -- The session the attempt was made in.
    session_id uuid NOT NULL,

    -- The StepType that was attempted.
    step_type text NOT NULL,

    -- PENDING | SUCCESS | FAILED | SKIPPED | NOT_APPLICABLE — the
    -- outcome of THIS attempt.
    status text NOT NULL CHECK (status IN (
            'PENDING', 'SUCCESS', 'FAILED', 'SKIPPED', 'NOT_APPLICABLE')),

    -- The result payload. jsonb, because its shape is the step's:
    -- an OCR result carries the extracted fields, a face-match result
    -- carries the similarity score and the reference id, a screening
    -- result carries the decision and the reasons.
    --
    -- WHY jsonb AND NOT A SET OF COLUMNS
    --
    -- Nine step types with nine different payload shapes. A fixed
    -- column set would mean a wide table where eight of the nine
    -- shapes are NULL on every row, or a normalised set of child
    -- tables — one per step type — for data that is only ever read
    -- together with its step.
    result jsonb,

    -- WHICH provider produced the result, and WHICH model version of
    -- it. See the header note on why these live here.
    provider_name text,
    model_version text,

    -- The reason code, from the contracts' ReasonCode enum — the same
    -- 18 stable codes used everywhere else in the platform.
    --
    -- WHY A CODE AND NOT A MESSAGE
    --
    -- A reason code is a CONTRACT. A message is prose that changes
    -- when somebody rewords a sentence, and a decision trail that
    -- cannot be queried by reason is a decision trail that can only be
    -- read. The machine-readable code is what lets a bank ask "how
    -- many of my customers were refused for reason X this month?".
    reason_code text,

    -- The human-readable detail. This one IS prose, and it is allowed
    -- to be, because it exists for an operator reading one case.
    reason_detail text,

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The attempt history: "every attempt at this step, oldest first".
-- This is the query an operator reads when investigating a customer
-- who struggled, so the ordering is part of the index.
CREATE INDEX idx_step_results_session_step
    ON session.step_results (session_id, step_type, created_at);

-- The tenant-scoped listing.
CREATE INDEX idx_step_results_client ON session.step_results (client_id, created_at DESC);

-- The refusal analysis: "how often was this reason code used?" This
-- is the query a bank's compliance report is built from.
CREATE INDEX idx_step_results_reason_code
    ON session.step_results (client_id, reason_code)
    WHERE reason_code IS NOT NULL;

-- The provider-performance analysis: "is provider X more accurate
-- than provider Y on our traffic?"
CREATE INDEX idx_step_results_provider
    ON session.step_results (client_id, provider_name)
    WHERE provider_name IS NOT NULL;

ALTER TABLE session.step_results ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.step_results FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.step_results
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT ON session.step_results TO ekyc_session_app;
