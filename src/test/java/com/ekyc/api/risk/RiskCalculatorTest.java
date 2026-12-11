package com.ekyc.api.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Proves the calculation: one pure function, and everything the requirement says it must
 * do.
 *
 * <p><strong>WHY A UNIT TEST AND NOT ONLY AN INTEGRATION TEST.</strong> The calculation is
 * pure — no database, no clock, no randomness — so every branch of it can be reached
 * without a Postgres and asserted exactly. An integration test proves the score reaches
 * the console; this one proves the score is RIGHT. Both are needed, and neither replaces
 * the other.
 *
 * <p><strong>AND THE KNOWN EXAMPLE IS WORKED OUT BY HAND.</strong> The expected number is
 * written out in the test, not computed by the code under test — a test that computed its
 * expectation with the same formula it is testing would pass whatever the formula was.
 */
class RiskCalculatorTest {

    /**
     * A matrix with two factors, chosen so the arithmetic is easy to check by eye.
     *
     * <p>WEIGHT 0.6 AND 0.4, and the answers are 50 and 100 points. So the weighted sum
     * is 50×0.6 + 100×0.4 = 30 + 40 = 70, and the total weight is 1.0, so the score is
     * 70 ÷ 1.0 = 70.
     *
     * <p>ALPHA's missing points are 0 and BETA's are 25 — so an unanswered BETA is worth
     * 25 points, which is worth 25 × 0.4 = 10.
     */
    private static RiskMatrix twoFactorMatrix() {
        return new RiskMatrix(
                1,
                RiskCalculator.ENGINE_VERSION,
                List.of(
                        new RiskFactorDefinition(
                                "ALPHA", "Alpha", 0.60, 0,
                                List.of(
                                        new RiskFactorValue("LOW", "Low", 0, false),
                                        new RiskFactorValue("MID", "Mid", 50, false),
                                        new RiskFactorValue("HIGH", "High", 100, false),
                                        new RiskFactorValue(
                                                RiskCalculator.MISSING_VALUE_CODE,
                                                "Not collected", 0, true))),
                        new RiskFactorDefinition(
                                "BETA", "Beta", 0.40, 25,
                                List.of(
                                        new RiskFactorValue("LOW", "Low", 0, false),
                                        new RiskFactorValue("HIGH", "High", 100, false),
                                        new RiskFactorValue(
                                                RiskCalculator.MISSING_VALUE_CODE,
                                                "Not collected", 0, true)))),
                List.of(
                        new RiskThreshold("LOW", "LOW", 0),
                        new RiskThreshold("MEDIUM", "MEDIUM", 35),
                        new RiskThreshold("HIGH", "HIGH", 70)));
    }

    @Test
    @DisplayName("the score is the weighted sum over every factor, divided by the total weight")
    void theScoreIsTheWeightedSumOverEveryFactor() {
        RiskEvaluation evaluation = RiskCalculator.evaluate(
                twoFactorMatrix(),
                Map.of("ALPHA", "MID", "BETA", "HIGH"));

        // 50 × 0.6 = 30; 100 × 0.4 = 40; the weighted sum is 70, the total weight is
        // 1.0, so the score is 70 ÷ 1.0 = 70.
        assertThat(evaluation.score()).isEqualTo(70.0);
        assertThat(evaluation.grade()).isEqualTo("HIGH");
    }

    @Test
    @DisplayName("the same answers and the same matrix always give the same score")
    void theSameInputAlwaysGivesTheSameScore() {
        RiskMatrix matrix = twoFactorMatrix();
        Map<String, String> answers = Map.of("ALPHA", "MID", "BETA", "HIGH");

        RiskEvaluation first = RiskCalculator.evaluate(matrix, answers);
        RiskEvaluation second = RiskCalculator.evaluate(matrix, answers);

        assertThat(first.score()).isEqualTo(second.score());
        assertThat(first.grade()).isEqualTo(second.grade());
    }

    @Test
    @DisplayName("the breakdown carries the factor, the answer, the points, the weight and "
            + "the subtotal")
    void theBreakdownExplainsTheScore() {
        RiskEvaluation evaluation = RiskCalculator.evaluate(
                twoFactorMatrix(),
                Map.of("ALPHA", "MID", "BETA", "HIGH"));

        assertThat(evaluation.breakdown()).hasSize(2);

        RiskBreakdownRow alpha = evaluation.breakdown().stream()
                .filter(row -> row.factorCode().equals("ALPHA"))
                .findFirst()
                .orElseThrow();

        assertThat(alpha.factorLabel()).isEqualTo("Alpha");
        assertThat(alpha.customerValue()).isEqualTo("Mid");
        assertThat(alpha.points()).isEqualTo(50.0);
        assertThat(alpha.weight()).isEqualTo(0.60);
        assertThat(alpha.subtotal()).isEqualTo(30.0);
        assertThat(alpha.missing()).isFalse();
    }

    @Test
    @DisplayName("the grade follows the thresholds: 0 is LOW, 35 is MEDIUM, 70 is HIGH")
    void theGradeFollowsTheThresholds() {
        List<RiskThreshold> thresholds = List.of(
                new RiskThreshold("LOW", "LOW", 0),
                new RiskThreshold("MEDIUM", "MEDIUM", 35),
                new RiskThreshold("HIGH", "HIGH", 70));

        assertThat(RiskCalculator.gradeFor(0, thresholds)).isEqualTo("LOW");
        assertThat(RiskCalculator.gradeFor(34.99, thresholds)).isEqualTo("LOW");
        assertThat(RiskCalculator.gradeFor(35, thresholds)).isEqualTo("MEDIUM");
        assertThat(RiskCalculator.gradeFor(69.99, thresholds)).isEqualTo("MEDIUM");
        assertThat(RiskCalculator.gradeFor(70, thresholds)).isEqualTo("HIGH");
        assertThat(RiskCalculator.gradeFor(100, thresholds)).isEqualTo("HIGH");
    }

    @Test
    @DisplayName("an UNANSWERED factor contributes its missing points and is marked as not "
            + "collected")
    void anUnansweredFactorContributesItsMissingPoints() {
        // ALPHA is answered at 50 points; BETA is not answered at all, and its missing
        // points are 25. So 50 × 0.6 + 25 × 0.4 = 30 + 10 = 40, and 40 ÷ 1.0 × 100 = 40.
        RiskEvaluation evaluation = RiskCalculator.evaluate(
                twoFactorMatrix(),
                Map.of("ALPHA", "MID"));

        assertThat(evaluation.score()).isEqualTo(40.0);
        assertThat(evaluation.grade()).isEqualTo("MEDIUM");

        RiskBreakdownRow beta = evaluation.breakdown().stream()
                .filter(row -> row.factorCode().equals("BETA"))
                .findFirst()
                .orElseThrow();

        assertThat(beta.missing()).isTrue();
        assertThat(beta.valueCode()).isEqualTo(RiskCalculator.MISSING_VALUE_CODE);
        assertThat(beta.customerValue()).isEqualTo("Not collected");
        assertThat(beta.points()).isEqualTo(25.0);
        assertThat(beta.subtotal()).isEqualTo(10.0);
    }

    @Test
    @DisplayName("an answer the matrix does not accept is treated as unanswered, and the "
            + "calculation does not fail")
    void anUnknownAnswerIsTreatedAsUnanswered() {
        RiskEvaluation evaluation = RiskCalculator.evaluate(
                twoFactorMatrix(),
                Map.of("ALPHA", "SOMETHING_THE_MATRIX_DOES_NOT_ACCEPT", "BETA", "HIGH"));

        // ALPHA falls back to its missing value (0 points), so 0 × 0.6 + 100 × 0.4 = 40.
        assertThat(evaluation.score()).isEqualTo(40.0);

        RiskBreakdownRow alpha = evaluation.breakdown().stream()
                .filter(row -> row.factorCode().equals("ALPHA"))
                .findFirst()
                .orElseThrow();

        assertThat(alpha.missing()).isTrue();
    }

    @Test
    @DisplayName("no answers at all is a score of the missing points, not a failure")
    void noAnswersAtAllIsNotAFailure() {
        RiskEvaluation evaluation = RiskCalculator.evaluate(twoFactorMatrix(), Map.of());

        // ALPHA's missing points are 0 and BETA's are 25: 0 × 0.6 + 25 × 0.4 = 10, and
        // 10 ÷ 1.0 = 10.
        assertThat(evaluation.score()).isEqualTo(10.0);
        assertThat(evaluation.breakdown()).hasSize(2);
        assertThat(evaluation.breakdown()).allMatch(RiskBreakdownRow::missing);
    }

    @Test
    @DisplayName("the score is on the 0..100 scale — a matrix whose weights sum to 1 gives "
            + "a score of points, not of points times 100")
    void theScoreIsOnTheZeroToHundredScale() {
        // THE REGRESSION THIS TEST EXISTS FOR.
        //
        // The calculation once multiplied by 100 a second time, which made a weighted
        // sum of 5.0 become 500, which the clamp then squashed to 100. So EVERY customer
        // with any risk at all was graded HIGH — and the clamp made the output look
        // plausible, so nothing looked wrong.
        //
        // A customer whose only risk is a 10-point answer at weight 0.30 has a weighted
        // sum of 3.0 and a score of 3.0. Not 100.
        RiskMatrix matrix = new RiskMatrix(
                1,
                RiskCalculator.ENGINE_VERSION,
                List.of(new RiskFactorDefinition(
                        "ALPHA", "Alpha", 1.00, 0,
                        List.of(
                                new RiskFactorValue("LOW", "Low", 0, false),
                                new RiskFactorValue("MID", "Mid", 10, false),
                                new RiskFactorValue(
                                        RiskCalculator.MISSING_VALUE_CODE,
                                        "Not collected", 0, true)))),
                List.of(
                        new RiskThreshold("LOW", "LOW", 0),
                        new RiskThreshold("MEDIUM", "MEDIUM", 35),
                        new RiskThreshold("HIGH", "HIGH", 70)));

        RiskEvaluation evaluation = RiskCalculator.evaluate(matrix, Map.of("ALPHA", "MID"));

        assertThat(evaluation.score()).isEqualTo(10.0);
        assertThat(evaluation.grade()).isEqualTo("LOW");
    }

    @Test
    @DisplayName("the weights need not sum to 1 — the score is still the weighted average")
    void theWeightsNeedNotSumToOne() {
        // Two factors weighing 0.30 and 0.20 — a total weight of 0.50, so the tenant's
        // weights are shares of something else, or are simply unfinished. The score is
        // the weighted AVERAGE, so the weights' total divides out: 5.0 ÷ 0.5 = 10.
        RiskMatrix matrix = new RiskMatrix(
                1,
                RiskCalculator.ENGINE_VERSION,
                List.of(
                        new RiskFactorDefinition(
                                "ALPHA", "Alpha", 0.30, 0,
                                List.of(new RiskFactorValue("MID", "Mid", 10, false))),
                        new RiskFactorDefinition(
                                "BETA", "Beta", 0.20, 0,
                                List.of(new RiskFactorValue("HIGH", "High", 10, false)))),
                List.of(
                        new RiskThreshold("LOW", "LOW", 0),
                        new RiskThreshold("MEDIUM", "MEDIUM", 35),
                        new RiskThreshold("HIGH", "HIGH", 70)));

        RiskEvaluation evaluation = RiskCalculator.evaluate(
                matrix, Map.of("ALPHA", "MID", "BETA", "HIGH"));

        // 10 × 0.30 + 10 × 0.20 = 3 + 2 = 5; 5 ÷ 0.50 = 10.
        assertThat(evaluation.score()).isEqualTo(10.0);
        assertThat(evaluation.grade()).isEqualTo("LOW");
    }

    @Test
    @DisplayName("an unanswered factor is worth the factor's own missing points, even when "
            + "the \"not collected\" row carries different points")
    void anUnansweredFactorIsWorthTheFactorsOwnMissingPoints() {
        // THE REGRESSION THIS TEST EXISTS FOR.
        //
        // The calculation used to read the points off the "not collected" VALUE ROW, so
        // the factor's own missingPoints — the number the tenant admin edits in the
        // matrix settings — was never consulted, and every unanswered factor was worth
        // the row's zero. A tenant who set a missing factor to 25 points got 0.
        //
        // Here the "not collected" row says 0 and the factor says 25. The factor wins,
        // because that is the setting the admin edits.
        RiskMatrix matrix = new RiskMatrix(
                1,
                RiskCalculator.ENGINE_VERSION,
                List.of(new RiskFactorDefinition(
                        "ALPHA", "Alpha", 1.00, 25,
                        List.of(
                                new RiskFactorValue("LOW", "Low", 0, false),
                                new RiskFactorValue(
                                        RiskCalculator.MISSING_VALUE_CODE,
                                        "Not collected", 0, true)))),
                List.of(
                        new RiskThreshold("LOW", "LOW", 0),
                        new RiskThreshold("MEDIUM", "MEDIUM", 35),
                        new RiskThreshold("HIGH", "HIGH", 70)));

        RiskEvaluation evaluation = RiskCalculator.evaluate(matrix, Map.of());

        assertThat(evaluation.score()).isEqualTo(25.0);
        assertThat(evaluation.breakdown().get(0).points()).isEqualTo(25.0);
        assertThat(evaluation.breakdown().get(0).missing()).isTrue();
        assertThat(evaluation.breakdown().get(0).customerValue()).isEqualTo("Not collected");
    }

    @Test
    @DisplayName("a matrix with no bands cannot grade, and says so rather than guessing")
    void aMatrixWithNoBandsCannotGrade() {
        RiskMatrix matrix = new RiskMatrix(
                1,
                RiskCalculator.ENGINE_VERSION,
                List.of(new RiskFactorDefinition(
                        "ALPHA", "Alpha", 1.0, 0,
                        List.of(new RiskFactorValue("LOW", "Low", 0, false)))),
                List.of());

        assertThatThrownBy(() -> RiskCalculator.evaluate(matrix, Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no bands");
    }

    @Test
    @DisplayName("a score that falls in no band is an error, not a default grade")
    void aScoreThatFallsInNoBandIsAnError() {
        // The lowest band's floor is 35, so a score of 10 falls in no band at all.
        List<RiskThreshold> thresholds = List.of(
                new RiskThreshold("MEDIUM", "MEDIUM", 35),
                new RiskThreshold("HIGH", "HIGH", 70));

        assertThatThrownBy(() -> RiskCalculator.gradeFor(10, thresholds))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("falls in no configured band");
    }

    @Test
    @DisplayName("a matrix with no factors scores zero rather than dividing by zero")
    void aMatrixWithNoFactorsScoresZero() {
        RiskMatrix matrix = new RiskMatrix(
                1,
                RiskCalculator.ENGINE_VERSION,
                List.of(),
                List.of(
                        new RiskThreshold("LOW", "LOW", 0),
                        new RiskThreshold("HIGH", "HIGH", 70)));

        RiskEvaluation evaluation = RiskCalculator.evaluate(matrix, Map.of());

        assertThat(evaluation.score()).isEqualTo(0.0);
        assertThat(evaluation.grade()).isEqualTo("LOW");
    }

    @Test
    @DisplayName("the factors are summed in code order, whatever order the matrix lists them")
    void theFactorsAreSummedInCodeOrder() {
        // The same two factors, listed the other way round.
        RiskMatrix reversed = new RiskMatrix(
                1,
                RiskCalculator.ENGINE_VERSION,
                List.of(
                        new RiskFactorDefinition(
                                "BETA", "Beta", 0.40, 25,
                                List.of(
                                        new RiskFactorValue("LOW", "Low", 0, false),
                                        new RiskFactorValue("HIGH", "High", 100, false),
                                        new RiskFactorValue(
                                                RiskCalculator.MISSING_VALUE_CODE,
                                                "Not collected", 0, true))),
                        new RiskFactorDefinition(
                                "ALPHA", "Alpha", 0.60, 0,
                                List.of(
                                        new RiskFactorValue("LOW", "Low", 0, false),
                                        new RiskFactorValue("MID", "Mid", 50, false),
                                        new RiskFactorValue("HIGH", "High", 100, false),
                                        new RiskFactorValue(
                                                RiskCalculator.MISSING_VALUE_CODE,
                                                "Not collected", 0, true)))),
                List.of(
                        new RiskThreshold("LOW", "LOW", 0),
                        new RiskThreshold("MEDIUM", "MEDIUM", 35),
                        new RiskThreshold("HIGH", "HIGH", 70)));

        RiskEvaluation evaluation = RiskCalculator.evaluate(
                reversed,
                Map.of("ALPHA", "MID", "BETA", "HIGH"));

        assertThat(evaluation.score()).isEqualTo(70.0);
        assertThat(evaluation.breakdown().get(0).factorCode()).isEqualTo("ALPHA");
        assertThat(evaluation.breakdown().get(1).factorCode()).isEqualTo("BETA");
    }
}
