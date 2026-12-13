package com.ekyc.api.workflow;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.auth.StaffBranchResolver;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.api.workflow.model.ReviewRequests;
import com.ekyc.api.workflow.model.ReviewResponses;
import com.ekyc.contracts.api.ApiResponse;
import com.ekyc.contracts.domain.ReasonCode;
import java.util.Arrays;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The reviewer's decision surface.
 *
 * <p><strong>THIS IS THE ROUTE THE PILOT REVIEWER USES, AND IT IS A STAFF ROUTE.</strong>
 * Everything under {@code /dashboard/v1/} is authenticated by the staff JWT filter, and
 * the tenant comes from the token's {@code clientId} claim — never from a parameter, a
 * header or a body field. A tenant must never be something the caller chooses, because a
 * caller that could name its own tenant could decide another bank's case.
 *
 * <p><strong>THE REVIEWER COMES FROM THE TOKEN, AND THE QUEUE COMES FROM THE CASE.</strong>
 * The body carries the WHAT and never the WHO: no reviewer field, no actor field, no user
 * field, and no role field either. The reviewer is the token's {@code sub}, and the queue
 * the reviewer acts in is decided by where the case is — {@code PENDING_MAKER} is the
 * maker queue and {@code PENDING_CHECKER} is the checker queue. An identity the caller
 * supplies is an identity the caller chooses, and the four-eyes rule is precisely about
 * not letting the caller choose who decided.
 *
 * <p><strong>AND THE VERDICT IS WRITTEN ONLY BY A CHECKER.</strong> The verdict is the
 * checker's outcome — workflow.md §6.4 has the maker write the review and move the case to
 * {@code PENDING_CHECKER}, and §6.5 has the checker write the review <em>and</em> the
 * verdict. So this controller calls {@link VerdictService#decide} only when the review was
 * made in the checker queue.
 *
 * <p><strong>AND THAT IS NOT A MATTER OF TASTE.</strong> A maker's rejection moves the
 * case to {@code REJECTED} and leaves no verdict — and {@code VerdictService.decide}
 * <em>refuses</em> that case with {@code IllegalTransition}, because the deciding review is
 * the maker's and the case is rejected. So a controller that called {@code decide}
 * whenever the case ended would record the maker's rejection and then answer it with a
 * 422: the decision would have succeeded and the client would be told it failed. The
 * queue role is the discriminator, and it is the one the trail itself records.
 *
 * @see ReviewService the service that records the review
 * @see VerdictService the service that writes the verdict
 */
@RestController
@RequestMapping("/dashboard/v1/reviews")
public class ReviewController {

    private static final Logger log = LoggerFactory.getLogger(ReviewController.class);

    /**
     * The roles that may act on a case.
     *
     * <p><strong>AN ADMINISTRATOR IS NOT IN THIS LIST, AND THAT IS A DELIBERATE CHANGE.</strong>
     * The platform's own requirement is that an administrator may CREATE branches, CREATE
     * maker and checker staff, ASSIGN branches, and VIEW every request — and may not
     * accept, reject, approve, or change a request's status, "including through direct
     * API calls". The administration roles were here once, and the live probe found the
     * consequence: an administrator's POST to this route returned 200 and wrote a review
     * row. The list route's read is unaffected — an administrator still sees every
     * branch's cases, because the branch check below is about the CASE, not about the
     * person.
     *
     * <p><strong>THE CHECK IS "HOLDS A REVIEWER ROLE", NOT "HOLDS THE QUEUE ROLE".</strong>
     * The transition table's TENANT_ADMIN and PLATFORM_ADMIN rows are the union of the
     * maker's and the checker's, so a controller-level "must hold the queue role" would be
     * a SECOND and NARROWER table — and one the audit trail could not evidence anyway,
     * because {@code case_reviews.role} records the QUEUE a person acted in, not the staff
     * role they hold.
     */
    private static final List<String> REVIEWER_ROLES = List.of("MAKER", "CHECKER");

    /**
     * The roles that may not act on a case, and whose refusal says so.
     *
     * <p><strong>THE ADMINISTRATOR'S REFUSAL MUST NOT BE MISREPORTED AS A BRANCH
     * PROBLEM.</strong> An administrator may see every branch, so "not your branch" would
     * be false of them — and a refusal that names the wrong reason sends the caller
     * looking for a branch assignment they already do not need. So the administrator is
     * refused for what is actually true of them: they hold no role that may act.
     */
    private static final List<String> ADMIN_ROLES = List.of("TENANT_ADMIN", "PLATFORM_ADMIN");

    private final ReviewService reviewService;

    private final VerdictService verdictService;

    private final WorkflowService workflowService;

    private final AuthService authService;

    private final StaffBranchResolver branchResolver;

    /**
     * @param reviewService   the service that records a review
     * @param verdictService  the service that writes a verdict
     * @param workflowService the service that reads a case
     * @param authService     the service that reads a user's stored roles
     * @param branchResolver  the resolver for the caller's branch assignment
     */
    public ReviewController(ReviewService reviewService,
            VerdictService verdictService,
            WorkflowService workflowService,
            AuthService authService,
            StaffBranchResolver branchResolver) {
        this.reviewService = reviewService;
        this.verdictService = verdictService;
        this.workflowService = workflowService;
        this.authService = authService;
        this.branchResolver = branchResolver;
    }

    /**
     * The reason codes the platform knows.
     *
     * <p><strong>THE CODES ARE THE STABLE STRINGS, IN ENUM ORDER.</strong> The code
     * string is what the bank stores in its own systems, and the constant name is free to
     * change — so this serves {@link ReasonCode#code()}, never {@code name()}. The order
     * is the enum's, so the list is stable and a reviewer sees the same list every time.
     *
     * <p><strong>AND THE RESPONSE IS THE ENVELOPE, NOT A BARE ARRAY.</strong> Every
     * response on this platform is an {@link ApiResponse}, and the client unwraps
     * {@code data}. A bare array would be a second response shape — and the client would
     * read {@code data} as undefined and fall back to a hard-coded list, which is a
     * failure that looks like success.
     *
     * @return the reason codes
     */
    @GetMapping("/reason-codes")
    public ResponseEntity<ApiResponse<List<String>>> reasonCodes() {
        List<String> codes = Arrays.stream(ReasonCode.values())
                .map(ReasonCode::code)
                .toList();

        return ResponseEntity.ok(ApiResponse.success(codes, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Records a reviewer's decision on a case.
     *
     * <p><strong>THE ORDER OF THE CHECKS IS THE MEANING.</strong>
     *
     * <ol>
     *   <li><strong>The user is a reviewer.</strong> A token whose user holds no role row
     *       is refused before the case is even looked at.</li>
     *   <li><strong>The case exists and is this tenant's.</strong> A case in another
     *       tenant is invisible — the workflow tables are RLS-protected — so it reads as
     *       "not found", and the two answers are the same one.</li>
     *   <li><strong>The case is in a queue.</strong> A decided case is in no queue, and
     *       acting on it is a different thing from deciding it.</li>
     *   <li><strong>The reason code is one the platform knows.</strong> An unrecognised
     *       code is a well-formed request carrying a value we do not have — a 422 that
     *       names the legal values, not a 400.</li>
     *   <li><strong>A rejection carries a reason.</strong> A rejection nobody can report
     *       on is not a decision.</li>
     *   <li><strong>The review is recorded.</strong> The service raises its refusals
     *       outside its own transaction, so a refusal never leaves a half-written trail.</li>
     *   <li><strong>The verdict, if a checker acted.</strong></li>
     * </ol>
     *
     * @param applicationId the case
     * @param request       the decision
     * @return the outcome
     */
    @PostMapping("/{applicationId}/decision")
    public ResponseEntity<ApiResponse<ReviewResponses.DecisionOutcome>> decide(
            @PathVariable UUID applicationId,
            @RequestBody ReviewRequests.Decision request) {

        UUID clientId = currentClientId();
        UUID reviewerId = currentReviewerId();

        // THE REVIEWER MUST BE A REVIEWER.
        List<String> staffRoles = requireReviewerStanding(clientId, reviewerId);

        // THE CASE, AND THE QUEUE IT IS IN.
        KycApplication application = workflowService.require(clientId, applicationId);

        // AND THE CASE MUST BE INSIDE THE REVIEWER'S REACH.
        //
        // The list route's restriction is a WHERE clause, and a WHERE clause on a list
        // does nothing for a decision on a case named by id — so the boundary is checked
        // here, independently. The check runs BEFORE the queue is derived and BEFORE the
        // review is written, so a refused decision leaves no trail: no review row, no
        // status change, no version bump. A case the reviewer had no business touching
        // must not appear in the audit history at all.
        requireBranchStanding(clientId, reviewerId, staffRoles, application);

        KycApplication.ReviewerRole queueRole = queueRoleFor(application.status());

        // THE REVIEWER MUST BE ABLE TO WORK THE QUEUE THE CASE IS IN.
        //
        // The queue comes from the CASE, but the reviewer's authority to work that queue
        // comes from the reviewer's OWN staff role. Binding the two is what makes the
        // maker and the checker two different JOBS rather than two different moments.
        //
        // WITHOUT THIS, A CHECKER COULD TAKE THE MAKER'S APPROVAL — and the case would
        // reach the checker queue having had no maker's eyes on it at all, because the
        // review row records the QUEUE and the trail would say "MAKER APPROVED" while no
        // maker had done it. The four-eyes rule counts ACTS and would see two of them and
        // be satisfied, so it cannot catch this: it is not able to tell that the second
        // pair of eyes was the first pair of eyes doing both jobs.
        //
        // And the reverse — a MAKER taking the checker's approval — is worse still: the
        // maker approves, the maker checks, and the case is ACCEPTED with a verdict that
        // was written by the same person on both sides.
        //
        // THE CHECK ITSELF LIVES IN THE SERVICE, and it is passed the roles rather than
        // making the check here. The service is where the four-eyes rule lives, and the
        // two rules answer different questions about the same act — so they are applied
        // together, in one place, in a defined order. See ReviewService.decide.

        // THE REASON CODE, IF THERE IS ONE.
        ReasonCode reasonCode = resolveReasonCode(request.reasonCode());

        // A REJECTION CARRIES A REASON.
        if (request.action() == KycApplication.ReviewAction.REJECT && reasonCode == null) {
            throw new WorkflowExceptions.Unprocessable(
                    "review.rejection_requires_reason_code",
                    "A rejection must carry a reason code. The reason code is what the "
                            + "customer's notification is built from, and a rejection nobody "
                            + "can report on is not a decision.",
                    Map.of());
        }

        // THE REVIEW.
        //
        // The service raises its own refusals outside its transaction, so a refused
        // decision leaves no trail — which is what the house shape requires.
        ReviewService.ReviewOutcome outcome = reviewService.review(
                clientId,
                applicationId,
                reviewerId,
                new ReviewService.ReviewRequest(queueRole, request.action(), reasonCode,
                        request.comment()),
                request.expectedVersion(),
                staffRoles);

        CaseReview review = outcome.review().orElseThrow();

        KycApplication after = workflowService.require(clientId, applicationId);

        // THE VERDICT, ONLY IF A CHECKER ACTED *AND* THE ACT DECIDED SOMETHING.
        //
        // The maker's act moves the case and writes the review and NO verdict — and
        // decide() would REFUSE a maker's rejection, so calling it here would answer a
        // decision that succeeded with a 422.
        //
        // AND THE CHECKER'S NON-DECIDING ACTS ARE THE SAME CASE, IN THE OTHER
        // DIRECTION. A checker may REFER, REQUEST_INFO or ESCALATE, and all three LEAVE
        // THE CASE IN PENDING_CHECKER — they are "acts, not transitions": the reviewer
        // raises the case for the humans without deciding it.
        //
        // THE BUG THIS GUARDS WAS MEASURED, NOT INFERRED. The controller used to map
        // every non-APPROVE checker action to Verdict.REJECT:
        //
        //     request.action() == APPROVE ? Verdict.APPROVE : Verdict.REJECT
        //
        // So a checker's REFER asked `decide` to record a REJECT verdict. `decide` read
        // the trail, found that the deciding review was a REFER and not an
        // APPROVE/REJECT, and refused — so the API answered 422 for an act that had
        // SUCCEEDED, and the review row was already written. A reviewer who escalated a
        // case would have seen a refusal for a decision that was recorded, and the pilot
        // page would have said the decision failed while it had worked.
        //
        // So the condition is TWO-PART, and it is exactly the condition the state
        // machine's own deciding-review rule uses: a verdict is written for a case in
        // the checker queue when the checker APPROVED or REJECTED it. A REFER is not a
        // decision, so it writes no verdict — and the response says so, with a null
        // verdict and a null decision source.
        boolean theCheckerDecided = queueRole == KycApplication.ReviewerRole.CHECKER
                && (request.action() == KycApplication.ReviewAction.APPROVE
                        || request.action() == KycApplication.ReviewAction.REJECT);

        if (!theCheckerDecided) {
            return ResponseEntity.ok(ApiResponse.success(
                    new ReviewResponses.DecisionOutcome(review.id(), null, null,
                            after.status().value(), after.version(), review.decidedAt()),
                    CorrelationIdHolder.getOrCreate()));
        }

        VerdictService.VerdictOutcome verdictOutcome = verdictService.decide(
                clientId,
                applicationId,
                request.action() == KycApplication.ReviewAction.APPROVE
                        ? KycApplication.Verdict.APPROVE
                        : KycApplication.Verdict.REJECT,
                reasonCode,
                review.decidedAt());

        FinalVerdict verdict = verdictOutcome.verdict().orElseThrow();

        // THE CASE'S STATUS AND VERSION ARE READ AFTER THE VERDICT, because the verdict
        // is part of what happened and the response describes the case as it now stands.
        after = workflowService.require(clientId, applicationId);

        return ResponseEntity.ok(ApiResponse.success(
                new ReviewResponses.DecisionOutcome(review.id(), verdict.verdict().value(),
                        verdict.decisionSource().value(), after.status().value(),
                        after.version(), review.decidedAt()),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The queue a case in this status is worked in.
     *
     * <p><strong>ANY STATUS THAT IS NOT A QUEUE IS REFUSED, AND THE REFUSAL NAMES THE
     * STATUS.</strong> The case is in {@code ACCEPTED} or {@code REJECTED}, and deciding it
     * again is not a thing a reviewer does — the platform administrator's re-open is a
     * different act with different audit semantics, and it has its own route.
     *
     * <p><strong>AND THIS REFUSAL IS REDUNDANT WITH THE TABLE'S, AND THAT IS DELIBERATE
     * (D140).</strong> {@link DecisionStateMachine} refuses an approval of a decided case
     * with the same exception, the same status and the same {@code fromStatus} — so the
     * two refusals are the same answer, and an integration test cannot tell them apart.
     * The break that DOES tell them apart is to make THIS branch throw something the
     * table cannot produce — a 500 — and it went red, which proves this branch is the
     * one that fires.
     *
     * <p>The redundancy is worth keeping for two reasons. The table is the authority on
     * what is legal, and this branch is the earlier of the two refusals: it runs before
     * the four-eyes check, before the version check and before any write, so a decided
     * case is refused without the request ever reaching the service. And the refusal
     * here is the one that can be written FOR the reviewer — the table's refusal
     * answers about the action, and this one answers about the case the reviewer was
     * looking at.
     *
     * @param status the case's status
     * @return the queue
     */
    private KycApplication.ReviewerRole queueRoleFor(KycApplication.Status status) {
        return switch (status) {
            case PENDING_MAKER -> KycApplication.ReviewerRole.MAKER;
            case PENDING_CHECKER -> KycApplication.ReviewerRole.CHECKER;
            default -> throw new WorkflowExceptions.IllegalTransition(status.value());
        };
    }

    /**
     * The reason code, if the request carried one the platform knows.
     *
     * <p><strong>AN UNKNOWN CODE IS A 422, AND THE 422 NAMES THE LEGAL VALUES.</strong>
     * {@code ReasonCode.fromCode} returns null for a code it does not know — a code from
     * a future version must not crash the consumer. The caller is told which codes exist,
     * because a reviewer who typed a code that does not exist needs to know that, not to
     * be told their request was malformed.
     *
     * @param code the code the caller sent, or null
     * @return the reason code, or null when there is none
     */
    private ReasonCode resolveReasonCode(String code) {
        if (code == null || code.isBlank()) {
            return null;
        }

        ReasonCode reasonCode = ReasonCode.fromCode(code);
        if (reasonCode == null) {
            throw new WorkflowExceptions.Unprocessable(
                    "review.unknown_reason_code",
                    "That reason code is not one the platform knows. Valid values are: "
                            + String.join(", ", Arrays.stream(ReasonCode.values())
                                    .map(ReasonCode::code).toList()) + ".",
                    Map.of("reasonCode", code));
        }

        return reasonCode;
    }

    /**
     * Refuses a user who holds no reviewer role, and returns the roles they do hold.
     *
     * <p><strong>THE ROLES ARE READ FROM THE DATABASE, NOT FROM THE TOKEN.</strong> The
     * token carries the roles the user held when it was issued; a role granted or revoked
     * since then lives only in the table. A permission check that read the token would
     * honour a revoked role until the token expired.
     *
     * <p><strong>AND THE ROLES ARE RETURNED, NOT JUST CHECKED.</strong> The same list
     * answers the queue question — which queue this reviewer may work — and reading it
     * once means the two answers cannot come from two different reads of the database.
     *
     * @param clientId   the tenant
     * @param reviewerId the user
     * @return the reviewer's stored staff roles
     */
    private List<String> requireReviewerStanding(UUID clientId, UUID reviewerId) {
        List<String> roles = authService.rolesOf(clientId, reviewerId);

        boolean isReviewer = roles.stream().anyMatch(REVIEWER_ROLES::contains);

        if (!isReviewer) {
            // AN ADMINISTRATOR IS REFUSED FOR WHAT IS TRUE OF THEM, NOT FOR A BRANCH.
            //
            // The administrator may see every branch, so "not your branch" would be
            // false of them — and a refusal that names the wrong reason sends the caller
            // looking for a branch assignment they do not need. The reason is the role:
            // administration is not review.
            boolean isAdmin = roles.stream().anyMatch(ADMIN_ROLES::contains);

            log.warn("User {} of tenant {} attempted a review without a reviewer role"
                    + " (administrator: {})", reviewerId, clientId, isAdmin);

            throw new AccessDeniedException(isAdmin
                    ? "An administrator may view requests but may not decide them. "
                            + "Acting on a case requires a maker or a checker role."
                    : "This user holds no role that may act on a case.");
        }

        return roles;
    }

    /**
     * Refuses a case that is outside the reviewer's branch.
     *
     * <p><strong>THE CASE'S BRANCH IS WHERE THE CUSTOMER APPLIED, AND THE REVIEWER'S IS
     * WHERE THEY WORK.</strong> A case raised at BRANCH-001 belongs to the maker and the
     * checker assigned to BRANCH-001. A maker at BRANCH-002 has no business deciding it,
     * however senior they are, because the branch is the routing rule and not a
     * preference.
     *
     * <p><strong>AND THE REFUSAL IS "NOT FOUND", NOT "FORBIDDEN".</strong> A 403 tells the
     * caller the case EXISTS, which is itself a disclosure — and it is a disclosure about
     * another branch's workload. {@link WorkflowExceptions.CaseNotFound} says only that
     * the case does not exist for this caller, so asking for another branch's case and
     * asking for a case that never existed produce byte-equal answers. The list route
     * refuses the same way, with {@code RecordExceptions.RecordNotFound}.
     *
     * <p><strong>AND A REVIEWER WITH NO ASSIGNMENT MAY DECIDE NOTHING.</strong> Not every
     * branch, and not the cases that belong to no branch — those are the administrator's.
     * This is the case that would be ambiguous if the check compared only branch codes,
     * and it is why the resolver answers with a scope rather than a branch string.
     *
     * @param clientId   the tenant
     * @param reviewerId the reviewer
     * @param staffRoles the reviewer's stored staff roles
     * @param application the case
     */
    private void requireBranchStanding(UUID clientId, UUID reviewerId,
            List<String> staffRoles, KycApplication application) {
        StaffBranchResolver.BranchScope scope =
                branchResolver.resolve(clientId, reviewerId, staffRoles);

        // SOMEONE WHO SEES EVERY BRANCH MAY ACT IN EVERY BRANCH.
        //
        // This is the branch rule, not the role rule. The role rule — an administrator
        // may not decide at all — was applied above, and it is a separate question.
        if (scope.coversEveryBranch()) {
            return;
        }

        String callerBranch = scope.branchCode();

        // NO ASSIGNMENT, NO CASES.
        if (callerBranch == null) {
            log.warn("Reviewer {} of tenant {} has no branch assignment and attempted to "
                    + "decide case {}", reviewerId, clientId, application.id());
            throw new WorkflowExceptions.CaseNotFound();
        }

        // AND A CASE WITH NO BRANCH BELONGS TO NO REVIEWER.
        //
        // The cases that belong to no branch are the administrator's to read; no maker
        // works them, because there is no branch to work them in.
        if (!callerBranch.equals(application.branchCode())) {
            log.warn("Reviewer {} of tenant {} at branch {} attempted to decide case {} in "
                    + "branch {}", reviewerId, clientId, callerBranch, application.id(),
                    application.branchCode());
            throw new WorkflowExceptions.CaseNotFound();
        }
    }

    /**
     * The calling tenant.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            throw new WorkflowExceptions.Unprocessable(
                    "review.unauthenticated",
                    "This endpoint requires the reviewer's staff token.",
                    Map.of());
        }

        return identity.clientId();
    }

    /**
     * The reviewer.
     *
     * <p><strong>THIS IS THE TOKEN'S {@code sub}, CARRIED IN THE AUTHENTICATION'S
     * DETAILS.</strong> The JWT filter parses the {@code sub} claim as the staff user's
     * UUID, looks the user up, and puts the UUID in {@code setDetails}. So the reviewer
     * here is the person the token names, and the four-eyes check downstream compares THAT
     * person against the trail.
     *
     * @return the reviewer's user identifier
     */
    private UUID currentReviewerId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null || !(authentication.getDetails() instanceof UUID reviewerId)) {
            throw new WorkflowExceptions.Unprocessable(
                    "review.unauthenticated",
                    "This endpoint requires the reviewer's staff token.",
                    Map.of());
        }

        return reviewerId;
    }
}
