package com.ekyc.api.risk;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A CASE'S RISK SCORE, AS THE REVIEWER SEES IT.
 *
 * <p><strong>THE AUTOMATIC SCORE AND THE ADJUSTED GRADE ARE BOTH HERE, AND THEY ARE
 * DISTINGUISHED.</strong> A reviewer must be able to tell "the platform scored this 78,
 * HIGH" from "the platform scored this 78, HIGH, and a maker changed it to MEDIUM
 * because the customer explained the remittance". The automatic score is never
 * overwritten, so the two are always both visible.
 *
 * @param score           the total score, 0..100
 * @param grade           the grade the score fell into
 * @param breakdown       the per-factor rows
 * @param matrixVersion   the matrix version the score was computed under
 * @param engineVersion   the engine that computed it
 * @param source          whether the score is automatic or was adjusted
 * @param evaluatedAt     when it was computed
 * @param adjustment      the adjustment, if a person changed the grade
 */
public record RiskScoreView(
        BigDecimal score,
        String grade,
        List<RiskBreakdownRow> breakdown,
        int matrixVersion,
        String engineVersion,
        String source,
        Instant evaluatedAt,
        AdjustmentView adjustment) {

    /**
     * Creates a view.
     *
     * @param score         the total score
     * @param grade         the grade
     * @param breakdown     the rows
     * @param matrixVersion the matrix version
     * @param engineVersion the engine version
     * @param source        the source
     * @param evaluatedAt   when it was computed
     * @param adjustment    the adjustment, if any
     */
    public RiskScoreView {
        breakdown = breakdown == null ? List.of() : List.copyOf(breakdown);
    }

    /**
     * The grade a case that has not been scored carries.
     *
     * <p><strong>IT IS NOT ONE OF THE THREE REAL GRADES.</strong> {@code LOW},
     * {@code MEDIUM} and {@code HIGH} are grades, and "not scored" is not a grade —
     * a reviewer who saw it in a grade column would read it as a low-risk case.
     */
    public static final String NOT_SCORED = "NOT_SCORED";

    /**
     * The source a case that has not been scored carries.
     */
    public static final String NOT_SCORED_SOURCE = "NOT_SCORED";

    /**
     * THE VIEW OF A CASE THAT HAS NO SCORE — YET.
     *
     * <p><strong>THE ABSENCE IS A VALUE, NOT A NULL.</strong> The response envelope
     * refuses a null payload — {@code ApiResponse.success(null, …)} throws — so the
     * "no score yet" state could not be expressed as a null. It is expressed as a view
     * whose {@code grade} is {@link #NOT_SCORED} and whose {@code source} is
     * {@link #NOT_SCORED_SOURCE}, so the console asks "is there a score?" by asking
     * "what does it say?" — one question, and no field that might be missing.
     *
     * <p><strong>AND THE MATRIX VERSION IS ZERO, NOT THE TENANT'S CURRENT ONE.</strong> A
     * case with no score was scored under no matrix at all, and naming the tenant's
     * current version would claim a computation that never happened.
     *
     * @return the view
     */
    public static RiskScoreView notScored() {
        return new RiskScoreView(
                null,
                NOT_SCORED,
                List.of(),
                0,
                null,
                NOT_SCORED_SOURCE,
                null,
                null);
    }

    /**
     * The grade the reviewer should act on.
     *
     * <p><strong>THE ADJUSTED GRADE WINS, BECAUSE A PERSON'S JUDGEMENT IS THE DECISION.</strong>
     * The automatic grade is still carried, in {@code grade}, so the reviewer can see
     * what the platform said — but the case is acted on as the adjusted grade.
     *
     * @return the effective grade
     */
    public String effectiveGrade() {
        return adjustment == null ? grade : adjustment.adjustedGrade();
    }

    /**
     * Whether the case's grade was adjusted by a person.
     *
     * @return true when it was
     */
    public boolean adjusted() {
        return adjustment != null;
    }

    /**
     * Returns a copy carrying the adjustment.
     *
     * @param adjustedGrade the grade the person set
     * @param originalScore the score the platform computed
     * @param originalGrade the grade the platform computed
     * @param reason        why the person changed it
     * @param adjustedBy    who changed it
     * @param adjustedAt    when they changed it
     * @return the view
     */
    public RiskScoreView adjusted(
            String adjustedGrade,
            BigDecimal originalScore,
            String originalGrade,
            String reason,
            UUID adjustedBy,
            Instant adjustedAt) {

        if (adjustedGrade == null) {
            return this;
        }

        return new RiskScoreView(
                score,
                grade,
                breakdown,
                matrixVersion,
                engineVersion,
                "ADJUSTED",
                evaluatedAt,
                new AdjustmentView(
                        originalScore,
                        originalGrade,
                        adjustedGrade,
                        reason,
                        adjustedBy,
                        adjustedAt));
    }

    /**
     * WHO CHANGED THE GRADE, WHY, AND WHAT IT WAS BEFORE.
     *
     * @param originalScore the score the platform computed
     * @param originalGrade the grade the platform computed
     * @param adjustedGrade the grade the person set
     * @param reason        why
     * @param adjustedBy    who
     * @param adjustedAt    when
     */
    public record AdjustmentView(
            BigDecimal originalScore,
            String originalGrade,
            String adjustedGrade,
            String reason,
            UUID adjustedBy,
            Instant adjustedAt) {
    }
}
