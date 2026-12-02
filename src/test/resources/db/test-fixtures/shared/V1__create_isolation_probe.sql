-- =====================================================================
--  db/migration/shared/V1__create_isolation_probe.sql  —  task 3.5
--
--  THE TENANT ISOLATION PROBE.
--
--  This table exists for one reason: to be the thing the RLS policy is
--  proven against. Every other table in the platform will carry the
--  same policy, but by the time the platform's real tables exist there
--  is a lot of code between the policy and the proof. This table is
--  close to nothing, so a failure here cannot be blamed on anything
--  else.
--
--  WHY THE POLICY IS IN THIS FILE AND NOT A CENTRAL ONE
--
--  Because a policy written in a central file and a table written in a
--  migration can drift apart. The table gets created, the policy file
--  gets forgotten, and the result is a table that returns EVERY
--  tenant's rows to anyone holding the module's role — with no error,
--  no warning, and no test that fails.
--
--  In the same migration, the table and its policy apply in one
--  transaction, or not at all. See decision D43 and MASTER.md's rule 5
--  ("RLS policies live in the owning migration").
--
--  WHY FORCE ROW LEVEL SECURITY
--
--  Without FORCE, the table's OWNER bypasses its own policy. And the
--  owner is not some theoretical role — it is the role the migrations
--  run as, and in a deployment where the app connects as the owner,
--  it is the role the APPLICATION connects as. ENABLE alone would
--  mean: the role the application uses is the one role that can see
--  everything.
--
--  WHY NULLIF(current_setting('app.client_id', true), '')
--
--  Three cases, and the expression has to handle all of them:
--
--    - the setting IS set   -> 'abc-123'::uuid -> matches the tenant's rows
--    - the setting is ''     -> NULLIF -> NULL -> matches nothing
--    - the setting is unset  -> current_setting(..., true) returns NULL
--                             -> NULLIF(NULL, '') -> NULL -> matches nothing
--
--  The last two are the FAIL-CLOSED cases, and they are the point. A
--  session with no tenant context sees ZERO rows. Not every row, and
--  not an error — zero rows. The difference between "no tenant set"
--  and "tenant not found" is invisible from the application's side,
--  and that is exactly what makes fail-closed the right default.
--
--  The `true` in current_setting is the "missing_ok" argument: it
--  means "return NULL if the setting is not set" instead of raising
--  an error. Without it, a session that never set the setting would
--  throw instead of returning nothing.
-- =====================================================================

CREATE TABLE isolation_probe (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id uuid NOT NULL,
    label text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

-- The policy, in the same migration as the table. This is the rule.
ALTER TABLE isolation_probe ENABLE ROW LEVEL SECURITY;
ALTER TABLE isolation_probe FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON isolation_probe
    USING (tenant_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The grant goes here, next to the CREATE TABLE, for the same reason
-- the policy does: a grant in a central file would name a table that
-- does not exist when the central file runs.
--
-- The probe lives in `shared` because it is a TEST fixture used by
-- several schemas' isolation tests, and `shared` is the one schema
-- both deployables can reach. The role that owns it is
-- ekyc_shared_owner (decision D39) — a non-superuser role, so the
-- FORCE above actually bites.
GRANT SELECT, INSERT, UPDATE, DELETE ON isolation_probe TO ekyc_shared_app;
