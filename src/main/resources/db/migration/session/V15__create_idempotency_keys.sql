-- =====================================================================
--  db/migration/session/V15__create_idempotency_keys.sql
--
--  THE IDEMPOTENCY RECORD — task 8.5.
--
--  -------------------------------------------------------------------
--  WHAT PROBLEM THIS SOLVES, IN THE BANK'S WORDS
--
--  A bank calls POST /api/v1/kyc-sessions. The network drops. The bank
--  does not know whether the platform created the session. So the bank
--  calls again — and now there are TWO sessions, and TWO handoff codes,
--  and the customer who receives the second code has no way to know
--  which journey is theirs.
--
--  The Idempotency-Key header is the bank's answer to "did my first
--  call go through?". The bank sends the same key with the retry, and
--  the platform returns the ORIGINAL session — the same sessionId, the
--  same handoff code, the same response — instead of creating a second
--  one.
--
--  -------------------------------------------------------------------
--  WHY THE KEY IS SCOPED TO (TENANT, KEY)
--
--  Because the key is CHOSEN BY THE CALLER, and the caller is a tenant.
--  Two tenants may both use the key "abc-123" — that is two different
--  requests, and they must not collide. A globally-unique key would
--  work too, but it would make the bank responsible for a namespace it
--  does not control, and one bank's careless key would refuse another
--  bank's request. The (client_id, key) pair is the natural scope: the
--  tenant's own namespace, enforced by the database.
--
--  -------------------------------------------------------------------
--  WHY THE UNIQUE CONSTRAINT IS THE MUTEX — AND WHY THE SERVICE CANNOT
--  DO THIS WITH A SELECT AND AN INSERT
--
--  The task's requirement is that the check-and-store be ATOMIC under
--  concurrency: "two simultaneous requests with the same key must
--  produce ONE session, not two".
--
--  A SELECT-then-INSERT has a window between the two statements, and the
--  window is exactly where a race lives. Five concurrent requests with
--  the same key would all find no record, all proceed, and all try to
--  insert — and a unique constraint would then abort FOUR of them with
--  an error rather than replaying their response.
--
--  So the constraint does two jobs at once:
--
--    1. It refuses the second insert. That is the mutual exclusion.
--    2. The refusal is HANDLED, not propagated: the loser reads the
--       stored response and returns it.
--
--  -------------------------------------------------------------------
--  WHY THE RECORD IS CLAIMED FIRST, AND THE SESSION CREATED SECOND
--
--  The record is written TWICE in one transaction: first to CLAIM the
--  key, then — by the winner only — to carry the response.
--
--  THE ORDER IS THE WHOLE DESIGN, AND IT WAS FOUND BY RUNNING.
--
--  The first version created the SESSION first and the record second.
--  It worked — every test passed, and the concurrency test reported one
--  session for five concurrent requests. But the reason it worked was
--  NOT the idempotency constraint.
--
--  All five requests carried the same customer reference, so the
--  session inserts collided with V1's partial unique index
--  (idx_kyc_sessions_active_customer — "one active session per
--  (tenant, customerReference)"). The losers were refused by THAT
--  index, and the idempotency constraint was never even reached.
--
--  Proving this was the only way to find it: the concurrency test was
--  re-run with the idempotency constraint REMOVED, and it still
--  passed. A test that passes with the mechanism it claims to test
--  deleted is not testing that mechanism.
--
--  So the claim comes FIRST. The unique constraint on
--  (client_id, idempotency_key) is then the FIRST thing a concurrent
--  request meets, and it is the thing that decides every race. Only
--  the winner ever reaches the session insert.
--
--  AND BOTH WRITES SHARE ONE TRANSACTION. The claim and the completed
--  record are the same unit of work: if the session insert fails, the
--  claim rolls back with it, and the key is free again. If the claim
--  commits, the session exists — because they committed together.
--
--  AND THE LOSER BLOCKS RATHER THAN RACES. The loser's INSERT hits the
--  unique constraint, and Postgres makes it WAIT on the winner's row
--  lock until the winner commits. Only then does the violation fire.
--  That is what makes the replay correct: by the time the loser reads
--  the stored response, the winner's transaction has committed and the
--  response is there to read.
--
--  -------------------------------------------------------------------
--  AND THE PROOF THAT THIS CONSTRAINT IS THE ONE DOING THE WORK
--
--  The task's mandated test — five simultaneous requests with the same
--  key produce one session — CANNOT PROVE THIS ON ITS OWN, and the
--  reason is worth recording because it is a trap, not an oversight.
--
--  All five requests carry the SAME customer reference, because they
--  are five retries of one request. So they also collide with V1's
--  partial unique index idx_kyc_sessions_active_customer ("one active
--  session per (tenant, customerReference)").
--
--  Deleting the constraint below does NOT make that test fail. The
--  customer index refuses the four losers instead, the idempotency
--  service catches that violation and replays the winner's record, and
--  the outcome is the same. The test passes with the mechanism it
--  claims to prove deleted.
--
--  So the test suite carries a SECOND concurrency test that removes the
--  confound: five simultaneous requests with the same key and FIVE
--  DIFFERENT customer references. Nothing but this constraint can
--  collapse those five into one session. With the constraint deleted,
--  that test creates FIVE sessions and fails; with it, it creates one.
--
--  That is the difference between a test that exercises a mechanism and
--  a test that PROVES one.
--
--  -------------------------------------------------------------------
--  WHY THE REQUEST FINGERPRINT IS STORED
--
--  The task says: "if the request body differs from the original for the
--  same key, that is a client error — return 409, do not silently return
--  the original".
--
--  That check needs something to compare against, and it is the
--  FINGERPRINT — a hash of the request's meaningful fields, not the raw
--  body. A hash is stored rather than the body because the body carries
--  a customer's email address, and the platform does not store customer
--  contact details in plaintext anywhere.
--
--  -------------------------------------------------------------------
--  WHY THE HANDOFF CODE IS STORED ENCRYPTED
--
--  Because the replayed response MUST contain the original handoff code.
--  The bank is told "a repeat returns the original session, the same
--  handoff code state, the same response" — and a handoff code that
--  cannot be replayed is not the original response.
--
--  The handoff code is a CREDENTIAL, and the platform stores the
--  session's copy of it hashed — because that copy is a LOOKUP, and a
--  lookup does not need the value back. The idempotency record's copy
--  is a different job: it is a REPLAY BUFFER, and a replay buffer needs
--  the value.
--
--  So it is encrypted with the same AES-256-GCM service the customer's
--  email uses, rather than stored in the clear and rather than hashed.
--  A dump of this table is not a list of live handoff codes.
--
--  -------------------------------------------------------------------
--  WHY THE TTL IS TWENTY-FOUR HOURS
--
--  Because a retry is a near-term event: the bank's request timed out
--  and it is retrying now, or its nightly reconciliation is replaying
--  yesterday's batch. Twenty-four hours covers both, and the record's
--  expiry is what lets the same key be used again the next day for what
--  is genuinely a new request.
--
--  The TTL IS NOT ENFORCED BY A JOB. It is enforced by the READ: a
--  record whose `expires_at` has passed is treated as absent, so the
--  next request with that key creates a new session. There is no
--  sweeper to forget to run.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43). The NULLIF(current_setting(
--  'app.client_id', true), '') expression is load-bearing in both
--  halves. A request with no tenant context sees ZERO rows.
--  Fail-closed.
-- =====================================================================

CREATE TABLE session.idempotency_keys (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this record belongs to.
    client_id uuid NOT NULL,

    -- The key the caller sent.
    --
    -- NOT hashed. The key is not a secret — it is a caller-chosen label
    -- for its own request — and the record has to be looked up BY it.
    -- The (client_id, idempotency_key) pair is the uniqueness scope, so
    -- the key alone is not identifying.
    idempotency_key text NOT NULL,

    -- A hash of the request's meaningful fields.
    --
    -- Stored so that a repeat with a DIFFERENT body can be refused with
    -- 409 rather than silently replaying the original's response. It is
    -- a SHA-256 of the normalised fields, so the customer's email is not
    -- recoverable from it.
    request_fingerprint text NOT NULL,

    -- The session this request created.
    --
    -- NULLABLE, AND THAT IS LOAD-BEARING.
    --
    -- The record is INSERTED FIRST — it is the CLAIM on the key, and the unique
    -- constraint on (client_id, idempotency_key) is the mutex. Only the winner
    -- creates a session, and the winner then UPDATES this row with the session's
    -- id, in the same transaction.
    --
    -- So the row is written twice: once to claim the key, and once to carry the
    -- response. Both writes are in the SAME transaction, so no other transaction
    -- ever sees the intermediate state — an uncommitted row is invisible to
    -- everybody else, and a reader only ever sees the completed row.
    --
    -- WHY THE CLAIM MUST COME FIRST, AND NOT THE SESSION.
    --
    -- If the session were created first, then two concurrent requests with the
    -- same key AND the same customer reference would BOTH try to insert a
    -- session — and the second would be refused by the "one active session per
    -- (tenant, customerReference)" index (V1's
    -- idx_kyc_sessions_active_customer), NOT by the idempotency constraint.
    --
    -- That would be the WRONG CONSTRAINT DECIDING THE RACE. The loser would get
    -- an error about a duplicate customer rather than the original session, and
    -- the idempotency rule would never have been exercised at all. Claiming the
    -- key FIRST means only the winner ever reaches the session insert, so the
    -- idempotency constraint is the one that decides every race.
    session_id uuid,

    -- The handoff code, ENCRYPTED.
    --
    -- The replay has to hand the bank back the ORIGINAL code, so the
    -- value itself is needed — which is why this column is ciphertext and
    -- not a hash. See the header for why.
    --
    -- NULLABLE for the same reason `session_id` is: the claim is written before
    -- the session exists.
    handoff_code_ciphertext bytea,

    -- The handoff URL's path — the session id and the base URL.
    --
    -- The base URL is a DEPLOYMENT setting, so it is captured with the
    -- response rather than rebuilt on replay: a replay must return the
    -- response the bank was given the FIRST time, not the one the
    -- platform would give today.
    handoff_base_url text,

    -- When the session expires.
    session_expires_at timestamptz,

    -- When this record stops being replayable.
    --
    -- The TTL. Enforced by the read, not by a sweeper.
    expires_at timestamptz NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- AT MOST ONE LIVE RECORD PER (TENANT, KEY).
    --
    -- This is the mutex. Everything about the task's concurrency
    -- requirement rests on this constraint.
    CONSTRAINT uq_idempotency_client_key UNIQUE (client_id, idempotency_key)
);

-- The replay lookup: "what did this key produce?".
CREATE INDEX idx_idempotency_client_key
    ON session.idempotency_keys (client_id, idempotency_key);

-- The expiry sweep, for the day the sweeper exists.
CREATE INDEX idx_idempotency_expires_at ON session.idempotency_keys (expires_at);

ALTER TABLE session.idempotency_keys ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.idempotency_keys FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON session.idempotency_keys
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
--
-- DELETE IS GRANTED, AND IT IS NEEDED FOR ONE REASON: reclaiming an EXPIRED record.
--
-- The unique constraint on (client_id, idempotency_key) covers a row whether it has
-- expired or not — a unique constraint cannot be conditional on now(). So a key whose
-- record has expired still OCCUPIES the constraint, and the next request with that key
-- cannot insert.
--
-- So the expired row is DELETED and replaced, in one transaction, by a request that
-- has already established that the record is no longer live. The DELETE's WHERE clause
-- requires the row to still be expired, so it cannot remove a live record.
--
-- Without the DELETE grant, the reclaim would fail with "permission denied for table
-- idempotency_keys" — which is what happened when this was first run.
--
-- UPDATE IS GRANTED, AND IT IS NEEDED BECAUSE THE RECORD IS WRITTEN TWICE.
--
-- The claim is an INSERT; the response is put on the SAME row by an UPDATE. So the
-- role needs UPDATE as well — and without it the completion failed with "permission
-- denied for table idempotency_keys", which is what happened when the claim-first
-- ordering was introduced.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON session.idempotency_keys TO ekyc_session_app;
