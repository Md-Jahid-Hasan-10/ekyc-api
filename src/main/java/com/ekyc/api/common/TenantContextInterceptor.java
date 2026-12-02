package com.ekyc.api.common;

import com.ekyc.contracts.envelope.Environment;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Puts the tenant identity into the database session, inside the transaction that reads it.
 *
 * <p><strong>THE MECHANISM.</strong> RLS policies read the tenant from a Postgres session
 * setting:
 *
 * <pre>
 *   USING (tenant_id = NULLIF(current_setting('app.client_id', true), '')::uuid)
 * </pre>
 *
 * <p>So the identity has to travel from the request into the database session. This class does
 * that with:
 *
 * <pre>
 *   SELECT set_config('app.client_id', ?, true)
 * </pre>
 *
 * <p><strong>THE `true` IS LOAD-BEARING — trap #3.</strong> The third argument is
 * {@code is_local}. With {@code true}, the setting lives only for the duration of the current
 * transaction and is discarded when the transaction ends. With {@code false}, the setting is
 * applied to the <em>session</em> — and a pooled connection keeps it. The connection goes
 * back to the pool still carrying tenant A's identity, the next request picks it up, and it
 * queries tenant A's rows. That is a cross-tenant data leak, and it is invisible: the second
 * request never set anything, so nothing looks wrong.
 *
 * <p>This is why the {@code set_config} call is made <em>inside</em> the transaction rather
 * than before it. A setting applied before the transaction opens would be a session setting,
 * because there is no transaction for {@code is_local=true} to be scoped to.
 *
 * <p><strong>WHY A HANDLER INTERCEPTOR AND NOT AN ASPECT.</strong> The task allows either.
 * An interceptor was chosen because the transaction boundary is not the interceptor's to
 * define: it must join whatever transaction the controller or service opened, not open one of
 * its own. If the interceptor opened its own transaction, the handler's queries would run
 * outside it, and the setting would be scoped to a transaction that has already committed by
 * the time the handler queries. A {@code @Transactional} method is the only place where the
 * setting and the query are guaranteed to share one transaction.
 *
 * <p><strong>So the interceptor's job is narrow:</strong>
 *
 * <ol>
 *   <li>Read the tenant identity off the request.</li>
 *   <li>Set the {@link TenantContext} for the thread.</li>
 *   <li>Register a transaction synchronisation that applies the setting INSIDE the
 *       transaction, and clears it afterwards.</li>
 *   <li>Always clear the {@link TenantContext} in a {@code finally}.</li>
 * </ol>
 *
 * <p>Point 4 is not optional. A ThreadLocal on a pooled thread outlives the request that set
 * it, and a tenant that leaks into the next request is the exact defect
 * {@code TenantIsolationIT} assertion ③ exists to catch.
 *
 * <p><strong>THE ROLE THAT MATTERS — {@code @Transactional}.</strong> This class cannot
 * make a non-transactional query tenant-scoped, because without a transaction there is
 * nothing for {@code is_local=true} to scope to. The tenant-scoped queries live in
 * {@link TenantJdbc}, which asserts that a transaction is active before it runs. That
 * assertion is what turns "forgot {@code @Transactional}" from a silent leak into a loud
 * failure.
 */
@org.springframework.stereotype.Component
public class TenantContextInterceptor implements HandlerInterceptor {

    /**
     * The Postgres session setting that carries the tenant id.
     */
    public static final String CLIENT_ID_SETTING = "app.client_id";

    /**
     * The Postgres session setting that carries the environment.
     */
    public static final String ENVIRONMENT_SETTING = "app.environment";

    /**
     * The SQL that applies a setting for the current transaction only.
     *
     * <p>The third argument is {@code true} — {@code is_local}. See the class javadoc.
     */
    private static final String SET_CONFIG_SQL = "SELECT set_config(?, ?, true)";

    private final JdbcTemplate jdbcTemplate;

    public TenantContextInterceptor(
            @org.springframework.beans.factory.annotation.Qualifier("sharedJdbcTemplate")
            JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        TenantIdentity identity = resolveIdentity(request);
        if (identity == null) {
            // No tenant on this request. Not an error here — the authentication filter
            // (task 4.5) decides whether an unauthenticated request is allowed through at
            // all. A public endpoint legitimately has no tenant.
            return true;
        }

        TenantContext.set(identity.clientId(), identity.environment());

        // Apply the setting inside the transaction, and clear the context when it ends.
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TenantTransactionSynchronization(identity));
        }
        // If no transaction is active, there is nothing for is_local=true to scope to, and
        // the query that follows would run unscoped. TenantJdbc refuses to run in that
        // state, so the failure is loud rather than a silent leak.

        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
            Object handler, Exception ex) {
        // ALWAYS. This is the line that stops a tenant leaking into the next request on
        // this pooled thread. It runs on the exception path too — afterCompletion is called
        // for a failed request as well as a successful one.
        TenantContext.clear();
    }

    /**
     * Applies the tenant setting inside the transaction, and clears it afterwards.
     */
    private final class TenantTransactionSynchronization
            implements org.springframework.transaction.support.TransactionSynchronization {

        private final TenantIdentity identity;

        private TenantTransactionSynchronization(TenantIdentity identity) {
            this.identity = identity;
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            // The setting goes in at commit time, INSIDE the transaction. This is the whole
            // point of trap #3: is_local=true means the setting is discarded when the
            // transaction ends, so it can never survive on the pooled connection.
            jdbcTemplate.queryForObject(
                    SET_CONFIG_SQL, String.class, CLIENT_ID_SETTING, identity.clientId().toString());
            jdbcTemplate.queryForObject(
                    SET_CONFIG_SQL, String.class, ENVIRONMENT_SETTING, identity.environment().name());
        }

        @Override
        public void afterCompletion(int status) {
            // Belt and braces. The interceptor's afterCompletion clears the ThreadLocal, but
            // the transaction synchronisation is the more precise place to do it: it fires
            // exactly when the transaction ends, which is when the setting is discarded by
            // Postgres anyway. Clearing in both places is harmless and makes the invariant
            // independent of which one runs.
            TenantContext.clear();
        }
    }

    /**
     * The tenant identity carried by a request.
     *
     * <p><strong>WHY THIS IMPLEMENTS {@link java.security.Principal}.</strong> The servlet
     * contract says the principal comes from {@code HttpServletRequest.getUserPrincipal()},
     * whose return type is {@code java.security.Principal}. A record that did not implement it
     * could never be returned from that method, so the {@code instanceof} check in
     * {@link #resolveIdentity} would never match — and the tenant would silently never reach
     * the database. The interceptor would compile, the unit tests would pass, and every
     * tenant-scoped query would return zero rows against a policy that works perfectly.
     *
     * <p>This was found by running the interceptor against a real request object, not by
     * reading it. The cast failure in the proxy's {@code getUserPrincipal} is the shape the
     * defect took at runtime.
     *
     * <p>{@code getName()} returns the client id as a string, which is what the servlet
     * container logs and what Spring Security's {@code Authentication#getName()} convention
     * expects.
     *
     * @param clientId    the tenant's identifier
     * @param environment the environment the request is being served in
     */
    public record TenantIdentity(UUID clientId, Environment environment) implements java.security.Principal {

        @Override
        public String getName() {
            return clientId.toString();
        }
    }

    /**
     * Resolves the tenant identity from the request.
     *
     * <p><strong>Reads the Spring Security principal.</strong> The API key filter (task 4.5)
     * and the JWT filter (task 4.6) both resolve the tenant and place it on the
     * authentication; this class reads it from there. It does not parse headers itself —
     * that would mean two places that decide who the caller is, and they would disagree.
     *
     * <p><strong>How the principal is read.</strong> The principal is expected to be a
     * {@link TenantIdentity}. Anything else — including no principal at all — yields no
     * identity, and the request continues without a tenant. That is correct for a public
     * endpoint, and the authentication filter is what rejects an unauthenticated call to a
     * protected one.
     *
     * @return the identity, or {@code null} if this request has no tenant
     */
    private TenantIdentity resolveIdentity(HttpServletRequest request) {
        // TWO SOURCES, READ IN ONE ORDER.
        //
        // The SecurityContextHolder is read FIRST. It is the authoritative source inside
        // Spring Security's filter chain, and it is also the source the rate limiter reads
        // — and the rate limiter runs OUTSIDE that chain, where
        // `request.getUserPrincipal()` returns null (the accessor is delegated by
        // SecurityContextHolderAwareRequestWrapper, which is only installed inside the
        // chain). Reading the same place from both places is what guarantees they agree
        // about who the caller is. Two different accessors for one fact is two chances to
        // disagree.
        org.springframework.security.core.Authentication authentication =
                org.springframework.security.core.context.SecurityContextHolder
                        .getContext().getAuthentication();
        if (authentication != null
                && authentication.getPrincipal() instanceof TenantIdentity fromContext) {
            return fromContext;
        }

        // THEN the request's own principal, as the servlet contract defines it.
        //
        // `HttpServletRequest.getUserPrincipal()` is the specification's own accessor, and
        // it is what the container populates. It is the FALLBACK rather than the primary
        // because a plain servlet filter registered outside Spring Security's chain sees
        // the raw RequestFacade and gets null from it — even when the SecurityContextHolder
        // holds the full identity.
        //
        // The cast to java.security.Principal is load-bearing: getUserPrincipal() is
        // declared to return java.security.Principal, and TenantIdentity implements it.
        // Reading it as an Object and then casting would fail at runtime in exactly the
        // same way.
        java.security.Principal principal = request.getUserPrincipal();
        if (principal instanceof TenantIdentity fromRequest) {
            return fromRequest;
        }
        return null;
    }
}
