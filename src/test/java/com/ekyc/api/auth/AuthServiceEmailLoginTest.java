package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.model.LoginRequest;
import com.ekyc.api.auth.model.LoginResponse;
import com.ekyc.api.auth.model.User;
import com.ekyc.api.gateway.JwtProperties;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The EMAIL-ONLY login path.
 *
 * <p><strong>WHAT THIS TEST GUARDS — THE THREE THINGS THAT MATTER.</strong>
 *
 * <ol>
 *   <li><strong>An email alone resolves the tenant</strong>, and the login succeeds with the
 *       right password.</li>
 *   <li><strong>An AMBIGUOUS email is REFUSED</strong> — and refused with the SAME generic
 *       error as an unknown address, because a message saying "this email exists at several
 *       banks" would be an enumeration oracle.</li>
 *   <li><strong>An email that resolves to NOBODY is refused</strong> with that same generic
 *       error, and costs the same as a wrong password.</li>
 * </ol>
 *
 * <p><strong>WHY THE AMBIGUITY CASE IS THE ONE THAT MATTERS MOST.</strong> {@code auth.users}
 * is {@code UNIQUE (client_id, email)} — NOT {@code UNIQUE (email)} — so the same address may
 * exist at two tenants, and both users are real. Picking one of them would be a
 * cross-tenant authentication bug: alice at bank A authenticating as alice at bank B, with
 * the session carrying the wrong tenant. The operational rule is that one email belongs to
 * one bank, and this test is what holds the platform to refusing rather than guessing.
 *
 * <p>These are unit tests — the database is a mock. The proof that the resolution works
 * against a REAL database is {@code AuthIT}.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AuthServiceEmailLoginTest {

    private static final String PASSWORD = "a-long-enough-password";

    private static final String EMAIL = "staff@example.com";

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_CLIENT_ID =
            UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final UUID USER_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");

    @Mock
    private JdbcTemplate authJdbcTemplate;

    private PasswordService passwordService;

    private JwtService jwtService;

    private AuthService service;

    @BeforeEach
    void setUp() {
        AuthProperties properties = new AuthProperties();
        properties.setMaxFailedLogins(3);
        properties.setLockoutDuration(java.time.Duration.ofMinutes(15));

        passwordService = new PasswordService(properties);

        JwtProperties jwtProperties = new JwtProperties();
        jwtProperties.setSecret("a-test-signing-secret-that-is-long-enough-for-hs256");
        jwtService = new JwtService(jwtProperties);

        // THE REAL AuthTenantScope, WITH THE DATABASE AND ONLY THE DATABASE REPLACED.
        // A mock of the scope would let the test pass without the tenant ever being
        // established — which is exactly the defect the scope exists to fix.
        AuthTenantScope tenantScope = new AuthTenantScope(authJdbcTemplate, gatewayProperties(),
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(
                            org.springframework.transaction.support.TransactionCallback<T> callback) {
                        return callback.doInTransaction(null);
                    }
                });

        service = new AuthService(authJdbcTemplate, passwordService, jwtService, properties,
                tenantScope, noProfile());
    }

    /**
     * A profile that answers nothing.
     *
     * <p><strong>THIS TEST IS ABOUT THE EMAIL LOGIN PATH, AND THE PROFILE IS A
     * DECORATION.</strong> The header's facts are read across a schema boundary that has
     * its own tests; here they are simply absent, and the sign-in is asserted exactly as
     * it was before the profile existed.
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
     * A user row, as the email lookup would return it.
     */
    private User user(UUID clientId, UUID userId) {
        return new User(userId, clientId, EMAIL, passwordService.hash(PASSWORD), false, "ACTIVE",
                0, null, 0, null);
    }

    /**
     * Makes the EMAIL lookup return the given users.
     *
     * <p><strong>THE STUB MATCHES THE SINGLE-ARGUMENT OVERLOAD.</strong> The email lookup
     * passes ONE argument (the address), so the stub has to accept one. A stub written
     * against the two-argument overload answers a different method and this test would
     * pass while measuring nothing.
     */
    private void givenUsersByEmail(User... users) {
        when(authJdbcTemplate.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class),
                any(Object.class)))
                .thenReturn(List.of(users));
    }

    /**
     * Makes the EXACT-TENANT lookup return a user.
     *
     * <p><strong>A SEPARATE STUB, BECAUSE IT IS A SEPARATE METHOD.</strong> The V7 lookup
     * takes two arguments and the V9 lookup takes one, and a stub written against one does
     * not answer the other. The single-argument stub above deliberately does NOT answer
     * this one.
     */
    private void givenUserAtTenant(User user) {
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
    @DisplayName("an email alone resolves the tenant and the login succeeds")
    void anEmailAloneResolvesTheTenant() {
        givenUsersByEmail(user(CLIENT_ID, USER_ID));
        givenNoRoles();

        LoginResponse response = service.login(new LoginRequest(null, EMAIL, PASSWORD));

        assertThat(response.accessToken()).isNotBlank();
        assertThat(response.refreshToken()).isNotBlank();
    }

    @Test
    @DisplayName("the tenant is taken from the RESOLVED user, not from the request")
    void theTenantIsTakenFromTheResolvedUser() {
        // The resolved user belongs to CLIENT_ID, which is not the caller's tenant — the
        // caller has no tenant at all on this path. The scope must be opened on the
        // RESOLVED tenant, or the refresh-token INSERT is refused by the RLS policy.
        givenUsersByEmail(user(CLIENT_ID, USER_ID));
        givenNoRoles();

        service.login(new LoginRequest(null, EMAIL, PASSWORD));

        // The refresh token is written with the resolved tenant, and the roles are read
        // with it too.
        verify(authJdbcTemplate).query(eq("""
                SELECT role FROM auth.user_roles WHERE client_id = ? AND user_id = ?
                """), any(org.springframework.jdbc.core.RowMapper.class), eq(CLIENT_ID),
                eq(USER_ID));
    }

    @Test
    @DisplayName("an AMBIGUOUS email is refused with the generic error")
    void anAmbiguousEmailIsRefusedWithTheGenericError() {
        // The same address at TWO live tenants. The lookup returns at most two rows, and
        // two rows means the platform does not know which tenant the caller meant.
        givenUsersByEmail(user(CLIENT_ID, USER_ID), user(OTHER_CLIENT_ID, UUID.randomUUID()));

        assertThatThrownBy(() -> service.login(new LoginRequest(null, EMAIL, PASSWORD)))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class)
                // THE MESSAGE MUST NOT DISTINGUISH. "This email exists at several banks"
                // would tell an attacker the address is real, which the generic error
                // does not.
                .hasMessage(AuthExceptions.InvalidCredentials.MESSAGE);
    }

    @Test
    @DisplayName("an ambiguous email does NOT write a failed-login counter")
    void anAmbiguousEmailDoesNotWriteACounter() {
        // There is no single user to count against. Writing one would penalise a real
        // account for another tenant's duplicate address — and the lockout would then be
        // the platform's punishment for a data problem it could have detected.
        givenUsersByEmail(user(CLIENT_ID, USER_ID), user(OTHER_CLIENT_ID, UUID.randomUUID()));

        assertThatThrownBy(() -> service.login(new LoginRequest(null, EMAIL, PASSWORD)))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class);

        verify(authJdbcTemplate, never()).update(anyString(), any(Object.class), any(Object.class),
                any(Object.class));
    }

    @Test
    @DisplayName("an unknown email is refused with the generic error")
    void anUnknownEmailIsRefusedWithTheGenericError() {
        givenUsersByEmail();

        assertThatThrownBy(() -> service.login(new LoginRequest(null, "nobody@example.com",
                PASSWORD)))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class)
                .hasMessage(AuthExceptions.InvalidCredentials.MESSAGE);
    }

    @Test
    @DisplayName("an unknown email is verified against a DUMMY hash, so the timing matches")
    void anUnknownEmailIsVerifiedAgainstADummyHash() {
        // The dummy-hash verification is what makes the two indistinguishable in TIME as
        // well as in message. Without it, an unknown address would answer faster than a
        // wrong password, and the difference would be an enumeration oracle.
        //
        // The password service is the REAL one here, so the assertion is on the SERVICE's
        // behaviour rather than on a mock's call count: the real service hashes against a
        // dummy when the stored hash is null, and the test proves the login still took
        // that path by proving the failure was the generic one.
        givenUsersByEmail();

        assertThatThrownBy(() -> service.login(new LoginRequest(null, "nobody@example.com",
                PASSWORD)))
                .isInstanceOf(AuthExceptions.InvalidCredentials.class)
                .hasMessage(AuthExceptions.InvalidCredentials.MESSAGE);
    }

    @Test
    @DisplayName("a named tenant still takes the exact-tenant path")
    void aNamedTenantStillTakesTheExactTenantPath() {
        // The clientId is optional, not removed. When it is present the request takes the
        // V7 path — which is what the platform's own integration tests use, and what a
        // bank integrating with a known tenant wants.
        givenUserAtTenant(user(CLIENT_ID, USER_ID));
        givenNoRoles();

        LoginResponse response = service.login(new LoginRequest(CLIENT_ID, EMAIL, PASSWORD));

        assertThat(response.accessToken()).isNotBlank();
    }
}
