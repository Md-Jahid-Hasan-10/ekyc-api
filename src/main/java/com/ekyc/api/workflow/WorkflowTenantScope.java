package com.ekyc.api.workflow;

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
 * Establishes the tenant for the workflow module's reads and writes.
 *
 * <p><strong>WHY THIS CLASS EXISTS, AND WHY IT IS NOT AN ASPECT.</strong> The same reason
 * as {@link com.ekyc.api.session.SessionTenantScope} and the same measured symptom.
 *
 * <p>The platform's {@code @Transactional} binds to the ADMINISTRATIVE pool, while this
 * module's queries run on the WORKFLOW pool. Two different connections, and the tenant
 * setting lands on the wrong one. The measured failure of getting this wrong is a write
 * refused with:
 *
 * <pre>
 *   ERROR: new row violates row-level security policy for table "kyc_applications"
 * </pre>
 *
 * <p>A read would have been SILENT — row-level security fails CLOSED, so a SELECT returns
 * zero rows and looks like "no such case".
 *
 * <p><strong>SO THIS CLASS OWNS ITS TRANSACTION, BUILT FROM THE WORKFLOW POOL.</strong> The
 * transaction manager is built from {@code workflowJdbcTemplate.getDataSource()}, so the
 * transaction and the queries share one connection BY CONSTRUCTION rather than by luck.
 * Taking the DataSource FROM THE TEMPLATE — rather than injecting it separately — removes
 * any possibility of the two diverging.
 *
 * <p><strong>WHY THE SCOPE IS A METHOD AND NOT A FIELD.</strong> The tenant differs per
 * request, and on the same thread. So the scope is opened around the work that needs it and
 * closed when the work is done.
 *
 * <p><strong>THE WORK ROLLS BACK IF IT THROWS.</strong> A half-written submission — an
 * application with no status history, a verdict with no review behind it — must not
 * survive.
 *
 * <p><strong>AND A REFUSAL MUST NOT BE THROWN FROM INSIDE IT.</strong> If a refusal is
 * raised inside the scope, the transaction rolls back and the evidence that led to the
 * refusal is discarded with it — the counter never moved, the lockout never appears, and
 * every individual refusal still looks perfectly correct while the protection it was
 * supposed to provide does not exist. So the shape is: <strong>the work inside the scope
 * DECIDES and RETURNS its answer, the transaction commits, and the refusal is raised by
 * the CALLER after the scope returns.</strong> The same shape as the OTP module's
 * verification path, and for the same reason.
 */
@Component
public class WorkflowTenantScope {

    /**
     * The SQL that applies the tenant for the current transaction only.
     *
     * <p>The third argument is {@code true} — {@code is_local}. The setting applies to
     * THIS transaction only, so a pooled connection that is handed to the next request does
     * not carry the previous tenant's context with it.
     */
    private static final String SET_CONFIG_SQL = "SELECT set_config(?, ?, true)";

    private final JdbcTemplate workflowJdbcTemplate;

    /**
     * The transaction, on the WORKFLOW pool.
     *
     * <p>This is the load-bearing field. See the class javadoc.
     */
    private final TransactionOperations transactions;

    private final Environment environment;

    /**
     * The production constructor: the transaction is bound to the workflow pool.
     *
     * @param workflowJdbcTemplate the workflow template
     * @param gatewayProperties    the gateway properties, for the running environment
     */
    @org.springframework.beans.factory.annotation.Autowired
    public WorkflowTenantScope(
            @Qualifier("workflowJdbcTemplate")
            JdbcTemplate workflowJdbcTemplate,
            GatewayProperties gatewayProperties) {
        this.workflowJdbcTemplate = workflowJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();

        // THE TRANSACTION MANAGER IS BUILT FROM THE TEMPLATE'S OWN DATASOURCE.
        //
        // Taking the DataSource from the template rather than injecting it separately is
        // deliberate: it removes any possibility of the transaction being opened on one
        // pool and the query running on another, which is the failure mode where the tenant
        // setting lands on a connection the query does not use.
        this.transactions = new TransactionTemplate(
                new DataSourceTransactionManager(workflowJdbcTemplate.getDataSource()));
    }

    /**
     * The seam a unit test uses: the scope with an INJECTED transaction template.
     *
     * <p><strong>WHY IT EXISTS, AND WHAT IT IS NOT.</strong> The production constructor
     * builds the transaction manager from the workflow pool, and that binding is the whole
     * point of this class. A unit test cannot exercise it, because the workflow pool is a
     * real Postgres and a unit test has no database.
     *
     * <p>So this constructor lets the test supply the transaction template and nothing
     * else. The template still runs the work, so the SETTING is still applied and the
     * ThreadLocal is still managed — the test asserts on real behaviour. What the test
     * replaces is the DATABASE, and only the database.
     *
     * @param workflowJdbcTemplate the workflow template
     * @param gatewayProperties    the gateway properties
     * @param transactions         the transaction template
     */
    public WorkflowTenantScope(
            JdbcTemplate workflowJdbcTemplate,
            GatewayProperties gatewayProperties,
            TransactionOperations transactions) {
        this.workflowJdbcTemplate = workflowJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();
        this.transactions = transactions;
    }

    /**
     * Runs some work with the tenant established, then removes it.
     *
     * <p><strong>THE WORK RUNS INSIDE A TRANSACTION ON THE WORKFLOW POOL, AND IT IS ROLLED
     * BACK IF IT THROWS.</strong> A half-written case must not survive a failure halfway
     * through.
     *
     * <p><strong>AND A REFUSAL THROWN INSIDE HERE ROLLS BACK WITH IT.</strong> That is
     * correct for this module — the workflow module writes evidence and decisions in the
     * SAME transaction as the decision they belong to, and a decision with no evidence
     * behind it is worse than no decision. A caller that needs the evidence to survive a
     * refusal must open its own scope, commit inside it, and raise the refusal OUTSIDE.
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
        workflowJdbcTemplate.queryForObject(SET_CONFIG_SQL, String.class,
                TenantJdbc.CLIENT_ID_SETTING, clientId.toString());
    }
}
