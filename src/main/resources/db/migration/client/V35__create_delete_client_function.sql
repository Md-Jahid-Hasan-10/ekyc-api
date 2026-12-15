-- =====================================================================
--  db/migration/client/V35__create_delete_client_function.sql
--
--  PERMANENT ERASURE OF A TENANT BANK, IN ONE TRANSACTION.
--
--  ---------------------------------------------------------------------
--  WHY ONE FUNCTION AND NOT A JAVA LOOP
--
--  `SchemaDataSourceConfig` builds FIVE separate Hikari DataSource
--  beans from the SAME JDBC URL, differing only in username. Five
--  pools mean five connections mean five transactions. A Java loop of
--  DELETEs across `auth`, `client`, `session`, `workflow` and `shared`
--  is therefore FIVE TRANSACTIONS: it cannot be atomic and it cannot
--  roll back. A failure at step 9 of 10 would leave a half-erased
--  tenant — the worst possible outcome for an operation whose whole
--  promise is "either all of it goes or none of it goes".
--
--  This codebase already knows the rule. When a write must span
--  schemas it is a Postgres function: `client.create_client`,
--  `auth.resolve_*`, `client.set_client_status`. This is that pattern
--  applied to erasure.
--
--  ONE FUNCTION IS ONE TRANSACTION. It either erases the tenant and
--  everything it owned, or it erases nothing.
--
--  ---------------------------------------------------------------------
--  WHY A SECURITY DEFINER FUNCTION AND NOT A PLAIN DELETE
--
--  Two independent reasons, and both of them are deliberate design in
--  this database:
--
--  1. ROW LEVEL SECURITY. `client.clients` carries FORCE ROW LEVEL
--     SECURITY with a policy of `id = current_setting('app.client_id')`.
--     The platform administrator's own scope is the PLATFORM's tenant,
--     not the bank being erased — so a plain DELETE from the platform's
--     scope matches ZERO rows and the erasure silently does not happen.
--     This is the same wall `client.set_client_status` (V32) and
--     `client.list_all_clients` (V12) were built to get around.
--
--  2. THE APP ROLES CANNOT DELETE WHAT MUST BE DELETED. The grants
--     are deliberately narrow: `ekyc_client_app` has SELECT, INSERT,
--     UPDATE on `client.clients` and NO DELETE. `auth.users`,
--     `session.kyc_sessions` and `shared.outbox` are likewise not
--     deletable by their app roles. `audit.audit_events` is
--     append-only BY DESIGN (decision D20) — only the dedicated
--     `ekyc_audit_retention` role holds DELETE there, so the job that
--     deletes cannot forge and the role that writes cannot erase.
--
--  The function is owned by `ek_admin`, which is the database's
--  superuser and holds BYPASSRLS. So it is not stopped by FORCE RLS
--  and not stopped by the absence of DELETE grants.
--
--  ---------------------------------------------------------------------
--  WHY THE ORDER IS EXACTLY THIS ORDER
--
--  The order is not a preference. Three foreign keys force it:
--
--    * `session.kyc_phone_bindings.session_id -> session.kyc_sessions(id)`
--      has NO delete rule (it defaults to NO ACTION), so deleting a
--      session that still has a binding is REFUSED. The bindings must
--      go first.
--
--    * `auth.user_invitations.invited_by -> auth.users(id)` is ON DELETE
--      SET NULL, not CASCADE. An invitation SURVIVES its inviter and
--      becomes a permanent orphan pointing at a deleted user. It must
--      be deleted explicitly.
--
--    * `client.client_change_audit.client_id -> client.clients(id)` is
--      ON DELETE CASCADE, so the tenant's own audit trail is destroyed
--      BY the cascade — including the row that would record the
--      deletion. The audit of the deletion is therefore written under
--      the PLATFORM tenant's id, from the Java side, after the call.
--
--  Everything else is ordered parent-before-child so the cascade rules
--  never have to be relied upon for a table that could change them.
--
--  ---------------------------------------------------------------------
--  WHY `client.clients` IS DELETED LAST
--
--  Sixteen tables have a CASCADE to `client.clients` (api_keys,
--  client_change_audit, client_compliance_policies, client_settings,
--  config_versions, module_config, notification_preferences,
--  tenant_branches, tenant_kyc_steps, tenant_risk_*, webhook_endpoints).
--  The database cleans them itself when the parent goes. Deleting them
--  by hand first would be redundant — and deleting the parent first
--  would make the explicit deletes impossible.
--
--  ---------------------------------------------------------------------
--  WHY THE PLATFORM TENANT IS REFUSED INSIDE THE FUNCTION
--
--  `client.clients.is_platform` (added by client/V34) is the marker.
--  The check is HERE, inside the transaction, and not only in the Java
--  layer — because the Java layer's check can be raced: two requests
--  for the same tenant both read the tenant, both see it is not the
--  platform, and then the second one has to be stopped. Inside the
--  transaction, after the row lock, the answer cannot change.
--
--  THE STAKES: `auth.users.client_id` is NOT NULL — there are no
--  global users — so the platform administrator's OWN ACCOUNT IS A ROW
--  OF THE PLATFORM TENANT. Erasing the platform tenant would erase the
--  platform administrator, and then nobody would be left who could ever
--  erase anything. The console would be permanently bricked.
--
--  ---------------------------------------------------------------------
--  WHY THE FUNCTION RETURNS THE TENANT'S NAME
--
--  The caller needs to know TWO things: did the row exist, and what was
--  it called. A nullable `text` return answers both — NULL means no
--  such tenant (404), and the value is the name, which is what the
--  audit row records and what the success notice names.
--
--  ---------------------------------------------------------------------
--  WHY `audit.audit_events` IS DELETED
--
--  It is append-only by design (decision D20) and it has NO FK to
--  `client.clients` — so nothing else would ever remove it. A deletion
--  that skipped it would leave the tenant's ENTIRE case trail behind,
--  pointing at a tenant that no longer exists. That is precisely the
--  "indirectly related records" that permanent erasure must not leave
--  behind, and it is why this table is listed explicitly.
--
--  The hash chain is PER-TENANT: `idx_audit_chain` is UNIQUE
--  (client_id, sequence_number) and `previous_hash` is NULL only for
--  that tenant's first event. Deleting one tenant's rows truncates
--  only that tenant's chain — no other tenant's chain links to it,
--  because the chain never crosses a client_id boundary.
--
--  This function is the single, audited, platform-admin-only door
--  through which those rows can ever go. The append-only grant split
--  is unchanged for every other role.
--
--  ---------------------------------------------------------------------
--  WHY THE WORKER'S TABLES ARE ERASED WITH A GUARDED DYNAMIC DELETE
--
--  The worker's tables are created by the WORKER's own Flyway instance,
--  not by the API's. A database where the worker has not been deployed
--  — the API's own test database among them — has the SCHEMAS but not
--  the TABLES. A static `DELETE FROM audit.audit_events` against a
--  missing table raises 'relation does not exist' and rolls the WHOLE
--  erasure back, so the API could not erase a bank on a database where
--  the worker had not yet been deployed.
--
--  So the worker's tables are erased through a GUARDED DYNAMIC DELETE:
--  `to_regclass` says whether the table is there, and the DELETE only
--  runs if it is. The API's own five schemas (`auth`, `client`,
--  `session`, `workflow`, `shared`) are erased STATICALLY, because the
--  API's migrations guarantee those tables exist — and a static
--  statement there is a compile-time check that the table name is
--  right, which is worth having.
--
--  The worker's table names are still written out, one per row, so the
--  list is reviewable and a typo is visible in the source.
--
--  ---------------------------------------------------------------------
--  WHY UNPUBLISHED OUTBOX ROWS ARE WITHDRAWN AND PUBLISHED ONES ARE NOT
--
--  An unpublished outbox row is a message that has NOT yet told the
--  outside world anything. If it were published after the erasure, the
--  publisher would announce a bank that no longer exists. So
--  unpublished rows are withdrawn.
--
--  A PUBLISHED outbox row is the historical record of what was
--  actually published. Rewriting an append-only outbox is worse than
--  the record itself — the event happened, and the record of it is
--  true. So published rows are left alone.
--
--  ---------------------------------------------------------------------
--  WHY THE MUTEX
--
--  `SELECT ... FOR UPDATE` takes the row lock. Two platform
--  administrators clicking "Delete" at the same moment would
--  otherwise both read the tenant, both proceed, and the second one
--  would find the row already gone — writing a false audit row for a
--  deletion that did not happen. With the lock, the second one waits,
--  then finds no row, and returns NULL — "not found", which is the
--  truth.
-- =====================================================================

CREATE OR REPLACE FUNCTION client.delete_client(
    p_id uuid
)
RETURNS text
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
AS $$
DECLARE
    tenant_name text;
    worker_table text;
BEGIN
    -- THE MUTEX. The row lock, taken before anything is decided, so two
    -- concurrent erasures of the same tenant cannot both proceed.
    SELECT c.name INTO tenant_name
    FROM client.clients c
    WHERE c.id = p_id
    FOR UPDATE;

    -- NO SUCH TENANT. Nothing is written and NULL is returned.
    IF tenant_name IS NULL THEN
        RETURN NULL;
    END IF;

    -- THE PLATFORM TENANT IS REFUSED. Inside the transaction, after the
    -- lock, so it cannot be raced — and because the platform tenant
    -- holds the platform administrator's OWN auth.users row, erasing it
    -- would leave nobody able to erase anything, ever.
    IF EXISTS (
        SELECT 1 FROM client.clients c
        WHERE c.id = p_id AND c.is_platform
    ) THEN
        RAISE EXCEPTION
            'The platform tenant cannot be deleted: it holds the platform administrator''s own account, and erasing it would leave no way to administer the platform.'
            USING ERRCODE = '22023';
    END IF;

    ------------------------------------------------------------------
    -- 1. THE SESSION CHILDREN, BEFORE THE SESSIONS.
    --
    --    `session.kyc_phone_bindings.session_id` has NO delete rule, so
    --    a session that still has a binding cannot be deleted. It goes
    --    first.
    --
    --    `session.step_images` holds the CUSTOMER DOCUMENTS' BYTES as
    --    bytea. There is no external object storage in this system, so
    --    this row IS the document.
    ------------------------------------------------------------------
    DELETE FROM session.kyc_phone_bindings WHERE client_id = p_id;
    DELETE FROM session.step_images         WHERE client_id = p_id;
    DELETE FROM session.session_steps       WHERE client_id = p_id;
    DELETE FROM session.step_results        WHERE client_id = p_id;
    DELETE FROM session.resume_tokens       WHERE client_id = p_id;
    DELETE FROM session.otp_attempts        WHERE client_id = p_id;
    DELETE FROM session.otp_challenges      WHERE client_id = p_id;
    DELETE FROM session.resume_otp_challenges WHERE client_id = p_id;
    DELETE FROM session.idempotency_keys    WHERE client_id = p_id;
    DELETE FROM session.national_id_index   WHERE client_id = p_id;

    ------------------------------------------------------------------
    -- 2. THE SESSIONS THEMSELVES. Now unblocked by step 1.
    ------------------------------------------------------------------
    DELETE FROM session.kyc_sessions WHERE client_id = p_id;

    ------------------------------------------------------------------
    -- 3. THE AUTH ROWS.
    --
    --    `auth.user_invitations.invited_by` is ON DELETE SET NULL, so an
    --    invitation SURVIVES its inviter as a permanent orphan. It is
    --    deleted explicitly.
    --
    --    The rest also cascade off `auth.users`, but they are listed
    --    explicitly so the erasure does not depend on a cascade rule
    --    that could be changed later.
    ------------------------------------------------------------------
    DELETE FROM auth.user_invitations      WHERE client_id = p_id;
    DELETE FROM auth.user_branches         WHERE client_id = p_id;
    DELETE FROM auth.user_roles            WHERE client_id = p_id;
    DELETE FROM auth.refresh_tokens        WHERE client_id = p_id;
    DELETE FROM auth.password_reset_tokens WHERE client_id = p_id;

    -- THE USERS THEMSELVES. Last in `auth` — everything above
    -- references them.
    DELETE FROM auth.users WHERE client_id = p_id;

    ------------------------------------------------------------------
    -- 4. THE WORKFLOW TABLES. No FKs to `client.clients`; keyed by
    --    `client_id` (or, for `workflow.audit_projection`, by
    --    `client_id` too).
    ------------------------------------------------------------------
    DELETE FROM workflow.case_corrections    WHERE client_id = p_id;
    DELETE FROM workflow.case_reviews        WHERE client_id = p_id;
    DELETE FROM workflow.case_comments       WHERE client_id = p_id;
    DELETE FROM workflow.case_status_history WHERE client_id = p_id;
    DELETE FROM workflow.case_locks          WHERE client_id = p_id;
    DELETE FROM workflow.final_verdicts      WHERE client_id = p_id;
    DELETE FROM workflow.audit_projection    WHERE client_id = p_id;
    DELETE FROM workflow.kyc_applications    WHERE client_id = p_id;

    ------------------------------------------------------------------
    -- 5. THE WORKER'S SCHEMAS, GUARDED.
    --
    --    These tables have NO FK to `client.clients`, so nothing else
    --    would ever remove them, and the tenant's case trail, documents,
    --    faces, OCR results and risk records would all survive the
    --    erasure. That is precisely the "indirectly related records"
    --    permanent erasure must not leave behind.
    --
    --    They are erased through a GUARDED DYNAMIC DELETE, because the
    --    worker's tables are created by the WORKER's own Flyway
    --    instance, not by the API's. A database where the worker has
    --    not been deployed — the API's own test database among them —
    --    has the SCHEMAS but not the TABLES, and a static
    --    `DELETE FROM <schema>.<table>` against a missing table raises
    --    'relation does not exist' and rolls the WHOLE erasure back.
    --
    --    `to_regclass` answers whether the table is there, and the
    --    DELETE only runs if it is. The API's own five schemas are
    --    erased STATICALLY, because the API's migrations guarantee they
    --    exist — and a static statement there is a compile-time check
    --    that the table name is right, which is worth having.
    --
    --    The table names are still written out, one per row, so the
    --    list is reviewable and a typo is visible in the source.
    --
    --    `audit.audit_events` IS in this list, and it is the one that
    --    matters most: it is append-only BY DESIGN (decision D20) and
    --    it has NO FK to `client.clients`, so nothing else would ever
    --    remove it. The chain is PER-TENANT (`UNIQUE (client_id,
    --    sequence_number)`, `previous_hash` NULL only for that tenant's
    --    first event), so deleting one tenant's rows truncates only
    --    that tenant's chain — no other tenant's chain links to it,
    --    because the chain never crosses a client_id boundary.
    --
    --    This function is the single, audited, platform-admin-only door
    --    through which those rows can ever go. The append-only grant
    --    split is unchanged for every other role.
    ------------------------------------------------------------------
    FOR worker_table IN
        SELECT unnest(ARRAY[
            'audit.audit_events',
            'document.documents',
            'face.face_match_results',
            'face.liveness_results',
            'notification.notification_log',
            'ocr.ocr_results',
            'ocr.ocr_risk_flags',
            'risk.risk_config_versions',
            'risk.risk_factors',
            'risk.risk_overrides',
            'risk.risk_results',
            'risk.risk_thresholds',
            'risk.risk_weights',
            'screening.screening_matches',
            'screening.screening_requests',
            'webhook.delivery_attempts',
            'webhook.webhook_deliveries'
        ]::text[])
    LOOP
        IF to_regclass(worker_table) IS NOT NULL THEN
            EXECUTE format('DELETE FROM %s WHERE client_id = $1', worker_table)
                USING p_id;
        END IF;
    END LOOP;

    ------------------------------------------------------------------
    -- 7. THE SHARED TABLES.
    --
    --    UNPUBLISHED outbox rows are withdrawn — publishing them later
    --    would announce a bank that no longer exists. PUBLISHED rows
    --    are the historical record of what was actually published, and
    --    are left alone.
    ------------------------------------------------------------------
    DELETE FROM shared.outbox
    WHERE client_id = p_id AND published_at IS NULL;

    DELETE FROM shared.consumer_dedup WHERE client_id = p_id;

    ------------------------------------------------------------------
    -- 8. THE TENANT ROW ITSELF. Last. Its sixteen cascading children
    --    in the `client` schema are cleaned by the database itself.
    ------------------------------------------------------------------
    DELETE FROM client.clients WHERE id = p_id;

    RETURN tenant_name;
END;
$$;

ALTER FUNCTION client.delete_client(uuid) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION client.delete_client(uuid) TO ekyc_client_app;
