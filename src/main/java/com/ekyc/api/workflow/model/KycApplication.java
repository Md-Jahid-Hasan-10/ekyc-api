package com.ekyc.api.workflow.model;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import com.ekyc.contracts.domain.KycStatus;
import com.ekyc.contracts.domain.ReviewModel;
import com.ekyc.contracts.domain.RiskGrade;

/**
 * A KYC application — the branch of the journey that is under review.
 *
 * <p><strong>WHY THIS IS NOT {@code session.kyc_sessions}.</strong> A session is the
 * CUSTOMER's journey: the steps, the OTP attempts, the resume tokens. An application is
 * the same journey AFTER it has been submitted for a decision, and it carries what a
 * REVIEWER needs and the customer never sees. They are separate tables because they have
 * different lives — a session is written hard and read rarely, and it ends the moment it
 * is submitted; an application is read constantly, by several people, for days.
 *
 * <p><strong>WHY THE COMPLETED STEPS ARE COPIED AND NOT DERIVED.</strong> The application
 * is the BANK's record, and it may be served through the {@code ekyc_record_view} role,
 * which cannot reach across schemas to read {@code session.session_steps}. The copy is made
 * ONCE, at submission, when the journey is finished — so there is no window in which the
 * copy and the original could differ, and the copy is a fact rather than a cache.
 *
 * <p><strong>WHY THE REVIEW MODEL IS COPIED AND NOT DERIVED.</strong> For the same
 * reason, and for a stronger one: the rule a case was admitted under must not change while
 * it is being worked. A case admitted under a two-person model must not become decidable by
 * one person because the bank changed its policy halfway through. See
 * {@link ReviewModelResolver}.
 *
 * <p><strong>THE STATUS IS THIS MODULE'S {@link Status}, NOT THE CONTRACTS'
 * {@link KycStatus}.</strong> The two carry the same seven values, and they are kept
 * separate on purpose: {@link Status} is the vocabulary the DATABASE stores and the
 * vocabulary every rule in this module is written against, and {@link KycStatus} is the
 * vocabulary the contracts publish. One column has one vocabulary — a record that carried
 * both would be a place where the two could drift apart, and a mapping between a name and
 * a stored value is a second vocabulary, and the second vocabulary is where the bug
 * lives. {@link #toContractStatus(Status)} is the single boundary between them.
 *
 * <p><strong>THE STEP FACTS ARE COPIED AND NOT DERIVED, FOR THE SAME REASON.</strong> The
 * customer's questionnaire answers and the NID result live in
 * {@code session.step_results.result}, and the {@code ekyc_record_view} role holds NO
 * privilege on that table. So the facts are copied ONCE, at submission, onto the
 * application — which is what a maker and a checker read to decide the case. Without the
 * copy, a reviewer approves a customer on the strength of a list of step NAMES, and the
 * answers — the whole point of the questionnaire — never reach the person who has to act
 * on them. Both are nullable: an application submitted before this copy existed carries
 * NULL in both, which reads as "captured before the facts were recorded", which is true.
 *
 * <p><strong>AND THE FIVE ACCOUNT-OPENING FACTS ARE COPIED THE SAME WAY.</strong> The
 * nine-step journey added five steps — the customer's particulars, the account type, the
 * account's money side, the nominations and the service choices — and each one's payload
 * is copied onto its own column. A maker asked to approve an account-opening application
 * cannot judge it from "NOMINEE_INFORMATION completed": the question is whether the
 * nomination is legally sound and whether the shares add up, and those are answers.
 *
 * <p><strong>THEY ARE FIVE COLUMNS AND NOT ONE BLOB, AND THAT IS THE SAME REASON AGAIN.</strong>
 * They are separate facts, read separately, and separately optional: a tenant that
 * enables four of the five steps and disables the fifth produces a case that carries four
 * facts and a NULL — not a blob with a null member in it, because a blob with a null
 * member is indistinguishable from a blob that was never filled in.
 *
 * <p><strong>THE VERSION IS HOW MANY TIMES THE ROW HAS BEEN CHANGED SINCE IT WAS READ.</strong>
 * It is the optimistic-concurrency counter (task 9.3), and it is on the APPLICATION row
 * rather than on the append-only review and verdict tables because those rows never
 * change — a version there could never advance, and a counter that never advances detects
 * nothing. The version is advanced by the very statement that moves the status, so a
 * caller cannot move a case without advancing its version.
 */
public record KycApplication(
        UUID id,
        UUID clientId,
        UUID sessionId,
        String customerReference,
        Status status,
        ReviewModel reviewModel,
        java.math.BigDecimal riskScore,
        RiskGrade riskGrade,
        String branchCode,
        String branchDistrict,
        String branchThana,
        List<String> completedSteps,
        String failedAtStep,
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
        Instant updatedAt,
        int version) {

    /**
     * The unified status set — the seven values the bank sees.
     *
     * <p><strong>FAILED, ABANDONED AND REJECTED ARE THREE DIFFERENT FACTS, AND THE BANK
     * MUST BE ABLE TO TELL THEM APART.</strong>
     *
     * <ul>
     *   <li>{@code FAILED} — a pre-review step failed. OUR failure: the document was
     *       unreadable, the step could not complete. Nothing is wrong with the
     *       customer.</li>
     *   <li>{@code ABANDONED} — the customer never finished. They walked away. Nothing is
     *       wrong with the customer either.</li>
     *   <li>{@code REJECTED} — a human declined. This is the only one of the three that
     *       says something about the customer's suitability.</li>
     * </ul>
     *
     * <p>Collapsing them would tell a bank that a customer who could not be photographed
     * was refused on identity grounds — and would make the bank's own reporting wrong.
     */
    public enum Status {

        /**
         * The customer's journey, not yet submitted.
         */
        IN_PROGRESS("IN_PROGRESS"),

        /**
         * A pre-review step failed.
         */
        FAILED("FAILED"),

        /**
         * The customer never finished the journey.
         */
        ABANDONED("ABANDONED"),

        /**
         * Submitted, awaiting the first reviewer.
         */
        PENDING_MAKER("PENDING_MAKER"),

        /**
         * The maker has decided; awaiting the second reviewer.
         */
        PENDING_CHECKER("PENDING_CHECKER"),

        /**
         * Approved.
         */
        ACCEPTED("ACCEPTED"),

        /**
         * Refused by a human.
         */
        REJECTED("REJECTED");

        private final String value;

        Status(String value) {
            this.value = value;
        }

        /**
         * The value as the database stores it.
         *
         * <p>Text and not an ordinal: an ordinal is an implementation detail of the Java
         * declaration, and reordering the declaration would silently rewrite every stored
         * row.
         */
        public String value() {
            return value;
        }

        /**
         * Reads a stored value.
         *
         * <p><strong>AN UNKNOWN VALUE THROWS RATHER THAN BEING COERCED.</strong> A value the
         * database holds and this enum does not know about means the two have diverged, and
         * a silent coercion would keep the platform running on a status it has never been
         * told about. The name and the stored value are the SAME vocabulary here — that is
         * deliberate, and it is what keeps a second vocabulary from appearing.
         *
         * @param value the stored value
         * @return the status
         */
        public static Status fromValue(String value) {
            for (Status status : values()) {
                if (status.value.equals(value)) {
                    return status;
                }
            }
            throw new IllegalArgumentException(
                    "Unknown application status: " + value
                            + ". The database and this enum have diverged, and coercing the "
                            + "value into a known one would run the platform on a status it "
                            + "was never told about.");
        }

        /**
         * Whether the case is still in the customer's hands.
         *
         * <p>Only {@link #IN_PROGRESS} is. Every other status means the journey has left
         * the customer, and a case that has left the customer is not the customer's to
         * abandon.
         *
         * @return whether the case has not been submitted
         */
        public boolean isWithCustomer() {
            return this == IN_PROGRESS;
        }

        /**
         * Whether the case is waiting for a reviewer.
         *
         * @return whether the case is in a review queue
         */
        public boolean isInReview() {
            return this == PENDING_MAKER || this == PENDING_CHECKER;
        }

        /**
         * Whether the case has reached an outcome a human produced.
         *
         * @return whether the case was decided by a person
         */
        public boolean isTerminalByDecision() {
            return this == ACCEPTED || this == REJECTED;
        }

        /**
         * Whether the case ended without a decision.
         *
         * <p>FAILED and ABANDONED — the two that say nothing about the customer's
         * suitability.
         *
         * @return whether the case ended without anyone deciding it
         */
        public boolean isTerminalWithoutDecision() {
            return this == FAILED || this == ABANDONED;
        }
    }

    /**
     * A reviewer's action on a case.
     *
     * <p>A review is an ACTION; the verdict is the OUTCOME. A case where the maker approved
     * and the checker rejected is a real and important state — the verdict is REJECTED, and
     * the two review rows explain why. That is why they are two tables.
     *
     * <p><strong>{@code CORRECT} IS NOT ONE OF THE FIVE ACTIONS THE
     * {@code case_reviews} TABLE ADMITS.</strong> The table's CHECK constraint allows
     * {@code APPROVE}, {@code REJECT}, {@code REFER}, {@code REQUEST_INFO} and
     * {@code ESCALATE} — and a correction is stored in {@code case_corrections}, not in
     * {@code case_reviews}. So {@code CORRECT} is on this enum because the TRANSITION
     * TABLE needs it, and the transition table is the authority on what may happen to a
     * case; it is not here because a review row can say it.
     *
     * <p><strong>WHY IT IS A SIXTH VALUE AND NOT A REUSE OF {@code REQUEST_INFO}.</strong>
     * The two are different rules, and they are keyed on different things:
     *
     * <ul>
     *   <li>{@code REQUEST_INFO} from a DECIDED case means a PLATFORM ADMIN is
     *       intervening — and its target is keyed on the CASE'S STATE, because the admin
     *       is not acting in either queue.</li>
     *   <li>{@code CORRECT} from a DECIDED case means the case's own reviewer is saying
     *       their decision was wrong — and its target is keyed on the CORRECTOR'S QUEUE,
     *       because PRD §9.1 says the case returns to the OPPOSITE queue.</li>
     * </ul>
     *
     * <p>One value could not carry both, because the two have different answers for the
     * same (role, state) pair — and a table cell that answered differently depending on
     * which mechanism arrived would be a table that could not be read.
     */
    public enum ReviewAction {

        APPROVE("APPROVE"),
        REJECT("REJECT"),
        REFER("REFER"),
        REQUEST_INFO("REQUEST_INFO"),
        ESCALATE("ESCALATE"),

        /**
         * The reviewer corrects their own decision.
         *
         * <p>It re-opens a decided case into the OPPOSITE queue, and it never sets a
         * verdict. PRD §9.2 rule 1.
         */
        CORRECT("CORRECT");

        private final String value;

        ReviewAction(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }

        /**
         * Reads a stored value, or returns null for null.
         *
         * @param value the stored value
         * @return the action
         */
        public static ReviewAction fromValue(String value) {
            if (value == null) {
                return null;
            }
            for (ReviewAction action : values()) {
                if (action.value.equals(value)) {
                    return action;
                }
            }
            throw new IllegalArgumentException("Unknown review action: " + value);
        }
    }

    /**
     * The role a reviewer held when they acted.
     *
     * <p>Recorded, not derived from the reviewer's current role, because a reviewer may
     * have changed role since they acted. The trail records the role they HELD WHEN THEY
     * ACTED, which is the only thing that makes the four-eyes check meaningful
     * afterwards.
     */
    public enum ReviewerRole {

        MAKER("MAKER"),
        CHECKER("CHECKER");

        private final String value;

        ReviewerRole(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }

        /**
         * Reads a stored value.
         *
         * @param value the stored value
         * @return the role
         */
        public static ReviewerRole fromValue(String value) {
            for (ReviewerRole role : values()) {
                if (role.value.equals(value)) {
                    return role;
                }
            }
            throw new IllegalArgumentException("Unknown reviewer role: " + value);
        }
    }

    /**
     * How the final verdict was reached.
     *
     * <p><strong>THIS IS THE {@code final_verdicts.decision_source} VOCABULARY, AND IT IS
     * NOT THE SAME VOCABULARY AS THE REVIEW MODEL.</strong> The review model says how many
     * people must decide; the decision source says who produced the decision that was
     * recorded. {@code FOUR_EYES} here means "a maker and a checker decided it
     * together" — it does not say whether the maker was at the bank or at a branch. The
     * two columns answer different questions, and conflating them is how
     * {@code SINGLE | FOUR_EYES | RISK_BASED} came to be pasted into the review-model
     * column in the first place.
     */
    public enum DecisionSource {

        AUTOMATED("AUTOMATED"),
        MAKER("MAKER"),
        CHECKER("CHECKER"),
        FOUR_EYES("FOUR_EYES");

        private final String value;

        DecisionSource(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }

        /**
         * Reads a stored value.
         *
         * @param value the stored value
         * @return the decision source
         */
        public static DecisionSource fromValue(String value) {
            for (DecisionSource source : values()) {
                if (source.value.equals(value)) {
                    return source;
                }
            }
            throw new IllegalArgumentException("Unknown decision source: " + value);
        }
    }

    /**
     * The verdict on a case.
     *
     * <p>Two values, not the seven application statuses. The other five are states a case
     * is IN; a verdict is the DECISION that ended the review. A case in PENDING_MAKER has
     * no verdict yet, and a case that was rejected has one.
     */
    public enum Verdict {

        APPROVE("APPROVE"),
        REJECT("REJECT");

        private final String value;

        Verdict(String value) {
            this.value = value;
        }

        public String value() {
            return value;
        }

        /**
         * Reads a stored value.
         *
         * @param value the stored value
         * @return the verdict
         */
        public static Verdict fromValue(String value) {
            for (Verdict verdict : values()) {
                if (verdict.value.equals(value)) {
                    return verdict;
                }
            }
            throw new IllegalArgumentException("Unknown verdict: " + value);
        }
    }

    /**
     * The status the platform uses on the wire.
     *
     * <p>The contracts' {@link KycStatus} and this module's {@link Status} carry the same
     * seven values, and the module's is the one that is stored. The mapping is explicit
     * rather than by name, so that the two vocabularies cannot drift apart silently.
     *
     * @param status the module's status
     * @return the contracts' status
     */
    public static KycStatus toContractStatus(Status status) {
        return switch (status) {
            case IN_PROGRESS -> KycStatus.IN_PROGRESS;
            case FAILED -> KycStatus.FAILED;
            case ABANDONED -> KycStatus.ABANDONED;
            case PENDING_MAKER -> KycStatus.PENDING_MAKER;
            case PENDING_CHECKER -> KycStatus.PENDING_CHECKER;
            case ACCEPTED -> KycStatus.ACCEPTED;
            case REJECTED -> KycStatus.REJECTED;
        };
    }
}
