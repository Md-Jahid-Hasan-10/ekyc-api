package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.BlackHoleRedis;
import com.ekyc.api.common.IntegrationTestSecrets;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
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
 * Proves that a redis outage is BOUNDED — that "fail open" does not mean "no limit at
 * all".
 *
 * <p><strong>THIS IS THE F-03a DECISION, PROVEN AGAINST A REAL OUTAGE.</strong> The
 * product owner's decision, recorded in writing on 2026-12-08, was <em>fail open, with a
 * bounded degraded ceiling and an alarm</em>. Those are two halves that pull against each
 * other, and a change to the filter can easily satisfy one and break the other. Failing
 * closed would break the first half. Failing open with no ceiling would break the second.
 * This class asserts <strong>both</strong> in the same run: the early requests are served
 * (the API stayed up), and the later ones are refused (the enumeration surface stayed
 * bounded).
 *
 * <p><strong>WHY IT IS A SEPARATE CLASS AND NOT A THIRD TEST IN
 * {@code RedisOutageIT}.</strong> Two reasons, and the second is the important one.
 *
 * <p>The first is the clock. The degraded counter is a FIXED WINDOW — it resets on the
 * minute boundary. Proving the production ceiling of 30 needs thirty-one requests, and
 * each request has to wait for the black hole to time out (twice: the tenant limit and
 * the IP limit each try redis) plus once for the API-key cache read. That is roughly
 * 3.6 seconds per request, so thirty-one requests take about 112 SECONDS — nearly two
 * minutes, long enough for the window to roll over and reset the count.
 *
 * <p>That is not a hypothetical. The first version of this test lived in
 * {@code RedisOutageIT}, made thirty-one requests, and the thirty-first was served with
 * a 200 instead of being refused — because the window had rolled over and the count had
 * started again. The test was failing for a reason that had nothing to do with the thing
 * it was testing, and worse, its result would depend on the CI runner's speed: a fast
 * machine would pass and a slow one would fail. That is the worst kind of test.
 *
 * <p>The second reason is SHARED STATE. The degraded counters live in a
 * {@code DegradedRateLimiter} bean, which is one instance per application context and
 * whose counters are per-process. Every request in a class comes from the same loopback
 * address, so every request in a class lands on the same counter. A class that ran the
 * bounded test alongside two other tests would have the other two tests consuming the
 * ceiling — which is exactly what happened: with the ceiling at three, the bounded test
 * took all three and the other two tests were then answered with 429s.
 *
 * <p>So this class has its own context, its own black hole, and its own limit.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class DegradedCeilingIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * This class's own black hole, on its own port.
     *
     * <p>Not the same port as {@code RedisOutageIT}'s, because the two classes can run
     * at the same time and two servers cannot bind one port. Both point the API at a
     * redis that ACCEPTS the connection and never answers — the condition the 10.6 scan
     * actually measured. See {@link BlackHoleRedis} for why that is not the same as a
     * dead port.
     */
    private static final int BLACK_HOLE_REDIS_PORT = 6397;

    /**
     * The black hole, running for the whole class.
     */
    private static BlackHoleRedis blackHole;

    /**
     * The tenant under test.
     */
    private static final UUID TENANT = UUID.fromString("33333333-3333-3333-3333-333333333333");

    /**
     * The API key. Distinct from {@code RedisOutageIT}'s, so the two classes can run at
     * the same time without sharing a key hash.
     */
    private static final String KEY = "it-degraded-ceiling-key";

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
        blackHole = new BlackHoleRedis(BLACK_HOLE_REDIS_PORT);
        blackHole.start();
    }

    /**
     * Stops the black hole when the class is done.
     */
    @org.junit.jupiter.api.AfterAll
    static void stopTheBlackHole() throws IOException {
        if (blackHole != null) {
            blackHole.close();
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

        // The redis that ACCEPTS the connection and never answers.
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> BLACK_HOLE_REDIS_PORT);

        // -----------------------------------------------------------------------
        // THE PER-IP LIMIT IS SET TO 10/MIN, AND THE REASON IS THE TEST'S OWN CLOCK.
        //
        // The degraded ceiling is a TENTH of the normal limit, with a floor of three. The
        // production per-IP limit is 300/min, so its degraded ceiling is 30 — and proving
        // that needs THIRTY-ONE requests, which at the black hole's three-and-a-half
        // seconds each is nearly two minutes. That straddles the minute boundary, and
        // the fixed-window counter resets on it, so the burst would never see the
        // ceiling bind. The failure would be the clock's, not the limiter's.
        //
        // With the limit at 10/min the degraded ceiling is the FLOOR of three, and four
        // requests prove the same thing — that the ceiling binds, and that the API stays
        // up below it — inside a single window.
        //
        // Nothing about the MECHANISM changes: the same filter, the same fallback, the
        // same tenth-of-the-limit arithmetic, the same real outage. Only the number has
        // been made small enough for the test to finish inside the window the counter
        // lives in. The arithmetic itself is asserted exactly, with no clock involved at
        // all, in {@code DegradedRateLimiterTest}.
        // -----------------------------------------------------------------------
        registry.add("ekyc.gateway.per-ip-requests-per-minute", () -> 10);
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
                statement.setString(2, "IT Degraded Ceiling Bank");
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
     * The outage is BOUNDED — served at first, then refused by the degraded ceiling.
     *
     * <p><strong>THE CEILING THIS ASSERTS IS THE FLOOR OF THREE, BECAUSE THE PER-IP LIMIT
     * IS 10/MIN IN THIS CLASS.</strong> The tenant limit (600/min → ceiling 60) is far
     * looser and does not bind; the IP limit is checked second and refuses first. The
     * requests all come from the same loopback address, which is exactly the shape an
     * enumeration attack has.
     *
     * <p><strong>THE BURST IS ALIGNED TO A FRESH WINDOW, AND THAT IS WHAT MAKES THIS
     * TEST REPEATABLE RATHER THAN LUCKY.</strong> The degraded counter is a fixed window:
     * it resets on the minute boundary. A burst that starts at 12:34:58 and ends at
     * 12:35:02 straddles the boundary, the count resets mid-burst, and the request that
     * was supposed to be refused is served. **That is not a defect in the limiter — it is
     * the limiter working exactly as designed — but it makes the test's result depend on
     * the wall clock.**
     *
     * <p>And it is not hypothetical. This test failed in a full-suite run and passed in an
     * isolated run of the same code, with the same fourteen-second burst — because in the
     * full run the burst happened to straddle a minute boundary. **A test whose result
     * depends on when it runs is a test that will surprise somebody**, and the honest fix
     * is to make it not depend on when it runs.
     *
     * <p>So the test waits for the start of a window, then bursts inside it, then
     * <strong>asserts that the window did not change</strong>. If the burst somehow ran
     * past the boundary anyway, the assertion fails with an explanation instead of the
     * test quietly reporting the wrong thing.
     */
    @Test
    @DisplayName("a redis outage is BOUNDED — served at first, then refused by the degraded ceiling")
    void aRedisOutageIsBounded() throws InterruptedException {
        int degradedCeiling = 3;

        // ALIGN TO A FRESH WINDOW.
        //
        // The wait is at most one second, because the window is a whole minute and the
        // next one begins at the next multiple of sixty. Waiting for the boundary rather
        // than for an arbitrary offset means the whole of the new window is available —
        // and the burst needs only a few seconds of it.
        long windowAtStart = awaitAFreshWindow();

        for (int i = 1; i <= degradedCeiling; i++) {
            ResponseEntity<String> response = rest.exchange(
                    "/api/v1/kyc-records",
                    HttpMethod.GET,
                    apiKeyHeaders(),
                    String.class);

            assertThat(response.getStatusCode())
                    .as("request %d must still be served — a redis outage degrades the "
                            + "API, it does not take it down", i)
                    .isEqualTo(HttpStatus.OK);
        }

        ResponseEntity<String> over = rest.exchange(
                "/api/v1/kyc-records",
                HttpMethod.GET,
                apiKeyHeaders(),
                String.class);

        long windowAtEnd = currentWindow();

        assertThat(windowAtEnd)
                .as("the burst must have stayed inside ONE window — the degraded counter "
                        + "resets on the minute boundary, so a burst that straddled it "
                        + "would be testing the clock rather than the ceiling. The burst "
                        + "is aligned to a fresh window for exactly this reason, so "
                        + "getting here means the machine is far slower than the test "
                        + "assumes.")
                .isEqualTo(windowAtStart);

        assertThat(over.getStatusCode())
                .as("request %d must be refused by the degraded ceiling — 'fail open' must "
                        + "not mean 'no limit at all', because that is what leaves the "
                        + "enumeration surface unbounded during an outage",
                        degradedCeiling + 1)
                .isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    /**
     * The window the current time falls in — the same arithmetic the limiter uses.
     *
     * @return the number of whole minutes since the epoch
     */
    private static long currentWindow() {
        return Instant.now().getEpochSecond() / 60L;
    }

    /**
     * Waits until the next window begins, and returns its number.
     *
     * <p><strong>WHY THIS EXISTS RATHER THAN A SLEEP.</strong> A sleep of "however long is
     * left in this minute" is the same idea, but it is measured at a moment that is
     * already stale by the time it is acted on, and it would have to be recomputed after
     * the wait. This computes the wait from the clock immediately before sleeping, so the
     * boundary it targets is the one that is actually next.
     *
     * @return the window the burst will run in
     * @throws InterruptedException if the wait is interrupted
     */
    private static long awaitAFreshWindow() throws InterruptedException {
        long now = Instant.now().getEpochSecond();
        long nextBoundary = (now / 60L + 1) * 60L;
        long waitMillis = (nextBoundary - now) * 1000L + 50L;

        Thread.sleep(waitMillis);

        return nextBoundary / 60L;
    }
}
