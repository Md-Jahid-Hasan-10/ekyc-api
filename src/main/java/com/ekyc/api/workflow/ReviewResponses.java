package com.ekyc.api.workflow;

import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The shapes the reviewer-decision endpoint serves.
 *
 * <p><strong>THE REVIEWER'S COMMENT IS SERVED HERE, AND ONLY HERE.</strong> Scenario #11
 * says "a rejection response never contains thresholds, scores, or reviewer comments" — and
 * that is about the CUSTOMER-facing and BANK-integration-facing response, served by
 * {@code RecordResponses}. This endpoint is the REVIEWER's own view of the case file.
 *
 * <p>The distinction is the point, and it is drawn in exactly one place: the reviewer's
 * comment is the reviewer's own words, written for the next reviewer and for the audit
 * trail. Hiding it from the reviewer who is doing the reviewing would be absurd; showing it
 * to the customer would leak a reviewer's opinion of a customer with no reviewer's name
 * attached. So it is here and not there, and the two responses are different models
 * precisely because they are for different readers.
 *
 * <p><strong>THE REASON CODE IS SERVED AS ITS STABLE STRING.</strong> The contracts'
 * {@code ReasonCode} has {@code @JsonValue} on {@code code()}, so Jackson writes the
 * published code string rather than the Java constant's name — the same string the bank
 * stores in its own systems.
 */
public final class ReviewResponses {

    private ReviewResponses() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * What a reviewer's action produced.
     *
     * @param review    the recorded review
     * @param verdict   the verdict, when the action produced one
     * @param status    the case's status after the action
     * @param version   the case's version after the action
     */
    public record DecisionOutcome(
            ReviewerAct review,
            VerdictRecord verdict,
            String status,
            int version) {
    }

    /**
     * One reviewer's act, as the reviewer sees it.
     *
     * @param id            the review's identifier
     * @param reviewerId    who acted
     * @param role          the queue they acted in
     * @param action        what they did
     * @param reasonCode    why, or null
     * @param comment       the reviewer's note for the case file, or null
     * @param decidedAt     when they acted
     */
    public record ReviewerAct(
            UUID id,
            UUID reviewerId,
            String role,
            String action,
            String reasonCode,
            String comment,
            Instant decidedAt) {
    }

    /**
     * The verdict the reviews produced.
     *
     * @param id             the verdict's identifier
     * @param verdict        APPROVE or REJECT
     * @param decisionSource where the decision came from
     * @param makerId        who made it, or null
     * @param checkerId      who checked it, or null
     * @param reasonCode     the reason code, or null
     * @param decidedAt      when the decision was made
     * @param round          which review round produced it
     */
    public record VerdictRecord(
            UUID id,
            String verdict,
            String decisionSource,
            UUID makerId,
            UUID checkerId,
            String reasonCode,
            Instant decidedAt,
            int round) {
    }

    /**
     * Builds the response from the review and the verdict.
     *
     * <p><strong>THE VERSION IS THE CASE'S VERSION AFTER THE ACTION.</strong> It is the
     * version the NEXT reviewer must state, and it is the number the optimistic-concurrency
     * guard compares against. A reviewer who reads it and acts on it is acting on the state
     * they saw.
     *
     * @param review  the recorded review
     * @param verdict the verdict, or null
     * @param status  the case's status after the action
     * @param version the case's version after the action
     * @return the response
     */
    public static DecisionOutcome toOutcome(CaseReview review, FinalVerdict verdict,
            KycApplication.Status status, int version) {

        ReviewerAct act = new ReviewerAct(
                review.id(),
                review.reviewerId(),
                review.role() == null ? null : review.role().value(),
                review.action() == null ? null : review.action().value(),
                review.reasonCode() == null ? null : review.reasonCode().code(),
                review.comment(),
                review.decidedAt());

        VerdictRecord recorded = null;
        if (verdict != null) {
            recorded = new VerdictRecord(
                    verdict.id(),
                    verdict.verdict().value(),
                    verdict.decisionSource().value(),
                    verdict.makerId(),
                    verdict.checkerId(),
                    verdict.reasonCode() == null ? null : verdict.reasonCode().code(),
                    verdict.decidedAt(),
                    verdict.round());
        }

        return new DecisionOutcome(act, recorded, status.value(), version);
    }

    /**
     * The reason codes the platform knows, for a reviewer to pick from.
     *
     * <p><strong>THIS IS SERVED FROM THE CONTRACTS' ENUM, NOT HARDCODED IN A LIST HERE.</strong>
     * The pilot page hardcodes them (it cannot import a Java enum), and it must be
     * corrected by hand when this list changes — but THIS endpoint is the one the page
     * fetches them from when it can, and a list maintained separately from the enum is a
     * second vocabulary. So the page's hardcoded list has an endpoint to check itself
     * against, and a mismatch between them is visible rather than silent.
     *
     * @return the reason codes, in enum order
     */
    public static List<String> reasonCodes() {
        return java.util.Arrays.stream(com.ekyc.contracts.domain.ReasonCode.values())
                .map(com.ekyc.contracts.domain.ReasonCode::code)
                .toList();
    }
}
