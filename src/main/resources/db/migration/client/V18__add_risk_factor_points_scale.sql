-- =====================================================================
--  db/migration/client/V18__add_risk_factor_points_scale.sql
--
--  THE SCALE A FACTOR'S OWN POINTS ARE ON.
--
--  -------------------------------------------------------------------
--  WHAT THIS MIGRATION ADDS
--
--  One column on `client.tenant_risk_factors`:
--
--      points_scale  the largest number one of this factor's own
--                    answers can be worth.
--
--  -------------------------------------------------------------------
--  WHY THE FACTOR NEEDS A SCALE AT ALL
--
--  The calculation is a weighted average:
--
--      score = (SUM over factors of points x weight) / (SUM of weights)
--
--  and the weights of a version add up to 1. So the score IS the
--  weighted average of the factors' points — which means every
--  factor's points have to be on the SAME scale. A factor worth 0..100
--  averaged with one worth 0..5 is not a risk score; it is a number
--  with two meanings, and the second factor is invisible next to the
--  first.
--
--  That is exactly the shape this platform was heading into. The three
--  factors the CUSTOMER answers — profession, monthly income, source
--  of funds — are dropdowns the bank owns, and the product ships them
--  on a 1..5 scale ("a higher number means more risk"). The three
--  factors the PLATFORM observes — account type, branch, NID status —
--  have always been on 0..100.
--
--  So `points_scale` records which of those two scales a factor's
--  answers are written on, and the calculation converts each factor's
--  points into the common 0..100 scale before averaging:
--
--      normalised = points x 100 / points_scale
--
--  A customer's profession of "Business owner" is worth 3 on the
--  bank's 1..5 scale, and contributes 60 after normalisation — so it
--  weighs against a NID status of 60 the way it should, instead of
--  being swamped by it.
--
--  -------------------------------------------------------------------
--  WHY THE VALUE IS NOT CHANGED, ONLY ADDED
--
--  The score a case was given must not move because of a migration.
--
--  Every factor that exists today is a DERIVED factor — the customer-
--  answered factors did not exist as dropdowns before this release —
--  and every derived factor was on 0..100. So the backfill sets
--  `points_scale = 100` for every existing row, and the calculation
--  divides by 100 and multiplies by 100, which is exactly the
--  arithmetic it did before. A score computed before this migration
--  and a score computed after it are the same number.
--
--  The three customer-answered factors get `points_scale = 5` when
--  they are written into a matrix, which is done in Java, not here.
--
--  -------------------------------------------------------------------
--  WHY THE MIGRATION IS RE-RUNNABLE
--
--  For the reason given in V13's and V17's headers: a developer who
--  applies a migration by hand must leave the DATABASE in the state the
--  migration would have produced. So:
--
--    * `ADD COLUMN IF NOT EXISTS`, with a default, so adding it to a
--      table that has rows is legal;
--    * the backfill assigns `points_scale = 100` only to rows that do
--      not have one, so a second run changes nothing;
--    * the NOT NULL and the CHECK are set at the end, inside the same
--      transaction as the backfill.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE COLUMN.
--
--  The default is 100 — the scale the platform's own factors have
--  always been on — so a row inserted without naming the scale lands
--  on the scale that keeps the existing arithmetic unchanged.
-- ---------------------------------------------------------------------
ALTER TABLE client.tenant_risk_factors
    ADD COLUMN IF NOT EXISTS points_scale integer NOT NULL DEFAULT 100;

-- ---------------------------------------------------------------------
--  THE BACKFILL — ONLY THE ROWS THAT DO NOT HAVE ONE.
--
--  `WHERE points_scale IS NULL` is a no-op on a column that is NOT
--  NULL with a default, and is kept here so the statement is correct
--  whether or not the column arrived with a default. A second run
--  changes nothing.
-- ---------------------------------------------------------------------
UPDATE client.tenant_risk_factors
SET points_scale = 100
WHERE points_scale IS NULL;

-- ---------------------------------------------------------------------
--  THE CONSTRAINTS.
--
--  A scale of zero would make the normalisation a division by zero,
--  and a scale above 100 would let a factor's points exceed the
--  common scale it is normalised into. So the scale is between 1 and
--  100.
-- ---------------------------------------------------------------------
ALTER TABLE client.tenant_risk_factors
    DROP CONSTRAINT IF EXISTS tenant_risk_factors_points_scale_range;

ALTER TABLE client.tenant_risk_factors
    ADD CONSTRAINT tenant_risk_factors_points_scale_range
    CHECK (points_scale >= 1 AND points_scale <= 100);

-- ---------------------------------------------------------------------
--  THE GRANT.
--
--  The API's own role already holds the broad privileges on the table;
--  the grant is stated anyway, because a grant that is only implied is
--  a grant a future change to the schema's grants can take away
--  silently.
-- ---------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_factors TO ekyc_client_app;
