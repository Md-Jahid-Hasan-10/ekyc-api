package com.ekyc.api.client;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * WHO AM I — the endpoint the dashboard header is drawn from.
 *
 * <p><strong>THE HEADER IS THE FIRST THING A STAFF MEMBER READS, SO IT MUST BE RIGHT.</strong>
 * The bank name, the role and the branch are three facts about the person looking at the
 * screen, and every one of them is read from the database on the call — so a role revoked
 * an hour ago, or a maker moved to another branch this morning, is what the screen says.
 *
 * <p><strong>AND THE TENANT IS NEVER A PARAMETER.</strong> There is no tenant in this
 * route's path and none in its body. The tenant is the JWT's claim, and every read that
 * fetches a name is inside the tenant's own row-level-security scope — so the answer can
 * only ever be the caller's OWN bank. A staff member of one bank cannot ask this endpoint
 * about another, because there is nothing to ask it with.
 *
 * <p><strong>AND A STAFF MEMBER GETS THEIR OWN DATA AND NOBODY ELSE'S.</strong> The user
 * id is the JWT's subject, not anything the caller sends, so there is no id to point
 * somebody else's record at.
 *
 * <p><strong>WHY A NEW ENDPOINT AND NOT THE BANK NAME'S.</strong> The bank name's endpoint
 * answers one question — which bank is this — and it is read by the platform console as
 * well as the bank's own. This endpoint answers a wider question, and its answer is about
 * the PERSON: their role, and where they work. Keeping the two apart means the bank
 * name's contract does not change for the platform console, and the header's contract does
 * not leak a branch into a place that has no branch.
 */
@RestController
@RequestMapping("/dashboard/v1/staff")
public class CurrentStaffController {

    private final AuthService authService;

    private final CurrentStaffService currentStaffService;

    public CurrentStaffController(AuthService authService, CurrentStaffService currentStaffService) {
        this.authService = authService;
        this.currentStaffService = currentStaffService;
    }

    /**
     * The signed-in staff member, as the dashboard header needs them.
     *
     * @return who the caller is
     */
    @GetMapping("/me")
    public ResponseEntity<ApiResponse<CurrentStaffMember>> me() {

        Caller caller = caller();

        // THE ROLES ARE READ FROM THE TABLE, NOT FROM THE TOKEN.
        //
        // A token's roles are a snapshot from the moment it was issued, and a role can be
        // revoked after that. A name on a screen has to be right NOW — and a maker who
        // was made a checker this morning must see that this morning.
        List<String> roles = authService.rolesOf(caller.clientId(), caller.userId());

        return ResponseEntity.ok(ApiResponse.success(
                currentStaffService.describe(caller.clientId(), caller.userId(), roles),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller — their tenant and their identifier.
     *
     * @return the caller
     */
    private Caller caller() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            // The security chain refuses a request with no valid credential before it
            // reaches here, so this is only reachable from a test calling the controller
            // directly. Failing loudly is right.
            throw new ClientExceptions.Unprocessable("client.unauthenticated",
                    "This endpoint requires a staff token.",
                    Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            throw new ClientExceptions.Unprocessable("client.unauthenticated",
                    "This endpoint requires a staff token.",
                    Map.of());
        }

        return new Caller(identity.clientId(), actorId);
    }

    /**
     * The caller of this endpoint.
     *
     * @param clientId the tenant, from the JWT
     * @param userId   the staff member, from the JWT
     */
    private record Caller(UUID clientId, UUID userId) {
    }
}
