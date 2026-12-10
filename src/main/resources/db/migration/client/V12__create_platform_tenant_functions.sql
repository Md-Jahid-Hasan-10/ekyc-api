-- =====================================================================
--  db/migration/client/V12__create_platform_tenant_functions.sql
--
--  THE PLATFORM ADMIN CONSOLE NEEDS TO SEE EVERY TENANT, AND RLS WILL NOT
--  LET IT.
--
--  -------------------------------------------------------------------
--  THE PROBLEM
--
--  `client.clients` has:
--
--      CREATE POLICY tenant_isolation ON client.clients
--          USING (id = NULLIF(current_setting('app.client_id', true), '')::uuid);
--
--  There is NO WITH CHECK clause. So:
--
--    * an INSERT of a NEW tenant SUCCEEDS — the policy filters reads, and
--      the INSERT is checked against a WITH CHECK clause that does not
--      exist. A tenant can therefore be CREATED without a policy change.
--
--    * a cross-tenant SELECT returns ZERO ROWS, SILENTLY. That is the
--      dangerous half: a platform admin listing the tenants would see an
--      empty list and conclude there are no tenants, when there are
--      four. RLS fails CLOSED, and a closed door that reports "nobody is
--      home" is indistinguishable from a closed door that reports
--      "nobody is home".
--
--  So the platform console needs a cross-tenant read, and it cannot have
--  one through the policy.
--
--  -------------------------------------------------------------------
--  THE PATTERN
--
--  The house pattern for a read that must cross the tenant boundary is a
--  SECURITY DEFINER function owned by the schema owner — the same one
--  `auth.resolve_login_user` and `client.resolve_api_key` use. The
--  function is the ONLY way past the policy, it is granted to ONE role,
--  and it returns exactly the columns the caller needs.
--
--  The worker's variant of the same problem uses a NOLOGIN BYPASSRLS
--  discovery role returning DISTINCT IDS. Here the answer is a list of
--  tenants, so ids alone are not enough — but the shape is the same: a
--  function, owned by the owner, granted to one role.
--
--  -------------------------------------------------------------------
--  WHY list_all_clients RETURNS THE ROWS AND NOT JUST THE IDS
--
--  The platform console shows the tenant's name, environment, status and
--  contact email — that IS the row. And the caller is a PLATFORM_ADMIN,
--  whose whole job is to see across every tenant. So the function returns
--  the columns the console renders, and nothing else: no API keys, no
--  secrets, no settings. The blast radius is a directory listing.
--
--  -------------------------------------------------------------------
--  WHY create_client IS A FUNCTION AT ALL
--
--  Because the INSERT needs an id and a timestamp, and because the
--  platform console's create-tenant action and its settings-row creation
--  are ONE operation that must be atomic. Doing it in one function means
--  a tenant cannot exist without its settings row.
--
--  The function is SECURITY DEFINER because the caller is a platform
--  admin whose tenant is NOT the tenant being created — so the policy's
--  USING clause would filter the INSERT's own row out of existence
--  under a WITH CHECK (which does not exist here, but the principle
--  stands: the write must not be shaped by the caller's tenant).
-- =====================================================================

CREATE OR REPLACE FUNCTION client.list_all_clients()
RETURNS TABLE (
    id uuid,
    name text,
    environment text,
    status text,
    contact_email text,
    created_at timestamptz,
    updated_at timestamptz
)
LANGUAGE sql
SECURITY DEFINER
VOLATILE
AS $$
    SELECT c.id, c.name, c.environment, c.status, c.contact_email,
           c.created_at, c.updated_at
    FROM client.clients c
    ORDER BY c.name;
$$;

ALTER FUNCTION client.list_all_clients() OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION client.list_all_clients() TO ekyc_client_app;

-- ---------------------------------------------------------------------------
--  create_client — the tenant row AND its settings row, atomically.
--
--  The settings row's primary key IS the tenant's id, so a tenant without
--  one is a tenant whose defaults apply — which is a legitimate state, but
--  not the state onboarding wants. Creating both in one function makes
--  the half-created tenant impossible.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION client.create_client(
    p_id uuid,
    p_name text,
    p_environment text,
    p_contact_email text
)
RETURNS void
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
AS $$
BEGIN
    INSERT INTO client.clients (id, name, environment, status, contact_email)
    VALUES (p_id, p_name, p_environment, 'ACTIVE', p_contact_email);

    INSERT INTO client.client_settings (client_id)
    VALUES (p_id);
END;
$$;

ALTER FUNCTION client.create_client(uuid, text, text, text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION client.create_client(uuid, text, text, text) TO ekyc_client_app;
