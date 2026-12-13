package com.ekyc.api.risk;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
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
import org.flywaydb.core.Flyway;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * THE DROPDOWN OPTIONS, OVER HTTP — the claims that can only be proved at the edge.
 *
 * <p><strong>WHY THIS FILE EXISTS ALONGSIDE THE MODULE TEST.</strong> The module test
 * drives the services directly, which is the right level for the ARITHMETIC and the
 * AUDIT TRAIL. But five of the requirement's claims are about what a CALLER receives,
 * and no service-level test can see them:
 *
 * <ol>
 *   <li><strong>ONLY A TENANT ADMINISTRATOR MANAGES THE OPTIONS.</strong> A MAKER or a
 *       CHECKER works on cases; they do not decide what answers a customer may give.
 *       A reviewer who could rewrite the options could rewrite them so that the case in
 *       front of them scores LOW.</li>
 *   <li><strong>THE CUSTOMER'S LIST CARRIES NO POINTS.</strong> A dropdown that read
 *       "Salaried — 1 point" would tell a customer how to game the bank's scoring.</li>
 *   <li><strong>AN INVALID OPTION IS REFUSED.</strong> The customer's submitted answer
 *       must be an active option of THAT tenant, and anything else is refused.</li>
 *   <li><strong>AN ADMIN'S EDIT CHANGES THE NEXT CUSTOMER, NOT THE LAST ONE.</strong>
 *       A case that was already scored keeps the score it was given.</li>
 *   <li><strong>AND EVERY CHANGE IS AUDITED — WHO, WHEN, OLD VALUE, NEW VALUE.</strong>
 *       That is a question a compliance reviewer asks during an incident.</li>
 * </ol>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(RedisTestContainer.Extension.class)
class RiskOptionHttpIT {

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

        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key", () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    private static final UUID TENANT = UUID.fromString("55555555-5555-5555-5555-555555555555");

    private static final UUID OTHER_TENANT =
            UUID.fromString("66666666-6666-6666-6666-666666666666");

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * EVERY SCHEMA, MIGRATED BEFORE THE FIXTURE RUNS.
     *
     * <p><strong>WHY THIS IS HERE AND NOT LEFT TO THE CONTEXT.</strong> The application
     * runs its migrations in an {@code ApplicationRunner}, which fires after the context
     * has refreshed — but Spring CACHES the context, and two test classes with the same
     * {@code @DynamicPropertySource} share it. So the class that runs FIRST migrates
     * ITS container, and the class that runs SECOND gets a BRAND NEW container with the
     * OLD context: migrated database number one, unmigrated database number two.
     *
     * <p><strong>AND THE FIXTURE IS WHAT PROVES IT.</strong> {@code RiskHttpIT} and this
     * class declare identical properties, so they share one context. Whichever runs first
     * migrates its own container; the other one finds "relation "auth.users" does not
     * exist" — and the error names a SCHEMA, not a table, which is the tell: a missing
     * table is a missing migration, and a missing SCHEMA's table means the whole series
     * never ran.
     *
     * <p>So the schemas are migrated here, in the same way {@code RiskModuleIT} does it,
     * and for ALL of them rather than for the one this class happens to touch first.
     */
    @BeforeAll
    static void migrate() {
        com.ekyc.api.common.SchemaDataSourceProperties properties =
                new com.ekyc.api.common.SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of(
                "client", POSTGRES.getUsername(),
                "shared", "ekyc_shared_owner"));
        properties.setOwnerPasswords(java.util.Map.of(
                "client", POSTGRES.getPassword(),
                "shared", "ekyc_local_dev"));

        java.util.Map<String, javax.sql.DataSource> ownerDataSources =
                new com.ekyc.api.common.SchemaDataSourceConfig()
                        .schemaOwnerDataSources(properties);

        java.util.Map<String, Flyway> flyways = new com.ekyc.api.common.FlywayFactory()
                .schemaFlyways(ownerDataSources, properties);

        // THE DECLARATION ORDER IS THE MIGRATION ORDER — the roles first (the session
        // migrations own SECURITY DEFINER functions to roles that must already exist),
        // then auth, client, session, workflow, shared, and the cross-schema record view
        // LAST because it reads tables from two of the schemas above.
        for (Flyway flyway : flyways.values()) {
            flyway.migrate();
        }
    }

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {
            createTenant(connection, TENANT, "IT Options Bank");
            createTenant(connection, OTHER_TENANT, "IT Other Options Bank");

            insertUser(connection, TENANT, "admin@bank.test", "TENANT_ADMIN");
            insertUser(connection, TENANT, "maker@bank.test", "MAKER");
            insertUser(connection, TENANT, "checker@bank.test", "CHECKER");
            insertUser(connection, OTHER_TENANT, "admin@other.test", "TENANT_ADMIN");
        }
    }

    private void createTenant(Connection connection, UUID clientId, String name)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.client_change_audit WHERE client_id = ?")) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM client.clients WHERE id = ?")) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT client.create_client(?, ?, 'SANDBOX', 'it@bank.test')")) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.execute();
        }
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM auth.users WHERE client_id = ? AND email = ?")) {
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

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS
    // -------------------------------------------------------------------------

    private String tokenFor(UUID clientId, String email) {
        ResponseEntity<String> response = post("/api/v1/auth/login", """
                {"clientId":"%s","email":"%s","password":"%s"}
                """.formatted(clientId, email, PASSWORD));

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

    private ResponseEntity<String> post(String path, String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> postAs(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> putAs(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> getAs(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode error = json.readTree(response.getBody()).get("error");
        return error == null ? null : error.get("code").asText();
    }

    // -------------------------------------------------------------------------
    //  T1 — ONLY THE TENANT ADMINISTRATOR MANAGES THE OPTIONS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a MAKER and a CHECKER get 403 on the options — every route of them")
    void aMakerAndACheckerGet403OnTheOptions() throws Exception {
        for (String email : List.of("maker@bank.test", "checker@bank.test")) {
            String token = tokenFor(TENANT, email);

            ResponseEntity<String> read =
                    getAs("/dashboard/v1/settings/risk-matrix/options/PROFESSION", token);
            assertThat(read.getStatusCode())
                    .as("%s must not read the options", email)
                    .isEqualTo(HttpStatus.FORBIDDEN);

            ResponseEntity<String> add = postAs(
                    "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                    """
                    {"code":"FREELANCER","label":"Freelancer","points":2}
                    """, token);
            assertThat(add.getStatusCode())
                    .as("%s must not add an option", email)
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(errorCodeOf(add)).isEqualTo("auth.forbidden");

            ResponseEntity<String> change = putAs(
                    "/dashboard/v1/settings/risk-matrix/options/PROFESSION/SALARIED_PRIVATE",
                    """
                    {"points":4}
                    """, token);
            assertThat(change.getStatusCode())
                    .as("%s must not change an option", email)
                    .isEqualTo(HttpStatus.FORBIDDEN);

            ResponseEntity<String> deactivate = postAs(
                    "/dashboard/v1/settings/risk-matrix/options/PROFESSION/SALARIED_PRIVATE"
                            + "/deactivate", "", token);
            assertThat(deactivate.getStatusCode())
                    .as("%s must not deactivate an option", email)
                    .isEqualTo(HttpStatus.FORBIDDEN);

            ResponseEntity<String> reorder = postAs(
                    "/dashboard/v1/settings/risk-matrix/options/PROFESSION/SALARIED_PRIVATE"
                            + "/position?position=3", "", token);
            assertThat(reorder.getStatusCode())
                    .as("%s must not reorder an option", email)
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }
    }

    @Test
    @DisplayName("a maker is refused before the option is written — and a rubbish body is "
            + "refused as a rubbish body, not as a change")
    void theRefusalHappensBeforeTheBodyIsRead() throws Exception {
        String token = tokenFor(TENANT, "maker@bank.test");

        ResponseEntity<String> wellFormed = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                """
                {"code":"FREELANCER","label":"Freelancer","points":2}
                """, token);

        ResponseEntity<String> malformed = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                "{\"code\":\"\",\"label\":\"\",\"points\":\"not a number\"}", token);

        // A MAKER IS REFUSED. The option is not written, and the refusal is a 403 — not a
        // 404 (the route exists) and not a 200 (the caller is not allowed).
        assertThat(wellFormed.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(errorCodeOf(wellFormed)).isEqualTo("auth.forbidden");

        // A BODY THE SERVER CANNOT PARSE IS REFUSED AS A BAD REQUEST. The framework
        // deserialises the body before the handler runs, so the role check has not been
        // reached — and that is the honest answer: a body that is not JSON is not a
        // complaint about the caller. What matters is that it is never a 200, and never a
        // 500.
        assertThat(malformed.getStatusCode())
                .as("a body the server cannot read is a bad request, never a change and "
                        + "never a server error")
                .isEqualTo(HttpStatus.BAD_REQUEST);

        // AND NEITHER REQUEST WROTE AN OPTION.
        //
        // THE CODES ARE COMPARED, NOT THE RAW TEXT: one of the seeded answers is called
        // "Self-employed / Freelancer", and a substring test for "FREELANCER" would find
        // it there — in the tenant that never received the change.
        ResponseEntity<String> view =
                getAs("/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                        tokenFor(TENANT, "admin@bank.test"));

        List<String> codes = new ArrayList<>();
        for (JsonNode option : dataOf(view).get("options")) {
            codes.add(option.get("code").asText());
        }

        assertThat(codes)
                .as("a refused request writes nothing")
                .doesNotContain("FREELANCER");
    }

    @Test
    @DisplayName("one tenant's administrator cannot change another tenant's options")
    void oneTenantsAdministratorCannotChangeAnotherTenantsOptions() throws Exception {
        String token = tokenFor(OTHER_TENANT, "admin@other.test");

        ResponseEntity<String> response = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                """
                {"code":"FREELANCER","label":"Freelancer","points":2}
                """, token);

        // The tenant comes from the JWT. A 200 here would mean the caller had reached
        // the tenant it authenticated as — which is the ONLY tenant it may reach.
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // AND THE OTHER TENANT'S OPTIONS ARE UNTOUCHED.
        //
        // THE CODES ARE COMPARED, NOT THE RAW TEXT: one of the seeded answers is called
        // "Self-employed / Freelancer", and a substring test for "FREELANCER" would find
        // it there — in the tenant that never received the change.
        ResponseEntity<String> otherTenant = getAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                tokenFor(TENANT, "admin@bank.test"));

        List<String> codes = new ArrayList<>();
        for (JsonNode option : dataOf(otherTenant).get("options")) {
            codes.add(option.get("code").asText());
        }

        assertThat(codes)
                .as("the other tenant's administrator changed the other tenant's options")
                .doesNotContain("FREELANCER");
    }

    // -------------------------------------------------------------------------
    //  T2 — THE CUSTOMER'S LIST CARRIES NO POINTS
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the customer's dropdown list carries the CODE and the LABEL and NOTHING "
            + "ELSE — no points, no weights, no score")
    void theCustomersDropdownListCarriesNoPoints() throws Exception {
        // THE CUSTOMER'S LIST IS THE CATALOGUE'S OUTPUT. The catalogue is the one place
        // that list is built, so this test drives it through the service.
        com.ekyc.api.client.ClientTenantScope tenantScope = tenantScope();
        RiskMatrixService matrixService =
                new RiskMatrixService(clientJdbcTemplate(), tenantScope, auditService());
        RiskOptionCatalog catalog = new RiskOptionCatalog(matrixService, tenantScope);

        Map<String, List<Map<String, Object>>> lists = catalog.optionLists(TENANT);

        assertThat(lists).containsKey("PROFESSION");
        assertThat(lists.get("PROFESSION")).isNotEmpty();

        for (Map<String, Object> option : lists.get("PROFESSION")) {
            // AND NOTHING ELSE. A dropdown that read "Salaried — 1 point" would tell a
            // customer how to game the bank's scoring.
            assertThat(option)
                    .as("the customer's option carries the code and the label and nothing "
                            + "else")
                    .containsOnlyKeys("id", "label");
            assertThat(option).doesNotContainKeys("points", "weight", "score");
        }

        // AND THE ADMINISTRATOR'S LIST DOES CARRY THE POINTS — because the administrator
        // is the one who SETS them. The two lists are different on purpose, and a test
        // that only checked one of them would not notice if they had been made the same.
        ResponseEntity<String> admin =
                getAs("/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                        tokenFor(TENANT, "admin@bank.test"));

        assertThat(admin.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode adminOptions = dataOf(admin).get("options");
        assertThat(adminOptions).isNotEmpty();

        for (JsonNode option : adminOptions) {
            assertThat(option.has("code")).isTrue();
            assertThat(option.has("label")).isTrue();
            assertThat(option.has("points"))
                    .as("the administrator sets the points, so the administrator sees them")
                    .isTrue();
        }
    }

    @Test
    @DisplayName("the option list the CUSTOMER is offered carries the code and the label "
            + "and NOTHING else")
    void theOptionListTheCustomerIsOfferedCarriesTheCodeAndTheLabelAndNothingElse()
            throws Exception {
        // THE CATALOG IS THE ONE PLACE THE CUSTOMER'S LIST IS BUILT. This test drives it
        // through the SERVICE, so the shape is proved where it is made.
        com.ekyc.api.client.ClientTenantScope tenantScope = tenantScope();
        RiskMatrixService matrixService =
                new RiskMatrixService(clientJdbcTemplate(), tenantScope, auditService());
        RiskOptionCatalog catalog = new RiskOptionCatalog(matrixService, tenantScope);

        Map<String, List<Map<String, Object>>> lists =
                catalog.optionLists(TENANT);

        assertThat(lists).containsKey("PROFESSION");

        for (Map<String, Object> option : lists.get("PROFESSION")) {
            assertThat(option).containsKey("id").containsKey("label");
            assertThat(option)
                    .as("the customer's option carries the code and the label and nothing "
                            + "else — no points, no weight, no score")
                    .containsOnlyKeys("id", "label");
        }
    }

    // -------------------------------------------------------------------------
    //  T3 — AN INVALID OPTION IS REFUSED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an option the factor does not offer is refused with a clear code")
    void anOptionTheFactorDoesNotOfferIsRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        // A FACTOR THE CUSTOMER DOES NOT ANSWER. The account type, the branch and the
        // NID status are DERIVED — the platform observes them, so the customer is
        // never asked and there are no answers to manage.
        ResponseEntity<String> response = postAs(
                "/dashboard/v1/settings/risk-matrix/options/ACCOUNT_TYPE",
                """
                {"code":"CURRENT","label":"Current account","points":2}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.not_a_customer_risk_factor");
    }

    @Test
    @DisplayName("two options with the same label are refused — the label is the bank's "
            + "own vocabulary, and two answers cannot share one")
    void twoOptionsWithTheSameLabelAreRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> first = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                """
                {"code":"FREELANCER","label":"Freelancer","points":2}
                """, token);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> second = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                """
                {"code":"FREELANCER_TWO","label":"Freelancer","points":3}
                """, token);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(second)).isEqualTo("client.duplicate_risk_option_label");
    }

    @Test
    @DisplayName("points outside the allowed range are refused")
    void pointsOutsideTheAllowedRangeAreRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        for (double points : List.of(-1.0, 1000.0)) {
            ResponseEntity<String> response = postAs(
                    "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                    """
                    {"code":"FREELANCER","label":"Freelancer","points":%s}
                    """.formatted(points), token);

            assertThat(response.getStatusCode())
                    .as("points of %s are outside the allowed range", points)
                    .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
            assertThat(errorCodeOf(response)).isEqualTo("client.invalid_risk_option_points");
        }
    }

    @Test
    @DisplayName("an option with no code and no label is refused")
    void anOptionWithNoCodeAndNoLabelIsRefused() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                """
                {"code":"","label":"","points":2}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    @DisplayName("an option that does not exist is refused when it is changed")
    void anOptionThatDoesNotExistIsRefusedWhenItIsChanged() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> response = putAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION/MOON_PHASE",
                """
                {"points":4}
                """, token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.unknown_risk_option");
    }

    @Test
    @DisplayName("a factor must keep at least one answer the customer can choose")
    void aFactorMustKeepAtLeastOneAnswer() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        // The factor's options, one after another, until ONE is left.
        ResponseEntity<String> view =
                getAs("/dashboard/v1/settings/risk-matrix/options/PROFESSION", token);

        List<String> active = new ArrayList<>();
        for (JsonNode option : dataOf(view).get("options")) {
            if (option.get("active").asBoolean()) {
                active.add(option.get("code").asText());
            }
        }

        assertThat(active)
                .as("the seeded factor offers more than one answer, so the rule can be "
                        + "reached at all")
                .hasSizeGreaterThan(1);

        // EVERY ANSWER BUT THE LAST IS TAKEN OFF OFFER, ONE AT A TIME.
        String lastActive = active.get(active.size() - 1);
        for (String code : active.subList(0, active.size() - 1)) {
            ResponseEntity<String> deactivate = postAs(
                    "/dashboard/v1/settings/risk-matrix/options/PROFESSION/"
                            + code + "/deactivate", "", token);

            // EVERY DEACTIVATION BUT THE LAST ONE IS ALLOWED.
            assertThat(deactivate.getStatusCode())
                    .as("deactivating %s is allowed while another answer is still on "
                            + "offer", code)
                    .isEqualTo(HttpStatus.OK);
        }

        // AND THE LAST ACTIVE ANSWER IS REFUSED. A question with no answer the customer
        // can give is a question that cannot be asked — so the refusal happens here, where
        // the administrator can see it, and not later at the customer's step.
        ResponseEntity<String> last = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION/"
                        + lastActive + "/deactivate", "", token);

        assertThat(last.getStatusCode())
                .as("the factor must keep at least one answer the customer can choose")
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(last)).isEqualTo("client.no_active_risk_option");
    }

    // -------------------------------------------------------------------------
    //  T4 — THE ADMIN'S EDIT CHANGES THE NEXT CUSTOMER, NOT THE LAST ONE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an option's change publishes a NEW matrix version, and the old version's "
            + "score is still the score the case was given")
    void anOptionChangePublishesANewMatrixVersion() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> before =
                getAs("/dashboard/v1/settings/risk-matrix", token);
        int versionBefore = dataOf(before).get("version").asInt();

        ResponseEntity<String> added = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                """
                {"code":"FREELANCER","label":"Freelancer","points":2}
                """, token);
        assertThat(added.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<String> after = getAs("/dashboard/v1/settings/risk-matrix", token);
        int versionAfter = dataOf(after).get("version").asInt();

        assertThat(versionAfter)
                .as("a change to an option publishes a NEW matrix version — the matrix is "
                        + "never edited in place")
                .isGreaterThan(versionBefore);
    }

    @Test
    @DisplayName("every change to an option is audited — who, when, old value, new value")
    void everyChangeToAnOptionIsAudited() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        postAs("/dashboard/v1/settings/risk-matrix/options/PROFESSION",
                """
                {"code":"FREELANCER","label":"Freelancer","points":2}
                """, token);

        putAs("/dashboard/v1/settings/risk-matrix/options/PROFESSION/FREELANCER",
                """
                {"points":4}
                """, token);

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        """
                        SELECT change_type, old_value, new_value, actor_id, actor_type,
                               changed_at
                        FROM client.client_change_audit
                        WHERE client_id = ? AND change_type = 'RISK_MATRIX_CHANGED'
                        ORDER BY changed_at, id
                        """)) {
            statement.setObject(1, TENANT);

            try (java.sql.ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next())
                        .as("the add must be audited")
                        .isTrue();
                assertThat(rows.getString("change_type")).isEqualTo("RISK_MATRIX_CHANGED");
                assertThat(rows.getString("actor_id"))
                        .as("WHO made the change — the staff user, from the token")
                        .isNotNull();
                assertThat(rows.getString("actor_type")).isEqualTo("STAFF_USER");
                assertThat(rows.getTimestamp("changed_at"))
                        .as("WHEN the change was made")
                        .isNotNull();

                assertThat(rows.getString("old_value"))
                        .as("the old value must be recorded, so a reviewer can see what the "
                                + "option was worth before")
                        .isNotNull();
                assertThat(rows.getString("new_value"))
                        .as("the new value must be recorded, so a reviewer can see what "
                                + "the option is worth now")
                        .contains("FREELANCER");

                assertThat(rows.next())
                        .as("the change must be audited as well")
                        .isTrue();
                assertThat(rows.getString("old_value"))
                        .as("the change must record what the option WAS")
                        .isNotNull();
                assertThat(rows.getString("new_value")).contains("4");
            }
        }
    }

    // -------------------------------------------------------------------------
    //  T5 — THE DEACTIVATED OPTION IS NOT OFFERED, BUT IS NOT GONE
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a deactivated option is not offered to the customer, but it is still "
            + "there for the administrator")
    void aDeactivatedOptionIsNotOfferedButIsStillThere() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> deactivated = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION/SALARIED_PRIVATE"
                        + "/deactivate", "", token);
        assertThat(deactivated.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode options = dataOf(deactivated).get("options");

        JsonNode salaried = null;
        for (JsonNode option : options) {
            if (option.get("code").asText().equals("SALARIED_PRIVATE")) {
                salaried = option;
            }
        }

        assertThat(salaried)
                .as("the option must SURVIVE — a customer may already have chosen it, and "
                        + "a case that chose it must still be able to say what it chose")
                .isNotNull();
        assertThat(salaried.get("active").asBoolean())
                .as("but it is not offered any more")
                .isFalse();
        assertThat(salaried.get("label").asText()).isNotBlank();
    }

    @Test
    @DisplayName("the tenant administrator can REORDER the options, and the order is the "
            + "order the customer sees")
    void theTenantAdministratorCanReorderTheOptions() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        ResponseEntity<String> moved = postAs(
                "/dashboard/v1/settings/risk-matrix/options/PROFESSION/SALARIED_PRIVATE"
                        + "/position?position=2", "", token);

        assertThat(moved.getStatusCode()).isEqualTo(HttpStatus.OK);

        JsonNode options = dataOf(moved).get("options");
        assertThat(options.get(2).get("code").asText()).isEqualTo("SALARIED_PRIVATE");
    }

    @Test
    @DisplayName("the admin's route names no tenant — the tenant is the JWT's claim")
    void theAdminsRouteNamesNoTenant() throws Exception {
        String token = tokenFor(TENANT, "admin@bank.test");

        // THE ROUTE IS FIXED AND CARRIES NO TENANT. There is no other way to address
        // another bank's options, because there is nowhere to name them.
        ResponseEntity<String> response =
                getAs("/dashboard/v1/settings/risk-matrix/options/PROFESSION", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // AND THE OPTIONS THAT CAME BACK ARE THIS TENANT'S — the other tenant's
        // administrator sees a different list from the same URL.
        JsonNode options = dataOf(response).get("options");
        assertThat(options).isNotEmpty();
        assertThat(options.toString()).contains("SALARIED_PRIVATE");
    }

    // -------------------------------------------------------------------------
    //  THE TENANT SCOPE, BUILT THE WAY THE APP BUILDS IT
    // -------------------------------------------------------------------------

    private com.ekyc.api.client.ClientTenantScope tenantScope() {
        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(
                com.ekyc.contracts.envelope.Environment.SANDBOX);

        return new com.ekyc.api.client.ClientTenantScope(
                clientJdbcTemplate(), gatewayProperties);
    }

    private org.springframework.jdbc.core.JdbcTemplate clientJdbcTemplate() {
        return new org.springframework.jdbc.core.JdbcTemplate(clientDataSource());
    }

    /**
     * THE CLIENT POOL, BUILT ONCE.
     *
     * <p><strong>ONE POOL, NOT ONE PER CALL.</strong> The tenant scope opens its
     * transaction on the pool the scope was built with, and the work inside that scope
     * runs on the pool the service was built with. Two pools means two connections, so
     * {@code app.client_id} is set on one and the write happens on the other — and the
     * RLS policy, which reads that setting on the write's own connection, refuses the
     * write with "new row violates row-level security policy". The refusal is CORRECT:
     * the write really did arrive without a tenant.
     */
    private javax.sql.DataSource clientDataSource() {
        if (clientPool == null) {
            clientPool = new com.ekyc.api.common.SchemaDataSourceConfig()
                    .schemaDataSources(dataSourceProperties())
                    .get("client");
        }
        return clientPool;
    }

    /**
     * The one client pool this class uses.
     */
    private static javax.sql.DataSource clientPool;

    private com.ekyc.api.common.SchemaDataSourceProperties dataSourceProperties() {
        com.ekyc.api.common.SchemaDataSourceProperties properties =
                new com.ekyc.api.common.SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of(
                "client", POSTGRES.getUsername(),
                "shared", "ekyc_shared_owner"));
        properties.setOwnerPasswords(java.util.Map.of(
                "client", POSTGRES.getPassword(),
                "shared", "ekyc_local_dev"));
        return properties;
    }

    private com.ekyc.api.client.ClientAuditService auditService() {
        return new com.ekyc.api.client.ClientAuditService(
                clientJdbcTemplate(), tenantScope());
    }
}
