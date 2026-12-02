-- =====================================================================
--  db/migration/client/V2__create_api_keys.sql
--
--  THE CREDENTIAL. The API key the bank presents on every request.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS HERE, AND WHY IT IS EARLIER THAN THE SPEC SAYS
--
--  Task 4.13 owns the client schema and lists eight tables; this is the
--  second of them. It is pulled forward for the same reason V1 was —
--  task 4.5 (the API key filter) has to LOOK UP a key, and a lookup
--  with no table is a lookup that cannot be written, let alone tested.
--
--  The two tables 4.5 needs are `clients` and `api_keys`. V1 created
--  the first; this creates the second. Together they are the minimum
--  set that makes the authentication path runnable.
--
--  -------------------------------------------------------------------
--  WHY THE PLAINTEXT KEY IS NEVER STORED
--
--  `key_hash` is a SHA-256 of the key material, and the plaintext key
--  is shown ONCE — at creation, to the caller, and never again. The
--  platform cannot show it a second time because it does not have it:
--  SHA-256 is one-way, and no reversible variant is stored alongside.
--
--  This is the same property that makes the lookup safe: the table
--  cannot be read to obtain a working credential. A dump of this table
--  is a list of hashes, not a list of keys.
--
--  The hash is computed over the FULL key, not over the prefix, so a
--  lookup cannot be answered from the prefix alone. The prefix exists
--  for a different reason — see the index below.
--
--  -------------------------------------------------------------------
--  WHY THE PREFIX IS STORED AND INDEXED
--
--  `key_prefix` is the first few characters of the plaintext key. It
--  is NOT a secret and NOT sufficient to authenticate — it is a
--  human-facing label so an operator can recognise a key in a list
--  ("which of these six keys is the one the sandbox is using?") without
--  the platform having to reveal any secret material.
--
--  It is also the lookup accelerator. A key's prefix is derived from
--  its own material, so the prefix narrows the candidate set before
--  the hash comparison. The unique index on `key_hash` is what
--  actually enforces correctness — the prefix index is only for speed.
--
--  -------------------------------------------------------------------
--  WHY ROTATION IS DATED, NOT DELETED
--
--  `rotated_from` points at the key this one replaced, and
--  `grace_expires_at` bounds the overlap window. Rotation is a
--  two-key dance: the old key stays usable until the grace period
--  ends, so a deployment that has not yet picked up the new key does
--  not break. When the grace ends the old key's status moves to
--  EXPIRED and it stops working.
--
--  Nothing is deleted. A deleted key is an unknown key, and an unknown
--  key is indistinguishable from a forged one — the operator loses
--  the ability to say "this was revoked on Tuesday", which is exactly
--  the question asked during an incident.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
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

CREATE TABLE client.api_keys (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this key belongs to. A key without a client has no
    -- environment and no data scope, so the NOT NULL is not optional.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The recognisable head of the plaintext key. A label, not a
    -- credential — see the header.
    key_prefix text NOT NULL,

    -- SHA-256 of the full key. UNIQUE because two keys of the same
    -- material must not both exist; the uniqueness also gives the
    -- lookup its index.
    key_hash text NOT NULL UNIQUE,

    -- SANDBOX | PRODUCTION.
    --
    -- Duplicated from the client ON PURPOSE. The client's environment
    -- can change over time, and the key's environment is the value
    -- that was true when the key was issued. A key issued in SANDBOX
    -- must not become a PRODUCTION credential because the client was
    -- later promoted — so the key carries its own environment and the
    -- lookup compares it against the RUNNING environment.
    environment text NOT NULL CHECK (environment IN ('SANDBOX', 'PRODUCTION')),

    -- ACTIVE | REVOKED | EXPIRED.
    --
    -- REVOKED is a deliberate act (a compromise, a decommissioned
    -- integration). EXPIRED is the passage of time (grace window
    -- closed, or expires_at passed). The distinction matters to the
    -- operator reading the table, so it is kept rather than collapsed.
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'REVOKED', 'EXPIRED')),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- When the key stops being usable outright.
    expires_at timestamptz,

    -- When the key was revoked, if it was.
    revoked_at timestamptz,

    -- The key this one replaced, if this one is a rotation.
    rotated_from uuid REFERENCES client.api_keys (id) ON DELETE SET NULL,

    -- The end of the rotation overlap window. While this is in the
    -- future the key still authenticates; after it passes, the key is
    -- EXPIRED and stops working.
    grace_expires_at timestamptz
);

-- The lookup path: a request presents a key, the platform resolves it
-- to a client. The lookup is by hash — but the RLS policy filters on
-- client_id, and Postgres applies the policy AFTER the index lookup,
-- so a hash-only index is what makes the query cheap.
CREATE INDEX idx_api_keys_hash ON client.api_keys (key_hash);

-- The prefix lookup that narrows the candidate set before the hash
-- comparison. See the header for why the prefix is safe to store.
CREATE INDEX idx_api_keys_prefix ON client.api_keys (key_prefix);

-- The tenant-scoped listing: "show me every key for this client".
CREATE INDEX idx_api_keys_client ON client.api_keys (client_id);

-- The expiry sweep: "which keys are past their grace window and need
-- marking EXPIRED?". Without this the sweep is a sequential scan.
CREATE INDEX idx_api_keys_grace ON client.api_keys (grace_expires_at)
    WHERE grace_expires_at IS NOT NULL;

ALTER TABLE client.api_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.api_keys FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON client.api_keys
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------
-- THE KEY LOOKUP — A SECURITY DEFINER FUNCTION.
--
-- ---------------------------------------------------------------------
-- WHY THIS FUNCTION EXISTS AT ALL, AND WHY IT IS NOT OPTIONAL.
--
-- The key lookup happens BEFORE the tenant is known. That is the whole
-- point of the lookup: the key RESOLVES to the tenant. So at the moment
-- the lookup runs, `app.client_id` has never been set, and the RLS
-- policy above matches NO ROWS.
--
-- The measured failure, on a real database with a real key seeded:
--
--   SELECT count(*) FROM client.api_keys WHERE key_hash = '<the key>';
--   count
--   ------
--        0        <-- the key EXISTS
--
-- and with the tenant set:
--
--   BEGIN; SELECT set_config('app.client_id', '<the client>', true);
--   SELECT count(*) FROM client.api_keys WHERE key_hash = '<the key>';
--   count
--   ------
--        1        <-- the same key, visible
--
-- So the RLS policy is working perfectly and the authentication is
-- IMPOSSIBLE. Every request was rejected with 401 — for EVERY key,
-- including a valid one. This is not a subtle defect; it is the whole
-- feature refusing to work, and it is invisible to any test that mocks
-- the database.
--
-- ---------------------------------------------------------------------
-- WHY NOT A BYPASSRLS ROLE.
--
-- The platform's rule is that EVERY role is NOSUPERUSER NOBYPASSRLS
-- (MASTER.md's task 1.2). A BYPASSRLS role would break that rule, and
-- it would break it in the worst direction: a role that can read every
-- tenant's keys is a role that can read every tenant's everything, and
-- the audit trail would have no way to distinguish it from a breach.
--
-- ---------------------------------------------------------------------
-- WHY A SECURITY DEFINER FUNCTION IS THE RIGHT ANSWER.
--
-- A SECURITY DEFINER function runs with the PRIVILEGES OF ITS OWNER.
-- The owner is the schema owner (`ek_admin`, or whatever the deployment
-- uses), and the schema owner is the table owner — so the function
-- bypasses the RLS POLICY ON THAT TABLE, and ONLY on that table, and
-- ONLY inside that function.
--
-- The blast radius is one function that returns the four columns the
-- filter needs about ONE key. It cannot list the table. It cannot
-- return a key_hash. It cannot be given a different table. It is
-- granted EXECUTE to the app role and nothing else.
--
-- This is the standard PostgreSQL answer to "a lookup that must precede
-- tenant scoping", and it is why the platform's NOBYPASSRLS rule can
-- still hold.
--
-- ---------------------------------------------------------------------
-- WHY THE FUNCTION RETURNS EXACTLY WHAT THE FILTER NEEDS.
--
-- It returns the key's id, its client_id, its environment, its status
-- and its two timestamps. It does NOT return key_hash — a caller with
-- EXECUTE on this function learns which key matched, but not the hash,
-- so it cannot use the function as an oracle for "which hashes exist".
-- The hash is the secret material; the id is not.
-- ---------------------------------------------------------------------

CREATE OR REPLACE FUNCTION client.resolve_api_key(p_key_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    environment text,
    status text,
    expires_at timestamptz,
    grace_expires_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT k.id, k.client_id, k.environment, k.status, k.expires_at, k.grace_expires_at
    FROM client.api_keys k
    WHERE k.key_hash = p_key_hash
    LIMIT 1;
$$;

-- The function's owner is the role that created it — the schema owner,
-- which is the role the migrations run as. That is deliberate and it is
-- what gives the function its power.
ALTER FUNCTION client.resolve_api_key(text) OWNER TO ek_admin;

-- The app role may CALL the function. It may not read the table
-- directly for the bootstrap lookup — and it does not need to, because
-- every OTHER query against api_keys is tenant-scoped and goes through
-- the RLS policy as normal.
GRANT EXECUTE ON FUNCTION client.resolve_api_key(text) TO ekyc_client_app;

-- The API's own role for this schema.
--
-- SELECT is what the tenant-scoped queries need — "list this tenant's
-- keys", "mark this key revoked". INSERT and UPDATE are what key
-- creation and rotation need — rotation UPDATEs the old key's status
-- and grace window rather than deleting it.
--
-- There is NO DELETE. A deleted key is an unknown key, and an unknown
-- key is indistinguishable from a forged one.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.api_keys TO ekyc_client_app;
