-- =====================================================================
--  db/migration/client/V15__seed_risk_matrix_on_tenant_creation.sql
--
--  A NEW TENANT MUST START WITH THE DEFAULT RISK MATRIX.
--
--  -------------------------------------------------------------------
--  THE DEFECT THIS FIXES
--
--  `V14` seeded the default matrix for every tenant that EXISTED when it
--  ran. A tenant onboarded AFTERWARDS got nothing — no matrix version,
--  no factors, no bands.
--
--  And the consequence is SILENT, which is what makes it a defect worth
--  a migration:
--
--    * the tenant's cases are never scored, because there is no matrix
--      to score them with;
--    * the console says "No risk score yet" — which is TRUE, and is
--      indistinguishable from a case submitted before the matrix
--      existed;
--    * nothing anywhere says "this tenant has no risk matrix".
--
--  A reviewer would conclude the platform does not score customers.
--
--  -------------------------------------------------------------------
--  WHY THE FIX IS IN THE DATABASE AND NOT IN THE ONBOARDING CODE
--
--  Because `client.create_client` is the platform's ONBOARDING FUNCTION,
--  and it is the only way a tenant comes into existence:
--
--    * the platform console calls it;
--    * the API's `PlatformClientService` calls it.
--
--  And it already seeds the tenant's SETTINGS row in the same call —
--  exactly the same shape of requirement. "A tenant cannot exist
--  without its settings row" and "a tenant cannot exist without its
--  risk matrix" are the same rule about the same thing, and putting
--  the second beside the first is the way to make it true.
--
--  Doing it in Java instead would mean two places that create a tenant,
--  and the one that forgot would produce a tenant with no matrix — the
--  exact defect this migration exists to remove.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION IS REPLACED AND NOT EXTENDED BY A TRIGGER
--
--  Because `create_client` is SECURITY DEFINER and is the platform's
--  own onboarding primitive. Re-creating it with the matrix inserts
--  keeps ONE definition of "what a new tenant gets", and it keeps the
--  three inserts atomic — a tenant whose matrix failed to insert would
--  roll the whole onboarding back, rather than leaving a tenant that
--  exists but cannot be scored.
--
--  A TRIGGER on `client.clients` would fire for EVERY insert into that
--  table, including ones that did not come from onboarding — and it
--  would fire for the `V14` backfill too, which is not what is wanted.
--
--  -------------------------------------------------------------------
--  THE DEFAULT MATRIX IS DEFINED IN ONE PLACE
--
--  The values below are the platform's default matrix — the same six
--  factors, the same weights, the same points and the same bands that
--  `V14` wrote for the tenants that existed then. They are written out
--  again here because a SQL function cannot read them from the tenants
--  it is creating them for.
--
--  That duplication is the price of the database being the source of
--  truth for "what a new tenant gets". The alternative — a Java
--  constant copied into the function — would be the same duplication
--  with an extra hop.
--
--  AND THE RESET-TO-DEFAULT ALREADY READS FROM HERE: `copyDefaultMatrix`
--  copies the tenant's version-1 rows, which are these rows. So a
--  tenant that resets gets exactly what a new tenant starts with.
-- =====================================================================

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
    --
    -- Version 1, active, and marked as the DEFAULT — so a tenant
    -- administrator who resets their matrix gets this same matrix back,
    -- and so the audit trail can say "this was the platform's default"
    -- rather than "this was somebody's typing".
    INSERT INTO client.tenant_risk_matrix_versions
        (client_id, version, active, source, engine_version, created_at)
    VALUES (p_id, 1, true, 'DEFAULT', 'risk-engine-1.0.0', now());

    -- THE SIX FACTORS, WITH THE PLATFORM'S WEIGHTS.
    --
    -- THE WEIGHTS ADD UP TO 1.00: 0.30 + 0.20 + 0.20 + 0.15 + 0.10 + 0.05.
    INSERT INTO client.tenant_risk_factors
        (client_id, matrix_version, factor_code, label, weight, missing_points, position)
    VALUES
        (p_id, 1, 'PROFESSION',     'Profession',       0.30, 0, 0),
        (p_id, 1, 'INCOME',         'Monthly income',   0.20, 0, 1),
        (p_id, 1, 'SOURCE_OF_FUNDS','Source of funds',  0.20, 0, 2),
        (p_id, 1, 'ACCOUNT_TYPE',   'Account type',     0.15, 0, 3),
        (p_id, 1, 'BRANCH',         'Branch',           0.10, 0, 4),
        (p_id, 1, 'NID_STATUS',     'NID verification', 0.05, 0, 5);

    -- THE ANSWERS, AND THE "NOT COLLECTED" ANSWER FOR EACH FACTOR.
    --
    -- The `is_missing` row is the answer a factor falls back to when the
    -- question was not asked — the tenant disabled the step, or the
    -- customer never answered it. It carries 0 points by default, and a
    -- tenant may change it: a bank whose customers are routinely not
    -- asked for their income may reasonably decide that an unasked
    -- question is worth more than nothing.
    INSERT INTO client.tenant_risk_factor_values
        (client_id, matrix_version, factor_code, value_code, label, points, is_missing)
    VALUES
        -- PROFESSION
        (p_id, 1, 'PROFESSION',     'SALARIED',     'Salaried employee',   10, false),
        (p_id, 1, 'PROFESSION',     'BUSINESS',     'Business owner',      25, false),
        (p_id, 1, 'PROFESSION',     'STUDENT',      'Student',              0, false),
        (p_id, 1, 'PROFESSION',     'RETIRED',      'Retired',             15, false),
        (p_id, 1, 'PROFESSION',     'OTHER',        'Other',               20, false),
        (p_id, 1, 'PROFESSION',     '__MISSING__',  'Not collected',        0, true),
        -- INCOME
        (p_id, 1, 'INCOME',         'BELOW_10K',        'Below 10,000',         0, false),
        (p_id, 1, 'INCOME',         'BETWEEN_10K_50K',  '10,000 - 50,000',     10, false),
        (p_id, 1, 'INCOME',         'BETWEEN_50K_200K', '50,000 - 200,000',    20, false),
        (p_id, 1, 'INCOME',         'ABOVE_200K',       'Above 200,000',       30, false),
        (p_id, 1, 'INCOME',         '__MISSING__',      'Not collected',        0, true),
        -- SOURCE OF FUNDS
        (p_id, 1, 'SOURCE_OF_FUNDS','SALARY',       'Salary',               0, false),
        (p_id, 1, 'SOURCE_OF_FUNDS','BUSINESS',     'Business income',     15, false),
        (p_id, 1, 'SOURCE_OF_FUNDS','REMITTANCE',   'Remittance',          50, false),
        (p_id, 1, 'SOURCE_OF_FUNDS','INHERITANCE',  'Inheritance',         25, false),
        (p_id, 1, 'SOURCE_OF_FUNDS','SELF_EMPLOYED','Self-employed',       10, false),
        (p_id, 1, 'SOURCE_OF_FUNDS','OTHER',        'Other',               30, false),
        (p_id, 1, 'SOURCE_OF_FUNDS','__MISSING__', 'Not collected',        0, true),
        -- ACCOUNT TYPE
        (p_id, 1, 'ACCOUNT_TYPE',   'SAVINGS',     'Savings',               0, false),
        (p_id, 1, 'ACCOUNT_TYPE',   'CURRENT',     'Current account',      10, false),
        (p_id, 1, 'ACCOUNT_TYPE',   'STUDENT',     'Student account',       0, false),
        (p_id, 1, 'ACCOUNT_TYPE',   'FIXED',       'Fixed deposit',         0, false),
        (p_id, 1, 'ACCOUNT_TYPE',   'DPS',         'Deposit pension scheme', 0, false),
        (p_id, 1, 'ACCOUNT_TYPE',   'OTHER',       'Other',                15, false),
        (p_id, 1, 'ACCOUNT_TYPE',   '__MISSING__', 'Not collected',         0, true),
        -- BRANCH
        (p_id, 1, 'BRANCH',         'MAIN',        'Main branch',           0, false),
        (p_id, 1, 'BRANCH',         'SUB',         'Sub-branch',           10, false),
        (p_id, 1, 'BRANCH',         'REMOTE',      'Remote / online',       20, false),
        (p_id, 1, 'BRANCH',         '__MISSING__', 'Not collected',         0, true),
        -- NID STATUS
        (p_id, 1, 'NID_STATUS',     'VERIFIED',    'Verified',              0, false),
        (p_id, 1, 'NID_STATUS',     'NOT_VERIFIED','Not verified',         60, false),
        (p_id, 1, 'NID_STATUS',     '__MISSING__', 'Not collected',         0, true);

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
--  AND THE TENANTS THAT EXIST BUT WERE NEVER SEEDED.
--
--  `V14` seeded the tenants that existed when it ran. A tenant created
--  between `V14` and this migration — in a deployment where the two
--  migrations are applied together, that is none, but in a rolling
--  deployment it is every tenant onboarded in the interval — has no
--  matrix.
--
--  So the backfill runs here too, and it is the same statement as the
--  one in `V14`: every tenant without a version 1 gets one, with the
--  same factors, the same answers and the same bands.
--
--  The statement is idempotent, because it keys on the version and on
--  `ON CONFLICT DO NOTHING`.
-- ---------------------------------------------------------------------
INSERT INTO client.tenant_risk_matrix_versions
    (client_id, version, active, source, engine_version, created_at)
SELECT c.id, 1, true, 'DEFAULT', 'risk-engine-1.0.0', now()
FROM client.clients c
WHERE NOT EXISTS (
    SELECT 1 FROM client.tenant_risk_matrix_versions v
    WHERE v.client_id = c.id AND v.version = 1
)
ON CONFLICT (client_id, version) DO NOTHING;

INSERT INTO client.tenant_risk_factors
    (client_id, matrix_version, factor_code, label, weight, missing_points, position)
SELECT v.client_id, 1, f.factor_code, f.label, f.weight, 0, f.position
FROM client.tenant_risk_matrix_versions v
CROSS JOIN (VALUES
    ('PROFESSION',     'Profession',       0.30::numeric, 0),
    ('INCOME',        'Monthly income',   0.20::numeric, 1),
    ('SOURCE_OF_FUNDS','Source of funds',  0.20::numeric, 2),
    ('ACCOUNT_TYPE',  'Account type',     0.15::numeric, 3),
    ('BRANCH',        'Branch',           0.10::numeric, 4),
    ('NID_STATUS',    'NID verification', 0.05::numeric, 5)
) AS f(factor_code, label, weight, position)
WHERE v.version = 1
ON CONFLICT (client_id, matrix_version, factor_code) DO NOTHING;

INSERT INTO client.tenant_risk_factor_values
    (client_id, matrix_version, factor_code, value_code, label, points, is_missing)
SELECT v.client_id, 1, val.factor_code, val.value_code, val.label, val.points, val.is_missing
FROM client.tenant_risk_matrix_versions v
CROSS JOIN (VALUES
    ('PROFESSION',     'SALARIED',    'Salaried employee',   10::numeric, false),
    ('PROFESSION',     'BUSINESS',    'Business owner',      25::numeric, false),
    ('PROFESSION',     'STUDENT',     'Student',              0::numeric, false),
    ('PROFESSION',     'RETIRED',     'Retired',             15::numeric, false),
    ('PROFESSION',     'OTHER',       'Other',               20::numeric, false),
    ('PROFESSION',     '__MISSING__', 'Not collected',        0::numeric, true),
    ('INCOME',         'BELOW_10K',   'Below 10,000',         0::numeric, false),
    ('INCOME',         'BETWEEN_10K_50K',   '10,000 - 50,000',  10::numeric, false),
    ('INCOME',         'BETWEEN_50K_200K',  '50,000 - 200,000', 20::numeric, false),
    ('INCOME',         'ABOVE_200K',  'Above 200,000',       30::numeric, false),
    ('INCOME',         '__MISSING__', 'Not collected',         0::numeric, true),
    ('SOURCE_OF_FUNDS','SALARY',      'Salary',                0::numeric, false),
    ('SOURCE_OF_FUNDS','BUSINESS',    'Business income',      15::numeric, false),
    ('SOURCE_OF_FUNDS','REMITTANCE',  'Remittance',           50::numeric, false),
    ('SOURCE_OF_FUNDS','INHERITANCE', 'Inheritance',          25::numeric, false),
    ('SOURCE_OF_FUNDS','SELF_EMPLOYED','Self-employed',       10::numeric, false),
    ('SOURCE_OF_FUNDS','OTHER',       'Other',                30::numeric, false),
    ('SOURCE_OF_FUNDS','__MISSING__', 'Not collected',         0::numeric, true),
    ('ACCOUNT_TYPE',   'SAVINGS',     'Savings',                0::numeric, false),
    ('ACCOUNT_TYPE',   'CURRENT',     'Current account',       10::numeric, false),
    ('ACCOUNT_TYPE',   'STUDENT',     'Student account',        0::numeric, false),
    ('ACCOUNT_TYPE',   'FIXED',       'Fixed deposit',          0::numeric, false),
    ('ACCOUNT_TYPE',   'DPS',         'Deposit pension scheme', 0::numeric, false),
    ('ACCOUNT_TYPE',   'OTHER',       'Other',                 15::numeric, false),
    ('ACCOUNT_TYPE',   '__MISSING__', 'Not collected',          0::numeric, true),
    ('BRANCH',         'MAIN',        'Main branch',            0::numeric, false),
    ('BRANCH',         'SUB',         'Sub-branch',            10::numeric, false),
    ('BRANCH',         'REMOTE',      'Remote / online',       20::numeric, false),
    ('BRANCH',         '__MISSING__', 'Not collected',          0::numeric, true),
    ('NID_STATUS',     'VERIFIED',    'Verified',               0::numeric, false),
    ('NID_STATUS',     'NOT_VERIFIED','Not verified',          60::numeric, false),
    ('NID_STATUS',     '__MISSING__', 'Not collected',          0::numeric, true)
) AS val(factor_code, value_code, label, points, is_missing)
WHERE v.version = 1
ON CONFLICT (client_id, matrix_version, factor_code, value_code) DO NOTHING;

INSERT INTO client.tenant_risk_thresholds
    (client_id, matrix_version, band, grade, minimum_score)
SELECT v.client_id, 1, b.band, b.grade, b.minimum_score
FROM client.tenant_risk_matrix_versions v
CROSS JOIN (VALUES
    ('LOW',    'LOW',     0.00::numeric),
    ('MEDIUM', 'MEDIUM', 35.00::numeric),
    ('HIGH',   'HIGH',   70.00::numeric)
) AS b(band, grade, minimum_score)
WHERE v.version = 1
ON CONFLICT (client_id, matrix_version, band) DO NOTHING;
