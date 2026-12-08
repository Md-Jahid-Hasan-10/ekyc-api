-- =====================================================================
--  db/migration/client/V11__add_encrypted_webhook_secret.sql
--
--  THE SECRET HAS TO BE RECOVERABLE, AND THE HASH ALONE CANNOT DO IT.
--
--  -------------------------------------------------------------------
--  WHAT WAS WRONG
--
--  V8 created `client.webhook_endpoints` with a `secret_hash` column and
--  its header said:
--
--    "the boundary is the ENCRYPTED secret in the secret store, which is
--     what the platform signs with"
--
--  That secret store DOES NOT EXIST. It was described in a migration
--  header and in `WebhookService`'s javadoc, and nothing implemented it.
--
--  The consequence was not theoretical. The platform SIGNS each webhook
--  with the endpoint's secret, and the bank VERIFIES with the same
--  secret. The API handed the bank a plaintext ONCE at endpoint
--  creation and then kept only its hash — so the platform could not
--  reproduce the secret it had given the bank, and the worker signed
--  every tenant's delivery with a single platform-wide default instead.
--
--  So even with the worker's endpoint lookup wired, EVERY delivery would
--  have been REJECTED by the bank: the bank verifies with its own
--  per-endpoint secret, and the platform would be signing with a
--  different one.
--
--  -------------------------------------------------------------------
--  WHY THIS COLUMN IS THE SECRET STORE
--
--  It is. The design was documented and never built; this builds it,
--  in the only place that can hold it.
--
--  The secret is encrypted at rest with the platform's existing master
--  key (`EKYC_ENCRYPTION_MASTER_KEY`, AES-256-GCM, via the API's
--  `FieldEncryptionService`). The hash stays, and stays meaningful:
--  it answers "is the secret the caller presented the one we recorded?",
--  which is a comparison. The ciphertext answers the other question:
--  "what secret do we SIGN with?", which is a decryption.
--
--  A dump of this table now yields no signing key. The ciphertext is
--  only readable with the master key, which lives in the environment
--  and not in the database. That is the property V8's header claimed
--  and did not have.
--
--  -------------------------------------------------------------------
--  WHY THE CIPHERTEXT IS NULLABLE
--
--  Because the endpoints that already exist cannot be encrypted. Their
--  plaintext is GONE — the API generated it, handed it to the caller,
--  and kept only the hash. There is no way to recover it, and no way
--  to compute a ciphertext from a hash.
--
--  So an existing row has `secret_ciphertext IS NULL`, and the worker
--  treats a NULL ciphertext as "this endpoint cannot be signed for" —
--  which is the honest answer. A tenant with an endpoint created before
--  this migration has to create a new one, and gets a fresh secret.
--
--  This is recorded because the alternative — pretending the column is
--  NOT NULL and back-filling a placeholder — would silently sign every
--  delivery with a secret the bank does not know, and the failure would
--  look like a bank-side bug.
--
--  -------------------------------------------------------------------
--  WHY THE HASH COLUMN IS NOT DROPPED
--
--  Because it is still the check on what the CALLER presents, and that
--  check is independent of the signing path. Dropping it would remove a
--  defence that costs one indexed equality read.
--
--  -------------------------------------------------------------------
--  WHY NO NEW GRANT
--
--  The worker still has NO grant on the `client` schema, and still must
--  not have one — `init/02-worker-roles.sql` says so explicitly, and
--  the boundary is the architecture's, not an accident. The worker
--  reads the endpoint through a PORT — the API's `/internal/**` route —
--  which is already restricted to the platform's own network by
--  `GatewayConfiguration.InternalNetworkFilter`.
-- =====================================================================

ALTER TABLE client.webhook_endpoints
    ADD COLUMN secret_ciphertext bytea;

-- The column is written exactly once, at endpoint creation, by the
-- service that generates the secret. It is never updated: a new secret
-- means a new endpoint, because rotating it is a coordinated change
-- across two systems rather than a field update.
--
-- The comment says so where an operator will actually look for it.
COMMENT ON COLUMN client.webhook_endpoints.secret_ciphertext IS
    'The endpoint''s signing secret, encrypted at rest with the platform master key '
    '(AES-256-GCM). NULL for endpoints created before this column existed — their '
    'plaintext was never stored and cannot be recovered, so they cannot be signed for '
    'and must be re-created. This column IS the secret store V8''s header referred to.';

-- THE CONSTRAINT IS ONE-DIRECTIONAL, AND THE DIRECTION MATTERS.
--
-- A row that HAS a ciphertext must have a hash as well — the service
-- writes both together, and a ciphertext without a hash would mean the
-- consistency check had been lost.
--
-- But the REVERSE is deliberately NOT required. The rows that already
-- exist have a hash and NO ciphertext, because their plaintext was
-- never stored. A symmetric constraint would reject every one of them
-- — the ALTER would fail on a table that already holds data, and the
-- API would not start. So the constraint permits "hash without
-- ciphertext" and forbids "ciphertext without hash".
--
-- That is the honest shape of the migration: it adds a fact that did
-- not exist before, and it does not pretend the old rows have it.
ALTER TABLE client.webhook_endpoints
    ADD CONSTRAINT webhook_endpoints_secret_pair
    CHECK (secret_ciphertext IS NULL OR secret_hash IS NOT NULL);
