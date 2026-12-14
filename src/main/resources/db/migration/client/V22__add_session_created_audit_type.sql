-- =====================================================================
--  db/migration/client/V21__add_session_created_audit_type.sql
--
--  THE TRAIL GETS ONE MORE KIND OF ACT.
--
--  -------------------------------------------------------------------
--  WHAT CHANGED
--
--  A bank's administrator can now start a customer's verification from
--  the console and send the customer a link. That act is a THING THE
--  BANK DOES, and the bank's compliance reviewer asks about it the
--  same way they ask about a step toggle or a branch closure: who
--  did it, and when.
--
--  So the trail learns a new kind of act:
--
--      SESSION_CREATED
--
--  -------------------------------------------------------------------
--  WHY A NEW TYPE AND NOT A SHARE OF A GENERIC ONE
--
--  The alternative is to write the creation as, say,
--  COMPLIANCE_POLICY_CHANGED. That would be a false record: the
--  reviewer asking "did this bank ever start a customer's journey?"
--  would have to search a type that also covers retention windows
--  and webhook decisions, and read each row to find the one they
--  wanted. A question that has to be answered by reading everything
--  is a question that gets answered wrong.
--
--  So the new act has its OWN type, and the query for it is a filter
--  on one value.
--
--  -------------------------------------------------------------------
--  AND WHAT THE ROW DOES NOT CARRY
--
--  The row names the session, the customer reference and the
--  administrator. It does NOT carry the handoff URL, and it does NOT
--  carry the handoff code.
--
--  The URL contains the code. The code is a live credential — it is
--  the customer's only way in, for ten minutes. The trail is a table
--  that compliance staff read, and that platform operators back up
--  and restore. A credential does not belong in either. The trail
--  answers "who started this, and for whom"; the link itself lives
--  in the administrator's browser, where it was used.
--
--  -------------------------------------------------------------------
--  WHY THE CONSTRAINT IS DROPPED AND RE-ADDED
--
--  The value set is a CHECK constraint, and it is a CLOSED set — that
--  is the whole point of it. A trail that could record
--  "SOMETHING_CHANGED" could not be filtered for anything.
--
--  PostgreSQL has no `ALTER CONSTRAINT ... ADD VALUE`, so the only
--  way to widen the set is to drop the constraint and re-add it with
--  the new value in it. The DROP is GUARDED, because Postgres has no
--  `DROP CONSTRAINT IF EXISTS`: the constraint is dropped only when
--  it is there, so the migration can run over a database where it has
--  already been widened by hand — which is exactly the state a
--  hand-applied migration leaves behind. Without the guard the second
--  run would fail on the DROP rather than on the CREATE, and the
--  developer would be looking in the wrong place.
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
            'RISK_MATRIX_CHANGED',
            'BRANCH_CHANGED',
            'SESSION_CREATED'
        )
    );
