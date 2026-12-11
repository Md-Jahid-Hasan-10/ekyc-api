-- =====================================================================
--  db/migration/session/V22__resume_by_phone_across_statuses.sql
--
--  FINDING A CUSTOMER'S SESSION BY THEIR PHONE NUMBER, IN EVERY STATUS.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A NEW MIGRATION AND NOT AN EDIT
--
--  An applied migration is immutable (decision D88). V13 declared
--  `session.find_sessions_by_phone_hash`, it has run against databases
--  outside a disposable Testcontainers volume, and Flyway records its
--  checksum as part of that fact. Amending V13 would leave those
--  databases unable to migrate again. The change is forward-only.
--
--  -------------------------------------------------------------------
--  WHAT THIS CHANGES, AND WHY THE EXISTING FUNCTION CANNOT ANSWER IT
--
--  V13's function answers ONE question: "which LIVE sessions could this
--  phone resume?" — and it filters on `status = 'IN_PROGRESS'` AND
--  `expires_at > now()`.
--
--  The resume-after-cancel flow needs to answer a DIFFERENT question,
--  and it needs the answer BEFORE the customer proves anything:
--
--      "does this phone belong to a session I could pick up, or to an
--       application that has already been decided?"
--
--  Those two cases look IDENTICAL to V13's function, because it hides
--  both: a submitted application is not IN_PROGRESS, and neither is an
--  expired one. So the caller sees an empty list in both cases, and
--  cannot tell the customer "your application was already submitted" —
--  the customer is told "that code is not correct", which is a lie
--  about a situation they did not cause and cannot fix.
--
--  The ABANDONED case is the same failure. A customer who walked away
--  mid-journey has a session in `ABANDONED`, not `IN_PROGRESS`. V13's
--  function would not return it — so the customer who MOST needs to
--  resume is the one the resume cannot find.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION RETURNS THE STATUS
--
--  The caller needs three facts about each candidate, and only one of
--  them is the session's id:
--
--    * the session's id — to reuse it,
--    * the tenant — to scope the work that follows,
--    * the session's STATUS — to say whether the session can be picked
--      up, whether it has been decided, or whether it has expired.
--
--  The status is returned rather than filtered in the function because
--  the decision about what a given status MEANS belongs to the service,
--  not to the database. The function answers "what is there"; the
--  service answers "what may be done with it".
--
--  AND IT STILL RETURNS NO ADDRESS-DERIVED FIELD. The phone number, the
--  phone's hash, the customer reference and the steps are NOT returned.
--  A caller learns which sessions a phone could resume and what state
--  each is in — which is what it needs — and nothing about any OTHER
--  customer.
--
--  -------------------------------------------------------------------
--  WHY THE ORDER IS `created_at DESC`
--
--  A phone can be bound to more than one session for a tenant over
--  time. The most RECENT one is the customer's live journey; an older
--  one is a journey they finished and came back to start again. The
--  newest first is what the service wants, and the order is decided
--  here so that the service does not have to sort and so that the
--  ordering is the same for every caller.
--
--  -------------------------------------------------------------------
--  WHY A SECOND FUNCTION AND NOT A WIDENED ONE
--
--  V13's function is called by the resume module's existing
--  enumeration-guarded path, and its narrowness IS the guard: it
--  returns only live sessions, so a caller cannot use it to learn
--  whether a phone belongs to a decided application. Widening it would
--  widen that oracle too.
--
--  So the guard keeps its function and the new flow gets its own. The
--  new function is used by a route that is ALREADY past the point
--  where the enumeration guard matters: the caller has just proved
--  ownership of the number with an OTP, so the phone is theirs.
-- =====================================================================

DROP FUNCTION IF EXISTS session.find_sessions_by_phone_hash_all_statuses(text);

CREATE OR REPLACE FUNCTION session.find_sessions_by_phone_hash_all_statuses(p_phone_hash text)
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
    WHERE s.phone_hash = p_phone_hash
      AND s.phone_hash IS NOT NULL
    ORDER BY s.created_at DESC;
$$;

ALTER FUNCTION session.find_sessions_by_phone_hash_all_statuses(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION session.find_sessions_by_phone_hash_all_statuses(text)
    TO ekyc_session_app;

-- ---------------------------------------------------------------------
--  THE INDEX THE NEW FUNCTION READS.
--
--  `idx_kyc_sessions_phone_hash` (client_id, phone_hash) already exists
--  from V2, and it is the RIGHT index for the tenant-scoped read that
--  follows. But the function above filters on `phone_hash` ALONE —
--  the tenant is not known when it runs, because the tenant is what
--  the function is there to discover.
--
--  So the index that serves it is one on the phone hash itself, and it
--  is NOT the same index: `(client_id, phone_hash)` cannot be used for
--  a lookup on `phone_hash` alone without the tenant, because the
--  leading column is the one that is unknown.
--
--  This is the same reasoning as `idx_kyc_sessions_handoff_code` in V2,
--  for the same reason: the credential lookup happens before the
--  tenant is known, so it gets its own index on the credential.
-- ---------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS idx_kyc_sessions_phone_hash_lookup
    ON session.kyc_sessions (phone_hash)
    WHERE phone_hash IS NOT NULL;
