package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.envelope.Environment;

/**
 * Proves task 4.9: the CSP header names exactly the tenant's allowed origins.
 *
 * <p><strong>THE RULE UNDER TEST IS A NEGATIVE ONE, AND NEGATIVE RULES NEED THE EXACT
 * ASSERTION.</strong> The task says "the string '*' never appears" — and a test that merely
 * asserted the header equals some expected string would pass even if the expected string
 * itself contained a wildcard. So the wildcard assertions here are EXPLICIT and they check
 * the whole header, not just the directive.
 *
 * <p><strong>WHY THE INTERCEPTOR IS EXERCISED BOTH DIRECTLY AND THROUGH A REQUEST.</strong> The
 * direct calls test the policy construction; the request-level calls test that the header
 * actually reaches the response and that the TENANT is read from the security context. A
 * class that built a correct policy and never set the header would pass the first kind of
 * test and fail the second.
 */
class FrameAncestorsInterceptorTest {

    private static final UUID TENANT = UUID.fromString("aaaaaaaa-0000-0000-0000-00000000000a");

    /**
     * A resolver that returns a fixed list, and RECORDS the tenant it was asked about.
     */
    private static final class RecordingResolver
            implements FrameAncestorsInterceptor.FrameOriginResolver {

        private final List<String> origins;

        private UUID askedAbout;

        private RecordingResolver(List<String> origins) {
            this.origins = origins;
        }

        @Override
        public List<String> resolveFrameOrigins(UUID clientId) {
            this.askedAbout = clientId;
            return origins;
        }
    }

    @Nested
    @DisplayName("a tenant with configured origins")
    class WithConfiguredOrigins {

        @Test
        @DisplayName("gets EXACTLY those origins")
        void getsExactlyThoseOrigins() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT,
                    List.of("https://bank.example.com"));

            assertThat(policy)
                    .as("the header must name the tenant's origin and nothing else")
                    .isEqualTo("default-src 'self'; object-src 'none'; base-uri 'self'; "
                            + "frame-ancestors 'self' https://bank.example.com");
        }

        @Test
        @DisplayName("gets every one of several origins")
        void getsEveryOneOfSeveralOrigins() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT,
                    List.of("https://bank.example.com", "https://portal.example.com"));

            assertThat(policy)
                    .contains("frame-ancestors 'self' https://bank.example.com "
                            + "https://portal.example.com");
        }

        @Test
        @DisplayName("never contains a wildcard")
        void neverContainsAWildcard() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT,
                    List.of("https://bank.example.com"));

            assertThat(policy).doesNotContain("*");
        }
    }

    @Nested
    @DisplayName("a tenant with NO configured origins")
    class WithNoConfiguredOrigins {

        @Test
        @DisplayName("gets NO frame-ancestors directive at all")
        void getsNoFrameAncestorsDirective() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT, List.of());

            assertThat(policy)
                    .as("no configured origins means NO directive — and the default-src "
                            + "'self' fallback is what blocks framing")
                    .doesNotContain("frame-ancestors");
        }

        @Test
        @DisplayName("gets NO frame-ancestors directive when the list is null")
        void getsNoDirectiveWhenTheListIsNull() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT, null);

            assertThat(policy).doesNotContain("frame-ancestors");
        }

        @Test
        @DisplayName("NEVER gets a wildcard")
        void neverGetsAWildcard() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT, List.of());

            assertThat(policy)
                    .as("the empty list must not fall back to '*' — that is the one thing "
                            + "this rule exists to prevent")
                    .doesNotContain("*")
                    .doesNotContain("frame-ancestors");
        }

        @Test
        @DisplayName("still gets the strict default policy")
        void stillGetsTheStrictDefaultPolicy() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT, List.of());

            assertThat(policy)
                    .contains("default-src 'self'")
                    .contains("object-src 'none'")
                    .contains("base-uri 'self'");
        }
    }

    @Nested
    @DisplayName("the fixed directives")
    class TheFixedDirectives {

        @Test
        @DisplayName("never contain 'unsafe-inline' or 'unsafe-eval'")
        void neverContainUnsafeDirectives() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT,
                    List.of("https://bank.example.com"));

            assertThat(policy)
                    .as("'unsafe-inline' allows inline script and 'unsafe-eval' allows eval() "
                            + "— each defeats the directive it appears in")
                    .doesNotContain("unsafe-inline")
                    .doesNotContain("unsafe-eval");
        }

        @Test
        @DisplayName("include 'self' in the frame-ancestors list")
        void includeSelfInTheFrameAncestorsList() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT,
                    List.of("https://bank.example.com"));

            assertThat(policy).contains("frame-ancestors 'self'");
        }
    }

    @Nested
    @DisplayName("origin validation")
    class OriginValidation {

        @Test
        @DisplayName("accepts a well-formed origin")
        void acceptsAWellFormedOrigin() {
            assertThat(FrameAncestorsInterceptor.validateOrigin("https://bank.example.com"))
                    .isEqualTo("https://bank.example.com");
        }

        @Test
        @DisplayName("accepts an origin with a port")
        void acceptsAnOriginWithAPort() {
            assertThat(FrameAncestorsInterceptor.validateOrigin("http://localhost:3000"))
                    .isEqualTo("http://localhost:3000");
        }

        @Test
        @DisplayName("rejects an origin carrying a semicolon — the injection vector")
        void rejectsAnOriginCarryingASemicolon() {
            // A tenant who could put a semicolon in an origin could append their own
            // directive to a header the API wrote. The value is DROPPED, not escaped.
            assertThat(FrameAncestorsInterceptor.validateOrigin(
                    "https://evil.test; script-src 'unsafe-inline'"))
                    .isNull();
        }

        @Test
        @DisplayName("rejects an origin carrying a newline")
        void rejectsAnOriginCarryingANewline() {
            assertThat(FrameAncestorsInterceptor.validateOrigin(
                    "https://evil.test\nX-Injected: true"))
                    .isNull();
        }

        @Test
        @DisplayName("rejects a non-http scheme")
        void rejectsANonHttpScheme() {
            assertThat(FrameAncestorsInterceptor.validateOrigin("data:text/html,<script>"))
                    .isNull();
            assertThat(FrameAncestorsInterceptor.validateOrigin("javascript:alert(1)"))
                    .isNull();
        }

        @Test
        @DisplayName("rejects an empty or malformed origin")
        void rejectsAnEmptyOrMalformedOrigin() {
            assertThat(FrameAncestorsInterceptor.validateOrigin(null)).isNull();
            assertThat(FrameAncestorsInterceptor.validateOrigin("")).isNull();
            assertThat(FrameAncestorsInterceptor.validateOrigin("   ")).isNull();
            assertThat(FrameAncestorsInterceptor.validateOrigin("bank.example.com")).isNull();
            assertThat(FrameAncestorsInterceptor.validateOrigin("https://")).isNull();
            assertThat(FrameAncestorsInterceptor.validateOrigin("https://:8443")).isNull();
        }

        @Test
        @DisplayName("a rejected origin never reaches the header")
        void aRejectedOriginNeverReachesTheHeader() {
            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT,
                    List.of("https://evil.test; script-src 'unsafe-inline'",
                            "https://bank.example.com"));

            assertThat(policy)
                    .as("the malformed origin is dropped; the good one survives")
                    .contains("frame-ancestors 'self' https://bank.example.com")
                    .doesNotContain("evil.test")
                    .doesNotContain("unsafe-inline");
        }
    }

    @Nested
    @DisplayName("the interceptor on a real request")
    class OnARealRequest {

        @Test
        @DisplayName("sets the header on the response")
        void setsTheHeaderOnTheResponse() {
            RecordingResolver resolver = new RecordingResolver(
                    List.of("https://bank.example.com"));
            FrameAncestorsInterceptor interceptor = new FrameAncestorsInterceptor(resolver);

            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/verify/v1/start");
            MockHttpServletResponse response = new MockHttpServletResponse();

            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(
                            new TenantIdentity(TENANT, Environment.SANDBOX), null, List.of()));

            try {
                interceptor.preHandle(request, response, new Object());
            } finally {
                SecurityContextHolder.clearContext();
            }

            assertThat(response.getHeader(FrameAncestorsInterceptor.CSP_HEADER))
                    .contains("frame-ancestors 'self' https://bank.example.com");
            assertThat(resolver.askedAbout)
                    .as("the resolver must be asked about the tenant on the request")
                    .isEqualTo(TENANT);
        }

        @Test
        @DisplayName("a request with NO tenant gets the strict policy and asks nobody")
        void aRequestWithNoTenantGetsTheStrictPolicy() {
            RecordingResolver resolver = new RecordingResolver(
                    List.of("https://bank.example.com"));
            FrameAncestorsInterceptor interceptor = new FrameAncestorsInterceptor(resolver);

            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/health");
            MockHttpServletResponse response = new MockHttpServletResponse();

            SecurityContextHolder.clearContext();

            interceptor.preHandle(request, response, new Object());

            assertThat(response.getHeader(FrameAncestorsInterceptor.CSP_HEADER))
                    .as("with no tenant there is nobody to look up, and no tenant's origins "
                            + "may leak into the response")
                    .doesNotContain("frame-ancestors")
                    .doesNotContain("bank.example.com");
            assertThat(resolver.askedAbout)
                    .as("the resolver must not be called at all without a tenant")
                    .isNull();
        }
    }

    @Nested
    @DisplayName("the jsonb parsing")
    class TheJsonbParsing {

        @Test
        @DisplayName("reads a flat array of strings")
        void readsAFlatArrayOfStrings() {
            assertThat(FrameOriginSettingsResolver.parseJsonArray(
                    "[\"https://bank.example.com\", \"https://portal.example.com\"]"))
                    .containsExactly("https://bank.example.com", "https://portal.example.com");
        }

        @Test
        @DisplayName("reads an empty array as an empty list")
        void readsAnEmptyArrayAsAnEmptyList() {
            assertThat(FrameOriginSettingsResolver.parseJsonArray("[]")).isEmpty();
            assertThat(FrameOriginSettingsResolver.parseJsonArray("  [ ]  ")).isEmpty();
        }

        @Test
        @DisplayName("returns an empty list for a malformed value")
        void returnsAnEmptyListForAMalformedValue() {
            assertThat(FrameOriginSettingsResolver.parseJsonArray(null)).isEmpty();
            assertThat(FrameOriginSettingsResolver.parseJsonArray("")).isEmpty();
            assertThat(FrameOriginSettingsResolver.parseJsonArray("not json")).isEmpty();
            assertThat(FrameOriginSettingsResolver.parseJsonArray("{\"a\":\"b\"}")).isEmpty();
            assertThat(FrameOriginSettingsResolver.parseJsonArray("[\"unterminated")).isEmpty();
            assertThat(FrameOriginSettingsResolver.parseJsonArray("[1, 2]")).isEmpty();
            assertThat(FrameOriginSettingsResolver.parseJsonArray("[true]")).isEmpty();
        }

        @Test
        @DisplayName("a malformed value yields NO origins, never a wildcard")
        void aMalformedValueYieldsNoOrigins() {
            List<String> origins = new ArrayList<>(
                    FrameOriginSettingsResolver.parseJsonArray("[\"unterminated"));

            String policy = FrameAncestorsInterceptor.buildPolicy(TENANT, origins);

            assertThat(policy)
                    .as("a hand-edited row must fall back to blocking framing, not to '*'")
                    .doesNotContain("frame-ancestors")
                    .doesNotContain("*");
        }
    }
}
