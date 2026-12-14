package com.ekyc.api.client;

import com.ekyc.api.client.model.Branch;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The branches — the bank's console, and the customer's list.
 *
 * <p><strong>THE TWO SURFACES ARE DIFFERENT ENDPOINTS ON DIFFERENT CREDENTIALS, AND THE
 * DIFFERENCE IS THE WHOLE POINT.</strong>
 *
 * <ul>
 *   <li>{@code /dashboard/v1/client/branches} — the STAFF JWT. A bank administrator
 *       lists, creates, renames, opens and closes their own bank's branches.</li>
 *   <li>{@code /verify/v1/branches} — the CUSTOMER's session token. The customer reads
 *       the list of branches they may choose from, and reads nothing else.</li>
 * </ul>
 *
 * <p>The customer route is a separate URL and not a flag on the admin route, because the
 * two callers have different rights in opposite directions: the administrator may change
 * the list, and the customer may only read it — and read only the OPEN part of it. A
 * single endpoint with a parameter would have one of the two rights wrong, and the wrong
 * one would be the customer's.
 *
 * <p><strong>THE TENANT IS READ FROM THE CREDENTIAL, NEVER FROM THE REQUEST.</strong>
 * Both routes derive the tenant from the authentication. There is no request field that
 * could name another tenant, so a bank administrator can only ever reach their own bank.
 *
 * <p><strong>AND THE ADMIN ROUTE IS PROTECTED BY BEING UNDER /dashboard/v1/.</strong>
 * {@code JwtAuthenticationFilter} protects every path under that prefix with the staff
 * JWT, and it checks the prefix itself — so a new controller under it is protected by
 * being there, with no list to update and no way for the new path to be forgotten.
 */
@RestController
@RequestMapping
public class BranchController {

    private static final Logger log = LoggerFactory.getLogger(BranchController.class);

    /**
     * The roles that may administer a bank's branches.
     *
     * <p>The same set the staff hiring uses — see
     * {@link PlatformClientService#requireTenantAdministrator}.
     */
    private static final List<String> ADMINISTRATOR_ROLES =
            List.of("TENANT_ADMIN", "PLATFORM_ADMIN");

    private final BranchService branchService;

    /**
     * The reference data — the districts and the thanas.
     *
     * <p>Used to put the NAMES on the customer's cascade, because a branch carries the
     * CODES of its place and a customer reads a name.
     */
    private final LocationRepository locationRepository;

    private final com.ekyc.api.auth.AuthService authService;

    public BranchController(BranchService branchService,
            LocationRepository locationRepository,
            com.ekyc.api.auth.AuthService authService) {
        this.branchService = branchService;
        this.locationRepository = locationRepository;
        this.authService = authService;
    }

    // -------------------------------------------------------------------------
    //  The bank's console — /dashboard/v1/client/branches
    // -------------------------------------------------------------------------

    /**
     * Lists the calling tenant's branches — open and closed.
     *
     * <p><strong>THE READ IS GATED TOO, LIKE THE KYC-STEPS SETTING'S READ.</strong> The
     * branch list names where the bank takes customers and where its staff work. That is
     * the bank's internal org chart, and a maker who has no business administering it
     * has no business reading it either. The customer's own list is the one they may read,
     * and it is a different endpoint.
     *
     * @return the branches
     */
    @GetMapping("/dashboard/v1/client/branches")
    public ResponseEntity<ApiResponse<List<Branch>>> listBranches() {
        Caller caller = tenantAdministrator();

        return ResponseEntity.ok(ApiResponse.success(
                branchService.list(caller.clientId()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Creates a branch, or updates the one with that code.
     *
     * <p><strong>THE STATUS IS OPTIONAL, AND OMITTING IT DOES NOT RE-OPEN A CLOSED
     * BRANCH.</strong> See {@link BranchService#save}.
     *
     * @param request the branch
     * @return the branch as it is now stored
     */
    @PutMapping("/dashboard/v1/client/branches/{code}")
    public ResponseEntity<ApiResponse<Branch>> saveBranch(
            @PathVariable("code") String code,
            @Valid @RequestBody SaveBranchRequest request) {

        Caller caller = tenantAdministrator();

        Branch saved = branchService.save(
                caller.clientId(),
                code,
                request.name(),
                request.nameEn(),
                request.districtCode(),
                request.thanaCode(),
                request.address(),
                request.status(),
                caller.actorId());

        return ResponseEntity.ok(
                ApiResponse.success(saved, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Closes a branch.
     *
     * @param code the branch's code
     * @return the branch, now closed
     */
    @PostMapping("/dashboard/v1/client/branches/{code}/close")
    public ResponseEntity<ApiResponse<Branch>> closeBranch(
            @PathVariable("code") String code) {

        Caller caller = tenantAdministrator();

        Branch closed = branchService.close(caller.clientId(), code, caller.actorId());

        return ResponseEntity.ok(
                ApiResponse.success(closed, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Re-opens a closed branch.
     *
     * @param code the branch's code
     * @return the branch, now open
     */
    @PostMapping("/dashboard/v1/client/branches/{code}/open")
    public ResponseEntity<ApiResponse<Branch>> openBranch(
            @PathVariable("code") String code) {

        Caller caller = tenantAdministrator();

        Branch opened = branchService.open(caller.clientId(), code, caller.actorId());

        return ResponseEntity.ok(
                ApiResponse.success(opened, CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The customer's list — /verify/v1/branches
    //
    //  The customer reads the branches they may choose from, and nothing else. Only
    //  OPEN branches are in this list: a closed branch is one the bank no longer takes
    //  customers at, so it must not appear in the picker at all.
    // -------------------------------------------------------------------------

    /**
     * The branches the customer may choose from.
     *
     * @return the open branches
     */
    @GetMapping("/verify/v1/branches")
    public ResponseEntity<ApiResponse<List<Branch>>> listCustomerBranches() {
        return ResponseEntity.ok(ApiResponse.success(
                branchService.listActive(currentClientId()),
                CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The customer's cascade — /verify/v1/branches/places
    //
    //  The customer finds a branch by asking where they are: which district,
    //  which thana of that district, and then which branch. This endpoint
    //  answers all three questions in ONE shape, so the customer is never
    //  handed a list of branches and asked to work out the geography.
    // -------------------------------------------------------------------------

    /**
     * The customer's bank, arranged by district and thana.
     *
     * <p><strong>ONLY THIS BANK'S OWN BRANCHES ARE IN IT, AND ONLY THE ONES THE PLATFORM
     * CAN PLACE.</strong> A branch of another bank is never in it — the tenant comes from
     * the credential, so the query is already scoped. And a branch with no thana is not in
     * it either, because the cascade offers the bank's branches IN a thana, and a branch
     * with no thana is in none of them.
     *
     * <p><strong>AND A DISTRICT WITH NO BRANCH IS NOT IN THE ANSWER AT ALL.</strong> The
     * customer is asked to choose a district; a district in which this bank has no branch
     * would be a dead end — the next question could not be answered. So the districts are
     * the districts this bank has a branch in, and nothing else.
     *
     * @return the places the customer may choose from
     */
    @GetMapping("/verify/v1/branches/places")
    public ResponseEntity<ApiResponse<List<BranchPlace.District>>> listCustomerPlaces() {
        return ResponseEntity.ok(ApiResponse.success(
                BranchPlace.of(branchService.listPlaceable(currentClientId()),
                        locationRepository),
                CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The signed-in user's tenant.
     *
     * <p>Used by the CUSTOMER's route, which carries a session token rather than a staff
     * JWT — so there is no staff user behind it, and the tenant is all it needs.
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

    /**
     * The caller — and the check that the caller may administer branches at all.
     *
     * <p><strong>THE ROLE IS READ FROM THE TABLE, NOT FROM THE TOKEN.</strong> The token's
     * roles can be stale — a revoked admin role has to stop working now, not when the
     * token expires — so the answer comes from the stored role rows.
     *
     * <p><strong>AND A MAKER OR A CHECKER GETS A 403, NOT A 404 AND NOT A 200.</strong> The
     * branches exist and the caller is authenticated, so there is nothing wrong with the
     * request's shape — the caller is simply not allowed to make it. The gateway maps
     * {@code AccessDeniedException} to a 403.
     *
     * <p><strong>AND THE CHECK IS THE SAME ONE THE STAFF HIRING MAKES.</strong> Creating
     * or closing a branch creates or removes the place customers apply at, so it is an
     * administrative act of exactly the same kind as hiring somebody — and a maker who
     * could do it could create a place to send the cases they want reviewed, which would
     * defeat the four-eyes rule by themselves.
     *
     * @return the caller
     */
    private Caller tenantAdministrator() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new ClientExceptions.Unprocessable(
                    "client.unauthenticated",
                    "This endpoint requires a tenant administrator's staff token.",
                    java.util.Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            log.info("A call to the branches carried no staff user");
            throw new AccessDeniedException("Only a tenant administrator may change this.");
        }

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        boolean isAdministrator = roles.stream().anyMatch(ADMINISTRATOR_ROLES::contains);

        if (!isAdministrator) {
            log.warn("User {} of tenant {} attempted to change the branches without an "
                    + "administrative role", actorId, identity.clientId());
            throw new AccessDeniedException(
                    "Only a tenant administrator may change this bank's branches.");
        }

        return new Caller(identity.clientId(), actorId);
    }

    /**
     * The caller of a branch-management route.
     *
     * @param clientId the tenant, from the JWT
     * @param actorId  the staff user, from the JWT
     */
    private record Caller(UUID clientId, UUID actorId) {
    }

    // -------------------------------------------------------------------------
    //  Requests
    // -------------------------------------------------------------------------

    /**
     * The request that creates or updates a branch.
     *
     * <p><strong>THE CODE IS IN THE PATH, NOT IN THE BODY.</strong> The code identifies
     * the branch, so it belongs where an identifier belongs — and a body that carried it
     * too would have two places to disagree.
     *
     * @param name         the branch's name, in Bangla
     * @param nameEn       the branch's English name, or null
     * @param districtCode the district's code, or null
     * @param thanaCode    the thana's code, or null
     * @param address      the branch's address, or null
     * @param status       the status to set, or null to leave it as it is
     */
    public record SaveBranchRequest(
            @NotBlank String name,
            String nameEn,
            String districtCode,
            String thanaCode,
            String address,
            String status) {
    }
}
