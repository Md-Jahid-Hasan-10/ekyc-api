package com.ekyc.api.risk;

import java.util.List;
import java.util.Map;

/**
 * THE PLATFORM'S SIX FACTORS — the questions a bank's customers are asked, and which of
 * them are the CUSTOMER'S TO ANSWER FROM A DROPDOWN.
 *
 * <p><strong>THE CATALOGUE IS THE PLATFORM'S, AND THE MATRIX IS THE TENANT'S.</strong> The
 * platform owns the vocabulary — what "a source of funds" is called, what the questions are
 * — because the console, the calculation and the stored snapshot must all speak about the
 * same thing. What the tenant owns is the WEIGHTS, the POINTS, the BANDS and now the
 * OPTIONS: which answers their customers may give, in what order, and what each is worth.
 *
 * <p><strong>THREE FACTORS ARE THE CUSTOMER'S TO ANSWER, AND THREE ARE DERIVED.</strong>
 * {@code PROFESSION}, {@code INCOME} and {@code SOURCE_OF_FUNDS} are questions the customer
 * answers on a form, so their answers are a tenant-managed DROPDOWN — the bank decides
 * which options exist and what each is worth. {@code ACCOUNT_TYPE}, {@code BRANCH} and
 * {@code NID_STATUS} are DERIVED: the account type comes from the account the customer
 * picked, the branch from the branch they chose, and the NID status from whether the
 * identity check passed. Their answers are the platform's own codes, because a customer
 * does not answer them — the platform observes them.
 *
 * <p><strong>THE PLATFORM'S VOCABULARY IS THE DEFAULT SET OF OPTIONS, NOT A CEILING.</strong>
 * A tenant that wants "Freelance Designer" as a profession adds it; the platform's list is
 * what every tenant starts with, not what every tenant is limited to. What the platform
 * still owns is the FACTORS themselves: a tenant may not invent a new question, because the
 * calculation, the breakdown and the console all speak about a closed set of questions.
 *
 * <p><strong>AND THE DERIVED FACTORS' CODES ARE STILL THE PLATFORM'S.</strong> Those
 * factors have no dropdown and no console editor, so their codes are fixed — and a value
 * outside that set is an answer the platform cannot score.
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
     * The scale the three CUSTOMER-ANSWERED factors' options are written on.
     *
     * <p><strong>THE PRODUCT'S SCALE, AND IT IS NOT THE PLATFORM'S.</strong> A bank's
     * administrator picks an option's points from a 1..5 list, because a 1..5 list is
     * comprehensible: "worth 3 out of 5" means something to a person deciding how much
     * risk a profession carries. The derived factors have no administrator and no list,
     * and have always been on 0..100.
     *
     * <p><strong>AND THE CALCULATION NORMALISES BETWEEN THE TWO.</strong> The score is a
     * weighted average of the factors' points, so the two scales have to be reconciled
     * before they are averaged — and the factor's {@code pointsScale} is how the factor
     * says which scale it is on.
     */
    public static final double CUSTOMER_OPTION_SCALE = 5.0;

    /**
     * The scale the DERIVED factors' options are written on.
     *
     * <p><strong>THE PLATFORM'S OWN SCALE, WHICH HAS NOT CHANGED.</strong> These factors
     * were on 0..100 before the customer-answered factors existed, and a score computed
     * then must equal a score computed now.
     */
    public static final double DERIVED_OPTION_SCALE = 100.0;

    /**
     * The platform's factors, in the order the console lists them.
     *
     * @return the factor codes
     */
    public static List<String> factorCodes() {
        return List.of(PROFESSION, INCOME, SOURCE_OF_FUNDS, ACCOUNT_TYPE, BRANCH, NID_STATUS);
    }

    /**
     * The factors whose options the CUSTOMER chooses from a dropdown.
     *
     * <p><strong>THESE THREE, AND ONLY THESE THREE.</strong> They are the questions the
     * customer answers on the CUSTOMER_INFORMATION step. The other three are derived from
     * what the customer did, so offering a dropdown for them would be asking the customer
     * something the platform already knows.
     *
     * @return the factor codes the customer answers
     */
    public static List<String> customerAnsweredFactors() {
        return List.of(PROFESSION, INCOME, SOURCE_OF_FUNDS);
    }

    /**
     * The customer's form field that answers each customer-answered factor.
     *
     * <p><strong>THE MAPPING IS THE PLATFORM'S, AND IT IS FIXED.</strong> The factor is
     * the platform's question; the field is the bank's name for it in their own form. A
     * bank that calls the field {@code occupation} rather than {@code profession} would
     * otherwise have its dropdown silently not apply — and a customer would be asked to
     * type a profession in free text while the bank believes it is offering a list.
     *
     * <p>So the platform names the fields it knows, and a bank that wants a different name
     * for the same question uses the platform's name for the field and writes their own
     * label on it — which is what the label is for.
     */
    private static final Map<String, String> FIELD_BY_FACTOR = Map.of(
            PROFESSION, "profession",
            INCOME, "monthlyIncome",
            SOURCE_OF_FUNDS, "sourceOfFunds");

    /**
     * The factor the customer's form field answers.
     *
     * @param fieldName the field's name
     * @return the factor's code, or null when the field is not one of the platform's
     */
    public static String factorForField(String fieldName) {
        for (Map.Entry<String, String> pair : FIELD_BY_FACTOR.entrySet()) {
            if (pair.getValue().equals(fieldName)) {
                return pair.getKey();
            }
        }
        return null;
    }

    /**
     * The scale one of this factor's options is written on.
     *
     * <p><strong>THE FACTOR SAYS WHICH SCALE IT IS ON, AND THAT IS THE WHO OF IT.</strong>
     * The three customer-answered factors are the bank's dropdowns, on the product's
     * 1..5 scale. The three derived factors are the platform's own, on 0..100.
     *
     * @param factorCode the factor
     * @return the largest one of the factor's options can be worth
     */
    public static double pointsScale(String factorCode) {
        return isCustomerAnswered(factorCode)
                ? CUSTOMER_OPTION_SCALE
                : DERIVED_OPTION_SCALE;
    }

    /**
     * Whether the factor's options are the tenant's to manage.
     *
     * @param factorCode the factor
     * @return true when the customer picks from this factor's options
     */
    public static boolean isCustomerAnswered(String factorCode) {
        return customerAnsweredFactors().contains(factorCode);
    }

    /**
     * The answers a factor accepts, for the factors whose answers the PLATFORM derives.
     *
     * <p><strong>THIS IS A CEILING FOR THE DERIVED FACTORS ONLY.</strong> For
     * {@code ACCOUNT_TYPE}, {@code BRANCH} and {@code NID_STATUS} the codes are the
     * platform's own, and a tenant cannot add to them — the customer's account type comes
     * from the platform's account catalogue, not from a tenant's dropdown.
     *
     * <p>For the three customer-answered factors this returns an EMPTY LIST, and an empty
     * list means "the tenant's own options, which the service reads from the matrix". The
     * caller must not read an empty list as "this factor accepts no answers".
     *
     * @param factorCode the factor
     * @return the fixed answer codes, or an empty list for a tenant-managed factor
     */
    public static List<String> fixedValueCodes(String factorCode) {
        return switch (factorCode) {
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

    /**
     * The platform's DEFAULT options for a customer-answered factor.
     *
     * <p><strong>THESE ARE THE OPTIONS EVERY TENANT STARTS WITH.</strong> They are
     * written by the migration and by {@code RiskMatrixService}, and the tenant's
     * administrator may edit them — rename one, change its points, reorder it, deactivate
     * it, or add one of their own.
     *
     * <p><strong>THE POINTS ARE ON A 1..5 SCALE, WHERE A HIGHER NUMBER MEANS MORE
     * RISK.</strong> This is the product's instruction for the three customer-answered
     * factors. The OTHER three factors keep the 0..100 scale the platform has always
     * used, because they are derived and the platform has never had a scale for them.
     *
     * <p><strong>AND THE WEIGHTS AND BANDS ARE STILL PENDING COMPLIANCE SIGN-OFF.</strong>
     * MASTER.md's open item #8 holds the risk formula's weights and thresholds, and it says
     * they must not be invented silently. The weights that ship are placeholders, and this
     * file says so where the points are defined.
     *
     * @param factorCode the factor
     * @return the default options, each with its code, label and points
     */
    public static List<DefaultOption> defaultOptions(String factorCode) {
        return switch (factorCode) {
            case PROFESSION -> List.of(
                    new DefaultOption("SALARIED_PRIVATE", "Salaried (private)", 1),
                    new DefaultOption("GOVERNMENT_SERVICE", "Government service", 1),
                    new DefaultOption("BUSINESS_OWNER", "Business owner", 3),
                    new DefaultOption("SELF_EMPLOYED_FREELANCER",
                            "Self-employed / Freelancer", 3),
                    new DefaultOption("PROFESSIONAL", "Professional (doctor, engineer, lawyer)", 2),
                    new DefaultOption("STUDENT", "Student", 1),
                    new DefaultOption("HOMEMAKER", "Homemaker", 1),
                    new DefaultOption("FARMER", "Farmer", 2),
                    new DefaultOption("RETIRED", "Retired", 1),
                    new DefaultOption("POLITICIAN_SPO", "Politician / senior public official", 5),
                    new DefaultOption("UNEMPLOYED", "Unemployed", 4),
                    new DefaultOption("OTHER", "Other", 3));
            case INCOME -> List.of(
                    new DefaultOption("BELOW_25K", "Below 25,000", 1),
                    new DefaultOption("BETWEEN_25K_50K", "25,000 to 50,000", 1),
                    new DefaultOption("BETWEEN_50K_100K", "50,001 to 100,000", 2),
                    new DefaultOption("BETWEEN_100K_200K", "100,001 to 200,000", 3),
                    new DefaultOption("ABOVE_200K", "Above 200,000", 4));
            case SOURCE_OF_FUNDS -> List.of(
                    new DefaultOption("SALARY", "Salary", 1),
                    new DefaultOption("BUSINESS_INCOME", "Business income", 3),
                    new DefaultOption("REMITTANCE", "Remittance", 4),
                    new DefaultOption("SAVINGS", "Savings", 1),
                    new DefaultOption("INVESTMENT", "Investment", 2),
                    new DefaultOption("INHERITANCE_OR_GIFT", "Inheritance or gift", 2),
                    new DefaultOption("AGRICULTURE", "Agriculture", 2),
                    new DefaultOption("OTHER", "Other", 3));
            default ->
                    List.of();
        };
    }

    /**
     * ONE OF THE PLATFORM'S DEFAULT OPTIONS — its code, its label and what it is worth.
     *
     * @param code   the option's code
     * @param label  the option's label
     * @param points what the option is worth
     */
    public record DefaultOption(String code, String label, double points) {
    }
}
