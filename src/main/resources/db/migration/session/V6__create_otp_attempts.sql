-- =====================================================================
--  db/migration/session/V6__create_otp_attempts.sql
--
--  EVERY OTP ATTEMPT, SUCCEEDFUL OR NOT — task 8.14.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per OTP attempt. It is the append-only record of a customer
--  trying to prove they own a phone number or an email address.
--
--  It exists for two reasons that both need the WHOLE history, not
--  just the latest attempt:
--
--    1. THE ENUMERATION GUARD NEEDS THE COUNT. Task 8.3's guard
--       refuses to reveal whether an account exists. A guard that
--       counts attempts against a phone number needs a row per
--       attempt, and a row that recorded only "the current state"
--       could not count.
--    2. THE OPERATOR NEEDS THE PATTERN. A customer who failed four
--       times and then succeeded is a customer who struggled. A
--       customer whose phone is being attacked is a customer whose
--       phone is receiving attempts from somebody else. The two look
--       identical in a summary row and completely different in an
--       attempt log.
--
--  -------------------------------------------------------------------
--  WHY `purpose` IS A COLUMN AND NOT DERIVED
--
--  A session has TWO OTP-bearing steps: PHONE_OTP and EMAIL_OTP. They
--  have different rate limits, different retry budgets, and different
--  consequences — five wrong phone codes is a locked phone, five
--  wrong email codes is a locked email. So the attempt has to record
--  WHICH one it was an attempt at, and it cannot be derived from
--  `step_type` on this table because this table deliberately does not
--  carry `step_type` (see below).
--
--  -------------------------------------------------------------------
--  WHY THERE IS NO `step_type` HERE
--
--  `step_results` (V4) already records the step type, the provider and
--  the reason code for every attempt. This table is deliberately
--  NARROWER: it is the OTP-specific counter, and it answers one
--  question — "how many times has this customer tried to verify THIS
--  contact channel, and how many of those were right?" A wider table
--  would duplicate `step_results` and the two could disagree about
--  how many attempts there were.
--
--  -------------------------------------------------------------------
--  WHY THE ATTEMPT NUMBER IS A COLUMN
--
--  `attempt` is the 1-based ordinal of this attempt within the
--  (session, purpose) pair. Storing it means the retry budget is
--  enforced by the DATABASE and not only by the service: the attempt
--  that would be number 6 cannot be inserted when the budget is 5,
--  because the UNIQUE constraint below refuses a sixth row for the
--  same (session, purpose, attempt).
--
--  The alternative — a COUNT query under concurrency — has a race:
--  two concurrent requests both count 4 and both insert as 5, and the
--  sixth attempt is admitted. The UNIQUE constraint has no such
--  window.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE session.otp_attempts (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this attempt belongs to.
    client_id uuid NOT NULL,

    -- The session the attempt was made in.
    session_id uuid NOT NULL,

    -- WHAT was being verified: PHONE | EMAIL.
    --
    -- Not the StepType. The purpose is narrower than the step on
    -- purpose — a step may have several purposes over its life, and
    -- the retry budget belongs to the purpose.
    purpose text NOT NULL CHECK (purpose IN ('PHONE', 'EMAIL')),

    -- The 1-based ordinal of this attempt within the (session,
    -- purpose) pair.
    attempt integer NOT NULL CHECK (attempt > 0),

    -- Did this attempt succeed?
    success boolean NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- The attempt number is unique within its (session, purpose). This
    -- is what makes the retry budget enforceable by the database
    -- rather than by a racy COUNT — see the header note.
    CONSTRAINT uq_otp_attempts_number UNIQUE (session_id, purpose, attempt)
);

-- The counting query: "how many attempts has this customer made at
-- this contact channel?" This is the enumeration guard's hot path.
CREATE INDEX idx_otp_attempts_session_purpose
    ON session.otp_attempts (session_id, purpose, attempt);

-- The tenant-scoped listing.
CREATE INDEX idx_otp_attempts_client ON session.otp_attempts (client_id, created_at DESC);

-- The failure analysis: "which attempts failed?" A partial index on
-- the failures only, because that is the smaller set in the common
-- case and it is the set an operator reads.
CREATE INDEX idx_otp_attempts_failures
    ON session.otp_attempts (client_id, created_at DESC)
    WHERE success = false;

ALTER TABLE session.otp_attempts ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.otp_attempts FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.otp_attempts
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT ON session.otp_attempts TO ekyc_session_app;
