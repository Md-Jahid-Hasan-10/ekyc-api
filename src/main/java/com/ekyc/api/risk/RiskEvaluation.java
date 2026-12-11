package com.ekyc.api.risk;

import java.util.List;

/**
 * WHAT A CALCULATION PRODUCED — the score, the grade, and the breakdown that explains it.
 *
 * <p><strong>THE BREAKDOWN IS PART OF THE RESULT, NOT A SEPARATE READ.</strong> A score
 * without its explanation is a number a bank cannot defend, so the explanation is produced
 * at the same moment as the score and travels with it into the snapshot.
 */
public record RiskEvaluation(
        double score,
        String grade,
        List<RiskBreakdownRow> breakdown,
        int matrixVersion,
        String engineVersion) {

    /**
     * Creates an evaluation.
     *
     * @param score          the total score, 0..100
     * @param grade          the grade the score fell into
     * @param breakdown      the per-factor rows
     * @param matrixVersion  the matrix version it was scored under
     * @param engineVersion  the engine that scored it
     */
    public RiskEvaluation {
        breakdown = breakdown == null ? List.of() : List.copyOf(breakdown);
    }

    /**
     * Whether this score needs a human to look at it.
     *
     * <p>A HIGH score always does. The rule is the platform's own and it is not the
     * calculator's to make — but the calculator is the only thing that knows the grade, so
     * the question lives here.
     *
     * @return true when the grade is HIGH
     */
    public boolean requiresHumanReview() {
        return RiskCalculator.HIGH.equals(grade);
    }

    /**
     * The grade, as the contract's own enum — or null when the grade is not one the
     * contract knows.
     *
     * <p><strong>THE GRADE IS MAPPED DEFENSIVELY, AND NEVER BY AN EXCEPTION.</strong> The
     * matrix's bands are validated to award LOW, MEDIUM or HIGH, so a grade outside that
     * set should be impossible. But the case's {@code risk_grade} column carries no CHECK
     * constraint, so a value written by something else — a seed, a migration, a future
     * writer — would reach the contract's {@code valueOf}, and {@code valueOf} THROWS on an
     * unknown name. A throw here would take down a customer's submission: they would lose
     * their journey because of a grade they never saw.
     *
     * <p>So an unknown grade yields null, and a case with no grade is a case with no
     * grade — which is honest, and which the console already knows how to show.
     *
     * @return the grade, or null
     */
    public com.ekyc.contracts.domain.RiskGrade contractGrade() {
        if (grade == null) {
            return null;
        }
        for (com.ekyc.contracts.domain.RiskGrade candidate
                : com.ekyc.contracts.domain.RiskGrade.values()) {
            if (candidate.name().equals(grade)) {
                return candidate;
            }
        }
        return null;
    }
}
