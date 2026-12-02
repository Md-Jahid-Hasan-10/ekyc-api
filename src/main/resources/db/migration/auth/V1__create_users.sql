-- =====================================================================
--  db/migration/auth/V1__create_users.sql
--
--  THE STAFF USER. The bank's employee who logs into the dashboard.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS HERE, AND WHY IT IS EARLIER THAN THE SPEC SAYS
--
--  Task 4.11 owns the auth schema and lists five tables. This file
--  creates the FIRST of them, and it is not the first thing task 4.6
--  needs, because the JWT filter has to check the token's
--  tokenVersion against the STORED user — and a token version is
--  only meaningful against the user it was issued for.
--
--  Task 4.6's rule is: "the tokenVersion claim is checked against the
--  stored user, so a password change or deactivation invalidates
--  outstanding tokens immediately". Checking a claim against a value
--  that is not stored is checking it against nothing.
--
--  So the ordering constraint is real: 4.6 cannot be written, let
--  alone tested, without this table. Rather than leave 4.6 blocked on
--  4.11, the table it depends on is created here. The remaining four
--  tables of 4.11 land in the files that follow.
--
--  -------------------------------------------------------------------
--  WHY token_version IS A COLUMN AND NOT A TIMESTAMP
--
--  A password change must invalidate every outstanding access token
--  IMMEDIATELY. Comparing a token's issue time against a "password
--  changed at" timestamp is racy: two changes inside the same second
--  are indistinguishable, and clock granularity differs between the
--  issuing and validating hosts.
--
--  A monotonically increasing integer has neither problem. The
--  password change increments it; every token issued before carries
--  the old value; the comparison is exact.
--
--  -------------------------------------------------------------------
--  WHY WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43): without FORCE, the table's
--  OWNER bypasses its own policy — and the owner is the role the
--  migrations run as. ENABLE alone would mean the application role is
--  the one role that can see everything.
--
--  The NULLIF(current_setting('app.client_id', true), '') expression is
--  load-bearing in both halves: the `true` handles a fresh connection
--  where the setting was never set (current_setting would otherwise
--  RAISE), and the NULLIF handles a reused connection where the
--  previous transaction's setting was reset to '' (casting '' to uuid
--  would otherwise raise — a fail-OPEN failure dressed as a
--  fail-closed one).
--
--  A request with no tenant context sees ZERO rows. Fail-closed.
-- =====================================================================

-- ---------------------------------------------------------------------------
-- THE citext EXTENSION.
--
-- The users table stores email addresses, and the comparison has to be
-- case-insensitive: "Bank@Example.com" and "bank@example.com" are the same
-- login. A plain `text` column with a `UNIQUE (client_id, email)` constraint
-- would treat them as different addresses, so a user who registered with one
-- capitalisation could not log in with another — and, worse, could REGISTER a
-- second account with a different capitalisation of the same address.
--
-- `citext` is the right tool because it makes the comparison case-insensitive
-- EVERYWHERE, not just in one index: the UNIQUE constraint, the login lookup
-- and any future `WHERE email = ?` all behave the same way without the caller
-- having to remember to write `lower(email)`.
--
-- THE TYPE IS QUALIFIED AS `public.citext`, AND THAT IS NOT COSMETIC.
--
-- The extension installs into the `public` schema, but Flyway narrows the
-- connection's search_path to this migration's `defaultSchema` — which is
-- `auth`. So `public` is no longer searched, and the BARE type name
-- `citext` resolves to nothing:
--
--   ERROR: type "citext" does not exist
--
-- That was the measured failure, on a database where the extension was
-- installed and `show search_path` returned `"$user", public`. The
-- narrowing happens per-connection inside the migration, so the extension's
-- own schema has to be named explicitly.
--
-- WHY THE EXTENSION IS CREATED HERE AND NOT ASSUMED.
--
-- The extension is NOT installed by init/01-schemas.sql — it was never
-- mentioned there, so a fresh database does not have it. The first attempt at
-- this migration failed with SQL State 42704 ("type citext does not exist"),
-- which is the kind of error that only appears on a database that has never
-- run this migration.
--
-- `CREATE EXTENSION IF NOT EXISTS` is safe to run repeatedly, and it is
-- installed into the `public` schema by default. The extension's types are
-- installed globally rather than per-schema, so a schema-qualified reference
-- like `auth.citext` is not the way to use it — the bare type name is.
-- ---------------------------------------------------------------------------
CREATE EXTENSION IF NOT EXISTS citext;

CREATE TABLE auth.users (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this user belongs to. A staff user is ALWAYS scoped to a
    -- tenant — there are no global users in this table.
    client_id uuid NOT NULL,

    -- citext, not text: the comparison is case-insensitive, so "Bank@Example.com"
    -- and "bank@example.com" are the same login. Without it a user who
    -- registered with one capitalisation could not log in with another.
    email public.citext NOT NULL,

    -- The password hash. NEVER a plaintext password, and never a reversible
    -- encoding — task 4.12 hashes with Argon2id.
    password_hash text NOT NULL,

    -- TRUE until the invitee sets their own password. The API refuses every
    -- other operation to a user who has not changed it.
    must_change_password boolean NOT NULL DEFAULT true,

    -- ACTIVE | DEACTIVATED.
    --
    -- A deactivated user's tokens stop working even before the token
    -- expires, because the JWT filter checks the user's status as well as
    -- the token version.
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DEACTIVATED')),

    -- The lockout counters. A failed login increments the count and sets
    -- locked_until; a successful login resets both.
    failed_login_count int NOT NULL DEFAULT 0,
    locked_until timestamptz,

    last_login_at timestamptz,

    -- The token version. See the header. Incremented on password change and
    -- on deactivation.
    token_version int NOT NULL DEFAULT 0,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- Unique per tenant, not globally. Two banks may each have an
    -- "admin@example.com".
    UNIQUE (client_id, email)
);

-- The lookup path: "log in as this email at this tenant".
CREATE INDEX idx_users_client_email ON auth.users (client_id, email);

-- The token-version lookup: "what is this user's current token version?".
CREATE INDEX idx_users_token_version ON auth.users (client_id, id, token_version);

ALTER TABLE auth.users ENABLE ROW LEVEL SECURITY;
ALTER TABLE auth.users FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON auth.users
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;
GRANT SELECT, INSERT, UPDATE ON auth.users TO ekyc_auth_app;
