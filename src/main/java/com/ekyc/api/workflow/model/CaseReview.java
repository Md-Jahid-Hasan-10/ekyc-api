package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;
import com.ekyc.contracts.domain.ReasonCode;

/**
 * A reviewer's action on a case — who, in what role, what they did, and when.
 *
 * <p><strong>A REVIEW IS AN ACTION. A VERDICT IS THE OUTCOME.</strong> A case under
 * four-eyes has TWO review rows — the maker's and the checker's — and they are two rows
 * because they are two acts by two people. The verdict answers "what was the outcome, and
 * who was responsible for it?". A case where the maker approved and the checker rejected
 * is a real and important state: the verdict is REJECTED, and these two rows explain why.
 *
 * <p><strong>THE REVIEWER IS NOT NULL.</strong> A review with no reviewer is an
 * unattributable action, and an unattributable action in a compliance trail is a hole in
 * the trail. If nobody is accountable, the decision did not happen.
 *
 * <p><strong>THE ROLE IS RECORDED, NOT DERIVED.</strong> A reviewer may have changed role
 * since they acted. The trail records the role they HELD WHEN THEY ACTED — which is the
 * only thing that makes the four-eyes check meaningful afterwards.
 *
 * @param id            the review's identifier
 * @param clientId      the tenant
 * @param applicationId the case that was reviewed
 * @param reviewerId    who acted
 * @param role          the role they held when they acted
 * @param action        what they did
 * @param reasonCode    the reason code, for the BANK — never for the customer
 * @param comment       the reviewer's comment, for the case file — never for the customer
 * @param decidedAt     when they acted
 */
public record CaseReview(
        UUID id,
        UUID clientId,
        UUID applicationId,
        UUID reviewerId,
        KycApplication.ReviewerRole role,
        KycApplication.ReviewAction action,
        ReasonCode reasonCode,
        String comment,
        Instant decidedAt) {
}
