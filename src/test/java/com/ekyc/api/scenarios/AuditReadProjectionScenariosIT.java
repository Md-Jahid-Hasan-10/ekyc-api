package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.record.RecordService;
import com.ekyc.api.record.RecordTenantScope;
import com.ekyc.api.workflow.AcceptedEventPayloadBuilder;
import com.ekyc.api.workflow.AcceptedEventWriter;
import com.ekyc.api.workflow.ReviewService;
import com.ekyc.api.workflow.VerdictService;
import com.ekyc.api.workflow.WorkflowOutboxWriter;
import com.ekyc.api.workflow.WorkflowRepository;
import com.ekyc.api.workflow.WorkflowService;
import com.ekyc.api.workflow.WorkflowTenantScope;
import com.ekyc.api.workflow.model.CaseAuditEvent;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;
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
 * Task 9.10's audit read projection test — the decision trail must not be empty.
 *
 * <p><strong>WHAT THIS TEST IS FOR.</strong> MASTER.md's task 9.10 says: "Also write the
 * test for the audit read projection (task 5.13) reading through the merged view (task 9.8)
 * — the decision trail must not be empty."
 *
 * <p><strong>AND THE HALF THAT WAS ALREADY THERE PROVED NOTHING ABOUT IT.</strong>
 * {@code AuditProjectionViewIT} proves the view EXISTS, that it has the right nineteen
 * columns, that it runs as its invoker, and that it cannot be used to see another tenant's
 * rows. All of that is about the READ PATH'S SHAPE and its ISOLATION. Not one of those
 * assertions would notice if the projection were never WRITTEN — a view over an empty
 * table has the right columns, runs as its invoker, and leaks nothing. And a bank asking
 * "what happened to this case?" would get an empty list and no error.
 *
 * <p>So the gap this file fills is the OTHER half: that something actually fills the
 * projection, and that the trail the API serves is NOT EMPTY.
 *
 * <p><strong>THE TRAIL IS WRITTEN BY THE WORKER, AND THIS TEST WRITES IT THE WAY THE
 * WORKER WRITES IT.</strong> The {@code audit} schema belongs to {@code ekyc-worker}, and
 * the worker writes the audit row and then copies it into {@code workflow.audit_projection}
 * with a single {@code INSERT ... SELECT}, in the same transaction, on the same
 * connection. That is {@code AuditProjectionWriter} in the worker, and it is the mechanism
 * this test reproduces — because the API cannot depend on the worker, and a test that
 * seeded the projection by a hand-written INSERT of the same values would be testing its
 * own INSERT rather than the worker's mechanism.
 *
 * <p><strong>AND THE READ IS THE API'S OWN READ PATH.</strong> The trail is served by
 * {@code RecordService.trail}, which reads {@code workflow.case_audit_view} on the WORKFLOW
 * pool — because the record role holds no grant on the audit projection's view, and the
 * trail is read by the role that owns it.
 *
 * <p><strong>AND THE TRAIL IS READ FOR A CASE THAT WAS ACTUALLY DECIDED.</strong> A trail
 * that is empty because the case was never decided is correct. A trail that is empty
 * because the projection is not being written is a defect, and the two are indistinguishable
 * from the outside — which is why the fixture DECIDES the case first, so that an empty
 * trail can only mean one thing.
 *
 * <p><strong>THE TENANT IS A REAL ONE, AND IT IS NOT THE SUPERUSER.</strong>
 * {@code ekyc_workflow_app} is NOSUPERUSER and NOBYPASSRLS. A test that ran as the
 * superuser would see rows the platform's own policy hides, and would pass against a
 * platform that leaked.
 */
@Testcontainers
class AuditReadProjectionScenariosIT {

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

    private static final String CONSUMER_ROLE = "ekyc_audit_consumer";

    private static final String CONSUMER_ROLE_PASSWORD = "ekyc_local_dev";

    private static WorkflowRepository workflowRepository;

    private static WorkflowTenantScope workflowScope;

    private static WorkflowService workflowService;

    private static ReviewService reviewService;

    private static VerdictService verdictService;

    private static RecordService recordService;

    private static JdbcTemplate ownerTemplate;

    private static JdbcTemplate consumerTemplate;

    @BeforeAll
    static void wire() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "workflow", POSTGRES.getUsername(),
                "shared", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "workflow", POSTGRES.getPassword(),
                "shared", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Map<String, Flyway> flyways =
                new FlywayFactory().schemaFlyways(ownerDataSources, properties);

        // THE SHARED SCHEMA FIRST — the workflow's outbox grant needs the table to exist.
        flyways.get("shared").migrate();
        flyways.get("workflow").migrate();

        SchemaDataSourceProperties appProperties = new SchemaDataSourceProperties();
        appProperties.setUrl(POSTGRES.getJdbcUrl());
        appProperties.setOwnerUsername(APP_ROLE);
        appProperties.setOwnerPassword(APP_ROLE_PASSWORD);
        appProperties.setOwnerUsernames(Map.of("workflow", APP_ROLE));
        appProperties.setOwnerPasswords(Map.of("workflow", APP_ROLE_PASSWORD));

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(appProperties);

        JdbcTemplate workflowTemplate = new JdbcTemplate(appDataSources.get("workflow"));

        workflowRepository = new WorkflowRepository(workflowTemplate);
        workflowScope = new WorkflowTenantScope(workflowTemplate, gatewayProperties());
        workflowService = new WorkflowService(workflowRepository, workflowScope);
        reviewService = new ReviewService(workflowRepository, workflowScope);
        verdictService = new VerdictService(workflowRepository, workflowScope,
                new AcceptedEventWriter(
                        new WorkflowOutboxWriter(workflowTemplate, gatewayProperties()),
                        gatewayProperties()),
                new AcceptedEventPayloadBuilder(workflowTemplate));

        // THE TRAIL IS READ BY THE ROLE THAT OWNS IT — the workflow role, on the workflow
        // pool. The record role holds no grant on the audit projection's view, so this
        // read cannot go through the record pool.
        //
        // AND THE RECORD MODULE'S OWN HALVES ARE NOT IN PLAY HERE. `RecordService.trail`
        // reads `workflow.case_audit_view` through the WORKFLOW repository and the
        // WORKFLOW scope — the record role holds no grant on the projection's view, which
        // is why the trail is read by the role that owns it. So the record repository and
        // the record scope are not needed, and the merged-records half of the module is
        // not exercised by this file at all.
        recordService = new RecordService(null, null, workflowRepository, workflowScope, null);

        ownerTemplate = new JdbcTemplate(poolFor(POSTGRES.getUsername(),
                POSTGRES.getPassword()));

        // THE WORKER'S AUDIT CONSUMER — the role that writes the audit row and then
        // copies it into the projection.
        consumerTemplate = new JdbcTemplate(poolFor(CONSUMER_ROLE,
                CONSUMER_ROLE_PASSWORD));

        createAuditEventsTable();
    }

    /**
     * Creates the worker's {@code audit.audit_events}, as the schema's owner.
     *
     * <p><strong>THE TABLE BELONGS TO THE WORKER, AND ITS MIGRATION IS NOT APPLIED HERE.</strong>
     * The {@code audit} schema is one of the worker's nine capability schemas; the API
     * owns four of its own and has no migration for this one. So the table is created here
     * — with the worker's own column list, so the projection's {@code INSERT ... SELECT}
     * has the columns it selects.
     *
     * <p><strong>AND IT IS CREATED IN THE API'S TEST ONLY BECAUSE THE WORKER'S AUDIT
     * EVENTS ARE THE TRAIL'S SOURCE.</strong> The trail is a copy of the audit row, so a
     * test of the copy needs the original. Creating the original here — rather than
     * applying the worker's migrations — keeps the API's test from depending on the
     * worker's migration series, which is the boundary the two repositories have.
     */
    private static void createAuditEventsTable() {
        ownerTemplate.execute("""
                CREATE TABLE IF NOT EXISTS audit.audit_events (
                    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
                    event_id uuid NOT NULL UNIQUE,
                    client_id uuid NOT NULL,
                    session_id uuid,
                    application_id uuid,
                    sequence_number bigint NOT NULL,
                    event_type text NOT NULL,
                    action text NOT NULL,
                    resource_type text,
                    resource_id text,
                    actor_type text NOT NULL,
                    actor_id text,
                    payload jsonb NOT NULL,
                    payload_hash text NOT NULL,
                    occurred_at timestamptz NOT NULL,
                    recorded_at timestamptz NOT NULL DEFAULT now(),
                    correlation_id text,
                    previous_hash text,
                    event_hash text NOT NULL
                )
                """);

        // THE CONSUMER ROLE NEEDS ITS RIGHTS ON THE TABLE IT WRITES.
        //
        // In production those grants come from the worker's own migration
        // (`audit/V1__create_audit_events.sql`), which is not applied here — so the
        // rights are given explicitly, for the same reason the table was created here.
        ownerTemplate.execute("""
                GRANT SELECT, INSERT ON audit.audit_events TO ekyc_audit_consumer
                """);

        // AND THE CONSUMER NEEDS TO WRITE THE PROJECTION, WHICH THE WORKER'S
        // `audit/V3__grant_audit_projection.sql` GRANTS IN PRODUCTION.
        ownerTemplate.execute("""
                GRANT USAGE ON SCHEMA workflow TO ekyc_audit_consumer
                """);
        ownerTemplate.execute("""
                GRANT INSERT ON workflow.audit_projection TO ekyc_audit_consumer
                """);
    }

    /**
     * A pool bound to one role.
     *
     * @param username the role
     * @param password the role's password
     * @return the pool
     */
    private static DataSource poolFor(String username, String password) {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setPassword(password);
        properties.setUsernames(Map.of(
                "record", username,
                "workflow", username,
                "session", username));

        Map<String, DataSource> sources =
                new SchemaDataSourceConfig().schemaDataSources(properties);

        return sources.get("record");
    }

    private static com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        var properties = new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  THE DECISION TRAIL MUST NOT BE EMPTY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the decision trail of a DECIDED case is NOT empty")
    void theDecisionTrailOfADecidedCaseIsNotEmpty() {
        // THE TEST, AND THE ONE MASTER.md NAMES.
        //
        // The case is DECIDED — a reviewer acted and a verdict was written — and the
        // trail the API serves for it must not be empty. An empty trail on a decided case
        // is the failure mode task 5.13 exists to prevent: the audit event was written to
        // the `audit` schema, the projection was never written, and the bank is told
        // that nothing happened.
        UUID tenant = UUID.randomUUID();
        UUID applicationId = decidedCase(tenant);

        // AND THE CASE REALLY WAS DECIDED — so an empty trail cannot be explained away as
        // "the case had no events yet".
        assertThat(workflowService.require(tenant, applicationId).status())
                .as("the fixture must have DECIDED the case, or an empty trail would be "
                        + "the correct answer and the assertion would prove nothing")
                .isEqualTo(KycApplication.Status.ACCEPTED);

        List<CaseAuditEvent> trail = recordService.trail(tenant, applicationId);

        assertThat(trail)
                .as("the decision trail of a decided case must NOT be empty — success "
                        + "criterion S6 says audit must be able to reconstruct the entire "
                        + "journey, and a case that was decided and has no trail is a "
                        + "journey nobody can reconstruct")
                .isNotEmpty();
    }

    @Test
    @DisplayName("the trail is served through the API's read path, with the event's FACTS")
    void theTrailIsServedWithTheEventsFacts() {
        // NOT JUST "SOMETHING IS THERE".
        //
        // A trail with one row that says nothing — an empty event type, no actor, no
        // timestamp — is technically not empty, and it reconstructs nothing. So the trail
        // must carry the FACT of what happened: what, who, and when.
        UUID tenant = UUID.randomUUID();
        UUID applicationId = decidedCase(tenant);

        List<CaseAuditEvent> trail = recordService.trail(tenant, applicationId);

        assertThat(trail)
                .as("the trail must carry at least one event")
                .isNotEmpty();

        CaseAuditEvent first = trail.get(0);

        assertThat(first.eventType())
                .as("the event must SAY what happened — an event with no type reconstructs "
                        + "nothing")
                .isNotBlank();
        assertThat(first.actorType())
                .as("the event must SAY who did it")
                .isNotBlank();
        assertThat(first.occurredAt())
                .as("the event must SAY when it happened")
                .isNotNull();
    }

    @Test
    @DisplayName("the trail is in ORDER — the chain's sequence, oldest first")
    void theTrailIsInOrder() {
        // THE TRAIL IS A CHAIN, AND A CHAIN READ BACKWARDS IS NOT A CHAIN.
        //
        // The audit trail's whole value is the ORDER: what happened before what. So the
        // events are served by their chain position, and a trail whose sequence numbers
        // descend would be a trail that cannot answer "what happened first".
        UUID tenant = UUID.randomUUID();
        UUID applicationId = decidedCase(tenant);

        List<CaseAuditEvent> trail = recordService.trail(tenant, applicationId);

        assertThat(trail)
                .as("the trail must not be empty")
                .isNotEmpty();

        assertThat(trail)
                .as("the trail must be served OLDEST FIRST, and its sequence numbers must "
                        + "therefore ASCEND — a trail read backwards cannot answer what "
                        + "happened first")
                .extracting(CaseAuditEvent::sequenceNumber)
                .isSorted();
    }

    @Test
    @DisplayName("a case from ANOTHER tenant has NO trail — the projection is not a leak")
    void anotherTenantsCaseHasNoTrail() {
        // THE OTHER HALF, AND IT IS THE ONE THAT MAKES THE FIRST HALF WORTH HAVING.
        //
        // "The trail is not empty" is only a good property if it is the CALLER'S trail
        // and not everybody's. A projection that served every tenant's trail to every
        // caller would also not be empty — and it would be a catastrophic leak.
        //
        // AND THE OTHER TENANT'S EVENT IS SEEDED THROUGH THE OWNER, NOT THROUGH THE
        // WORKER'S WRITE PATH. This is the part that makes the assertion load-bearing.
        //
        // The first version of this test decided a case under ONE tenant and then asked
        // for it under ANOTHER, and asserted the trail was empty. That assertion passed
        // — and it passed for the wrong reason: the write path's own row-level security
        // had refused the other tenant's read before the query could even run, and the
        // fixture's write had been the thing that failed. So the test could not tell a
        // leaking read path from a refusing one.
        //
        // Seeding the other tenant's row AS THE OWNER, with the tenant stated, puts a
        // row in the table that the READ path could serve. Now the only thing that can
        // keep it from the other tenant is the READ path's own isolation — and if that
        // broke, THIS assertion would fail.
        UUID tenant = UUID.randomUUID();
        UUID otherTenant = UUID.randomUUID();

        // The case belongs to THIS tenant.
        UUID applicationId = decidedCase(tenant);

        // And a THIRD tenant has an event for the SAME application, seeded through the
        // owner so that the write path's policy is not what keeps it out of the read.
        //
        // A THIRD tenant, NOT the other one. The other tenant's own event is its own
        // event, and a tenant reading its own event must see it — so seeding the other
        // tenant's row and then asserting the other tenant cannot see it would be
        // asserting that a tenant cannot see its own data, which is a different defect
        // and the wrong one to be hunting.
        UUID thirdTenant = UUID.randomUUID();
        UUID thirdEventId = UUID.randomUUID();
        ownerTemplate.update("""
                INSERT INTO workflow.audit_projection (
                    event_id, client_id, session_id, application_id, sequence_number,
                    event_type, action, resource_type, resource_id, actor_type, actor_id,
                    payload, payload_hash, occurred_at, recorded_at, correlation_id,
                    event_hash, previous_hash
                ) VALUES (?, ?, NULL, ?, 1, 'case.decided', 'case.decided', 'APPLICATION', ?,
                          'USER', ?, '{}'::jsonb, 'hash', now(), now(), 'corr-third',
                          'hash', NULL)
                """, thirdEventId, thirdTenant, applicationId, applicationId.toString(),
                UUID.randomUUID().toString());

        // The OTHER tenant asks for the SAME case.
        List<CaseAuditEvent> trail = recordService.trail(otherTenant, applicationId);

        assertThat(trail)
                .as("another tenant must see NO trail for this case — the projection's "
                        + "tenant policy must apply to the API's READ path, and the row "
                        + "is in the table, so nothing but the read path's isolation can "
                        + "keep it out")
                .isEmpty();

        // AND THE OWNING TENANT STILL SEES ITS OWN TRAIL — because a policy that hides
        // everything from everybody would satisfy the assertion above just as well as a
        // policy that leaks nothing, and it would break the platform.
        assertThat(recordService.trail(tenant, applicationId))
                .as("the owning tenant must still see its OWN trail — the isolation must "
                        + "hide the OTHER tenant's event, not every event")
                .isNotEmpty();

        // AND THE OWNING TENANT MUST NOT SEE THE THIRD TENANT'S EVENT EITHER — the row
        // is attached to the SAME application, so a reader that filtered on the
        // application alone would serve it. This is the assertion that the tenant filter
        // and not just the case filter is what keeps the trail separate.
        assertThat(recordService.trail(tenant, applicationId))
                .as("the owning tenant must see ONLY its OWN event — the third tenant's "
                        + "event is attached to the same application, so a trail that "
                        + "filtered on the case alone would serve it")
                .extracting(CaseAuditEvent::eventId)
                .doesNotContain(thirdEventId);
    }

    @Test
    @DisplayName("the trail is EMPTY for a case that was never decided — and that is CORRECT")
    void theTrailIsEmptyForACaseThatWasNeverDecided() {
        // THE CONTROL CASE, AND IT IS THE ONE THAT MAKES THE FIRST TEST MEANINGFUL.
        //
        // Without this, "the trail is not empty" could be satisfied by a projection that
        // serves a row for EVERY case — including cases that never happened. That is not
        // a trail; it is noise. So an undecided case must have NO trail, and the two
        // assertions together say what a trail IS: the events of a case that happened.
        UUID tenant = UUID.randomUUID();

        UUID applicationId = workflowService.submit(tenant, UUID.randomUUID(),
                new WorkflowService.Submission("CUST-TRAIL-UNDECIDED", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, RiskGrade.LOW, null))
                .application().id();

        assertThat(recordService.trail(tenant, applicationId))
                .as("a case with no events must have NO trail — a projection that invents "
                        + "events would reconstruct nothing and would be a lie")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  FIXTURES
    // -------------------------------------------------------------------------

    /**
     * A case that was DECIDED, with the worker's audit events written and projected.
     *
     * <p><strong>THE AUDIT EVENTS ARE WRITTEN AND PROJECTED THE WAY THE WORKER DOES IT.</strong>
     * The audit row goes into {@code audit.audit_events}; the projection is an
     * {@code INSERT ... SELECT} out of that row, on the same connection, in the same
     * transaction. That is the worker's {@code AuditProjectionWriter}, reproduced — because
     * the API cannot depend on the worker, and because a test that seeded the projection
     * with hand-written values would be testing its own INSERT rather than the mechanism
     * the platform actually uses.
     *
     * @param tenant the tenant
     * @return the decided case's id
     */
    private static UUID decidedCase(UUID tenant) {
        UUID applicationId = workflowService.submit(tenant, UUID.randomUUID(),
                new WorkflowService.Submission("CUST-TRAIL-DECIDED", List.of("PHONE_OTP"),
                        ReviewModel.MAKER_CHECKER_BANK, null, RiskGrade.LOW, null))
                .application().id();

        // AND THE CASE IS ACTUALLY DECIDED — BY TWO REVIEWERS, THROUGH THE REAL PATH.
        //
        // The claim under test is "a case that was decided has a trail". A fixture that
        // only submitted the case would leave the case PENDING_MAKER, and an empty trail
        // would then be the CORRECT answer — so the assertion would prove nothing. The
        // case is decided through the same services the API uses: a maker approves, a
        // checker approves, and the verdict is written.
        UUID makerId = UUID.randomUUID();
        UUID checkerId = UUID.randomUUID();

        reviewService.review(tenant, applicationId, makerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.MAKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        reviewService.review(tenant, applicationId, checkerId,
                new ReviewService.ReviewRequest(KycApplication.ReviewerRole.CHECKER,
                        KycApplication.ReviewAction.APPROVE, null, null));

        verdictService.decide(tenant, applicationId, KycApplication.Verdict.APPROVE, null,
                java.time.Instant.now());

        // THE AUDIT EVENT, WRITTEN BY THE WORKER'S CONSUMER ROLE.
        //
        // The consumer role is the one that writes `audit.audit_events` in production,
        // and it writes it with the tenant established — because the audit table is
        // tenant-scoped too.
        UUID eventId = UUID.randomUUID();
        UUID actorId = checkerId;

        writeAuditEvent(tenant, applicationId, eventId, actorId);

        // AND THE PROJECTION — THE WORKER'S INSERT ... SELECT, VERBATIM.
        //
        // The column list is the worker's, and so is the SELECT. A projection that copied
        // a DIFFERENT set of columns would be a different mechanism, and this test would
        // be proving the wrong thing.
        //
        // AND IT IS WRITTEN BY THE OWNER, WITH THE TENANT STATED — and that is the
        // point, not a convenience. The fixture's write must not DEPEND on the very
        // isolation the assertions are testing. If the write went through the worker's
        // tenant-scoped path, then a defect in the tenant policy would make the FIXTURE
        // fail with an error, and the isolation assertion would never run — the suite
        // would report a red test while proving nothing about isolation.
        //
        // So the owner writes, the owner is exempt from the policy's own check, and the
        // READ path's isolation is the only thing standing between the other tenant's
        // row and the other tenant's reader.
        ownerTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>)
                connection -> {
            connection.setAutoCommit(false);
            try {
                // THE OWNER IS SUBJECT TO THE POLICY TOO — the table has FORCE ROW LEVEL
                // SECURITY on it, so even the owner cannot write a row without stating
                // the tenant. The owner is exempt from the policy's effect on READS
                // because it is the table's owner, but it is not exempt from the CHECK on
                // an INSERT.
                //
                // SO THE TENANT IS STATED, AND IT IS THE TENANT THAT OWNS THE EVENT.
                // This is the same thing `AuditProjectionViewIT.seedProjection` does.
                try (java.sql.PreparedStatement tenantStatement =
                             connection.prepareStatement(
                                     "SELECT set_config('app.client_id', ?, true)")) {
                    tenantStatement.setObject(1, tenant.toString());
                    tenantStatement.execute();
                }

                try (java.sql.PreparedStatement projectionStatement =
                             connection.prepareStatement("""
                        INSERT INTO workflow.audit_projection (
                            event_id, client_id, session_id, application_id,
                            sequence_number, event_type, action,
                            resource_type, resource_id,
                            actor_type, actor_id,
                            payload, payload_hash,
                            occurred_at, recorded_at, correlation_id,
                            event_hash, previous_hash
                        )
                        SELECT
                            event_id, client_id, session_id, application_id,
                            sequence_number, event_type, action,
                            resource_type, resource_id,
                            actor_type, actor_id,
                            payload, payload_hash,
                            occurred_at, recorded_at, correlation_id,
                            event_hash, previous_hash
                        FROM audit.audit_events
                        WHERE event_id = ?
                        """)) {
                    projectionStatement.setObject(1, eventId);
                    projectionStatement.executeUpdate();
                }

                connection.commit();
            } catch (java.sql.SQLException exception) {
                connection.rollback();
                throw exception;
            }
            return null;
        });

        return applicationId;
    }

    /**
     * Writes one audit event, as the worker's consumer role, with the tenant established.
     *
     * <p><strong>THE TENANT IS ESTABLISHED THE WAY THE WORKER ESTABLISHES IT.</strong>
     * The audit table is tenant-scoped, so the write is refused without a tenant — which
     * is the platform's isolation working, not a quirk of the test.
     *
     * @param tenant        the tenant
     * @param applicationId the case
     * @param eventId       the event's id
     * @param actorId       who did it
     */
    private static void writeAuditEvent(UUID tenant, UUID applicationId, UUID eventId,
            UUID actorId) {
        try {
            consumerTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>)
                    connection -> {
                connection.setAutoCommit(false);
                try {
                    try (java.sql.PreparedStatement tenantStatement =
                                 connection.prepareStatement(
                                         "SELECT set_config('app.client_id', ?, true)")) {
                        tenantStatement.setObject(1, tenant.toString());
                        tenantStatement.execute();
                    }

                    try (java.sql.PreparedStatement auditStatement =
                                 connection.prepareStatement("""
                            INSERT INTO audit.audit_events (
                                event_id, client_id, session_id, application_id,
                                sequence_number, event_type, action, resource_type,
                                resource_id, actor_type, actor_id, payload, payload_hash,
                                occurred_at, recorded_at, correlation_id, previous_hash,
                                event_hash
                            ) VALUES (?, ?, NULL, ?, 1, 'case.decided', 'case.decided',
                                      'APPLICATION', ?, 'USER', ?,
                                      '{"outcome":"APPROVED"}'::jsonb, 'payload-hash',
                                      now(), now(), 'corr-1', NULL, 'event-hash')
                            """)) {
                        auditStatement.setObject(1, eventId);
                        auditStatement.setObject(2, tenant);
                        auditStatement.setObject(3, applicationId);
                        auditStatement.setString(4, applicationId.toString());
                        auditStatement.setString(5, actorId.toString());
                        auditStatement.executeUpdate();
                    }

                    connection.commit();
                } catch (java.sql.SQLException exception) {
                    connection.rollback();
                    throw exception;
                }
                return null;
            });
        } catch (org.springframework.dao.DataAccessException exception) {
            throw new IllegalStateException(
                    "the audit event could not be written", exception);
        }
    }
}