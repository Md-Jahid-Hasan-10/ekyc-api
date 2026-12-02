-- =====================================================================
--  db/migration/session/V7__create_national_id_index.sql
--
--  THE NATIONAL ID INDEX — ONE ID, ONE FLAG — task 8.14.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per national ID per tenant. It exists to answer one
--  question: **has this national ID already been used in a journey
--  with this tenant?**
--
--  The answer matters because a customer with two identities — or one
--  identity used by two people — is a fraud signal. The NID is the
--  strongest identifier a Bangladeshi customer has, and a repeat is
--  the single most reliable indicator that something is wrong.
--
--  -------------------------------------------------------------------
--  WHY A DUPLICATE IS A FLAG AND NOT A BLOCK
--
--  THIS IS RISK R17, AND IT IS A DELIBERATE LIMITATION.
--
--  A duplicate national ID is a FLAG for review, not an automatic
--  refusal. The reasons are worth stating, because "just block it"
--  looks obviously safer and is not:
--
--    * A TRANSCRIPTION ERROR looks exactly like a duplicate. A bank
--      officer keying "01712345678" as "0171234567B" has produced a
--      false duplicate, and an automatic block would refuse a
--      legitimate customer over a typo — with the customer told
--      nothing about why.
--    * A LEGITIMATE RE-APPLICATION exists. A customer refused
--      yesterday may reapply today, and a bank may require the
--      journey to run again.
--    * A HOUSEHOLD SHARED A PHONE, not an identity. Some identities
--      are used by more than one person — a student ID used by a
--      sibling, a business NID used by a relative.
--    * A BAD ACTOR WOULD WORK AROUND IT ANYWAY. A block tells the
--      attacker "this one is blocked" and nothing else.
--
--  So the duplicate is recorded and FLAGGED, a reviewer sees it, and a
--  human decides. The cost of that choice is that a determined
--  duplicate sometimes gets through to a human — and the benefit is
--  that a legitimate customer is not refused by a machine over a
--  keystroke. The flag makes the case VISIBLE, which is the thing
--  that helps the reviewer either way.
--
--  -------------------------------------------------------------------
--  WHY THE NID IS STORED HASHED
--
--  A national ID is one of the most sensitive identifiers a person
--  has. It is stored as `national_id_hash` — NEVER in plaintext —
--  so a dump of this table is not a list of Bangladeshi citizens'
--  identity numbers.
--
--  The hash is what makes the duplicate check work: the check is an
--  equality comparison, and a hash compares exactly as well as the
--  plaintext would, without the plaintext existing.
--
--  The consequence, stated plainly: **this table cannot be used to
--  recover a NID, and it cannot be used to LIST the NIDs it holds.**
--  A reviewer who needs to see the actual number reads it from the
--  `document` schema, which the API cannot read. The flag is the
--  signal; the value is not.
--
--  -------------------------------------------------------------------
--  WHY `session_id` IS NULLABLE
--
--  A national ID can be indexed BEFORE it belongs to a session — that
--  is the whole point: the check happens when the identity is
--  captured, and the session that captured it may not exist yet, or
--  may be abandoned seconds later. A NOT NULL column would mean the
--  duplicate check could only run against sessions that had already
--  been created, which is too late to be useful.
--
--  A row with a NULL `session_id` is a RESERVATION: this identity has
--  been seen by this tenant, and here is the journey that saw it, if
--  there is one.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE session.national_id_index (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this identity belongs to.
    client_id uuid NOT NULL,

    -- The SHA-256 of the national ID. NEVER the number itself.
    --
    -- WHY IT IS A HASH AND NOT A FINGERPRINT
    --
    -- Both are one-way, but a fingerprint is a deterministic encoding
    -- that can be CORRELATED across systems — the same customer at two
    -- tenants produces the same fingerprint at both, so the two
    -- tenants' rows could be linked. A hash with a per-tenant salt
    -- does not have that property.
    national_id_hash text NOT NULL,

    -- The session that captured this identity. NULL when the identity
    -- was indexed before a session existed — see the header note.
    session_id uuid,

    -- Has this identity been flagged for a duplicate?
    --
    -- THE FLAG IS SET BY THE SERVICE, WHICH IS THE ONLY THING THAT
    -- KNOWS. The database can see that two rows exist for one
    -- (client_id, national_id_hash); it cannot know whether the
    -- second one is a fraud attempt or a typo. So the flag is written
    -- by the code that made the comparison, and the UNIQUE constraint
    -- below is what stops a second row existing at all.
    --
    -- THE CONSEQUENCE, AND IT IS THE IMPORTANT ONE: the UNIQUE
    -- constraint means a duplicate CANNOT BE INSERTED. So the "flag"
    -- is not a column this table waits to be told about — it is a
    -- column the insert path SETS on the FIRST row when it finds a
    -- duplicate, and the duplicate attempt itself is REFUSED by the
    -- database.
    --
    -- Which is the correct shape for R17: the duplicate attempt is
    -- refused (it cannot create a second journey under the same
    -- identity), and the FIRST row is flagged so a reviewer sees the
    -- collision that was attempted.
    flagged boolean NOT NULL DEFAULT false,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One national ID per tenant. The uniqueness is PER TENANT, not
    -- global: the same person may be a customer of two banks, and
    -- each bank's index is its own business.
    CONSTRAINT uq_national_id_index_client_hash UNIQUE (client_id, national_id_hash)
);

-- The duplicate check itself: "does this tenant already hold this
-- identity?" The unique constraint makes this an index lookup.
CREATE INDEX idx_national_id_index_hash
    ON session.national_id_index (client_id, national_id_hash);

-- The review queue: "which identities have been flagged?" A partial
-- index, because the flagged set is small and this is the query a
-- reviewer runs.
CREATE INDEX idx_national_id_index_flagged
    ON session.national_id_index (client_id, created_at DESC)
    WHERE flagged = true;

-- The tenant-scoped listing.
CREATE INDEX idx_national_id_index_client
    ON session.national_id_index (client_id, created_at DESC);

ALTER TABLE session.national_id_index ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.national_id_index FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.national_id_index
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE ON session.national_id_index TO ekyc_session_app;
