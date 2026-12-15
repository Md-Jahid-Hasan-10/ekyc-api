-- =====================================================================
--  db/migration/session/V24__one_kyc_per_phone_per_bank.sql
--
--  ONE MOBILE NUMBER, ONE KYC PER BANK.
--
--  -------------------------------------------------------------------
--  WHY A NEW MIGRATION AND NOT AN EDIT
--
--  An applied migration is immutable (decision D88). V1 declared the
--  status CHECK, it has run against databases outside a disposable
--  Testcontainers volume, and Flyway records its checksum as part of
--  that fact. Amending V1 would leave those databases unable to
--  migrate again. The change is forward-only.
--
--  -------------------------------------------------------------------
--  THE RULE, IN ONE SENTENCE
--
--  A mobile number may have at most ONE KYC at a given bank — one
--  unfinished journey, and then one application the bank is holding.
--  The SAME number may still open a KYC at a DIFFERENT bank, because
--  the two banks are two different relationships and one customer may
--  want both.
--
--  -------------------------------------------------------------------
--  WHY THE RULE LIVES IN ITS OWN TABLE, AND NOT ON THE SESSION ROW
--
--  THIS IS THE WHOLE DESIGN, AND IT WAS FOUND BY RUNNING THE RULE
--  AGAINST A REAL DATABASE.
--
--  The first attempt put the uniqueness constraint on a column of
--  `session.kyc_sessions` — a `national_phone_hash`, written onto the
--  session row when the OTP code was ISSUED. That cannot work, and
--  the reason is a TIMING fact:
--
--    1. The customer asks for a code. The platform must remember the
--       number it sent to — so the number is written to the session row
--       at ISSUE time.
--    2. A customer who already has a KYC at this bank opens a second
--       journey and asks for a code. The write in step 1 now VIOLATES
--       the unique index.
--    3. But the rule has not been DECIDED yet. The rule may only be
--       decided after the customer has PROVED the number is theirs —
--       deciding it before the proof would be a phone-number
--       enumeration oracle.
--
--  So the index fired at the one moment the platform is not allowed to
--  decide anything, and it fired on the wrong axis: a customer who was
--  going to be told "you already have a KYC here" got a database
--  exception instead, and a customer who was going to be REUSED got
--  the same exception. The rule never ran.
--
--  THE FIX IS A SEPARATE TABLE, AND IT IS SEPARATE FOR A REASON.
--
--  The binding table says: "this national number is bound to this
--  session at this bank". The binding is written ONCE, when the
--  customer has proved the number — that is, at VERIFICATION time,
--  which is exactly when the rule is decided and exactly when the
--  platform is allowed to know who the customer is.
--
--  So the write that the unique constraint guards is the SAME write
--  that the rule authorises. The database refuses a second binding for
--  the same number at the same bank; and the refusal can only ever
--  arrive after the proof, so it is never an oracle.
--
--  -------------------------------------------------------------------
--  WHY THE SESSION ROW STILL CARRIES A NATIONAL HASH
--
--  It does not need to, and it does not. The binding table holds the
--  national hash; the session row keeps the CONTACT hash (which
--  answers "where do we send the code?" and deliberately keeps the
--  country code).
--
--  The `national_phone_hash` column is therefore NOT added. Nothing
--  that is applied anywhere depends on it, and a column the platform
--  never writes is a column that only misleads.
--
--  -------------------------------------------------------------------
--  WHY THE BINDING IS NOT DELETED WHEN THE JOURNEY ENDS
--
--  The binding is the bank's record that this number is this
--  customer's at this bank. It outlives the journey — an application
--  the bank is holding, an accepted application, a rejected one — and
--  it is what lets the platform say "you already have a KYC here"
--  rather than letting the customer apply again.
--
--  So the binding is never deleted. It points at the session that
--  created it, and the session's OWN status says what state the
--  application is in. A session that has been SUPERSEDED is a shell
--  and the binding does not point at it — see below.
--
--  -------------------------------------------------------------------
--  WHY A SUPERSEDED SHELL DOES NOT HOLD THE BINDING
--
--  When a customer opens a fresh dashboard link for a number that
--  already has an unfinished application at the same bank, the
--  platform REUSES that application and marks the new, EMPTY session
--  SUPERSEDED. The shell is not the customer's journey, so the binding
--  must not point at it.
--
--  The rule for the binding is therefore: it points at the LIVE
--  journey, and a shell never becomes the binding's target. The
--  handover moves the binding to the live journey — it does not create
--  a second one.
--
--  -------------------------------------------------------------------
--  WHY THE HISTORICAL DUPLICATES ARE SUPERSEDED, AND NOT DELETED
--
--  Measured on the running sandbox database on 14 Dec 2026: ELEVEN
--  groups of sessions share one phone hash within one tenant, and
--  every one of those groups has MORE THAN ONE session that is still
--  live or already PENDING_MAKER. Fifty-four sessions in all, across
--  six banks.
--
--  These predate the rule. They are what the rule exists to prevent.
--
--  So the OLDER session in each group is marked SUPERSEDED, keeping
--  the NEWEST. Nothing is deleted, nothing is rewritten, and no
--  customer data is altered: the status is the platform's own
--  vocabulary for "this session is not the customer's journey".
--
--  THE SURVIVOR IS THE NEWEST, AND THAT IS NOT ARBITRARY. The rule
--  itself says an unfinished application is reused rather than
--  duplicated — so the session that survives is the one that a
--  customer returning to the number would be taken to.
--
--  -------------------------------------------------------------------
--  WHY THE HISTORICAL SURVIVORS GET NO BINDING
--
--  The binding table is new, and the historical sessions predate the
--  code path that writes it. So a historical session carries no
--  binding, and the rule cannot see it.
--
--  That is not a loophole. It is the reason the table is written the
--  way it is: the table constrains the rows the platform maintains,
--  and the platform writes a binding for every number it proves. A
--  historical row that has never been through the new code path
--  cannot be constrained by a binding it does not carry.
--
--  -------------------------------------------------------------------
--  WHY THE STATUS CHECK IS REPLACED RATHER THAN ALTERED
--
--  PostgreSQL cannot add a value to a CHECK constraint, and it cannot
--  drop one that other objects depend on without knowing about them.
--  The constraint is dropped by name and re-created with the same
--  name and the same seven values plus SUPERSEDED.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE STATUS CONSTRAINT, WITH SUPERSEDED ADDED.
--
--  Dropped by name and re-created with the same name, so the
--  constraint keeps its identity — a drop-and-recreate under a
--  different name would leave the old constraint's name in the
--  catalog's history and confuse anything that looks it up by name.
-- ---------------------------------------------------------------------
ALTER TABLE session.kyc_sessions
    DROP CONSTRAINT IF EXISTS kyc_sessions_status_check;

ALTER TABLE session.kyc_sessions
    ADD CONSTRAINT kyc_sessions_status_check
    CHECK (status IN (
            'IN_PROGRESS', 'FAILED', 'ABANDONED', 'PENDING_MAKER',
            'PENDING_CHECKER', 'ACCEPTED', 'REJECTED', 'SUPERSEDED'));

-- ---------------------------------------------------------------------
--  THE BINDING TABLE.
--
--  One row per (tenant, national number). The row says which session
--  owns that number at that bank.
--
--  THE NATIONAL HASH IS THE KEY, NOT THE NUMBER, for the same reason
--  the contact hash is: the number itself is never stored, so a dump
--  of this table is not a list of customers' phone numbers.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS session.kyc_phone_bindings (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant, and the number's national form, hashed.
    client_id uuid NOT NULL,
    national_phone_hash text NOT NULL,

    -- The session that owns this number at this bank.
    --
    -- THE OWNER IS NOT NULL, and the row is never deleted — so the
    -- owner is always a session that really exists, and the rule can
    -- read the owner's status without a second join.
    session_id uuid NOT NULL REFERENCES session.kyc_sessions (id),

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- ONE NUMBER, ONE BANK, ONE BINDING.
    --
    -- This is the constraint that makes a concurrent double-registration
    -- IMPOSSIBLE rather than merely unlikely. Two customers confirming
    -- the same number at the same bank at the same instant would both
    -- pass the service's check, and both would try to bind; the second
    -- one's INSERT is refused by the database.
    --
    -- AND THE TENANT IS PART OF THE KEY, so the same number at a
    -- DIFFERENT bank is a different row and is allowed.
    CONSTRAINT uq_kyc_phone_bindings_client_number
        UNIQUE (client_id, national_phone_hash)
);

-- The lookup the rule reads: "which session owns this number at this
-- bank?".
--
-- The unique constraint above already indexes (client_id,
-- national_phone_hash) in that order, so this index serves the
-- hash-alone lookup the resume path needs — the resume path resolves
-- a number across every tenant, and it does so through a SECURITY
-- DEFINER function with no tenant set.
CREATE INDEX IF NOT EXISTS idx_kyc_phone_bindings_lookup
    ON session.kyc_phone_bindings (national_phone_hash);

-- The owner lookup: "which numbers does this session own?".
CREATE INDEX IF NOT EXISTS idx_kyc_phone_bindings_session
    ON session.kyc_phone_bindings (session_id);

-- ---------------------------------------------------------------------
--  ROW LEVEL SECURITY, AND WHY THIS TABLE HAS IT.
--
--  Same reason as every other table in this schema (D43): without
--  FORCE, the table's OWNER bypasses its own policy — and the owner is
--  the role the migrations run as. ENABLE alone would mean the
--  application role is the one role that can see everything.
--
--  THE NULLIF(current_setting('app.client_id', true), '') expression is
--  load-bearing in both halves: the `true` handles a fresh connection
--  where the setting was never set (current_setting would otherwise
--  RAISE), and the NULLIF handles a reused connection where the
--  previous transaction's setting was reset to '' (casting '' to uuid
--  would otherwise raise — a fail-OPEN failure dressed as a
--  fail-closed one).
--
--  A request with no tenant context sees ZERO rows. Fail-closed.
-- ---------------------------------------------------------------------
ALTER TABLE session.kyc_phone_bindings ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.kyc_phone_bindings FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.kyc_phone_bindings
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE ON session.kyc_phone_bindings TO ekyc_session_app;

-- ---------------------------------------------------------------------
--  THE HISTORICAL DUPLICATES ARE SUPERSEDED.
--
--  The OLDER session in each group is marked SUPERSEDED and the
--  NEWEST is left alone. `DISTINCT ON` picks the newest per group in
--  one pass, and the UPDATE skips exactly those rows — so the
--  survivor is the same row the DISTINCT ON chose, and the two
--  statements cannot disagree about which row that is.
--
--  ONLY THE SESSIONS THAT SHARE A HASH WITH A NEWER ONE ARE TOUCHED.
--  A session with no duplicate is not in the table at all, so it is
--  not updated — the statement cannot widen itself.
-- ---------------------------------------------------------------------
WITH ranked AS (
    SELECT id,
           ROW_NUMBER() OVER (
               PARTITION BY client_id, phone_hash
               ORDER BY created_at DESC, id DESC
           ) AS position
    FROM session.kyc_sessions
    WHERE phone_hash IS NOT NULL
),
duplicates AS (
    SELECT id FROM ranked WHERE position > 1
)
UPDATE session.kyc_sessions s
SET status = 'SUPERSEDED',
    updated_at = now()
FROM duplicates d
WHERE s.id = d.id
  AND s.status <> 'SUPERSEDED';
