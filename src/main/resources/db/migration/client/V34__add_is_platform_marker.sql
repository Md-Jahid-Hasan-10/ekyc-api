-- =====================================================================
--  db/migration/client/V34__add_is_platform_marker.sql
--
--  THE PLATFORM TENANT IS A FACT, NOT A NAME.
--
--  ---------------------------------------------------------------------
--  WHY THIS MIGRATION EXISTS
--
--  `client.clients` has no way to say "this row is the platform". The
--  platform tenant is identified only by `name = 'eKYC Platform'` — and
--  a NAME IS A LABEL A HUMAN TYPED. Nothing in the database enforces it.
--
--  That was survivable while the only platform-level operation was
--  changing a bank's standing. It is NOT survivable now, because the
--  platform can now ERASE a bank permanently, and the erasure must
--  never be able to erase the platform.
--
--  The stakes are worse than "the wrong row is deleted":
--
--    `auth.users.client_id` is NOT NULL — "there are no global users in
--    this table". So the PLATFORM ADMINISTRATOR'S OWN ACCOUNT IS A ROW
--    OF THE PLATFORM TENANT. Deleting the platform tenant deletes the
--    platform administrator — and then nobody is left who can delete
--    anything, ever. The console would be permanently bricked, with no
--    way back except a database administrator by hand.
--
--  ---------------------------------------------------------------------
--  WHY A COLUMN AND NOT A LOOKUP BY NAME
--
--  The backfill below is BY NAME, and it happens ONCE, at migration
--  time. After that the marker is a fact the database carries forever:
--
--    - If the platform tenant is RENAMED, the marker survives. A
--      name-based guard would stop protecting it the moment somebody
--      edited a label.
--    - If a bank is later NAMED "eKYC Platform", the marker is already
--      false and stays false. A name-based guard would start erasing
--      that bank — a bank that legitimately called itself that.
--
--  So the name is used ONCE, to answer "which row is the platform
--  TODAY", and the answer is then frozen into a column.
--
--  ---------------------------------------------------------------------
--  WHY THE BACKFAILL FAILS LOUDLY
--
--  The `DO` block raises an exception when no client named "eKYC
--  Platform" is found. A silent zero-row backfill would leave the
--  platform tenant UNPROTECTED — the exact one failure this column
--  exists to prevent — and the migration would report success. So the
--  migration refuses to complete instead.
--
--  A zero-row backfill is a real possibility: a fresh test database
--  that has not been seeded with the platform tenant yet. Failing
--  loudly there is correct — the marker cannot be established without
--  knowing which row it belongs to.
--
--  ---------------------------------------------------------------------
--  WHY `platform_client_id()` IS A FUNCTION AND NOT A SELECT
--
--  `client.clients` carries FORCE ROW LEVEL SECURITY with a policy of
--  `id = current_setting('app.client_id')`. The platform tenant is
--  OUTSIDE the caller's scope — that is the whole point of it — so it
--  cannot be read with a plain SELECT from a bank's scope.
--
--  This is the same reason `client.list_all_clients()` exists
--  (client/V12): the platform console needs to SEE tenants it is not
--  scoped to, so it reads through a SECURITY DEFINER function owned by
--  the schema owner. The deletion path needs the same door.
--
--  ---------------------------------------------------------------------
--  WHY IT IS `STABLE`
--
--  It reads one row and nothing else, and nothing calls it inside a
--  write loop. `STABLE` tells the planner it can be used within a
--  statement without being pinned to the snapshot of the start of the
--  statement — which is what a lookup wants.
-- =====================================================================

ALTER TABLE client.clients
    ADD COLUMN is_platform boolean NOT NULL DEFAULT false;

-- THE PLATFORM TENANT IS CREATED IF IT IS NOT THERE.
--
-- The platform tenant is a row a human needs, not a row the database
-- can conjure on demand — the SEEDER creates it, with its staff and its
-- API key. But the MARKER has to be established by a MIGRATION, and a
-- migration runs before any seeder.
--
-- So the migration creates the platform tenant when it is absent, with
-- a FIXED id. The seeder then finds it BY NAME — it looks the tenant up
-- by name and updates the row it finds — so the seeder's user lands on
-- THIS row, and the marker is already true.
--
-- **WHY A FIXED ID AND NOT A GENERATED ONE.** The id has to be the same
-- on every database that has ever run this migration, because the
-- platform tenant's id appears in the seeder's own expectations and in
-- the documentation. A random id would be a different platform tenant
-- on every fresh database.
--
-- **AND WHY IT IS ONLY CREATED WHEN THERE IS NO PLATFORM TENANT AT ALL.**
-- A database that already has one — at whatever id the seeder gave it —
-- must NOT gain a second one. Two rows carrying the platform's name
-- would make the platform tenant ambiguous, and an ambiguous platform
-- tenant is one whose protection cannot be decided. So the INSERT is
-- guarded by the same "is there one already?" question, and the two
-- answers are: reuse the existing row, or create the fixed one.
DO $$
DECLARE
    existing_count integer;
BEGIN
    SELECT count(*) INTO existing_count
    FROM client.clients
    WHERE name = 'eKYC Platform';

    IF existing_count = 0 THEN
        INSERT INTO client.clients (id, name, environment, status, contact_email, is_platform)
        VALUES (
            '00000000-0000-0000-0000-000000000001',
            'eKYC Platform',
            'SANDBOX',
            'ACTIVE',
            'api@ekyc.local',
            true
        )
        ON CONFLICT (id) DO NOTHING;
    END IF;
END;
$$;

-- THE BACKFILL. By name, once, and it FAILS LOUDLY if there is no
-- platform tenant to mark — because a zero-row backfill would leave the
-- platform tenant UNPROTECTED, which is the one failure this column
-- exists to prevent.
--
-- **AND IT REFUSES IF THERE ARE TWO.** Two rows carrying the platform's
-- name means the platform's own tenant is ambiguous, and an ambiguous
-- platform tenant is one whose protection cannot be decided. The
-- migration refuses rather than picking one.
DO $$
DECLARE
    found integer;
BEGIN
    UPDATE client.clients
    SET is_platform = true
    WHERE name = 'eKYC Platform';

    GET DIAGNOSTICS found = ROW_COUNT;

    IF found = 0 THEN
        RAISE EXCEPTION
            'No client named ''eKYC Platform'' was found, so no client can be marked as the platform tenant. Refusing to migrate.';
    END IF;

    IF found > 1 THEN
        RAISE EXCEPTION
            '% clients are named ''eKYC Platform'', so the platform tenant is ambiguous and its protection cannot be decided. Refusing to migrate.',
            found;
    END IF;
END;
$$;

-- THE LISTING FUNCTION CARRIES THE MARKER TOO.
--
-- `client.list_all_clients()` (client/V12) is how the platform console
-- reads every tenant, because `client.clients` carries FORCE ROW LEVEL
-- SECURITY and the platform tenant is outside every tenant's scope. The
-- marker is added to its RETURN SET so the console can render the
-- platform tenant differently — and, more importantly, so the erasure
-- path can ASK whether a tenant is the platform without a second
-- round trip through a different function.
--
-- The column is APPENDED to the return set, so the existing positional
-- readers of this function are unaffected.
--
-- **AND THE FUNCTION IS DROPPED FIRST, BECAUSE A RETURN TYPE CANNOT BE CHANGED IN
-- PLACE.** `CREATE OR REPLACE FUNCTION` refuses to alter the row type of an existing
-- function — "Row type defined by OUT parameters is different" — so the old one is
-- dropped and recreated. The drop is guarded, so a database that has never had the
-- function does not fail on it.
DROP FUNCTION IF EXISTS client.list_all_clients();

CREATE FUNCTION client.list_all_clients()
RETURNS TABLE(
    id uuid,
    name text,
    environment text,
    status text,
    contact_email text,
    created_at timestamp with time zone,
    updated_at timestamp with time zone,
    is_platform boolean
)
LANGUAGE sql
SECURITY DEFINER
AS $$
    SELECT c.id, c.name, c.environment, c.status, c.contact_email,
           c.created_at, c.updated_at, c.is_platform
    FROM client.clients c
    ORDER BY c.name;
$$;

ALTER FUNCTION client.list_all_clients() OWNER TO ek_admin;

-- THE DISCOVERY FUNCTION. SECURITY DEFINER because the platform tenant
-- is outside the caller's RLS scope — the same reason
-- client.list_all_clients() exists.
CREATE OR REPLACE FUNCTION client.platform_client_id()
RETURNS uuid
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT id FROM client.clients WHERE is_platform LIMIT 1;
$$;

ALTER FUNCTION client.platform_client_id() OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION client.platform_client_id() TO ekyc_client_app;
