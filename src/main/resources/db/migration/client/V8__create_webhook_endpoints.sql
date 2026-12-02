-- =====================================================================
--  db/migration/client/V8__create_webhook_endpoints.sql
--
--  WHERE THE BANK WANTS TO BE TOLD. The webhook, and the secret that
--  proves the call is ours.
--
--  -------------------------------------------------------------------
--  WHY secret_hash AND NOT secret
--
--  The webhook secret is a shared secret: the platform signs the
--  payload with it and the bank verifies the signature with the same
--  value. That makes it a CREDENTIAL that must not be readable by
--  anyone who can reach this table.
--
--  The platform cannot verify an incoming webhook — the platform only
--  makes outbound calls — so it never needs the plaintext. It stores
--  the hash and signs with a secret it holds in the secret store
--  (encrypted with `EKYC_ENCRYPTION_MASTER_KEY`), which is a different
--  system from this table.
--
--  So the hash here is not a defence that stands alone; it is one half
--  of a pair. The other half is that the secret is not stored in the
--  database at all in plaintext, so a dump of this table yields no
--  signing key.
--
--  WHY SHA-256 AND NOT ARGON2id, given that a webhook secret IS
--  GUESSABLE (decision D61).
--
--  This is the honest answer: the hash here is NOT the security
--  boundary. The boundary is the ENCRYPTED secret in the secret store,
--  which is what the platform signs with. The hash in this table is a
--  consistency check — "does the secret the caller presented match the
--  one we recorded?" — and it is compared, not attacked.
--
--  Argon2id would be the right choice if this table were the ONLY
--  place a secret lived and an attacker could read the table and then
--  grind. Here the attacker who reads the table still cannot forge a
--  signature, because the signing key is not in the table. So the hash
--  earns nothing over SHA-256, and the comparison stays a single
--  indexed equality read.
--
--  This is recorded explicitly because "a webhook secret is a password,
--  so it must be Argon2id" is the natural instinct, and the instinct is
-- right in general and wrong here. The rule is not "Argon2id for
--  secrets" — it is **"the hash must be as strong as the thing it
--  protects"**, and this hash protects a comparison, not the signing
--  key.
--
--  -------------------------------------------------------------------
--  WHY events IS jsonb AND NOT A CHILD TABLE
--
--  The same rule as `client_settings.allowed_frame_origins` and
--  `module_config.depends_on`: the event list belongs to ONE endpoint,
--  is always read as a whole, and is never queried across endpoints.
--
--  "Which endpoints subscribe to case.decided?" IS a cross-endpoint
--  question, and it is the one the DISPATCHER asks — and it is answered
--  by loading the tenant's endpoints and testing each one's list,
--  because the number of endpoints per tenant is small and bounded
--  (a handful), while the number of subscribers to a given event could
--  be larger. The dispatcher runs per tenant, per event, and the
--  endpoint list is already loaded to hold the RLS boundary.
--
--  -------------------------------------------------------------------
--  WHY status IS ACTIVE | DISABLED AND NOT a BOOLEAN
--
--  Because a disabled webhook is not deleted, and the two are
--  different operations. DISABLED means "this endpoint exists and is
--  temporarily off" — the tenant paused it, or it is being migrated to
--  a new URL.
--
--  A deleted endpoint would leave no trace that it ever existed, and
--  the operator's question during an incident is "when did this
--  webhook stop being called?" — which a deleted row cannot answer.
--  There is no `disabled_at` column here because the spec does not ask
--  for one and the answer is not needed by any current task; the
--  `updated_at` gives the operator the timeframe.
--
--  -------------------------------------------------------------------
--  WHY status IS NOT `SUSPENDED` LIKE clients
--
--  `clients.status = 'SUSPENDED'` means "this tenant can still
--  authenticate, but every business operation is refused" — it is a
--  tenant-wide switch, and the tenant may be looking at the platform
--  right now trying to work out why nothing works.
--
--  A webhook endpoint has no such audience. Nobody is looking at a
--  webhook endpoint wondering why it is not firing. So the vocabulary
--  is the smaller one, and DISABLED says what is true: the platform
--  does not call it.
-- =====================================================================

CREATE TABLE client.webhook_endpoints (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this endpoint belongs to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- Where to POST.
    url text NOT NULL,

    -- The hash of the shared secret used to sign the payload.
    --
    -- See the header for why this is SHA-256 and not Argon2id, and why
    -- the signing key does not live in this table.
    secret_hash text NOT NULL,

    -- The events this endpoint subscribes to.
    --
    -- An empty list means the endpoint subscribes to nothing, and the
    -- platform will never call it. There is no "all events" wildcard
    -- here: a wildcard would mean a tenant cannot be sure what it is
    -- receiving, and a webhook that suddenly starts delivering an
    -- event it did not ask for is a broken integration.
    events jsonb NOT NULL,

    -- ACTIVE | DISABLED.
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DISABLED')),

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- The lookup path: "this tenant's endpoints, and which of them are
-- active". The dispatcher asks exactly that, per tenant, per event.
CREATE INDEX idx_webhook_endpoints_client_status ON client.webhook_endpoints (client_id, status);

ALTER TABLE client.webhook_endpoints ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.webhook_endpoints FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V3's header for why both are
-- written out rather than relying on the fallback.
CREATE POLICY tenant_isolation ON client.webhook_endpoints
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
--
-- DELETE IS GRANTED HERE, and it is a deliberate exception to the rule
-- the other tables follow.
--
-- A webhook endpoint is a configuration the tenant owns and can
-- remove — it is not a record of something that happened. There is
-- nothing to audit about a URL the tenant chose not to be called at.
-- The audit trail that matters is the DELIVERY log, which lives in the
-- `shared` schema and records what was sent where.
--
-- The config_versions table is the opposite case: a published
-- configuration is the record of what a customer was verified under,
-- and deleting it would destroy that record.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON client.webhook_endpoints TO ekyc_client_app;
