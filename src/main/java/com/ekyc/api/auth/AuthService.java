package com.ekyc.api.auth;

import com.ekyc.api.auth.model.AuthRequests;
import com.ekyc.api.auth.model.LoginRequest;
import com.ekyc.api.auth.model.LoginResponse;
import com.ekyc.api.auth.model.RefreshToken;
import com.ekyc.api.auth.model.TokenResponse;
import com.ekyc.api.auth.model.User;
import com.ekyc.api.auth.model.UserRole;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The auth module's business logic — login, refresh, logout, and password changes.
 *
 * <p><strong>THE LOOKUP GOES THROUGH A SECURITY DEFINER FUNCTION, NOT A QUERY ON THE
 * TABLE.</strong> This is the fourth occurrence of the same contradiction in the platform
 * (see {@code auth/V2__create_staff_user_lookup.sql} for the pattern written down):
 *
 * <pre>
 *   client.resolve_api_key(p_key_hash)              -- the key resolves TO the tenant
 *   session.resolve_session_token(p_token_hash)      -- the token resolves TO the session
 *   auth.resolve_staff_user(p_user_id, p_client_id)  -- the JWT's claim resolves TO the user
 *   auth.resolve_login_user(p_client_id, p_email)    -- the login request resolves TO the user
 * </pre>
 *
 * <p>In all four, the lookup must PRECEDE the tenant scope, because the thing being looked
 * up is what CARRIES the tenant. The RLS policy on {@code auth.users} matches on
 * {@code app.client_id}, and at login time no tenant has been set — the login is what
 * ESTABLISHES it. So the policy matches no rows, and every login fails as "no such user"
 * against a user that exists.
 *
 * <p><strong>THE TENANT IS A CREDENTIAL INPUT.</strong> {@code auth.users} is
 * {@code UNIQUE (client_id, email)} — the same address may exist at two tenants. The login
 * request therefore carries the {@code clientId}, and the lookup function takes both
 * arguments. Without it, the platform would have to search every tenant for the address,
 * which is a cross-tenant authentication bug.
 *
 * <p><strong>THE TENANT-SCOPED WRITES RUN IN THE REQUEST'S OWN TRANSACTION.</strong> The
 * writes that follow the lookup — the failed-login counter, the lockout, the token version
 * bump — are tenant-scoped, so they go through the RLS policy, so the tenant has to be set.
 * The {@link com.ekyc.api.common.TenantContextInterceptor} does that, but only for a request
 * that arrived with a tenant on it — and a login has none, because there is no credential
 * yet. So the service sets it itself, inside its own transaction.
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    /**
     * The login lookup.
     *
     * <p>A call to the SECURITY DEFINER function. See the class javadoc for why this is not
     * a query on the table.
     */
    private static final String LOGIN_LOOKUP_SQL = """
            SELECT id, client_id, email, password_hash, must_change_password,
                   status, failed_login_count, locked_until, token_version
            FROM auth.resolve_login_user(?, ?)
            """;

    /**
     * The login lookup, by email alone — the tenant is RESOLVED, not supplied.
     *
     * <p>A call to the SECURITY DEFINER function. The function returns at most TWO rows: one
     * means the email resolved to exactly one live tenant's user, two means the email is
     * AMBIGUOUS and the login must be refused.
     *
     * <p>See {@code auth/V9__resolve_login_by_email.sql} for why this is safe and why the
     * refusal carries the generic error.
     *
     * <p><strong>WHY THE ARGUMENT IS CAST TO {@code citext} HERE AND NOT LEFT TO THE
     * DRIVER.</strong> The function's parameter is {@code citext}, because a {@code text}
     * parameter would make the comparison case-SENSITIVE (Postgres's {@code citext}
     * operator only folds case when both sides are {@code citext}). The JDBC driver sends a
     * {@code String} as {@code varchar}, and an unqualified {@code ?} in a function call
     * leaves Postgres to infer the parameter's type — an inference that depends on the
     * function's signature and on whether the driver sent the value as an untyped literal.
     * Making the cast explicit removes the inference entirely: the value is a
     * {@code citext} at the call boundary, so the comparison folds case on both sides.
     *
     * <p>This is not cosmetic. Without the cast, a user who typed
     * {@code Alice@Example.com} against a row stored as {@code alice@example.com} would be
     * refused a login they had every right to, and the symptom would look exactly like a
     * wrong password.
     */
    private static final String LOGIN_LOOKUP_BY_EMAIL_SQL = """
            SELECT id, client_id, email, password_hash, must_change_password,
                   status, failed_login_count, locked_until, token_version
            FROM auth.resolve_login_by_email(?::public.citext)
            """;

    /**
     * The platform-admin discovery lookup.
     *
     * <p>A call to the SECURITY DEFINER function. It returns IDS, never rows — the same
     * discipline the worker's discovery functions use. The caller tests membership.
     */
    private static final String PLATFORM_ADMIN_IDS_SQL = """
            SELECT user_id FROM auth.resolve_platform_admin_ids()
            """;

    /**
     * The refresh-token lookup, by the token's hash.
     *
     * <p>A call to the SECURITY DEFINER function. See the class javadoc for why this
     * cannot be a plain query on the table: the token row IS what carries the tenant, so
     * a tenant-scoped lookup would be looking for the tenant in the thing it is trying to
     * find.
     */
    private static final String REFRESH_LOOKUP_SQL = """
            SELECT id, client_id, user_id, token_hash, expires_at, revoked_at, created_at
            FROM auth.resolve_refresh_token(?)
            """;

    private final JdbcTemplate authJdbcTemplate;

    private final PasswordService passwordService;

    private final JwtService jwtService;

    private final AuthProperties properties;

    private final AuthTenantScope tenantScope;

    /**
     * The header's facts — the bank's name and the branch's name.
     *
     * <p><strong>THE QUESTION IS ASKED THROUGH AN INTERFACE, BECAUSE THE ANSWER LIVES IN
     * ANOTHER SCHEMA.</strong> The bank's name and the branch's name are in {@code client},
     * on the CLIENT pool, whose role cannot read the auth schema — and the {@code client}
     * package already depends on this one. So the interface is declared here and
     * implemented there, and the dependency still runs one way.
     *
     * <p><strong>AND IT IS OPTIONAL, BECAUSE A LOGIN MUST NOT FAIL BECAUSE OF A HEADER.</strong>
     * The role label, the bank name and the branch are a convenience on top of a sign-in
     * that works. A failure to read them must not turn a successful sign-in into a 500 —
     * so the profile is read defensively and a failure leaves the response without them.
     */
    private final LoginProfile loginProfile;

    private final SecureRandom random = new SecureRandom();

    public AuthService(
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            PasswordService passwordService,
            JwtService jwtService,
            AuthProperties properties,
            AuthTenantScope tenantScope,
            LoginProfile loginProfile) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.passwordService = passwordService;
        this.jwtService = jwtService;
        this.properties = properties;
        this.tenantScope = tenantScope;
        this.loginProfile = loginProfile;
    }

    // -------------------------------------------------------------------------
    //  Login
    // -------------------------------------------------------------------------

    /**
     * Authenticates a user and issues the token pair.
     *
     * <p><strong>THE ORDER OF THE CHECKS IS THE SECURITY PROPERTY.</strong>
     *
     * <ol>
     *   <li><strong>The user exists.</strong> If not, fail — but on a DUMMY hash, so the
     *       response time is indistinguishable from a wrong password.</li>
     *   <li><strong>The account is not deactivated.</strong> A deactivated user's outstanding
     *       tokens stop working (the JWT filter checks the status), and a deactivated user
     *       must not be able to log in and get new ones.</li>
     *   <li><strong>The account is not locked.</strong> Checked BEFORE the password, so a
     *       locked account does not get a free password oracle — otherwise the endpoint
     *       would accept 5 guesses per 15-minute window against every account, and the
     *       attacker's cost per guess would be an Argon2id hash.</li>
     *   <li><strong>The password is correct.</strong> And this is the only check whose
     *       failure is visible in a counter.</li>
     * </ol>
     *
     * @param request the login request
     * @return the token pair
     */
    @Transactional
    public LoginResponse login(LoginRequest request) {
        Instant now = Instant.now();

        Optional<User> found = resolveUserForLogin(request);

        if (found.isEmpty()) {
            // The password service verifies against a DUMMY hash when the stored hash is
            // null, so this path costs the same as a wrong password and the response time
            // is not an enumeration oracle.
            passwordService.verify(request.password(), null);
            log.info("Login attempt for an address that does not exist at a tenant");
            throw new AuthExceptions.InvalidCredentials();
        }

        User user = found.get();

        if (!"ACTIVE".equals(user.status())) {
            log.info("Login attempt for a DEACTIVATED user {}", user.id());
            throw new AuthExceptions.InvalidCredentials();
        }

        // The lockout is checked BEFORE the password is verified, so a locked account is
        // not a password oracle.
        if (user.isLockedAt(now)) {
            log.info("Login attempt for a LOCKED user {}", user.id());
            throw new AuthExceptions.InvalidCredentials();
        }

        // THE TENANT-SCOPED HALF OF THE LOGIN.
        //
        // Everything from here on writes to or reads from tenant-scoped tables, and every
        // one of those tables has the canonical RLS policy with a WITH CHECK clause. So the
        // tenant has to be established on the connection BEFORE the first write — and the
        // write that fails without it is the refresh-token INSERT.
        //
        // The lookup above did not need it: that goes through a SECURITY DEFINER function
        // precisely so it can run before the tenant exists, because the thing it looks up
        // is what carries the tenant.
        return tenantScope.inScope(user.clientId(), () -> {
            if (!passwordService.verify(request.password(), user.passwordHash())) {
                // THE COUNTER MUST SURVIVE THE FAILURE.
                //
                // A failed login is recorded and then the request FAILS. If the increment
                // were inside the same transaction as the failure, the transaction would
                // roll back and the increment would be discarded — so the counter would
                // stay at zero after every failed attempt and the account would NEVER
                // LOCK.
                //
                // That is not a theoretical concern: it is the measured behaviour before
                // this was written. The lockout is the platform's answer to credential
                // stuffing, and it was silently not working.
                //
                // So the counter is written in its own committing scope, and only then is
                // the failure raised.
                tenantScope.inScopeCommitting(user.clientId(), () -> {
                    recordFailedLogin(user, now);
                    return null;
                });

                // The log says WHICH check failed. The caller does not.
                log.info("Login attempt for user {} with a wrong password", user.id());
                throw new AuthExceptions.InvalidCredentials();
            }

            // A successful login clears the counters. A user who mistyped their password
            // three times and then got it right should not be one mistake away from a
            // lockout.
            clearFailedLogins(user.id());

            List<String> roles = readRoles(user.clientId(), user.id());

            String accessToken = jwtService.issueAccessToken(user.id(), user.email(), roles,
                    user.clientId(), user.tokenVersion(), user.mustChangePassword(), now);
            String refreshToken = issueRefreshToken(user.clientId(), user.id(), now);

            recordSuccessfulLogin(user.id(), now);

            LoginResponse issued = new LoginResponse(accessToken, refreshToken,
                    user.mustChangePassword(), jwtService.accessTokenTtlSeconds(), roles,
                    user.email());

            // THE HEADER'S FACTS ARE ADDED TO THE RESPONSE, AND A FAILURE TO READ THEM
            // IS NOT A FAILED SIGN-IN.
            //
            // The sign-in has already succeeded by this point: the password was verified,
            // the token was issued and the refresh token was written. The bank's name and
            // the branch's name are a convenience on top of that — and a convenience must
            // not be able to turn a working sign-in into a 500. The console asks for them
            // again from the current-user endpoint anyway, so a missing name here costs
            // nothing but a moment of the header's own loading state.
            return withHeaderFacts(issued, user.clientId(), user.id(), roles);
        });
    }

    /**
     * Adds the header's facts to a login response.
     *
     * @param response the response as it stands
     * @param clientId the tenant
     * @param userId   the staff member
     * @param roles    the roles they hold
     * @return the response, with the facts added when they could be read
     */
    private LoginResponse withHeaderFacts(LoginResponse response, UUID clientId, UUID userId,
            List<String> roles) {

        try {
            LoginProfile.Profile profile = loginProfile.profileOf(clientId, userId, roles);

            return new LoginResponse(
                    response.accessToken(),
                    response.refreshToken(),
                    response.mustChangePassword(),
                    response.expiresInSeconds(),
                    response.roles(),
                    response.email(),
                    roleLabel(roles),
                    profile.bankName(),
                    profile.branchCode(),
                    profile.branchName());
        } catch (RuntimeException exception) {
            // THE LOG SAYS WHAT FAILED; THE CALLER SEES A SIGN-IN THAT WORKED.
            //
            // The sign-in itself is sound — the password was verified and the token was
            // issued. Failing the whole request because the header's decoration could not
            // be read would take away a working session over a convenience.
            log.warn("The sign-in succeeded but the dashboard header's facts could not be "
                    + "read for the staff member {} of tenant {}", userId, clientId);
            return response;
        }
    }

    /**
     * The friendly name of the first role the person holds.
     *
     * <p><strong>THE FIRST ROLE, AND NOT ALL OF THEM.</strong> The header draws one badge.
     * A person who holds two roles is rare — the platform's own rule is one role per
     * schema — and showing two badges would be a wider claim than the platform makes
     * anywhere else.
     *
     * @param roles the roles they hold
     * @return the friendly name, or null when they hold no role the platform knows
     */
    private String roleLabel(List<String> roles) {
        if (roles == null || roles.isEmpty()) {
            return null;
        }

        try {
            return UserRole.valueOf(roles.get(0)).label();
        } catch (IllegalArgumentException unknown) {
            // A role the platform does not know is still a role. The raw code is a truer
            // answer than nothing — and the code is what the platform's own list shows.
            return roles.get(0);
        }
    }

    /**
     * Resolves the user a login request is for.
     *
     * <p><strong>TWO PATHS, ONE OUTCOME.</strong> When the request names a tenant, the
     * exact-tenant lookup runs — the path V7 built. When it does not, the email is resolved
     * against the live tenants.
     *
     * <p><strong>THE AMBIGUOUS CASE IS REFUSED, NOT RESOLVED.</strong> The email lookup
     * returns at most two rows. Two rows means the address exists at more than one live
     * tenant, and the platform does not know which one the caller meant. Picking one would
     * be a cross-tenant authentication bug: alice at bank A would authenticate as alice at
     * bank B, and the session would carry the wrong tenant.
     *
     * <p>So the login fails — with the SAME generic error as an unknown address and a
     * wrong password. The distinction is in the log, never in the response: a message
     * saying "this email exists at several banks" would tell an attacker that the address
     * is real, which the generic error does not.
     *
     * @param request the login request
     * @return the user, or empty when the address is unknown or ambiguous
     */
    private Optional<User> resolveUserForLogin(LoginRequest request) {
        if (request.clientId() != null) {
            return readUserForLogin(request.clientId(), request.email());
        }

        List<User> rows = readUsersForLoginByEmail(request.email());

        if (rows.isEmpty()) {
            return Optional.empty();
        }

        if (rows.size() > 1) {
            // The log says WHICH check failed. The caller does not.
            log.warn("Login refused: the address exists at more than one live tenant");
            return Optional.empty();
        }

        return Optional.of(rows.get(0));
    }

    // -------------------------------------------------------------------------
    //  Refresh
    // -------------------------------------------------------------------------

    /**
     * Exchanges a refresh token for a new pair.
     *
     * <p><strong>THE REFRESH TOKEN IS ROTATED, AND THE OLD ONE IS REVOKED IN THE SAME
     * TRANSACTION.</strong> That is the theft-detection property: a stolen token used twice
     * finds a row that is already revoked, and the whole family goes with it.
     *
     * <p><strong>THE TOKEN VERSION IS CHECKED HERE, AND IT MUST BE.</strong> A refresh token
     * lives for seven days and an access token for fifteen minutes. If the refresh path did
     * not check the version, a password change would leave the user holding a working
     * refresh token for a week — and the very next refresh would mint a fresh access token
     * at the NEW version, so the token-version mechanism would protect nothing at all.
     *
     * @param request the refresh request
     * @return the new pair
     */
    @Transactional
    public TokenResponse refresh(AuthRequests.Refresh request) {
        Instant now = Instant.now();

        String hash = hashToken(request.refreshToken());

        List<RefreshToken> rows = authJdbcTemplate.query(REFRESH_LOOKUP_SQL,
                (resultSet, rowNum) -> new RefreshToken(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getObject("user_id", UUID.class),
                        resultSet.getString("token_hash"),
                        toInstant(resultSet.getTimestamp("expires_at")),
                        toInstant(resultSet.getTimestamp("revoked_at")),
                        toInstant(resultSet.getTimestamp("created_at"))),
                hash);

        if (rows.isEmpty()) {
            log.info("Refresh with an unknown token");
            throw new AuthExceptions.InvalidCredentials();
        }

        RefreshToken token = rows.get(0);

        if (!token.isUsableAt(now)) {
            // A REVOKED token that is presented again is the theft signal. The whole family
            // goes, because one of them is in someone else's hands.
            if (token.revokedAt() != null) {
                // THE FAMILY SWEEP MUST SURVIVE THE FAILURE.
                //
                // Two things are wrong if it does not, and both were measured:
                //
                //   1. The sweep is a WRITE to a tenant-scoped table, so it needs the
                //      tenant — and at this point the tenant is known (it came from the
                //      token row), so it goes through the scope like every other write.
                //   2. The sweep must COMMIT even though the request then FAILS. The
                //      request fails with InvalidCredentials, and a sweep rolled back with
                //      it would leave the attacker's copy of the token usable — which is
                //      the exact thing the sweep exists to prevent.
                //
                // Before this was written, the presented token was refused (so the test
                // "a revoked token is refused" passed) but the NEW token still worked
                // (so the family sweep did nothing). The theft-detection property was
                // half-present: the signal was detected and then discarded.
                tenantScope.inScopeCommitting(token.clientId(), () -> {
                    revokeTokenFamily(token.userId(), token.clientId(), now);
                    return null;
                });

                log.info("Refresh with a REVOKED token for user {}; the family was revoked",
                        token.userId());
            } else {
                log.info("Refresh with an EXPIRED token for user {}", token.userId());
            }
            throw new AuthExceptions.InvalidCredentials();
        }

        // The stored user, so the token version can be checked. This lookup goes through
        // the SECURITY DEFINER function for the same reason the login lookup does.
        Optional<User> found = readUserById(token.userId(), token.clientId());
        if (found.isEmpty()) {
            log.info("Refresh for a user that does not exist {}", token.userId());
            throw new AuthExceptions.InvalidCredentials();
        }

        User user = found.get();

        if (!"ACTIVE".equals(user.status())) {
            log.info("Refresh for a DEACTIVATED user {}", user.id());
            throw new AuthExceptions.InvalidCredentials();
        }

        // THE TOKEN VERSION, and where the "password changed" signal comes from.
        //
        // The `auth.refresh_tokens` table has NO token_version column, and it does not
        // need one: `changePassword` revokes EVERY outstanding refresh token for the user
        // in the same transaction that bumps the version. So a refresh token that is still
        // usable is, by construction, one issued AFTER the last password change — and the
        // `revoked_at` sweep is what says so.
        //
        // The token version is still read here, because it is what the NEW access token is
        // minted at. Minting at a stale version would produce a token the JWT filter
        // refuses immediately — the filter compares the claim against the stored user.
        //
        // So the two mechanisms are complementary, not redundant:
        //   * the ACCESS token's version claim  -- checked by the JWT filter, on every
        //     request, and it is what makes a password change take effect IMMEDIATELY for
        //     tokens already in a browser.
        //   * the REFRESH token's revocation   -- checked here, and it is what makes a
        //     password change take effect for the seven-day session.

        // THE TENANT SCOPE, AND WHY IT OPENS HERE.
        //
        // The lookup above went through a SECURITY DEFINER function, so it ran without a
        // tenant — which is the whole point of the function, because the token row IS what
        // carries the tenant. Now that the row has been read, the tenant is known, and
        // everything from here on is ordinary tenant-scoped work: the rotation, the role
        // read, and the new token's INSERT.
        //
        // Without this scope the INSERT fails with "new row violates row-level security
        // policy", because the policy's WITH CHECK clause refuses a row whose client_id
        // does not match the session's tenant — and the session's tenant is unset.
        return tenantScope.inScope(token.clientId(), () -> {
            // Rotate. The presented token is revoked and a new one issued, in this
            // transaction, so a crash between the two cannot leave both live.
            revokeToken(token.id(), now);

            List<String> roles = readRoles(user.clientId(), user.id());
            String accessToken = jwtService.issueAccessToken(user.id(), user.email(), roles,
                    user.clientId(), user.tokenVersion(), user.mustChangePassword(), now);
            String refreshed = issueRefreshToken(user.clientId(), user.id(), now);

            return new TokenResponse(accessToken, refreshed, jwtService.accessTokenTtlSeconds(),
                    roles);
        });
    }

    // -------------------------------------------------------------------------
    //  Logout
    // -------------------------------------------------------------------------

    /**
     * Revokes a refresh token.
     *
     * <p><strong>LOGOUT IS IDEMPOTENT AND NEVER FAILS.</strong> Logging out twice succeeds
     * twice, and logging out with a token nobody has succeeds as well. A logout that
     * returned an error would be telling the caller whether the token existed — and a
     * client that retries a failed logout would be left holding a live token it believes
     * it destroyed.
     *
     * @param request the logout request
     */
    @Transactional
    public void logout(AuthRequests.Logout request) {
        Instant now = Instant.now();
        String hash = hashToken(request.refreshToken());

        // The logout is a WRITE to a tenant-scoped table, so it needs the tenant — and the
        // tenant comes from the token row. So the row is resolved first, and the write
        // happens inside the scope.
        //
        // BUT THE LOGOUT MUST NEVER FAIL, EVEN FOR A TOKEN NOBODY HAS. That is the whole
        // contract: a logout that returned an error would tell the caller whether the token
        // existed, and a client that retried a failed logout would be left holding a live
        // token it believes it destroyed.
        //
        // So when the token is unknown, the method returns without touching anything. There
        // is no tenant to scope to and no row to revoke, and the caller cannot tell the
        // difference — which is the point.
        List<RefreshToken> rows = authJdbcTemplate.query(REFRESH_LOOKUP_SQL,
                (resultSet, rowNum) -> new RefreshToken(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getObject("user_id", UUID.class),
                        resultSet.getString("token_hash"),
                        toInstant(resultSet.getTimestamp("expires_at")),
                        toInstant(resultSet.getTimestamp("revoked_at")),
                        toInstant(resultSet.getTimestamp("created_at"))),
                hash);

        if (rows.isEmpty()) {
            log.info("Logout processed for a token nobody has");
            return;
        }

        RefreshToken token = rows.get(0);

        tenantScope.inScope(token.clientId(), () -> {
            authJdbcTemplate.update("""
                    UPDATE auth.refresh_tokens
                    SET revoked_at = ?
                    WHERE token_hash = ? AND revoked_at IS NULL
                    """, java.sql.Timestamp.from(now), hash);
            return null;
        });

        log.info("Logout processed");
    }

    // -------------------------------------------------------------------------
    //  Change password
    // -------------------------------------------------------------------------

    /**
     * Changes a user's password.
     *
     * <p><strong>THE TOKEN VERSION IS INCREMENTED, AND THAT IS THE WHOLE POINT.</strong> The
     * JWT filter (task 4.6) checks the token's {@code tokenVersion} claim against the stored
     * user. Bumping the stored version invalidates every outstanding access token
     * immediately — not when they expire, but now.
     *
     * <p>Every outstanding REFRESH token is revoked at the same time, for the same reason.
     * A refresh token is a seven-day credential, and leaving it alive would leave the
     * attacker's way back in open.
     *
     * @param userId      the user changing their password
     * @param clientId    the tenant
     * @param request     the change request
     */
    @Transactional
    public void changePassword(UUID userId, UUID clientId, AuthRequests.ChangePassword request) {
        Instant now = Instant.now();

        Optional<User> found = readUserById(userId, clientId);
        if (found.isEmpty()) {
            throw new AuthExceptions.InvalidCredentials();
        }

        User user = found.get();

        // The CURRENT password is required. The endpoint is already authenticated by the
        // access token, but requiring the current password as well means a stolen access
        // token is not enough to take the account over permanently.
        if (!passwordService.verify(request.currentPassword(), user.passwordHash())) {
            log.info("Password change for user {} with a wrong current password", userId);
            // ITS OWN EXCEPTION, AND NOT InvalidCredentials.
            //
            // <p><strong>WHY THIS IS NOT THE LOGIN'S INDISTINGUISHABLE 401.</strong> The
            // rule that makes every login failure one indistinguishable answer is that the
            // caller must not learn whether an ADDRESS exists. Here the caller already
            // proved who they are — they hold a valid access token for a real account — so
            // "your current password is wrong" discloses nothing they did not already know:
            // they know their own address exists, and they know the string they typed does
            // not match it.
            //
            // <p>And the two failures need different remedies. A revoked token means "sign
            // in again"; a wrong current password means "type your old password again".
            throw new AuthExceptions.WrongCurrentPassword();
        }

        String violation = passwordService.policyViolation(request.newPassword());
        if (violation != null) {
            throw new AuthExceptions.WeakPassword(violation);
        }

        // THE CONFIRMATION IS CHECKED HERE AND NOT ONLY ON THE FORM.
        //
        // <p>The form compares the two fields before it submits, because a person who
        // mistyped their new password should be told at the FIELD rather than after a
        // round trip. But the form is the CLIENT, and a client is not the security
        // boundary — the request can arrive from anywhere, and a caller who sends a
        // mismatched pair has said two different things about the password they want.
        //
        // <p><strong>AND THE COMPARISON IS CONSTANT-TIME.</strong> String.equals stops at
        // the first differing character, so how long it takes says WHERE the difference
        // was. MessageDigest.isEqual does not, and it is used here so the refusal does not
        // become an oracle for the secret one character at a time.
        if (!MessageDigest.isEqual(
                request.newPassword().getBytes(StandardCharsets.UTF_8),
                request.confirmPassword().getBytes(StandardCharsets.UTF_8))) {
            log.info("Password change for user {} refused: the new password and its "
                    + "confirmation did not match", userId);
            throw new AuthExceptions.PasswordConfirmationMismatch();
        }

        String newHash = passwordService.hash(request.newPassword());

        // THE TENANT SCOPE. Both writes below are to tenant-scoped tables with a WITH
        // CHECK clause, so without the tenant the UPDATE on auth.users would fail with
        // "new row violates row-level security policy" — the same failure the refresh
        // token's INSERT hit on the login path.
        //
        // The tenant is a PARAMETER here, not something discovered: the caller already
        // holds an access token whose clientId claim is the tenant, and the endpoint
        // rejects a mismatch before it gets here.
        tenantScope.inScope(clientId, () -> {
            // The version bump and the flag clear happen in ONE statement, so a password
            // change can never leave the user with a new password and the old "must
            // change" flag.
            authJdbcTemplate.update("""
                    UPDATE auth.users
                    SET password_hash = ?,
                        must_change_password = false,
                        token_version = token_version + 1,
                        updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """, newHash, java.sql.Timestamp.from(now), userId, clientId);

            revokeTokenFamily(userId, clientId, now);
            return null;
        });

        log.info("Password changed for user {}; every outstanding token was invalidated",
                userId);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Reads the user for a login attempt.
     *
     * @param clientId the tenant
     * @param email    the address
     * @return the user, or empty
     */
    private Optional<User> readUserForLogin(UUID clientId, String email) {
        List<User> rows = authJdbcTemplate.query(LOGIN_LOOKUP_SQL,
                (resultSet, rowNum) -> new User(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("email"),
                        resultSet.getString("password_hash"),
                        resultSet.getBoolean("must_change_password"),
                        resultSet.getString("status"),
                        resultSet.getInt("failed_login_count"),
                        toInstant(resultSet.getTimestamp("locked_until")),
                        resultSet.getInt("token_version"),
                        null),
                clientId, email);

        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * Reads the users an email address resolves to, across the live tenants.
     *
     * <p><strong>ZERO, ONE, OR TWO ROWS — NEVER MORE.</strong> The function limits itself to
     * two, because two is enough to detect the ambiguous case and anything more would be
     * a wider blast radius than the check needs. The caller treats a second row as "the
     * email is ambiguous" and refuses the login.
     *
     * <p>The rows this returns are already filtered to {@code status = 'ACTIVE'} and to
     * tenants that still exist, by the function itself.
     *
     * @param email the address
     * @return the users the address resolves to — empty, one, or two
     */
    private List<User> readUsersForLoginByEmail(String email) {
        return authJdbcTemplate.query(LOGIN_LOOKUP_BY_EMAIL_SQL,
                (resultSet, rowNum) -> new User(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("email"),
                        resultSet.getString("password_hash"),
                        resultSet.getBoolean("must_change_password"),
                        resultSet.getString("status"),
                        resultSet.getInt("failed_login_count"),
                        toInstant(resultSet.getTimestamp("locked_until")),
                        resultSet.getInt("token_version"),
                        null),
                email);
    }

    /**
     * Whether a user holds the PLATFORM_ADMIN role.
     *
     * <p><strong>THE CHECK IS CROSS-TENANT, AND THE READ IS A DISCOVERY FUNCTION.</strong> A
     * platform admin manages every tenant, so the check cannot be tenant-scoped — and
     * {@code auth.user_roles} carries FORCE ROW LEVEL SECURITY, so a cross-tenant read
     * returns nothing, silently.
     *
     * <p>So the read goes through {@code auth.resolve_platform_admin_ids()}, which returns
     * IDS and never rows — the same discipline the worker's discovery functions use. The
     * question is binary: is the caller's id in that set?
     *
     * <p><strong>WHY THIS IS NOT THE TOKEN'S ROLES.</strong> The access token carries the
     * user's roles, but a token's roles are a snapshot from the moment it was issued, and a
     * role can be revoked after that. This check reads the STORED rows.
     *
     * @param userId the user
     * @return true if the user is an active platform admin
     */
    public boolean isPlatformAdmin(UUID userId) {
        if (userId == null) {
            return false;
        }

        List<UUID> ids = authJdbcTemplate.query(PLATFORM_ADMIN_IDS_SQL,
                (resultSet, rowNum) -> resultSet.getObject("user_id", UUID.class));

        return ids.contains(userId);
    }

    /**
     * Reads a user by id, at a tenant.
     *
     * <p>Used by the refresh and change-password paths, where the tenant is already known.
     * It goes through a SECURITY DEFINER function for the same reason the login lookup
     * does — the function returns exactly the columns these paths need, and it is the one
     * place that knows how to read a user without a tenant setting.
     *
     * @param userId   the user
     * @param clientId the tenant
     * @return the user, or empty
     */
    private Optional<User> readUserById(UUID userId, UUID clientId) {
        List<User> rows = authJdbcTemplate.query("""
                SELECT id, client_id, email, password_hash, must_change_password,
                       status, failed_login_count, locked_until, token_version
                FROM auth.resolve_user_by_id(?, ?)
                """,
                (resultSet, rowNum) -> new User(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getString("email"),
                        resultSet.getString("password_hash"),
                        resultSet.getBoolean("must_change_password"),
                        resultSet.getString("status"),
                        resultSet.getInt("failed_login_count"),
                        toInstant(resultSet.getTimestamp("locked_until")),
                        resultSet.getInt("token_version"),
                        null),
                userId, clientId);

        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    /**
     * The roles a user holds, read from the DATABASE.
     *
     * <p><strong>THIS IS THE AUTHORISATION READ, AND IT IS NOT THE TOKEN'S ROLES.</strong>
     * The access token carries the user's roles so the dashboard can render its navigation
     * without a second round trip — but a token's roles are a snapshot from the moment it
     * was issued, and a role can be granted or revoked after that. A permission check that
     * read the token would keep honouring a revoked role until the token expired, and would
     * refuse a newly-granted role until it did.
     *
     * <p>So the standing checks read the STORED rows. The javadoc on the private
     * {@link #readRoles} says the same thing from the other side: *"authorisation is
     * checked against the stored roles on the request that needs them."* This method is
     * that read, made public for the callers outside this module that need it.
     *
     * <p><strong>THE READ IS TENANT-SCOPED, BECAUSE THE TABLE IS RLS-PROTECTED.</strong>
     * {@code auth.user_roles} carries {@code FORCE ROW LEVEL SECURITY}, so a read with no
     * tenant set sees no rows. The scope is set for the duration of the read and cleared
     * after it, exactly as every other tenant-scoped read in this module.
     *
     * <p><strong>THE ROLE CODES ARE THE STORED STRINGS, NOT THE ENUM.</strong> The column's
     * CHECK constraint admits exactly the four values {@link UserRole} names, so the string
     * and the constant are the same set. Returning the string keeps this method free of
     * any decision about which of the four a caller cares about.
     *
     * @param clientId the tenant
     * @param userId   the user
     * @return the role codes, in no particular order — empty when the user holds none
     */
    public List<String> rolesOf(UUID clientId, UUID userId) {
        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (userId == null) {
            throw new IllegalArgumentException("userId must not be null");
        }

        return tenantScope.inScope(clientId, () -> readRoles(clientId, userId));
    }

    /**
     * Reads the user's roles.
     *
     * <p>The roles are on the access token, so the dashboard can render its navigation
     * without a second round trip. They are NOT an authorisation input on the login path —
     * authorisation is checked against the stored roles on the request that needs them.
     *
     * @param clientId the tenant
     * @param userId   the user
     * @return the role codes
     */
    private List<String> readRoles(UUID clientId, UUID userId) {
        List<String> roles = authJdbcTemplate.query("""
                SELECT role FROM auth.user_roles WHERE client_id = ? AND user_id = ?
                """,
                (resultSet, rowNum) -> resultSet.getString("role"),
                clientId, userId);

        return roles.isEmpty() ? List.of() : roles;
    }

    // -------------------------------------------------------------------------
    //  Issuing a session for a user who already exists
    // -------------------------------------------------------------------------

    /**
     * Issues the token pair for a user who has just been created, or whose password has just
     * been set.
     *
     * <p><strong>WHY THIS EXISTS, AND WHY IT IS NOT A SECOND LOGIN.</strong> The invitation
     * flow creates a user and, before this method existed, returned nothing — so the person
     * who had just accepted their invitation was left with an account and no way into it.
     * They had to go and type their email and the password they had just chosen into the
     * login form. That works, and it is a needless extra step, but the real problem is that
     * it is a step where the flow can BREAK: the accept-invite response cannot say who the
     * new user is, so the client cannot route them, and the user has to know which of the
     * three consoles to ask for.
     *
     * <p>So the acceptance returns the session directly, and the invitee lands in the console
     * their role opens — the same map the login page uses.
     *
     * <p><strong>THE TENANT SCOPE IS ESTABLISHED HERE, NOT INHERITED.</strong> The refresh
     * token's INSERT is to a tenant-scoped table with a WITH CHECK clause, so it fails
     * without the tenant — and the caller of this method has not opened a scope, because the
     * acceptance's own transaction has already committed by the time the session is issued.
     * This method opens its own.
     *
     * <p><strong>THE PASSWORD IS NOT RE-VERIFIED HERE.</strong> The caller has already
     * verified it — either the invitee chose it moments ago, or they are already signed in
     * and changing it. Re-verifying would mean a second Argon2id hash of a password the
     * server has just hashed, for no gain.
     *
     * @param clientId the tenant
     * @param userId   the user
     * @param email    the address, which the token carries as its subject
     * @param roles    the roles to put on the token
     * @return the token pair
     */
    @Transactional
    public LoginResponse issueSession(UUID clientId, UUID userId, String email,
            List<String> roles) {
        Instant now = Instant.now();

        return tenantScope.inScope(clientId, () -> {
            String accessToken = jwtService.issueAccessToken(userId, email, roles,
                    clientId, 0, false, now);
            String refreshToken = issueRefreshToken(clientId, userId, now);

            return new LoginResponse(accessToken, refreshToken, false,
                    jwtService.accessTokenTtlSeconds(), roles, email);
        });
    }

    /**
     * Records a failed login, and locks the account when the threshold is reached.
     *
     * <p><strong>THE LOCKOUT IS TIME-BASED, AND THE ROW CARRIES THE MOMENT.</strong> The
     * lock expires on its own: a lock that had to be cleared by a sweep job would still be
     * in force for as long as the job was not running, and a lock that needed an operator
     * would turn a mistyped password into a support ticket.
     */
    private void recordFailedLogin(User user, Instant now) {
        int attempts = user.failedLoginCount() + 1;

        if (attempts >= properties.getMaxFailedLogins()) {
            Instant lockedUntil = now.plus(properties.getLockoutDuration());
            authJdbcTemplate.update("""
                    UPDATE auth.users
                    SET failed_login_count = ?, locked_until = ?, updated_at = ?
                    WHERE id = ? AND client_id = ?
                    """, attempts, java.sql.Timestamp.from(lockedUntil),
                    java.sql.Timestamp.from(now), user.id(), user.clientId());
            log.info("User {} locked until {} after {} failed logins",
                    user.id(), lockedUntil, attempts);
            return;
        }

        authJdbcTemplate.update("""
                UPDATE auth.users
                SET failed_login_count = ?, updated_at = ?
                WHERE id = ? AND client_id = ?
                """, attempts, java.sql.Timestamp.from(now), user.id(), user.clientId());
    }

    /**
     * Clears the failed-login counters after a successful login.
     */
    private void clearFailedLogins(UUID userId) {
        authJdbcTemplate.update("""
                UPDATE auth.users
                SET failed_login_count = 0, locked_until = NULL, updated_at = ?
                WHERE id = ?
                """, java.sql.Timestamp.from(Instant.now()), userId);
    }

    /**
     * Records the successful login.
     */
    private void recordSuccessfulLogin(UUID userId, Instant now) {
        authJdbcTemplate.update("""
                UPDATE auth.users SET last_login_at = ? WHERE id = ?
                """, java.sql.Timestamp.from(now), userId);
    }

    /**
     * Issues a refresh token and stores its hash.
     *
     * @param clientId the tenant
     * @param userId   the user
     * @param now      the moment of issue
     * @return the PLAINTEXT token — the only time it exists outside the caller's hands
     */
    private String issueRefreshToken(UUID clientId, UUID userId, Instant now) {
        String plaintext = generateToken();
        authJdbcTemplate.update("""
                INSERT INTO auth.refresh_tokens
                    (client_id, user_id, token_hash, expires_at, created_at)
                VALUES (?, ?, ?, ?, ?)
                """,
                clientId, userId, hashToken(plaintext),
                java.sql.Timestamp.from(now.plus(properties.getRefreshTokenTtl())),
                java.sql.Timestamp.from(now));

        return plaintext;
    }

    /**
     * Revokes one refresh token.
     */
    private void revokeToken(UUID tokenId, Instant now) {
        authJdbcTemplate.update("""
                UPDATE auth.refresh_tokens SET revoked_at = ?
                WHERE id = ? AND revoked_at IS NULL
                """, java.sql.Timestamp.from(now), tokenId);
    }

    /**
     * Revokes every outstanding refresh token for a user.
     *
     * <p>Called on a password change and on a detected token reuse.
     */
    private void revokeTokenFamily(UUID userId, UUID clientId, Instant now) {
        authJdbcTemplate.update("""
                UPDATE auth.refresh_tokens SET revoked_at = ?
                WHERE user_id = ? AND client_id = ? AND revoked_at IS NULL
                """, java.sql.Timestamp.from(now), userId, clientId);
    }

    /**
     * Generates a high-entropy random token.
     *
     * <p>256 bits from {@link SecureRandom}, URL-safe Base64. The randomness matters: this
     * token IS the credential, so its security is entirely the entropy of its generation.
     *
     * @return the plaintext token
     */
    static String generateToken() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * The SHA-256 of a token, hex-encoded.
     *
     * <p><strong>THE SAME ENCODING AS THE API KEY HASH.</strong> The API key resolver
     * already hashes keys this way, and the two must agree — a key hashed one way and
     * looked up another way does not exist.
     *
     * @param token the plaintext token
     * @return the lowercase hex SHA-256
     */
    static String hashToken(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException exception) {
            // SHA-256 is required of every Java platform by the specification. If it is
            // missing, the JVM is broken, and failing loudly is the only honest response.
            throw new IllegalStateException(
                    "SHA-256 is not available in this JVM. Every Java platform must provide it.",
                    exception);
        }
    }

    private static java.time.Instant toInstant(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
