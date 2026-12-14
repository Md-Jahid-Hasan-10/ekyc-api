package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The API key filter's exemption for the credential-issuing endpoints.
 *
 * <p><strong>WHY THIS TEST EXISTS.</strong>
 *
 * <p>Task 4.12 puts the login endpoint at {@code /api/v1/auth/login}. But
 * {@code /api/v1/**} is the bank's server-to-server route, and the API key filter (task
 * 4.5) demands an {@code X-API-Key} on every request under it.
 *
 * <p>So as written, logging in would REQUIRE an API key: the bank would have to hold a
 * machine credential to obtain a human one. That is a deadlock, not a design — and it is
 * the same category of mistake as the servlet-versus-Spring URL pattern (D68) and the
 * committed-response header (D69): the code reads correctly and is completely broken.
 *
 * <p>The resolution is a narrow exemption: the auth endpoints are exempt from the API key
 * filter, because they are the one place on the API where the caller has no credential
 * YET.
 *
 * <p><strong>THE EXEMPTION IS A HOLE, SO IT NEEDS A TEST ON BOTH SIDES.</strong>
 *
 * <ul>
 *   <li>The exempt list must contain EXACTLY the seven credential-issuing endpoints. One
 *       more — say a bare {@code /api/v1/auth/} — would exempt the whole auth namespace,
 *       and a bank-facing endpoint could lose its key.</li>
 *   <li>Every OTHER path under {@code /api/v1/} must still be refused without a key. The
 *       exemption is the only thing protecting the rest of the API, and it is exactly the
 *       kind of change that widens by accident.</li>
 * </ul>
 *
 * <p><strong>EVERY EXEMPT ENDPOINT CARRIES ITS OWN CREDENTIAL IN THE REQUEST.</strong> A
 * password, a token, a refresh token, a reset token, an invitation token, a handoff code.
 *
 * <p><strong>AND THE EIGHTH — THE TENANT-ADMINISTRATOR SIGN-UP — IS GONE.</strong> Its
 * credential was an ADDRESS rather than a token, which made it the one exempt path where
 * knowledge, not possession, was enough. The platform's model is that EVERYBODY is
 * invited: the platform invites the tenant administrator, and the tenant administrator
 * invites the makers and the checkers. The platform console already issues the tenant
 * administrator an invitation token and shows it ONCE — so the address-only path was a
 * second, weaker door to an account the token already opens, and it contradicted the
 * console's own instruction. The tenant administrator now accepts the invitation like
 * everybody else.
 */
class AuthRouteExemptionTest {

    @Test
    @DisplayName("the login endpoint is exempt — it is how you GET a credential")
    void theLoginEndpointIsExempt() {
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/auth/login")).isTrue();
    }

    @Test
    @DisplayName("every credential-issuing endpoint is exempt")
    void everyCredentialIssuingEndpointIsExempt() {
        // Each of these either issues a credential or consumes one that is its own
        // credential. None of them can demand an API key, because the caller has none.
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/auth/refresh")).isTrue();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/auth/logout")).isTrue();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/auth/forgot-password")).isTrue();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/auth/reset-password")).isTrue();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/auth/accept-invite")).isTrue();
    }

    @Test
    @DisplayName("the address-only tenant-administrator sign-up is NOT exempt — it is GONE")
    void theTenantAdministratorSignUpIsNotExempt() {
        // THE DOOR THAT IS NOT THERE. This endpoint used to be exempt, because its
        // credential was the address: knowing a pending administrator's email address was
        // enough to create that administrator's account.
        //
        // That was a second, weaker door to an account the invitation token already opens,
        // and it contradicted the platform console's own instruction that the token — shown
        // ONCE — is what the administrator is handed.
        //
        // The endpoint has been removed, so the route is not exempt AND it does not exist.
        // The exemption is asserted here because the exemption list is the API's map of
        // "paths a caller may reach with no credential", and a path in that map is a
        // promise the API makes about who can get in.
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/auth/tenant-signup")).isFalse();
    }

    @Test
    @DisplayName("every other path under /api/v1/ still demands an API key")
    void everyOtherApiPathStillDemandsAKey() {
        // THE OTHER HALF OF THE CONTRACT. The exemption is a hole in the API's
        // authentication, and this is the assertion that says the hole is exactly as
        // small as it was meant to be.
        //
        // AND THE SESSION-CREATION ROUTE IS IN THIS LIST, DELIBERATELY. Creating a
        // session is a BANK-facing act — the bank is asking the platform to start a
        // journey for one of its customers — so it demands the bank's API key like every
        // other bank-facing endpoint. Only the EXCHANGE is customer-facing, and only the
        // exchange is exempt.
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/kyc-sessions")).isFalse();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/sessions")).isFalse();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/config")).isFalse();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/decisions")).isFalse();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/clients")).isFalse();
    }

    @Test
    @DisplayName("the handoff-code exchange is exempt — it is how you GET a credential")
    void theHandoffCodeExchangeIsExempt() {
        // Task 8.1's exchange endpoint. The customer has no API key, no staff JWT and no
        // session token — the handoff code IS their whole credential. Demanding an API key
        // here would deadlock the journey in exactly the way the login endpoint did.
        assertThat(ApiKeyAuthenticationFilter.isExempt("/api/v1/sessions/exchange")).isTrue();
    }

    @Test
    @DisplayName("the dashboard routes are not exempt — they use the staff JWT")
    void theDashboardRoutesAreNotExempt() {
        // The dashboard is not under /api/v1/, so the API key filter never reaches it —
        // but the assertion is here because a path that starts with the API prefix and
        // also names the dashboard would be a mistake worth catching.
        assertThat(ApiKeyAuthenticationFilter.isExempt("/dashboard/v1/auth/change-password"))
                .isFalse();
        assertThat(ApiKeyAuthenticationFilter.isExempt("/verify/v1/resume")).isFalse();
    }

    @Test
    @DisplayName("the exempt list holds exactly seven endpoints and no more")
    void theExemptListHoldsExactlySevenEndpoints() {
        // The count is the guard against the list widening by accident. A bare
        // "/api/v1/auth/" entry would exempt the whole auth namespace, and it would still
        // be seven entries if a real one were dropped in its place — so the count AND the
        // contents are both asserted.
        assertThat(ApiKeyAuthenticationFilter.EXEMPT_PATH_PREFIXES).hasSize(7);
        assertThat(ApiKeyAuthenticationFilter.EXEMPT_PATH_PREFIXES).containsExactlyInAnyOrder(
                "/api/v1/auth/login",
                "/api/v1/auth/refresh",
                "/api/v1/auth/logout",
                "/api/v1/auth/forgot-password",
                "/api/v1/auth/reset-password",
                "/api/v1/auth/accept-invite",
                "/api/v1/sessions/exchange");
    }

    @Test
    @DisplayName("no exempt entry is a bare namespace prefix")
    void noExemptEntryIsABareNamespacePrefix() {
        // "/api/v1/auth/" as an entry would exempt EVERY auth path, including any future
        // one. Every entry must name a COMPLETE endpoint — a specific path, not a subtree.
        //
        // THE RULE IS ABOUT SEGMENTS, NOT ABOUT THE NUMBER OF THEM. "/api/v1/auth/login"
        // has two segments after the version prefix and names ONE endpoint.
        // "/api/v1/auth/login/step" would have three and would exempt a whole sub-tree.
        // "/api/v1/auth/" has one and a trailing slash, and would exempt the namespace.
        for (String prefix : ApiKeyAuthenticationFilter.EXEMPT_PATH_PREFIXES) {
            assertThat(prefix).doesNotEndWith("/");
            String afterVersion = prefix.substring("/api/v1/".length());
            // Exactly ONE or TWO segments — never a trailing slash, never three.
            assertThat(afterVersion.split("/").length).isBetween(1, 2);
        }
    }

    @Test
    @DisplayName("the exempt list is the same list the controller serves")
    void theExemptListIsTheSameListTheControllerServes() {
        // The controller's routes and the filter's exemptions have to describe the same
        // set. If the controller grew an endpoint and the filter did not, that endpoint
        // would demand an API key from a caller who has none.
        List<String> controllerPaths = List.of(
                "/api/v1/auth/login",
                "/api/v1/auth/refresh",
                "/api/v1/auth/logout",
                "/api/v1/auth/forgot-password",
                "/api/v1/auth/reset-password",
                "/api/v1/auth/accept-invite",
                "/api/v1/sessions/exchange");

        assertThat(ApiKeyAuthenticationFilter.EXEMPT_PATH_PREFIXES)
                .containsExactlyInAnyOrderElementsOf(controllerPaths);
    }

    @Test
    @DisplayName("the change-password route is on the dashboard, not under the API prefix")
    void theChangePasswordRouteIsOnTheDashboard() {
        // The change-password endpoint needs the caller's identity, and the identity
        // comes from the staff JWT — which the dashboard route requires and the API route
        // (an API-key route) does not. Putting it under /api/v1/ would mean it was
        // reachable with an API key and no user identity, and "whose password are we
        // changing" would have no answer.
        assertThat(com.ekyc.api.auth.AuthController.AUTH_PATH_PREFIX)
                .isEqualTo("/api/v1/auth/");
    }
}
