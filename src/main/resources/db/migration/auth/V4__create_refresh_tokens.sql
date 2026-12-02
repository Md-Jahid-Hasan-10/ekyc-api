-- =====================================================================
--  db/migration/auth/V4__create_refresh_tokens.sql
--
--  THE LONG-LIVED CREDENTIAL. Stored hashed, rotated on use, revocable.
--
--  -------------------------------------------------------------------
--  WHY THE TOKEN IS STORED HASHED
--
--  An access token is verified by its SIGNATURE — the server can check
--  it without reading the database. A refresh token is the opposite: it
--  is an opaque random string, and the only way to check one is to look
--  it up. That lookup is a row read, and a row read means the token
--  exists in the database in whatever form it was stored.
--
--  If the plaintext is stored, then anyone who can read this table can
--  mint access tokens for that user. The table is readable by exactly
--  one role (ekyc_auth_app), so the blast radius is "the API process",
--  but the API process is exactly what an attacker aims at with an
--  injection or a stolen backup. Storing the hash means a leaked table
--  yields nothing usable.
--
--  The hash is a SHA-256 of a high-entropy random token — NOT a
--  password hash. Argon2id exists to make GUESSING expensive, and a
--  refresh token is 256 bits of randomness: there is nothing to guess.
--  Argon2id on a refresh token would add seconds of CPU to every single
--  refresh for no security gain, and would make a lookup that should
--  be a single indexed read into a deliberately slow one — which is a
--  denial-of-service lever aimed at the login endpoint.
--
--  WHY expires_at IS NOT A TTL
--
--  The expiry is a COLUMN, not a Redis TTL, because the row must
--  outlive the token's validity in one direction: a revoked or expired
--  token's row has to still be there to be REVOKED. A Redis TTL would
--  make the row disappear, and a token that has expired would then
--  look identical to a token that never existed.
--
--  -------------------------------------------------------------------
--  WHY revoked_at IS NOT A BOOLEAN
--
--  A boolean `revoked` says only whether. A timestamp says WHEN, and
--  "when" is what an operator asks: "when was this session signed out?"
--  A boolean cannot answer that, and the answer is the whole point of
--  a revocation record. It also distinguishes "revoked by the user" from
--  "revoked because the password changed" — both set revoked_at, but
--  the second is also visible as a token_version bump on the user.
--
--  -------------------------------------------------------------------
--  WHY ONE ROW PER DEVICE AND NOT ONE PER USER
--
--  The refresh token is ROTATED on use: each refresh invalidates the
--  token that was presented and issues a new one. That is the theft-
--  detection property — if a stolen token is used twice, the second
--  use finds a row that is already revoked, and the whole family is
--  revoked with it.
--
--  For that to work the table has to hold one row per issued token,
--  not one row per user. A single row per user could only ever hold
--  the newest token, and the previous ones would have no record of
--  their theft.
-- =====================================================================

CREATE TABLE auth.refresh_tokens (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. Carried on the token row itself, so the canonical
    -- policy applies unchanged AND so a token can never be looked up
    -- across a tenant boundary.
    client_id uuid NOT NULL,

    -- The user this token refreshes for.
    user_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,

    -- The SHA-256 of the token, hex-encoded. NEVER the token itself.
    --
    -- UNIQUE, because the lookup path is "find the row whose hash
    -- equals this hash" and that lookup has to be able to conclude
    -- "not found" rather than "found several".
    token_hash text NOT NULL UNIQUE,

    -- WHEN IT STOPS BEING VALID. Seven days, per the task's spec.
    --
    -- NOT NULL, because a refresh token without an expiry is a
    -- permanent credential, and a permanent credential cannot be
    -- rotated into a shorter-lived one.
    expires_at timestamptz NOT NULL,

    -- WHEN IT WAS REVOKED. NULL means still valid.
    --
    -- A revoked token is NOT deleted. Deleting it would make a revoked
    -- token indistinguishable from one that never existed, and the
    -- reuse-detection below depends on telling them apart.
    revoked_at timestamptz,

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The lookup path: "the row for this token hash". The UNIQUE constraint
-- already provides an index for the equality; this one is for the
-- sweep below.
CREATE INDEX idx_refresh_tokens_client_user ON auth.refresh_tokens (client_id, user_id);

-- The expiry sweep: "which tokens are past their expiry and not yet
-- revoked". This is the query the cleanup job runs, and it is the one
-- that must not degrade into a scan as the table grows.
CREATE INDEX idx_refresh_tokens_expires_at ON auth.refresh_tokens (expires_at)
    WHERE revoked_at IS NULL;

ALTER TABLE auth.refresh_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE auth.refresh_tokens FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON auth.refresh_tokens
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON auth.refresh_tokens TO ekyc_auth_app;
