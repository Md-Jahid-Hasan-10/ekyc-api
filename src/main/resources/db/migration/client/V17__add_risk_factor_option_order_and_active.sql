-- =====================================================================
--  db/migration/client/V17__add_risk_factor_option_order_and_active.sql
--
--  THE DROPDOWN OPTIONS A BANK'S CUSTOMERS CHOOSE FROM — THEIR ORDER,
--  AND WHETHER THEY ARE STILL OFFERED.
--
--  -------------------------------------------------------------------
--  WHAT THIS MIGRATION ADDS
--
--  Two columns on `client.tenant_risk_factor_values`:
--
--      position  the order the console lists the option in, and the
--                order the customer sees the dropdown in;
--      active    whether the option is still offered to customers.
--
--  -------------------------------------------------------------------
--  WHY THE ORDER WAS NOT A COLUMN ALREADY
--
--  Before this migration the options of a factor were listed in the
--  order the DATABASE returned them, which was `ORDER BY factor_code,
--  is_missing DESC, value_code` — alphabetical by code.
--
--  That is fine for a machine and wrong for a person. A bank's
--  administrator decides the order their customers see: "Salaried" first
--  because it is the most common, "Unemployed" last because it is the
--  least. Alphabetical order cannot express that, and an admin who
--  renames an option would silently move it.
--
--  So the order is data. `position` is that data.
--
--  -------------------------------------------------------------------
--  WHY "ACTIVE" AND NOT "DELETED"
--
--  A bank's option is not deleted when it stops being offered, because
--  a case that was scored under it must still say what it was scored
--  under. If the row were deleted, the option would vanish from the
--  old matrix version's breakdown — and the old matrix version is
--  never edited in place, so the row would still be there but its
--  label would be gone.
--
--  So an option is DEACTIVATED, and the row survives. The customer is
--  no longer offered it; a case that already chose it still reads
--  correctly. This is the same shape as a closed branch
--  (`client.tenant_branches.status`) and the same reason.
--
--  -------------------------------------------------------------------
--  WHY THE DEFAULT IS TRUE, AND WHY THE BACKFILL IS ORDER-PRESERVING
--
--  Every option that exists today is being offered to customers today.
--  The default is therefore `active = true`, and the backfill marks
--  the existing rows active — so the behaviour before this migration
--  and the behaviour after it are the same.
--
--  The backfill assigns `position` from the row's own alphabetical
--  order within its factor, which is the order the console was
--  already showing. So the console does not reshuffle every tenant's
--  options when it starts up.
--
--  -------------------------------------------------------------------
--  WHY THE MIGRATION IS RE-RUNNABLE
--
--  For the reason given in V13's header: a developer who applies a
--  migration by hand must leave the DATABASE in the state the
--  migration would have produced. So:
--
--    * `ADD COLUMN IF NOT EXISTS` for each of the two columns;
--    * `CREATE INDEX IF NOT EXISTS` for the new read path;
--    * the backfill is `UPDATE ... WHERE position IS NULL`-free by
--      construction — it assigns positions only to rows that do not
--      have one, so a second run leaves the first run's ordering
--      alone.
--
--  AND THE NEW COLUMN IS NOT NULL ONLY AFTER THE BACKFILL, because a
--  NOT NULL column with no default cannot be added to a table that
--  has rows. So the column is added nullable, the backfill fills it,
--  and the NOT NULL is set at the end — all inside this one
--  transaction, so the table is never left in a half-migrated state.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE TWO COLUMNS.
--
--  `position` IS ADDED NULLABLE FIRST, because the table already has
--  rows and a NOT NULL column with no default cannot be added to a
--  table that has rows. It is made NOT NULL at the end of this
--  migration, after the backfill has given every row a position.
-- ---------------------------------------------------------------------
ALTER TABLE client.tenant_risk_factor_values
    ADD COLUMN IF NOT EXISTS position integer;

ALTER TABLE client.tenant_risk_factor_values
    ADD COLUMN IF NOT EXISTS active boolean NOT NULL DEFAULT true;

-- ---------------------------------------------------------------------
--  THE BACKFILL — THE ORDER THE OPTIONS WERE ALREADY IN.
--
--  The rows are numbered per factor, in the order the console was
--  already listing them: alphabetically by value code. `row_number()`
--  over that ordering is what gives each option its position.
--
--  `WHERE position IS NULL` makes the statement safe to run twice: a
--  second run finds no rows to number and changes nothing, so the
--  first run's ordering survives.
-- ---------------------------------------------------------------------
UPDATE client.tenant_risk_factor_values v
SET position = numbered.position
FROM (
    SELECT client_id,
           matrix_version,
           factor_code,
           value_code,
           row_number() OVER (
               PARTITION BY client_id, matrix_version, factor_code
               ORDER BY is_missing DESC, value_code
           ) - 1 AS position
    FROM client.tenant_risk_factor_values
) AS numbered
WHERE v.client_id = numbered.client_id
  AND v.matrix_version = numbered.matrix_version
  AND v.factor_code = numbered.factor_code
  AND v.value_code = numbered.value_code
  AND v.position IS NULL;

-- The "not collected" row sorts LAST within its factor, because it is
-- not an option a customer chooses — it is what the platform says when
-- there was no answer. The backfill's `is_missing DESC` ordering
-- already did that, and this corrects the rows the backfill numbered
-- before it existed... which is to say: the backfill above already
-- put it last, and this statement is the belt-and-braces version that
-- does not depend on the ordering expression above.
UPDATE client.tenant_risk_factor_values
SET position = 9999
WHERE is_missing;

-- ---------------------------------------------------------------------
--  NOW THE COLUMN IS NOT NULL.
--
--  A row with no position would be ordered arbitrarily by the
--  console, and the customer's dropdown would reshuffle between two
--  requests. So the column is NOT NULL from here on.
-- ---------------------------------------------------------------------
ALTER TABLE client.tenant_risk_factor_values
    ALTER COLUMN position SET NOT NULL;

ALTER TABLE client.tenant_risk_factor_values
    DROP CONSTRAINT IF EXISTS tenant_risk_factor_values_position_non_negative;

ALTER TABLE client.tenant_risk_factor_values
    ADD CONSTRAINT tenant_risk_factor_values_position_non_negative
    CHECK (position >= 0);

-- ---------------------------------------------------------------------
--  THE READ PATH — "THIS FACTOR'S OFFERED OPTIONS, IN ORDER".
--
--  The customer's dropdown is read from here: the tenant's ACTIVE
--  options of one factor, in the admin's display order. The index
--  carries the three columns the read filters and orders by.
--
--  `IF NOT EXISTS` so the migration is re-runnable.
-- ---------------------------------------------------------------------
CREATE INDEX IF NOT EXISTS idx_tenant_risk_factor_values_active
    ON client.tenant_risk_factor_values
        (client_id, matrix_version, factor_code, active, position);

-- ---------------------------------------------------------------------
--  THE GRANT.
--
--  The API's own role already holds the broad privileges on the table;
--  the grant is stated anyway, because a grant that is only implied is
--  a grant a future change to the schema's grants can take away
--  silently.
-- ---------------------------------------------------------------------
GRANT SELECT, INSERT, UPDATE, DELETE ON client.tenant_risk_factor_values TO ekyc_client_app;
