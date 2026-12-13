-- =====================================================================
--  db/migration/session/V23__create_step_images.sql
--
--  THE PHOTOGRAPHS A CUSTOMER TAKES — the NID card, and the selfie.
--
--  -------------------------------------------------------------------
--  WHY THIS TABLE IS NEW, AND NOT A COLUMN ON `step_results`
--
--  Until now the platform stored NOTHING of a customer's photographs.
--  The NID step posted its capture's METADATA — the camera, the
--  timestamp, the width — and the photograph itself stayed in the
--  browser and was thrown away. That was not a storage decision; it
--  was a consequence of there being nowhere to put a photograph:
--  there is no multipart endpoint anywhere in the platform.
--
--  And a step result is the wrong place for it anyway, for the same
--  reason the risk snapshot is readable and not a blob:
--
--    * the RESULT says what happened ("the card was verified");
--    the IMAGE is the evidence for it. A result row whose `result`
--    column carried a base64 photograph would make every read of that
--    row read a photograph, and the result table is read on every
--    list, every filter and every export.
--
--  So the evidence lives in its own table, and the result names it.
--
--  -------------------------------------------------------------------
--  WHY THE SIDES ARE A COLUMN AND NOT A COLUMN PER SIDE
--
--  The NID step takes two photographs — the FRONT of the card and the
--  BACK. The face step takes one. So `side` is a column with the
--  values 'FRONT', 'BACK' and 'SELFIE'.
--
--  A column per side ('nid_front_image_id', 'nid_back_image_id')
--  would mean adding a column every time a step gains a photograph,
--  and a migration for a step the platform has three of. The side is
--  DATA about a photograph, and the same shape serves every step that
--  takes one.
--
--  -------------------------------------------------------------------
--  WHY THE BYTES ARE HERE AND NOT A PATH
--
--  A path would mean an object store the API cannot read, and a
--  lifetime problem: a photograph of a customer's identity card is
--  personal data, and it should be readable only by the tenant that
--  owns the session and by the staff reviewing that session.
--
--  The bytes live in the tenant's own schema, behind the same
--  row-level security as every other table here. A query with no
--  tenant context sees ZERO rows — fail-closed.
--
--  -------------------------------------------------------------------
--  WHY A HASH IS STORED BESIDE THE BYTES
--
--  Because the SHA-256 is what makes the image EVIDENCE rather than
--  a picture. A reviewer who sees the same hash on two cases knows the
--  same photograph was submitted twice — which is exactly the signal
--  a bank's fraud team looks for, and which a picture cannot give
--  them. The hash is computed by the platform over the bytes it
--  received, so the customer cannot name their own.
--
--  -------------------------------------------------------------------
--  WHY THE IMAGE IS NEVER LOGGED
--
--  A photograph of an identity card is the customer's face and their
--  national identity number. Nothing in this file, in the service
--  that writes it, or in the controller that reads it writes a byte
--  of the image to a log. The service logs the id, the size and the
--  content type — never the content.
-- =====================================================================

CREATE TABLE IF NOT EXISTS session.step_images (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant this image belongs to.
    client_id uuid NOT NULL,

    -- The session the image was taken in.
    session_id uuid NOT NULL,

    -- The StepType the image belongs to.
    step_type text NOT NULL,

    -- WHICH SIDE. 'FRONT', 'BACK' or 'SELFIE'.
    --
    -- WHY A FREE TEXT COLUMN AND NOT A CHECK CONSTRAINT
    --
    -- A CHECK constraint here would have to be widened every time a
    -- step gains a side, and a widened CHECK needs a migration and a
    -- table rewrite. The set of sides is small and owned by the
    -- code that writes them — the service refuses a side it does not
    -- know — so the constraint belongs in the code, where it can be
    -- read next to the thing it constrains.
    side text NOT NULL,

    -- What the image IS: 'image/jpeg' or 'image/png'.
    --
    -- The platform does not trust the browser's declared type: the
    -- type is checked against the bytes' own magic number before it
    -- is written. So this column records what was VERIFIED, not what
    -- was claimed.
    content_type text NOT NULL,

    -- The bytes.
    --
    -- WHY THE COLUMN IS NOT CALLED "bytea"
    --
    -- `bytea` is the TYPE NAME, and Postgres's grammar will not accept a
    -- type name as a bare column name: `bytea NOT NULL` parses as a
    -- type of `bytea NOT` followed by a stray `NULL`, and the CREATE
    -- TABLE fails with a syntax error at the column. The type is
    -- still `bytea` — the COLUMN is named `image_bytes`.
    image_bytes bytea NOT NULL,

    -- The SHA-256 of the bytes, computed by the platform.
    sha256 text NOT NULL,

    -- How many bytes there are. Kept so a reader can size a response
    -- without reading the image.
    byte_size integer NOT NULL,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- ONE IMAGE PER SIDE PER STEP PER SESSION.
    --
    -- The customer retakes the back of the card four times; the
    -- fourth attempt replaces the third. A unique index makes that
    -- an upsert rather than an accumulation of dead photographs —
    -- and dead photographs of identity cards are personal data the
    -- platform has no reason to keep.
    CONSTRAINT step_images_unique_side UNIQUE (client_id, session_id, step_type, side)
);

-- The lookup the maker/checker dashboard does: "this case's NID
-- photographs".
--
-- EVERY STATEMENT HERE IS RE-RUNNABLE. A migration that has already
-- been applied by hand leaves the DDL behind but no Flyway history
-- row, so the next boot would fail on "relation already exists".
CREATE INDEX IF NOT EXISTS idx_step_images_session_step
    ON session.step_images (client_id, session_id, step_type);

-- The duplicate-detection query: "has this photograph been submitted
-- before?".
CREATE INDEX IF NOT EXISTS idx_step_images_sha256
    ON session.step_images (client_id, sha256);

ALTER TABLE session.step_images ENABLE ROW LEVEL SECURITY;
ALTER TABLE session.step_images FORCE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS tenant_isolation ON session.step_images;
CREATE POLICY tenant_isolation ON session.step_images
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

-- The API's own role for this schema.
GRANT USAGE ON SCHEMA session TO ekyc_session_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON session.step_images TO ekyc_session_app;
