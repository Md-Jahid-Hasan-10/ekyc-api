package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.UUID;

/**
 * A comment on a case — a note, a question to the customer, or the reasoning behind a
 * decision.
 *
 * <p><strong>AN INTERNAL COMMENT NEVER APPEARS IN A CUSTOMER NOTIFICATION OR A
 * BANK-FACING REJECTION.</strong> That is risk R11, and it is why {@code internal}
 * defaults to {@code true}: the safe direction is the default, so a comment that nobody
 * classified is kept internal rather than published. Publishing is an explicit act.
 *
 * <p><strong>THE KIND IS A DIFFERENT FACT FROM THE VISIBILITY.</strong> A note to a
 * colleague and a note to the customer are both internal by default, but they are
 * different kinds of comment, and a notification module needs to know which kind it is
 * sending.
 *
 * @param id            the comment's identifier
 * @param clientId      the tenant
 * @param applicationId the case it is on
 * @param authorId      who wrote it — null for a SYSTEM comment
 * @param body          the text — never empty
 * @param commentType   what kind of comment it is
 * @param internal      whether it is invisible to the customer
 * @param createdAt     when it was written
 */
public record CaseComment(
        UUID id,
        UUID clientId,
        UUID applicationId,
        UUID authorId,
        String body,
        CommentType commentType,
        boolean internal,
        Instant createdAt) {

    /**
     * What kind of comment this is.
     *
     * <p>Richer than an internal/external flag, because the KIND is a different fact from
     * the VISIBILITY.
     */
    public enum CommentType {

        /**
         * Context for the team.
         */
        NOTE("NOTE"),

        /**
         * Asked the customer for something.
         */
        INFORMATION_REQUESTED("INFORMATION_REQUESTED"),

        /**
         * The customer provided it.
         */
        INFORMATION_PROVIDED("INFORMATION_PROVIDED"),

        /**
         * The reasoning behind a decision.
         */
        DECISION_REASON("DECISION_REASON"),

        /**
         * Written by the platform, not a person.
         */
        SYSTEM("SYSTEM");

        private final String value;

        CommentType(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }

        /**
         * Reads a stored value.
         *
         * @param value the stored value
         * @return the comment type
         */
        public static CommentType fromValue(String value) {
            for (CommentType type : values()) {
                if (type.value.equals(value)) {
                    return type;
                }
            }
            throw new IllegalArgumentException("Unknown comment type: " + value);
        }

        /**
         * Whether a comment of this kind is for the customer.
         *
         * <p>Only the two INFORMATION kinds are. A DECISION_REASON is the reasoning behind
         * a decision — the customer's rejection message is a SANITIZED version of it, never
         * the comment itself.
         *
         * @return whether the kind addresses the customer
         */
        public boolean isCustomerFacing() {
            return this == INFORMATION_REQUESTED || this == INFORMATION_PROVIDED;
        }
    }
}
