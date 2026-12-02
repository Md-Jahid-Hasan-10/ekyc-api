-- ---------------------------------------------------------------------------
-- A probe table in the `client` schema, used only by the FlywayFactory test.
--
-- This is a TEST FIXTURE, not production DDL. The real `client` tables are task
-- 4.x. This table exists so the test can prove that two schemas migrate
-- independently of each other — a table in `client` must not appear in `auth`.
--
-- The GRANT goes here, next to the CREATE TABLE, for the same reason the RLS
-- policy does: a grant in a central file would name a table that does not
-- exist when the central file runs.
-- ---------------------------------------------------------------------------

CREATE TABLE client_probe (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    label text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

GRANT SELECT, INSERT, UPDATE, DELETE ON client_probe TO ekyc_client_app;
