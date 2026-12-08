-- ---------------------------------------------------------------------------
-- The schema and role bootstrap for the API's integration tests.
--
-- This mirrors ekyc-platform-infra/init/01-schemas.sql (Jahid's task 1.2) for
-- the schemas the API owns plus the worker-side schemas the API must NOT reach.
--
-- It exists HERE, in the API's test resources, because the integration test
-- needs a database with the roles already in place before the Flyway
-- migrations run. The production file is the single source of truth; this one
-- is the test fixture that stands in for it until the two are reconciled.
--
-- The point of the fixture is the NINE worker-side schemas — document, ocr,
-- face, screening, risk, notification, webhook, audit and branch. They exist
-- so the test can prove the API's role CANNOT read them. A schema that does
-- not exist would produce "relation does not exist", which is a different
-- failure from "permission denied for schema", and only the second one
-- proves the boundary.
--
-- ORDER MATTERS: the roles come FIRST. `CREATE SCHEMA ... AUTHORIZATION <role>`
-- fails with "role does not exist" if the role has not been created yet. This
-- is the same ordering the production init script uses.
-- ---------------------------------------------------------------------------

-- ---------------------------------------------------------------------------
-- The API's four capability schemas. Each has ONE role: the app role owns the
-- schema, and the migrations run as the administrative role.
-- ---------------------------------------------------------------------------
-- The database-wide extensions.
--
-- MEASURED, on postgres:16-alpine: with `SET search_path TO auth`,
-- `CREATE EXTENSION IF NOT EXISTS citext;` installs the extension into
-- `auth`, NOT into `public` — and then `email public.citext` fails with
-- SQL State 42704 ("type public.citext does not exist").
--
-- An extension is installed into the FIRST schema on the search_path, and
-- `public` is only first while the search_path still contains it. A
-- migration runs with the search_path narrowed to its own schema, so an
-- extension created inside a migration cannot be relied upon to be in
-- `public`.
--
-- So it goes here, in the init script, exactly as the production
-- init/01-schemas.sql does it. The auth migration's own
-- `CREATE EXTENSION IF NOT EXISTS citext;` then finds it already present
-- and skips.
-- ---------------------------------------------------------------------------
CREATE EXTENSION IF NOT EXISTS citext;

-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_auth_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA auth AUTHORIZATION ekyc_auth_app;
GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;

CREATE ROLE ekyc_client_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA client AUTHORIZATION ekyc_client_app;
GRANT USAGE ON SCHEMA client TO ekyc_client_app;

CREATE ROLE ekyc_session_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA session AUTHORIZATION ekyc_session_app;
GRANT USAGE ON SCHEMA session TO ekyc_session_app;

-- ---------------------------------------------------------------------------
-- `ekyc_session_metrics` — the DISCOVERY role for the platform-wide session
-- count (task 9.13b).
--
-- It is the ONE role in this file that is NOT a LOGIN role and the ONE that
-- DOES hold BYPASSRLS, and both of those are load-bearing:
--
--   NOLOGIN     — it cannot be connected to, so its elevated privilege is
--                 reachable only through a function it owns. A role that can
--                 log in is a role whose SELECT can be aimed at a row.
--   BYPASSRLS   — the function it owns counts sessions across EVERY tenant,
--                 which is precisely what the tenant-scoped roles cannot do.
--
-- The migration `V14__create_session_metrics_function.sql` FAILS LOUDLY if
-- this role is missing, if it can log in, or if it holds anything beyond
-- SELECT on session tables — so it is created here, before the migrations
-- run, exactly as the production init script creates it.
--
-- The production counterpart is `ekyc-platform-infra/init/03-api-metrics-roles.sql`.
-- The two must agree: a role that exists in one and not the other means
-- the migration suite passes in CI and fails against the deployed database,
-- or the reverse.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_session_metrics NOLOGIN NOSUPERUSER NOCREATEDB
  NOCREATEROLE BYPASSRLS;

-- ---------------------------------------------------------------------------
-- `ekyc_session_sweeper` — the WRITER role for the abandonment sweep.
--
-- It is a SECOND NOLOGIN BYPASSRLS role, and it is deliberately NOT the same
-- role as `ekyc_session_metrics`. The metrics role is documented as a
-- READ-ONLY discovery role — "COUNTS, not rows and not identifiers" — and
-- the sweep WRITES. Giving the metrics role UPDATE would change the
-- character of a role whose entire safety argument is that it can do
-- nothing but count, and it would make V14's "must own exactly one
-- function" assertion false — and V14 is an APPLIED migration, whose
-- checksum cannot change without Flyway refusing to run.
--
-- So the correction is forward-only: a new role, with its own guard in
-- `V20__create_abandonment_sweep_function.sql`.
--
-- The same three properties as the metrics role, and they are load-bearing:
--
--   NOLOGIN     — it cannot be connected to, so its UPDATE privilege is
--                 reachable only through the function it owns. A role that
--                 can log in is a role whose UPDATE can be aimed at any
--                 session row in the platform.
--   BYPASSRLS   — the sweep touches every tenant's expired sessions at
--                 once, which is precisely what the tenant-scoped roles
--                 cannot do.
--   minimal     — SELECT and UPDATE on `session.kyc_sessions` and nothing
--                 else. The migration FAILS LOUDLY if this role is missing,
--                 if it can log in, or if it holds anything beyond that.
--
-- The production counterpart is
-- `ekyc-platform-infra/init/03-api-metrics-roles.sql`. The two must agree:
-- a role that exists in one and not the other means the migration suite
-- passes in CI and fails against the deployed database, or the reverse.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_session_sweeper NOLOGIN NOSUPERUSER NOCREATEDB
  NOCREATEROLE BYPASSRLS;

-- USAGE on the `session` schema is REQUIRED for BOTH discovery roles, and the
-- reason is a property of how a SECURITY DEFINER function runs: its body
-- executes with its OWNER's privileges, so the body's `session.kyc_sessions`
-- reference has to be resolvable against the `session` schema BY THAT OWNER.
--
-- Without USAGE the function fails at runtime with "permission denied for
-- schema session" -- for EVERY caller, including the API's own session role,
-- which does have USAGE itself and therefore does not reveal whose privilege
-- is missing.
--
-- This mirrors `ekyc-platform-infra/init/03-api-metrics-roles.sql`, which
-- grants it to both roles. The fixture must agree with the deployment: a
-- grant that exists in one and not the other means the suite passes in CI
-- and fails against the deployed database, or the reverse.
GRANT USAGE ON SCHEMA session TO ekyc_session_metrics;
GRANT USAGE ON SCHEMA session TO ekyc_session_sweeper;

CREATE ROLE ekyc_workflow_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA workflow AUTHORIZATION ekyc_workflow_app;
GRANT USAGE ON SCHEMA workflow TO ekyc_workflow_app;

-- ---------------------------------------------------------------------------
-- `shared` has TWO roles (decision D39). The API OWNS it — ekyc_shared_owner
-- is a dedicated non-superuser role — so its Flyway can run the outbox
-- migrations without the API holding superuser rights for the whole database.
-- The worker gets the restricted writer role ekyc_shared_app.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_shared_owner LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE ROLE ekyc_shared_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;

-- ---------------------------------------------------------------------------
-- ekyc_shared_publisher — the outbox's publisher side (worker task 5.3).
--
-- THE THIRD `shared` ROLE, and the one this fixture was missing. The
-- shared schema has two WRITERS with different powers:
--
--   ekyc_shared_app       INSERT, SELECT  -- the OutboxWriter (task 5.2)
--   ekyc_shared_publisher SELECT, UPDATE  -- the poller and publisher (5.3)
--
-- The publisher needs UPDATE because it stamps published_at, sets
-- locked_until, counts attempts and records last_error.
--
-- IT IS HERE FOR THE API'S SAKE, exactly like ekyc_webhook_service below.
-- The API's `shared/V7__grant_publisher_outbox.sql` GRANTS to it, and it
-- ALSO CREATES it, idempotently:
--
--     DO $$
--     BEGIN
--         IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'ekyc_shared_publisher') THEN
--             CREATE ROLE ekyc_shared_publisher LOGIN PASSWORD 'ekyc_local_dev'
--               NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS;
--         END IF;
--     END $$;
--
-- That CREATE ROLE runs as `ekyc_shared_owner` — the role the shared
-- schema's Flyway connects as — and `ekyc_shared_owner` has NOCREATEROLE.
--
-- SO WHEN THE ROLE IS ABSENT, THE GUARDED BRANCH FIRES AND THE MIGRATION
-- DIES WITH:
--
--     ERROR: permission denied to create role
--       Detail: Only roles with the CREATEROLE attribute may create roles.
--
-- The guard only prevents the CREATE when the role ALREADY EXISTS. It does
-- not make the CREATE possible for a role that lacks CREATEROLE. The
-- fixture must therefore create the role up front — which is also what
-- production's `ekyc-platform-infra/init/02-worker-roles.sql` does, and
-- which is why the deployed database migrates cleanly while this fixture
-- did not.
--
-- MEASURED: with this role absent, 103 integration tests across 11 classes
-- failed with `ApplicationContext failure threshold (1) exceeded`, and the
-- ROOT cause — the first error in the report, not the cascade — was
--
--     Script V7__grant_publisher_outbox.sql failed
--     SQL State: 42501
--     ERROR: permission denied to create role
--
-- This is the same trap the session roles fell into, one link further along
-- the chain: a role is a cluster-wide object, the init script runs ONCE on
-- the first boot of an EMPTY data directory, and a deployment whose data
-- directory PREDATES the role never gets it again.
--
-- THE ATTRIBUTES MUST MATCH `init/02-worker-roles.sql` EXACTLY: LOGIN (the
-- worker connects as it), and NOT BYPASSRLS (it is an ordinary application
-- role; every table it touches carries default-deny RLS with FORCE).
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_shared_publisher LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;

CREATE SCHEMA shared AUTHORIZATION ekyc_shared_owner;
GRANT USAGE ON SCHEMA shared TO ekyc_shared_owner;
GRANT USAGE ON SCHEMA shared TO ekyc_shared_app;
GRANT USAGE ON SCHEMA shared TO ekyc_shared_publisher;

-- ---------------------------------------------------------------------------
-- The worker's nine capability schemas. The API has NO grant on any of them.
-- They exist purely so the test can prove the denial.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_document_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA document AUTHORIZATION ekyc_document_app;
GRANT USAGE ON SCHEMA document TO ekyc_document_app;

CREATE ROLE ekyc_ocr_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA ocr AUTHORIZATION ekyc_ocr_app;
GRANT USAGE ON SCHEMA ocr TO ekyc_ocr_app;

CREATE ROLE ekyc_face_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA face AUTHORIZATION ekyc_face_app;
GRANT USAGE ON SCHEMA face TO ekyc_face_app;

CREATE ROLE ekyc_screening_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA screening AUTHORIZATION ekyc_screening_app;
GRANT USAGE ON SCHEMA screening TO ekyc_screening_app;

CREATE ROLE ekyc_risk_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA risk AUTHORIZATION ekyc_risk_app;
GRANT USAGE ON SCHEMA risk TO ekyc_risk_app;

CREATE ROLE ekyc_notification_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA notification AUTHORIZATION ekyc_notification_app;
GRANT USAGE ON SCHEMA notification TO ekyc_notification_app;

CREATE ROLE ekyc_webhook_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA webhook AUTHORIZATION ekyc_webhook_app;
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_app;

-- ---------------------------------------------------------------------------
-- ekyc_webhook_service — the WORKER's webhook runner (worker task 9.7).
--
-- IT IS NOT HERE FOR THE WORKER'S SAKE — IT IS HERE BECAUSE THE API'S
-- `shared/V1__create_outbox.sql` GRANTS TO IT.
--
-- The API owns the `shared` schema's DDL (decision D8), so the dead
-- letter's table grant lives in the API's own shared series. And that
-- grant names this role, which the WORKER's
-- `ekyc-platform-infra/init/02-worker-roles.sql` creates.
--
-- So this fixture mirrors the init script here, and the API's
-- `db/migration/roles/V1__create_session_roles.sql` creates it too — the
-- SAME trap the session roles fell into, one link further along the
-- chain: the init script runs ONCE, so a deployment whose database
-- predates the role never gets it, and the shared schema then cannot
-- migrate at all.
--
-- THE ATTRIBUTES MUST MATCH `init/02-worker-roles.sql` EXACTLY: LOGIN
-- (the worker connects as it), and NOT BYPASSRLS (every webhook table
-- carries default-deny RLS with FORCE).
--
-- Measured: with this role absent, 75 integration tests failed with
-- `role "ekyc_webhook_service" does not exist`, and the deployed
-- database — whose data directory predates the role — could not migrate
-- its shared schema either.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_webhook_service LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA webhook TO ekyc_webhook_service;
GRANT USAGE ON SCHEMA shared TO ekyc_webhook_service;

-- ---------------------------------------------------------------------------
-- ekyc_risk_projection — the WORKER's risk-grade writer (worker task 9.4's
-- write-back; scenarios #8 and #15).
--
-- A separate role from the API's own `ekyc_workflow_app`, and a separate role
-- from the worker's `ekyc_risk_service`, for the same reason on both sides:
-- the module that COMPUTES a grade must not also DECIDE what the case says
-- about it, and the module that DECIDES what the case says must not be able to
-- compute a grade.
--
-- And the write it holds is NOT a table-level UPDATE. A whole-row UPDATE on
-- workflow.kyc_applications would let the worker change `status`, and `status`
-- is the workflow's authority. So this role holds a COLUMN-SCOPED UPDATE on
-- exactly two columns — `risk_grade` and `risk_score` — and NOTHING else on
-- that table. The grant is made by workflow/V12__grant_risk_projection.sql,
-- because the API owns that table.
--
-- The role is ALSO created by the API's db/migration/roles location, because a
-- role is a cluster-wide object and this init script runs ONCE, on the first
-- boot of an EMPTY data directory. The two must AGREE, and the roles
-- migration's guard asserts the properties on whatever exists.
--
-- IT ALSO DOES NOT BYPASS RLS. It is an ordinary application role the worker
-- connects as; a BYPASSRLS version could write any tenant's risk grade with no
-- tenant context at all — and because it is LOGIN-capable, that privilege would
-- be reachable by anyone holding the credential.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_risk_projection LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA workflow TO ekyc_risk_projection;

CREATE ROLE ekyc_audit_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA audit AUTHORIZATION ekyc_audit_app;
GRANT USAGE ON SCHEMA audit TO ekyc_audit_app;

-- ---------------------------------------------------------------------------
-- ekyc_audit_consumer — the worker's audit consumer, and the WRITER of the
-- API's read projection (task 5.13).
--
-- It is a SEPARATE role from ekyc_audit_app, because it does TWO things:
-- it writes `audit.audit_events` AND it writes `workflow.audit_projection`
-- — the copy the API reads through `workflow.case_audit_view`. A role that
-- could do both would be a role with rights on two schemas, which is exactly
-- what the one-role-per-schema rule forbids.
--
-- It is created HERE, in the API's test init, because the API's test needs to
-- write the projection the way the WORKER writes it — by an INSERT ... SELECT
-- out of audit.audit_events — and that is a statement the consumer role has to
-- be able to make. The worker's own migration
-- (`audit/V3__grant_audit_projection.sql`) is what grants it the right on
-- `workflow.audit_projection`; the API's V7 creates the table.
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_audit_consumer LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA audit TO ekyc_audit_consumer;

CREATE ROLE ekyc_branch_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA branch AUTHORIZATION ekyc_branch_app;
GRANT USAGE ON SCHEMA branch TO ekyc_branch_app;

-- ---------------------------------------------------------------------------
-- The cross-schema read role, used by the merged kyc-records view (task 9.8).
-- ---------------------------------------------------------------------------
CREATE ROLE ekyc_record_view LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
GRANT USAGE ON SCHEMA session TO ekyc_record_view;
GRANT USAGE ON SCHEMA workflow TO ekyc_record_view;
