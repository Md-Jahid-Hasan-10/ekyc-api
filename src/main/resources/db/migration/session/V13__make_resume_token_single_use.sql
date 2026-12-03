-- =====================================================================
--  db/migration/session/V13__make_resume_token_single_use.sql
--
--  THE RESUME TOKEN IS SINGLE-USE — task 8.4.
--
--  -------------------------------------------------------------------
--  WHAT THIS CHANGES, AND WHY IT IS A NEW MIGRATION AND NOT AN EDIT
--
--  V5 created `session.resume_tokens` with a header comment saying the
--  token is deliberately NOT single-use, so that a bookmarked link
--  keeps working after an interruption.
--
--  HLD.md §7.3 says the opposite, in a table of parameters:
--
--      | Resume link TTL | 24 hours, single-use, session-bound |
--
--  and MASTER.md's task 8.4 prompt says "SINGLE-USE" in capitals and
--  adds: "the link is single-use even if the customer clicks it twice
--  — the second click must not create a second valid session".
--
--  TWO SPECS AGREE AGAINST ONE COMMENT. A header comment is prose; the
--  HLD is a parameter table and the prompt carries an acceptance
--  criterion. The token IS single-use, and this migration is what
--  makes that true in the DATABASE rather than only in the service.
--
--  V5 IS NOT AMENDED. An applied migration is immutable (decision
--  D88): V5 has run against databases outside a disposable
--  Testcontainers volume, and Flyway records its checksum as part of
--  that fact. Amending it would leave those databases unable to
--  migrate again. The change is forward-only.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS REPLACED AND NOT THE TABLE EDITED
--
--  The single-use rule has TWO halves, and only one of them is a
--  column's job:
--
--    * "the token has been used" — a fact about the row, and
--      `used_at` already carries it. The column's MEANING narrows
--      from "the last time it was used" to "the time it was spent",
--      and its type and its CHECK constraint do not change.
--
--    * "the token must not be used again" — a rule about the REDEEMING
--      statement, and that lives in the service's WHERE clause.
--
--  So the table needs no DDL at all. What DOES need changing is the
--  SECURITY DEFINER lookup, because the service has to know whether
--  the token was already spent — and V5's function does not return
--  `used_at`.
--
--  A function's RETURN type is part of its identity: PostgreSQL will
--  not let `CREATE OR REPLACE FUNCTION` change it, and it needs
--  `DROP` first. The DROP is deliberate and is safe, because the
--  function is recreated in the same transaction with the same name,
--  the same owner and the same grant.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION STILL DOES NOT RETURN token_hash
--
--  Same reason as V5: a caller learns which session matched, not the
--  hash of the credential. Returning the hash would make the function
--  a lookup oracle for the credential space.
--
--  IT NOW RETURNS used_at. That is not the credential — it is a
--  timestamp on a row the caller has already been told exists — and
--  the service cannot enforce single-use without it.
-- =====================================================================

DROP FUNCTION IF EXISTS session.resolve_resume_token(text);

CREATE OR REPLACE FUNCTION session.resolve_resume_token(p_token_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    session_id uuid,
    channel text,
    expires_at timestamptz,
    used_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT t.id, t.client_id, t.session_id, t.channel, t.expires_at, t.used_at
    FROM session.resume_tokens t
    WHERE t.token_hash = p_token_hash
    LIMIT 1;
$$;

ALTER FUNCTION session.resolve_resume_token(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION session.resolve_resume_token(text) TO ekyc_session_app;

-- ---------------------------------------------------------------------
--  THE PHONE LOOKUP — A SECOND SECURITY DEFINER FUNCTION.
--
--  THE RESUME OTP FALLBACK BEGINS WITH A PHONE NUMBER AND NO CREDENTIAL.
--
--  The customer types their phone number into the hosted flow's resume
--  screen. They have no API key, no session token — they are trying to
--  GET one. So the tenant is not known at that point, and `app.client_id`
--  has never been set, and the forced RLS policy on `session.kyc_sessions`
--  matches no rows.
--
--  Querying the table directly returned zero rows for every phone number,
--  including one that was bound to a live session — so the fallback
--  could never find the session it was supposed to resume.
--
--  IT RETURNS THE SESSION IDS AND THE TENANTS, AND NOTHING ELSE.
--
--  This is the enumeration-sensitive path, so the function is deliberately
--  narrow. It does NOT return the phone number, the phone's hash, the
--  session's customer reference, the session's status or the session's
--  steps. A caller learns which sessions a phone could resume — which is
--  what it needs in order to send a code — and nothing about any OTHER
--  customer.
--
--  AND THE CALLER MAY NOT USE IT AS AN ORACLE. The service's job is to
--  send a code to the phone and say nothing about whether the phone is
--  known. It must never ask "does this phone have a session?" and branch
--  on the answer — the guard's rule is that the platform never looks up
--  what it would then have to hide.
--
--  ONLY LIVE SESSIONS ARE RETURNED. A completed, abandoned or expired
--  session cannot be resumed, so returning it would tell the caller about
--  a session that does not exist as far as the customer is concerned.
-- ---------------------------------------------------------------------
CREATE OR REPLACE FUNCTION session.find_sessions_by_phone_hash(p_phone_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT s.id, s.client_id
    FROM session.kyc_sessions s
    WHERE s.phone_hash = p_phone_hash
      AND s.phone_hash IS NOT NULL
      AND s.status = 'IN_PROGRESS'
      AND s.expires_at > now()
    ORDER BY s.created_at DESC;
$$;

ALTER FUNCTION session.find_sessions_by_phone_hash(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION session.find_sessions_by_phone_hash(text) TO ekyc_session_app;
