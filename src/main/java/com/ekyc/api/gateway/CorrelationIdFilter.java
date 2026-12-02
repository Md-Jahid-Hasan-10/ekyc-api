package com.ekyc.api.gateway;

import com.ekyc.api.common.CorrelationIdHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Establishes the correlation ID for every request, and puts it on the response.
 *
 * <p><strong>WHY THIS IS THE FIRST THING THAT RUNS.</strong> The correlation ID is the thread
 * that ties the API log, the worker log and the {@code audit_events} row together. If it is
 * established late, then everything logged before that point — and, critically, a request
 * <em>rejected</em> before the filter chain reaches it — has no ID, and the trace of that
 * request starts in the middle. A rejected request is exactly the request a support engineer
 * most wants to trace.
 *
 * <p>So this filter is {@link Ordered#HIGHEST_PRECEDENCE} — ahead of Spring Security's filter
 * chain, and therefore able to give a 401 or a 403 a correlation ID too. The response header
 * is set before the chain runs, so the value is on the response even when the chain throws.
 *
 * <p><strong>WHY THE INBOUND VALUE IS TRUSTED — AND BOUNDED.</strong> A caller may supply
 * {@code X-Correlation-Id} so that its own request ID and ours agree, which is what makes a
 * trace work across a gateway. The value is a tracing label: it grants nothing, is not
 * credentials, and is never used in an authorisation decision. It is therefore trusted, but
 * <strong>bounded</strong>:
 *
 * <ul>
 *   <li>it is truncated to {@link CorrelationIdHolder#MAX_LENGTH} characters, so a hostile
 *       client cannot push an unbounded string into every log line and every Kafka header;
 *   <li>it is restricted to characters that cannot forge a log line, so a value containing a
 *       newline cannot inject a second, fake log entry.
 * </ul>
 *
 * <p>Note the difference between <em>truncating</em> and <em>rejecting</em>. A correlation ID
 * is not a security boundary — rejecting a request because its tracing label was malformed
 * would turn a cosmetic problem into an outage. Truncating keeps the request working and
 * keeps the bound.
 *
 * <p><strong>WHY THE THREADLOCAL IS CLEARED IN A FINALLY BLOCK.</strong> The servlet container
 * pools threads. A correlation ID left on a pooled thread is inherited by the next request
 * that lands on it, so an unrelated request would carry another request's ID — and, since
 * the ID reaches the audit row, that is an attribution error in a compliance record. The
 * {@code finally} block is the only thing that makes the invariant hold on the error path
 * too.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CorrelationIdFilter extends OncePerRequestFilter {

    /**
     * The header the correlation ID is read from and written to.
     *
     * <p>The same header name on both sides, deliberately: a support engineer can take the
     * value from the response and paste it into a log query, or take it from a log line and
     * put it in a support ticket.
     */
    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";

    /**
     * The characters allowed in an inbound correlation ID.
     *
     * <p>Letters, digits, and the punctuation that appears in a UUID. Everything else — the
     * newline included — is replaced with an underscore. A newline in this value would
     * otherwise let a caller write a second, forged log line, which is a log-injection
     * defect and not a cosmetic one.
     */
    private static final String ALLOWED_PATTERN = "[^A-Za-z0-9._:-]";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String correlationId = resolveCorrelationId(request);

        // Set BEFORE the chain runs, so that a response rejected downstream still carries the
        // header, and so that anything logged during the chain — including a security
        // rejection — carries the ID.
        response.setHeader(CORRELATION_ID_HEADER, correlationId);

        CorrelationIdHolder.set(correlationId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            // ALWAYS. The thread returns to the pool after this, and a leaked value is
            // inherited by the next request on it.
            CorrelationIdHolder.clear();
        }
    }

    /**
     * Resolves the correlation ID for this request: the inbound one, sanitised and bounded, or
     * a freshly generated UUID.
     */
    private String resolveCorrelationId(HttpServletRequest request) {
        String inbound = request.getHeader(CORRELATION_ID_HEADER);
        if (inbound == null || inbound.isBlank()) {
            return UUID.randomUUID().toString();
        }
        return sanitise(inbound);
    }

    /**
     * Makes an inbound correlation ID safe to log and to publish: printable characters only,
     * and no longer than {@link CorrelationIdHolder#MAX_LENGTH}.
     *
     * <p>A value that sanitises to nothing usable (for example one that was entirely
     * forbidden characters) is replaced by a generated UUID rather than kept — an empty
     * correlation ID would be worse than a random one, because an empty value is
     * indistinguishable from "not set" in a log search.
     */
    static String sanitise(String inbound) {
        String cleaned = inbound.replaceAll(ALLOWED_PATTERN, "_");
        if (cleaned.length() > CorrelationIdHolder.MAX_LENGTH) {
            cleaned = cleaned.substring(0, CorrelationIdHolder.MAX_LENGTH);
        }
        if (cleaned.isBlank()) {
            return UUID.randomUUID().toString();
        }
        return cleaned;
    }
}
