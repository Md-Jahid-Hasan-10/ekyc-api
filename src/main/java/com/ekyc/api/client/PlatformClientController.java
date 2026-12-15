package com.ekyc.api.client;

import com.ekyc.api.auth.model.InvitationResponse;
import com.ekyc.api.auth.model.UserRole;
import com.ekyc.api.client.model.Client;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import com.ekyc.contracts.envelope.Environment;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The PLATFORM ADMIN's endpoints — the tenants, and their staff.
 *
 * <p><strong>THE ROUTE IS THE DASHBOARD ROUTE, SO NO SECURITY CONFIGURATION CHANGES.</strong>
 * {@code JwtAuthenticationFilter} protects every path under {@code /dashboard/v1/} with the
 * staff JWT, and the filter checks that prefix itself — so a new controller under it is
 * protected by being there, with no list to update and no way for the new path to be
 * forgotten.
 *
 * <p><strong>AND THE ROLE CHECK IS IN THE CONTROLLER, NOT IN THE FILTER.</strong> The filter
 * answers "is this a signed-in staff user". The tier is a second question — "is this user a
 * PLATFORM_ADMIN" — and the answer is a cross-tenant read of the stored role rows, which
 * the filter has no business doing. See {@link PlatformClientService#requirePlatformAdmin}.
 *
 * <p><strong>THE ACTOR IS READ FROM THE AUTHENTICATION, NEVER FROM THE REQUEST BODY.</strong>
 * The same rule as the client module: a caller that could name its own actor could
 * attribute a change to somebody else, and the trail would be worth nothing.
 */
@RestController
@RequestMapping
public class PlatformClientController {

    private static final Logger log = LoggerFactory.getLogger(PlatformClientController.class);

    private final PlatformClientService platformClientService;

    private final StaffBranchAssignmentService staffBranchAssignmentService;

    public PlatformClientController(
            PlatformClientService platformClientService,
            StaffBranchAssignmentService staffBranchAssignmentService) {
        this.platformClientService = platformClientService;
        this.staffBranchAssignmentService = staffBranchAssignmentService;
    }

    // -------------------------------------------------------------------------
    //  The platform tier — /dashboard/v1/platform/**
    // -------------------------------------------------------------------------

    /**
     * Lists every tenant.
     *
     * @return the tenants
     */
    @GetMapping("/dashboard/v1/platform/tenants")
    public ResponseEntity<ApiResponse<List<Client>>> listTenants() {
        platformClientService.requirePlatformAdmin(currentUserId());

        return ResponseEntity.ok(
                ApiResponse.success(platformClientService.listTenants(),
                        CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Creates a tenant and invites its first administrator.
     *
     * <p><strong>THE INVITATION TOKEN IS IN THE RESPONSE, ONCE.</strong> There is no mail
     * provider yet, so the platform admin hands it over personally. Only its hash is
     * stored, so it cannot be shown again.
     *
     * @param request the tenant to create
     * @return the new tenant and the invitation token
     */
    @PostMapping("/dashboard/v1/platform/tenants")
    public ResponseEntity<ApiResponse<PlatformClientService.CreatedTenant>> createTenant(
            @Valid @RequestBody CreateTenantRequest request) {

        UUID userId = currentUserId();
        platformClientService.requirePlatformAdmin(userId);

        PlatformClientService.CreatedTenant created = platformClientService.createTenant(
                request.name(),
                request.environment(),
                request.contactEmail(),
                request.adminEmail(),
                userId);

        return ResponseEntity.ok(
                ApiResponse.success(created, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Lists a tenant's staff.
     *
     * @param clientId the tenant
     * @return the tenant's staff
     */
    @GetMapping("/dashboard/v1/platform/tenants/{clientId}/staff")
    public ResponseEntity<ApiResponse<List<PlatformClientService.StaffMember>>> listTenantStaff(
            @PathVariable UUID clientId) {

        platformClientService.requirePlatformAdmin(currentUserId());

        return ResponseEntity.ok(
                ApiResponse.success(platformClientService.listStaff(clientId),
                        CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Takes a bank out of service.
     *
     * <p><strong>NOTHING IS DELETED.</strong> The bank's staff, its customer verifications, its
     * session history and its configuration all survive. What changes is that the bank may no
     * longer start a customer's verification — and its staff may still sign in, and its
     * makers and checkers may still work the cases already in their queue.
     *
     * <p><strong>TWO ROUTES, NOT ONE ROUTE WITH A STATUS IN THE BODY.</strong> The route
     * names the act, so the caller cannot name the wrong one, and each direction carries its
     * own kind of change in the audit trail.
     *
     * @param clientId the bank
     * @return the bank, with its new standing
     */
    @PostMapping("/dashboard/v1/platform/tenants/{clientId}/deactivate")
    public ResponseEntity<ApiResponse<Client>> deactivateTenant(
            @PathVariable UUID clientId) {

        UUID userId = currentUserId();
        platformClientService.requirePlatformAdmin(userId);

        Client tenant = platformClientService.deactivateTenant(clientId, userId);

        return ResponseEntity.ok(
                ApiResponse.success(tenant, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Puts a bank back into service.
     *
     * <p><strong>ACTIVATION CREATES NOTHING.</strong> Nothing was deleted when the bank was
     * deactivated, so nothing is recreated now — the bank may start a customer's verification
     * again.
     *
     * @param clientId the bank
     * @return the bank, with its new standing
     */
    @PostMapping("/dashboard/v1/platform/tenants/{clientId}/activate")
    public ResponseEntity<ApiResponse<Client>> activateTenant(
            @PathVariable UUID clientId) {

        UUID userId = currentUserId();
        platformClientService.requirePlatformAdmin(userId);

        Client tenant = platformClientService.activateTenant(clientId, userId);

        return ResponseEntity.ok(
                ApiResponse.success(tenant, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Erases a bank permanently.
     *
     * <p><strong>EVERYTHING THE BANK OWNED GOES WITH IT.</strong> Its staff, its customers'
     * information, its eKYC requests, its session records and history, its configuration,
     * its invitations, its tokens, its documents and every other tenant-owned record. This
     * is not a third form of the status change — it is the opposite of it, and it cannot
     * be undone.
     *
     * <p><strong>THE BODY CARRIES THE CONFIRMATION, AND THE SERVER ENFORCES IT.</strong>
     * The request names the bank the administrator typed, and the service compares it
     * with the bank's actual name. The dialog in the console disables its button until
     * the text matches, but that is only a convenience — a request made straight against
     * the API carries no dialog at all, so the rule has to live where every request
     * passes through. A request whose name does not match is refused with a 422
     * {@code client.tenant_name_mismatch}, and the bank is left exactly as it was.
     *
     * <p><strong>THE THREE ROUTES STAY SEPARATE.</strong> Activate, deactivate and delete
     * are three different acts with three different consequences, and each names itself in
     * its own path — so a caller cannot name the wrong one.
     *
     * @param clientId the bank
     * @param request  the bank's name, typed to confirm
     * @return the name of the bank that was erased
     */
    @PostMapping("/dashboard/v1/platform/tenants/{clientId}/delete")
    public ResponseEntity<ApiResponse<DeletedTenant>> deleteTenant(
            @PathVariable UUID clientId,
            @RequestBody DeleteTenantRequest request) {

        UUID userId = currentUserId();
        platformClientService.requirePlatformAdmin(userId);

        String deletedName = platformClientService.deleteTenant(
                clientId, userId, request.confirmName());

        return ResponseEntity.ok(
                ApiResponse.success(new DeletedTenant(clientId, deletedName),
                        CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The tenant tier — /dashboard/v1/client/staff
    //
    //  A TENANT ADMIN manages their OWN bank's staff. The tenant comes from the JWT's
    //  claim, never from the request — so a tenant admin cannot address another tenant's
    //  staff by naming it in the path.
    //
    //  <p><strong>AND A PLATFORM ADMIN IS REFUSED HERE, WITH A 403.</strong> The platform
    //  tier manages BANKS; the bank manages its own PEOPLE. The platform administrator may
    //  read any bank's staff through {@code /dashboard/v1/platform/tenants/{clientId}/staff}
    //  — that is the support tool — but hiring and removing a bank's staff is that bank's
    //  own decision. So the routes below refuse the platform administrator, and the
    //  refusal is a 403 {@code auth.forbidden}: the request is well-formed and the caller
    //  is authenticated, they are simply not allowed to make it.
    // -------------------------------------------------------------------------

    /**
     * Lists the calling tenant's staff.
     *
     * @return the staff
     */
    @GetMapping("/dashboard/v1/client/staff")
    public ResponseEntity<ApiResponse<List<PlatformClientService.StaffMember>>> listStaff() {
        refusePlatformAdministrator();

        return ResponseEntity.ok(
                ApiResponse.success(platformClientService.listStaff(currentClientId()),
                        CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Removes a leaver from the calling tenant's staff list.
     *
     * <p><strong>THE TOKEN VERSION IS BUMPED, SO THE LEAVE IS EFFECTIVE IMMEDIATELY.</strong>
     * Without the bump, the leaver's outstanding access token would keep working until it
     * expired. See {@link PlatformClientService#deactivateStaff}.
     *
     * @param userId the user being deactivated
     * @return an empty success
     */
    @PostMapping("/dashboard/v1/client/staff/{userId}/deactivate")
    public ResponseEntity<ApiResponse<java.util.Map<String, Object>>> deactivateStaff(
            @PathVariable UUID userId) {

        refusePlatformAdministrator();

        platformClientService.deactivateStaff(currentClientId(), userId);

        return ResponseEntity.ok(ApiResponse.empty(CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Moves a staff member to a branch.
     *
     * <p><strong>ONLY THE BANK'S OWN ADMINISTRATOR MAY MOVE THE BANK'S PEOPLE.</strong> A
     * maker who could move themselves to another branch could put themselves in a queue
     * that answers to somebody else — or move a colleague out of the queue they were
     * being watched in. So the check is the same one the invitation makes, and the
     * platform administrator is refused here exactly as they are refused on every other
     * tenant-scoped staff route.
     *
     * <p><strong>AND THE MOVE IS AUDITED.</strong> The trail says who moved, when, from
     * which branch to which.
     *
     * @param userId  the staff member being moved
     * @param request the branch they are moved to
     * @return the branch they are now at
     */
    @PutMapping("/dashboard/v1/client/staff/{userId}/branch")
    public ResponseEntity<ApiResponse<StaffBranchResponse>> assignStaffBranch(
            @PathVariable UUID userId,
            @Valid @RequestBody StaffBranchRequest request) {

        UUID clientId = currentClientId();
        UUID actorId = currentUserId();

        refusePlatformAdministrator();
        platformClientService.requireTenantAdministrator(clientId, actorId);

        String branchCode = staffBranchAssignmentService.assign(
                clientId, userId, request.branchCode(), actorId);

        return ResponseEntity.ok(ApiResponse.success(
                new StaffBranchResponse(userId, branchCode),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Invites a staff member to the calling tenant.
     *
     * <p><strong>THIS IS THE TENANT-SCOPED TWIN OF THE PLATFORM ADMIN'S FIRST-ADMIN
     * INVITE.</strong> It exists here because the operational model is that a bank's own
     * admin hires and fires its own staff: the platform admin onboards a bank, and the
     * bank's admin runs it.
     *
     * <p><strong>ONLY AN ADMINISTRATIVE ROLE MAY INVITE.</strong> An invitation creates
     * somebody who will be able to review cases, so the people who may issue one are the
     * people who administer the tenant — not the people who work in it. A MAKER who could
     * invite could create the second pair of eyes on a case and defeat the four-eyes rule
     * by themselves.
     *
     * @param request the invitation
     * @return the invitation, with its token
     */
    @PostMapping("/dashboard/v1/client/staff/invitations")
    public ResponseEntity<ApiResponse<InvitationResponse>> inviteStaff(
            @Valid @RequestBody InviteStaffRequest request) {

        UUID userId = currentUserId();
        UUID clientId = currentClientId();

        refusePlatformAdministrator();
        platformClientService.requireTenantAdministrator(clientId, userId);

        UserRole role = platformClientService.resolveRole(request.role());

        // THE BRANCH COMES FROM THE REQUEST AND GOES TO THE SERVICE, WHICH DECIDES WHETHER
        // IT IS ALLOWED. A maker with no branch is refused; a maker with a closed branch
        // is refused; an administrator with a branch is refused. The rule needs both the
        // role and the branch, so it lives where both are — not in a field annotation.
        String token = platformClientService.invite(clientId, request.email(), role, userId,
                request.branchCode());

        return ResponseEntity.ok(ApiResponse.success(
                new InvitationResponse(request.email(), role.code(), token,
                        java.time.Instant.now().plus(platformClientService.invitationTtl())),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Issues several invitations at once.
     *
     * <p><strong>THIS IS THE SAME OPERATION AS THE SINGLE INVITATION, AT A DIFFERENT
     * SCALE.</strong> A bank that hires a department in a week would otherwise make a
     * hundred round trips, and a hundred round trips is a hundred chances for the tab to
     * be closed half-way through.
     *
     * <p><strong>ONLY AN ADMINISTRATIVE ROLE MAY INVITE, AND THE CHECK IS THE SAME ONE
     * THE SINGLE INVITATION MAKES.</strong> An invitation creates somebody who will be able
     * to review cases, so a MAKER who could invite could mint the second pair of eyes on a
     * case and defeat the four-eyes rule by themselves.
     *
     * <p><strong>THE ROLE MAY BE TENANT_ADMIN.</strong> A bank may need a second
     * administrator — that is exactly what the last-administrator rule requires to be
     * possible. The role the invitation names is the role the invitee will hold.
     *
     * @param request the invitations to issue
     * @return the issued invitations and the rows that could not be issued
     */
    @PostMapping("/dashboard/v1/client/staff/invitations/bulk")
    public ResponseEntity<ApiResponse<PlatformClientService.BulkInvitations>> inviteStaffInBulk(
            @Valid @RequestBody BulkInvitationsRequest request) {

        UUID userId = currentUserId();
        UUID clientId = currentClientId();

        refusePlatformAdministrator();
        platformClientService.requireTenantAdministrator(clientId, userId);

        java.util.List<PlatformClientService.BulkInvitationEntry> entries =
                new java.util.ArrayList<>(request.invitations().size());

        for (BulkInvitationEntry entry : request.invitations()) {
            entries.add(new PlatformClientService.BulkInvitationEntry(
                    entry.email(), entry.role(), entry.branchCode()));
        }

        PlatformClientService.BulkInvitations result =
                platformClientService.inviteBulk(clientId, entries, userId);

        return ResponseEntity.ok(
                ApiResponse.success(result, CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Refuses a PLATFORM ADMINISTRATOR on a tenant-scoped staff route.
     *
     * <p><strong>THE REFUSAL IS A 403, AND NOT THE 422 THE OTHER ADMINISTRATIVE CHECK
     * MAKES.</strong> A MAKER who reaches a staff route gets a 422, because the request's
     * shape was wrong for that tenant. A platform administrator gets a 403, because the
     * request is well-formed, the caller is authenticated, and the caller is simply not
     * allowed to make it. The gateway maps {@code AccessDeniedException} to a 403
     * {@code auth.forbidden}.
     *
     * <p><strong>THE CHECK READS THE STORED ROLE ROWS, NOT THE TOKEN.</strong> The token's
     * roles are a snapshot from the moment it was issued, and a revoked role has to stop
     * working now rather than when the token expires.
     *
     * @return the caller, when they are not the platform tier
     */
    private void refusePlatformAdministrator() {
        platformClientService.refusePlatformAdministrator(currentClientId(), currentUserId());
    }

    /**
     * The signed-in user's identifier.
     *
     * @return the user's identifier
     */
    private UUID currentUserId() {
        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null || !(authentication.getDetails() instanceof UUID userId)) {
            // The JWT filter refuses a request with no valid staff token, so this can only
            // be reached in a test that calls the controller directly. Failing loudly is
            // right: a silent null would become a null user id in a SQL parameter.
            throw new ClientExceptions.Unprocessable(
                    "auth.invalid_credentials",
                    "The credentials presented are not valid.",
                    java.util.Map.of());
        }

        return userId;
    }

    /**
     * The signed-in user's tenant.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication =
                SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new ClientExceptions.Unprocessable(
                    "auth.invalid_credentials",
                    "The credentials presented are not valid.",
                    java.util.Map.of());
        }

        return identity.clientId();
    }

    // -------------------------------------------------------------------------
    //  Requests
    // -------------------------------------------------------------------------

    /**
     * The tenant-creation request.
     *
     * @param name         the bank's name
     * @param environment  the environment the tenant lives in
     * @param contactEmail the bank's contact address, or null
     * @param adminEmail   the first TENANT_ADMIN's address
     */
    public record CreateTenantRequest(
            @NotBlank String name,
            @NotNull Environment environment,
            @Email String contactEmail,
            @NotBlank @Email String adminEmail) {
    }

    /**
     * The deletion confirmation.
     *
     * <p><strong>THE FIELD IS NOT BLANKED, BECAUSE A MISSING NAME IS A REFUSAL AND NOT A
     * MALFORMED REQUEST.</strong> A request with no name, or with the wrong name, is a
     * request that has NOT confirmed the deletion — and the house pattern for that is a
     * 422 that names what was expected, not a 400 that says the body was malformed. So
     * the field is nullable here and the service compares it against the bank's real
     * name; a null, a blank and a wrong name all get the same answer, and the bank
     * survives all three.
     *
     * @param confirmName the bank's name, typed by the administrator
     */
    public record DeleteTenantRequest(String confirmName) {
    }

    /**
     * The answer to a deletion.
     *
     * <p><strong>THE NAME COMES BACK, BECAUSE THE BANK IS GONE AND THE NAME IS ALL THAT
     * IS LEFT OF IT.</strong> The success notice names the bank, and a name the caller
     * cannot get back afterwards is worth carrying in the response.
     *
     * @param clientId the erased bank's identifier
     * @param name     the erased bank's name
     */
    public record DeletedTenant(UUID clientId, String name) {
    }

    /**
     * The staff-invitation request.
     *
     * <p><strong>THERE IS NO PASSWORD FIELD, AND THAT IS THE POINT.</strong> The invitation
     * carries a token, and the invitee sets their own password when they accept it.
     *
     * <p><strong>THE BRANCH IS NULLABLE, AND THE RULE ABOUT IT IS IN THE SERVICE.</strong> A
     * MAKER or a CHECKER must name one; a TENANT_ADMIN must not. The rule cannot be a
     * {@code @NotNull} here, because the rule depends on the role — and a field-level
     * annotation cannot see another field. So the field is nullable and the service asks
     * the question with both values in hand.
     *
     * @param email      the address to invite
     * @param role       the role the invitee will hold — MAKER, CHECKER or TENANT_ADMIN
     * @param branchCode the branch they are hired at, or null for an administrator
     */
    public record InviteStaffRequest(
            @NotBlank @Email String email,
            @NotBlank String role,
            String branchCode) {
    }

    /**
     * The request to move a staff member to a branch.
     *
     * <p><strong>THE BRANCH IS NOT BLANKED, BECAUSE THE RULE IS NOT ABOUT THE FIELD.</strong>
     * Whether the branch may be set depends on the ROLE the person holds — a maker must
     * name one and an administrator must not — and a field-level annotation cannot see
     * another field. So the field is nullable and the service asks the question with both
     * values in hand, exactly as the invitation path does.
     *
     * @param branchCode the branch they are moved to
     */
    public record StaffBranchRequest(String branchCode) {
    }

    /**
     * The answer to a branch move.
     *
     * @param userId     the staff member who was moved
     * @param branchCode the branch they are now at, or null when they have none
     */
    public record StaffBranchResponse(UUID userId, String branchCode) {
    }

    /**
     * The bulk invitation request.
     *
     * <p><strong>THE LIST IS THE BODY, WRAPPED.</strong> A bare JSON array would be a
     * slightly smaller thing to write, but it leaves no room for the fields a bulk
     * operation may need later — and a wrapper is what every other request in this
     * codebase looks like.
     *
     * @param invitations the invitations to issue
     */
    public record BulkInvitationsRequest(
            @NotNull @Valid List<BulkInvitationEntry> invitations) {
    }

    /**
     * One row of a bulk invitation request.
     *
     * <p><strong>THERE IS NO PASSWORD FIELD, AND THERE MUST NEVER BE ONE.</strong> The
     * invitee chooses their own password when they accept. See {@link InviteStaffRequest}.
     *
     * <p><strong>AND THE BRANCH IS PER ROW.</strong> A department is not hired at one place.
     *
     * @param email      the address to invite
     * @param role       the role the invitee will hold — MAKER, CHECKER or TENANT_ADMIN
     * @param branchCode the branch they are hired at, or null for an administrator
     */
    public record BulkInvitationEntry(
            @NotBlank String email,
            @NotBlank String role,
            String branchCode) {
    }
}
