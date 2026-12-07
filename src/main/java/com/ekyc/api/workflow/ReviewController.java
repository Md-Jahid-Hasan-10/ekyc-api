package com.ekyc.api.workflow;

import com.ekyc.api.auth.StaffRoleService;
import com.ekyc.api.auth.model.UserRole;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.api.ApiResponse;
import com.ekyc.contracts.domain.ReasonCode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The reviewer's decisions — the HTTP surface over the workflow module.
 *
 * <p><strong>THIS CONTROLLER IS WHY THE WORKFLOW MODULE HAD NO HTTP AT ALL UNTIL NOW.</strong>
 * Task 9.1 built {@link ReviewService}, {@link VerdictService} and
 * {@link CorrectionService} as SERVICES, and MASTER.md never specified a controller for
 * them. So the four-eyes rule, the transition table and the correction path existed, were
 * tested, and were unreachable from outside the process — and task 9.11's pilot reviewer
 * page had nothing to call. **A rule that cannot be invoked is a rule that is never
 * enforced.**
 *
 * <p><strong>THE ROUTE IS A STAFF ROUTE, BECAUSE THE REVIEWER IS A PERSON.</strong> The
 * four-eyes rule is about PEOPLE: one person who holds both the maker and the checker role
 * is still one person, and a case that requires two reviewers must be decided by two
 * different people. A machine credential cannot be the second pair of eyes, and an API key
 * names a BANK, not a reviewer — so an action taken with an API key would put "the bank"
 * into the review row, and two requests with the same key would be the same "person" and
 * the second would be refused.
 *
 * <p>So the action lives under {@code /dashboard/v1/}, behind the staff JWT, and the
 * reviewer's identity comes from the token's {@code sub} — the user id the JWT filter puts
 * on the authentication. It is NEVER read from the request body, for the same reason the
 * tenant is never read from a body: **an identity the caller supplies is an identity the
 * caller chooses**, and a reviewer who named somebody else would put a decision in the
 * trail that the named person never made.
 *
 * <p><strong>THE ROLE THE REVIEWER ACTS IN IS READ FROM THE STORED ROLES, NOT FROM THE
 * REQUEST.</strong> A request that named its own queue would be a caller choosing whether
 * it is the maker or the checker — which is precisely the choice the four-eyes rule is
 * about. So the queue comes from the reviewer's own staff role: a user who holds MAKER acts
 * in the maker queue, a user who holds CHECKER acts in the checker queue, and a user who
 * holds both acts in whichever queue the CASE is in. A user who holds neither has no queue
 * to act in and is refused.
 *
 * <p><strong>THE TENANT ADMIN'S CARVE-OUT IS NOT AVAILABLE HERE, AND THAT IS DELIBERATE.</strong>
 * PRD §9.2 rule 9 lets a Tenant Admin act on behalf of a DEACTIVATED USER. This endpoint
 * does not offer that door, because the door requires naming the deactivated user whose
 * decision is being acted for — and that is a different act from the one this endpoint
 * offers, with a different audit shape. {@link CorrectionService#correctForDeactivatedUser}
 * is where that act lives, and it is a service call with an explicit subject.
 */
@RestController
@RequestMapping("/dashboard/v1/reviews")
public class ReviewController {

    private final ReviewService reviewService;

    private final VerdictService verdictService;

    private final WorkflowRepository repository;

    private final WorkflowTenantScope tenantScope;

    private final StaffRoleService staffRoleService;

    /**
     * @param reviewService    the review service
     * @param verdictService   the verdict service
     * @param repository       the workflow repository
     * @param tenantScope      the workflow tenant scope
     * @param staffRoleService the stored-roles reader
     */
    public ReviewController(ReviewService reviewService,
            VerdictService verdictService,
            WorkflowRepository repository,
            WorkflowTenantScope tenantScope,
            StaffRoleService staffRoleService) {
        this.reviewService = reviewService;
        this.verdictService = verdictService;
        this.repository = repository;
        this.tenantScope = tenantScope;
        this.staffRoleService = staffRoleService;
    }

    // -------------------------------------------------------------------------
    //  The decision.
    // -------------------------------------------------------------------------

    /**
     * Records a reviewer's action on a case.
     *
     * <p><strong>THE ACTION MAY BE APPROVE OR REJECT — AND THE OTHER THREE ACTS ARE NOT
     * OFFERED.</strong> The {@code case_reviews} table admits five actions, and the table
     * admits all five from the queues. But the transition table's {@code REQUEST_INFO},
     * {@code REFER} and {@code ESCALATE} cells all map a state to ITSELF — they are acts,
     * not transitions — and a pilot reviewer page whose buttons were "request info" and
     * "escalate" would need a whole second product around them. The pilot's two buttons
     * are the two that decide a case.
     *
     * <p><strong>AND THE FOUR-EYES RULE IS NOT THE CLIENT'S TO IMPLEMENT.</strong> The
     * reviewer may act twice, or act and then be told they may not; either way the SERVER
     * decides, and the refusal comes back with its reason. The pilot page renders that
     * refusal — it does not pre-empt it.
     *
     * @param applicationId the case
     * @param request       the action — the WHAT, never the WHO
     * @return the outcome
     */
    @PostMapping("/{applicationId}/decision")
    public ResponseEntity<ApiResponse<ReviewResponses.DecisionOutcome>> decide(
            @PathVariable UUID applicationId,
            @RequestBody ReviewRequests.ReviewAction request) {

        UUID clientId = currentClientId();
        UUID reviewerId = currentActorId();

        KycApplication.ReviewAction action = request.action();
        if (action != KycApplication.ReviewAction.APPROVE
                && action != KycApplication.ReviewAction.REJECT) {
            // THE TWO DECIDING ACTIONS ARE THE ONLY ONES OFFERED HERE.
            //
            // Refused as a 422 rather than mapped to the closest action: the transition
            // table has cells for the other three, but this endpoint is the PILOT's
            // endpoint, and a pilot reviewer page with an "escalate" button needs a
            // destination for the escalation that this API does not have.
            throw new WorkflowExceptions.Unprocessable(
                    "review.unsupported_action",
                    "This endpoint accepts APPROVE and REJECT. The other review actions are "
                            + "not part of the pilot reviewer's decision.",
                    Map.of("action", action == null ? null : action.value()));
        }

        // A REJECTION MUST CARRY A REASON CODE.
        //
        // PRD: the bank's rejection must be explainable by a stable code, and a rejection
        // with no code is a rejection nobody can report on. The code is also what the
        // customer-facing notification template reads — so a rejection without one has
        // nothing to render.
        if (action == KycApplication.ReviewAction.REJECT && request.reasonCode() == null) {
            throw new WorkflowExceptions.Unprocessable(
                    "review.reason_code_required",
                    "A rejection must carry a reason code. The reason code is what the "
                            + "customer's notification is built from.",
                    Map.of());
        }

        // THE QUEUE COMES FROM THE REVIEWER'S OWN STAFF ROLE.
        //
        // Not from the request — see the class javadoc. And the queue the reviewer acts in
        // is the queue the CASE is in, so a reviewer who holds both roles and is working a
        // PENDING_CHECKER case acts as the checker.
        KycApplication.ReviewerRole queue =
                queueFor(clientId, reviewerId, applicationId);

        ReviewService.ReviewOutcome outcome = reviewService.review(
                clientId,
                applicationId,
                reviewerId,
                new ReviewService.ReviewRequest(
                        queue,
                        action,
                        request.reasonCode(),
                        request.comment()),
                request.expectedVersion());

        CaseReview review = outcome.review()
                .orElseThrow(() -> new IllegalStateException(
                        "The review service returned no review and no refusal. One of the two "
                                + "must be present."));

        // THE VERDICT FOLLOWS THE REVIEW, AND ONLY THE CHECKER'S REVIEW PRODUCES ONE.
        //
        // workflow.md §6.4 and §6.5: the MAKER's review moves the case to PENDING_CHECKER
        // and writes NO verdict; the CHECKER's review moves it to ACCEPTED or REJECTED and
        // the verdict is the OUTCOME those reviews produced. So the verdict is recorded
        // after the review, and only when the review was the deciding one.
        //
        // AND THE QUEUE IS WHAT SAYS WHICH ONE IT WAS — NOT THE ACTION.
        //
        // The maker and the checker both press APPROVE or REJECT; the action does not
        // distinguish them and it must not be used to. What distinguishes them is the
        // queue the case was in when the reviewer acted, and that queue was resolved
        // BEFORE the review was written — from the case's own state, which is the state
        // the transition table moved.
        //
        // ASKING FOR A VERDICT AFTER A MAKER'S REVIEW IS REFUSED BY THE SERVER, AND THAT
        // REFUSAL MUST NOT REACH THE CALLER. A maker's approval is a SUCCESSFUL act: the
        // review is written, the case has moved to the checker's queue, and the case is
        // now waiting for its second pair of eyes. There is no verdict yet because the
        // checker has not acted. If the maker's approval were reported as a refusal, the
        // reviewer would be told they had failed at something they had done correctly —
        // and the case would sit in the checker's queue with the maker believing their
        // approval had been rolled back.
        //
        // AND A VERDICT THAT IS REFUSED DOES NOT UNDO THE REVIEW.
        //
        // The review has already been written and the case has already moved. The verdict
        // is refused only when the reviews disagree with the claimed outcome — and in that
        // case the trail shows a checker's approval and no verdict, which is the honest
        // state. Rolling the review back would leave the case moved with no trail, which
        // is worse.
        FinalVerdict verdict = null;
        if (queue == KycApplication.ReviewerRole.CHECKER) {
            VerdictService.VerdictOutcome verdictOutcome = verdictService.decide(
                    clientId,
                    applicationId,
                    action == KycApplication.ReviewAction.APPROVE
                            ? KycApplication.Verdict.APPROVE
                            : KycApplication.Verdict.REJECT,
                    request.reasonCode(),
                    review.decidedAt());

            // A REFUSED VERDICT IS A REFUSAL, AND THE CALLER IS TOLD.
            //
            // The checker's review is written and the case has moved, so the case file is
            // honest either way. But a checker's approval with no verdict behind it is not
            // what the reviewer asked for and not what the case now says, so the refusal
            // is surfaced rather than swallowed.
            if (verdictOutcome.refusal().isPresent()) {
                throw verdictOutcome.refusal().get();
            }

            verdict = verdictOutcome.verdict().orElse(null);
        }

        KycApplication application = tenantScope.inScope(clientId,
                () -> repository.findApplication(applicationId))
                .orElseThrow(WorkflowExceptions.CaseNotFound::new);

        return ResponseEntity.ok(ApiResponse.success(
                ReviewResponses.toOutcome(review, verdict, application.status(),
                        application.version()),
                CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  The reason codes.
    // -------------------------------------------------------------------------

    /**
     * The reason codes the platform knows.
     *
     * <p><strong>THIS EXISTS SO THE PILOT PAGE'S HARDCODED LIST CAN BE CHECKED AGAINST
     * SOMETHING.</strong> MASTER.md task 9.11 allows the page to hardcode the codes "with
     * a comment saying they must match the server enum" — and a comment is a promise
     * nobody keeps. This endpoint is the promise: the page fetches the list when it can
     * reach the API, and falls back to its hardcoded copy only when it cannot.
     *
     * @return the reason codes, in enum order
     */
    @GetMapping("/reason-codes")
    public ResponseEntity<ApiResponse<List<String>>> reasonCodes() {
        return ResponseEntity.ok(ApiResponse.success(
                ReviewResponses.reasonCodes(), CorrelationIdHolder.getOrCreate()));
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * The queue the reviewer acts in.
     *
     * <p><strong>THE CASE'S STATE DECIDES THE QUEUE, AND THE REVIEWER'S ROLES DECIDE
     * WHETHER THEY MAY ACT IN IT.</strong> A PENDING_MAKER case is in the maker's queue, so
     * the reviewer must hold MAKER; a PENDING_CHECKER case is in the checker's queue, so
     * they must hold CHECKER. A reviewer who holds both may work either queue — which is
     * the bank's normal arrangement — and the four-eyes rule still stops them filling both
     * on the SAME case.
     *
     * @param clientId      the tenant
     * @param reviewerId    the reviewer
     * @param applicationId the case
     * @return the queue
     */
    private KycApplication.ReviewerRole queueFor(UUID clientId, UUID reviewerId,
            UUID applicationId) {

        KycApplication application = tenantScope.inScope(clientId,
                () -> repository.findApplication(applicationId))
                .orElseThrow(WorkflowExceptions.CaseNotFound::new);

        List<String> roles = staffRoleService.roles(clientId, reviewerId);

        KycApplication.ReviewerRole queue = switch (application.status()) {
            case PENDING_MAKER -> KycApplication.ReviewerRole.MAKER;
            case PENDING_CHECKER -> KycApplication.ReviewerRole.CHECKER;
            default -> null;
        };

        if (queue == null) {
            // THE CASE IS NOT IN A REVIEW QUEUE.
            //
            // The state machine will refuse the action too, but the state machine's
            // refusal says "that action is not allowed while the case is ACCEPTED" — which
            // does not tell the reviewer that the real problem is that THEY hold no role.
            // The more specific fact is checked first, for the same reason the high-risk
            // rule is checked before the others.
            throw new WorkflowExceptions.Unprocessable(
                    "review.case_not_in_queue",
                    "This case is not waiting for a review. It is " + application.status().value()
                            + ".",
                    Map.of("status", application.status().value()));
        }

        boolean permitted = switch (queue) {
            case MAKER -> roles.contains(UserRole.MAKER.code());
            case CHECKER -> roles.contains(UserRole.CHECKER.code());
        };

        if (!permitted) {
            // THE REVIEWER HOLDS NO ROLE IN THE QUEUE THE CASE IS IN.
            //
            // This is the refusal the pilot page shows honestly. The control is not hidden
            // and the change is not pretended to have worked: the server says the reviewer
            // may not act here, and the page says so.
            throw new WorkflowExceptions.Unprocessable(
                    "review.role_not_permitted",
                    "Your role does not let you review cases in this queue. The case is in the "
                            + "checker queue, which needs the CHECKER role.",
                    Map.of(
                            "requiredRole", queue == KycApplication.ReviewerRole.MAKER
                                    ? UserRole.MAKER.code()
                                    : UserRole.CHECKER.code(),
                            "status", application.status().value()));
        }

        return queue;
    }

    /**
     * The calling tenant.
     *
     * <p>Read from the principal, which the JWT filter sets from the token's
     * {@code clientId} claim. Never from a path parameter, a header or a body field — a
     * tenant must never be something the caller chooses.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new WorkflowExceptions.Unprocessable(
                    "review.unauthenticated",
                    "This endpoint requires a staff session.",
                    Map.of());
        }

        return identity.clientId();
    }

    /**
     * The calling reviewer.
     *
     * <p>Read from the authentication's DETAILS, which the JWT filter sets to the staff
     * user's id — the token's {@code sub}. This is the "who" that lands in the review row,
     * and it is the credential that made the call, never a value the caller supplied.
     *
     * @return the reviewer's identifier
     */
    private UUID currentActorId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null || !(authentication.getDetails() instanceof UUID actorId)) {
            throw new WorkflowExceptions.Unprocessable(
                    "review.unauthenticated",
                    "This endpoint requires a staff session.",
                    Map.of());
        }

        return actorId;
    }
}
