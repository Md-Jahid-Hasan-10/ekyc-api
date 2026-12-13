package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves the tenant's KYC-steps setting against a REAL database.
 *
 * <p><strong>WHY A REAL DATABASE AND NOT A MOCK.</strong> Three of the things this
 * feature promises are properties of the DATABASE, not of the Java:
 *
 * <ol>
 *   <li>The step type is a CLOSED set — the {@code CHECK} constraint on
 *       {@code client.tenant_kyc_steps.step_type} refuses a step the platform does not
 *       offer, so a typo in a migration cannot widen it.</li>
 *   <li>The audit trail is APPEND-ONLY — the grant list gives the app role
 *       {@code SELECT} and {@code INSERT} and nothing else, so a trail that can be
 *       edited is not a trail. The database refuses the edit; a mock cannot.</li>
 *   <li>The TENANT ISOLATION is RLS — the policy matches
 *       {@code client_id = current_setting('app.client_id')}, so a read with no tenant
 *       returns zero rows and a read with the WRONG tenant returns zero rows. Both are
 *       silent failures, which is exactly why they have to be asserted rather than
 *       assumed.</li>
 * </ol>
 *
 * <p>So this test drives the real service, on the real client pool, with the real
 * {@link ClientTenantScope} — and it asserts the isolation as a BEHAVIOUR (zero rows),
 * not by inspecting the catalog.
 */
@Testcontainers
class KycStepsModuleIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String APP_ROLE = "ekyc_client_app";

    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    /**
     * The tenant the CURRENT test is scoped to.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    private static DataSource clientDataSource;

    private KycStepsService kycStepsService;

    private ClientAuditService auditService;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of("client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("client", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("client");
        flyway.migrate();

        clientDataSource = new SchemaDataSourceConfig()
                .schemaDataSources(properties).get("client");
    }

    @BeforeEach
    void setUp() {
        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        JdbcTemplate template = new JdbcTemplate(clientDataSource);

        ClientTenantScope tenantScope = new ClientTenantScope(template, gatewayProperties);

        auditService = new ClientAuditService(template, tenantScope);

        kycStepsService = new KycStepsService(template, tenantScope, auditService);
    }

    // -------------------------------------------------------------------------
    //  The setting itself
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant with no rows gets ALL NINE steps, enabled — not an empty list")
    void aTenantWithNoRowsGetsAllNineEnabled() throws SQLException {
        UUID tenant = seedTenant();

        ClientResponses.KycStepsView view = kycStepsService.read(tenant);

        assertThat(view.steps()).hasSize(9);
        assertThat(view.steps()).allMatch(ClientResponses.KycStepView::enabled);
        assertThat(view.steps().stream().map(ClientResponses.KycStepView::id).toList())
                .containsExactly(
                        "PHONE_OTP",
                        "BRANCH_DETAILS",
                        "NID_VERIFICATION",
                        "FACE_VERIFICATION",
                        "CUSTOMER_INFORMATION",
                        "ACCOUNT_TYPE",
                        "ACCOUNT_INFORMATION",
                        "NOMINEE_INFORMATION",
                        "SERVICE_ENROLLMENT");
    }

    @Test
    @DisplayName("PHONE_OTP is MANDATORY — a list without it is refused and it is named")
    void phoneOtpCannotBeDisabled() throws SQLException {
        UUID tenant = seedTenant();

        assertThatThrownBy(() -> kycStepsService.update(tenant,
                List.of("BRANCH_DETAILS", "NID_VERIFICATION"), actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> {
                    ClientExceptions.Unprocessable refused =
                            (ClientExceptions.Unprocessable) thrown;
                    assertThat(refused.getCode())
                            .isEqualTo(KycStepsService.MANDATORY_STEP_MISSING_CODE);
                    assertThat(refused.getDetails())
                            .containsEntry("mandatorySteps", List.of("PHONE_OTP"));
                });
    }

    @Test
    @DisplayName("an UNKNOWN step id is refused, and EVERY unknown name comes back at once")
    void anUnknownStepIsRefused() throws SQLException {
        UUID tenant = seedTenant();

        assertThatThrownBy(() -> kycStepsService.update(tenant,
                List.of("PHONE_OTP", "NOT_A_STEP", "ALSO_NOT_A_STEP"), actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class)
                .satisfies(thrown -> {
                    ClientExceptions.Unprocessable refused =
                            (ClientExceptions.Unprocessable) thrown;
                    assertThat(refused.getCode())
                            .isEqualTo(KycStepsService.UNKNOWN_STEP_CODE);
                    assertThat(refused.getDetails())
                            .containsEntry("unknownSteps",
                                    List.of("NOT_A_STEP", "ALSO_NOT_A_STEP"));
                });
    }

    @Test
    @DisplayName("the update REPLACES the list — a step the request omits is switched OFF")
    void theUpdateReplacesTheList() throws SQLException {
        UUID tenant = seedTenant();

        kycStepsService.update(tenant, List.of("PHONE_OTP", "BRANCH_DETAILS"), actorId());

        ClientResponses.KycStepsView view = kycStepsService.read(tenant);

        assertThat(enabledIds(view))
                .containsExactly("PHONE_OTP", "BRANCH_DETAILS");
        assertThat(view.steps()).hasSize(9);
    }

    @Test
    @DisplayName("the ORDER is FIXED — the platform's, not the order the caller sent")
    void theOrderIsThePlatforms() throws SQLException {
        UUID tenant = seedTenant();

        // The request names the steps in REVERSE order.
        kycStepsService.update(tenant,
                List.of("SERVICE_ENROLLMENT", "PHONE_OTP", "ACCOUNT_TYPE"), actorId());

        ClientResponses.KycStepsView view = kycStepsService.read(tenant);

        assertThat(view.steps().stream().map(ClientResponses.KycStepView::id).toList())
                .containsExactly(
                        "PHONE_OTP",
                        "BRANCH_DETAILS",
                        "NID_VERIFICATION",
                        "FACE_VERIFICATION",
                        "CUSTOMER_INFORMATION",
                        "ACCOUNT_TYPE",
                        "ACCOUNT_INFORMATION",
                        "NOMINEE_INFORMATION",
                        "SERVICE_ENROLLMENT");
        assertThat(view.steps().stream().map(ClientResponses.KycStepView::order).toList())
                .containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8);
    }

    @Test
    @DisplayName("only PHONE_OTP may be left on — a phone-only journey is allowed")
    void aPhoneOnlyJourneyIsAllowed() throws SQLException {
        UUID tenant = seedTenant();

        ClientResponses.KycStepsView view =
                kycStepsService.update(tenant, List.of("PHONE_OTP"), actorId());

        assertThat(enabledIds(view)).containsExactly("PHONE_OTP");
    }

    @Test
    @DisplayName("PHONE_OTP is the only step the platform calls MANDATORY")
    void onlyPhoneOtpIsMandatory() throws SQLException {
        UUID tenant = seedTenant();

        ClientResponses.KycStepsView view = kycStepsService.read(tenant);

        assertThat(view.steps().stream()
                .filter(ClientResponses.KycStepView::mandatory)
                .map(ClientResponses.KycStepView::id)
                .toList())
                .containsExactly("PHONE_OTP");
    }

    // -------------------------------------------------------------------------
    //  The audit trail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("every change is AUDITED — who, when, the old list and the new list")
    void everyChangeIsAudited() throws SQLException {
        UUID tenant = seedTenant();

        // WITH A STAFF CREDENTIAL ON THE CONTEXT, because the audit row's actor type is
        // read from the credential that made the call — not from the caller passing it
        // in. A service called with no credential is a SYSTEM change, which is the
        // honest answer for a call no person made, and it is a DIFFERENT answer. So the
        // test has to make the call the way the controller makes it.
        withCredential(com.ekyc.api.common.CredentialKind.STAFF_USER, actorId(), () ->
                kycStepsService.update(tenant,
                        List.of("PHONE_OTP", "BRANCH_DETAILS"), actorId()));

        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 10);

        assertThat(trail).hasSize(1);
        ClientAuditService.AuditEntry entry = trail.get(0);
        assertThat(entry.changeType())
                .isEqualTo(ClientAuditService.ChangeType.KYC_STEPS_CHANGED);
        assertThat(entry.actorId()).isEqualTo(actorId());
        assertThat(entry.actorType()).isEqualTo(ClientAuditService.ActorType.STAFF_USER);
        assertThat(entry.changedAt()).isNotNull();

        // The OLD list is every step that was on before, and the NEW list is what the
        // request asked for. Both are in the platform's fixed order.
        assertThat(entry.oldValue())
                .isEqualTo("PHONE_OTP,BRANCH_DETAILS,NID_VERIFICATION,FACE_VERIFICATION,"
                        + "CUSTOMER_INFORMATION,ACCOUNT_TYPE,ACCOUNT_INFORMATION,"
                        + "NOMINEE_INFORMATION,SERVICE_ENROLLMENT");
        assertThat(entry.newValue()).isEqualTo("PHONE_OTP,BRANCH_DETAILS");
    }

    @Test
    @DisplayName("a change made with NO credential on the request is recorded as SYSTEM")
    void aChangeWithNoCredentialIsSystem() throws SQLException {
        UUID tenant = seedTenant();

        // A scheduled sweep, a migration, a test — a change no person made. It is
        // recorded as SYSTEM, and NOT as STAFF_USER, because saying a person did it
        // when nobody did is a false record in a trail whose whole value is that it
        // contains none.
        kycStepsService.update(tenant, List.of("PHONE_OTP"), actorId());

        List<ClientAuditService.AuditEntry> trail = auditService.trail(tenant, 10);

        assertThat(trail).hasSize(1);
        assertThat(trail.get(0).actorType())
                .isEqualTo(ClientAuditService.ActorType.SYSTEM);
    }

    @Test
    @DisplayName("a REFUSED change leaves NO audit row — the trail records what happened")
    void aRefusedChangeLeavesNoAuditRow() throws SQLException {
        UUID tenant = seedTenant();

        assertThatThrownBy(() -> kycStepsService.update(tenant,
                List.of("BRANCH_DETAILS"), actorId()))
                .isInstanceOf(ClientExceptions.Unprocessable.class);

        assertThat(auditService.trail(tenant, 10)).isEmpty();
    }

    @Test
    @DisplayName("the trail is APPEND-ONLY — the database refuses an UPDATE of a row")
    void theTrailIsAppendOnly() throws SQLException {
        UUID tenant = seedTenant();

        kycStepsService.update(tenant, List.of("PHONE_OTP"), actorId());

        // The grant list gives the app role SELECT and INSERT and nothing else, so the
        // UPDATE is refused by the DATABASE and not by a convention.
        assertThatThrownBy(() -> executeAsAppRole(
                "UPDATE client.client_change_audit SET new_value = 'tampered' "
                        + "WHERE client_id = '" + tenant + "'"))
                .isInstanceOf(SQLException.class)
                .satisfies(thrown -> assertThat(thrown.getMessage().toUpperCase())
                        .contains("PERMISSION DENIED"));
    }

    // -------------------------------------------------------------------------
    //  Tenant isolation
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("one tenant CANNOT read another tenant's setting")
    void oneTenantCannotReadAnotherTenantsSetting() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();

        kycStepsService.update(tenantA, List.of("PHONE_OTP"), actorId());

        // Tenant B reads its OWN setting, and gets the default — not tenant A's.
        ClientResponses.KycStepsView bView = kycStepsService.read(tenantB);
        assertThat(enabledIds(bView)).hasSize(9);

        // And the raw read with tenant A's rows and tenant B's tenant set returns
        // NOTHING — the RLS policy hides them.
        //
        // THE READ IS AS THE APP ROLE, NOT AS THE OWNER. The owner is a SUPERUSER with
        // BYPASSRLS, so it sees every tenant's rows no matter what the policy says — and
        // a check run as the superuser proves nothing about the isolation. The app role
        // is NOSUPERUSER NOBYPASSRLS, so the policy is real for it.
        assertThat(queryCountAsAppRole(
                "SELECT count(*) FROM client.tenant_kyc_steps WHERE client_id = '"
                        + tenantA + "'",
                tenantB))
                .as("RLS must fail CLOSED — zero rows, not every row")
                .isZero();
    }

    @Test
    @DisplayName("one tenant CANNOT change another tenant's setting")
    void oneTenantCannotChangeAnotherTenantsSetting() throws SQLException {
        UUID tenantA = seedTenant();
        UUID tenantB = seedTenant();

        kycStepsService.update(tenantA, List.of("PHONE_OTP"), actorId());

        // Tenant B writes its own list.
        kycStepsService.update(tenantB, List.of("PHONE_OTP", "ACCOUNT_TYPE"), actorId());

        // Tenant A's setting is UNCHANGED — tenant B's write did not touch it.
        assertThat(enabledIds(kycStepsService.read(tenantA)))
                .containsExactly("PHONE_OTP");
    }

    @Test
    @DisplayName("a read with NO tenant set returns NOTHING — RLS fails closed")
    void aReadWithNoTenantReturnsNothing() throws SQLException {
        UUID tenant = seedTenant();
        kycStepsService.update(tenant, List.of("PHONE_OTP"), actorId());

        // AS THE APP ROLE, and with NO tenant set. The owner is a superuser with
        // BYPASSRLS and would see the rows regardless — so the owner cannot answer this
        // question at all, and a check that used it would report a green that means
        // nothing.
        assertThat(queryCountAsAppRole(
                "SELECT count(*) FROM client.tenant_kyc_steps", null))
                .as("with no tenant set, the policy matches no rows")
                .isZero();
    }

    // -------------------------------------------------------------------------
    //  The migration
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a tenant seeded AFTER the migration still gets all nine steps on")
    void aTenantSeededAfterTheMigrationGetsAllNine() throws SQLException {
        UUID tenant = seedTenant();

        // The migration backfills the tenants that EXISTED when it ran. A tenant created
        // after it has no rows — and the answer for a tenant with no rows is the
        // platform's default: all nine on. Nothing for the tenant to do, and no
        // surprise for its customers.
        assertThat(queryString(
                "SELECT count(*) FROM client.tenant_kyc_steps WHERE client_id = '"
                        + tenant + "'"))
                .isEqualTo("0");

        assertThat(enabledIds(kycStepsService.read(tenant))).hasSize(9);
    }

    @Test
    @DisplayName("the step type is a CLOSED set — the database refuses a step that is not "
            + "one of the nine")
    void theStepTypeIsAClosedSet() throws SQLException {
        UUID tenant = seedTenant();

        // The service refuses an unknown step before it reaches the database, so this
        // asserts the DATABASE's own constraint, by writing directly. QUESTIONNAIRE is
        // the sharpest probe: it was a real step once, so it is in the platform's
        // vocabulary but NOT in the nine a tenant may choose.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.tenant_kyc_steps (client_id, step_type, enabled, position) "
                        + "VALUES ('" + tenant + "', 'QUESTIONNAIRE', true, 8)"))
                .isInstanceOf(SQLException.class)
                .satisfies(thrown -> assertThat(thrown.getMessage().toUpperCase())
                        .contains("CHECK CONSTRAINT"));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The ids of the enabled steps, in the platform's order.
     */
    private List<String> enabledIds(ClientResponses.KycStepsView view) {
        List<String> enabled = new ArrayList<>();
        for (ClientResponses.KycStepView step : view.steps()) {
            if (step.enabled()) {
                enabled.add(step.id());
            }
        }
        return enabled;
    }

    /**
     * Seeds a tenant and scopes the current test to it.
     */
    private UUID seedTenant() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");
            statement.executeUpdate(
                    "INSERT INTO client.client_settings (client_id) VALUES ('" + tenant + "')");
        }

        CURRENT_TENANT.set(tenant);
        return tenant;
    }

    private UUID actorId() {
        return UUID.fromString("22222222-2222-2222-2222-222222222222");
    }

    /**
     * Runs some work with a CREDENTIAL on the security context, and clears it afterwards.
     *
     * <p><strong>THE CONTEXT IS CLEARED IN A FINALLY, ALWAYS.</strong> The
     * {@code SecurityContextHolder} holds a ThreadLocal, and JUnit reuses this thread for
     * every test in the class. A credential left behind would make the NEXT test's audit
     * rows claim a credential it never had — and the no-credential test is exactly the
     * one that would then fail for the wrong reason.
     *
     * @param kind    the credential kind
     * @param actorId the actor the credential belongs to
     * @param work    the work to run
     */
    private void withCredential(com.ekyc.api.common.CredentialKind kind, UUID actorId,
            Runnable work) {

        com.ekyc.api.common.TenantContextInterceptor.TenantIdentity identity =
                new com.ekyc.api.common.TenantContextInterceptor.TenantIdentity(
                        UUID.fromString("11111111-1111-1111-1111-111111111111"),
                        Environment.SANDBOX);

        org.springframework.security.authentication.UsernamePasswordAuthenticationToken
                authentication =
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        identity, null, java.util.List.of(kind.asAuthority()));
        authentication.setDetails(actorId);

        org.springframework.security.core.context.SecurityContextHolder.getContext()
                .setAuthentication(authentication);

        try {
            work.run();
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
    }

    /**
     * Runs a statement as the app role, with the current test's tenant set.
     */
    private void executeAsAppRole(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");
            statement.execute(sql);
        }
    }

    /**
     * Counts rows as the app role, with the given tenant set — or with NO tenant set
     * when the tenant is null.
     *
     * <p><strong>THE APP ROLE, BECAUSE THE OWNER CANNOT ANSWER THESE QUESTIONS.</strong>
     * The owner is a superuser with BYPASSRLS, so it sees every tenant's rows no matter
     * what the policy says. A count taken as the owner would report the number of rows
     * in the table rather than the number the tenant may see — which is a green that
     * means nothing at all.
     *
     * @param sql    the count query
     * @param tenant the tenant to set, or null for no tenant at all
     * @return the count
     */
    private long queryCountAsAppRole(String sql, UUID tenant) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            if (tenant == null) {
                statement.execute("SELECT set_config('app.client_id', '', false)");
            } else {
                statement.execute("SELECT set_config('app.client_id', '"
                        + tenant + "', false)");
            }

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getLong(1);
            }
        }
    }

    /**
     * Reads a string column, as the owner, with the current tenant stated.
     */
    private String queryString(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }
}
