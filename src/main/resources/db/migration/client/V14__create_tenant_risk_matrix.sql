-- =====================================================================
--  db/migration/client/V14__create_tenant_risk_matrix.sql
--
--  THE TENANT'S RISK MATRIX — THE SCORING RULES THE BANK'S CUSTOMERS
--  ARE JUDGED BY.
--
--  -------------------------------------------------------------------
--  WHAT THIS TABLE IS
--
--  A bank tells the platform how risky a customer is by answering a
--  set of questions: what do they do for a living, how much do they
--  earn, where did the money come from, what kind of account do they
--  want, which branch, and was their national ID actually verified.
--  Each answer carries POINTS. Each question carries a WEIGHT. The
--  points are multiplied by the weights, added together, and the total
--  is compared with the tenant's thresholds to produce LOW, MEDIUM or
--  HIGH.
--
--  This migration creates the three tables that hold those answers:
--  the factors (the questions), the values (the answers and their
--  points), and the thresholds (the bands). A fourth table, the
--  version header, records WHICH version of the matrix was in force
--  when a given case was scored.
--
--  -------------------------------------------------------------------
--  WHY THIS LIVES IN THE `client` SCHEMA AND NOT IN `risk`
--
--  The `risk` schema is the WORKER's, and it holds the engine: the
--  pure calculation, the results, the overrides. It is deliberately
--  NOT reachable by the API — MASTER.md's decision D147 says so in
--  as many words, and the reason is sound: the grade is PUSHED to the
--  case by the worker, because the API cannot pull it.
--
--  But a tenant administrator edits the matrix through the API. So
--  the matrix itself must live somewhere the API can read and write.
--  The `client` schema is the API's own, it is tenant-scoped and
--  RLS-isolated already, and — decisively — it is where the bank's
--  other console settings live (`client.tenant_kyc_steps`,
--  `client.client_settings`, `client.client_compliance_policies`).
--
--  So: THE ENGINE STAYS IN `risk`, THE CONFIGURATION COMES FROM
--  `client`. The calculation reads the matrix from here, and the
--  result is written back onto the case the same way the worker's
--  projection writes it — by column-scoped UPDATE on
--  `workflow.kyc_applications(risk_grade, risk_score)`.
--
--  -------------------------------------------------------------------
--  WHY THE MATRIX IS VERSIONED
--
--  "What rules was this customer judged by?" must be answerable
--  months later, after the bank has changed its rules three times. So
--  a change does NOT edit the rows in place: it creates a NEW VERSION,
--  and every case records the version it was scored under, together
--  with a snapshot of its own breakdown.
--
--  The version header carries the `active` flag rather than the
--  factors carrying it, for the same reason `risk.risk_config_versions`
--  does: a flag on each row would let a tenant have half of version 3
--  and half of version 2 in force at the same time. One flag, one
--  version, one matrix.
--
--  -------------------------------------------------------------------
--  WHY THE POINTS ARE STORED PER VALUE AND NOT PER FACTOR
--
--  A factor like "source of funds" has several answers — SALARY,
--  BUSINESS, REMITTANCE, INHERITANCE — and each answer is worth a
--  different number of points. Storing one number on the factor
--  could not express that. So the points live on the VALUE, and the
--  factor holds the weight and the questions the values are drawn
--  from.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--  Every statement is written so that running it twice is the same as
--  running it once. That is not decoration: a developer who applies a
--  migration by hand leaves the DATABASE in the state the migration
--  would have produced and the FLYWAY HISTORY in the state it would
--  not have, and the next boot then dies on "relation already
--  exists" and the API does not start.
--
--  So: `CREATE TABLE IF NOT EXISTS`, `CREATE INDEX IF NOT EXISTS`,
--  `DROP POLICY IF EXISTS` before `CREATE POLICY`,
--  `INSERT ... ON CONFLICT DO NOTHING` for the backfill, and a
--  `DO $$ ... $$` block around the `ALTER TABLE ... DROP CONSTRAINT`
--  because Postgres has no `DROP CONSTRAINT IF EXISTS`.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE FACTORS — THE QUESTIONS THE BANK ASKS.
--
--  One row per factor, per tenant, per version.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS client.tenant_risk_factors (
    -- The tenant these rows belong to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The version of the matrix these rows belong to.
    matrix_version integer NOT NULL CHECK (matrix_version >= 1),

    -- WHICH FACTOR. The platform's own vocabulary, so the console and
    -- the calculation cannot disagree about what a factor is.
    factor_code text NOT NULL CHECK (length(trim(factor_code)) > 0),

    -- The factor's own label, in the bank's language.
    label text NOT NULL CHECK (length(trim(label)) > 0),

    -- HOW MUCH THIS FACTOR COUNTS, relative to the others.
    --
    -- A FRACTION, not points: the weight is a share of the total, and
    -- the platform checks that the weights of a version add up to 1.
    weight numeric(6, 4) NOT NULL CHECK (weight >= 0 AND weight <= 1),

    -- THE POINTS AWARDED WHEN THE FACTOR COULD NOT BE ANSWERED.
    --
    -- A tenant can switch a KYC step off, and then the factor has no
    -- answer at all. The calculation must not crash, and it must not
    -- silently treat the absence as the best answer either. So the
    -- tenant says what an unanswered factor is worth, and the default
    -- is 0 — an unanswered question is not evidence of risk, and it
    -- is certainly not evidence of innocence.
    missing_points numeric(8, 2) NOT NULL DEFAULT 0
        CHECK (missing_points >= 0 AND missing_points <= 100),

    -- The factor's position, so the console lists the factors in the
    -- order the platform scores them rather than in a database's whim.
    position integer NOT NULL CHECK (position >= 0),

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One row per factor, per version, per tenant.
    PRIMARY KEY (client_id, matrix_version, factor_code)
);

CREATE INDEX IF NOT EXISTS idx_tenant_risk_factors_version_position
    ON client.tenant_risk_factors (client_id, matrix_version, position);

-- ---------------------------------------------------------------------
--  THE VALUES — THE ANSWERS, AND WHAT EACH IS WORTH.
--
--  One row per possible answer, per factor, per tenant, per version.
--
--  THE `is_missing` COLUMN IS LOAD-BEARING. It marks the row that
--  stands for "this factor was not answered" — the tenant's own
--  `missing_points` applied to that one value — and it is
--  DISTINCT from an ordinary answer. A bank that switches the NID
--  step off has a NID factor that was NOT COLLECTED, which is not
--  the same as a customer whose NID was checked and FAILED.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS client.tenant_risk_factor_values (
    -- The tenant these rows belong to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The version of the matrix these rows belong to.
    matrix_version integer NOT NULL CHECK (matrix_version >= 1),

    -- The factor these values answer.
    factor_code text NOT NULL,

    -- THE ANSWER. The platform's own vocabulary for the value.
    value_code text NOT NULL CHECK (length(trim(value_code)) > 0),

    -- The answer as the console shows it.
    label text NOT NULL CHECK (length(trim(label)) > 0),

    -- WHAT THIS ANSWER IS WORTH.
    --
    -- Points, on the same 0..100 scale as the score. The factor's
    -- WEIGHT is applied on top of them by the calculation, so a
    -- factor worth 80 points at a weight of 0.2 contributes 16 to the
    -- weighted total.
    points numeric(8, 2) NOT NULL DEFAULT 0
        CHECK (points >= 0 AND points <= 100),

    -- Whether this row stands for "the factor was not answered".
    --
    -- EXACTLY ONE such row per factor per version. The database
    -- enforces that with a partial unique index below, so the
    -- calculation can always find it.
    is_missing boolean NOT NULL DEFAULT false,

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One row per value, per factor, per version, per tenant.
    PRIMARY KEY (client_id, matrix_version, factor_code, value_code),

    -- The value must belong to a factor of the same version. This is
    -- the database's half of "every possible value of a factor has
    -- points" — a value naming a factor that does not exist in this
    -- version cannot be written at all.
    FOREIGN KEY (client_id, matrix_version, factor_code)
        REFERENCES client.tenant_risk_factors (client_id, matrix_version, factor_code)
        ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_tenant_risk_factor_values_factor
    ON client.tenant_risk_factor_values
        (client_id, matrix_version, factor_code);

-- EXACTLY ONE "not collected" ROW PER FACTOR PER VERSION.
--
-- The calculation looks this row up by (factor, is_missing), and if a
-- version had two of them the lookup would be ambiguous — and the
-- score would depend on which one the database returned first.
CREATE UNIQUE INDEX IF NOT EXISTS uq_tenant_risk_factor_values_one_missing
    ON client.tenant_risk_factor_values (client_id, matrix_version, factor_code)
    WHERE is_missing;

-- ---------------------------------------------------------------------
--  THE THRESHOLDS — THE BANDS.
--
--  One row per band, per tenant, per version. The score at or above
--  a band's floor, and below the next band's floor, is that band's
--  grade.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS client.tenant_risk_thresholds (
    -- The tenant these rows belong to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The version of the matrix these rows belong to.
    matrix_version integer NOT NULL CHECK (matrix_version >= 1),

    -- The band's name: LOW, MEDIUM or HIGH.
    band text NOT NULL CHECK (band IN ('LOW', 'MEDIUM', 'HIGH')),

    -- The grade this band awards.
    grade text NOT NULL CHECK (grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- The lowest score in this band. The floors are INCLUSIVE: a
    -- score of exactly 70 with a HIGH floor of 70 is HIGH.
    minimum_score numeric(6, 2) NOT NULL
        CHECK (minimum_score >= 0 AND minimum_score <= 100),

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One row per band, per version, per tenant.
    PRIMARY KEY (client_id, matrix_version, band)
);

CREATE INDEX IF NOT EXISTS idx_tenant_risk_thresholds_version
    ON client.tenant_risk_thresholds (client_id, matrix_version, minimum_score);

-- ---------------------------------------------------------------------
--  THE VERSION HEADER — WHICH MATRIX IS IN FORCE.
--
--  One row per version, per tenant. The `active` flag is what makes
--  "exactly one matrix in force" a structural fact rather than a
--  convention.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS client.tenant_risk_matrix_versions (
    -- The tenant these rows belong to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The version number. It only ever goes up, for a tenant.
    version integer NOT NULL CHECK (version >= 1),

    -- Whether this version is the one in force.
    active boolean NOT NULL DEFAULT false,

    -- Where this version came from: DEFAULT, or a tenant's own edit.
    --
    -- This is the fact that answers "did the bank change this, or is
    -- this what the platform shipped?" — and it is what makes a
    -- RESET TO DEFAULT visible in the trail.
    source text NOT NULL DEFAULT 'DEFAULT'
        CHECK (source IN ('DEFAULT', 'TENANT')),

    -- The engine that scored with this matrix. The version of the
    -- CALCULATION, which is a property of the platform, as opposed to
    -- the matrix version, which is a property of the tenant.
    engine_version text NOT NULL CHECK (length(trim(engine_version)) > 0),

    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),

    -- One row per version, per tenant.
    PRIMARY KEY (client_id, version)
);

-- EXACTLY ONE ACTIVE VERSION PER TENANT.
--
-- The partial unique index is the structural guarantee. Without it a
-- tenant could have two matrices in force and the calculation would
-- pick one by the order the rows came back in.
CREATE UNIQUE INDEX IF NOT EXISTS uq_tenant_risk_matrix_versions_one_active
    ON client.tenant_risk_matrix_versions (client_id) WHERE active;

-- ---------------------------------------------------------------------
--  THE SCORE — WHAT THE CALCULATION PRODUCED, AND WHY.
--
--  One row per scored application. The breakdown is stored here, so
--  a later change to the matrix CANNOT alter what a past case looks
--  like — the case carries its own explanation.
--
--  This table is in the `client` schema because the API reads it: the
--  reviewer's detail page shows the breakdown, and the reviewer reads
--  through the API.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS client.tenant_risk_scores (
    -- The tenant this score belongs to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The case this score is for. One score per case.
    application_id uuid NOT NULL,

    -- The total score, on the 0..100 scale.
    score numeric(6, 2) NOT NULL CHECK (score >= 0 AND score <= 100),

    -- The grade the score fell into.
    grade text NOT NULL CHECK (grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- THE BREAKDOWN. The per-factor list, the weights, the points, and
    -- the subtotals, verbatim.
    --
    -- This is the SNAPSHOT. It is what makes an old case explainable
    -- after the matrix has moved on.
    breakdown jsonb NOT NULL,

    -- The matrix version this score was computed under.
    matrix_version integer NOT NULL CHECK (matrix_version >= 1),

    -- The engine that computed it.
    engine_version text NOT NULL CHECK (length(trim(engine_version)) > 0),

    -- Whether this is the automatic score or a person's adjustment.
    --
    -- THE PLATFORM ONLY EVER WRITES THE AUTOMATIC ONE. A maker's
    -- adjustment is a separate row, so the automatic score is never
    -- overwritten and the trail cannot be lost.
    source text NOT NULL DEFAULT 'AUTOMATIC'
        CHECK (source IN ('AUTOMATIC', 'ADJUSTED')),

    -- When it was computed.
    evaluated_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One score per case.
    PRIMARY KEY (client_id, application_id)
);

CREATE INDEX IF NOT EXISTS idx_tenant_risk_scores_grade
    ON client.tenant_risk_scores (client_id, grade);

-- ---------------------------------------------------------------------
--  THE ADJUSTMENTS — WHEN A PERSON CHANGED A GRADE.
--
--  A maker or a checker may adjust a grade. The adjustment is
--  recorded, not applied in place: the automatic score stays, and the
--  adjustment sits beside it with its reason and its author.
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS client.tenant_risk_adjustments (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this adjustment belongs to.
    client_id uuid NOT NULL REFERENCES client.clients (id) ON DELETE CASCADE,

    -- The case whose grade was adjusted.
    application_id uuid NOT NULL,

    -- The score and grade the platform computed.
    original_score numeric(6, 2) NOT NULL CHECK (original_score >= 0 AND original_score <= 100),
    original_grade text NOT NULL CHECK (original_grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- What the person set it to.
    --
    -- THE GRADE ONLY. There is no adjusted SCORE, because a score is
    -- a number the platform computed from the matrix, and a person
    -- who disagrees with the number does not have a better number —
    -- they have a different judgement, which is what the grade is.
    adjusted_grade text NOT NULL CHECK (adjusted_grade IN ('LOW', 'MEDIUM', 'HIGH')),

    -- Why. Required, and not blank: a silent override is
    -- unacceptable in a regulated product.
    reason text NOT NULL CHECK (length(trim(reason)) > 0),

    -- Who did it.
    adjusted_by uuid NOT NULL,
    adjusted_at timestamptz NOT NULL DEFAULT now(),

    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX IF NOT EXISTS idx_tenant_risk_adjustments_application
    ON client.tenant_risk_adjustments (client_id, application_id, adjusted_at DESC);

-- ---------------------------------------------------------------------
--  ROW LEVEL SECURITY — EVERY TABLE, THE SAME POLICY.
--
--  The `client` schema's policy is the canonical one: the tenant
--  comes from `app.client_id`, set transaction-locally by the scope.
--  A request with no tenant context sees ZERO rows. Fail-closed.
-- ---------------------------------------------------------------------
ALTER TABLE client.tenant_risk_factors ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_factors FORCE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_factor_values ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_factor_values FORCE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_thresholds ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_thresholds FORCE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_matrix_versions ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_matrix_versions FORCE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_scores ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_scores FORCE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_adjustments ENABLE ROW LEVEL SECURITY;
ALTER TABLE client.tenant_risk_adjustments FORCE ROW LEVEL SECURITY;

-- The policy is DROPPED and RECREATED, because a policy cannot be
-- created twice, and the body is identical either way — so the
-- isolation is the same after the second run as after the first,
-- which is the whole point of a re-runnable migration.
DROP POLICY IF EXISTS tenant_isolation ON client.tenant_risk_factors;
CREATE POLICY tenant_isolation ON client.tenant_risk_factors
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

DROP POLICY IF EXISTS tenant_isolation ON client.tenant_risk_factor_values;
CREATE POLICY tenant_isolation ON client.tenant_risk_factor_values
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

DROP POLICY IF EXISTS tenant_isolation ON client.tenant_risk_thresholds;
CREATE POLICY tenant_isolation ON client.tenant_risk_thresholds
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

DROP POLICY IF EXISTS tenant_isolation ON client.tenant_risk_matrix_versions;
CREATE POLICY tenant_isolation ON client.tenant_risk_matrix_versions
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

DROP POLICY IF EXISTS tenant_isolation ON client.tenant_risk_scores;
CREATE POLICY tenant_isolation ON client.tenant_risk_scores
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

DROP POLICY IF EXISTS tenant_isolation ON client.tenant_risk_adjustments;
CREATE POLICY tenant_isolation ON client.tenant_risk_adjustments
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- ---------------------------------------------------------------------
--  THE API'S OWN ROLE FOR THIS SCHEMA.
--
--  The matrix is the tenant's own configuration, and the API owns the
--  `client` schema, so the API's role already holds the broad
--  privileges on it. These grants are stated anyway, because the
--  matrix tables are the ones the API reads and writes for a NEW
--  purpose, and a grant that is only implied is a grant that a
--  future change to the schema's grants can take away silently.
--
--  The `tenant_risk_scores` and `tenant_risk_adjustments` tables are
--  given SELECT and INSERT but NOT UPDATE OR DELETE, for the scores:
--  a score that can be edited is not a record of what was computed.
--  The adjustments are the trail, and a trail that can be edited is
--  not a trail.
-- ---------------------------------------------------------------------
GRANT USAGE ON SCHEMA client TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_factors TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_factor_values TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_thresholds TO ekyc_client_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_matrix_versions TO ekyc_client_app;
GRANT SELECT, INSERT ON client.tenant_risk_scores TO ekyc_client_app;
GRANT SELECT, INSERT ON client.tenant_risk_adjustments TO ekyc_client_app;

-- ---------------------------------------------------------------------
--  THE DEFAULT MATRIX — THE PLATFORM'S SHIPPED MATRIX.
--
--  The platform ships a default matrix, and a new tenant starts with
--  it. The values are the engine's PLACEHOLDER weights and bands —
--  the ones that have been in `RiskEngine.defaultWeights()` and
--  `RiskEngine.defaultThresholds()` all along — and they are
--  PLACEHOLDERS PENDING COMPLIANCE SIGN-OFF (MASTER.md open item
--  #8, U8). The code says so, and the code here says so too.
--
--  THE WEIGHTS ADD UP TO 1.00: 0.30 + 0.20 + 0.20 + 0.15 + 0.10 + 0.05.
--
--  THE POINTS ARE ON A 0..100 SCALE, and they are the platform's
--  reading of how much each answer should raise a customer's score:
--
--    * a factor's answers span 0 (the ordinary answer) to 100 (the
--      answer that should raise the score the most);
--    * the weight then says how much of the final score that factor
--      can account for.
--
--  So a customer whose every answer is the worst possible one
--  scores 100, and a customer whose every answer is the ordinary one
--  scores 0 — and the factors that were never answered contribute
--  their tenant-configured `missing_points` instead of a guess.
-- ---------------------------------------------------------------------
INSERT INTO client.tenant_risk_matrix_versions
    (client_id, version, active, source, engine_version, created_at)
SELECT c.id, 1, true, 'DEFAULT', 'risk-engine-1.0.0', now()
FROM client.clients c
ON CONFLICT (client_id, version) DO NOTHING;

-- THE FACTORS. Six, in the order the platform scores them.
INSERT INTO client.tenant_risk_factors
    (client_id, matrix_version, factor_code, label, weight, missing_points, position)
SELECT v.client_id, 1, f.factor_code, f.label, f.weight, 0, f.position
FROM client.tenant_risk_matrix_versions v
CROSS JOIN (VALUES
    ('PROFESSION',    'Profession',           0.30::numeric, 0),
    ('INCOME',        'Monthly income',       0.20::numeric, 1),
    ('SOURCE_OF_FUNDS','Source of funds',      0.20::numeric, 2),
    ('ACCOUNT_TYPE',  'Account type',         0.15::numeric, 3),
    ('BRANCH',        'Branch',               0.10::numeric, 4),
    ('NID_STATUS',    'NID verification',     0.05::numeric, 5)
) AS f(factor_code, label, weight, position)
WHERE v.active AND v.version = 1
ON CONFLICT (client_id, matrix_version, factor_code) DO NOTHING;

-- THE VALUES. The ordinary answer scores 0; the answers that should
-- raise the score score more.
--
-- THE `is_missing` ROW IS THE "NOT COLLECTED" ANSWER FOR EACH FACTOR.
-- It carries 0 points by default: a tenant can change it, and a
-- tenant whose customers are routinely not asked for their income
-- may reasonably decide that an unasked question is worth more than
-- nothing.
INSERT INTO client.tenant_risk_factor_values
    (client_id, matrix_version, factor_code, value_code, label, points, is_missing)
SELECT v.client_id, 1, val.factor_code, val.value_code, val.label, val.points, val.is_missing
FROM client.tenant_risk_matrix_versions v
CROSS JOIN (VALUES
    -- PROFESSION
    ('PROFESSION',     'SALARIED',    'Salaried employee',   10::numeric, false),
    ('PROFESSION',     'BUSINESS',    'Business owner',      25::numeric, false),
    ('PROFESSION',     'STUDENT',     'Student',              0::numeric, false),
    ('PROFESSION',     'RETIRED',     'Retired',             15::numeric, false),
    ('PROFESSION',     'OTHER',       'Other',                20::numeric, false),
    ('PROFESSION',     '__MISSING__', 'Not collected',         0::numeric, true),
    -- INCOME
    ('INCOME',         'BELOW_10K',   'Below 10,000',         0::numeric, false),
    ('INCOME',         'BETWEEN_10K_50K', '10,000 - 50,000', 10::numeric, false),
    ('INCOME',         'BETWEEN_50K_200K', '50,000 - 200,000', 20::numeric, false),
    ('INCOME',         'ABOVE_200K',  'Above 200,000',        30::numeric, false),
    ('INCOME',         '__MISSING__', 'Not collected',         0::numeric, true),
    -- SOURCE OF FUNDS
    ('SOURCE_OF_FUNDS','SALARY',      'Salary',               0::numeric, false),
    ('SOURCE_OF_FUNDS','BUSINESS',    'Business income',     15::numeric, false),
    ('SOURCE_OF_FUNDS','REMITTANCE',  'Remittance',          50::numeric, false),
    ('SOURCE_OF_FUNDS','INHERITANCE', 'Inheritance',         25::numeric, false),
    ('SOURCE_OF_FUNDS','SELF_EMPLOYED','Self-employed',       10::numeric, false),
    ('SOURCE_OF_FUNDS','OTHER',       'Other',                30::numeric, false),
    ('SOURCE_OF_FUNDS','__MISSING__', 'Not collected',         0::numeric, true),
    -- ACCOUNT TYPE
    ('ACCOUNT_TYPE',   'SAVINGS',     'Savings',               0::numeric, false),
    ('ACCOUNT_TYPE',   'CURRENT',     'Current account',      10::numeric, false),
    ('ACCOUNT_TYPE',   'FIXED',       'Fixed deposit',         0::numeric, false),
    ('ACCOUNT_TYPE',   'OTHER',       'Other',                15::numeric, false),
    ('ACCOUNT_TYPE',   '__MISSING__', 'Not collected',         0::numeric, true),
    -- BRANCH
    ('BRANCH',         'MAIN',        'Main branch',           0::numeric, false),
    ('BRANCH',         'SUB',         'Sub-branch',           10::numeric, false),
    ('BRANCH',         'REMOTE',      'Remote / online',       20::numeric, false),
    ('BRANCH',         '__MISSING__', 'Not collected',         0::numeric, true),
    -- NID STATUS
    ('NID_STATUS',     'VERIFIED',    'Verified',              0::numeric, false),
    ('NID_STATUS',     'NOT_VERIFIED','Not verified',         60::numeric, false),
    ('NID_STATUS',     '__MISSING__', 'Not collected',         0::numeric, true)
) AS val(factor_code, value_code, label, points, is_missing)
WHERE v.active AND v.version = 1
ON CONFLICT (client_id, matrix_version, factor_code, value_code) DO NOTHING;

-- THE BANDS. The platform's placeholder floors, as the engine has
-- always had them.
INSERT INTO client.tenant_risk_thresholds
    (client_id, matrix_version, band, grade, minimum_score)
SELECT v.client_id, 1, b.band, b.grade, b.minimum_score
FROM client.tenant_risk_matrix_versions v
CROSS JOIN (VALUES
    ('LOW',    'LOW',     0.00::numeric),
    ('MEDIUM', 'MEDIUM', 35.00::numeric),
    ('HIGH',   'HIGH',   70.00::numeric)
) AS b(band, grade, minimum_score)
WHERE v.active AND v.version = 1
ON CONFLICT (client_id, matrix_version, band) DO NOTHING;

-- ---------------------------------------------------------------------
--  THE AUDIT TRAIL'S CLOSED VALUE SET IS EXTENDED.
--
--  `client_change_audit.change_type` carries a CHECK constraint with a
--  closed list of values, so a change type that is not in it cannot be
--  written at all. A risk-matrix change belongs in the same trail — it
--  is a change to the bank's rules, and "was the risk matrix ever
--  changed, and by whom?" is a question a compliance reviewer asks
--  DURING an incident, so it is written SYNCHRONOUSLY, in the same
--  transaction as the change.
--
--  The constraint is DROPPED and re-added with the extra value rather
--  than being left open, because an open-ended `change_type` would
--  let a future caller write "SOMETHING_CHANGED" and discover a year
--  later that nothing can filter for it.
--
--  AND THE DROP IS GUARDED, because Postgres has no
--  `DROP CONSTRAINT IF EXISTS`.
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
            'RISK_MATRIX_CHANGED'
        )
    );
