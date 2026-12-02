-- =====================================================================
--  db/migration/client/V5__create_module_config.sql
--
--  THE FLOW, STEP BY STEP. Which modules run, in what order, and what
--  each one depends on.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A TABLE AND NOT A LIST INSIDE config_versions.payload
--
--  The payload (V4) is the tenant's own opaque blob. This table is the
--  part the PLATFORM must understand, because it decides which steps a
--  customer goes through and in what order.
--
--  Three of the questions it answers are relational by nature:
--
--    - "which steps does this configuration enable?"      (a filter)
--    - "what is the order of the steps?"                  (an order)
--    - "does step A come before the step it depends on?"   (a join)
--
--  Asking those of a JSON blob means either a JSON path expression
--  per question, or reading the whole blob into Java and asking there.
--  The second is what happens in practice, and it means the publish-time
--  checks in task 4.14 are Java assertions over an in-memory structure
--  rather than SQL over a table — which also means they cannot be
--  checked by the database, and the database is the only thing that
--  cannot be forgotten.
--
--  So the STRUCTURE is relational here, and the tenant's own extras stay
--  in the payload.
--
--  -------------------------------------------------------------------
--  WHY depends_on IS jsonb AND NOT A CHILD TABLE
--
--  This is the opposite choice to the one above, and the difference is
--  worth stating, because a reader will notice the inconsistency.
--
--  `depends_on` is a list of step types that ONE row refers to. It is
--  always read as a whole, always belongs to exactly one step, and is
--  never queried across steps — "which steps depend on OCR?" is not a
--  question the platform asks; "what does this step depend on?" is.
--
--  A child table would be a second table to migrate, a second join on
--  every read of the flow, and an ON DELETE problem — deleting a step
--  would have to decide what happens to the steps that depended on it.
--  As a jsonb column, the dependency set dies with its step, which is
--  the correct lifetime.
--
--  The general rule this instance of: **a VALUE that belongs to one row
--  and is always read whole is a column; a VALUE that relates rows to
--  each other is a table.** `position` and `enabled` are columns.
--  `depends_on` names other rows, but it names them by TYPE rather than
--  by identity, and it is a property of one step — so it is a column.
--
--  -------------------------------------------------------------------
--  WHY THE UNIQUE IS (config_version_id, step_type) AND NOT THE PAIR
--  WITH position
--
--  A configuration version has ONE entry per step type. If it had two,
--  then "the OCR step" would be ambiguous, and which one a customer
--  sees would depend on the query plan rather than on the data.
--
--  The position is deliberately NOT part of the key: two steps of the
--  same type at the same position is a legitimate configuration
--  question ("do we ask for the document twice?" — no, but two
--  DIFFERENT step types at the same position is also nonsense, and that
--  is what the publish-time check rejects). The key says "one entry per
--  step type"; the publish-time check says "no two entries at the same
--  position".
--
--  -------------------------------------------------------------------
--  WHY position IS AN int AND NOT A dense ordinal
--
--  A dense 0..n-1 ordering would mean renumbering every step when one
--  is inserted in the middle, which means rewriting published
--  configurations and fighting the immutability rule. A sparse
--  integer leaves gaps, and the gaps are free: inserting a step between
--  10 and 20 uses 15 and renumbers nothing.
--
--  The publish-time check rejects a DUPLICATE position, which is the
--  property that actually matters — a flow with two steps at the same
--  position has no defined order.
-- =====================================================================

CREATE TABLE client.module_config (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this configuration belongs to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The configuration version this step belongs to.
    --
    -- NOT NULL: a step with no version is a step that belongs to no
    -- configuration, and there is nothing for it to be.
    config_version_id uuid NOT NULL REFERENCES client.config_versions (id) ON DELETE CASCADE,

    -- WHICH MODULE. OCR, LIVENESS, FACE_MATCH, SCREENING, DOCUMENT,
    -- and so on — the names the platform's step registry knows.
    --
    -- This is a free-text step type rather than a foreign key to a
    -- registry table, because the registry arrives in Stage 8 and a
    -- migration cannot reference a table that does not exist yet. The
    -- step type is validated against the registry by the code that
    -- writes it.
    step_type text NOT NULL,

    -- Whether this step runs at all.
    enabled boolean NOT NULL DEFAULT true,

    -- Whether this step may be SKIPPED.
    --
    -- A required step is one the customer cannot proceed without — the
    -- document check, the liveness check. An optional step is one that
    -- is offered but may be declined.
    --
    -- The distinction matters because a required step that FAILS ends
    -- the flow, while an optional one that fails is recorded and the
    -- flow continues. Which of those happens is not a property of the
    -- module; it is a property of the tenant's configuration.
    required boolean NOT NULL DEFAULT true,

    -- The position in the flow.
    --
    -- Sparse by design — see the header.
    position int NOT NULL,

    -- The step types this step depends on.
    --
    -- An empty list means "depends on nothing", which is the default
    -- and is the only correct state for a first step.
    depends_on jsonb NOT NULL DEFAULT '[]'::jsonb,

    -- WHAT HAPPENS IF THIS STEP FAILS: HALT | CONTINUE | MANUAL_REVIEW.
    --
    -- NULLABLE, and NULL means "use the platform default", which is
    -- HALT for a required step and CONTINUE for an optional one.
    --
    -- The default is expressed as NULL rather than as a stored value
    -- because the default is DERIVED from `required`. Storing it would
    -- mean the two columns could disagree — a row saying required=true
    -- and failure_policy='CONTINUE' would be a customer whose identity
    -- check could be skipped by a failing step, and nothing in the
    -- schema would object.
    --
    -- A failure policy is a policy, so it is constrained to the values
    -- the platform understands. A value no code path knows would sit in
    -- the table deciding nothing, while looking like a decision.
    failure_policy text CHECK (failure_policy IN ('HALT', 'CONTINUE', 'MANUAL_REVIEW')),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One entry per step type per configuration version.
    UNIQUE (config_version_id, step_type)
);

-- The lookup path: "the steps of this configuration version, in order".
--
-- This is read on every flow start, and it is read as an ordered list,
-- so the index carries the ordering too — otherwise the query sorts
-- every time.
CREATE INDEX idx_module_config_version_position
    ON client.module_config (config_version_id, position);

-- The tenant-scoped listing: "every step of every configuration
-- version this client has".
CREATE INDEX idx_module_config_client ON client.module_config (client_id);

ALTER TABLE client.module_config ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.module_config FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V3's header for why both are
-- written out rather than relying on the fallback.
CREATE POLICY tenant_isolation ON client.module_config
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.module_config TO ekyc_client_app;
