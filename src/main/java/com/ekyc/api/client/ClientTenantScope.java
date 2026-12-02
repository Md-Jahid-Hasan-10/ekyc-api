package com.ekyc.api.client;

import com.ekyc.api.common.TenantContext;
import com.ekyc.api.common.TenantJdbc;
import com.ekyc.contracts.envelope.Environment;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Establishes the tenant for the client module's own tenant-scoped writes.
 *
 * <p><strong>WHY THIS CLASS EXISTS AT ALL, AND WHY IT IS NOT AN ASPECT.</strong>
 *
 * <p>Task 4.14's endpoints are reached by two DIFFERENT credentials, and neither of them is
 * a staff JWT:
 *
 * <ul>
 *   <li>The bank's server-to-server API key, on {@code /api/v1/client/**}.</li>
 *   <li>A staff JWT, on {@code /dashboard/v1/client/**} — because the notification toggles
 *       are a TENANT ADMIN's action, and "the bank admin console" is the dashboard route.</li>
 * </ul>
 *
 * <p>The {@code TenantContextInterceptor} applies the tenant setting for a request that
 * already carries a credential, inside the transaction the handler opens. But the platform's
 * {@code @Transactional} binds to the ADMINISTRATIVE pool — decision <strong>D73</strong> —
 * while this module's queries run on the CLIENT pool. Two different connections, and the
 * tenant setting lands on the wrong one.
 *
 * <p><strong>THE MEASURED SYMPTOM OF GETTING THIS WRONG.</strong> The auth module's first
 * implementation had exactly this shape, and the symptom was a <strong>500 on every
 * login</strong>:
 *
 * <pre>
 *   ERROR: new row violates row-level security policy for table "refresh_tokens"
 * </pre>
 *
 * <p>The row carried a {@code client_id}, the policy said it must equal the session's
 * tenant, and the session's tenant was unset — so the write was refused. A read would have
 * been SILENT: RLS fails CLOSED, so a SELECT returns zero rows and looks like "no such
 * row".
 *
 * <p><strong>SO THIS CLASS OWNS ITS TRANSACTION, BUILT FROM ITS OWN DATASOURCE.</strong> The
 * transaction manager is built from {@code clientJdbcTemplate.getDataSource()}, so the
 * transaction and the queries share one connection BY CONSTRUCTION rather than by luck.
 * That is the pattern {@link com.ekyc.api.gateway.FrameOriginSettingsResolver} already
 * proves, and taking the DataSource FROM THE TEMPLATE — rather than injecting it separately
 * — removes any possibility of the two diverging.
 *
 * <p><strong>WHY THE SCOPE IS A METHOD AND NOT A FIELD.</strong> The tenant differs per
 * request, and on the same thread. So the scope is opened around the work that needs it and
 * closed when the work is done.
 */
@Component
public class ClientTenantScope {

    /**
     * The SQL that applies the tenant for the current transaction only.
     *
     * <p>The third argument is {@code true} — {@code is_local}. See the class javadoc.
     */
    private static final String SET_CONFIG_SQL = "SELECT set_config(?, ?, true)";

    private final JdbcTemplate clientJdbcTemplate;

    /**
     * The transaction, on the CLIENT pool.
     *
     * <p>This is the load-bearing field. See the class javadoc.
     */
    private final TransactionOperations transactions;

    private final Environment environment;

    /**
     * The production constructor: the transaction is bound to the client pool.
     *
     * @param clientJdbcTemplate the client template
     * @param gatewayProperties  the gateway properties, for the running environment
     */
    @org.springframework.beans.factory.annotation.Autowired
    public ClientTenantScope(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();

        // THE TRANSACTION MANAGER IS BUILT FROM THE TEMPLATE'S OWN DATASOURCE.
        //
        // Taking the DataSource from the template rather than injecting it separately is
        // deliberate: it removes any possibility of the transaction being opened on one
        // pool and the query running on another, which is the failure mode where the tenant
        // setting lands on a connection the query does not use.
        this.transactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                        clientJdbcTemplate.getDataSource()));
    }

    /**
     * The seam the unit test uses: the scope with an INJECTED transaction template.
     *
     * <p><strong>WHY IT EXISTS, AND WHAT IT IS NOT.</strong> The production constructor
     * builds the transaction manager from the client pool, and that binding is the whole
     * point of this class. A unit test cannot exercise it, because the client pool is a real
     * Postgres and a unit test has no database.
     *
     * <p>So this constructor lets the test supply the transaction template and nothing
     * else. The template still runs the work, so the SETTING is still applied and the
     * ThreadLocal is still managed — the test asserts on real behaviour. What the test
     * replaces is the DATABASE, and only the database.
     *
     * <p>It is package-private, so it is reachable from the test in the same package and
     * from nowhere else. A public constructor that let a caller swap out the transaction
     * would be a way to run the client module without the transaction that makes it
     * correct — which is the defect, reintroduced on purpose.
     *
     * @param clientJdbcTemplate the client template
     * @param gatewayProperties  the gateway properties
     * @param transactions       the transaction template
     */
    ClientTenantScope(
            JdbcTemplate clientJdbcTemplate,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties,
            TransactionOperations transactions) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();
        this.transactions = transactions;
    }

    /**
     * Runs some work with the tenant established, then removes it.
     *
     * <p><strong>THE WORK RUNS INSIDE A TRANSACTION ON THE CLIENT POOL, AND IT IS ROLLED
     * BACK IF IT THROWS.</strong> That is the correct behaviour here: a half-applied publish
     * must not leave the tenant's active config version pointing at a version that was
     * never written.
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
        clientJdbcTemplate.queryForObject(SET_CONFIG_SQL, String.class,
                TenantJdbc.CLIENT_ID_SETTING, clientId.toString());
    }
}
