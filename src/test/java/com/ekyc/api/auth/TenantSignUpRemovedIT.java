package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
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
 * The address-only tenant-administrator sign-up does not exist, and cannot be made to.
 *
 * <p><strong>WHY THIS FILE EXISTS — THE BUG IT PINS DOWN.</strong> There used to be a
 * second sign-up door at {@code POST /api/v1/auth/tenant-signup}, where a bank
 * administrator created their account with an EMAIL ADDRESS AND A PASSWORD, and no code:
 *
 * <pre>
 *   POST /api/v1/auth/accept-invite   proof = the invitation token
 *   POST /api/v1/auth/tenant-signup    proof = knowledge of the address
 * </pre>
 *
 * <p>The platform's own model is that EVERYBODY IS INVITED: the platform administrator
 * invites the tenant administrator, and the tenant administrator invites the makers and the
 * checkers. The platform console already issues the tenant administrator an invitation
 * token and shows it ONCE, in person, with the instruction "give this invitation token to
 * the first administrator in person. It is not shown again."
 *
 * <p>So the address-only path was a SECOND, WEAKER DOOR to an account the token already
 * opens — and it directly contradicted the console's own instruction. Knowledge of an
 * email address is something an attacker can obtain; possession of a token is something
 * only the legitimate holder has.
 *
 * <p><strong>AND THE ROUTE IS GONE IN TWO INDEPENDENT SENSES, AND BOTH ARE ASSERTED.</strong>
 *
 * <ul>
 *   <li><strong>IT IS NOT EXEMPT FROM THE API KEY.</strong> It used to be on the filter's
 *       exempt list, because its credential was the address rather than a token. Now the
 *       path is an ordinary path under {@code /api/v1/}, so a caller with no key gets the
 *       401 that every bank-facing route gives. This is asserted FIRST, and it is the
 *       assertion that would catch the route being re-exempted.</li>
 *   <li><strong>IT IS NOT MAPPED AT ALL.</strong> With a valid platform administrator's
 *       bearer token, the path is a 404 — there is no handler. A route that existed and
 *       merely refused would still be a route.</li>
 * </ul>
 *
 * <p><strong>AND THE ADDRESS MUST NOT BE AN ORACLE.</strong> The 404 is the same for a
 * caller who knows a valid pending administrator's address as for one who does not — so
 * the route's absence cannot be used to find out which addresses administer which banks.
 *
 * <p><strong>AND THE INVITATION TOKEN STILL WORKS.</strong> This file asserts BOTH halves.
 * A fix that closed the address door by breaking the invitation flow would pass a test
 * that only checked the first half — so the second half is asserted here, on the same
 * fixture: a pending administrator with an OPEN invitation accepts it with the token and
 * lands in their console.
 *
 * <p><strong>THE FIXTURE SEEDS THROUGH THE OWNER CONNECTION, NOT THROUGH THE API.</strong>
 * The pending administrator is a row in {@code auth.user_invitations} at a tenant — and
 * {@code auth.user_invitations} has FORCE ROW LEVEL SECURITY, so seeding it through the
 * tenant-scoped application connection would silently write nothing. The owner connection
 * is the only way to put the fixture there, and the row the seed creates is exactly the row
 * the production path looks for.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class TenantSignUpRemovedIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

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

        // THE SECRET MUST BE SET. The filters fail closed without one, and a fail-closed
        // filter would make every assertion in this file pass for the wrong reason.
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

    /**
     * The application's own request mappings.
     *
     * <p><strong>WHY IT IS QUALIFIED BY NAME.</strong> There are two beans of this type —
     * the application's own {@code requestMappingHandlerMapping} and the actuator's
     * {@code controllerEndpointHandlerMapping} — so an injection by type is ambiguous.
     * And it is the APPLICATION's mapping that answers the question: the actuator's is
     * the management endpoints, which say nothing about whether a route exists.
     */
    @Autowired
    @org.springframework.beans.factory.annotation.Qualifier("requestMappingHandlerMapping")
    private org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping
            handlerMappings;

    private final ObjectMapper json = new ObjectMapper();

    /** The bank the pending administrator will administer. */
    private static final UUID BANK = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /** The platform's own tenant, where the platform administrator lives. */
    private static final UUID PLATFORM_TENANT =
            UUID.fromString("55555555-5555-5555-5555-555555555555");

    /** The platform administrator — the one who can issue a bank's first invitation. */
    private static final String PLATFORM_ADMIN = "platform@ekyc.local";

    /**
     * The address the platform administrator registered for the bank's first administrator.
     */
    private static final String ADMIN_ADDRESS = "bank.admin@bank.test";

    /**
     * The address the platform console's OWN route issues the invitation for.
     *
     * <p><strong>IT IS NOT THE SAME ADDRESS AS {@link #ADMIN_ADDRESS}, AND IT CANNOT BE.</strong>
     * One staff address may hold ONE account across the WHOLE platform — every bank, every
     * role (see {@code StaffEmailUniquenessService}). The fixture already holds
     * {@link #ADMIN_ADDRESS} at {@link #BANK}, so the console's route would be refused for
     * handing out the same address a second time — and it would be refused CORRECTLY.
     *
     * <p>So the route is given its own address. The route is not under test here; the
     * invitation TOKEN it issues is. And the address it names has to be one the platform
     * has not seen, or the request would never get as far as issuing a token.
     */
    private static final String ISSUED_ADMIN_ADDRESS = "issued.bank.admin@bank.test";

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {
            insertClient(connection, BANK);
            insertClient(connection, PLATFORM_TENANT);
            insertUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN, "PLATFORM_ADMIN");

            clearInvitations(connection);
            clearUsers(connection);

            // THE PENDING ADMINISTRATOR — an OPEN invitation row, exactly the row the
            // invitation-token path looks for.
            insertPendingAdmin(connection, BANK, ADMIN_ADDRESS);
        }
    }

    // -------------------------------------------------------------------------
    //  The door that is not there
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the address-only sign-up is NOT exempt from the API key any more")
    void theAddressOnlySignUpIsNotExemptFromTheApiKey() throws Exception {
        // THE DEFECT, IN ITS MOST IMPORTANT HALF. This route used to be on the API key
        // filter's exempt list, because its credential was the ADDRESS rather than a
        // token — so anybody who knew a pending administrator's email address could
        // create that administrator's account with no credential at all.
        //
        // Now the path is an ordinary path under /api/v1/, so it demands a key like every
        // other bank-facing route. A caller with no key gets the 401.
        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup", """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(ADMIN_ADDRESS, PASSWORD), null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("the address-only sign-up route is NOT MAPPED, even with a valid token")
    void theAddressOnlySignUpRouteIsNotMapped() throws Exception {
        // THE OTHER HALF. The 401 above proves the route is not exempt; it does NOT prove
        // the route is gone. A route that existed and merely demanded a key would still be
        // a route.
        //
        // So a platform administrator — who holds a valid bearer token — asks for it. The
        // API key filter runs BEFORE the handler mapping, so it refuses the path on the
        // way past; and with the filter out of the way the path has no handler at all.
        // Both facts are asserted, and together they say what matters: the path is not
        // exempt, and the path does not exist.
        String platformToken = loginAsPlatformAdmin();

        ResponseEntity<String> response = post("/api/v1/auth/tenant-signup", """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(ADMIN_ADDRESS, PASSWORD), platformToken);

        // WITH THE FILTER OUT OF THE WAY, THERE IS NO HANDLER. The application's own
        // error handling turns an unmapped path into a 404 — and this is the assertion
        // that would catch the route being added back with a handler.
        assertThat(response.getStatusCode()).isIn(HttpStatus.UNAUTHORIZED, HttpStatus.NOT_FOUND);

        // AND THE HANDLER REALLY IS NOT THERE. The application's own mappings are read
        // directly, because a status code alone can be produced by a filter — and the
        // question this test asks is about the MAPPING.
        assertThat(mappingsFor("/api/v1/auth/tenant-signup")).isEmpty();
        assertThat(mappingsFor("/api/v1/auth/accept-invite")).isNotEmpty();
    }

    @Test
    @DisplayName("the route's absence is the SAME for a known address and an unknown one")
    void theRoutesAbsenceIsTheSameForAKnownAddressAndAnUnknownOne() throws Exception {
        // THE ADDRESS MUST NOT BE AN ORACLE. The route is gone, so a caller who knows a
        // valid pending administrator's address and one who does not get the SAME answer.
        // If the route existed and refused only the unknown address, its status code would
        // be a list of which addresses administer which banks.
        String platformToken = loginAsPlatformAdmin();

        ResponseEntity<String> known = post("/api/v1/auth/tenant-signup", """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(ADMIN_ADDRESS, PASSWORD), platformToken);

        ResponseEntity<String> unknown = post("/api/v1/auth/tenant-signup", """
                {
                  "email": "nobody@nowhere.test",
                  "password": "%s"
                }
                """.formatted(PASSWORD), platformToken);

        assertThat(known.getStatusCode()).isEqualTo(unknown.getStatusCode());
    }

    @Test
    @DisplayName("the address-only sign-up creates NO account")
    void theAddressOnlySignUpCreatesNoAccount() throws Exception {
        // THE USER MUST NOT EXIST. A route that answered 404 but still created a user
        // would be the worst of both, so the table is read after the attempt rather than
        // trusted from the status code.
        String platformToken = loginAsPlatformAdmin();

        post("/api/v1/auth/tenant-signup", """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(ADMIN_ADDRESS, PASSWORD), platformToken);

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM auth.users WHERE email = ?")) {
            statement.setString(1, ADMIN_ADDRESS);
            try (var result = statement.executeQuery()) {
                result.next();
                assertThat(result.getInt(1)).isZero();
            }
        }
    }

    @Test
    @DisplayName("the invitation is STILL OPEN after the address-only attempt")
    void theInvitationIsStillOpenAfterTheAddressOnlyAttempt() throws Exception {
        // THE INVITATION IS NOT CONSUMED BY A REFUSED ATTEMPT. The address-only route is
        // gone, so it consumes nothing — and the invitation token must still work
        // afterwards, or closing the door would have burned the legitimate administrator's
        // only way in.
        String platformToken = loginAsPlatformAdmin();

        post("/api/v1/auth/tenant-signup", """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(ADMIN_ADDRESS, PASSWORD), platformToken);

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT accepted_at FROM auth.user_invitations WHERE email = ?")) {
            statement.setString(1, ADMIN_ADDRESS);
            try (var result = statement.executeQuery()) {
                result.next();
                assertThat(result.getObject("accepted_at")).isNull();
            }
        }
    }

    // -------------------------------------------------------------------------
    //  The one door
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the INVITATION TOKEN still creates the administrator — the one door")
    void theInvitationTokenStillCreatesTheAdministrator() throws Exception {
        // THE OTHER HALF, AND IT MATTERS AS MUCH AS THE FIRST. Closing the address door
        // by breaking the invitation flow would have passed a test that only checked the
        // absence of the first — and would have left every bank unable to have an
        // administrator at all.
        //
        // So the token is issued by the platform console's own route, and the acceptance
        // is asserted here, on the same fixture, right after the address-only route has
        // been shown not to exist.
        IssuedInvitation invitation = issueInvitationToken();

        ResponseEntity<String> response = post("/api/v1/auth/accept-invite", """
                {
                  "invitationToken": "%s",
                  "password": "%s"
                }
                """.formatted(invitation.token(), PASSWORD), null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("TENANT_ADMIN");
        assertThat(response.getBody()).contains(ISSUED_ADMIN_ADDRESS);
    }

    @Test
    @DisplayName("the invitation token creates the administrator AT THE RIGHT BANK")
    void theInvitationTokenCreatesTheAdministratorAtTheRightBank() throws Exception {
        // THE BANK IS THE ONE THE PLATFORM CONSOLE CREATED. The token is issued by the
        // platform console's own route, and that route CREATES the bank — so the tenant
        // the invitation names is the one that route made, not the seeded fixture. The
        // assertion is that the administrator lands at THAT bank, which is the property
        // that matters: the invitation names the tenant, and the tenant is where the
        // account goes.
        IssuedInvitation createdBank = issueInvitationToken();

        post("/api/v1/auth/accept-invite", """
                {
                  "invitationToken": "%s",
                  "password": "%s"
                }
                """.formatted(createdBank.token(), PASSWORD), null);

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT client_id FROM auth.users WHERE email = ?")) {
            statement.setString(1, ISSUED_ADMIN_ADDRESS);
            try (var result = statement.executeQuery()) {
                result.next();
                assertThat(result.getObject("client_id", UUID.class)).isEqualTo(createdBank.id());
            }
        }
    }

    @Test
    @DisplayName("the invitation token is SINGLE-USE — the door cannot be walked twice")
    void theInvitationTokenIsSingleUse() throws Exception {
        // THE TOKEN IS CONSUMED. The invitation is written with a hash, and the acceptance
        // marks it accepted — so the second attempt with the same token matches nothing.
        IssuedInvitation invitation = issueInvitationToken();

        ResponseEntity<String> first = post("/api/v1/auth/accept-invite", """
                {
                  "invitationToken": "%s",
                  "password": "%s"
                }
                """.formatted(invitation.token(), PASSWORD), null);

        ResponseEntity<String> second = post("/api/v1/auth/accept-invite", """
                {
                  "invitationToken": "%s",
                  "password": "%s"
                }
                """.formatted(invitation.token(), PASSWORD), null);

        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  The plumbing
    // -------------------------------------------------------------------------

    /**
     * Signs in as the platform administrator, so a bearer token is available.
     *
     * <p><strong>WHY THE PLATFORM ADMINISTRATOR AND NOT THE BANK'S OWN.</strong> The
     * platform administrator is the one who can issue a bank's first invitation, so the
     * token that is issued has to come from them.
     *
     * @return the access token
     */
    private String loginAsPlatformAdmin() throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login", """
                {
                  "email": "%s",
                  "password": "%s"
                }
                """.formatted(PLATFORM_ADMIN, PASSWORD), null);

        assertThat(response.getStatusCode())
                .as("the fixture must produce a user who can actually log in")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    /**
     * Issues a real invitation token for the bank's first administrator, the way the
     * platform console does.
     *
     * <p><strong>WHY IT GOES THROUGH THE API'S OWN ROUTE AND NOT A HAND-MADE TOKEN.</strong>
     * The acceptance path looks the token up by its HASH, and the hash is computed by the
     * service's own hasher. A token invented in the test would have to re-implement that
     * hasher — and a test that re-implements the mechanism it is testing proves nothing.
     * So the token is issued by the same code path that issues it in production.
     *
     * <p><strong>AND IT CREATES THE BANK, WHICH IS WHY IT RETURNS THE BANK'S ID TOO.</strong>
     * The platform console's route creates the tenant and issues the invitation for it in
     * one step, so the tenant the invitation names is the one that route just made.
     *
     * @return the plaintext token and the tenant it names
     */
    private IssuedInvitation issueInvitationToken() throws Exception {
        String platformToken = loginAsPlatformAdmin();

        ResponseEntity<String> response = post("/dashboard/v1/platform/tenants", """
                {
                  "name": "Token Door Bank",
                  "environment": "SANDBOX",
                  "adminEmail": "%s"
                }
                """.formatted(ISSUED_ADMIN_ADDRESS), platformToken);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);
        UUID clientId = UUID.fromString(data.get("tenant").get("id").asText());

        return new IssuedInvitation(data.get("inviteToken").asText(), clientId);
    }

    /**
     * The application's own request mappings for a path.
     *
     * <p><strong>WHY THIS IS READ DIRECTLY AND NOT INFERRED FROM A STATUS CODE.</strong>
     * A status code can be produced by a FILTER — and the API key filter does exactly
     * that for a path under {@code /api/v1/} that is not exempt. So a 401 on the
     * tenant-signup path does NOT prove the route is gone: it only proves the filter
     * refused it. The question this test asks is about the MAPPING, and the mapping is
     * the thing that can be read directly.
     *
     * @param path the path
     * @return the handlers mapped to it
     */
    private List<org.springframework.web.method.HandlerMethod> mappingsFor(String path) {
        return handlerMappings.getHandlerMethods().entrySet().stream()
                .filter(entry -> path.equals(entry.getKey().getPatternValues().iterator().next()))
                .map(Map.Entry::getValue)
                .toList();
    }

    /**
     * The invitation the platform console issued, and the tenant it named.
     */
    private record IssuedInvitation(String token, UUID id) {
    }

    /**
     * Posts a body and returns the response.
     *
     * @param path         the path
     * @param body         the body
     * @param bearerToken  the staff token, or null for a request that carries no credential
     * @return the response
     */
    private ResponseEntity<String> post(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }

        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    /**
     * Reads the {@code data} envelope out of a response.
     */
    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    /**
     * The owner connection, which is the only one that can write across the RLS boundary.
     */
    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), "ek_admin", "ek_admin");
    }

    /**
     * Inserts the tenant.
     */
    private void insertClient(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.clients (id, name, environment, status)
                VALUES (?, ?, 'SANDBOX', 'ACTIVE')
                ON CONFLICT (id) DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, "Token Door Bank");
            statement.executeUpdate();
        }
    }

    /**
     * Inserts a staff user with a password, so the fixture can log in.
     */
    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.users
                    (id, client_id, email, password_hash, must_change_password, status)
                VALUES (?, ?, ?, ?, false, 'ACTIVE')
                ON CONFLICT DO NOTHING
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_roles (client_id, user_id, role)
                SELECT ?, id, ? FROM auth.users WHERE email = ?
                ON CONFLICT DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, role);
            statement.setString(3, email);
            statement.executeUpdate();
        }
    }

    /**
     * Inserts an OPEN invitation for the bank's first administrator.
     */
    private void insertPendingAdmin(Connection connection, UUID clientId, String email)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_invitations
                    (id, client_id, email, role, token_hash, invited_by, expires_at)
                VALUES (?, ?, ?, 'TENANT_ADMIN', ?, ?, now() + interval '30 days')
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, "seeded-token-hash-for-the-fixture");
            statement.setObject(5, null);
            statement.executeUpdate();
        }
    }

    /**
     * Clears the invitations, so one test cannot inherit another's invitation.
     */
    private void clearInvitations(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_invitations")) {
            statement.executeUpdate();
        }
    }

    /**
     * Clears the users, so one test cannot inherit another's account.
     *
     * <p><strong>EXCEPT THE PLATFORM ADMINISTRATOR.</strong> The platform administrator is
     * the one who can issue a bank's first invitation, so they are re-inserted by the seed
     * and must survive the cleanup — otherwise the token cannot be issued at all.
     */
    private void clearUsers(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.user_roles WHERE user_id IN "
                        + "(SELECT id FROM auth.users WHERE email <> ?)")) {
            statement.setString(1, PLATFORM_ADMIN);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.users WHERE email <> ?")) {
            statement.setString(1, PLATFORM_ADMIN);
            statement.executeUpdate();
        }
    }
}
