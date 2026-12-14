package com.ekyc.api.session.dashboard;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the SECURITY HALF of the change — that the new customer journey has exactly two
 * unauthenticated doors and no more.
 *
 * <p><strong>WHY THIS IS A SEPARATE FILE FROM THE DOOR'S OWN IT.</strong> The door's IT
 * proves what an AUTHENTICATED administrator may do. This file proves what a CALLER WITH
 * NO CREDENTIAL may do — and the difference is the whole security question. A door that
 * only works when you have the key says nothing about what happens when you do not, and a
 * new endpoint that leaks a bank list to an anonymous caller is a defect that no
 * authenticated test would ever see.
 *
 * <p><strong>AND WHY IT IS MEASURED OVER HTTP RATHER THAN READ FROM THE CODE.</strong>
 * The filters are the enforcement point, and a filter's behaviour depends on its position
 * in the chain and on the properties it was given. Reading the code proves what the code
 * says; only a request proves what the server does.
 *
 * <p><strong>THE THREE CLAIMS THIS FILE MAKES.</strong>
 *
 * <ol>
 *   <li><strong>EVERY DASHBOARD ROUTE DEMANDS A STAFF JWT.</strong> There is no
 *       dashboard route that answers an anonymous caller — not the session door, not the
 *       tenant identity, not the staff list, not the records.</li>
 *   <li><strong>THE ONLY UNAUTHENTICATED CUSTOMER ROUTES ARE THE HANDOFF EXCHANGE AND
 *       THE RESUME FLOW.</strong> Both carry their own credential in the request body, and
 *       every other {@code /verify/v1/**} route demands a session token.</li>
 *   <li><strong>NO UNAUTHENTICATED ANSWER CARRIES TENANT, BANK OR PHONE DATA.</strong>
 *       Not a bank list, not a tenant id, not a phone number, not a masked one.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class DashboardSessionSecurityIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

    private static final UUID BANK = UUID.fromString("77777777-7777-7777-7777-777777777777");

    private static final UUID OTHER_BANK =
            UUID.fromString("88888888-8888-8888-8888-888888888888");

    private static final UUID PLATFORM = UUID.fromString(
            "99999999-9999-9999-9999-999999999999");

    private static final String ADMIN = "security.admin@bank.test";

    private static final String API_KEY = "ek_test_security_key_0000000000001";

    private static final String BANK_NAME = "Security Test Bank";

    private static final String OTHER_BANK_NAME = "Other Security Bank";

    /**
     * A number used only to look for it in an answer.
     *
     * <p><strong>THE NUMBER IS A REAL ONE, NOT A SENTINEL.</strong> A sentinel like
     * {@code 0000000000} could never be in a response because it is not a valid number,
     * so finding it absent would prove nothing. This one is well-formed and could be in a
     * response, so its absence is evidence.
     */
    private static final String PHONE = "+8801712345678";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl());
        registry.add("spring.datasource.username", () -> POSTGRES.getUsername());
        registry.add("spring.datasource.password", () -> POSTGRES.getPassword());

        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, BANK, BANK_NAME);
            insertClient(connection, OTHER_BANK, OTHER_BANK_NAME);
            insertClient(connection, PLATFORM, "The Platform");

            clearUsers(connection);
            clearSessions(connection);

            insertPublishedConfig(connection, BANK);
            insertPublishedConfig(connection, OTHER_BANK);

            insertApiKey(connection, BANK, API_KEY);

            insertUser(connection, BANK, ADMIN, "TENANT_ADMIN");
        }
    }

    private void clearUsers(Connection connection) throws SQLException {
        for (UUID clientId : List.of(BANK, OTHER_BANK, PLATFORM)) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth.user_roles WHERE client_id = ?")) {
                statement.setObject(1, clientId);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM auth.users WHERE client_id = ?")) {
                statement.setObject(1, clientId);
                statement.executeUpdate();
            }
        }
    }

    private void clearSessions(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM session.session_steps WHERE client_id IN (?, ?, ?)")) {
            statement.setObject(1, BANK);
            statement.setObject(2, OTHER_BANK);
            statement.setObject(3, PLATFORM);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM session.kyc_sessions WHERE client_id IN (?, ?, ?)")) {
            statement.setObject(1, BANK);
            statement.setObject(2, OTHER_BANK);
            statement.setObject(3, PLATFORM);
            statement.executeUpdate();
        }
    }

    private void insertClient(Connection connection, UUID clientId, String name)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.clients (id, name, environment, status, contact_email)
                VALUES (?, ?, 'SANDBOX', 'ACTIVE', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name, status = 'ACTIVE'
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.executeUpdate();
        }
    }

    private void insertPublishedConfig(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.module_config WHERE client_id = ?")) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.config_versions WHERE client_id = ?")) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }

        UUID versionId = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.config_versions
                    (id, client_id, version, status, payload, published_at)
                VALUES (?, ?, 1, 'PUBLISHED', '{}'::jsonb, now())
                """)) {
            statement.setObject(1, versionId);
            statement.setObject(2, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.module_config
                    (client_id, config_version_id, step_type, enabled, required, position,
                     depends_on)
                VALUES (?, ?, 'PHONE_OTP', true, true, 0, '[]'::jsonb)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, versionId);
            statement.executeUpdate();
        }
    }

    private void insertApiKey(Connection connection, UUID clientId, String plaintext)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.api_keys
                    (id, client_id, key_prefix, key_hash, environment, status)
                VALUES (?, ?, ?, ?, 'SANDBOX', 'ACTIVE')
                ON CONFLICT (key_hash) DO UPDATE SET status = 'ACTIVE'
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, plaintext.substring(0, 12));
            statement.setString(4, ApiKeyResolver.hashKey(plaintext));
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        UUID userId = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.users
                    (id, client_id, email, password_hash, must_change_password, status)
                VALUES (?, ?, ?, ?, false, 'ACTIVE')
                """)) {
            statement.setObject(1, userId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_roles (client_id, user_id, role) VALUES (?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, role);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  Claim one: every dashboard route demands a staff JWT
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("EVERY dashboard route refuses an anonymous caller")
    void everyDashboardRouteRefusesAnAnonymousCaller() {
        // THE ROUTE LIST IS THE CLAIM.
        //
        // This is the shape of the "no endpoint may be callable without a valid JWT"
        // requirement: the claim is about EVERY route in the namespace, so the test
        // enumerates the namespace rather than picking one route and proving it.
        //
        // A route that is missing from this list is a route this file does not cover —
        // which is why the list is written out in full and the assertion is about the
        // LIST rather than about a loop over a discovered set.
        List<String> dashboardRoutes = List.of(
                "/dashboard/v1/kyc-sessions",
                "/dashboard/v1/tenant/me",
                "/dashboard/v1/users/email-available",
                "/dashboard/v1/client/branches",
                "/dashboard/v1/client/staff",
                "/dashboard/v1/client/api-keys",
                "/dashboard/v1/client/compliance-policies",
                "/dashboard/v1/client/webhooks",
                "/dashboard/v1/client/audit-trail",
                "/dashboard/v1/client/config-versions",
                "/dashboard/v1/client/kyc-steps",
                "/dashboard/v1/client/risk-matrix",
                "/dashboard/v1/reviews",
                "/dashboard/v1/reviews/risk",
                "/dashboard/v1/settings",
                "/dashboard/v1/settings/risk-matrix",
                "/dashboard/v1/auth/invitations");

        for (String route : dashboardRoutes) {
            ResponseEntity<String> response = exchange(
                    route, HttpMethod.GET, null, null);

            assertThat(response.getStatusCode())
                    .as("%s must refuse an anonymous caller", route)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    @DisplayName("the session door refuses an anonymous caller with a 401 and no body")
    void theSessionDoorRefusesAnAnonymousCallerWithA401AndNoBody() {
        ResponseEntity<String> response = exchange(
                "/dashboard/v1/kyc-sessions", HttpMethod.POST, "{}", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // THE REFUSAL CARRIES NO DATA. A 401 that described the tenant would be a 401
        // with the answer attached.
        assertThat(response.getBody())
                .as("a refusal must not leak tenant, bank or reference data")
                .doesNotContain(BANK_NAME)
                .doesNotContain(OTHER_BANK_NAME);
    }

    @Test
    @DisplayName("the tenant identity route refuses an anonymous caller")
    void theTenantIdentityRouteRefusesAnAnonymousCaller() {
        ResponseEntity<String> response = exchange(
                "/dashboard/v1/tenant/me", HttpMethod.GET, null, null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(response.getBody())
                .as("the bank name is tenant data, and an anonymous caller has no tenant")
                .doesNotContain(BANK_NAME)
                .doesNotContain(OTHER_BANK_NAME);
    }

    // -------------------------------------------------------------------------
    //  Claim two: only the exchange and the resume are unauthenticated
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("every OTHER customer route demands a session token")
    void everyOtherCustomerRouteDemandsASessionToken() {
        // THE CUSTOMER'S OWN ROUTES, AND THE ONE THAT IS EXEMPT.
        //
        // The handoff exchange and the resume flow are the two doors the change
        // deliberately left open. Everything else under /verify/v1/ is the customer's
        // OWN session, and the session token is what proves it is theirs.
        List<String> customerRoutes = List.of(
                "/verify/v1/otp/phone",
                "/verify/v1/otp/verify",
                "/verify/v1/otp/email",
                "/verify/v1/otp/email/verify",
                "/verify/v1/steps/PHONE_OTP",
                "/verify/v1/session",
                "/verify/v1/submit",
                "/verify/v1/branches",
                "/verify/v1/risk-options");

        for (String route : customerRoutes) {
            ResponseEntity<String> response = exchange(
                    route, HttpMethod.POST, "{}", null);

            assertThat(response.getStatusCode())
                    .as("%s must demand a session token", route)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    @Test
    @DisplayName("the handoff exchange is reachable WITHOUT a credential — it carries its own")
    void theHandoffExchangeIsReachableWithoutACredential() {
        // THE ONE ROUTE THAT MUST BE REACHABLE. It is how the customer turns the link
        // into a session, and the link's code IS the credential.
        //
        // The answer is a REFUSAL — the code is made up — and the point is the STATUS:
        // it is not a 401. A 401 would mean the route was closed to the customer, and
        // the customer's journey would be unopenable.
        ResponseEntity<String> response = exchange(
                "/api/v1/sessions/exchange", HttpMethod.POST,
                "{\"handoffCode\":\"not-a-real-code\"}", null);

        assertThat(response.getStatusCode())
                .as("the exchange must be reachable — the code in the link IS the credential")
                .isNotEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("the resume flow is reachable WITHOUT a credential")
    void theResumeFlowIsReachableWithoutACredential() {
        ResponseEntity<String> response = exchange(
                "/verify/v1/resume", HttpMethod.POST,
                "{\"phoneNumber\":\"" + PHONE + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the resume route exists for the customer who has lost their token — a 401 "
                        + "here would answer a question they did not ask")
                .isEqualTo(HttpStatus.ACCEPTED);
    }

    // -------------------------------------------------------------------------
    //  Claim three: no unauthenticated answer carries tenant, bank or phone data
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the resume code answer carries NO bank, NO tenant and NO phone data")
    void theResumeCodeAnswerCarriesNoBankNoTenantAndNoPhoneData() {
        ResponseEntity<String> response = exchange(
                "/verify/v1/resume", HttpMethod.POST,
                "{\"phoneNumber\":\"" + PHONE + "\"}", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);

        String body = response.getBody();

        assertThat(body)
                .as("the answer must not say which banks the number belongs to — that is the "
                        + "oracle scenario #22 forbids")
                .doesNotContain(BANK_NAME)
                .doesNotContain(OTHER_BANK_NAME);

        assertThat(body)
                .as("the answer must not carry the number, in any form")
                .doesNotContain(PHONE)
                .doesNotContain("1712345678")
                .doesNotContain("+880");

        assertThat(body)
                .as("the answer must not carry a tenant id")
                .doesNotContain(BANK.toString())
                .doesNotContain(OTHER_BANK.toString());
    }

    @Test
    @DisplayName("the continuation-code answer carries NO bank, NO tenant and NO phone data")
    void theContinuationCodeAnswerCarriesNoBankNoTenantAndNoPhoneData() {
        ResponseEntity<String> response = exchange(
                "/verify/v1/resume/continue/code", HttpMethod.POST,
                "{\"phoneNumber\":\"" + PHONE + "\"}", null);

        String body = response.getBody();

        assertThat(body)
                .doesNotContain(BANK_NAME)
                .doesNotContain(OTHER_BANK_NAME)
                .doesNotContain(PHONE)
                .doesNotContain("1712345678")
                .doesNotContain(BANK.toString())
                .doesNotContain(OTHER_BANK.toString());
    }

    @Test
    @DisplayName("the bank-choices answer carries ONLY the banks the number has something in")
    void theBankChoicesAnswerCarriesOnlyTheBanksTheNumberHasSomethingIn() {
        // THE NUMBER HAS NOTHING IN ANY BANK, SO THE LIST IS EMPTY.
        //
        // And the answer says so without naming a bank — which is the whole point. A
        // list that named banks would be a bank list for an anonymous caller, which is
        // exactly what the earlier public version of this platform exposed and what this
        // change removed.
        ResponseEntity<String> response = exchange(
                "/verify/v1/resume/continue/choices", HttpMethod.POST,
                "{\"phoneNumber\":\"" + PHONE + "\",\"code\":\"111111\"}", null);

        String body = response.getBody();

        assertThat(body)
                .as("no journey, so no bank is named")
                .doesNotContain(BANK_NAME)
                .doesNotContain(OTHER_BANK_NAME)
                .doesNotContain(BANK.toString())
                .doesNotContain(OTHER_BANK.toString());

        assertThat(body)
                .as("the phone is never echoed back")
                .doesNotContain(PHONE)
                .doesNotContain("1712345678");
    }

    @Test
    @DisplayName("there is NO public route that lists the banks")
    void thereIsNoPublicRouteThatListsTheBanks() {
        // THE ROUTE THE EARLIER VERSION HAD.
        //
        // The change removed a public bank list. A removed route answers 404 or 401 —
        // and either is fine, because either way it does not answer with a list of banks.
        // The assertion is about the ANSWER, not about the status code, because the
        // chain's denyAll would answer 403 for a path it does not know and the filter
        // would answer 401 for a path it does.
        for (String path : List.of(
                "/api/v1/public/clients",
                "/api/v1/clients",
                "/public/clients",
                "/api/v1/banks",
                "/verify/v1/clients",
                "/dashboard/v1/public/clients")) {
            ResponseEntity<String> response = exchange(path, HttpMethod.GET, null, null);

            assertThat(response.getStatusCode())
                    .as("%s must not be reachable", path)
                    .isNotEqualTo(HttpStatus.OK);

            assertThat(response.getBody())
                    .as("%s must not answer with a bank list", path)
                    .doesNotContain(BANK_NAME)
                    .doesNotContain(OTHER_BANK_NAME);
        }
    }

    @Test
    @DisplayName("there is NO public route that creates a session")
    void thereIsNoPublicRouteThatCreatesASession() {
        // THE OTHER ROUTE THE EARLIER VERSION HAD.
        //
        // The customer does not create a session. The bank's administrator does, from
        // the dashboard, with a staff JWT. So no anonymous caller may create one.
        for (String path : List.of(
                "/api/v1/kyc-sessions",
                "/verify/v1/kyc-sessions",
                "/dashboard/v1/kyc-sessions")) {
            ResponseEntity<String> response = exchange(
                    path, HttpMethod.POST, "{\"customerReference\":\"REF-ANON\"}", null);

            assertThat(response.getStatusCode())
                    .as("%s must not create a session for an anonymous caller", path)
                    .isNotEqualTo(HttpStatus.CREATED);

            assertThat(response.getBody())
                    .as("%s must not answer with a handoff link", path)
                    .doesNotContain("?code=")
                    .doesNotContain("handoffUrl");
        }
    }

    // -------------------------------------------------------------------------
    //  The credential in the wrong place
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an API key does NOT open the dashboard door")
    void anApiKeyDoesNotOpenTheDashboardDoor() {
        // THE TWO CREDENTIALS ARE FOR DIFFERENT CALLERS AND MUST NOT BE INTERCHANGEABLE.
        //
        // The API key is the bank's server-to-server credential. If it opened the
        // dashboard door, then a leaked key would be a leaked administrator — and a
        // leaked key does not expire, while the staff JWT does.
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", API_KEY);

        ResponseEntity<String> response = rest.exchange(
                "/dashboard/v1/kyc-sessions", HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-APIKEY\"}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("a bank's server-to-server key is not a staff credential")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("a staff JWT does NOT open the customer's session exchange")
    void aStaffJwtDoesNotOpenTheCustomersSessionExchange() throws Exception {
        // THE MIRROR IMAGE OF THE ABOVE.
        //
        // The customer routes are the customer's. A bank employee's JWT presented to
        // the customer's route is refused — and the exchange is the one route where
        // this matters most, because the exchange is where a session token is minted.
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = exchange(
                "/api/v1/sessions/exchange", HttpMethod.POST,
                "{\"handoffCode\":\"not-a-real-code\"}", token);

        assertThat(response.getStatusCode())
                .as("a staff JWT is not a customer's credential, and the exchange is where "
                        + "a session token is minted")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("the customer's session routes do not answer a staff JWT either")
    void theCustomersSessionRoutesDoNotAnswerAStaffJwtEither() throws Exception {
        String token = loginAs(ADMIN, BANK);

        for (String route : List.of(
                "/verify/v1/otp/phone",
                "/verify/v1/steps/PHONE_OTP",
                "/verify/v1/submit")) {
            ResponseEntity<String> response = exchange(route, HttpMethod.POST, "{}", token);

            assertThat(response.getStatusCode())
                    .as("%s must not accept a staff JWT — the customer's route is the "
                            + "customer's", route)
                    .isEqualTo(HttpStatus.UNAUTHORIZED);
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private String loginAs(String email, UUID clientId) throws Exception {
        ResponseEntity<String> response = exchange(
                "/api/v1/auth/login", HttpMethod.POST,
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the fixture must produce a user who can actually log in")
                .isEqualTo(HttpStatus.OK);

        return json.readTree(response.getBody()).get("data").get("accessToken").asText();
    }

    private ResponseEntity<String> exchange(String path, HttpMethod method, String body,
            String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }
}
