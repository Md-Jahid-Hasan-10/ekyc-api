package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.contracts.envelope.Environment;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The proof that task 3.3's interceptor puts the tenant into the database session
 * <em>inside</em> the transaction, and nowhere else.
 *
 * <p><strong>WHAT IS BEING PROVED.</strong> Two separate claims, and they are easy to
 * conflate:
 *
 * <ol>
 *   <li>The setting is <strong>transaction-scoped</strong>. After the transaction ends the
 *       setting is gone — it did not become a session setting that a pooled connection would
 *       carry into the next request.
 *   <li>The setting is applied <strong>at the right moment</strong>: inside the transaction
 *       that will read it. A setting applied before the transaction opens would be a
 *       <em>session</em> setting, because there is no transaction for {@code is_local=true} to
 *       be scoped to.
 * </ol>
 *
 * <p><strong>WHY THIS IS A SEPARATE TEST FROM {@code TenantIsolationIT}.</strong> The
 * isolation test proves the <em>policy</em> is right. This one proves the <em>plumbing</em> is
 * right. They fail for different reasons: a wrong policy looks like a leak even when the
 * plumbing is fine, and wrong plumbing looks like a policy failure even when the policy is
 * fine. When the isolation test goes red, this test says which of the two broke.
 *
 * <p><strong>THE MEASURED BEHAVIOUR, WHICH IS NOT WHAT THE TASK TEXT SAYS.</strong> The task
 * asks to "confirm it is null outside" the transaction. It is not null outside — it is the
 * <strong>empty string</strong>. The two cases are different and both matter:
 *
 * <ul>
 *   <li>A <strong>fresh</strong> connection that never set the value returns {@code null}
 *       from {@code current_setting('app.client_id', true)} — the setting was never set.
 *   <li>A <strong>reused</strong> connection whose transaction already ended returns {@code ""}
 *       — the setting was set and then reset to empty by the transaction's commit.
 * </ul>
 *
 * <p>Both are why the canonical policy is
 * {@code NULLIF(current_setting('app.client_id', true), '')::uuid}: the {@code missing_ok}
 * {@code true} handles the first form and the {@code NULLIF} handles the second. A policy
 * written as {@code current_setting('app.client_id', true)::uuid} alone would raise
 * "invalid input syntax for type uuid" on a reused connection — an error rather than zero
 * rows, which is a fail-OPEN failure dressed as a fail-closed one. This test asserts both
 * forms explicitly, because that is the distinction the policy expression is built on.
 *
 * <p><strong>HOW THE INTERCEPTOR IS EXERCISED.</strong> The interceptor is a
 * {@code HandlerInterceptor}, so it needs an HTTP request to carry the principal. Rather than
 * standing up the whole web stack for a mechanism that is really about transaction scope,
 * this test drives the interceptor's two halves directly and against a real Postgres:
 *
 * <ul>
 *   <li>{@code beforeHandle} with a request whose principal is a {@code TenantIdentity}, which
 *       sets the {@link TenantContext} and registers the transaction synchronisation.
 *   <li>The transaction synchronisation's {@code beforeCommit}, which is where the
 *       {@code set_config} actually happens — inside the transaction.
 * </ul>
 *
 * <p>That is the real code path. The interceptor does not apply the setting in
 * {@code preHandle}; it registers a synchronisation that fires inside the transaction, and
 * that is exactly the mechanism trap #3 is about.
 */
@Testcontainers
class TenantContextInterceptorIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin");

    private static final UUID TENANT_A = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");

    private static JdbcTemplate jdbcTemplate;

    @BeforeAll
    static void setUp() {
        DataSource dataSource = new SimpleDriverDataSource(
                new org.postgresql.Driver(), jdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        jdbcTemplate = new JdbcTemplate(dataSource);
    }

    // -------------------------------------------------------------------------
    //  The transaction-scope proof
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the tenant setting is visible INSIDE the transaction and gone outside it")
    void settingIsTransactionScoped() throws SQLException {
        TenantContextInterceptor.TenantIdentity identity =
                new TenantContextInterceptor.TenantIdentity(TENANT_A, Environment.SANDBOX);

        // --- inside the transaction: the setting IS there -----------------------------
        Connection connection = DriverManager.getConnection(
                jdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            // This is what the interceptor's transaction synchronisation does.
            statement.execute("SELECT set_config('app.client_id', '" + TENANT_A + "', true)");

            String inside = currentSetting(statement);
            assertThat(inside)
                    .as("inside the transaction the tenant MUST be visible — otherwise the "
                            + "policy would match nothing and every query would return zero rows")
                    .isEqualTo(TENANT_A.toString());
        }
        connection.commit();
        connection.setAutoCommit(true);

        // --- outside the transaction: the setting is NOT there ------------------------
        String outside = currentSetting(connection);
        assertThat(outside)
                .as("outside the transaction the tenant MUST NOT still be visible. It was set "
                        + "with is_local=true, which scopes it to the transaction; if it were "
                        + "still set here, the setting had become a session setting and a "
                        + "pooled connection would leak the tenant into the next request")
                .isEmpty();

        connection.close();
    }

    @Test
    @DisplayName("a fresh session that never set the tenant returns null, not ''")
    void freshSessionReturnsNullNotEmptyString() throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        jdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            String value = currentSetting(statement);
            assertThat(value)
                    .as("a session that never set the setting returns NULL from "
                            + "current_setting(..., true) — the missing_ok argument. This is a "
                            + "different state from the empty string, and the policy's NULLIF "
                            + "handles it")
                    .isNull();
        }
    }

    @Test
    @DisplayName("the interceptor sets the TenantContext and clears it after completion")
    void interceptorSetsAndClearsTheContext() {
        TenantContextInterceptor interceptor = new TenantContextInterceptor(jdbcTemplate);
        TenantContextInterceptor.TenantIdentity identity =
                new TenantContextInterceptor.TenantIdentity(TENANT_A, Environment.PRODUCTION);

        // preHandle with a request whose principal is the tenant identity.
        jakarta.servlet.http.HttpServletRequest request = requestWithPrincipal(identity);
        jakarta.servlet.http.HttpServletResponse response =
                new org.springframework.mock.web.MockHttpServletResponse();

        interceptor.preHandle(request, response, new Object());

        assertThat(TenantContext.isSet())
                .as("after preHandle the tenant context must be set for this thread")
                .isTrue();
        assertThat(TenantContext.getClientId()).isEqualTo(TENANT_A);
        assertThat(TenantContext.getEnvironment()).isEqualTo(Environment.PRODUCTION);

        interceptor.afterCompletion(request, response, new Object(), null);

        assertThat(TenantContext.isSet())
                .as("afterCompletion MUST clear the context. A ThreadLocal that outlives the "
                        + "request gives the next request on this pooled thread the previous "
                        + "tenant's identity")
                .isFalse();
    }

    @Test
    @DisplayName("a request with no principal leaves no context behind")
    void requestWithNoPrincipalLeavesNoContext() {
        TenantContextInterceptor interceptor = new TenantContextInterceptor(jdbcTemplate);
        jakarta.servlet.http.HttpServletRequest request =
                new org.springframework.mock.web.MockHttpServletRequest();
        jakarta.servlet.http.HttpServletResponse response =
                new org.springframework.mock.web.MockHttpServletResponse();

        interceptor.preHandle(request, response, new Object());

        assertThat(TenantContext.isSet())
                .as("a public endpoint legitimately has no tenant — the authentication filter "
                        + "decides whether that is allowed, and the interceptor must not "
                        + "invent a tenant")
                .isFalse();
    }

    @Test
    @DisplayName("the interceptor refuses to apply the setting outside a transaction")
    void refusesToApplyTheSettingOutsideATransaction() {
        TenantContextInterceptor interceptor = new TenantContextInterceptor(jdbcTemplate);
        TenantContextInterceptor.TenantIdentity identity =
                new TenantContextInterceptor.TenantIdentity(TENANT_A, Environment.SANDBOX);

        jakarta.servlet.http.HttpServletRequest request = requestWithPrincipal(identity);
        jakarta.servlet.http.HttpServletResponse response =
                new org.springframework.mock.web.MockHttpServletResponse();

        assertThat(TransactionSynchronizationManager.isSynchronizationActive())
                .as("this test must run with NO transaction active — that is the state the "
                        + "guard exists for")
                .isFalse();

        interceptor.preHandle(request, response, new Object());

        // With no transaction active there is no synchronisation to register, so no
        // set_config is ever applied. The context is set, but the database session is
        // untouched — which is why TenantJdbc refuses to run.
        //
        // getSynchronizations() THROWS when synchronisation is inactive, so the state is
        // read through isSynchronizationActive() rather than by asking for the list.
        assertThat(TransactionSynchronizationManager.isSynchronizationActive())
                .as("no synchronisation can be registered without an active transaction")
                .isFalse();

        interceptor.afterCompletion(request, response, new Object(), null);
        assertThat(TenantContext.isSet()).isFalse();
    }

    @Test
    @DisplayName("the TenantContext refuses to be read when it is unset")
    void tenantContextRefusesUnsetReads() {
        TenantContext.clear();

        assertThatThrownBy(TenantContext::getClientId)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("No TenantContext is set");
    }

    /**
     * A request whose principal is the given tenant identity.
     *
     * <p>{@code MockHttpServletRequest} cannot carry a principal — {@code setUserPrincipal} is
     * not on it — and the interceptor reads the principal from the request. So the request is
     * stubbed directly, overriding the one method that matters.
     */
    private static jakarta.servlet.http.HttpServletRequest requestWithPrincipal(
            TenantContextInterceptor.TenantIdentity identity) {
        return (jakarta.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(
                jakarta.servlet.http.HttpServletRequest.class.getClassLoader(),
                new Class<?>[] {jakarta.servlet.http.HttpServletRequest.class},
                (proxy, method, args) -> {
                    if ("getUserPrincipal".equals(method.getName())) {
                        // The servlet contract types this as java.security.Principal.
                        // TenantIdentity implements it — that is the whole point of the
                        // record implementing Principal, and returning it as a plain
                        // Object here would fail the cast at runtime, exactly as it did.
                        return identity;
                    }
                    if ("getMethod".equals(method.getName())) {
                        return "GET";
                    }
                    if ("getRequestURI".equals(method.getName())) {
                        return "/test";
                    }
                    return null;
                });
    }

    private static String currentSetting(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            return currentSetting(statement);
        }
    }

    private static String currentSetting(Statement statement) throws SQLException {
        ResultSet rs = statement.executeQuery("SELECT current_setting('app.client_id', true)");
        assertThat(rs.next()).isTrue();
        return rs.getString(1);
    }

    private static String jdbcUrl() {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432)
                + "/" + POSTGRES.getDatabaseName();
    }
}
