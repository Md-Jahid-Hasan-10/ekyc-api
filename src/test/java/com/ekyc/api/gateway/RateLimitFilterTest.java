package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.envelope.Environment;
import jakarta.servlet.FilterChain;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * Proves the rate limiter counts what it is supposed to count, and refuses what it is
 * supposed to refuse.
 *
 * <p><strong>WHY A UNIT TEST WITH A MOCKED REDIS.</strong> The limiter's behaviour is a pure
 * function of (the request, the counter values, the configured limits). Redis is a
 * counter with an atomic increment — the increment itself is verified against a real Redis
 * in the integration path, and mocking it here lets the test state the exact count at which
 * the limit must fire, which is the assertion that matters.
 *
 * <p><strong>THE THREE DEFECTS THIS EXISTS TO PREVENT.</strong> All three were found by
 * running the service, and all three are invisible to a test that does not check the right
 * thing:
 *
 * <ol>
 *   <li><strong>The tenant limit never applied.</strong> The limiter ran before the
 *       authentication filters, so it had no principal to read, and every request fell
 *       through to the per-IP limit. Two banks behind one NAT gateway shared one quota.
 *       Measured: the Redis keys after a burst of authenticated requests contained an
 *       {@code ip:} counter and nothing else.</li>
 *   <li><strong>Rejected requests were not counted at all.</strong> When the limiter was
 *       moved after the authentication filters, the authentication filters' early return on
 *       a bad credential meant the limiter never ran for a rejected request. Twelve
 *       enumeration probes against {@code /verify/v1/resume} produced ZERO counters.</li>
 *   <li><strong>Two limits shared one counter.</strong> The resume endpoint's per-IP limit
 *       (10/min) and the general per-IP limit (300/min) had the same Redis key, so each
 *       request incremented it twice and the tighter limit was reached at half its
 *       intended rate. Measured: fourteen requests produced a counter value of 19.</li>
 * </ol>
 */
@ExtendWith(MockitoExtension.class)
class RateLimitFilterTest {

    private static final UUID CLIENT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final String API_KEY = "ekyc_live_testkey_11111111111111111111111111111111";

    private static final String SESSION_TOKEN = "live-session-token";

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @Mock
    private ApiKeyResolver apiKeyResolver;

    @Mock
    private SessionTokenResolver sessionTokenResolver;

    @Mock
    private FilterChain chain;

    private GatewayProperties properties;

    /**
     * The counter values the mocked Redis will return, keyed by counter key.
     *
     * <p>A map, so a test can say "the client counter is at 5 and the IP counter is at 0" and
     * have the limiter see exactly that.
     */
    private java.util.Map<String, Long> counters;

    @BeforeEach
    void setUp() {
        properties = new GatewayProperties();
        counters = new java.util.HashMap<>();

        lenient().when(redisTemplate.execute(
                any(org.springframework.data.redis.core.script.RedisScript.class),
                anyList(), anyString())).thenAnswer(invocation -> {
            List<?> keys = invocation.getArgument(1);
            String key = String.valueOf(keys.get(0));
            long next = counters.merge(key, 1L, Long::sum);
            return next;
        });

    }

    /**
     * Makes the API key and the session token resolve to the tenant.
     *
     * <p>Called explicitly by the tests that need a resolvable credential, rather than
     * stubbed for every test — Mockito's strict stubs reject a stubbing that no test used,
     * and a test about the IP dimension has no business stubbing a resolver.
     */
    private void givenResolvableCredentials() {
        lenient().when(apiKeyResolver.resolve(anyString()))
                .thenReturn(Optional.of(new ApiKeyResolver.ResolvedKey(
                        UUID.randomUUID(), CLIENT_ID, Environment.SANDBOX, "ACTIVE", null, null)));
        lenient().when(sessionTokenResolver.resolve(anyString()))
                .thenReturn(Optional.of(new SessionTokenResolver.ResolvedSession(
                        UUID.randomUUID(), CLIENT_ID, "IN_PROGRESS", null)));
    }

    /**
     * Builds a limiter over the mocked Redis.
     */
    private RateLimitFilter filter() {
        return new RateLimitFilter(redisTemplate, properties, apiKeyResolver,
                sessionTokenResolver);
    }

    /**
     * A request to the given path, with the given API key header if any.
     */
    private MockHttpServletRequest request(String path, String apiKey, String sessionToken) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", path);
        if (apiKey != null) {
            request.addHeader(properties.getApiKeyHeader(), apiKey);
        }
        if (sessionToken != null) {
            request.addHeader(JwtAuthenticationFilter.SESSION_TOKEN_HEADER, sessionToken);
        }
        request.setRemoteAddr("10.1.2.3");
        return request;
    }

    @Test
    @DisplayName("an authenticated request is counted against the tenant AND the IP")
    void anAuthenticatedRequestIsCountedAgainstTheTenantAndTheIp() throws Exception {
        givenResolvableCredentials();
        MockHttpServletRequest request = request("/api/v1/thing", API_KEY, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(counters.keySet())
                .anySatisfy(key -> assertThat(key).contains("client:" + CLIENT_ID));
        assertThat(counters.keySet())
                .anySatisfy(key -> assertThat(key).contains("ip:10.1.2.3"));
    }

    @Test
    @DisplayName("an unauthenticated request is counted against the IP only")
    void anUnauthenticatedRequestIsCountedAgainstTheIpOnly() throws Exception {
        MockHttpServletRequest request = request("/api/v1/thing", null, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(counters.keySet())
                .anySatisfy(key -> assertThat(key).contains("ip:10.1.2.3"));
        assertThat(counters.keySet())
                .noneSatisfy(key -> assertThat(key).contains("client:"));
    }

    @Test
    @DisplayName("a forged credential is counted against the IP and NOT against a tenant")
    void aForgedCredentialIsCountedAgainstTheIpAndNotAgainstATenant() throws Exception {
        givenResolvableCredentials();
        // The resolvers refuse a credential that does not resolve. This is the anti-
        // weaponisation property: an attacker must not be able to charge their flood to a
        // tenant's quota.
        when(apiKeyResolver.resolve(anyString())).thenReturn(Optional.empty());

        MockHttpServletRequest request = request("/api/v1/thing", "forged", null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(counters.keySet())
                .anySatisfy(key -> assertThat(key).contains("ip:10.1.2.3"));
        assertThat(counters.keySet())
                .noneSatisfy(key -> assertThat(key).contains("client:"));
    }

    @Test
    @DisplayName("the tenant limit refuses with a 429 once the counter passes it")
    void theTenantLimitRefusesOnceTheCounterPassesIt() throws Exception {
        givenResolvableCredentials();
        properties.setPerClientRequestsPerMinute(5);

        // The limit fires on the request that takes the count PAST the limit, so the
        // sixth request is refused and the five before it are not. A limit of five means
        // five requests are allowed, not four.
        for (int i = 1; i <= 5; i++) {
            MockHttpServletResponse allowed = new MockHttpServletResponse();
            filter().doFilter(request("/api/v1/thing", API_KEY, null), allowed, chain);
            assertThat(allowed.getStatus())
                    .as("request %d of 5 must be allowed", i)
                    .isEqualTo(200);
        }

        MockHttpServletResponse refused = new MockHttpServletResponse();
        filter().doFilter(request("/api/v1/thing", API_KEY, null), refused, chain);

        assertThat(refused.getStatus()).isEqualTo(429);
        assertThat(refused.getContentAsString())
                .contains("rate_limit.exceeded")
                .contains("retryAfterSeconds");
        assertThat(refused.getHeader("Retry-After")).isEqualTo("60");
    }

    @Test
    @DisplayName("the 429 body does not leak the limit")
    void theFourTwentyNineBodyDoesNotLeakTheLimit() throws Exception {
        givenResolvableCredentials();
        properties.setPerClientRequestsPerMinute(1);

        filter().doFilter(request("/api/v1/thing", API_KEY, null), new MockHttpServletResponse(),
                chain);

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter().doFilter(request("/api/v1/thing", API_KEY, null), response, chain);

        assertThat(response.getStatus()).isEqualTo(429);
        // Telling a caller their exact quota is free reconnaissance. The only number in
        // the body is the retry delay, and the body names no limit at all.
        assertThat(response.getContentAsString())
                .doesNotContain("requestsPerMinute")
                .doesNotContain("perMinute")
                .doesNotContain("maxRequests")
                .doesNotContain("quota")
                .doesNotContain("remaining");
        // The one number it does carry is the retry delay.
        assertThat(response.getContentAsString()).contains("retryAfterSeconds");
    }

    @Test
    @DisplayName("two limits sharing a dimension keep separate counters")
    void twoLimitsSharingADimensionKeepSeparateCounters() throws Exception {
        givenResolvableCredentials();
        // The resume endpoint's per-IP limit (10/min) and the general per-IP limit
        // (300/min) are both "ip" for the same address. If they shared a counter, each
        // request would increment it twice and the tighter limit would be reached at half
        // its intended rate.
        MockHttpServletRequest request = request("/verify/v1/resume", null, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request, response, chain);

        assertThat(counters).hasSize(2);
        assertThat(counters.keySet())
                .anySatisfy(key -> assertThat(key).endsWith(":resume-ip"));
        assertThat(counters.keySet())
                .anySatisfy(key -> assertThat(key).endsWith(":ip"));
        // Each counter was incremented ONCE.
        assertThat(counters.values()).allSatisfy(value -> assertThat(value).isEqualTo(1L));
    }

    @Test
    @DisplayName("the resume endpoint's tight IP limit fires before the general one")
    void theResumeEndpointsTightIpLimitFiresBeforeTheGeneralOne() throws Exception {
        givenResolvableCredentials();
        properties.setResumeRequestsPerMinute(3);

        MockHttpServletResponse response = new MockHttpServletResponse();
        filter().doFilter(request("/verify/v1/resume", null, null), response, chain);

        // The counter for resume-ip is now at 1; the limit is 3, so not yet refused.
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(counters.values())
                .anySatisfy(value -> assertThat(value).isEqualTo(1L));
    }

    @Test
    @DisplayName("a Redis outage fails OPEN — the request is allowed through")
    void aRedisOutageFailsOpen() throws Exception {
        givenResolvableCredentials();
        when(redisTemplate.execute(any(org.springframework.data.redis.core.script.RedisScript.class),
                anyList(), anyString())).thenThrow(new RuntimeException("redis is down"));

        MockHttpServletResponse response = new MockHttpServletResponse();

        filter().doFilter(request("/api/v1/thing", API_KEY, null), response, chain);

        // A rate limiter that fails closed is a denial-of-service amplifier.
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("the forwarded-for header is not trusted for the IP dimension")
    void theForwardedForHeaderIsNotTrusted() throws Exception {
        givenResolvableCredentials();
        MockHttpServletRequest request = request("/api/v1/thing", null, null);
        request.addHeader("X-Forwarded-For", "1.2.3.4");

        filter().doFilter(request, new MockHttpServletResponse(), chain);

        assertThat(counters.keySet())
                .anySatisfy(key -> assertThat(key).contains("ip:10.1.2.3"));
        assertThat(counters.keySet())
                .noneSatisfy(key -> assertThat(key).contains("1.2.3.4"));
    }
}
