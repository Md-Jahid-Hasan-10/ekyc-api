-- =====================================================================
--  db/migration/session/V3__create_session_steps.sql
--
--  THE SESSION'S PINNED STEP ORDER — task 8.14.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per step of ONE session. The rows are copied from the
--  client's module configuration AT SESSION CREATION, and they are the
--  session's PINNED step order.
--
--  -------------------------------------------------------------------
--  WHY THE ORDER IS COPIED AND NOT READ FROM THE CONFIGURATION
--
--  THIS IS THE MOST IMPORTANT REASON THIS TABLE EXISTS.
--
--  The bank's configuration is versioned, and the client module can
--  publish a NEW version at any time. If the session read its step
--  order from "the current configuration", then a configuration change
--  mid-journey would change the rules the customer is being judged by
--  — possibly skipping a step the customer has already done, or
--  requiring one they have not, or reordering the ones they have not
--  reached.
--
--  Concretely: a customer is on step 3 of 5. The bank publishes a
--  configuration that adds a step. If the session reads the current
--  configuration, the customer's step 3 is now a DIFFERENT step, and
--  everything they submitted before it was collected under rules that
--  no longer apply. The customer did nothing wrong and the bank gets
--  an outcome it cannot explain.
--
--  So the order is COPIED, and the copy is PINNED. The session's
--  `config_version_id` records WHICH configuration it was copied
--  from, so the question "what rules was this customer judged by?" is
--  answerable forever, even after the bank has published ten more
--  versions.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43): without FORCE, the table's
--  OWNER bypasses its own policy. The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves — the `true` for a fresh connection where the setting was
--  never set, the NULLIF for a reused connection where it was reset to
--  '' (which would otherwise raise, and a raise dressed as a
--  fail-closed failure is a fail-OPEN failure).
--
--  A request with no tenant context sees ZERO rows. Fail-closed.
-- =====================================================================

CREATE TABLE session.session_steps (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this session belongs to.
    client_id uuid NOT NULL,

    -- The session these steps belong to.
    session_id uuid NOT NULL,

    -- The StepType: OCR | PHONE_OTP | EMAIL_OTP | LIVENESS | FACE_MATCH |
    -- DOCUMENT_CAPTURE | SCREENING | CONSENT | SIGNATURE (the nine
    -- StepType values).
    --
    -- TEXT, not the enum's ordinal — an enum's ordinal is an
    -- implementation detail of the Java declaration, and reordering
    -- that declaration would silently rewrite every stored row.
    step_type text NOT NULL,

    -- The step's ZERO-BASED position in this session's pinned order.
    position integer NOT NULL,

    -- REQUIRED: the journey cannot complete without this step.
    -- ENABLED: the bank has switched this step on for this client.
    --
    -- These are TWO DIFFERENT THINGS and keeping them apart is the
    -- point of having both columns.
    --
    -- `required` is a property of the STEP TYPE — a PHONE_OTP step is
    -- required whenever it is present. `enabled` is a property of the
    -- CLIENT — this bank has EMAIL_OTP switched on, that bank has it
    -- off. A step that is enabled but not required can be skipped and
    -- the journey continues; a step that is required and not enabled
    -- is a configuration error, and the CHECK constraint below refuses
    -- to store it.
    required boolean NOT NULL,

    enabled boolean NOT NULL,

    -- PENDING | SUCCESS | FAILED | SKIPPED | NOT_APPLICABLE.
    --
    -- The five values are not interchangeable and the distinction
    -- matters operationally:
    --
    --    * PENDING       — not attempted yet.
    --    * SUCCESS       — done, successfully.
    --    * FAILED        — attempted and refused.
    --    * SKIPPED       — the client DISABLED it, so it was not
    --                      attempted. A skip is not a failure and must
    --                      never be reported as one.
    --    * NOT_APPLICABLE — attempted and found to have nothing to do
    --                      (a liveness check on a flow that does not
    --                      need it, a screening whose risk grade is
    --                      below its threshold).
    --
    -- The distinction between SKIPPED and NOT_APPLICABLE is the
    -- difference between "the bank chose not to ask" and "we asked and
    -- there was nothing to ask", and they need different remedies.
    status text NOT NULL DEFAULT 'PENDING' CHECK (status IN (
            'PENDING', 'SUCCESS', 'FAILED', 'SKIPPED', 'NOT_APPLICABLE')),

    -- The steps that must complete BEFORE this one.
    --
    -- A jsonb array of step_types. This is the STEP-ORDER
    -- ENFORCEMENT's data (task 8.2): a step whose dependency has not
    -- succeeded is refused, and an out-of-order step is refused.
    --
    -- WHY AN ARRAY OF NAMES AND NOT A JOIN TABLE
    --
    -- The dependency graph is small, flat, and READ WITH THE STEP
    -- ITSELF — the enforcement question is "given this step, which
    -- steps must already be done?", and an array answers it in one
    -- read of one row. A join table would make it a second query and
    -- a second place for the two to disagree.
    --
    -- The names are strings rather than integers on purpose: they are
    -- the same StepType names used everywhere else, so a dependency
    -- cannot silently point at a step that was renumbered.
    depends_on jsonb NOT NULL DEFAULT '[]'::jsonb,

    started_at timestamptz,
    completed_at timestamptz,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- A step's position in a session is unique. Two rows claiming to
    -- be "step 2" would make "which step is this?" ambiguous in a way
    -- that depends on the query plan.
    CONSTRAINT uq_session_steps_position UNIQUE (session_id, position),

    -- A step TYPE appears at most once in a session. Two PHONE_OTP
    -- steps in one journey would make "the phone step" ambiguous —
    -- and a duplicated phone step is how a customer gets asked for
    -- two OTPs for the same phone.
    CONSTRAINT uq_session_steps_type UNIQUE (session_id, step_type),

    -- A REQUIRED step cannot be DISABLED. Storing that state would
    -- mean storing a journey that can never complete, and the
    -- configuration that produced it would have to be found by
    -- querying for the contradiction.
    CONSTRAINT ck_session_steps_required_not_disabled
        CHECK (NOT (required AND NOT enabled)),

    -- A step that has completed cannot have a NULL completion time,
    -- and one that has not completed cannot have one. The status is
    -- the authority on whether the step is done, so the timestamps
    -- must agree with it.
    CONSTRAINT ck_session_steps_completion_matches_status
        CHECK (
            (status IN ('SUCCESS', 'FAILED', 'SKIPPED', 'NOT_APPLICABLE')
                AND completed_at IS NOT NULL)
            OR (status = 'PENDING' AND completed_at IS NULL)
        )
);

-- The tenant-scoped listing: "this tenant's sessions, and their steps".
CREATE INDEX idx_session_steps_client ON session.session_steps (client_id, session_id);

-- The step registry read: "which step does this session do next?" —
-- ordered by position within the session.
CREATE INDEX idx_session_steps_session_position
    ON session.session_steps (session_id, position);

-- The journey's live state: "which steps are still PENDING?" This is
-- the query the resume path and the step-order enforcement both make.
CREATE INDEX idx_session_steps_pending
    ON session.session_steps (session_id)
    WHERE status = 'PENDING';

ALTER TABLE session.session_steps ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.session_steps FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.session_steps
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE ON session.session_steps TO ekyc_session_app;
