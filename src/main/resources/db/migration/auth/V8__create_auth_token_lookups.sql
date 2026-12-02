-- =====================================================================
--  db/migration/auth/V8__create_auth_token_lookups.sql
--
--  THE THREE PRE-TENANT LOOKUPS THE AUTH MODULE NEEDS.
--
--  auth.resolve_refresh_token(p_token_hash)
--  auth.resolve_reset_token(p_token_hash)
--  auth.resolve_invitation(p_token_hash)
--
--  -------------------------------------------------------------------
--  WHY THIS FILE EXISTS, AND WHY IT WAS FOUND BY RUNNING THE CODE
--
--  Task 4.12's auth module reads three credential tables by their token
--  hash, BEFORE any tenant is established:
--
--    * auth.refresh_tokens       — the refresh path
--    * auth.password_reset_tokens — the reset path
--    * auth.user_invitations      — the invitation path
--
--  All three have the canonical RLS policy, and all three were read
--  with a plain, unqualified query. Every one of them therefore
--  returned ZERO ROWS, because no tenant was set.
--
--  The measured symptom was not a zero-row result. It was a 500 on
--  every login:
--
--    ERROR: new row violates row-level security policy for table
--           "refresh_tokens"
--
--  The INSERT is what failed, and it failed loudly because the
--  policy's WITH CHECK clause refuses a row whose client_id does not
--  match the session's tenant — and the session's tenant was unset.
--  The SELECT before it failed SILENTLY, which is why the INSERT was
--  the first thing to surface.
--
--  -------------------------------------------------------------------
--  WHY THESE ARE FUNCTIONS AND NOT TENANT-SCOPED QUERIES
--
--  The same reasoning as auth.resolve_login_user (V7) and
--  auth.resolve_staff_user (V2), and it is a CIRCULARITY that cannot
--  be broken by rearranging the code:
--
--    * To scope the query to a tenant, the tenant must be set.
--    * To set the tenant, the code must know the tenant.
--    * The tenant is ON the row the query is looking for.
--
--  So the lookup cannot be tenant-scoped — the tenant is what it is
--  trying to discover. A SECURITY DEFINER function owned by a role
--  with privileges the app role does not have breaks the circle: it
--  reads the row, and the row says which tenant it belongs to.
--
--  Each function takes the token hash ALONE, not the tenant as well.
--  That is deliberate and it is the security property: the token IS
--  the credential, exactly as an API key is (client.resolve_api_key)
--  and a session token is (session.resolve_session_token). A
--  function that took both the hash AND the tenant would be a
--  function whose second argument could be used to probe another
--  tenant's rows.
--
--  WHY THIS IS NOT A SCANNING ATTACK
--
--  The token hash is 256 bits of SHA-256 over 256 bits of random.
--  There is nothing to guess, and the lookup is a UNIQUE-constrained
--  index read rather than a scan. The function is a lookup, not a
--  search.
--
--  -------------------------------------------------------------------
--  WHY EACH FUNCTION RETURNS ONLY WHAT ITS CALLER NEEDS
--
--  The refresh function returns the token row. The reset function
--  returns the reset row. The invitation function returns the
--  invitation row.
--
--  None of them returns a PASSWORD HASH. The one place a hash is
--  needed — the change-password path, which verifies the current
--  password — reads the user through auth.resolve_user_by_id (V7),
--  which already returns it and is called with a KNOWN tenant.
-- =====================================================================

-- ---------------------------------------------------------------------------
-- THE REFRESH TOKEN LOOKUP
--
-- The refresh path presents a refresh token and needs to know: does it
-- exist, is it revoked, has it expired, and which user and tenant is
-- it for?
--
-- The token hash is UNIQUE, so LIMIT 1 is belt and braces.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION auth.resolve_refresh_token(p_token_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    user_id uuid,
    token_hash text,
    expires_at timestamptz,
    revoked_at timestamptz,
    created_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
VOLATILE
AS $$
    SELECT t.id, t.client_id, t.user_id, t.token_hash,
           t.expires_at, t.revoked_at, t.created_at
    FROM auth.refresh_tokens t
    WHERE t.token_hash = p_token_hash
    LIMIT 1;
$$;

ALTER FUNCTION auth.resolve_refresh_token(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_refresh_token(text) TO ekyc_auth_app;

-- ---------------------------------------------------------------------------
-- THE PASSWORD RESET TOKEN LOOKUP
--
-- The reset path presents a reset token. It needs to know: does it
-- exist, has it been consumed, has it expired, and which user is it
-- for?
--
-- NO PASSWORD HASH HERE, and none needed — the reset path SETS a
-- password rather than verifying one.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION auth.resolve_reset_token(p_token_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    user_id uuid,
    token_hash text,
    expires_at timestamptz,
    used_at timestamptz,
    created_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
VOLATILE
AS $$
    SELECT t.id, t.client_id, t.user_id, t.token_hash,
           t.expires_at, t.used_at, t.created_at
    FROM auth.password_reset_tokens t
    WHERE t.token_hash = p_token_hash
    LIMIT 1;
$$;

ALTER FUNCTION auth.resolve_reset_token(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_reset_token(text) TO ekyc_auth_app;

-- ---------------------------------------------------------------------------
-- THE INVITATION LOOKUP
--
-- The accept-invitation path presents an invitation token. It needs to
-- know: does it exist, has it been accepted, has it expired, and what
-- email, role and tenant does it name?
--
-- NO PASSWORD HASH, AND THERE IS NO password_hash COLUMN TO RETURN.
-- The invitation carries a token and a role; the invitee sets their
-- own password through this path.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION auth.resolve_invitation(p_token_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    email text,
    role text,
    invited_by uuid,
    token_hash text,
    expires_at timestamptz,
    accepted_at timestamptz,
    created_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
VOLATILE
AS $$
    SELECT i.id, i.client_id, i.email, i.role, i.invited_by, i.token_hash,
           i.expires_at, i.accepted_at, i.created_at
    FROM auth.user_invitations i
    WHERE i.token_hash = p_token_hash
    LIMIT 1;
$$;

ALTER FUNCTION auth.resolve_invitation(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_invitation(text) TO ekyc_auth_app;
