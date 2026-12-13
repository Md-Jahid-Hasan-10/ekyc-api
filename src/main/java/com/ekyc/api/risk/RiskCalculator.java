package com.ekyc.api.risk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * THE CALCULATION. One pure function, from a customer's answers and a matrix to a score
 * and a grade.
 *
 * <p><strong>PURE. NO DATABASE, NO CLOCK, NO RANDOMNESS, NO TENANT CONTEXT.</strong> The
 * matrix arrives as an argument and the answers arrive as an argument; the result depends
 * on nothing else. That is what makes the score reproducible: the same answers and the
 * same matrix give the same score, today and in two years, which is the whole basis of a
 * regulated bank's ability to explain a decision.
 *
 * <p><strong>THE FORMULA.</strong>
 *
 * <pre>
 *   score = (Σ over factors of (points × weight)) ÷ (Σ over factors of weight)
 * </pre>
 *
 * <p>The factor's points are on a 0..100 scale and its weight is a share of the total, so
 * the weighted sum runs from 0 to (100 × the total weight), and dividing by the total weight
 * puts the result back on the 0..100 scale.
 *
 * <p><strong>THERE IS NO FACTOR OF 100 IN THAT FORMULA.</strong> The points are already on
 * the scale the bands live on, so the division alone produces a number from 0 to 100. An
 * extra multiplication by 100 here would produce a number from 0 to 10000, which the
 * clamp below would then squash to 100 — so every customer with any risk at all would be
 * graded HIGH, and the clamp would hide the mistake by making the output look plausible.
 * The score is a WEIGHTED AVERAGE of the factors' points, which is what it says it is.
 *
 * <p><strong>AND EVERY CONFIGURED FACTOR CONTRIBUTES, EVEN THE UNANSWERED ONES.</strong>
 * This is the decision that differs from the screening engine in {@code ekyc-worker}, and
 * it is deliberate. The screening engine computes a weighted MEAN over the factors it
 * actually measured, so that a case with three measurements is not penalised for the two
 * it has not got. That is right for a signal that may simply not have been collected yet.
 *
 * <p>It is NOT right here. This matrix is the bank's own list of questions about the
 * customer's financial profile, and the bank has said what each question is worth — and it
 * has said what an UNANSWERED question is worth, through the factor's
 * {@code missingPoints}. So a factor that was not answered contributes its missing points,
 * and the denominator is the weight of EVERY configured factor. A bank that does not ask
 * for a customer's income and wants that to count against them sets the missing points to
 * something other than zero; a bank that does not care leaves it at zero. Either way the
 * score means the same thing every time it is computed.
 *
 * <p><strong>THE FACTORS ARE SUMMED IN A FIXED ORDER.</strong> Floating-point addition is
 * not associative, so two runs that gather the same factors in a different order can
 * differ in the last bits — and a score that differs in its last bits is a score a
 * compliance reviewer can reproduce differently. Sorting by factor code makes the order a
 * property of the data rather than of the caller's list.
 */
public final class RiskCalculator {

    /**
     * The engine's version, stamped on every score.
     *
     * <p>This is the version of the CALCULATION, and it is distinct from the matrix
     * version, which is the tenant's. When the formula itself changes, a score computed
     * before the change and one computed after it are still distinguishable, and a stored
     * score can be explained by pointing at the code that produced it.
     */
    public static final String ENGINE_VERSION = "risk-engine-1.0.0";

    /**
     * The grade awarded to a case with no risk at all.
     */
    public static final String LOW = "LOW";

    /**
     * The grade awarded to a case with some risk.
     */
    public static final String MEDIUM = "MEDIUM";

    /**
     * The grade awarded to a case with a lot of risk.
     */
    public static final String HIGH = "HIGH";

    /**
     * The code of the answer that means "the factor was not answered".
     *
     * <p>The platform's own marker. The label the console shows is the tenant's to write,
     * but the CODE is the platform's — because the calculation has to recognise the
     * missing answer without asking the database which row is the missing one, and a code
     * it can recognise is worth more than a flag it can look up.
     */
    public static final String MISSING_VALUE_CODE = "__MISSING__";

    private RiskCalculator() {
        // The class holds no state. It is a namespace for one pure method.
    }

    /**
     * Scores a customer's answers against a matrix.
     *
     * @param matrix   the matrix in force
     * @param answers  the answers, by factor code; a factor with no entry is unanswered
     * @return the score, the grade, and the breakdown
     * @throws IllegalArgumentException if the matrix has no bands to grade against
     */
    public static RiskEvaluation evaluate(RiskMatrix matrix, Map<String, String> answers) {

        if (matrix.thresholds().isEmpty()) {
            throw new IllegalArgumentException(
                    "a risk score cannot be graded against no bands. Grading against "
                            + "nothing would have to default, and a default grade in a "
                            + "regulated product is a decision nobody chose.");
        }

        Map<String, String> given = answers == null ? Map.of() : answers;

        List<RiskFactorDefinition> ordered = matrix.factors().stream()
                .sorted(Comparator.comparing(RiskFactorDefinition::code))
                .toList();

        List<RiskBreakdownRow> breakdown = new ArrayList<>();
        double weightedSum = 0.0;
        double weightTotal = 0.0;

        for (RiskFactorDefinition factor : ordered) {
            double weight = factor.weight();
            weightTotal += weight;

            String answerCode = given.get(factor.code());
            RiskFactorValue value = answerCode == null ? null : factor.value(answerCode);

            boolean unanswered = value == null;
            if (unanswered) {
                // THE FACTOR WAS NOT ANSWERED, OR WAS ANSWERED WITH SOMETHING THE
                // MATRIX DOES NOT ACCEPT.
                //
                // Both are the same situation as far as the score is concerned: the
                // platform does not know this factor's answer, so it applies the
                // tenant's own points for an unanswered question. An answer the matrix
                // does not accept is treated as unanswered rather than as an error,
                // because a customer's free-text profession and the bank's fixed list of
                // professions will never match exactly, and a case must not fail to score
                // because a customer typed something unusual.
                value = factor.missingValue();
            }

            // THE FACTOR'S OWN missingPoints IS WHAT AN UNANSWERED FACTOR IS WORTH.
            //
            // The tenant sets that number once per factor, in the matrix settings, and
            // it is the only number in the matrix that means "this question was not
            // asked". The "not collected" VALUE ROW is the answer the breakdown shows —
            // it carries the same number, and the two are written together — but the
            // factor's own setting is what the calculation reads, because that is the
            // one the admin edits.
            //
            // Reading the value row's points here instead would make the admin's
            // per-factor setting do nothing at all: every matrix has a "not collected"
            // row, so the factor's setting would never be consulted, and a tenant who
            // set it to 25 would score every unanswered factor as 0.
            double points = unanswered ? factor.missingPoints() : value.points();
            String resolvedCode = unanswered ? MISSING_VALUE_CODE : value.code();
            String resolvedLabel = unanswered ? "Not collected" : value.label();
            boolean missing = unanswered || value.missing();

            // THE FACTOR'S OWN POINTS ARE NORMALISED INTO THE COMMON 0..100 SCALE
            // BEFORE THEY ARE AVERAGED.
            //
            // The score is a weighted AVERAGE of the factors' points, so a factor worth
            // 0..100 averaged with one worth 0..5 is not a risk score. The three factors
            // the customer answers are the bank's own dropdowns, and the product ships
            // them on a 1..5 scale; the three the platform observes have always been on
            // 0..100. So each factor's points are scaled by 100 / its own scale before
            // they are averaged, and a factor on the 0..100 scale is unchanged by it.
            //
            // A factor on a scale of 100 divides by 100 and multiplies by 100, which is
            // the arithmetic it did before this normalisation existed — so a score
            // computed under the old rules and a score computed under the new ones are
            // the same number.
            double normalised = points * (100.0 / factor.pointsScale());

            double subtotal = normalised * weight;
            weightedSum += subtotal;

            // THE BREAKDOWN SHOWS THE BANK'S OWN POINTS, NOT THE NORMALISED ONES.
            //
            // The reviewer reads "this answer was worth 3 points, and this factor is
            // worth 30% of the score". If the breakdown showed the normalised 60, the
            // reviewer would be looking at a number the administrator never typed and
            // could not find in the console. So the row shows what the bank set, and the
            // subtotal is the normalised contribution — which is the number that
            // actually went into the score.
            breakdown.add(new RiskBreakdownRow(
                    factor.code(),
                    factor.label(),
                    resolvedLabel,
                    resolvedCode,
                    points,
                    weight,
                    subtotal,
                    missing));
        }

        // THE DENOMINATOR IS THE WEIGHT OF EVERY CONFIGURED FACTOR.
        //
        // A matrix with no factors at all has no weight, and there is nothing to divide
        // by. The score is 0 in that case — not an error, and not NaN. A tenant who has
        // configured no factors has said "I do not score my customers", and the honest
        // answer to "how risky is this customer" under that matrix is 0.
        double score = weightTotal <= 0.0 ? 0.0 : weightedSum / weightTotal;

        // THE SCORE IS CLAMPED TO THE SCALE THE BANDS LIVE ON.
        //
        // Points are bounded and weights are bounded, so the score cannot actually leave
        // 0..100 — but a matrix whose weights do not sum to 1 (a tenant's own arithmetic,
        // or a rounding artefact) could produce a score just outside it, and a score of
        // 100.0000001 would fall into no band at all.
        if (score < 0.0) {
            score = 0.0;
        }
        if (score > 100.0) {
            score = 100.0;
        }

        String grade = gradeFor(score, matrix.thresholds());

        return new RiskEvaluation(score, grade, breakdown, matrix.version(), ENGINE_VERSION);
    }

    /**
     * The grade the score falls into.
     *
     * <p><strong>THE HIGHEST BAND WHOSE FLOOR THE SCORE MEETS WINS.</strong> So a tenant
     * may define extra intermediate bands and they work automatically, without the
     * platform needing to know about them.
     *
     * @param score      the score
     * @param thresholds the bands
     * @return the grade
     * @throws IllegalArgumentException if no band covers the score
     */
    public static String gradeFor(double score, List<RiskThreshold> thresholds) {
        String best = null;
        double bestFloor = Double.NEGATIVE_INFINITY;

        for (RiskThreshold threshold : thresholds) {
            if (score >= threshold.minimumScore()
                    && threshold.minimumScore() > bestFloor) {
                bestFloor = threshold.minimumScore();
                best = threshold.grade();
            }
        }

        if (best == null) {
            throw new IllegalArgumentException(
                    "the risk score " + score + " falls in no configured band. The lowest "
                            + "band's floor must be 0, or some scores are ungradeable.");
        }

        return best;
    }
}
