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
 *
 * <p><strong>AND AN ANSWER HAS A PLACE IN THE LIST AND A STATE.</strong> The
 * {@code position} is where the bank's administrator put the answer — the order the
 * customer's dropdown shows, and the order the console shows. The {@code active} flag says
 * whether the answer is still offered: an answer that has been used by an application is
 * never deleted, because a case scored under it must still say what it was scored under.
 */
public record RiskFactorValue(
        String code,
        String label,
        double points,
        boolean missing,
        int position,
        boolean active) {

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

    /**
     * Creates an answer that is offered, and sits at the end of its factor's list.
     *
     * <p><strong>THE SHORTER FORM IS FOR THE CALCULATION'S OWN TESTS.</strong> The
     * calculation does not care about an answer's place in a list or whether it is still
     * offered — it looks the answer up by code and reads its points. So a test that
     * exercises the arithmetic does not have to invent a position for every answer.
     *
     * @param code    the answer's code
     * @param label   the answer's label
     * @param points  what the answer is worth, 0..100
     * @param missing whether this answer means "not collected"
     */
    public RiskFactorValue(String code, String label, double points, boolean missing) {
        this(code, label, points, missing, 0, true);
    }
}
