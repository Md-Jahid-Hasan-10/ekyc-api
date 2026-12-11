package com.ekyc.api.risk;

import java.util.List;

/**
 * THE PLATFORM'S SIX FACTORS — the questions a bank's customers are asked, and the
 * vocabulary each answer is drawn from.
 *
 * <p><strong>THE CATALOGUE IS THE PLATFORM'S, AND THE MATRIX IS THE TENANT'S.</strong> The
 * platform owns the vocabulary — what "a source of funds" is called, what the answers to it
 * are — because the console, the calculation and the stored snapshot must all speak about
 * the same thing. What the tenant owns is the WEIGHTS, the POINTS and the BANDS: which of
 * these questions matter to this bank, and how much.
 *
 * <p><strong>THE CATALOGUE IS ALSO WHAT MAKES "EVERY POSSIBLE VALUE HAS POINTS" CHECKABLE.</strong>
 * A tenant may not invent an answer the platform does not offer — an answer the
 * calculation cannot recognise is an answer that would be scored as "not collected", which
 * is a silent loss of the bank's own configuration. So the catalogue is the closed set of
 * legitimate answers, and the console offers exactly these.
 *
 * <p><strong>THE CODES ARE THE PLATFORM'S OWN VOCABULARY.</strong> They are the same
 * codes the customer's answers are matched against, so "a student" is a student in the
 * console, in the calculation and in the snapshot, without a translation table that the
 * two sides could drift apart on.
 */
public final class RiskFactorCatalogue {

    /** The customer's occupation. */
    public static final String PROFESSION = "PROFESSION";

    /** The customer's monthly income. */
    public static final String INCOME = "INCOME";

    /** Where the money in the account comes from. */
    public static final String SOURCE_OF_FUNDS = "SOURCE_OF_FUNDS";

    /** The kind of account being opened. */
    public static final String ACCOUNT_TYPE = "ACCOUNT_TYPE";

    /** The branch the account is opened at. */
    public static final String BRANCH = "BRANCH";

    /** Whether the customer's national ID was verified. */
    public static final String NID_STATUS = "NID_STATUS";

    /**
     * The answer meaning "the identity check was bypassed, so it was never verified".
     *
     * <p><strong>THIS IS NOT THE SAME AS "NOT COLLECTED", AND THE DISTINCTION IS THE
     * POINT.</strong> A bypassed NID means the bank chose to skip the identity check — the
     * customer may have answered everything else, and the platform knows a check that
     * should have happened did not. That is a fact about the customer's risk, and it
     * scores as such. A missing NID means the tenant switched the step off and the
     * question was never asked of anybody.
     */
    public static final String NID_NOT_VERIFIED = "NOT_VERIFIED";

    private RiskFactorCatalogue() {
        // The class holds no state. It is a namespace.
    }

    /**
     * The platform's factors, in the order the console lists them.
     *
     * @return the factor codes
     */
    public static List<String> factorCodes() {
        return List.of(PROFESSION, INCOME, SOURCE_OF_FUNDS, ACCOUNT_TYPE, BRANCH, NID_STATUS);
    }

    /**
     * The answers a factor accepts.
     *
     * @param factorCode the factor
     * @return the answer codes, or an empty list for a factor the platform does not offer
     */
    public static List<String> valueCodes(String factorCode) {
        return switch (factorCode) {
            case PROFESSION ->
                List.of("SALARIED", "BUSINESS", "STUDENT", "RETIRED", "OTHER");
            case INCOME ->
                List.of("BELOW_10K", "BETWEEN_10K_50K", "BETWEEN_50K_200K", "ABOVE_200K");
            case SOURCE_OF_FUNDS ->
                List.of("SALARY", "BUSINESS", "REMITTANCE", "INHERITANCE",
                        "SELF_EMPLOYED", "OTHER");
            case ACCOUNT_TYPE ->
                List.of("SAVINGS", "CURRENT", "STUDENT", "FIXED", "DPS", "OTHER");
            case BRANCH ->
                List.of("MAIN", "SUB", "REMOTE");
            case NID_STATUS ->
                List.of("VERIFIED", NID_NOT_VERIFIED);
            default ->
                List.of();
        };
    }
}
