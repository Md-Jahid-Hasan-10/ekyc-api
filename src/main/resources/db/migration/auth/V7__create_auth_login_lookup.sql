-- =====================================================================
--  db/migration/auth/V7__create_auth_login_lookup.sql
--
--  THE LOGIN LOOKUP. The function the auth module calls.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A SEPARATE MIGRATION
--
--  Task 4.11 owns the auth schema and this file is not part of it. It
--  belongs to task 4.12, which owns the auth MODULE — and the module
--  needs a lookup the schema's RLS policy cannot provide.
--
--  V1 through V6 are byte-for-byte as they were applied. Flyway records
--  a checksum for every applied migration and refuses to start when an
--  applied file has changed, so a change to an applied migration is a
--  NEW migration. The rule this encodes: an applied migration is
--  immutable.
--
--  -------------------------------------------------------------------
--  THE PROBLEM: THE SAME ONE AS THE API KEY LOOKUP, THE FOURTH TIME
--
--  A staff user logs in with an email and a password. The lookup is
--  "the user with this email AT THIS TENANT". And the tenant is not
--  known before the login — it is what the login ESTABLISHES.
--
--  The RLS policy on auth.users matches on the tenant:
--
--    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
--
--  And no tenant has been set, because nothing has set it: there is no
--  API key on the login route (the login is how you GET a credential),
--  and the staff JWT does not exist yet — it is what the login
--  RETURNS.
--
--  So the policy matches NO ROWS, and every login fails as "no such
--  user" against a user that exists. The RLS policy is working
--  perfectly and the authentication is impossible.
--
--  The same measured shape, the same as the API key lookup:
--
--    -- no tenant setting:
--    SELECT count(*) FROM auth.users
--      WHERE client_id = '<c>' AND email = '<e>';          -- 0
--    -- with the tenant setting:
--    BEGIN; SELECT set_config('app.client_id', '<c>', true);
--    SELECT count(*) FROM auth.users
--      WHERE client_id = '<c>' AND email = '<e>';          -- 1
--
--  -------------------------------------------------------------------
--  THE PATTERN, NOW WRITTEN DOWN FOR THE FOURTH TIME
--
--    client.resolve_api_key(p_key_hash)
--        -- the key resolves TO the tenant
--    session.resolve_session_token(p_token_hash)
--        -- the token resolves TO the session
--    auth.resolve_staff_user(p_user_id, p_client_id)
--        -- the JWT's claim resolves TO the user
--    auth.resolve_login_user(p_client_id, p_email)
--        -- the login request resolves TO the user
--
--  In all four, the lookup must PRECEDE the tenant scope, because the
--  thing being looked up is what CARRIES the tenant. In all four the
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
--  WHY THE CLIENT_ID IS AN ARGUMENT AND NOT DERIVED
--
--  The function takes BOTH the tenant and the email. Two reasons:
--
--  1. `auth.users` is UNIQUE (client_id, email), NOT UNIQUE (email).
--     The same address may exist at two different tenants. A lookup by
--     email alone would be ambiguous, and resolving it by "the first
--     match" would be a CROSS-TENANT AUTHENTICATION BUG: alice at
--     bank A could authenticate as alice at bank B.
--
--  2. The tenant is a CREDENTIAL INPUT, not a lookup decoration. The
--     caller states which tenant it is logging in to, and the function
--     finds that user at that tenant and nowhere else. The function
--     cannot be pointed at a different table, and it cannot be widened
--     to "all tenants".
--
--  -------------------------------------------------------------------
--  WHY IT RETURNS THE PASSWORD HASH
--
--  The password check has to compare the presented password against the
--  STORED hash, with the stored hash's salt. There is no way to do that
--  without the hash.
--
--  So the function returns it — and the blast radius is checked: the
--  function returns ONE row's hash for ONE (client_id, email) pair to
--  ONE role, and that role (`ekyc_auth_app`) ALREADY HAS SELECT on
--  auth.users. So this grants it nothing it did not have. It grants
--  every other role nothing at all.
--
--  The alternative — a SECURITY DEFINER function that verifies the
--  password itself — was rejected: it would put the Argon2id
--  verification inside the database, which means a second
--  implementation of the password rules in a second language, and the
--  two would drift.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS NOT STABLE
--
--  It reads columns a concurrent login changes: `failed_login_count`,
--  `locked_until`, `must_change_password`. STABLE would let the
--  planner cache its result within a statement, which for a
--  security-decision function is the wrong answer. The default,
--  VOLATILE, is correct.
--
--  -------------------------------------------------------------------
--  THE BLAST RADIUS
--
--  One row, one (client_id, email) pair, one role. It cannot list the
--  table. It cannot be pointed at a different table.
-- =====================================================================

CREATE OR REPLACE FUNCTION auth.resolve_login_user(p_client_id uuid, p_email text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    email text,
    password_hash text,
    must_change_password boolean,
    status text,
    failed_login_count int,
    locked_until timestamptz,
    token_version int
)
LANGUAGE sql
SECURITY DEFINER
VOLATILE
AS $$
    SELECT u.id, u.client_id, u.email, u.password_hash, u.must_change_password,
           u.status, u.failed_login_count, u.locked_until, u.token_version
    FROM auth.users u
    WHERE u.client_id = p_client_id AND u.email = p_email
    LIMIT 1;
$$;

-- The function's owner is the role that created it — the schema owner,
-- which is the role the migrations run as. That is deliberate and it
-- is what gives the function its power.
ALTER FUNCTION auth.resolve_login_user(uuid, text) OWNER TO ek_admin;

-- The app role may CALL the function. It may not read the table
-- directly for the bootstrap lookup — and it does not need to, because
-- every OTHER query against auth.users is tenant-scoped and goes
-- through the RLS policy as normal.
GRANT EXECUTE ON FUNCTION auth.resolve_login_user(uuid, text) TO ekyc_auth_app;

-- ---------------------------------------------------------------------------
--  THE SECOND FUNCTION: resolve_user_by_id
--
--  WHY A SECOND ONE, AND NOT A REUSE OF resolve_staff_user
--
--  `auth.resolve_staff_user(p_user_id, p_client_id)` already exists — task 4.6
--  added it for the JWT filter, and it returns id, client_id, status and
--  token_version.
--
--  The auth module's refresh and change-password paths need MORE than that: the
--  password hash (to verify the current password), the lockout state, and the
--  must_change_password flag.
--
--  Two options were considered:
--
--    (a) Extend resolve_staff_user to return more columns.
--        REJECTED: that function is called by the JWT filter on EVERY dashboard
--        request. Widening it means every dashboard request carries a password
--        hash across the wire inside the database, and widens the blast radius
--        of the most-called function in the schema. The JWT filter has no business
--        seeing a password hash.
--
--    (b) A separate function with the columns this module needs.
--        CHOSEN. The blast radius is one row for one (id, client_id) pair, to the
--        one role that already has SELECT on the table.
--
--  WHY IT IS STILL A FUNCTION AND NOT A TENANT-SCOPED QUERY
--
--  The refresh path runs with the tenant KNOWN — the refresh token row carries it.
--  So a tenant-scoped SELECT would work, PROVIDED the tenant setting was applied
--  first. It is not, on this path: the refresh token lookup happens before any
--  tenant setting exists, because the token row is what CARRIES the tenant.
--
--  So the function keeps the refresh path honest — one mechanism, no matter which
--  half of the flow the code is in.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION auth.resolve_user_by_id(p_user_id uuid, p_client_id uuid)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    email text,
    password_hash text,
    must_change_password boolean,
    status text,
    failed_login_count int,
    locked_until timestamptz,
    token_version int
)
LANGUAGE sql
SECURITY DEFINER
VOLATILE
AS $$
    SELECT u.id, u.client_id, u.email, u.password_hash, u.must_change_password,
           u.status, u.failed_login_count, u.locked_until, u.token_version
    FROM auth.users u
    WHERE u.id = p_user_id AND u.client_id = p_client_id
    LIMIT 1;
$$;

ALTER FUNCTION auth.resolve_user_by_id(uuid, uuid) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_user_by_id(uuid, uuid) TO ekyc_auth_app;
