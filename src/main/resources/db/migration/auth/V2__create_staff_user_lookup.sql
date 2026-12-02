-- =====================================================================
--  db/migration/auth/V2__create_staff_user_lookup.sql
--
--  THE STAFF USER LOOKUP. The function the JWT filter calls.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A SEPARATE MIGRATION AND NOT PART OF V1
--
--  Flyway records a checksum for every applied migration and refuses to
--  start when a file that has already run has changed. The first
--  version of this function was written into V1__create_users.sql —
--  and that file had already been applied to the development database,
--  so editing it would have made the next start fail validation on a
--  checksum mismatch rather than on anything to do with the code.
--
--  So the function lives here, in its own version, and V1 stays
--  byte-for-byte as it was applied. The rule this encodes: an applied
--  migration is immutable, and a change to one is a NEW migration.
--
--  -------------------------------------------------------------------
--  THE PROBLEM: THE SAME ONE AS THE API KEY LOOKUP, THE THIRD TIME
--
--  The JWT filter checks the token's `tokenVersion` claim against the
--  STORED user. That check is the mechanism that makes a password
--  change or a deactivation invalidate every outstanding access token
--  immediately — and it is only meaningful against a user that the
--  filter can actually read.
--
--  The filter cannot read the user with an ordinary query, because the
--  lookup runs BEFORE the tenant is established:
--
--    * The staff JWT is what NAMES the tenant on /dashboard/v1/** — the
--      `clientId` claim is in the token.
--    * There is no API key on the dashboard route, so nothing has set
--      `app.client_id` before the user lookup happens.
--    * The RLS policy on auth.users matches on `app.client_id`, so it
--      matches NO ROWS.
--
--  The measured failure, on a real database with real users seeded:
--
--    SET ROLE ekyc_auth_app;
--    SELECT count(*) FROM auth.users;
--    count
--    ------
--         0        <-- the users EXIST
--
--    BEGIN;
--    SET LOCAL ROLE ekyc_auth_app;
--    SELECT set_config('app.client_id', '<the client>', true);
--    SELECT count(*) FROM auth.users;
--    count
--    ------
--         2        <-- the same users, visible
--
--  And the symptom in the running service was a VALID staff JWT being
--  refused, with this in the log:
--
--    Staff JWT names a user that does not exist
--
--  Every staff login, on every dashboard request. The signature was
--  valid, the expiry was in the future, the issuer matched, and the
--  user existed — the policy was simply hiding it.
--
--  -------------------------------------------------------------------
--  THE PATTERN, NOW WRITTEN DOWN
--
--  This is the THIRD occurrence of the same contradiction:
--
--    client.resolve_api_key(p_key_hash)
--        -- the key resolves TO the tenant
--    session.resolve_session_token(p_token_hash)
--        -- the token resolves TO the session
--    auth.resolve_staff_user(p_user_id, p_client_id)
--        -- the JWT's claim resolves TO the user
--
--  In all three, the lookup must PRECEDE the tenant scope, because the
--  thing being looked up is what CARRIES the tenant. In all three the
--  answer is a SECURITY DEFINER function owned by the schema owner.
--
--  The general rule: any read whose predicate is "the row that names
--  the tenant" cannot go through RLS, because RLS needs the tenant to
--  filter by. Any read whose predicate is "the rows belonging to the
--  tenant" goes through RLS normally, and should.
--
--  -------------------------------------------------------------------
--  WHY NOT A BYPASSRLS ROLE
--
--  The platform's rule is that EVERY role is NOSUPERUSER NOBYPASSRLS
--  (MASTER.md's task 1.2). A BYPASSRLS role would break that rule in
--  the worst direction: a role that can read every tenant's users can
--  read every tenant's everything, and the audit trail cannot
--  distinguish it from a breach.
--
--  The full reasoning is in client/V2__create_api_keys.sql and is not
--  repeated at length.
--
--  -------------------------------------------------------------------
--  THE BLAST RADIUS
--
--  The function returns four columns about ONE user, and only for a
--  user whose id AND client_id BOTH match the arguments. It cannot
--  list the table. It cannot return password_hash. It cannot be pointed
--  at a different table.
--
--  It does NOT return password_hash. The password hash is the secret
--  material; the status and the token version are not. A caller with
--  EXECUTE learns whether one specific (id, client_id) pair is an
--  ACTIVE user and what its token version is — which is precisely what
--  the filter needs, and nothing more.
-- =====================================================================

CREATE OR REPLACE FUNCTION auth.resolve_staff_user(p_user_id uuid, p_client_id uuid)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    status text,
    token_version int
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT u.id, u.client_id, u.status, u.token_version
    FROM auth.users u
    WHERE u.id = p_user_id AND u.client_id = p_client_id
    LIMIT 1;
$$;

-- The function's owner is the role that created it — the schema owner,
-- which is the role the migrations run as. That is deliberate and it
-- is what gives the function its power.
ALTER FUNCTION auth.resolve_staff_user(uuid, uuid) OWNER TO ek_admin;

-- The app role may CALL the function. It may not read the table
-- directly for the bootstrap lookup — and it does not need to, because
-- every OTHER query against auth.users is tenant-scoped and goes
-- through the RLS policy as normal.
GRANT EXECUTE ON FUNCTION auth.resolve_staff_user(uuid, uuid) TO ekyc_auth_app;
