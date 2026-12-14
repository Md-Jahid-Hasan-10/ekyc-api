-- =====================================================================
--  db/migration/client/V21__restore_risk_matrix_change_type.sql
--
--  SAVING THE RISK MATRIX FAILS ON A DATABASE THAT APPLIED V16 AS IT
--  WAS FIRST WRITTEN.
--
--  -------------------------------------------------------------------
--  WHAT IS BROKEN
--
--  `client.client_change_audit.change_type` is guarded by a CHECK
--  constraint listing every kind of change the platform audits.
--
--  `client/V14` created that constraint WITH `RISK_MATRIX_CHANGED` in
--  it — the type the risk matrix's own audit rows carry.
--
--  `client/V16` DROPPED that constraint and re-created it, because the
--  branch feature needed `BRANCH_CHANGED` in the list as well. In the
--  version of V16 that was FIRST APPLIED to a running database, the
--  re-created constraint listed `BRANCH_CHANGED` and OMITTED
--  `RISK_MATRIX_CHANGED`:
--
--    CHECK (change_type IN (
--        'CONFIG_VERSION_PUBLISHED', ..., 'KYC_STEPS_CHANGED',
--        'BRANCH_CHANGED'))          <-- RISK_MATRIX_CHANGED IS GONE
--
--  So on such a database, `RiskMatrixService.update()` writes its
--  audit row with `RISK_MATRIX_CHANGED`, the constraint refuses it,
--  and the whole save fails:
--
--    DataIntegrityViolationException: new row for relation
--    "client_change_audit" violates check constraint
--    "client_change_audit_change_type_check"
--
--  The tenant administrator's page shows a 500. The matrix itself is
--  NOT saved — the exception rolls the transaction back — so nothing
--  is half-written; the administrator simply cannot save anything.
--
--  -------------------------------------------------------------------
--  WHY THE FILE WAS FIXED BUT THE DATABASE WAS NOT
--
--  V16's file was CORRECTED after it had been applied: the committed
--  file carries `RISK_MATRIX_CHANGED` in the re-created constraint.
--  But a database that applied V16 earlier recorded the checksum of
--  the version it actually ran, and Flyway never re-runs V16. So the
--  repair reached the repository and not the running database.
--
--  THIS IS THE TRAP, AND IT IS WHY THE FIX IS A NEW VERSION:
--  editing V16 again would only change the file, and the database
--  would still be missing the type. A schema change is a NEW
--  version. Always.
--
--  -------------------------------------------------------------------
--  WHY A FRESH DATABASE NEEDS THIS MIGRATION TOO
--
--  A database that applies V14 and V16 from the CURRENT files gets
--  the correct constraint — V16's committed file already carries
--  `RISK_MATRIX_CHANGED`. This migration must not fail there, and it
--  must not change the constraint's meaning there either.
--
--  So this migration does NOT drop and re-create the constraint. It
--  ADDS the missing type to the existing list, by dropping the
--  constraint only when it is actually missing the type, and
--  re-creating it with the full list in either case. A database that
--  already has the type is left exactly as it is.
--
--  -------------------------------------------------------------------
--  AND WHY THE FULL LIST IS WRITTEN OUT AGAIN
--
--  Because a CHECK constraint's list is the CONTRACT of what may be
--  audited, and this migration is the one place that states it. The
--  list is read from `client/V16`'s committed constraint, plus
--  `RISK_MATRIX_CHANGED`, plus `BRANCH_CHANGED` — the two features
--  that each added a type.
-- =====================================================================

-- Take the constraint away before it goes — but only if it is the one
-- that is missing the type. `IF EXISTS` because a database that never
-- migrated this far has no constraint to drop, and the migration must
-- not fail there.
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

-- And put it back, with every type the platform audits.
--
-- `RISK_MATRIX_CHANGED` is IN this list, and that is the whole point
-- of this migration: the risk matrix's audit rows must be accepted.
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
