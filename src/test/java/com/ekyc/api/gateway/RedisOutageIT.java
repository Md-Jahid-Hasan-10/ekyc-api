package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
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
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that a Redis outage degrades the API instead of stopping it.
 *
 * <p><strong>WHY THIS TEST EXISTS, AND WHY IT HAD TO BE AN INTEGRATION TEST.</strong>
 *
 * <p>The task 10.6 scan stopped redis and measured what happened:
 *
 * <pre>
 *   GET /api/v1/kyc-records   -&gt;  NO RESPONSE, hung past 60 seconds
 *   GET /actuator/health      -&gt;  NO RESPONSE, hung past 20 seconds
 * </pre>
 *
 * <p><strong>THE CODE WAS RIGHT AND THE BEHAVIOUR WAS STILL WRONG.</strong>
 * {@code ApiKeyResolver.readFromCache} catches the failure and falls back to the database,
 * and the log confirms it fired — *"API key cache read failed; falling back to the
 * database: Redis command timed out"*. The fallback <strong>worked</strong>. It just took
 * 60 seconds to get there, because Lettuce's default command timeout is 60 s and the call
 * blocks for it.
 *
 * <p>So the defect is a <strong>latency budget</strong>, not a missing catch. A redis outage
 * turned a degraded-but-serving API into an API that answers nothing. And the worst part:
 * {@code /actuator/health} hung too, because the health indicator blocks on the same call —
 * so the container never reported itself unhealthy, a restart policy never fired, and the
 * API did not fail. <strong>It stopped answering, while still reporting itself healthy.</strong>
 *
 * <p><strong>WHY A UNIT TEST COULD NOT HAVE CAUGHT IT.</strong> The unit test of
 * {@code ApiKeyResolver} mocks {@code StringRedisTemplate}, and a mock returns instantly.
 * The defect is not in what the code does with the failure — it is in how long the code
 * waits for the failure to arrive. A mock cannot be slow. So the only honest test points
 * the API at a Redis that is not there and <strong>measures the wall clock</strong>.
 *
 * <p><strong>WHAT IS ASSERTED, AND WHY IT IS A BOUND AND NOT A CONSTANT.</strong> The
 * assertion is that the request comes back <em>promptly</em> — inside a few seconds — not
 * that it takes exactly 500 ms. A test that asserted an exact duration would fail on a
 * loaded CI machine and would be measuring the machine rather than the behaviour. The
 * behaviour under test is "a redis outage must not turn into a hang", and a hang is
 * unbounded while "promptly" is not.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class RedisOutageIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * A port nothing is listening on.
     *
     * <p><strong>THIS IS THE POINT OF THE TEST, NOT A SHORTCUT.</strong> A stopped redis
     * container and a redis that was never there are the same thing from the client's side:
     * the connection is refused. The scan stopped the container; this points the API at a
     * dead port, which is the same condition and needs no second container.
     */
    private static final int DEAD_REDIS_PORT = 6399;

    /**
     * A port where a server ACCEPTS the connection and never answers.
     *
     * <p><strong>THIS IS THE CONDITION THE SCAN ACTUALLY MEASURED, AND IT IS NOT THE SAME
     * AS THE DEAD PORT ABOVE (D140).</strong>
     *
     * <p>The first version of this test pointed the API at a port nothing was listening on.
     * That condition is <strong>not</strong> what the scan hit, and the test could not tell
     * the difference: with the 60-second command timeout restored, the test stayed
     * <strong>green</strong>. The reason is that a refused connection fails in
     * milliseconds — the connect timeout is never reached, because there is nothing to
     * connect to — so the command timeout, which is what the fix changes, never applies.
     *
     * <p>The measured symptom was different, and the API's own log says which:
     *
     * <pre>
     *   "API key cache read failed; falling back to the database:
     *    Redis command timed out"
     * </pre>
     *
     * <p>A <strong>command</strong> timeout means the connection was ESTABLISHED and the
     * server then never replied. That is what a redis that is wedged, suspended by the
     * orchestrator, or firewalled looks like from the client side — and it is the only
     * condition in which the command timeout is the thing that bounds the wait.
     *
     * <p>So the test stands up a black hole: a TCP server that accepts the connection,
     * reads the request, and never answers. The connect succeeds, exactly as it did in the
     * scan, and the command timeout is what has to save the request.
     */
    private static final int BLACK_HOLE_REDIS_PORT = 6398;

    /**
     * The black hole, running for the whole class.
     *
     * <p><strong>WHY THIS IS NOT A {@code @Configuration} CLASS WITH A {@code @Bean}.</strong>
     * A nested {@code @Configuration} inside the test class is auto-detected by
     * {@code @SpringBootTest} as a candidate <em>primary</em> configuration class. It then
     * REPLACES {@code EkycApiApplication} rather than joining it, and the context fails to
     * start with {@code MissingWebServerFactoryBeanException} — no servlet container, because
     * the application's own configuration is no longer in play.
     *
     * <p>The measured log said it plainly:
     * {@code classes = [com.ekyc.api.gateway.RedisOutageIT.BlackHoleConfiguration]}.
     *
     * <p>So the black hole is started and stopped by the test class itself, in
     * {@code @BeforeAll} / {@code @AfterAll}. It needs no Spring involvement: it is a
     * socket, not a bean.
     */
    private static BlackHole blackHole;

    /**
     * A TCP server that accepts connections and never answers.
     *
     * <p>Deliberately tiny and deliberately not a redis. The point is not to emulate redis
     * — it is to be a server that <strong>accepts</strong> and then <strong>never
     * replies</strong>, which is the condition that makes the command timeout the thing
     * that bounds the wait.
     */
    static final class BlackHole implements AutoCloseable {

        private final ServerSocket serverSocket;
        private final Thread acceptor;

        BlackHole(int port) throws IOException {
            this.serverSocket = new ServerSocket();
            this.serverSocket.setReuseAddress(true);
            this.serverSocket.bind(new InetSocketAddress("127.0.0.1", port));

            this.acceptor = new Thread(() -> {
                while (!serverSocket.isClosed()) {
                    try {
                        Socket connection = serverSocket.accept();
                        // Read whatever arrives, and never write anything back. The
                        // connection is deliberately NOT closed: a closed connection would
                        // fail fast, and a fast failure is the condition this test is NOT
                        // about.
                        connection.setSoTimeout(0);
                        new Thread(() -> {
                            try {
                                byte[] buffer = new byte[4096];
                                while (connection.getInputStream().read(buffer) >= 0) {
                                    // Keep reading. Keep the socket open. Say nothing.
                                }
                            } catch (IOException ignored) {
                                // The socket was closed on shutdown. Nothing to do.
                            }
                        }).start();
                    } catch (IOException exception) {
                        if (serverSocket.isClosed()) {
                            return;
                        }
                    }
                }
            }, "black-hole-redis");
            this.acceptor.setDaemon(true);
        }

        void start() {
            this.acceptor.start();
        }

        @Override
        public void close() throws IOException {
            this.serverSocket.close();
        }
    }

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);

        // The redis that ACCEPTS the connection and never answers. See
        // BLACK_HOLE_REDIS_PORT — this is the condition the scan measured, and the one in
        // which the COMMAND timeout is what bounds the wait.
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> BLACK_HOLE_REDIS_PORT);
    }

    /** The tenant under test. */
    private static final UUID TENANT = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private static final String KEY = "it-redis-outage-key";

    @Autowired
    private TestRestTemplate rest;

    /**
     * Starts the black hole before the context is created.
     *
     * <p>It MUST be listening before the application context boots: the Lettuce
     * connection factory connects eagerly enough that a context that starts after the
     * black hole is up sees the right condition from the first attempt.
     */
    @org.junit.jupiter.api.BeforeAll
    static void startTheBlackHole() throws IOException {
        blackHole = new BlackHole(BLACK_HOLE_REDIS_PORT);
        blackHole.start();
    }

    /**
     * Stops the black hole when the class is done.
     *
     * <p>Without this the JVM would not exit — the accept loop is a daemon thread, but the
     * {@link ServerSocket} itself is a real file descriptor that has to be closed.
     */
    @org.junit.jupiter.api.AfterAll
    static void stopTheBlackHole() throws IOException {
        if (blackHole != null) {
            blackHole.close();
        }
    }

    @BeforeEach
    void seedTheTenant() {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {

            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO client.clients (id, name, environment, contact_email)
                    VALUES (?, ?, 'SANDBOX', 'it@bank.test')
                    ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
                    """)) {
                statement.setObject(1, TENANT);
                statement.setString(2, "IT Redis Outage Bank");
                statement.executeUpdate();
            }

            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO client.api_keys
                        (id, client_id, key_prefix, key_hash, environment, status)
                    VALUES (?, ?, ?, ?, 'SANDBOX', 'ACTIVE')
                    ON CONFLICT (key_hash) DO UPDATE
                        SET client_id = EXCLUDED.client_id, status = 'ACTIVE'
                    """)) {
                statement.setObject(1, UUID.randomUUID());
                statement.setObject(2, TENANT);
                statement.setString(3, KEY.substring(0, 12));
                statement.setString(4, ApiKeyResolver.hashKey(KEY));
                statement.executeUpdate();
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not seed the tenant fixtures", exception);
        }
    }

    private HttpEntity<Void> apiKeyHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-API-Key", KEY);
        return new HttpEntity<>(headers);
    }

    /**
     * A request with redis down is ANSWERED, and answered promptly.
     *
     * <p><strong>THIS IS THE TEST THAT FAILS WITHOUT THE FIX.</strong> Before it, the same
     * request hung past 60 seconds and the test would have timed out rather than failed —
     * which is the whole point. A hang is not an answer.
     *
     * <p>The response is a 200: the API key is resolved from the database (the cache is an
     * optimisation, and the fallback is the designed behaviour), and the request is served.
     */
    @Test
    @DisplayName("a request with redis down is answered promptly, not hung")
    void aRequestWithRedisDownIsAnsweredPromptly() {
        Instant started = Instant.now();

        ResponseEntity<String> response = rest.exchange(
                "/api/v1/kyc-records",
                HttpMethod.GET,
                apiKeyHeaders(),
                String.class);

        Duration elapsed = Duration.between(started, Instant.now());

        assertThat(response.getStatusCode())
                .as("a redis outage degrades the API; it does not take it down")
                .isEqualTo(HttpStatus.OK);

        assertThat(elapsed)
                .as("the request must come back inside the latency budget, not hang for "
                        + "lettuce's 60-second default")
                .isLessThan(Duration.ofSeconds(10));
    }

    /**
     * The health endpoint answers promptly too — and says the service is DOWN.
     *
     * <p><strong>THIS IS THE PART THAT MATTERED MOST.</strong> The measured symptom was that
     * {@code /actuator/health} hung for the same reason the API did, so the container
     * <strong>never reported itself unhealthy</strong> and a restart policy never fired. The
     * API did not fail; it stopped answering, while still reporting itself healthy — which
     * is the worst of both worlds, because the orchestrator has no reason to intervene.
     *
     * <p>So the health endpoint must (a) answer inside the budget and (b) report the
     * dependency as down. An endpoint that hangs cannot report anything, so (a) is what
     * makes (b) possible.
     *
     * <p><strong>THE ASSERTION IS ON THE STATUS, NOT ON THE COMPONENT NAMES.</strong> The
     * detailed component list is behind an authorisation boundary by design
     * ({@code management.endpoint.health.show-details: when-authorized}), so an anonymous
     * caller gets {@code {"status":"DOWN","groups":[...]}} and no component names. That is
     * the right shape — a health endpoint that names its failing dependencies to anyone who
     * asks is an information leak. What matters here is that the aggregate status says
     * DOWN, because that is what the orchestrator reads.
     */
    @Test
    @DisplayName("the health endpoint answers promptly and reports the service down")
    void theHealthEndpointAnswersPromptlyAndReportsRedisDown() {
        Instant started = Instant.now();

        ResponseEntity<String> response = rest.getForEntity("/actuator/health", String.class);

        Duration elapsed = Duration.between(started, Instant.now());

        assertThat(elapsed)
                .as("a health endpoint that hangs cannot report the outage, so the "
                        + "orchestrator never learns the API is degraded")
                .isLessThan(Duration.ofSeconds(10));

        assertThat(response.getBody())
                .as("the aggregate status must be DOWN — that is what the orchestrator "
                        + "reads, and what a restart policy keys on")
                .contains("\"status\":\"DOWN\"");
    }
}
