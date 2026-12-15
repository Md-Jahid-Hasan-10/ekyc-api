-- =====================================================================
--  db/migration/client/V33__tenant_status_audit_types.sql
--
--  A BANK'S STANDING IS ITS OWN KIND OF CHANGE.
--
--  ---------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  A platform administrator can now take a bank out of service and put it
--  back. The audit trail has to carry that, because a bank's standing
--  decides whether it may start a customer's verification — and a
--  compliance reviewer asking "was this bank ever deactivated, and by
--  whom?" needs to find that ONE kind of act.
--
--  Every other kind of change in `client.client_change_audit` is a
--  change to the BANK's configuration: its steps, its risk rules, its
--  branches. A bank's standing is not configuration — it is the bank
--  itself, and it belongs in the trail on its own.
--
--  ---------------------------------------------------------------------
--  WHY TWO TYPES AND NOT ONE
--
--  "Deactivated" and "activated" are one act with two directions, but a
--  reader asking a question must be able to filter on ONE of them. A
--  single `TENANT_STATUS_CHANGED` with the old and new values would
--  answer the question only by reading every row of both kinds and
--  comparing two columns — and a question that has to be answered by
--  reading everything is a question that gets answered wrong.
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
--  including the ones added after `client/V16` (`SESSION_CREATED`),
--  because a list that drops one of them is a list that will refuse
--  a perfectly good write.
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
            'TENANT_ACTIVATED'
        )
    );
