package com.ekyc.api.common;

import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Establishes the tenant for a read on the SHARED pool.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY IT IS NOT THE CLIENT SCOPE.</strong> The client
 * module's own tenant scope opens its transaction on the CLIENT pool, because the
 * tables it writes live there. But some of what the client module reads lives in
 * {@code shared} — the tenant administrator's webhook delivery log is a mirror the
 * worker writes into {@code shared.webhook_delivery_log}, and it carries the same
 * {@code FORCE ROW LEVEL SECURITY} policy every other tenant table carries.
 *
 * <p><strong>AND A QUERY ON ANOTHER POOL GETS ANOTHER CONNECTION.</strong> The tenant
 * reaches Postgres through {@code set_config('app.client_id', ?, true)}, and the
 * {@code true} makes the setting TRANSACTION-scoped — it lives on the one connection
 * that ran the statement, and dies with that transaction. So a setting applied on the
 * client pool's connection is invisible to a query that borrows a connection from the
 * shared pool.
 *
 * <p><strong>THE FAILURE IS SILENT, AND THAT IS WHAT MAKES IT DANGEROUS.</strong> RLS
 * fails CLOSED: a SELECT with no tenant yields ZERO rows, not every row. So a
 * delivery log read from the shared pool without this scope returns an empty list —
 * and a tenant administrator is shown "you have never had a delivery" when in fact
 * they had several, and the platform's log shows no error at all. An empty list is
 * not a loud failure; it is a wrong answer.
 *
 * <p><strong>SO THE SCOPE OPENS ITS OWN TRANSACTION ON THE SHARED POOL.</strong> The
 * transaction manager is built from the shared template's own DataSource, so the
 * setting and the query share one connection BY CONSTRUCTION rather than by luck —
 * the same rule {@code ClientTenantScope} follows for the client pool.
 */
@Component
public class SharedTenantScope {

    /**
     * The SQL that applies the tenant for the current transaction only.
     *
     * <p>The third argument is {@code true} — {@code is_local}. See the class javadoc.
     */
    private static final String SET_CONFIG_SQL = "SELECT set_config(?, ?, true)";

    private final JdbcTemplate sharedJdbcTemplate;

    private final TransactionOperations transactions;

    /**
     * The production constructor: the transaction is bound to the shared pool.
     *
     * @param sharedJdbcTemplate the shared template
     */
    public SharedTenantScope(
            @org.springframework.beans.factory.annotation.Qualifier("sharedJdbcTemplate")
            JdbcTemplate sharedJdbcTemplate) {
        this.sharedJdbcTemplate = sharedJdbcTemplate;

        // THE TRANSACTION MANAGER IS BUILT FROM THE TEMPLATE'S OWN DATASOURCE.
        //
        // Taking the DataSource from the template rather than injecting it separately
        // removes any possibility of the transaction being opened on one pool and the
        // query running on another — which is the failure mode where the tenant setting
        // lands on a connection the query does not use, and the query returns nothing.
        this.transactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                        sharedJdbcTemplate.getDataSource()));
    }

    /**
     * Runs some work with the tenant established on the shared pool.
     *
     * <p>The work is rolled back if it throws — which for a read is the same as
     * committing it, and for a write is the safe outcome.
     *
     * @param clientId the tenant
     * @param work     the work that needs the tenant
     * @param <T>      the work's result type
     * @return the work's result
     */
    public <T> T inScope(UUID clientId, Supplier<T> work) {
        if (clientId == null) {
            throw new IllegalArgumentException(
                    "clientId must not be null. A tenant-scoped read with no tenant is a "
                            + "read the RLS policy will empty — and an empty answer is not a "
                            + "loud failure, so the tenant must be named.");
        }

        return transactions.execute(status -> {
            apply(clientId);
            return work.get();
        });
    }

    /**
     * Applies the tenant setting to the current transaction.
     *
     * @param clientId the tenant
     */
    private void apply(UUID clientId) {
        sharedJdbcTemplate.queryForObject(SET_CONFIG_SQL, String.class,
                TenantJdbc.CLIENT_ID_SETTING, clientId.toString());
    }
}
