package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import com.ekyc.contracts.envelope.Environment;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Proves WHO the bank name on a staff screen may belong to.
 *
 * <p><strong>WHY THIS TEST EXISTS AT ALL.</strong> A bank name on a staff console is the
 * one piece of text that tells a maker whose cases they are deciding and a tenant
 * administrator whose staff they are hiring. Showing the WRONG one is not a cosmetic
 * error — it is one bank seeing another's name, and a platform administrator being told
 * they work for a bank they do not run.
 *
 * <p><strong>AND WHY THE PLATFORM ADMINISTRATOR IS THE HARD CASE.</strong> A platform
 * administrator IS anchored at a tenant row — the platform's own tenant — because
 * {@code auth.users.client_id} is NOT NULL. So a lookup by tenant alone would hand them
 * that tenant's name and paint it across their console as though it were a bank. The
 * absence has to be decided by the ROLE.
 *
 * <p><strong>AND WHY THE TENANT READ IS NOT CALLED FOR A PLATFORM ADMINISTRATOR.</strong>
 * The name is the answer for a tenant staff member, and nothing at all for a platform
 * administrator — so the read that fetches it is not made. A test that only checked the
 * response would pass with the read still happening.
 */
class TenantIdentityControllerTest {

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID ACTOR = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private TenantInfoService tenantInfoService;

    private AuthService authService;

    private TenantIdentityController controller;

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * Builds the controller with a mocked tenant reader and a mocked role reader.
     */
    private void wire() {
        tenantInfoService = mock(TenantInfoService.class);
        authService = mock(AuthService.class);
        controller = new TenantIdentityController(tenantInfoService, authService);
    }

    /**
     * Puts a staff user of the given tenant on the security context.
     *
     * @param clientId the tenant
     * @param actorId  the staff user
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
    @DisplayName("a tenant administrator is shown their OWN bank's name")
    void aTenantAdministratorIsShownTheirOwnBank() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));
        when(tenantInfoService.findOwnTenant(TENANT)).thenReturn(Optional.of(
                new TenantInfoService.TenantInfo(TENANT, "Demo Bank of Bangladesh", "ACTIVE")));

        ResponseEntity<ApiResponse<TenantIdentityController.OwnTenant>> response = controller.me();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data().name()).isEqualTo("Demo Bank of Bangladesh");
        assertThat(response.getBody().data().id()).isEqualTo(TENANT);
    }

    @Test
    @DisplayName("a MAKER and a CHECKER are shown their bank's name too")
    void theReviewersAreShownTheirBank() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("MAKER", "CHECKER"));
        when(tenantInfoService.findOwnTenant(TENANT)).thenReturn(Optional.of(
                new TenantInfoService.TenantInfo(TENANT, "Demo Bank of Bangladesh", "ACTIVE")));

        ResponseEntity<ApiResponse<TenantIdentityController.OwnTenant>> response = controller.me();

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data().name()).isEqualTo("Demo Bank of Bangladesh");
    }

    @Test
    @DisplayName("a platform administrator is shown NO bank name")
    void aPlatformAdministratorIsShownNoBank() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("PLATFORM_ADMIN"));
        // THE PLATFORM TENANT'S ROW EXISTS — AND IT IS NOT SHOWN.
        when(tenantInfoService.findOwnTenant(TENANT)).thenReturn(Optional.of(
                new TenantInfoService.TenantInfo(TENANT, "eKYC Platform", "ACTIVE")));

        ResponseEntity<ApiResponse<TenantIdentityController.OwnTenant>> response = controller.me();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data().name()).isNull();
        assertThat(response.getBody().data().id()).isNull();
    }

    @Test
    @DisplayName("a platform administrator's bank row is NOT EVEN READ")
    void aPlatformAdministratorsBankRowIsNotRead() {
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("PLATFORM_ADMIN"));

        controller.me();

        verify(tenantInfoService, never()).findOwnTenant(TENANT);
    }

    @Test
    @DisplayName("a user who holds BOTH a platform and a tenant role is shown NO bank")
    void aUserWhoHoldsBothIsShownNoBank() {
        // THE PLATFORM ROLE WINS, EXACTLY AS THE LOGIN LANDING DOES. A platform
        // administrator's scope is every bank, so their console names no one of them.
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR))
                .thenReturn(List.of("PLATFORM_ADMIN", "TENANT_ADMIN"));

        ResponseEntity<ApiResponse<TenantIdentityController.OwnTenant>> response = controller.me();

        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data().name()).isNull();
    }

    @Test
    @DisplayName("one bank's staff is NEVER shown another bank's name")
    void oneBanksStaffIsNeverShownAnotherBanksName() {
        // THE READ IS TENANT-SCOPED, SO THE CALLER'S OWN TENANT IS THE ONLY ONE THAT CAN
        // COME BACK. The controller asks for the caller and asks for nobody else.
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));
        when(tenantInfoService.findOwnTenant(TENANT)).thenReturn(Optional.of(
                new TenantInfoService.TenantInfo(TENANT, "Demo Bank of Bangladesh", "ACTIVE")));

        controller.me();

        verify(tenantInfoService).findOwnTenant(TENANT);
        verify(tenantInfoService, never()).findOwnTenant(OTHER_TENANT);
    }

    @Test
    @DisplayName("a tenant with no row is shown NO bank name rather than an error")
    void aTenantWithNoRowIsShownNoBank() {
        // A TENANT THAT AUTHENTICATED BUT HAS NO ROW IS A DATA PROBLEM. The staff member
        // still needs a console, so the answer is "no name" and the screen renders without
        // one — not a 500 that loses the whole page.
        wire();
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));
        when(tenantInfoService.findOwnTenant(TENANT)).thenReturn(Optional.empty());

        ResponseEntity<ApiResponse<TenantIdentityController.OwnTenant>> response = controller.me();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data().name()).isNull();
    }

    @Test
    @DisplayName("a request with no staff token is refused")
    void aRequestWithNoStaffTokenIsRefused() {
        wire();

        assertThatThrownBy(() -> controller.me())
                .isInstanceOf(ClientExceptions.Unprocessable.class);
    }
}
