package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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
 * Proves the bank name on a staff screen, over HTTP, against the real database.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The name comes
 * from {@code client.clients}, which has FORCE ROW LEVEL SECURITY keyed on the session's
 * tenant. A unit test with a mocked service proves the controller asks the right question;
 * it cannot prove that the DATABASE answers it, and the database is where the tenant
 * isolation actually lives. So the tenant's rows are written by the owner, the request is
 * made with a real token, and the answer is read off the wire.
 *
 * <p><strong>AND WHY THE PLATFORM ADMINISTRATOR IS THE CENTRE OF THIS FILE.</strong> A
 * platform administrator IS anchored at a tenant row — the platform's own tenant — so
 * they are a staff user with a client_id like anybody else. The rule that they see no
 * bank name is therefore a rule about a ROLE, and it has to hold on both sides of the
 * wire: the server must not name a bank for them, and the client must not show one.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(RedisTestContainer.Extension.class)
@Testcontainers
class TenantIdentityIT {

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

    /**
     * The platform's own tenant.
     *
     * <p><strong>THE PLATFORM ADMINISTRATOR IS ANCHORED AT A TENANT ROW.</strong> The
     * {@code auth.users.client_id} column is NOT NULL — there are no global users — so
     * the platform administrator has one, and it is a tenant like any other. This is the
     * trap: a lookup by tenant alone would hand them this tenant's name.
     */
    private static final UUID PLATFORM_TENANT =
            UUID.fromString("99999999-9999-9999-9999-999999999999");

    private static final String ADMIN = "admin@bank.test";

    private static final String MAKER = "maker@bank.test";

    private static final String PLATFORM_ADMIN = "platform@ekyc.test";

    private static final String BANK_NAME = "Demo Bank of Bangladesh";

    private static final String OTHER_BANK_NAME = "Some Other Bank";

    private static final String PLATFORM_NAME = "eKYC Platform";

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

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

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            deleteUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN);

            insertClient(connection, BANK, BANK_NAME);
            insertClient(connection, OTHER_BANK, OTHER_BANK_NAME);
            insertClient(connection, PLATFORM_TENANT, PLATFORM_NAME);

            deleteUser(connection, BANK, ADMIN);
            deleteUser(connection, BANK, MAKER);

            insertUser(connection, BANK, ADMIN, "TENANT_ADMIN");
            insertUser(connection, BANK, MAKER, "MAKER");
            insertUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN, "PLATFORM_ADMIN");
        }
    }

    // -------------------------------------------------------------------------
    //  The tests
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant administrator is given their OWN bank's name")
    void aTenantAdministratorIsGivenTheirOwnBanksName() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = get("/dashboard/v1/tenant/me", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);
        assertThat(data.get("name").asText()).isEqualTo(BANK_NAME);
        assertThat(data.get("id").asText()).isEqualTo(BANK.toString());
    }

    @Test
    @DisplayName("a MAKER is given their OWN bank's name too")
    void aMakerIsGivenTheirOwnBanksName() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = get("/dashboard/v1/tenant/me", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dataOf(response).get("name").asText()).isEqualTo(BANK_NAME);
    }

    @Test
    @DisplayName("one bank's staff is NEVER given another bank's name")
    void oneBanksStaffIsNeverGivenAnotherBanksName() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = get("/dashboard/v1/tenant/me", token);

        String body = response.getBody();
        assertThat(body)
                .as("the other bank's name must not be anywhere in the answer")
                .doesNotContain(OTHER_BANK_NAME);
        assertThat(body).doesNotContain(PLATFORM_NAME);
    }

    @Test
    @DisplayName("a platform administrator is given NO bank name")
    void aPlatformAdministratorIsGivenNoBankName() throws Exception {
        // THE PLATFORM TENANT'S ROW EXISTS, AND ITS NAME IS NOT THE ANSWER.
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = get("/dashboard/v1/tenant/me", token);

        assertThat(response.getStatusCode())
                .as("no bank is not an error — it is the answer")
                .isEqualTo(HttpStatus.OK);

        String body = response.getBody();
        assertThat(body)
                .as("the platform tenant's name must not be shown as a bank")
                .doesNotContain(PLATFORM_NAME);

        JsonNode data = dataOf(response);
        assertThat(data.get("name").isNull())
                .as("the name is null — the ABSENCE, not an empty string")
                .isTrue();
        assertThat(data.get("id").isNull()).isTrue();
    }

    @Test
    @DisplayName("a request with no token is refused")
    void aRequestWithNoTokenIsRefused() {
        ResponseEntity<String> response = get("/dashboard/v1/tenant/me", null);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
    }

    @Test
    @DisplayName("the endpoint takes NO tenant — there is nothing in the path to name one")
    void theEndpointTakesNoTenant() throws Exception {
        // A ROUTE THAT COULD NAME A TENANT WOULD BE A ROUTE THAT COULD SHOW ANOTHER
        // BANK'S NAME. So there is one route, and it names nobody.
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> named = get(
                "/dashboard/v1/tenant/me?clientId=" + OTHER_BANK, token);

        assertThat(named.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(named.getBody())
                .as("a tenant named in the query string changes nothing")
                .doesNotContain(OTHER_BANK_NAME);
    }

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    private void insertClient(Connection connection, UUID clientId, String name)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.clients (id, name, environment, contact_email)
                VALUES (?, ?, 'SANDBOX', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        UUID userId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement(
                """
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

        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.user_roles (client_id, user_id, role)
                VALUES (?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, role);
            statement.executeUpdate();
        }
    }

    private void deleteUser(Connection connection, UUID clientId, String email)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM auth.user_roles
                WHERE client_id = ? AND user_id IN (
                    SELECT id FROM auth.users WHERE client_id = ? AND email = ?
                )
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM auth.users WHERE client_id = ? AND email = ?
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  The calls
    // -------------------------------------------------------------------------

    /**
     * Logs in and returns the access token.
     *
     * <p>A REAL login, so the token carries the tenant the server resolved — the staff
     * routes read the tenant from the token's claim, and the whole point of this file is
     * that the tenant comes from there.
     */
    private String loginAs(String email, UUID clientId) throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the fixture must produce a user who can actually log in")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    private ResponseEntity<String> get(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> post(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }
}
