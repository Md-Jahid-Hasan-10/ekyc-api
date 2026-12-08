package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import com.ekyc.api.common.IntegrationTestSecrets;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import com.ekyc.api.common.RedisTestContainer;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves task 4.9 end to end: the CSP header names EXACTLY the tenant's allowed origins,
 * read from the real database, on a real request, with a real tenant.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The unit test
 * ({@code FrameAncestorsInterceptorTest}) builds the policy by hand and calls
 * {@code buildPolicy} directly. That proves the policy is CORRECT. It proves nothing about
 * whether the policy ever REACHES a response.
 *
 * <p>And it does not reach one — which is exactly what happened. The unit test was 22/22
 * green while the live service emitted <strong>no CSP header at all</strong> on any
 * response. The interceptor was built, registered, and correct, and the header was still
 * absent, because the interceptor's tenant lookup requires a request that carries a tenant,
 * and no endpoint carries one yet.
 *
 * <p><strong>THE FINDING, AND IT IS A REAL ONE.</strong> There is no controller on
 * {@code /api/v1/**} or {@code /verify/v1/**} yet — those arrive with the auth module
 * (task 4.12) and the client module (task 4.14). The only controller in the application
 * is the internal probe, and the internal route is network-gated and establishes NO tenant.
 *
 * <p>So at the moment, on the live service:
 *
 * <ul>
 *   <li>{@code /api/v1/probe} with a valid API key — the tenant IS established, but there
 *       is NO HANDLER, so the response is 404 and {@code postHandle} NEVER RUNS.</li>
 *   <li>{@code /internal/tenant} — there IS a handler, so {@code postHandle} runs, but the
 *       route carries no tenant, so the policy is the strict default with no
 *       {@code frame-ancestors} directive.</li>
 * </ul>
 *
 * <p>Both produce no useful header. That is not a defect in the interceptor's logic — it
 * is the shape of the application at this point in the build. This test closes the gap by
 * bringing its own controller on a path the API key filter covers, and asserts the header
 * that a real request really produces.
 *
 * <p><strong>WHY THE CONTROLLER IS AT {@code /api/v1/**} AND NOT SOMEWHERE ELSE.</strong>
 * Because the tenant has to come from a CREDENTIAL, and the credential has to be one the
 * platform actually issues: an API key, resolved through {@link ApiKeyResolver} against the
 * real {@code client.api_keys} table. The interceptor reads the tenant from the
 * {@code SecurityContextHolder}, which the API key filter populates. So this test creates a
 * client, an API key and a {@code client_settings} row, and then presents the key.
 *
 * <p><strong>WHY THE SETTINGS ARE READ THROUGH THE REAL DATABASE AND NOT A STUB.</strong> A
 * stubbed resolver would prove the interceptor works with a list of strings. It would not
 * prove that the list is the tenant's — that the RLS policy on {@code client.client_settings}
 * actually lets the right tenant read its own row and the wrong tenant read nothing. The
 * resolver runs as {@code ekyc_client_app} against the real schema, so the query in
 * {@link FrameOriginSettingsResolver} is the query that runs in production.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@Import(FrameAncestorsIT.ProbeConfiguration.class)

@ExtendWith(RedisTestContainer.Extension.class)
class FrameAncestorsIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        // The encryption master key. The service decodes it in its constructor, so a
        // missing key refuses the boot.
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
    }

    /** The tenant WITH configured frame origins. */
    private static final UUID TENANT_WITH_ORIGINS = UUID.fromString("11111111-1111-1111-1111-111111111111");

    /** The tenant WITHOUT configured frame origins — it has no settings row at all. */
    private static final UUID TENANT_WITHOUT_ORIGINS = UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final String KEY_WITH_ORIGINS = "it-frame-key-with-origins";

    private static final String KEY_WITHOUT_ORIGINS = "it-frame-key-without-origins";

    @Autowired
    private TestRestTemplate rest;

    @BeforeEach
    void seedTheTenants() {
        // Direct JDBC as the container's superuser.
        //
        // The injected JdbcTemplate is the PRIMARY one, which is bound to the `shared`
        // schema's application role — a role with USAGE on `shared` and nothing else. It
        // cannot INSERT into `client.clients` at all, and the measured error was
        // "permission denied for schema client".
        //
        // The seed is a FIXTURE, not application behaviour: the application never inserts
        // a client this way, and the test is not asserting anything about how a client is
        // created. So it uses the fixture credentials.
        try (java.sql.Connection connection = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {

            insertClient(connection, TENANT_WITH_ORIGINS, "IT Bank With Origins");
            insertClient(connection, TENANT_WITHOUT_ORIGINS, "IT Bank Without Origins");

            // Tenant A's configured origins. This is the row the resolver reads.
            try (java.sql.PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO client.client_settings (client_id, allowed_frame_origins)
                    VALUES (?, ?::jsonb)
                    ON CONFLICT (client_id) DO UPDATE
                        SET allowed_frame_origins = EXCLUDED.allowed_frame_origins
                    """)) {
                statement.setObject(1, TENANT_WITH_ORIGINS);
                statement.setString(2, "[\"https://bank.example.com\", \"https://portal.example.com\"]");
                statement.executeUpdate();
            }

            // Tenant B gets NO settings row. It has configured nothing, which is the case
            // the hard rule is about — the interceptor must emit NO directive, not '*'.

            insertApiKey(connection, TENANT_WITH_ORIGINS, KEY_WITH_ORIGINS);
            insertApiKey(connection, TENANT_WITHOUT_ORIGINS, KEY_WITHOUT_ORIGINS);
        } catch (java.sql.SQLException exception) {
            throw new IllegalStateException("could not seed the tenant fixtures", exception);
        }
    }

    private void insertClient(java.sql.Connection connection, UUID clientId, String name)
            throws java.sql.SQLException {
        try (java.sql.PreparedStatement statement = connection.prepareStatement(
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

    private void insertApiKey(java.sql.Connection connection, UUID clientId, String plaintextKey)
            throws java.sql.SQLException {
        try (java.sql.PreparedStatement statement = connection.prepareStatement(
                """
                INSERT INTO client.api_keys (client_id, key_prefix, key_hash, environment, status)
                VALUES (?, ?, ?, 'SANDBOX', 'ACTIVE')
                ON CONFLICT (key_hash) DO UPDATE SET status = 'ACTIVE'
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, plaintextKey.substring(0, 12));
            statement.setString(3, ApiKeyResolver.hashKey(plaintextKey));
            statement.executeUpdate();
        }
    }

    @Test
    @DisplayName("a tenant WITH origins gets exactly those origins on the real response")
    void aTenantWithOriginsGetsExactlyThoseOrigins() {
        ResponseEntity<String> response = getWithKey("/api/v1/it/probe", KEY_WITH_ORIGINS);

        assertThat(response.getStatusCode().value())
                .as("the request must reach the handler — a 404 would mean postHandle never "
                        + "ran and the header would be absent for a reason that has nothing to "
                        + "do with the policy")
                .isEqualTo(200);

        String policy = response.getHeaders()
                .getFirst(FrameAncestorsInterceptor.CSP_HEADER);

        assertThat(policy)
                .as("the header must name the tenant's own origins and nothing else. All "
                        + "response headers were: " + response.getHeaders())
                .isEqualTo("default-src 'self'; object-src 'none'; base-uri 'self'; "
                        + "frame-ancestors 'self' https://bank.example.com "
                        + "https://portal.example.com");

        assertThat(policy)
                .as("the wildcard is the one thing this rule exists to prevent")
                .doesNotContain("*")
                .doesNotContain("unsafe-inline")
                .doesNotContain("unsafe-eval");
    }

    @Test
    @DisplayName("a tenant WITHOUT origins gets NO frame-ancestors directive at all")
    void aTenantWithoutOriginsGetsNoFrameAncestorsDirective() {
        ResponseEntity<String> response = getWithKey("/api/v1/it/probe", KEY_WITHOUT_ORIGINS);

        assertThat(response.getStatusCode().value()).isEqualTo(200);

        String policy = response.getHeaders()
                .getFirst(FrameAncestorsInterceptor.CSP_HEADER);

        assertThat(policy)
                .as("an empty allow-list means NOBODY may frame the flow — the default-src "
                        + "'self' fallback is what blocks it")
                .contains("default-src 'self'")
                .doesNotContain("frame-ancestors");

        assertThat(policy)
                .as("the empty list must not fall back to '*'")
                .doesNotContain("*");
    }

    /**
     * A request with NO tenant gets the strict policy — and the header is there even though
     * the request was REFUSED.
     *
     * <p><strong>THIS ASSERTION WAS WRONG, AND IT WAS WRONG IN A DANGEROUS DIRECTION (D148).</strong>
     * It used to assert that the CSP header was <strong>null</strong> on a 401, with the
     * reasoning: *"The filter refused before the dispatcher, so the interceptor never ran and
     * there is no CSP header. That is correct: a refused request is never framed."*
     *
     * <p><strong>THE PREMISE WAS TRUE AND THE CONCLUSION WAS FALSE.</strong> The
     * interceptor really does not run on a refused request — it runs inside the dispatcher,
     * and the security chain short-circuits before the dispatcher. But "no policy" is not
     * "not framed". A refusal with no {@code Content-Security-Policy} is a response the
     * browser will happily render in whatever context the attacker puts it in, and a 401
     * page is exactly the kind of response an attacker wants to frame — to overlay a fake
     * login form on the bank's own domain.
     *
     * <p><strong>IT WAS MEASURED, NOT ASSUMED.</strong> The task 10.6 scan found the CSP
     * absent from every 401 and every 404, and the fix is
     * {@code ContentSecurityPolicyFilter} — a servlet filter, which runs on the way in and
     * so covers every response the service produces, whoever produced it.
     *
     * <p>The strict policy is the right value here: it is the policy for a request whose
     * tenant is not known, and a request refused by the security chain never established
     * one.
     */
    @Test
    @DisplayName("a request with NO tenant gets the strict policy, even on a refusal")
    void aRequestWithNoTenantGetsTheStrictPolicy() {
        ResponseEntity<String> response = rest.getForEntity("/api/v1/it/probe", String.class);

        // No credential at all — the API key filter refuses it before any handler runs.
        assertThat(response.getStatusCode().value()).isEqualTo(401);

        String policy = response.getHeaders()
                .getFirst(FrameAncestorsInterceptor.CSP_HEADER);

        assertThat(policy)
                .as("a refused request is still a response a browser will render, and it is "
                        + "exactly the one an attacker would want to frame")
                .isNotNull()
                .contains("default-src 'self'")
                .contains("object-src 'none'")
                .contains("base-uri 'self'")
                .doesNotContain("frame-ancestors");
    }

    @Test
    @DisplayName("the two tenants get DIFFERENT policies — the header is per-tenant")
    void theTwoTenantsGetDifferentPolicies() {
        String withOrigins = getWithKey("/api/v1/it/probe", KEY_WITH_ORIGINS)
                .getHeaders().getFirst(FrameAncestorsInterceptor.CSP_HEADER);
        String withoutOrigins = getWithKey("/api/v1/it/probe", KEY_WITHOUT_ORIGINS)
                .getHeaders().getFirst(FrameAncestorsInterceptor.CSP_HEADER);

        assertThat(withOrigins).isNotNull();
        assertThat(withoutOrigins).isNotNull();

        assertThat(withOrigins)
                .as("the header must depend on the tenant, not on the request or the process")
                .isNotEqualTo(withoutOrigins);
    }

    private ResponseEntity<String> getWithKey(String path, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.add("X-API-Key", key);
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    /**
     * A controller on the API-key path.
     *
     * <p>The application has no controller on {@code /api/v1/**} yet — the auth module
     * (task 4.12) and the client module (task 4.14) bring those. This one exists so the
     * interceptor can be exercised on a request that carries a real tenant, because
     * {@code postHandle} only runs when a handler runs.
     */
    @RestController
    static class ProbeController {

        @GetMapping("/api/v1/it/probe")
        public String probe() {
            return "ok";
        }
    }

    @TestConfiguration
    static class ProbeConfiguration {

        @Bean
        ProbeController probeController() {
            return new ProbeController();
        }
    }
}
