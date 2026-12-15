-- =====================================================================
--  db/migration/client/V32__create_set_client_status_function.sql
--
--  THE PLATFORM ADMINISTRATOR MAY PUT A BANK INTO STANDBY, AND TAKE IT
--  OUT AGAIN. AND THEY MAY DO IT WITHOUT TOUCHING THE BANK'S DATA.
--
--  ---------------------------------------------------------------------
--  WHY A FUNCTION AND NOT A PLAIN UPDATE
--
--  `client.clients` carries FORCE ROW LEVEL SECURITY with a policy of
--  `id = NULLIF(current_setting('app.client_id', true), '')::uuid`.
--  There is NO WITH CHECK clause, so an UPDATE's new row is checked
--  against the USING clause — and the platform administrator's own
--  `app.client_id` is the PLATFORM's tenant, not the bank being
--  deactivated. So a plain UPDATE from the platform's own scope
--  matches ZERO rows and the change silently does not happen.
--
--  The read side of the platform console already solved this with
--  `client.list_all_clients()` (see client/V12): a SECURITY DEFINER
--  function owned by the schema owner, granted to one role, returning
--  exactly the columns the caller needs. The write side needs the
--  same shape, and this is it.
--
--  ---------------------------------------------------------------------
--  WHY ONE FUNCTION AND NOT TWO
--
--  "Activate" and "deactivate" are not two operations. They are one
--  operation — set the tenant's standing — with two different values
--  of it. Two functions would be two bodies that had to agree, and a
--  status parameter makes the vocabulary of the write live in ONE
--  place: the closed list below.
--
--  ---------------------------------------------------------------------
--  WHY THE STATUS LIST IS WRITTEN OUT HERE
--
--  The column's own CHECK constraint is the same closed set
--  (client/V1: `CHECK (status IN ('ACTIVE','SUSPENDED'))`). The list
--  is written out a second time here so that an invalid status is
--  refused BY THE FUNCTION with a readable message, rather than by
--  the constraint with a raw constraint-violation error. The
--  function is the only door, so the function states the rule.
--
--  ---------------------------------------------------------------------
--  WHY THE FUNCTION CHANGES ONE COLUMN AND ONE TIMESTAMP
--
--  DEACTIVATION PRESERVES EVERYTHING. No user is deleted, no request
--  is touched, no session is touched, no configuration is touched.
--  The bank still exists, its staff still sign in, and its makers
--  and checkers still work the cases that are already in their queue.
--  The ONLY things that change are the bank's standing and the
--  timestamp saying when it changed.
--
--  THAT IS A CLAIM THE FUNCTION MAKES MECHANICALLY TRUE. A function
--  whose body is one UPDATE cannot cascade, and cannot be extended
--  by accident to delete something — and this function is owned by a
--  SUPERUSER, so its reach is the whole database. The narrowest
--  possible body is the safe one.
--
--  ---------------------------------------------------------------------
--  WHY `updated_at` IS SET HERE AND NOT BY A TRIGGER
--
--  `client.clients.updated_at` has no trigger — the column is
--  `NOT NULL DEFAULT now()` and nothing maintains it (client/V1).
--  Every writer in the module sets it by hand (the branch service
--  does exactly this). So this function sets it too.
--
--  DO NOT ADD A TRIGGER. A trigger would also fire on
--  `client.create_client`'s INSERT and would change the semantics of
--  an already-applied migration's function.
--
--  ---------------------------------------------------------------------
--  WHY THE RETURN VALUE IS THE PREVIOUS STATUS
--
--  The caller needs to know TWO things and the function can answer
--  both: did the row exist, and what was its standing before. A
--  function returning the OLD status answers the second, and
--  returning NULL answers the first — no such tenant. So the
--  return type is `text`, nullable, and it is the OLD status.
--
--  AND WHY "ALREADY IN THAT STATE" IS NOT AN ERROR
--
--  Deactivating a bank that is already deactivated is not a mistake
--  worth a 500 — it is the state the caller asked for. The function
--  returns the old status ('SUSPENDED'), and the Java layer sees
--  "old == wanted" and treats it as a NO-OP that still succeeds.
--  An idempotent write is the right shape for an operation a human
--  clicks, and a human WILL double-click.
--
--  AND WHY THE TIMESTAMP DOES NOT MOVE ON A NO-OP
--
--  If the bank is already SUSPENDED and SUSPENDED is requested, the
--  status did not change — so the "last changed" timestamp must not
--  move either. Otherwise the trail would say the bank's standing
--  changed at a moment when it did not.
-- =====================================================================

CREATE OR REPLACE FUNCTION client.set_client_status(
    p_id uuid,
    p_status text
)
RETURNS text
LANGUAGE plpgsql
SECURITY DEFINER
VOLATILE
AS $$
DECLARE
    previous_status text;
BEGIN
    IF p_status IS NULL OR p_status NOT IN ('ACTIVE', 'SUSPENDED') THEN
        RAISE EXCEPTION
            'A tenant''s status must be ACTIVE or SUSPENDED, and "%" is neither.',
            COALESCE(p_status, '<null>')
            USING ERRCODE = '22023';
    END IF;

    -- THE PREVIOUS STATUS IS READ WITH `FOR UPDATE`, AND THAT IS THE MUTEX.
    --
    -- Two platform administrators clicking "Deactivate" at the same moment
    -- would otherwise both read the old status, both write, and both believe
    -- they had changed it. The row lock makes the second one wait, and the
    -- second one then sees the status the first one wrote — so the second
    -- one's audit row says "SUSPENDED -> SUSPENDED" rather than a false
    -- "ACTIVE -> SUSPENDED".
    SELECT c.status INTO previous_status
    FROM client.clients c
    WHERE c.id = p_id
    FOR UPDATE;

    -- NO SUCH TENANT. The function returns NULL and writes nothing.
    IF previous_status IS NULL THEN
        RETURN NULL;
    END IF;

    -- THE ALREADY-IN-THAT-STATE CASE. The status is unchanged and the
    -- timestamp is NOT bumped — nothing changed, so the "last changed"
    -- timestamp must not move. The caller sees old == wanted and treats
    -- it as a no-op that succeeded.
    IF previous_status = p_status THEN
        RETURN previous_status;
    END IF;

    UPDATE client.clients
    SET status = p_status,
        updated_at = now()
    WHERE id = p_id;

    RETURN previous_status;
END;
$$;

ALTER FUNCTION client.set_client_status(uuid, text) OWNER TO ek_admin;

GRANT EXECUTE ON FUNCTION client.set_client_status(uuid, text) TO ekyc_client_app;
