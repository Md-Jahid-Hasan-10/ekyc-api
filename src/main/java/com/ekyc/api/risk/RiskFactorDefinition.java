package com.ekyc.api.risk;

import java.util.List;

/**
 * ONE FACTOR OF THE RISK MATRIX — a question the bank asks, and the answers it accepts.
 *
 * <p><strong>THE MATRIX IS DATA, NOT CODE.</strong> A factor's code, its weight, its
 * points and its very existence are all the tenant's to decide, and they all live in the
 * database. This class is the SHAPE of that data, so that the calculation can be written
 * against a type rather than against a table.
 *
 * <p><strong>AND EVERY FACTOR HAS EXACTLY ONE "NOT COLLECTED" ANSWER.</strong> That answer
 * is not one of the bank's options — it is what the platform says when the tenant switched
 * the step off, or the customer never answered. It is kept in the same list as the real
 * answers, because the calculation must treat it as one more answer rather than as a
 * special case, and because the breakdown the reviewer reads has to say "Not collected" in
 * the same column as everything else.
 *
 * <p><strong>AND EVERY FACTOR SAYS WHICH SCALE ITS ANSWERS ARE ON.</strong> The three
 * factors the customer answers are dropdowns the bank owns, and the product ships them on
 * a 1..5 scale; the three the platform observes have always been on 0..100. The
 * calculation is a weighted AVERAGE, so a factor's points only mean something next to
 * another factor's if the two are on the same scale — and {@code pointsScale} is how the
 * factor says which of the two it is on.
 */
public record RiskFactorDefinition(
        String code,
        String label,
        double weight,
        double missingPoints,
        double pointsScale,
        List<RiskFactorValue> values) {

    /**
     * Creates a factor.
     *
     * <p><strong>THE LIST IS COPIED, SO A FACTOR CANNOT BE CHANGED UNDER THE CALCULATION.</strong>
     * The calculation is a pure function and must stay one; a caller that held a reference
     * to a mutable list could change a factor mid-calculation and get two different answers
     * from the same inputs.
     *
     * @param code          the factor's code
     * @param label         the factor's label
     * @param weight        the factor's weight, 0..1
     * @param missingPoints the points an unanswered factor is worth
     * @param values        the answers this factor accepts
     */
    public RiskFactorDefinition {
        values = values == null ? List.of() : List.copyOf(values);
        if (pointsScale <= 0) {
            throw new IllegalArgumentException(
                    "a risk factor's points scale must be a positive number, and " + code
                            + " was given " + pointsScale);
        }
    }

    /**
     * Creates a factor whose answers are on the platform's own 0..100 scale.
     *
     * <p><strong>THE SHORTER FORM IS FOR THE FACTORS THAT HAVE ALWAYS BEEN ON 0..100.</strong>
     * The derived factors — account type, branch, NID status — were on that scale before
     * the customer-answered factors existed, and their scores must not move.
     *
     * @param code          the factor's code
     * @param label         the factor's label
     * @param weight        the factor's weight, 0..1
     * @param missingPoints the points an unanswered factor is worth
     * @param values        the answers this factor accepts
     */
    public RiskFactorDefinition(
            String code,
            String label,
            double weight,
            double missingPoints,
            List<RiskFactorValue> values) {
        this(code, label, weight, missingPoints, 100.0, values);
    }

    /**
     * The answer that stands for "this factor was not answered".
     *
     * @return the missing answer, or null when this factor has none
     */
    public RiskFactorValue missingValue() {
        for (RiskFactorValue value : values) {
            if (value.missing()) {
                return value;
            }
        }
        return null;
    }

    /**
     * The answer with the given code.
     *
     * @param valueCode the answer's code
     * @return the answer, or null when this factor does not accept it
     */
    public RiskFactorValue value(String valueCode) {
        for (RiskFactorValue value : values) {
            if (value.code().equals(valueCode)) {
                return value;
            }
        }
        return null;
    }
}
