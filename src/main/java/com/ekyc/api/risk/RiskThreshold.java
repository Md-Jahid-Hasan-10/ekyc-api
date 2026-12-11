package com.ekyc.api.risk;

/**
 * ONE BAND OF THE MATRIX — the lowest score that falls into it, and the grade it awards.
 *
 * <p><strong>THE FLOOR IS INCLUSIVE.</strong> A score of exactly 70 with a HIGH floor of
 * 70 is HIGH. A floor that was exclusive would make the boundary score belong to no band
 * at all, and the platform would have to invent a rule for it.
 */
public record RiskThreshold(
        String band,
        String grade,
        double minimumScore) {

    /**
     * Creates a band.
     *
     * @param band         the band's name
     * @param grade        the grade the band awards
     * @param minimumScore the lowest score in the band
     */
    public RiskThreshold {
        if (minimumScore < 0 || minimumScore > 100) {
            throw new IllegalArgumentException(
                    "a risk band runs from 0 to 100, and " + band + " starts at "
                            + minimumScore);
        }
    }
}
