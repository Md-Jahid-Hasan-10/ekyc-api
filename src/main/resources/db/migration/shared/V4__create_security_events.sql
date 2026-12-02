-- =====================================================================
--  db/migration/shared/V4__create_security_events.sql  —  task 4.15
--
--  THE SECURITY EVENTS. The refusals.
--
--  -------------------------------------------------------------------
--  WHY THIS TABLE EXISTS, AND WHY IT IS NOT IN THE `client` SCHEMA
--
--  Task 4.15 (scenario #2) requires five things, and four of them are
--  refusals:
--
--    * a SANDBOX credential presented to a PRODUCTION service is rejected;
--    * a PRODUCTION credential presented to a SANDBOX service is rejected;
--    * a sandbox credential can never resolve a production client_id;
--    * the TenantContext's environment always matches the credential's;
--    * AND THE REJECTED ATTEMPT IS AUDITED.
--
--  That last one is the reason this table exists. The trail that
--  exists today — `client.client_change_audit` — cannot hold a
--  rejection, for a reason that is structural rather than a matter
--  of taste:
--
--    * its `client_id` is NOT NULL and REFERENCES client.clients;
--    * its RLS policy is `client_id = current_setting('app.client_id')`;
--    * and a CROSS-ENVIRONMENT REJECTION HAS NO TENANT. That is the
--      whole point of the refusal: the credential was NOT resolved to
--      a tenant, because it belongs to a different world. Writing it
--      under the credential's own tenant would be a lie — it would say
--      "tenant X tried something", when what actually happened is
--      "a credential that CLAIMS to be tenant X's was refused before
--      it could reach anything".
--
--  So the rejection is recorded WITHOUT a tenant, and a table whose
--  rows have no tenant cannot live behind a tenant-isolation policy.
--  It lives in `shared` — the platform's own schema, the one the API
--  owns — and it is read by an OPERATOR, not by a tenant.
--
--  -------------------------------------------------------------------
--  WHY THE TABLE IS CALLED `security_events` AND NOT `rejected_keys`
--
--  Because the table is not only about rejected keys. The same table
--  is the natural home for the platform's other refusals — a revoked
--  key presented, an expired key presented, a key that does not
--  exist. They are all the same shape: a credential was presented,
--  it did not qualify, and the platform wants to know that it
--  happened. Naming the table for the ONE case it holds today would
--  make the next case need a second table, and two tables for one
--  kind of fact is two places for the fact to be missed.
--
--  -------------------------------------------------------------------
--  WHY THE CREDENTIAL IS DESCRIBED AND NOT STORED
--
--  The row records the key's IDENTIFIER and the key's PREFIX — the
--  twelve-character human-facing label — and NEVER the key material.
--  The prefix is deliberately readable (it is how an operator tells
--  "which of these six keys is the sandbox one?" apart), and the
--  identifier is a uuid. The hash is NOT stored here either: the
--  resolver already knows the hash, but a hash in a table an operator
--  reads by eye is a credential-shaped value in a place where it does
--  not belong, and the hash's only use here would be to look the key
--  up — which the identifier already does.
--
--  -------------------------------------------------------------------
--  WHY THERE IS NO RLS POLICY HERE, AND WHY THAT IS SAFE
--
--  Every other table in this platform is behind a tenant-isolation
--  policy. This one is not, and the reason is that it is not a
--  TENANT-SCOPED table — it is a PLATFORM-SCOPED one. The rows
--  describe attempts against the platform, not changes to a tenant's
--  configuration.
--
--  The safety argument is the GRANT, and it is the same argument
--  that governs `shared.outbox`:
--
--    * the API WRITES the rows (the API is the thing refusing);
--    * the worker READS them (the operator console is the worker's
--      job, and the worker is what the platform's operators query);
--    * and the API does NOT read them back through this role in a way
--      that would expose one tenant's rows to another tenant.
--
--  The API's role in this schema is `ekyc_shared_owner` — it OWNS
--  `shared` (decision D39), and it is the role the API's `shared`
--  APPLICATION pool connects as, not only the DDL one. `ekyc_shared_app`
--  is the WORKER's strictly-smaller role: it may SELECT these rows and
--  may never write them, because a row it could write would be a row
--  that could be forged.
--
--  So the owner bypasses RLS (there is no policy here to bypass) but
--  does NOT bypass GRANTs — which is what keeps the worker read-only.
--
--  MEASURED, and it matters: the API's `shared` pool connects as
--  `ekyc_shared_owner`, NOT as `ekyc_shared_app`. The `ekyc_shared_app`
--  role has SELECT only, so a write through it fails with
--  "permission denied for table security_events" — and because the
--  recorder swallows its own failures, the refusal would be CORRECT and
--  the AUDIT SILENTLY ABSENT. The first run of
--  `SandboxProductionBoundaryIT` found exactly that.
--
--  -------------------------------------------------------------------
--  WHY `attempted_at` IS NOT `changed_at`
--
--  Because nothing here changed. The other trail's columns describe
--  a transition — a value before and a value after. This one records
--  an EVENT: a credential was presented, at a moment, and it was
--  refused. There is no "old value" and no "new value", and a
--  table with two columns that are always NULL is a table whose
--  shape is lying about its contents.
-- =====================================================================

CREATE TABLE shared.security_events (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- WHAT KIND OF EVENT THIS IS.
    --
    -- A closed set, so a reader can enumerate the possibilities rather
    -- than pattern-match on prose. The values are the refusals the
    -- platform's credential resolution can make.
    event_type text NOT NULL CHECK (
        event_type IN (
            'ENVIRONMENT_MISMATCH',
            'KEY_REVOKED',
            'KEY_EXPIRED',
            'KEY_GRACE_WINDOW_CLOSED',
            'KEY_UNKNOWN',
            'KEY_MALFORMED'
        )
    ),

    -- THE CREDENTIAL THAT WAS PRESENTED.
    --
    -- NULLABLE, because not every refusal knows which key it was. A
    -- key that does not exist has no id, and a header that carried
    -- nothing has no prefix — and recording a made-up id for those
    -- would put a false reference in a table operators query.
    --
    -- NEVER the key material, and never the hash. See the header.
    key_id uuid,
    key_prefix text,

    -- WHICH ENVIRONMENT THE CREDENTIAL CLAIMED, AND WHICH ONE THE
    -- SERVICE WAS SERVING.
    --
    -- BOTH are recorded, and the reason is that a mismatch between
    -- them is only interesting if you can see both sides. A row that
    -- said only "a key was refused" would leave the operator to guess
    -- whether a sandbox key wandered into production or a production
    -- key wandered into a sandbox — and those two have different
    -- causes and different urgencies.
    --
    -- NULLABLE, because the refusals that are not about the
    -- environment may not resolve a credential's environment at all.
    credential_environment text CHECK (
        credential_environment IN ('SANDBOX', 'PRODUCTION')
    ),
    service_environment text NOT NULL CHECK (
        service_environment IN ('SANDBOX', 'PRODUCTION')
    ),

    -- THE TENANT THE CREDENTIAL CLAIMED TO BELONG TO.
    --
    -- NULLABLE and NOT a foreign key, for the same reason
    -- `client_change_audit.actor_id` is a reference rather than a
    -- constraint: a cross-schema reference couples two modules at the
    -- DATABASE level, and the rule is "no foreign keys ACROSS a schema
    -- boundary".
    --
    -- It is the tenant the credential CLAIMS — which is why it may
    -- point at a tenant that is in the other environment, and why it
    -- may be null when the credential named no tenant at all.
    claimed_client_id uuid,

    -- THE CORRELATION ID OF THE REJECTED REQUEST.
    --
    -- The same joining key the rest of the platform uses, and the same
    -- type — `text`, not `uuid`. `CorrelationIdFilter` TRUSTS an
    -- inbound `X-Correlation-Id` and sanitises it rather than
    -- rejecting it, so the value is any printable string and a uuid
    -- column would throw on a perfectly legitimate request — a 500 on
    -- an audit write, which is the trail breaking exactly when there
    -- is something worth trailing.
    correlation_id text NOT NULL,

    -- The request's path, so the operator can see WHAT was attempted.
    attempted_path text,

    -- WHEN.
    attempted_at timestamptz NOT NULL DEFAULT now()
);

-- The operator's question: "what was refused, and when?"
--
-- The newest-first ordering is the order the operator reads it in, so
-- the index carries the time DESC.
CREATE INDEX idx_security_events_time
    ON shared.security_events (attempted_at DESC);

-- The narrower question: "every ENVIRONMENT_MISMATCH for this key".
-- The key id is in the index because the operator investigating a
-- compromised key asks about ONE key.
CREATE INDEX idx_security_events_key
    ON shared.security_events (key_id, attempted_at DESC);

-- The correlation-id lookup, which joins a refusal to the rest of the
-- request's evidence — the same join the configuration trail offers.
CREATE INDEX idx_security_events_correlation
    ON shared.security_events (correlation_id);

-- The API WRITES the rows. It is the thing refusing, so it is the
-- thing that knows.
GRANT INSERT, SELECT ON shared.security_events TO ekyc_shared_owner;

-- The WORKER READS them. The operator console is the worker's job, and
-- this is where an operator looks to answer "was anything trying to
-- reach production from the sandbox?".
--
-- SELECT only. The worker never writes here — it did not make the
-- refusal, and a row it could write would be a row that could be
-- forged.
GRANT SELECT ON shared.security_events TO ekyc_shared_app;
