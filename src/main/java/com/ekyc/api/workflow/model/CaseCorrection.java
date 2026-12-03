package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;
import com.ekyc.contracts.domain.ReasonCode;

/**
 * A correction — a reviewer saying their own decision was wrong.
 *
 * <p><strong>THIS IS NOT A REVIEW, AND IT IS NOT A VERDICT.</strong> A review is an act
 * that moves the case forward; a verdict is the outcome. A correction is a third thing:
 * it names the decision being corrected, records the before and after values, and re-opens
 * the case for the opposite queue.
 *
 * <p><strong>THE ORIGINAL DECISION IS NOT IN HERE, AND THAT IS THE POINT.</strong> Rule 4
 * says the original decision is preserved, never overwritten — so the original lives where
 * it always lived, in {@code workflow.case_reviews}, and this record points at it with
 * {@link #correctedDecisionId()}. A correction that carried a copy of the original
 * would be a second copy to keep in step with the first, and a copy that can drift.
 *
 * <p><strong>AND THE ACTOR AND THE SUBJECT ARE OFTEN NOT THE SAME PERSON.</strong>
 * {@link #actorId()} is who performed the act; {@link #onBehalfOf()} is whose decision is
 * being corrected. They differ exactly once — when a Tenant Admin corrects on behalf of a
 * deactivated user — and that difference is audited rather than hidden.
 *
 * @param id                   the correction's identifier
 * @param clientId             the tenant
 * @param applicationId        the case
 * @param correctedDecisionId  the review row being corrected
 * @param actorId              who performed the act
 * @param onBehalfOf           whose decision is being corrected, or null for the actor's own
 * @param role                 the queue the ACTOR acted in
 * @param correctedRole        the queue the CORRECTED decision was made in
 * @param reasonCode           why the correction was made — mandatory
 * @param comment              the reviewer's explanation, or null
 * @param fromStatus           the case's status before the correction
 * @param toStatus             the case's status after the correction
 * @param correctedAt          when the correction was made
 */
public record CaseCorrection(
        UUID id,
        UUID clientId,
        UUID applicationId,
        UUID correctedDecisionId,
        UUID actorId,
        UUID onBehalfOf,
        KycApplication.ReviewerRole role,
        KycApplication.ReviewerRole correctedRole,
        ReasonCode reasonCode,
        String comment,
        KycApplication.Status fromStatus,
        KycApplication.Status toStatus,
        Instant correctedAt) {

    /**
     * Whether the actor is correcting somebody else's decision.
     *
     * <p><strong>THIS IS THE ADMIN CARVE-OUT, AND IT IS A DISTINCT FACT.</strong> PRD §9.2
     * rule 9: only reviewers may correct their own decisions, and a Tenant Admin may
     * correct on behalf of a deactivated user. A correction on somebody else's behalf is
     * not a variant of the normal case — it is a different permission with a different
     * audit shape, and it has to be recognisable without inspecting three columns.
     *
     * @return whether the correction is made on behalf of another user
     */
    public boolean isOnBehalfOfAnother() {
        return onBehalfOf != null && !onBehalfOf.equals(actorId);
    }

    /**
     * Whether the actor is correcting their own decision.
     *
     * @return whether the actor is the subject of the correction
     */
    public boolean isSelfCorrection() {
        return onBehalfOf == null || onBehalfOf.equals(actorId);
    }
}
