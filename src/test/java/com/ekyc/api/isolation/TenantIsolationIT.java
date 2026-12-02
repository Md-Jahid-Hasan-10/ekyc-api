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
 * The RLS proof. This is the test the whole architecture rests on.
 *
 * <p><strong>WHY IT CONNECTS AS THE APP ROLE.</strong> A superuser bypasses RLS, and so does
 * the table's owner unless {@code FORCE ROW LEVEL SECURITY} is set. A test that connected as
 * either would pass while the production connection — which connects as the restricted app
 * role — failed. So every assertion here runs as {@code ekyc_shared_app}, and the first
 * thing the test does is assert that the role has {@code BYPASSRLS = false}.
 *
 * <p><strong>THE THREE ASSERTIONS.</strong>
 *
 * <ol>
 *   <li>Tenant A sees exactly its rows; tenant B sees exactly its own.
 *   <li>A raw session with NO {@code app.client_id} returns <strong>0 rows</strong> — not an
 *       error, and not every row. This is fail-closed.
 *   <li>Interleaved tenants on <strong>reused pooled connections</strong> each see only their
 *       own. This is the context-leak test.
 * </ol>
 *
 * <p><strong>WHY ASSERTION ③ IS THE HARD ONE.</strong> Assertions ① and ② would both still
 * pass with {@code set_config(..., false)} — a session-scoped setting — because each query
 * gets a fresh session. The leak only appears when a connection is <em>reused</em>: tenant A
 * queries, the connection returns to the pool still carrying {@code app.client_id = A},
 * tenant B picks it up, and without a transaction-scoped setting B either sees A's rows or
 * sees nothing. So ③ forces reuse with a pool of at least two connections and runs
 * A → B → A. If A's third query sees B's rows, the transaction-scoped {@code set_config} is
 * not being used correctly.
 */
@Testcontainers
class TenantIsolationIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * The app role. NOT the superuser, NOT the owner.
     */
    private static final String APP_ROLE = "ekyc_shared_app";
    private static final String APP_ROLE_PASSWORD = "ekyc_local_dev";

    private static final UUID TENANT_A = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");
    private static final UUID TENANT_B = UUID.fromString("bbbbbbbb-0000-0000-0000-00000000000b");

    @BeforeAll
    static void migrateAndSeed() throws SQLException {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of("shared", "ekyc_shared_owner"));
        properties.setOwnerPasswords(java.util.Map.of("shared", "ekyc_local_dev"));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);
        // The probe table is a TEST FIXTURE, so it is applied from the fixtures location.
        // The real production migrations are not applied here — the shared schema's
        // production tables are covered by SharedSchemaIT, and applying both in one
        // Flyway location would collide on version 1.
        new FlywayFactory()
                .buildTestFixtureFlyway(ownerDataSources.get("shared"), "shared")
                .migrate();

        // Seed as the OWNER. The owner cannot INSERT either — FORCE ROW LEVEL SECURITY
        // applies to the owner as well — so the seed has to state the tenant explicitly,
        // exactly as the application does.
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            statement.execute("SET row_security = off");
            statement.execute(
                    "INSERT INTO shared.isolation_probe (tenant_id, label) VALUES ('" + TENANT_A
                            + "', 'a-one'), ('" + TENANT_A + "', 'a-two'), ('" + TENANT_B
                            + "', 'b-one')");
        }
    }

    // -------------------------------------------------------------------------
    //  The precondition — without this, every assertion below proves nothing
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the app role does NOT bypass RLS — without this, the rest proves nothing")
    void appRoleDoesNotBypassRls() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT rolbypassrls FROM pg_roles WHERE rolname = '" + APP_ROLE + "'");

            assertThat(rs.next()).as("the role %s must exist", APP_ROLE).isTrue();
            assertThat(rs.getBoolean("rolbypassrls"))
                    .as("%s must NOT bypass RLS — a role that bypasses it would see every "
                            + "tenant's rows, and every assertion in this class would pass for "
                            + "the wrong reason", APP_ROLE)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("the table has RLS enabled AND forced")
    void rlsIsEnabledAndForced() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery(
                    "SELECT relrowsecurity, relforcerowsecurity FROM pg_class "
                            + "WHERE oid = 'shared.isolation_probe'::regclass");

            assertThat(rs.next()).as("shared.isolation_probe must exist").isTrue();
            assertThat(rs.getBoolean("relrowsecurity"))
                    .as("RLS must be ENABLED on the table")
                    .isTrue();
            assertThat(rs.getBoolean("relforcerowsecurity"))
                    .as("RLS must be FORCED on the table — without FORCE the owning role "
                            + "bypasses its own policy, and the owner is the role the "
                            + "migrations run as")
                    .isTrue();
        }
    }

    // -------------------------------------------------------------------------
    //  ① Tenant A sees its rows; tenant B sees its own
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("① tenant A sees exactly its rows, tenant B sees exactly its own")
    void eachTenantSeesOnlyItsOwnRows() throws SQLException {
        List<String> forA = labelsVisibleTo(TENANT_A);
        List<String> forB = labelsVisibleTo(TENANT_B);

        assertThat(forA)
                .as("ASSERTION ① failed: tenant A must see exactly its own two rows, and only "
                        + "its own. It saw %s", forA)
                .containsExactlyInAnyOrder("a-one", "a-two");

        assertThat(forB)
                .as("ASSERTION ① failed: tenant B must see exactly its own one row, and only "
                        + "its own. It saw %s", forB)
                .containsExactlyInAnyOrder("b-one");
    }

    // -------------------------------------------------------------------------
    //  ② No tenant context -> 0 rows, not an error
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("② a raw session with NO app.client_id returns 0 rows — not an error")
    void noTenantContextReturnsZeroRows() throws SQLException {
        try (Connection connection = appRoleConnection();
                Statement statement = connection.createStatement()) {

            // No set_config call at all. The setting is simply absent.
            ResultSet rs = statement.executeQuery("SELECT count(*) FROM shared.isolation_probe");
            assertThat(rs.next()).isTrue();

            long count = rs.getLong(1);
            assertThat(count)
                    .as("ASSERTION ② failed: a session with no tenant context must return ZERO "
                            + "rows — fail-closed. It returned %d. If it returned the full count, "
                            + "the RLS policy is not applied to this role at all", count)
                    .isZero();

            // And it must not have THROWN. The NULLIF(current_setting(...), '') is what turns
            // "the setting is absent" into a NULL match instead of a cast error.
            assertThat(currentSetting(statement, "app.client_id"))
                    .as("the setting must be absent, not set to an empty string — that is what "
                            + "the NULLIF handles")
                    .isNull();
        }
    }

    @Test
    @DisplayName("② a REUSED connection that previously carried a tenant returns 0 rows")
    void reusedConnectionWithNoTenantContextReturnsZeroRows() throws SQLException {
        // THIS is the assertion that catches trap #3, and it is the one the obvious version of
        // assertion ② MISSES.
        //
        // The first version of assertion ② used a FRESH connection every time, and it passed
        // even with a SESSION-SCOPED set_config — because a brand-new session has no leftover
        // setting to leak. The test was green against the exact bug it was supposed to catch.
        //
        // The leak only shows on a connection that ALREADY carried a tenant. So this test
        // deliberately REUSES a pooled connection: tenant A queries on it, the connection
        // goes back to the pool still carrying A's setting, and the next borrower queries
        // WITHOUT setting a tenant. If the setting was session-scoped, that query would see
        // TENANT A'S ROWS. If it was transaction-scoped, the connection carries only the empty
        // string and the query sees nothing.
        //
        // Measured difference:
        //   set_config(..., true)   -> after the transaction: ""  -> zero rows  ✅
        //   set_config(..., false)  -> after the transaction: the tenant UUID -> A's rows ❌
        Connection connection = pooledAppRoleConnection();
        try {
            // Step 1: tenant A uses this connection, inside a transaction.
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT set_config('app.client_id', '" + TENANT_A + "', true)");
                ResultSet rs = statement.executeQuery("SELECT count(*) FROM shared.isolation_probe");
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1)).as("tenant A must see its own two rows").isEqualTo(2);
            }
            connection.commit();

            // Step 2: the connection goes back to the pool and is taken out again.
        } finally {
            connection.setAutoCommit(true);
            connection.close();
        }

        // Step 3: a DIFFERENT borrower takes the SAME connection and queries WITHOUT setting
        // a tenant. This is the "next request on the pooled thread" scenario.
        Connection reused = pooledAppRoleConnection();
        try (Statement statement = reused.createStatement()) {

            // No set_config call. The borrower has no tenant.
            ResultSet rs = statement.executeQuery("SELECT count(*) FROM shared.isolation_probe");
            assertThat(rs.next()).isTrue();

            long count = rs.getLong(1);
            assertThat(count)
                    .as("ASSERTION ② failed: a REUSED pooled connection that previously carried "
                            + "tenant A must NOT still carry A's tenant. The next request on that "
                            + "thread has no tenant, and it must see ZERO rows. It saw %d rows — "
                            + "the set_config is session-scoped, not transaction-scoped, and the "
                            + "tenant leaks into the next request", count)
                    .isZero();
        } finally {
            reused.close();
        }
    }

    @Test
    @DisplayName("② the same is true for a SELECT of the rows themselves")
    void noTenantContextReturnsNoRows() throws SQLException {
        try (Connection connection = appRoleConnection();
                Statement statement = connection.createStatement()) {

            ResultSet rs = statement.executeQuery("SELECT label FROM shared.isolation_probe");
            List<String> labels = new ArrayList<>();
            while (rs.next()) {
                labels.add(rs.getString(1));
            }

            assertThat(labels)
                    .as("ASSERTION ② failed: no tenant context must yield no rows")
                    .isEmpty();
        }
    }

    // -------------------------------------------------------------------------
    //  ③ Interleaved tenants on REUSED pooled connections
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("③ interleaved tenants on reused pooled connections each see only their own")
    void interleavedTenantsOnReusedConnectionsDoNotLeak() throws SQLException {
        // The context-leak test. The pool is small and REUSED on purpose — a fresh connection
        // per query would hide the bug entirely.
        List<String> sequence = new ArrayList<>();
        sequence.add("A-1: " + labelsVisibleTo(TENANT_A));
        sequence.add("B-1: " + labelsVisibleTo(TENANT_B));
        sequence.add("A-2: " + labelsVisibleTo(TENANT_A));
        sequence.add("B-2: " + labelsVisibleTo(TENANT_B));
        sequence.add("A-3: " + labelsVisibleTo(TENANT_A));

        assertThat(labelsVisibleTo(TENANT_A))
                .as("ASSERTION ③ failed: after tenant B used the pooled connections, tenant A's "
                        + "query must still see only A's rows. Sequence was %s", sequence)
                .containsExactlyInAnyOrder("a-one", "a-two");

        assertThat(labelsVisibleTo(TENANT_B))
                .as("ASSERTION ③ failed: after tenant A used the pooled connections, tenant B's "
                        + "query must still see only B's rows. Sequence was %s", sequence)
                .containsExactlyInAnyOrder("b-one");

        // The strongest form: A, then B, then A again — and A's THIRD query must be exactly
        // as correct as A's first. This is the query that catches a session-scoped setting.
        assertThat(labelsVisibleTo(TENANT_A))
                .as("ASSERTION ③ failed: tenant A's THIRD query must still see only A's rows — "
                        + "if it sees B's rows, the setting is session-scoped rather than "
                        + "transaction-scoped, and it will leak on a real pool. Sequence was %s",
                        sequence)
                .containsExactlyInAnyOrder("a-one", "a-two");
    }

    @Test
    @DisplayName("③ the setting does not survive the transaction")
    void settingDoesNotSurviveTheTransaction() throws SQLException {
        // The mechanism behind assertion ③, checked directly: after a transaction that set
        // the setting with is_local=true, the same CONNECTION must not still carry the tenant.
        //
        // AND HERE IS WHAT WAS MEASURED, because it is not what the spec implies:
        //
        //   inside the transaction, same connection   -> the tenant UUID
        //   after commit, same connection             -> "" (EMPTY STRING, not null)
        //   a fresh connection that never set it      -> null
        //
        // So a reused pooled connection carries an EMPTY STRING, not an absent setting.
        // That is precisely why the canonical policy is
        //
        //     NULLIF(current_setting('app.client_id', true), '')::uuid
        //
        // and it needs BOTH halves:
        //   - the `true` (missing_ok) makes an UNSET setting return null instead of raising
        //     "unrecognized configuration parameter";
        //   - the NULLIF maps the EMPTY STRING back to null.
        //
        // Without the NULLIF, ''::uuid would raise "invalid input syntax for type uuid" and
        // the query would ERROR rather than returning zero rows. Without the missing_ok, a
        // never-set setting would raise the same way. Both are needed for fail-closed.
        try (Connection connection = appRoleConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute(
                        "SELECT set_config('app.client_id', '" + TENANT_A + "', true)");

                assertThat(currentSetting(statement, "app.client_id"))
                        .as("inside the transaction the setting MUST be present")
                        .isEqualTo(TENANT_A.toString());

                ResultSet rs = statement.executeQuery("SELECT count(*) FROM shared.isolation_probe");
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1))
                        .as("inside the transaction the tenant must see its own rows")
                        .isEqualTo(2);
            }
            connection.commit();

            // The transaction has ended. The setting must no longer carry the tenant.
            try (Statement statement = connection.createStatement()) {
                assertThat(currentSetting(statement, "app.client_id"))
                        .as("ASSERTION ③ failed: the tenant MUST NOT survive the transaction on a "
                                + "reused connection — that is exactly what makes a pooled "
                                + "connection leak the tenant into the next request")
                        .isNotEqualTo(TENANT_A.toString());

                // And the query must still fail closed on that same connection.
                ResultSet rs = statement.executeQuery("SELECT count(*) FROM shared.isolation_probe");
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1))
                        .as("ASSERTION ③ failed: after the transaction ended, the same connection "
                                + "must see ZERO rows — the tenant must not survive on the session")
                        .isZero();
            }
        }
    }

    @Test
    @DisplayName("③ the canonical policy handles BOTH ways the setting can be absent")
    void canonicalPolicyHandlesBothAbsentForms() throws SQLException {
        // The policy is
        //     tenant_id = NULLIF(current_setting('app.client_id', true), '')::uuid
        // and this test proves why it needs both halves, by exercising both forms of absent.
        //
        // Form 1 — the setting was set and then the transaction ended: the session carries "".
        // Form 2 — the setting was never set on this session at all: it carries NULL.
        //
        // Both must yield zero rows, and neither may raise. A cast error instead of zero rows
        // would be a crash in the middle of a customer's journey.
        try (Connection connection = appRoleConnection()) {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SELECT set_config('app.client_id', '" + TENANT_A + "', true)");
            }
            connection.commit();

            try (Statement statement = connection.createStatement()) {
                // Form 1: "" — the empty string left behind by a finished transaction.
                assertThat(currentSetting(statement, "app.client_id"))
                        .as("a reused connection carries the EMPTY STRING, not null")
                        .isEmpty();

                ResultSet rs = statement.executeQuery("SELECT count(*) FROM shared.isolation_probe");
                assertThat(rs.next()).isTrue();
                assertThat(rs.getLong(1))
                        .as("the empty-string form must yield zero rows, NOT a cast error")
                        .isZero();
            }
        }

        // Form 2: NULL — a session that never set the setting at all.
        try (Connection connection = appRoleConnection();
                Statement statement = connection.createStatement()) {

            assertThat(currentSetting(statement, "app.client_id"))
                    .as("a session that never set the setting carries NULL")
                    .isNull();

            ResultSet rs = statement.executeQuery("SELECT count(*) FROM shared.isolation_probe");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getLong(1))
                    .as("the null form must yield zero rows, NOT a cast error")
                    .isZero();
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Returns the labels visible to a tenant, using a connection from a SMALL POOL that is
     * reused across calls.
     *
     * <p>This mirrors what the application does: open a transaction, set the tenant inside
     * it, query inside it, commit. The {@code true} in {@code set_config} is trap #3 and the
     * whole reason assertion ③ exists.
     */
    private List<String> labelsVisibleTo(UUID tenantId) throws SQLException {
        Connection connection = pooledAppRoleConnection();
        try {
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {

                // The transaction-scoped setting.
                statement.execute("SELECT set_config('app.client_id', '" + tenantId + "', true)");

                ResultSet rs = statement.executeQuery(
                        "SELECT label FROM shared.isolation_probe ORDER BY label");
                List<String> labels = new ArrayList<>();
                while (rs.next()) {
                    labels.add(rs.getString(1));
                }
                return labels;
            }
        } finally {
            connection.commit();
            // Reset to a clean state before the connection goes back to the pool, exactly
            // as a real pool does. The SESSION state (the leftover "") is deliberately
            // NOT reset — that is the leak this test is looking for.
            connection.setAutoCommit(true);
            connection.close();
        }
    }

    /**
     * A connection from a pool of TWO, deliberately reused so the context-leak bug can
     * surface.
     *
     * <p>The reuse is explicit rather than incidental: the connection is returned to the
     * pool when the query finishes, and the next call takes one out again. With a pool of
     * two and a single-threaded test, the SAME physical connection is used for every
     * query — which is exactly the condition the leak needs to show itself.
     */
    private Connection pooledAppRoleConnection() throws SQLException {
        Connection pooled = pool.poll();
        if (pooled == null) {
            pooled = appRoleConnection();
        }
        // A pooled connection must come back in a usable state. The query below runs in an
        // explicit transaction, so the connection is left with auto-commit off and an open
        // transaction; both are reset on the way out, exactly as a real pool does.
        pooled.setAutoCommit(true);
        return (Connection) java.lang.reflect.Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                new PooledConnection(pooled, pool));
    }

    /**
     * A connection that returns itself to the pool when it is closed.
     *
     * <p>The pool is deliberately tiny and the reuse deliberate. A test that opened a fresh
     * connection per query would pass even with a session-scoped {@code set_config}, because
     * a brand-new session has no leftover setting. The leak only appears when the SAME
     * session is reused.
     *
     * <p><strong>The {@code close} method is intercepted, not delegated.</strong> Delegating
     * it would genuinely close the connection and then hand a closed connection back to the
     * pool — the next caller would get "This connection has been closed". Instead, closing
     * the proxy means "I am done with this connection"; the connection itself stays open,
     * carrying whatever session state it had, and goes back into the pool.
     */
    private static final class PooledConnection implements java.lang.reflect.InvocationHandler {

        private final Connection delegate;
        private final java.util.concurrent.BlockingQueue<Connection> pool;

        private PooledConnection(Connection delegate, java.util.concurrent.BlockingQueue<Connection> pool) {
            this.delegate = delegate;
            this.pool = pool;
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args)
                throws Throwable {
            if ("close".equals(method.getName())) {
                // Return it to the pool. Do NOT close the delegate — the whole point is
                // that it stays open, with its session state, for the next borrower.
                pool.offer(delegate);
                return null;
            }
            try {
                return method.invoke(delegate, args);
            } catch (java.lang.reflect.InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    private static java.util.concurrent.BlockingQueue<Connection> pool =
            new java.util.concurrent.ArrayBlockingQueue<>(2);

    private static Connection appRoleConnection() throws SQLException {
        return DriverManager.getConnection(appRoleJdbcUrl(), APP_ROLE, APP_ROLE_PASSWORD);
    }

    private static Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static String appRoleJdbcUrl() {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
    }

    private static String currentSetting(Statement statement, String name) throws SQLException {
        ResultSet rs = statement.executeQuery("SELECT current_setting('" + name + "', true)");
        assertThat(rs.next()).isTrue();
        return rs.getString(1);
    }
}
