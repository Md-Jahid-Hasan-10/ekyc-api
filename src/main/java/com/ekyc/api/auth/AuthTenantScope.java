package com.ekyc.api.auth;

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
 * Establishes the tenant for the auth module's own tenant-scoped writes.
 *
 * <p><strong>WHY THIS CLASS EXISTS, AND WHY IT WAS FOUND BY RUNNING THE CODE.</strong>
 *
 * <p>Task 4.12's login path writes to four tenant-scoped tables: {@code auth.users} (the
 * failed-login counter, the lockout, the token version bump) and {@code auth.refresh_tokens}
 * (the issued token's hash). Every one of those tables has the canonical policy:
 *
 * <pre>
 *   USING (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
 *   WITH CHECK (client_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
 * </pre>
 *
 * <p>And every one of those writes FAILED, with:
 *
 * <pre>
 *   ERROR: new row violates row-level security policy for table "refresh_tokens"
 * </pre>
 *
 * <p>The measured symptom was a <strong>500 on every login</strong> — not a zero-row result,
 * not a silent failure. The {@code WITH CHECK} clause is what makes it loud: the row being
 * written carries a {@code client_id}, and the policy says that {@code client_id} must equal
 * the session's tenant, and the session's tenant is unset, so the write is refused.
 *
 * <p><strong>WHY THE TENANT IS NOT ALREADY SET ON THIS PATH.</strong> The tenant normally
 * reaches Postgres through {@link com.ekyc.api.common.TenantContextInterceptor}, which runs
 * as a <em>handler</em> interceptor — after every servlet filter, and only for a request that
 * already carries a credential. But the login request carries NO credential: the login is
 * what OBTAINS one. The interceptor reads the tenant from the {@code SecurityContextHolder},
 * and at login time there is nothing there.
 *
 * <p>So the login path has to establish the tenant itself, from the {@code clientId} the
 * request body carries.
 *
 * <p><strong>WHY THE LOOKUP DOES NOT NEED THE TENANT BUT THE WRITES DO.</strong> The
 * pre-tenant lookup — {@code auth.resolve_login_user(clientId, email)} — is a SECURITY
 * DEFINER function precisely so it can run before the tenant exists. It has to, because the
 * thing being looked up is what CARRIES the tenant. Everything AFTER the lookup is
 * ordinary tenant-scoped work, and it goes through the policy like everything else.
 *
 * <p><strong>WHY THE SCOPE OWNS ITS OWN TRANSACTION — THE MEASURED DEFECT.</strong>
 *
 * <p>This class's first implementation applied the setting with a bare
 * {@code authJdbcTemplate.queryForObject("SELECT set_config(...)")} and relied on the
 * caller's {@code @Transactional} to provide the transaction. It DID NOT WORK, and the
 * failure was a 500 on every login with the RLS error above.
 *
 * <p>The reason is that <strong>{@code @Transactional} opens its transaction on the WRONG
 * DATA SOURCE.</strong> The API has six pools: the administrative pool Boot auto-configures
 * from {@code spring.datasource}, and the five per-schema pools built by
 * {@code SchemaDataSourceConfig}. Boot's {@code DataSourceTransactionManagerAutoConfiguration}
 * creates the transaction manager for the <em>primary</em> DataSource — the administrative
 * one — so {@code @Transactional} on a service method binds a transaction to the admin pool.
 *
 * <p>Meanwhile {@code authJdbcTemplate} runs on the {@code auth} pool. Those are different
 * connections, so:
 *
 * <ul>
 *   <li>The {@code set_config} ran on a connection with <strong>no transaction</strong>,
 *       so {@code is_local = true} had nothing to scope to and became a SESSION setting on a
 *       pooled connection — the exact leak trap #3 exists to prevent.</li>
 *   <li>And even if it had landed, the INSERT ran on a <em>different</em> connection, which
 *       had no tenant at all.</li>
 * </ul>
 *
 * <p><strong>THE FIX, AND IT IS THE PATTERN THIS CODEBASE ALREADY PROVES.</strong>
 * {@link com.ekyc.api.gateway.FrameOriginSettingsResolver} solves the identical problem for
 * the client schema, and its javadoc names the failure mode verbatim: "the transaction being
 * opened on one pool and the query running on another … the tenant setting lands on a
 * connection the query does not use."
 *
 * <p>So this class builds its own {@link TransactionTemplate} from the AUTH datasource —
 * taken from {@code authJdbcTemplate.getDataSource()}, so it cannot be the wrong pool — and
 * runs the whole scope inside it. The setting and the work then share one connection, by
 * construction rather than by luck.
 *
 * <p><strong>WHY THE SCOPE IS A METHOD AND NOT A FIELD.</strong> The tenant is not known
 * until the request body is parsed, and it differs per request on the same thread. So the
 * scope is opened around the work that needs it, and closed when the work is done.
 *
 * <p><strong>WHY THE THREADLOCAL IS MANAGED TOO.</strong> {@link TenantContext} is a
 * ThreadLocal the platform's own interceptor manages, and its contract says whoever calls
 * {@code set} must call {@code clear} in a finally. This class does both — and it only
 * touches the ThreadLocal when it did not already have one, so an outer scope (the
 * interceptor's) is never clobbered.
 */
@Component
public class AuthTenantScope {

    /**
     * The SQL that applies the tenant for the current transaction only.
     *
     * <p>The third argument is {@code true} — {@code is_local}. See the class javadoc.
     */
    private static final String SET_CONFIG_SQL = "SELECT set_config(?, ?, true)";

    private final JdbcTemplate authJdbcTemplate;

    /**
     * The transaction, on the AUTH pool.
     *
     * <p>This is the load-bearing field. See the class javadoc.
     */
    private final TransactionOperations transactions;

    /**
     * A transaction that ALWAYS gets its own, and always commits.
     *
     * <p>{@code PROPAGATION_REQUIRES_NEW}. The ordinary scope's transaction would JOIN an
     * enclosing one, and a joined transaction's commit is only a "yes, I'll go along with
     * it" — the outer transaction still holds the final say, and an outer ROLLBACK undoes
     * the inner work.
     *
     * <p>That is exactly what the failed-login counter needs to escape from: it is written
     * on a path that then FAILS, and the failure must not take the counter with it.
     */
    private final TransactionOperations independentTransactions;

    private final Environment environment;

    /**
     * The production constructor: the transaction is bound to the auth pool.
     *
     * <p>{@code @Autowired} is required because there is a SECOND constructor — the
     * package-private test seam below — and Spring cannot choose between two
     * constructors without it. Without the annotation the context fails to start with
     * "No default constructor found", which is a confusing way to say "I found two and
     * picked neither".
     */
    @org.springframework.beans.factory.annotation.Autowired
    public AuthTenantScope(
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();

        // THE TRANSACTION MANAGER IS BUILT FROM THE TEMPLATE'S OWN DATASOURCE.
        //
        // Taking the DataSource from the template rather than injecting it separately is
        // deliberate: it removes any possibility of the transaction being opened on one
        // pool and the query running on another, which is the failure mode where the
        // tenant setting lands on a connection the query does not use.
        //
        // This is the same construction as FrameOriginSettingsResolver's, and it is the
        // reason that one works.
        this.transactions = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                        authJdbcTemplate.getDataSource()));

        TransactionTemplate independent = new TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                        authJdbcTemplate.getDataSource()));
        independent.setPropagationBehavior(
                org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.independentTransactions = independent;
    }

    /**
     * The seam the unit test uses: the scope with an INJECTED transaction template.
     *
     * <p><strong>WHY THIS EXISTS, AND WHAT IT IS NOT.</strong> The production constructor
     * builds the transaction manager from the auth pool, and that binding is the whole
     * point of this class — it is the fix for the defect that made every login fail. A
     * unit test cannot exercise it, because the auth pool is a real Postgres and a unit
     * test has no database.
     *
     * <p>So this constructor lets the test supply the transaction template and nothing
     * else. The template still runs the work, so the SETTING is still applied and the
     * ThreadLocal is still managed — the test asserts on real behaviour. What the test
     * replaces is the DATABASE, and only the database.
     *
     * <p>It is package-private, so it is reachable from the test in the same package and
     * from nowhere else. A public constructor that let a caller swap out the transaction
     * would be a way to run the auth module without the transaction that makes it
     * correct — which is the defect, reintroduced on purpose.
     *
     * @param authJdbcTemplate the auth template
     * @param gatewayProperties the gateway properties
     * @param transactionTemplate the transaction template
     */
    AuthTenantScope(
            JdbcTemplate authJdbcTemplate,
            com.ekyc.api.gateway.GatewayProperties gatewayProperties,
            TransactionOperations transactions) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.environment = gatewayProperties.getEnvironment();
        this.transactions = transactions;
        this.independentTransactions = transactions;
    }

    /**
     * Runs some work with the tenant established, then removes it.
     *
     * <p><strong>THE WORK RUNS INSIDE A TRANSACTION ON THE AUTH POOL.</strong> The
     * transaction is opened here, the setting is applied inside it, and the work runs on the
     * same connection. That is what makes {@code is_local = true} mean what it says: the
     * setting is discarded when this transaction ends, and it cannot have been applied to a
     * connection the work did not use.
     *
     * <p><strong>THE WORK IS ROLLED BACK IF IT THROWS.</strong> That is the correct
     * behaviour for the ordinary case: a half-applied login must not leave a refresh token
     * behind.
     *
     * <p>But it is NOT correct for the failed-login counter, which is why
     * {@link #inScopeCommitting} exists.
     *
     * @param clientId the tenant
     * @param work     the work that needs the tenant
     * @param <T>      the work's result type
     * @return the work's result
     */
    public <T> T inScope(UUID clientId, Supplier<T> work) {
        return inScope(clientId, work, false);
    }

    /**
     * Runs some work with the tenant established, and COMMITS it even if the work throws.
     *
     * <p><strong>WHY THIS EXISTS, AND WHY IT WAS FOUND BY RUNNING THE CODE.</strong>
     *
     * <p>The failed-login counter is written and then the request FAILS — the wrong password
     * is refused by throwing {@code InvalidCredentials}. If the counter increment is inside
     * the same transaction as the failure, the transaction rolls back and the increment is
     * discarded.
     *
     * <p>The measured symptom was that the counter stayed at zero after every failed login,
     * so the account NEVER LOCKED. The lockout is the platform's answer to credential
     * stuffing, and it was silently not working: an attacker could make unlimited guesses,
     * because every guess was rolled back.
     *
     * <p>So the counter increment must commit on its own, independently of the request's
     * outcome. That is the whole point of the counter: it records what HAPPENED, and a
     * failed request is precisely the thing it records.
     *
     * <p><strong>HOW THE COMMIT IS FORCED.</strong> The work is run and the transaction is
     * committed explicitly, before the exception is allowed to propagate. The alternative —
     * {@code PROPAGATION_REQUIRES_NEW} on a nested template — was not used because the
     * scope owns its transaction outright: there is no outer transaction to suspend, so
     * "requires new" would be a no-op dressed up as a setting.
     *
     * @param clientId the tenant
     * @param work     the work that must survive the failure
     * @param <T>      the work's result type
     * @return the work's result
     */
    public <T> T inScopeCommitting(UUID clientId, Supplier<T> work) {
        return inScope(clientId, work, true);
    }

    /**
     * The shared implementation.
     *
     * @param clientId  the tenant
     * @param work      the work
     * @param committing whether the work must be committed even if it throws
     * @param <T>       the work's result type
     * @return the work's result
     */
    private <T> T inScope(UUID clientId, Supplier<T> work, boolean committing) {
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
            if (!committing) {
                return transactions.execute(status -> {
                    apply(clientId);
                    return work.get();
                });
            }

            // THE COMMITTING PATH.
            //
            // The work's exception is caught, the transaction is committed, and the
            // exception is rethrown. So the write lands AND the caller still sees the
            // failure — which is the only shape that satisfies both requirements at once.
            //
            // The transaction is an INDEPENDENT one (REQUIRES_NEW), so the enclosing
            // scope's rollback cannot undo this write.
            Object[] thrown = new Object[1];
            T result = independentTransactions.execute(status -> {
                apply(clientId);
                try {
                    return work.get();
                } catch (RuntimeException exception) {
                    thrown[0] = exception;
                    // Marking the transaction as roll-back-only would undo the commit, so
                    // it is explicitly NOT marked: the write is the point.
                    return null;
                }
            });

            if (thrown[0] instanceof RuntimeException exception) {
                throw exception;
            }
            return result;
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
        authJdbcTemplate.queryForObject(SET_CONFIG_SQL, String.class,
                TenantJdbc.CLIENT_ID_SETTING, clientId.toString());
    }
}
