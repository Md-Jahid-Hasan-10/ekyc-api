-- =====================================================================
--  V10 — RESOLVE THE TENANT OF A PENDING ADMINISTRATOR
-- =====================================================================
--
--  WHY THIS FUNCTION EXISTS
--
--  The bank administrator signs up with an EMAIL ADDRESS AND A PASSWORD.
--  There is no invitation code: the platform administrator typed their
--  address when the bank was created, and that is the whole proof.
--
--  So when the admin arrives at the sign-up page and types their address,
--  the server has to answer one question: WHICH BANK IS THIS? The address
--  is the only thing they sent, so the address must be what identifies the
--  tenant.
--
--  The address is not stored on the tenant. It is stored on the
--  INVITATION — `auth.user_invitations` — because that is where the
--  platform admin's decision "this person will administer this bank" was
--  recorded. This function finds that row.
--
--  WHY A FUNCTION AND NOT A QUERY
--
--  `auth.user_invitations` has FORCE ROW LEVEL SECURITY, and the
--  RLS policy filters on the tenant in the session setting — which is
--  NOT SET on this path, because the caller has no tenant yet. They are
--  not staff; they are a person about to become staff. So a plain
--  SELECT would return zero rows, silently, and the sign-up would fail
--  with "no such administrator" for EVERY address.
--
--  This is the same problem `auth.resolve_invitation` solves for the
--  token path, and the same house pattern: a SECURITY DEFINER function
--  owned by the schema owner, so it can read across the RLS boundary for
--  exactly this one lookup, and nothing else.
--
--  WHY IT RETURNS THE ROLE TOO
--
--  Because the role decides whether this is a permitted sign-up. A
--  TENANT_ADMIN may sign up without a code. A MAKER may not — a maker
--  is added by the bank AFTER the bank exists, by its own administrator,
--  and that path carries an invitation.
--
--  SO THE FUNCTION ANSWERS THREE THINGS AT ONCE:
--  which tenant, which address, and which role the administrator was
--  given. One round trip, and the caller does not have to ask a second
--  question that could give a different answer.
--
--  WHY `LIMIT 2`
--
--  The same ambiguity rule as the login lookup. An address that is a
--  pending admin at TWO banks cannot be resolved by picking one — that
--  would sign somebody into the wrong bank, and the whole point of
--  resolving by email is that it must be DETERMINISTIC. Two rows means
--  the address is ambiguous, and the caller refuses it.
--
--  WHY ONLY ACCEPTED-AT-IS-NULL ROWS COUNT
--
--  An invitation that has already been accepted is a spent invitation.
--  The address it named now has a real user, and that user signs in with
--  their password. If the spent invitation were matched here, a
--  DEACTIVATED admin could sign up again and get a second account at the
--  same bank — which `auth.users`' UNIQUE (client_id, email) would then
--  refuse with a duplicate-key error, i.e. a 500 instead of a refusal.
-- =====================================================================

CREATE OR REPLACE FUNCTION auth.resolve_pending_admin(p_email public.citext)
RETURNS TABLE (
    client_id uuid,
    email public.citext,
    role text,
    invitation_id uuid
)
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
SET search_path = pg_catalog, auth, client, public
AS $$
BEGIN
    -- WHY `RETURN QUERY` AND NOT A BARE `RETURN QUERY SELECT`: the body is
    -- PLPGSQL, the SELECT is a statement inside the function, and its table
    -- references are resolved when the function RUNS — not when it is
    -- created. The same shape as `auth.resolve_login_by_email`.
    RETURN QUERY
    SELECT i.client_id, i.email, i.role, i.id
    FROM auth.user_invitations i
    JOIN client.clients c ON c.id = i.client_id
    WHERE i.email = p_email
      AND i.role = 'TENANT_ADMIN'
      AND i.accepted_at IS NULL
      AND i.expires_at > now()
    LIMIT 2;
END;
$$;

-- The owner is the schema owner, which is what gives the function its power.
ALTER FUNCTION auth.resolve_pending_admin(public.citext) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_pending_admin(public.citext) TO ekyc_auth_app;

-- ---------------------------------------------------------------------------
--  THE SECOND FUNCTION: count_active_tenant_admins
-- ---------------------------------------------------------------------------
--
--  WHY IT EXISTS
--
--  EVERY TENANT MUST HAVE AT LEAST ONE ADMIN. A bank with no administrator
--  is a bank nobody can run: its administrator is the person who hires
--  staff, and if the last one is removed the bank is unstaffable forever,
--  because only an administrator may issue invitations.
--
--  So the DEACTIVATION of an administrator must be refused when they are
--  the last one. That refusal needs a COUNT of the active admins at the
--  tenant — and the count must cross the RLS boundary, because the caller
--  is asking about a tenant that may not be their own (a platform admin
--  deactivating somebody at another bank).
--
--  IT COUNTS ADMINS, NOT USERS. `auth.user_roles` holds one row per
--  user-role pair, so a single user with two roles would be counted
--  twice by a naive join. COUNT(DISTINCT) is the count of ADMINS.
--
--  WHY IT RETURNS THE COUNT AND NOT THE ROWS
--
--  Same reason as `resolve_platform_admin_ids`: the question is binary
--  and the answer is a number, so returning the rows would expose the
--  tenant's staff list to a caller who only needed to know whether one
--  more may be removed.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION auth.count_active_tenant_admins(p_client_id uuid)
RETURNS TABLE (admin_count bigint)
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
SET search_path = pg_catalog, auth, client, public
AS $$
BEGIN
    RETURN QUERY
    SELECT COUNT(DISTINCT u.id)
    FROM auth.users u
    JOIN auth.user_roles ur ON ur.user_id = u.id AND ur.client_id = u.client_id
    WHERE u.client_id = p_client_id
      AND u.status = 'ACTIVE'
      AND ur.role = 'TENANT_ADMIN';
END;
$$;

ALTER FUNCTION auth.count_active_tenant_admins(uuid) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.count_active_tenant_admins(uuid) TO ekyc_auth_app;
