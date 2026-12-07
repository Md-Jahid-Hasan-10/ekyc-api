-- =====================================================================
--  db/migration/shared/V1__create_outbox.sql  —  task 5.4
--
--  THE OUTBOX. The only intentional cross-deployable write in the system.
--
--  -------------------------------------------------------------------
--  WHY THIS IS THE ONLY CROSS-DEPLOYABLE WRITE
--
--  Every other table in the platform lives in exactly one schema and is
--  written by exactly one deployable. This one is different, and the
--  difference is deliberate.
--
--  The API produces events. The worker consumes them. Between those two
--  facts there is a gap: a message published to Kafka can be lost if the
--  broker is down, and a database write that has not yet been published
--  has already succeeded. Publishing first means a crash between the two
--  loses the event; writing first means a crash between the two leaves
--  a row nobody has published.
--
--  The outbox resolves that: the event is written to Postgres in the same
--  transaction as the state change that caused it, and a separate
--  publisher moves it to Kafka afterwards. The API never talks to Kafka
--  for its own events — it writes a row, and the worker-side publisher
--  does the publishing. So the two deployables share ONE table, and that
--  is the whole of the cross-deployable surface.
--
--  -------------------------------------------------------------------
--  WHY THE POLICY IS IN THIS FILE AND NOT A CENTRAL ONE
--
--  Because a policy written in a central file and a table written in a
--  migration can drift apart. The table gets created, the policy file
--  gets forgotten, and the result is a table that returns EVERY
--  tenant's rows to anyone holding the module's role — with no error,
--  no warning, and no test that fails.
--
--  In the same migration, the table and its policy apply in one
--  transaction, or not at all. See decision D43 and MASTER.md's rule 5
--  ("RLS policies live in the owning migration").
--
--  init/02-rls-policies.sql is a POINTER file that creates nothing, and
--  it says so: "shared.outbox and shared.consumer_dedup — task 5.4. Both
--  carry client_id so a consumer can scope by tenant, and both get the
--  same policy." This file is where that promise is kept.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Without FORCE, the table's OWNER bypasses its own policy. And the
--  owner is not some theoretical role — it is the role the migrations
--  run as, and in a deployment where the app connects as the owner,
--  it is the role the APPLICATION connects as. ENABLE alone would
--  mean: the role the application uses is the one role that can see
--  everything.
--
--  -------------------------------------------------------------------
--  WHY NULLIF(current_setting('app.client_id', true), '')
--
--  Three cases, and the expression has to handle all of them:
--
--    - the setting IS set   -> 'abc-123'::uuid -> matches the tenant's rows
--    - the setting is ''     -> NULLIF -> NULL -> matches nothing
--    - the setting is unset  -> current_setting(..., true) returns NULL
--                             -> NULLIF(NULL, '') -> NULL -> matches nothing
--
--  The last two are the FAIL-CLOSED cases, and they are the point. A
--  session with no tenant context sees ZERO rows. Not every row, and
--  not an error — zero rows. The difference between "no tenant set"
--  and "tenant not found" is invisible from the application's side,
--  and that is exactly what makes fail-closed the right default.
--
--  BOTH halves are load-bearing, and this was measured rather than
--  assumed (decision D43):
--
--    - the `true` (missing_ok) handles a FRESH connection, where the
--      setting was never set and current_setting returns NULL. Without
--      it, current_setting RAISES instead of returning NULL.
--    - the NULLIF handles a REUSED connection, where a previous
--      transaction's setting was reset to the EMPTY STRING by the
--      commit. Without the NULLIF, casting '' to uuid raises
--      "invalid input syntax for type uuid" — a fail-OPEN failure
--      dressed as a fail-closed one: the request errors instead of
--      returning nothing.
--
--  -------------------------------------------------------------------
--  THE GRANTS — TWO ROLES, AND THE ONE THAT MATTERS MOST
--
--  `shared` has TWO roles (decision D39):
--
--    ekyc_shared_owner  The API's role. OWNS this schema. It runs these
--                       migrations, it publishes the outbox rows, and it
--                       must be able to UPDATE them. It is NOT the
--                       superuser — the API must not hold superuser
--                       rights over the whole database.
--
--    ekyc_shared_app    The WORKER's role. Strictly smaller. It writes
--                       new outbox rows and it reads them back. It never
--                       updates and never deletes.
--
--  The publisher is `ekyc_shared_owner`, NOT a third role. The worker
--  has ONE owner identity (`ek_admin`) across all ten of its schemas, so
--  its DDL fixtures name a role called `ekyc_shared_publisher` — but
--  that role does not exist, and creating it would give the publisher
--  rights without an owner. The publisher's UPDATE rights come from
--  owning the table, which is what D39 already established.
--
--  So: the writer role gets INSERT + SELECT, and the owner role gets
--  everything. The asymmetry is the point.
-- =====================================================================

CREATE TABLE shared.outbox (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    event_id uuid NOT NULL UNIQUE,        -- the idempotency key (decision D16)
    aggregate_type text NOT NULL,
    aggregate_id uuid NOT NULL,           -- the per-entity ordering key (decision D17)
    topic text NOT NULL,
    event_type text NOT NULL,
    payload jsonb NOT NULL,
    correlation_id uuid NOT NULL,
    client_id uuid NOT NULL,
    environment text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now(),
    published_at timestamptz,
    attempts int NOT NULL DEFAULT 0,
    locked_until timestamptz,
    last_error text
);

-- The outbox carries client_id so a consumer can scope by tenant, and
-- it is therefore a tenant-scoped table like every other one.
ALTER TABLE shared.outbox ENABLE ROW LEVEL SECURITY;
ALTER TABLE shared.outbox FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON shared.outbox
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The worker WRITER role gets INSERT and SELECT only.
--
-- INSERT is how the worker enqueues an event. SELECT is how the
-- publisher's claims and the dedup lookups read rows back.
--
-- NEVER UPDATE and NEVER DELETE: the worker does not own this schema,
-- and the publisher's UPDATE is what stamps published_at — a worker role
-- that could update would let a row be marked published without ever
-- having been published.
--
-- No DDL rights either.
GRANT USAGE ON SCHEMA shared TO ekyc_shared_app;
GRANT INSERT, SELECT ON shared.outbox TO ekyc_shared_app;

-- ---------------------------------------------------------------------------
-- ekyc_webhook_service — the webhook module's DEAD LETTER (worker task 9.7).
--
-- MASTER.md task 9.7: "RETRY SCHEDULE: 1m, 5m, 30m, 2h, 12h — five attempts,
-- then the delivery is marked FAILED and the payload goes to the DLT".
--
-- The payload must SURVIVE the failure, and it must survive it TOGETHER with
-- the FAILED mark. A delivery marked FAILED whose payload was never parked is a
-- payload that is gone: the bank never received the verdict, the platform
-- cannot replay it, and the FAILED row is all that is left to say so.
--
-- So the dead letter is written to THIS table, in the SAME TRANSACTION as the
-- FAILED update — one transaction, one connection, one commit. A transaction's
-- connection is bound by DataSource INSTANCE, so the webhook service's pool
-- must span BOTH `webhook` and `shared`, and the role must hold rights on
-- both. This grant is the `shared` half of that pairing; the `webhook` half
-- is in the worker's own webhook/V1__create_webhook_deliveries.sql.
--
-- The rights are the SAME as ekyc_shared_app's, and the reasoning is the same:
-- INSERT to enqueue the dead letter, SELECT for the publisher's claims. Never
-- UPDATE and never DELETE — a role that could update an outbox row could mark
-- a dead letter published without it ever having been published, and the whole
-- point of the dead letter is that it is there.
--
-- WHY THE GRANT IS HERE AND NOT IN THE WORKER'S MIGRATION. A grant on a table
-- lives in the migration of the schema that OWNS the table, and `shared`'s DDL
-- is the API's (decision D8). The worker's migration would fail with
-- "relation shared.outbox does not exist" on a fresh deployment, because the
-- API's migrations have not run yet.
-- ---------------------------------------------------------------------------
GRANT USAGE ON SCHEMA shared TO ekyc_webhook_service;
GRANT INSERT, SELECT ON shared.outbox TO ekyc_webhook_service;

-- The OWNER role needs explicit SELECT/UPDATE too, because the owner
-- bypasses RLS (it is the table's owner) but does NOT bypass GRANTs on
-- the table's own privileges when it connects as a non-superuser.
--
-- Actually: the owner has ALL privileges implicitly on a table it owns.
-- The grants below are therefore belt-and-braces for the case where the
-- migration is applied by `ek_admin` (the administrative role) rather
-- than by `ekyc_shared_owner` — which is what happens for the four
-- non-shared schemas. In that case the table is owned by ek_admin, and
-- the publisher needs its privileges stated explicitly.
GRANT SELECT, INSERT, UPDATE ON shared.outbox TO ekyc_shared_owner;
