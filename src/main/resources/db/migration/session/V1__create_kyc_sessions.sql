-- =====================================================================
--  db/migration/session/V1__create_kyc_sessions.sql
--
--  THE CUSTOMER'S JOURNEY. One row per KYC session.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS HERE, AND WHY IT IS EARLIER THAN THE SPEC SAYS
--
--  Task 8.14 owns the session schema and lists six tables. This file
--  creates the FIRST of them, and it is not the first thing task 4.6
--  needs, because the JWT filter's customer-session rule is:
--
--    "a session token whose session is COMPLETED, EXPIRED or ABANDONED
--     is rejected (scenario #5)"
--
--  Checking a session's status requires the session. A token that
--  resolves to no session row cannot be checked, so the rule cannot be
--  enforced — and the rule is a security rule, not a business one.
--
--  Rather than leave 4.6 blocked on 8.14, the table it depends on is
--  created here. The remaining five tables of 8.14 land in the files
--  that follow.
--
--  This table is a REDUCED version of task 8.14's shape: the columns
--  the JWT filter and the RLS policy need, and the columns the session
--  lifecycle is defined in terms of. The customer-contact columns
--  (email ciphertext, phone) and the step-engine columns
--  (current_step, current_step_index) are added by task 8.14's own
--  migration when that task lands — this file creates the table so
--  4.6 is deliverable, and 8.14 completes it.
--
--  -------------------------------------------------------------------
--  WHY THE SESSION TOKEN IS STORED HASHED
--
--  The session token is a bearer credential: whoever holds it can act
--  as the customer. It is generated as a high-entropy random value,
--  returned ONCE, and stored HASHED — so a dump of this table is not a
--  list of live customer sessions.
--
--  The column is named session_token_hash for the same reason the API
--  key's column is named key_hash: the name says what the column
--  holds, so nobody later adds a plaintext column beside it.
--
--  -------------------------------------------------------------------
--  WHY THE STATUS IS TEXT AND NOT AN ENUM
--
--  The value set is contract: IN_PROGRESS | FAILED | ABANDONED |
--  PENDING_MAKER | PENDING_CHECKER | ACCEPTED | REJECTED. It is
--  stored as text rather than as the enum's ordinal, because an
--  enum's ordinal is an implementation detail of the Java declaration
--  and reordering that declaration would silently rewrite every
--  stored row.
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

CREATE TABLE session.kyc_sessions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this session belongs to.
    client_id uuid NOT NULL,

    -- The bank's identifier for the customer. Unique per tenant while the
    -- session is in progress — see the partial unique index below.
    customer_reference text NOT NULL,

    -- IN_PROGRESS | FAILED | ABANDONED | PENDING_MAKER | PENDING_CHECKER |
    -- ACCEPTED | REJECTED.
    --
    -- The session status is the AUTHORITY on whether the session token
    -- still works. A token whose session has left IN_PROGRESS is refused,
    -- which is what makes a completed or abandoned session's token dead
    -- immediately rather than at the token's own expiry.
    status text NOT NULL CHECK (status IN (
            'IN_PROGRESS', 'FAILED', 'ABANDONED', 'PENDING_MAKER',
            'PENDING_CHECKER', 'ACCEPTED', 'REJECTED')),

    -- The SHA-256 of the session token. NEVER the token itself.
    session_token_hash text NOT NULL UNIQUE,

    -- The session's hard expiry. A session past this point is EXPIRED
    -- regardless of its status.
    expires_at timestamptz NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- The token lookup: "which session does this token belong to?".
CREATE INDEX idx_kyc_sessions_token_hash ON session.kyc_sessions (session_token_hash);

-- The tenant-scoped listing: "show me this tenant's sessions".
CREATE INDEX idx_kyc_sessions_client ON session.kyc_sessions (client_id, created_at DESC);

-- ONE ACTIVE SESSION PER CUSTOMER REFERENCE, PER TENANT.
--
-- This is a PARTIAL unique index, and the WHERE clause is the whole
-- point: only IN_PROGRESS sessions are constrained. A tenant's customer
-- may legitimately have several finished sessions over time — the
-- constraint is "one journey in flight at a time", not "one session
-- ever".
--
-- Task 8.6 owns the uniqueness CHECK in the service layer; this index
-- is the database's half of the same rule, and it is what makes a
-- concurrent double-create impossible rather than merely unlikely.
CREATE UNIQUE INDEX idx_kyc_sessions_active_customer
    ON session.kyc_sessions (client_id, customer_reference)
    WHERE status = 'IN_PROGRESS';

-- The expiry sweep: "which sessions have expired?".
CREATE INDEX idx_kyc_sessions_expires_at ON session.kyc_sessions (expires_at);

ALTER TABLE session.kyc_sessions ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.kyc_sessions FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.kyc_sessions
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------
-- THE SESSION LOOKUP — A SECURITY DEFINER FUNCTION.
--
-- THE SAME PROBLEM AS THE API KEY LOOKUP, AND THE SAME ANSWER.
--
-- The session token lookup happens before the tenant is known — the
-- session token RESOLVES to the session, and the session carries the
-- tenant. So `app.client_id` has never been set, and the RLS policy
-- above matches no rows.
--
-- This is the same measured failure as `client.resolve_api_key`: the
-- key exists, the policy hides it, and the token is rejected for every
-- customer including a legitimate one.
--
-- The reasoning for SECURITY DEFINER rather than a BYPASSRLS role is
-- in client/V2__create_api_keys.sql and is not repeated at length here.
-- The short version: every role in this platform is NOSUPERUSER
-- NOBYPASSRLS, and this function keeps that true while making exactly
-- one pre-tenant-scoped lookup possible.
--
-- IT DOES NOT RETURN session_token_hash. A caller learns which session
-- matched, not the hash of the credential.
-- ---------------------------------------------------------------------

CREATE OR REPLACE FUNCTION session.resolve_session_token(p_token_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    status text,
    expires_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT s.id, s.client_id, s.status, s.expires_at
    FROM session.kyc_sessions s
    WHERE s.session_token_hash = p_token_hash
    LIMIT 1;
$$;

ALTER FUNCTION session.resolve_session_token(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION session.resolve_session_token(text) TO ekyc_session_app;

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE ON session.kyc_sessions TO ekyc_session_app;
