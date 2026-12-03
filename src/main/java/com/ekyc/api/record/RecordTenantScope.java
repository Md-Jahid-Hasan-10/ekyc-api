package com.ekyc.api.record;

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
 * Establishes the tenant for the merged-records module's reads.
 *
 * <p><strong>THIS IS THE THIRD TENANT SCOPE, AND IT EXISTS BECAUSE THE RECORD POOL IS A
 * DIFFERENT POOL.</strong> The workflow module's scope opens a transaction on the
 * <em>workflow</em> pool, and the session module's scope opens one on the <em>session</em>
 * pool. The tenant setting is applied with {@code set_config('app.client_id', ?, true)},
 * and {@code true} scopes it to the TRANSACTION — which means it reaches the connection
 * that the transaction runs on.
 *
 * <p>So a query on the <em>record</em> pool, inside the workflow module's transaction, would
 * run with NO tenant: the setting was applied to a different connection, and the record
 * pool's connection has never seen it.
 *
 * <p><strong>AND THAT FAILURE IS SILENT, WHICH IS THE WHOLE PROBLEM.</strong> Row-level
 * security fails CLOSED — a query with no tenant context returns ZERO rows, not every row.
 * So the merged view would return an empty list to every bank, and the endpoint would look
 * like it had nothing to show rather than like it was broken.
 *
 * <p><strong>SO THE SCOPE IS BUILT FROM THE RECORD POOL'S OWN DATASOURCE.</strong> Taking
 * the DataSource from the template rather than injecting it separately removes any
 * possibility of the transaction being opened on one pool and the query running on another.
 */
@Component
public class RecordTenantScope {

    /**
     * The SQL that applies the tenant for the current transaction only.
     *
     * <p>The third argument is {@code true} — {@code is_local}. See the class javadoc.
     */
    private static final String SET_CONFIG_SQL = "SELECT set_config(?, ?, true)";

    private final JdbcTemplate recordJdbcTemplate;

    /**
     * The transaction, on the RECORD pool.
     *
     * <p>This is the load-bearing field. See the class javadoc.
     */
    private final TransactionOperations transactions;

    private final Environment environment;

    /**
     * The production constructor: the transaction is bound to the record pool.
     *
     * @param recordJdbcTemplate the record template
     * @param gatewayProperties  the gateway properties, for the running environment
     */
    @org.springframework.beans.factory.annotation.Autowired
    public RecordTenantScope(
            @Qualifier("recordJdbcTemplate")
            JdbcTemplate recordJdbcTemplate,
            GatewayProperties gatewayProperties) {
        this.recordJdbcTemplate = recordJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();

        // THE TRANSACTION MANAGER IS BUILT FROM THE TEMPLATE'S OWN DATASOURCE.
        //
        // Taking the DataSource from the template rather than injecting it separately is
        // deliberate: it removes any possibility of the transaction being opened on one
        // pool and the query running on another, which is the failure mode where the tenant
        // setting lands on a connection the query does not use — and which would show up
        // as an EMPTY merged view rather than as an error.
        this.transactions = new TransactionTemplate(
                new DataSourceTransactionManager(recordJdbcTemplate.getDataSource()));
    }

    /**
     * The seam a unit test uses: the scope with an INJECTED transaction template.
     *
     * @param recordJdbcTemplate the record template
     * @param gatewayProperties  the gateway properties
     * @param transactions       the transaction template
     */
    public RecordTenantScope(
            JdbcTemplate recordJdbcTemplate,
            GatewayProperties gatewayProperties,
            TransactionOperations transactions) {
        this.recordJdbcTemplate = recordJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();
        this.transactions = transactions;
    }

    /**
     * Runs some work with the tenant established, then removes it.
     *
     * @param clientId the tenant
     * @param work     the work that needs the tenant
     * @param <T>      the work's result type
     * @return the work's result
     */
    public <T> T inScope(UUID clientId, Supplier<T> work) {
        if (clientId == null) {
            throw new IllegalArgumentException(
                    "clientId must not be null. A tenant-scoped read with no tenant is a read "
                            + "the RLS policy will refuse — and refusing it is the correct "
                            + "outcome, because the alternative is a read against the wrong "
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
        recordJdbcTemplate.queryForObject(SET_CONFIG_SQL, String.class,
                TenantJdbc.CLIENT_ID_SETTING, clientId.toString());
    }
}
