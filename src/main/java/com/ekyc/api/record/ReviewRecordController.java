package com.ekyc.api.record;

import com.ekyc.api.auth.AuthService;
import com.ekyc.api.auth.StaffBranchResolver;
import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.api.common.TenantContextInterceptor.TenantIdentity;
import com.ekyc.api.workflow.model.CaseAuditEvent;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.contracts.api.ApiResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The reviewer's view of the cases — over the STAFF token, not the bank's key.
 *
 * <p><strong>WHY THIS ROUTE EXISTS AT ALL.</strong> The reviewer queue in {@code ekyc-web}
 * reads its case list from {@code GET /api/v1/kyc-records}, which is behind the API key,
 * and acts through {@code /dashboard/v1/reviews/**}, which is behind the staff JWT. So the
 * page asked a human being to paste the bank's MACHINE credential into a browser, and the
 * queue stayed permanently empty without it — {@code loadRecords} returned early when the
 * key was absent, so the reviewer saw an empty table and no explanation.
 *
 * <p>That is wrong on the platform's own terms. The bank's API key names a BANK, not a
 * person, and it is a server-to-server credential: the whole handoff design exists so that
 * a bank's key never sits in an end-user's hands, because a key in a browser is a key in a
 * shared machine's clipboard and history. The four-eyes rule is about PEOPLE, so the person
 * is the one whose credential must be presented — and the person already signed in.
 *
 * <p><strong>SO THE SAME DATA IS SERVED HERE, OVER THE STAFF TOKEN.</strong> The responses
 * are byte-for-byte the bank route's, because they are the same records: the same merged
 * view, the same masking, the same omission of reviewer comments and thresholds. The
 * difference is only WHO is asking. The bank route is for the bank's own backend, and it
 * stays exactly where it is — a bank may keep integrating against it.
 *
 * <p><strong>AND THE TENANT IS READ FROM THE PRINCIPAL, EXACTLY AS THE BANK ROUTE DOES.</strong>
 * The staff JWT filter puts the token's {@code clientId} into the principal's
 * {@link TenantIdentity}, so this controller reads the tenant the same way
 * {@link RecordController} does — from the credential, never from a parameter, a header or
 * a body field. A tenant must never be something the caller chooses, because a caller that
 * could name its own tenant could read another bank's records.
 *
 * <p><strong>THE MERGED VIEW IS STILL RLS-PROTECTED, AND THAT IS WHAT MAKES THIS SAFE.</strong>
 * The reads run in the record module's own tenant scope, so the row-level security on the
 * view's base tables applies. A case in another tenant is not merely hidden — it does not
 * exist, and the answer is the same {@code record.not_found} a genuinely missing record
 * gets, so a reviewer cannot probe for another bank's cases.
 *
 * <p><strong>AND THE REVIEWER'S STANDING IS NOT CHECKED HERE.</strong> This route READS the
 * queue. Whether the caller may act on a case is decided by the decision route, which
 * checks the stored role rows and applies the four-eyes rule. A read is not an act, and
 * putting the standing check here would mean two places deciding who may review — and two
 * implementations drift.
 *
 * @see RecordController the bank's machine-facing route to the same records
 * @see RecordService the service both routes share
 */
@RestController
@RequestMapping("/dashboard/v1/reviews/records")
public class ReviewRecordController {

    /**
     * The platform tier's own role code.
     *
     * <p><strong>THE PLATFORM TIER IS NOT A REVIEWER.</strong> The platform tier manages
     * banks; a bank's cases are judged by that bank's own staff. So this route — which
     * serves a bank's case list — refuses the platform administrator.
     */
    private static final String PLATFORM_ADMIN_ROLE = "PLATFORM_ADMIN";

    private final RecordService recordService;

    private final AuthService authService;

    private final StaffBranchResolver branchResolver;

    /**
     * @param recordService  the merged-records service
     * @param authService    the role reader, for the caller's stored roles
     * @param branchResolver the resolver for the caller's branch assignment
     */
    public ReviewRecordController(
            RecordService recordService,
            AuthService authService,
            StaffBranchResolver branchResolver) {
        this.recordService = recordService;
        this.authService = authService;
        this.branchResolver = branchResolver;
    }

    /**
     * The reviewer's list of cases.
     *
     * <p><strong>THE PARAMETERS ARE THE BANK ROUTE'S, VERBATIM.</strong> The reviewer
     * filters the same way the bank's integration filters — status, risk grade, branch, date
     * range — because the reviewer is looking at the same cases the bank will later read
     * through its own key. Two filter vocabularies over one queue would mean a reviewer
     * could not find the case the bank is asking about.
     *
     * <p><strong>AND AN UNKNOWN STATUS IS REFUSED, NOT COERCED.</strong> A filter that
     * matched nothing would look exactly like a filter for a status with no cases, and a
     * reviewer would read it as "there is nothing to do" rather than "you spelled it
     * wrong".
     *
     * @param customerReference the bank's identifier for the customer, or null
     * @param status           the status to filter on, or null
     * @param branchCode       the branch, or null
     * @param riskGrade        the risk grade, or null
     * @param from             the start of the date range, or null
     * @param to               the end of the date range, or null
     * @param page             the zero-based page index
     * @param size             the page size
     * @return the page
     */
    @GetMapping
    public ResponseEntity<ApiResponse<RecordResponses.RecordPage>> list(
            @RequestParam(required = false) String customerReference,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String branchCode,
            @RequestParam(required = false) String riskGrade,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {

        UUID clientId = currentClientId();

        refusePlatformAdministrator(clientId);

        RecordService.BranchRestriction restriction = currentRestriction(clientId);

        if (!RecordService.isKnownStatus(status)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unknown_status",
                    "The status '" + status + "' is not one the platform knows. Valid values "
                            + "are: IN_PROGRESS, FAILED, ABANDONED, PENDING_MAKER, "
                            + "PENDING_CHECKER, ACCEPTED, REJECTED.",
                    Map.of("status", status));
        }

        // AND THE RISK GRADE IS CHECKED THE SAME WAY.
        //
        // A grade the platform does not know would match no rows, and an EMPTY LIST
        // looks exactly like "there are no cases at that grade" — so a reviewer who
        // spelled a grade wrong would read the queue as empty and go home. The status
        // filter is refused for exactly this reason, and a filter that refuses one
        // unknown value must refuse them all: a reviewer who learns that a mistyped
        // status is refused will reasonably expect a mistyped grade to be refused too.
        if (!RecordService.isKnownRiskGrade(riskGrade)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unknown_risk_grade",
                    "The risk grade '" + riskGrade + "' is not one the platform knows. Valid "
                            + "values are: LOW, MEDIUM, HIGH.",
                    Map.of("riskGrade", riskGrade));
        }

        RecordService.RecordPage found = recordService.list(clientId,
                new RecordService.Query(customerReference, status, branchCode, riskGrade,
                        from, to),
                restriction, page, size);

        List<RecordResponses.Record> records = found.records().stream()
                .map(record -> {
                    List<CaseReview> reviews = record.applicationId() == null
                            ? List.of()
                            : recordService.reviews(clientId, record.applicationId());

                    FinalVerdict verdict = record.applicationId() == null
                            ? null
                            : recordService.verdict(clientId, record.applicationId())
                                    .orElse(null);

                    return RecordResponses.toListRecord(record, reviews, verdict);
                })
                .toList();

        RecordResponses.RecordPage body = new RecordResponses.RecordPage(
                records, found.page());

        return ResponseEntity.ok(ApiResponse.success(body, CorrelationIdHolder.getOrCreate()));
    }

    /**
     * One case, with its decision trail.
     *
     * <p><strong>THE IDENTIFIER MAY BE A SESSION ID OR AN APPLICATION ID.</strong> The
     * merged view is one row per ATTEMPT, so an attempt that was never submitted has a
     * session id and no application id — and a reviewer who has just opened such a row
     * must still be able to see it. Both are tried, the application id first, because a case
     * is the thing the bank's own systems track after submission.
     *
     * @param id the session id or the application id
     * @return the record
     */
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<RecordResponses.Record>> find(@PathVariable UUID id) {
        UUID clientId = currentClientId();

        refusePlatformAdministrator(clientId);

        KycRecord record = recordService.find(clientId, id)
                .orElseThrow(RecordExceptions.RecordNotFound::new);

        // AND THE CASE MUST BE INSIDE THE CALLER'S REACH.
        //
        // The list route's restriction is a WHERE clause, and a WHERE clause on a list
        // does nothing for a single-record read: this route fetches by id. So the same
        // boundary is applied here — a case from another branch is refused.
        //
        // The refusal is RecordNotFound, the SAME answer a genuinely missing record
        // gets, so a reviewer cannot turn this route into an oracle: asking for another
        // branch's case and asking for a case that never existed produce byte-equal
        // responses. A 403 would tell the caller the case EXISTS, and "not your branch"
        // would tell them whose it is.
        requireWithinReach(clientId, record);

        List<CaseReview> reviews = record.applicationId() == null
                ? List.of()
                : recordService.reviews(clientId, record.applicationId());

        FinalVerdict verdict = record.applicationId() == null
                ? null
                : recordService.verdict(clientId, record.applicationId()).orElse(null);

        List<CaseAuditEvent> trail = record.applicationId() == null
                ? List.of()
                : recordService.trail(clientId, record.applicationId());

        recordService.warnIfTrailMissing(clientId, record.applicationId(), reviews.size(),
                trail.size());

        return ResponseEntity.ok(ApiResponse.success(
                RecordResponses.toRecord(record, reviews, verdict, trail),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * How far the caller's reach is narrowed.
     *
     * <p><strong>IT IS RESOLVED FROM THE STORED ROLES AND THE STORED ASSIGNMENT, NOT FROM
     * THE TOKEN'S ROLES ALONE.</strong> The access token carries the roles the user held
     * when it was issued; a role granted or revoked since then lives only in the table.
     * A restriction that read the token would honour a revoked role until the token
     * expired — and would ignore a role granted a minute ago.
     *
     * <p><strong>AND THE THREE ANSWERS ARE THREE DIFFERENT THINGS.</strong> An
     * administrator sees every branch. A maker with an assignment sees exactly their
     * branch. A maker with NO assignment sees nothing at all — not every branch, not
     * even the cases that belong to no branch. The last one is the case that would be
     * ambiguous if the restriction carried only a branch code, and it is why the
     * restriction is a two-field record rather than a nullable string.
     *
     * @param clientId the tenant
     * @return the restriction to hand to the service
     */
    private RecordService.BranchRestriction currentRestriction(UUID clientId) {
        UUID reviewerId = currentReviewerId();

        List<String> roles = authService.rolesOf(clientId, reviewerId);

        StaffBranchResolver.BranchScope scope =
                branchResolver.resolve(clientId, reviewerId, roles);

        if (scope.coversEveryBranch()) {
            return RecordService.BranchRestriction.UNRESTRICTED;
        }

        if (scope.branchCode() == null) {
            return RecordService.BranchRestriction.NOTHING;
        }

        return RecordService.BranchRestriction.only(scope.branchCode());
    }

    /**
     * Refuses a record that is outside the caller's reach.
     *
     * <p><strong>THE SAME BOUNDARY THE LIST ROUTE APPLIES, APPLIED TO ONE RECORD.</strong>
     * The list's restriction is a WHERE clause, and a WHERE clause does nothing for a
     * read by id — so the boundary is checked here instead. The check is by BRANCH CODE,
     * because the merged view's rows carry the branch the customer picked.
     *
     * <p><strong>AND THE REFUSAL IS THE SAME AS A MISSING RECORD.</strong> A reviewer who
     * asks for another branch's case and a reviewer who asks for a case that never
     * existed must get byte-equal answers, or the route becomes an oracle for what other
     * branches are doing.
     *
     * @param clientId the tenant
     * @param record   the record that was found
     */
    private void requireWithinReach(UUID clientId, KycRecord record) {
        RecordService.BranchRestriction restriction = currentRestriction(clientId);

        if (restriction.tenantWide()) {
            return;
        }

        // NO BRANCH AT ALL IS A CASE NO REVIEWER WORKS.
        //
        // The cases that belong to no branch are admin-only, so a reviewer restricted to
        // one branch must not see them, and a reviewer with no assignment must not see
        // them either. The caller's own branch filter may name a branch; it may not
        // widen the boundary.
        String callerBranch = restriction.branchCode();

        if (callerBranch == null) {
            throw new RecordExceptions.RecordNotFound();
        }

        if (!callerBranch.equals(record.branchCode())) {
            throw new RecordExceptions.RecordNotFound();
        }
    }

    /**
     * The reviewer.
     *
     * <p><strong>THIS IS THE TOKEN'S {@code sub}, CARRIED IN THE AUTHENTICATION'S
     * DETAILS.</strong> The JWT filter parses the {@code sub} claim as the staff user's
     * UUID, looks the user up, and puts the UUID in {@code setDetails}. The branch
     * assignment is read against THAT person, so it is the person in the token, never a
     * value the caller supplies.
     *
     * @return the reviewer's user identifier
     */
    private UUID currentReviewerId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null || !(authentication.getDetails() instanceof UUID reviewerId)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unauthenticated",
                    "This endpoint requires the reviewer's staff token.",
                    Map.of());
        }

        return reviewerId;
    }

    /**
     * The calling tenant.
     *
     * <p><strong>IT COMES FROM THE STAFF TOKEN, NEVER FROM THE REQUEST.</strong> The staff
     * JWT filter puts the token's tenant into the principal as a
     * {@link TenantIdentity}. A caller that could name its own tenant could read another
     * bank's records, so there is no tenant parameter on this route at all.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            // The staff JWT filter refuses a request with no valid token before it reaches
            // here, so this is only reachable from a test calling the controller
            // directly. Failing loudly is right: a silent null would become a null tenant
            // in a SQL parameter.
            throw new RecordExceptions.Unprocessable(
                    "record.unauthenticated",
                    "This endpoint requires the reviewer's staff token.",
                    Map.of());
        }

        return identity.clientId();
    }

    /**
     * The calling staff user.
     *
     * @return the user's identifier
     */
    private UUID currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null || !(authentication.getDetails() instanceof UUID userId)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unauthenticated",
                    "This endpoint requires the reviewer's staff token.",
                    Map.of());
        }

        return userId;
    }

    /**
     * Refuses a PLATFORM ADMINISTRATOR on the reviewer's case list.
     *
     * <p><strong>A BANK'S CASES ARE JUDGED BY THAT BANK'S OWN STAFF.</strong> The platform
     * administrator manages every bank — they onboard tenants, and they may see any bank's
     * staff through the platform console — but they are not one of that bank's reviewers.
     * The platform tier and the tenant tier are different tiers, not a wider and a
     * narrower one.
     *
     * <p><strong>THE REFUSAL IS A 403, NOT A 404 AND NOT AN EMPTY LIST.</strong> The
     * records exist and the caller is authenticated, so nothing is wrong with the
     * request's shape — the caller is simply not allowed to make it. The gateway maps
     * {@code AccessDeniedException} to a 403 {@code auth.forbidden}.
     *
     * <p><strong>THE ROLE IS READ FROM THE TABLE, NOT FROM THE TOKEN.</strong> The token's
     * roles are a snapshot from the moment it was issued, and a revoked role has to stop
     * working now rather than when the token expires.
     *
     * @param clientId the calling tenant
     */
    private void refusePlatformAdministrator(UUID clientId) {
        List<String> roles = authService.rolesOf(clientId, currentUserId());

        boolean isPlatformAdmin = roles.stream()
                .anyMatch(PLATFORM_ADMIN_ROLE::equals);

        if (isPlatformAdmin) {
            throw new AccessDeniedException(
                    "A bank's cases are reviewed by that bank's own staff; the platform tier "
                            + "manages banks.");
        }
    }
}
