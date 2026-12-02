-- =====================================================================
--  db/migration/client/V7__create_notification_preferences.sql
--
--  WHICH CHANNELS, AND WHICH TEMPLATES. The selectors — not the switch.
--
--  -------------------------------------------------------------------
--  WHY THIS TABLE HAS A SURROGATE id AND client_settings DOES NOT
--
--  `client_settings` has one row per client and its key IS the client's
--  id. This table has one row per client too — but it carries a
--  surrogate `id` and a separate `client_id`, and the reason is
--  `client_settings.notification_preferences_id`, which points at it.
--
--  A foreign key needs a stable, single-column target. If this table's
--  primary key were `client_id`, then the settings row would point at
--  the preferences row through the same column it uses for everything
--  else, and "which preferences row does this settings row point at?"
--  would be a question with the answer "the one with the same client
--  id" — which is a relationship that says nothing.
--
--  With a surrogate key the reference is explicit, and the settings row
--  can point at nothing at all: `notification_preferences_id` is
--  NULLABLE, so a tenant with no preferences row is a state that
--  exists, not an error.
--
--  -------------------------------------------------------------------
--  WHY branch_alerts_enabled IS ALWAYS TRUE AND CANNOT BE TURNED OFF
--
--  Because it is not a preference. Branch alerts are OPERATIONAL: a
--  customer has been redirected to a branch, and the branch needs to
--  know. The bank does not get to decide that its branches should not
--  hear about a customer who has been sent to them.
--
--  The column exists because the schema states the whole set of
--  channels in one place, so a reader can see that branch alerts are
--  always on and why. A column that is always true and cannot be false
--  is a fact; a column that is always true because the code always
--  passes true is a convention that drifts.
--
--  It is stored rather than derived so that the record of "what this
--  tenant was configured to receive" is complete — a row that said
--  "branch alerts: always" would need a comment to explain the NULL
--  that means the same thing.
--
--  -------------------------------------------------------------------
--  WHY decision_email_enabled AND decision_sms_enabled ARE SELECTORS
--  ONLY, AND NOT THE "NOTIFY AT ALL" SWITCH
--
--  This is the table where the distinction is easiest to get wrong, so
--  it is stated here as well as in V6.
--
--  These two columns answer: **if we are notifying the customer about a
--  decision, do we use email, do we use SMS?** They do NOT answer
--  "should we notify the customer at all".
--
--  That switch is `notify_customer_on_decision` in
--  `client_compliance_policies`, and it lives there because it is a
--  COMPLIANCE decision — a bank that has taken over its own customer
--  messaging turns it off, and the platform then sends nothing to the
--  end user while still delivering every webhook to the bank.
--
--  Effective customer delivery =
--
--    notify_customer_on_decision AND (decision_email_enabled OR decision_sms_enabled)
--
--  **There is deliberately NO `notify_customer` column here.** One
--  switch, one place — a second copy would let the two tables
--  disagree, and a disagreement means we notify a customer the bank
--  asked us not to notify (decision D24).
--
--  -------------------------------------------------------------------
--  WHY templates IS jsonb AND NULLABLE
--
--  The templates are the tenant's own wording, and they are optional:
--  a tenant that uses the platform's default templates has nothing to
--  store, and NULL means "use the defaults".
--
--  It is jsonb because the shape is per-tenant and per-channel, and
--  because a template body is a DOCUMENT — it is read as a whole, it
--  is rendered as a whole, and it is never queried by a field inside
--  it. The same rule as `client_settings.allowed_frame_origins` and
--  `module_config.depends_on`: a value that belongs to one row and is
--  always read whole is a column.
-- =====================================================================

CREATE TABLE client.notification_preferences (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant these preferences belong to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- Whether the tenant wants email at all.
    email_enabled boolean NOT NULL DEFAULT true,

    -- Whether the tenant wants SMS at all.
    sms_enabled boolean NOT NULL DEFAULT true,

    -- Whether branch alerts are on.
    --
    -- ALWAYS true, and there is no way to set it to false. See the
    -- header: this is an operational alert, not a preference.
    branch_alerts_enabled boolean NOT NULL DEFAULT true
        CONSTRAINT branch_alerts_are_operational CHECK (branch_alerts_enabled),

    -- Whether a decision notification uses the EMAIL channel.
    --
    -- A CHANNEL SELECTOR ONLY. It does not decide whether the customer
    -- is notified at all — that is `notify_customer_on_decision` in
    -- `client_compliance_policies`. See the header.
    decision_email_enabled boolean NOT NULL DEFAULT true,

    -- Whether a decision notification uses the SMS channel.
    --
    -- A CHANNEL SELECTOR ONLY, exactly as above.
    decision_sms_enabled boolean NOT NULL DEFAULT true,

    -- The tenant's template overrides, by channel.
    --
    -- NULL means "use the platform's defaults" — not "no templates".
    templates jsonb,

    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One preferences row per tenant.
    UNIQUE (client_id)
);

-- The lookup path: "this tenant's notification preferences". The
-- UNIQUE (client_id) index serves it directly, so no separate index is
-- needed.

ALTER TABLE client.notification_preferences ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.notification_preferences FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V3's header for why both are
-- written out rather than relying on the fallback.
CREATE POLICY tenant_isolation ON client.notification_preferences
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.notification_preferences TO ekyc_client_app;
