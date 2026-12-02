-- =====================================================================
--  db/migration/client/V4__create_config_versions.sql
--
--  THE BANK'S CONFIGURATION, VERSION BY VERSION. Draft, publish, archive.
--
--  -------------------------------------------------------------------
--  WHY A VERSIONED TABLE AND NOT A SINGLE "CURRENT CONFIG" ROW
--
--  A bank's onboarding flow configuration changes — a step is added, a
--  threshold is lowered — and two facts have to hold at once:
--
--    1. A customer who started a flow under configuration version 3
--       must FINISH it under version 3, even if version 4 was
--       published in the meantime.
--    2. The operator must be able to say "the customer was verified under
--       a configuration that required a liveness check", long after the
--       fact.
--
--  A single mutable row cannot satisfy either. If the row is edited in
--  place, an in-flight flow silently changes shape underneath itself,
--  and the historical record of what the customer was asked to do is
--  gone. So each change creates a NEW ROW, and the rows are immutable
--  once published.
--
--  That is the whole reason for the version column, the status column
--  and the UNIQUE (client_id, version) constraint.
--
--  -------------------------------------------------------------------
--  WHY status IS DRAFT | PUBLISHED | ARCHIVED AND NOT A BOOLEAN
--
--  A boolean `published` cannot express a third state, and the third
--  state is the common one. A version moves DRAFT -> PUBLISHED, and
--  later a NEW version is published and the old one becomes ARCHIVED.
--
--  ARCHIVED is not "not published". An archived version WAS published —
--  customers were verified under it — and it is no longer the one new
--  flows start on. Collapsing that into `published = false` makes an
--  archived version indistinguishable from a draft that was never
--  published, and the audit question "was this customer verified under a
--  published configuration?" becomes unanswerable.
--
--  There is also a third reason the states are distinct: the RULES differ.
--  A DRAFT is EDITABLE. A PUBLISHED version is IMMUTABLE — task 4.14
--  refuses an update to a published version. An ARCHIVED version is
--  immutable too, but it is also not the one new flows start on.
--
--  -------------------------------------------------------------------
--  WHY payload IS jsonb AND NOT COLUMNS
--
--  The configuration differs per client and evolves per client. Some
--  banks want a liveness check; some want an address check; some want
--  both, in a different order. Modelling that as columns means either
--  a wide table full of columns most tenants never use, or a schema
--  migration every time a new step type is introduced.
--
--  jsonb keeps the payload open. The STRUCTURE is then validated by
--  the code that writes it (task 4.14), and by the module_config table
--  that follows this one, which is where the per-step structure lives
--  in RELATIONAL form — `step_type`, `enabled`, `required`, `position`,
--  `depends_on`.
--
--  The split is deliberate: `payload` is the tenant's own opaque
--  configuration blob, and `module_config` is the part the platform
--  MUST understand, because it decides which steps run and in what
--  order. The platform's own understanding is relational so that the
--  publish-time checks (a position that contradicts a depends_on is
--  rejected) can be SQL questions rather than JSON path expressions.
--
--  -------------------------------------------------------------------
--  WHY published_at AND published_by EXIST ALONGSIDE status
--
--  Because "published" is a MOMENT and an ACTOR, and a status column
--  records neither. The operator's question during an incident is
--  "who published this and when?", and `status = 'PUBLISHED'` cannot
--  answer it. `published_at` is when the version became the one new
--  flows start on; `published_by` is the staff member who did it.
--
--  `created_by` answers the different question "who drafted this?".
--  They are not the same person, and they are not the same moment — a
--  draft sits in DRAFT for days.
--
--  -------------------------------------------------------------------
--  WHY created_by AND published_by ARE uuid AND NOT A FOREIGN KEY
--
--  The staff users live in the `auth` schema. A foreign key from the
--  `client` schema to the `auth` schema would couple two capabilities
--  at the DATABASE level: `client` could not be migrated without
--  `auth`, and a change to the auth schema could break the client
--  schema.
--
--  The platform's rule is one role per schema, and the schemas are
--  independent modules that happen to share a database. A cross-schema
--  foreign key is a cross-module dependency, and it is the kind that
--  makes one module's migration break another's.
--
--  The uuid is therefore a REFERENCE, not a constraint. The value is
--  meaningful and it is kept — "who published this" must still be
--  answerable — but the database does not enforce that the user exists.
--  This is the same trade the platform makes for `auth.user_invitations`
--  .invited_by, which does carry a foreign key because it is INSIDE the
--  auth schema. The rule is not "no foreign keys" — it is "no foreign
--  keys ACROSS a schema boundary".
-- =====================================================================

CREATE TABLE client.config_versions (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant whose configuration this is.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The version number, counting up from 1 within the tenant.
    --
    -- The sequence is PER TENANT, not global. Two banks each start at
    -- version 1 and neither has a version 2 — a global sequence would
    -- make "version 3" meaningless to an operator looking at a
    -- particular bank's history.
    version int NOT NULL,

    -- DRAFT | PUBLISHED | ARCHIVED.
    --
    -- See the header: three states, not two, because ARCHIVED is not
    -- the same as "never published".
    status text NOT NULL DEFAULT 'DRAFT'
        CHECK (status IN ('DRAFT', 'PUBLISHED', 'ARCHIVED')),

    -- The tenant's own configuration blob.
    --
    -- NOT NULL and with no default: a configuration version with no
    -- configuration is not a draft of something, it is nothing.
    payload jsonb NOT NULL,

    -- WHEN this version became the one new flows start on.
    published_at timestamptz,

    -- WHO published it.
    published_by uuid,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- WHO drafted it.
    created_by uuid,

    -- One row per version per tenant.
    --
    -- This is what makes "version" mean something. Without it, two rows
    -- could both claim to be version 3, and a query asking "what is the
    -- current published configuration" would have two answers and no way
    -- to choose between them that does not depend on the query plan.
    UNIQUE (client_id, version)
);

-- The lookup path: "what is this tenant's current published
-- configuration?" — the read that every new customer flow starts with.
--
-- This is the query that must be FAST, because it happens on every
-- flow start, and it is a filtering read on two columns. The
-- UNIQUE (client_id, version) index serves the "all versions of this
-- client" part, but not the "and which one is PUBLISHED" part, so this
-- index exists to answer it directly.
CREATE INDEX idx_config_versions_client_status ON client.config_versions (client_id, status);

-- The lookup path for the publish-time checks in task 4.14: "is there
-- already a PUBLISHED version for this client?" and "which version is
-- the next one to create?". The first is served by the index above;
-- the second needs the version ordering per client, which the UNIQUE
-- index already provides.
CREATE INDEX idx_config_versions_client_version ON client.config_versions (client_id, version);

ALTER TABLE client.config_versions ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.config_versions FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V3's header for why both are
-- written out rather than relying on the fallback.
CREATE POLICY tenant_isolation ON client.config_versions
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
--
-- DELETE is deliberately NOT granted. A published configuration is the
-- record of what a customer was verified under, and deleting it would
-- destroy that record. ARCHIVING is how a version is retired.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.config_versions TO ekyc_client_app;
