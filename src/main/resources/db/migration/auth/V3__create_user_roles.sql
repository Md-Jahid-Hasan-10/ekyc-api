-- =====================================================================
--  db/migration/auth/V3__create_user_roles.sql
--
--  WHAT A USER IS ALLOWED TO DO. The roles, and the rows that assign them.
--
--  -------------------------------------------------------------------
--  WHY A SEPARATE TABLE AND NOT A COLUMN ON users
--
--  A user can hold several roles. A bank might make one person both a
--  MAKER (who submits cases) and a CHECKER (who approves them), and
--  the four-eyes rule in task 4.14 depends on those being SEPARATE
--  capabilities — a person who both submits and approves the same case
--  defeats the control entirely.
--
--  A single `role text` column on users cannot express "this person has
--  two roles", so it would force the four-eyes rule to be enforced in
--  application code by comparing two columns on one row — which is
--  exactly the sort of rule that belongs in a row-level check.
--
--  -------------------------------------------------------------------
--  WHY THE TABLE CARRIES ITS OWN client_id
--
--  The tenant boundary must be enforceable WITHOUT a join. If the
--  policy were `user_id IN (SELECT id FROM auth.users WHERE ...)`, then
--  reading a user's roles would read the users table, and the users
--  table's own policy would filter that subquery — which is correct,
--  but it makes every role lookup a two-table query and puts the
--  boundary one join away from the row.
--
--  Carrying client_id directly means the SAME canonical policy works on
--  this table as on every other, unchanged:
--
--    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
--
--  -------------------------------------------------------------------
--  WHY THE FOREIGN KEY DOES NOT CARRY THE TENANT
--
--  `user_id REFERENCES auth.users (id)` is a plain foreign key. It
--  does NOT assert that the user's client_id equals this row's
--  client_id, because a foreign key cannot reference a UNIQUE
--  constraint on a non-primary column across tables.
--
--  That gap is closed by the RLS policy on BOTH tables: a row can only
--  be read or written when its own client_id matches the tenant, and
--  the users row it points at can only be visible to the same tenant.
--  So the cross-tenant pair is unreachable in practice — and, more
--  importantly, unreachable by a request that has no tenant at all,
--  which sees zero rows.
--
--  The alternative — a composite foreign key (client_id, user_id) ->
--  users (client_id, id) — would need a UNIQUE (client_id, id) on
--  users, which is redundant with the primary key and adds a second
--  thing to keep in step. The RLS pair is the platform's existing
--  answer, and it is the answer that does not need the extra index.
-- =====================================================================

CREATE TABLE auth.user_roles (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant. See the header: carried directly so the canonical
    -- policy applies unchanged.
    client_id uuid NOT NULL,

    -- The user this role is assigned to.
    user_id uuid NOT NULL REFERENCES auth.users (id) ON DELETE CASCADE,

    -- MAKER | CHECKER | TENANT_ADMIN | PLATFORM_ADMIN.
    --
    -- CHECKED IN THE DATABASE, NOT ONLY IN JAVA. A role that is not one
    -- of the four is a role no code path knows how to evaluate, so it
    -- would sit in the table granting nothing while looking like a
    -- grant. A CHECK constraint makes that state unreachable.
    role text NOT NULL CHECK (role IN (
        'MAKER', 'CHECKER', 'TENANT_ADMIN', 'PLATFORM_ADMIN'
    )),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One role once per user. The same role assigned twice would make
    -- "does this user have CHECKER" ambiguous in a way that depends on
    -- which row a query happened to read.
    UNIQUE (user_id, role)
);

-- The lookup path: "what roles does this user hold?" and, just as
-- important, "which users hold CHECKER?" — the second is the
-- four-eyes check.
CREATE INDEX idx_user_roles_client_user ON auth.user_roles (client_id, user_id);
CREATE INDEX idx_user_roles_client_role ON auth.user_roles (client_id, role);

ALTER TABLE auth.user_roles ENABLE ROW LEVEL SECURITY;
ALTER TABLE auth.user_roles FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses.
--
-- USING covers READS. A write needs WITH CHECK, and without it a row
-- can be INSERTed with somebody else's client_id: the USING clause is
-- not consulted for the new row, only for the rows the statement reads.
-- The row would then be invisible to its own tenant (its client_id
-- does not match theirs) and visible to nobody else either — an
-- orphaned row, and a way to write data you cannot read back.
CREATE POLICY tenant_isolation ON auth.user_roles
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON auth.user_roles TO ekyc_auth_app;
