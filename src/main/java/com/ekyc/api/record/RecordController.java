package com.ekyc.api.record;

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
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The bank's merged view of its customers' KYC records.
 *
 * <p><strong>THE ROUTE IS A BANK ROUTE, SO IT IS BEHIND THE API KEY.</strong> Everything
 * under {@code /api/v1/} is authenticated by the API key filter, and nothing under it is
 * exempt except the eight paths the filter lists. So this endpoint demands the bank's
 * credential and the tenant comes from the KEY — never from a parameter, a header or a
 * body field.
 *
 * <p><strong>THE TENANT IS READ FROM THE PRINCIPAL, NOT FROM THE REQUEST.</strong> The same
 * reasoning as every other controller in the API: a tenant must never be something the
 * caller chooses, because a caller that could name its own tenant could read another
 * bank's records.
 */
@RestController
@RequestMapping("/api/v1/kyc-records")
public class RecordController {

    private final RecordService recordService;

    /**
     * @param recordService the merged-records service
     */
    public RecordController(RecordService recordService) {
        this.recordService = recordService;
    }

    /**
     * The bank's list of KYC records.
     *
     * <p><strong>ONE ROW PER ATTEMPT.</strong> A customer who never finished their journey
     * has a row, and so does a customer who submitted one and was decided. The
     * {@code applicationId} is null for an attempt that was never submitted.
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

        if (!RecordService.isKnownStatus(status)) {
            throw new RecordExceptions.Unprocessable(
                    "record.unknown_status",
                    "The status '" + status + "' is not one the platform knows. Valid values "
                            + "are: IN_PROGRESS, FAILED, ABANDONED, PENDING_MAKER, "
                            + "PENDING_CHECKER, ACCEPTED, REJECTED.",
                    Map.of("status", status));
        }

        // AND THE RISK GRADE IS CHECKED THE SAME WAY — a grade the platform does not
        // know would match no rows, and an empty list looks exactly like "there are no
        // cases at that grade".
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
                page, size);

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
     * One record, with its decision trail.
     *
     * @param id the session id or the application id
     * @return the record
     */
    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<RecordResponses.Record>> find(@PathVariable UUID id) {
        UUID clientId = currentClientId();

        KycRecord record = recordService.find(clientId, id)
                .orElseThrow(RecordExceptions.RecordNotFound::new);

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
     * The calling tenant.
     *
     * <p>Read from the principal, which the API key filter sets from the key's tenant.
     * Never from a request parameter, a header or a body field — a tenant must never be
     * something the caller chooses.
     *
     * @return the tenant's identifier
     */
    private UUID currentClientId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication == null
                || !(authentication.getPrincipal() instanceof TenantIdentity identity)) {
            // The API key filter refuses a request with no valid credential before it
            // reaches here, so this is only reachable from a test calling the controller
            // directly. Failing loudly is right: a silent null would become a null tenant
            // in a SQL parameter.
            throw new RecordExceptions.Unprocessable(
                    "record.unauthenticated",
                    "This endpoint requires the bank's API key.",
                    Map.of());
        }

        return identity.clientId();
    }
}
