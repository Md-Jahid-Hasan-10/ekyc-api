-- =====================================================================
--  db/migration/shared/V12__create_webhook_delivery_log.sql
--
--  THE TENANT ADMIN'S DELIVERY LOG.
--
--  -------------------------------------------------------------------
--  WHY THIS TABLE LIVES IN `shared` AND NOT IN `webhook`
--
--  The authoritative delivery record is `webhook.webhook_deliveries`
--  and `webhook.delivery_attempts`, and it STAYS there — it belongs to
--  the worker, which owns the delivery engine.
--
--  But the Tenant Admin's screen has to show the delivery log: the
--  event id, the status, the attempt count, the last attempt, the
--  HTTP status, the error, the next retry — and let an
--  administrator retry a failed delivery. And the API has NO grant
--  on the `webhook` schema. That is not an accident: the API must not
--  be able to write a delivery, and the worker must not be able to
--  read a tenant's customer records.
--
--  So the API cannot read `webhook.webhook_deliveries` directly, and
--  the worker has no HTTP surface to serve them over.
--
--  `shared` is the platform's seam between deployables: the API owns
--  it, the worker holds INSERT and SELECT on `shared.outbox` for the
--  dead letter, and the audit consumer already writes across the
--  same seam. So the worker MIRRORS each delivery outcome into
--  `shared.webhook_delivery_log`, and the API reads it from there.
--
--  -------------------------------------------------------------------
--  WHY THE MIRROR IS NOT THE RECORD
--
--  The mirror is a READ MODEL. The worker's table remains the record
--  of truth for what was attempted, in what order, and with what
--  exact bytes. The mirror is what the tenant admin's screen reads,
--  and it deliberately carries:
--
--    * NO PAYLOAD. The payload IS the customer's personal data. A
--      screen that lists deliveries must not carry a copy of it, and
--      a table that could be dumped without care is a table that
--      eventually is.
--    * NO SECRET. The secret is not here at all.
--    * NO RESPONSE BODY. Only the STATUS CODE, which is the fact an
--      operator needs, and not the bank's error page.
--    * NO ENDPOINT SECRET, NO HEADER VALUES.
--
--  -------------------------------------------------------------------
--  WHY THE MIRROR IS TENANT-SCOPED
--
--  Every row carries `client_id` and the table carries default-deny
--  RLS with FORCE, exactly like every other tenant table in the
--  platform. A tenant admin sees their own deliveries and nobody
--  else's, and that is enforced by the database rather than by a
--  WHERE clause that a future edit could drop.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE TABLE.
--
--  `event_id` is the platform event's id — the idempotency key. The
--  UNIQUE constraint on (client_id, event_id) is what makes the
--  mirror idempotent: the worker writes the same row twice if it
--  retries, and the second write is refused rather than creating a
--  second log line.
--
--  `delivery_id` is the worker's own delivery row id, so the two
--  records can be correlated without either being able to read the
--  other's table.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS shared.webhook_delivery_log (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    client_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    event_id uuid NOT NULL,
    event_type text NOT NULL,
    status text NOT NULL,
    attempt_count integer NOT NULL DEFAULT 0,
    last_attempt_at timestamptz,
    next_attempt_at timestamptz,
    http_status integer,
    error text,
    endpoint_url text,
    correlation_id uuid,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT webhook_delivery_log_status_valid
        CHECK (status IN ('PENDING', 'PROCESSING', 'DELIVERED', 'FAILED')),
    CONSTRAINT webhook_delivery_log_attempt_count_valid
        CHECK (attempt_count >= 0),
    CONSTRAINT webhook_delivery_log_unique_event
        UNIQUE (client_id, event_id)
);

-- ---------------------------------------------------------------------
--  THE INDEX THE SCREEN READS BY.
--
--  The Tenant Admin's delivery log is "this tenant's deliveries, most
--  recent first". The unique index on (client_id, event_id) already
--  serves the tenant prefix; this one serves the ordering.
-- ---------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS webhook_delivery_log_client_recent_idx
    ON shared.webhook_delivery_log (client_id, created_at DESC);

-- ---------------------------------------------------------------------
--  THE UPSERT THE WORKER USES.
--
--  ON CONFLICT DO UPDATE, and not DO NOTHING: the worker's row
--  CHANGES as the delivery progresses (PENDING → DELIVERED), and a
--  mirror that only ever recorded the first write would show every
--  delivery as PENDING forever.
--
--  The unique constraint on (client_id, event_id) is what the
--  conflict target names, so the upsert is atomic and two workers
--  racing the same delivery cannot create two log lines.
-- ---------------------------------------------------------------------
-- (the statement lives in the worker's writer; the constraint above is
--  what it names)

-- ---------------------------------------------------------------------
--  ROW LEVEL SECURITY, AND THE SAME POLICY THE OTHER SHARED TABLES
--  CARRY.
--
--  `shared.outbox` carries the tenant policy; so does this.
-- ---------------------------------------------------------------------
ALTER TABLE shared.webhook_delivery_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE shared.webhook_delivery_log FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS tenant_isolation ON shared.webhook_delivery_log;

CREATE POLICY tenant_isolation ON shared.webhook_delivery_log
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------
--  THE GRANTS.
--
--  The API READS the mirror — it is the tenant admin's screen's
--  source. The API does NOT write it: the API never delivers a
--  webhook, and a role that could write a delivery log could forge a
--  history of deliveries that never happened.
--
--  The WORKER writes it — it is the thing that performs the
--  delivery, and the mirror is written at the same moment as the
--  authoritative row, in the same transaction.
--
--  The worker gets INSERT and UPDATE and NOT DELETE: a delivery log
--  is a history, and a role that could delete a row could erase the
--  evidence that a delivery failed.
-- ---------------------------------------------------------------------
GRANT USAGE ON SCHEMA shared TO ekyc_shared_app;
GRANT SELECT ON shared.webhook_delivery_log TO ekyc_shared_app;

GRANT USAGE ON SCHEMA shared TO ekyc_webhook_service;
GRANT SELECT, INSERT, UPDATE ON shared.webhook_delivery_log TO ekyc_webhook_service;

-- ---------------------------------------------------------------------
--  AND THE SHAPE IS ASSERTED.
--
--  `CREATE TABLE IF NOT EXISTS` is idempotent and SILENT about a
--  table that already existed with the wrong shape. So the shape is
--  checked here, where the failure is loud.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    status_check_count integer;
    unique_index_count integer;
    rls_enabled boolean;
    rls_forced boolean;
    policy_count integer;
    api_can_write boolean;
    worker_can_delete boolean;
BEGIN
    SELECT count(*) INTO status_check_count
      FROM pg_constraint
     WHERE conrelid = 'shared.webhook_delivery_log'::regclass
       AND contype = 'c'
       AND conname = 'webhook_delivery_log_status_valid';

    IF status_check_count <> 1 THEN
        RAISE EXCEPTION
            'shared.webhook_delivery_log must carry the status check constraint.';
    END IF;

    SELECT count(*) INTO unique_index_count
      FROM pg_constraint
     WHERE conrelid = 'shared.webhook_delivery_log'::regclass
       AND contype = 'u'
       AND conname = 'webhook_delivery_log_unique_event';

    IF unique_index_count <> 1 THEN
        RAISE EXCEPTION
            'shared.webhook_delivery_log must carry the UNIQUE (client_id, event_id) '
            'constraint — it is what makes the mirror idempotent.';
    END IF;

    SELECT relrowsecurity, relforcerowsecurity
      INTO rls_enabled, rls_forced
      FROM pg_class
     WHERE oid = 'shared.webhook_delivery_log'::regclass;

    IF NOT COALESCE(rls_enabled, false) OR NOT COALESCE(rls_forced, false) THEN
        RAISE EXCEPTION
            'shared.webhook_delivery_log must have row level security enabled AND forced.';
    END IF;

    SELECT count(*) INTO policy_count
      FROM pg_policies
     WHERE schemaname = 'shared'
       AND tablename = 'webhook_delivery_log'
       AND policyname = 'tenant_isolation';

    IF policy_count <> 1 THEN
        RAISE EXCEPTION
            'shared.webhook_delivery_log must carry exactly one tenant_isolation policy, '
            'found %', policy_count;
    END IF;

    SELECT has_table_privilege('ekyc_shared_app', 'shared.webhook_delivery_log',
                               'INSERT,UPDATE,DELETE') INTO api_can_write;

    IF COALESCE(api_can_write, false) THEN
        RAISE EXCEPTION
            'ekyc_shared_app must NOT be able to write shared.webhook_delivery_log — the '
            'API never delivers a webhook, and a role that could write a delivery log '
            'could forge a history of deliveries that never happened.';
    END IF;

    SELECT has_table_privilege('ekyc_webhook_service', 'shared.webhook_delivery_log',
                               'DELETE') INTO worker_can_delete;

    IF COALESCE(worker_can_delete, false) THEN
        RAISE EXCEPTION
            'ekyc_webhook_service must NOT hold DELETE on shared.webhook_delivery_log — a '
            'delivery log is a history, and a role that could delete a row could erase the '
            'evidence that a delivery failed.';
    END IF;
END $$;
