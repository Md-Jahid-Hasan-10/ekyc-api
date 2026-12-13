-- =====================================================================
--  db/migration/client/V16__create_tenant_branches.sql
--
--  THE BANK'S BRANCHES.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  One row per branch a tenant operates, saying what the branch is
--  called and whether the tenant currently offers it to customers.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A TABLE AND NOT PART OF THE CONFIG PAYLOAD
--
--  Until now the branch list was a JSON blob inside each tenant's
--  published config version:
--
--      payload -> 'stepConfig' -> 'BRANCH_DETAILS' -> 'branches'
--
--  Eight entries, hardcoded by the seeder, identical for every tenant,
--  with no way for a bank to add one, rename one, or take one out of
--  service without publishing a whole new configuration version.
--
--  That is the wrong home for it, for three reasons that all bite in
--  production:
--
--  1. THE BANK'S BRANCH LIST IS NOT A VERSIONED ARTIFACT. A
--     configuration version is the bank's versioned FLOW — which steps
--     run, in what order, what the questionnaire asks. It is signed,
--     published, archived, and pinned onto every session in progress.
--     A branch being renamed or closed is not a change to the flow; it
--     is a change to the bank's org chart. Making it a flow change
--     gives a trivial operation the ceremony and the blast radius of a
--     release — and it means a bank that adds a branch has to publish a
--     new configuration version, which REPLACES the tenant's live flow
--     and archives the previous one.
--
--  2. A BRANCH LIST INSIDE THE PAYLOAD CANNOT BE EDITED IN PLACE. The
--     bank's administrator has no console that can write that array.
--     The only writer is the seeder. So "the admin creates and manages
--     branches" is impossible against the payload, by construction.
--
--  3. THE PAYLOAD IS PINNED, SO A DEACTIVATED BRANCH WOULD STAY
--     OFFERED. A session that started yesterday reads yesterday's
--     pinned version. If the bank closes a branch today, every session
--     already in progress still offers it — and the customer can still
--     choose it, because the choice is validated against the pinned
--     payload. A closed branch that keeps taking customers is a
--     compliance problem, not a cosmetic one.
--
--  So the branch list becomes a TABLE, read live, and the payload
--  keeps only the MODE.
--
--  -------------------------------------------------------------------
--  WHY THE CODE IS THE PRIMARY KEY
--
--  `workflow.kyc_applications.branch_code` and
--  `record.kyc_record_view.branch_code` ALREADY exist, and they
--  already hold the customer's chosen branch. Making the table's key
--  the same string those columns hold means:
--
--    * no existing column changes meaning, and no existing reader
--      changes;
--    * the customer's submitted branch id and the branch's own row are
--      the same fact, not two facts that must be joined;
--    * a case's branch can be resolved without a second lookup table
--      or a new denormalised copy.
--
--  The code is the BANK'S OWN identifier — `BRANCH-001`, `DHAKA-01`,
--  whatever the bank chooses — not something the platform invents. The
--  platform's uuid would be a second identity for the same branch and
--  would have to be translated at every boundary.
--
--  The code is unique WITHIN A TENANT, not globally: two banks may
--  both call their main office `MAIN`. The primary key is therefore
--  (client_id, code), and every read of a branch is scoped to a tenant
--  anyway — by RLS, and by the tenant scope on the JDBC connection.
--
--  -------------------------------------------------------------------
--  WHY `branch_selection_mode` STAYS WHERE IT IS
--
--  `client.client_settings.branch_selection_mode` already exists with
--  its CHECK constraint, and it already answers "does the customer
--  choose, or does the bank assign?" — the question of the MODE. That
--  is a per-tenant setting with a per-tenant lifetime, exactly like
--  the branch list. This migration does not move it, duplicate it, or
--  add a second source of truth for it.
--
--  The config payload's `stepConfig.BRANCH_DETAILS.mode` is a THIRD
--  copy of the same setting, and the backfill below removes it from
--  the payload so there are two copies (the settings table and the
--  session's view of it) rather than three.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--  Every statement is idempotent, for the reason given in V13's
--  header: a developer who applies a migration by hand must leave the
--  DATABASE in the state the migration would have produced and the
--  FLYWAY HISTORY in the state it would not have. Otherwise the next
--  boot says "relation already exists" and the API does not start.
--
--    * `CREATE TABLE IF NOT EXISTS`, with the constraint, the index and
--      the policy applied by separately repeatable statements;
--    * `DROP POLICY IF EXISTS` before `CREATE POLICY`;
--    * `CREATE INDEX IF NOT EXISTS`;
--    * `INSERT ... ON CONFLICT DO NOTHING` for the backfill;
--    * `DO $$ ... IF EXISTS ... DROP CONSTRAINT ... END $$` before the
--      ADD CONSTRAINT, because Postgres has no `DROP CONSTRAINT IF
--      EXISTS` and the audit trail's closed value set has to be
--      WIDENED, not replaced with something narrower;
--    * `GRANT` — repeatable by definition.
-- =====================================================================

CREATE TABLE IF NOT EXISTS client.tenant_branches (
    -- The tenant these branches belong to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The bank's own identifier for the branch.
    --
    -- THIS IS THE KEY, because this is the string the customer submits
    -- and the string that already sits in `branch_code` on the case.
    -- See the header for why the code is the key and not a uuid.
    code text NOT NULL,

    -- The branch's name, in Bangla.
    --
    -- NOT NULL. A branch the customer cannot read is not a branch; and
    -- the fallback would have to be the code, which is an identifier
    -- rather than a name.
    name text NOT NULL,

    -- The branch's name in English, when the bank has one.
    --
    -- NULLABLE. Not every branch has an English name, and the platform
    -- does not invent one.
    name_en text,

    -- The district the branch is in. The customer-facing picker groups
    -- by district, so this is how the list is organised.
    district text,

    -- ACTIVE | INACTIVE.
    --
    -- INACTIVE IS "CLOSED", NOT "DELETED". A closed branch is one the
    -- tenant no longer offers to customers, but it is still the branch
    -- that historical cases were routed to, and it may still have staff
    -- assigned to it. DELETING the row would orphan both. So the
    -- status is how "closed" is expressed, and the row survives.
    --
    -- A CLOSED BRANCH IS NOT OFFERED TO A CUSTOMER. That is enforced
    -- where the list is read (the customer branch endpoint reads only
    -- ACTIVE rows) and where the customer's choice is validated (the
    -- BRANCH_DETAILS submission refuses a branch that is not ACTIVE).
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'INACTIVE')),

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One row per branch per tenant. Two rows saying the same thing
    -- about the same branch would make "is this branch open?" a
    -- question whose answer depends on the query plan.
    PRIMARY KEY (client_id, code)
);

-- The lookup path: "this tenant's OPEN branches". The status is
-- carried by the index so the customer-facing read does not have to
-- filter afterwards, and the code is carried so the row is found
-- without a sort.
--
-- `IF NOT EXISTS` so the migration is re-runnable — an index that is
-- already there is the index this statement would have made.
CREATE INDEX IF NOT EXISTS idx_tenant_branches_client_status
    ON client.tenant_branches (client_id, status);

ALTER TABLE client.tenant_branches ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_branches FORCE ROW LEVEL SECURITY;

-- ONE policy, with BOTH clauses. See V1's header for why FORCE is
-- needed and why the NULLIF(current_setting(..., true), '') expression
-- is load-bearing in both halves: the `true` handles a fresh
-- connection where the setting was never set, and the NULLIF handles a
-- reused connection where the previous transaction's setting was
-- reset to '' (casting '' to uuid would otherwise raise — a fail-OPEN
-- failure dressed as a fail-closed one).
--
-- THE POLICY IS DROPPED AND RECREATED, because a policy cannot be
-- created twice. The body is identical either way, so the table's
-- isolation is the same after the second run as after the first — which
-- is the whole point of a re-runnable migration.
DROP POLICY IF EXISTS tenant_isolation ON client.tenant_branches;
CREATE POLICY tenant_isolation ON client.tenant_branches
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_branches TO ekyc_client_app;

-- ---------------------------------------------------------------------
--  THE BACKFILL — THE BRANCHES THAT EXIST TODAY MOVE INTO THE TABLE.
--
--  The eight branches per tenant are not invented here: they are read
--  OUT of each tenant's own config payload, which is where they
--  actually live today. A tenant's payload is the authority on what
--  that tenant's branches are called, so the backfill copies that
--  tenant's own entries rather than seeding a fixed list — a tenant
--  with eleven branches gets eleven rows, and a tenant with three gets
--  three.
--
--  The DISTINCT ON is what makes one row per branch rather than one
--  per config version: a tenant has several versions (DRAFT,
--  PUBLISHED, ARCHIVED) and they all carry the same eight branches, so
--  the rows have to be collapsed onto the tenant before they are
--  inserted. The ordering picks the NEWEST version's spelling of a
--  branch, because a rename should be carried forward — but the
--  primary key means a second row for the same code would be refused
--  anyway, and `ON CONFLICT DO NOTHING` settles it.
--
--  `ON CONFLICT DO NOTHING` so the backfill does not overwrite a row
--  an administrator has already chosen: a row that is already there
--  was either written by an earlier run of this migration or by the
--  bank's administrator, and NEITHER may be overwritten by a backfill.
--  The administrator's choice is the bank's decision; the backfill is
--  only the starting point.
--
--  THE BRANCHES ARE BACKFILLED AS ACTIVE, because every one of them
--  was being offered to customers before this migration — they were in
--  the payload the customer read. The behaviour before this migration
--  and the behaviour after it are the same, and the status is a NEW
--  thing that defaults to what was already true.
-- ---------------------------------------------------------------------
INSERT INTO client.tenant_branches (client_id, code, name, name_en, district, status)
SELECT DISTINCT ON (v.client_id, b->>'id')
       v.client_id,
       b->>'id',
       COALESCE(NULLIF(b->>'name', ''), b->>'id'),
       NULLIF(b->>'nameEn', ''),
       NULLIF(b->>'district', ''),
       'ACTIVE'
FROM client.config_versions v
CROSS JOIN LATERAL jsonb_array_elements(
    COALESCE(v.payload -> 'stepConfig' -> 'BRANCH_DETAILS' -> 'branches', '[]'::jsonb)
) AS b
WHERE b ? 'id'
  AND NULLIF(b->>'id', '') IS NOT NULL
ORDER BY v.client_id, b->>'id', v.created_at DESC
ON CONFLICT (client_id, code) DO NOTHING;

-- ---------------------------------------------------------------------
--  THE PAYLOAD KEEPS THE MODE AND LOSES THE LIST.
--
--  The branch LIST is now the table's job, read live. The payload
--  keeps only the MODE — whether the customer chooses or the bank
--  assigns — because the mode is part of the pinned journey: a session
--  that started under "the customer chooses" must still be a journey
--  where the customer chooses, three days later.
--
--  The mode is removed from the payload rather than left there
--  duplicated, because two copies of a setting is one copy too many:
--  the moment they disagree, a reader has to guess which one is
--  authoritative, and the guess is the bug. `client.client_settings.
--  branch_selection_mode` is the tenant's setting; the payload's copy
--  is what the PINNED journey used, and after this migration the
--  payload's copy IS the mode and the settings' copy IS the tenant's
--  default. That is the same split the rest of the platform already
--  uses for the enabled step set (the config version pins it, the
--  settings table says what the tenant wants).
--
--  The `branches` key is REMOVED rather than emptied, so a reader that
--  asks for it gets nothing rather than an empty list — and the
--  customer's branch list is served from the table, which is where the
--  active/inactive distinction now lives.
--
--  Only the branches key goes. The mode stays, because the pinned
--  journey still needs it.
-- ---------------------------------------------------------------------
--
--  AND THE `-` IS WRITTEN AS `jsonb #- ARRAY['branches']` RATHER THAN AS
--  `-> ... - 'branches'`. The `-` form is ambiguous to Postgres: the `->`
--  chain yields an untyped `unknown`, and the operator lookup for
--  `unknown - unknown` has more than one candidate, so the statement
--  fails with "operator is not unique: unknown - unknown". The `#-` form
--  takes a typed text[] path and needs no cast.
UPDATE client.config_versions
SET payload = jsonb_set(
        payload,
        '{stepConfig,BRANCH_DETAILS}',
        COALESCE(
            (payload #> '{stepConfig,BRANCH_DETAILS}') #- ARRAY['branches'],
            '{}'::jsonb
        ),
        true
    )
WHERE payload #> '{stepConfig,BRANCH_DETAILS}' ? 'branches';

-- ---------------------------------------------------------------------
--  THE AUDIT TRAIL'S CLOSED VALUE SET IS EXTENDED.
--
--  `client_change_audit.change_type` carries a CHECK constraint with a
--  closed list of values, so a change type that is not in it cannot be
--  written at all. A branch change is a change to the tenant's
--  configuration and belongs in the same trail — it is written
--  SYNCHRONOUSLY, in the same transaction as the change, because "when
--  was this branch closed, and who closed it?" is a question a bank's
--  compliance reviewer asks DURING an incident.
--
--  The constraint is DROPPED and re-added with the extra value rather
--  than being left open, because an open-ended `change_type` would let
--  a future caller write "SOMETHING_CHANGED" and discover a year
--  later that nothing can filter for it. The list stays closed, and it
--  stays a list the code and the database agree on.
--
--  This is ADDITIVE. No column's type, meaning or nullability changes;
--  the constraint's allowed set grows by one value.
--
--  AND THE NEW LIST IS THE UNION OF EVERY VALUE THE PLATFORM WRITES —
--  NOT A REPLACEMENT LIST. The constraint is dropped and re-added, so
--  the list it is re-added with must contain EVERY value the code can
--  write, not just the new one. A replacement list silently DROPS the
--  others, and the symptom is not a migration failure: it is a write
--  that fails at RUNTIME, in production, on the code path that uses the
--  dropped value:
--
--      ERROR: new row for relation "client_change_audit" violates check
--             constraint "client_change_audit_change_type_check"
--
--  That is exactly what happened when this migration first replaced the
--  list with one that had `BRANCH_CHANGED` but not `RISK_MATRIX_CHANGED`
--  — a value V14 had added and the risk service writes. The branch
--  migration was applied to the live database on 2026-12-12, the risk
--  module's own integration test failed with that error, and the list
--  was the cause. It was invisible to the migration's own test, which
--  never wrote a risk-matrix audit row.
--
--  So: when this constraint is widened again, take the union of the
--  current list and the new value, and PROVE IT by writing one row of
--  every kind.
--
--  AND THE DROP IS GUARDED, because Postgres has no `DROP CONSTRAINT IF
--  EXISTS`. The constraint is dropped only when it is there, so the
--  migration can run over a database where it has already been widened
--  by hand — which is exactly the state a hand-applied migration
--  leaves behind. Without the guard the second run would fail on the
--  DROP rather than on the CREATE, and the developer would be looking
--  in the wrong place.
--
--  ---------------------------------------------------------------------
--  THE WHOLE LIST IS RE-DECLARED, AND THE LIST MUST BE COMPLETE
--  ---------------------------------------------------------------------
--
--  Re-declaring the constraint means writing out every allowed value
--  again, and the list below was WRONG the first time this migration
--  was written: it carried `BRANCH_CHANGED` and `KYC_STEPS_CHANGED` but
--  had DROPPED `RISK_MATRIX_CHANGED`, which `client/V14` had added.
--
--  The effect was that a tenant's risk matrix could not be saved at
--  all — every write to `client.client_change_audit` failed with
--
--      ERROR: new row for relation "client_change_audit" violates check
--      constraint "client_change_audit_change_type_check"
--
--  and that took down the risk module's own integration tests.
--
--  THE LESSON IS THE HOUSE ONE: a closed value set is a LIST, and the
--  list is re-written in full every time a value is added. So the list
--  has to be compared against the enum, not against the last list —
--  `ClientAuditService.ChangeType` is the code's own copy, and the two
--  must agree. Adding a value to the enum WITHOUT adding it here is
--  the failure, and it fails at the moment somebody saves a setting,
--  not at the moment somebody edits the migration.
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
            'KYC_STEPS_CHANGED',
            'RISK_MATRIX_CHANGED',
            'BRANCH_CHANGED'
        )
    );
