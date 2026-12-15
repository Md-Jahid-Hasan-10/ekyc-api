-- =====================================================================
--  db/migration/client/V37__create_tenant_webhook_config.sql
--
--  THE TENANT'S SINGLE WEBHOOK CONFIGURATION.
--
--  -------------------------------------------------------------------
--  WHY THIS TABLE EXISTS ALONGSIDE client.webhook_endpoints
--
--  There are two shapes in this platform and they answer different
--  questions:
--
--    * `client.webhook_endpoints` — MANY endpoints per tenant, each
--      with its own URL, its own secret and its own event list. It
--      is the general-purpose integration surface: a tenant may
--      subscribe to `case.submitted` on one endpoint and
--      `case.decided` on another.
--
--    * `client.tenant_webhook_config` — ONE configuration per
--      tenant, describing the tenant's PRIMARY integration: is it on,
--      where does it go, what is the secret, and when did it last
--      work.
--
--  The task this migration serves asks for a Tenant Admin screen with
--  an enable toggle, a URL, a secret, a Save button, a Test button
--  and the last successful and failed delivery. That is a SINGLE
--  THING, not a list of things, and it is the thing the tenant admin
--  thinks of as "my webhook".
--
--  So this table holds the single configuration, and it points at an
--  ENDPOINT row rather than duplicating one. The endpoint row stays
--  the single place where a URL and a secret live; this table holds
--  the enabled flag, the "which endpoint is the primary" pointer,
--  and the delivery-status summary the screen shows.
--
--  -------------------------------------------------------------------
--  WHY THE SECRET IS NOT HERE
--
--  The secret stays in `client.webhook_endpoints.secret_ciphertext`
--  and `secret_hash`. Duplicating it would mean two ciphertexts to
--  keep in step, and a rotation that updated one and not the other
--  would leave the tenant signing with a secret the bank has
--  discarded. This table REFERENCES the endpoint; the secret is
--  reached through it.
--
--  -------------------------------------------------------------------
--  WHY THE DELIVERY STATUS IS A SUMMARY AND NOT A COPY
--
--  `last_success_at`, `last_failure_at` and the counters are a
--  DENORMALISED SUMMARY of the worker's `webhook.webhook_deliveries`
--  table. The authoritative record is the delivery table — it has
--  every attempt, every status code, every error. The summary here
--  exists so the Tenant Admin's configuration screen can show
--  "last successful delivery" and "last failed delivery" without
--  the API reading the worker's schema (which it has no grant on,
--  and must not have: the worker's delivery records are the worker's).
--
--  The summary is refreshed by the API when it reads the worker's
--  delivery feed, so it is eventually consistent, not exact. That is
--  the right trade: the screen shows an operator's summary, and the
--  delivery log — read from the worker's own feed — shows the exact
--  record.
--
--  -------------------------------------------------------------------
--  WHY THE COUNTS CAN BE NULL
--
--  A tenant that has never had a delivery has no count, and NULL
--  says "nothing has happened yet" while 0 says "something happened
--  and all of it failed". Those are different facts and the screen
--  shows them differently.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE TABLE.
--
--  `endpoint_id` REFERENCES `client.webhook_endpoints` with
--  ON DELETE SET NULL: deleting the endpoint leaves the
--  configuration, and the configuration then reads as "enabled but
--  with nowhere to send" — which the screen reports — rather than
--  disappearing with the endpoint and taking the tenant's enable
--  toggle with it.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS client.tenant_webhook_config (
    client_id uuid PRIMARY KEY REFERENCES client.clients (id) ON DELETE CASCADE,
    enabled boolean NOT NULL DEFAULT false,
    endpoint_id uuid REFERENCES client.webhook_endpoints (id) ON DELETE SET NULL,
    last_success_at timestamptz,
    last_failure_at timestamptz,
    success_count integer,
    failure_count integer,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT tenant_webhook_config_counts_valid
        CHECK ((success_count IS NULL OR success_count >= 0)
           AND (failure_count IS NULL OR failure_count >= 0))
);

-- ---------------------------------------------------------------------
--  AND THE SUMMARY IS ASSERTED TO EXIST.
--
--  `CREATE TABLE IF NOT EXISTS` is idempotent, so a re-run is a
--  no-op — but it is ALSO silent about a table that already existed
--  with the wrong shape, and a silent wrong shape is a wrong shape
--  the Java code will discover at runtime.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    enabled_type text;
    endpoint_type text;
BEGIN
    SELECT data_type INTO enabled_type
      FROM information_schema.columns
     WHERE table_schema = 'client'
       AND table_name = 'tenant_webhook_config'
       AND column_name = 'enabled';

    SELECT data_type INTO endpoint_type
      FROM information_schema.columns
     WHERE table_schema = 'client'
       AND table_name = 'tenant_webhook_config'
       AND column_name = 'endpoint_id';

    IF enabled_type IS NULL THEN
        RAISE EXCEPTION
            'client.tenant_webhook_config.enabled must exist — the Tenant Admin''s '
            'enable toggle reads and writes it.';
    END IF;

    IF enabled_type <> 'boolean' THEN
        RAISE EXCEPTION
            'client.tenant_webhook_config.enabled must be boolean, is %', enabled_type;
    END IF;

    IF endpoint_type IS NULL THEN
        RAISE EXCEPTION
            'client.tenant_webhook_config.endpoint_id must exist — the configuration '
            'points at the endpoint that holds the URL and the secret.';
    END IF;

    IF endpoint_type <> 'uuid' THEN
        RAISE EXCEPTION
            'client.tenant_webhook_config.endpoint_id must be uuid, is %', endpoint_type;
    END IF;
END $$;

-- ---------------------------------------------------------------------
--  ROW LEVEL SECURITY, AND THE SAME POLICY THE OTHER TABLES CARRY.
--
--  The tenant admin may read and write THEIR OWN configuration and
--  nobody else's. The policy is the enforcement, exactly as it is on
--  `client.webhook_endpoints` — and this table is on the CLIENT
--  schema, so the role that owns it is the client role.
-- ---------------------------------------------------------------------
ALTER TABLE client.tenant_webhook_config ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_webhook_config FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS tenant_isolation ON client.tenant_webhook_config;

CREATE POLICY tenant_isolation ON client.tenant_webhook_config
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------
--  THE GRANTS.
--
--  The client role owns the schema, so it needs the table's
--  privileges. SELECT, INSERT, UPDATE and DELETE — and NOT the
--  TRUNCATE privilege, which the platform does not grant on any
--  tenant table: a truncate is not tenant-scoped, so a role that
--  could truncate this table could truncate every tenant's.
-- ---------------------------------------------------------------------
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_webhook_config TO ekyc_client_app;

-- ---------------------------------------------------------------------
--  AND THE POLICY IS ASSERTED TO BE IN FORCE.
--
--  The migration's own job is to leave a table that is actually
--  tenant-isolated, not one that merely looks like it is. So the
--  shape is checked here, where the failure is loud.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    rls_enabled boolean;
    rls_forced boolean;
    policy_count integer;
    truncate_granted boolean;
BEGIN
    SELECT relrowsecurity, relforcerowsecurity
      INTO rls_enabled, rls_forced
      FROM pg_class
     WHERE oid = 'client.tenant_webhook_config'::regclass;

    IF NOT COALESCE(rls_enabled, false) THEN
        RAISE EXCEPTION
            'client.tenant_webhook_config must have row level security enabled.';
    END IF;

    IF NOT COALESCE(rls_forced, false) THEN
        RAISE EXCEPTION
            'client.tenant_webhook_config must have row level security FORCED.';
    END IF;

    SELECT count(*) INTO policy_count
      FROM pg_policies
     WHERE schemaname = 'client'
       AND tablename = 'tenant_webhook_config'
       AND policyname = 'tenant_isolation';

    IF policy_count <> 1 THEN
        RAISE EXCEPTION
            'client.tenant_webhook_config must carry exactly one tenant_isolation '
            'policy, found %', policy_count;
    END IF;

    SELECT has_table_privilege('ekyc_client_app', 'client.tenant_webhook_config',
                               'TRUNCATE') INTO truncate_granted;

    IF COALESCE(truncate_granted, false) THEN
        RAISE EXCEPTION
            'ekyc_client_app must NOT hold TRUNCATE on '
            'client.tenant_webhook_config — a truncate is not tenant-scoped.';
    END IF;
END $$;
