package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * The API key filter's refusal of a staff JWT on the CUSTOMER's doors.
 *
 * <p><strong>WHY THIS IS A SEPARATE CONCERN FROM THE EXEMPTION LIST.</strong> The
 * exemption list says which paths need no API key. This is about what happens when a
 * caller arrives at one of those paths with a credential of the WRONG KIND — and the two
 * are different questions, because "no credential" and "the wrong credential" produce
 * different answers on a correctly built system.
 *
 * <p><strong>THE GAP THIS CLOSED WAS MEASURED, NOT GUESSED.</strong> The exchange route
 * lives under {@code /api/v1/}, so the API key filter owns it — and the API key filter
 * knew nothing about staff JWTs. The JWT filter never runs on {@code /api/v1/**}. So a
 * bank employee's JWT presented to the handoff exchange was simply IGNORED: the request
 * proceeded unauthenticated and reached the controller. The platform's own rule is that
 * the two credential types are not interchangeable, and this was the one door where the
 * rule did not reach.
 *
 * <p><strong>WHY THE CHECK IS ON THE HEADER'S SHAPE.</strong> This filter cannot verify
 * a JWT — that is the JWT filter's job, and it does not run here. So the question it can
 * answer is "is a bearer credential being offered on a customer's door", and the answer
 * is yes or no by the header alone. A bearer header with a garbage token behind it is
 * refused the same way, because the rule is about which KIND of credential is presented.
 */
class StaffJwtOnCustomerRouteTest {

    private final ApiKeyResolver resolver = mock(ApiKeyResolver.class);

    private final GatewayProperties properties = new GatewayProperties();

    private final JwtProperties jwtProperties = new JwtProperties();

    private final ApiKeyAuthenticationFilter filter =
            new ApiKeyAuthenticationFilter(resolver, properties, jwtProperties);

    // -------------------------------------------------------------------------
    //  The refusal
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a staff JWT on the handoff exchange is refused with a 401")
    void aStaffJwtOnTheHandoffExchangeIsRefusedWithA401() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST", "/api/v1/sessions/exchange");
        request.addHeader("Authorization", "Bearer a.staff.jwt");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);

        // THE REQUEST MUST NOT REACH THE CONTROLLER.
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    @DisplayName("a staff JWT on the LOGIN route is refused with a 401")
    void aStaffJwtOnTheLoginRouteIsRefusedWithA401() throws Exception {
        // THE LOGIN ROUTE IS A CUSTOMER'S DOOR TOO, AND IT IS THE ONE THAT MATTERS MOST.
        //
        // A staff JWT is not a customer's credential, and honouring one on the route that
        // issues customer credentials would let a bank employee authenticate as a
        // customer by accident — or by design.
        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST", "/api/v1/auth/login");
        request.addHeader("Authorization", "Bearer a.staff.jwt");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
        verify(chain, never()).doFilter(any(), any());
    }

    // -------------------------------------------------------------------------
    //  The door stays open
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("the handoff exchange is STILL reachable with NO credential at all")
    void theHandoffExchangeIsStillReachableWithNoCredentialAtAll() throws Exception {
        // THE OTHER HALF. The refusal above must not have closed the door — the customer
        // has no API key, no staff JWT and no session token, and the code in the link IS
        // their credential.
        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST", "/api/v1/sessions/exchange");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(any(), any());
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    @DisplayName("the login route is STILL reachable with NO credential at all")
    void theLoginRouteIsStillReachableWithNoCredentialAtAll() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST", "/api/v1/auth/login");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(any(), any());
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    // -------------------------------------------------------------------------
    //  The bank's own routes are untouched
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("a NON-exempt route still demands an API key, and a staff JWT is not one")
    void aNonExemptRouteStillDemandsAnApiKeyAndAStaffJwtIsNotOne() throws Exception {
        // THE ROUTE THAT WAS NEVER EXEMPT IS NOT EXEMPT NOW EITHER.
        //
        // The staff JWT is refused BEFORE the key is looked for, so a bank-facing route
        // answers a staff JWT with the same 401 it would answer an unknown key with. The
        // caller learns nothing about which check failed.
        when(resolver.resolveAndAudit(anyString(), anyString())).thenReturn(Optional.empty());

        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST", "/api/v1/kyc-sessions");
        request.addHeader("Authorization", "Bearer a.staff.jwt");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_UNAUTHORIZED);
        verify(chain, never()).doFilter(any(), any());
    }

    @Test
    @DisplayName("a bearer header that is NOT the staff prefix does not trip the refusal")
    void aBearerHeaderThatIsNotTheStaffPrefixDoesNotTripTheRefusal() throws Exception {
        // THE CHECK IS ON THE PREFIX, NOT ON THE WORD "BEARER".
        //
        // The prefix is configurable, so a deployment that renames it must still work.
        // A header that does not carry the configured prefix is not offering a staff
        // JWT, and the customer's door stays open.
        MockHttpServletRequest request = new MockHttpServletRequest(
                "POST", "/api/v1/sessions/exchange");
        request.addHeader("Authorization", "Token something-else");

        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = mock(FilterChain.class);

        filter.doFilter(request, response, chain);

        verify(chain).doFilter(any(), any());
        assertThat(response.getStatus()).isEqualTo(HttpServletResponse.SC_OK);
    }

    @Test
    @DisplayName("a path outside /api/v1/ is untouched by this filter")
    void aPathOutsideApiV1IsUntouchedByThisFilter() throws Exception {
        // THE DASHBOARD IS NOT THIS FILTER'S BUSINESS.
        //
        // The staff JWT is the dashboard's credential, and the dashboard route is
        // authenticated by the JWT filter. This filter only owns /api/v1/**, so it must
        // not touch the dashboard — or the customer's own /verify/v1/** routes.
        for (String path : List.of("/dashboard/v1/kyc-sessions", "/verify/v1/resume")) {
            MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
            request.addHeader("Authorization", "Bearer a.staff.jwt");

            MockHttpServletResponse response = new MockHttpServletResponse();
            FilterChain chain = mock(FilterChain.class);

            filter.doFilter(request, response, chain);

            verify(chain).doFilter(any(), any());
            assertThat(response.getStatus())
                    .as("%s must not be touched by the API key filter", path)
                    .isEqualTo(HttpServletResponse.SC_OK);
        }
    }
}
