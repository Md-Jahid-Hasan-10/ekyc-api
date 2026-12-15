-- =====================================================================
--  db/migration/client/V36__tenant_deleted_audit_type.sql
--
--  A BANK CAN NOW BE ERASED, AND THE ERASURE MUST BE IN THE TRAIL.
--
--  ---------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  Erasing a tenant bank is the single most consequential act the
--  platform console can perform. Everything the bank ever did is gone
--  — its staff, its customers, its cases, its audit trail. A
--  compliance reviewer asking "was this bank ever deleted, by whom, and
--  when?" has to be able to find that ONE act.
--
--  So it needs its own `change_type`, like deactivation and
--  activation do.
--
--  ---------------------------------------------------------------------
--  WHERE THE ROW LIVES, AND WHY THAT MATTERS
--
--  The row recording the deletion is written under the PLATFORM
--  tenant's `client_id`, NOT the deleted tenant's. The reason is a
--  foreign key: `client.client_change_audit.client_id ->
--  client.clients(id)` is ON DELETE CASCADE. A row written under the
--  deleted tenant's own id would be DESTROYED BY THE CASCADE THAT
--  DELETED IT — the record of the erasure would erase itself, and
--  the platform would have no trace of it at all.
--
--  The platform tenant is a DIFFERENT tenant, so a row written under
--  its id survives. And that is also where the row belongs: the
--  platform's trail records platform-level operations.
--
--  ---------------------------------------------------------------------
--  THE HOUSE RULE: A CLOSED VALUE SET IS A LIST, AND THE LIST IS
--  RE-DECLARED IN FULL
--
--  `client.client_change_audit.change_type` carries a CHECK
--  constraint with a closed set of values. Postgres has no
--  `DROP CONSTRAINT IF EXISTS`, so the drop is guarded — and the
--  constraint is then re-declared with EVERY allowed value written
--  out again.
--
--  This is not a style choice. The list was wrong once already: the
--  constraint written by `client/V16` carried `BRANCH_CHANGED` and
--  `KYC_STEPS_CHANGED` but had DROPPED `RISK_MATRIX_CHANGED`, which
--  `client/V14` had added — and the effect was that a tenant's risk
--  matrix could not be saved at all. Every write to the audit trail
--  failed with
--
--      ERROR: new row for relation "client_change_audit" violates
--             check constraint "client_change_audit_change_type_check"
--
--  So the list below is compared against
--  `ClientAuditService.ChangeType` — the code's own copy — and the
--  two must agree. The list here carries every value that enum has,
--  including `TENANT_DELETED` which is added in the same change as
--  the enum constant, because a list that drops one of them is a list
--  that will refuse a perfectly good write.
--
--  ---------------------------------------------------------------------
--  WHY IT IS SAFE TO RUN AGAIN
--
--  The drop is guarded, so the constraint is removed only when it is
--  there, and the constraint is added again afterwards. A second run
--  over a database that already has the new values produces the same
--  constraint. And a migration applied by hand leaves the data with
--  no Flyway history row, so the next boot must not die on it.
-- =====================================================================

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
            'BRANCH_CHANGED',
            'SESSION_CREATED',
            'STAFF_BRANCH_CHANGED',
            'TENANT_DEACTIVATED',
            'TENANT_ACTIVATED',
            'TENANT_DELETED'
        )
    );
