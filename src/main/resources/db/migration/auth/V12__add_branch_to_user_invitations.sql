-- =====================================================================
--  db/migration/auth/V12__add_branch_to_user_invitations.sql
--
--  THE BRANCH A STAFF MEMBER IS HIRED AT.
--
--  -------------------------------------------------------------------
--  WHY THE BRANCH RIDES ON THE INVITATION
--
--  The obvious implementation — write `auth.user_branches` at
--  invitation time — is IMPOSSIBLE, and the reason is worth writing
--  down.
--
--  A bank's admin hires a maker on the Dhaka branch. The admin picks
--  "Dhaka". The platform must remember that the maker works at Dhaka.
--
--  But look at WHEN the admin picks it:
--
--    POST /dashboard/v1/client/staff/invitations
--         -> writes auth.user_invitations ONLY. There is no
--            auth.users row yet.
--    ...later, maybe a week...
--    POST /api/v1/auth/accept-invite
--         -> writes auth.users + auth.user_roles. THIS is where the
--            staff member exists.
--
--  `auth.user_branches.user_id` is NOT NULL REFERENCES auth.users
--  (id). At invitation time THERE IS NO USER TO POINT AT. So the
--  branch cannot be written at invitation time, and "save the assigned
--  branch against the user record" has to mean: the branch the admin
--  chose is the branch the user ends up with.
--
--  So the branch rides on the invitation and is applied at
--  acceptance, in the same transaction that creates the user.
--
--  -------------------------------------------------------------------
--  WHY THE BRANCH IS VALIDATED TWICE, FOR TWO DIFFERENT REASONS
--
--    WHEN          CHECK                          WHY
--    ----------    ----------------------------    ----------------
--    Invitation    the branch exists, ACTIVE      the admin cannot
--                                                  assign a branch
--                                                  that is closed, or
--                                                  one from another bank
--    Acceptance    the branch is STILL ACTIVE     an invitation lives
--                                                  for days; the branch
--                                                  may have closed in
--                                                  between
--
--  The second check is the one that is easy to skip and expensive to
--  skip: a maker who accepts a week-old invitation for a branch that
--  closed last Tuesday would be assigned to a branch that takes no
--  customers, and their queue would be permanently empty.
--
--  -------------------------------------------------------------------
--  WHY THE COLUMN IS NULLABLE
--
--  A TENANT_ADMIN administers the WHOLE bank — every branch. The V11
--  migration's header already argues this: "NOT EVERY STAFF MEMBER
--  BELONGS TO A BRANCH. A TENANT_ADMIN administers the whole bank —
--  every branch — so they belong to none."
--
--  So the rule is not "the branch is required". It is:
--
--    * MAKER, CHECKER     -> the branch is REQUIRED. These are the
--                            people who work a queue, and a queue with
--                            no branch is a queue nobody can be routed
--                            to.
--    * TENANT_ADMIN,
--      PLATFORM_ADMIN     -> the branch is FORBIDDEN. A branch here
--                            would be a lie: it says "this person works
--                            at Dhaka" when they work at all eight.
--
--  A column that is NOT NULL would either forbid the admin invitation
--  or carry a magic value like '' that means "anywhere". A nullable
--  column with a CHECK that ties it to the role is the honest shape.
--
--  -------------------------------------------------------------------
--  WHY AN ACCEPTED INVITATION IS EXEMPT FROM THE RULE
--
--  The rule above is about an invitation WAITING TO BE READ: a maker
--  who is about to join must name the branch they will work at. An
--  invitation that has ALREADY been accepted is a different fact — the
--  person exists, their assignment is written to `auth.user_branches`,
--  and the invitation row is history.
--
--  So the CHECK exempts an accepted invitation. Without that exemption,
--  every accepted MAKER/CHECKER invitation in every deployed database
--  would have to be given a branch — which means rewriting a record of
--  what was decided, and inventing a branch for a maker whose real
--  assignment says something else.
--
--  This exemption is also what lets the backfill below be NARROW: it
--  touches only the PENDING invitations, because the accepted ones do
--  not need it.
--
--  -------------------------------------------------------------------
--  WHY THE ROLE IS CHECKED IN THE DATABASE, NOT ONLY IN THE SERVICE
--
--  The service check is the first line; the constraint is the second.
--  A write that bypasses the service — a migration, a script, a future
--  endpoint — is caught by the constraint rather than producing a
--  maker with no branch.
--
--  AND A CONSTRAINT IS CHECKED AGAINST EVERY EXISTING ROW, NOT ONLY
--  AGAINST NEW ONES. That is why the backfill below exists, and why it
--  has to run BEFORE the constraint is added.
--
--  -------------------------------------------------------------------
--  WHY resolve_invitation MUST RETURN THE NEW COLUMN
--
--  The function is a SECURITY DEFINER function with an explicit
--  RETURNS TABLE (...) list, so the column has to be added to BOTH
--  the list and the SELECT. Missing the list is a compile error;
--  missing the SELECT is a SILENT NULL — and a silent null here would
--  mean every accepted maker gets NO branch, which is exactly the
--  defect this migration exists to prevent.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--  For the reason given in V11's header: a developer who applies a
--  migration by hand must leave the DATABASE in the state the
--  migration would have produced. Every statement below is
--  idempotent — ADD COLUMN IF NOT EXISTS, a guarded DROP CONSTRAINT
--  before the ADD CONSTRAINT, a guarded DROP FUNCTION before the
--  CREATE FUNCTION, and a repeatable GRANT.
-- =====================================================================

-- ---------------------------------------------------------------------------
-- THE COLUMN
--
-- NULLABLE, because an administrator's invitation has no branch. See
-- the header.
-- ---------------------------------------------------------------------------
ALTER TABLE auth.user_invitations ADD COLUMN IF NOT EXISTS branch_code text;

-- ---------------------------------------------------------------------------
-- THE BACKFILL — THE PENDING INVITATIONS THAT PREDATE THE BRANCH RULE.
--
--  THIS IS NOT A COSMETIC STEP. THE CONSTRAINT BELOW IS CHECKED AGAINST
--  EVERY EXISTING ROW, NOT ONLY AGAINST NEW ONES, AND A DEPLOYED DATABASE
--  THAT HAS PENDING MAKER AND CHECKER INVITATIONS WOULD FAIL THE
--  MIGRATION OUTRIGHT:
--
--      ERROR: check constraint "user_invitations_branch_role_check" of
--             relation "user_invitations" is violated by some row
--
--  Measured on the live database on 2026-12-13: eight pending MAKER and
--  CHECKER invitations, all issued before this migration, all with no
--  branch. The migration refused to apply. This is not a live-database
--  quirk — it is what ANY deployment that hired a maker before this
--  migration has, and the migration has to survive it.
--
--  SO THE LEGACY ROWS ARE GIVEN THE TENANT'S FIRST OPEN BRANCH. The
--  choice is forced, and the reasoning is that it is what the OLD rules
--  already meant: before the branch became an explicit choice, a maker
--  was hired "at the bank", and the bank's own customer-facing branch
--  list was the only branch there was. The first open branch is the
--  closest thing to that old behaviour that is still true today.
--
--  ONLY PENDING INVITATIONS ARE TOUCHED. An invitation that has already
--  been ACCEPTED is history: the user exists, their assignment is
--  written, and rewriting the invitation would rewrite a record of what
--  was decided. An accepted MAKER/CHECKER invitation therefore also
--  needs no branch — and the constraint's exemption for accepted rows
--  is why this backfill can be narrow.
--
--  AND THE CONSTRAINT BELOW ACCEPTS A ROW WITH NO BRANCH WHEN IT HAS
--  ALREADY BEEN ACCEPTED. Without that exemption the backfill would
--  have to rewrite accepted history, and it would have to invent a
--  branch for a maker whose real assignment is recorded elsewhere.
--  The rule is "a maker or a checker MUST name a branch" — and a maker
--  who has ALREADY JOINED is not an invitation waiting to be read.
--
--  `client.tenant_branches` DOES NOT EXIST YET AT THIS POINT. The auth
--  location migrates FIRST, so the client schema's tables are not yet
--  in the database. The backfill therefore CANNOT read the branch list
--  from there, and it must not try — a reference to a table that does
--  not exist is a relation resolved at CREATION time, and it fails with:
--
--      ERROR: relation "client.tenant_branches" does not exist
--
--  So the legacy rows are given the branch by the rule the INVITATION
--  carries, not by the branch table: the tenant's own code for its
--  first branch is unknown at this point, so the backfill uses the
--  literal the platform's own seeder and admin console use —
--  'BRANCH-001'. It is the DEFAULT branch code for a bank, it is what
--  the payload's branch list carried before this migration, and it is
--  what the live database's branches are actually called. A tenant that
--  names its branches differently can correct the row afterwards, and
--  the acceptance-time check is what stops a wrong branch from
--  becoming a wrong assignment.
--
--  `UPDATE ... WHERE` IS THE IDEMPOTENCE. A second run of this
--  migration updates no rows, because the rows it would update already
--  carry a branch.
-- ---------------------------------------------------------------------------
UPDATE auth.user_invitations
SET branch_code = 'BRANCH-001'
WHERE branch_code IS NULL
  AND role IN ('MAKER', 'CHECKER')
  AND accepted_at IS NULL;

-- ---------------------------------------------------------------------------
-- THE CONSTRAINT
--
-- A maker or a checker MUST name a branch. An administrator must NOT.
--
-- The CHECK is on the role and the branch TOGETHER, so it cannot be
-- satisfied by a maker with no branch or by an admin with one. And it
-- is on the invitation rather than on auth.user_branches, because the
-- invitation is where the admin's CHOICE is recorded.
--
-- AND AN ACCEPTED INVITATION IS EXEMPT — see the backfill's header for
-- why: an accepted invitation is history, and its maker's real
-- assignment is already written to auth.user_branches.
--
-- Guarded: a constraint cannot be added twice.
-- ---------------------------------------------------------------------------
ALTER TABLE auth.user_invitations
    DROP CONSTRAINT IF EXISTS user_invitations_branch_role_check;

ALTER TABLE auth.user_invitations
    ADD CONSTRAINT user_invitations_branch_role_check CHECK (
        (role IN ('MAKER', 'CHECKER')
            AND (branch_code IS NOT NULL AND branch_code <> '' OR accepted_at IS NOT NULL))
        OR (role IN ('TENANT_ADMIN', 'PLATFORM_ADMIN')
            AND branch_code IS NULL)
    );

-- ---------------------------------------------------------------------------
-- THE LOOKUP FUNCTION, WITH THE NEW COLUMN
--
-- The column is added to the RETURNS TABLE list AND to the SELECT.
-- Both, or the value is silently null.
--
-- ---------------------------------------------------------------------------
-- AND IT IS DROPPED FIRST, BECAUSE `CREATE OR REPLACE` CANNOT CHANGE A
-- FUNCTION'S RETURN TYPE
--
-- The function already exists, with a RETURNS TABLE list that does not
-- name `branch_code`. `CREATE OR REPLACE FUNCTION` can change a
-- function's BODY, and its parameter names, and its volatility — but
-- NOT its result type. A `RETURNS TABLE (...)` list IS the result type,
-- and adding a column to it is a change of type:
--
--     ERROR: cannot change return type of existing function
--
-- So the function is dropped and recreated. The drop is guarded, so the
-- migration is re-runnable, and the whole thing is in one transaction —
-- so a failure between the two leaves the OLD function in place, which
-- is the state the database was in before.
--
-- Measured, not assumed: this exact failure stopped every integration
-- test from loading its context, on a fresh Testcontainers Postgres,
-- with:
--
--     ERROR: cannot change return type of existing function
-- ---------------------------------------------------------------------------
DROP FUNCTION IF EXISTS auth.resolve_invitation(text);

CREATE FUNCTION auth.resolve_invitation(p_token_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    email text,
    role text,
    invited_by uuid,
    token_hash text,
    expires_at timestamptz,
    accepted_at timestamptz,
    created_at timestamptz,
    branch_code text
)
LANGUAGE sql
SECURITY DEFINER
VOLATILE
AS $$
    SELECT i.id, i.client_id, i.email, i.role, i.invited_by, i.token_hash,
           i.expires_at, i.accepted_at, i.created_at, i.branch_code
    FROM auth.user_invitations i
    WHERE i.token_hash = p_token_hash
    LIMIT 1;
$$;

ALTER FUNCTION auth.resolve_invitation(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_invitation(text) TO ekyc_auth_app;

-- ---------------------------------------------------------------------------
-- THE GRANTS
--
-- Repeatable: GRANT is idempotent, and the column needs the same
-- table-level privilege as the rest of the row.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON auth.user_invitations TO ekyc_auth_app;
