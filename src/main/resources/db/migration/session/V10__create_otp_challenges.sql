-- =====================================================================
--  db/migration/session/V10__create_otp_challenges.sql
--
--  THE OUTSTANDING OTP — task 8.3.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per OTP that has been issued and not yet spent: the code's
--  HASH, the address it was sent to, when it expires, and how many
--  times it has been submitted.
--
--  It is the counterpart to `session.otp_attempts` (V6), and the two
--  are deliberately different:
--
--    * `otp_challenges` is the CURRENT state — "there is a live code
--      for this session on this channel, and here is what it is".
--    * `otp_attempts` is the HISTORY — one row per submission, forever.
--
--  A table holding both would be a table whose row is overwritten on
--  every attempt, and the history would be lost. An operator asking
--  "has this customer's phone been attacked?" needs the history; the
--  service asking "what code is live?" needs the current state.
--
--  -------------------------------------------------------------------
--  WHY THE CODE IS STORED HASHED
--
--  A dump of this table must not be a list of live codes. The code is
--  a credential for exactly as long as it is valid, and it is stored
--  the same way the session token, the handoff code and the resume
--  token are stored: hashed, with the plaintext returned to nobody.
--
--  The column is NAMED `code_hash` for the same reason the others are
--  — so nobody later adds a plaintext column beside it.
--
--  -------------------------------------------------------------------
--  WHY THE CHALLENGE IS PER (SESSION, CHANNEL) AND NOT PER (SESSION)
--
--  A session has TWO OTP-bearing steps: PHONE_OTP and EMAIL_OTP. They
--  have separate rate limits, separate retry budgets and separate
--  consequences. So a session can have a live phone code AND a live
--  email code at the same time, and each has to be tracked
--  independently.
--
--  The unique constraint is what makes that true: there is at most one
--  live challenge per (session, channel), and issuing a new code for a
--  channel REPLACES the old one.
--
--  -------------------------------------------------------------------
--  WHY THERE IS NO `code` COLUMN, AND WHY THE ADDRESS IS NOT STORED
--  HERE
--
--  The address the code went to is NOT on this row. It is on the
--  session row (`phone_hash`/`phone_ciphertext`, or the email
--  columns), because the address is a property of the SESSION and
--  this table is a property of the CHALLENGE.
--
--  That matters for the enumeration guard: the guard compares the
--  challenge for the session and channel, and the session's contact
--  columns. Neither needs the plaintext address to be reachable from
--  the challenge.
--
--  -------------------------------------------------------------------
--  WHY `attempts` LIVES HERE AND NOT ONLY IN `otp_attempts`
--
--  `otp_attempts` records the history. This column is the LIVE
--  counter, and it is the one the lock is decided on.
--
--  The difference matters under concurrency. A COUNT over
--  `otp_attempts` has a race: two concurrent submissions both count
--  four and both insert as the fifth. This counter is incremented in
--  the SAME STATEMENT that checks it, so the sixth submission cannot
--  be admitted — the same pattern V6's UNIQUE constraint uses, for
--  the same reason.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE session.otp_challenges (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this challenge belongs to.
    client_id uuid NOT NULL,

    -- The session the challenge was issued in.
    session_id uuid NOT NULL,

    -- WHICH channel the code went out on: PHONE | EMAIL.
    --
    -- The same vocabulary as `otp_attempts.purpose`, and for the same
    -- reason — the budget belongs to the channel, not to the step.
    channel text NOT NULL CHECK (channel IN ('PHONE', 'EMAIL')),

    -- The SHA-256 of the code. NEVER the code itself.
    code_hash text NOT NULL,

    -- How many times this code has been submitted.
    --
    -- The LIVE counter. See the header note on why it is here as well
    -- as in `otp_attempts`.
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),

    -- When the code stops being usable.
    expires_at timestamptz NOT NULL,

    -- When the code was verified. NULL until it is.
    --
    -- A verified challenge is spent. The row is KEPT rather than
    -- deleted, because "the customer verified their phone at 14:02" is
    -- a fact an operator needs and a deleted row would not be.
    verified_at timestamptz,

    -- How many times the code was RESENT within the resend window.
    --
    -- The send budget lives here, on the live challenge, because the
    -- resend budget is a property of the outstanding code: issuing a
    -- new code RESETS the budget, and a customer who has asked for
    -- three resends gets three more when the fourth code is issued.
    --
    -- That is deliberate. The alternative — counting resends in
    -- `otp_attempts` — would make the budget permanent for the life of
    -- the session, so a customer who mistyped a code an hour ago could
    -- never receive a new one. The abuse the budget stops is a burst
    -- of sends in a short window, and a burst is what it measures.
    resends integer NOT NULL DEFAULT 0 CHECK (resends >= 0),

    -- When the resend window opened for the current code.
    --
    -- The resend budget is counted over a WINDOW, not forever, so this
    -- is the start of the current window.
    resend_window_started_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- AT MOST ONE LIVE CHALLENGE PER (SESSION, CHANNEL).
    --
    -- This is what makes "issue a new code" an UPSERT rather than an
    -- INSERT: the new code REPLACES the old one for that channel, and
    -- the old code stops working the instant the new one is issued.
    --
    -- A customer who asks for a resend because the first code was lost
    -- must not be able to make the first code work as well — otherwise
    -- "single live code" is a claim rather than a guarantee.
    CONSTRAINT uq_otp_challenges_session_channel UNIQUE (session_id, channel)
);

-- The verification lookup: "which challenge is live for this session
-- and channel?"
CREATE INDEX idx_otp_challenges_session_channel
    ON session.otp_challenges (session_id, channel);

-- The expiry sweep: "which challenges have expired?"
CREATE INDEX idx_otp_challenges_expires_at ON session.otp_challenges (expires_at);

-- The tenant-scoped listing.
CREATE INDEX idx_otp_challenges_client ON session.otp_challenges (client_id, created_at DESC);

ALTER TABLE session.otp_challenges ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.otp_challenges FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.otp_challenges
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON session.otp_challenges TO ekyc_session_app;
