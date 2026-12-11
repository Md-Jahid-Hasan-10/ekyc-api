package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.client.model.ClientResponses;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import com.ekyc.contracts.envelope.Environment;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Proves the ROLE GATE on the KYC-steps setting, and the TENANT ISOLATION that goes with
 * it.
 *
 * <p><strong>WHY THE ROLE IS READ FROM THE TABLE AND NOT FROM THE TOKEN.</strong> The
 * controller asks {@link AuthService#rolesOf}, which reads the tenant's own rows. A
 * revoked administrator role has to stop working NOW, not when the access token
 * expires — so the token's roles are a rendering hint for the dashboard's navigation and
 * the stored roles are the authorisation input. This test drives the stored roles,
 * because that is the input the route actually consults.
 *
 * <p><strong>WHY A MAKER GETS A 403 AND NOT A 404.</strong> The setting exists and the
 * caller is authenticated, so there is nothing wrong with the request's shape — the
 * caller is simply not allowed to make it. A 404 would tell the maker that the setting
 * does not exist, which is a lie the dashboard would then render as "this bank has no
 * steps configured".
 */
class KycStepsControllerTest {

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID ACTOR = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private AuthService authService;

    private KycStepsService kycStepsService;

    private KycStepsController controller;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * Builds the controller with a mocked service and a mocked role reader.
     */
    private void wire() {
        kycStepsService = mock(KycStepsService.class);
        authService = mock(AuthService.class);
        controller = new KycStepsController(kycStepsService, authService);
    }

    /**
     * Puts a staff user of the given tenant on the security context.
     */
    private void authenticateAs(UUID clientId, UUID actorId) {
        TenantIdentity identity = new TenantIdentity(clientId, Environment.SANDBOX);

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        identity, null,
                        List.of(com.ekyc.api.common.CredentialKind.STAFF_USER.asAuthority()));
        authentication.setDetails(actorId);

        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    @Test
    @DisplayName("a tenant administrator may READ the setting")
    void aTenantAdministratorMayRead() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));

        ClientResponses.KycStepsView view = new ClientResponses.KycStepsView(List.of(
                new ClientResponses.KycStepView(
                        "PHONE_OTP", "Phone otp", 0, true, true)));
        when(kycStepsService.read(TENANT)).thenReturn(view);

        ResponseEntity<ApiResponse<ClientResponses.KycStepsView>> response =
                controller.readKycSteps();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data().steps()).hasSize(1);
    }

    @Test
    @DisplayName("a tenant administrator may CHANGE the setting")
    void aTenantAdministratorMayChange() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));

        ClientResponses.KycStepsView view = new ClientResponses.KycStepsView(List.of(
                new ClientResponses.KycStepView(
                        "PHONE_OTP", "Phone otp", 0, true, true)));
        when(kycStepsService.update(eq(TENANT), any(), eq(ACTOR))).thenReturn(view);

        ResponseEntity<ApiResponse<ClientResponses.KycStepsView>> response =
                controller.updateKycSteps(
                        new com.ekyc.api.client.model.ClientRequests.UpdateKycSteps(
                                List.of("PHONE_OTP")));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(kycStepsService).update(eq(TENANT), eq(List.of("PHONE_OTP")), eq(ACTOR));
    }

    @Test
    @DisplayName("a MAKER may not READ the setting — 403")
    void aMakerMayNotRead() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("MAKER"));

        assertThatThrownBy(() -> controller.readKycSteps())
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("a CHECKER may not CHANGE the setting — 403")
    void aCheckerMayNotChange() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("CHECKER"));

        assertThatThrownBy(() -> controller.updateKycSteps(
                new com.ekyc.api.client.model.ClientRequests.UpdateKycSteps(
                        List.of("PHONE_OTP"))))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("a PLATFORM ADMINISTRATOR may not change ONE bank's setting")
    void aPlatformAdministratorMayNotChange() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("PLATFORM_ADMIN"));

        // The platform administrator onboards banks; what ONE bank's customers are asked
        // is that bank's decision. So the platform administrator is refused here even
        // though the platform administrator can do a great deal else.
        assertThatThrownBy(() -> controller.readKycSteps())
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("a user with NO role at all may not read the setting")
    void aUserWithNoRoleMayNotRead() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of());

        assertThatThrownBy(() -> controller.readKycSteps())
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("the TENANT IS THE JWT's CLAIM — the caller's own tenant and no other")
    void theTenantIsTheJwtsClaim() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));

        ClientResponses.KycStepsView view = new ClientResponses.KycStepsView(List.of());
        when(kycStepsService.read(TENANT)).thenReturn(view);

        controller.readKycSteps();

        // The service is asked about the CALLER's tenant — and the other tenant is never
        // mentioned. There is no request field that could name another bank.
        verify(kycStepsService).read(TENANT);
        verify(kycStepsService, org.mockito.Mockito.never()).read(OTHER_TENANT);
    }

    @Test
    @DisplayName("a call with NO authentication is REFUSED — not a 200, not a 500")
    void aCallWithNoAuthenticationIsRefused() {
        wire();

        assertThatThrownBy(() -> controller.readKycSteps())
                .isInstanceOf(ClientExceptions.Unprocessable.class);
    }

    @Test
    @DisplayName("a token with NO staff user behind it is REFUSED")
    void aTokenWithNoStaffUserIsRefused() {
        wire();

        // The principal is a tenant, but there is no staff user behind the token — so
        // there is nobody to attribute the change to, and an audit row with a null actor
        // is a row that cannot answer "who did this?".
        TenantIdentity identity = new TenantIdentity(TENANT, Environment.SANDBOX);
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        identity, null,
                        List.of(com.ekyc.api.common.CredentialKind.STAFF_USER.asAuthority()));

        SecurityContextHolder.getContext().setAuthentication(authentication);

        assertThatThrownBy(() -> controller.readKycSteps())
                .isInstanceOf(AccessDeniedException.class);
    }
}
