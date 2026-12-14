-- =====================================================================
--  db/migration/auth/V13__global_unique_staff_email.sql
--
--  ONE EMAIL, ONE STAFF MEMBER, IN THE WHOLE SYSTEM.
--
--  -------------------------------------------------------------------
--  WHAT CHANGED
--
--  Until now, `auth.users` carried:
--
--      UNIQUE (client_id, email)
--
--  which says: one email, PER BANK. ABC Bank could have an
--  admin@example.com and Test Bank could have an admin@example.com,
--  and the database was perfectly happy.
--
--  That was wrong, and the reason it was wrong is not a database
--  subtlety — it is a LOGIN consequence. The customer-facing and
--  staff-facing login paths both resolve a user by email ALONE when
--  no tenant is supplied (see auth.resolve_login_by_email, V9, whose
--  header says "ONE EMAIL BELONGS TO ONE BANK"). That function
--  already had to defend itself: it selects LIMIT 2 and refuses an
--  ambiguous result, because it KNOWS two banks may hold the same
--  email.
--
--  So the platform already behaved as if the email were globally
--  unique, and the schema quietly permitted the opposite. Two banks
--  with the same admin email meant a login that matched BOTH, and the
--  tie was broken by refusing — which reads, from the bank's side, as
--  "the login is broken" with nothing in the message to explain it.
--
--  -------------------------------------------------------------------
--  WHY A UNIQUE INDEX AND NOT A UNIQUE CONSTRAINT
--
--  A unique constraint on (client_id, email) would have to be DROPPED
--  first, because the old constraint is exactly what we are replacing
--  and it would otherwise remain in force. The replacement is an
--  INDEX ON lower(email) rather than on the column itself, because:
--
--    1. `email` is `public.citext`, which IS case-insensitive, so
--       `citext` alone would already do the job for CASE. But the
--       application normalises with btrim() as well, and a value that
--       was written before the normalisation rule existed can carry
--       surrounding whitespace. `lower(btrim(email))` normalises both
--       halves of the rule the application enforces, so the index and
--       the application agree exactly.
--
--    2. An index (not a constraint) leaves the OLD constraint in
--       place, harmlessly, as a second line of defence: it still
--       forbids two users with the same email in the same bank, which
--       the global index also forbids. Dropping it is unnecessary
--       churn against a table that is already correct.
--
--  -------------------------------------------------------------------
--  WHY THE DUPLICATE DATA WAS RESOLVED FIRST
--
--  A unique index cannot be created over duplicate data. The migration
--  therefore REFUSES to create the index if a duplicate exists, and
--  says so in a message a human can act on — rather than failing with
--  Postgres's own "could not create unique index ... duplicate key
--  value violates unique constraint" error, which names a constraint
--  but not the offending rows.
--
--  The duplicates that existed in the development database were
--  resolved by hand (renaming the later-created user of each pair),
--  and the migration's guard is what proves it: had any been left, the
--  index would not exist and the application would still enforce the
--  rule in code.
--
--  -------------------------------------------------------------------
--  WHY THE APPLICATION ALSO CHECKS
--
--  The index is the CORRECTNESS guarantee — it is the only thing that
--  holds when two requests race. But an index violation surfaces as a
--  driver exception, and a driver exception is not a customer-facing
--  message. So the application checks first and answers with a clear
--  409, and the index is the backstop for the race.
--
--  The application must NOT be the only guarantee, because the check
--  and the insert are not in the same transaction in every path (the
--  tenant sign-up path opens its own tenant scope), so two concurrent
--  requests can both pass the check. Only the index stops that.
--
-- ---------------------------------------------------------------------------
-- THE GUARD: REFUSE, DO NOT DELETE
--
-- This migration NEVER deletes or modifies a user. If a duplicate
-- email is found, the duplicate is REPORTED — email and role — and
-- the index is not created. Deciding which of two staff members keeps
-- the email is a product decision, not a migration's.
--
-- AND THE REPORT DOES NOT NAME THE OWNING BANK. Two reasons, and
-- the second is the one that bites.
--
-- First: the person reading the message is an operator, and the
-- operator needs to know WHICH address is duplicated — that is the
-- actionable part. Which bank holds it is discoverable from the
-- users table by the same operator, so omitting it costs nothing.
--
-- Second, and this is the one that would have broken the build: the
-- AUTH schema is migrated BEFORE the CLIENT schema, so at the moment
-- this runs, `client.clients` DOES NOT EXIST. Naming the bank would
-- mean joining across a schema that has not been created yet, and
-- the migration would fail with "relation client.clients does not
-- exist" — a failure of THIS migration for a reason that has
-- nothing to do with the rule it enforces.
--
-- So the report names the address and the roles, which is what the
-- operator needs, and the tenant's own identifier is one column away
-- in `auth.users` for anyone who needs to look.
--
-- ---------------------------------------------------------------------------
DO $$
DECLARE
    duplicates text;
BEGIN
    SELECT string_agg(
               format('  %s  (roles: %s)', d.normalized_email, d.roles),
               E'\n' ORDER BY d.normalized_email)
      INTO duplicates
      FROM (
            SELECT lower(btrim(u.email)) AS normalized_email,
                   string_agg(DISTINCT r.role, ',') AS roles
              FROM auth.users u
              LEFT JOIN auth.user_roles r ON r.user_id = u.id
             GROUP BY lower(btrim(u.email))
            HAVING count(*) > 1
           ) d;

    IF duplicates IS NOT NULL THEN
        RAISE EXCEPTION USING
            MESSAGE = 'CANNOT CREATE THE GLOBAL UNIQUE STAFF EMAIL INDEX.'
                      || ' These emails are already in use by more than one staff member:'
                      || duplicates
                      || ' No user was changed. Resolve each pair by hand — decide which '
                      || 'staff member keeps the email — then run this migration again.',
            ERRCODE = 'check_violation';
    END IF;
END
$$;

-- ---------------------------------------------------------------------------
-- THE INDEX
--
-- Guarded, so the migration is re-runnable.
--
-- `lower(btrim(email))` — the SAME expression the application
-- normalises with. If the two ever disagree, the application would
-- refuse an email the index allows (or the index would refuse one the
-- application allows), and the two would disagree in a way that only
-- shows up under concurrency.
-- ---------------------------------------------------------------------------
CREATE UNIQUE INDEX IF NOT EXISTS uq_users_email_global
    ON auth.users (lower(btrim(email)));

-- ---------------------------------------------------------------------------
-- THE PENDING INVITATION
--
-- `auth.user_invitations` is the SAME email space: an invitation is a
-- promise to create a user with that email. If an invitation could
-- hold an email that a user already holds, then accepting it would
-- fail at the moment of acceptance — after the bank admin has already
-- told the staff member "you are hired" — and the failure would be a
-- raw unique violation instead of a clear refusal.
--
-- So the pending invitations are checked too, and a pending
-- invitation for an email that is ALREADY TAKEN BY A USER is deleted:
-- it is a promise that can never be kept, and keeping it would make
-- the sign-up path fail later. The email is NOT in the users table
-- for it, so no staff member loses anything.
--
-- Two pending invitations for the SAME email in DIFFERENT banks are
-- NOT deleted here — they are reported, because which one the bank
-- meant is a decision a human makes.
-- ---------------------------------------------------------------------------
DELETE FROM auth.user_invitations i
 WHERE i.accepted_at IS NULL
   AND EXISTS (
           SELECT 1 FROM auth.users u
            WHERE lower(btrim(u.email)) = lower(btrim(i.email))
       );

DO $$
DECLARE
    duplicates text;
BEGIN
    SELECT string_agg(
               format('  %s  (roles: %s, tenants: %s)',
                      d.email, d.roles, d.tenants),
               E'\n' ORDER BY d.email)
      INTO duplicates
      FROM (
            SELECT lower(btrim(i.email)) AS email,
                   string_agg(DISTINCT i.role, ',') AS roles,
                   string_agg(DISTINCT i.client_id::text, ',') AS tenants
              FROM auth.user_invitations i
             WHERE i.accepted_at IS NULL
             GROUP BY lower(btrim(i.email))
            HAVING count(DISTINCT i.client_id) > 1
           ) d;

    IF duplicates IS NOT NULL THEN
        RAISE EXCEPTION USING
            MESSAGE = 'CANNOT CREATE THE GLOBAL UNIQUE STAFF EMAIL INDEX.'
                      || ' These emails have more than one pending invitation at '
                      || 'DIFFERENT banks:'
                      || duplicates
                      || ' Resolve each pair by hand — cancel the invitation the bank '
                      || 'did not mean — then run this migration again.',
            ERRCODE = 'check_violation';
    END IF;
END
$$;

-- ---------------------------------------------------------------------------
-- THE INVITATION INDEX
--
-- THE UNIQUENESS HERE IS PER BANK, NOT GLOBAL — and the reason is
-- THE RE-INVITE.
--
-- A bank corrects a mistake by re-issuing: the same address, a
-- different role, the SAME bank. The write path has always been
-- `ON CONFLICT (client_id, email) DO UPDATE` — that is the re-issue
-- mechanism, and it is not going away.
--
-- So a pending invitation at THIS bank is that bank's OWN promise,
-- and it may be re-issued and corrected freely. A global unique
-- index over pending invitations would forbid the correction and
-- turn it into a 409 that says "this email is already in use" —
-- which is a lie, because the email is not in use by anybody; the
-- bank is fixing its own paperwork.
--
-- THE PROMISE THAT CROSSES BANKS IS A DIFFERENT MATTER, AND IT IS
-- ENFORCED BY THE LOOKUP BELOW — which asks about a pending
-- invitation AT ANOTHER TENANT. Two banks may not both hold an open
-- promise for the same address, because only one of them can keep
-- it; the second is refused at invitation time, where the admin can
-- still do something about it.
--
-- AND THE `accepted_at IS NULL` PREDICATE IS STILL THE POINT. An
-- invitation is a PROMISE. A pending invitation says "this email will
-- become a staff member of this bank" — and an ACCEPTED invitation is
-- HISTORY: it says "on this date, this person was invited under this
-- email, and they accepted". The email on it is a SNAPSHOT OF THE
-- EMAIL AT INVITATION TIME, and it does not claim the email: the
-- CLAIM is the row in auth.users.
--
-- And that distinction is not a technicality — it is exactly what the
-- duplicate data showed. When a user is renamed (a bank reuses an
-- email it has already handed out, so the platform renames the later
-- one), the ACCEPTED invitation keeps the ORIGINAL email, and the
-- users table carries the NEW one. The two are supposed to differ.
-- Indexing accepted invitations on the email would make that
-- correction impossible to record.
--
-- So: pending invitations are unique WITHIN a bank (so a re-issue
-- updates rather than duplicating); accepted invitations are free;
-- and the CROSS-BANK promise is enforced by the lookup below.
-- ---------------------------------------------------------------------------
CREATE UNIQUE INDEX IF NOT EXISTS uq_user_invitations_email_pending_per_tenant
    ON auth.user_invitations (client_id, lower(btrim(email)))
    WHERE accepted_at IS NULL;

-- ---------------------------------------------------------------------------
-- THE CROSS-TENANT LOOKUP
--
-- "Is this address taken ANYWHERE?"
--
-- WHY A FUNCTION AND NOT A PLAIN QUERY. `auth.users` has FORCE ROW
-- LEVEL SECURITY, and its policy is keyed on `app.client_id`. A plain
-- SELECT on the application's own role therefore sees ONE bank's users
-- and no others — so a plain query would answer "free" for an address
-- that is taken at another bank. That is the one answer that must
-- never be given, and it is the answer the plain query gives.
--
-- This is the same problem `auth.resolve_login_by_email` solves, and
-- it solves it the same way: a SECURITY DEFINER function owned by the
-- schema owner, with EXECUTE granted to the application role.
--
-- AND IT RETURNS A BOOLEAN, NOT THE STAFF. The function answers one
-- question — is this address taken — and it does not become a way of
-- listing users. The caller learns whether it may proceed, and nothing
-- about who holds the address.
--
-- The `search_path` is PINNED, and it includes `public` because the
-- parameter is `public.citext` and the citext equality operator lives
-- in `public`. Without `public` in the search path the comparison
-- silently degrades to case-sensitive — which would be the whole
-- rule, quietly, not working.
--
-- The parameter is cast explicitly. PostgreSQL will not implicitly
-- narrow a `varchar` to `citext` when resolving a function name, and
-- an uncast parameter raises "function does not exist" rather than
-- matching.
--
-- ---------------------------------------------------------------------
-- WHY THE CALLER'S TENANT IS A PARAMETER
--
-- THE USER ROW IS A CLAIM EVERYWHERE. A staff member at ANY bank
-- holds the address, and the caller cannot proceed — so the users
-- check has no tenant exemption. Two banks may not each have an
-- admin@bank.test, because one address is one person in the whole
-- system.
--
-- THE PENDING INVITATION IS A CLAIM AT ANOTHER BANK ONLY. A pending
-- invitation at THIS bank is the bank's own promise, and re-issuing
-- it (the same address, a corrected role) is how a bank fixes a
-- mistake. Refusing that would tell the admin "this email is already
-- in use" about an email nobody uses.
--
-- So the invitation check excludes the caller's own tenant. The
-- exclusion is by PARAMETER rather than by `app.client_id`, because
-- the function runs as the schema owner — which is exactly what lets
-- it see the other banks at all — and the owner's session has no
-- `app.client_id` of its own to read.
-- ---------------------------------------------------------------------------
CREATE OR REPLACE FUNCTION auth.staff_email_is_taken(
    p_email public.citext,
    p_client_id uuid
)
RETURNS boolean
LANGUAGE sql
SECURITY DEFINER
STABLE
SET search_path = pg_catalog, auth, public
AS $$
    SELECT EXISTS (
        SELECT 1 FROM auth.users u
         WHERE lower(btrim(u.email)) = lower(btrim(p_email))
    )
    OR EXISTS (
        SELECT 1 FROM auth.user_invitations i
         WHERE i.accepted_at IS NULL
           AND i.client_id IS DISTINCT FROM p_client_id
           AND lower(btrim(i.email)) = lower(btrim(p_email))
    );
$$;

ALTER FUNCTION auth.staff_email_is_taken(public.citext, uuid) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION auth.staff_email_is_taken(public.citext, uuid) TO ekyc_auth_app;

-- ---------------------------------------------------------------------------
