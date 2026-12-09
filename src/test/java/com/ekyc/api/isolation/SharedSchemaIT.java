package com.ekyc.api.isolation;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * The contract between the API and the worker, enforced.
 *
 * <p><strong>WHY THIS TEST EXISTS.</strong> The {@code shared} schema is the one place where
 * two deployables touch the same table. The API owns the DDL; the worker writes rows into it
 * with its own hand-written SQL. Nothing in either build stops those two from drifting apart:
 * the worker's code compiles perfectly against a column set that no longer exists.
 *
 * <p>And the failure does not announce itself. The worker does not fail at startup — it fails
 * **at the first event**, with {@code column "event_id" does not exist}. The API looks healthy.
 * The worker looks healthy. The product silently loses events, and nothing in either log says
 * "the two schemas disagree".
 *
 * <p>So this test asserts the column set, the types, the keys and the grants that the worker
 * depends on. When the API's migration changes, this test goes red and the change is a
 * conversation with the worker rather than a surprise in production.
 *
 * <p><strong>WHAT ELSE IT PROVES.</strong> That both shared tables carry RLS, enabled AND
 * forced, with the canonical policy. Task 5.4's prompt omitted the RLS block; the platform's
 * own {@code init/02-rls-policies.sql} names both tables as requiring it. This test is what
 * stops the omission from becoming a table that returns every tenant's rows.
 */
@Testcontainers
class SharedSchemaIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final String WRITER_ROLE = "ekyc_shared_app";
    private static final String WRITER_PASSWORD = "ekyc_local_dev";

    private static final UUID TENANT_A = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");
    private static final UUID TENANT_B = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000b");

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of("shared", "ekyc_shared_owner"));
        properties.setOwnerPasswords(Map.of("shared", "ekyc_local_dev"));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);
        // The PRODUCTION migrations — this test exists to prove the real DDL is right,
        // because the worker writes into these tables with its own hand-written SQL.
        new FlywayFactory().schemaFlyways(ownerDataSources, properties).get("shared").migrate();
    }

    // -------------------------------------------------------------------------
    //  The column set the worker's SQL depends on
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("shared.outbox has exactly the columns the worker's SQL names")
    void outboxHasTheColumnsTheWorkerNames() throws SQLException {
        List<String> columns = columnsOf("shared", "outbox");

        assertThat(columns).containsExactlyInAnyOrder(
                "id", "event_id", "aggregate_type", "aggregate_id", "topic", "event_type",
                "payload", "correlation_id", "client_id", "environment", "created_at",
                "published_at", "attempts", "locked_until", "last_error");
    }

    @Test
    @DisplayName("the types the worker's JDBC calls expect are the types the table has")
    void outboxColumnTypesMatchTheWorkersJdbcCalls() throws SQLException {
        // The worker binds these with specific JDBC types. A type that is merely
        // "compatible-looking" is not enough — getObject(id, UUID.class) and
        // rs.getObject("payload", ...) have to work.
        assertThat(columnType("shared", "outbox", "id")).isEqualTo("uuid");
        assertThat(columnType("shared", "outbox", "event_id")).isEqualTo("uuid");
        assertThat(columnType("shared", "outbox", "aggregate_id")).isEqualTo("uuid");
        assertThat(columnType("shared", "outbox", "correlation_id")).isEqualTo("uuid");
        assertThat(columnType("shared", "outbox", "client_id")).isEqualTo("uuid");
        assertThat(columnType("shared", "outbox", "payload")).isEqualTo("jsonb");
        assertThat(columnType("shared", "outbox", "topic")).isEqualTo("text");
        assertThat(columnType("shared", "outbox", "event_type")).isEqualTo("text");
        assertThat(columnType("shared", "outbox", "aggregate_type")).isEqualTo("text");
        assertThat(columnType("shared", "outbox", "environment")).isEqualTo("text");
        assertThat(columnType("shared", "outbox", "attempts")).isEqualTo("integer");
        assertThat(columnType("shared", "outbox", "published_at")).isEqualTo("timestamp with time zone");
        assertThat(columnType("shared", "outbox", "locked_until")).isEqualTo("timestamp with time zone");
        assertThat(columnType("shared", "outbox", "created_at")).isEqualTo("timestamp with time zone");
    }

    @Test
    @DisplayName("(event_id, topic) is UNIQUE — the uniqueness IS the at-least-once safety")
    void eventIdAndTopicAreUnique() throws SQLException {
        // The worker's INSERT has no ON CONFLICT clause. The uniqueness constraint is
        // what makes a duplicate publish fail in the database rather than in
        // application code that might not exist.
        //
        // THE KEY IS PER-TOPIC, AND THAT IS NOT A LOOSENING.
        //
        // One event is published on TWO topics — its own, and `audit.event` — because
        // the audit consumer subscribes to `audit.event` and nothing else, and the
        // webhook consumer subscribes to `session.submitted` and nothing else. A
        // global UNIQUE on event_id alone rejected the second publication, and the
        // rejection landed INSIDE the customer's submission transaction: the case was
        // never created, the session never moved, and the customer got a failure on the
        // button they pressed after completing every step the bank asked for.
        //
        // So the key is (event_id, topic). The same event id on the SAME topic is still
        // rejected — which is the guarantee this test is about, and the one the worker
        // relies on. The same event id on a DIFFERENT topic is a different publication
        // of the same fact, and is allowed.
        assertThat(uniqueKeyColumns("shared", "outbox"))
                .as("(event_id, topic) MUST be UNIQUE — the worker relies on the constraint "
                        + "to reject a duplicate insert on the same topic. Without it, an "
                        + "at-least-once delivery becomes at-least-twice delivery with no error")
                .containsExactlyInAnyOrder("event_id", "topic");
    }

    @Test
    @DisplayName("event_id alone is NOT UNIQUE — one event goes to two topics")
    void eventIdAloneIsNotUnique() throws SQLException {
        // The counter-assertion, and it is the half that would otherwise go unchecked.
        //
        // If the global uniqueness were still in place alongside the per-topic one, the
        // fan-out would still fail — the new constraint would be decorative, and every
        // submission would die on a duplicate-key error while the migration's own
        // assertion said the fan-out was possible.
        assertThat(isUnique("shared", "outbox", "event_id"))
                .as("event_id MUST NOT be UNIQUE on its own — one event is published on "
                        + "two topics (its own and audit.event), and a global uniqueness "
                        + "rejects the second publication from inside the submission "
                        + "transaction")
                .isFalse();
    }

    @Test
    @DisplayName("the poller's lease columns exist and are nullable")
    void pollerLeaseColumnsExist() throws SQLException {
        // The poller filters on `published_at IS NULL`, `attempts < ?` and
        // `(locked_until IS NULL OR locked_until < now())`. All three columns must
        // exist and all three must be NULLABLE, because a fresh row has no lease
        // and no published marker.
        assertThat(isNullable("shared", "outbox", "published_at")).isTrue();
        assertThat(isNullable("shared", "outbox", "locked_until")).isTrue();
        assertThat(isNullable("shared", "outbox", "last_error")).isTrue();
    }

    @Test
    @DisplayName("shared.consumer_dedup has the primary key the worker's dedup relies on")
    void consumerDedupHasThePrimaryKeyTheWorkerReliesOn() throws SQLException {
        // The worker's decision IS the outcome of the INSERT. If the key were on
        // event_id alone, the same event delivered to two consumers would collide
        // and the second consumer would skip an event it has never seen.
        assertThat(primaryKeyColumns("shared", "consumer_dedup"))
                .as("the dedup key MUST be (consumer_name, event_id) — on event_id alone the "
                        + "second consumer to see an event would skip it; with client_id "
                        + "added, the same event id under two tenants would be processed twice")
                .containsExactlyInAnyOrder("consumer_name", "event_id");
    }

    @Test
    @DisplayName("shared.consumer_dedup has exactly the columns the worker's INSERT names")
    void consumerDedupHasTheColumnsTheWorkerNames() throws SQLException {
        assertThat(columnsOf("shared", "consumer_dedup")).containsExactlyInAnyOrder(
                "consumer_name", "event_id", "client_id", "processed_at");
    }

    // -------------------------------------------------------------------------
    //  The grants
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the worker role gets INSERT and SELECT only on shared.outbox")
    void workerRoleGetsInsertAndSelectOnlyOnOutbox() throws SQLException {
        assertThat(privilegesOf("shared", "outbox", WRITER_ROLE))
                .as("the worker WRITES outbox rows and READS them back. It must never be able "
                        + "to UPDATE (the publisher stamps published_at) or DELETE (a deleted "
                        + "outbox row is a deleted event with no trace it was ever queued)")
                .containsExactlyInAnyOrder("INSERT", "SELECT");
    }

    @Test
    @DisplayName("the worker role gets INSERT and SELECT only on shared.consumer_dedup")
    void workerRoleGetsInsertAndSelectOnlyOnConsumerDedup() throws SQLException {
        assertThat(privilegesOf("shared", "consumer_dedup", WRITER_ROLE))
                .as("DELETE on the dedup table would let a consumer erase the record of what "
                        + "it has processed and reprocess every event it has already handled")
                .containsExactlyInAnyOrder("INSERT", "SELECT");
    }

    @Test
    @DisplayName("the worker role has no DDL rights on the shared schema")
    void workerRoleHasNoDdlRights() throws SQLException {
        // A role that could CREATE in `shared` could create its own table with
        // whatever policy it liked — or with no policy at all.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT has_schema_privilege('" + WRITER_ROLE + "', 'shared', 'CREATE')");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getBoolean(1))
                    .as("the worker role must not have CREATE on the shared schema")
                    .isFalse();
        }
    }

    // -------------------------------------------------------------------------
    //  The RLS — the thing task 5.4's prompt omitted
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("both shared tables have RLS enabled AND forced")
    void bothSharedTablesHaveRlsEnabledAndForced() throws SQLException {
        assertThat(rlsState("shared", "outbox"))
                .as("shared.outbox carries client_id, so it is tenant-scoped and MUST have RLS "
                        + "enabled AND forced. init/02-rls-policies.sql names it explicitly")
                .isEqualTo(new RlsState(true, true));

        assertThat(rlsState("shared", "consumer_dedup"))
                .as("shared.consumer_dedup carries client_id, so it is tenant-scoped and MUST "
                        + "have RLS enabled AND forced")
                .isEqualTo(new RlsState(true, true));
    }

    @Test
    @DisplayName("both shared tables carry the canonical tenant_isolation policy")
    void bothSharedTablesCarryTheCanonicalPolicy() throws SQLException {
        for (String table : List.of("outbox", "consumer_dedup")) {
            String qualifier = policyQualifier("shared", table);

            // Postgres NORMALISES the expression when it stores it, so the stored text is
            // not the text that was written:
            //
            //   written:  client_id = NULLIF(current_setting('app.client_id', true), '')::uuid
            //   stored:   (client_id = (NULLIF(current_setting('app.client_id'::text,
            //             true), ''::text))::uuid)
            //
            // So the assertion is on the SEMANTIC parts — the column, the NULLIF, the
            // setting name and the missing_ok flag — and not on the exact punctuation.
            // What matters is that all four are present: drop the NULLIF and the reused-
            // connection case raises instead of matching nothing; drop the `true` and a
            // fresh session raises instead of matching nothing; drop the setting name and
            // the policy matches a setting nobody sets.
            assertThat(qualifier)
                    .as("shared.%s MUST carry the canonical policy", table)
                    .contains("client_id")
                    .contains("NULLIF")
                    .contains("current_setting('app.client_id'")
                    .contains(", true)")
                    .contains("::uuid");
        }
    }

    @Test
    @DisplayName("the worker role sees only its own tenant's outbox rows")
    void workerRoleSeesOnlyItsOwnTenantsOutboxRows() throws SQLException {
        seedOutboxRows();

        // With no tenant context: zero rows, no error. Fail-closed.
        try (Connection connection = writerConnection();
                Statement statement = connection.createStatement()) {
            assertThat(count(statement, "SELECT count(*) FROM shared.outbox"))
                    .as("no tenant context must see zero rows — fail-closed")
                    .isZero();
        }

        // With tenant A: only A's row.
        try (Connection connection = writerConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT set_config('app.client_id', '" + TENANT_A + "', true)");
                assertThat(count(statement, "SELECT count(*) FROM shared.outbox"))
                        .as("tenant A must see exactly its own outbox row")
                        .isEqualTo(tenantARowCount());
            }
            connection.commit();
        }
    }

    /**
     * How many outbox rows belong to tenant A.
     *
     * <p>Counted rather than hard-coded, because the seeding runs per test method and a
     * hard-coded 1 would make the assertion depend on the order the tests happen to run
     * in — which is exactly the kind of test that passes until it doesn't.
     */
    private long tenantARowCount() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SET row_security = off");
            ResultSet rs = statement.executeQuery(
                    "SELECT count(*) FROM shared.outbox WHERE client_id = '" + TENANT_A + "'");
            assertThat(rs.next()).isTrue();
            return rs.getLong(1);
        }
    }

    @Test
    @DisplayName("the worker role can INSERT an outbox row but cannot UPDATE one")
    void workerRoleCanInsertButNotUpdate() throws SQLException {
        UUID eventId = UUID.randomUUID();
        seedOutboxRows();

        try (Connection connection = writerConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT set_config('app.client_id', '" + TENANT_A + "', true)");

                // INSERT works.
                statement.execute("INSERT INTO shared.outbox (event_id, aggregate_type, "
                        + "aggregate_id, topic, event_type, payload, correlation_id, client_id, "
                        + "environment) VALUES ('" + eventId + "', 'application', gen_random_uuid(), "
                        + "'kyc.application.submitted', 'application.submitted', '{}'::jsonb, "
                        + "gen_random_uuid(), '" + TENANT_A + "', 'SANDBOX')");

                // UPDATE is refused by the grant, not by the policy.
                SQLException updateFailure = null;
                try {
                    statement.execute("UPDATE shared.outbox SET published_at = now() "
                            + "WHERE event_id = '" + eventId + "'");
                } catch (SQLException e) {
                    updateFailure = e;
                }
                assertThat((Object) updateFailure)
                        .as("the worker role must NOT be able to UPDATE the outbox — the "
                                + "publisher stamps published_at, and a worker that could mark a "
                                + "row published without publishing it would lose the event")
                        .isNotNull();
                assertThat(updateFailure.getMessage()).contains("permission denied");
            }
            connection.rollback();
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private record RlsState(boolean enabled, boolean forced) {
    }

    private void seedOutboxRows() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("SET row_security = off");
            statement.execute("INSERT INTO shared.outbox (event_id, aggregate_type, aggregate_id, "
                    + "topic, event_type, payload, correlation_id, client_id, environment) "
                    + "VALUES (gen_random_uuid(), 'application', gen_random_uuid(), "
                    + "'kyc.application.submitted', 'application.submitted', '{}'::jsonb, "
                    + "gen_random_uuid(), '" + TENANT_A + "', 'SANDBOX'), "
                    + "(gen_random_uuid(), 'application', gen_random_uuid(), "
                    + "'kyc.application.submitted', 'application.submitted', '{}'::jsonb, "
                    + "gen_random_uuid(), '" + TENANT_B + "', 'SANDBOX')");
        }
    }

    private long count(Statement statement, String sql) throws SQLException {
        ResultSet rs = statement.executeQuery(sql);
        assertThat(rs.next()).isTrue();
        return rs.getLong(1);
    }

    private List<String> columnsOf(String schema, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT column_name FROM information_schema.columns "
                            + "WHERE table_schema = '" + schema + "' AND table_name = '" + table
                            + "' ORDER BY column_name");
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
        }
        return columns;
    }

    private String columnType(String schema, String table, String column) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT data_type FROM information_schema.columns "
                            + "WHERE table_schema = '" + schema + "' AND table_name = '" + table
                            + "' AND column_name = '" + column + "'");
            assertThat(rs.next())
                    .as("the column %s.%s must exist — the worker's SQL names it", table, column)
                    .isTrue();
            return rs.getString(1);
        }
    }

    private boolean isUnique(String schema, String table, String column) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT count(*) FROM pg_index i "
                            + "JOIN pg_class c ON c.oid = i.indrelid "
                            + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                            + "JOIN pg_attribute a ON a.attrelid = c.oid "
                            + "WHERE n.nspname = '" + schema + "' AND c.relname = '" + table
                            + "' AND a.attname = '" + column + "' AND i.indisunique "
                            + "AND i.indnatts = 1 AND i.indkey[0] = a.attnum");
            rs.next();
            return rs.getLong(1) > 0;
        }
    }

    /**
     * The columns of the table's UNIQUE CONSTRAINTS — the PRIMARY KEY is not one of them.
     *
     * <p>The primary key is excluded deliberately: it is a different kind of key, it is
     * always unique, and including it would make every assertion about "the table's
     * uniqueness" report the surrogate id column. What this returns is the set of columns
     * the table's UNIQUE <em>constraints</em> cover, and the outbox has exactly one:
     * {@code (event_id, topic)}.
     *
     * <p>Every such constraint's columns are collected, and the result is the union — so a
     * table with two unique constraints reports both sets of columns. That is deliberate:
     * the assertion is about what the table's uniqueness IS, and a second unique constraint
     * on {@code event_id} alone would make the union contain that column too.
     *
     * @param schema the schema
     * @param table  the table
     * @return the columns the table's unique constraints cover
     */
    private List<String> uniqueKeyColumns(String schema, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT a.attname FROM pg_constraint c "
                            + "JOIN pg_class t ON t.oid = c.conrelid "
                            + "JOIN pg_namespace n ON n.oid = t.relnamespace "
                            + "JOIN pg_attribute a ON a.attrelid = t.oid "
                            + "WHERE n.nspname = '" + schema + "' AND t.relname = '" + table
                            + "' AND c.contype = 'u' AND a.attnum = ANY(c.conkey) "
                            + "ORDER BY array_position(c.conkey, a.attnum)");
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
        }
        return columns;
    }

    private boolean isNullable(String schema, String table, String column) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT is_nullable FROM information_schema.columns "
                            + "WHERE table_schema = '" + schema + "' AND table_name = '" + table
                            + "' AND column_name = '" + column + "'");
            assertThat(rs.next()).isTrue();
            return "YES".equals(rs.getString(1));
        }
    }

    private List<String> primaryKeyColumns(String schema, String table) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT a.attname FROM pg_index i "
                            + "JOIN pg_class c ON c.oid = i.indrelid "
                            + "JOIN pg_namespace n ON n.oid = c.relnamespace "
                            + "JOIN pg_attribute a ON a.attrelid = c.oid "
                            + "WHERE n.nspname = '" + schema + "' AND c.relname = '" + table
                            + "' AND i.indisprimary AND a.attnum = ANY(i.indkey) "
                            + "ORDER BY array_position(i.indkey, a.attnum)");
            while (rs.next()) {
                columns.add(rs.getString(1));
            }
        }
        return columns;
    }

    private List<String> privilegesOf(String schema, String table, String role) throws SQLException {
        List<String> privileges = new ArrayList<>();
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT privilege_type FROM information_schema.role_table_grants "
                            + "WHERE table_schema = '" + schema + "' AND table_name = '" + table
                            + "' AND grantee = '" + role + "'");
            while (rs.next()) {
                privileges.add(rs.getString(1));
            }
        }
        return privileges;
    }

    private RlsState rlsState(String schema, String table) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT relrowsecurity, relforcerowsecurity FROM pg_class "
                            + "WHERE oid = '" + schema + "." + table + "'::regclass");
            assertThat(rs.next()).isTrue();
            return new RlsState(rs.getBoolean(1), rs.getBoolean(2));
        }
    }

    private String policyQualifier(String schema, String table) throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            ResultSet rs = statement.executeQuery(
                    "SELECT qual FROM pg_policies WHERE schemaname = '" + schema
                            + "' AND tablename = '" + table + "' AND policyname = 'tenant_isolation'");
            assertThat(rs.next())
                    .as("%s.%s must carry a policy named tenant_isolation", schema, table)
                    .isTrue();
            return rs.getString(1);
        }
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static Connection writerConnection() throws SQLException {
        return DriverManager.getConnection(
                "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                        + "/" + POSTGRES.getDatabaseName(),
                WRITER_ROLE,
                WRITER_PASSWORD);
    }
}
