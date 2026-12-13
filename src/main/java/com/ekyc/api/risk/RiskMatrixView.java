package com.ekyc.api.risk;

import java.util.List;

/**
 * THE TENANT'S RISK MATRIX, AS THE CONSOLE SEES IT.
 *
 * <p><strong>THIS IS THE WHOLE MATRIX, AND IT IS THE TENANT'S OWN.</strong> A tenant
 * administrator reads their own matrix and nothing else — there is no route that reads
 * another bank's matrix, and there is no field in any request that names one.
 *
 * <p><strong>AND THE VERSION IS PART OF THE VIEW, BECAUSE THE VERSION IS WHAT MAKES A
 * SCORE EXPLAINABLE.</strong> A reviewer looking at a case sees which version of the
 * matrix produced its score; a tenant administrator looking at their matrix sees which
 * version they are about to change.
 */
public record RiskMatrixView(
        int version,
        String engineVersion,
        List<FactorView> factors,
        List<ThresholdView> thresholds) {

    /**
     * Creates a view.
     *
     * @param version       the matrix version
     * @param engineVersion the engine that scores with it
     * @param factors       the factors
     * @param thresholds    the bands
     */
    public RiskMatrixView {
        factors = factors == null ? List.of() : List.copyOf(factors);
        thresholds = thresholds == null ? List.of() : List.copyOf(thresholds);
    }

    /**
     * ONE FACTOR IN THE VIEW.
     *
     * @param code          the factor's code
     * @param label         the factor's label
     * @param weight        how much the factor counts
     * @param missingPoints what an unanswered factor is worth
     * @param values        the answers it accepts
     */
    public record FactorView(
            String code,
            String label,
            double weight,
            double missingPoints,
            List<ValueView> values) {

        /**
         * Creates a factor view.
         *
         * @param code          the factor's code
         * @param label         the factor's label
         * @param weight        the weight
         * @param missingPoints the missing points
         * @param values        the values
         */
        public FactorView {
            values = values == null ? List.of() : List.copyOf(values);
        }
    }

    /**
     * ONE ANSWER IN THE VIEW.
     *
     * <p><strong>THE POSITION AND THE ACTIVE FLAG ARE PART OF THE VIEW BECAUSE THE
     * CONSOLE EDITS THEM.</strong> The administrator reorders an answer and deactivates
     * one, and the view is what they read to do it. A view that carried only the label
     * and the points would make the console's own state unreadable.
     *
     * @param code     the answer's code
     * @param label    the answer's label
     * @param points   what the answer is worth
     * @param missing  whether this answer means "not collected"
     * @param position where the answer sits in the list
     * @param active   whether the answer is still offered
     */
    public record ValueView(
            String code,
            String label,
            double points,
            boolean missing,
            int position,
            boolean active) {
    }

    /**
     * ONE BAND IN THE VIEW.
     *
     * @param band         the band's name
     * @param grade        the grade the band awards
     * @param minimumScore the lowest score in the band
     */
    public record ThresholdView(
            String band,
            String grade,
            double minimumScore) {
    }
}
