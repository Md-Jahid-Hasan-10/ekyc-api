package com.ekyc.api.risk;

import java.util.List;

/**
 * ONE VERSION OF A TENANT'S RISK MATRIX — the factors, their weights, their answers, and
 * the bands.
 *
 * <p><strong>THE MATRIX IS A VALUE, AND THE CALCULATION TAKES IT AS AN ARGUMENT.</strong>
 * That is what makes the calculation a pure function: same inputs, same matrix, same
 * score, always. It is also what makes "an old case keeps its old score" true — the case
 * holds a reference to the version it was scored under, and a later edit produces a
 * different version rather than a different reading of the same one.
 */
public record RiskMatrix(
        int version,
        String engineVersion,
        List<RiskFactorDefinition> factors,
        List<RiskThreshold> thresholds) {

    /**
     * Creates a matrix.
     *
     * @param version       the matrix version
     * @param engineVersion the engine that scores with it
     * @param factors       the factors
     * @param thresholds    the bands
     */
    public RiskMatrix {
        factors = factors == null ? List.of() : List.copyOf(factors);
        thresholds = thresholds == null ? List.of() : List.copyOf(thresholds);
    }

    /**
     * The factor with the given code.
     *
     * @param factorCode the factor's code
     * @return the factor, or null when this matrix has no such factor
     */
    public RiskFactorDefinition factor(String factorCode) {
        for (RiskFactorDefinition factor : factors) {
            if (factor.code().equals(factorCode)) {
                return factor;
            }
        }
        return null;
    }
}
