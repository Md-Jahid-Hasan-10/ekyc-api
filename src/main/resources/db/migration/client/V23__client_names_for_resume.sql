-- =====================================================================
--  db/migration/client/V22__client_names_for_resume.sql
--
--  THE BANK NAMES, FOR THE CUSTOMER WHO MAY CHOOSE BETWEEN TWO BANKS.
--
--  -------------------------------------------------------------------
--  WHY THIS FUNCTION EXISTS
--
--  A customer may have an unfinished application in more than one
--  bank. When they come back with their phone number and their code,
--  the platform has to offer them a choice — and a choice has to be
--  labelled with the bank's DISPLAY NAME, because "client 3f2a..." is
--  not a thing a customer can choose between.
--
--  The names live in `client.clients.name`. The customer path lives in
--  the SESSION module, and the session role has no grant on the
--  `client` schema — nor should it. The session module must not be
--  able to read a bank's row, its contact address, its status or its
--  configuration.
--
--  So one narrow door is cut: a function that returns a NAME for a
--  given id, and nothing else. Not the environment. Not the status.
--  Not the contact address. Just the id the caller already holds and
--  the name that goes beside it in a choice list.
--
--  -------------------------------------------------------------------
--  WHY IT IS SECURITY DEFINER
--
--  `client.clients` carries FORCE ROW LEVEL SECURITY keyed on
--  `app.client_id`, and the caller — the session module, on the
--  session pool — has no tenant set at that moment. A direct read
--  would return ZERO ROWS SILENTLY: no error, no rows, and an empty
--  choice list that looks exactly like "this number has nothing in".
--
--  The function is owned by `ek_admin`, so the read runs with the
--  owner's rights and the policy does not apply to it. The caller's
--  tenant is not consulted, because the caller has none and because
--  the ids it names are ids it has ALREADY discovered.
--
--  -------------------------------------------------------------------
--  WHY THE CALLER'S OWN LIST IS THE WHOLE OF ITS AUTHORITY
--
--  The function takes the ids to name, and it answers only for those.
--  It is not a directory, and it is not a search: a caller that names
--  no ids gets no names, and a caller that names one id it does not
--  hold gets one name. The ids are the caller's own — the tenant ids
--  the phone number resolved to — so the function cannot be used to
--  walk the platform's tenant list.
--
--  -------------------------------------------------------------------
--  WHY IT IS A NEW VERSION AND NOT AN EDIT TO V1
--
--  V1 HAS BEEN APPLIED. Flyway records a checksum of every applied
--  migration and validates it on every start — and the checksum covers
--  COMMENTS, so even a comment-only rewrite of V1 would fail
--  validation and stop the API from starting. A schema change is a
--  NEW version. Always.
-- =====================================================================

CREATE OR REPLACE FUNCTION client.get_client_names(p_ids uuid[])
RETURNS TABLE (
    id uuid,
    name text
)
LANGUAGE sql
SECURITY DEFINER
STABLE
AS $$
    SELECT c.id, c.name
    FROM client.clients c
    WHERE c.id = ANY(p_ids);
$$;

ALTER FUNCTION client.get_client_names(uuid[]) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION client.get_client_names(uuid[]) TO ekyc_session_app;

-- ---------------------------------------------------------------------------
--  THE SCHEMA GRANT, AND WHY IT IS NOT A TABLE GRANT
--
--  A function in a schema can only be called by a role that may USE
--  that schema. The session role has no such grant today — the session
--  module is not allowed to see the client schema at all.
--
--  USAGE ON SCHEMA client grants the RIGHT TO RESOLVE NAMES in the
--  schema. It does not grant the right to read a table in it: the
--  session role still holds no SELECT on `client.clients`, no SELECT
--  on `client.module_config`, and no SELECT on anything else. The one
--  thing it can do in there is call the one function named above, and
--  that function answers with a name and nothing else.
--
--  So the door is one function wide, and it is narrow by construction.
-- ---------------------------------------------------------------------------

GRANT USAGE ON SCHEMA client TO ekyc_session_app;
