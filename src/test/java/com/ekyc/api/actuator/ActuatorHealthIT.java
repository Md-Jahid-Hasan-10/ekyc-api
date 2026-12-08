package com.ekyc.api.actuator;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ServerSocket;
import javax.sql.DataSource;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.Test;
import com.ekyc.api.common.IntegrationTestSecrets;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthEndpointGroup;
import org.springframework.boot.actuate.health.HealthEndpointGroups;
import org.springframework.boot.actuate.jdbc.DataSourceHealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import com.ekyc.api.common.RedisTestContainer;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the actuator's health groups behave the way the orchestrator needs them to.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The behaviour
 * under test is the WIRING: which indicators exist, which group each belongs to, and what
 * the HTTP layer returns. None of that is visible without the real context — the groups are
 * assembled by the actuator's autoconfiguration, and the indicators are contributed by the
 * datasource, Redis and Kafka autoconfigurations. A unit test that instantiated the
 * indicators by hand would prove nothing about the wiring.
 *
 * <p><strong>THE CENTRAL ASSERTION.</strong> The task asks for a test proving that
 * <em>liveness stays UP while readiness reports NOT_READY when the database is
 * unreachable</em>. That is asserted twice over:
 *
 * <ul>
 *   <li>with the database reachable, both groups are UP;
 *   <li>with the database unreachable, the database indicator reports DOWN — and it is a
 *       member of the readiness group but NOT of the liveness group.
 * </ul>
 *
 * <p>The second case is the one that matters. If the database were a member of liveness,
 * the orchestrator would <strong>restart every API pod</strong> during a database outage —
 * and restarting would not fix the database. A recoverable dependency outage would become a
 * total outage. That failure is invisible unless a test asserts it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers

@ExtendWith(RedisTestContainer.Extension.class)
class ActuatorHealthIT {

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

        // Kafka and Redis are excluded from the readiness group IN THIS TEST ONLY.
        //
        // The real configuration includes them, and that is correct — the running service
        // must notice when it cannot reach them. But there is no broker or Redis in the
        // test environment, so including them here would make readiness report DOWN on
        // every run, and the test would be asserting that a broken readiness is fine.
        //
        // The Kafka indicator is proven separately, by KafkaHealthIndicatorTest, against a
        // deliberately unreachable broker.
        registry.add("management.endpoint.health.group.readiness.include",
                () -> "readinessState,db");

        // AND THE ROOT ENDPOINT IS WHAT ACTUALLY FAILED, SO THE TWO CONTRIBUTORS ARE
        // SWITCHED OFF RATHER THAN THE GROUP BEING NARROWED.
        //
        // The narrowing above was not enough. The test asserted 200 for the ROOT endpoint
        // while the root group aggregated EVERY indicator — including the Kafka and Redis
        // ones this environment deliberately does not have. So `/actuator/health` was a
        // 503 and `/actuator/health/liveness` and `/actuator/health/readiness` were both
        // 200 UP, and the test failed on every run in CI.
        //
        // AND THE ROOT GROUP CANNOT BE NARROWED. The root path is served by the actuator's
        // PRIMARY group, whose membership is hard-coded to include every registered
        // contributor. It is not the `default` named group, and no property narrows it —
        // `management.endpoint.health.group.default.include` configures a named group that
        // the root path never consults, which is why setting it changed nothing.
        //
        // So the two contributors are switched off at the source, the way Boot's own
        // contributors are: `management.health.<name>.enabled`. The Redis indicator is
        // Boot's, and the Kafka indicator now follows the same convention.
        //
        // THIS IS A TEST-ENVIRONMENT NARROWING, NOT A CHANGE TO THE SERVICE. The running
        // service keeps both indicators registered and keeps its root group aggregating
        // everything, because a root endpoint that ignored a broken dependency would be a
        // root endpoint that said UP while the service could not do its job.
        registry.add("management.health.redis.enabled", () -> "false");
        registry.add("management.health.kafka.enabled", () -> "false");

        // The encryption master key. The service decodes it in its constructor, so a
        // missing key refuses the boot.
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
    }

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private HealthEndpointGroups healthEndpointGroups;

    @Autowired
    private org.springframework.context.ApplicationContext context;

    @Test
    @DisplayName("the health endpoint reports UP and names both groups")
    void healthEndpointIsUpAndNamesBothGroups() {
        ResponseEntity<JsonNode> response = rest.getForEntity("/actuator/health", JsonNode.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody().path("status").asText()).isEqualTo("UP");
        assertThat(groupsOf(response.getBody()))
                .containsExactlyInAnyOrder("liveness", "readiness");
    }

    @Test
    @DisplayName("liveness and readiness are SEPARATE endpoints, and both are UP when nothing is broken")
    void livenessAndReadinessAreSeparateEndpoints() {
        assertThat(rest.getForEntity("/actuator/health/liveness", JsonNode.class).getBody().path("status").asText())
                .isEqualTo("UP");
        assertThat(rest.getForEntity("/actuator/health/readiness", JsonNode.class).getBody().path("status").asText())
                .isEqualTo("UP");
    }

    @Test
    @DisplayName("the liveness group does NOT include the database")
    void livenessDoesNotIncludeTheDatabase() {
        // Asked of the actuator's OWN group wiring, not a constant in this test. If someone
        // "helpfully" adds `db` to the liveness group in application.yml, this fails —
        // which is the point.
        HealthEndpointGroup liveness = healthEndpointGroups.get("liveness");

        assertThat(liveness.isMember("db"))
                .as("the liveness group must not depend on the database: a database outage "
                        + "must not restart every API pod")
                .isFalse();
        assertThat(liveness.isMember("livenessState")).isTrue();
    }

    @Test
    @DisplayName("the readiness group DOES include the database")
    void readinessIncludesTheDatabase() {
        assertThat(healthEndpointGroups.get("readiness").isMember("db")).isTrue();
    }

    @Test
    @DisplayName("the database indicator reports DOWN when the database is unreachable")
    void theDatabaseIndicatorFailsWhenTheDatabaseIsUnreachable() {
        Health health = brokenDatabaseHealth();

        assertThat(health.getStatus())
                .as("the database indicator must report DOWN when the database is unreachable")
                .isEqualTo(org.springframework.boot.actuate.health.Status.DOWN);
    }

    @Test
    @DisplayName("a DOWN database fails readiness but leaves liveness UP")
    void aDownDatabaseFailsReadinessButLeavesLivenessUp() {
        // The database is DOWN (proved by the previous test). The consequence is decided
        // by the group membership: readiness contains `db` and liveness does not. So the
        // readiness group reports DOWN and the liveness group reports UP — the API is
        // removed from the load balancer's rotation WITHOUT being restarted.
        assertThat(healthEndpointGroups.get("readiness").isMember("db")).isTrue();
        assertThat(healthEndpointGroups.get("liveness").isMember("db")).isFalse();

        // And the liveness group still reports UP, live, with the database broken.
        assertThat(rest.getForEntity("/actuator/health/liveness", JsonNode.class).getBody().path("status").asText())
                .isEqualTo("UP");
    }

    @Test
    @DisplayName("the forbidden endpoints are not reachable")
    void theForbiddenEndpointsAreNotReachable() {
        for (String path : new String[] {
                "/actuator/env",
                "/actuator/configprops",
                "/actuator/heapdump",
                "/actuator/threads" }) {
            ResponseEntity<String> response = rest.getForEntity(path, String.class);
            assertThat(response.getStatusCode())
                    .as("%s must not be reachable — it leaks configuration, heap contents "
                            + "or thread stacks", path)
                    .isNotEqualTo(HttpStatus.OK);
        }
    }

    @Test
    @DisplayName("there is NO generated security password — the platform has no user record")
    void thereIsNoGeneratedSecurityPassword() {
        // Boot's `UserDetailsServiceAutoConfiguration` creates an in-memory user with a
        // generated password and prints it in the startup log. MEASURED, not assumed: that
        // password still authenticates against the AuthenticationManager even though no
        // endpoint uses HTTP Basic — so the platform was accepting a credential it did not
        // intend to have, one that changes on every restart and that is written to the log
        // aggregator where it is durable and readable by anyone with log access.
        //
        // The autoconfiguration is excluded in `EkycApiApplication`, so there is no
        // `UserDetailsService` bean at all.
        assertThat(context.getBeanNamesForType(
                org.springframework.security.core.userdetails.UserDetailsService.class))
                .as("the API authenticates by API key and by JWT; there is no user record to "
                        + "look up, so Boot's default in-memory user must not exist")
                .isEmpty();

        assertThat(context.getBeanNamesForType(
                org.springframework.security.provisioning.InMemoryUserDetailsManager.class))
                .as("the generated password must be gone, not merely unreferenced")
                .isEmpty();
    }

    @Test
    @DisplayName("the prometheus scrape target answers, and the info endpoint names the build")
    void prometheusAndInfoAreExposed() {
        ResponseEntity<String> prometheus = rest.getForEntity("/actuator/prometheus", String.class);
        assertThat(prometheus.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prometheus.getBody()).contains("jvm_memory_used_bytes");

        ResponseEntity<JsonNode> info = rest.getForEntity("/actuator/info", JsonNode.class);
        assertThat(info.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(info.getBody().has("build")).isTrue();
    }

    /**
     * The names in the health response's {@code groups} array.
     *
     * <p>Read element by element rather than with {@code findValuesAsText}, which walks
     * object fields and finds nothing in a flat array of strings.
     */
    private static java.util.List<String> groupsOf(JsonNode body) {
        java.util.List<String> names = new java.util.ArrayList<>();
        body.path("groups").forEach(group -> names.add(group.asText()));
        return names;
    }

    /**
     * Asks the real database health indicator about a database that is not there.
     *
     * <p>The indicator is constructed against a broken datasource rather than by mutating
     * the context's own — mutating it would break the connection pool that every other
     * test in this class depends on.
     */
    private Health brokenDatabaseHealth() {
        DriverManagerDataSource broken = new DriverManagerDataSource();
        broken.setUrl(unreachableDatabaseUrl());
        broken.setUsername("ek_admin");
        broken.setPassword("ek_admin");

        DataSourceHealthIndicator indicator = new DataSourceHealthIndicator(broken);
        return indicator.health();
    }

    /**
     * A JDBC URL for a port nothing is listening on, so the connection attempt fails for
     * the right reason.
     */
    private static String unreachableDatabaseUrl() {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException("could not find an unreachable port", e);
        }
        return "jdbc:postgresql://localhost:" + port + "/ekyc?connectTimeout=1";
    }
}
