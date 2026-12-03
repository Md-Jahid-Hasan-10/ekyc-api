package com.ekyc.api.session.idempotency;

import com.ekyc.api.session.SessionService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the idempotency module's session creator.
 *
 * <p><strong>WHY THE CREATOR IS A BEAN AND NOT A DIRECT CALL TO {@link
 * SessionService}.</strong> The idempotency service needs to create a session INSIDE the
 * tenant scope it opens, and it needs that creation to share the scope's transaction. A
 * direct dependency on {@code SessionService} would mean calling {@code create()} — which
 * opens a scope of its own — and the second scope would put the session's writes on a
 * second connection, where the tenant setting is not in place.
 *
 * <p>So the bean is a lambda over {@link SessionService#createWithinScope}, which
 * explicitly does NOT open a scope. The wiring is in one place, and the choice is visible
 * at the point where it matters.
 *
 * <p><strong>THE BEAN IS PACKAGE-PRIVATE TO THE CONFIGURATION, NOT PUBLIC.</strong> Nothing
 * outside this package has any business supplying a session creator — the only caller is
 * the idempotency service, and it is constructed by Spring.
 */
@Configuration
public class IdempotencyConfiguration {

    /**
     * The session creator the idempotency service wraps.
     *
     * @param sessionService the session module's service
     * @return the creator, which runs INSIDE the caller's scope
     */
    @Bean
    public IdempotencyService.SessionCreator idempotentSessionCreator(
            SessionService sessionService) {
        return sessionService::createWithinScope;
    }
}
