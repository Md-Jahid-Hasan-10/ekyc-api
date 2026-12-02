package com.ekyc.api.gateway;

import com.ekyc.api.common.TenantContext;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.envelope.Environment;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Authenticates the bank's server-to-server calls with an API key.
 *
 * <p><strong>WHAT IT DOES.</strong> Reads {@code X-API-Key}, resolves it to a tenant, and puts
 * that tenant on the request — as the Spring Security principal and in the {@link
 * TenantContext}. Everything downstream then runs as that tenant: the RLS policies read the
 * tenant from the database session, and the tenant-scoped queries are qualified by it.
 *
 * <p><strong>WHY THE PRINCIPAL IS A {@link TenantIdentity}.</strong> Because that is what
 * {@code TenantContextInterceptor} reads. The interceptor resolves the tenant from
 * {@code request.getUserPrincipal()}, and the two have to agree on the type — if the filter
 * put something else there, the interceptor would find no tenant, and every tenant-scoped
 * query would silently return zero rows against a policy that works perfectly. The
 * interceptor's javadoc records the shape this defect took at runtime.
 *
 * <p><strong>WHY EVERY FAILURE IS THE SAME 401.</strong> An unknown key, an expired key, a
 * revoked key, a key past its grace window and a key for the wrong environment all produce
 * one answer: "the credentials presented are not valid". A caller that could distinguish
 * "this key was revoked" from "this key does not exist" could enumerate the key space and
 * learn which keys are real. The distinction is kept in the LOG, where the operator needs it
 * and the attacker cannot read it.
 *
 * <p><strong>WHY THE FAILURE IS 401 AND NOT 403.</strong> A 403 says "I know who you are and
 * you may not do this". A 401 says "I do not know who you are". A key that does not resolve
 * is the second — and returning 403 would tell a caller with a perfectly good key that the
 * key was recognised, which is information a caller should only get from a valid credential.
 *
 * <p><strong>WHY IT DOES NOT TOUCH THE TENANT CONTEXT DIRECTLY.</strong> It puts the
 * principal on the request and leaves the {@link TenantContext} to the interceptor. Two places
 * setting the tenant would be two places that could disagree about it.
 */
public class ApiKeyAuthenticationFilter extends OncePerRequestFilter {

    private final ApiKeyResolver resolver;

    private final GatewayProperties properties;

    public ApiKeyAuthenticationFilter(ApiKeyResolver resolver, GatewayProperties properties) {
        this.resolver = resolver;
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String presentedKey = request.getHeader(properties.getApiKeyHeader());

        Optional<ApiKeyResolver.ResolvedKey> resolved = resolver.resolve(presentedKey);

        if (resolved.isEmpty()) {
            // The reason is NOT in the response. The caller learns only that the
            // credentials were not accepted.
            writeUnauthorized(response);
            return;
        }

        ApiKeyResolver.ResolvedKey key = resolved.get();

        TenantIdentity identity = new TenantIdentity(key.clientId(), key.environment());

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(identity, null, java.util.List.of());
        authentication.setDetails(key.id());
        SecurityContextHolder.getContext().setAuthentication(authentication);

        try {
            filterChain.doFilter(request, response);
        } finally {
            // The SecurityContext is cleared by Spring Security's own filter at the end of
            // the chain. The TenantContext is cleared by the interceptor's afterCompletion.
            // Neither is cleared here, because this filter may run before the interceptor
            // has ever set them.
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * Writes the 401.
     *
     * <p>The body is the standard envelope — the same shape every other failure returns —
     * because the bank's integration unwraps one shape. The message says nothing about which
     * check failed.
     */
    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return;
        }

        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        String body = """
                {"data":null,"error":{"code":"auth.invalid_credentials",\
                "message":"The credentials presented are not valid.","details":{}},"requestId":%s}
                """.formatted(com.ekyc.api.common.CorrelationIdHolder.getOrCreate());

        response.getWriter().write(body);
    }
}
