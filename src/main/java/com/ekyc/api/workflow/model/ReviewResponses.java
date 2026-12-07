package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;

/**
 * The shapes the reviewer's decision endpoint serves.
 *
 * <p><strong>THE OUTCOME HAS EXACTLY SIX FIELDS, AND THEY ARE THE SIX THE CLIENT
 * EXPECTS.</strong> The reviewer surfaces in {@code ekyc-web} declare a
 * {@code DecisionOutcome} of {@code reviewId}, {@code verdict}, {@code decisionSource},
 * {@code status}, {@code version} and {@code decidedAt} — and this record is those six
 * fields, in that order, with those names. A seventh field would be a field the client
 * does not know about; a renamed one would be a field the client reads as
 * {@code undefined}.
 *
 * <p><strong>A MAKER'S APPROVAL HAS NO VERDICT, AND THAT IS NOT A GAP.</strong> The
 * verdict is the CHECKER's outcome — workflow.md §6.4 says the maker writes the review and
 * moves the case to {@code PENDING_CHECKER}, and §6.5 says the checker writes the review
 * <em>and</em> the verdict. So a maker's approval produces a review and a moved case and
 * no verdict row, and the response says so with a null {@code verdict}. The same is true
 * of a maker's rejection, which ends the case at the maker stage: the case is
 * {@code REJECTED}, and there is no verdict, because a case the checker never saw has no
 * answer to "who checked it".
 *
 * <p><strong>{@code decidedAt} IS THE SAME MOMENT IN BOTH ROWS.</strong> The controller
 * passes the review's timestamp into the verdict, so the review's {@code decidedAt} and
 * the verdict's {@code decidedAt} are one value. The field therefore means one thing
 * whatever the shape of the decision: <em>when this request was decided</em>.
 */
public final class ReviewResponses {

    private ReviewResponses() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The outcome of a reviewer's decision.
     *
     * @param reviewId       the review that was written
     * @param verdict        APPROVE or REJECT, or null — a maker's decision produces no
     *                       verdict
     * @param decisionSource where the decision came from, or null
     * @param status         the case's status after the decision
     * @param version        the case's version after the decision
     * @param decidedAt      when the decision was made
     */
    public record DecisionOutcome(
            UUID reviewId,
            String verdict,
            String decisionSource,
            String status,
            int version,
            Instant decidedAt) {
    }
}
