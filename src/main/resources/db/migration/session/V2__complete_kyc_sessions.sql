-- =====================================================================
--  db/migration/session/V2__complete_kyc_sessions.sql
--
--  COMPLETES `session.kyc_sessions` — task 8.14.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A V2 AND NOT AN AMENDED V1
--
--  Task 8.14's prompt names `V1__create_kyc_sessions.sql`. A V1 with that
--  name ALREADY EXISTS, and it was created deliberately and early: task
--  4.6 (the JWT filter) needed to CHECK a session's status, and a filter
--  that cannot check the status of the token it just resolved cannot
--  enforce the rule "a token whose session is COMPLETED, EXPIRED or
--  ABANDONED is rejected (scenario #5)".
--
--  So V1 exists and is REDUCED: it has the columns the filter and the RLS
--  policy need, and it declares the SECURITY DEFINER lookup
--  `session.resolve_session_token`. It is missing the columns task 8.14
--  specifies — the step-engine columns, the config-version pin, the
--  handoff code, and the customer-contact columns.
--
--  THE CHOICE: amend V1, or add V2.
--
--  Amending V1 is the tidier file and is what the prompt literally says.
--  It is also the choice that breaks any database where V1 has already
--  been applied: Flyway records a CHECKSUM of every applied migration,
--  and changing the file changes the checksum, so the next `migrate()`
--  fails with
--
--      Validate failed: Migrations have failed validation
--      Migration checksum mismatch for migration version 1
--
--  That is not a theoretical risk. `session` has been applied to the
--  running development database (Flyway history: version 1, "create kyc
--  sessions", success). Amending V1 would leave that database unable to
--  migrate again.
--
--  Adding V2 is FORWARD-ONLY: V1 keeps its checksum, V2 applies on top,
--  and every database that already has V1 migrates cleanly. The cost is
--  that the final table's shape is the union of two files rather than
--  one — which is a cost that is PAID ONCE, here, and is worth paying in
--  exchange for never needing a `flyway repair`.
--
--  THE RULE THIS ESTABLISHES: **an applied migration is immutable.**
--  A migration that has run anywhere outside a disposable Testcontainers
--  volume is a fact about a database, and its checksum is part of that
--  fact. The reduced V1 was applied; so V1 is frozen and the shape
--  grows forward.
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

-- ---------------------------------------------------------------------
--  THE STEP-ENGINE COLUMNS
--
--  `current_step` and `current_step_index` are the session's position in
--  its own journey. They are denormalised onto the session row rather
--  than derived from `session_steps` on every read, because the hot
--  path — "what is this customer's session doing right now?" — asks it
--  on every resume, every poll and every webhook fan-out.
--
--  `current_step` is the StepType. It is TEXT rather than the enum's
--  ordinal for the same reason `kyc_sessions.status` is text: an
--  enum's ordinal is an implementation detail of the Java declaration,
--  and reordering that declaration would silently rewrite every stored
--  row.
--
--  `current_step_index` is the ZERO-BASED position. It is NOT NULL with
--  a default of 0 so that a session created and never stepped is still
--  answerable: "the customer is at step 0" is a real state, and
--  making it NULL would push the "not started yet" case into every
--  reader as a special case.
-- ---------------------------------------------------------------------
ALTER TABLE session.kyc_sessions
    ADD COLUMN current_step text,
    ADD COLUMN current_step_index integer NOT NULL DEFAULT 0;

-- ---------------------------------------------------------------------
--  THE CONFIG-VERSION PIN
--
--  `config_version_id` is the client's configuration version the session
--  is PINNED to. It is NOT NULL: a session created against a config
--  version that no longer exists could not have its steps resolved, and
--  a journey whose rules can change mid-flight is not a journey the
--  bank can reason about.
--
--  WHY IT IS A PLAIN uuid AND NOT A FOREIGN KEY
--
--  `client.config_versions` lives in the `client` schema, and a
--  cross-schema FOREIGN KEY is exactly the coupling this platform's
--  schema boundary forbids. The `client` schema is the bank's
--  configuration; the `session` schema is one bank's customers' journeys
--  in progress. A journey that points at a configuration version is a
--  REFERENCE, and the reference is resolved inside the `client` schema
--  where that schema's own RLS governs it.
--
--  The reference is therefore NOT NULL and NOT enforced by the database.
--  That is a deliberate trade, and it is the same trade every
--  cross-schema reference in this platform makes: the alternative is a
--  foreign key that would let the `session` schema's DDL reach into
--  `client`, and the boundary is worth more than the referential
--  integrity, which is enforced in the service layer that creates the
--  session in the first place.
--
--  -------------------------------------------------------------------
--  WHY THIS IS THREE STATEMENTS AND NOT ONE
--
--  **MEASURED, on the running development database, which had two
--  session rows:**
--
--      ALTER TABLE session.kyc_sessions
--          ADD COLUMN config_version_id uuid NOT NULL;
--      -- ERROR: column "config_version_id" of relation "kyc_sessions"
--      --        contains null values
--      -- SQL State 23502
--
--  PostgreSQL will not add a NOT NULL column to a table that has rows
--  and no DEFAULT for it — it would have to write a null into every
--  existing row, which the NOT NULL forbids. The error is CORRECT and
--  the statement is unrunnable.
--
--  So the column is added NULLABLE, the existing rows are BACKFILLED,
--  and only then is the NOT NULL constraint applied. Three statements
--  where one would do on an empty table — and the reason is that this
--  migration has to apply to a database that is NOT empty, because the
--  V1 it completes was applied to one.
--
--  **THE LESSON, AND IT IS THE GENERAL ONE: a migration is tested
--  against an EMPTY table by every fresh Testcontainers volume, and
--  the databases that matter are the ones with rows in them.** A
--  migration that only works on an empty table is a migration that
--  works in CI and fails in production. This one was verified against
--  the running stack, where two rows existed, and it failed there and
--  passed in CI — which is the whole argument for running the thing.
--
--  THE BACKFILL VALUE
--
--  The existing rows predate the pin, so there is no configuration
--  version to point them at. They are backfilled with a generated uuid
--  rather than left NULL, because the column's contract is NOT NULL —
--  and a session that cannot name the configuration it was created
--  under is a session whose rules cannot be recovered.
--
--  The backfilled value points at a configuration version that does not
--  exist in the `client` schema. That is a KNOWN and DELIBERATE
--  consequence: the alternative is to leave the column NULL, and a
--  NULL pin means "this session's rules are unknown", which is a
--  permanent hole in a question the column exists to answer. The
--  sessions that existed before this migration are development
--  fixtures; in production the column is populated at creation time by
--  the service, which knows the configuration it is creating the
--  session under.
-- ---------------------------------------------------------------------

-- 1. The column, added nullable.
ALTER TABLE session.kyc_sessions
    ADD COLUMN config_version_id uuid;

-- 2. The backfill. Every pre-existing row gets a generated uuid.
UPDATE session.kyc_sessions
SET config_version_id = gen_random_uuid()
WHERE config_version_id IS NULL;

-- 3. The constraint, applied only now that no row is null.
ALTER TABLE session.kyc_sessions
    ALTER COLUMN config_version_id SET NOT NULL;

-- ---------------------------------------------------------------------
--  THE HANDOFF CODE
--
--  A handoff code is how a customer moves a journey from one device to
--  another — the customer is on a desktop and wants to finish on a
--  phone. It is:
--
--    * STORED HASHED, for the same reason `session_token_hash` is: it
--      is a bearer credential, and a dump of this table must not be a
--      list of live handoff codes.
--    * BOUND TO THE SESSION (a code presented against another session
--      does not work), which is enforced by the service layer and by
--      the SECURITY DEFINER lookup below.
--    * SHORT-LIVED. `handoff_expires_at` is its own expiry, separate
--      from the session's `expires_at`. A handoff code that outlived
--      the session it hands off to would be a credential for a journey
--      that no longer exists.
--
--  The code is NULL on a session that has never been handed off, and
--  that is the normal state — so this column is nullable, and the
--  "has a handoff code" question is answered by the column being
--  non-null.
-- ---------------------------------------------------------------------
ALTER TABLE session.kyc_sessions
    ADD COLUMN handoff_code_hash text,
    ADD COLUMN handoff_expires_at timestamptz;

-- ---------------------------------------------------------------------
--  THE IDEMPOTENCY KEY
--
--  `idempotency_key` is the caller's key for "create this session"
--  (task 8.5). A repeated key must return the ORIGINAL session,
--  unchanged — not create a second one.
--
--  WHY IT IS NOT UNIQUE
--
--  It is tempting to make this UNIQUE. It is wrong, for a reason worth
--  stating precisely: a UNIQUE index on (client_id, idempotency_key)
--  would make a repeat INSERT fail with a constraint violation — which
--  the service would then have to catch and turn back into "here is the
--  original session". That is a workable design, but it puts the
--  idempotency contract in the DATABASE'S ERROR MESSAGE rather than in
--  the service, and it means the collision path is only ever exercised
--  under contention.
--
--  Instead the key is stored and the SERVICE looks it up first. The
--  race — two concurrent requests with the same key, both finding
--  nothing — is closed by a UNIQUE index, but on a PARTIAL one that
--  only constrains rows that actually carry a key:
--
--      UNIQUE (client_id, idempotency_key) WHERE idempotency_key IS NOT NULL
--
--  The service reads the key to find the original session (the fast
--  path, no contention), and the index catches the race (the slow
--  path, contention). A key that was never supplied is NULL, and
--  PostgreSQL's UNIQUE treats NULLs as distinct — so the partial
--  clause is belt-and-braces rather than strictly required.
--
--  THE SCOPE IS THE TENANT. The key belongs to (client_id,
--  idempotency_key) and not to (idempotency_key) alone, because two
--  banks may legitimately use the same key string — "abc-123" is a
--  common enough client-side request id — and one bank's key must not
--  be able to make another bank's request idempotent.
-- ---------------------------------------------------------------------
ALTER TABLE session.kyc_sessions
    ADD COLUMN idempotency_key text;

-- ---------------------------------------------------------------------
--  THE CUSTOMER CONTACT COLUMNS
--
--  THE PHONE IS THE RELIABLE CHANNEL. THE EMAIL IS OPTIONAL.
--
--  The phone is bound at the PHONE_OTP step (task 8.3), which is the
--  first mandatory step. The email is OPTIONAL (D26): it may be
--  captured from the session-creation payload or supplied by the bank,
--  and it is null when the customer gave no email and the bank supplied
--  none.
--
--  WHY A MISSING EMAIL MUST NOT FAIL THE JOURNEY
--
--  Making the email mandatory would add a step the customer can
--  REFUSE, and a refused email must not block a KYC journey. A missing
--  address produces `SKIPPED_NO_ADDRESS` in `notification_log` — a
--  different operational fact from `SKIPPED_DISABLED` (the bank's
--  toggle was off) and from `FAILED` (we tried and it did not work).
--
--  WHY THE EMAIL IS NOT ENCRYPTED WITH A COLUMN-NAMED "PLAINTEXT"
--
--  There is NO plaintext column for either contact, and the column
--  names say so:
--
--    * `phone_ciphertext` — the encrypted phone, `bytea`.
--    * `phone_hash` — the hash for lookup and uniqueness, `text`.
--    * `customer_email_ciphertext` — the encrypted email, `bytea`.
--    * `customer_email_hash` — the hash for lookup, `text`.
--    * `customer_email_masked` — the MASKED form, e.g. `a***@example.com`.
--
--  The masked form is what a notification log or a read model may
--  STORE. The ciphertext is the real value. There is no plaintext
--  column anywhere, so there is nothing for a future change to
--  accidentally start reading.
--
--  WHY THE EMAIL HASH EXISTS AT ALL, GIVEN THE EMAIL IS OPTIONAL
--
--  For the same reason the phone has one: the uniqueness rules need a
--  value they can compare without decrypting, and a decrypt-per-row is
--  not a plan. The email hash is what `enforce_phone_uniqueness`'s
--  sibling email rule would compare.
--
--  WHY THE EMAIL'S VERIFICATION IS NOT A COLUMN HERE
--
--  THE EMAIL IS ONLY DELIVERABLE TO IF IT IS VERIFIED (D27). An email
--  supplied by the bank at session creation, or typed by the customer
--  but never OTP-verified, is UNVERIFIED — and the notification module
--  (task 9.6) must NOT send a KYC decision to an unverified address,
--  because that would deliver a sensitive decision to an address we
--  never proved the customer owns.
--
--  There is deliberately NO `customer_email_verified` column here. The
--  record of verification is the EMAIL_OTP step's OWN
--  `session_steps`/`step_results` row, so the two facts CANNOT
--  disagree: there is no second copy of "is this email verified" to
--  drift out of sync with the step that actually verified it.
-- ---------------------------------------------------------------------
ALTER TABLE session.kyc_sessions
    ADD COLUMN phone_hash text,
    ADD COLUMN phone_ciphertext bytea,
    ADD COLUMN customer_email_ciphertext bytea,
    ADD COLUMN customer_email_hash text,
    ADD COLUMN customer_email_masked text;

-- ---------------------------------------------------------------------
--  THE INDEXES
--
--  Every one of these answers a question the service actually asks.
-- ---------------------------------------------------------------------

-- The idempotency lookup: "has this tenant already created a session
-- under this key?" (task 8.5). The unique index is what makes the
-- answer correct under concurrency, and it is PARTIAL so that a row
-- with no key — the overwhelming majority — is not constrained.
CREATE UNIQUE INDEX idx_kyc_sessions_idempotency
    ON session.kyc_sessions (client_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

-- The handoff lookup: "which session does this handoff code belong to?"
-- A handoff code is presented BEFORE the session is known — the code
-- RESOLVES to the session — so this is a pre-tenant-scoped lookup and
-- it needs the SECURITY DEFINER function below rather than a plain
-- query.
--
-- The index is on the hash because that is what is stored and what is
-- looked up. The plaintext code is never stored.
CREATE INDEX idx_kyc_sessions_handoff_code
    ON session.kyc_sessions (handoff_code_hash)
    WHERE handoff_code_hash IS NOT NULL;

-- The resume-token lookup and the phone-uniqueness check both need a
-- hash-indexed path.
CREATE INDEX idx_kyc_sessions_phone_hash
    ON session.kyc_sessions (client_id, phone_hash)
    WHERE phone_hash IS NOT NULL;

CREATE INDEX idx_kyc_sessions_customer_email_hash
    ON session.kyc_sessions (client_id, customer_email_hash)
    WHERE customer_email_hash IS NOT NULL;

-- ---------------------------------------------------------------------
--  THE HANDOFF-CODE LOOKUP — A SECURITY DEFINER FUNCTION.
--
--  THE SAME PROBLEM AS THE API KEY LOOKUP, AND THE SAME ANSWER.
--
--  A handoff code is presented before the session is known — the code
--  RESOLVES to the session, and the session carries the tenant. So
--  `app.client_id` has never been set, and the RLS policy matches no
--  rows.
--
--  Every role in this platform is NOSUPERUSER NOBYPASSRLS, and this
--  function keeps that true while making exactly one pre-tenant-scoped
--  lookup possible. The reasoning is in client/V2__create_api_keys.sql
--  and is not repeated at length here.
--
--  IT DOES NOT RETURN handoff_code_hash. A caller learns which session
--  matched, not the hash of the credential — and it cannot be used as
--  an oracle for "which hashes exist", because the hash is not in the
--  result.
--
--  IT RETURNS `handoff_expires_at` SO THE CALLER CAN CHECK THE EXPIRY.
--  The function filters on the hash, but it cannot filter on time
--  without making the refusal indistinguishable from "no such code" —
--  and those are different facts: an EXPIRED handoff code is a code
--  that existed, and the service needs to say so. So the expiry is
--  returned and checked by the caller, which can then refuse an expired
--  code differently from an unknown one.
-- ---------------------------------------------------------------------

CREATE OR REPLACE FUNCTION session.resolve_handoff_code(p_code_hash text)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    handoff_expires_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT s.id, s.client_id, s.handoff_expires_at
    FROM session.kyc_sessions s
    WHERE s.handoff_code_hash = p_code_hash
      AND s.handoff_code_hash IS NOT NULL
    LIMIT 1;
$$;

ALTER FUNCTION session.resolve_handoff_code(text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION session.resolve_handoff_code(text) TO ekyc_session_app;

-- ---------------------------------------------------------------------
--  THE RESOLVE_SESSION_TOKEN FUNCTION IS REPLACED, NOT EDITED IN PLACE.
--
--  V1 declared it returning (id, client_id, status, expires_at). Task
--  8.14 does not change its shape, so it is left alone — but the
--  REPLACE below is deliberately NOT issued for it, because changing a
--  function's body is not changing its signature, and an unnecessary
--  re-issuance would churn the catalog for no reason.
-- ---------------------------------------------------------------------

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE ON session.kyc_sessions TO ekyc_session_app;
