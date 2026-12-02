package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The proof that task 3.4's {@link TenantJdbc} does the two things it claims to do:
 *
 * <ol>
 *   <li><strong>Qualify the schema.</strong> An unqualified {@code FROM isolation_probe} must
 *       become {@code FROM shared.isolation_probe} — every time, without the caller thinking
 *       about it.
 *   <li><strong>Refuse to run without a tenant.</strong> A query with no {@link TenantContext}
 *       must throw, not silently return zero rows.
 * </ol>
 *
 * <p><strong>WHY THE SCHEMA QUALIFICATION IS NOT A SECURITY CONTROL.</strong> The security
 * control is Postgres's grants: {@code ekyc_shared_app} has no {@code USAGE} on the
 * {@code document} schema, so a cross-schema query fails there regardless of what this class
 * does. The qualification is the <em>inner</em> wall — it makes the query explicitly correct
 * so it cannot hit the wrong schema even where the role happens to have access. A role with
 * access to two schemas could still write an unqualified query that resolves to whichever
 * schema the search path put first. That is a bug that produces wrong data rather than an
 * error, which is why it needs its own wall.
 *
 * <p><strong>WHY THE GUARD MUST THROW RATHER THAN RETURN ZERO ROWS.</strong> RLS fails
 * closed: with no {@code app.client_id} the policy matches nothing and the query returns
 * zero rows — no error, no warning. That is safe but useless, because "no tenant set" and
 * "tenant has no rows" look identical from the caller's side. A missing context is a
 * programming error, and it should say so.
 */
@Testcontainers
class TenantJdbcIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    org.testcontainers.utility.MountableFile.forClasspathResource(
                            "db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    private static final UUID TENANT_A = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");

    private static final String SHARED_APP_ROLE = "ekyc_shared_app";
    private static final String SHARED_APP_PASSWORD = "ekyc_local_dev";

    private static JdbcTemplate sharedAppJdbcTemplate;

    @BeforeAll
    static void setUp() throws SQLException {
        DataSource dataSource = new SimpleDriverDataSource(
                new org.postgresql.Driver(),
                jdbcUrl(),
                SHARED_APP_ROLE,
                SHARED_APP_PASSWORD);
        sharedAppJdbcTemplate = new JdbcTemplate(dataSource);

        // Migrate the shared schema as the OWNER, then seed as the owner with the tenant
        // stated explicitly — FORCE ROW LEVEL SECURITY applies to the owner too.
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of("shared", "ekyc_shared_owner"));
        properties.setOwnerPasswords(java.util.Map.of("shared", "ekyc_local_dev"));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);
        new FlywayFactory()
                .buildTestFixtureFlyway(ownerDataSources.get("shared"), "shared")
                .migrate();

        try (Connection connection = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute("SET row_security = off");
            statement.execute("INSERT INTO shared.isolation_probe (tenant_id, label) VALUES ('"
                    + TENANT_A + "', 'a-one')");
        }
    }

    @AfterEach
    void clearContext() {
        TenantContext.clear();
    }

    // -------------------------------------------------------------------------
    //  The qualification
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("an unqualified table name is qualified with the instance's schema")
    void unqualifiedTableNameIsQualified() {
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        assertThat(jdbc.qualify("SELECT * FROM isolation_probe"))
                .isEqualTo("SELECT * FROM shared.isolation_probe");
    }

    @Test
    @DisplayName("an already-qualified table name is left alone")
    void alreadyQualifiedTableNameIsLeftAlone() {
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        assertThat(jdbc.qualify("SELECT * FROM client.clients"))
                .as("an already-qualified reference must not become shared.client.clients")
                .isEqualTo("SELECT * FROM client.clients");
    }

    @Test
    @DisplayName("every table reference in a multi-table query is qualified")
    void everyTableReferenceIsQualified() {
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        assertThat(jdbc.qualify(
                "SELECT a.id FROM isolation_probe a JOIN other_table b ON b.id = a.id "
                        + "INSERT INTO isolation_probe (tenant_id) VALUES ('x') "
                        + "UPDATE isolation_probe SET label = 'y'"))
                .isEqualTo(
                        "SELECT a.id FROM shared.isolation_probe a JOIN shared.other_table b "
                                + "ON b.id = a.id INSERT INTO shared.isolation_probe (tenant_id) "
                                + "VALUES ('x') UPDATE shared.isolation_probe SET label = 'y'");
    }

    @Test
    @DisplayName("column names, aliases and functions are NOT mangled")
    void columnNamesAndFunctionsAreNotMangled() {
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        String qualified = jdbc.qualify(
                "SELECT count(*) AS total, update_label FROM isolation_probe "
                        + "WHERE lower(label) = 'a-one'");

        assertThat(qualified)
                .as("only the table reference after FROM/JOIN/INTO/UPDATE is qualified — a "
                        + "column that happens to be named like a table must survive")
                .contains("shared.isolation_probe")
                .contains("count(*)")
                .contains("lower(label)");
        assertThat(qualified).doesNotContain("shared.total");
        assertThat(qualified).doesNotContain("shared.lower");
    }

    // -------------------------------------------------------------------------
    //  The unset-context guard
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a query with no TenantContext throws instead of returning zero rows")
    void queryWithoutTenantContextThrows() {
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        assertThatThrownBy(() -> jdbc.queryList("SELECT label FROM isolation_probe", LABEL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No TenantContext is set");
    }

    @Test
    @DisplayName("an update with no TenantContext throws too")
    void updateWithoutTenantContextThrows() {
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        assertThatThrownBy(() -> jdbc.update(
                "UPDATE isolation_probe SET label = 'x' WHERE tenant_id = ?", TENANT_A))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No TenantContext is set");
    }

    @Test
    @DisplayName("a query with a TenantContext but NO transaction throws")
    void queryWithoutTransactionThrows() {
        TenantContext.set(TENANT_A, Environment.SANDBOX);
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        assertThat(TransactionSynchronizationManager.isActualTransactionActive())
                .as("this test must run with no transaction active — that is the state the "
                        + "guard exists for")
                .isFalse();

        assertThatThrownBy(() -> jdbc.queryList("SELECT label FROM isolation_probe", LABEL))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No transaction is active");
    }

    // -------------------------------------------------------------------------
    //  The query actually runs
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a query through TenantJdbc reaches the tenant's rows")
    void queryThroughTenantJdbcSeesTheTenantsRows() {
        TenantContext.set(TENANT_A, Environment.SANDBOX);
        TenantJdbc jdbc = new TenantJdbc(sharedAppJdbcTemplate, "shared");

        List<String> labels = inTransaction(jdbc, "SELECT label FROM isolation_probe ORDER BY label");

        assertThat(labels)
                .as("the qualified query must find the tenant's own row")
                .containsExactly("a-one");
    }

    @Test
    @DisplayName("the query is schema-scoped: the same unqualified SQL hits a different table "
            + "under a different schema binding")
    void theSameSqlHitsADifferentTableUnderADifferentSchema() {
        TenantContext.set(TENANT_A, Environment.SANDBOX);

        // A SECOND table with the same name in another schema. If the qualification were
        // dropped, the unqualified query would resolve to whichever schema the search path
        // put first — and would silently return the WRONG table's data.
        withOwnerStatement(statement -> {
            statement.execute("CREATE TABLE IF NOT EXISTS client.isolation_probe "
                    + "(id uuid PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id uuid NOT NULL, "
                    + "label text NOT NULL, created_at timestamptz NOT NULL DEFAULT now())");
            statement.execute("INSERT INTO client.isolation_probe (tenant_id, label) VALUES ('"
                    + TENANT_A + "', 'CLIENT-SCHEMA-ROW')");
        });

        TenantJdbc shared = new TenantJdbc(sharedAppJdbcTemplate, "shared");
        List<String> sharedLabels =
                inTransaction(shared, "SELECT label FROM isolation_probe ORDER BY label");
        assertThat(sharedLabels).containsExactly("a-one");

        // The SAME unqualified SQL, bound to the client schema, must hit the OTHER table.
        // The point of the test is the QUALIFICATION, not the grant, so this uses a
        // datasource that can reach both.
        JdbcTemplate clientTemplate = new JdbcTemplate(new SimpleDriverDataSource(
                new org.postgresql.Driver(), jdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword()));
        TenantJdbc client = new TenantJdbc(clientTemplate, "client");
        List<String> clientLabels =
                inTransaction(client, "SELECT label FROM isolation_probe ORDER BY label");
        assertThat(clientLabels)
                .as("the same unqualified SQL under a different schema binding MUST hit a "
                        + "different table — this is the qualification doing its job")
                .containsExactly("CLIENT-SCHEMA-ROW");
    }

    @Test
    @DisplayName("a TenantJdbc cannot be constructed without a schema")
    void cannotBeConstructedWithoutASchema() {
        assertThatThrownBy(() -> new TenantJdbc(sharedAppJdbcTemplate, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be bound to a schema");

        assertThatThrownBy(() -> new TenantJdbc(sharedAppJdbcTemplate, "  "))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be bound to a schema");
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private static final RowMapper<String> LABEL =
            (rs, rowNum) -> rs.getString("label");

    /**
     * Runs a query through the {@link TenantJdbc} inside a real transaction, with the tenant
     * applied to the session the way the interceptor does it.
     *
     * <p>The transaction is opened on the template's own connection, and the
     * {@code set_config} is applied <em>inside</em> it — the same order the interceptor
     * uses, because that order is what trap #3 is about. The {@code is_local=true} means the
     * setting is discarded when the transaction ends, so the pooled connection never carries
     * the tenant away.
     */
    private List<String> inTransaction(TenantJdbc jdbc, String sql) {
        JdbcTemplate template = jdbc.raw();
        DataSource dataSource = template.getDataSource();

        org.springframework.jdbc.datasource.DataSourceTransactionManager txManager =
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
        org.springframework.transaction.support.TransactionTemplate txTemplate =
                new org.springframework.transaction.support.TransactionTemplate(txManager);

        return txTemplate.execute(status -> {
            // The tenant reaches Postgres INSIDE the transaction — this is the interceptor's
            // mechanism, reproduced here so the query has a tenant to run under.
            //
            // queryForObject, not update: set_config is a SELECT, and update() rejects a
            // statement that returns a result.
            template.queryForObject("SELECT set_config('app.client_id', ?, true)", String.class,
                    TENANT_A.toString());
            return jdbc.queryList(sql, LABEL);
        });
    }

    private static void withOwnerStatement(ThrowingConsumer<Statement> work) {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            work.accept(statement);
        } catch (SQLException e) {
            throw new IllegalStateException("owner statement failed", e);
        }
    }

    /**
     * A consumer that may throw a {@link SQLException}.
     */
    @FunctionalInterface
    private interface ThrowingConsumer<T> {
        void accept(T value) throws SQLException;
    }

    private static String jdbcUrl() {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
    }
}
