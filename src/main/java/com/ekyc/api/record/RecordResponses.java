package com.ekyc.api.record;

import com.ekyc.api.workflow.model.CaseAuditEvent;
import com.ekyc.api.workflow.model.CaseReview;
import com.ekyc.api.workflow.model.FinalVerdict;
import com.ekyc.api.workflow.model.KycApplication;
import com.ekyc.contracts.api.PageMeta;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * The shapes the merged-records endpoint serves.
 *
 * <p><strong>WHAT IS DELIBERATELY NOT HERE.</strong> Scenario #11: "a rejection response
 * never contains thresholds, scores, or reviewer comments". The prompt says the same:
 * "no thresholds, no provider names, no model versions, no reviewer comments". So:
 *
 * <ul>
 *   <li><strong>NO REVIEWER COMMENT.</strong> The reviewer's own words are for the case
 *       file. A bank's integration copying them into a customer-facing channel would leak
 *       a reviewer's opinion of a customer, with no reviewer's name attached to it.</li>
 *   <li><strong>NO THRESHOLD, NO SCORE.</strong> The face-match threshold and the
 *       similarity score are the platform's internal tuning. A bank that learned them
 *       could work out how close to the line a customer was, which is exactly what the
 *       threshold exists to keep private.</li>
 *   <li><strong>NO PROVIDER NAME, NO MODEL VERSION.</strong> The provider is the
 *       platform's supplier and the model version is its supplier's supplier. Neither is
 *       the bank's business, and both would tie the bank's integration to the platform's
 *       vendor choices.</li>
 * </ul>
 *
 * <p><strong>WHAT IS HERE, AND WHY.</strong> The reason CODES are here — they are stable
 * identifiers, and a bank builds its compliance reporting on them. The verdict's maker and
 * checker ids are here — a bank needs to know WHO decided, and the four-eyes evidence is
 * the two ids. The decision trail is here — a bank must be able to reconstruct the journey.
 *
 * <p><strong>THE PHONE IS MASKED BY THE PLATFORM, NOT BY THIS MODEL.</strong> The masked
 * form is written on the session row by task 8.3 ({@code phone_masked}), and it is read
 * here. This model does not mask anything itself — a model that masked on the way out
 * would be masking something the database already masked, and the second mask would be
 * the one that is forgotten when the first is changed.
 */
public final class RecordResponses {

    // Not instantiable. This class is a namespace.
    private RecordResponses() {
    }

    /**
     * One record, as the bank sees it.
     *
     * @param recordId          the record's identifier — the session id
     * @param sessionId         the customer's journey
     * @param applicationId     the bank's case, or null
     * @param customerReference the bank's identifier for the customer
     * @param status            the unified status
     * @param verdict           APPROVE or REJECT, or null
     * @param decisionSource    where the decision came from, or null
     * @param riskGrade         the risk grade, or null
     * @param riskScore         the risk score, or null
     * @param branchCode        the branch, or null
     * @param completedSteps    the steps that completed successfully
     * @param failedAtStep      the step the journey failed at, or null
     * @param phoneMasked       the phone, masked, or null
     * @param customerEmailMasked the email, masked, or null
     * @param decision          the decision, or null
     * @param trail             the decision trail
     * @param submittedAt       when the attempt was submitted, or null
     * @param decidedAt         when the decision was made, or null
     */
    public record Record(
            UUID recordId,
            UUID sessionId,
            UUID applicationId,
            String customerReference,
            String status,
            String verdict,
            String decisionSource,
            String riskGrade,
            BigDecimal riskScore,
            String branchCode,
            List<String> completedSteps,
            String failedAtStep,
            String phoneMasked,
            String customerEmailMasked,
            Decision decision,
            List<TrailEvent> trail,
            Instant submittedAt,
            Instant decidedAt) {
    }

    /**
     * The decision — who decided, and why.
     *
     * @param reviewers   the reviewers, in the order they acted
     * @param reasonCodes the reason codes, for the bank
     */
    public record Decision(List<Reviewer> reviewers, List<String> reasonCodes) {
    }

    /**
     * One reviewer's act on the case.
     *
     * <p><strong>THERE IS NO COMMENT FIELD, AND THAT IS THE POINT.</strong> The reviewer's
     * comment is deliberately absent. See the class javadoc.
     *
     * @param role      the role they held when they acted
     * @param action    what they did
     * @param userId    who they were
     * @param reasonCode the reason code, or null
     * @param decidedAt when they acted
     */
    public record Reviewer(
            String role,
            String action,
            UUID userId,
            String reasonCode,
            Instant decidedAt) {
    }

    /**
     * One event in the decision trail.
     *
     * @param eventId       the event's identifier
     * @param sequenceNumber the tenant's chain position
     * @param eventType     what happened
     * @param action        the domain verb
     * @param actorType     who did it
     * @param actorId       which one
     * @param occurredAt    when it happened
     */
    public record TrailEvent(
            UUID eventId,
            long sequenceNumber,
            String eventType,
            String action,
            String actorType,
            String actorId,
            Instant occurredAt) {
    }

    /**
     * A page of records.
     *
     * @param records the records
     * @param page    the pagination metadata
     */
    public record RecordPage(List<Record> records, PageMeta page) {
    }

    /**
     * Builds the bank-facing record.
     *
     * <p><strong>THE VERDICT'S REASON CODE IS ADDED TO THE REASON CODES.</strong> The
     * reviews carry their own reason codes, and the verdict carries one of its own. A bank
     * asking "why was this case refused" wants every code that applies, and the verdict's
     * code is the one that produced the outcome.
     *
     * <p><strong>AND THE CODES ARE DISTINCT, NOT REPEATED.</strong> Two reviewers who
     * agree on the same code — which is the NORMAL case, because the maker and the
     * checker usually agree — would otherwise contribute that code twice, and the bank
     * would receive a list saying "DOCUMENT_QUALITY_FAILED, DOCUMENT_QUALITY_FAILED". A
     * list of codes is a SET of reasons, and a set that repeats a member is a set that
     * cannot be counted.
     *
     * <p><strong>THE REVIEWER COMMENTS ARE DROPPED HERE, ON PURPOSE.</strong> This is the
     * one place in the codebase where the review row's comment is read and not carried,
     * so the omission is visible rather than a thing a reader has to notice is absent.
     *
     * @param record   the merged record
     * @param reviews  the case's reviews
     * @param verdict  the case's verdict, or null
     * @param trail    the case's decision trail
     * @return the bank-facing record
     */
    public static Record toRecord(KycRecord record, List<CaseReview> reviews,
            FinalVerdict verdict, List<CaseAuditEvent> trail) {
        List<Reviewer> reviewers = reviews.stream()
                .map(review -> new Reviewer(
                        review.role() == null ? null : review.role().value(),
                        review.action() == null ? null : review.action().value(),
                        review.reviewerId(),
                        review.reasonCode() == null ? null : review.reasonCode().name(),
                        review.decidedAt()))
                .toList();

        List<String> reasonCodes = new java.util.ArrayList<>();

        for (CaseReview review : reviews) {
            if (review.reasonCode() != null
                    && !reasonCodes.contains(review.reasonCode().name())) {
                reasonCodes.add(review.reasonCode().name());
            }
        }

        if (verdict != null && verdict.reasonCode() != null
                && !reasonCodes.contains(verdict.reasonCode().name())) {
            reasonCodes.add(verdict.reasonCode().name());
        }

        Decision decision = new Decision(reviewers, List.copyOf(reasonCodes));

        List<TrailEvent> trailEvents = trail.stream()
                .map(event -> new TrailEvent(
                        event.eventId(),
                        event.sequenceNumber(),
                        event.eventType(),
                        event.action(),
                        event.actorType(),
                        event.actorId(),
                        event.occurredAt()))
                .toList();

        return new Record(
                record.sessionId(),
                record.sessionId(),
                record.applicationId(),
                record.customerReference(),
                record.status().value(),
                verdict == null ? null : verdict.verdict().value(),
                verdict == null ? null : verdict.decisionSource().value(),
                record.riskGrade(),
                record.riskScore(),
                record.branchCode(),
                record.completedSteps(),
                record.failedAtStep(),
                record.phoneMasked(),
                record.customerEmailMasked(),
                decision,
                trailEvents,
                record.submittedAt(),
                verdict == null ? null : verdict.decidedAt());
    }

    /**
     * Builds a record for the LIST, where the trail and the reviews are not read.
     *
     * <p><strong>THE LIST DOES NOT READ THE TRAIL, AND THAT IS A DELIBERATE COST.</strong>
     * The trail is one-to-many — a case may have a dozen audit events — so reading it for
     * every row of a page would mean a query per row, and a page of twenty records would
     * be twenty queries. The list carries the decision (the reviewers and the reason
     * codes, which is one query per case and is what the bank asked for) and leaves the
     * trail to the single-record endpoint.
     *
     * @param record  the merged record
     * @param reviews the case's reviews, or an empty list
     * @param verdict the case's verdict, or null
     * @return the bank-facing record, without a trail
     */
    public static Record toListRecord(KycRecord record, List<CaseReview> reviews,
            FinalVerdict verdict) {
        return toRecord(record, reviews, verdict, List.of());
    }
}
