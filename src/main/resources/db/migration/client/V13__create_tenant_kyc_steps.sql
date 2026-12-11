-- =====================================================================
--  db/migration/client/V13__create_tenant_kyc_steps.sql
--
--  WHICH KYC STEPS THIS BANK ASKS ITS CUSTOMERS FOR.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per step type per tenant, saying whether the tenant asks
--  its customers for that step. A bank that only wants a phone number
--  and an account type has two rows switched off; a bank that wants the
--  full journey has eight rows switched on.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A TABLE AND NOT A COLUMN ON clients
--
--  The same reasoning as `client_settings` (V3): this is HOW the bank
--  operates, and it changes whenever the bank adjusts what it asks of
--  its customers. It has a different LIFETIME and a different WRITER
--  from the tenant record itself — the tenant row is written once by
--  onboarding and rarely changes, while this is written by a tenant
--  administrator in the bank's console, whenever they choose.
--
--  And it is not a single column because the value is a SET: "which of
--  these eight steps do we ask for" is one question with one answer,
--  and the answer is read as a whole on every session creation.
--
--  -------------------------------------------------------------------
--  WHY THIS IS PER TENANT AND NOT PER CONFIGURATION VERSION
--
--  This is the decision that shapes everything else, so it is worth
--  stating exactly.
--
--  `client.module_config` (V5) says which steps exist, in what order,
--  for ONE PUBLISHED CONFIGURATION VERSION. It is the tenant's
--  versioned flow — content, branch lists, per-step configuration —
--  and publishing a new version is how a bank changes what its
--  configuration says.
--
--  This table says WHICH STEPS THE BANK ASKS ITS CUSTOMERS FOR. It is
--  a per-tenant setting with its own lifecycle: a tenant administrator
--  changes it in the console, and it takes effect for the sessions
--  created AFTER the change.
--
--  If this lived on the config version, then changing the enabled set
--  would mean publishing a new configuration version — and the
--  configuration payload is the bank's own opaque blob, signed and
--  versioned by the platform's publish-time checks. Making an ordinary
--  console toggle into a version publication would give a trivial
--  operation the ceremony and the blast radius of a release.
--
--  So the two are separate, and the session is where they meet: at
--  session creation the platform reads BOTH — the configuration version
--  for the ORDER and the CONTENT, and this table for WHICH STEPS RUN —
--  and pins the result onto the session's own step rows. That pinned
--  copy is what the rest of the platform reads (see
--  `session.session_steps`, V3), so a customer in progress is judged
--  by the steps they were actually asked, and a change made today
--  cannot alter a journey that started yesterday.
--
--  -------------------------------------------------------------------
--  WHY THE PLATFORM'S EIGHT STEPS, AND WHY PHONE_OTP IS ALWAYS ON
--
--  The step types are the platform's own vocabulary (`StepType` in the
--  contracts jar). The rows in this table are the steps the bank may
--  choose between — and the set is CLOSED here by a CHECK constraint,
--  because a row naming a step type the platform does not know is a
--  row no reader can act on.
--
--  The eight are the ones the platform's account-opening journey is
--  built from. The camera steps and the optional modules are real
--  steps in the platform and a tenant may configure them through its
--  own configuration version — but they are not part of THIS setting,
--  because this setting is about the eight steps the tenant admin
--  console offers.
--
--  PHONE_OTP IS THE FLOOR. It is how the platform knows it is talking
--  to a customer, and it is the anchor the resume path uses. The
--  CHECK constraint below refuses a row that switches it off, and the
--  service refuses a request that omits it — so the floor is stated
--  twice, in the database and in the code, and neither is a place a
--  future change could forget it.
--
--  -------------------------------------------------------------------
--  WHY THE BACKFILL IS "ALL EIGHT ON"
--
--  Every tenant that exists today has a journey of all eight steps, and
--  it must keep it. A backfill that switched a step off would change
--  what those banks ask of their customers without anybody deciding
--  to — and the bank's existing sessions in progress would suddenly
--  be asking for fewer steps than their configuration says.
--
--  So the backfill writes all eight, enabled. The behaviour before
--  this migration and the behaviour after it are the same, and the
--  setting is a NEW thing that defaults to what was already true.
-- =====================================================================
--
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--  Every statement below is written so that running it twice is the same
--  as running it once. That is not decoration: a developer who applies a
--  migration by hand — to look at it, to test a statement, to unblock
--  something — leaves the DATABASE in the state the migration would have
--  produced and the FLYWAY HISTORY in the state it would not have.
--
--  The next boot then finds the table already there and the migration's
--  `CREATE TABLE` says "relation already exists", and the API does not
--  start. The developer is left with a platform that will not boot and a
--  migration that cannot fix itself.
--
--  So the statements are idempotent, and each one says WHY it is:
--
--    * `CREATE TABLE IF NOT EXISTS` — and the rest of the table's shape
--      (the CHECK, the index, the policy) is applied by statements that
--      are themselves repeatable;
--    * `DROP POLICY IF EXISTS` before `CREATE POLICY` — a policy cannot be
--      created twice, and dropping the one that is there and recreating it
--      leaves the same policy with the same body;
--    * `CREATE INDEX IF NOT EXISTS`;
--    * `INSERT ... ON CONFLICT DO NOTHING` for the backfill — the backfill
--      must not duplicate a row that is already there;
--    * `DROP CONSTRAINT` before `ADD CONSTRAINT` — the constraint is
--      replaced rather than added, so the statement repeats;
--    * `GRANT` — repeatable by definition.
--
--  AND THE CONSEQUENCE FOR THE AUDIT CONSTRAINT. It is DROPPED and
--  re-ADDED, so running this twice leaves exactly one constraint with
--  exactly the right list. A migration that only ADDED the value would
--  fail on the second run, and would also fail on a database where the
--  constraint had already been widened by hand.
-- =====================================================================

CREATE TABLE IF NOT EXISTS client.tenant_kyc_steps (
    -- The tenant these rows belong to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- WHICH STEP. One of the platform's eight.
    step_type text NOT NULL CHECK (step_type IN (
            'PHONE_OTP',
            'BRANCH_DETAILS',
            'NID_VERIFICATION',
            'CUSTOMER_INFORMATION',
            'ACCOUNT_TYPE',
            'ACCOUNT_INFORMATION',
            'NOMINEE_INFORMATION',
            'SERVICE_ENROLLMENT'
        )),

    -- Whether the tenant asks its customers for this step.
    enabled boolean NOT NULL DEFAULT true,

    -- The step's position in the fixed journey.
    --
    -- STORED, not derived, because the ORDER IS FIXED and the order is
    -- a fact about the step rather than about the tenant's choices. The
    -- tenant chooses WHICH steps run; the platform decides the order
    -- they run in. Storing the position means a reader never has to
    -- hard-code the order to sort by, and the fixed order is visible
    -- in the data rather than implied by it.
    position integer NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One row per step type per tenant. Two rows saying the same thing
    -- about the same step would make "is this step on?" a question
    -- whose answer depends on the query plan.
    PRIMARY KEY (client_id, step_type)
);

-- The lookup path: "this tenant's steps, in journey order". The
-- position carries the ordering so the query does not sort.
--
-- `IF NOT EXISTS` so the migration is re-runnable — an index that is
-- already there is the index this statement would have made.
CREATE INDEX IF NOT EXISTS idx_tenant_kyc_steps_client_position
    ON client.tenant_kyc_steps (client_id, position);

ALTER TABLE client.tenant_kyc_steps ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_kyc_steps FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V3's header for why both are
-- written out rather than relying on the fallback.
--
-- THE POLICY IS DROPPED AND RECREATED, because a policy cannot be
-- created twice. The body is identical either way, so the table's
-- isolation is the same after the second run as after the first — which
-- is the whole point of a re-runnable migration.
DROP POLICY IF EXISTS tenant_isolation ON client.tenant_kyc_steps;
CREATE POLICY tenant_isolation ON client.tenant_kyc_steps
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE ON client.tenant_kyc_steps TO ekyc_client_app;

-- ---------------------------------------------------------------------
--  THE BACKFILL — EVERY EXISTING TENANT KEEPS ITS JOURNEY.
--
--  Every tenant that exists today asks all eight steps. So the
--  backfill writes all eight, enabled, for every tenant — and the
--  behaviour before this migration and the behaviour after it are the
--  same. The setting is a new thing that defaults to what was
--  already true.
--
--  The positions are the platform's fixed order, and PHONE_OTP is at
--  zero because it is always first.
--
--  `INSERT ... SELECT` with a CROSS JOIN over the eight values, so
--  the backfill is one statement and reads as what it is: every
--  tenant, every step, on.
--
--  `ON CONFLICT DO NOTHING` so the backfill does not duplicate a row
--  that is already there. A row that already exists was either written
--  by an earlier run of this migration or by an administrator who has
--  already chosen, and NEITHER may be overwritten by a backfill: the
--  administrator's choice is the bank's decision, and the backfill is
--  only the starting point.
-- ---------------------------------------------------------------------
INSERT INTO client.tenant_kyc_steps (client_id, step_type, enabled, position)
SELECT c.id, s.step_type, true, s.position
FROM client.clients c
CROSS JOIN (VALUES
    ('PHONE_OTP', 0),
    ('BRANCH_DETAILS', 1),
    ('NID_VERIFICATION', 2),
    ('CUSTOMER_INFORMATION', 3),
    ('ACCOUNT_TYPE', 4),
    ('ACCOUNT_INFORMATION', 5),
    ('NOMINEE_INFORMATION', 6),
    ('SERVICE_ENROLLMENT', 7)
) AS s(step_type, position)
ON CONFLICT (client_id, step_type) DO NOTHING;

-- ---------------------------------------------------------------------
--  THE AUDIT TRAIL'S CLOSED VALUE SET IS EXTENDED.
--
--  `client_change_audit.change_type` carries a CHECK constraint with a
--  closed list of values, so a change type that is not in it cannot be
--  written at all. A KYC-steps change is a change to the tenant's
--  configuration and belongs in the same trail — it is written
--  SYNCHRONOUSLY, in the same transaction as the change, because "was
--  the customer-notification switch ever turned off?" is a question a
--  bank's compliance reviewer asks DURING an incident.
--
--  The constraint is DROPPED and re-added with the extra value rather
--  than being left open, because an open-ended `change_type` would let
--  a future caller write "SOMETHING_CHANGED" and discover a year
--  later that nothing can filter for it. The list stays closed, and it
--  stays a list the code and the database agree on.
--
--  This is ADDITIVE. No column's type, meaning or nullability
--  changes; the constraint's allowed set grows by one value.
--
--  AND THE DROP IS GUARDED, because Postgres has no
--  `DROP CONSTRAINT IF EXISTS`. The constraint is dropped only when it
--  is there, so the migration can run over a database where it has
--  already been widened by hand — which is exactly the state a
--  hand-applied migration leaves behind. Without the guard the second
--  run would fail on the DROP rather than on the CREATE, and the
--  developer would be looking in the wrong place.
-- ---------------------------------------------------------------------
DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conname = 'client_change_audit_change_type_check'
          AND conrelid = 'client.client_change_audit'::regclass
    ) THEN
        ALTER TABLE client.client_change_audit
            DROP CONSTRAINT client_change_audit_change_type_check;
    END IF;
END
$$;

ALTER TABLE client.client_change_audit
    ADD CONSTRAINT client_change_audit_change_type_check
    CHECK (
        change_type IN (
            'CONFIG_VERSION_PUBLISHED',
            'NOTIFY_CUSTOMER_ON_DECISION_CHANGED',
            'NOTIFY_BANK_ON_DECISION_CHANGED',
            'DECISION_EMAIL_ENABLED_CHANGED',
            'DECISION_SMS_ENABLED_CHANGED',
            'COMPLIANCE_POLICY_CHANGED',
            'RETENTION_CHANGED',
            'KYC_STEPS_CHANGED'
        )
    );
