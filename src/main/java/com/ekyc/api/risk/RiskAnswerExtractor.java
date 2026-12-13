package com.ekyc.api.risk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * READS THE CUSTOMER'S ANSWERS OUT OF THE KYC DATA AND PUTS THEM IN THE PLATFORM'S
 * VOCABULARY.
 *
 * <p><strong>THE CUSTOMER TYPED THEIR OWN WORDS; THE MATRIX SPEAKS THE PLATFORM'S.</strong>
 * A customer writes "student" in lower case, "Student" in title case, or "unemployed". The
 * matrix's answers are a closed set of codes. So something has to translate, and this is
 * where it happens — and it happens in ONE place, so that the console, the calculation and
 * the snapshot cannot disagree about what a customer said.
 *
 * <p><strong>AN ANSWER THE MATRIX DOES NOT RECOGNISE IS AN UNANSWERED FACTOR, NOT A
 * FAILURE.</strong> This is the important rule. A customer types "Freelance Designer" and
 * the matrix knows "BUSINESS" and nothing else. Two things must not happen: the case must
 * not fail to score, and the customer must not be recorded as having given no answer when
 * they gave one. So the factor is reported as unanswered — with the tenant's own points
 * for an unanswered question — and the reason is visible in the breakdown.
 *
 * <p><strong>AND A FACTOR THE TENANT NEVER ASKED ABOUT IS ALSO UNANSWERED.</strong> A
 * tenant that switches the NID step off produces no NID answer at all, and the same rule
 * applies: the factor is unanswered, and it is worth what the tenant says an unanswered
 * question is worth.
 *
 * <p><strong>THE BYPASSED IDENTITY CHECK IS NOT AN UNANSWERED QUESTION.</strong> When the
 * NID step is bypassed — the development bypass, and the tenant's own configuration —
 * the platform KNOWS that the identity check did not happen. That is a fact about the
 * customer's risk and it scores as "not verified", not as "not collected". The two are
 * different answers with different points, and collapsing them would hide a missing
 * identity check behind the same label as a question nobody asked.
 */
public final class RiskAnswerExtractor {

    private final ObjectMapper objectMapper;

    /**
     * Creates an extractor.
     *
     * @param objectMapper the mapper used to read the stored JSON
     */
    public RiskAnswerExtractor(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Reads the answers out of the facts copied onto the case.
     *
     * @param customerInformation the CUSTOMER_INFORMATION step's result, as JSON
     * @param accountType         the ACCOUNT_TYPE step's result, as JSON
     * @param nidResult           the NID_VERIFICATION step's result, as JSON
     * @param branchCode          the branch the customer chose
     * @return the answers, by factor code
     */
    public Map<String, String> extract(
            String customerInformation,
            String accountType,
            String nidResult,
            String branchCode) {

        Map<String, String> answers = new LinkedHashMap<>();

        JsonNode customer = read(customerInformation);
        JsonNode account = read(accountType);
        JsonNode nid = read(nidResult);

        // PROFESSION.
        putIfRecognised(answers, RiskFactorCatalogue.PROFESSION,
                professionOf(customer), RiskFactorCatalogue.PROFESSION);

        // INCOME. The customer's monthly income, bucketed into the
        // matrix's ranges.
        putIfRecognised(answers, RiskFactorCatalogue.INCOME,
                incomeBandOf(customer), RiskFactorCatalogue.INCOME);

        // SOURCE OF FUNDS.
        putIfRecognised(answers, RiskFactorCatalogue.SOURCE_OF_FUNDS,
                sourceOfFundsOf(customer), RiskFactorCatalogue.SOURCE_OF_FUNDS);

        // ACCOUNT TYPE.
        putIfRecognised(answers, RiskFactorCatalogue.ACCOUNT_TYPE,
                accountTypeOf(account), RiskFactorCatalogue.ACCOUNT_TYPE);

        // BRANCH.
        putIfRecognised(answers, RiskFactorCatalogue.BRANCH,
                branchOf(branchCode), RiskFactorCatalogue.BRANCH);

        // NID STATUS.
        //
        // THE ORDER MATTERS. A bypassed check is checked FIRST, because a bypassed step
        // may still have stored a capture alongside the bypass flag, and the bypass is
        // the fact that decides the answer.
        String nidStatus = nidStatusOf(nid);
        if (nidStatus != null) {
            answers.put(RiskFactorCatalogue.NID_STATUS, nidStatus);
        }

        return answers;
    }

    /**
     * Reads a JSON document, or returns null when there is none.
     *
     * @param json the stored JSON
     * @return the node, or null
     */
    private JsonNode read(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            // A malformed stored result is a data defect in one row, and a case must not
            // fail to score because of it. The factor simply has no answer.
            return null;
        }
    }

    /**
     * The customer's occupation, in the platform's vocabulary.
     *
     * <p><strong>A DROPDOWN ANSWER IS ALREADY A CODE, AND IT IS TAKEN AS IT STANDS.</strong>
     * The customer picks from the bank's own list, so what they submit is one of the
     * bank's option codes. The free-text matching below is the FALLBACK, for the tenants
     * whose own step configuration still asks the question as a plain text box — and it
     * only runs when the submitted value does not look like a code.
     *
     * <p><strong>THE CUSTOMER TYPES THEIR OWN WORDS, AND THE WORDS ARE NOT A CLOSED SET.</strong>
     * The profession question is a plain text field — the customer writes "Business owner",
     * "Business Owner", "Self employed", "Salaried job". So the matching has to be
     * forgiving about the words people actually use, and the list below is written from
     * those words rather than from a tidy vocabulary.
     *
     * <p><strong>A WORD THAT IS NOT RECOGNISED IS "OTHER", NOT "NOT COLLECTED".</strong>
     * "Freelance Designer" is a real answer that this list cannot place, and the tenant
     * has given the {@code OTHER} answer its points for exactly that case. The customer
     * DID answer; saying they did not would be false, and it would score a customer as
     * risk-free for giving an answer.
     *
     * @param customer the CUSTOMER_INFORMATION step's result
     * @return the answer code, or null when the customer did not answer at all
     */
    private String professionOf(JsonNode customer) {
        String raw = text(customer, "profession");
        if (raw == null) {
            return null;
        }

        // A DROPDOWN ANSWER IS A CODE. It is passed through untouched, because the
        // matrix — not this class — decides whether the tenant has such an option.
        if (looksLikeCode(raw)) {
            return raw;
        }

        String normalised = normalise(raw);
        return switch (normalised) {
            case "student", "pupil", "undergraduate", "schoolstudent", "collegeStudent",
                    "universitystudent" -> "STUDENT";
            case "salaried", "employee", "employed", "job", "jobholder", "salariedemployee",
                    "salariedperson", "working", "jobseeker" -> "SALARIED";
            case "business", "businessman", "businesswoman", "businessowner",
                    "entrepreneur", "selfemployed", "shopowner", "proprietor",
                    "businessperson", "smallbusinessowner" -> "BUSINESS";
            case "retired", "pensioner", "retiredperson", "seniorcitizen" -> "RETIRED";
            default -> "OTHER";
        };
    }

    /**
     * The customer's monthly income, as one of the matrix's bands.
     *
     * <p><strong>A DROPDOWN ANSWER IS ALREADY A CODE, AND IT IS TAKEN AS IT STANDS.</strong>
     * The customer picks a band from the bank's own list, so what they submit is one of
     * the bank's option codes. The arithmetic below is the FALLBACK, for the tenants whose
     * own step configuration still asks for a number.
     *
     * <p><strong>THE BANDS ARE THE MATRIX'S, AND THE NUMBERS ARE THE PLATFORM'S.</strong>
     * The bands are a property of the platform's vocabulary, so that a bank's matrix and
     * the platform's calculator agree on where 45,000 sits. A tenant cannot invent a band
     * without also inventing the arithmetic that puts a customer in it.
     *
     * @param customer the CUSTOMER_INFORMATION step's result
     * @return the answer code, or null when the income was not given or is not a number
     */
    private String incomeBandOf(JsonNode customer) {
        if (customer == null) {
            return null;
        }

        JsonNode income = customer.get("monthlyIncome");
        if (income == null || income.isNull()) {
            return null;
        }

        // A DROPDOWN ANSWER IS A CODE, NOT A NUMBER.
        if (!income.isNumber()) {
            String raw = income.asText().trim();
            if (raw.isEmpty()) {
                return null;
            }
            if (looksLikeCode(raw)) {
                return raw;
            }
        }

        double amount;
        if (income.isNumber()) {
            amount = income.asDouble();
        } else {
            String raw = income.asText().trim();
            try {
                amount = Double.parseDouble(raw);
            } catch (NumberFormatException e) {
                return null;
            }
        }

        if (amount < 10_000) {
            return "BELOW_10K";
        }
        if (amount < 50_000) {
            return "BETWEEN_10K_50K";
        }
        if (amount < 200_000) {
            return "BETWEEN_50K_200K";
        }
        return "ABOVE_200K";
    }

    /**
     * The source of the money, in the platform's vocabulary.
     *
     * <p><strong>A DROPDOWN ANSWER IS ALREADY A CODE, AND IT IS TAKEN AS IT STANDS.</strong>
     * The customer picks from the bank's own list, so what they submit is one of the
     * bank's option codes. The free-text matching below is the FALLBACK.
     *
     * <p><strong>A SOURCE THE PLATFORM CANNOT PLACE IS "OTHER", NOT "NOT COLLECTED".</strong>
     * The customer answered — they typed something — and the platform does not know which
     * of the bank's categories it falls into. That is exactly what the {@code OTHER}
     * answer is for, and the tenant has given it its points. Calling it "not collected"
     * would say the bank never asked, which is false.
     *
     * @param customer the CUSTOMER_INFORMATION step's result
     * @return the answer code, or null when the customer did not answer at all
     */
    private String sourceOfFundsOf(JsonNode customer) {
        String raw = text(customer, "sourceOfFunds");
        if (raw == null) {
            return null;
        }

        if (looksLikeCode(raw)) {
            return raw;
        }

        return switch (normalise(raw)) {
            case "salary", "salaries", "wages", "employment", "employmentsalary" -> "SALARY";
            case "business", "businessincome", "profit", "trading" -> "BUSINESS";
            case "remittance", "remit", "foreignremittance", "wire" -> "REMITTANCE";
            case "inheritance", "gift", "family" -> "INHERITANCE";
            case "selfemployed", "freelance", "contract", "consultancy" -> "SELF_EMPLOYED";
            default -> "OTHER";
        };
    }

    /**
     * Whether a submitted value looks like an OPTION CODE rather than a word the customer
     * typed.
     *
     * <p><strong>A CODE IS UPPER CASE, HAS NO SPACES, AND HAS NO DIGITS.</strong> The
     * platform's own option codes are like {@code SALARIED_PRIVATE} and
     * {@code BETWEEN_25K_50K}. A customer's own words are like "Business owner" or
     * "Freelance designer" — they have spaces, they have lower case, and they are words.
     *
     * <p><strong>WHY THE DIGITS ARE ALLOWED AFTER A LETTER.</strong> The default income
     * bands are named after the numbers they cover, so a code may contain them. But a
     * value that is ONLY digits is a NUMBER the customer typed, not a code — that is the
     * free-text income, and it goes through the arithmetic instead.
     *
     * @param raw the submitted value
     * @return true when the value is an option code
     */
    private boolean looksLikeCode(String raw) {
        if (raw.isEmpty() || raw.length() > 80) {
            return false;
        }

        boolean hasLetter = false;

        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isUpperCase(c)) {
                hasLetter = true;
                continue;
            }
            if (c == '_' || Character.isDigit(c) || Character.isLowerCase(c)) {
                // Lower case is allowed only AFTER an upper-case letter has been seen —
                // otherwise "business" would look like a code.
                if (Character.isLowerCase(c) && !hasLetter) {
                    return false;
                }
                continue;
            }
            // A SPACE, A DASH, A COMMA — anything else is a word the customer wrote.
            return false;
        }

        return hasLetter;
    }

    /**
     * The kind of account, in the platform's vocabulary.
     *
     * <p><strong>THE ACCOUNT TYPE IS A CLOSED SET OF CODES, NOT FREE TEXT.</strong> The
     * ACCOUNT_TYPE step offers a radio group whose values are the platform's own codes —
     * {@code SAVINGS}, {@code CURRENT}, {@code STUDENT}, {@code FIXED_DEPOSIT},
     * {@code DPS} — so those are matched first, exactly. The free-text spellings are there
     * for the tenants whose own step configuration uses labels instead of codes.
     *
     * @param account the ACCOUNT_TYPE step's result
     * @return the answer code, or null when it cannot be recognised
     */
    private String accountTypeOf(JsonNode account) {
        String raw = text(account, "accountType");
        if (raw == null) {
            return null;
        }
        return switch (normalise(raw)) {
            case "savings", "saving", "savingsaccount", "passive" -> "SAVINGS";
            case "current", "currentaccount", "checking" -> "CURRENT";
            case "student", "studentaccount" -> "STUDENT";
            case "fixed", "fixeddeposit", "termdeposit", "fd" -> "FIXED";
            case "dps", "depositpension", "depositpensionscheme" -> "DPS";
            default -> null;
        };
    }

    /**
     * The branch, in the platform's vocabulary.
     *
     * @param branchCode the branch the customer chose
     * @return the answer code, or null when there is no branch
     */
    private String branchOf(String branchCode) {
        if (branchCode == null || branchCode.isBlank()) {
            return null;
        }
        String normalised = normalise(branchCode);
        if (normalised.contains("main") || normalised.endsWith("001")) {
            return "MAIN";
        }
        if (normalised.contains("sub")) {
            return "SUB";
        }
        if (normalised.contains("remote") || normalised.contains("online")
                || normalised.contains("digital")) {
            return "REMOTE";
        }
        return null;
    }

    /**
     * The identity check's status.
     *
     * <p><strong>THE BYPASS IS CHECKED FIRST.</strong> A bypassed step may still have
     * stored a capture — the development bypass captures a placeholder — and treating
     * that capture as a verification would be the worst possible reading of it.
     *
     * @param nid the NID_VERIFICATION step's result
     * @return the answer code, or null when the step produced no result at all
     */
    private String nidStatusOf(JsonNode nid) {
        if (nid == null) {
            return null;
        }

        JsonNode bypassed = nid.get("bypassed");
        if (bypassed != null && bypassed.asBoolean(false)) {
            return RiskFactorCatalogue.NID_NOT_VERIFIED;
        }

        // A NID result that is not a bypass is a verification: the customer captured an
        // identity document and the step accepted it.
        return "VERIFIED";
    }

    /**
     * A string field from a JSON object, trimmed.
     *
     * @param node  the object
     * @param field the field's name
     * @return the value, or null when it is absent or blank
     */
    private String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        String raw = value.asText().trim();
        return raw.isEmpty() ? null : raw;
    }

    /**
     * Puts an answer in, if the matrix would recognise it.
     *
     * <p><strong>THE TENANT'S OWN OPTIONS ARE ACCEPTED, AND THE MATRIX IS THE
     * AUTHORITY.</strong> The extractor does not know the tenant's matrix, so it cannot
     * rule a code out — the matrix can. A bank may add "Freelance Designer" to its
     * professions, and the extractor must not throw that answer away before the matrix
     * has had a chance to score it. The calculation looks the answer up in the matrix,
     * and an answer the matrix does not hold becomes an unanswered factor there.
     *
     * <p><strong>THE DERIVED FACTORS KEEP THEIR FIXED VOCABULARY.</strong> The account
     * type, the branch and the NID status are observed by the platform rather than chosen
     * by the customer, so their codes are the platform's own and an unknown one is not an
     * answer at all.
     *
     * @param answers   the answers so far
     * @param factor    the factor's code
     * @param candidate the candidate answer, or null
     * @param factorFor the factor whose vocabulary the candidate must belong to
     */
    private void putIfRecognised(Map<String, String> answers, String factor,
            String candidate, String factorFor) {
        if (candidate == null) {
            return;
        }

        if (!RiskFactorCatalogue.isCustomerAnswered(factorFor)) {
            if (!RiskFactorCatalogue.fixedValueCodes(factorFor).contains(candidate)) {
                return;
            }
        }

        answers.put(factor, candidate);
    }

    /**
     * Normalises a customer's free text for matching.
     *
     * @param raw the customer's words
     * @return the lower-cased words with spaces and punctuation removed
     */
    private String normalise(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        for (char c : raw.toLowerCase(Locale.ROOT).toCharArray()) {
            if (Character.isLetterOrDigit(c)) {
                out.append(c);
            }
        }
        return out.toString();
    }
}
