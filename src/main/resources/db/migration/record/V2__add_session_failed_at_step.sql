-- =====================================================================
--  db/migration/record/V2__add_session_failed_at_step.sql
--
--  THE VIEW, AGAIN — WITH THE SESSION'S `failed_at_step` IN IT.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  V1 created `workflow.kyc_record_view` with:
--
--      a.failed_at_step  AS failed_at_step
--
--  The APPLICATION's value only. And PRD §24.7 scenario #9 — "a failed
--  pre-review step produces a bank-visible FAILED record with
--  `failedAtStep`" — is about a session that has NO application, because
--  a customer who failed a step never submitted.
--
--  So the bank was told the customer failed and NOT which step stopped
--  them. `session/V19__add_failed_at_step_to_kyc_sessions.sql` stores
--  the fact; this migration makes the view READ it.
--
--  -------------------------------------------------------------------
--  THE DANGEROUS LINE — `security_invoker = true` MUST BE RESTATED
--
--  `CREATE OR REPLACE VIEW` does NOT preserve the view's options. It
--  resets them to the ones given in the new command. So a replacement
--  that omits `WITH (security_invoker = true)` silently restores the
--  "runs as its owner" behaviour — and a view that runs as its owner
--  BYPASSES the base tables' row-level security, because the owner
--  owns the tables.
--
--  The failure is CATASTROPHIC AND SILENT: `pg_policies` would still
--  show a perfectly ordinary policy on each table, the view would
--  return EVERY TENANT'S ROWS to every caller, and the test suite
--  would have to be reading the view with no tenant context to notice.
--
--  So the option is restated, and it is restated LOUDLY, and the
--  scenario suite proves it by BEHAVIOUR (reading the view with no
--  tenant context and requiring zero rows).
--
--  -------------------------------------------------------------------
--  WHY `CREATE OR REPLACE VIEW` AND NOT A DROP AND A CREATE
--
--  `CREATE OR REPLACE VIEW` cannot change a column's name, type or
--  ordering, and cannot add or remove a column — but it CAN change an
--  expression. The column list below is byte-identical to V1's: same
--  names, same order, same types (`COALESCE(text, text)` is `text`).
--
--  And that constraint is a FEATURE, not a limitation. If the column
--  list ever drifts, the replacement fails loudly with:
--
--      ERROR: cannot change name of view column "failed_at_step"
--
--  A DROP and a CREATE would instead succeed, and the view would be
--  briefly MISSING — and a view that does not exist fails with
--  "relation does not exist" rather than with anything that names the
--  mistake.
--
--  -------------------------------------------------------------------
--  WHY `record/V2` DOES NOT COLLIDE WITH `workflow/V2`
--
--  The `record` migration LOCATION has its own history table
--  (`flyway_record_history`), separate from `workflow`'s
--  (`workflow.flyway_schema_history`). The two series are numbered
--  INDEPENDENTLY over one schema, so `record/V2` and `workflow/V2`
--  coexist without complaint.
--
--  This is worth writing down because it is exactly the kind of thing
--  that is rediscovered painfully. Anyone adding `record/V3` must
--  remember the same rule — the number is per-LOCATION, not per-
--  SCHEMA.
--
--  -------------------------------------------------------------------
--  THE PRECEDENCE — THE APPLICATION'S VALUE WINS
--
--  `COALESCE(a.failed_at_step, s.failed_at_step)`
--
--  This is the SAME shape the view already uses for the status
--  (`COALESCE(a.status, s.status)`), and for the SAME reason, which
--  V1's header sets out at length (lines 155-180): the application is
--  the LIVE record of the review; the session's status is frozen at
--  the moment of submission.
--
--  So when an application exists and carries its own `failed_at_step`,
--  that value is the bank's own account of why the case failed, and
--  it wins. The session-side value is a PRE-SUBMISSION fact — the
--  step that stopped the customer before they ever reached the bank —
--  and it is the fallback for the records that have no application at
--  all.
--
--  WHICH IS EXACTLY SCENARIO #9: a FAILED session with NO application
--  has `a.failed_at_step = NULL` and `s.failed_at_step = 'FACE_MATCH'`,
--  so the COALESCE yields `FACE_MATCH`.
--
--  One residual asymmetry, stated rather than defended against: if an
--  application exists with `status = 'FAILED'` and a NULL
--  `failed_at_step` while the session carries one, the COALESCE
--  returns the session's — a pre-submission fact leaking into a
--  post-review record. This cannot arise from platform code, because
--  the submission path only runs for a session that passed every
--  step (so its `failed_at_step` is NULL), and the same asymmetry
--  already exists for the status.
-- =====================================================================

CREATE OR REPLACE VIEW workflow.kyc_record_view WITH (security_invoker = true) AS
    SELECT
        s.id                    AS session_id,
        a.id                    AS application_id,
        s.client_id             AS client_id,
        s.customer_reference    AS customer_reference,
        COALESCE(a.status, s.status) AS status,
        COALESCE(a.failed_at_step, s.failed_at_step) AS failed_at_step,
        a.risk_score           AS risk_score,
        a.risk_grade           AS risk_grade,
        a.branch_code          AS branch_code,
        a.review_model         AS review_model,
        a.completed_steps      AS completed_steps,
        s.phone_masked         AS phone_masked,
        s.customer_email_masked AS customer_email_masked,
        s.created_at           AS created_at,
        s.updated_at           AS updated_at,
        COALESCE(a.submitted_at, s.created_at) AS submitted_at
    FROM session.kyc_sessions s
    LEFT JOIN workflow.kyc_applications a
        ON a.session_id = s.id;

-- ---------------------------------------------------------------------
--  THE GRANTS.
--
--  `CREATE OR REPLACE VIEW` PRESERVES the view's existing privileges —
--  the ACL is not reset — so these are not strictly required. They are
--  re-issued anyway, so that this migration is self-contained: a
--  reader who has only V2 can see what V2 depends on, without having
--  to know that V1 granted it.
--
--  `ekyc_record_view` is still granted SELECT on NOTHING but these two
--  tables and the view itself. It holds no write privilege on either
--  schema, and no privilege on `session.step_results` — which is
--  exactly why the failed step had to be STORED rather than derived.
--
--  The `CREATE INDEX idx_kyc_record_view_client` from V1 is NOT
--  re-issued: it already exists, and re-issuing it would fail.
-- ---------------------------------------------------------------------
GRANT USAGE ON SCHEMA workflow TO ekyc_record_view;
GRANT USAGE ON SCHEMA session TO ekyc_record_view;

GRANT SELECT ON session.kyc_sessions TO ekyc_record_view;
GRANT SELECT ON workflow.kyc_applications TO ekyc_record_view;

GRANT SELECT ON workflow.kyc_record_view TO ekyc_record_view;
