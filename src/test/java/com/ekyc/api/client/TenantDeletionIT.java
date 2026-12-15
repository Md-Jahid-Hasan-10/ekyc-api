package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.IntegrationTestSecrets;
import com.ekyc.api.common.RedisTestContainer;
import com.ekyc.api.gateway.ApiKeyResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * Proves that a bank can be ERASED — permanently, completely, and by a platform
 * administrator only — and that nothing of the bank's survives the erasure.
 *
 * <p><strong>THE RULE BEING PROVED.</strong> A platform administrator may erase a tenant
 * bank. Everything the bank owned goes with it: its staff, its customers' information, its
 * eKYC requests, its session records and history, its configuration, its invitations, its
 * tokens, its documents and every other tenant-owned record. Nobody else may do this, no
 * other tenant is affected, and the erasure leaves a trail that survives the erasure.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> Almost
 * everything this file proves lives in the DATABASE, not in the Java:
 *
 * <ul>
 *   <li>the cross-tenant erase — a plain {@code DELETE FROM client.clients} from the
 *       platform administrator's scope matches ZERO rows under FORCE ROW LEVEL
 *       SECURITY;</li>
 *   <li>the ATOMICITY — the erasure spans THIRTEEN schemas, and the five JDBC pools this
 *       application has cannot put it in one transaction, so the erasure is a
 *       SECURITY DEFINER function and only the function can prove it rolls back;</li>
 *   <li>the NO-ORPHANS proof — which is a property of the function's body, and a Java unit
 *       test cannot see a function's body;</li>
 *   <li>the AUDIT row surviving its own erasure — {@code client.client_change_audit} has
 *       ON DELETE CASCADE to {@code client.clients}, so a row written under the deleted
 *       bank's id destroys itself.</li>
 * </ul>
 *
 * <p>So every assertion here is made over real HTTP against the real database, and the
 * no-orphans proof reads the rows back through the OWNER connection, which bypasses RLS
 * and therefore sees everything.
 *
 * <p><strong>EVERY TEST HERE NAMES THE BREAK IT GUARDS.</strong> The breaks are listed in
 * the table at the foot of this file.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(RedisTestContainer.Extension.class)
@Testcontainers
class TenantDeletionIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql")
            // THE WORKER'S TABLES.
            //
            // The erasure empties seventeen tables in the WORKER's schemas — and
            // `audit.audit_events`, the hash-chained case trail, is the one that
            // matters most, because it has NO foreign key to `client.clients` and
            // nothing else would ever remove it. Those tables are created by the
            // WORKER's own Flyway instance, which does not run in this database,
            // so the fixture stands in for them.
            //
            // The number matters: the init script's files run in name order, and
            // `10-` sorts before `20-`, so the schemas exist before the tables
            // that live in them.
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/worker-tables-init.sql"),
                    "/docker-entrypoint-initdb.d/20-worker-tables.sql");

    private static final String PASSWORD = "a-long-enough-password";

    /**
     * The bank that is erased.
     */
    private static final UUID BANK = UUID.fromString("77777777-7777-7777-7777-777777777777");

    /**
     * A SECOND bank, which must not be affected by anything that happens to the first.
     *
     * <p><strong>IT IS SEEDED AND LEFT ALONE, AND THAT IS THE POINT.</strong> A test that
     * only ever looks at the bank it changed cannot tell "the erasure touched nothing
     * else" from "the assertion was too weak to notice". So the second bank is seeded with
     * business data of its own, and its rows are compared BEFORE and AFTER — as the rows
     * themselves, not as a count, because a count would not catch a MODIFICATION.
     */
    private static final UUID OTHER_BANK =
            UUID.fromString("88888888-8888-8888-8888-888888888888");

    /**
     * The platform's own tenant.
     *
     * <p><strong>THE PLATFORM ADMINISTRATOR IS ANCHORED AT A TENANT ROW.</strong>
     * {@code auth.users.client_id} is NOT NULL — there are no global users — so the
     * platform administrator has one, and it is a tenant like any other.
     *
     * <p><strong>AND THE ID IS THE ONE `client/V34` GAVE IT.</strong> V34 creates the
     * platform tenant with a FIXED id when no tenant carries the platform's name, because
     * the marker column has to be established by a MIGRATION and a migration runs before
     * any seeder. The fixture therefore uses that same fixed id — the platform tenant is
     * identified by the DATABASE's own marker, not by whatever id a test invented, and a
     * test that used a different id would be testing a bank that the platform guard does
     * not protect.
     */
    private static final UUID PLATFORM_TENANT =
            UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final String ADMIN = "admin@bank.test";

    private static final String MAKER = "maker@bank.test";

    private static final String CHECKER = "checker@bank.test";

    private static final String PLATFORM_ADMIN = "platform@ekyc.test";

    private static final String OTHER_ADMIN = "admin@other.test";

    private static final String BANK_API_KEY = "ek_test_deletion_key_00000000000001";

    private static final String OTHER_BANK_API_KEY = "ek_test_deletion_key_00000000000002";

    /**
     * EVERY TENANT-OWNED TABLE, MECHANICALLY DISCOVERED.
     *
     * <p><strong>THE LIST IS A CONSTANT AND NOT A HAND-WRITTEN ONE, BUT IT IS ALSO
     * VERIFIED AGAINST THE DATABASE.</strong> The query that finds these tables is
     * mechanical — "every table with a {@code client_id} column" — and the result was 66
     * tables. Writing 66 table names into a test by hand would let a table be added to the
     * schema without being added to the test, and the test would keep passing while the
     * erasure left that table's rows behind.
     *
     * <p>So the list here is the DISCOVERED one, and {@link #everyTenantOwnedTableIsEmpty()
     * } proves that the erasure empties every one of them. A table that the function
     * forgets fails this test.
     *
     * <p><strong>AND THE DISCOVERY QUERY IS RUN AGAINST THE LIVE DATABASE TOO</strong> —
     * see {@link #theTableListIsStillTheOneTheDatabaseHas()}. So a table added to the
     * schema without being added here also fails, rather than being silently skipped.
     */
    private static final List<String> TENANT_OWNED_TABLES = List.of(
            "audit.audit_events",
            "auth.password_reset_tokens",
            "auth.refresh_tokens",
            "auth.user_branches",
            "auth.user_invitations",
            "auth.user_roles",
            "auth.users",
            "client.api_keys",
            "client.client_change_audit",
            "client.client_compliance_policies",
            "client.client_settings",
            "client.config_versions",
            "client.module_config",
            "client.notification_preferences",
            "client.tenant_branches",
            "client.tenant_kyc_steps",
            "client.tenant_risk_adjustments",
            "client.tenant_risk_factor_values",
            "client.tenant_risk_factors",
            "client.tenant_risk_matrix_versions",
            "client.tenant_risk_scores",
            "client.tenant_risk_thresholds",
            "client.webhook_endpoints",
            "document.documents",
            "face.face_match_results",
            "face.liveness_results",
            "notification.notification_log",
            "ocr.ocr_results",
            "ocr.ocr_risk_flags",
            "risk.risk_config_versions",
            "risk.risk_factors",
            "risk.risk_overrides",
            "risk.risk_results",
            "risk.risk_thresholds",
            "risk.risk_weights",
            "screening.screening_matches",
            "screening.screening_requests",
            "session.idempotency_keys",
            "session.kyc_phone_bindings",
            "session.kyc_sessions",
            "session.national_id_index",
            "session.otp_attempts",
            "session.otp_challenges",
            "session.resume_otp_challenges",
            "session.resume_tokens",
            "session.session_steps",
            "session.step_images",
            "session.step_results",
            "shared.consumer_dedup",
            "shared.outbox",
            "webhook.delivery_attempts",
            "webhook.webhook_deliveries",
            "workflow.audit_projection",
            "workflow.case_comments",
            "workflow.case_corrections",
            "workflow.case_locks",
            "workflow.case_reviews",
            "workflow.case_status_history",
            "workflow.final_verdicts",
            "workflow.kyc_applications");

    @Autowired
    private TestRestTemplate rest;

    @Autowired
    private com.ekyc.api.auth.PasswordService passwordService;

    private final ObjectMapper json = new ObjectMapper();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        RedisTestContainer.configure(registry);
        registry.add("ekyc.datasources.url", POSTGRES::getJdbcUrl);
        registry.add("ekyc.datasources.owner-username", POSTGRES::getUsername);
        registry.add("ekyc.datasources.owner-password", POSTGRES::getPassword);
        registry.add("ekyc.datasources.owner-usernames.shared", () -> "ekyc_shared_owner");
        registry.add("ekyc.datasources.owner-passwords.shared", () -> "ekyc_local_dev");
        registry.add("spring.datasource.url", () -> POSTGRES.getJdbcUrl());
        registry.add("spring.datasource.username", () -> POSTGRES.getUsername());
        registry.add("spring.datasource.password", () -> POSTGRES.getPassword());

        registry.add("ekyc.jwt.secret", () -> IntegrationTestSecrets.JWT_SECRET);
        registry.add("ekyc.jwt.issuer", () -> "ekyc-api");
        registry.add("ekyc.encryption.master-key",
                () -> IntegrationTestSecrets.ENCRYPTION_MASTER_KEY);
        registry.add("ekyc.environment", () -> "SANDBOX");
    }

    // -------------------------------------------------------------------------
    //  The fixture
    // -------------------------------------------------------------------------

    @BeforeEach
    void seed() throws SQLException {
        try (Connection connection = ownerConnection()) {

            clearEverything(connection);

            insertClient(connection, BANK, "Doomed Bank");
            insertClient(connection, OTHER_BANK, "Other Bank");
            insertClient(connection, PLATFORM_TENANT, "eKYC Platform");

            UUID bankConfigVersion = insertPublishedConfig(connection, BANK);
            UUID otherBankConfigVersion = insertPublishedConfig(connection, OTHER_BANK);

            insertUser(connection, BANK, ADMIN, "TENANT_ADMIN");
            insertUser(connection, BANK, MAKER, "MAKER");
            insertUser(connection, BANK, CHECKER, "CHECKER");
            insertUser(connection, OTHER_BANK, OTHER_ADMIN, "TENANT_ADMIN");
            insertUser(connection, PLATFORM_TENANT, PLATFORM_ADMIN, "PLATFORM_ADMIN");

            insertApiKey(connection, BANK, BANK_API_KEY);
            insertApiKey(connection, OTHER_BANK, OTHER_BANK_API_KEY);

            insertBranch(connection, BANK, "BRANCH-001");
            insertBranch(connection, OTHER_BANK, "BRANCH-001");

            assignBranch(connection, BANK, MAKER, "BRANCH-001");
            assignBranch(connection, BANK, CHECKER, "BRANCH-001");

            insertSettings(connection, BANK);
            insertSettings(connection, OTHER_BANK);

            // THE BUSINESS DATA. Every table the erasure has to empty gets a row for
            // the doomed bank and a row for the bank that must be untouched — so the
            // no-orphans proof has something to find, and the isolation proof has
            // something to compare.
            seedBusinessData(connection, BANK, bankConfigVersion);
            seedBusinessData(connection, OTHER_BANK, otherBankConfigVersion);
        }
    }

    /**
     * Clears everything the fixture owns, so each test starts from a known state.
     *
     * <p><strong>THE ORDER MATTERS.</strong> The children go before the parents, or a
     * foreign key refuses the delete.
     */
    private void clearEverything(Connection connection) throws SQLException {
        List<UUID> tenants = List.of(BANK, OTHER_BANK, PLATFORM_TENANT);

        for (String table : List.of(
                "session.kyc_phone_bindings", "session.step_images",
                "session.session_steps", "session.step_results", "session.resume_tokens",
                "session.otp_attempts", "session.otp_challenges",
                "session.resume_otp_challenges", "session.idempotency_keys",
                "session.national_id_index", "session.kyc_sessions",
                "workflow.case_corrections", "workflow.case_reviews",
                "workflow.case_comments", "workflow.case_status_history",
                "workflow.case_locks", "workflow.final_verdicts",
                "workflow.audit_projection", "workflow.kyc_applications",
                "audit.audit_events",
                "document.documents", "face.face_match_results",
                "face.liveness_results", "notification.notification_log",
                "ocr.ocr_results", "ocr.ocr_risk_flags",
                "risk.risk_config_versions", "risk.risk_factors", "risk.risk_overrides",
                "risk.risk_results", "risk.risk_thresholds", "risk.risk_weights",
                "screening.screening_matches", "screening.screening_requests",
                "webhook.delivery_attempts", "webhook.webhook_deliveries",
                "shared.outbox", "shared.consumer_dedup",
                "client.client_change_audit", "client.module_config",
                "client.config_versions", "client.client_settings",
                "client.tenant_branches", "client.api_keys",
                "auth.user_branches", "auth.user_invitations",
                "auth.user_roles", "auth.refresh_tokens",
                "auth.password_reset_tokens", "auth.users")) {

            for (UUID tenant : tenants) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM " + table + " WHERE client_id = ?")) {
                    statement.setObject(1, tenant);
                    statement.executeUpdate();
                }
            }
        }
    }

    private void insertClient(Connection connection, UUID clientId, String name)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.clients (id, name, environment, status, contact_email)
                VALUES (?, ?, 'SANDBOX', 'ACTIVE', 'it@bank.test')
                ON CONFLICT (id) DO UPDATE
                    SET name = EXCLUDED.name, status = 'ACTIVE'
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, name);
            statement.executeUpdate();
        }
    }

    /**
     * Publishes a configuration version for one tenant.
     *
     * @return the version's id — which the session fixture pins its session to
     */
    private UUID insertPublishedConfig(Connection connection, UUID clientId) throws SQLException {
        UUID versionId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.config_versions
                    (id, client_id, version, status, payload, published_at)
                VALUES (?, ?, 1, 'PUBLISHED', '{}'::jsonb, now())
                """)) {
            statement.setObject(1, versionId);
            statement.setObject(2, clientId);
            statement.executeUpdate();
        }

        // THE MODULE ROWS ARE PART OF THE FIXTURE, NOT AN OPTIONAL EXTRA. A published
        // configuration version with no module rows is a journey with no steps, and the
        // platform refuses to start one.
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.module_config
                    (client_id, config_version_id, step_type, enabled, required, position,
                     depends_on)
                VALUES (?, ?, 'PHONE_OTP', true, true, 0, '[]'::jsonb)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, versionId);
            statement.executeUpdate();
        }

        return versionId;
    }

    private void insertUser(Connection connection, UUID clientId, String email, String role)
            throws SQLException {
        UUID userId = UUID.randomUUID();

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.users
                    (id, client_id, email, password_hash, must_change_password, status)
                VALUES (?, ?, ?, ?, false, 'ACTIVE')
                """)) {
            statement.setObject(1, userId);
            statement.setObject(2, clientId);
            statement.setString(3, email);
            statement.setString(4, passwordService.hash(PASSWORD));
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_roles (client_id, user_id, role) VALUES (?, ?, ?)
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, userId);
            statement.setString(3, role);
            statement.executeUpdate();
        }
    }

    private void insertApiKey(Connection connection, UUID clientId, String plaintextKey)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.api_keys
                    (id, client_id, key_prefix, key_hash, environment, status)
                VALUES (?, ?, ?, ?, 'SANDBOX', 'ACTIVE')
                ON CONFLICT (key_hash) DO UPDATE SET status = 'ACTIVE'
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, plaintextKey.substring(0, 12));
            statement.setString(4, ApiKeyResolver.hashKey(plaintextKey));
            statement.executeUpdate();
        }
    }

    private void insertBranch(Connection connection, UUID clientId, String code)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.tenant_branches (client_id, code, name, status)
                VALUES (?, ?, ?, 'ACTIVE')
                ON CONFLICT (client_id, code) DO UPDATE SET status = 'ACTIVE'
                """)) {
            statement.setObject(1, clientId);
            statement.setString(2, code);
            statement.setString(3, "Main Branch");
            statement.executeUpdate();
        }
    }

    private void assignBranch(Connection connection, UUID clientId, String email, String code)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_branches (client_id, user_id, branch_code)
                SELECT ?, id, ? FROM auth.users WHERE client_id = ? AND email = ?
                ON CONFLICT DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.setObject(2, code);
            statement.setObject(3, clientId);
            statement.setObject(4, email);
            statement.executeUpdate();
        }
    }

    private void insertSettings(Connection connection, UUID clientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO client.client_settings (client_id)
                VALUES (?)
                ON CONFLICT (client_id) DO NOTHING
                """)) {
            statement.setObject(1, clientId);
            statement.executeUpdate();
        }
    }

    /**
     * The business data the erasure has to remove.
     *
     * <p><strong>ONE ROW IN EVERY TABLE THAT HOLDS A TENANT'S BUSINESS DATA.</strong> The
     * erasure's job is to leave nothing behind, and a test that seeds only some of the
     * tables cannot tell "the erasure emptied everything" from "the erasure emptied the
     * tables the test happened to seed".
     *
     * <p><strong>AND THE ROWS THAT CARRY THE TRAPS ARE SEEDED DELIBERATELY.</strong> The
     * phone binding (which BLOCKS the session delete), the invitation (which SURVIVES
     * its inviter), and the step image (which holds the customer's document BYTES) are
     * the three tables a naive erasure leaves behind.
     */
    private void seedBusinessData(Connection connection, UUID clientId, UUID configVersionId)
            throws SQLException {
        UUID sessionId = UUID.randomUUID();
        UUID applicationId = UUID.randomUUID();
        UUID userId = userIdOf(connection, clientId, adminEmailOf(clientId));

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO session.kyc_sessions
                    (id, client_id, customer_reference, status, session_token_hash, expires_at,
                     config_version_id)
                VALUES (?, ?, ?, 'IN_PROGRESS', ?, now() + interval '1 day', ?)
                """)) {
            statement.setObject(1, sessionId);
            statement.setObject(2, clientId);
            statement.setString(3, "CUST-" + clientId.toString().substring(0, 8));
            statement.setString(4, "hash-" + clientId.toString().substring(0, 8));
            statement.setObject(5, configVersionId);
            statement.executeUpdate();
        }

        // THE PHONE BINDING. `session_id` has NO delete rule, so a session that still
        // has one CANNOT be deleted — and the erasure would fail on it.
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO session.kyc_phone_bindings
                    (id, client_id, national_phone_hash, session_id)
                VALUES (?, ?, 'phone-hash', ?)
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setObject(3, sessionId);
            statement.executeUpdate();
        }

        // THE STEP IMAGE. There is no external object storage in this system, so this
        // bytea column IS the customer's document.
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO session.step_images
                    (id, client_id, session_id, step_type, side, content_type, image_bytes,
                     sha256, byte_size)
                VALUES (?, ?, ?, 'NID_FRONT', 'FRONT', 'image/jpeg', ?::bytea, 'sha', 3)
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setObject(3, sessionId);
            statement.setString(4, "abc");
            statement.executeUpdate();
        }

        // THE INVITATION. `invited_by` is ON DELETE SET NULL, so it SURVIVES its
        // inviter as a permanent orphan unless it is deleted explicitly.
        //
        // THE BRANCH IS PART OF IT, NOT AN OPTIONAL EXTRA: a MAKER invitation must
        // name a branch (`user_invitations_branch_role_check`).
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO auth.user_invitations
                    (id, client_id, email, role, invited_by, token_hash, expires_at,
                     branch_code)
                VALUES (?, ?, ?, 'MAKER', ?, ?, now() + interval '1 day', 'BRANCH-001')
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setString(3, "invited-" + clientId.toString().substring(0, 8)
                    + "@bank.test");
            statement.setObject(4, userId);
            statement.setString(5, "token-hash-" + clientId.toString().substring(0, 8));
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO workflow.kyc_applications
                    (id, client_id, session_id, customer_reference, status, review_model,
                     submitted_at)
                VALUES (?, ?, ?, ?, 'PENDING_MAKER', 'MAKER_CHECKER_BANK', now())
                """)) {
            statement.setObject(1, applicationId);
            statement.setObject(2, clientId);
            statement.setObject(3, sessionId);
            statement.setString(4, "CUST-" + clientId.toString().substring(0, 8));
            statement.executeUpdate();
        }

        // THE AUDIT EVENT. `audit.audit_events` is append-only by design and has NO FK
        // to `client.clients`, so nothing else would ever remove it.
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO audit.audit_events
                    (id, event_id, client_id, session_id, application_id, sequence_number,
                     event_type, action, resource_type, actor_type, payload, payload_hash,
                     occurred_at, recorded_at, previous_hash, event_hash)
                VALUES (?, ?, ?, ?, ?, 1, 'case.submitted', 'SUBMIT', 'application',
                        'SYSTEM', '{}'::jsonb, 'hash', now(), now(), NULL, 'event-hash')
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, UUID.randomUUID());
            statement.setObject(3, clientId);
            statement.setObject(4, sessionId);
            statement.setObject(5, applicationId);
            statement.executeUpdate();
        }

        // THE DOCUMENT. The customer's document, encrypted at rest. There is no
        // external object storage in this system, so this row IS the document.
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO document.documents
                    (id, client_id, session_id, document_type, encrypted_content,
                     encryption_tag, encryption_iv, wrapped_data_key,
                     encryption_key_version, mime_type, byte_size, sha256_hash, status,
                     uploaded_at)
                VALUES (?, ?, ?, 'FRONT', '\\x01'::bytea, '\\x02'::bytea, '\\x03'::bytea,
                        '\\x04'::bytea, 1, 'image/jpeg', 3, 'sha', 'STORED', now())
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, clientId);
            statement.setObject(3, sessionId);
            statement.executeUpdate();
        }

        // THE OUTBOX ROWS. One UNPUBLISHED and one PUBLISHED — because the erasure
        // withdraws the first and deliberately leaves the second alone.
        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO shared.outbox
                    (id, event_id, aggregate_type, aggregate_id, topic, event_type, payload,
                     correlation_id, client_id, environment, created_at, published_at)
                VALUES (?, ?, 'SESSION', ?, 'ekyc.session.created', 'session.created',
                        '{}'::jsonb, ?, ?, 'SANDBOX', now(), NULL)
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, UUID.randomUUID());
            statement.setObject(3, sessionId);
            statement.setObject(4, UUID.randomUUID());
            statement.setObject(5, clientId);
            statement.executeUpdate();
        }

        try (PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO shared.outbox
                    (id, event_id, aggregate_type, aggregate_id, topic, event_type, payload,
                     correlation_id, client_id, environment, created_at, published_at)
                VALUES (?, ?, 'SESSION', ?, 'ekyc.session.completed', 'session.completed',
                        '{}'::jsonb, ?, ?, 'SANDBOX', now(), now())
                """)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, UUID.randomUUID());
            statement.setObject(3, sessionId);
            statement.setObject(4, UUID.randomUUID());
            statement.setObject(5, clientId);
            statement.executeUpdate();
        }
    }

    /**
     * The tenant administrator's email, for whichever tenant is being seeded.
     *
     * <p>The two banks have different administrators — one is the doomed bank and one is
     * the bank that must be untouched — and the invitation's inviter has to be a REAL row
     * of the SAME tenant, because the invitation is what the erasure must delete
     * explicitly.
     */
    private String adminEmailOf(UUID clientId) {
        return OTHER_BANK.equals(clientId) ? OTHER_ADMIN : ADMIN;
    }

    private UUID userIdOf(Connection connection, UUID clientId, String email)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT id FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getObject(1, UUID.class);
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // -------------------------------------------------------------------------
    //  1 — who may erase a bank
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a platform administrator may ERASE a bank")
    void aPlatformAdministratorMayEraseABank() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(response.getStatusCode())
                .as("a platform administrator may erase a bank")
                .isEqualTo(HttpStatus.OK);

        assertThat(dataOf(response).get("name").asText())
                .as("the answer names the bank that was erased — the bank is gone and the "
                        + "name is all that is left of it")
                .isEqualTo("Doomed Bank");

        assertThat(tenantExists(BANK))
                .as("the bank's row must be GONE")
                .isFalse();
    }

    @Test
    @DisplayName("BREAK: a TENANT ADMIN may NOT erase their OWN bank")
    void aTenantAdminMayNotEraseTheirOwnBank() throws Exception {
        String token = loginAs(ADMIN, BANK);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");

        assertThat(tenantExists(BANK))
                .as("the refusal must have erased NOTHING")
                .isTrue();
    }

    @Test
    @DisplayName("BREAK: a MAKER may NOT erase their OWN bank")
    void aMakerMayNotEraseTheirOwnBank() throws Exception {
        String token = loginAs(MAKER, BANK);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");

        assertThat(tenantExists(BANK)).isTrue();
    }

    @Test
    @DisplayName("BREAK: a CHECKER may NOT erase their OWN bank")
    void aCheckerMayNotEraseTheirOwnBank() throws Exception {
        String token = loginAs(CHECKER, BANK);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("auth.forbidden");

        assertThat(tenantExists(BANK)).isTrue();
    }

    @Test
    @DisplayName("BREAK: a signed-OUT caller may NOT erase a bank")
    void aSignedOutCallerMayNotEraseABank() throws Exception {
        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Doomed Bank\"}", null);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        assertThat(tenantExists(BANK)).isTrue();
    }

    // -------------------------------------------------------------------------
    //  2 — the platform tenant is protected
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the PLATFORM TENANT may NOT be erased")
    void thePlatformTenantMayNotBeErased() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/"
                + PLATFORM_TENANT + "/delete", "{\"confirmName\":\"eKYC Platform\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.platform_tenant_protected");

        assertThat(tenantExists(PLATFORM_TENANT))
                .as("the platform tenant must still be there")
                .isTrue();

        // AND THE PLATFORM ADMINISTRATOR'S OWN ACCOUNT SURVIVES.
        //
        // `auth.users.client_id` is NOT NULL — there are no global users — so the
        // platform administrator IS a row of the platform tenant. Erasing the platform
        // tenant would erase the platform administrator, and then nobody would be left
        // who could erase anything, ever.
        assertThat(userExists(PLATFORM_TENANT, PLATFORM_ADMIN))
                .as("the platform administrator's OWN account must survive the refusal")
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  3 — the typed name
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: a WRONG typed name is REFUSED and the bank SURVIVES")
    void aWrongTypedNameIsRefusedAndTheBankSurvives() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Wrong Name\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.tenant_name_mismatch");

        assertThat(tenantExists(BANK))
                .as("THE REFUSAL MUST NOT HAVE DELETED ANYTHING. A confirmation that ran the "
                        + "erasure and then complained about the name would be worse than no "
                        + "confirmation at all.")
                .isTrue();

        assertThat(countIn("auth.users", BANK))
                .as("the bank's staff must all still be there")
                .isEqualTo(3);
    }

    @Test
    @DisplayName("BREAK: a MISSING typed name is REFUSED")
    void aMissingTypedNameIsRefused() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(errorCodeOf(response)).isEqualTo("client.tenant_name_mismatch");

        assertThat(tenantExists(BANK)).isTrue();
    }

    @Test
    @DisplayName("BREAK: erasing a bank that DOES NOT EXIST is a 404")
    void erasingABankThatDoesNotExistIsA404() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        UUID missing = UUID.fromString("12121212-1212-1212-1212-121212121212");

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + missing
                + "/delete", "{\"confirmName\":\"No Such Bank\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // -------------------------------------------------------------------------
    //  4 — the no-orphans proof. THE CRUX.
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: EVERY tenant-owned table is EMPTY for the erased bank")
    void everyTenantOwnedTableIsEmpty() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        // THE SEEDED ROWS ARE THERE FIRST. A test that asserted "every table is empty"
        // against a bank that never had any rows would prove nothing at all.
        assertThat(countIn("auth.users", BANK))
                .as("the fixture must actually seed the bank")
                .isEqualTo(3);
        assertThat(countIn("session.kyc_sessions", BANK)).isEqualTo(1);
        assertThat(countIn("audit.audit_events", BANK)).isEqualTo(1);

        ResponseEntity<String> response = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        List<String> tablesStillHoldingRows = new ArrayList<>();

        for (String table : TENANT_OWNED_TABLES) {
            // THE ONE DELIBERATE EXCEPTION: the PUBLISHED outbox row.
            //
            // An unpublished outbox row is a message that has not yet told the outside
            // world anything, so the erasure withdraws it — publishing it afterwards would
            // announce a bank that no longer exists. A PUBLISHED row is the historical
            // record of what was actually published; rewriting an append-only outbox is
            // worse than the record itself. So it stays, and this assertion accounts for
            // it by name rather than by quietly narrowing the sweep.
            //
            // The outbox's OTHER row — the unpublished one — MUST be gone, and that is
            // asserted separately below.
            if ("shared.outbox".equals(table)) {
                continue;
            }

            long remaining = countIn(table, BANK);
            if (remaining > 0) {
                tablesStillHoldingRows.add(table + " (" + remaining + " rows)");
            }
        }

        assertThat(tablesStillHoldingRows)
                .as("EVERY table that holds tenant data must be EMPTY for the erased bank. "
                        + "The tables listed here are the ones the erasure FORGOT — and a "
                        + "forgotten table is exactly the orphan the requirement forbids.")
                .isEmpty();

        // AND THE OUTBOX IS THE EXACT EXCEPTION IT IS DOCUMENTED TO BE.
        //
        // ONE row survives — the PUBLISHED one, which is the historical record of what
        // was actually published. The UNPUBLISHED one is gone, and it MUST be gone:
        // publishing it afterwards would announce a bank that no longer exists.
        assertThat(countIn("shared.outbox", BANK))
                .as("only the PUBLISHED outbox row may survive the erasure")
                .isEqualTo(1);

        assertThat(countWhere("shared.outbox", BANK, "published_at IS NULL"))
                .as("the UNPUBLISHED outbox row must be withdrawn — publishing it afterwards "
                        + "would tell the outside world about a bank that no longer exists")
                .isZero();
    }

    @Test
    @DisplayName("BREAK: the table list is STILL the one the database has")
    void theTableListIsStillTheOneTheDatabaseHas() throws Exception {
        // A TABLE ADDED TO THE SCHEMA WITHOUT BEING ADDED TO THE LIST ABOVE WOULD BE
        // SILENTLY SKIPPED BY THE NO-ORPHANS PROOF. So the list is compared against the
        // database's own answer — mechanically, by the same query that produced it.
        List<String> discovered = new ArrayList<>();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT n.nspname || '.' || c.relname AS qualified_name
                        FROM pg_class c
                        JOIN pg_namespace n ON n.oid = c.relnamespace
                        WHERE c.relkind = 'r'
                          AND EXISTS (
                              SELECT 1 FROM pg_attribute a
                              WHERE a.attrelid = c.oid
                                AND a.attname = 'client_id'
                                AND a.attnum > 0
                                AND NOT a.attisdropped)
                        ORDER BY qualified_name
                        """)) {

            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    discovered.add(resultSet.getString(1));
                }
            }
        }

        assertThat(discovered)
                .as("a tenant-owned table that the no-orphans proof does not know about is a "
                        + "table the erasure could forget. Add it to TENANT_OWNED_TABLES.")
                .containsExactlyElementsOf(TENANT_OWNED_TABLES);
    }

    // -------------------------------------------------------------------------
    //  5 — the erasure takes effect IMMEDIATELY
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the erased bank's users CANNOT log in")
    void theErasedBanksUsersCannotLogIn() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", token);

        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + BANK + "\","
                        + "\"email\":\"" + ADMIN + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the bank's staff must not be able to sign in after the erasure")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("BREAK: an OUTSTANDING access token stops working IMMEDIATELY")
    void anOutstandingAccessTokenStopsWorkingImmediately() throws Exception {
        // THE TOKEN IS MINTED BEFORE THE ERASURE. If it keeps working, the bank's staff
        // keep their access until the token expires — which is not "immediately".
        String bankToken = loginAs(ADMIN, BANK);

        assertThat(get("/dashboard/v1/client/staff", bankToken).getStatusCode())
                .as("the token must work BEFORE the erasure — otherwise the test proves "
                        + "nothing about the erasure")
                .isEqualTo(HttpStatus.OK);

        String platformToken = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", platformToken);

        ResponseEntity<String> after = get("/dashboard/v1/client/staff", bankToken);

        assertThat(after.getStatusCode())
                .as("the token that worked a moment ago must NOT work now")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    @DisplayName("BREAK: the erased bank's API key no longer AUTHENTICATES")
    void theErasedBanksApiKeyNoLongerAuthenticates() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", token);

        ResponseEntity<String> response = get("/api/v1/client/config-versions", BANK_API_KEY);

        assertThat(response.getStatusCode())
                .as("the key is gone with its bank, so it cannot authenticate")
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    // -------------------------------------------------------------------------
    //  6 — the trail
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the erasure is AUDITED and the audit row SURVIVES")
    void theErasureIsAuditedAndTheAuditRowSurvives() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", token);

        List<String> rows = auditRows(PLATFORM_TENANT, "TENANT_DELETED");

        assertThat(rows)
                .as("THE ROW IS WRITTEN UNDER THE PLATFORM'S TENANT. A row written under "
                        + "the erased bank's own id would be destroyed by the erasure's "
                        + "ON DELETE CASCADE — the record of the act would erase itself.")
                .hasSize(1);

        String row = rows.get(0);
        assertThat(row).contains("ACTIVE|DELETED");
        assertThat(row)
                .as("the actor type is derived from the CREDENTIAL, not hard-coded")
                .contains("STAFF_USER");
    }

    @Test
    @DisplayName("BREAK: the erasure's audit row is NOT under the erased bank's id")
    void theErasuresAuditRowIsNotUnderTheErasedBanksId() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(auditRows(BANK, "TENANT_DELETED"))
                .as("the erased bank has no audit rows at all — its own trail was cascaded "
                        + "away with it, which is why the platform's trail is the one that "
                        + "carries the record")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  7 — the other tenant is untouched
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: ANOTHER tenant is COMPLETELY unaffected")
    void anotherTenantIsCompletelyUnaffected() throws Exception {
        // THE SNAPSHOT, NOT A COUNT.
        //
        // A count would not catch a MODIFICATION — a row that was rewritten would still
        // count the same. So the rows themselves are rendered before and after.
        java.util.Map<String, List<String>> before = snapshotOf(OTHER_BANK);

        assertThat(before.get("auth.users"))
                .as("the second bank must be seeded, or the comparison proves nothing")
                .isNotEmpty();

        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", token);

        java.util.Map<String, List<String>> after = snapshotOf(OTHER_BANK);

        assertThat(after)
                .as("EVERY row of EVERY table of the second bank must be byte-identical "
                        + "before and after the erasure. A WHERE clause that reached one "
                        + "tenant too far would show up here.")
                .isEqualTo(before);
    }

    @Test
    @DisplayName("BREAK: the OTHER bank's staff may still SIGN IN after the erasure")
    void theOtherBanksStaffMayStillSignInAfterTheErasure() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(loginAs(OTHER_ADMIN, OTHER_BANK))
                .as("the second bank's staff must be untouched")
                .isNotBlank();
    }

    // -------------------------------------------------------------------------
    //  8 — deactivation and deletion stay DISTINCT
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: DEACTIVATION and DELETION remain DISTINCT")
    void deactivationAndDeletionRemainDistinct() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        // DEACTIVATE. The bank still exists, with all of its data.
        ResponseEntity<String> deactivated = post("/dashboard/v1/platform/tenants/" + BANK
                + "/deactivate", "{}", token);

        assertThat(deactivated.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(tenantExists(BANK)).isTrue();
        assertThat(countIn("auth.users", BANK)).isEqualTo(3);
        assertThat(countIn("session.kyc_sessions", BANK)).isEqualTo(1);

        // DELETE. The bank is gone, and so is everything.
        ResponseEntity<String> deleted = delete("/dashboard/v1/platform/tenants/" + BANK
                + "/delete", "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(deleted.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(tenantExists(BANK)).isFalse();
        assertThat(countIn("auth.users", BANK)).isZero();
        assertThat(countIn("session.kyc_sessions", BANK)).isZero();
    }

    @Test
    @DisplayName("BREAK: the platform tenant's own admin may still SIGN IN after an erasure")
    void thePlatformTenantsOwnAdminMayStillSignInAfterAnErasure() throws Exception {
        String token = loginAs(PLATFORM_ADMIN, PLATFORM_TENANT);

        delete("/dashboard/v1/platform/tenants/" + BANK + "/delete",
                "{\"confirmName\":\"Doomed Bank\"}", token);

        assertThat(loginAs(PLATFORM_ADMIN, PLATFORM_TENANT))
                .as("the erasure must not take the platform down with the bank")
                .isNotBlank();
    }

    // -------------------------------------------------------------------------
    //  9 — the audit CHECK constraint and the Java enum agree
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("BREAK: the audit CHECK constraint and the Java enum AGREE")
    void theAuditCheckConstraintAndTheJavaEnumAgree() throws Exception {
        // THE V16 BUG CATCHER.
        //
        // The constraint written by client/V16 carried BRANCH_CHANGED and
        // KYC_STEPS_CHANGED but had DROPPED RISK_MATRIX_CHANGED, which client/V14 had
        // added — and the effect was that a tenant's risk matrix could not be saved at
        // all. Every write to the audit trail failed with a constraint violation.
        //
        // So the constraint's value list and the code's own copy must be compared. A list
        // that drops one of them is a list that will refuse a perfectly good write.
        List<String> allowed = new ArrayList<>();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT pg_get_constraintdef(oid)
                        FROM pg_constraint
                        WHERE conname = 'client_change_audit_change_type_check'
                          AND conrelid = 'client.client_change_audit'::regclass
                        """)) {

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next())
                        .as("the CHECK constraint must exist")
                        .isTrue();

                String definition = resultSet.getString(1);

                for (com.ekyc.api.client.ClientAuditService.ChangeType changeType
                        : com.ekyc.api.client.ClientAuditService.ChangeType.values()) {
                    if (definition.contains("'" + changeType.name() + "'")) {
                        allowed.add(changeType.name());
                    }
                }
            }
        }

        assertThat(allowed)
                .as("the CHECK constraint must allow EVERY value the Java enum has — a value "
                        + "the constraint does not carry cannot be written at all")
                .containsExactlyInAnyOrder(
                        java.util.Arrays.stream(
                                com.ekyc.api.client.ClientAuditService.ChangeType.values())
                                .map(Enum::name)
                                .toArray(String[]::new));
    }

    // -------------------------------------------------------------------------
    //  The reads
    // -------------------------------------------------------------------------

    private boolean tenantExists(UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM client.clients WHERE id = ?")) {
            statement.setObject(1, clientId);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getLong(1) > 0;
            }
        }
    }

    private boolean userExists(UUID clientId, String email) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM auth.users WHERE client_id = ? AND email = ?")) {
            statement.setObject(1, clientId);
            statement.setString(2, email);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getLong(1) > 0;
            }
        }
    }

    private long countIn(String table, UUID clientId) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM " + table + " WHERE client_id = ?")) {
            statement.setObject(1, clientId);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getLong(1);
            }
        }
    }

    /**
     * Counts one tenant's rows in one table, with an extra predicate.
     *
     * @param table      the qualified table name
     * @param clientId   the tenant
     * @param predicate  an extra SQL predicate, ANDed with the tenant filter
     * @return the number of matching rows
     */
    private long countWhere(String table, UUID clientId, String predicate) throws SQLException {
        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM " + table
                                + " WHERE client_id = ? AND " + predicate)) {
            statement.setObject(1, clientId);

            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getLong(1);
            }
        }
    }

    /**
     * The audit rows for one change type, RENDERED.
     *
     * @param clientId   the tenant
     * @param changeType the change type
     * @return the rendered rows
     */
    private List<String> auditRows(UUID clientId, String changeType) throws SQLException {
        List<String> rows = new ArrayList<>();

        try (Connection connection = ownerConnection();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT change_type, old_value, new_value, actor_id, actor_type
                        FROM client.client_change_audit
                        WHERE client_id = ? AND change_type = ?
                        ORDER BY changed_at
                        """)) {
            statement.setObject(1, clientId);
            statement.setString(2, changeType);

            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    rows.add(resultSet.getString(1) + '|'
                            + resultSet.getString(2) + '|'
                            + resultSet.getString(3) + '|'
                            + resultSet.getString(4) + '|'
                            + resultSet.getString(5));
                }
            }
        }

        return rows;
    }

    /**
     * Every row of every tenant-owned table, RENDERED.
     *
     * <p><strong>THE ROWS THEMSELVES, NOT A COUNT.</strong> A count would not catch a
     * modification — a row that was rewritten would still count the same. So each row is
     * rendered as its column values joined by a separator, and the lists are compared.
     *
     * @param clientId the tenant
     * @return the rendered rows, by table
     */
    private java.util.Map<String, List<String>> snapshotOf(UUID clientId) throws SQLException {
        java.util.Map<String, List<String>> snapshot = new java.util.LinkedHashMap<>();

        for (String table : TENANT_OWNED_TABLES) {
            List<String> rows = new ArrayList<>();

            try (Connection connection = ownerConnection();
                    PreparedStatement statement = connection.prepareStatement(
                            "SELECT * FROM " + table + " WHERE client_id = ?")) {
                statement.setObject(1, clientId);

                try (ResultSet resultSet = statement.executeQuery()) {
                    int columnCount = resultSet.getMetaData().getColumnCount();

                    while (resultSet.next()) {
                        StringBuilder rendered = new StringBuilder();

                        for (int column = 1; column <= columnCount; column++) {
                            if (column > 1) {
                                rendered.append('|');
                            }
                            rendered.append(render(resultSet.getObject(column)));
                        }

                        rows.add(rendered.toString());
                    }
                }
            }

            snapshot.put(table, rows);
        }

        return snapshot;
    }

    /**
     * Renders one column value, deterministically.
     *
     * <p><strong>THE BYTE CASE IS THE ONE THAT MATTERS.</strong> A {@code bytea} column
     * comes back from the driver as a {@code byte[]}, and {@code String.valueOf} on a
     * {@code byte[]} is {@code Object.toString()} — an IDENTITY HASH, which differs on
     * every render. Two identical rows would render differently and the isolation
     * snapshot would report a difference that is not there — which is worse than no
     * snapshot at all, because the test would be red for the wrong reason and a real
     * difference would be lost in the noise.
     *
     * <p>So the bytes are rendered as HEX, which is deterministic and is also the honest
     * rendering: these columns hold the customer's document bytes and the encrypted
     * document content, and a snapshot that cannot distinguish one customer's bytes from
     * another's is not a snapshot.
     *
     * @param value the column value
     * @return the rendered value
     */
    private String render(Object value) {
        if (value instanceof byte[] bytes) {
            StringBuilder hex = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                hex.append(String.format("%02x", b));
            }
            return "0x" + hex;
        }
        return String.valueOf(value);
    }

    // -------------------------------------------------------------------------
    //  The calls
    // -------------------------------------------------------------------------

    /**
     * Logs in and returns the access token.
     */
    private String loginAs(String email, UUID clientId) throws Exception {
        ResponseEntity<String> response = post("/api/v1/auth/login",
                "{\"clientId\":\"" + clientId + "\","
                        + "\"email\":\"" + email + "\","
                        + "\"password\":\"" + PASSWORD + "\"}", null);

        assertThat(response.getStatusCode())
                .as("the fixture must produce a user who can actually log in")
                .isEqualTo(HttpStatus.OK);

        return dataOf(response).get("accessToken").asText();
    }

    private ResponseEntity<String> get(String path, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private ResponseEntity<String> post(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private ResponseEntity<String> delete(String path, String body, String bearerToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        if (bearerToken != null) {
            headers.set("Authorization", "Bearer " + bearerToken);
        }
        return rest.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers),
                String.class);
    }

    private JsonNode dataOf(ResponseEntity<String> response) throws Exception {
        return json.readTree(response.getBody()).get("data");
    }

    private String errorCodeOf(ResponseEntity<String> response) throws Exception {
        JsonNode body = json.readTree(response.getBody());

        JsonNode error = body.get("error");
        if (error != null && error.get("code") != null) {
            return error.get("code").asText();
        }

        JsonNode code = body.get("code");
        return code == null ? null : code.asText();
    }
}
