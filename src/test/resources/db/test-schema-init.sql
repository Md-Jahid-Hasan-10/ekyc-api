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

CREATE SCHEMA shared AUTHORIZATION ekyc_shared_owner;
GRANT USAGE ON SCHEMA shared TO ekyc_shared_owner;
GRANT USAGE ON SCHEMA shared TO ekyc_shared_app;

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

CREATE ROLE ekyc_audit_app LOGIN PASSWORD 'ekyc_local_dev' NOSUPERUSER NOCREATEDB
  NOCREATEROLE NOBYPASSRLS;
CREATE SCHEMA audit AUTHORIZATION ekyc_audit_app;
GRANT USAGE ON SCHEMA audit TO ekyc_audit_app;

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
