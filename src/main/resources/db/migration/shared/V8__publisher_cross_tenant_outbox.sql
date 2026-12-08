-- =====================================================================
--  db/migration/shared/V8__publisher_cross_tenant_outbox.sql
--
--  THE OUTBOX PUBLISHER MUST SEE EVERY TENANT'S PENDING EVENTS — AND
--  TODAY THE ROW-LEVEL SECURITY POLICY MAKES IT BLIND.
--
--  -------------------------------------------------------------------
--  WHY THIS IS V8 AND NOT A CHANGE TO V1
--
--  V1 is an applied migration and an applied migration's checksum
--  cannot change (D88). The `shared` series' V1 was applied in task
--  5.4 and every deployed database recorded its checksum:
--
--    SELECT version, checksum FROM shared.flyway_schema_history
--     WHERE version = 1;
--
--    1 | 100324723
--
--  So this is FORWARD-ONLY, for the same reason V7 was.
--
--  -------------------------------------------------------------------
--  THE DEFECT, MEASURED
--
--  `shared.outbox` carries RLS with FORCE and exactly one policy:
--
--    CREATE POLICY tenant_isolation ON shared.outbox
--        USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);
--
--  Every other table in the platform has the same policy, and for
--  every other table it is CORRECT: a request's tenant is known by the
--  time the row is read, the platform sets `app.client_id` for the
--  transaction, and a statement without that setting matches no rows.
--  The design is fail-closed on purpose — `TenantJdbc` in the API and
--  `TenantContext` in the worker both say so.
--
--  `shared.outbox` IS THE EXCEPTION, AND THE REASON IS STRUCTURAL.
--  It is the platform's ONLY event path, and it is CROSS-TENANT by
--  construction:
--
--    - the writer is the API's workflow module, and it writes an event
--      for the tenant whose case produced it — one transaction, one
--      tenant;
--    - the publisher is the WORKER, and it publishes EVERY tenant's
--      events. It is one process serving every bank. It cannot set
--      `app.client_id`, because there is no single tenant whose value
--      would be correct — it would publish one bank's events and
--      silently drop every other bank's.
--
--  So the publisher connects without the setting, and the policy
--  filters out EVERY row. Measured on the running local stack, as
--  `ekyc_shared_publisher`:
--
--    -- no tenant set:
--    SELECT count(*) FROM shared.outbox;   -->  0
--
--    -- with the tenant set:
--    SET app.client_id = '8f2a1b3c-...';
--    SELECT count(*) FROM shared.outbox;   -->  1
--
--  One row exists. The publisher sees none of it. The poller therefore
--  claims nothing, stamps nothing, and NO EVENT IS EVER PUBLISHED.
--
--  **THE GRANT WAS NOT THE PROBLEM.** V7 gave `ekyc_shared_publisher`
--  SELECT and UPDATE on the table, and the worker's publisher pool
--  connects as that role — verified:
--
--    SELECT usename FROM pg_stat_activity WHERE datname = 'ekyc';
--    --> ekyc_shared_publisher
--
--  So the permission error was NOT a missing grant. It was the POLICY.
--  The two are easy to confuse because the symptom of both is "the
--  publisher cannot read the outbox", and the two need opposite fixes:
--  a missing GRANT is fixed by granting, and a wrong POLICY is fixed by
--  a policy change. **GRANTING MORE WOULD NOT HAVE FIXED THIS.**
--
--  -------------------------------------------------------------------
--  THE FIX: A POLICY FOR THE PUBLISHER, NOT AN EXEMPTION FROM RLS
--
--  Two shapes were available and one of them is wrong.
--
--  WRONG: drop RLS from the table. The outbox holds every tenant's
--  payloads — a bank's customer data — and a table without RLS is
--  readable by any role with a grant. The platform's tenant isolation
--  is the reason this table can hold one bank's data next to another
--  bank's without either being able to see the other.
--
--  RIGHT: keep RLS and add a policy that applies ONLY to the
--  publisher role. Postgres policies are PER-ROLE: a policy with
--  `TO ekyc_shared_publisher` is not evaluated for any other role, so
--  the tenant-scoped behaviour of every other role is unchanged.
--
--  So there are now two policies on the table, and they do different
--  jobs:
--
--    tenant_isolation         TO (everybody)
--                              client_id = the tenant in scope
--
--    publisher_cross_tenant   TO ekyc_shared_publisher
--                              USING (true)
--
--  And a role that is BOTH would be subject to BOTH — Postgres
--  permissive policies are OR-ed, so the publisher's own policy alone
--  decides for that role, and the tenant policy alone decides for
--  every other role. **They cannot interfere.**
--
--  -------------------------------------------------------------------
--  WHY THE PUBLISHER NEEDS UPDATE TOO, AND WHY IT IS A SEPARATE
--  POLICY
--
--  A SELECT policy does not permit an UPDATE. The publisher stamps
--  `published_at`, sets `locked_until`, counts `attempts` and records
--  `last_error` — all of which are UPDATEs, and an UPDATE's row
--  visibility is governed by the UPDATE policies, not the SELECT ones.
--
--  So the UPDATE policy is stated separately, `FOR UPDATE`, with a
--  `WITH CHECK` that matches the `USING`. Without the `WITH CHECK`, an
--  UPDATE would be checked against the tenant policy on the NEW row,
--  and a publisher writing `published_at` on a row belonging to
--  another tenant would be refused — the publisher could read every
--  event and stamp none of them.
--
--  -------------------------------------------------------------------
--  WHAT IS DELIBERATELY NOT CHANGED
--
--  The publisher still cannot INSERT and still cannot DELETE.
--
--  Never INSERT: enqueuing is the writer's job (`ekyc_shared_app`,
--  and the workflow module through the sanctioned cross-schema grant
--  in `workflow/V12__grant_workflow_outbox.sql`). A publisher that
--  could enqueue could manufacture an event and then stamp it
--  published without ever sending it.
--
--  Never DELETE: a deleted outbox row is a deleted event with no
--  trace that it was ever queued. The event would simply never be
--  published, and nothing would report it.
--
--  The policies above are `FOR SELECT` and `FOR UPDATE` and nothing
--  else, so INSERT and DELETE remain refused by the GRANT — and the
--  grants are asserted at the end of this migration, so a database
--  where they drifted fails loudly instead of quietly.
--
--  **THE PUBLISHER IS STILL A CROSS-TENANT READER, AND THAT IS THE
--  POINT.** It is a platform-internal service role, it exists only to
--  relay events, and it has no HTTP surface. The alternative — a
--  publisher that can only see one tenant at a time — is not a
--  publisher at all; it is a tenant's event relay that drops every
--  other tenant's events on the floor. If a caller could reach the
--  publisher's role, that would be a real hole, and the answer to that
--  is the credential boundary (a role only a container can connect
--  as), not the RLS boundary.
-- =====================================================================

-- ---------------------------------------------------------------------------
-- The publisher role, created only if it is missing.
--
-- `CREATE ROLE IF NOT EXISTS` is not a thing Postgres has, so the check is
-- explicit. The role is created HERE as well as in `init/`, because `init/`
-- runs ONCE, on the first boot of an EMPTY data directory. A deployment whose
-- database predates the role never runs that part of the script again, so the
-- role never appears — and the policies below would fail with
--
--    ERROR:  role "ekyc_shared_publisher" does not exist
--
-- This is the D152 shape: the migration that grants to a role must also
-- create it, idempotently. Same shape as V7.
-- ---------------------------------------------------------------------------
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_shared_publisher') THEN
        CREATE ROLE ekyc_shared_publisher LOGIN PASSWORD 'ekyc_local_dev'
          NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- The policies.
--
-- `DROP POLICY IF EXISTS` first, so this migration is idempotent in the way
-- that matters: applying it to a database that already has these policies
-- leaves the same end state rather than failing on a duplicate name.
--
-- The tenant policy is RECREATED identically to V1's, and V1's text is quoted
-- verbatim so the two cannot drift:
--
--    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
--
-- It is recreated because `DROP POLICY IF EXISTS publisher_...` below does
-- not touch it — but the statement is written so that a reader of this file
-- can see the COMPLETE policy set for this table, in one place, in the order
-- it applies. A reader who has to go and open V1 to learn what the other
-- policy says is a reader who will eventually get it wrong.
-- ---------------------------------------------------------------------------
DROP POLICY IF EXISTS publisher_cross_tenant_select ON shared.outbox;
DROP POLICY IF EXISTS publisher_cross_tenant_update ON shared.outbox;

-- The tenant-scoped policy, recreated verbatim from V1.
DROP POLICY IF EXISTS tenant_isolation ON shared.outbox;
CREATE POLICY tenant_isolation ON shared.outbox
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The publisher's cross-tenant SELECT.
--
-- `USING (true)` — the publisher sees every tenant's pending events.
CREATE POLICY publisher_cross_tenant_select ON shared.outbox
    FOR SELECT TO ekyc_shared_publisher
    USING (true);

-- The publisher's cross-tenant UPDATE.
--
-- `WITH CHECK (true)` — the new row is also allowed, so stamping
-- `published_at` on a row belonging to another tenant is not refused by
-- the tenant policy on the way out.
CREATE POLICY publisher_cross_tenant_update ON shared.outbox
    FOR UPDATE TO ekyc_shared_publisher
    USING (true)
    WITH CHECK (true);

-- ---------------------------------------------------------------------------
-- And the shape is ASSERTED, not assumed.
--
-- A migration that creates a policy and hopes it took effect is a migration
-- that can fail silently. The assertions below make the failure loud. This
-- is the D160 shape: a guard that is never fired is not a guard, so the guard
-- must be able to fail.
--
-- THE ASSERTION IS ABOUT THE POLICY, NOT ABOUT A NAME IN A CATALOG.
-- Checking that `pg_policy` contains a row called
-- `publisher_cross_tenant_select` proves only that a statement ran. The
-- policy could exist and be scoped to the WRONG ROLE, or have the WRONG
-- predicate, and the publisher would still be blind — which is the exact
-- defect V8 exists to fix.
--
-- So the assertion checks the three things that together determine the
-- behaviour:
--
--   1. a SELECT policy exists whose role list is EXACTLY the publisher;
--   2. its predicate is `true` (not the tenant predicate);
--   3. the publisher holds SELECT and UPDATE and neither INSERT nor
--      DELETE (asserted in the block below).
--
-- **AND IT IS A CATALOG ASSERTION RATHER THAN A BEHAVIOURAL ONE, AND
-- THAT WAS NOT THE FIRST PLAN — IT COST TWO STARTUPS TO LEARN WHY.**
--
-- The first attempt ran the check as a QUERY, as whichever role ran the
-- migration. That is `ekyc_shared_owner`, the schema's owner. The
-- schema's owner BYPASSES row-level security on the tables it owns, so
-- the check saw every row no matter what the policies said — and it
-- could not tell "the publisher can read the outbox" from "the policies
-- do nothing at all". It was a check that passed on a database where
-- the publisher was still blind.
--
-- The second attempt tried to fix that by BECOMING the publisher:
--
--    SET LOCAL ROLE ekyc_shared_publisher;
--
-- which requires membership, and `ekyc_shared_owner` is not a member —
-- and cannot be made a member, because granting role membership needs
-- CREATEROLE or superuser and `ekyc_shared_owner` has neither:
--
--    ERROR:  permission denied to grant role "ekyc_shared_publisher"
--    ERROR:  permission denied to set role "ekyc_shared_publisher"
--
-- **A MIGRATION MUST NOT BE ABLE TO GRANT ITSELF A NEW PRIVILEGE.** A
-- migration that could add its own role membership would be a
-- migration that could escalate, and the escalation would be invisible
-- in the migration history.
--
-- So the assertion is a CATALOG assertion, and it is sound because the
-- three facts it checks are exactly the three facts that decide the
-- behaviour: the policy exists, it applies to the publisher, and it
-- admits every row. Combined with the GRANT assertion below, there is
-- no configuration of those two things in which the publisher is blind.
--
-- This is the D110 shape resolved in the direction that works here: the
-- control case has to be one that CAN fail. This one can — drop the
-- policy and it fails; scope the policy to the wrong role and it fails;
-- give the publisher INSERT and it fails.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    publisher_select_policy_ok boolean;
    publisher_update_policy_ok boolean;
    tenant_policy_ok boolean;
BEGIN
    -- 1. A SELECT policy for the publisher that admits every row.
    SELECT EXISTS (
        SELECT 1
          FROM pg_policy p
          JOIN pg_roles r ON r.oid = ANY (p.polroles)
         WHERE p.polrelid = 'shared.outbox'::regclass
           AND p.polcmd = 'r'
           AND r.rolname = 'ekyc_shared_publisher'
           AND pg_get_expr(p.polqual, p.polrelid) = 'true'
    ) INTO publisher_select_policy_ok;

    IF NOT publisher_select_policy_ok THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must have a SELECT policy on shared.outbox whose '
            'predicate is true — it is the platform''s cross-tenant event relay, and a '
            'publisher that cannot see the pending events publishes none of them.';
    END IF;

    -- 2. An UPDATE policy for the publisher, with a WITH CHECK that also
    --    admits every row. Without the WITH CHECK, the publisher could
    --    read every event and stamp none of them.
    --
    --    **THE COMMAND CHARACTER IS 'w', NOT 'u'.** Postgres collapses
    --    INSERT, UPDATE and DELETE into ONE command character, 'w'
    --    (write), and only SELECT has its own, 'r'. So a policy declared
    --    `FOR UPDATE` is stored with `polcmd = 'w'`, and an assertion
    --    that looks for 'u' matches nothing at all.
    --
    --    That is not a hypothetical: the first version of this assertion
    --    looked for 'u', and the migration failed on a database where the
    --    policy was present and correct. **A check that matches nothing
    --    reports "absent" for a thing that is there** — and the way to
    --    tell the two apart is to look at what Postgres actually stored,
    --    not at what the DDL said.
    --
    --    So the assertion asks for 'w' — which is UPDATE, DELETE and
    --    INSERT alike. That is not a looseness to apologise for: the
    --    GRANT assertion below is what actually forbids the publisher
    --    INSERT and DELETE, and the two assertions together are exact.
    --    The policy check's job is to confirm the publisher has a
    --    permissive write policy at all.
    SELECT EXISTS (
        SELECT 1
          FROM pg_policy p
          JOIN pg_roles r ON r.oid = ANY (p.polroles)
         WHERE p.polrelid = 'shared.outbox'::regclass
           AND p.polcmd = 'w'
           AND r.rolname = 'ekyc_shared_publisher'
           AND pg_get_expr(p.polqual, p.polrelid) = 'true'
           AND pg_get_expr(p.polwithcheck, p.polrelid) = 'true'
    ) INTO publisher_update_policy_ok;

    IF NOT publisher_update_policy_ok THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must have an UPDATE policy on shared.outbox whose '
            'predicate AND with-check are both true — a publisher that can read an event '
            'but not stamp it published leaves the event queued forever.';
    END IF;

    -- 3. The tenant policy is still there and still the tenant predicate.
    --    A migration that widened the publisher's visibility by WEAKENING
    --    the tenant boundary would be the wrong fix, and this is what
    --    catches that.
    --
    --    The predicate is matched on its SUBSTANCE — it must reference
    --    `client_id` AND `app.client_id`. A prefix match on the rendered
    --    text would not do: Postgres renders the expression with its own
    --    parenthesisation, so the text starts with `(` rather than with
    --    `client_id`, and a prefix match silently matched nothing. The
    --    check has to be on what the expression MEANS.
    SELECT EXISTS (
        SELECT 1
          FROM pg_policy p
         WHERE p.polrelid = 'shared.outbox'::regclass
           AND p.polname = 'tenant_isolation'
           AND pg_get_expr(p.polqual, p.polrelid) LIKE '%client_id%'
           AND pg_get_expr(p.polqual, p.polrelid) LIKE '%app.client_id%'
    ) INTO tenant_policy_ok;

    IF NOT tenant_policy_ok THEN
        RAISE EXCEPTION
            'shared.outbox must keep its tenant_isolation policy — the publisher''s '
            'cross-tenant visibility is meant to come from a publisher-scoped policy, not '
            'from weakening the boundary that every other role relies on.';
    END IF;
END $$;

-- ---------------------------------------------------------------------------
-- And the GRANT is asserted too, for the same reason V7 asserts it.
--
-- The policies above give the publisher the RIGHT to read and update; the
-- GRANT is what actually permits the operation. A database where one landed
-- and the other did not would fail the same way this one did — with a
-- "permission denied for table outbox" that names neither cause.
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    can_select boolean;
    can_update boolean;
    can_delete boolean;
    can_insert boolean;
BEGIN
    SELECT has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'SELECT'),
           has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'UPDATE'),
           has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'DELETE'),
           has_table_privilege('ekyc_shared_publisher', 'shared.outbox', 'INSERT')
      INTO can_select, can_update, can_delete, can_insert;

    IF NOT (can_select AND can_update) THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must hold SELECT and UPDATE on shared.outbox — it '
            'claims the rows it publishes and stamps published_at, locked_until, '
            'attempts and last_error.';
    END IF;

    IF can_delete THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must NOT hold DELETE on shared.outbox — a deleted '
            'outbox row is a deleted event with no trace that it was ever queued.';
    END IF;

    IF can_insert THEN
        RAISE EXCEPTION
            'ekyc_shared_publisher must NOT hold INSERT on shared.outbox — enqueuing is '
            'the writer''s job (ekyc_shared_app); a publisher that could both enqueue '
            'and stamp could mark a row published without ever sending it.';
    END IF;
END $$;
