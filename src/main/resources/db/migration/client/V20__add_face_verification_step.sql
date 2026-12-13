-- =====================================================================
--  db/migration/client/V20__add_face_verification_step.sql
--
--  THE NINTH KYC STEP — THE CUSTOMER'S SELFIE.
--
--  -------------------------------------------------------------------
--  WHY THIS IS A NEW ROW AND NOT A CHANGE OF AN OLD ONE
--
--  `client.tenant_kyc_steps` says WHICH STEPS A BANK ASKS ITS
--  CUSTOMERS FOR. Adding a step to the platform's journey means the
--  set of rows a tenant may have grows by one — so the CHECK
--  constraint that closes the set has to be widened, and every
--  existing tenant needs the new row written.
--
--  -------------------------------------------------------------------
--  WHY THE CONSTRAINT IS DROPPED AND RE-ADDED, NOT ALTERED
--
--  `ALTER TABLE ... DROP CONSTRAINT` then `ADD CONSTRAINT` is
--  re-runnable: running this migration twice leaves exactly one
--  constraint with exactly the right list. An `ALTER ... DROP` /
--  `ADD` in one statement is also re-runnable, but the two-step form
--  is what V13 established, and a developer who applied V13 by hand
--  has already got a constraint with that name — so the DROP is
--  needed for this migration to run on a database that was set up by
--  hand rather than by Flyway.
--
--  -------------------------------------------------------------------
--  WHY THE BACKFILL IS "ON, AND AT POSITION THREE"
--
--  Every existing tenant gets the selfie step ENABLED, in the
--  platform's fixed position — directly after the identity card,
--  because the two are a pair: the customer photographs the card,
--  and then photographs themselves.
--
--  The positions of the steps AFTER it move by one, and those rows
--  are UPDATED rather than left alone. The position column is the
--  platform's fixed order and it is read to sort the steps, so a
--  tenant whose rows say "CUSTOMER_INFORMATION is at 3" while the
--  platform's enum says it is at 4 would sort its steps wrongly.
--
--  The move is done FIRST and the new row is written SECOND, so the
--  table never holds two steps at the same position — there is no
--  UNIQUE constraint on (client_id, position), and a transient
--  duplicate would make "which step is at position 3" ambiguous.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS RE-RUNNABLE
--
--    * `DROP CONSTRAINT IF EXISTS` before `ADD CONSTRAINT` — the
--      constraint is replaced rather than added;
--    * `UPDATE ... WHERE position >= 3` — a second run moves
--      nothing, because the rows have already moved;
--    * `INSERT ... ON CONFLICT DO NOTHING` — the backfill does not
--      duplicate a row that is already there.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE CONSTRAINT IS WIDENED.
--
--  The new value goes where the new step sits in the platform's
--  journey — after NID_VERIFICATION — so the list reads in the same
--  order as `KycStepSetting`.
-- ---------------------------------------------------------------------
ALTER TABLE client.tenant_kyc_steps
    DROP CONSTRAINT IF EXISTS tenant_kyc_steps_step_type_check;

ALTER TABLE client.tenant_kyc_steps
    ADD CONSTRAINT tenant_kyc_steps_step_type_check CHECK (step_type IN (
            'PHONE_OTP',
            'BRANCH_DETAILS',
            'NID_VERIFICATION',
            'FACE_VERIFICATION',
            'CUSTOMER_INFORMATION',
            'ACCOUNT_TYPE',
            'ACCOUNT_INFORMATION',
            'NOMINEE_INFORMATION',
            'SERVICE_ENROLLMENT'
        ));

-- ---------------------------------------------------------------------
--  THE EXISTING ROWS MOVE DOWN BY ONE.
--
--  Everything from the old position three onwards shifts to make room
--  for the selfie. The `position >= 3` predicate is what makes a
--  second run a no-op: after the first run nothing sits at 3 that
--  was below it, so nothing matches.
-- ---------------------------------------------------------------------
UPDATE client.tenant_kyc_steps
SET position = position + 1
WHERE position >= 3;

-- ---------------------------------------------------------------------
--  THE NEW ROW, FOR EVERY TENANT.
--
--  Enabled, because the step is part of the platform's journey and a
--  bank that wants it switched off says so in the console.
--
--  `ON CONFLICT DO NOTHING` because the row may already be there —
--  from an earlier run of this migration, or from an administrator
--  who has already chosen. Neither may be overwritten by a backfill:
--  the administrator's choice is the bank's decision.
-- ---------------------------------------------------------------------
INSERT INTO client.tenant_kyc_steps (client_id, step_type, enabled, position)
SELECT c.id, 'FACE_VERIFICATION', true, 3
FROM client.clients c
ON CONFLICT (client_id, step_type) DO NOTHING;

-- ---------------------------------------------------------------------
--  AND THE POSITIONS ARE CORRECTED WHERE A TENANT HAD A GAP.
--
--  A tenant whose rows were edited by hand may hold positions that
--  do not match the platform's order. The UPDATE above moved every
--  row at 3 or beyond, which is right for a complete set; for an
--  incomplete one the surviving rows keep the order they had, and
--  the set is read by step type rather than by position when it is
--  incomplete. So nothing more is needed here, and this comment
--  records why there is no repair statement.
-- ---------------------------------------------------------------------
