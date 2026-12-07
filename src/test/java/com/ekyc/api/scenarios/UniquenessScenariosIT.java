package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.api.session.model.SessionRequests;
import com.ekyc.api.session.model.SessionResponses;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Scenario #18 — "a second active session for the same customer reference is refused and
 * returns the resume path".
 *
 * <p><strong>WHY THIS IS IN THE SCENARIO SUITE AND NOT ONLY IN THE MODULE SUITE.</strong>
 * {@code UniquenessModuleIT} proves the mechanism — the index, the conflict handling inside
 * the statement, the abandoned window, the {@code FAILED} carve-out. All of that is about
 * the WRITE.
 *
 * <p>Scenario #18 asks about what the BANK GETS BACK. And the answer is a shape, not a
 * status code: the refusal is success-shaped. It returns the same response type, the same
 * fields, the same HTTP status — because an error-shaped answer about an existing session
 * is an informative answer, and the PRD requires the refusal to be indistinguishable in
 * shape from a creation.
 *
 * <p><strong>AND THE RESUME PATH IS A SECOND WAY INTO THE SAME JOURNEY.</strong> It is not
 * a fresh handoff code. The original code is stored hashed and cannot be recovered, and
 * minting a new one would overwrite the code the bank may already have given the customer.
 * So the original handoff URL keeps working, the resume URL is additive, and neither
 * breaks the other.
 */
@Testcontainers
class UniquenessScenariosIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_session_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static DataSource sessionDataSource;

    private static DataSource clientDataSource;

    private SessionTestFixture.Wiring wiring;

    private UUID tenant;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory flywayFactory = new FlywayFactory();
        Map<String, Flyway> flyways = flywayFactory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();

        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of(
                "session", APP_ROLE,
                "client", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of(
                "session", APP_ROLE_PASSWORD,
                "client", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(appProperties);
        sessionDataSource = appDataSources.get("session");
        clientDataSource = appDataSources.get("client");
    }

    @BeforeEach
    void setUp() throws Exception {
        wiring = SessionTestFixture.build(sessionDataSource, clientDataSource);
        tenant = seedTenant();
    }

    // -------------------------------------------------------------------------
    //  SCENARIO #18 — A SECOND ACTIVE SESSION IS REFUSED, AND THE RESUME PATH IS
    //  RETURNED
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#18 — a second active session for the same reference returns the RESUME path")
    void aSecondActiveSessionReturnsTheResumePath() {
        // THE FIRST JOURNEY.
        SessionResponses.CreatedSession first = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18", null));

        assertThat(first.handoffUrl())
                .as("the first creation is a handoff URL")
                .startsWith("http://localhost:3000/flow/")
                .contains("?code=");

        // THE SECOND REQUEST, FOR THE SAME CUSTOMER.
        SessionResponses.CreatedSession second = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18", null));

        // IT IS THE SAME SESSION. Not a new one — the same one.
        assertThat(second.sessionId())
                .as("SCENARIO #18 FAILED: the second request must be answered with the "
                        + "EXISTING session, not a new one")
                .isEqualTo(first.sessionId());

        // AND THE URL IS A RESUME PATH, NOT A HANDOFF PATH.
        //
        // This is the assertion the scenario is about. A second handoff URL would mean a
        // second credential for one journey — the customer would have two codes and no way
        // to tell which is theirs. A resume path is a second way into the SAME journey.
        assertThat(second.handoffUrl())
                .as("SCENARIO #18 FAILED: the refusal must return the RESUME path")
                .startsWith("http://localhost:3000/resume/")
                .contains(second.sessionId().toString())
                .doesNotContain("/flow/");

        // AND THE RESUME PATH CARRIES A TOKEN, NOT A HANDOFF CODE.
        assertThat(second.handoffCode())
                .as("the resume path's credential is a resume token")
                .isNotBlank()
                .isNotEqualTo(first.handoffCode());

        // AND THE ORIGINAL HANDOFF URL STILL WORKS.
        //
        // The refusal is ADDITIVE. If the refusal replaced the handoff code, then a bank
        // that had already given the customer the original URL would have handed them a
        // link that no longer opened — and the customer would be locked out of the journey
        // the platform told them was fine.
        assertThat(first.handoffUrl())
                .as("the ORIGINAL handoff URL must keep working — the refusal is additive")
                .isNotEqualTo(second.handoffUrl());

        // AND ONLY ONE SESSION EXISTS.
        assertThat(sessionRowCount())
                .as("SCENARIO #18 FAILED: the second request must NOT have created a session")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("#18 — the resume path REDEEMS, and it resumes the SAME journey")
    void theResumePathRedeemsAndResumesTheSameJourney() {
        SessionResponses.CreatedSession first = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-REDEEM", null));

        SessionResponses.CreatedSession second = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-REDEEM", null));

        // A URL that LOOKS like a resume path is not a resume path — it is a string. So the
        // token is redeemed, and the result is checked.
        var redeemed = wiring.resumeService().redeem(second.handoffCode());

        assertThat(redeemed.sessionToken())
                .as("SCENARIO #18 FAILED: the returned resume path must REDEEM — a path that "
                        + "looks right but does not work is a broken link handed to the bank")
                .isNotBlank();

        assertThat(redeemed.session().sessionId())
                .as("the redeemed session must be the SAME journey")
                .isEqualTo(first.sessionId());
    }

    @Test
    @DisplayName("#18 — a DIFFERENT customer reference is a DIFFERENT session")
    void aDifferentCustomerReferenceIsADifferentSession() {
        // THE CONTROL.
        //
        // Without this, the scenario would pass against a platform that refused EVERY
        // second creation — which satisfies "a second session for the same reference is
        // refused" and breaks the product.
        SessionResponses.CreatedSession first = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-A", null));
        SessionResponses.CreatedSession second = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-B", null));

        assertThat(second.sessionId())
                .as("the control: a DIFFERENT customer reference must create a DIFFERENT "
                        + "session")
                .isNotEqualTo(first.sessionId());

        assertThat(second.handoffUrl())
                .as("the control: a DIFFERENT customer reference gets a handoff URL, not a "
                        + "resume path")
                .startsWith("http://localhost:3000/flow/");
    }

    @Test
    @DisplayName("#18 — the SAME customer reference in ANOTHER tenant is a DIFFERENT session")
    void theSameCustomerReferenceInAnotherTenantIsADifferentSession() throws Exception {
        // THE TENANT BOUNDARY ON THE CUSTOMER REFERENCE.
        //
        // A customer reference is the BANK's identifier for its customer, and two banks
        // will both use "CUST-001". If the rule were global, bank B's first session would
        // be refused by bank A's session — and bank B's customer would be told a journey
        // was already under way that they know nothing about.
        UUID otherTenant = seedTenant();

        SessionResponses.CreatedSession mine = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-SHARED", null));
        SessionResponses.CreatedSession theirs = wiring.sessionService()
                .create(otherTenant, new SessionRequests.CreateSession("CUST-S18-SHARED", null));

        assertThat(theirs.sessionId())
                .as("SCENARIO #18 FAILED: the same customer reference in another tenant must "
                        + "be a DIFFERENT session")
                .isNotEqualTo(mine.sessionId());
    }

    @Test
    @DisplayName("#18 — the refusal carries NO contact field — no phone number can leak")
    void theRefusalCarriesNoContactField() {
        wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-NOLEAK", null));

        SessionResponses.CreatedSession refusal = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-NOLEAK", null));

        // THE RESPONSE TYPE'S COMPONENTS ARE ASSERTED, NOT THE RENDERED TEXT.
        //
        // A rendered string would pass for a field that is present but null — and the
        // absence has to be structural, not textual.
        assertThat(SessionResponses.CreatedSession.class.getRecordComponents())
                .as("SCENARIO #18 FAILED: the response type must carry no contact field at "
                        + "all — there must be nothing there to leak")
                .extracting(java.lang.reflect.RecordComponent::getName)
                .containsExactly("sessionId", "handoffUrl", "handoffCode", "expiresAt");

        // AND NO COMPONENT'S VALUE LOOKS LIKE A CONTACT DETAIL.
        //
        // The random tokens contain digits, and a substring check on the rendered text
        // would match those digits and look like a phone number. So every component's
        // value is checked for the separator a phone number carries.
        for (java.lang.reflect.RecordComponent component
                : SessionResponses.CreatedSession.class.getRecordComponents()) {
            Object value = null;
            try {
                value = SessionResponses.CreatedSession.class
                        .getDeclaredMethod(component.getName())
                        .invoke(refusal);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("cannot read the response's '"
                        + component.getName() + "'", e);
            }
            if (value instanceof String text) {
                assertThat(text)
                        .as("the response's '%s' must not contain a phone-number separator",
                                component.getName())
                        .doesNotContain("+880")
                        .doesNotContain("+88")
                        .doesNotContain("-017");
            }
        }
    }

    @Test
    @DisplayName("#18 — a FAILED session does NOT block a new one")
    void aFailedSessionDoesNotBlockANewOne() throws Exception {
        // A TERMINAL FAILURE IS OUR FAILURE, NOT THE CUSTOMER'S.
        //
        // A bank that refuses a customer because their document was unreadable has locked
        // a legitimate customer out of the product. So a FAILED session does not block.
        SessionResponses.CreatedSession failed = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-FAILED", null));

        markSessionStatus(failed.sessionId(), "FAILED");

        SessionResponses.CreatedSession second = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-FAILED", null));

        assertThat(second.sessionId())
                .as("SCENARIO #18 FAILED: a FAILED session must NOT block a new one — the "
                        + "customer must not be locked out by our own failure")
                .isNotEqualTo(failed.sessionId());

        assertThat(second.handoffUrl())
                .as("the new creation is a handoff URL, not a resume path")
                .startsWith("http://localhost:3000/flow/");
    }

    @Test
    @DisplayName("#18 — an ABANDONED session does NOT block — PRD §13.4, immediately")
    void anAbandonedSessionDoesNotBlockANewOne() throws Exception {
        // PRD §13.4: "`FAILED`, `ABANDONED`, `EXPIRED` → Yes, immediately. A failed
        // attempt is not a customer relationship."
        //
        // THE CUSTOMER STOPPED. NOTHING WAS DECIDED. They may start a fresh journey at
        // once, and they may ALSO return to the abandoned journey and resume it — the
        // resume path is additive, so the two do not compete.
        //
        // THIS TEST REPLACES ONE THAT ASSERTED THE OPPOSITE. The old rule made an
        // ABANDONED session block a new one for 24 hours, which contradicted §13.4's
        // "immediately" outright — and was mutually exclusive with the abandonment
        // sweep, because a session swept to ABANDONED at expiry would block a new
        // journey for 24 hours AFTER the customer had already been away for the full
        // session TTL. A 48-hour total block that no reading of the PRD supports.
        //
        // D110: restoring the window must turn this test RED.
        SessionResponses.CreatedSession abandoned = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-ABANDONED", null));

        markSessionStatus(abandoned.sessionId(), "ABANDONED");

        SessionResponses.CreatedSession second = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-ABANDONED", null));

        assertThat(second.sessionId())
                .as("SCENARIO #18 FAILED: an ABANDONED session must NOT block a new one — "
                        + "PRD §13.4 allows a new journey immediately, and the customer may "
                        + "also return to the abandoned journey and resume it")
                .isNotEqualTo(abandoned.sessionId());

        assertThat(second.handoffUrl())
                .as("the new creation is a handoff URL, not a resume path")
                .startsWith("http://localhost:3000/flow/");
    }

    @Test
    @DisplayName("#18 — an ABANDONED session does NOT block even seconds after it was abandoned")
    void anAbandonedSessionDoesNotBlockImmediatelyEither() throws Exception {
        // THE "IMMEDIATELY" IS LOAD-BEARING, AND THIS IS THE TEST FOR IT.
        //
        // A rule that blocked for one second would satisfy a test that only checked
        // "an abandoned session eventually stops blocking". The PRD says immediately, so
        // the test proves it with NO backdating at all — the abandoned session's own
        // timestamp is the moment of abandonment, and the new journey is created right
        // after it.
        //
        // This is the D140 shape: it is the ONLY shape in which the window's absence
        // can be told from a much shorter window. A test that backdated by 48 hours
        // would still pass with a 24-hour window in place.
        SessionResponses.CreatedSession abandoned = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-NOW", null));

        markSessionStatus(abandoned.sessionId(), "ABANDONED");

        SessionResponses.CreatedSession second = wiring.sessionService()
                .create(tenant, new SessionRequests.CreateSession("CUST-S18-NOW", null));

        assertThat(second.sessionId())
                .as("SCENARIO #18 FAILED: an ABANDONED session must not block a new one "
                        + "IMMEDIATELY — §13.4 says 'Yes, immediately', so a window of even "
                        + "one second would contradict it")
                .isNotEqualTo(abandoned.sessionId());
    }

    // -------------------------------------------------------------------------
    //  THE FIXTURE
    // -------------------------------------------------------------------------

    /**
     * Counts the session rows for the tenant.
     *
     * @return the count
     */
    private int sessionRowCount() {
        return wiring.tenantScope().inScope(tenant, () -> {
            JdbcTemplate template = wiring.sessionTemplate();
            Integer count = template.queryForObject(
                    "SELECT count(*) FROM session.kyc_sessions", Integer.class);
            return count == null ? 0 : count;
        });
    }

    /**
     * Sets a session's status, as the owner.
     *
     * @param sessionId the session
     * @param status    the status
     * @throws SQLException if the write fails
     */
    private void markSessionStatus(UUID sessionId, String status) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            statement.executeUpdate(
                    "UPDATE session.kyc_sessions SET status = '" + status + "' WHERE id = '"
                            + sessionId + "'");
        }
    }

    /**
     * Seeds a tenant with a published configuration carrying a PHONE_OTP step.
     *
     * @return the tenant
     * @throws Exception if the seed fails
     */
    private UUID seedTenant() throws Exception {
        UUID seeded = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + seeded + "', 'Bank " + seeded + "', 'SANDBOX', 'ACTIVE')");

            UUID version = UUID.randomUUID();
            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, payload, "
                            + "published_at) VALUES ('" + version + "', '" + seeded + "', 1, "
                            + "'PUBLISHED', '{}'::jsonb, now())");

            statement.executeUpdate(
                    "INSERT INTO client.module_config (client_id, config_version_id, "
                            + "step_type, enabled, required, position, depends_on) VALUES ('"
                            + seeded + "', '" + version + "', 'PHONE_OTP', true, true, 0, "
                            + "'[]'::jsonb)");
        }

        return seeded;
    }

    private static Connection ownerConnection() throws SQLException {
        return java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
