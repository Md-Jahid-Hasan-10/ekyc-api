package com.ekyc.api.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReviewModel;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * THE ACCEPTANCE EVENT — WHEN IT IS WRITTEN, AND WHAT IT CARRIES.
 *
 * <p><strong>WHAT THIS FILE PROVES, AND WHY IT IS AN INTEGRATION TEST RATHER THAN A UNIT
 * TEST.</strong> The rule is not "the service calls the writer" — it is "the bank is told
 * about an accepted customer, and is NOT told about a customer whose case was submitted,
 * reviewed by a maker, or refused by a checker". A unit test with a mocked writer proves
 * that a method was called; only a test that reads the OUTBOX proves that the event was
 * actually written, on the right topic, carrying the right payload. So this file reads
 * {@code shared.outbox} directly.
 *
 * <p><strong>AND THE FIXTURE DOES NOT USE THE MECHANISM THE ASSERTION TESTS.</strong> The
 * case is put through the platform's OWN review and verdict services — the same code the
 * API calls — and the outbox is then read as the owner. If the fixture wrote the outbox row
 * itself, the assertion would be proving that the fixture can write an outbox row.
 *
 * <p><strong>AND THE OUTBOX IS READ ON THE OWNER'S CONNECTION.</strong> The outbox carries
 * forced row-level security, so a read on the workflow role's pool would be scoped to
 * whichever tenant happened to be set. The owner reads it so that "the event was written"
 * is not confused with "the event was visible to this one caller".
 */
@Testcontainers
class AcceptedWebhookEventIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_workflow_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static WorkflowService workflowService;

    private static ReviewService reviewService;

    private static VerdictService verdictService;

    private static JdbcTemplate workflowTemplate;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "workflow", POSTGRES.getUsername(),
                "session", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "workflow", POSTGRES.getPassword(),
                "session", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // ALL THREE SCHEMAS, IN ONE PASS.
        //
        // The `session` schema is in the list because its own migration V25 grants the
        // workflow role SELECT on the session's two step tables — and that grant names
        // the tables, so they have to exist before it runs. And the `shared` schema is
        // in the list because the acceptance event is written into `shared.outbox`.
        FlywayFactory flywayFactory = new FlywayFactory();
        Map<String, Flyway> flyways = flywayFactory.schemaFlyways(ownerDataSources, properties);
        flyways.get("session").migrate();
        flyways.get("workflow").migrate();
        flyways.get("shared").migrate();

        // THE SERVICES ARE BUILT OVER THE APP ROLE'S OWN POOL — NOT THE OWNER'S.
        //
        // This is load-bearing: the module's writes must land as the role that holds the
        // grants and is subject to the forced row-level security policies. A pool built
        // over the superuser would bypass the policies entirely, and every assertion
        // about the tenant boundary would be vacuous.
        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of("workflow", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of("workflow", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(appProperties);

        workflowTemplate = new JdbcTemplate(appDataSources.get("workflow"));

        WorkflowRepository repository = new WorkflowRepository(workflowTemplate);
        WorkflowTenantScope tenantScope =
                new WorkflowTenantScope(workflowTemplate, gatewayProperties());

        workflowService = new WorkflowService(repository, tenantScope);
        reviewService = new ReviewService(repository, tenantScope);
        verdictService = new VerdictService(repository, tenantScope,
                new AcceptedEventWriter(
                        new WorkflowOutboxWriter(workflowTemplate, gatewayProperties()),
                        gatewayProperties()),
                new AcceptedEventPayloadBuilder(workflowTemplate));
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  1. WHEN THE EVENT IS WRITTEN
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("THE BANK IS TOLD when a CHECKER accepts — and the event is on the "
            + "ekyc.accepted topic")
    void aCheckerAcceptanceWritesTheEvent() {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = acceptedCase(tenant);

        List<OutboxRow> rows = outboxRows(applicationId, "ekyc.accepted");

        assertThat(rows)
                .as("the bank must be told about an accepted customer")
                .hasSize(1);

        assertThat(rows.get(0).eventId())
                .as("the event id is the idempotency key, and it is DERIVED from the "
                        + "case and the round")
                .isEqualTo(AcceptedEventWriter.eventIdFor(applicationId, 1));
    }

    @Test
    @DisplayName("THE BANK IS NOT TOLD when the customer SUBMITS — a submission is not an "
            + "acceptance")
    void aSubmissionDoesNotWriteTheEvent() {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = workflowService.submit(tenant, UUID.randomUUID(),
                new WorkflowService.Submission("CUST-1", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null))
                .application().id();

        assertThat(outboxRows(applicationId, "ekyc.accepted"))
                .as("a customer submitting their details is not an acceptance, and a bank "
                        + "that provisions an account on this event would provision it "
                        + "for every customer who ever started a journey")
                .isEmpty();
    }

    @Test
    @DisplayName("THE BANK IS NOT TOLD when the MAKER approves — the maker's approval moves "
            + "the case, it does not decide it")
    void aMakerApprovalDoesNotWriteTheEvent() {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = workflowService.submit(tenant, UUID.randomUUID(),
                new WorkflowService.Submission("CUST-1", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null))
                .application().id();

        reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        assertThat(outboxRows(applicationId, "ekyc.accepted"))
                .as("the maker's approval moves the case to the checker. The checker has "
                        + "not decided anything yet, and the bank must not be told that a "
                        + "customer was accepted before the second pair of eyes has looked")
                .isEmpty();
    }

    @Test
    @DisplayName("THE BANK IS NOT TOLD when the CHECKER REFUSES — a refusal is not an "
            + "acceptance")
    void aCheckerRejectionDoesNotWriteTheEvent() {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = decidedCase(tenant,
                KycApplication.ReviewAction.REJECT,
                KycApplication.Verdict.REJECT,
                com.ekyc.contracts.domain.ReasonCode.DOCUMENT_QUALITY_FAILED);

        assertThat(outboxRows(applicationId, "ekyc.accepted"))
                .as("a bank that receives an acceptance-shaped event for a refused case "
                        + "will provision an account for a customer who was refused")
                .isEmpty();
    }

    @Test
    @DisplayName("A SECOND ACCEPTANCE OF THE SAME CASE DOES NOT PRODUCE A SECOND EVENT — "
            + "the event id is derived, so the outbox refuses the duplicate")
    void aReAcceptanceDoesNotDuplicateTheEvent() {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = acceptedCase(tenant);

        assertThat(outboxRows(applicationId, "ekyc.accepted"))
                .as("there must be exactly one event for one acceptance")
                .hasSize(1);

        // THE SAME ACCEPTANCE, PRODUCED A SECOND TIME.
        //
        // The event id is DERIVED from the case and the round, so the second attempt
        // writes the same event id — and the outbox's uniqueness on (event_id, topic)
        // refuses the second row. The verdict's OWN uniqueness is on
        // (application_id, round), so the second `decide` is refused before it even
        // reaches the event.
        assertThatThrownBy(() -> verdictService.decide(tenant, applicationId,
                KycApplication.Verdict.APPROVE, null, null))
                .as("a case that has already been decided cannot be decided again — and "
                        + "the refusal must be a refusal, not a second event")
                .isInstanceOf(WorkflowExceptions.WorkflowException.class);

        assertThat(outboxRows(applicationId, "ekyc.accepted"))
                .as("one acceptance, one event — the bank must be told once")
                .hasSize(1);

        // THE DERIVATION IS THE IDEMPOTENCY.
        //
        // The event id is DERIVED from the case and the round, so a second attempt at the
        // same acceptance writes the same event id. A random id would make every retry a
        // new fact, and the bank would be told twice.
        assertThat(AcceptedEventWriter.eventIdFor(applicationId, 1))
                .as("the derivation must be stable — this is what makes a re-acceptance a "
                        + "duplicate rather than a second delivery")
                .isEqualTo(AcceptedEventWriter.eventIdFor(applicationId, 1));

        assertThat(AcceptedEventWriter.eventIdFor(applicationId, 2))
                .as("a CORRECTED case accepted again is a DIFFERENT fact, and it must get "
                        + "a different event id — otherwise the bank would keep the wrong "
                        + "record")
                .isNotEqualTo(AcceptedEventWriter.eventIdFor(applicationId, 1));
    }

    @Test
    @DisplayName("THE EVENT IS ON ITS OWN TOPIC AND ON audit.event — two consumers, two "
            + "subscriptions, one fact")
    void theEventIsWrittenOnBothTopics() {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = acceptedCase(tenant);

        assertThat(outboxRows(applicationId, "ekyc.accepted"))
                .as("the webhook consumer reads ekyc.accepted and nothing else")
                .hasSize(1);

        assertThat(outboxRows(applicationId, "audit.event"))
                .as("the audit consumer reads audit.event and nothing else, so the "
                        + "acceptance must be on the audit trail as well")
                .hasSize(1);
    }

    // -------------------------------------------------------------------------
    //  2. WHAT THE EVENT CARRIES
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("THE PAYLOAD CARRIES THE ACCEPTANCE, THE CASE, AND THE CUSTOMER'S "
            + "IDENTIFIERS — and nothing secret")
    void thePayloadCarriesTheAcceptance() throws Exception {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = acceptedCase(tenant);

        OutboxRow row = outboxRows(applicationId, "ekyc.accepted").get(0);

        // THE PAYLOAD IS PARSED, NOT MATCHED AS TEXT.
        //
        // The outbox stores the envelope as JSON, and the serialiser's spacing is not
        // part of the contract — a text assertion on `"acceptanceStatus":"ACCEPTED"`
        // would fail the moment the serialiser emitted a space, and it would say
        // nothing about the bank. So the payload is PARSED and the FIELDS are checked.
        JsonNode envelope = new ObjectMapper().readTree(row.payload());
        JsonNode payload = envelope.get("payload");

        assertThat(payload)
                .as("the payload must say what happened")
                .isNotNull();

        assertThat(payload.get("acceptanceStatus").asText())
                .as("the payload must say what happened")
                .isEqualTo("ACCEPTED");

        assertThat(payload.get("applicationId").asText())
                .as("the payload must carry the case")
                .isEqualTo(applicationId.toString());

        assertThat(payload.get("clientId").asText())
                .as("the payload must carry the tenant, so a payload received out of "
                        + "context is still attributable")
                .isEqualTo(tenant.toString());

        assertThat(payload.get("round").asInt())
                .as("the payload must carry the round, so the bank can tell a first "
                        + "acceptance from a corrected one")
                .isEqualTo(1);

        assertThat(envelope.get("eventType").asText())
                .as("the envelope must name the event — the bank subscribes to it by name")
                .isEqualTo("ekyc.accepted");

        assertThat(payload.get("schema_version").asText())
                .as("the payload must carry its own schema version — a bank that stores the "
                        + "payload cannot parse it if the shape changes under it. This is "
                        + "NOT the envelope's version, which is the contracts library's "
                        + "version and which the bank does not parse")
                .isEqualTo("1.0");

        assertThat(row.payload())
                .as("the payload must NOT carry a password, a token, or a signing secret")
                .doesNotContain("password")
                .doesNotContain("token")
                .doesNotContain("secret")
                .doesNotContain("signingSecret")
                .doesNotContain("secretHash");
    }

    @Test
    @DisplayName("THE PAYLOAD'S STEP SECTION CARRIES EVERY PINNED STEP, WITH ITS OWN "
            + "STATUS — so a bank can tell 'asked and not answered' from 'never asked'")
    void thePayloadCarriesTheStepStatuses() throws Exception {
        UUID tenant = UUID.randomUUID();
        UUID applicationId = acceptedCase(tenant);

        JsonNode envelope = new ObjectMapper()
                .readTree(outboxRows(applicationId, "ekyc.accepted").get(0).payload());
        JsonNode steps = envelope.get("payload").get("steps");

        assertThat(steps)
                .as("the step map must name every step the session pinned")
                .isNotNull();

        assertThat(steps.isObject())
                .as("the step map must be an object keyed by step name, so a bank can "
                        + "look up one step without parsing an array")
                .isTrue();

        assertThat(steps.fieldNames())
                .as("the step map must name the steps — a map carrying only the steps "
                        + "that produced data would leave the bank unable to tell 'the "
                        + "customer was never asked this' from 'the platform does not "
                        + "know this step exists'")
                .toIterable()
                .contains("PHONE_OTP", "ID_VERIFICATION", "E_SIGNATURE");

        assertThat(steps.get("PHONE_OTP").get("status").asText())
                .as("each step must carry a machine-readable status, because a payload "
                        + "that distinguished the three only by whether the data was "
                        + "present would force the bank to infer the reason from the "
                        + "absence")
                .isEqualTo("COMPLETED");

        assertThat(steps.get("ID_VERIFICATION").get("status").asText())
                .as("an ENABLED step that was not completed is NOT_COMPLETED — and that is "
                        + "NOT the same as a disabled step, because it is a gap the bank "
                        + "must chase")
                .isEqualTo("NOT_COMPLETED");

        assertThat(steps.get("E_SIGNATURE").get("status").asText())
                .as("a DISABLED step is NOT_APPLICABLE — the customer was never asked, so "
                        + "there is no gap to chase")
                .isEqualTo("NOT_APPLICABLE");

        assertThat(steps.get("E_SIGNATURE").get("data").isNull())
                .as("a disabled step's data is null, always — reading something anyway "
                        + "would report the customer as having answered a question the "
                        + "bank never asked")
                .isTrue();

        assertThat(steps.get("PHONE_OTP").get("required").isBoolean())
                .as("each step must say whether it was required, so the bank can tell a "
                        + "missing optional answer from a missing required one")
                .isTrue();

        assertThat(steps.get("PHONE_OTP").get("data"))
                .as("a COMPLETED step must carry the value the customer gave")
                .isNotNull();
    }

    // -------------------------------------------------------------------------
    //  THE HELPERS
    // -------------------------------------------------------------------------

    /**
     * A case that has been accepted by a checker.
     *
     * <p><strong>THE FIXTURE GOES THROUGH THE PLATFORM'S OWN REVIEW AND VERDICT
     * SERVICES.</strong> The assertion is about when the event is written, so the
     * acceptance must be produced by the same code the API calls — otherwise the test
     * would be proving that the fixture can write an outbox row.
     *
     * <p><strong>AND THE VERDICT IS PART OF THE ACCEPTANCE, NOT A SEPARATE ACT.</strong>
     * The review records what the reviewer DID and moves the case; the verdict records
     * the OUTCOME that the reviews produced, and the event is written with the verdict.
     * A fixture that stopped at the review would leave the case in ACCEPTED with no
     * verdict — and every assertion in this file would be measuring a case that was
     * never really decided.
     */
    private UUID acceptedCase(UUID tenant) {
        return decidedCase(tenant, KycApplication.ReviewAction.APPROVE,
                KycApplication.Verdict.APPROVE, null);
    }

    /**
     * A case that has been DECIDED — approved or refused by a checker.
     *
     * @param tenant     the tenant
     * @param action     the checker's action
     * @param verdict    the verdict to record
     * @param reasonCode the reason code, or null
     * @return the case's id
     */
    private UUID decidedCase(UUID tenant,
            KycApplication.ReviewAction action,
            KycApplication.Verdict verdict,
            com.ekyc.contracts.domain.ReasonCode reasonCode) {

        UUID sessionId = UUID.randomUUID();

        // THE SESSION'S PINNED PLAN, WITH ITS THREE STATES.
        //
        // The payload's step section is read from the session's OWN pinned plan — not
        // from the bank's current configuration — so the fixture has to pin a plan for
        // the step section to say anything. Three steps, one of each state:
        //
        //    PHONE_OTP        enabled, completed, with an answer
        //    ID_VERIFICATION  enabled, NOT completed — a gap the bank must chase
        //    E_SIGNATURE      DISABLED — the customer was never asked
        seedSessionSteps(tenant, sessionId);

        UUID applicationId = workflowService.submit(tenant, sessionId,
                new WorkflowService.Submission("CUST-1", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, null, null))
                .application().id();

        reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        reviewService.review(tenant, applicationId, UUID.randomUUID(),
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        action, reasonCode, null));

        // THE VERDICT, AND WITH IT THE EVENT.
        //
        // The review moved the case to ACCEPTED; the verdict records the outcome, and the
        // acceptance event is written with the verdict. The controller does exactly this
        // — a review, and then `decide` for the checker's approval or refusal — so the
        // fixture does the same.
        verdictService.decide(tenant, applicationId, verdict, reasonCode, null);

        return applicationId;
    }

    /**
     * Pins a session's plan: one completed step, one enabled-but-unfinished step, and one
     * disabled step.
     *
     * <p><strong>SEEDED AS THE OWNER, AND NOT THROUGH THE SESSION MODULE.</strong> The
     * assertion is about what the PAYLOAD says, and the payload is assembled from these
     * rows. If the fixture built them through the session module, a failure here would be
     * a failure of the session module's own machinery, and the step-status rule would
     * never be tested at all.
     *
     * @param tenant    the tenant
     * @param sessionId the session
     */
    private void seedSessionSteps(UUID tenant, UUID sessionId) {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {

            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO session.session_steps
                        (client_id, session_id, step_type, position, required, enabled,
                         status, completed_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                // PHONE_OTP — enabled, required, and completed.
                statement.setObject(1, tenant);
                statement.setObject(2, sessionId);
                statement.setString(3, "PHONE_OTP");
                statement.setInt(4, 0);
                statement.setBoolean(5, true);
                statement.setBoolean(6, true);
                statement.setString(7, "SUCCESS");
                statement.setObject(8, java.sql.Timestamp.from(java.time.Instant.now()));
                statement.executeUpdate();

                // ID_VERIFICATION — enabled, required, and NOT completed.
                //
                // A PENDING step has NO completed_at — the schema's own constraint says a
                // step that has not finished has not been completed at any time.
                statement.setObject(1, tenant);
                statement.setObject(2, sessionId);
                statement.setString(3, "ID_VERIFICATION");
                statement.setInt(4, 1);
                statement.setBoolean(5, true);
                statement.setBoolean(6, true);
                statement.setString(7, "PENDING");
                statement.setObject(8, null);
                statement.executeUpdate();

                // E_SIGNATURE — DISABLED for this tenant.
                statement.setObject(1, tenant);
                statement.setObject(2, sessionId);
                statement.setString(3, "E_SIGNATURE");
                statement.setInt(4, 2);
                statement.setBoolean(5, false);
                statement.setBoolean(6, false);
                statement.setString(7, "NOT_APPLICABLE");
                statement.setObject(8, java.sql.Timestamp.from(java.time.Instant.now()));
                statement.executeUpdate();
            }

            try (PreparedStatement statement = connection.prepareStatement(
                    """
                    INSERT INTO session.step_results
                        (client_id, session_id, step_type, status, result, created_at)
                    VALUES (?, ?, ?, 'SUCCESS', ?::jsonb, now())
                    """)) {
                statement.setObject(1, tenant);
                statement.setObject(2, sessionId);
                statement.setString(3, "PHONE_OTP");
                statement.setString(4, "{\"phoneNumber\": \"+8801700000000\"}");
                statement.executeUpdate();
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not seed the session's steps", exception);
        }
    }

    /**
     * The outbox rows for a case, on a topic.
     *
     * <p><strong>READ ON THE OWNER'S CONNECTION.</strong> The outbox carries forced
     * row-level security, so a read on a role's own pool would be scoped to whichever
     * tenant happened to be set. The owner reads it so that "the event was written" is not
     * confused with "the event was visible to this one caller".
     */
    private List<OutboxRow> outboxRows(UUID applicationId, String topic) {
        List<OutboxRow> rows = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT event_id, payload::text AS payload FROM shared.outbox "
                                + "WHERE aggregate_id = ? AND topic = ?")) {
            statement.setObject(1, applicationId);
            statement.setString(2, topic);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    rows.add(new OutboxRow(results.getObject("event_id", UUID.class),
                            results.getString("payload")));
                }
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("could not read the outbox", exception);
        }
        return rows;
    }

    /**
     * One outbox row.
     *
     * @param eventId the event's id
     * @param payload the event's payload, as text
     */
    private record OutboxRow(UUID eventId, String payload) {
    }
}
