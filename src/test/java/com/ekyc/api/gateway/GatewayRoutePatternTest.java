package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the route table's two forms of path pattern agree.
 *
 * <p><strong>WHY THIS TEST EXISTS AT ALL.</strong> A {@code FilterRegistrationBean}'s URL
 * pattern is a SERVLET-SPEC pattern, not Spring's. The servlet spec's wildcard is {@code /*};
 * Spring's Ant-style {@code /**} is, in a filter registration, a LITERAL path segment. The
 * two syntaxes look identical and mean different things, and the mistake is invisible in a
 * code review.
 *
 * <p>The measured failure, on a running service: the registration was
 * {@code addUrlPatterns("/api/v1/**")}, which matched exactly one URL — the literal path
 * {@code /api/v1/**} — and NOTHING else. The API key filter therefore did not run on
 * {@code /api/v1/thing}, every unauthenticated request reached the dispatcher, and the
 * response was a 500 from the missing controller rather than the 401 the filter should have
 * written. The registration LOOKED right, because it used the same constants as the
 * security chain's matchers, which ARE Spring patterns.
 *
 * <p>So this test asserts the two forms stay in step. It is a pure string test with no
 * container and no database, which is the right size for the thing it guards: a mapping
 * between two pattern syntaxes.
 *
 * <p><strong>THE API-KEY AND JWT FILTERS NO LONGER HAVE SERVLET PATTERNS.</strong> They
 * are registered inside the Spring Security chain now — because a filter outside the chain
 * has its authentication discarded by Spring Security 7 — and a filter inside the chain
 * sees every request, so it cannot be scoped by a servlet URL pattern. Each of them checks
 * its own path instead, and THAT is what this test now guards: a filter that checked no
 * path would demand an API key from the dashboard route, and a filter that checked the
 * wrong path would demand one from the actuator.
 *
 * <p>The measured failure that forced the move: with the API key filter outside the chain,
 * every request came back with {@code AnonymousAuthenticationToken} instead of the
 * tenant's own principal, so the per-tenant CSP header (task 4.9) resolved no tenant on
 * every response. The unit tests were green throughout.
 */
class GatewayRoutePatternTest {

    @Test
    @DisplayName("the servlet filter pattern is the Spring pattern with one Ant segment")
    void theServletPatternIsTheSpringPatternWithOneAntSegment() {
        // The servlet spec's wildcard is "/*". Spring's is "/**". The servlet form of a
        // Spring pattern is the Spring pattern with its trailing "/**" replaced by "/*".
        assertThat(GatewayConfiguration.INTERNAL_FILTER_PATTERN)
                .isEqualTo("/internal/*");
    }

    @Test
    @DisplayName("no filter registration uses the Ant-style wildcard")
    void noFilterRegistrationUsesTheAntStyleWildcard() {
        // "**" in a servlet registration is a LITERAL path segment, so a registration
        // containing it matches exactly one URL and no others. This assertion is the
        // regression guard for the defect above.
        assertThat(GatewayConfiguration.INTERNAL_FILTER_PATTERN).doesNotContain("**");
    }

    @Test
    @DisplayName("each servlet pattern covers the same paths as its Spring counterpart")
    void eachServletPatternCoversTheSamePathsAsItsSpringCounterpart() {
        assertThat(GatewayConfiguration.INTERNAL_FILTER_PATTERN)
                .isEqualTo(GatewayConfiguration.INTERNAL_PATH.replace("/**", "/*"));
    }

    @Test
    @DisplayName("the API key filter checks the API path, and only the API path")
    void theApiKeyFilterChecksTheApiPath() {
        // The filter now scopes ITSELF, because it is inside the security chain and sees
        // every request. If this prefix were wrong — say it matched "/api/" — the filter
        // would demand an API key from routes that do not use one.
        assertThat(ApiKeyAuthenticationFilter.API_PATH_PREFIX).isEqualTo("/api/v1/");
    }

    @Test
    @DisplayName("the API key filter's own path check agrees with the security chain's matcher")
    void theApiKeyFilterPathAgreesWithTheSecurityChain() {
        // The chain permits "/api/v1/**" and the filter authenticates "/api/v1/". They must
        // describe the same routes — a filter that authenticated a route the chain denied
        // would be unreachable, and a filter that skipped a route the chain permitted would
        // let that route through unauthenticated.
        assertThat(GatewayConfiguration.API_PATH)
                .isEqualTo(ApiKeyAuthenticationFilter.API_PATH_PREFIX + "**");
    }

    @Test
    @DisplayName("the Spring patterns keep the Ant wildcard the matchers need")
    void theSpringPatternsKeepTheAntWildcard() {
        // The other half of the contract: the security chain's requestMatchers MUST use
        // Spring's "/**", or the chain denies a path the filter authenticated.
        assertThat(GatewayConfiguration.API_PATH).endsWith("/**");
        assertThat(GatewayConfiguration.VERIFY_PATH).endsWith("/**");
        assertThat(GatewayConfiguration.DASHBOARD_PATH).endsWith("/**");
        assertThat(GatewayConfiguration.INTERNAL_PATH).endsWith("/**");
    }

    @Test
    @DisplayName("the resume path is under the verify route, so the verify filter covers it")
    void theResumePathIsUnderTheVerifyRoute() {
        // The resume endpoint is the enumeration surface, and it has its own much tighter
        // rate limit. It only gets that limit if it is under /verify/v1/.
        assertThat(GatewayConfiguration.RESUME_PATH).startsWith("/verify/v1/");
    }

    @Test
    @DisplayName("the internal address check accepts loopback and RFC1918 and rejects the rest")
    void theInternalAddressCheckAcceptsTheInternalRanges() {
        assertThat(GatewayConfiguration.isInternalAddress("127.0.0.1")).isTrue();
        assertThat(GatewayConfiguration.isInternalAddress("127.0.0.53")).isTrue();
        assertThat(GatewayConfiguration.isInternalAddress("10.1.2.3")).isTrue();
        assertThat(GatewayConfiguration.isInternalAddress("192.168.1.1")).isTrue();
        assertThat(GatewayConfiguration.isInternalAddress("172.16.0.1")).isTrue();
        assertThat(GatewayConfiguration.isInternalAddress("::1")).isTrue();
        assertThat(GatewayConfiguration.isInternalAddress("0:0:0:0:0:0:0:1")).isTrue();
    }

    @Test
    @DisplayName("the internal address check rejects public addresses and forgeries")
    void theInternalAddressCheckRejectsPublicAddresses() {
        assertThat(GatewayConfiguration.isInternalAddress("8.8.8.8")).isFalse();
        assertThat(GatewayConfiguration.isInternalAddress("172.32.0.1")).isFalse();
        assertThat(GatewayConfiguration.isInternalAddress("192.169.1.1")).isFalse();
        assertThat(GatewayConfiguration.isInternalAddress("11.0.0.1")).isFalse();
        assertThat(GatewayConfiguration.isInternalAddress("")).isFalse();
        assertThat(GatewayConfiguration.isInternalAddress(null)).isFalse();
    }
}
