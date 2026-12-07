package com.ekyc.api.workflow;

import com.ekyc.contracts.domain.ReasonCode;

/**
 * The shapes the reviewer-decision endpoint accepts.
 *
 * <p><strong>THE REVIEWER'S IDENTITY IS NOT IN HERE, AND THAT IS THE POINT.</strong>
 * MASTER.md task 9.11 says "the reviewer's identity is sent with the action — the server
 * records who decided". The instruction reads as though the client should POST a reviewer id
 * — and if it did, the reviewer id would be a value the CALLER CHOOSES, which is the same
 * defect as a caller choosing its own tenant. A reviewer could name somebody else, and the
 * audit trail would record a decision that person never made.
 *
 * <p>So the request carries the WHAT — the action, the reason code, the comment, the
 * version — and the WHO comes from the credential. On the dashboard route the credential is
 * the staff JWT, whose {@code sub} is the user's id, and the JWT filter puts that id on the
 * authentication. The controller reads it from there. It is the same reasoning the API key
 * filter uses for {@code client_id}, applied to a person.
 *
 * <p><strong>THE REASON CODE IS A CODE, NOT PROSE.</strong> Master.md task 9.12: "the
 * reject reason the reviewer picks must be a REASON CODE, not free text that could leak
 * internal detail into a customer notification. The reason code maps to a sanitized customer
 * message." The comment is here for the CASE FILE — the reviewer's own words, for the next
 * reviewer and for the audit — and it is never customer-facing. The comment is NOT the
 * rejection's reason: the reason code is, and it is what the notification template reads.
 */
public final class ReviewRequests {

    private ReviewRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * A reviewer's action on a case.
     *
     * <p><strong>THE ACTION IS THE DATABASE'S VOCABULARY, NOT THE PROMPT'S.</strong> The
     * {@code workflow.case_reviews} table's CHECK constraint admits exactly five actions —
     * {@code APPROVE}, {@code REJECT}, {@code REFER}, {@code REQUEST_INFO} and
     * {@code ESCALATE} — and {@code CORRECT} is a sixth that lives in
     * {@code case_corrections}, not in {@code case_reviews}. So the wire vocabulary is the
     * five that a review row can actually store, and {@code CORRECT} is not among them.
     *
     * @param action         what the reviewer did
     * @param role           the queue they acted in — MAKER or CHECKER
     * @param reasonCode     why, or null
     * @param comment        the reviewer's note for the case file, or null
     * @param expectedVersion the version of the case they were looking at, or null
     */
    public record ReviewAction(
            com.ekyc.api.workflow.model.KycApplication.ReviewAction action,
            com.ekyc.api.workflow.model.KycApplication.ReviewerRole role,
            ReasonCode reasonCode,
            String comment,
            Integer expectedVersion) {
    }
}
