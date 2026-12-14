package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.client.model.Branch;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import com.ekyc.contracts.envelope.Environment;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Proves the ROLE GATE on the branches, and the TENANT ISOLATION that goes with it.
 *
 * <p><strong>THE ROLE IS READ FROM THE TABLE AND NOT FROM THE TOKEN.</strong> The
 * controller asks {@link AuthService#rolesOf}, which reads the tenant's own rows. A
 * revoked administrator role has to stop working NOW, not when the access token expires
 * — so the token's roles are a rendering hint for the dashboard's navigation and the
 * stored roles are the authorisation input.
 *
 * <p><strong>WHY A MAKER GETS A 403 AND NOT A 404.</strong> The branches exist and the
 * caller is authenticated, so there is nothing wrong with the request's shape — the
 * caller is simply not allowed to make it. A 404 would tell the maker that the bank has
 * no branches, which is a lie the dashboard would then render as an empty page.
 *
 * <p><strong>AND THE CUSTOMER'S ROUTE IS NOT BEHIND THIS GATE.</strong> The customer
 * reads the branches they may choose from, and that route carries a session token rather
 * than a staff JWT — so there is no staff user behind it and no role to check. What the
 * customer may see is the OPEN branches, and that is the service's rule, not the
 * controller's.
 */
class BranchControllerTest {

    private static final UUID TENANT = UUID.fromString("11111111-1111-1111-1111-111111111111");

    private static final UUID OTHER_TENANT =
            UUID.fromString("22222222-2222-2222-2222-222222222222");

    private static final UUID ACTOR = UUID.fromString("33333333-3333-3333-3333-333333333333");

    private AuthService authService;

    private BranchService branchService;

    private LocationRepository locationRepository;

    private BranchController controller;

    @BeforeEach
    void setUp() {
        branchService = mock(BranchService.class);
        authService = mock(AuthService.class);
        locationRepository = mock(LocationRepository.class);
        controller = new BranchController(branchService, locationRepository, authService);
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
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

    /**
     * Puts a CUSTOMER on the security context — a session token, with no staff user.
     */
    private void authenticateAsCustomer(UUID clientId) {
        TenantIdentity identity = new TenantIdentity(clientId, Environment.SANDBOX);

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        identity, null,
                        List.of(com.ekyc.api.common.CredentialKind.SESSION_TOKEN.asAuthority()));

        SecurityContextHolder.getContext().setAuthentication(authentication);
    }

    /**
     * A branch, as the service would return it.
     */
    private Branch branch() {
        Instant now = Instant.now();
        return new Branch("BRANCH-001", "ঢাকা বিভাগীয় শাখা", "Dhaka Division", "ঢাকা",
                "D01", "D01-0007", "ধানমন্ডি", null,
                Branch.STATUS_ACTIVE, now, now);
    }

    @Test
    @DisplayName("a tenant administrator may LIST the branches")
    void aTenantAdministratorMayList() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));
        when(branchService.list(TENANT)).thenReturn(List.of(branch()));

        ResponseEntity<ApiResponse<List<Branch>>> response = controller.listBranches();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).isNotNull();
        assertThat(response.getBody().data()).hasSize(1);
    }

    @Test
    @DisplayName("a tenant administrator may CREATE a branch")
    void aTenantAdministratorMayCreate() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));
        when(branchService.save(eq(TENANT), eq("BRANCH-001"), any(), any(), any(), any(),
                any(), any(), eq(ACTOR))).thenReturn(branch());

        ResponseEntity<ApiResponse<Branch>> response = controller.saveBranch(
                "BRANCH-001",
                new BranchController.SaveBranchRequest("ঢাকা বিভাগীয় শাখা",
                        "Dhaka Division", "D01", "D01-0007", null, null));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("a tenant administrator may CLOSE a branch")
    void aTenantAdministratorMayClose() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));
        when(branchService.close(TENANT, "BRANCH-001", ACTOR)).thenReturn(branch());

        ResponseEntity<ApiResponse<Branch>> response =
                controller.closeBranch("BRANCH-001");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("BREAK: a MAKER may not LIST the branches — 403")
    void aMakerMayNotList() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("MAKER"));

        assertThatThrownBy(() -> controller.listBranches())
                .isInstanceOf(AccessDeniedException.class);

        verify(branchService, never()).list(any());
    }

    @Test
    @DisplayName("BREAK: a CHECKER may not CREATE a branch — 403")
    void aCheckerMayNotCreate() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("CHECKER"));

        assertThatThrownBy(() -> controller.saveBranch(
                "BRANCH-001",
                new BranchController.SaveBranchRequest("নাম", null, "D01", "D01-0007",
                        null, null)))
                .isInstanceOf(AccessDeniedException.class);

        verify(branchService, never()).save(any(), any(), any(), any(), any(), any(), any(),
                any(), any());
    }

    @Test
    @DisplayName("BREAK: a MAKER may not CLOSE a branch — 403")
    void aMakerMayNotClose() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("MAKER"));

        assertThatThrownBy(() -> controller.closeBranch("BRANCH-001"))
                .isInstanceOf(AccessDeniedException.class);

        verify(branchService, never()).close(any(), any(), any());
    }

    @Test
    @DisplayName("BREAK: a user with NO role at all may not read the branches")
    void aUserWithNoRoleMayNotRead() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of());

        assertThatThrownBy(() -> controller.listBranches())
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("BREAK: the TENANT IS THE JWT's CLAIM — the caller's own tenant and no other")
    void theTenantIsTheJwtsClaim() {
        authenticateAs(TENANT, ACTOR);
        when(authService.rolesOf(TENANT, ACTOR)).thenReturn(List.of("TENANT_ADMIN"));
        when(branchService.list(TENANT)).thenReturn(List.of());

        controller.listBranches();

        // The service is asked about the CALLER's tenant — and the other tenant is never
        // mentioned. There is no request field that could name another bank.
        verify(branchService).list(TENANT);
        verify(branchService, never()).list(OTHER_TENANT);
    }

    @Test
    @DisplayName("BREAK: a call with NO authentication is REFUSED — not a 200, not a 500")
    void aCallWithNoAuthenticationIsRefused() {
        assertThatThrownBy(() -> controller.listBranches())
                .isInstanceOf(ClientExceptions.Unprocessable.class);
    }

    @Test
    @DisplayName("BREAK: a token with NO staff user behind it is REFUSED")
    void aTokenWithNoStaffUserIsRefused() {
        // The principal is a tenant, but there is no staff user behind the token — so
        // there is nobody to attribute the change to.
        TenantIdentity identity = new TenantIdentity(TENANT, Environment.SANDBOX);
        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        identity, null,
                        List.of(com.ekyc.api.common.CredentialKind.STAFF_USER.asAuthority()));

        SecurityContextHolder.getContext().setAuthentication(authentication);

        assertThatThrownBy(() -> controller.listBranches())
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    @DisplayName("the CUSTOMER's list is NOT behind the role gate — a session token may read it")
    void theCustomersListIsNotBehindTheRoleGate() {
        authenticateAsCustomer(TENANT);
        when(branchService.listActive(TENANT)).thenReturn(List.of(branch()));

        ResponseEntity<ApiResponse<List<Branch>>> response =
                controller.listCustomerBranches();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(branchService).listActive(TENANT);
    }

    @Test
    @DisplayName("BREAK: the CUSTOMER's list asks for the OPEN branches, not the whole list")
    void theCustomersListAsksForTheOpenBranches() {
        authenticateAsCustomer(TENANT);
        when(branchService.listActive(TENANT)).thenReturn(List.of());

        controller.listCustomerBranches();

        // The customer is offered only the branches the bank currently takes customers
        // at. A closed branch is not in the list at all.
        verify(branchService).listActive(TENANT);
        verify(branchService, never()).list(any());
    }
}
