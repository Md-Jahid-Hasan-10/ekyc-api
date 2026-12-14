package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.api.workflow.model.ReviewModelResolver;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The workflow module's submission path — the SESSION → APPLICATION transition.
 *
 * <p><strong>WHAT A SUBMISSION IS.</strong> The customer's journey is over; the bank's
 * case begins. The submission creates the application, copies the journey's facts onto it,
 * and puts it in the first review queue.
 *
 * <p><strong>WHAT IS COPIED, AND WHY THE COPY IS THE POINT.</strong> The completed steps,
 * the review model, the risk result and the branch code are all copied ONTO the
 * application, at submission, and read from there afterwards. Two reasons, and both are
 * load-bearing:
 *
 * <ul>
 *   <li><strong>THE APPLICATION MUST BE SELF-CONTAINED.</strong> It is the BANK's record,
 *       and it may be served through the {@code ekyc_record_view} role, which cannot
 *       reach across schemas to read {@code session.session_steps}. A view cannot see
 *       another schema, so the facts have to be on this side of the line.</li>
 *   <li><strong>THE RULES MUST NOT MOVE UNDER THE CASE.</strong> The review model decides
 *       how many people must approve the case. If it were read live from the tenant's
 *       policy, a case admitted under a two-person model could become decidable by one
 *       person because the bank changed its policy halfway through — an approval nobody
 *       authorised. The copy is made when the journey is finished, so there is no window
 *       in which the copy and the original could differ.</li>
 * </ul>
 *
 * <p><strong>THE FIRST STATUS IS PENDING_MAKER, NOT IN_PROGRESS.</strong> A submitted case
 * is in a reviewer's queue. {@code IN_PROGRESS} means "the customer's journey, not yet
 * submitted", and a case in a reviewer's queue is not that.
 */
@Service
public class WorkflowService {

    private final WorkflowRepository repository;

    private final WorkflowTenantScope tenantScope;

    /**
     * @param repository  the workflow repository
     * @param tenantScope the workflow tenant scope
     */
    public WorkflowService(WorkflowRepository repository, WorkflowTenantScope tenantScope) {
        this.repository = repository;
        this.tenantScope = tenantScope;
    }

    /**
     * The facts a submission carries over from the customer's journey.
     *
     * <p><strong>THIS IS A TYPE, NOT A PARAMETER LIST.</strong> The submission reads the
     * session, the steps and the tenant's policy, and the three of them have to agree
     * about the case. Passing them as one object means a caller cannot supply a step list
     * for one session and a review model for another — and the compile error is a better
     * guard than a reviewer's curiosity.
     *
     * @param customerReference the bank's identifier for the customer
     * @param completedSteps    the steps that completed successfully
     * @param reviewModel       the review model the case is admitted under
     * @param riskScore         the risk score, or null
     * @param riskGrade         the risk grade, or null
     * @param branchCode        the branch it was routed to, or null
     * @param branchDistrict    the district the customer named, or null
     * @param branchThana       the thana the customer named, or null
     * @param questionnaireAnswers the customer's questionnaire answers, as JSON, or null
     * @param nidResult            the NID verification's result, as JSON, or null
     * @param customerInformation  the customer's particulars, as JSON, or null
     * @param accountType          the account type, as JSON, or null
     * @param accountInformation   the account's money side, as JSON, or null
     * @param nomineeInformation   the nominations, as JSON, or null
     * @param serviceEnrollment    the service choices, as JSON, or null
     * @param faceResult           the selfie step's result, as JSON, or null
     */
    public record Submission(
            String customerReference,
            List<String> completedSteps,
            ReviewModel reviewModel,
            BigDecimal riskScore,
            RiskGrade riskGrade,
            String branchCode,
            String branchDistrict,
            String branchThana,
            String questionnaireAnswers,
            String nidResult,
            String customerInformation,
            String accountType,
            String accountInformation,
            String nomineeInformation,
            String serviceEnrollment,
            String faceResult) {

        /**
         * A submission with no step facts beyond the branch.
         *
         * <p><strong>THE SIX-ARGUMENT FORM IS KEPT, AND IT IS KEPT DELIBERATELY.</strong>
         * The step facts are new, and the callers that do not have them — the workflow
         * module's own tests, which build a case directly — say so by using this form.
         * Overloading rather than replacing means a caller cannot accidentally present a
         * case as carrying answers it does not have: the compiler asks.
         */
        public Submission(String customerReference,
                List<String> completedSteps,
                ReviewModel reviewModel,
                BigDecimal riskScore,
                RiskGrade riskGrade,
                String branchCode) {
            this(customerReference, completedSteps, reviewModel, riskScore, riskGrade,
                    branchCode, null, null, null, null, null, null, null, null, null, null);
        }

        /**
         * A submission with the questionnaire and the NID result but none of the
         * account-opening steps.
         *
         * <p><strong>AND THIS EIGHT-ARGUMENT FORM, FOR THE SAME REASON.</strong> The five
         * account-opening steps were added on 11 Dec 2026, and the callers that know
         * about the questionnaire and the NID result but not about them say so by using
         * this form.
         */
        public Submission(String customerReference,
                List<String> completedSteps,
                ReviewModel reviewModel,
                BigDecimal riskScore,
                RiskGrade riskGrade,
                String branchCode,
                String questionnaireAnswers,
                String nidResult) {
            this(customerReference, completedSteps, reviewModel, riskScore, riskGrade,
                    branchCode, null, null, questionnaireAnswers, nidResult, null, null, null,
                    null, null, null);
        }
    }

    /**
     * The result of a submission.
     *
     * @param application   the application
     * @param alreadyExisted whether the session had already been submitted
     */
    public record SubmissionResult(KycApplication application, boolean alreadyExisted) {
    }

    /**
     * Submits a completed session for review.
     *
     * <p><strong>THE SUBMISSION IS IDEMPOTENT ON THE SESSION.</strong> One session produces
     * at most ONE application — the unique index on {@code session_id} is the database's
     * half of that rule, and it is what makes a concurrent double-submit impossible rather
     * than merely unlikely. A second submission of the same session does not create a
     * second application and does not error; it returns the application that is already
     * there.
     *
     * <p><strong>AND THE CONFLICT IS HANDLED IN THE STATEMENT.</strong> A constraint
     * violation ABORTS the transaction, so the loser of a concurrent double-submit could
     * not read the winner's application. {@code ON CONFLICT ... DO NOTHING} does not raise,
     * so the transaction stays usable and the loser reads the winner's row in the next
     * statement — a fresh snapshot under READ COMMITTED, which is what makes the committed
     * winner visible.
     *
     * @param clientId  the tenant
     * @param sessionId the session that was submitted
     * @param submission the facts to carry over
     * @return the application, and whether it already existed
     */
    public SubmissionResult submit(UUID clientId, UUID sessionId, Submission submission) {
        if (clientId == null) {
            throw new IllegalArgumentException("clientId must not be null");
        }
        if (sessionId == null) {
            throw new IllegalArgumentException("sessionId must not be null");
        }
        if (submission == null) {
            throw new IllegalArgumentException("submission must not be null");
        }

        return tenantScope.inScope(clientId, () -> {
            Instant now = Instant.now();

            Optional<UUID> applicationId = repository.insertApplication(
                    clientId,
                    sessionId,
                    submission.customerReference(),
                    KycApplication.Status.PENDING_MAKER,
                    submission.reviewModel(),
                    submission.riskScore(),
                    submission.riskGrade(),
                    submission.branchCode(),
                    submission.branchDistrict(),
                    submission.branchThana(),
                    submission.completedSteps(),
                    null,
                    submission.questionnaireAnswers(),
                    submission.nidResult(),
                    submission.customerInformation(),
                    submission.accountType(),
                    submission.accountInformation(),
                    submission.nomineeInformation(),
                    submission.serviceEnrollment(),
                    submission.faceResult(),
                    now);

            if (applicationId.isEmpty()) {
                // THE SESSION WAS ALREADY SUBMITTED. The conflict was handled in the
                // statement, so the transaction is still usable, and this read takes a
                // fresh snapshot and finds the winner.
                KycApplication existing = repository.findApplicationBySession(sessionId)
                        .orElseThrow(() -> new WorkflowExceptions.Unprocessable(
                                "workflow.submission_lost",
                                "The submission could not be completed because a concurrent "
                                        + "request for the same session finished and then "
                                        + "withdrew. Try again.",
                                java.util.Map.of()));

                return new SubmissionResult(existing, true);
            }

            // THE FIRST TRANSITION IS RECORDED, WITH NO from_status.
            //
            // The history starts at the submission, and the first row's from_status is null
            // because the case had no status before it was submitted. A history that
            // started at the second transition could not answer "how did this case get
            // here".
            repository.insertTransition(
                    clientId,
                    applicationId.get(),
                    null,
                    KycApplication.Status.PENDING_MAKER,
                    null,
                    null,
                    null);

            KycApplication application = repository.findApplication(applicationId.get())
                    .orElseThrow(() -> new IllegalStateException(
                            "The application was just written and could not be read back. "
                                    + "This should be impossible."));

            return new SubmissionResult(application, false);
        });
    }

    /**
     * Reads a case.
     *
     * <p><strong>A CASE THAT IS NOT THIS TENANT'S IS A CASE THAT DOES NOT EXIST.</strong>
     * The row-level security policy already makes it invisible, so the service cannot see
     * it; and the refusal says so in one message, so a caller who reaches a case by
     * another route learns nothing from the difference.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the case
     */
    public KycApplication require(UUID clientId, UUID applicationId) {
        return tenantScope.inScope(clientId, () -> repository.findApplication(applicationId)
                .orElseThrow(WorkflowExceptions.CaseNotFound::new));
    }

    /**
     * The review model a tenant's cases are admitted under.
     *
     * <p><strong>THIS IS THE DERIVATION, AND IT IS TOTAL.</strong> Every combination of
     * the tenant's two settings maps to exactly one review model, so an application can
     * never be admitted with no rule about how many people must approve it.
     *
     * @param fourEyesRequired    whether the tenant requires two distinct reviewers
     * @param branchSelectionMode the tenant's branch-selection mode
     * @return the review model
     */
    public ReviewModel reviewModelFor(boolean fourEyesRequired, String branchSelectionMode) {
        return ReviewModelResolver.resolve(fourEyesRequired, branchSelectionMode);
    }
}
