-- =====================================================================
--  db/migration/auth/V11__create_user_branches.sql
--
--  WHICH BRANCH A STAFF MEMBER WORKS AT.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per staff member who is assigned to a branch, saying which
--  branch. A maker at the Dhaka branch works on the Dhaka branch's
--  cases and no others.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A SEPARATE TABLE AND NOT A COLUMN ON auth.users
--
--  The obvious design is `auth.users.branch_id`. That design cannot
--  express the two things the platform actually needs, and both are
--  real:
--
--  1. NOT EVERY STAFF MEMBER BELONGS TO A BRANCH. A TENANT_ADMIN
--     administers the whole bank — every branch — so they belong to
--     none. A single nullable column on `users` cannot say "no branch"
--     and "any branch" at the same time, and the difference matters: a
--     maker with no branch cannot work, while an admin with no branch
--     can see everything.
--
--  2. THE BRANCH IS NOT PART OF THE USER'S IDENTITY. It is part of
--     their ASSIGNMENT, and it changes: somebody is transferred from
--     one branch to another, or a branch closes and they are moved to
--     another one. The user's email, password and status do not change
--     when that happens, and a column on `users` would put a mutable
--     assignment fact in the middle of the identity fact.
--
--  A separate table says exactly what it means: "this person is
--  assigned to this branch". A person with no row is assigned to
--  nothing.
--
--  -------------------------------------------------------------------
--  WHY THE BRANCH IS NAMED BY CODE AND NOT BY A FOREIGN KEY
--
--  The branch lives in `client.tenant_branches`, whose key is
--  (client_id, code). A foreign key across SCHEMAS is possible, but it
--  would need the whole composite key — and the `auth` schema's role
--  has no grant on the `client` schema, so the constraint could not be
--  enforced on a write that the `auth` role performs. A constraint that
--  is only enforced for some writers is not a constraint.
--
--  So the branch code is carried as TEXT, and the reference is checked
--  by the PLATFORM rather than by the database:
--
--    * when a staff member is created, the platform refuses a branch
--      that is not one of the tenant's own ACTIVE branches;
--    * when a branch is closed, the platform refuses to close a branch
--      that still has staff assigned to it.
--
--  Both checks live in the service, and both are the SAME check the
--  customer branch submission makes — so there is one rule, not two
--  that can drift.
--
--  The tenant is carried on the row as well, so the row's isolation is
--  the same as every other table's, and so a cross-tenant assignment
--  cannot even be WRITTEN.
--
--  -------------------------------------------------------------------
--  WHY THE PRIMARY KEY IS (USER, CLIENT) AND NOT USER ALONE
--
--  `auth.users` is keyed by id, and a user belongs to exactly one
--  tenant. So the user alone would identify the row. But the key
--  carries the tenant as well, for the same reason every other table
--  in this schema does: it makes the row's tenant part of its
--  IDENTITY, so a bug that wrote the wrong tenant onto a row cannot
--  produce a row that looks valid.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--  For the reason given in V13's header: a developer who applies a
--  migration by hand must leave the DATABASE in the state the
--  migration would have produced. Every statement below is
--  idempotent — `CREATE TABLE IF NOT EXISTS`, `CREATE INDEX IF NOT
--  EXISTS`, and `DROP POLICY IF EXISTS` before `CREATE POLICY`.
-- =====================================================================

CREATE TABLE IF NOT EXISTS auth.user_branches (
    -- The tenant the assignment belongs to.
    --
    -- NO FOREIGN KEY TO `client.clients`, AND THE REASON IS THE MIGRATION ORDER.
    --
    -- The `auth` schema is migrated BEFORE the `client` schema
    -- (`SchemaDataSourceProperties.MIGRATED_SCHEMAS`), so on a database that did
    -- not already have the table, `client.clients` DID NOT EXIST when this
    -- statement ran — and an inline `REFERENCES client.clients (id)` resolves
    -- the referenced table at CREATE time. The result was:
    --
    --     ERROR: relation "client.clients" does not exist
    --
    -- which took down EVERY integration test, because the integration tests
    -- build a FRESH Testcontainers Postgres while the live development
    -- database does not: the infra init scripts create `client.clients`
    -- before the API's migrations run, so the live database always had the
    -- table by the time this migration ran. A migration that touches
    -- ANOTHER schema's table is INVISIBLE against a database that was built
    -- by hand, and FATAL against one that was not.
    --
    -- This is the SAME trap `auth/V9` and `auth/V10` walked into and solved:
    -- a cross-schema reference belongs INSIDE a PLPGSQL body, where the
    -- table reference is resolved when the function RUNS rather than when
    -- the statement is applied.
    --
    -- So the tenant link is checked by the PLATFORM rather than by the
    -- database, exactly as this migration's own header already says about
    -- the BRANCH reference: "the reference is checked by the PLATFORM rather
    -- than by the database". The tenant on the row is the same kind of
    -- reference as the branch code — a fact the platform owns and the
    -- database does not enforce.
    --
    -- The cross-tenant write is still impossible: the row's isolation is the
    -- same as every other table's, and the RLS policy below carries the
    -- tenant, so a row written for another tenant cannot be written at all.
    client_id uuid NOT NULL,

    -- The staff member.
    user_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,

    -- The branch they are assigned to — the tenant's own code for it.
    branch_code text NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One assignment per staff member.
    PRIMARY KEY (user_id, client_id)
);

-- The lookup path: "who works at this branch?" — the queue's own query
-- when it asks "which makers are on this branch".
--
-- `IF NOT EXISTS` so the migration is re-runnable.
CREATE INDEX IF NOT EXISTS idx_user_branches_client_branch
    ON auth.user_branches (client_id, branch_code);

ALTER TABLE auth.user_branches ENABLE ROW LEVEL SECURITY;
ALTER TABLE auth.user_branches FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V1's header for why FORCE is
-- needed and why the NULLIF(current_setting(..., true), '') expression
-- is load-bearing in both halves: the `true` handles a fresh
-- connection where the setting was never set, and the NULLIF handles a
-- reused connection where the previous transaction's setting was reset
-- to '' (casting '' to uuid would otherwise raise — a fail-OPEN
-- failure dressed as a fail-closed one).
--
-- THE POLICY IS DROPPED AND RECREATED, because a policy cannot be
-- created twice. The body is identical either way, so the table's
-- isolation is the same after the second run as after the first.
DROP POLICY IF EXISTS tenant_isolation ON auth.user_branches;
CREATE POLICY tenant_isolation ON auth.user_branches
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON auth.user_branches TO ekyc_auth_app;
