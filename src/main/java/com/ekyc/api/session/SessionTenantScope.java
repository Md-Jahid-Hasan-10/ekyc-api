package com.ekyc.api.session;

import com.ekyc.api.common.TenantContext;
import com.ekyc.api.common.TenantJdbc;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.contracts.envelope.Environment;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Establishes the tenant for the session module's tenant-scoped reads and writes.
 *
 * <p><strong>WHY THIS CLASS EXISTS, AND WHY IT IS NOT AN ASPECT.</strong> The same reason
 * as {@link com.ekyc.api.client.ClientTenantScope}, and the same measured symptom.
 *
 * <p>The platform's {@code @Transactional} binds to the ADMINISTRATIVE pool (decision
 * D73), while this module's queries run on the SESSION pool. Two different connections,
 * and the tenant setting lands on the wrong one. The measured failure of getting this
 * wrong is a write refused with:
 *
 * <pre>
 *   ERROR: new row violates row-level security policy for table "kyc_sessions"
 * </pre>
 *
 * <p>A read would have been SILENT — RLS fails CLOSED, so a SELECT returns zero rows and
 * looks like "no such row".
 *
 * <p><strong>SO THIS CLASS OWNS ITS TRANSACTION, BUILT FROM THE SESSION POOL.</strong> The
 * transaction manager is built from {@code sessionJdbcTemplate.getDataSource()}, so the
 * transaction and the queries share one connection BY CONSTRUCTION rather than by luck.
 * Taking the DataSource FROM THE TEMPLATE — rather than injecting it separately — removes
 * any possibility of the two diverging.
 *
 * <p><strong>WHY THE SCOPE IS A METHOD AND NOT A FIELD.</strong> The tenant differs per
 * request, and on the same thread. So the scope is opened around the work that needs it and
 * closed when the work is done.
 */
@Component
public class SessionTenantScope {

    /**
     * The SQL that applies the tenant for the current transaction only.
     *
     * <p>The third argument is {@code true} — {@code is_local}. See the class javadoc.
     */
    private static final String SET_CONFIG_SQL = "SELECT set_config(?, ?, true)";

    private final JdbcTemplate sessionJdbcTemplate;

    /**
     * The transaction, on the SESSION pool.
     *
     * <p>This is the load-bearing field. See the class javadoc.
     */
    private final TransactionOperations transactions;

    private final Environment environment;

    /**
     * The production constructor: the transaction is bound to the session pool.
     *
     * @param sessionJdbcTemplate the session template
     * @param gatewayProperties   the gateway properties, for the running environment
     */
    @org.springframework.beans.factory.annotation.Autowired
    public SessionTenantScope(
            @Qualifier("sessionJdbcTemplate")
            JdbcTemplate sessionJdbcTemplate,
            GatewayProperties gatewayProperties) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();

        // THE TRANSACTION MANAGER IS BUILT FROM THE TEMPLATE'S OWN DATASOURCE.
        //
        // Taking the DataSource from the template rather than injecting it separately is
        // deliberate: it removes any possibility of the transaction being opened on one
        // pool and the query running on another, which is the failure mode where the tenant
        // setting lands on a connection the query does not use.
        this.transactions = new TransactionTemplate(
                new DataSourceTransactionManager(sessionJdbcTemplate.getDataSource()));
    }

    /**
     * The seam a unit test uses: the scope with an INJECTED transaction template.
     *
     * <p><strong>WHY IT EXISTS, AND WHAT IT IS NOT.</strong> The production constructor
     * builds the transaction manager from the session pool, and that binding is the whole
     * point of this class. A unit test cannot exercise it, because the session pool is a
     * real Postgres and a unit test has no database.
     *
     * <p>So this constructor lets the test supply the transaction template and nothing
     * else. The template still runs the work, so the SETTING is still applied and the
     * ThreadLocal is still managed — the test asserts on real behaviour. What the test
     * replaces is the DATABASE, and only the database.
     *
     * <p><strong>IT IS PUBLIC BECAUSE THE OTP MODULE'S TEST LIVES IN ANOTHER
     * PACKAGE.</strong> The OTP guard's test proves a property of the RESPONSE, and that
     * test must run without a database — the enumeration guard holds whether or not the
     * contact was known, and that holds no matter what the repository does. The OTP
     * package is {@code com.ekyc.api.session.otp} and this class is in
     * {@code com.ekyc.api.session}, so a package-private constructor is not reachable from
     * where the test is.
     *
     * @param sessionJdbcTemplate the session template
     * @param gatewayProperties   the gateway properties
     * @param transactions        the transaction template
     */
    public SessionTenantScope(
            JdbcTemplate sessionJdbcTemplate,
            GatewayProperties gatewayProperties,
            TransactionOperations transactions) {
        this.sessionJdbcTemplate = sessionJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();
        this.transactions = transactions;
    }

    /**
     * Runs some work with the tenant established, then removes it.
     *
     * <p><strong>THE WORK RUNS INSIDE A TRANSACTION ON THE SESSION POOL, AND IT IS ROLLED
     * BACK IF IT THROWS.</strong> That is the correct behaviour here: a half-created
     * session must not leave a session row whose handoff code has no session to belong to.
     *
     * @param clientId the tenant
     * @param work     the work that needs the tenant
     * @param <T>      the work's result type
     * @return the work's result
     */
    public <T> T inScope(UUID clientId, Supplier<T> work) {
        if (clientId == null) {
            throw new IllegalArgumentException(
                    "clientId must not be null. A tenant-scoped write with no tenant is a write "
                            + "the RLS policy will refuse — and refusing it is the correct "
                            + "outcome, because the alternative is a write against the wrong "
                            + "tenant.");
        }

        boolean hadContext = TenantContext.isSet();
        if (!hadContext) {
            TenantContext.set(clientId, environment);
        }

        try {
            return transactions.execute(status -> {
                apply(clientId);
                return work.get();
            });
        } finally {
            if (!hadContext) {
                TenantContext.clear();
            }
        }
    }

    /**
     * Applies the tenant setting to the current transaction.
     *
     * <p>Private, because going around {@link #inScope} would leave the ThreadLocal set
     * without the setting, or the setting applied without the ThreadLocal.
     *
     * @param clientId the tenant
     */
    private void apply(UUID clientId) {
        sessionJdbcTemplate.queryForObject(SET_CONFIG_SQL, String.class,
                TenantJdbc.CLIENT_ID_SETTING, clientId.toString());
    }
}
