-- =====================================================================
--  db/migration/record/V1__create_kyc_record_view.sql
--
--  THE MERGED VIEW — ONE ROW PER ATTEMPT.
--
--  Task 9.8. This is the database object behind
--  `GET /api/v1/kyc-records`.
--
--  -------------------------------------------------------------------
--  WHY THIS MIGRATION IS NOT IN THE `workflow` DIRECTORY
--
--  THIS VIEW SPANS TWO SCHEMAS, AND SO IT CANNOT BELONG TO EITHER
--  SCHEMA'S MIGRATION SERIES.
--
--  The view reads `session.kyc_sessions` AND
--  `workflow.kyc_applications`. PostgreSQL resolves a view's
--  references WHEN THE VIEW IS CREATED — not when it is queried.
--  So the view's migration can only run once BOTH schemas have
--  their tables.
--
--  That is a problem for the `workflow` series, because every
--  workflow-only integration test migrates the workflow schema and
--  NOTHING ELSE. With the view at `workflow/V10`, those tests
--  failed with:
--
--      ERROR: relation "session.kyc_sessions" does not exist
--
--  and the fix — making every workflow test migrate the session
--  schema too — would couple the workflow module's tests to a
--  schema they do not test. A test that has to bring up another
--  module's schema to read its own is a test that is now testing
--  two things.
--
--  SO THE VIEW GETS ITS OWN MIGRATION LOCATION, AND THE VIEW
--  STILL LIVES IN THE `workflow` SCHEMA.
--
--  `db/migration/record` is not a schema and has no role of its own.
--  It is a migration LOCATION — the set of DDL that creates the
--  objects the `ekyc_record_view` role reads. The migrations run
--  against the `workflow` owner (the view is created in the
--  `workflow` schema, so the workflow owner creates it), and they
--  run LAST — after `session` and after `workflow`.
--
--  The `workflow` schema still OWNS the view, and the record role
--  still reads it from there. What changed is only WHICH migration
--  series creates it, and that is exactly what had to change: a
--  cross-schema object cannot be created by a series that knows
--  about only one of the two schemas.
--
--  -------------------------------------------------------------------
--  THE PROBLEM
--
--  The bank asks "show me this customer's KYC record". The answer
--  spans TWO schemas:
--
--    * `session.kyc_sessions` — the customer's journey. It knows
--      whether the customer finished, failed a step, or walked
--      away. It exists even for an attempt that was never
--      submitted.
--
--    * `workflow.kyc_applications` — the bank's case. It exists
--      only once a journey was SUBMITTED, and it carries the
--      review, the verdict, the risk grade and the branch.
--
--  So a customer who abandoned their journey has NO application,
--  and a customer who submitted one has BOTH. The bank's record
--  must show both kinds of attempt — PRD §13.2: "one row per
--  attempt, a merged view across sessions and applications, with
--  `sessionId`, a nullable `applicationId`, and a single `status`
--  from the unified enum".
--
--  A hand-written join in Java would mean two queries and a merge
--  in memory. Two queries means TWO tenant contexts, two round
--  trips, and a window in which the two halves disagree. And the
--  schema boundary makes it worse, not better:
--
--  -------------------------------------------------------------------
--  WHY THIS IS A VIEW AND NOT A JAVA JOIN
--
--  THE SCHEMA BOUNDARY FORBIDS THE JAVA JOIN ANYWAY.
--
--  `ekyc-api` holds FOUR capability schemas — auth, client,
--  session, workflow — and each has its OWN Postgres role. The
--  `workflow` role holds no grant on `session`, so a statement
--  joining `workflow.kyc_applications` to `session.kyc_sessions`
--  from the workflow pool fails with:
--
--      ERROR: permission denied for schema session
--
--  That failure is the architecture working. So the merge cannot
--  happen in the workflow role's SQL, and it cannot happen in the
--  session role's SQL either — the session role knows nothing
--  about applications.
--
--  THEREFORE THE MERGE IS A DATABASE OBJECT OWNED BY A DEDICATED
--  READ-ONLY ROLE, and the API reads ONLY that object.
--
--  `ekyc_record_view` (created by the platform's
--  `init/01-schemas.sql`, task 1.2) is that role. It is:
--
--    * NOSUPERUSER NOBYPASSRLS — like every other role;
--    * granted USAGE on `session` and `workflow` and NOTHING
--      ELSE;
--    * granted SELECT on the SPECIFIC tables the view reads, and
--      no write privilege on anything.
--
--  It is the ONE sanctioned exception to the "no cross-schema
--  queries" rule, and it does not weaken isolation, because the
--  role is a pure reader: it cannot write either schema, it
--  cannot read any other schema, and row-level security still
--  filters every row it sees.
--
--  -------------------------------------------------------------------
--  WHY `security_invoker = true` IS LOAD-BEARING — THE SAME WAY IT
--  IS IN V7
--
--  A view does NOT inherit the base table's row-level security by
--  default. PostgreSQL runs a view as its OWNER, and the owner of
--  `workflow.kyc_applications` is the migration role — which owns
--  the table and therefore BYPASSES the table's policy unless the
--  policy is FORCED on it.
--
--  So a view WITHOUT `security_invoker = true` would return EVERY
--  TENANT'S ROWS to every caller. `pg_policies` would show a
--  perfectly ordinary policy, and the view would leak the entire
--  platform's customer records to any authenticated bank.
--
--  `security_invoker = true` makes the view run as the CALLER, so
--  the caller's `app.client_id` applies and BOTH sides' policies
--  filter the rows. This is the single most dangerous line in this
--  file, and the test suite proves it by BEHAVIOUR — it reads the
--  view with no tenant context and requires ZERO rows, not an
--  error and not every row.
--
--  -------------------------------------------------------------------
--  WHY THE JOIN IS A LEFT JOIN FROM THE SESSION SIDE
--
--  The session is the OUTER table, and the application is joined
--  onto it.
--
--  A session with no application is a REAL record the bank must
--  see: an abandoned attempt, a failed pre-review step, a journey
--  still in progress. Those are scenarios #9 and #10, and they are
--  exactly the records that have no workflow row. An INNER JOIN
--  would drop them, and the bank's merged view would lose every
--  customer who never got as far as submission.
--
--  The reverse — a session that exists and an application that
--  does not — cannot happen, because the application REFERENCES
--  the session (`workflow.kyc_applications.session_id` is UNIQUE),
--  and an application cannot exist without the session it came
--  from.
--
--  -------------------------------------------------------------------
--  WHY THE STATUS COMES FROM ONE PLACE AND NOT FROM A COALESCE
--
--  The two sides have a status each, and they use the SAME seven
--  values (the unified enum). When a session has been submitted,
--  the session's status and the application's status are the SAME
--  journey's status — the application was created AT the moment
--  the session became PENDING_MAKER.
--
--  But they are not the same ROW, and they can drift: the
--  application moves on to ACCEPTED while the session row still
--  says PENDING_MAKER, because the session is the CUSTOMER's
--  record and it stops changing once the case is the bank's.
--
--  So the COALESCE would be a coin toss.
--
--  THE APPLICATION'S STATUS WINS WHEN IT EXISTS. The application
--  is the LIVE record of the review; the session's status is
--  frozen at the moment of submission. A bank asking "what
--  happened to this customer" wants the review's outcome, and
--  would be told "PENDING_MAKER" for a case that was decided
--  yesterday.
--
--  And the session's status is used ONLY when there is no
--  application — which is exactly the set of records where the
--  session's status is the only status there is. FAILED and
--  ABANDONED come from here.
--
--  -------------------------------------------------------------------
--  WHY THE VIEW DOES NOT CARRY THE DECISION TRAIL
--
--  The trail lives in `workflow.case_audit_view` (task 5.13), and
--  it is a ONE-TO-MANY relationship: a case has MANY audit events.
--  A view that joined them would multiply the record rows, and
--  the list endpoint's pagination would count audit events
--  instead of attempts.
--
--  So the trail is read SEPARATELY, per record, by the API. The
--  list endpoint serves the merged records; the single-record
--  endpoint serves the record WITH its trail.
--
--  -------------------------------------------------------------------
--  WHY THE VIEW GRANTS SELECT TO `ekyc_record_view` AND NOT TO
--  `ekyc_workflow_app`
--
--  The API's ordinary workflow role must NOT be able to read the
--  session schema — that is the boundary. If the view were
--  granted to `ekyc_workflow_app`, then the workflow role could
--  read every session row in the platform through it, and the
--  "no cross-schema queries" rule would be dead.
--
--  So the view is granted to `ekyc_record_view` ONLY. The API's
--  record module connects as that role — a sixth, read-only
--  pool — and the ordinary workflow pool cannot see the view at
--  all.
-- =====================================================================

-- ---------------------------------------------------------------------
--  THE VIEW.
--
--  The column list is written out rather than `SELECT *`, so that a
--  column added to a table later cannot silently change the shape
--  of the API's response.
--
--  `s.client_id` IS THE TENANT, AND IT IS TAKEN FROM THE SESSION —
--  NOT FROM THE APPLICATION. This is load-bearing.
--
--  The session is the OUTER table, so a session with NO application
--  produces a row — and for that row the application's columns are
--  all NULL, INCLUDING its `client_id`. Taking the tenant from the
--  application would give that row a NULL tenant, and the API's
--  list query filters on `client_id = ?` — so the row would be
--  INVISIBLE.
--
--  That is exactly the row the bank most needs to see: an abandoned
--  attempt, a failed pre-review step, a journey still in progress.
--  The records that never reached submission would be the records
--  the merged view dropped. And it would fail SILENTLY — the list
--  would simply be shorter, and every abandoned customer would be
--  missing from the bank's report with nothing to explain it.
--
--  The two `client_id` values agree whenever the application
--  exists: the application is created FROM the session, by the
--  submission path, with the session's tenant. So taking the
--  session's is not a second opinion that could disagree — it is
--  the same value, taken from the side that always has one.
-- ---------------------------------------------------------------------
CREATE VIEW workflow.kyc_record_view WITH (security_invoker = true) AS
    SELECT
        s.id                    AS session_id,
        a.id                    AS application_id,
        s.client_id             AS client_id,
        s.customer_reference    AS customer_reference,
        COALESCE(a.status, s.status) AS status,
        a.failed_at_step        AS failed_at_step,
        a.risk_score           AS risk_score,
        a.risk_grade           AS risk_grade,
        a.branch_code           AS branch_code,
        a.review_model          AS review_model,
        a.completed_steps       AS completed_steps,
        s.phone_masked          AS phone_masked,
        s.customer_email_masked AS customer_email_masked,
        s.created_at            AS created_at,
        s.updated_at            AS updated_at,
        COALESCE(a.submitted_at, s.created_at) AS submitted_at
    FROM session.kyc_sessions s
    LEFT JOIN workflow.kyc_applications a
        ON a.session_id = s.id;

-- ---------------------------------------------------------------------
--  THE GRANTS.
--
--  The view's reader needs SELECT on the underlying tables, because
--  with `security_invoker = true` the caller runs the view's query
--  as ITSELF — so the CALLER needs the privilege on the base
--  tables for the view to work at all.
--
--  That is why `ekyc_record_view` is granted SELECT on
--  `session.kyc_sessions` and `workflow.kyc_applications`. It is
--  granted SELECT on NOTHING ELSE, and it holds no write privilege
--  on either schema.
-- ---------------------------------------------------------------------
GRANT USAGE ON SCHEMA workflow TO ekyc_record_view;
GRANT USAGE ON SCHEMA session TO ekyc_record_view;

GRANT SELECT ON session.kyc_sessions TO ekyc_record_view;
GRANT SELECT ON workflow.kyc_applications TO ekyc_record_view;

GRANT SELECT ON workflow.kyc_record_view TO ekyc_record_view;

-- The list endpoint's ordering and filtering are the tenant's
-- records, newest first — the same ordering the session index
-- already carries (`idx_kyc_sessions_client`).
CREATE INDEX idx_kyc_record_view_client
    ON session.kyc_sessions (client_id, created_at DESC);
