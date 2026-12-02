-- =====================================================================
--  db/migration/auth/V5__create_password_reset_tokens.sql
--
--  THE "I FORGOT MY PASSWORD" CREDENTIAL. Single use, short-lived,
--  stored hashed.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A SEPARATE TABLE AND NOT A REFRESH TOKEN WITH A FLAG
--
--  They look similar — a token, a hash, an expiry — and they are
--  genuinely different credentials:
--
--  | | refresh token | password reset token |
--  |---|---|---|
--  | proves | "I am the holder of a session" | "I can set a new password" |
--  | rotated | yes, on every use | no — consumed once |
--  | value | a session | a PASSWORD |
--
--  The third row is the one that matters. A refresh token proves
--  possession of an existing session; a reset token proves the ability
--  to SET A PASSWORD, which is strictly more powerful — it is not
--  bound to the token_version mechanism at all, because it is how you
--  get a new token_version.
--
--  Sharing a table with a `kind` column would mean every read of a
--  refresh token has to exclude the reset kind, and every write has to
--  get it right. Two tables make it impossible to check a reset token
--  where a refresh token is expected.
--
--  -------------------------------------------------------------------
--  WHY used_at IS NOT A BOOLEAN
--
--  Same reason as revoked_at on the refresh token: "when" answers the
--  operator's question, and a consumed token must still be RECOGNISABLE
--  as consumed. A reset token that has been used and a reset token that
--  never existed must be distinguishable — otherwise a user who
--  already reset their password, and asks again, gets a token that
--  looks valid.
--
--  -------------------------------------------------------------------
--  WHY NO client_id ON A PASSWORD RESET
--
--  This table DOES carry client_id, and it must: a password reset is
--  tenant-scoped, because the login is tenant-scoped, and because a
--  reset request for an email that exists in TWO tenants must not
--  resolve to both.
--
--  The subtlety is the FORGOT-PASSWORD endpoint, which must return
--  200 whether or not the email exists (no account enumeration). That
--  constraint is on the RESPONSE, not on the schema — the row is
--  created only when the user is real, and the endpoint answers the
--  same either way. The schema does not need to encode "the email may
--  not exist".
--
--  -------------------------------------------------------------------
--  WHY token_hash IS NOT A PASSWORD HASH
--
--  Same as the refresh token: the token is high-entropy random, so
--  there is nothing to brute-force and Argon2id's cost buys nothing.
--  SHA-256 is the right tool, and it keeps the lookup a single indexed
--  equality read.
-- =====================================================================

CREATE TABLE auth.password_reset_tokens (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant.
    client_id uuid NOT NULL,

    -- The user whose password is being reset.
    user_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,

    -- The SHA-256 of the token, hex-encoded. NEVER the token itself.
    token_hash text NOT NULL UNIQUE,

    -- WHEN IT STOPS BEING VALID. Short — minutes, not days. A reset
    -- token is a window of opportunity, and the shorter the window the
    -- less a token found in a mailbox or a log is worth.
    expires_at timestamptz NOT NULL,

    -- WHEN IT WAS CONSUMED. NULL means still usable.
    used_at timestamptz,

    created_at timestamptz NOT NULL DEFAULT now()
);

-- The lookup path for "the row for this reset token hash" is served by
-- the UNIQUE constraint's index.
--
-- The sweep index is for the cleanup job: "which reset tokens are past
-- their expiry and not yet consumed". It is PARTIAL, so the index only
-- holds the tokens that still need attention — a table of consumed
-- tokens does not bloat it.
CREATE INDEX idx_password_reset_tokens_expires_at ON auth.password_reset_tokens (expires_at)
    WHERE used_at IS NULL;

ALTER TABLE auth.password_reset_tokens ENABLE ROW LEVEL SECURITY;
ALTER TABLE auth.password_reset_tokens FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON auth.password_reset_tokens
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON auth.password_reset_tokens TO ekyc_auth_app;
