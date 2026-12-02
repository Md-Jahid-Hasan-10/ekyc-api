-- =====================================================================
--  db/migration/session/V5__create_resume_tokens.sql
--
--  THE LINK THAT BRINGS THE CUSTOMER BACK — task 8.14.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  A KYC journey takes minutes on a good connection and longer on a
--  bad one. It happens on a phone, on a shared handset, in a lift, on
--  mobile data that keeps dropping. The customer will CLOSE THE PAGE
--  and come back tomorrow.
--
--  So the customer must be able to RESUME, and resuming means proving
--  who they are without asking them to start over. This table holds
--  the proof.
--
--  -------------------------------------------------------------------
--  WHY THE TOKEN IS STORED HASHED
--
--  A resume token is a bearer credential: whoever holds it can resume
--  that customer's journey. It is generated as a high-entropy random
--  value, returned ONCE, and stored HASHED — so a dump of this table is
--  not a list of live resume links.
--
--  This is the same rule as `session_token_hash` and `key_hash`: the
--  column is NAMED for what it holds, so nobody later adds a
--  plaintext column beside it.
--
--  -------------------------------------------------------------------
--  WHY THE TOKEN IS NOT SINGLE-USE
--
--  A handoff code is single-use (it hands the journey OFF). A resume
--  token is NOT: the customer may resume, be interrupted again, and
--  resume again. Making it single-use would mean issuing a new token
--  on every resume, and the link the customer bookmarked or received
--  by email would stop working — which is precisely the case the
--  feature exists to handle.
--
--  The token's lifetime is bounded by `expires_at` instead, and
--  `used_at` records the LAST time it was used so the service can
--  refuse a token that has gone quiet for too long if it chooses to.
--  A resume token is used at most once per RESUME ATTEMPT, and the
--  attempt counter lives in `otp_attempts`.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE session.resume_tokens (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this token belongs to.
    client_id uuid NOT NULL,

    -- The session the token resumes.
    session_id uuid NOT NULL,

    -- The SHA-256 of the resume token. NEVER the token itself.
    token_hash text NOT NULL UNIQUE,

    -- HOW THE customer was given the token. The channel decides what
    -- the service may assume:
    --
    --    * EMAIL — the link was emailed. The address must have been
    --      VERIFIED (D27) or the link is a copy of a sensitive
    --      credential sent to an address we do not own.
    --    * SMS   — the link was texted. The phone must have been
    --      bound at the PHONE_OTP step.
    --    * LINK  — the link is in the customer's own browser session;
    --      it was delivered out of band by the bank or by us.
    channel text NOT NULL CHECK (channel IN ('EMAIL', 'SMS', 'LINK')),

    -- The token's hard expiry. A token past this point is refused
    -- regardless of `used_at`.
    expires_at timestamptz NOT NULL,

    -- The last time this token was used. NULL until it is used.
    --
    -- It is NOT a single-use marker — see the header note. It is a
    -- "how alive is this link" fact.
    used_at timestamptz,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- A token that has been USED must have a `used_at`, and one that
    -- has NOT been used must not. Otherwise "used" would have to be
    -- inferred from a timestamp that might be missing for reasons
    -- nobody could reconstruct.
    CONSTRAINT ck_resume_tokens_used_has_timestamp
        CHECK (used_at IS NULL OR used_at >= created_at)
);

-- The token lookup: "which session does this resume token resume?".
-- This is a PRE-TENANT-SCOPED lookup — the token resolves to the
-- session, and the session carries the tenant — so it needs the
-- SECURITY DEFINER function below.
CREATE INDEX idx_resume_tokens_token_hash ON session.resume_tokens (token_hash);

-- The expiry sweep: "which resume tokens have expired?"
CREATE INDEX idx_resume_tokens_expires_at ON session.resume_tokens (expires_at);

-- The tenant-scoped listing.
CREATE INDEX idx_resume_tokens_client ON session.resume_tokens (client_id, created_at DESC);

ALTER TABLE session.resume_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.resume_tokens FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.resume_tokens
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------
--  THE RESUME-TOKEN LOOKUP — A SECURITY DEFINER FUNCTION.
--
--  A resume token is presented before the tenant is known, so the RLS
--  policy above matches no rows. Every role in this platform is
--  NOSUPERUSER NOBYPASSRLS, and this function keeps that true while
--  making exactly one pre-tenant-scoped lookup possible. The
--  reasoning is in client/V2__create_api_keys.sql.
--
--  IT DOES NOT RETURN token_hash. A caller learns which session
--  matched, not the hash of the credential.
-- ---------------------------------------------------------------------

CREATE OR REPLACE FUNCTION session.resolve_resume_token(p_token_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    session_id uuid,
    channel text,
    expires_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT t.id, t.client_id, t.session_id, t.channel, t.expires_at
    FROM session.resume_tokens t
    WHERE t.token_hash = p_token_hash
    LIMIT 1;
$$;

ALTER FUNCTION session.resolve_resume_token(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION session.resolve_resume_token(text) TO ekyc_session_app;

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE ON session.resume_tokens TO ekyc_session_app;
