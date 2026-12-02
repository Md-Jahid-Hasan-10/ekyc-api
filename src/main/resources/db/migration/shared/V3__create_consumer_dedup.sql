-- =====================================================================
--  db/migration/shared/V3__create_consumer_dedup.sql  —  task 5.4
--
--  THE CONSUMER DEDUP TABLE. The idempotency ledger.
--
--  -------------------------------------------------------------------
--  ONE TABLE FOR EVERY MODULE
--
--  There is no `document.consumer_dedup`, no `ocr.consumer_dedup`, no
--  per-module dedup table. There is ONE table here, keyed by
--  consumer_name. That is decision D15.
--
--  The reason is that the dedup ledger is keyed by the CONSUMER, and a
--  consumer is a thing in the worker, not a thing in a schema. The
--  worker has nine modules that consume events, and all nine record
--  what they have processed in the same place. Nine tables would mean
--  nine migrations, nine grants, and nine places for a drift to hide.
--
--  -------------------------------------------------------------------
--  THE PRIMARY KEY IS THE DEDUPLICATION MECHANISM — IT IS NOT A NICETY
--
--  The consumer's decision IS the outcome of the INSERT:
--
--      INSERT INTO shared.consumer_dedup (consumer_name, event_id, client_id)
--      VALUES (?, ?, ?)
--      ON CONFLICT (consumer_name, event_id) DO NOTHING
--
--  If the insert succeeds, the event is new. If it conflicts, the event
--  has already been processed. There is no SELECT-then-INSERT and no
--  application-level check — the database IS the check.
--
--  That is why the key must be exactly `(consumer_name, event_id)`:
--
--    - on `event_id` ALONE: the same event delivered to two different
--      consumers would collide. The second consumer would skip an event
--      it has never seen. One event, two modules, one of them silently
--      drops it.
--
--    - on `event_id` PLUS `client_id`: the dedup becomes per-tenant, so
--      the same event id arriving under two tenants would be processed
--      twice — and tenant-scoped idempotency is not the requirement.
--      The event id is already globally unique (it is the envelope's
--      idempotency key, decision D16).
--
--  Neither mistake announces itself. The first loses work; the second
--  duplicates it.
--
--  -------------------------------------------------------------------
--  WHY client_id IS HERE EVEN THOUGH IT IS NOT IN THE KEY
--
--  Because the table carries a tenant column, it is a tenant-scoped
--  table, and therefore it gets the same RLS policy as every other one.
--  The column is there so a consumer can scope its ledger by tenant —
--  and the policy is there so one tenant's ledger is not readable by
--  another.
--
--  -------------------------------------------------------------------
--  WHY THE POLICY IS HERE AND NOT IN A CENTRAL FILE
--
--  Same reason as shared.outbox. A table and its policy in one
--  migration cannot drift apart. See decision D43 and
--  init/02-rls-policies.sql's pointer to task 5.4.
--
--  -------------------------------------------------------------------
--  WHY NO DELETE FOR THE WORKER ROLE
--
--  The retention job in task 5.10 deletes rows older than the retention
--  period. That job needs DELETE. That is a SEPARATE grant, applied by
--  a later migration, and it is a change to the API's migration — a PR
--  to the API's owner, not a change here.
--
--  Until it lands, this table grows without bound. That is a known,
--  accepted gap, and it is the right way round: an over-large table is
--  a smaller problem than a consumer role that can erase the record of
--  which events it has processed. A consumer that could DELETE could
--  reprocess every event it has already handled — which for a
--  liveness or screening consumer means re-running a paid check, and
--  for a notification consumer means sending every message again.
-- =====================================================================

CREATE TABLE shared.consumer_dedup (
    consumer_name text NOT NULL,
    event_id uuid NOT NULL,
    client_id uuid NOT NULL,
    processed_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_name, event_id)
);

ALTER TABLE shared.consumer_dedup ENABLE ROW LEVEL SECURITY;
ALTER TABLE shared.consumer_dedup FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON shared.consumer_dedup
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The worker role gets INSERT and SELECT only.
--
-- INSERT is the deduplication mechanism — the consumer's decision IS the
-- insert's outcome. SELECT is there so a consumer can look up what it
-- has already processed.
--
-- NEVER UPDATE, NEVER DELETE, and no DDL rights. The worker does not
-- own this schema.
GRANT INSERT, SELECT ON shared.consumer_dedup TO ekyc_shared_app;

-- The owner role, for the same reason as shared.outbox: when the
-- migration is applied by the administrative role rather than by
-- ekyc_shared_owner, the table's owner is not the publisher, so the
-- privileges are stated explicitly.
GRANT SELECT, INSERT ON shared.consumer_dedup TO ekyc_shared_owner;

-- A lookup index on the processed_at column for the task 5.10 retention
-- job. The job scans by age, and without this it would be a sequential
-- scan of a table that only ever grows.
--
-- The index is NOT partial: the retention job deletes OLD rows, so the
-- rows it cares about are exactly the ones a partial index would have
-- excluded.
CREATE INDEX idx_consumer_dedup_processed_at ON shared.consumer_dedup (processed_at);
