-- =====================================================================
--  db/migration/client/V9__create_client_change_audit.sql
--
--  THE TRAIL. Who changed this tenant's configuration, when, and what
--  it was before.
--
--  -------------------------------------------------------------------
--  WHY THIS TABLE EXISTS AT ALL, AND WHY IT IS IN THE `client` SCHEMA
--
--  Task 4.14 says two things must be audited:
--
--    * "every publish is audited" (a config version becomes active);
--    * "every change to either flag is AUDITED (who, when, old value,
--      new value)" (the decision-notification toggles).
--
--  The platform HAS an audit mechanism — `audit.audit_events`, the
--  tamper-evident hash chain in Yamin's schema. It is the right
--  mechanism for the platform's decision trail, and it is deliberately
--  NOT what this table is. Two reasons, both measured against the
--  architecture rather than assumed:
--
--  1. THE API HAS NO `audit` SCHEMA. The API owns five schemas — auth,
--     client, session, workflow and shared. The audit schema belongs
--     to the WORKER, and it is written by a Kafka consumer, not by the
--     API. The API cannot write it: `ekyc_client_app` has no grant on
--     the `audit` schema, and giving it one would break the one-role-
--     per-schema boundary the whole platform is built on (decision
--     D40). Adding a sixth API-owned schema is a bigger change than
--     this task, and it is not this task's decision to make.
--
--  2. THE AUDIT CONSUMER IS ASYNCHRONOUS, AND THESE TWO FACTS MUST BE
--     TRUE SYNCHRONOUSLY. The audit consumer reads from Kafka, so a
--     publish or a flag change reaches `audit_events` some time after
--     the request that caused it returns. That is fine for the
--     platform's decision trail. It is NOT fine for "a tenant admin
--     silently changing who gets notified is exactly the kind of event
--     a bank's compliance reviewer asks about" — because the reviewer
--     asks while the change is still recent, and an answer that takes
--     the pipeline's latency to arrive is an answer that looks like
--     "no, that never happened" for exactly as long as it takes.
--
--  So the CONFIGURATION trail is written SYNCHRONOUSLY, in the SAME
--  transaction as the change it records. If the change commits, the
--  trail committed with it. If the change rolls back, so does the
--  trail — and there is no window in which the platform has forgotten
--  who turned the customer notifications off.
--
--  The two trails are different things with different jobs, and this
--  table does not try to replace `audit_events`. This is the
--  configuration trail: who changed the tenant's settings, and what
--  the setting was before. `audit_events` is the case trail: what
--  happened to this customer's application.
--
--  -------------------------------------------------------------------
--  WHY THE TRAIL IS APPEND-ONLY
--
--  There is no UPDATE path and no DELETE path, and the grants say so:
--  the application role gets INSERT and SELECT and nothing else.
--
--  A trail that can be edited is not a trail. An operator who can
--  rewrite the record of a notification-flag change can remove the
--  evidence that the change happened, and the whole point of writing
--  it down is that they cannot. "No such row was ever written" and
--  "the row said something different" must be distinguishable, and
--  the second must not be reachable by the party the record is about.
--
--  -------------------------------------------------------------------
--  WHY old_value AND new_value ARE TEXT AND NOT A jsonb COLUMN
--
--  A jsonb column is the flexible answer, and it is wrong here for a
--  specific reason: the audit trail is QUERIED, and the query a
--  compliance reviewer asks is "show me every change to
--  notify_customer_on_decision, with the values". If the values live
--  inside a jsonb document, that query becomes a jsonb path
--  expression whose shape depends on what the caller happened to store
--  — and a query whose correctness depends on the data it is querying
--  is a query that will eventually be wrong.
--
--  Two text columns hold "true" and "false" for a boolean and "1825"
--  and "3650" for an integer. The values are the tenant's, and they are
--  free-form enough that a future column (a string setting) does not
--  need a new table. The COST is that the caller must serialise
--  consistently — and that is the caller's job, because the caller is
--  the code that knows the type of the value it is changing. A
--  boolean is "true"/"false"; an integer is its decimal form. The
--  column is NOT NULL, so a caller cannot forget.
--
--  -------------------------------------------------------------------
--  WHY actor_id IS A uuid AND NOT A FOREIGN KEY
--
--  Same rule as `config_versions.created_by` / `published_by` (see
--  V4's header): the staff users live in the `auth` schema, and a
--  foreign key across a schema boundary couples two modules at the
--  DATABASE level. The rule is not "no foreign keys" — it is "no
--  foreign keys ACROSS a schema boundary". The uuid is a REFERENCE,
--  not a constraint.
--
--  The same reasoning explains why `actor_type` exists. The actor is
--  not always a staff user: an API-key-authenticated bank integration
--  can also change a tenant's configuration, and "who" has to be
--  answerable in both cases. The value set is deliberately small and
--  closed — the same shape the contracts jar's `ActorType` uses — so
--  that a reader can enumerate the possibilities.
--
--  -------------------------------------------------------------------
--  WHY THE RLS POLICY CARRIES BOTH CLAUSES
--
--  See V3's header and decision D63. `USING` covers READS and
--  `WITH CHECK` covers the NEW row of a WRITE, and PostgreSQL's
--  fallback from `WITH CHECK` to `USING` is a documented behaviour
--  rather than a guaranteed one — so both are written out.
--
--  And the direction of the failure matters here, because this table
--  is APPEND-ONLY. A policy with only a `WITH CHECK` would not filter
--  reads at all, so the tenant could read every other tenant's
--  configuration trail — and a configuration trail is exactly the
--  information a competitor bank would want.
-- =====================================================================

CREATE TABLE client.client_change_audit (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this change belongs to.
    --
    -- NOT NULL: a change that belongs to no tenant is not a change.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- WHAT was changed.
    --
    -- The name of the thing, not a foreign key to it. The things that
    -- can change are the config version's status, the notification
    -- toggles, the retention periods and the consent/OTP/four-eyes
    -- floors — a mix of columns on three different tables and one
    -- lifecycle event on a fourth. A name covers all of them, and the
    -- value set is closed by the code that writes it.
    --
    -- NOT NULL, and never empty: an audit row that does not say what
    -- changed is not an audit row.
    change_type text NOT NULL CHECK (
        change_type IN (
            'CONFIG_VERSION_PUBLISHED',
            'NOTIFY_CUSTOMER_ON_DECISION_CHANGED',
            'NOTIFY_BANK_ON_DECISION_CHANGED',
            'DECISION_EMAIL_ENABLED_CHANGED',
            'DECISION_SMS_ENABLED_CHANGED',
            'COMPLIANCE_POLICY_CHANGED',
            'RETENTION_CHANGED'
        )
    ),

    -- WHAT the value was before, and what it is now.
    --
    -- NULLABLE, because the old value of a thing that did not exist is
    -- genuinely absent: the first publish of a tenant's first config
    -- version has no previous version, and the first settings row has
    -- no previous settings row. A NOT NULL here would force a sentinel
    -- like "<none>" into a column whose job is to hold the OLD VALUE,
    -- and a sentinel is a value that is not a value.
    --
    -- new_value IS NOT NULL: a change has a result.
    old_value text,
    new_value text NOT NULL,

    -- WHO made the change.
    --
    -- See the header on why this is a reference and not a foreign key,
    -- and why the type is carried alongside the id.
    actor_id uuid,
    actor_type text NOT NULL CHECK (actor_type IN ('STAFF_USER', 'API_KEY', 'SYSTEM')),

    -- The correlation id of the request that made the change.
    --
    -- NOT NULL. This is the join key to the log lines, the outbox rows
    -- and the audit events for the same request — so "show me
    -- everything that happened under this correlation id" is one query
    -- across four surfaces rather than four unrelated lookups.
    --
    -- text, NOT uuid. This is the one column whose type is NOT
    -- obvious, and the reason is the inbound header.
    --
    -- `CorrelationIdFilter` TRUSTS an inbound `X-Correlation-Id`, and
    -- it sanitises it rather than rejecting it — a correlation id is a
    -- tracing label, not a security boundary, so a malformed one is
    -- truncated and underscore-substituted rather than refused. The
    -- sanitised value is therefore ANY printable string, not
    -- necessarily a UUID. A uuid column would throw on the write for
    -- a perfectly legitimate request, and the symptom would be a 500
    -- on an audit write — the trail breaking exactly when there is
    -- something worth trailing.
    --
    -- The outbox's `correlation_id uuid` is not a contradiction: the
    -- outbox row is written by the producer, which GENERATES its own
    -- UUID for the envelope. This column records the CALLER'S label.
    -- The two are different values for different jobs.
    correlation_id text NOT NULL,

    -- WHEN the change was made.
    changed_at timestamptz NOT NULL DEFAULT now()
);

-- The reviewer's query: "every change of this kind for this tenant, in
-- order". The index serves the tenant filter and the time ordering
-- together, so the query does not sort.
CREATE INDEX idx_client_change_audit_client_time
    ON client.client_change_audit (client_id, changed_at DESC);

-- The narrower question: "every change to THIS setting for this
-- tenant". The change_type is in the index because the query always
-- filters on it — the reviewer is looking at one setting, not at the
-- whole trail.
CREATE INDEX idx_client_change_audit_client_type
    ON client.client_change_audit (client_id, change_type, changed_at DESC);

-- The correlation-id lookup, which joins the trail to the rest of the
-- request's evidence.
CREATE INDEX idx_client_change_audit_correlation
    ON client.client_change_audit (correlation_id);

ALTER TABLE client.client_change_audit ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.client_change_audit FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON client.client_change_audit
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
--
-- INSERT and SELECT only — no UPDATE and no DELETE. See the header:
-- a trail that can be edited is not a trail.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT ON client.client_change_audit TO ekyc_client_app;
