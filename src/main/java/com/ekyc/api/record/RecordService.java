package com.ekyc.api.record;

import com.ekyc.api.workflow.model.CaseAuditEvent;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.api.PageMeta;
import com.ekyc.contracts.domain.RiskGrade;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Serves the bank's merged view of its customers' KYC records.
 *
 * <p><strong>TWO POOLS, TWO SCOPES, AND THE ORDER MATTERS.</strong> The merged record comes
 * from the {@code record} pool (the view), the trail comes from the {@code record} pool too
 * (the audit projection's view), and the reviews and the verdict come from the
 * {@code workflow} pool (the workflow schema's own tables). So the service opens TWO tenant
 * scopes — one per pool — because the tenant setting is transaction-scoped and each scope
 * applies it to its own pool's connection.
 *
 * <p><strong>THE REVIEWS AND THE VERDICT ARE READ FROM THE WORKFLOW POOL, NOT FROM THE
 * RECORD ROLE.</strong> The record role is granted SELECT on two tables — the session and
 * the application — and on nothing else. The reviews and the verdict are in the workflow
 * schema, and the record role could be granted them; it is not, because the record role's
 * job is to be a READER of the merged view, and a role with broad grants is a role whose
 * boundary is one migration away from being gone. The workflow module's own repository
 * already reads them, through the workflow role, which owns them.
 *
 * <p><strong>THE REVIEWER'S COMMENT IS NOT SERVED.</strong> The comment is the reviewer's
 * own words, written for the case file. Scenario #11: "a rejection response never contains
 * thresholds, scores, or reviewer comments". The reason CODES are served — they are stable
 * identifiers, and a bank builds its compliance reporting on them — but the prose is not.
 */
@Service
public class RecordService {

    private static final Logger log = LoggerFactory.getLogger(RecordService.class);

    /**
     * The largest page the endpoint will serve.
     *
     * <p><strong>A PAGE SIZE IS NOT A SUGGESTION.</strong> Without a ceiling, a caller could
     * ask for a million records and the endpoint would try to build a million-row response
     * in memory. With a ceiling, the worst case is bounded, and the ceiling is generous
     * enough that no real bank needs to paginate inside it.
     */
    public static final int MAX_PAGE_SIZE = 200;

    /**
     * The page size used when the caller does not ask for one.
     */
    public static final int DEFAULT_PAGE_SIZE = 20;

    private final RecordRepository repository;

    private final RecordTenantScope recordScope;

    private final com.ekyc.api.workflow.WorkflowRepository workflowRepository;

    private final com.ekyc.api.workflow.WorkflowTenantScope workflowScope;

    private final com.ekyc.api.client.BranchDisplayNames branchDisplayNames;

    /**
     * @param repository        the merged-records repository
     * @param recordScope       the record tenant scope
     * @param workflowRepository the workflow repository
     * @param workflowScope     the workflow tenant scope
     * @param branchDisplayNames the resolver for a branch code's name
     */
    public RecordService(
            RecordRepository repository,
            RecordTenantScope recordScope,
            com.ekyc.api.workflow.WorkflowRepository workflowRepository,
            com.ekyc.api.workflow.WorkflowTenantScope workflowScope,
            com.ekyc.api.client.BranchDisplayNames branchDisplayNames) {
        this.repository = repository;
        this.recordScope = recordScope;
        this.workflowRepository = workflowRepository;
        this.workflowScope = workflowScope;
        this.branchDisplayNames = branchDisplayNames;
    }

    /**
     * The filters a bank may apply to the merged view.
     *
     * @param customerReference the bank's identifier for the customer, or null
     * @param status           the status to filter on, or null
     * @param branchCode       the branch, or null
     * @param riskGrade        the risk grade, or null
     * @param from             the start of the date range, or null
     * @param to               the end of the date range, or null
     */
    public record Query(
            String customerReference,
            String status,
            String branchCode,
            String riskGrade,
            java.time.Instant from,
            java.time.Instant to) {
    }

    /**
     * How far the caller's reach is narrowed.
     *
     * <p><strong>THIS IS A PARAMETER AND NOT A HIDDEN DEFAULT, BECAUSE TWO ROUTES SHARE
     * THIS SERVICE AND THEY ARE NOT ALLOWED THE SAME THING.</strong> The bank's own route
     * ({@code GET /api/v1/kyc-records}, behind the API key) reads the bank's whole tenant —
     * that is what a machine integration is for, and the key names the bank rather than a
     * person. The staff route ({@code GET /dashboard/v1/reviews/records}, behind a person's
     * JWT) reads only that person's branch.
     *
     * <p>So the restriction is stated at the call site. A default would be a default that
     * one of the two routes could inherit by accident, and an accidental restriction on
     * the bank's integration would break a bank's backend in a way that looks like the
     * bank had no cases.
     *
     * @param branchCode the branch the caller is restricted to, or null
     * @param tenantWide whether the caller sees every branch
     */
    public record BranchRestriction(String branchCode, boolean tenantWide) {

        /**
         * The bank's own reach: every branch, and the cases that belong to none.
         */
        public static final BranchRestriction UNRESTRICTED = new BranchRestriction(null, true);

        /**
         * The reach of somebody who is assigned to a branch.
         *
         * @param branchCode the branch
         * @return the restriction
         */
        public static BranchRestriction only(String branchCode) {
            return new BranchRestriction(branchCode, false);
        }

        /**
         * The reach of somebody who may not see anything.
         */
        public static final BranchRestriction NOTHING = new BranchRestriction(null, false);
    }

    /**
     * A page of records.
     *
     * @param records the records
     * @param page    the pagination metadata
     */
    public record RecordPage(List<KycRecord> records, PageMeta page) {
    }

    /**
     * Reads a page of the merged view, with no restriction on the branch.
     *
     * <p><strong>THIS IS THE BANK'S OWN ROUTE, AND IT IS UNRESTRICTED.</strong> A bank's
     * API key names the BANK, and the bank's backend integration reads the bank's whole
     * tenant. The staff route uses the six-argument form below, which carries the
     * restriction.
     *
     * @param clientId the tenant
     * @param query    the filters
     * @param page     the zero-based page index
     * @param size     the page size
     * @return the page
     */
    public RecordPage list(UUID clientId, Query query, int page, int size) {
        return list(clientId, query, BranchRestriction.UNRESTRICTED, page, size);
    }

    /**
     * Reads a page of the merged view, within the caller's reach.
     *
     * <p><strong>THE RESTRICTION IS PART OF THE QUERY, NOT A STEP AFTER IT.</strong> The
     * branch predicate is built into the same clause as the caller's own filters, so it is
     * applied by the database to every row the query considers — including the rows the
     * count query counts. A restriction applied to the returned list afterwards would
     * leave the TOTAL telling the caller there were more cases than the page could show,
     * and the count is what a paginated list is built on.
     *
     * @param clientId    the tenant
     * @param query       the filters
     * @param restriction how far the caller's reach is narrowed
     * @param page        the zero-based page index
     * @param size        the page size
     * @return the page
     */
    public RecordPage list(UUID clientId, Query query, BranchRestriction restriction,
            int page, int size) {
        int safePage = Math.max(page, 0);
        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);

        RecordRepository.Filters filters = new RecordRepository.Filters(
                query.customerReference(),
                query.status(),
                query.branchCode(),
                query.riskGrade(),
                query.from(),
                query.to(),
                restriction.branchCode(),
                restriction.tenantWide());

        RecordRepository.Page found =
                recordScope.inScope(clientId, () -> repository.findRecords(
                        clientId, filters, safePage, safeSize));

        return new RecordPage(withBranchNames(clientId, found.records()),
                new PageMeta(safePage, safeSize, found.total()));
    }

    /**
     * Reads one record, with its decision trail.
     *
     * <p><strong>THE RECORD IS FOUND BY SESSION OR BY APPLICATION, AND BOTH ARE ACCEPTED.</strong>
     * The PRD's contract is {@code GET /api/v1/kyc-records/{id}}, and the identifier in
     * the path is not obviously a session id or an application id. A bank that has been
     * handed a session id — which is what the session-creation response returns — must be
     * able to use it here. So both are tried, and the application id is tried FIRST because
     * a case is the thing the bank's own systems track after submission.
     *
     * @param clientId the tenant
     * @param id       the session id or the application id
     * @return the record, or empty
     */
    public Optional<KycRecord> find(UUID clientId, UUID id) {
        Optional<KycRecord> byApplication = recordScope.inScope(clientId,
                () -> repository.findByApplication(clientId, id));

        if (byApplication.isPresent()) {
            return Optional.of(withBranchName(clientId, byApplication.get()));
        }

        Optional<KycRecord> bySession = recordScope.inScope(clientId,
                () -> repository.findBySession(clientId, id));

        return bySession.map(record -> withBranchName(clientId, record));
    }

    /**
     * Adds the branch's NAME to a record.
     *
     * <p><strong>THE NAME IS RESOLVED ON THE CLIENT POOL, BECAUSE THE RECORD POOL CANNOT
     * READ IT.</strong> The branch's name is on {@code client.tenant_branches} and the
     * record role holds no grant on the client schema. So the question is asked where the
     * branch list is read, and the answer travels back as a plain value.
     *
     * <p><strong>AND A RECORD WITH NO BRANCH DOES NOT ASK THE QUESTION AT ALL.</strong> A
     * record with no branch code has no branch, and asking for a name for nothing would
     * be a query for an empty answer.
     *
     * @param clientId the tenant
     * @param record   the record
     * @return the record, with the branch's name
     */
    private KycRecord withBranchName(UUID clientId, KycRecord record) {
        if (record.branchCode() == null || record.branchCode().isBlank()) {
            return record;
        }

        Map<String, String> names = branchDisplayNames.namesOf(clientId,
                List.of(record.branchCode()));

        return record.withBranchName(names.get(record.branchCode()));
    }

    /**
     * Adds the branch's NAME to every record of a page.
     *
     * <p><strong>THE WHOLE PAGE IS ASKED FOR IN ONE QUERY.</strong> A page of twenty
     * records that names twenty branches must not be twenty queries against the branch
     * table — so the page's codes are collected, deduplicated and asked for together, and
     * the answers are matched in memory.
     *
     * @param clientId the tenant
     * @param records  the records
     * @return the records, with the branch's names
     */
    private List<KycRecord> withBranchNames(UUID clientId, List<KycRecord> records) {
        if (records == null || records.isEmpty()) {
            return List.of();
        }

        List<String> codes = records.stream()
                .map(KycRecord::branchCode)
                .filter(code -> code != null && !code.isBlank())
                .distinct()
                .toList();

        if (codes.isEmpty()) {
            return records;
        }

        Map<String, String> names = branchDisplayNames.namesOf(clientId, codes);

        return records.stream()
                .map(record -> record.branchCode() == null
                        ? record
                        : record.withBranchName(names.get(record.branchCode())))
                .toList();
    }

    /**
     * Reads a case's decision trail.
     *
     * <p><strong>THE TRAIL IS READ FROM THE PROJECTION, ON THE WORKFLOW POOL.</strong>
     * The `ekyc_record_view` role is granted SELECT on exactly two tables and on the
     * merged view; it holds no grant on the audit projection's view. The trail is read by
     * the role that owns it.
     *
     * <p><strong>AND AN EMPTY TRAIL IS NOT SILENT.</strong>
     * The prompt is explicit: "if the projection is missing, the endpoint must NOT silently
     * return an empty trail. If the projection is missing, log a clear warning." A committed
     * decision with no trail is a broken success criterion — S6 says audit must be able to
     * reconstruct the entire journey — so a case with reviews and no trail is a defect
     * worth shouting about.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the trail, oldest first
     */
    public List<CaseAuditEvent> trail(UUID clientId, UUID applicationId) {
        return workflowScope.inScope(clientId,
                () -> workflowRepository.findTrail(applicationId));
    }

    /**
     * Reads a case's reviews.
     *
     * <p><strong>THE COMMENTS ARE READ BUT NOT SERVED.</strong> The repository returns the
     * whole review row, comments included, because that is the row. The response model
     * drops the comment — see {@link RecordResponses}.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the reviews, in the order they happened
     */
    public List<CaseReview> reviews(UUID clientId, UUID applicationId) {
        return workflowScope.inScope(clientId,
                () -> workflowRepository.findReviews(applicationId));
    }

    /**
     * Reads a case's verdict.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the verdict, or empty
     */
    public Optional<FinalVerdict> verdict(UUID clientId, UUID applicationId) {
        return workflowScope.inScope(clientId,
                () -> workflowRepository.findVerdict(applicationId));
    }

    /**
     * Logs a warning when a case has reviews but no trail.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param reviewCount   how many reviews the case has
     * @param trailCount    how many trail events it has
     */
    public void warnIfTrailMissing(UUID clientId, UUID applicationId, int reviewCount,
            int trailCount) {
        if (reviewCount > 0 && trailCount == 0) {
            log.warn("Case {} of tenant {} has {} review(s) and NO decision trail. The audit "
                    + "projection is not being written, or not being written for this case. "
                    + "The decision trail is silently empty, which breaks success criterion "
                    + "S6.",
                    applicationId, clientId, reviewCount);
        }
    }

    /**
     * Whether a status value is one the platform knows.
     *
     * <p><strong>AN UNKNOWN STATUS IS REFUSED, NOT COERCED.</strong> A caller that asks to
     * filter by "ACCEPTED" gets records; a caller that asks to filter by "approved" gets a
     * refusal, because a filter that matched nothing would look exactly like a filter for a
     * status that has no records — and a bank would read that as "we have no accepted
     * cases" rather than "you spelled it wrong".
     *
     * @param status the status to check
     * @return whether the platform knows it
     */
    public static boolean isKnownStatus(String status) {
        if (status == null || status.isBlank()) {
            return true;
        }

        for (KycApplication.Status candidate : KycApplication.Status.values()) {
            if (candidate.value().equals(status)) {
                return true;
            }
        }

        return false;
    }

    /**
     * Whether a risk grade is one the platform knows.
     *
     * <p><strong>AN UNKNOWN GRADE IS REFUSED, FOR THE SAME REASON AN UNKNOWN STATUS IS.</strong>
     * A filter that matched nothing looks exactly like a filter for a grade that has no
     * records — and a reviewer who spelled the grade wrong would read the queue as empty
     * and go home. The grade that is refused is named in the message, so the caller can
     * correct it.
     *
     * <p><strong>AND THE LIST IS THE CONTRACT'S THREE, NOT FOUR.</strong> The contract's
     * {@code RiskGrade} is {@code LOW}, {@code MEDIUM} and {@code HIGH}. There is no
     * {@code CRITICAL} — the database's CHECK constraint refuses it — so offering it in a
     * filter would put a reviewer in front of a list that can never be filled.
     *
     * @param riskGrade the grade to check
     * @return whether the platform knows it
     */
    public static boolean isKnownRiskGrade(String riskGrade) {
        if (riskGrade == null || riskGrade.isBlank()) {
            return true;
        }

        for (RiskGrade candidate : RiskGrade.values()) {
            if (candidate.name().equals(riskGrade)) {
                return true;
            }
        }

        return false;
    }
}
