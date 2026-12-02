package com.ekyc.api.gateway;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires the per-tenant CSP interceptor.
 *
 * <p><strong>WHY THIS IS A SEPARATE CLASS AND NOT TWO MORE {@code @Bean} METHODS ON
 * {@link GatewayConfiguration}.</strong> Those methods were there first, and they made the
 * context fail to start. The failure was:
 *
 * <pre>
 *   Error creating bean with name 'gatewayConfiguration':
 *   Unsatisfied dependency expressed through constructor parameter 1
 *   Caused by: BeanCurrentlyInCreationException: Error creating bean with name
 *   'gatewayConfiguration': Requested bean is currently in creation: Is there an
 *   unresolvable circular reference or an asynchronous initialization dependency?
 * </pre>
 *
 * <p>The cycle is worth stating precisely, because the message does not name it and a
 * reader would not guess it from the stack trace:
 *
 * <ol>
 *   <li>Spring needs a {@link GatewayConfiguration} instance to call its {@code @Bean}
 *       methods — a {@code @Configuration} class is instantiated first, and its {@code @Bean}
 *       methods are invoked on that instance.</li>
 *   <li>But {@link GatewayConfiguration}'s CONSTRUCTOR asks for a
 *       {@link FrameAncestorsInterceptor}.</li>
 *   <li>And the {@link FrameAncestorsInterceptor} was a {@code @Bean} method ON
 *       {@link GatewayConfiguration}.</li>
 * </ol>
 *
 * <p>So: to build the interceptor, Spring must build the configuration class; to build the
 * configuration class, Spring must build the interceptor. The bean is "currently in
 * creation" and the container refuses to guess.
 *
 * <p><strong>THE LESSON, AND IT IS THE SAME LESSON AS THE {@code @Configuration} CLASS'S OWN
 * BEANS.</strong> A {@code @Bean} method on a class that is also injected as a constructor
 * dependency is a cycle whenever the bean's own dependencies reach back into the
 * configuration class. Moving the two beans OUT — so that {@link GatewayConfiguration}
 * CONSUMES them and does not PRODUCE them — breaks the cycle at the only place it can be
 * broken, and it does so without weakening any of the beans' contracts.
 *
 * <p>Nothing is lost by the move. The bean names are unchanged, so any
 * {@code @Qualifier("frameAncestorsInterceptor")} still resolves. The interceptor is still
 * an MVC interceptor for exactly the reason it was before — it needs the tenant, and the
 * tenant is established by the {@code TenantContextInterceptor} inside the dispatcher.
 */
@Configuration
public class FrameAncestorsConfiguration {

    /**
     * The resolver that reads a tenant's configured frame origins.
     *
     * <p>The lookup is a plain tenant-scoped query — the tenant IS known by the time this
     * runs, so the table's RLS policy applies normally and no SECURITY DEFINER function is
     * needed.
     *
     * @param clientJdbcTemplate the client schema's template
     * @return the resolver
     */
    @Bean
    public FrameOriginSettingsResolver frameOriginSettingsResolver(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate) {
        return new FrameOriginSettingsResolver(clientJdbcTemplate);
    }

    /**
     * The interceptor that sets the CSP header.
     *
     * <p><strong>WHY IT IS AN INTERCEPTOR AND NOT A FILTER.</strong> It needs the tenant, and
     * the tenant is established by the {@code TenantContextInterceptor} — which is an MVC
     * interceptor for a reason (the {@code set_config(..., true)} has to be scoped to the
     * transaction). So this one runs inside the dispatcher too, immediately after it.
     *
     * <p>It writes the header in {@code postHandle}, which is AFTER the handler has run. That
     * matters: a handler may set its own headers, and a CSP written before the handler ran
     * could be overwritten by it.
     *
     * @param resolver the frame-origin resolver
     * @return the interceptor
     */
    @Bean
    public FrameAncestorsInterceptor frameAncestorsInterceptor(
            FrameOriginSettingsResolver resolver) {
        return new FrameAncestorsInterceptor(resolver);
    }
}
