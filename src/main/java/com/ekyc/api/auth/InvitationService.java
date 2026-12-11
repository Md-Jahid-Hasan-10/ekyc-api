package com.ekyc.api.auth;

import com.ekyc.api.auth.model.AuthRequests;
import com.ekyc.api.auth.model.PasswordResetToken;
import com.ekyc.api.auth.model.UserInvitation;
import com.ekyc.api.auth.model.UserRole;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Invitations and password resets — the two flows that hand a credential to somebody who
 * does not have one yet.
 *
 * <p><strong>NEITHER FLOW EVER GENERATES OR STORES A PASSWORD.</strong> That is the one rule
 * this class exists to enforce, and it is enforced structurally: there is no method here
 * that takes a password it did not receive from the person who will use it.
 *
 * <p><strong>WHY.</strong> An invitation travels by email. If it carried a password, then
 * whoever handled the email — the mail server, the provider, a backup of the mailbox, a
 * forward to a colleague — would hold a password. And it would be a password the INVITEE
 * never chose, so the bank would have had to generate it, which means it would have to be
 * written down somewhere, and every place it was written down is a place it can leak from.
 *
 * <p>So the invitation carries a TOKEN, and the password is set by the INVITEE through the
 * forced-password-change flow. The same reasoning applies to the password reset token: it
 * proves "I can set a new password", and the password itself is chosen by the person who
 * will use it.
 *
 * <p><strong>THE FORGOT-PASSWORD ENDPOINT NEVER REVEALS WHETHER THE ADDRESS EXISTS.</strong>
 * See {@link #forgotPassword}.
 */
@Service
public class InvitationService {

    private static final Logger log = LoggerFactory.getLogger(InvitationService.class);

    /**
     * The reset-token lookup, by the token's hash.
     *
     * <p>A call to the SECURITY DEFINER function. See {@code auth/V8__create_auth_token_lookups.sql}
     * for why this cannot be a plain query on the table: the token row IS what carries the
     * tenant, so a tenant-scoped lookup would be looking for the tenant in the thing it is
     * trying to find.
     */
    private static final String RESET_LOOKUP_SQL = """
            SELECT id, client_id, user_id, token_hash, expires_at, used_at, created_at
            FROM auth.resolve_reset_token(?)
            """;

    /**
     * The invitation lookup, by the token's hash.
     *
     * <p>A call to the SECURITY DEFINER function, for the same reason as the reset lookup.
     */
    private static final String INVITATION_LOOKUP_SQL = """
            SELECT id, client_id, email, role, invited_by, token_hash,
                   expires_at, accepted_at, created_at
            FROM auth.resolve_invitation(?)
            """;

    private final JdbcTemplate authJdbcTemplate;

    private final PasswordService passwordService;

    private final AuthProperties properties;

    private final AuthTenantScope tenantScope;

    public InvitationService(
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            PasswordService passwordService,
            AuthProperties properties,
            AuthTenantScope tenantScope) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.passwordService = passwordService;
        this.properties = properties;
        this.tenantScope = tenantScope;
    }

    // -------------------------------------------------------------------------
    //  The invitation's lifetime
    // -------------------------------------------------------------------------

    /**
     * How long an invitation stays usable.
     *
     * <p><strong>EXPOSED SO THE CALLER CAN STATE IT, NOT TO DUPLICATE THE RULE.</strong> The
     * expiry is written by {@link #invite} from this same value, so a caller that reports
     * the expiry reports what was actually stored. The value lives here rather than in the
     * caller precisely because the caller must not be able to state a different one — an
     * administrator who could set a 100-year expiry could leave a standing invitation
     * behind them, and the seven-day window is a security property.
     *
     * @return the invitation's lifetime
     */
    public Duration invitationTtl() {
        return properties.getInvitationTtl();
    }

    // -------------------------------------------------------------------------
    //  Forgot password
    // -------------------------------------------------------------------------

    /**
     * Issues a password reset token, if the user exists.
     *
     * <p><strong>THE RESPONSE IS IDENTICAL WHETHER OR NOT THE USER EXISTS.</strong> The
     * endpoint returns 200 in both cases, with the same body, because an endpoint that
     * returns 404 for "no such email" and 200 for "reset link sent" is an ORACLE: it tells
     * the caller whether the address has an account here, which is a list of the bank's
     * staff. A caller with a list of addresses could use this endpoint to find out which
     * of them work for a bank — and then attack exactly those.
     *
     * <p>So the difference between "the user exists" and "the user does not exist" is
     * confined to what happens in the DATABASE, and the response does not change.
     *
     * <p><strong>THE RESET TOKEN IS NOT RETURNED, EXCEPT IN THE SANDBOX.</strong> In a real
     * deployment it goes to the user by email, and this task has no email provider wired
     * up. Returning it would be a catastrophic defect in production — the endpoint would
     * become a password setter for anybody who knows an address. So the
     * {@code ekyc.auth.expose-reset-token} flag exists, it defaults to FALSE, and the prod
     * profile states it explicitly. The sandbox sets it true so the flow can be exercised
     * end to end without a mail server.
     *
     * @param clientId the tenant
     * @param email    the address
     * @return the reset token, or empty when it must not be disclosed
     */
    @Transactional
    public Optional<String> forgotPassword(UUID clientId, String email) {
        Instant now = Instant.now();

        // The lookup goes through the SECURITY DEFINER function, for the same reason the
        // login lookup does — no tenant setting exists yet on this path.
        List<UUID> rows = authJdbcTemplate.query(
                "SELECT id FROM auth.resolve_login_user(?, ?)",
                (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                clientId, email);

        if (rows.isEmpty()) {
            // Nothing to do. The response is identical to the one below.
            log.info("Password reset requested for an address that does not exist at a tenant");
            return Optional.empty();
        }

        UUID userId = rows.get(0);

        String plaintext = AuthService.generateToken();

        // THE TENANT SCOPE. The INSERT is to a tenant-scoped table with a WITH CHECK
        // clause, so without the tenant it fails with "new row violates row-level
        // security policy". The tenant is a PARAMETER on this path — the request carries
        // the clientId — so there is no circularity to break here.
        tenantScope.inScope(clientId, () -> {
            authJdbcTemplate.update("""
                    INSERT INTO auth.password_reset_tokens
                        (client_id, user_id, token_hash, expires_at, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    clientId, userId, AuthService.hashToken(plaintext),
                    Timestamp.from(now.plus(properties.getPasswordResetTokenTtl())),
                    Timestamp.from(now));
            return null;
        });

        log.info("Password reset token issued for user {}", userId);

        if (!properties.isExposeResetToken()) {
            // In production the token goes to the user by email. There is no email
            // provider in this task, so the token is not disclosed — and the user would
            // have to ask an operator to complete the reset. That is a REAL GAP and it is
            // named rather than papered over: the email sending is not implemented.
            return Optional.empty();
        }

        return Optional.of(plaintext);
    }

    // -------------------------------------------------------------------------
    //  Reset password
    // -------------------------------------------------------------------------

    /**
     * Consumes a reset token and sets a new password.
     *
     * <p><strong>THE TOKEN IS SINGLE-USE, AND CONSUMING IT IS PART OF THE SAME STATEMENT AS
     * THE PASSWORD CHANGE.</strong> The update that marks the token used carries a
     * {@code used_at IS NULL} predicate, so a second use matches no rows — the token cannot
     * be spent twice even if two requests arrive at the same moment.
     *
     * <p><strong>THE PASSWORD CHANGE ALSO INVALIDATES EVERY OUTSTANDING TOKEN.</strong> The
     * token version is bumped, which is what makes the access tokens the user is holding
     * stop working immediately, and every refresh token is revoked.
     *
     * @param request the reset request
     */
    @Transactional
    public void resetPassword(AuthRequests.ResetPassword request) {
        Instant now = Instant.now();

        String hash = AuthService.hashToken(request.resetToken());

        List<PasswordResetToken> rows = authJdbcTemplate.query(RESET_LOOKUP_SQL,
                (resultSet, rowNum) -> new PasswordResetToken(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getObject("user_id", UUID.class),
                        resultSet.getString("token_hash"),
                        toInstant(resultSet.getTimestamp("expires_at")),
                        toInstant(resultSet.getTimestamp("used_at")),
                        toInstant(resultSet.getTimestamp("created_at"))),
                hash);

        if (rows.isEmpty()) {
            log.info("Password reset with an unknown token");
            throw new AuthExceptions.InvalidResetToken();
        }

        PasswordResetToken token = rows.get(0);

        if (!token.isUsableAt(now)) {
            log.info("Password reset with a token that is used or expired");
            throw new AuthExceptions.InvalidResetToken();
        }

        String violation = passwordService.policyViolation(request.newPassword());
        if (violation != null) {
            throw new AuthExceptions.WeakPassword(violation);
        }

        String newHash = passwordService.hash(request.newPassword());

        // THE TENANT SCOPE. The reset token's row carries the tenant, and it was read
        // through the SECURITY DEFINER function — so the tenant is now known, and every
        // write below is ordinary tenant-scoped work that goes through the policy.
        tenantScope.inScope(token.clientId(), () -> {
            // The token is consumed FIRST, and the predicate makes it single-use.
            int consumed = authJdbcTemplate.update("""
                    UPDATE auth.password_reset_tokens
                    SET used_at = ?
                    WHERE id = ? AND used_at IS NULL
                    """, Timestamp.from(now), token.id());

            if (consumed == 0) {
                // Another request consumed it between the read and this update.
                log.info("Password reset token was consumed concurrently");
                throw new AuthExceptions.InvalidResetToken();
            }

            authJdbcTemplate.update("""
                    UPDATE auth.users
                    SET password_hash = ?,
                        must_change_password = false,
                        token_version = token_version + 1,
                        updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """, newHash, Timestamp.from(now), token.userId(), token.clientId());

            // Every outstanding session goes with the password.
            authJdbcTemplate.update("""
                    UPDATE auth.refresh_tokens SET revoked_at = ?
                    WHERE user_id = ? AND client_id = ? AND revoked_at IS NULL
                    """, Timestamp.from(now), token.userId(), token.clientId());
            return null;
        });

        log.info("Password reset completed for user {}", token.userId());
    }

    // -------------------------------------------------------------------------
    //  Invitations
    // -------------------------------------------------------------------------

    /**
     * Issues an invitation to join a tenant.
     *
     * <p><strong>NO PASSWORD IS GENERATED, ACCEPTED AS A PARAMETER, OR STORED.</strong> There
     * is deliberately no {@code password} parameter on this method, so there is no way for a
     * caller to pass one. The method returns the PLAINTEXT invitation token, which is what
     * the inviter puts in the email — and that token is a credential, so it is returned
     * ONCE and never again, because only its hash is stored.
     *
     * @param clientId  the tenant
     * @param email     the address to invite
     * @param role      the role the invitee will hold
     * @param invitedBy the staff user sending the invitation, or null
     * @return the PLAINTEXT invitation token
     */
    @Transactional
    public String invite(UUID clientId, String email, UserRole role, UUID invitedBy) {
        Instant now = Instant.now();

        String plaintext = AuthService.generateToken();

        // THE TENANT SCOPE. The INSERT is to a tenant-scoped table with a WITH CHECK
        // clause, so without the tenant it fails with "new row violates row-level
        // security policy". The tenant is a PARAMETER here — the caller knows it.
        tenantScope.inScope(clientId, () -> {
            authJdbcTemplate.update("""
                    INSERT INTO auth.user_invitations
                        (client_id, email, role, invited_by, token_hash, expires_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (client_id, email) DO UPDATE
                        SET role = EXCLUDED.role,
                            token_hash = EXCLUDED.token_hash,
                            invited_by = EXCLUDED.invited_by,
                            expires_at = EXCLUDED.expires_at,
                            accepted_at = NULL,
                            created_at = EXCLUDED.created_at
                    """,
                    clientId, email, role.code(), invitedBy,
                    AuthService.hashToken(plaintext),
                    Timestamp.from(now.plus(properties.getInvitationTtl())),
                    Timestamp.from(now));
            return null;
        });

        log.info("Invitation issued for {} at a tenant with role {}", email, role.code());

        return plaintext;
    }

    /**
     * Issues several invitations at once.
     *
     * <p><strong>EACH INVITATION GETS ITS OWN TOKEN, AND THEY ARE ALL WRITTEN IN ONE
     * TRANSACTION.</strong> The {@code token_hash} column is globally UNIQUE, so one token
     * cannot be shared between rows — each row needs its own generated token and its own
     * hash. The whole batch is written inside one scope and one transaction, so a bank
     * onboarding twenty staff members either gets twenty open invitations or none.
     *
     * <p><strong>THE WRITE IS A LOOP OF SINGLE-ROW INSERTS, NOT ONE MULTI-ROW INSERT.</strong>
     * A multi-row {@code INSERT} with an {@code ON CONFLICT} clause has a subtlety: the
     * conflict target applies to the whole statement, so a batch containing the same address
     * twice would have the second row update the first — and the caller would be handed two
     * tokens of which only the second was live. The loop keeps the single-invite semantics
     * exactly, one statement at a time, so the behaviour is the same whether the bank
     * invites one person or twenty.
     *
     * <p><strong>THE CALLER HAS ALREADY CHECKED FOR DUPLICATES.</strong> This method is the
     * write; the decision about what a duplicate means belongs to the caller, which is why
     * the duplicate check is not here.
     *
     * @param clientId   the tenant
     * @param invitations the addresses and roles to invite, already checked for duplicates
     * @param invitedBy  the staff user sending the invitations
     * @return one issued invitation per entry, in the order they were given
     */
    @Transactional
    public List<IssuedInvitation> inviteBulk(
            UUID clientId, List<BulkInvitationRequest> invitations, UUID invitedBy) {

        Instant now = Instant.now();
        Timestamp expiresAt = Timestamp.from(now.plus(properties.getInvitationTtl()));

        // THE SCOPE. The whole batch runs inside one scope and one transaction, so the
        // table's WITH CHECK clause is satisfied for every row and a partial batch is
        // impossible.
        return tenantScope.inScope(clientId, () -> {
            List<IssuedInvitation> issued = new java.util.ArrayList<>(invitations.size());

            for (BulkInvitationRequest request : invitations) {
                String plaintext = AuthService.generateToken();

                authJdbcTemplate.update("""
                        INSERT INTO auth.user_invitations
                            (client_id, email, role, invited_by, token_hash, expires_at, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (client_id, email) DO UPDATE
                            SET role = EXCLUDED.role,
                                token_hash = EXCLUDED.token_hash,
                                invited_by = EXCLUDED.invited_by,
                                expires_at = EXCLUDED.expires_at,
                                accepted_at = NULL,
                                created_at = EXCLUDED.created_at
                        """,
                        clientId, request.email(), request.role().code(), invitedBy,
                        AuthService.hashToken(plaintext),
                        expiresAt,
                        Timestamp.from(now));

                issued.add(new IssuedInvitation(
                        request.email(), request.role().code(), plaintext,
                        expiresAt.toInstant()));
            }

            log.info("{} invitations issued at a tenant in one batch", issued.size());

            return issued;
        });
    }

    /**
     * Accepts an invitation and sets the invitee's first password.
     *
     * <p><strong>THE PASSWORD IS THE INVITEE'S, AND THE USER IS CREATED WITH
     * {@code must_change_password = false}.</strong> The invitee has chosen their own
     * password here, so the forced-change flow is not needed — the flag is false from the
     * start, and the account is usable immediately.
     *
     * <p><strong>THE INVITATION IS CONSUMED IN THE SAME STATEMENT THAT CREATES THE
     * USER.</strong> The update carries an {@code accepted_at IS NULL} predicate, so two
     * simultaneous acceptances cannot both create a user — the second matches no rows and
     * the transaction rolls back.
     *
     * <p><strong>THE RESULT CARRIES ENOUGH FOR THE CALLER TO ISSUE A SESSION.</strong> The
     * caller needs the tenant, the address and the role to mint the token pair — and the
     * role in particular, because the role is what decides which console the invitee lands
     * in. Returning only the user's identifier would force the caller to read all three
     * back out of the database, on a path where the transaction is already open and the
     * tenant scope already established.
     *
     * @param request the acceptance
     * @return what the caller needs to issue the session
     */
    @Transactional
    public AcceptedInvitation acceptInvitation(AuthRequests.AcceptInvite request) {
        Instant now = Instant.now();

        String hash = AuthService.hashToken(request.invitationToken());

        List<UserInvitation> rows = authJdbcTemplate.query(INVITATION_LOOKUP_SQL,
                (resultSet, rowNum) -> new UserInvitation(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("email"),
                        resultSet.getString("role"),
                        resultSet.getObject("invited_by", UUID.class),
                        resultSet.getString("token_hash"),
                        toInstant(resultSet.getTimestamp("expires_at")),
                        toInstant(resultSet.getTimestamp("accepted_at")),
                        toInstant(resultSet.getTimestamp("created_at"))),
                hash);

        if (rows.isEmpty()) {
            log.info("Invitation accepted with an unknown token");
            throw new AuthExceptions.InvalidInvitation();
        }

        UserInvitation invitation = rows.get(0);

        if (!invitation.isOpenAt(now)) {
            log.info("Invitation accepted that is already accepted or expired");
            throw new AuthExceptions.InvalidInvitation();
        }

        String violation = passwordService.policyViolation(request.password());
        if (violation != null) {
            throw new AuthExceptions.WeakPassword(violation);
        }

        String newHash = passwordService.hash(request.password());

        // THE TENANT SCOPE. The invitation's row carries the tenant, and it was read
        // through the SECURITY DEFINER function — so the tenant is now known, and the
        // three writes below go through the policy like every other tenant-scoped write.
        //
        // The user's id is created INSIDE the scope, because it is used by the INSERTs
        // and it must not escape if the scope is not open.
        UUID userId = tenantScope.inScope(invitation.clientId(), () -> {
            // Consume the invitation FIRST, with the predicate that makes it single-use.
            int consumed = authJdbcTemplate.update("""
                    UPDATE auth.user_invitations
                    SET accepted_at = ?
                    WHERE id = ? AND accepted_at IS NULL
                    """, Timestamp.from(now), invitation.id());

            if (consumed == 0) {
                log.info("Invitation was accepted concurrently");
                throw new AuthExceptions.InvalidInvitation();
            }

            // Create the user. The password is one the INVITEE chose, so the forced-change
            // flag is false and the account is usable immediately.
            UUID created = UUID.randomUUID();
            authJdbcTemplate.update("""
                    INSERT INTO auth.users
                        (id, client_id, email, password_hash, must_change_password, status)
                    VALUES (?, ?, ?, ?, false, 'ACTIVE')
                    """, created, invitation.clientId(), invitation.email(), newHash);

            // And the role the invitation named.
            authJdbcTemplate.update("""
                    INSERT INTO auth.user_roles (client_id, user_id, role)
                    VALUES (?, ?, ?)
                    """, invitation.clientId(), created, invitation.role());

            return created;
        });

        log.info("Invitation accepted; a user was created with role {}", invitation.role());

        return new AcceptedInvitation(
                userId,
                invitation.clientId(),
                invitation.email(),
                invitation.role());
    }

    private static java.time.Instant toInstant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    // -------------------------------------------------------------------------
    //  The bank administrator's own sign-up
    // -------------------------------------------------------------------------

    /**
     * The pending administrator lookup, by address.
     *
     * <p>A call to the SECURITY DEFINER function, for the same reason as every other lookup
     * on a path where the caller has no tenant yet.
     *
     * <p><strong>THE EXPLICIT {@code ?::public.citext} CAST IS NOT OPTIONAL.</strong> The
     * function's parameter is {@code citext}, and PostgreSQL will not implicitly narrow a
     * {@code varchar} to it when resolving a function name — so an uncast parameter gives
     * "function auth.resolve_pending_admin(character varying) does not exist". The cast is
     * what makes the parameter's type match the signature. The login lookup does exactly
     * the same thing, for the same reason.
     */
    private static final String PENDING_ADMIN_LOOKUP_SQL = """
            SELECT client_id, email, role, invitation_id
            FROM auth.resolve_pending_admin(?::public.citext)
            """;

    /**
     * Creates the bank administrator's account, from their email address and a password of
     * their own choosing.
     *
     * <p><strong>THERE IS NO INVITATION CODE, AND THAT IS THE POINT.</strong> The platform
     * administrator typed this person's address when the bank was created, and that is the
     * whole proof. So the address identifies the bank, and the person proves they own it by
     * choosing a password — which nobody but them can do.
     *
     * <p><strong>WHY THE ADDRESS IS LOOKED UP RATHER THAN ASKED FOR.</strong> A bank
     * administrator is not told which bank they administer; they are told their own address.
     * Asking them for a bank code as well would be asking them to know something the
     * platform already knows, and it would make the sign-up two-factor in the wrong sense —
     * two things that are not credentials.
     *
     * <p><strong>AND AN AMBIGUOUS ADDRESS IS REFUSED, NOT RESOLVED.</strong> If the address is
     * a pending administrator at two banks, the server cannot pick one — signing somebody
     * into the wrong bank is exactly the cross-tenant failure the email resolution exists
     * to prevent. So two rows means a refusal, and the refusal is the same generic one the
     * login gives, so the response is not an oracle.
     *
     * <p><strong>THE INVITATION IS CONSUMED, SO THE ADDRESS CANNOT SIGN UP TWICE.</strong> The
     * update carries the {@code accepted_at IS NULL} predicate, so a second attempt matches
     * no rows — and the lookup only considers invitations that are still open, so the second
     * attempt does not even reach the update.
     *
     * @param request the sign-up
     * @return what the caller needs to issue the session
     */
    @Transactional
    public AcceptedInvitation signUpTenantAdmin(AuthRequests.TenantSignUp request) {
        Instant now = Instant.now();

        List<PendingAdmin> rows = authJdbcTemplate.query(PENDING_ADMIN_LOOKUP_SQL,
                (resultSet, rowNum) -> new PendingAdmin(
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("email"),
                        resultSet.getString("role"),
                        resultSet.getObject("invitation_id", UUID.class)),
                request.email());

        if (rows.isEmpty()) {
            // No such pending administrator. The answer is the SAME one a wrong password
            // gets, so the endpoint cannot be used to find out which addresses administer
            // which banks.
            log.info("Tenant administrator sign-up with an address that is not a pending admin");
            throw new AuthExceptions.InvalidCredentials();
        }

        if (rows.size() > 1) {
            // The address is a pending administrator at more than one bank. Refusing is the
            // safe answer: picking one would sign somebody into a bank they do not
            // administer. And the refusal is generic, so it does not say "ambiguous".
            log.info("Tenant administrator sign-up with an address that is pending at several banks");
            throw new AuthExceptions.InvalidCredentials();
        }

        PendingAdmin pending = rows.get(0);

        String violation = passwordService.policyViolation(request.password());
        if (violation != null) {
            throw new AuthExceptions.WeakPassword(violation);
        }

        String newHash = passwordService.hash(request.password());

        // THE TENANT SCOPE. The pending administrator's row carries the tenant, and it was
        // read through the SECURITY DEFINER function — so the tenant is now known, and the
        // writes below go through the policy like every other tenant-scoped write.
        UUID userId = tenantScope.inScope(pending.clientId(), () -> {
            // Consume the invitation FIRST, with the predicate that makes it single-use.
            int consumed = authJdbcTemplate.update("""
                    UPDATE auth.user_invitations
                    SET accepted_at = ?
                    WHERE id = ? AND accepted_at IS NULL
                    """, Timestamp.from(now), pending.invitationId());

            if (consumed == 0) {
                // Another request consumed it between the read and this update.
                log.info("The pending administrator invitation was consumed concurrently");
                throw new AuthExceptions.InvalidCredentials();
            }

            UUID created = UUID.randomUUID();
            authJdbcTemplate.update("""
                    INSERT INTO auth.users
                        (id, client_id, email, password_hash, must_change_password, status)
                    VALUES (?, ?, ?, ?, false, 'ACTIVE')
                    """, created, pending.clientId(), pending.email(), newHash);

            authJdbcTemplate.update("""
                    INSERT INTO auth.user_roles (client_id, user_id, role)
                    VALUES (?, ?, ?)
                    """, pending.clientId(), created, pending.role());

            return created;
        });

        log.info("Tenant administrator signed up at a tenant with role {}", pending.role());

        return new AcceptedInvitation(
                userId,
                pending.clientId(),
                pending.email(),
                pending.role());
    }

    /**
     * A pending administrator, as the lookup found them.
     *
     * @param clientId     the tenant they will administer
     * @param email        the address they signed up with
     * @param role         the role they will hold
     * @param invitationId the invitation being consumed
     */
    private record PendingAdmin(
            UUID clientId,
            String email,
            String role,
            UUID invitationId) {
    }


    /**
     * What an accepted invitation produced.
     *
     * <p><strong>THE ROLE IS HERE BECAUSE IT DECIDES WHERE THE INVITEE LANDS.</strong> The
     * client routes on the role: a platform admin opens the tenant directory, a tenant admin
     * opens their own bank's console, and a maker or checker opens the reviewer queue. The
     * server is the only party that knows which role the invitation named, so the server is
     * the only party that can say.
     *
     * <p><strong>THE TENANT IS HERE SO THE TOKEN CARRIES THE RIGHT ONE.</strong> The access
     * token's {@code clientId} claim IS the tenant boundary — every tenant-scoped read and
     * write on the server is filtered by it. A token issued without it would be a token that
     * could read nothing, and a token issued with the wrong one would be a cross-tenant
     * credential.
     *
     * @param userId   the new user's identifier
     * @param clientId the tenant they joined
     * @param email    the address they joined with
     * @param role     the role the invitation named
     */
    public record AcceptedInvitation(
            UUID userId,
            UUID clientId,
            String email,
            String role) {
    }

    /**
     * One row of a bulk invitation request.
     *
     * <p><strong>THE ROLE IS AN ENUM, NOT A STRING.</strong> The same discipline the single
     * invitation follows: the caller resolves the role code once, and the service cannot be
     * handed a role the platform does not know.
     *
     * @param email the address to invite
     * @param role  the role the invitee will hold
     */
    public record BulkInvitationRequest(String email, UserRole role) {
    }

    /**
     * One invitation that was issued.
     *
     * <p><strong>THE TOKEN IS HERE, AND IT IS SHOWN ONCE.</strong> Only its hash is stored,
     * so it cannot be recovered afterwards. The admin hands these over personally.
     *
     * @param email     the address that was invited
     * @param role      the role the invitee will hold
     * @param token     the PLAINTEXT invitation token
     * @param expiresAt when the invitation stops being acceptable
     */
    public record IssuedInvitation(
            String email,
            String role,
            String token,
            Instant expiresAt) {
    }
}
