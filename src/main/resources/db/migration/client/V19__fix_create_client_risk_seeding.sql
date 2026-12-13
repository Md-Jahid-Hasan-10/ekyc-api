-- =====================================================================
--  db/migration/client/V19__fix_create_client_risk_seeding.sql
--
--  THE ONBOARDING FUNCTION SEEDS THE MATRIX THE PLATFORM SHIPS.
--
--  -------------------------------------------------------------------
--  THE DEFECT THIS FIXES
--
--  Two defects, and the second is the one that bites.
--
--  ONE: THE FUNCTION DID NOT SUPPLY `position`.
--
--    `V17` made `client.tenant_risk_factor_values.position` NOT NULL —
--    the order of an answer is DATA, and an answer with no order would
--    be listed arbitrarily. But `V15`'s `client.create_client` still
--    inserted the answers WITHOUT that column. So:
--
--      * onboarding a new tenant FAILED, with
--        "null value in column "position" ... violates not-null
--        constraint";
--      * and the failure was AT ONBOARDING — the one moment the
--        platform must not fail.
--
--    This is the shape of defect a migration can only be caught by:
--    the schema changed under a function that had been written against
--    the old schema, and the two were never in the same file.
--
--  TWO: THE FUNCTION SEEDED THE OLD ANSWERS ON THE OLD SCALE.
--
--    The three factors the CUSTOMER answers — profession, monthly
--    income, source of funds — are dropdowns the BANK owns, and the
--    product ships them on a 1..5 scale ("a higher number means more
--    risk"). But the function still seeded the platform's first
--    answers: a salaried employee worth 10 points, income bands that
--    started at 10,000 BDT, a remittance worth 50.
--
--    Two things are wrong with that, and they are wrong in DIFFERENT
--    ways:
--
--      * the SCALE is wrong — a customer's profession worth 3 has to
--        live on the same scale as the other factors' points, or the
--        weighted average that produces the score is meaningless;
--      * the ANSWERS are wrong — the bands the product specifies are
--        "Below 25,000", "25,000 to 50,000", and so on, and a bank
--        that reads "Below 10,000" on a Bangladeshi account-opening
--        form is reading the wrong question.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS REPLACED RATHER THAN PATCHED
--
--  Because `client.create_client` is the platform's ONBOARDING
--  FUNCTION and it is the only way a tenant comes into existence.
--  Re-creating it with the corrected inserts keeps ONE definition of
--  "what a new tenant gets" — and `client.copy_default_matrix` reads
--  a tenant's version-1 rows, so a tenant that resets gets exactly
--  what a new tenant starts with.
--
--  -------------------------------------------------------------------
--  WHY THE EXISTING TENANTS ARE REPAIRED TOO
--
--  Because the tenants that exist today were seeded by the broken
--  function — or by `V14`, which had the same answers. Their version
--  1 carries the old answers on the old scale, and a customer who
--  picks "Business owner" from the console's dropdown would be scored
--  against a version-1 answer that no longer exists.
--
--  So this migration REWRITES the customer-answered factors' answers
--  on version 1, for every tenant, in place. The DERIVED factors —
--  account type, branch, NID status — are NOT touched: they were
--  never customer-answered, they were always on 0..100, and their
--  points are the platform's observation rather than the bank's
--  configuration.
--
--  AND THE TENANTS THAT HAVE ALREADY EDITED THEIR MATRIX ARE NOT
--  TOUCHED EITHER. A tenant whose active version is NOT 1 has moved
--  on — the administrator has published their own version — and that
--  version is the bank's decision, which this migration has no
--  business overwriting. Only the version-1 DEFAULT is repaired.
--
--  -------------------------------------------------------------------
--  WHY THE MIGRATION IS RE-RUNNABLE
--
--  For the reason given in `V13`'s and `V17`'s headers: a developer
--  who applies a migration by hand must leave the DATABASE in the
--  state the migration would have produced. So:
--
--    * `CREATE OR REPLACE FUNCTION`, which is idempotent by
--      construction;
--    * the repair statements delete before they insert, so a second
--      run reaches the same state;
--    * the whole thing is inside one transaction, so a failure leaves
--      the database as it was.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE ONBOARDING FUNCTION, CORRECTED.
--
--  The answers are the ones the product specifies, on the scale it
--  specifies, with the ORDER the console shows them in.
-- ---------------------------------------------------------------------
CREATE OR REPLACE FUNCTION client.create_client(
    p_id uuid,
    p_name text,
    p_environment text,
    p_contact_email text
)
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
AS $$
BEGIN
    INSERT INTO client.clients (id, name, environment, status, contact_email)
    VALUES (p_id, p_name, p_environment, 'ACTIVE', p_contact_email);

    INSERT INTO client.client_settings (client_id)
    VALUES (p_id);

    -- THE TENANT'S FIRST RISK MATRIX.
    INSERT INTO client.tenant_risk_matrix_versions
        (client_id, version, active, source, engine_version, created_at)
    VALUES (p_id, 1, true, 'DEFAULT', 'risk-engine-1.0.0', now());

    -- THE SIX FACTORS, WITH THE PLATFORM'S WEIGHTS.
    --
    -- The weights add up to 1.00: 0.30 + 0.20 + 0.20 + 0.15 + 0.10 + 0.05.
    --
    -- AND THE POINTS SCALE. The three factors the CUSTOMER answers are
    -- dropdowns on a 1..5 scale, so their scale is 5. The three the
    -- PLATFORM observes have always been on 0..100, so their scale
    -- stays 100 — and a score computed before this release and a score
    -- computed after it are the same number.
    INSERT INTO client.tenant_risk_factors
        (client_id, matrix_version, factor_code, label, weight, missing_points,
         position, points_scale)
    VALUES
        (p_id, 1, 'PROFESSION',      'Profession',       0.30, 0, 0, 5),
        (p_id, 1, 'INCOME',          'Monthly income',   0.20, 0, 1, 5),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'Source of funds',  0.20, 0, 2, 5),
        (p_id, 1, 'ACCOUNT_TYPE',    'Account type',     0.15, 0, 3, 100),
        (p_id, 1, 'BRANCH',          'Branch',           0.10, 0, 4, 100),
        (p_id, 1, 'NID_STATUS',      'NID verification', 0.05, 0, 5, 100);

    -- THE ANSWERS, AND THE "NOT COLLECTED" ANSWER FOR EACH FACTOR.
    --
    -- The `is_missing` row is the answer a factor falls back to when
    -- the question was not asked — the tenant disabled the step, or
    -- the customer never answered it. It carries 0 points by default,
    -- and a tenant may change it: a bank whose customers are routinely
    -- not asked for their income may reasonably decide that an unasked
    -- question is worth more than nothing.
    --
    -- The `position` is the order the console shows the answers in,
    -- and it is DATA — so it is written here, not left to a default.
    INSERT INTO client.tenant_risk_factor_values
        (client_id, matrix_version, factor_code, value_code, label, points,
         is_missing, position, active)
    VALUES
        -- PROFESSION — a higher number means more risk.
        (p_id, 1, 'PROFESSION', 'SALARIED_PRIVATE',        'Salaried (private)',                   1, false,  0, true),
        (p_id, 1, 'PROFESSION', 'GOVERNMENT_SERVICE',      'Government service',                   1, false,  1, true),
        (p_id, 1, 'PROFESSION', 'BUSINESS_OWNER',          'Business owner',                       3, false,  2, true),
        (p_id, 1, 'PROFESSION', 'SELF_EMPLOYED_FREELANCER','Self-employed / Freelancer',           3, false,  3, true),
        (p_id, 1, 'PROFESSION', 'PROFESSIONAL',            'Professional (doctor, engineer, lawyer)',2, false,  4, true),
        (p_id, 1, 'PROFESSION', 'STUDENT',                 'Student',                              1, false,  5, true),
        (p_id, 1, 'PROFESSION', 'HOMEMAKER',               'Homemaker',                            1, false,  6, true),
        (p_id, 1, 'PROFESSION', 'FARMER',                  'Farmer',                               2, false,  7, true),
        (p_id, 1, 'PROFESSION', 'RETIRED',                 'Retired',                              1, false,  8, true),
        (p_id, 1, 'PROFESSION', 'POLITICIAN_SPO',          'Politician / senior public official',  5, false,  9, true),
        (p_id, 1, 'PROFESSION', 'UNEMPLOYED',              'Unemployed',                           4, false, 10, true),
        (p_id, 1, 'PROFESSION', 'OTHER',                   'Other',                                3, false, 11, true),
        -- MONTHLY INCOME, IN BDT.
        (p_id, 1, 'INCOME', 'BELOW_25K',           'Below 25,000',        1, false, 0, true),
        (p_id, 1, 'INCOME', 'BETWEEN_25K_50K',     '25,000 to 50,000',    1, false, 1, true),
        (p_id, 1, 'INCOME', 'BETWEEN_50K_100K',    '50,001 to 100,000',   2, false, 2, true),
        (p_id, 1, 'INCOME', 'BETWEEN_100K_200K',   '100,001 to 200,000',  3, false, 3, true),
        (p_id, 1, 'INCOME', 'ABOVE_200K',          'Above 200,000',       4, false, 4, true),
        -- SOURCE OF FUNDS.
        (p_id, 1, 'SOURCE_OF_FUNDS', 'SALARY',             'Salary',              1, false, 0, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'BUSINESS_INCOME',    'Business income',     3, false, 1, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'REMITTANCE',         'Remittance',          4, false, 2, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'SAVINGS',            'Savings',             1, false, 3, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'INVESTMENT',         'Investment',          2, false, 4, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'INHERITANCE_OR_GIFT','Inheritance or gift', 2, false, 5, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'AGRICULTURE',        'Agriculture',         2, false, 6, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', 'OTHER',              'Other',               3, false, 7, true),
        -- ACCOUNT TYPE — DERIVED, so it was never on the 1..5 scale.
        (p_id, 1, 'ACCOUNT_TYPE', 'SAVINGS',     'Savings',                 0, false, 0, true),
        (p_id, 1, 'ACCOUNT_TYPE', 'CURRENT',     'Current account',        10, false, 1, true),
        (p_id, 1, 'ACCOUNT_TYPE', 'STUDENT',     'Student account',         0, false, 2, true),
        (p_id, 1, 'ACCOUNT_TYPE', 'FIXED',       'Fixed deposit',           0, false, 3, true),
        (p_id, 1, 'ACCOUNT_TYPE', 'DPS',         'Deposit pension scheme',  0, false, 4, true),
        (p_id, 1, 'ACCOUNT_TYPE', 'OTHER',       'Other',                  15, false, 5, true),
        -- BRANCH — DERIVED.
        (p_id, 1, 'BRANCH', 'MAIN',   'Main branch',       0, false, 0, true),
        (p_id, 1, 'BRANCH', 'SUB',    'Sub-branch',       10, false, 1, true),
        (p_id, 1, 'BRANCH', 'REMOTE', 'Remote / online',  20, false, 2, true),
        -- NID STATUS — DERIVED.
        (p_id, 1, 'NID_STATUS', 'VERIFIED',     'Verified',      0, false, 0, true),
        (p_id, 1, 'NID_STATUS', 'NOT_VERIFIED', 'Not verified', 60, false, 1, true),
        -- THE "NOT COLLECTED" ANSWERS, LAST IN EVERY FACTOR.
        (p_id, 1, 'PROFESSION',      '__MISSING__', 'Not collected', 0, true, 9999, true),
        (p_id, 1, 'INCOME',          '__MISSING__', 'Not collected', 0, true, 9999, true),
        (p_id, 1, 'SOURCE_OF_FUNDS', '__MISSING__', 'Not collected', 0, true, 9999, true),
        (p_id, 1, 'ACCOUNT_TYPE',    '__MISSING__', 'Not collected', 0, true, 9999, true),
        (p_id, 1, 'BRANCH',          '__MISSING__', 'Not collected', 0, true, 9999, true),
        (p_id, 1, 'NID_STATUS',      '__MISSING__', 'Not collected', 0, true, 9999, true);

    -- THE BANDS.
    INSERT INTO client.tenant_risk_thresholds
        (client_id, matrix_version, band, grade, minimum_score)
    VALUES
        (p_id, 1, 'LOW',    'LOW',     0.00),
        (p_id, 1, 'MEDIUM', 'MEDIUM', 35.00),
        (p_id, 1, 'HIGH',   'HIGH',   70.00);
END;
$$;

ALTER FUNCTION client.create_client(uuid, text, text, text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION client.create_client(uuid, text, text, text) TO ekyc_client_app;

-- ---------------------------------------------------------------------
--  THE EXISTING TENANTS' VERSION 1, REPAIRED.
--
--  Only the three CUSTOMER-ANSWERED factors are rewritten. The derived
--  factors keep their answers and their points, because those were never
--  customer-answered and were always on 0..100.
--
--  And only version 1 is rewritten. A tenant whose active version is
--  something else has published the bank's own matrix, and that is the
--  bank's decision.
-- ---------------------------------------------------------------------

-- THE POINTS SCALE of the three customer-answered factors, on version 1.
--
-- The scale is what the calculation divides by, so a factor left at 100
-- would have its 1..5 points averaged against 0..100 points and would
-- contribute almost nothing to the score.
UPDATE client.tenant_risk_factors
SET points_scale = 5
WHERE matrix_version = 1
  AND factor_code IN ('PROFESSION', 'INCOME', 'SOURCE_OF_FUNDS')
  AND points_scale IS DISTINCT FROM 5;

-- THE OLD CUSTOMER-ANSWERED ANSWERS GO FIRST.
--
-- The delete is scoped to version 1 and to the three factors, so a
-- derived factor's answers are untouched — and so the INSERT below
-- cannot collide with a row that is already correct.
DELETE FROM client.tenant_risk_factor_values v
USING client.tenant_risk_factors f
WHERE v.client_id = f.client_id
  AND v.matrix_version = f.matrix_version
  AND v.factor_code = f.factor_code
  AND f.matrix_version = 1
  AND f.factor_code IN ('PROFESSION', 'INCOME', 'SOURCE_OF_FUNDS')
  AND v.value_code <> '__MISSING__';

-- AND THE NEW ONES GO IN — WITH THEIR ORDER.
INSERT INTO client.tenant_risk_factor_values
    (client_id, matrix_version, factor_code, value_code, label, points,
     is_missing, position, active)
SELECT f.client_id, 1, val.factor_code, val.value_code, val.label, val.points,
       false, val.position, true
FROM client.tenant_risk_factors f
CROSS JOIN (VALUES
    ('PROFESSION', 'SALARIED_PRIVATE',        'Salaried (private)',                    1::numeric,  0),
    ('PROFESSION', 'GOVERNMENT_SERVICE',      'Government service',                    1::numeric,  1),
    ('PROFESSION', 'BUSINESS_OWNER',          'Business owner',                        3::numeric,  2),
    ('PROFESSION', 'SELF_EMPLOYED_FREELANCER','Self-employed / Freelancer',            3::numeric,  3),
    ('PROFESSION', 'PROFESSIONAL',            'Professional (doctor, engineer, lawyer)',2::numeric, 4),
    ('PROFESSION', 'STUDENT',                 'Student',                               1::numeric,  5),
    ('PROFESSION', 'HOMEMAKER',               'Homemaker',                             1::numeric,  6),
    ('PROFESSION', 'FARMER',                  'Farmer',                                2::numeric,  7),
    ('PROFESSION', 'RETIRED',                 'Retired',                               1::numeric,  8),
    ('PROFESSION', 'POLITICIAN_SPO',          'Politician / senior public official',   5::numeric,  9),
    ('PROFESSION', 'UNEMPLOYED',              'Unemployed',                            4::numeric, 10),
    ('PROFESSION', 'OTHER',                   'Other',                                 3::numeric, 11),
    ('INCOME', 'BELOW_25K',         'Below 25,000',       1::numeric, 0),
    ('INCOME', 'BETWEEN_25K_50K',   '25,000 to 50,000',   1::numeric, 1),
    ('INCOME', 'BETWEEN_50K_100K',  '50,001 to 100,000',  2::numeric, 2),
    ('INCOME', 'BETWEEN_100K_200K', '100,001 to 200,000', 3::numeric, 3),
    ('INCOME', 'ABOVE_200K',        'Above 200,000',      4::numeric, 4),
    ('SOURCE_OF_FUNDS', 'SALARY',             'Salary',              1::numeric, 0),
    ('SOURCE_OF_FUNDS', 'BUSINESS_INCOME',    'Business income',     3::numeric, 1),
    ('SOURCE_OF_FUNDS', 'REMITTANCE',         'Remittance',          4::numeric, 2),
    ('SOURCE_OF_FUNDS', 'SAVINGS',            'Savings',             1::numeric, 3),
    ('SOURCE_OF_FUNDS', 'INVESTMENT',         'Investment',          2::numeric, 4),
    ('SOURCE_OF_FUNDS', 'INHERITANCE_OR_GIFT','Inheritance or gift', 2::numeric, 5),
    ('SOURCE_OF_FUNDS', 'AGRICULTURE',        'Agriculture',         2::numeric, 6),
    ('SOURCE_OF_FUNDS', 'OTHER',              'Other',               3::numeric, 7)
) AS val(factor_code, value_code, label, points, position)
WHERE f.matrix_version = 1
  AND f.factor_code IN ('PROFESSION', 'INCOME', 'SOURCE_OF_FUNDS')
ON CONFLICT (client_id, matrix_version, factor_code, value_code) DO NOTHING;

-- AND THE "NOT COLLECTED" ANSWERS GET THEIR ORDER.
--
-- They are already there — every factor has one — but their `position`
-- may be a leftover. The calculation reads them by CODE, not by
-- position, so this is about the console's list, not about the score.
UPDATE client.tenant_risk_factor_values
SET position = 9999
WHERE value_code = '__MISSING__'
  AND position IS DISTINCT FROM 9999;

-- ---------------------------------------------------------------------
--  THE GRANT.
--
--  The API's own role already holds the broad privileges; the grant is
--  stated anyway, because a grant that is only implied is a grant a
--  future change to the schema's grants can take away silently.
-- ---------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_factors TO ekyc_client_app;

GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_factor_values TO ekyc_client_app;
