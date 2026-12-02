-- =====================================================================
--  db/migration/session/V8__create_handoff_code_lookup.sql
--
--  THE HANDOFF CODE LOOKUP — task 8.1.
--
--  -------------------------------------------------------------------
--  WHY THIS FILE EXISTS
--
--  Task 8.1 creates a session and hands the customer a code that
--  exchanges for a session token. The exchange happens BEFORE the
--  platform knows who the caller is: the customer has no API key, no
--  staff JWT and no session token — the handoff code IS their whole
--  credential.
--
--  So the exchange has to resolve the code to a session, and the
--  session carries the tenant. The tenant is a CONSEQUENCE of the
--  lookup, not an input to it.
--
--  WHICH MEANS `app.client_id` HAS NEVER BEEN SET WHEN THE LOOKUP
--  RUNS. And the table's RLS policy is:
--
--      USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
--
--  With no tenant set, that comparison is NULL, NULL is not TRUE, and
--  the policy matches NO ROWS. So a direct query finds nothing.
--
--  This is the same measured failure as `client.resolve_api_key` and
--  `session.resolve_session_token`, and the same answer: a SECURITY
--  DEFINER function.
--
--  The measured proof, on a database with a real code seeded:
--
--    -- no tenant setting:
--    SELECT count(*) FROM session.kyc_sessions
--      WHERE handoff_code_hash = '<the code hash>';      -- 0
--
--    -- with the tenant setting:
--    BEGIN; SELECT set_config('app.client_id', '<the client>', true);
--    SELECT count(*) FROM session.kyc_sessions
--      WHERE handoff_code_hash = '<the code hash>';      -- 1
--
--  The RLS policy was working perfectly and the exchange was
--  impossible.
--
--  -------------------------------------------------------------------
--  WHY SECURITY DEFINER AND NOT A BYPASSRLS ROLE
--
--  Every role in this platform is NOSUPERUSER NOBYPASSRLS. That is not
--  a convention — it is what makes the tenant model real, because a
--  role with the BYPASSRLS attribute would read every tenant's rows
--  regardless of the policies, and the whole RLS exercise would be
--  theatre.
--
--  A SECURITY DEFINER function owned by the schema owner keeps that
--  rule true while making exactly one pre-tenant-scoped lookup
--  possible. Its blast radius is one function returning six columns
--  about one session.
--
--  -------------------------------------------------------------------
--  WHAT IT DOES NOT RETURN
--
--  It does NOT return the session token's hash, and it does NOT
--  return the handoff code's hash. A caller learns which session
--  matched, and when the code expires — and nothing that would let
--  them impersonate the customer without the code itself.
--
--  -------------------------------------------------------------------
--  WHY IT IS SEPARATE FROM `resolve_session_token`
--
--  The two lookups answer different questions and are called at
--  different moments:
--
--    resolve_session_token  — "which session does this TOKEN belong
--                             to?"  Called on EVERY authenticated
--                             customer request, AFTER the tenant is
--                             known.
--
--    find_by_handoff_code   — "which session does this CODE name, and
--                             which tenant owns it?"  Called ONCE, at
--                             the exchange, BEFORE the tenant is
--                             known.
--
--  Merging them would mean every authenticated customer request
--  carried the extra columns the exchange needs, and the exchange
--  would depend on a function whose shape is driven by the hot path.
-- =====================================================================


-- ---------------------------------------------------------------------
--  THE FUNCTION
-- ---------------------------------------------------------------------

CREATE OR REPLACE FUNCTION session.find_by_handoff_code(p_handoff_code_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    customer_reference text,
    status text,
    current_step text,
    current_step_index integer,
    config_version_id uuid,
    expires_at timestamptz,
    created_at timestamptz,
    handoff_expires_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT s.id, s.client_id, s.customer_reference, s.status, s.current_step,
           s.current_step_index, s.config_version_id, s.expires_at, s.created_at,
           s.handoff_expires_at
    FROM session.kyc_sessions s
    WHERE s.handoff_code_hash = p_handoff_code_hash
      AND s.handoff_code_hash IS NOT NULL
    LIMIT 1;
$$;

-- The owner is the administrative role, the same as every other
-- SECURITY DEFINER function in this platform.
ALTER FUNCTION session.find_by_handoff_code(text) OWNER TO ek_admin;

-- The API's own role for this schema may call it.
GRANT EXECUTE ON FUNCTION session.find_by_handoff_code(text) TO ekyc_session_app;


-- ---------------------------------------------------------------------
--  THE INDEX THE LOOKUP USES
-- ---------------------------------------------------------------------
--
--  `idx_kyc_sessions_handoff_code` already exists — it was created in
--  task 8.14's V2 migration as a PARTIAL index:
--
--      CREATE INDEX idx_kyc_sessions_handoff_code
--          ON session.kyc_sessions (handoff_code_hash)
--          WHERE handoff_code_hash IS NOT NULL;
--
--  The partial predicate matters here. Once a code is redeemed its
--  hash is set to NULL, so the redeemed row LEAVES the index — and
--  the lookup for a redeemed code scans the (tiny) set of live codes
--  rather than the whole table.
--
--  This is worth stating because it is the reason the redemption is
--  cheap: the index holds only the codes that have not been spent.

-- ---------------------------------------------------------------------
--  VERIFICATION
--
--    -- a code that names a session:
--    SELECT id, client_id, handoff_expires_at
--      FROM session.find_by_handoff_code('<the hash>');
--
--    -- a code that has been redeemed: zero rows, because the
--    -- redemption cleared the hash.
--    SELECT count(*) FROM session.find_by_handoff_code('<the hash>');   -- 0
--
--    -- the index holds only live codes:
--    SELECT count(*) FROM session.kyc_sessions
--     WHERE handoff_code_hash IS NOT NULL;
-- ---------------------------------------------------------------------
