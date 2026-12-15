package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.model.AuthRequests;
import com.ekyc.api.auth.model.LoginRequest;
import com.ekyc.api.auth.model.LoginResponse;
import com.ekyc.api.auth.model.TokenResponse;
import com.ekyc.api.auth.model.User;
import com.ekyc.api.gateway.JwtProperties;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The auth module's login and refresh logic.
 *
 * <p><strong>WHAT THIS TEST GUARDS — THE FOUR THINGS THAT MATTER.</strong>
 *
 * <ol>
 *   <li><strong>A wrong password is refused</strong>, and the failure increments the
 *       counter.</li>
 *   <li><strong>The lockout works</strong> — after N failures the account is locked, and a
 *       locked account is refused <em>before</em> the password is checked. That order is
 *       the security property: a locked account must not be a password oracle.</li>
 *   <li><strong>A successful login clears the counter.</strong> A user who mistyped three
 *       times and then got it right should not be one mistake away from a lockout.</li>
 *   <li><strong>The response carries no password hash.</strong> The spec says the login
 *       response must never return the hash or the user entity, and the reason is that a
 *       hash on the wire is a credential on the wire.</li>
 * </ol>
 *
 * <p>These are unit tests — the database is a mock. The proof that they work against a
 * REAL database is {@code AuthIT}, which is where the interesting failures live.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AuthServiceTest {

    private static final String PASSWORD = "a-long-enough-password";

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID USER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Mock
    private JdbcTemplate authJdbcTemplate;

    private AuthProperties properties;

    private PasswordService passwordService;

    private JwtService jwtService;

    private AuthService service;

    @BeforeEach
    void setUp() {
        properties = new AuthProperties();
        properties.setMaxFailedLogins(3);
        properties.setLockoutDuration(java.time.Duration.ofMinutes(15));

        passwordService = new PasswordService(properties);

        JwtProperties jwtProperties = new JwtProperties();
        jwtProperties.setSecret("a-test-signing-secret-that-is-long-enough-for-hs256");
        jwtService = new JwtService(jwtProperties);

        // THE REAL AuthTenantScope, WITH THE DATABASE AND ONLY THE DATABASE REPLACED.
        //
        // A mock of the scope itself would be simpler, but a mock of a scope that is
        // supposed to SET the tenant would be a mock that lets the test pass without the
        // tenant ever being established — which is exactly the defect this scope exists to
        // fix.
        //
        // So the real scope runs, and the transaction template is injected: it executes
        // the work without opening a connection. The set_config still happens and the
        // ThreadLocal is still managed, so the test asserts on real behaviour.
        //
        // The production constructor — the one that binds the transaction to the AUTH
        // pool — is exercised by AuthIT against a real database. That is the split: the
        // unit test proves the logic, the integration test proves the binding.
        AuthTenantScope tenantScope = new AuthTenantScope(authJdbcTemplate, gatewayProperties(),
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(
                            org.springframework.transaction.support.TransactionCallback<T> callback) {
                        // Runs the work without opening a connection. There is no database
                        // here, so there is nothing to begin, commit or roll back.
                        return callback.doInTransaction(null);
                    }
                });

        service = new AuthService(authJdbcTemplate, passwordService, jwtService, properties,
                tenantScope, noProfile());
    }

    /**
     * A profile that answers nothing.
     *
     * <p><strong>THIS TEST IS ABOUT AUTHENTICATION, AND THE PROFILE IS A DECORATION.</strong>
     * The header's facts — the bank's name and the branch's name — are read across a schema
     * boundary that has its own tests. Here they are simply absent, and the sign-in is
     * asserted exactly as it was before the profile existed.
     *
     * @return a profile that says nothing
     */
    private LoginProfile noProfile() {
        return (clientId, userId, roles) -> new LoginProfile.Profile(null, null, null);
    }

    /**
     * The gateway properties the scope needs for its environment label.
     */
    private com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return gatewayProperties;
    }

    /**
     * A user row, as the login lookup would return it.
     */
    private User user(int failedCount, Instant lockedUntil, boolean mustChange) {
        return new User(USER_ID, CLIENT_ID, "staff@example.com",
                passwordService.hash(PASSWORD), mustChange, "ACTIVE", failedCount, lockedUntil,
                0, null);
    }

    /**
     * Makes the login lookup return a user.
     *
     * <p><strong>THE STUB MATCHES THE VARARGS OVERLOAD, NOT THE SINGLE-ARGUMENT ONE.</strong>
     * {@code JdbcTemplate.query(String, RowMapper<T>, Object...)} and
     * {@code JdbcTemplate.query(String, RowMapper<T>)} are two different methods, and a stub
     * written against one does not answer the other. The login lookup passes TWO arguments
     * ({@code clientId}, {@code email}), so the stub has to accept two.
     */
    private void givenUser(User user) {
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(Object.class), any(Object.class)))
                .thenReturn(List.of(user));
    }

    /**
     * Makes the roles lookup return nothing.
     */
    private void givenNoRoles() {
        when(authJdbcTemplate.query(eq("""
                SELECT role FROM auth.user_roles WHERE client_id = ? AND user_id = ?
                """), any(org.springframework.jdbc.core.RowMapper.class), any(Object.class),
                any(Object.class)))
                .thenReturn(List.of());
    }

    @Test
    @DisplayName("a correct password returns a token pair")
    void aCorrectPasswordReturnsATokenPair() {
        givenUser(user(0, null, false));
        givenNoRoles();

        LoginResponse response = service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", PASSWORD));

        assertThat(response.accessToken()).isNotBlank();
        assertThat(response.refreshToken()).isNotBlank();
        assertThat(response.accessToken()).isNotEqualTo(response.refreshToken());
        assertThat(response.mustChangePassword()).isFalse();
        assertThat(response.expiresInSeconds()).isEqualTo(900);
    }

    @Test
    @DisplayName("a wrong password is refused")
    void aWrongPasswordIsRefused() {
        givenUser(user(0, null, false));

        assertThatThrownBy(() -> service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", "the-wrong-password")))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);
    }

    @Test
    @DisplayName("an unknown user is refused with the same failure as a wrong password")
    void anUnknownUserIsRefusedWithTheSameFailure() {
        // The two must be indistinguishable — a caller who can tell them apart has an
        // account enumeration oracle.
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(Object.class), any(Object.class)))
                .thenReturn(List.of());

        assertThatThrownBy(() -> service.login(
                new LoginRequest(CLIENT_ID, "nobody@example.com", PASSWORD)))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class)
                .hasMessage(AuthExceptions.InvalidCredentials.MESSAGE);
    }

    @Test
    @DisplayName("a wrong password increments the failed login counter")
    void aWrongPasswordIncrementsTheCounter() {
        givenUser(user(0, null, false));

        assertThatThrownBy(() -> service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", "the-wrong-password")))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);

        // The UPDATE carries the new count. The count is 1, because the user had 0.
        verify(authJdbcTemplate).update(anyString(), eq(1), any(java.sql.Timestamp.class),
                eq(USER_ID), eq(CLIENT_ID));
    }

    @Test
    @DisplayName("the account locks once the failure threshold is reached")
    void theAccountLocksAtTheThreshold() {
        // Two failures so far; the threshold is 3. This failure is the third.
        givenUser(user(2, null, false));

        assertThatThrownBy(() -> service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", "the-wrong-password")))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);

        // The UPDATE that locks carries the lockout moment, not just a count.
        verify(authJdbcTemplate).update(anyString(), eq(3), any(java.sql.Timestamp.class),
                any(java.sql.Timestamp.class), eq(USER_ID), eq(CLIENT_ID));
    }

    @Test
    @DisplayName("a locked account is refused BEFORE the password is checked")
    void aLockedAccountIsRefusedBeforeThePasswordIsChecked() {
        // A user with 0 failures but a lock in the future. The password here is WRONG —
        // and it must make no difference, because a locked account must not be a password
        // oracle. If the password were checked first, the endpoint would accept 5 guesses
        // per 15-minute window against every account, and the attacker's cost per guess
        // would be an Argon2id hash.
        Instant lockedUntil = Instant.now().plusSeconds(600);
        givenUser(user(0, lockedUntil, false));

        assertThatThrownBy(() -> service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", "the-wrong-password")))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);

        // No counter update — the attempt was refused before it was counted.
        verify(authJdbcTemplate, never()).update(anyString(), eq(1), any(java.sql.Timestamp.class),
                eq(USER_ID), eq(CLIENT_ID));
    }

    @Test
    @DisplayName("a lock that has expired does not lock the account")
    void anExpiredLockDoesNotLockTheAccount() {
        // The lock ended a minute ago. The account is usable again — the lockout is
        // TIME-BASED, so it expires on its own with no operator action.
        Instant expired = Instant.now().minusSeconds(60);
        givenUser(user(3, expired, false));
        givenNoRoles();

        LoginResponse response = service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", PASSWORD));

        assertThat(response.accessToken()).isNotBlank();
    }

    @Test
    @DisplayName("a successful login clears the failed counter")
    void aSuccessfulLoginClearsTheCounter() {
        givenUser(user(2, null, false));
        givenNoRoles();

        service.login(new LoginRequest(CLIENT_ID, "staff@example.com", PASSWORD));

        // The reset UPDATE sets the count to 0 and clears the lock.
        //
        // <strong>THE COUNT IS NOT A PARAMETER — IT IS IN THE SQL.</strong> The statement
        // is `SET failed_login_count = 0, locked_until = NULL`, so the 0 and the NULL are
        // part of the statement text, and the only arguments are the timestamp and the
        // user's id. Asserting on a `0` argument would assert on a call that is never
        // made — and it would pass if the SQL said something else entirely.
        verify(authJdbcTemplate).update(contains("failed_login_count = 0"),
                any(java.sql.Timestamp.class), eq(USER_ID));
    }

    @Test
    @DisplayName("a deactivated user is refused")
    void aDeactivatedUserIsRefused() {
        User deactivated = new User(USER_ID, CLIENT_ID, "staff@example.com",
                passwordService.hash(PASSWORD), false, "DEACTIVATED", 0, null, 0, null);
        givenUser(deactivated);

        assertThatThrownBy(() -> service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", PASSWORD)))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);
    }

    @Test
    @DisplayName("the login response carries no password hash")
    void theLoginResponseCarriesNoPasswordHash() {
        givenUser(user(0, null, false));
        givenNoRoles();

        LoginResponse response = service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", PASSWORD));

        // The spec says the response must never return the hash or the user entity. The
        // response is a dedicated DTO precisely so that it CANNOT.
        assertThat(response.toString()).doesNotContain("passwordHash");
        assertThat(response.toString()).doesNotContain("$argon2id$");
        assertThat(response.toString()).doesNotContain(passwordService.hash(PASSWORD));
    }

    @Test
    @DisplayName("a user who must change their password is told so")
    void aUserWhoMustChangeTheirPasswordIsToldSo() {
        givenUser(user(0, null, true));
        givenNoRoles();

        LoginResponse response = service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", PASSWORD));

        assertThat(response.mustChangePassword()).isTrue();
        // And the token carries it, so the backend filter can enforce it.
        assertThat(jwtService.parse(response.accessToken())
                .get(ForcedPasswordChangeFilter.CLAIM_MUST_CHANGE_PASSWORD)).isEqualTo(true);
    }

    @Test
    @DisplayName("the refresh token is stored hashed, never in plaintext")
    void theRefreshTokenIsStoredHashed() {
        givenUser(user(0, null, false));
        givenNoRoles();

        LoginResponse response = service.login(
                new LoginRequest(CLIENT_ID, "staff@example.com", PASSWORD));

        // The INSERT carries the hash. The hash of the presented token must equal it.
        String expectedHash = AuthService.hashToken(response.refreshToken());
        verify(authJdbcTemplate).update(anyString(), eq(CLIENT_ID), eq(USER_ID),
                eq(expectedHash), any(java.sql.Timestamp.class), any(java.sql.Timestamp.class));
    }

    @Test
    @DisplayName("the refresh token is high entropy and not guessable")
    void theRefreshTokenIsHighEntropy() {
        String first = AuthService.generateToken();
        String second = AuthService.generateToken();

        assertThat(first).isNotEqualTo(second);
        // 32 random bytes, base64url without padding: 43 characters.
        assertThat(first).hasSizeGreaterThanOrEqualTo(40);
        assertThat(first).doesNotContain("+").doesNotContain("/").doesNotContain("=");
    }

    @Test
    @DisplayName("the token hash is SHA-256, hex encoded, lowercase")
    void theTokenHashIsSha256HexEncoded() {
        // The SAME encoding as the API key hash. The two must agree — a token hashed one
        // way and looked up another way does not exist.
        String hash = AuthService.hashToken("some-token");

        assertThat(hash).hasSize(64);
        assertThat(hash).matches("^[0-9a-f]{64}$");
        assertThat(hash).isEqualTo(com.ekyc.api.gateway.ApiKeyResolver.hashKey("some-token"));
    }

    @Test
    @DisplayName("a refresh with an unknown token is refused")
    void aRefreshWithAnUnknownTokenIsRefused() {
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(Object.class)))
                .thenReturn(List.of());

        assertThatThrownBy(() -> service.refresh(new AuthRequests.Refresh("no-such-token")))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);
    }

    @Test
    @DisplayName("a refresh with a revoked token revokes the whole family")
    void aRefreshWithARevokedTokenRevokesTheFamily() {
        // A refresh token that is presented twice is the theft signal: one of them is in
        // somebody else's hands, so every token for that user goes.
        UUID tokenId = UUID.randomUUID();
        com.ekyc.api.auth.model.RefreshToken revoked = new com.ekyc.api.auth.model.RefreshToken(
                tokenId, CLIENT_ID, USER_ID, "a-hash",
                Instant.now().plusSeconds(3600), Instant.now().minusSeconds(60),
                Instant.now().minusSeconds(3600));

        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(Object.class)))
                .thenReturn(List.of(revoked));

        assertThatThrownBy(() -> service.refresh(new AuthRequests.Refresh("a-token")))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);

        // The family sweep ran.
        verify(authJdbcTemplate).update(anyString(), any(java.sql.Timestamp.class),
                eq(USER_ID), eq(CLIENT_ID));
    }

    @Test
    @DisplayName("logout never fails, even for a token nobody has")
    void logoutNeverFails() {
        // A logout that returned an error would tell the caller whether the token existed,
        // and a client that retried a failed logout would be left holding a live token it
        // believes it destroyed.
        service.logout(new AuthRequests.Logout("no-such-token"));
    }

    @Test
    @DisplayName("logout revokes the token it was given")
    void logoutRevokesTheToken() {
        // THE TOKEN MUST BE RESOLVED FIRST.
        //
        // The logout resolves the token row to learn WHICH TENANT it belongs to, and then
        // revokes it inside that tenant's scope. The lookup goes through the SECURITY
        // DEFINER function, so it answers even when the tenant is not set — which is
        // exactly why it can be the first thing the logout does.
        //
        // So the test has to stub the lookup. Without a stub the mock answers with an
        // empty list, the logout concludes that nobody has this token, and it returns
        // without revoking anything — which is correct behaviour, and not what this test
        // is testing.
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(Object.class)))
                .thenReturn(List.of(new com.ekyc.api.auth.model.RefreshToken(
                        UUID.randomUUID(), CLIENT_ID, USER_ID, AuthService.hashToken("a-token"),
                        Instant.now().plusSeconds(3600), null, Instant.now())));

        service.logout(new AuthRequests.Logout("a-token"));

        verify(authJdbcTemplate).update(anyString(), any(java.sql.Timestamp.class),
                eq(AuthService.hashToken("a-token")));
    }

    @Test
    @DisplayName("a password change with the wrong current password is refused")
    void aPasswordChangeWithTheWrongCurrentPasswordIsRefused() {
        givenUser(user(0, null, false));

        // THE REFUSAL HAS ITS OWN TYPE, AND NOT InvalidCredentials.
        //
        // <p><strong>WHY THIS IS NOT THE LOGIN'S INDISTINGUISHABLE 401.</strong> The rule
        // that makes every login failure one indistinguishable answer is that the caller
        // must not learn whether an ADDRESS exists. Here the caller already proved who
        // they are — they hold a valid access token for a real account — so "your current
        // password is wrong" discloses nothing they did not already know. And the two
        // failures need different remedies: a revoked token means "sign in again", a
        // wrong current password means "type your old password again".
        assertThatThrownBy(() -> service.changePassword(USER_ID, CLIENT_ID,
                new AuthRequests.ChangePassword("the-wrong-password", "a-new-long-password",
                        "a-new-long-password")))
                .isInstanceOf(AuthExceptions.WrongCurrentPassword.class);
    }

    @Test
    @DisplayName("a password change whose CONFIRMATION does not match is refused")
    void aPasswordChangeWithAMismatchedConfirmationIsRefused() {
        givenUser(user(0, null, false));

        assertThatThrownBy(() -> service.changePassword(USER_ID, CLIENT_ID,
                new AuthRequests.ChangePassword(PASSWORD, "a-new-long-password",
                        "a-different-password")))
                .isInstanceOf(AuthExceptions.PasswordConfirmationMismatch.class);
    }

    @Test
    @DisplayName("a password change with a weak new password is refused")
    void aPasswordChangeWithAWeakNewPasswordIsRefused() {
        givenUser(user(0, null, false));

        assertThatThrownBy(() -> service.changePassword(USER_ID, CLIENT_ID,
                new AuthRequests.ChangePassword(PASSWORD, "short", "short")))
                .isInstanceOf(AuthExceptions.WeakPassword.class);
    }

    @Test
    @DisplayName("a password change bumps the token version and clears the flag")
    void aPasswordChangeBumpsTheTokenVersion() {
        givenUser(user(0, null, true));

        service.changePassword(USER_ID, CLIENT_ID,
                new AuthRequests.ChangePassword(PASSWORD, "a-new-long-password",
                        "a-new-long-password"));

        // The UPDATE sets password_hash, must_change_password = false and
        // token_version = token_version + 1. The version bump is what invalidates every
        // outstanding access token IMMEDIATELY — not when they expire.
        //
        // <strong>THE FLAG AND THE VERSION BUMP ARE IN THE SQL, NOT IN THE ARGUMENTS.</strong>
        // The statement is `SET password_hash = ?, must_change_password = false,
        // token_version = token_version + 1`, so the arguments are the new hash, the
        // timestamp and the two ids. Asserting on a `false` argument would assert on a call
        // that is never made. The SQL is captured instead, so the assertion is on the
        // statement that actually runs.
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(authJdbcTemplate).update(sql.capture(), anyString(),
                any(java.sql.Timestamp.class), eq(USER_ID), eq(CLIENT_ID));

        assertThat(sql.getValue())
                .contains("must_change_password = false")
                .contains("token_version = token_version + 1");
    }

    @Test
    @DisplayName("a password change revokes every outstanding refresh token")
    void aPasswordChangeRevokesEveryRefreshToken() {
        givenUser(user(0, null, false));

        service.changePassword(USER_ID, CLIENT_ID,
                new AuthRequests.ChangePassword(PASSWORD, "a-new-long-password",
                        "a-new-long-password"));

        // A refresh token is a seven-day credential. Leaving it alive would leave the
        // attacker's way back in open, and would defeat the token-version mechanism
        // entirely — the next refresh would mint a fresh access token at the new version.
        verify(authJdbcTemplate).update(anyString(), any(java.sql.Timestamp.class),
                eq(USER_ID), eq(CLIENT_ID));
    }
}
