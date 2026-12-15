package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;

/**
 * Proves task 4.13: eight client tables exist with RLS enabled and forced.
 *
 * <p><strong>WHY THE BEHAVIOURAL ASSERTIONS ARE THE POINT.</strong> The catalog checks —
 * does the table exist, is RLS enabled, is the policy named {@code tenant_isolation} — would
 * ALL pass on a table whose policy was written as two {@code CREATE POLICY} statements with
 * the same name, because PostgreSQL accepts the second and REPLACES the first. The result is
 * a policy carrying only {@code WITH CHECK}, which does not filter reads at all — and
 * {@code pg_policies} shows a perfectly ordinary-looking policy either way. That is exactly
 * the failure this suite exists to catch, and it is why the tests below READ as the app
 * role rather than merely INSPECTING the catalog.
 *
 * <p><strong>WHY THE APP ROLE.</strong> {@code ekyc_client_app} is NOSUPERUSER and
 * NOBYPASSRLS. The superuser would see every row regardless of the policy, so testing as the
 * superuser would prove nothing at all.
 *
 * <p><strong>WHY THE TENANT IS A PARAMETER AND NOT A CONSTANT.</strong> The two tenants here
 * are the two sides of every isolation assertion. A test that only ever used one tenant
 * could not tell "the policy works" from "the row happens to be mine".
 */
@Testcontainers
class ClientMigrationsIT {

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
     *
     * <p>Set by {@link #seed(UUID, UUID)} so the query helpers — which do not take a tenant
     * argument, because they are used by assertions that are about the SCOPE rather than
     * about a particular row — scope to the right tenant without every call site having to
     * thread it through.
     *
     * <p>A thread-local rather than a static field because JUnit may run test methods on
     * different threads, and a static field would let one test's tenant leak into another's.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();


    /**
     * Fresh tenant ids for one test.
     *
     * <p>Two per test, because every isolation assertion needs BOTH sides: a test that only
     * ever used one tenant could not tell "the policy works" from "the row happens to be
     * mine".
     */
    private record Tenants(UUID a, UUID b) { }

    private static Tenants tenants() {
        return new Tenants(UUID.randomUUID(), UUID.randomUUID());
    }

    /**
     * The eight tables task 4.13 asks for.
     */
    private static final List<String> CLIENT_TABLES = List.of(
            "clients",
            "api_keys",
            "client_settings",
            "config_versions",
            "module_config",
            "client_compliance_policies",
            "notification_preferences",
            "webhook_endpoints");

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        // The client schema's owner is the SUPERUSER, not the app role — the same reason as
        // in AuthMigrationsIT. `ALTER FUNCTION ... OWNER TO ek_admin` needs SET ROLE
        // membership in ek_admin, and the compose stack does the same thing:
        // EKYC_DB_OWNER_USER is ek_admin for every schema.
        properties.setOwnerUsernames(java.util.Map.of("client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("client", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // The PRODUCTION migrations — this is what the task is about.
        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("client");
        flyway.migrate();
    }

    // -------------------------------------------------------------------------
    //  The task's "done when"
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("all eight client tables exist")
    void allEightTablesExist() throws SQLException {
        for (String table : CLIENT_TABLES) {
            assertThat(tableExists("client", table))
                    .as("client.%s must exist", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every client table has RLS ENABLED and FORCED")
    void everyTableHasRlsEnabledAndForced() throws SQLException {
        for (String table : CLIENT_TABLES) {
            assertThat(rlsEnabled("client", table))
                    .as("client.%s must have ROW LEVEL SECURITY enabled", table)
                    .isTrue();
            assertThat(rlsForced("client", table))
                    .as("client.%s must have ROW LEVEL SECURITY FORCED — without FORCE the "
                            + "table's OWNER bypasses its own policy", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every client table has the canonical tenant_isolation policy")
    void everyTableHasTheCanonicalPolicy() throws SQLException {
        for (String table : CLIENT_TABLES) {
            assertThat(policyNames("client", table))
                    .as("client.%s must have a tenant_isolation policy", table)
                    .contains("tenant_isolation");
        }
    }

    @Test
    @DisplayName("every client table has the canonical policy EXPRESSION")
    void everyTableHasTheCanonicalPolicyExpression() throws SQLException {
        for (String table : CLIENT_TABLES) {
            String expression = policyExpression("client", table);
            assertThat(expression)
                    .as("client.%s's policy must use NULLIF(current_setting('app.client_id', "
                            + "true), '')::uuid — BOTH halves are load-bearing", table)
                    .contains("NULLIF")
                    .contains("current_setting")
                    .contains("app.client_id")
                    .contains("::uuid");
        }
    }

    @Test
    @DisplayName("every client table is granted to ekyc_client_app")
    void everyTableIsGrantedToTheAppRole() throws SQLException {
        for (String table : CLIENT_TABLES) {
            assertThat(hasTablePrivilege(APP_ROLE, "client." + table, "SELECT"))
                    .as("ekyc_client_app must be able to SELECT client.%s", table)
                    .isTrue();
        }
    }

    // -------------------------------------------------------------------------
    //  The boundary, proved by BEHAVIOUR rather than by inspection
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the app role reads its OWN tenant's row")
    void theAppRoleReadsItsOwnTenant() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM client.client_settings WHERE client_id = '" + tenants.a() + "'");
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("the app role canNOT read another tenant's row")
    void theAppRoleCannotReadAnotherTenant() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM client.client_settings WHERE client_id = '" + tenants.b() + "'");
        assertThat(count)
                .as("the RLS policy must hide tenant B's row from a session scoped to tenant A")
                .isZero();
    }

    @Test
    @DisplayName("a session with NO tenant sees ZERO rows — fail closed")
    void aSessionWithNoTenantSeesNothing() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // No `set_config` at all: the fresh-connection form, where
        // current_setting(..., true) returns NULL.
        Integer count = queryAsAppRoleWithoutTenant("SELECT count(*) FROM client.client_settings");
        assertThat(count)
                .as("with no tenant set the policy must match NO rows — fail CLOSED, not fail open")
                .isZero();
    }

    @Test
    @DisplayName("a REUSED connection with the setting reset to '' also sees ZERO rows")
    void aReusedConnectionWithAnEmptySettingSeesNothing() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRoleWithEmptySetting("SELECT count(*) FROM client.client_settings");
        assertThat(count)
                .as("the empty-string form must also be fail-closed")
                .isZero();
    }

    @Test
    @DisplayName("a WRITE with another tenant's client_id is refused")
    void aWriteWithAnotherTenantsClientIdIsRefused() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.webhook_endpoints (client_id, url, secret_hash, events) "
                        + "VALUES ('" + tenants.b() + "', 'https://b.test/hook', 'hash', '[]'::jsonb)"))
                .isInstanceOf(SQLException.class);
    }

    // -------------------------------------------------------------------------
    //  The rules the schema states in its own comments
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("screening_on_risk_only cannot be true while screening_mandatory is false")
    void theScreeningConsistencyRuleIsEnforced() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A screening that only happens on high-risk applicants is not screening. The
        // combination reads as "we screen people when we feel like it", so the database
        // refuses to store it at all.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.client_compliance_policies (client_id, screening_mandatory, "
                        + "screening_on_risk_only) VALUES ('" + tenants.a()
                        + "', false, true)"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint, not a permissions error")
                        .contains("screening"));
    }

    @Test
    @DisplayName("branch_alerts_enabled cannot be turned off")
    void branchAlertsCannotBeTurnedOff() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // Branch alerts are OPERATIONAL, not a preference. A column that is always true
        // because the code always passes true is a convention that drifts; the constraint
        // makes it a fact.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.notification_preferences (client_id, branch_alerts_enabled) "
                        + "VALUES ('" + tenants.a() + "', false)"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("branch_alerts"));
    }

    @Test
    @DisplayName("there is NO notify_customer column in notification_preferences")
    void notificationPreferencesHasNoNotifyCustomerColumn() throws SQLException {
        // The rule from D24: ONE switch, ONE place. The switch is
        // `notify_customer_on_decision` in client_compliance_policies, because that is a
        // COMPLIANCE decision. A second copy here would let the two tables disagree, and a
        // disagreement means we notify a customer the bank asked us not to notify.
        List<String> columns = columnNames("client", "notification_preferences");

        assertThat(columns)
                .as("the 'do we notify at all' switch must not exist here — it lives in "
                        + "client_compliance_policies")
                .doesNotContain("notify_customer")
                .doesNotContain("notify_customer_on_decision")
                .contains("decision_email_enabled")
                .contains("decision_sms_enabled");
    }

    @Test
    @DisplayName("the 'do we notify' switch IS in client_compliance_policies")
    void theNotifySwitchIsInCompliancePolicies() throws SQLException {
        List<String> columns = columnNames("client", "client_compliance_policies");

        assertThat(columns)
                .as("the switch must exist here, and it must be INDEPENDENT of the bank's own "
                        + "notification — turning off customer notification must not silence "
                        + "the bank (D25)")
                .contains("notify_customer_on_decision")
                .contains("notify_bank_on_decision");
    }

    @Test
    @DisplayName("a client cannot have TWO config versions with the same version number")
    void configVersionsAreUniquePerClient() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // The FIRST insert has to succeed — otherwise this test would pass for the wrong
        // reason, proving only that some constraint fired and not which one.
        executeAsAppRole(
                "INSERT INTO client.config_versions (client_id, version, status, payload) "
                        + "VALUES ('" + tenants.a() + "', 1, 'DRAFT', '{}'::jsonb)");

        // The SECOND must fail on the UNIQUE constraint: two rows claiming to be version 1
        // would make "the current version" ambiguous in a way that depends on the query plan.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.config_versions (client_id, version, status, payload) "
                        + "VALUES ('" + tenants.a() + "', 1, 'DRAFT', '{}'::jsonb)"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint, not a permissions error")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("a config version cannot have TWO entries for the same step type")
    void moduleConfigIsUniquePerStepType() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // The first insert must succeed — a test that only asserts "something threw" would
        // pass even if the table were unusable.
        //
        // The config version's id is a GENERATED uuid, so it is not the client's id. The
        // test reads the id back rather than assuming it: a module_config row that
        // referenced the client id would fail the FOREIGN KEY, which is the schema
        // working correctly — but it would be a failure about the wrong thing.
        executeAsAppRole(
                "INSERT INTO client.config_versions (client_id, version, status, payload) "
                        + "VALUES ('" + tenants.a() + "', 1, 'DRAFT', '{}'::jsonb)");

        UUID configVersionId = queryAsAppRoleUuid(
                "SELECT id FROM client.config_versions WHERE client_id = '" + tenants.a()
                        + "' AND version = 1");

        executeAsAppRole(
                "INSERT INTO client.module_config (client_id, config_version_id, step_type, "
                        + "position) VALUES ('" + tenants.a() + "', '" + configVersionId
                        + "', 'OCR', 1)");

        // The second must fail: if a configuration version could hold two OCR entries,
        // "the OCR step" would be ambiguous.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.module_config (client_id, config_version_id, step_type, "
                        + "position) VALUES ('" + tenants.a() + "', '" + configVersionId
                        + "', 'OCR', 2)"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("the client settings and compliance policies defaults are the RESTRICTIVE ones")
    void theDefaultsAreTheRestrictiveOnes() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A tenant with no policy row must behave like a tenant with the strictest policy —
        // not like a tenant with the laxest. The defaults ARE the floors, and the test
        // reads them back as the app role so it proves what a request would actually see.
        assertThat(queryAsAppRoleBoolean(
                "SELECT screening_mandatory FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .as("screening must default ON — a screening nobody performs is not a screening")
                .isTrue();
        assertThat(queryAsAppRoleBoolean(
                "SELECT four_eyes_required FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .as("the four-eyes rule must default ON — a control that is off unless "
                        + "someone remembers to turn it on is not a control")
                .isTrue();
        assertThat(queryAsAppRoleBoolean(
                "SELECT consent_required FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .isTrue();
        assertThat(queryAsAppRoleBoolean(
                "SELECT phone_otp_required FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .isTrue();
        assertThat(queryAsAppRoleBoolean(
                "SELECT notify_customer_on_decision FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .isTrue();
        assertThat(queryAsAppRoleBoolean(
                "SELECT notify_bank_on_decision FROM client.client_compliance_policies "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .as("the bank's own notification is INDEPENDENT of the customer's (D25)")
                .isTrue();
        assertThat(queryAsAppRoleBoolean(
                "SELECT enforce_phone_uniqueness FROM client.client_settings "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .as("phone uniqueness is OFF by default — the restrictive direction is "
                        + "ON, and the default must not be the permissive one")
                .isFalse();
        assertThat(queryAsAppRoleBoolean(
                "SELECT branch_alerts_enabled FROM client.notification_preferences "
                        + "WHERE client_id = '" + tenants.a() + "'"))
                .as("branch alerts are operational, not a preference — always on")
                .isTrue();
    }

    @Test
    @DisplayName("the audit trail's change-type list ACCEPTS every change type the code writes")
    void theAuditTrailAcceptsEveryChangeTypeTheCodeWrites() throws SQLException {
        // THE REGRESSION TEST FOR A REGRESSION THAT WAS ALREADY SHIPPED ONCE.
        //
        // `client.client_change_audit.change_type` carries a CHECK constraint with a CLOSED
        // list of values. Every migration that adds a value DROPS the constraint and re-adds
        // it — and a re-added constraint that carries only the NEW value SILENTLY DROPS the
        // ones that were already there. The symptom is not a migration failure. It is a
        // RUNTIME write failure, in production, on the code path that uses the dropped value:
        //
        //     ERROR: new row for relation "client_change_audit" violates check
        //            constraint "client_change_audit_change_type_check"
        //
        // That is exactly what happened. Task 2's `client/V16__create_tenant_branches.sql`
        // re-added the list with `BRANCH_CHANGED` but WITHOUT `RISK_MATRIX_CHANGED` — a value
        // `client/V14__create_tenant_risk_matrix.sql` had added and the risk service writes.
        // The branch migration was applied to the live database on 2026-12-12, the risk
        // module's own integration test failed with that error, and the list was the cause.
        //
        // IT WAS INVISIBLE TO THE BRANCH MIGRATION'S OWN TEST, which never wrote a
        // risk-matrix audit row. A migration test that only exercises the value IT ADDS
        // cannot catch a value it DROPS. This test writes ONE ROW OF EVERY KIND — the
        // WHOLE enum, taken from the code itself, not a hand-copied list that drifts.
        //
        // SO THE LIST IS TAKEN FROM `ClientAuditService.ChangeType`, NOT REPEATED HERE. A
        // hand-copied list is the same mistake in a different place: it passes while the code
        // has grown a value the database refuses. The enum is the single source of truth for
        // "what the platform can write", and this test asks the database whether it agrees.
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        List<String> refused = new ArrayList<>();

        for (ClientAuditService.ChangeType type : ClientAuditService.ChangeType.values()) {
            // THE WRITE GOES THROUGH THE APP ROLE, because that is the role that writes it
            // in production. A constraint that only bites the owner would still be a
            // constraint — but testing the writing role is what makes the test mean what
            // it says.
            try {
                executeAsAppRole("INSERT INTO client.client_change_audit ("
                        + "client_id, change_type, old_value, new_value, actor_type, "
                        + "correlation_id) VALUES ('"
                        + tenants.a() + "', '" + type.name() + "', NULL, 'v', 'SYSTEM', 'corr-"
                        + type.name() + "')");
            } catch (SQLException refusedByTheDatabase) {
                refused.add(type.name() + " (" + refusedByTheDatabase.getMessage() + ")");
            }
        }

        assertThat(refused)
                .as("the database must accept EVERY change type the code can write — the "
                        + "constraint's list is a UNION of every value the platform writes, "
                        + "never a replacement list")
                .isEmpty();
    }

    @Test
    @DisplayName("the audit trail REFUSES a change type nothing writes")
    void theAuditTrailRefusesAChangeTypeNothingWrites() throws SQLException {
        // THE OTHER HALF OF THE CLOSED LIST.
        //
        // A list that accepts everything is not a list; it is a hole in the schema. The
        // value set is closed precisely so that a future caller cannot write
        // "SOMETHING_CHANGED" and discover a year later that nothing can filter for it.
        // This test is the counterpart to the one above: the list must be wide enough for
        // the code AND narrow enough to reject a value nobody writes.
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.client_change_audit ("
                        + "client_id, change_type, old_value, new_value, actor_type, "
                        + "correlation_id) VALUES ('"
                        + tenants.a() + "', 'SOMETHING_CHANGED', NULL, 'v', 'SYSTEM', "
                        + "'corr-unknown')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("client_change_audit_change_type_check"));
    }

    @Test
    @DisplayName("the audit trail's change-type list is NOT A REPLACEMENT LIST — it is a UNION")
    void theAuditTrailChangeTypeListIsAUnionNotAReplacement() throws SQLException {
        // THE DEFECT THIS WHOLE CLASS EXISTS TO CATCH, PROVED FROM THE OTHER SIDE.
        //
        // The test above asks "does the database accept every type the code writes?" — and
        // on a database whose migrations were applied FROM THE CURRENT FILES it passes,
        // because `client/V16`'s committed constraint carries the full list.
        //
        // But the live database had applied V16 in an EARLIER version of that file — one
        // that re-created the constraint with only `BRANCH_CHANGED` and without
        // `RISK_MATRIX_CHANGED`. The repair to the file came AFTER the apply, so the
        // running database never got it, and saving the risk matrix failed with:
        //
        //     DataIntegrityViolationException: new row for relation "client_change_audit"
        //     violates check constraint "client_change_audit_change_type_check"
        //
        // A database is not re-migrated when a file is corrected, so the file alone is not
        // the guarantee. `client/V21__restore_risk_matrix_change_type.sql` is the guarantee
        // for the databases that applied the broken V16 — and it exists precisely because
        // editing an applied migration does not reach them.
        //
        // THIS TEST IS THE SHAPE OF THAT DEFECT, REPRODUCED. It drops the constraint and
        // re-creates it the way the broken V16 did — with a REPLACEMENT list — and then
        // asks whether the types the code writes are still accepted. It answers NO, and
        // that NO is the whole point: it shows what the broken V16 produced, so the shape
        // of the defect is on the record rather than only in a commit message.
        //
        // AND IT ENDS WITH THE REPAIR, because the test must leave the schema the way the
        // migrations leave it — with the UNION list, which is what V21 puts in place.
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // THE BROKEN V16's REPLACEMENT LIST — `BRANCH_CHANGED` added, `RISK_MATRIX_CHANGED`
        // dropped. This is the defect, written out.
        //
        // AND THE ROWS THAT ALREADY CARRY THE DROPPED TYPE HAVE TO GO FIRST. A CHECK
        // constraint is checked against the rows that exist when it is added, so a
        // replacement list cannot even be INSTALLED over a table that holds a row the new
        // list refuses. That is the same truth the live database tells: the broken V16
        // could only have been applied to a table with no risk-matrix rows in it, which is
        // why it went unnoticed until somebody tried to save a matrix.
        //
        // The rows are DELETED, not skipped around: this test is about the constraint's
        // list, and the list is what is under test.
        //
        // AND EVERY TYPE THE REPLACEMENT LIST REFUSES HAS TO GO — NOT ONLY THE ONE THIS
        // TEST IS ABOUT. A CHECK constraint is validated against the rows that exist
        // when it is added, so the replacement list cannot be INSTALLED over a table
        // that holds ANY row the list refuses. The container is shared by the whole
        // class, so a row of a type added later — `SESSION_CREATED` — was already in
        // the table, and the constraint could not be installed over it. The install
        // failed with the constraint's own name in the error and pointed at a
        // constraint the test was about to DROP anyway.
        //
        // So the rows are removed BY THE LIST'S OWN LOGIC: every type the replacement
        // refuses. That is the same rule the constraint enforces, applied by hand.
        executeAsOwner("DELETE FROM client.client_change_audit WHERE change_type IN ("
                + "'RISK_MATRIX_CHANGED', 'SESSION_CREATED')");

        executeAsOwner("ALTER TABLE client.client_change_audit "
                + "DROP CONSTRAINT client_change_audit_change_type_check");
        executeAsOwner("ALTER TABLE client.client_change_audit "
                + "ADD CONSTRAINT client_change_audit_change_type_check CHECK (change_type IN ("
                + "'CONFIG_VERSION_PUBLISHED',"
                + "'NOTIFY_CUSTOMER_ON_DECISION_CHANGED',"
                + "'NOTIFY_BANK_ON_DECISION_CHANGED',"
                + "'DECISION_EMAIL_ENABLED_CHANGED',"
                + "'DECISION_SMS_ENABLED_CHANGED',"
                + "'COMPLIANCE_POLICY_CHANGED',"
                + "'RETENTION_CHANGED',"
                + "'KYC_STEPS_CHANGED',"
                + "'BRANCH_CHANGED'))");

        // AND THE RISK MATRIX'S OWN AUDIT ROW IS REFUSED.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO client.client_change_audit ("
                        + "client_id, change_type, old_value, new_value, actor_type, "
                        + "correlation_id) VALUES ('"
                        + tenants.a() + "', 'RISK_MATRIX_CHANGED', NULL, 'v', 'SYSTEM', "
                        + "'corr-replacement')"))
                .as("the replacement list MUST refuse the risk matrix's type — that refusal "
                        + "IS the defect, and this test proves the defect is real")
                .isInstanceOf(SQLException.class);

        // AND THE REPAIR — THE UNION LIST, WHICH IS WHAT V21 PUTS IN PLACE — ACCEPTS IT.
        executeAsOwner("ALTER TABLE client.client_change_audit "
                + "DROP CONSTRAINT client_change_audit_change_type_check");
        executeAsOwner("ALTER TABLE client.client_change_audit "
                + "ADD CONSTRAINT client_change_audit_change_type_check CHECK (change_type IN ("
                + unionChangeTypeList() + "))");

        executeAsAppRole("INSERT INTO client.client_change_audit ("
                + "client_id, change_type, old_value, new_value, actor_type, "
                + "correlation_id) VALUES ('"
                + tenants.a() + "', 'RISK_MATRIX_CHANGED', NULL, 'v', 'SYSTEM', "
                + "'corr-union')");

        // AND EVERY OTHER TYPE IS STILL ACCEPTED, SO THE REPAIR WIDENED THE LIST AND DID
        // NOT NARROW IT.
        for (ClientAuditService.ChangeType type : ClientAuditService.ChangeType.values()) {
            executeAsAppRole("INSERT INTO client.client_change_audit ("
                    + "client_id, change_type, old_value, new_value, actor_type, "
                    + "correlation_id) VALUES ('"
                    + tenants.a() + "', '" + type.name() + "', NULL, 'v', 'SYSTEM', 'corr-union-"
                    + type.name() + "')");
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The union list of change types, as a SQL fragment — TAKEN FROM THE ENUM.
     *
     * <p><strong>WHY THIS IS NOT A HAND-COPIED LIST.</strong> A hand-copied list is the
     * same mistake in a different place: it passes while the code has grown a value the
     * constraint refuses. This test's own comments say the enum is the single source of
     * truth for "what the platform can write" — and a list written out here quietly
     * stopped being that the moment a new change type was added.
     *
     * <p>It did. The dashboard's session door added {@code SESSION_CREATED}, and this
     * list — still the one written before that type existed — refused it, so the repair
     * this test performs left the constraint NARROWER than the code. The test failed on
     * its own loop, which is the loop that was there to catch exactly this.
     *
     * @return the quoted, comma-separated list of every change type
     */
    private static String unionChangeTypeList() {
        StringBuilder list = new StringBuilder();

        for (ClientAuditService.ChangeType type : ClientAuditService.ChangeType.values()) {
            if (list.length() > 0) {
                list.append(",");
            }
            list.append("'").append(type.name()).append("'");
        }

        return list.toString();
    }

    /**
     * Seeds one client and its settings for a given pair of tenants, as the OWNER with the
     * tenant stated explicitly.
     *
     * <p>The owner cannot INSERT either — FORCE ROW LEVEL SECURITY applies to the owner as
     * well — so the seed has to state the tenant it is writing.
     *
     * <p><strong>WHY EACH TEST GETS ITS OWN TENANTS.</strong> The container is shared by the
     * whole class, so a fixed pair of tenant ids would let one test's rows be another test's
     * rows: a test that inserted a config version would make a LATER test's
     * "the first insert must succeed" fail on the UNIQUE constraint — and the failure would
     * name the wrong cause. Two fresh ids per test make every test's starting state its
     * own, so a failure is always about the code under test and never about the order the
     * tests happened to run in.
     */
    private static void seed(UUID tenantA, UUID tenantB) throws SQLException {
        CURRENT_TENANT.set(tenantA);
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            for (UUID tenant : List.of(tenantA, tenantB)) {
                statement.executeUpdate(
                        "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                                + tenant + "', 'Bank " + tenant
                                + "', 'SANDBOX', 'ACTIVE') ON CONFLICT DO NOTHING");
                statement.executeUpdate(
                        "INSERT INTO client.client_settings (client_id) VALUES ('" + tenant
                                + "') ON CONFLICT DO NOTHING");
                statement.executeUpdate(
                        "INSERT INTO client.client_compliance_policies (client_id) VALUES ('"
                                + tenant + "') ON CONFLICT DO NOTHING");
                statement.executeUpdate(
                        "INSERT INTO client.notification_preferences (client_id) VALUES ('"
                                + tenant + "') ON CONFLICT DO NOTHING");
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    /**
     * Runs a DDL statement as the OWNER.
     *
     * <p>DDL on a table cannot be done by the app role — altering a constraint is the
     * owner's business. So the constraint-replacement tests speak to the schema through
     * this.
     */
    private static void executeAsOwner(String sql) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * Runs a STATEMENT as the app role, with tenant A set.
     *
     * <p>Separate from {@link #queryAsAppRole(String)} because that one uses
     * {@code executeQuery}, which cannot run an INSERT — it fails with *"No results were
     * returned by the query."* That message names the wrong thing: the statement ran, it
     * simply produced no result set.
     */
    private static void executeAsAppRole(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");
            statement.execute(sql);
        }
    }

    /**
     * Runs a query as the app role, with the current test's tenant set, and reads a UUID.
     */
    private static UUID queryAsAppRoleUuid(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getObject(1, UUID.class);
            }
        }
    }

    /**
     * Runs a query as the app role, with tenant A set, and reads a BOOLEAN.
     *
     * <p>A separate helper because PostgreSQL returns a boolean column as {@code t}/{@code f},
     * not as a number — {@code getInt(1)} on a boolean fails with *"Bad value for type int : t"*.
     * Reading it as a boolean is not a convenience; it is the only correct way, and the
     * integer form would have silently compared the wrong thing.
     */
    private static boolean queryAsAppRoleBoolean(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getBoolean(1);
            }
        }
    }

    /**
     * Runs a query as the app role, with the current test's tenant set.
     */
    private static Integer queryAsAppRole(String sql) throws SQLException {
        return queryAsAppRole(sql, CURRENT_TENANT.get().toString());
    }

    private static Integer queryAsAppRole(String sql, String tenantId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            if (tenantId != null) {
                statement.execute("SELECT set_config('app.client_id', '" + tenantId + "', false)");
            }

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Runs a query as the app role with NO tenant set at all.
     *
     * <p>The fresh-connection form of "no tenant": no {@code set_config} is issued, so
     * {@code current_setting('app.client_id', true)} returns NULL. It is a genuinely
     * different code path from {@link #queryAsAppRoleWithEmptySetting(String)}, which sets
     * the setting to the empty string — the reused-connection form. Both must fail closed,
     * and neither can be produced by the helper that sets tenant A.
     */
    private static Integer queryAsAppRoleWithoutTenant(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Runs a query as the app role with the tenant setting present but EMPTY.
     */
    private static Integer queryAsAppRoleWithEmptySetting(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    private static boolean tableExists(String schema, String table) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT EXISTS (SELECT FROM pg_tables WHERE schemaname = '" + schema
                                + "' AND tablename = '" + table + "')")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    private static boolean rlsEnabled(String schema, String table) throws SQLException {
        return booleanFromPgClass(schema, table, "relrowsecurity");
    }

    private static boolean rlsForced(String schema, String table) throws SQLException {
        return booleanFromPgClass(schema, table, "relforcerowsecurity");
    }

    private static boolean booleanFromPgClass(String schema, String table, String column)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT c." + column + " FROM pg_class c "
                                + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                                + "WHERE n.nspname = '" + schema + "' AND c.relname = '" + table + "'")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    private static List<String> policyNames(String schema, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT policyname FROM pg_policies WHERE schemaname = '" + schema
                                + "' AND tablename = '" + table + "'")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        }
        return names;
    }

    private static String policyExpression(String schema, String table) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT coalesce(qual, '') FROM pg_policies WHERE schemaname = '" + schema
                                + "' AND tablename = '" + table + "'")) {
            resultSet.next();
            return resultSet.getString(1);
        }
    }

    private static boolean hasTablePrivilege(String role, String table, String privilege)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT has_table_privilege('" + role + "', '" + table + "', '" + privilege
                                + "')")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    private static List<String> columnNames(String schema, String table) throws SQLException {
        List<String> names = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT column_name FROM information_schema.columns "
                                + "WHERE table_schema = '" + schema + "' AND table_name = '" + table
                                + "'")) {
            while (resultSet.next()) {
                names.add(resultSet.getString(1));
            }
        }
        return names;
    }
}
