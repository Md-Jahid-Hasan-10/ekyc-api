-- =====================================================================
--  db/migration/workflow/V7__create_audit_projection.sql
--
--  THE DECISION TRAIL, IN A FORM THE API MAY READ.
--
--  Task 5.13. A paired task: the WRITER half lives in ekyc-worker
--  (AuditProjectionWriter), and it must land in the same PR as this
--  half. If the writer lands without this migration, the worker
--  inserts into a table that does not exist and every audit event
--  fails. If this migration lands without the writer, the decision
--  trail is silently empty — which is the failure this task exists
--  to prevent.
--
--  -------------------------------------------------------------------
--  THE PROBLEM
--
--  The API must return a case's decision trail on
--  GET /api/v1/kyc-records/{id}. But audit is written ASYNCHRONOUSLY,
--  via Kafka, into the `audit` schema — which ekyc-api cannot read,
--  and cross-schema queries are forbidden.
--
--  Read `workflow` and the audit is pointless: the decision trail is
--  not in `workflow`. Read `audit` and the "no cross-schema queries"
--  rule is violated.
--
--  It also breaks success criterion S6 — "Audit can reconstruct the
--  entire journey for any record" — because a committed decision can
--  exist with no audit event yet.
--
--  -------------------------------------------------------------------
--  THE RESOLUTION: SPLIT THE CONCERN
--
--    * Audit WRITE  — ekyc-worker, `audit` schema, Kafka consumer.
--      Unchanged. It never slows the request path.
--    * Audit READ   — ekyc-api, `workflow` schema, via the view
--      below. Synchronous, inside the API's own schema, RLS-scoped.
--
--  So this file creates TWO objects:
--
--    1. `workflow.audit_projection` — a TABLE. The worker writes one
--       row into it, in the SAME TRANSACTION as the audit insert, so
--       the two can never diverge.
--
--    2. `workflow.case_audit_view` — a VIEW over that table. The API
--       reads through the view and never through the table, so the
--       projection is not a second thing to keep in sync with the
--       view.
--
--  -------------------------------------------------------------------
--  WHY A TABLE AND NOT A VIEW OVER `audit.audit_events` DIRECTLY
--
--  MASTER.md's task text offers both shapes, and they are not
--  equivalent.
--
--  A view straight over `audit.audit_events` would be a LIVE JOIN,
--  not a projection. There would be no second row to write, and so
--  "the projection commits in the same transaction as the audit
--  insert" would be vacuous — there is nothing to commit. Worse, it
--  would require the API to hold `GRANT USAGE ON SCHEMA audit`,
--  which puts the API back inside the `audit` schema and breaks the
--  "no cross-schema queries" rule this whole design exists to
--  honour.
--
--  The table keeps the API out of the `audit` schema entirely. The
--  price is that the projection is a COPY, and a copy can drift.
--  That price is paid once, here, in one place: the worker writes
--  the projection with a single `INSERT ... SELECT` FROM
--  `audit.audit_events`, so the copy is made by the database, from
--  the row it just wrote, in the same transaction. A copy that is
--  made by an `INSERT ... SELECT` in the same transaction cannot
--  drift — there is no second statement, no second ordering, and no
--  window in which the two could disagree.
--
--  -------------------------------------------------------------------
--  WHY THE API MAY NOT SELECT `audit.audit_events` DIRECTLY
--
--  It may not, and there is no grant that would let it. The API
--  holds NO privilege on the `audit` schema at all: not USAGE, not
--  SELECT on the base table. It reads the decision trail through
--  `workflow.case_audit_view` and through nothing else. This is
--  asserted by a test, because a grant that does not exist cannot be
--  seen by reading the schema.
--
--  -------------------------------------------------------------------
--  WHY `security_invoker = true` IS LOAD-BEARING
--
--  A view does NOT inherit the base table's row-level security by
--  default. PostgreSQL runs a view as its OWNER, and the owner of
--  `workflow.audit_projection` is the migration role, which is the
--  table's owner — and an owner BYPASSES its own policy unless the
--  policy is FORCED on it.
--
--  So a view without `security_invoker = true` would return EVERY
--  TENANT'S ROWS to every caller. The policy on the table would be
--  perfectly intact, `pg_policies` would show a perfectly ordinary
--  policy, and the view would leak the entire platform's audit
--  trail to any authenticated caller.
--
--  `security_invoker = true` makes the view run as the CALLER, so
--  the caller's `app.client_id` applies and the table's policy
--  filters the rows. This is the single most dangerous line in this
--  file, and the test suite proves it by BEHAVIOUR — it reads the
--  view with no tenant context and requires ZERO rows, not an error
--  and not every row.
--
--  -------------------------------------------------------------------
--  WHY FORCE ROW LEVEL SECURITY
--
--  Same reason as every other schema (D43): without FORCE, the
--  table's OWNER bypasses its own policy — and the owner is the role
--  the migrations run as. The NULLIF(current_setting('app.client_id',
--  true), '') expression is load-bearing in both halves: the `true`
--  for a fresh connection where the setting was never set, the
--  NULLIF for a reused connection where it was reset to '' (which
--  would otherwise raise — a fail-OPEN failure dressed as a
--  fail-closed one).
--
--  A request with no tenant context sees ZERO rows. Fail-closed.
--
--  -------------------------------------------------------------------
--  WHY EXACTLY ONE POLICY
--
--  PostgreSQL accepts a second `CREATE POLICY` with the same name
--  and silently REPLACES the first. The result is a policy carrying
--  only `WITH CHECK`, which does not filter READS at all — and
--  `pg_policies` shows a perfectly ordinary-looking policy either
--  way. There is exactly one `CREATE POLICY` statement below, and
--  the test suite checks the policy's EXPRESSION, not merely its
--  existence.
--
--  -------------------------------------------------------------------
--  WHY `uq_audit_projection_event_id` IS THE IDEMPOTENCY KEY
--
--  The worker consumes at-least-once, so the same event can arrive
--  twice. The `shared.consumer_dedup` insert already short-circuits
--  the second arrival before it reaches this table — but the
--  constraint is what makes the guarantee structural rather than
--  dependent on the caller's ordering. If the projection insert were
--  ever reached twice for one event, the second attempt would fail
--  on the constraint instead of silently duplicating the row.
-- =====================================================================

CREATE TABLE workflow.audit_projection (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The event's id — the join key back to the envelope, to the
    -- audit row, and to the outbox row.
    --
    -- UNIQUE, and this is the idempotency key. See the header note.
    event_id uuid NOT NULL,

    -- The tenant this event belongs to.
    client_id uuid NOT NULL,

    -- The session and the case, when the event names one.
    --
    -- NULL for events that are not about a session or a case — the
    -- platform's own operational events. The decision trail is
    -- assembled by querying on these, so an event without one is not
    -- an error.
    session_id uuid,
    application_id uuid,

    -- The tenant's chain position, and the chain's links.
    --
    -- These are copied verbatim from the audit row. They are what
    -- makes the projection a faithful copy rather than a summary:
    -- the API can order a case's trail by sequence number and can
    -- show the hash links without reading the `audit` schema.
    sequence_number bigint NOT NULL,
    event_type text NOT NULL,

    -- The domain verb — the same word as the event type. It exists so
    -- a query can filter on the verb without parsing the event
    -- type's namespace.
    action text NOT NULL,

    -- What the event was about. NULL when the envelope named no
    -- resource.
    resource_type text,
    resource_id text,

    -- WHO DID IT.
    actor_type text NOT NULL,
    actor_id text,

    -- WHAT HAPPENED, and the hash of it.
    payload jsonb NOT NULL,
    payload_hash text NOT NULL,

    -- WHEN IT HAPPENED, and WHEN IT WAS RECORDED.
    occurred_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT now(),

    -- The trace id, so a bank reading the decision trail can quote
    -- the id that ties it to the platform's logs.
    correlation_id text,

    -- The chain's hashes, copied verbatim. `previous_hash` is NULL
    -- only for a tenant's first event.
    event_hash text NOT NULL,
    previous_hash text,

    CONSTRAINT uq_audit_projection_event_id UNIQUE (event_id)
);

-- The decision trail for one case, in order. The query behind
-- GET /api/v1/kyc-records/{id}.
CREATE INDEX idx_audit_projection_application
    ON workflow.audit_projection (client_id, application_id, sequence_number);

-- The tenant's full trail, in order. The query behind "show me
-- everything that happened to this customer".
CREATE INDEX idx_audit_projection_client
    ON workflow.audit_projection (client_id, sequence_number);

ALTER TABLE workflow.audit_projection ENABLE ROW LEVEL SECURITY;
ALTER TABLE workflow.audit_projection FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON workflow.audit_projection
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API reads the decision trail through the VIEW below, not
-- through this table. The table is granted SELECT as well, because a
-- view's own invoker needs the privilege on the underlying table —
-- with security_invoker = true the caller runs the view's query as
-- itself, so it needs SELECT here for the view to work at all.
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;
GRANT SELECT ON workflow.audit_projection TO ekyc_workflow_app;

-- =====================================================================
--  THE VIEW — THE API'S ONLY READ PATH TO THE DECISION TRAIL.
--
--  security_invoker = true is what makes the table's tenant policy
--  apply to a reader of this view. WITHOUT IT THIS VIEW LEAKS EVERY
--  TENANT'S ROWS. See the header note — do not remove it.
--
--  The column list is the 19 columns MASTER.md names for this view.
--  It is written out rather than written as `SELECT *`, so that a
--  column added to the table later cannot silently change the shape
--  of the API's response.
-- =====================================================================
CREATE VIEW workflow.case_audit_view WITH (security_invoker = true) AS
    SELECT
        a.id,
        a.event_id,
        a.client_id,
        a.session_id,
        a.application_id,
        a.sequence_number,
        a.event_type,
        a.action,
        a.resource_type,
        a.resource_id,
        a.actor_type,
        a.actor_id,
        a.payload,
        a.payload_hash,
        a.occurred_at,
        a.recorded_at,
        a.correlation_id,
        a.event_hash,
        a.previous_hash
    FROM workflow.audit_projection a;

GRANT SELECT ON workflow.case_audit_view TO ekyc_workflow_app;
