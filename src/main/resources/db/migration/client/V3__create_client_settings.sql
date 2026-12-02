-- =====================================================================
--  db/migration/client/V3__create_client_settings.sql
--
--  THE TENANT'S OPERATING PARAMETERS. One row per client.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A SEPARATE TABLE AND NOT COLUMNS ON clients
--
--  `clients` says WHO the bank is. This says HOW the bank operates: how
--  long a session lives, how often a customer must re-verify, which
--  branches they may pick from.
--
--  They have different LIFETIMES and different WRITERS. The tenant
--  record is created once, by onboarding, and rarely changes. These
--  parameters are read on EVERY request and change whenever the bank
--  adjusts its risk appetite — which can be at any time, by an
--  administrator, without touching the tenant's identity.
--
--  Putting them on `clients` would mean a settings change rewrites the
--  tenant row, and the tenant row is the thing every foreign key points
--  at.
--
--  -------------------------------------------------------------------
--  WHY client_id IS THE PRIMARY KEY, NOT A SURROGATE id
--
--  There is exactly one settings row per client, by definition. A
--  surrogate key would add a column and an index to say nothing — and it
--  would open a door that is better shut: a second settings row for the
--  same client, and then a query that reads "the settings" has to pick
--  one, and which one it picks depends on the query plan.
--
--  `client_id` as the primary key makes "one row per client" a
--  STRUCTURAL fact rather than a convention that code has to maintain.
--  A second row cannot be inserted; the attempt fails on the primary
--  key. This is the same reasoning as `client_compliance_policies` and
--  `notification_preferences` further down.
--
--  -------------------------------------------------------------------
--  WHY allowed_frame_origins IS jsonb AND NOT A CHILD TABLE
--
--  These are read as a SET, always as a whole: "may this tenant be
--  framed by these origins?" is one question with one answer. Task 4.9
--  (the `FrameAncestorsInterceptor`) turns them into a single CSP
--  directive, which is a list, not a set of rows.
--
--  A child table would need a join on every request that renders a
--  frame, to build a list that was one column wide. The list is small,
--  bounded, and always fetched together — which is exactly the shape
--  jsonb is for.
--
--  It is jsonb and not json because jsonb normalises the value: the key
--  order does not matter, duplicates collapse, and the comparison is
--  structural rather than textual. An allow-list that compares
--  textually would treat `["https://a.test"]` and `["https://a.test",]`
--  as different lists, which is a difference with no meaning and a bug
--  waiting to happen.
--
--  -------------------------------------------------------------------
--  WHY THE POLICY USES client_id AND NOT id
--
--  On `client.clients` the policy is `id = <tenant>`, because the
--  tenant's own id IS its tenant key. On every other table in this
--  schema the row is not the tenant, it BELONGS TO a tenant, so the
--  policy is `client_id = <tenant>`.
--
--  The distinction is not cosmetic: a read whose predicate is "the row
--  that NAMES the tenant" cannot go through RLS at all (the tenant is
--  not known until the row is read), and that is why
--  `client.resolve_api_key` is a SECURITY DEFINER function. A read
--  whose predicate is "the rows BELONGING to the tenant" goes through
--  RLS normally — and every table from V2 onward is the second kind.
-- =====================================================================

CREATE TABLE client.client_settings (
    -- The tenant these settings belong to, and the primary key.
    --
    -- One row per client, structurally — see the header.
    client_id uuid PRIMARY KEY REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The origins allowed to frame this tenant's pages.
    --
    -- The tenant's OWN front end is one of them, and it is why this is
    -- per-tenant: the CSP `frame-ancestors` directive names exactly the
    -- tenant's allowed origins (task 4.9), and a global list would let
    -- one bank's pages be framed inside another bank's portal.
    --
    -- Empty by default, which means "frame nobody". An empty allow-list
    -- is the safe default in the same way that a closed door is: a
    -- tenant that wants framing configures it, and a tenant that has
    -- not configured it is not framed.
    allowed_frame_origins jsonb NOT NULL DEFAULT '[]'::jsonb,

    -- How long a customer session lives, in days.
    --
    -- NOT NULL and DEFAULTED because a session with no expiry is a
    -- permanent session, and the platform has a rule that credentials
    -- expire. The default is 7 days, which is the same figure the
    -- refresh token's lifetime uses — a session and its refresh token
    -- should not disagree about how long the session is.
    session_expiry_days int NOT NULL DEFAULT 7,

    -- How often a customer must re-verify their identity, in days.
    --
    -- The default is 365 — once a year — which is the regulatory
    -- norm for an eKYC refresh cycle.
    re_kyc_interval_days int NOT NULL DEFAULT 365,

    -- How a customer picks a branch: CUSTOMER_SELECT | AUTO_ASSIGN |
    -- FIXED.
    --
    -- CUSTOMER_SELECT is the default because it is the only mode that
    -- does not require the platform to know something it does not know
    -- — which branch this customer belongs to is the bank's decision,
    -- not the platform's.
    branch_selection_mode text NOT NULL DEFAULT 'CUSTOMER_SELECT'
        CHECK (branch_selection_mode IN ('CUSTOMER_SELECT', 'AUTO_ASSIGN', 'FIXED')),

    -- Whether one phone number may back more than one customer.
    --
    -- FALSE by default, and the default is the restrictive one. A
    -- duplicate phone number is the classic way one person holds
    -- several identities, so uniqueness is ON by default and a tenant
    -- has to actively turn it off. A tenant that cannot enforce it
    -- usually has no way to check it either, and turning it off is a
    -- decision the bank's risk team should have to make explicitly.
    enforce_phone_uniqueness boolean NOT NULL DEFAULT false,

    -- The notification preferences row this tenant's settings point at.
    --
    -- NULLABLE, and deliberately not a foreign key. The
    -- `notification_preferences` table is created in V7, and a
    -- forward reference from V3 to a table that does not exist yet
    -- would not migrate. The reference is a soft link: it is a pointer
    -- to a row that may not exist, and the code that reads it treats
    -- NULL as "use the defaults".
    --
    -- The alternative — making it NOT NULL — would mean the settings
    -- row cannot be written until the preferences row is, which couples
    -- two onboarding steps for no gain.
    notification_preferences_id uuid,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now()
);

-- The lookup path: "this client's settings". The primary key already
-- serves it, so there is no separate index — an index on the primary
-- key of a table would be a duplicate of the primary key's own index.
--
-- There is no expiry sweep, no timestamp index and no partial index on
-- this table. Those exist on the token tables because those tables are
-- SWEPT — rows expire and a job has to find them. This table is not
-- swept: a client's settings row lives as long as the client does, and
-- is removed by the CASCADE when the client is deleted. An index for a
-- query that is never run is a write tax paid on every INSERT.

ALTER TABLE client.client_settings ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.client_settings FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses.
--
-- USING covers READS. WITH CHECK covers the NEW row of a WRITE, and
-- without it a row can be INSERTed with somebody else's client_id.
--
-- (PostgreSQL falls back to the USING expression when WITH CHECK is
-- omitted, so the omission is not a hole on its own — but writing both
-- states the intent, and it removes the dependence on that fallback
-- being a documented behaviour rather than a guaranteed one.)
CREATE POLICY tenant_isolation ON client.client_settings
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.client_settings TO ekyc_client_app;
