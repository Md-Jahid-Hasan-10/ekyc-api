-- =====================================================================
--  db/migration/client/V38__webhook_audit_types.sql
--
--  THE TRAIL MUST KNOW ABOUT A WEBHOOK.
--
--  ---------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  `ClientAuditService.ChangeType` carries two values this constraint
--  did not:
--
--    * WEBHOOK_CONFIG_CHANGED   — where the customer's records are SENT
--    * WEBHOOK_SECRET_ROTATED   — the key that PROVES the records came
--                                 from the platform
--
--  The constraint is a closed set, so a write carrying either of them
--  was refused outright:
--
--      ERROR: new row for relation "client_change_audit" violates
--             check constraint "client_change_audit_change_type_check"
--
--  So the tenant administrator could not save a webhook configuration
--  and could not rotate a webhook secret — the two operations the
--  whole configuration screen exists for. The route returned a 500 and
--  the platform's log named a constraint rather than the missing
--  value, so the failure looked like a permissions bug.
--
--  ---------------------------------------------------------------------
--  WHY A WEBHOOK CHANGE IS ITS OWN KIND OF CHANGE
--
--  Every other kind of change in this trail changes what the bank's
--  customers are ASKED. A webhook change changes where the ANSWERS are
--  SENT — and a compliance reviewer asking "when did this bank start
--  sending customer records to a new endpoint, and who changed it?"
--  needs to find that ONE kind of act.
--
--  A secret rotation is separate from a configuration change because
--  the two are one act in two directions, and a reader asking "was the
--  signing key ever rotated?" must be able to filter on that ONE act
--  without reading through the bank's endpoint history.
--
--  And neither of them puts a SECRET in the trail. A trail is read by
--  people, and a secret in a trail is a secret that reaches an audience
--  the tenant did not choose. The rows carry the URL and the fact of
--  the rotation, and nothing else.
--
--  ---------------------------------------------------------------------
--  THE HOUSE RULE: A CLOSED VALUE SET IS A LIST, AND THE LIST IS
--  RE-DECLARED IN FULL
--
--  Postgres has no `DROP CONSTRAINT IF EXISTS`, so the drop is
--  guarded — and the constraint is then re-declared with EVERY allowed
--  value written out again.
--
--  This is not a style choice. The list was wrong once already: the
--  constraint written by `client/V16` carried `BRANCH_CHANGED` and
--  `KYC_STEPS_CHANGED` but had DROPPED `RISK_MATRIX_CHANGED`, which
--  `client/V14` had added — and the effect was that a tenant's risk
--  matrix could not be saved at all.
--
--  So the list below is compared against
--  `ClientAuditService.ChangeType` — the code's own copy — and the
--  two must agree. The list here carries every value that enum has,
--  including the ones added by `client/V33` and `client/V36`, because
--  a list that drops one of them is a list that will refuse a
--  perfectly good write.
--
--  ---------------------------------------------------------------------
--  WHY IT IS SAFE TO RUN AGAIN
--
--  The drop is guarded, so the constraint is removed only when it is
--  there, and the constraint is added again afterwards. A second run
--  over a database that already has the new value produces the same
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
            'TENANT_DELETED',
            'WEBHOOK_CONFIG_CHANGED',
            'WEBHOOK_SECRET_ROTATED'
        )
    );

-- ---------------------------------------------------------------------
--  AND THE LIST IS ASSERTED TO HOLD THE WEBHOOK VALUES.
--
--  The constraint and the Java enum are two copies of one list, and
--  only the DATABASE side can be read from SQL — the enum is a Java
--  type, not a Postgres one, so there is nothing here to compare it
--  against. So this asserts the half that SQL can see: that the two
--  values this migration exists for are actually accepted.
--
--  The other half — that the Java enum writes nothing outside the
--  list — is asserted by a test, where the enum can be read.
-- ---------------------------------------------------------------------
DO $$
DECLARE
    database_values text[];
    missing_value text;
BEGIN
    -- The constraint's values are read out of its definition, because
    -- that is where they live — the constraint IS the list.
    SELECT array_agg(value ORDER BY value)
      INTO database_values
      FROM (
          SELECT (regexp_matches(pg_get_constraintdef(oid),
                                '''([^'']*)'''::text, 'g'))[1] AS value
            FROM pg_constraint
           WHERE conname = 'client_change_audit_change_type_check'
             AND conrelid = 'client.client_change_audit'::regclass
      ) extracted;

    FOREACH missing_value IN ARRAY ARRAY[
        'WEBHOOK_CONFIG_CHANGED',
        'WEBHOOK_SECRET_ROTATED'
    ] LOOP
        IF NOT (missing_value = ANY (database_values)) THEN
            RAISE EXCEPTION
                'The audit change_type constraint must accept %, and it does not.',
                missing_value;
        END IF;
    END LOOP;
END $$;
