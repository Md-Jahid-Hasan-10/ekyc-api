package com.ekyc.api.session;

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
 * Proves task 8.14: the six session tables exist with RLS enabled and forced.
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
 * <p><strong>WHY THE APP ROLE.</strong> {@code ekyc_session_app} is NOSUPERUSER and
 * NOBYPASSRLS. The superuser would see every row regardless of the policy, so testing as the
 * superuser would prove nothing at all.
 *
 * <p><strong>WHY THE TENANT IS A PARAMETER AND NOT A CONSTANT.</strong> The two tenants here
 * are the two sides of every isolation assertion. A test that only ever used one tenant
 * could not tell "the policy works" from "the row happens to be mine".
 */
@Testcontainers
class SessionMigrationsIT {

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

    /**
     * The tenant the CURRENT test is scoped to.
     *
     * <p>A thread-local rather than a static field because JUnit may run test methods on
     * different threads, and a static field would let one test's tenant leak into another's.
     */
    private static final ThreadLocal<UUID> CURRENT_TENANT = new ThreadLocal<>();

    /**
     * Fresh tenant ids for one test.
     *
     * <p>Two per test, because every isolation assertion needs BOTH sides.
     */
    private record Tenants(UUID a, UUID b) { }

    private static Tenants tenants() {
        return new Tenants(UUID.randomUUID(), UUID.randomUUID());
    }

    /**
     * The six tables task 8.14 asks for.
     */
    private static final List<String> SESSION_TABLES = List.of(
            "kyc_sessions",
            "session_steps",
            "step_results",
            "resume_tokens",
            "otp_attempts",
            "national_id_index");

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        // The session schema's owner is the SUPERUSER, not the app role — the same reason as
        // in ClientMigrationsIT. `ALTER FUNCTION ... OWNER TO ek_admin` needs SET ROLE
        // membership in ek_admin.
        properties.setOwnerUsernames(java.util.Map.of("session", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("session", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        // The PRODUCTION migrations — this is what the task is about.
        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("session");
        flyway.migrate();
    }

    // -------------------------------------------------------------------------
    //  The task's "done when"
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("all six session tables exist")
    void allSixTablesExist() throws SQLException {
        for (String table : SESSION_TABLES) {
            assertThat(tableExists("session", table))
                    .as("session.%s must exist", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every session table has RLS ENABLED and FORCED")
    void everyTableHasRlsEnabledAndForced() throws SQLException {
        for (String table : SESSION_TABLES) {
            assertThat(rlsEnabled("session", table))
                    .as("session.%s must have ROW LEVEL SECURITY enabled", table)
                    .isTrue();
            assertThat(rlsForced("session", table))
                    .as("session.%s must have ROW LEVEL SECURITY FORCED — without FORCE the "
                            + "table's OWNER bypasses its own policy", table)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("every session table has the canonical tenant_isolation policy")
    void everyTableHasTheCanonicalPolicy() throws SQLException {
        for (String table : SESSION_TABLES) {
            assertThat(policyNames("session", table))
                    .as("session.%s must have a tenant_isolation policy", table)
                    .contains("tenant_isolation");
        }
    }

    @Test
    @DisplayName("every session table has the canonical policy EXPRESSION")
    void everyTableHasTheCanonicalPolicyExpression() throws SQLException {
        for (String table : SESSION_TABLES) {
            String expression = policyExpression("session", table);
            assertThat(expression)
                    .as("session.%s's policy must use NULLIF(current_setting('app.client_id', "
                            + "true), '')::uuid — BOTH halves are load-bearing", table)
                    .contains("NULLIF")
                    .contains("current_setting")
                    .contains("app.client_id")
                    .contains("::uuid");
        }
    }

    @Test
    @DisplayName("every session table is granted to ekyc_session_app")
    void everyTableIsGrantedToTheAppRole() throws SQLException {
        for (String table : SESSION_TABLES) {
            assertThat(hasTablePrivilege(APP_ROLE, "session." + table, "SELECT"))
                    .as("ekyc_session_app must be able to SELECT session.%s", table)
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
                "SELECT count(*) FROM session.session_steps WHERE client_id = '" + tenants.a() + "'");
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("the app role canNOT read another tenant's row")
    void theAppRoleCannotReadAnotherTenant() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM session.session_steps WHERE client_id = '" + tenants.b() + "'");
        assertThat(count)
                .as("the RLS policy must hide tenant B's row from a session scoped to tenant A")
                .isZero();
    }

    @Test
    @DisplayName("a session with NO tenant sees ZERO rows — fail closed")
    void aSessionWithNoTenantSeesNothing() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRoleWithoutTenant("SELECT count(*) FROM session.session_steps");
        assertThat(count)
                .as("with no tenant set the policy must match NO rows — fail CLOSED, not fail open")
                .isZero();
    }

    @Test
    @DisplayName("a REUSED connection with the setting reset to '' also sees ZERO rows")
    void aReusedConnectionWithAnEmptySettingSeesNothing() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        Integer count = queryAsAppRoleWithEmptySetting("SELECT count(*) FROM session.session_steps");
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
                "INSERT INTO session.resume_tokens (client_id, session_id, token_hash, channel, "
                        + "expires_at) VALUES ('" + tenants.b() + "', '" + tenants.b()
                        + "', 'hash-b', 'LINK', now() + interval '1 hour')"))
                .isInstanceOf(SQLException.class);
    }

    // -------------------------------------------------------------------------
    //  The rules the schema states in its own comments
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a session can have only ONE active session per customer reference")
    void oneActiveSessionPerCustomerReference() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // The FIRST insert must succeed — otherwise this test would pass for the wrong
        // reason, proving only that some constraint fired and not which one.
        UUID configVersionId = UUID.randomUUID();
        executeAsAppRole(
                "INSERT INTO session.kyc_sessions (client_id, customer_reference, status, "
                        + "session_token_hash, expires_at, config_version_id) VALUES ('"
                        + tenants.a() + "', 'REF-1', 'IN_PROGRESS', 'tok-1', now() + interval "
                        + "'1 hour', '" + configVersionId + "')");

        // The SECOND must fail: two IN_PROGRESS journeys for one customer reference at one
        // tenant would make "this customer's journey" ambiguous.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO session.kyc_sessions (client_id, customer_reference, status, "
                        + "session_token_hash, expires_at, config_version_id) VALUES ('"
                        + tenants.a() + "', 'REF-1', 'IN_PROGRESS', 'tok-2', now() + interval "
                        + "'1 hour', '" + UUID.randomUUID() + "')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the partial UNIQUE index, not a permissions error")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("a FINISHED session does NOT block a new one for the same reference")
    void aFinishedSessionDoesNotBlockANewOne() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // The constraint is PARTIAL — WHERE status = 'IN_PROGRESS'. A customer may
        // legitimately have several finished sessions over time, so the constraint is "one
        // journey in flight at a time", not "one session ever".
        UUID configVersionId = UUID.randomUUID();
        executeAsAppRole(
                "INSERT INTO session.kyc_sessions (client_id, customer_reference, status, "
                        + "session_token_hash, expires_at, config_version_id) VALUES ('"
                        + tenants.a() + "', 'REF-2', 'ACCEPTED', 'tok-finished', now() + interval "
                        + "'1 hour', '" + configVersionId + "')");

        // This must SUCCEED. If the index were not partial, this would fail — and the
        // customer could never start a second journey with the same bank.
        executeAsAppRole(
                "INSERT INTO session.kyc_sessions (client_id, customer_reference, status, "
                        + "session_token_hash, expires_at, config_version_id) VALUES ('"
                        + tenants.a() + "', 'REF-2', 'IN_PROGRESS', 'tok-new', now() + interval "
                        + "'1 hour', '" + UUID.randomUUID() + "')");

        Integer count = queryAsAppRole(
                "SELECT count(*) FROM session.kyc_sessions WHERE client_id = '" + tenants.a()
                        + "' AND customer_reference = 'REF-2'");
        assertThat(count).isEqualTo(2);
    }

    @Test
    @DisplayName("an IDEMPOTENCY key is unique per tenant, and the SAME key in another tenant "
            + "is a different request")
    void anIdempotencyKeyIsUniquePerTenant() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // THE MECHANISM MOVED.
        //
        // This test used to assert the rule against session.kyc_sessions.idempotency_key
        // and V2's partial unique index idx_kyc_sessions_idempotency. Those were reserved
        // for task 8.5 before the shape of the task was settled, and they were never
        // written to by any code.
        //
        // The rule now lives in session.idempotency_keys (V15), for a reason the session
        // table could not serve: a replay has to hand back the ORIGINAL handoff code, and
        // the session row stores that code as a HASH — because the session's copy is a
        // LOOKUP, and a lookup does not need the value back. A replay buffer does need
        // the value, so it needs a separate row with the code ENCRYPTED. That is V15's
        // table, and its unique constraint on (client_id, idempotency_key) is the mutex.
        //
        // V16 removes the reserved column and its index, so that there is ONE mechanism
        // for this rule and not two with different lifetimes.
        executeAsAppRole(
                "INSERT INTO session.idempotency_keys (client_id, idempotency_key, "
                        + "request_fingerprint, expires_at) VALUES ('" + tenants.a()
                        + "', 'key-abc', 'fp-1', now() + interval '24 hours')");

        // THE SAME TENANT, THE SAME KEY: refused. This is the mutex.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO session.idempotency_keys (client_id, idempotency_key, "
                        + "request_fingerprint, expires_at) VALUES ('" + tenants.a()
                        + "', 'key-abc', 'fp-2', now() + interval '24 hours')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint")
                        .contains("duplicate key"));

        // ANOTHER TENANT, THE SAME KEY: accepted. The key is scoped to (tenant, key), so
        // one bank's "key-abc" must not make another bank's request idempotent.
        //
        // The statement is scoped to tenant B explicitly, because the forced RLS policy
        // refuses a row whose client_id is somebody else's — which is the platform
        // working correctly, not a failure to work around.
        executeAsAppRoleAsTenant(
                "INSERT INTO session.idempotency_keys (client_id, idempotency_key, "
                        + "request_fingerprint, expires_at) VALUES ('" + tenants.b()
                        + "', 'key-abc', 'fp-3', now() + interval '24 hours')",
                tenants.b());
    }

    @Test
    @DisplayName("a REQUIRED step cannot be DISABLED")
    void aRequiredStepCannotBeDisabled() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A journey that can never complete is not a journey. Storing that state would mean
        // finding the contradiction by querying for it.
        //
        // A FRESH session id, so the failure is the CHECK constraint and not the position
        // constraint the seed would otherwise trip first.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO session.session_steps (client_id, session_id, step_type, position, "
                        + "required, enabled, status) VALUES ('" + tenants.a() + "', '"
                        + UUID.randomUUID() + "', 'PHONE_OTP', 0, true, false, 'PENDING')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint, not a permissions error")
                        .contains("session_steps"));
    }

    @Test
    @DisplayName("the attempt counter exists, defaults to zero, and cannot go negative")
    void theAttemptCounterExistsDefaultsToZeroAndCannotGoNegative() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // THE COUNTER IS WHAT THE RETRY BUDGET IS ENFORCED AGAINST, AND IT MUST EXIST ON
        // EVERY ROW. A session created before the migration ran would have no counter, and
        // the budget check would read NULL and let every attempt through.
        Integer defaulted = queryAsAppRole(
                "SELECT attempts FROM session.session_steps WHERE client_id = '"
                        + tenants.a() + "' LIMIT 1");
        assertThat(defaulted).isZero();

        // AND IT CANNOT GO NEGATIVE. A negative counter would satisfy every budget check
        // by a wide margin — `attempts < max` is true for -1 — so a single bad write would
        // hand the customer an unbounded number of attempts.
        assertThatThrownBy(() -> executeAsAppRole(
                "UPDATE session.session_steps SET attempts = -1 WHERE client_id = '"
                        + tenants.a() + "'"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint, not a permissions error")
                        .contains("attempts"));
    }

    @Test
    @DisplayName("a step TYPE appears at most once in a session")
    void aStepTypeAppearsAtMostOnce() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // A FRESH session id, not the seeded one: the seed already put an OCR step at
        // position 0 of its own session, so reusing that session would fail on the
        // POSITION constraint before the TYPE constraint was ever reached — and the test
        // would pass for the wrong reason.
        UUID sessionId = UUID.randomUUID();

        executeAsAppRole(
                "INSERT INTO session.session_steps (client_id, session_id, step_type, position, "
                        + "required, enabled, status) VALUES ('" + tenants.a() + "', '" + sessionId
                        + "', 'OCR', 0, true, true, 'PENDING')");

        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO session.session_steps (client_id, session_id, step_type, position, "
                        + "required, enabled, status) VALUES ('" + tenants.a() + "', '" + sessionId
                        + "', 'OCR', 1, true, true, 'PENDING')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint — two OCR steps would "
                                + "make 'the OCR step' ambiguous")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("a COMPLETED step must have a completion time")
    void aCompletedStepMustHaveACompletionTime() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // The status is the authority on whether the step is done, so the timestamps must
        // agree with it. A SUCCESS with no completed_at would make "when did this finish?"
        // unanswerable.
        //
        // A FRESH session id, so the failure is the CHECK constraint and not the position
        // constraint the seed would otherwise trip first.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO session.session_steps (client_id, session_id, step_type, position, "
                        + "required, enabled, status) VALUES ('" + tenants.a() + "', '"
                        + UUID.randomUUID() + "', 'OCR', 0, true, true, 'SUCCESS')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the CHECK constraint")
                        .contains("session_steps"));
    }

    @Test
    @DisplayName("an OTP attempt NUMBER is unique within its session and purpose")
    void anOtpAttemptNumberIsUnique() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        executeAsAppRole(
                "INSERT INTO session.otp_attempts (client_id, session_id, purpose, attempt, "
                        + "success) VALUES ('" + tenants.a() + "', '" + tenants.a()
                        + "', 'PHONE', 1, false)");

        // This is what makes the retry budget enforceable by the DATABASE rather than by a
        // racy COUNT: a sixth attempt cannot be inserted when the budget is five.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO session.otp_attempts (client_id, session_id, purpose, attempt, "
                        + "success) VALUES ('" + tenants.a() + "', '" + tenants.a()
                        + "', 'PHONE', 1, true)"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint")
                        .contains("duplicate key"));
    }

    @Test
    @DisplayName("the SAME attempt number is allowed for a DIFFERENT purpose")
    void theSameAttemptNumberIsAllowedForADifferentPurpose() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // PHONE and EMAIL have SEPARATE retry budgets, so attempt 1 of each is fine.
        // If the uniqueness were on (session_id, attempt) alone this would fail — and the
        // phone's budget would be exhausted by the email's attempts.
        executeAsAppRole(
                "INSERT INTO session.otp_attempts (client_id, session_id, purpose, attempt, "
                        + "success) VALUES ('" + tenants.a() + "', '" + tenants.a()
                        + "', 'PHONE', 1, false)");
        executeAsAppRole(
                "INSERT INTO session.otp_attempts (client_id, session_id, purpose, attempt, "
                        + "success) VALUES ('" + tenants.a() + "', '" + tenants.a()
                        + "', 'EMAIL', 1, false)");
    }

    @Test
    @DisplayName("a national ID's CANONICAL row is unique per tenant — and a duplicate is FLAGGED, not refused")
    void aNationalIdIsUniquePerTenant() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        executeAsAppRole(
                "INSERT INTO session.national_id_index (client_id, national_id_hash) VALUES ('"
                        + tenants.a() + "', 'nid-hash-1')");

        // A SECOND UNFLAGGED ROW FOR THE SAME IDENTITY IS REFUSED.
        //
        // This is V18's partial unique index — the one that constrains the CANONICAL
        // rows. It is what makes "one canonical row per (tenant, identity)" a fact about
        // the DATABASE rather than a fact about the application's discipline: two
        // concurrent submissions of the same identity cannot both write a canonical row.
        assertThatThrownBy(() -> executeAsAppRole(
                "INSERT INTO session.national_id_index (client_id, national_id_hash) VALUES ('"
                        + tenants.a() + "', 'nid-hash-1')"))
                .isInstanceOf(SQLException.class)
                .satisfies(e -> assertThat(e.getMessage())
                        .as("the failure must be the UNIQUE constraint")
                        .contains("duplicate key"));

        // BUT A FLAGGED DUPLICATE IS ACCEPTED.
        //
        // THIS IS THE R17 BEHAVIOUR, AT THE SCHEMA LEVEL. The old constraint made the
        // duplicate a hard refusal of the customer's journey, and a refusal over what may
        // be a typo locks a legitimate customer out of the product. Now the duplicate is
        // a row of its own, FLAGGED, and a reviewer decides.
        executeAsAppRole(
                "INSERT INTO session.national_id_index (client_id, national_id_hash, flagged) "
                        + "VALUES ('" + tenants.a() + "', 'nid-hash-1', true)");

        // AND THE FLAGGED ROW IS A ROW OF ITS OWN.
        //
        // If the duplicate were turned away at the door, a reviewer could never learn that
        // two journeys claimed the same identity — the second was never recorded. The
        // flag is only useful if the flagged rows EXIST.
        assertThat(queryAsAppRole(
                "SELECT count(*) FROM session.national_id_index WHERE client_id = '"
                        + tenants.a() + "' AND national_id_hash = 'nid-hash-1'"))
                .as("both the canonical row and the flagged duplicate must exist")
                .isEqualTo(2);

        // The SAME person may be a customer of TWO banks — each bank's index is its own
        // business, so tenant B must be able to hold the same identity.
        //
        // The write has to be SCOPED TO TENANT B: the session is scoped to tenant A, and
        // the RLS policy refuses a row whose client_id is somebody else's. That refusal is
        // the platform working — so the write is made as tenant B.
        executeAsAppRoleAsTenant(
                "INSERT INTO session.national_id_index (client_id, national_id_hash) VALUES ('"
                        + tenants.b() + "', 'nid-hash-1')", tenants.b());
    }

    @Test
    @DisplayName("the idempotency record carries the RESPONSE URL — the replay returns the ORIGINAL url")
    void theIdempotencyRecordCarriesTheResponseUrl() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // The column exists, and it is NULLABLE — a record written before V17 has no
        // response url, and the replay falls back to reconstructing one from the handoff
        // code.
        assertThat(columnNames("session", "idempotency_keys"))
                .as("the response_url column must exist")
                .contains("response_url");

        executeAsAppRole(
                "INSERT INTO session.idempotency_keys (client_id, idempotency_key, "
                        + "request_fingerprint, expires_at, created_at, response_url) VALUES ('"
                        + tenants.a() + "', 'key-1', 'fp-1', now() + interval '1 hour', now(), "
                        + "'http://localhost:3000/resume/abc?token=xyz')");

        assertThat(queryAsAppRoleString(
                "SELECT response_url FROM session.idempotency_keys WHERE client_id = '"
                        + tenants.a() + "' AND idempotency_key = 'key-1'"))
                .isEqualTo("http://localhost:3000/resume/abc?token=xyz");
    }

    @Test
    @DisplayName("a national ID row can be flagged for review")
    void aNationalIdRowCanBeFlagged() throws SQLException {
        Tenants tenants = tenants();
        seed(tenants.a(), tenants.b());

        // R17: a duplicate is a FLAG for review, not an automatic block. The flag is what
        // makes the collision VISIBLE to a reviewer.
        executeAsAppRole(
                "INSERT INTO session.national_id_index (client_id, national_id_hash, flagged) "
                        + "VALUES ('" + tenants.a() + "', 'nid-flagged', true)");

        assertThat(queryAsAppRoleBoolean(
                "SELECT flagged FROM session.national_id_index WHERE client_id = '" + tenants.a()
                        + "' AND national_id_hash = 'nid-flagged'"))
                .as("the flag must be readable back")
                .isTrue();
    }

    @Test
    @DisplayName("the session's CONTACT columns carry NO plaintext")
    void theContactColumnsCarryNoPlaintext() throws SQLException {
        // There is NO plaintext column for either contact. The column names say so, so
        // nobody later adds one beside them.
        List<String> columns = columnNames("session", "kyc_sessions");

        assertThat(columns)
                .as("the phone must not have a plaintext column")
                .doesNotContain("phone")
                .doesNotContain("phone_plaintext")
                .doesNotContain("phone_number")
                .contains("phone_ciphertext")
                .contains("phone_hash");

        assertThat(columns)
                .as("the email must not have a plaintext column")
                .doesNotContain("customer_email")
                .doesNotContain("email")
                .contains("customer_email_ciphertext")
                .contains("customer_email_hash")
                .contains("customer_email_masked");
    }

    @Test
    @DisplayName("the session's EMAIL has NO 'verified' column")
    void theEmailHasNoVerifiedColumn() throws SQLException {
        // D27: the email is only deliverable to if it is VERIFIED, and the RECORD of that
        // verification is the EMAIL_OTP step's own row — not a flag on this table. A flag
        // here would be a second copy of the fact, and the two could disagree.
        List<String> columns = columnNames("session", "kyc_sessions");

        assertThat(columns)
                .as("verification is recorded by the step that verified it, not by a column here")
                .doesNotContain("customer_email_verified")
                .doesNotContain("email_verified")
                .doesNotContain("phone_verified");
    }

    @Test
    @DisplayName("the SECURITY DEFINER lookups do NOT return the credential hash")
    void theSecurityDefinerLookupsDoNotReturnTheHash() throws SQLException {
        // Each of these functions is a pre-tenant-scoped door. If it returned the hash, it
        // could be used as an ORACLE — "which hashes exist?" — and the whole point of
        // storing them hashed is that they cannot be enumerated.
        assertThat(functionReturnsColumn("session", "resolve_session_token", "session_token_hash"))
                .as("resolve_session_token must not return the token hash")
                .isFalse();
        assertThat(functionReturnsColumn("session", "resolve_handoff_code", "handoff_code_hash"))
                .as("resolve_handoff_code must not return the handoff hash")
                .isFalse();
        assertThat(functionReturnsColumn("session", "resolve_resume_token", "token_hash"))
                .as("resolve_resume_token must not return the token hash")
                .isFalse();
    }

    @Test
    @DisplayName("the SECURITY DEFINER lookups ARE callable by the app role")
    void theSecurityDefinerLookupsAreCallable() throws SQLException {
        // They have to be — otherwise the session token, the handoff code and the resume
        // token could never be resolved, because the RLS policy matches no rows before the
        // tenant is known.
        for (String function : List.of("resolve_session_token", "resolve_handoff_code",
                "resolve_resume_token")) {
            assertThat(hasFunctionPrivilege(APP_ROLE, "session." + function + "(text)"))
                    .as("ekyc_session_app must be able to EXECUTE session.%s", function)
                    .isTrue();
        }
    }

    @Test
    @DisplayName("the handoff lookup returns the EXPIRY, so an expired code is distinguishable")
    void theHandoffLookupReturnsTheExpiry() throws SQLException {
        // An EXPIRED handoff code is a code that EXISTED, and the service needs to say so —
        // which it cannot do if the function filters the expiry out, because then "expired"
        // and "unknown" become the same answer.
        assertThat(functionReturnsColumn("session", "resolve_handoff_code", "handoff_expires_at"))
                .as("the expiry must be returned so the caller can check it")
                .isTrue();
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Seeds one session with a step for a given pair of tenants, as the OWNER with the
     * tenant stated explicitly.
     *
     * <p>The owner cannot INSERT either — FORCE ROW LEVEL SECURITY applies to the owner as
     * well — so the seed has to state the tenant it is writing.
     */
    private static void seed(UUID tenantA, UUID tenantB) throws SQLException {
        CURRENT_TENANT.set(tenantA);
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            for (UUID tenant : List.of(tenantA, tenantB)) {
                statement.executeUpdate(
                        "INSERT INTO session.kyc_sessions (id, client_id, customer_reference, "
                                + "status, session_token_hash, expires_at, config_version_id) "
                                + "VALUES ('" + tenant + "', '" + tenant + "', 'REF-SEED-" + tenant
                                + "', 'IN_PROGRESS', 'seed-tok-" + tenant + "', now() + interval "
                                + "'1 hour', '" + UUID.randomUUID() + "') ON CONFLICT DO NOTHING");
                statement.executeUpdate(
                        "INSERT INTO session.session_steps (client_id, session_id, step_type, "
                                + "position, required, enabled, status) VALUES ('" + tenant + "', '"
                                + tenant + "', 'OCR', 0, true, true, 'PENDING') ON CONFLICT DO NOTHING");
            }
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void executeAsAppRole(String sql) throws SQLException {
        executeAsAppRoleAsTenant(sql, CURRENT_TENANT.get());
    }

    /**
     * Runs a statement as the app role with an EXPLICIT tenant.
     *
     * <p>Needed when a test writes a row that belongs to a tenant other than the current
     * one. The RLS policy refuses a row whose {@code client_id} is somebody else's, so the
     * write has to be scoped to the tenant it belongs to — which is the platform working
     * correctly, not a failure to work around.
     */
    private static void executeAsAppRoleAsTenant(String sql, UUID tenant) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '" + tenant + "', false)");
            statement.execute(sql);
        }
    }

    private static Integer queryAsAppRole(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getInt(1);
            }
        }
    }

    /**
     * Reads a string as the APP ROLE, with the current tenant stated.
     */
    private static String queryAsAppRoleString(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
                Statement statement = connection.createStatement()) {

            statement.execute("SELECT set_config('app.client_id', '"
                    + CURRENT_TENANT.get() + "', false)");

            try (ResultSet resultSet = statement.executeQuery(sql)) {
                resultSet.next();
                return resultSet.getString(1);
            }
        }
    }

    private static boolean queryAsAppRoleBoolean(String sql) throws SQLException {        try (Connection connection = DriverManager.getConnection(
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

    private static boolean hasFunctionPrivilege(String role, String function) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT has_function_privilege('" + role + "', '" + function
                                + "', 'EXECUTE')")) {
            resultSet.next();
            return resultSet.getBoolean(1);
        }
    }

    /**
     * Does the function's declared result include this column?
     *
     * <p>Reads {@code pg_proc.proargnames} — the OUT-parameter names. A function that
     * returns the credential hash has that name in the list; one that does not, does not.
     */
    private static boolean functionReturnsColumn(String schema, String function, String column)
            throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery(
                        "SELECT pg_get_function_result(p.oid) FROM pg_proc p "
                                + "JOIN pg_namespace n ON n.oid = p.pronamespace "
                                + "WHERE n.nspname = '" + schema + "' AND p.proname = '" + function
                                + "'")) {
            resultSet.next();
            String signature = resultSet.getString(1);
            return signature != null && signature.contains(column);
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
