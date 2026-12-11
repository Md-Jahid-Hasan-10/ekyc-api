package com.ekyc.api.risk;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.client.ClientExceptions;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.contracts.api.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * THE REVIEWER'S RISK — the score, and the breakdown that explains it.
 *
 * <p><strong>ONLY THE PEOPLE WHO DECIDE CASES MAY READ THIS.</strong> A MAKER and a
 * CHECKER work on cases; a TENANT_ADMIN configures the bank. The score is the input to
 * that judgement, so it goes to the two roles that make the judgement. It does NOT go to
 * the customer — no {@code /verify/v1} route reaches this service, and the customer's own
 * views never carry a score.
 *
 * <p><strong>AND THE TENANT IS THE JWT's CLAIM, AND NEVER A PATH OR A BODY FIELD.</strong>
 * There is no tenant in this route's path and no tenant in its body. A caller that could
 * name a tenant could read another bank's risk scores, and the audit trail would show
 * nothing wrong — because a read leaves no trail.
 *
 * <p><strong>THE BREAKDOWN IS THE POINT.</strong> A bare number tells a reviewer nothing
 * they could act on or defend. The breakdown says which question was asked, what the
 * customer answered, what that answer was worth and how much of the score it carried — so
 * a reviewer can disagree with the platform on the FACTS rather than on the arithmetic.
 */
@RestController
@RequestMapping("/dashboard/v1/reviews/risk")
public class RiskScoreController {

    private static final Logger log = LoggerFactory.getLogger(RiskScoreController.class);

    /**
     * The roles that may read a case's risk.
     *
     * <p><strong>MAKER AND CHECKER, AND NOT THE TENANT ADMINISTRATOR.</strong> The
     * administrator configures the rules; the two reviewers work under them. A person who
     * can change the matrix and then read a case's score has both halves of the control,
     * and nothing else in the platform gives them both.
     */
    private static final List<String> REVIEWER_ROLES = List.of("MAKER", "CHECKER");

    private final RiskScoringService scoringService;

    private final AuthService authService;

    public RiskScoreController(RiskScoringService scoringService, AuthService authService) {
        this.scoringService = scoringService;
        this.authService = authService;
    }

    /**
     * A case's risk score, with its breakdown.
     *
     * <p><strong>A CASE WITH NO SCORE IS NOT A 404, AND IT IS NOT A 500 EITHER.</strong>
     * The case exists and the reviewer is asking a real question about it; the answer is
     * "it has not been scored yet", which is a fact about the case, not a missing
     * resource. So the response is a 200 and the console shows "No risk score yet".
     *
     * <p><strong>AND "NO SCORE" IS AN OBJECT, NOT A NULL.</strong> The envelope forbids a
     * null payload — {@code ApiResponse.success(null, …)} throws
     * {@code IllegalArgumentException}, so a case with no score answered 500 and the
     * reviewer saw "the platform is broken" instead of "this case has no score yet".
     * The no-score state is therefore a VIEW with no score in it, so the response says
     * what it means in a way the client can read without a null check on a field that
     * might be absent.
     *
     * @param applicationId the case
     * @return the score, or the "no score yet" view when the case has none
     */
    @GetMapping("/{applicationId}")
    public ResponseEntity<ApiResponse<RiskScoreView>> read(
            @PathVariable UUID applicationId) {

        Caller caller = reviewer();
        RiskScoreView score = scoringService.read(caller.clientId(), applicationId);

        if (score == null) {
            return ResponseEntity.ok(
                    ApiResponse.success(RiskScoreView.notScored(), CorrelationIdHolder.getOrCreate()));
        }

        return ResponseEntity.ok(ApiResponse.success(score, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The caller — and the check that the caller may read a case's risk at all.
     *
     * <p><strong>THE ROLE IS READ FROM THE TABLE, NOT FROM THE TOKEN.</strong> The token's
     * roles can be stale — a revoked role has to stop working now, not when the token
     * expires — so the answer comes from {@link AuthService#rolesOf}.
     *
     * <p><strong>AND SOMEONE WHO MAY NOT READ IT GETS A 403, NOT A 404.</strong> The
     * score exists and the caller is authenticated; they are simply not allowed to see it.
     *
     * @return the caller
     */
    private Caller reviewer() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new ClientExceptions.Unprocessable(
                    "client.unauthenticated",
                    "This endpoint requires a reviewer's staff token.",
                    Map.of());
        }

        UUID actorId = authentication.getDetails() instanceof UUID id ? id : null;

        if (actorId == null) {
            log.info("A call to the risk route carried no staff user");
            throw new AccessDeniedException("Only a reviewer may read a case's risk.");
        }

        List<String> roles = authService.rolesOf(identity.clientId(), actorId);

        boolean isReviewer = roles.stream().anyMatch(REVIEWER_ROLES::contains);

        if (!isReviewer) {
            log.warn("User {} of tenant {} attempted to read a case's risk without a "
                    + "reviewer role", actorId, identity.clientId());
            throw new AccessDeniedException("Only a reviewer may read a case's risk.");
        }

        return new Caller(identity.clientId(), actorId);
    }

    /**
     * The caller of a reviewer route.
     *
     * @param clientId the tenant, from the JWT
     * @param actorId  the staff user, from the JWT
     */
    private record Caller(UUID clientId, UUID actorId) {
    }
}
