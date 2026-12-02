-- =====================================================================
--  db/migration/client/V1__create_clients.sql
--
--  THE TENANT. The bank that bought the product.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS HERE, AND WHY IT IS EARLIER THAN THE SPEC SAYS
--
--  Task 4.13 owns the client schema and lists eight tables. This file
--  creates the FIRST of them, and it is not the first thing task 4.5
--  needs, because the API key lookup needs BOTH the client and its
--  environment — a key resolves to a client, and a client carries the
--  environment that decides which data the key may reach.
--
--  So the ordering constraint is real: 4.5 (the API key filter) cannot
--  be written, let alone tested, without these two tables. Rather than
--  leave 4.5 blocked on 4.13, the two tables it depends on are created
--  here. The remaining six tables of 4.13 land in the files that follow.
--
--  This is not a reordering of the whole stage — it is the minimum set
--  that makes the authentication path runnable, and pulling it forward
--  is what lets 4.5 be delivered and VERIFIED rather than written
--  against a table that does not exist.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43): without FORCE, the table's
--  OWNER bypasses its own policy — and the owner is the role the
--  migrations run as, which in a deployment is often the role the
--  APPLICATION connects as. ENABLE alone would mean the application
--  role is the one role that can see everything.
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

CREATE TABLE client.clients (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name text NOT NULL,

    -- Which environment this client lives in.
    --
    -- The value set is contract: SANDBOX | PRODUCTION, matching the
    -- Environment enum in the contracts jar. It is stored as text
    -- rather than as the enum's ordinal, because an enum's ordinal is
    -- an implementation detail of the Java declaration and reordering
    -- that declaration would silently rewrite every stored row.
    environment text NOT NULL CHECK (environment IN ('SANDBOX', 'PRODUCTION')),

    -- ACTIVE | SUSPENDED.
    --
    -- A suspended client can still AUTHENTICATE (its keys still
    -- resolve) but every business operation is refused. That
    -- distinction matters: a suspended tenant's key should not
    -- silently start returning "invalid credentials", because the
    -- bank then thinks it has the wrong key and goes looking for the
    -- wrong problem.
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'SUSPENDED')),

    contact_email text,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- The environment is the query every key lookup makes first — a key
-- resolves to a client, and the client's environment decides whether
-- the key may be used against the data the service is serving.
CREATE INDEX idx_clients_environment ON client.clients (environment);

ALTER TABLE client.clients ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.clients FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON client.clients
    USING (id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.clients TO ekyc_client_app;
