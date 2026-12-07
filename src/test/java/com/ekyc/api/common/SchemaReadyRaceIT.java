package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that the scheduled tasks do not run before the migrations have created the
 * functions they call.
 *
 * <p><strong>WHY THIS TEST EXISTS, AND WHY IT HAD TO BE AN INTEGRATION TEST.</strong>
 *
 * <p>The defect is a <strong>startup-order race</strong>, and a race is not observable
 * from one side. The unit test of the sweep calls {@code sweep()} directly and asserts
 * what it did — and it is green on a broken system, because the gate is not what makes
 * the call work; the migration is.
 *
 * <p>So the test has to be the whole thing: a real context, a <strong>fresh</strong>
 * database, and the scheduled task running on its own timer.
 *
 * <p><strong>THE FRESH DATABASE IS THE POINT.</strong> The race only fires when the
 * function does not yet exist. A database migrated by an earlier start has the function
 * already, so the sweep succeeds and the race is invisible. That is why the deployed
 * service showed zero failures while every test run against a fresh container showed
 * one — and why this test must use a fresh container.
 *
 * <p><strong>WHAT IS ASSERTED, AND WHY IT IS THE SWEEP'S EFFECT RATHER THAN ITS
 * LOGS.</strong> The sweep swallows its own exceptions and logs them at {@code warn},
 * so asserting on the log would be asserting on a string. The sweep's <em>effect</em> is
 * that a session past its expiry becomes ABANDONED. So the test seeds a session with an
 * expiry in the past and waits for the scheduled sweep to abandon it.
 *
 * <p>Before the fix, against a fresh database, the sweep's first pass ran before V20 had
 * created the function, failed, and — because {@code fixedDelay} schedules the next pass
 * 60 seconds later — the session was still IN_PROGRESS when the test looked. After the
 * fix, the first pass waits for the gate, the function is there, and the session is
 * ABANDONED.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class SchemaReadyRaceIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /** The tenant the seeded session belongs to. */
    private static final UUID TENANT = UUID.fromString("44444444-4444-4444-4444-444444444444");

    /** The session the sweep is expected to abandon. */
    private static final UUID SESSION = UUID.fromString("55555555-5555-5555-5555-555555555555");

    /**
     * The configuration version the session is pinned to.
     *
     * <p>NOT NULL, and the pin is the point: a journey whose rules can change mid-flight
     * is not a journey the bank can reason about. The column carries no foreign key, so
     * the seed can use a synthetic value.
     */
    private static final UUID CONFIG_VERSION = UUID.fromString("66666666-6666-6666-6666-666666666666");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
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

        // A short sweep interval, so the test does not have to wait a full minute for
        // the pass that follows the first one.
        registry.add("ekyc.session.abandonment-sweep-interval-ms", () -> "2000");
    }

    @Autowired
    private SchemaReadyGate schemaReadyGate;

    /**
     * The gate is OPEN by the time the test runs.
     *
     * <p>That is the fact the whole mechanism rests on: the migration runner opens it,
     * and it opens it only after every schema has migrated. If the gate were still
     * closed, every scheduled task in the process would be blocked.
     */
    @Test
    @DisplayName("the gate is open once the migrations have run")
    void theGateIsOpenOnceTheMigrationsHaveRun() {
        assertThat(schemaReadyGate.isReady())
                .as("the migration runner opens the gate — nothing else may, because "
                        + "nothing else knows the migrations are done")
                .isTrue();
    }

    /**
     * The scheduled sweep abandons an expired session on a FRESH database.
     *
     * <p><strong>THIS IS THE D110 TEST.</strong> The measured failure before the fix was
     * *"function session.abandon_expired_sessions(timestamp with time zone, integer)
     * does not exist"*, logged as *"The abandonment sweep failed and will run again at
     * the next interval"* — on every startup against a fresh database.
     */
    @Test
    @DisplayName("the scheduled sweep abandons an expired session on a fresh database")
    void theScheduledSweepAbandonsAnExpiredSessionOnAFreshDatabase() throws Exception {
        seedAnExpiredSession();

        // Wait for a scheduled pass to abandon it. The first pass of a fixedDelay task
        // fires immediately, and the interval is 2 s, so several passes are due.
        String status = waitForStatus("ABANDONED", Duration.ofSeconds(30));

        assertThat(status)
                .as("the sweep must abandon the expired session — before the fix, the "
                        + "first pass ran before migration V20 had created the function, "
                        + "failed, and the session stayed IN_PROGRESS")
                .isEqualTo("ABANDONED");
    }

    /**
     * Seeds a session whose expiry is in the past, so the sweep has something to
     * abandon.
     *
     * <p>Seeded through the container's superuser, because the session schema's app role
     * holds no INSERT on the table — and the seed is a fixture, not application
     * behaviour.
     */
    private void seedAnExpiredSession() {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {

            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO client.clients (id, name, environment, contact_email)
                    VALUES (?, ?, 'SANDBOX', 'it@bank.test')
                    ON CONFLICT (id) DO UPDATE SET name = EXCLUDED.name
                    """)) {
                statement.setObject(1, TENANT);
                statement.setString(2, "IT Sweep Race Bank");
                statement.executeUpdate();
            }

            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO session.kyc_sessions
                        (id, client_id, customer_reference, session_token_hash, status,
                         config_version_id, created_at, updated_at, expires_at)
                    VALUES (?, ?, ?, ?, 'IN_PROGRESS', ?, ?, ?, ?)
                    ON CONFLICT (id) DO UPDATE
                        SET status = 'IN_PROGRESS', expires_at = EXCLUDED.expires_at
                    """)) {
                Instant now = Instant.now();
                statement.setObject(1, SESSION);
                statement.setObject(2, TENANT);
                statement.setString(3, "CUST-SWEEP-RACE");
                statement.setString(4, "it-sweep-race-token-hash");
                statement.setObject(5, CONFIG_VERSION);
                statement.setTimestamp(6, java.sql.Timestamp.from(now));
                statement.setTimestamp(7, java.sql.Timestamp.from(now));
                statement.setTimestamp(8, java.sql.Timestamp.from(now.minusSeconds(3600)));
                statement.executeUpdate();
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not seed the expired session", exception);
        }
    }

    /**
     * Reads the session's status until it is the expected one, or the wait runs out.
     *
     * @param expected the status to wait for
     * @param timeout how long to wait
     * @return the status the session ended up with
     */
    private String waitForStatus(String expected, Duration timeout) throws Exception {
        Instant deadline = Instant.now().plus(timeout);

        while (Instant.now().isBefore(deadline)) {
            String status = readStatus();
            if (expected.equals(status)) {
                return status;
            }
            Thread.sleep(250);
        }

        return readStatus();
    }

    /**
     * Reads the session's status, as the owner.
     */
    private String readStatus() {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT status FROM session.kyc_sessions WHERE id = ?")) {

            statement.setObject(1, SESSION);
            try (java.sql.ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString("status") : null;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the session's status", exception);
        }
    }
}
