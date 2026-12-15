package com.ekyc.api.session.dashboard;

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
 * Proves that the tenant administrator's "Create link" button answers a REFUSAL and never
 * a platform fault.
 *
 * <p><strong>THE BUG THIS FILE EXISTS FOR.</strong> A tenant administrator clicked "Start
 * session" → "Create link" and the console said:
 *
 * <pre>
 *   The link could not be created. An unexpected error occurred.
 *   Quote the requestId when reporting this.
 * </pre>
 *
 * <p>That is the global catch-all's answer, and it says "the platform is broken". The
 * platform was not broken. The tenant had never published a configuration version, so the
 * session had nothing to pin to, and the platform had a well-designed refusal for it —
 * {@code SessionExceptions.NoPublishedConfigVersion}, answered
 * {@code 422 session.no_published_config_version} with a message that says "publish a
 * configuration version before starting a journey".
 *
 * <p><strong>THE REFUSAL WAS SWALLOWED BY AN ADVICE SCOPE LIST.</strong>
 * {@code SessionExceptionHandler} declared
 * {@code @RestControllerAdvice(assignableTypes = SessionController.class)}. The
 * dashboard's session door is a DIFFERENT controller — it lives in
 * {@code session/dashboard} — and {@code assignableTypes} is not a filter, it is the
 * advice's <strong>applicability</strong>. So the dashboard route got <strong>no session
 * advice at all</strong>, its designed refusal fell through to the catch-all, and the
 * answer was {@code 500 request.failed}.
 *
 * <p>The API-key route has always answered 422 for the identical condition, because
 * {@code SessionController} <em>is</em> in the list. One door told the truth and the other
 * did not.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST OF THE HANDLER.</strong>
 * The handler was always correct. The defect was a list of class names in an annotation,
 * and a unit test of the handler's methods proves the handler BUILDS a response — it
 * proves nothing about whether the handler is ever REACHED. The only thing that can tell
 * the two apart is a request that travels the whole chain: filter, security chain,
 * dispatcher, advice. So every test here goes over real HTTP.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class DashboardSessionRefusalIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String PASSWORD = "a-long-enough-password";

    /**
     * A bank that has published a configuration version and can start a journey.
     */
    private static final UUID CONFIGURED_BANK =
            UUID.fromString("77777777-7777-7777-7777-777777777777");

    /**
     * A bank that has NEVER published a configuration version.
     *
     * <p><strong>THIS IS THE TENANT THE BUG WAS MEASURED ON.</strong> Every tenant with
     * zero published configuration versions answered 500; every tenant with at least one
     * answered 201. That correlation is what identified the cause, and this fixture makes
     * the same shape reproducible.
     */
    private static final UUID UNCONFIGURED_BANK =
            UUID.fromString("88888888-8888-8888-8888-888888888888");

    private static final String CONFIGURED_ADMIN = "refusal.configured@bank.test";

    private static final String UNCONFIGURED_ADMIN = "refusal.unconfigured@bank.test";

    /**
     * The web base URL the platform is configured with for this run.
     *
     * <p><strong>SET EXPLICITLY, SO THE LINK'S ORIGIN IS PROVABLE.</strong> The default is
     * {@code http://localhost:5173}, and a test that asserted the default would pass
     * whether or not the property was honoured. This value is NOT the default, so an
     * assertion on it can only pass if the property was actually read.
     */
    private static final String WEB_BASE_URL = "https://bank.example.test";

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

        // THE CONFIGURED ORIGIN. The platform builds the customer's link from this.
        registry.add("ekyc.session.web-base-url", () -> WEB_BASE_URL);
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

            insertClient(connection, CONFIGURED_BANK, "Configured Bank");
            insertClient(connection, UNCONFIGURED_BANK, "Unconfigured Bank");

            clearUsers(connection);
            clearSessions(connection);

            // ONLY THE CONFIGURED BANK GETS A PUBLISHED VERSION. The other one has none,
            // on purpose — that is the tenant the bug was measured on.
            insertPublishedConfig(connection, CONFIGURED_BANK);

            insertUser(connection, CONFIGURED_BANK, CONFIGURED_ADMIN, "TENANT_ADMIN");
            insertUser(connection, UNCONFIGURED_BANK, UNCONFIGURED_ADMIN, "TENANT_ADMIN");
        }
    }

    private void clearUsers(Connection connection) throws SQLException {
        for (UUID clientId : List.of(CONFIGURED_BANK, UNCONFIGURED_BANK)) {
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
                "DELETE FROM session.session_steps WHERE client_id IN (?, ?)")) {
            statement.setObject(1, CONFIGURED_BANK);
            statement.setObject(2, UNCONFIGURED_BANK);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM session.kyc_sessions WHERE client_id IN (?, ?)")) {
            statement.setObject(1, CONFIGURED_BANK);
            statement.setObject(2, UNCONFIGURED_BANK);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.client_change_audit WHERE client_id IN (?, ?)")) {
            statement.setObject(1, CONFIGURED_BANK);
            statement.setObject(2, UNCONFIGURED_BANK);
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
            statement.setObject(3, email);
            statement.setObject(4, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO auth.user_roles (client_id, user_id, role) VALUES (?, ?, ?)")) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setObject(3, role);
            statement.executeUpdate();
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  The bug
    // -------------------------------------------------------------------------

    /**
     * THE REPRODUCING TEST. It fails before the fix and passes after it.
     *
     * <p><strong>BEFORE THE FIX.</strong> The advice's scope list did not name the
     * dashboard's controller, so the refusal fell through to the global catch-all and the
     * answer was {@code 500 request.failed / "An unexpected error occurred. Quote the
     * requestId when reporting this."} — the message the bank administrator was shown.
     *
     * <p><strong>AFTER THE FIX.</strong> The answer is {@code 422}, with the code the
     * platform already had for this exact condition and a message that says what to do.
     */
    @Test
    @DisplayName("a bank with no published configuration is a 422 that says so, not a 500")
    void aBankWithNoPublishedConfigurationIsAFourTwentyTwoNotAFiveHundred() throws Exception {
        String token = loginAs(UNCONFIGURED_ADMIN, UNCONFIGURED_BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-NOCONFIG\"}", token);

        assertThat(response.getStatusCode())
                .as("a bank that has not published a configuration has broken a RULE, and a "
                        + "rule is not a platform fault — the answer must not be a 500")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .as("the code is what the console branches on, and it is the one the "
                        + "API-key route has always returned for the identical condition")
                .isEqualTo("session.no_published_config_version");

        assertThat(response.getBody())
                .as("the message must tell the administrator WHAT TO DO — publish a "
                        + "configuration version — and must not say the platform is broken")
                .contains("published configuration version")
                .doesNotContain("An unexpected error occurred")
                .doesNotContain("request.failed");
    }

    /**
     * The refusal keeps the requestId, so a bank can quote it.
     *
     * <p><strong>THE GENERIC 500 ALSO QUOTED ONE, BUT IT QUOTED IT AS A FAULT.</strong> The
     * point of this assertion is that the ANSWER — a rule the bank broke — still comes
     * back with the correlation id, so the same support conversation works either way.
     */
    @Test
    @DisplayName("the refusal keeps the requestId")
    void theRefusalKeepsTheRequestId() throws Exception {
        String token = loginAs(UNCONFIGURED_ADMIN, UNCONFIGURED_BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-NOCONFIG-ID\"}", token);

        JsonNode body = json.readTree(response.getBody());

        assertThat(body.get("requestId"))
                .as("every answer carries the correlation id, refusal or success")
                .isNotNull();
        assertThat(body.get("requestId").asText()).isNotBlank();
    }

    /**
     * The refusal does NOT leak the handoff code or a link.
     *
     * <p><strong>THE REFUSAL HAPPENS BEFORE A LINK EXISTS, AND THAT MUST STAY TRUE.</strong>
     * A refusal that carried a link would be a refusal that handed out a credential.
     */
    @Test
    @DisplayName("the refusal carries NO handoff link and NO code")
    void theRefusalCarriesNoHandoffLinkAndNoCode() throws Exception {
        String token = loginAs(UNCONFIGURED_ADMIN, UNCONFIGURED_BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-NOCONFIG-NOLINK\"}", token);

        assertThat(response.getBody())
                .doesNotContain("?code=")
                .doesNotContain("handoffUrl");
    }

    // -------------------------------------------------------------------------
    //  The same refusal on the API-key door — the two must agree
    // -------------------------------------------------------------------------

    /**
     * THE CONTROL CASE: THE SAME CONDITION ON THE OTHER DOOR.
     *
     * <p><strong>WHY THIS IS HERE AND NOT IN THE ERROR-MAPPING FILE.</strong> The two
     * doors create the same session through the same service, so a bank that gets
     * 422 on one and 500 on the other has two implementations of "create a session" that
     * have drifted. This test asserts they agree.
     *
     * <p>And it is the control case in the D140 sense: the API-key door was always
     * correct, so it says what the FIXED dashboard door must say. A fix that made the
     * dashboard answer 422 with a DIFFERENT code would pass a dashboard-only test and
     * fail this one.
     */
    @Test
    @DisplayName("the API-key door refuses the same condition with the same code")
    void theApiKeyDoorRefusesTheSameConditionWithTheSameCode() throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", "ek_test_refusal_key_000000000000001");

        insertApiKey(UNCONFIGURED_BANK, "ek_test_refusal_key_000000000000001");

        ResponseEntity<String> response = rest.exchange("/api/v1/kyc-sessions",
                HttpMethod.POST,
                new HttpEntity<>("{\"customerReference\":\"REF-APIKEY-NOCONFIG\"}", headers),
                String.class);

        assertThat(response.getStatusCode())
                .as("the two doors create the same session, so they must answer the same "
                        + "refusal the same way")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .isEqualTo("session.no_published_config_version");
    }

    // -------------------------------------------------------------------------
    //  A published version with no steps in it
    // -------------------------------------------------------------------------

    /**
     * A published version with an EMPTY module set is a 422 with its OWN code.
     *
     * <p><strong>THIS EXCEPTION HAD NO HANDLER ANYWHERE, AND THAT WAS A 500 ON BOTH
     * DOORS.</strong> A bank that published a journey with no steps in it — which the
     * publish-time validation refuses, but which can still reach the table by another
     * route — was told the platform was broken, when the truth was that its
     * configuration needed a step.
     *
     * <p><strong>AND IT GETS ITS OWN CODE, NOT THE NO-CONFIG ONE.</strong> The two need
     * different fixes: one sends the bank to the publish button, the other to the
     * configuration editor. One code for both would send half the callers to the wrong
     * screen.
     */
    @Test
    @DisplayName("a published configuration with no steps is a 422 with its own code")
    void aPublishedConfigurationWithNoStepsIsAFourTwentyTwoWithItsOwnCode() throws Exception {
        // A PUBLISHED VERSION WITH NO MODULE ROWS AT ALL.
        try (Connection connection = ownerConnection()) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM client.module_config WHERE client_id = ?")) {
                statement.setObject(1, CONFIGURED_BANK);
                statement.executeUpdate();
            }
        }

        String token = loginAs(CONFIGURED_ADMIN, CONFIGURED_BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-NOSTEPS\"}", token);

        assertThat(response.getStatusCode())
                .as("a journey with no steps is a refusal with a remedy, not a fault")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .as("the code must be its OWN, because the two conditions need different "
                        + "fixes — one sends the bank to the publish button, the other to "
                        + "the configuration editor")
                .isEqualTo("session.published_config_has_no_modules");

        assertThat(response.getBody())
                .contains("no steps")
                .doesNotContain("An unexpected error occurred");
    }

    // -------------------------------------------------------------------------
    //  The configured base URL
    // -------------------------------------------------------------------------

    /**
     * The link is built from the CONFIGURED web base URL.
     *
     * <p><strong>THE ASSERTED ORIGIN IS NOT THE DEFAULT.</strong> The default is
     * {@code http://localhost:5173}. A test that asserted the default would pass whether
     * or not the property was read — and the property is what a bank's deployment sets,
     * so it is the thing that has to be proved.
     */
    @Test
    @DisplayName("the link is built from the configured web base URL")
    void theLinkIsBuiltFromTheConfiguredWebBaseUrl() throws Exception {
        String token = loginAs(CONFIGURED_ADMIN, CONFIGURED_BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-BASEURL\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        assertThat(dataOf(response).get("handoffUrl").asText())
                .as("the link the administrator sends must open the bank's OWN web app, not "
                        + "the default on the developer's machine")
                .startsWith(WEB_BASE_URL + "/flow/");
    }

    /**
     * The link opens the journey at STEP ONE.
     *
     * <p><strong>THE LINK CARRIES THE SESSION'S ID, AND THE JOURNEY STARTS AT THE FIRST
     * STEP.</strong> The customer's first screen is the phone number and the OTP — that is
     * what the session's pinned steps say, and the link must land them there rather than
     * on a page that asks them to choose something.
     */
    @Test
    @DisplayName("the link carries the session and the session starts at the phone step")
    void theLinkCarriesTheSessionAndTheSessionStartsAtThePhoneStep() throws Exception {
        String token = loginAs(CONFIGURED_ADMIN, CONFIGURED_BANK);

        ResponseEntity<String> response = post("/dashboard/v1/kyc-sessions",
                "{\"customerReference\":\"REF-STEPONE\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.CREATED);

        JsonNode data = dataOf(response);
        String sessionId = data.get("sessionId").asText();
        String handoffUrl = data.get("handoffUrl").asText();

        assertThat(handoffUrl)
                .as("the link carries the session it opens")
                .contains("/flow/" + sessionId);

        // THE FIRST PINNED STEP IS THE PHONE STEP. The session pins the journey, and the
        // link has to land the customer on its first step — the phone number and the OTP.
        assertThat(firstPinnedStep(CONFIGURED_BANK, sessionId))
                .as("the customer's journey starts at the phone step, and the session must "
                        + "say so")
                .isEqualTo("PHONE_OTP");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The session's first pinned step.
     */
    private String firstPinnedStep(UUID clientId, String sessionId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT step_type FROM session.session_steps
                        WHERE client_id = ? AND session_id = ?::uuid
                        ORDER BY position
                        LIMIT 1
                        """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, UUID.fromString(sessionId));
            try (java.sql.ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? resultSet.getString(1) : null;
            }
        }
    }

    private void insertApiKey(UUID clientId, String plaintext) {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO client.api_keys
                            (id, client_id, key_prefix, key_hash, environment, status)
                        VALUES (?, ?, ?, ?, 'SANDBOX', 'ACTIVE')
                        ON CONFLICT (key_hash) DO UPDATE SET status = 'ACTIVE'
                        """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, plaintext.substring(0, 12));
            statement.setString(4, com.ekyc.api.gateway.ApiKeyResolver.hashKey(plaintext));
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("could not insert the api key fixture", exception);
        }
    }

    /**
     * Logs in and returns the access token.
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

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }
}
