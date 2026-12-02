package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.common.CorrelationIdHolder;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Proves the correlation-ID filter establishes, bounds and publishes the correlation ID.
 *
 * <p><strong>WHY A UNIT TEST.</strong> The filter's whole behaviour is a pure function of
 * the request header, the ThreadLocal and the response header. There is no database, no
 * security chain and no container involved, so an integration test would prove less and cost
 * more.
 *
 * <p><strong>THE THREE DEFECTS THIS EXISTS TO PREVENT.</strong>
 *
 * <ol>
 *   <li><strong>An unbounded inbound value.</strong> The correlation ID is a tracing label,
 *       not a security boundary — so a malformed one must not fail the request. But it must
 *       be bounded, or a client can push an arbitrary-length string into every log line and
 *       every Kafka header downstream.</li>
 *   <li><strong>Log injection.</strong> A newline in the inbound value would let a caller
 *       write a second, forged log line. The sanitiser replaces anything outside a safe
 *       character set with an underscore.</li>
 *   <li><strong>A leaked ThreadLocal.</strong> The servlet container pools threads. An
 *       ID left on a pooled thread is inherited by the next request that lands on it, and
 *       that ID ends up on the audit row — so it would attribute one request's events to
 *       another.</li>
 * </ol>
 */
class CorrelationIdFilterTest {

    private final CorrelationIdFilter filter = new CorrelationIdFilter();

    @AfterEach
    void clearTheThread() {
        CorrelationIdHolder.clear();
    }

    @Test
    @DisplayName("an inbound correlation ID is used as-is and published on the response")
    void anInboundCorrelationIdIsUsedAsIs() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, "known-id-123");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chainThatRecordsTheThreadLocal());

        assertThat(response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER))
                .isEqualTo("known-id-123");
        // The holder is CLEARED once the chain returns — that is the contract, and it is
        // what stops a pooled thread carrying this request's ID into the next one. The
        // chain above proved the ID was established while the request was in flight.
        assertThat(CorrelationIdHolder.get()).isNull();
    }

    @Test
    @DisplayName("a request with no inbound correlation ID gets a generated one")
    void aRequestWithNoInboundCorrelationIdGetsAGeneratedOne() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chainThatRecordsTheThreadLocal());

        String published = response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        assertThat(published).isNotBlank();
        // A generated UUID, not a blank and not a literal placeholder.
        assertThat(published).isNotEqualTo(CorrelationIdFilter.CORRELATION_ID_HEADER);
    }

    @Test
    @DisplayName("two requests with no inbound correlation ID get DIFFERENT ones")
    void twoRequestsGetDifferentGeneratedIds() throws Exception {
        MockHttpServletRequest first = new MockHttpServletRequest();
        MockHttpServletResponse firstResponse = new MockHttpServletResponse();
        filter.doFilter(first, firstResponse, chainThatRecordsTheThreadLocal());

        MockHttpServletRequest second = new MockHttpServletRequest();
        MockHttpServletResponse secondResponse = new MockHttpServletResponse();
        filter.doFilter(second, secondResponse, chainThatRecordsTheThreadLocal());

        assertThat(firstResponse.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER))
                .isNotEqualTo(secondResponse.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER));
    }

    @Test
    @DisplayName("an inbound value longer than the cap is truncated, and the request still succeeds")
    void anOverlongInboundValueIsTruncated() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, "x".repeat(500));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chainThatRecordsTheThreadLocal());

        assertThat(response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER))
                .hasSize(CorrelationIdHolder.MAX_LENGTH);
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("a newline in the inbound value cannot forge a second log line")
    void aNewlineInTheInboundValueCannotForgeASecondLogLine() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader(CorrelationIdFilter.CORRELATION_ID_HEADER, "legit\n{\"forged\":true}");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chainThatRecordsTheThreadLocal());

        String published = response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER);
        assertThat(published)
                .as("a newline in a tracing label is a log-injection vector")
                .doesNotContain("\n")
                .doesNotContain("\r");
    }

    @Test
    @DisplayName("the ThreadLocal is cleared after the chain, even when the chain throws")
    void theThreadLocalIsClearedEvenWhenTheChainThrows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain throwing = (req, res) -> {
            throw new IllegalStateException("the controller blew up");
        };

        try {
            filter.doFilter(request, response, throwing);
        } catch (Exception e) {
            // The exception is the point; the assertion below is the contract.
        }

        assertThat(CorrelationIdHolder.get())
                .as("a pooled thread that kept the failed request's ID would attribute the "
                        + "NEXT request's audit row to the failed one")
                .isNull();
    }

    @Test
    @DisplayName("the response header is set even when the chain throws")
    void theResponseHeaderIsSetEvenWhenTheChainThrows() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain throwing = (req, res) -> {
            throw new IllegalStateException("the controller blew up");
        };

        try {
            filter.doFilter(request, response, throwing);
        } catch (Exception e) {
            // The exception is the point; the assertion below is the contract.
        }

        assertThat(response.getHeader(CorrelationIdFilter.CORRELATION_ID_HEADER))
                .as("a rejected request is exactly the request a support engineer most wants "
                        + "to trace, so it must still carry the ID")
                .isNotBlank();
    }

    /**
     * A chain that asserts the correlation ID is established <em>while the request is in
     * flight</em>, and records what it saw.
     *
     * <p>Asserting inside the chain rather than after it is deliberate: the whole point of
     * the filter is that the ID is available to everything downstream, and a check made
     * after the chain returns would pass even if the filter set the ID too late.
     */
    private static FilterChain chainThatRecordsTheThreadLocal() {
        return (request, response) -> {
            assertThat(CorrelationIdHolder.get())
                    .as("the correlation ID must be established BEFORE the rest of the "
                            + "chain runs — anything logged before that point would have no ID")
                    .isNotBlank();
            assertThat(MDC.get(CorrelationIdHolder.MDC_KEY)).isNotBlank();
        };
    }
}
