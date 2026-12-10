-- =====================================================================
--  db/migration/auth/V9__resolve_login_by_email.sql
--
--  LOGIN BY EMAIL ALONE — the tenant is RESOLVED, not supplied.
--
--  -------------------------------------------------------------------
--  WHY THE FUNCTION BODY IS PLPGSQL AND NOT SQL — AND WHY IT MATTERS
--
--  This function joins `auth.users` to `client.clients`. The AUTH location
--  migrates FIRST (`SchemaDataSourceProperties.API_SCHEMAS` is auth, client,
--  session, workflow, shared), so at the moment this migration runs,
--  `client.clients` DOES NOT EXIST YET.
--
--  And Postgres resolves a function body's table references WHEN THE
--  FUNCTION IS CREATED. Measured, against Postgres 16:
--
--      CREATE FUNCTION … LANGUAGE sql    AS 'SELECT count(*) FROM probe.no_such_table';
--      ERROR:  relation "probe.no_such_table" does not exist
--
--      CREATE FUNCTION … LANGUAGE plpgsql AS 'BEGIN RETURN (SELECT count(*) FROM probe.no_such_table); END';
--      CREATE FUNCTION
--
--  A `LANGUAGE sql` function is parsed and its relations are checked at
--  CREATION time. A `LANGUAGE plpgsql` function's body is checked for SYNTAX
--  only; its table references are resolved at EXECUTION time — by which
--  point the client schema has been migrated and the table is there.
--
--  So the function is PLPGSQL. That is not a style preference: it is what
--  makes this migration applicable to a fresh database.
--
--  Measured, not assumed: this exact failure took down 108 integration
--  tests, every one of them with
--
--      ERROR: relation "client.clients" does not exist
--
--  The live development stack DID NOT show it, because the infra init
--  scripts create `client.clients` before the API's migrations run — so the
--  live database always had the table by the time this migration ran. The
--  integration tests build a FRESH Testcontainers Postgres with no init
--  scripts, and there the ordering was visible immediately.
--
--  That is the general lesson, and it is worth stating plainly: a migration
--  that touches ANOTHER schema's table is INVISIBLE against a database that
--  was built by hand, and FATAL against one that was not. The schema a
--  migration depends on must be assumed NOT to exist yet.
--
--  -------------------------------------------------------------------
--  WHY THE MIGRATION STAYS IN THE auth LOCATION
--
--  The alternative was to move this file to the `client` location, where
--  `client.clients` does exist. That was tried and rejected, for two
--  reasons:
--
--  1. AN APPLIED MIGRATION IS IMMUTABLE. Its checksum is recorded in
--     `auth.flyway_schema_history` on every database that has run it. This
--     migration has already run on the live database, and moving the file
--     would leave that database unable to validate — "Detected applied
--     migration not resolved locally: 9" — and unable to start. The
--     correction has to grow FORWARD, never rewrite history.
--
--  2. THE FUNCTION BELONGS TO auth. It reads `auth.users`, it is called by
--     the auth role, and its grants name the auth role. Putting a file that
--     creates an auth function in the client location would make the
--     location a lie.
--
--  So the fix is the plpgsql body, and the location stays where it is.
--
--  -------------------------------------------------------------------
--  WHAT CHANGED AND WHY
--
--  V7 made the tenant a CREDENTIAL INPUT:
--
--      auth.resolve_login_user(p_client_id, p_email)
--
--  because `auth.users` is UNIQUE (client_id, email) and NOT UNIQUE (email),
--  so "log in as alice@example.com" was not a complete request. That reasoning
--  was sound. The consequence was that the login form had to ask for the
--  tenant, and the web client sent `{username, password}` — a payload the API
--  has never accepted. LOGIN HAS NEVER WORKED from the browser.
--
--  The operational rule that makes email-only login safe is:
--
--      ONE EMAIL BELONGS TO ONE BANK.
--
--  A transfer between branches is handled by that bank's admin (a branch is
--  not a tenant, so the staff row's client_id does not change). A leaver is
--  removed from the staff list by the admin, which sets
--  auth.users.status = 'DEACTIVATED'.
--
--  So the uniqueness of an email across tenants is an OPERATIONAL INVARIANT
--  THE PLATFORM ENFORCES — not an accident. This function enforces it.
--
--  -------------------------------------------------------------------
--  THE AMBIGUITY DETECTOR: LIMIT 2
--
--  The function returns AT MOST TWO rows. One row means "resolved". Two rows
--  means "this email exists at more than one live tenant", and the caller
--  REFUSES the login.
--
--  The refusal must not say "this email is ambiguous". That message would be
--  an enumeration oracle: it would tell an attacker that the address is real
--  at two banks, which the generic invalid-credentials error does not. So the
--  service raises the SAME generic auth.invalid_credentials it raises for an
--  unknown address and for a wrong password.
--
--  -------------------------------------------------------------------
--  WHY THE JOIN TO client.clients IS THE SAFETY, NOT A DETAIL
--
--  `auth.users.client_id` is NOT NULL, but nothing guarantees that the tenant
--  it names still EXISTS. The live database has six such rows: users whose
--  client_id points at a tenant row that was deleted. Those users still
--  authenticate today through the V7 function, because V7 filters on
--  client_id and email only.
--
--  The JOIN makes an orphan UNRESOLVABLE — the tenant is gone, so there is
--  no bank for the login to belong to, and the login fails. That is the
--  correct outcome: an employee of a deleted tenant cannot log into it.
--
--  It also bounds the blast radius. The function cannot return a row whose
--  tenant does not exist.
--
--  -------------------------------------------------------------------
--  WHY status = 'ACTIVE' IS IN THE LOOKUP
--
--  The admin's offboarding action sets status = 'DEACTIVATED'. A
--  deactivated user must not be able to log in and mint fresh tokens, and
--  the JWT filter already refuses their outstanding tokens. Filtering here
--  means a deactivated user is not "resolved" at all, so the generic
--  invalid-credentials path applies — and no counter is written for them,
--  because there is no user to write a counter against.
--
--  -------------------------------------------------------------------
--  WHY IT IS NOT STABLE, AND WHY IT IS A FUNCTION
--
--  It reads columns a concurrent login changes (failed_login_count,
--  locked_until, must_change_password), so VOLATILE is correct — the same
--  reasoning as V7.
--
--  It is a function because the RLS policy on auth.users matches on
--  app.client_id, and at login time no tenant has been set: the login is
--  what ESTABLISHES the tenant. The predicate here is "the row that names
--  the tenant", and RLS cannot filter by a tenant it does not have.
--
--  The blast radius: one row (or two, for the ambiguity check) for one
--  email address, to the one role (ekyc_auth_app) that ALREADY HAS SELECT on
--  auth.users. It grants that role nothing it did not have, and every other
--  role nothing at all.
-- =====================================================================
--
--  WHY `email citext` AND NOT `email text`
--
--  `auth.users.email` is `citext` — case-insensitive, and that is deliberate:
--  a user typing `Alice@Example.com` must find the row stored as
--  `alice@example.com`. The function returns that column unchanged, so its
--  declared result type must be `citext` too.
--
--  This was NOT caught when the body was `LANGUAGE sql`. A `LANGUAGE sql`
--  function has its result types checked at CREATE time, and the mismatch
--  failed the migration outright — loudly, and before anything ran. Making
--  the body `LANGUAGE plpgsql` (see the header above: the `client.clients`
--  join must resolve at EXECUTION time) MOVED that check to EXECUTION time,
--  where it surfaced as a runtime failure instead:
--
--      ERROR: structure of query does not match function result type
--      Detail: Returned type public.citext does not match expected type text
--              in column 3.
--
--  So the plpgsql change traded a CREATE-time failure for a RUN-time
--  failure. The fix is the type, not the language: declare the column as
--  `citext`, which is what the table actually holds.
--
--  The same trap applies to the SECOND function in this file, and to every
--  `RETURNS TABLE` function in this schema: the declared output types must
--  match the columns the body selects, exactly. `citext` columns in
--  `auth.users` are `email`; `auth.user_roles` has none.
--
--  THE PARAMETER MUST BE `citext` TOO — AND THIS IS NOT THE SAME TRAP
--
--  The output type above is about what the function RETURNS. The parameter
--  type is about how it COMPARES, and it is a separate trap with a separate
--  symptom: a silent one.
--
--  Postgres resolves `u.email = p_email` by finding an operator for
--  (citext, text). `citext` has one, and it is CASE-SENSITIVE: the `citext`
--  operator only applies its case folding when BOTH sides are `citext`.
--  Measured, against Postgres 16:
--
--      SELECT 'bob@EXAMPLE.com'::citext = 'bob@example.com'::text;  --> false
--      SELECT 'bob@EXAMPLE.com'::text  = 'bob@example.com'::text;  --> false
--
--  So a `text` parameter silently makes the lookup case-SENSITIVE. A user
--  who types `Alice@Example.com` is refused login even though the row
--  exists — and it looks like the wrong password, not like a type bug.
--
--      SELECT count(*) FROM auth.users WHERE email = 'bob@EXAMPLE.com'::text;    --> 0
--      SELECT count(*) FROM auth.users WHERE email = 'bob@EXAMPLE.com'::citext;  --> 1
--
--  (Note the contrast with a bare literal in a WHERE clause: an UNTYPED
--  literal is coerced to the column's type, so `WHERE email = 'bob@EXAMPLE.com'`
--  folds case correctly. That is why the direct query works and the function
--  did not — and why the bug is invisible until the parameter is typed.)
--
--  So the parameter is `citext`, and the function is `resolve_login_by_email(citext)`.
--  The Java caller passes a `String`, and the JDBC driver sends it as text; the
--  server casts it to `citext` at the call boundary. The comparison then folds
--  case on both sides, which is the whole point of the column's type.
--
--  -------------------------------------------------------------------
--  AND THE TYPE IS WRITTEN `public.citext`, NOT THE BARE `citext`
--
--  This is V1's trap, and V1's header already explains it: the extension
--  installs into the `public` schema, but Flyway narrows the connection's
--  search_path to this migration's `defaultSchema` — which is `auth`. So
--  `public` is no longer searched, and the BARE type name resolves to
--  nothing:
--
--      ERROR: type citext does not exist
--
--  That was the measured failure when this file first used the bare name.
--  It is the same failure mode as the missing `client.clients` table — a
--  migration that is invisible against a database that was built by hand
--  (where the search_path still includes `public`) and FATAL against one
--  that was not.
--
--  So every `citext` reference below is qualified as `public.citext`, and
--  so is the one in the Java caller (`?::public.citext`).
--
--  -------------------------------------------------------------------
--  AND WHY THE FUNCTION CARRIES `SET search_path = pg_catalog, auth, client, public`
--
--  This is the same trap ONE LEVEL DEEPER, and it is the one that a psql
--  session will never show you.
--
--  Qualifying the type as `public.citext` makes the SIGNATURE resolvable.
--  It does NOT make the `citext` OPERATOR resolvable. The equality
--  operator for `citext` lives in `public` alongside the type, and a
--  function's body is resolved against the search_path IN EFFECT WHEN IT
--  RUNS — which, for a call from the API, is the CONNECTION's.
--
--  And the API's connection has `search_path = auth` and nothing else.
--  `SchemaDataSourceConfig` pins it with `dataSource.setSchema(...)`, one
--  schema per pool, so the `public` schema is NOT searched.
--
--  With `public` out of the search_path, `u.email = p_email` cannot find
--  the `citext` operator, so it falls back to plain text comparison —
--  silently. The comparison still WORKS; it is just CASE-SENSITIVE now.
--
--  Measured, against the running stack:
--
--      SET search_path TO auth;
--      SELECT count(*) FROM auth.resolve_login_by_email(
--          'MAKER@DemoBank.BD'::public.citext);   --> 0   (WRONG)
--      SET search_path TO auth, public;
--      SELECT count(*) FROM auth.resolve_login_by_email(
--          'MAKER@DemoBank.BD'::public.citext);   --> 1   (right)
--
--  And a psql session, whose search_path is `"$user", public`, returns 1
--  in BOTH cases — so the bug is invisible from the psql prompt and only
--  appears through the API. Which is exactly where it appeared: a login
--  for `MAKER@DemoBank.BD` returned 401 while `maker@demobank.bd`
--  returned 200, and the difference was not the password.
--
--  The fix is the function's own `SET search_path`, which OVERRIDES the
--  caller's for the duration of the call — the standard Postgres answer,
--  and the house pattern (see `session/V20`).
--
--  `public` is in that list for the `citext` operators. `client` is in it
--  for `client.clients`, which the body joins. `auth` is in it for
--  `auth.users`. `pg_catalog` comes first, which is the safe ordering:
--  anything not in `public` or `pg_catalog` is not shadowable.
-- =====================================================================

CREATE OR REPLACE FUNCTION auth.resolve_login_by_email(p_email public.citext)
RETURNS TABLE (
    id uuid,
    client_id uuid,
    email public.citext,
    password_hash text,
    must_change_password boolean,
    status text,
    failed_login_count int,
    locked_until timestamptz,
    token_version int
)
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
SET search_path = pg_catalog, auth, client, public
AS $$
BEGIN
    -- WHY `RETURN QUERY` AND NOT A BARE `RETURN QUERY SELECT`: because the body is
    -- PLPGSQL, the SELECT is a statement inside the function, and its table
    -- references are resolved when the function RUNS — not when it is created.
    -- See the header: the `client.clients` join does not exist yet when this
    -- migration is applied, and a LANGUAGE sql body would have failed here.
    RETURN QUERY
    SELECT u.id, u.client_id, u.email, u.password_hash, u.must_change_password,
           u.status, u.failed_login_count, u.locked_until, u.token_version
    FROM auth.users u
    JOIN client.clients c ON c.id = u.client_id
    WHERE u.email = p_email
      AND u.status = 'ACTIVE'
    LIMIT 2;
END;
$$;

-- The owner is the schema owner, which is what gives the function its power.
ALTER FUNCTION auth.resolve_login_by_email(public.citext) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_login_by_email(public.citext) TO ekyc_auth_app;

-- ---------------------------------------------------------------------------
--  THE SECOND FUNCTION: resolve_platform_admin_ids
--
--  WHY A DISCOVERY FUNCTION THAT RETURNS IDS, NOT ROWS
--
--  A PLATFORM_ADMIN manages every tenant, so a permission check for one has to
--  read across tenants. `auth.user_roles` carries FORCE ROW LEVEL SECURITY,
--  so a cross-tenant read returns nothing — silently, and that is the worst
--  kind of nothing.
--
--  The worker's pattern for the same problem is the house pattern: a
--  NOLOGIN BYPASSRLS discovery role owning a function that returns DISTINCT
--  IDs, never rows. The caller then compares the caller's own id against the
--  returned set. So the answer to "is this user a platform admin" is a
--  membership test on ids, not a query that could return anybody's role
--  rows.
--
--  WHY THE IDS, AND NOT THE TENANT TOO
--
--  The caller is a staff JWT, which carries the caller's own user id. The
--  question is binary: is that id in the platform-admin set? Nothing else
--  about the row is needed, so nothing else is returned.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION auth.resolve_platform_admin_ids()
RETURNS TABLE (user_id uuid)
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
AS $$
BEGIN
    -- PLPGSQL for the same reason as the function above, even though this one
    -- reads only auth-schema tables: the two functions in one migration must
    -- have the same shape, and a reader who copies one into the other must not
    -- silently pick up a different resolution time.
    RETURN QUERY
    SELECT DISTINCT ur.user_id
    FROM auth.user_roles ur
    JOIN auth.users u ON u.id = ur.user_id
    WHERE ur.role = 'PLATFORM_ADMIN'
      AND u.status = 'ACTIVE';
END;
$$;

ALTER FUNCTION auth.resolve_platform_admin_ids() OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.resolve_platform_admin_ids() TO ekyc_auth_app;
