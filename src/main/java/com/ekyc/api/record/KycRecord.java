package com.ekyc.api.record;

import com.ekyc.api.workflow.model.KycApplication;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A merged record — one row per ATTEMPT, across the session and the workflow schemas.
 *
 * <p><strong>ONE ROW PER ATTEMPT, NOT ONE ROW PER CASE.</strong> A customer who abandoned
 * their journey has a session and NO application; a customer who submitted has both. The
 * bank sees one row either way, and the {@code applicationId} is null for an attempt that
 * was never submitted. PRD §13.2: "one row per attempt, a merged view across sessions and
 * applications, with {@code sessionId}, a nullable {@code applicationId}, and a single
 * {@code status} from the unified enum".
 *
 * @param sessionId           the customer's journey
 * @param applicationId       the bank's case, or null when the attempt was never submitted
 * @param clientId            the tenant
 * @param customerReference   the bank's identifier for the customer
 * @param status              the unified status
 * @param failedAtStep        the step the journey failed at, or null
 * @param riskScore           the risk score, or null
 * @param riskGrade           the risk grade, or null
 * @param branchCode          the branch, or null
 * @param branchName          the branch's name, or null
 * @param branchDistrict      the district the customer named, or null
 * @param branchThana         the thana the customer named, or null
 * @param reviewModel         the review model the case was admitted under, or null
 * @param completedSteps      the steps that completed successfully
 * @param phoneMasked         the phone, masked to its last four digits, or null
 * @param customerEmailMasked the email, masked, or null
 * @param questionnaireAnswers the customer's questionnaire answers, as JSON, or null
 * @param nidResult            the NID verification's result, as JSON, or null
 * @param customerInformation  the customer's particulars, as JSON, or null
 * @param accountType          the account type, as JSON, or null
 * @param accountInformation   the account's money side, as JSON, or null
 * @param nomineeInformation   the nominations, as JSON, or null
 * @param serviceEnrollment    the service choices, as JSON, or null
 * @param faceResult           the selfie step's result, as JSON, or null
 * @param submittedAt         when the attempt was submitted, or null
 * @param createdAt           when the attempt began
 * @param updatedAt           when the attempt was last changed
 */
public record KycRecord(
        UUID sessionId,
        UUID applicationId,
        UUID clientId,
        String customerReference,
        KycApplication.Status status,
        String failedAtStep,
        BigDecimal riskScore,
        String riskGrade,
        String branchCode,
        String branchName,
        String branchDistrict,
        String branchThana,
        String reviewModel,
        List<String> completedSteps,
        String phoneMasked,
        String customerEmailMasked,
        String questionnaireAnswers,
        String nidResult,
        String customerInformation,
        String accountType,
        String accountInformation,
        String nomineeInformation,
        String serviceEnrollment,
        String faceResult,
        Instant submittedAt,
        Instant createdAt,
        Instant updatedAt) {

    public KycRecord {
        completedSteps = completedSteps == null ? List.of() : List.copyOf(completedSteps);
    }

    /**
     * This record with the branch's NAME filled in.
     *
     * <p><strong>THE NAME IS NOT IN THE VIEW, AND THAT IS WHY IT IS ADDED HERE.</strong>
     * The branch's name lives on {@code client.tenant_branches}, and the record role
     * holds no grant on the client schema — so the merged view cannot project it and the
     * reader cannot select it. The name is resolved on the client pool, where the branch
     * list is read, and added to the record here.
     *
     * <p><strong>AND A RECORD WITH NO BRANCH KEEPS NO NAME.</strong> A name for no branch
     * would be a name for something, and there is no something.
     *
     * @param name the branch's name, or null
     * @return the record, with the name
     */
    public KycRecord withBranchName(String name) {
        if (name == null || name.isBlank()) {
            return this;
        }
        return new KycRecord(
                sessionId,
                applicationId,
                clientId,
                customerReference,
                status,
                failedAtStep,
                riskScore,
                riskGrade,
                branchCode,
                name,
                branchDistrict,
                branchThana,
                reviewModel,
                completedSteps,
                phoneMasked,
                customerEmailMasked,
                questionnaireAnswers,
                nidResult,
                customerInformation,
                accountType,
                accountInformation,
                nomineeInformation,
                serviceEnrollment,
                faceResult,
                submittedAt,
                createdAt,
                updatedAt);
    }

    /**
     * Whether this attempt reached a decision.
     *
     * @return whether a human decided this case
     */
    public boolean hasVerdict() {
        return applicationId != null && status.isTerminalByDecision();
    }

    /**
     * Whether this attempt ended without a decision.
     *
     * @return whether the attempt failed, was abandoned, or is still open
     */
    public boolean endedWithoutDecision() {
        return status.isTerminalWithoutDecision();
    }
}
