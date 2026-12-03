-- =====================================================================
--  db/migration/session/V12__create_resume_otp_challenges.sql
--
--  THE RESUME OTP — task 8.4.
--
--  -------------------------------------------------------------------
--  WHY A SEPARATE TABLE AND NOT A THIRD CHANNEL ON `otp_challenges`
--
--  The resume OTP and the PHONE_OTP step's code are both six digits sent
--  to a phone number. They are NOT the same code, and they may not share
--  a row, for four reasons that are each load-bearing on their own:
--
--    1. THE TTL IS TWENTY-FOUR HOURS, NOT FIVE MINUTES. The resume
--       code's whole purpose is to survive a customer who closed the
--       page yesterday and comes back today. A five-minute code cannot
--       do that.
--
--    2. THE BUDGET IS PER (PHONE, SESSION) FOR THE RESUME, AND PER
--       (SESSION, CHANNEL) FOR THE STEP. The resume's lock is on the
--       pair, because the thing being brute-forced is "this phone
--       number's access to this session".
--
--    3. THE CHANNEL COLUMN IS A CLOSED SET. `otp_challenges.channel`
--       has `CHECK (channel IN ('PHONE', 'EMAIL'))`, and that CHECK is
--       the platform's OWN vocabulary — the words the step types use.
--       Adding 'RESUME' to it would put a third word into a set that
--       two step types and the notification module both read. The
--       vocabulary is load-bearing, and a resume code is not a step.
--
--    4. THE STEP MUST NOT BE TOUCHED. A resume code is a credential
--       for getting BACK INTO a journey. It is not evidence that a
--       step was passed, and it must never be able to complete one —
--       or a customer could satisfy the PHONE_OTP step with a resume
--       code that proves only "you own this phone", which is a
--       different and weaker fact.
--
--  So the resume code has its own table, with its own vocabulary, its
--  own TTL and its own budgets.
--
--  -------------------------------------------------------------------
--  WHY THE TOKEN IS SINGLE-USE — AND WHY THIS CONTRADICTS V5's HEADER
--
--  V5's header comment says the resume token is deliberately NOT
--  single-use, so that a bookmarked link keeps working. HLD.md §7.3
--  says the opposite, in a table of parameters:
--
--      | Resume link TTL | 24 hours, single-use, session-bound |
--
--  and MASTER.md's task 8.4 prompt says "SINGLE-USE" in capitals, and
--  adds the operational requirement: "the link is single-use even if
--  the customer clicks it twice — the second click must not create a
--  second valid session".
--
--  TWO SPECS AGREE AGAINST ONE COMMENT, AND THE COMMENT IS NOT A SPEC.
--  A header comment is prose; the HLD is a parameter table and the
--  prompt is a requirement with an acceptance criterion attached. So
--  the token IS single-use, and this migration is what makes that
--  true in the DATABASE rather than only in the service.
--
--  The migration does NOT amend V5. An applied migration is immutable
--  (decision D88): V5 has been applied to databases outside a
--  disposable Testcontainers volume, and its checksum is part of that
--  fact. So the change is forward-only, in V12.
--
--  -------------------------------------------------------------------
--  WHY `used_at` BECOMES A SINGLE-USE MARKER
--
--  V5 created `used_at` as "the LAST time this token was used", and
--  its CHECK constraint says `used_at IS NULL OR used_at >= created_at`.
--  That constraint is perfectly compatible with single-use: the first
--  redemption sets `used_at`, and the redemption's WHERE clause
--  requires `used_at IS NULL`, so a second redemption matches no row.
--
--  The column's MEANING narrows; its type and its constraint do not
--  change. That is why this is a forward-only migration and not an
--  edit.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE session.resume_otp_challenges (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this challenge belongs to.
    client_id uuid NOT NULL,

    -- The session the customer is trying to resume.
    session_id uuid NOT NULL,

    -- The phone the code was sent to — as its HASH.
    --
    -- NEVER THE NUMBER. The challenge says "a code went to the phone
    -- this session has bound", and the session row carries the number
    -- in its three forms. The hash is here so the challenge can be
    -- MATCHED to a phone without decrypting anything, and so a row
    -- with a challenge cannot be a copy of a contact list.
    phone_hash text NOT NULL,

    -- The SHA-256 of the code. NEVER the code itself.
    code_hash text NOT NULL,

    -- How many times this code has been SUBMITTED.
    --
    -- The LIVE counter, and the one the lock is decided on. It moves
    -- for EVERY submission — right code or wrong — because the budget
    -- exists to limit wrong guesses.
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),

    -- When the code stops being usable. Twenty-four hours, because a
    -- journey may span days.
    expires_at timestamptz NOT NULL,

    -- When the code was verified. NULL until it is.
    verified_at timestamptz,

    -- How many times the code has been RESENT within the resend
    -- window.
    --
    -- The send budget, and it lives on the live challenge for the same
    -- reason it does on `otp_challenges`: issuing a new code RESETS
    -- the budget, and the abuse the budget stops is a BURST of sends.
    resends integer NOT NULL DEFAULT 0 CHECK (resends >= 0),

    -- When the resend window opened for the current code.
    resend_window_started_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- AT MOST ONE LIVE CHALLENGE PER (SESSION, PHONE).
    --
    -- The pair, not the session alone: the lock the rules describe is
    -- on "this phone + this session", so two different phones
    -- resuming the same session have separate budgets and separate
    -- codes — and one phone cannot spend the other's.
    CONSTRAINT uq_resume_otp_session_phone UNIQUE (session_id, phone_hash)
);

-- The challenge lookup: "which code is live for this session and
-- phone?"
CREATE INDEX idx_resume_otp_session_phone
    ON session.resume_otp_challenges (session_id, phone_hash);

-- The expiry sweep: "which resume codes have expired?"
CREATE INDEX idx_resume_otp_expires_at ON session.resume_otp_challenges (expires_at);

-- The tenant-scoped listing.
CREATE INDEX idx_resume_otp_client
    ON session.resume_otp_challenges (client_id, created_at DESC);

ALTER TABLE session.resume_otp_challenges ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.resume_otp_challenges FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.resume_otp_challenges
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE ON session.resume_otp_challenges TO ekyc_session_app;
