package com.ekyc.api.risk;

/**
 * ONE ANSWER TO A FACTOR, AND WHAT IT IS WORTH.
 *
 * <p><strong>AN ANSWER CARRIES ITS POINTS, NOT A FACTOR AVERAGED.</strong> A bank does not
 * think "the customer is somewhat risky"; it thinks "a remittance source of funds is worth
 * fifty points, and a salary source is worth none". So the points live on the answer.
 *
 * <p><strong>THE MISSING ANSWER IS AN ANSWER, NOT AN ABSENCE.</strong> A tenant can switch
 * a KYC step off, and then the factor has no answer. The platform must still score the
 * case, and it must say so in the breakdown rather than quietly dropping the factor. So
 * there is an answer that means "not collected", and it carries the tenant's configured
 * points for an unanswered question.
 */
public record RiskFactorValue(
        String code,
        String label,
        double points,
        boolean missing) {

    /**
     * Creates an answer.
     *
     * @param code    the answer's code
     * @param label   the answer's label
     * @param points  what the answer is worth, 0..100
     * @param missing whether this answer means "not collected"
     */
    public RiskFactorValue {
        // The points are checked here rather than trusted, because a matrix loaded from
        // the database is data, and data that cannot be scored must not reach the
        // calculation. A negative or absurd point value would produce a score outside the
        // 0..100 range that the threshold table can grade, and the failure would surface
        // as "no band covers this score" — a complaint about the thresholds when the
        // fault is in the matrix.
        if (points < 0 || points > 100) {
            throw new IllegalArgumentException(
                    "a risk factor value is worth between 0 and 100 points, and "
                            + code + " is worth " + points);
        }
    }
}
