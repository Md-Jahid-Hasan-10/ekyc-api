package com.ekyc.api.common;

import com.ekyc.contracts.envelope.Environment;
import java.util.UUID;

/**
 * The tenant identity for the current request, held in a {@link ThreadLocal}.
 *
 * <p><strong>Why a ThreadLocal and not a request-scoped bean.</strong> The tenant identity has
 * to reach the deepest layer — the SQL that RLS evaluates — without every method in between
 * having to accept it as a parameter. A request-scoped bean would work for that, but it
 * cannot be read from a {@code @Transactional} method that the request never called, and it
 * cannot be set from a {@code Filter} without the whole filter chain being aware of it. A
 * ThreadLocal is set once at the edge and read wherever it is needed.
 *
 * <p><strong>Why it holds an {@link Environment} as well as a client id.</strong> The
 * outbox carries an {@code environment} column and the publisher uses it to keep a sandbox
 * event from ever reaching a production consumer (see the {@code Environment} javadoc). The
 * same separation has to hold on the way in, not only on the way out.
 *
 * <p><strong>THE CRITICAL RULE: {@link #clear()} MUST be called in a finally block.</strong>
 *
 * <p>A ThreadLocal on a pooled thread outlives the request that set it. If a thread is
 * returned to the pool with tenant A's context still attached, the next request on that
 * thread reads tenant A's identity and queries tenant A's rows. That is a cross-tenant data
 * leak — the exact defect the whole RLS model exists to prevent, and the one that
 * {@code TenantIsolationIT} assertion ③ exists to catch.
 *
 * <p>So the rule is: whoever calls {@link #set} is responsible for calling {@link #clear} in
 * a {@code finally}. {@link #set} deliberately does NOT clear on entry, because a nested
 * scope that cleared on entry would erase the outer scope's context and make the inner scope
 * silently inherit nothing.
 *
 * <p><strong>Why the getters throw rather than return null.</strong> A null client id would
 * flow into {@code set_config('app.client_id', null)}, which Postgres rejects, or — worse —
 * into a query that runs with no tenant context at all. Throwing at the point of use turns a
 * silent data leak into a loud failure. And note the direction of the failure: {@code
 * current_setting('app.client_id', true)} with no value returns NULL, the RLS policy matches
 * no rows, and the query returns **zero rows** rather than every row. The system fails
 * CLOSED. This class fails LOUD. Both, in that order.
 */
public final class TenantContext {

    /**
     * The tenant context for the current thread.
     *
     * <p>A single immutable holder object rather than two ThreadLocals, so that the context
     * can never be half-set — a client id with no environment, or an environment with no
     * client id, is a state no caller should be able to reach.
     */
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    /**
     * The immutable tenant context.
     *
     * @param clientId    the tenant's identifier
     * @param environment the environment the request is being served in
     */
    private record Context(UUID clientId, Environment environment) {
    }

    private TenantContext() {
        // Not instantiable. This class is a static holder, not a service.
    }

    /**
     * Sets the tenant context for the current thread.
     *
     * <p><strong>Does NOT clear the previous value first.</strong> Setting the context is
     * always paired with a {@link #clear()} in a finally block by the caller; clearing here
     * would break a nested scope that legitimately inherits the outer scope's context.
     *
     * @param clientId    the tenant's identifier — must not be null
     * @param environment the environment — must not be null
     * @throws IllegalArgumentException if either argument is null
     */
    public static void set(UUID clientId, Environment environment) {
        if (clientId == null) {
            throw new IllegalArgumentException(
                    "clientId must not be null. A request without a tenant identity must fail "
                            + "loudly rather than query with no tenant context.");
        }
        if (environment == null) {
            throw new IllegalArgumentException(
                    "environment must not be null. A request without an environment must fail "
                            + "loudly rather than query with no environment context.");
        }
        CURRENT.set(new Context(clientId, environment));
    }

    /**
     * Returns the current tenant's identifier.
     *
     * @throws IllegalStateException if the context is not set
     */
    public static UUID getClientId() {
        return require().clientId();
    }

    /**
     * Returns the current environment.
     *
     * @throws IllegalStateException if the context is not set
     */
    public static Environment getEnvironment() {
        return require().environment();
    }

    /**
     * Returns the current context, if it is set.
     *
     * <p>For callers that need to test for the context without catching an exception — a
     * cleanup path, or a health check that must not fail.
     *
     * @return the context, or {@code null} if none is set
     */
    public static Context get() {
        return CURRENT.get();
    }

    /**
     * Clears the tenant context for the current thread.
     *
     * <p><strong>MUST be called in a finally block.</strong> See the class javadoc. This
     * method is idempotent — calling it when nothing is set does nothing — so a finally
     * block can call it unconditionally.
     */
    public static void clear() {
        CURRENT.remove();
    }

    /**
     * Returns whether the tenant context is set on the current thread.
     */
    public static boolean isSet() {
        return CURRENT.get() != null;
    }

    private static Context require() {
        Context context = CURRENT.get();
        if (context == null) {
            throw new IllegalStateException(
                    "No TenantContext is set on this thread. Every request must establish its "
                            + "tenant before it queries the database. If this is thrown from a "
                            + "background job or a scheduler, that job has no tenant and must "
                            + "use a role that is not tenant-scoped.");
        }
        return context;
    }
}
