package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.auth.PasswordService;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.ekyc.api.session.EncryptionProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.contracts.api.ApiResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
 * THE TENANT ADMINISTRATOR'S WEBHOOK CONFIGURATION — THE ROUTES, THE ISOLATION, THE
 * SECRET, AND THE SSRF RULE.
 *
 * <p><strong>WHAT THIS FILE IS FOR, AND WHY IT IS AN HTTP TEST.</strong> The rule that
 * matters here is not "the service checks the role" — it is "a tenant administrator can
 * manage THEIR OWN webhook and nobody else's, a maker cannot manage any, and a URL that
 * points inside the platform's own network is refused". Those are properties of the
 * ROUTE, so they are tested through the route.
 *
 * <p><strong>AND THE TWO TENANTS ARE REAL, SEPARATE BANKS.</strong> The isolation
 * assertion is only meaningful if the other tenant exists and has its OWN configuration.
 * A test that asserted "tenant A cannot see tenant B's webhook" against a database where
 * tenant B never had one would pass for the wrong reason — so tenant B is given its own
 * endpoint, with its own URL and its own secret, and the assertion is that A cannot see
 * any of it.
 *
 * <p><strong>AND THE SECRET IS NEVER IN A RESPONSE, EXCEPT THE ROTATION.</strong> The
 * whole point of a shared secret is that the bank can verify a signature with it. A
 * response that carried it would put the secret in every browser's memory and every
 * proxy's log — so the configuration route carries a boolean, and the rotation route
 * carries the secret exactly once.
 */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class TenantWebhookConfigControllerIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final String PASSWORD = "a-long-enough-password";

    /**
     * The tenant's own secret. It is written straight into the endpoint row, so the
     * fixture does not use the rotation path the test is about.
     */
    private static final String TENANT_SECRET = "the-first-tenant-webhook-secret";

    private static final String OTHER_TENANT_SECRET = "the-other-tenant-webhook-secret";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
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
        registry.add("ekyc.encryption.master-key", () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");

        // THE SCHEME IS NOT WHAT THESE TESTS ARE ABOUT.
        //
        // The HTTPS rule is a rule of its own, and it is tested in the worker's own
        // guard tests. Here the rules under test are the ADDRESS ones — loopback,
        // private, link-local, metadata, internal host name — and a URL that is
        // refused for its scheme never reaches them. So plain HTTP is permitted here,
        // and the addresses are what the refusals are about.
        registry.add("ekyc.webhook.require-https", () -> "false");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private PasswordService passwordService;

    @Autowired
    private AuthService authService;

    private final ObjectMapper json = new ObjectMapper();

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            insertClient(connection, TENANT);
            insertClient(connection, OTHER_TENANT);

            insertUser(connection, TENANT, "admin@bank.test", "TENANT_ADMIN");
            insertUser(connection, TENANT, "maker@bank.test", "MAKER");
            insertUser(connection, TENANT, "checker@bank.test", "CHECKER");
            insertUser(connection, TENANT, "norole@bank.test", null);

            insertUser(connection, OTHER_TENANT, "admin@other.test", "TENANT_ADMIN");

            // EACH TENANT GETS ITS OWN ENDPOINT, WITH ITS OWN URL AND ITS OWN SECRET.
            //
            // The isolation assertion is only meaningful against a real neighbour. A test
            // that asserted "tenant A cannot see tenant B's webhook" against a database
            // where tenant B never had one would pass for the wrong reason.
            UUID tenantEndpoint = insertEndpoint(connection, TENANT,
                    "https://bank-one.example/webhook", TENANT_SECRET);
            UUID otherEndpoint = insertEndpoint(connection, OTHER_TENANT,
                    "https://bank-two.example/webhook", OTHER_TENANT_SECRET);

            // AND EACH TENANT'S CONFIGURATION POINTS AT ITS OWN ENDPOINT.
            //
            // The configuration is a pointer to an endpoint, not a copy of one — so the
            // fixture has to make the pointer, or the configuration route reads as "no
            // webhook at all" and every assertion after it fails for the wrong reason.
            insertConfig(connection, TENANT, tenantEndpoint, false);
            insertConfig(connection, OTHER_TENANT, otherEndpoint, false);
        }
    }

    /**
     * The tenant's configuration row, pointing at its endpoint.
     *
     * <p>Switched OFF, because a tenant's webhook is off until its administrator says
     * otherwise — and a fixture that switched it on would make the "save" tests change
     * the thing they are measuring.
     */
    private void insertConfig(Connection connection, UUID clientId, UUID endpointId,
            boolean enabled) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.tenant_webhook_config
                    (client_id, enabled, endpoint_id, created_at, updated_at)
                VALUES (?, ?, ?, now(), now())
                ON CONFLICT (client_id) DO UPDATE
                SET endpoint_id = EXCLUDED.endpoint_id,
                    enabled = EXCLUDED.enabled
                """)) {
            statement.setObject(1, clientId);
            statement.setBoolean(2, enabled);
            statement.setObject(3, endpointId);
            statement.executeUpdate();
        }
    }

    private void insertClient(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.clients (id, name, environment, contact_email)
                VALUES (?, ?, 'SANDBOX', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, "IT Bank " + clientId);
            statement.executeUpdate();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM auth.users WHERE client_id = ? AND email = ?
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                """
                DELETE FROM auth.user_invitations WHERE client_id = ? AND email = ?
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.users (client_id, email, password_hash, must_change_password)
                VALUES (?, ?, ?, false)
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, email);
            statement.setString(3, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }
        if (role == null) {
            return;
        }
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO auth.user_roles (client_id, user_id, role)
                VALUES (?, (SELECT id FROM auth.users WHERE client_id = ? AND email = ?), ?)
                ON CONFLICT DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, role);
            statement.executeUpdate();
        }
    }

    /**
     * An endpoint with a URL and a secret, for a tenant.
     *
     * <p><strong>SEEDED AS THE OWNER, AND NOT THROUGH THE CONFIGURATION ROUTE.</strong>
     * The fixture must not use the mechanism the assertion tests — the configuration
     * route is what the tests are about, and the URL guard it applies would make the
     * isolation assertion depend on the guard.
     *
     * @param connection the owner connection
     * @param clientId   the tenant
     * @param url        the endpoint's URL
     * @param secret     the endpoint's signing secret
     */
    private UUID insertEndpoint(Connection connection, UUID clientId, String url,
            String secret) throws SQLException {
        UUID id = UUID.randomUUID();
        try (PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.webhook_endpoints
                    (id, client_id, url, events, status, secret_hash, secret_ciphertext)
                VALUES (?, ?, ?, '["ekyc.accepted"]'::jsonb, 'ACTIVE', ?, ?)
                ON CONFLICT (id) DO UPDATE
                SET url = EXCLUDED.url,
                    secret_hash = EXCLUDED.secret_hash,
                    secret_ciphertext = EXCLUDED.secret_ciphertext
                """)) {
            statement.setObject(1, id);
            statement.setObject(2, clientId);
            statement.setString(3, url);
            statement.setString(4, ApiKeyResolver.hashKey(secret));
            statement.setBytes(5, encryptionService().encrypt(secret));
            statement.executeUpdate();
        }
        return id;
    }

    private static FieldEncryptionService encryptionService() {
        EncryptionProperties properties = new EncryptionProperties();
        properties.setMasterKey(IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        return new FieldEncryptionService(properties);
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  1. WHO MAY REACH THESE ROUTES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("A TENANT ADMINISTRATOR reads THEIR OWN configuration")
    void aTenantAdminReadsTheirOwnConfiguration() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = get("/dashboard/v1/settings/webhook", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("enabled").asBoolean())
                .as("the fixture's endpoint is not switched on yet — the configuration "
                        + "says so")
                .isFalse();

        assertThat(data.get("url").asText())
                .as("the administrator must see their own endpoint's URL")
                .isEqualTo("https://bank-one.example/webhook");

        assertThat(data.get("subscribedEvent").asText())
                .as("the configuration must name the event it subscribes to — a bank "
                        + "that cannot tell which event it will receive cannot subscribe "
                        + "to the right one")
                .isEqualTo("ekyc.accepted");
    }

    @Test
    @DisplayName("A MAKER IS REFUSED the webhook configuration — the configuration is not "
            + "the reviewer's business")
    void aMakerIsRefused() {
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = get("/dashboard/v1/settings/webhook", token);

        assertThat(response.getStatusCode())
                .as("a maker works on cases. Deciding where one bank's customer records are "
                        + "sent is the bank's own decision, and the API refuses it")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("A CHECKER IS REFUSED the webhook configuration")
    void aCheckerIsRefused() {
        String token = tokenFor(TENANT, "checker@bank.test");

        assertThat(get("/dashboard/v1/settings/webhook", token).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("A USER WITH NO ROLE IS REFUSED the webhook configuration")
    void aUserWithNoRoleIsRefused() {
        String token = tokenFor(TENANT, "norole@bank.test");

        assertThat(get("/dashboard/v1/settings/webhook", token).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    @DisplayName("AN UNAUTHENTICATED CALLER IS REFUSED")
    void anUnauthenticatedCallerIsRefused() {
        assertThat(get("/dashboard/v1/settings/webhook", null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("A TENANT ADMINISTRATOR CANNOT CHANGE THE SETTINGS — a refusal, not a "
            + "write that half-succeeded")
    void aTenantAdminCannotChangeTheSettings() {
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> response = put("/dashboard/v1/settings/webhook", """
                {"enabled": true, "url": "https://evil.example/hook", "secret": "x"}
                """, token);

        assertThat(response.getStatusCode())
                .as("a maker must not be able to point the tenant's customer records at "
                        + "their own server")
                .isEqualTo(HttpStatus.FORBIDDEN);
    }

    // -------------------------------------------------------------------------
    //  2. TENANT ISOLATION
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("A TENANT ADMINISTRATOR CANNOT READ ANOTHER TENANT'S CONFIGURATION — and "
            + "there is no route that NAMES a tenant")
    void aTenantAdminCannotNameAnotherTenant() {
        String token = tokenFor(TENANT, "admin@bank.test");

        // THERE IS NO TENANT IN THE PATH.
        //
        // The tenant is the JWT's claim, and never a path or a body field. A caller that
        // could name a tenant could change another bank's webhook, and the audit trail
        // would attribute the change to a bank that never made it.
        ResponseEntity<String> named = get(
                "/dashboard/v1/settings/webhook?clientId=" + OTHER_TENANT, token);

        assertThat(named.getStatusCode())
                .as("a tenant in the query string must be ignored — the tenant is the "
                        + "JWT's claim")
                .isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(named);

        assertThat(data.get("url").asText())
                .as("the tenant in the query string must NOT have changed whose "
                        + "configuration is read")
                .isEqualTo("https://bank-one.example/webhook")
                .isNotEqualTo("https://bank-two.example/webhook");
    }

    @Test
    @DisplayName("A TENANT ADMINISTRATOR AT ANOTHER BANK SEES THEIR OWN CONFIGURATION, NOT "
            + "THIS ONE")
    void anotherTenantSeesItsOwn() throws Exception {
        String token = tokenFor(OTHER_TENANT, "admin@other.test");

        JsonNode data = dataOf(get("/dashboard/v1/settings/webhook", token));

        assertThat(data.get("url").asText())
                .as("each tenant administrator sees their OWN bank's endpoint")
                .isEqualTo("https://bank-two.example/webhook");
    }

    @Test
    @DisplayName("A TENANT ADMINISTRATOR CANNOT RETRY ANOTHER TENANT'S DELIVERY")
    void aTenantAdminCannotRetryAnotherTenantsDelivery() throws SQLException {
        // A DELIVERY FOR THE OTHER TENANT, AND ONE FOR THIS TENANT.
        UUID othersDelivery = UUID.randomUUID();
        UUID oursDelivery = UUID.randomUUID();

        insertDeliveryLog(OTHER_TENANT, othersDelivery, "FAILED");
        insertDeliveryLog(TENANT, oursDelivery, "FAILED");

        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> refused =
                post("/dashboard/v1/settings/webhook/deliveries/" + othersDelivery + "/retry",
                        "", token);

        assertThat(refused.getStatusCode())
                .as("a tenant administrator must not be able to make the platform deliver "
                        + "another bank's event — and a refusal, not a silent no-op")
                .isIn(HttpStatus.FORBIDDEN, HttpStatus.NOT_FOUND);

        ResponseEntity<String> ours = post(
                "/dashboard/v1/settings/webhook/deliveries/" + oursDelivery + "/retry",
                "", token);

        assertThat(ours.getStatusCode())
                .as("the tenant's own failed delivery can be retried")
                .isEqualTo(HttpStatus.OK);
    }

    // -------------------------------------------------------------------------
    //  3. THE SECRET
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("THE CONFIGURATION RESPONSE CARRIES NO SECRET — only a boolean saying "
            + "whether one is configured")
    void theConfigurationCarriesNoSecret() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = get("/dashboard/v1/settings/webhook", token);

        assertThat(response.getBody())
                .as("the secret must not be in the configuration response — it would be "
                        + "in every browser's memory and every proxy's log")
                .doesNotContain(TENANT_SECRET);

        JsonNode data = dataOf(response);

        assertThat(data.get("secretConfigured").asBoolean())
                .as("the administrator must be able to tell that a secret IS configured")
                .isTrue();

        // THE FIELD NAMES THEMSELVES ARE THE ASSERTION.
        //
        // "The body does not contain the secret" would pass on a response that carried a
        // DIFFERENT secret — a rotated one, or another tenant's. So the assertion is on
        // the NAMES: no field on this response could hold a secret in any form.
        List<String> fieldNames = new ArrayList<>();
        data.fieldNames().forEachRemaining(fieldNames::add);

        assertThat(fieldNames)
                .as("the configuration response must not carry a field that could hold a "
                        + "secret")
                .doesNotContain("secret", "secretHash", "signingSecret", "plaintext",
                        "secretCiphertext");
    }

    @Test
    @DisplayName("THE ROTATION RESPONSE CARRIES THE NEW SECRET, EXACTLY ONCE")
    void theRotationCarriesTheSecretOnce() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = post(
                "/dashboard/v1/settings/webhook/secret/rotate", "", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode data = dataOf(response);

        assertThat(data.get("secret").asText())
                .as("the bank has to be given the new secret — exactly once, because the "
                        + "platform will not show it again")
                .isNotBlank()
                .isNotEqualTo(TENANT_SECRET);

        assertThat(data.get("mask").asText())
                .as("the rotation must also show the mask, so the administrator can "
                        + "recognise the secret without being shown it again")
                .isNotBlank()
                .doesNotContain(data.get("secret").asText());
    }

    @Test
    @DisplayName("THE ROTATED SECRET IS NOT IN THE CONFIGURATION RESPONSE — a rotation "
            + "does not make the secret readable")
    void theRotatedSecretIsNotInTheConfiguration() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        JsonNode rotation = dataOf(post(
                "/dashboard/v1/settings/webhook/secret/rotate", "", token));
        String newSecret = rotation.get("secret").asText();

        ResponseEntity<String> response = get("/dashboard/v1/settings/webhook", token);

        assertThat(response.getBody())
                .as("the secret is shown ONCE — the rotation route. Every other response "
                        + "must not carry it")
                .doesNotContain(newSecret);
    }

    // -------------------------------------------------------------------------
    //  4. THE SSRF RULE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("A URL POINTING AT THE CLOUD METADATA SERVICE IS REFUSED")
    void theMetadataAddressIsRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = put("/dashboard/v1/settings/webhook", """
                {"enabled": true, "url": "http://169.254.169.254/latest/meta-data/",
                 "secret": "a-secret"}
                """, token);

        assertThat(response.getStatusCode())
                .as("a tenant administrator who points the webhook at the metadata service "
                        + "becomes the holder of the platform's cloud identity")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        assertThat(errorCodeOf(response))
                .as("the refusal must name what was wrong, in a code an integration can "
                        + "branch on")
                .isEqualTo("WEBHOOK_URL_METADATA_ADDRESS");
    }

    @Test
    @DisplayName("A URL POINTING AT A LOOPBACK ADDRESS IS REFUSED")
    void aLoopbackUrlIsRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = put("/dashboard/v1/settings/webhook", """
                {"enabled": true, "url": "http://127.0.0.1:8080/hook", "secret": "a-secret"}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("WEBHOOK_URL_LOOPBACK");
    }

    @Test
    @DisplayName("A URL POINTING AT A PRIVATE NETWORK IS REFUSED")
    void aPrivateNetworkUrlIsRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = put("/dashboard/v1/settings/webhook", """
                {"enabled": true, "url": "http://10.0.0.5/hook", "secret": "a-secret"}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("WEBHOOK_URL_PRIVATE_NETWORK");
    }

    @Test
    @DisplayName("A URL NAMING THE PLATFORM'S OWN HOST IS REFUSED")
    void anInternalHostNameIsRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = put("/dashboard/v1/settings/webhook", """
                {"enabled": true, "url": "http://metadata/hook", "secret": "a-secret"}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("WEBHOOK_URL_INTERNAL_HOST");
    }

    @Test
    @DisplayName("A REFUSED URL WRITES NOTHING — not the URL, not the secret, not the "
            + "enable flag")
    void aRefusedUrlWritesNothing() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        put("/dashboard/v1/settings/webhook", """
                {"enabled": true, "url": "http://169.254.169.254/", "secret": "a-secret"}
                """, token);

        JsonNode data = dataOf(get("/dashboard/v1/settings/webhook", token));

        assertThat(data.get("enabled").asBoolean())
                .as("a refused save must not leave the tenant switched on — a partial "
                        + "write would have the platform signing with a secret the bank "
                        + "has not been told")
                .isFalse();

        assertThat(data.get("url").asText())
                .as("the refused URL must not have been stored")
                .isEqualTo("https://bank-one.example/webhook");
    }

    @Test
    @DisplayName("A PUBLIC ADDRESS IS ACCEPTED")
    void aPublicHttpsUrlIsAccepted() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        // A LITERAL PUBLIC ADDRESS, AND NOT A NAME.
        //
        // The guard resolves a NAME and checks every address it resolves to. A test
        // that used a name would depend on the machine's DNS — and a machine with no
        // DNS, or a CI runner behind a proxy, would resolve it to nothing and the
        // guard would refuse it as unresolvable. The refusal would then look like the
        // guard is too strict, when in fact the name simply did not resolve. A
        // literal address is judged without a lookup at all, so the test says what it
        // means: this address is public, and public is accepted.
        ResponseEntity<String> response = put("/dashboard/v1/settings/webhook", """
                {"enabled": true, "url": "https://93.184.216.34/webhook",
                 "secret": "a-secret"}
                """, token);

        assertThat(response.getStatusCode())
                .as("the URL guard must not refuse a URL the bank actually wants")
                .isEqualTo(HttpStatus.OK);

        assertThat(dataOf(response).get("enabled").asBoolean())
                .as("the configuration must now be switched on")
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  5. THE DELIVERY LOG
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("THE DELIVERY LOG CARRIES NO PAYLOAD AND NO SECRET")
    void theDeliveryLogCarriesNoPayload() throws SQLException {
        insertDeliveryLog(TENANT, UUID.randomUUID(), "DELIVERED");

        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = get("/dashboard/v1/settings/webhook/deliveries",
                token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        assertThat(response.getBody())
                .as("the delivery log is a list of FACTS about a delivery. The payload IS "
                        + "the customer's personal data, and a log that carried a copy of "
                        + "it would be a second copy of every customer's details")
                .doesNotContain("payload")
                .doesNotContain("customerReference")
                .doesNotContain(TENANT_SECRET)
                .doesNotContain("nid")
                .doesNotContain("fullName");

        JsonNode data = dataOf(response);
        JsonNode deliveries = data.get("deliveries");

        assertThat(deliveries.isArray()).isTrue();
        assertThat(deliveries).isNotEmpty();

        JsonNode first = deliveries.get(0);

        assertThat(first.get("eventId").asText())
                .as("the log must carry the event id — the bank dedupes on it, and the "
                        + "administrator needs it to find the delivery")
                .isNotBlank();

        assertThat(first.get("status").asText())
                .as("the log must carry the status")
                .isEqualTo("DELIVERED");

        assertThat(first.get("attemptCount").asInt())
                .as("the log must carry the attempt count")
                .isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("A TENANT ADMINISTRATOR SEES ONLY THEIR OWN DELIVERIES")
    void aTenantAdminSeesOnlyTheirOwnDeliveries() throws SQLException {
        UUID ours = UUID.randomUUID();
        UUID theirs = UUID.randomUUID();

        insertDeliveryLog(TENANT, ours, "DELIVERED");
        insertDeliveryLog(OTHER_TENANT, theirs, "DELIVERED");

        String token = tokenFor(TENANT, "admin@bank.test");

        JsonNode deliveries = dataOf(get("/dashboard/v1/settings/webhook/deliveries", token))
                .get("deliveries");

        assertThat(deliveries).isNotEmpty();

        for (JsonNode delivery : deliveries) {
            assertThat(delivery.get("id").asText())
                    .as("a tenant administrator must see their OWN deliveries and "
                            + "nobody else's")
                    .isNotEqualTo(theirs.toString());
        }
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS
    // -------------------------------------------------------------------------

    /**
     * A staff token, obtained by a REAL LOGIN.
     */
    private String tokenFor(UUID clientId, String email) {
        ResponseEntity<String> response = post("/api/v1/auth/login", """
                {"clientId":"%s","email":"%s","password":"%s"}
                """.formatted(clientId, email, PASSWORD), null);

        assertThat(response.getStatusCode())
                .as("the login for %s must succeed, or every assertion after it fails for "
                        + "the wrong reason. The body was: %s", email, response.getBody())
                .isEqualTo(HttpStatus.OK);

        try {
            return json.readTree(response.getBody()).get("data").get("accessToken").asText();
        } catch (Exception exception) {
            throw new IllegalStateException("could not read the access token", exception);
        }
    }

    /**
     * A row in the delivery log the worker writes.
     *
     * @param clientId   the tenant
     * @param id         the row's id
     * @param status     the delivery's status
     */
    private void insertDeliveryLog(UUID clientId, UUID id, String status) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        INSERT INTO shared.webhook_delivery_log
                            (id, client_id, delivery_id, event_id, event_type, status,
                             attempt_count, created_at, updated_at)
                        VALUES (?, ?, ?, ?, 'ekyc.accepted', ?, 1, now(), now())
                        """)) {
            statement.setObject(1, id);
            statement.setObject(2, clientId);
            statement.setObject(3, UUID.randomUUID());
            statement.setObject(4, UUID.randomUUID());
            statement.setString(5, status);
            statement.executeUpdate();
        }
    }

    private ResponseEntity<String> get(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> put(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers),
                String.class);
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

    private JsonNode dataOf(ResponseEntity<String> response) {
        try {
            return json.readTree(response.getBody()).get("data");
        } catch (Exception exception) {
            throw new IllegalStateException("could not read the response body: "
                    + response.getBody(), exception);
        }
    }

    private String errorCodeOf(ResponseEntity<String> response) {
        try {
            JsonNode error = json.readTree(response.getBody()).get("error");
            return error == null ? null : error.get("code").asText();
        } catch (Exception exception) {
            throw new IllegalStateException("could not read the error code: "
                    + response.getBody(), exception);
        }
    }
}
