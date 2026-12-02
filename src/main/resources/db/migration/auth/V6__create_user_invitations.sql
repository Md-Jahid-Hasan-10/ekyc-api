-- =====================================================================
--  db/migration/auth/V6__create_user_invitations.sql
--
--  THE INVITATION. A token, a role, and NO PASSWORD.
--
--  -------------------------------------------------------------------
--  WHY AN INVITATION CARRIES NO PASSWORD — THE ONE RULE IN THIS FILE
--
--  An invitation is a credential that travels by email. If it carried a
--  password, then whoever handled the email — the mail server, the
--  provider, a backup of the mailbox, a forward to a colleague — would
--  hold a password.
--
--  And the password would be one the INVITEE never chose. It would be
--  a password the bank generated, so it would have to be written down
--  somewhere, and every place it was written down is a place it can
--  leak from. A password the user chose themselves, on a device they
--  control, never exists anywhere but in that user's head.
--
--  So the invitation carries a TOKEN, and the password is set by the
--  INVITEE through the forced-password-change flow. There is no
--  password_hash column here, and adding one would be the defect.
--
--  The same reasoning applies to token_hash: the invitation token is
--  high-entropy random, so SHA-256 is the right hash and Argon2id would
--  buy nothing.
--
--  -------------------------------------------------------------------
--  WHY email IS citext
--
--  The same reason as auth.users: the invitation is addressed to an
--  email, and "Bank@Example.com" and "bank@example.com" are the same
--  address. The UNIQUE (client_id, email) constraint below is what
--  stops two open invitations for the same address — without it, a user
--  could be invited twice, accept one, and find the other still open.
--
--  -------------------------------------------------------------------
--  WHY invited_by REFERENCES users AND NOT ANYTHING LOOSER
--
--  The inviter is a staff user. The FK makes the reference real: an
--  invitation cannot name an inviter that does not exist, and deleting
--  the inviter removes the invitations they sent (ON DELETE SET NULL
--  rather than CASCADE — deleting a staff member must not silently
--  revoke the access they granted to others, because an accepted
--  invitation has already become a user row).
--
--  -------------------------------------------------------------------
--  WHY accepted_at IS NOT A BOOLEAN
--
--  "When" answers the operator's question — when did this invitation
--  become a real user? — and, more importantly, a CONSUMED invitation
--  must still be recognisable as consumed. An invitation that was
--  accepted and an invitation that was never sent look identical if the
--  acceptance is a boolean that was then deleted.
-- =====================================================================

CREATE TABLE auth.user_invitations (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),

    -- The tenant the invitation is for.
    client_id uuid NOT NULL,

    -- The invited address. citext, so the comparison is
    -- case-insensitive — see the header.
    email public.citext NOT NULL,

    -- The role the invitee will hold once they accept. The SAME four
    -- roles as auth.user_roles, checked in the database so a role no
    -- code path knows cannot be granted by accident.
    role text NOT NULL CHECK (role IN (
        'MAKER', 'CHECKER', 'TENANT_ADMIN', 'PLATFORM_ADMIN'
    )),

    -- WHO INVITED THEM. NULLABLE, and SET NULL when the inviter is
    -- deleted — see the header.
    invited_by uuid REFERENCES auth.users (id) ON DELETE SET NULL,

    -- The SHA-256 of the invitation token, hex-encoded.
    --
    -- THERE IS NO password_hash COLUMN, AND THERE MUST NEVER BE ONE.
    -- The invitee sets their own password through the forced-password-
    -- change flow. See the header.
    token_hash text NOT NULL UNIQUE,

    -- WHEN THE INVITATION STOPS BEING ACCEPTABLE. Short — days, not
    -- weeks. An invitation is a welcome, not a standing offer.
    expires_at timestamptz NOT NULL,

    -- WHEN IT WAS ACCEPTED. NULL means still open.
    accepted_at timestamptz,

    created_at timestamptz NOT NULL DEFAULT now(),

    -- One open invitation per address per tenant.
    --
    -- The UNIQUE is on (client_id, email) and NOT partial, so it covers
    -- ACCEPTED invitations too: re-inviting someone who already has an
    -- account is a different operation (a role change, in task 4.12)
    -- and must not be expressed by inserting a second row here.
    UNIQUE (client_id, email)
);

-- The lookup path for "the row for this invitation token hash" is
-- served by the UNIQUE constraint's index.
CREATE INDEX idx_user_invitations_client_email ON auth.user_invitations (client_id, email);

-- The sweep: "which invitations are past their expiry and not yet
-- accepted". Partial, so consumed invitations do not bloat it.
CREATE INDEX idx_user_invitations_expires_at ON auth.user_invitations (expires_at)
    WHERE accepted_at IS NULL;

ALTER TABLE auth.user_invitations ENABLE ROW LEVEL SECURITY;
ALTER TABLE auth.user_invitations FORCE ROW LEVEL SECURITY;

CREATE POLICY tenant_isolation ON auth.user_invitations
    USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
    WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid);

GRANT USAGE ON SCHEMA auth TO ekyc_auth_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON auth.user_invitations TO ekyc_auth_app;
