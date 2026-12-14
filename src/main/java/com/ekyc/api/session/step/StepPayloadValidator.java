package com.ekyc.api.session.step;

import com.ekyc.api.risk.RiskFactorCatalogue;
import com.ekyc.contracts.domain.StepType;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Validates the payload of the five account-opening steps.
 *
 * <p><strong>WHY THE VALIDATION IS HERE AND NOT IN THE FRONTEND.</strong> The frontend
 * checks what it can — a required box, a date that will not parse — but the frontend is
 * not the platform's boundary. A customer can call the step endpoint with anything at all,
 * and a step that recorded an invalid nomination split, or an account with no currency, or
 * a customer whose age was never checked, would put a bad case in front of a maker. So the
 * rules are enforced on the server, and the server's answer names the FIELD.
 *
 * <p><strong>WHY THE ERRORS ARE FIELD-LEVEL AND NOT ONE GENERIC FAILURE.</strong> A
 * customer who typed an invalid NID number and one who left the income blank are in
 * different situations, and "the submission is invalid" tells them neither what to fix nor
 * where. So every violation names its field, and the response carries them all at once —
 * a customer fixing three fields should not have to submit three times to find the third.
 *
 * <p><strong>AND WHY THE SENSITIVE VALUES ARE NOT IN THE MESSAGE.</strong> A NID number, a
 * phone number, an income and a nominee's particulars are the customer's private data.
 * The message says WHICH field is wrong and what is wrong with it — "the date of birth is
 * not a date" — and never repeats the value. A message that echoed the value would put it
 * into an error log, a monitoring dashboard, and the bank's own error stream.
 *
 * <p><strong>THE FIELDS ARE THE PLATFORM'S, AND THE OPTIONS ARE THE TENANT'S.</strong>
 * The field NAMES here are the platform's contract with the frontend and with the bank.
 * The VALUES a customer may pick — which account types, which currencies, which statement
 * preferences — come from the step's configuration, so a bank can offer a different set
 * without a code change. Where the platform has an opinion that the bank cannot override
 * (the nominee shares must total one hundred), the rule is stated here.
 *
 * <p><strong>AND A STEP WITH NO VALIDATION IS NOT REFUSED.</strong> The steps this class
 * does not know — PHONE_OTP, QUESTIONNAIRE, the stubs — are passed through untouched. A
 * validator that refused every payload it did not recognise would break the steps that
 * work, and a validator that guessed at them would enforce rules that do not exist.
 */
@Component
public class StepPayloadValidator {

    /**
     * The code for a payload that breaks a step's rules.
     */
    public static final String STEP_PAYLOAD_INVALID = "session.step_payload_invalid";

    /**
     * The permitted account types. A bank may offer a different set through the step's
     * configuration; this is the platform's default and the floor.
     */
    private static final Set<String> DEFAULT_ACCOUNT_TYPES =
            Set.of("SAVINGS", "CURRENT", "STUDENT", "FIXED_DEPOSIT", "DPS");

    /**
     * The permitted modes of operation.
     */
    private static final Set<String> MODE_OF_OPERATION = Set.of("SINGLE", "JOINT");

    /**
     * The permitted genders.
     */
    private static final Set<String> GENDERS = Set.of("MALE", "FEMALE", "OTHER");

    /**
     * The largest opening deposit the platform accepts, in the account's currency.
     *
     * <p><strong>A CEILING, NOT A FLOOR.</strong> A deposit above this is refused because
     * the platform's account-opening path cannot open it — the money has to move through a
     * limit the bank sets. A deposit of zero is allowed: a student account may be opened
     * with nothing in it.
     */
    private static final BigDecimal MAXIMUM_INITIAL_DEPOSIT = new BigDecimal("10000000");

    /**
     * The smallest opening deposit.
     */
    private static final BigDecimal MINIMUM_INITIAL_DEPOSIT = BigDecimal.ZERO;

    /**
     * The largest monthly income the platform accepts.
     */
    private static final BigDecimal MAXIMUM_MONTHLY_INCOME = new BigDecimal("100000000");

    /**
     * The age at which a nominee needs a guardian.
     */
    private static final int GUARDIAN_AGE = 18;

    /**
     * Validates a step's payload.
     *
     * @param stepType   which step
     * @param resultJson the payload, as the client sent it
     * @param config     the step's configuration — the tenant's own options
     * @throws com.ekyc.api.session.SessionExceptions.Unprocessable if the payload is invalid
     */
    public void validate(StepType stepType, String resultJson, Map<String, Object> config) {

        Map<String, String> errors = new LinkedHashMap<>();

        switch (stepType) {
            case BRANCH_DETAILS -> validateBranchDetails(resultJson, config, errors);
            case CUSTOMER_INFORMATION -> validateCustomerInformation(resultJson, config, errors);
            case ACCOUNT_TYPE -> validateAccountType(resultJson, config, errors);
            case ACCOUNT_INFORMATION -> validateAccountInformation(resultJson, config, errors);
            case NOMINEE_INFORMATION -> validateNominees(resultJson, errors);
            case SERVICE_ENROLLMENT -> validateServiceEnrollment(resultJson, errors);
            default -> {
                // THE STEPS THIS CLASS DOES NOT KNOW ARE PASSED THROUGH UNTOUCHED.
                return;
            }
        }

        if (!errors.isEmpty()) {
            throw refusal(errors);
        }
    }

    // ---------------------------------------------------------------------
    //  BRANCH_DETAILS
    // ---------------------------------------------------------------------

    /**
     * Validates the branch the customer chose.
     *
     * <p><strong>THE BRANCH MUST BE ONE OF THE TENANT'S OPEN BRANCHES, AND THE LIST IS
     * THE ONE THE CUSTOMER WAS SHOWN.</strong> The step's configuration carries the
     * tenant's open branches — read live, not from the pinned configuration version, so a
     * branch the bank closed today is refused today.
     *
     * <p>This is the rule that makes the branch list MEANINGFUL. Without it, a customer
     * could submit any string and the case would carry it — a case whose branch is a
     * branch that does not exist, or one that stopped taking customers last week. And
     * because the case's branch is what routes it to a maker, a case with an invented
     * branch is a case nobody can be routed to.
     *
     * <p><strong>AND THE THREE KEYS ARE ALL READ, BECAUSE WHICH ONE A PAYLOAD USES IS A
     * PROPERTY OF THE TENANT'S CLIENT AND NOT OF THE PLATFORM.</strong> The branch may
     * arrive under {@code branchId}, {@code branchCode} or {@code branch} — the same three
     * the case's own writer reads.
     *
     * <p><strong>AND A LIST THAT IS NOT THERE MEANS THE CHOICE IS NOT CHECKED.</strong>
     * If the configuration carries no branches — a journey whose branch list could not be
     * read — then the platform has nothing to check the choice against, and refusing
     * every submission would end a customer's journey over a server-side read failure. So
     * the branch is required, and its membership is not checked.
     */
    private void validateBranchDetails(String resultJson, Map<String, Object> config,
            Map<String, String> errors) {

        JsonNode node = readObject(resultJson, errors);
        if (node == null) {
            return;
        }

        String branch = null;
        for (String key : new String[] {"branchId", "branchCode", "branch"}) {
            String value = optionalText(node, key);
            if (value != null) {
                branch = value;
                break;
            }
        }

        if (branch == null) {
            errors.put("branchId", "is required");
            return;
        }

        Set<String> offered = branchCodesFrom(config);

        // NO LIST, NO CHECK.
        //
        // The list is the tenant's open branches, read live. If it could not be read,
        // then there is nothing to check against, and refusing every submission would
        // take down a journey because of a server-side read failure. The branch is still
        // required — the customer did have to choose one.
        if (offered.isEmpty()) {
            return;
        }

        if (!offered.contains(branch)) {
            errors.put("branchId", "is not a branch this bank currently takes applications at");
        }
    }

    /**
     * The branch codes the step's configuration offers.
     *
     * @param config the step's configuration
     * @return the offered codes, or an empty set when there is no list
     */
    private Set<String> branchCodesFrom(Map<String, Object> config) {
        if (config == null) {
            return Set.of();
        }
        Object offered = config.get(com.ekyc.api.client.BranchCatalog.BRANCHES_KEY);
        if (!(offered instanceof List<?> list) || list.isEmpty()) {
            return Set.of();
        }

        Set<String> codes = new LinkedHashSet<>();
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> map) {
                Object id = map.get("id");
                if (id != null) {
                    codes.add(String.valueOf(id));
                }
            } else if (entry != null) {
                codes.add(String.valueOf(entry));
            }
        }
        return codes;
    }

    // ---------------------------------------------------------------------
    //  CUSTOMER_INFORMATION
    // ---------------------------------------------------------------------

    /**
     * Validates the customer's particulars.
     *
     * <p><strong>THE PERMANENT ADDRESS MAY BE LEFT EMPTY WHEN IT IS THE PRESENT
     * ADDRESS.</strong> The customer's own word for that is the "same as present" box, and
     * the platform does not make the customer type the same address twice to say so.
     *
     * <p><strong>AND THE SPOUSE IS OPTIONAL, AND THE EMAIL IS OPTIONAL.</strong> Not every
     * customer is married, and the phone number is the verified contact — the email is
     * there if the customer wants one.
     */
    private void validateCustomerInformation(String resultJson, Map<String, Object> config,
            Map<String, String> errors) {

        JsonNode node = readObject(resultJson, errors);
        if (node == null) {
            return;
        }

        requireText(node, "fullName", 3, 120, errors);
        requireText(node, "fatherName", 3, 120, errors);
        requireText(node, "motherName", 3, 120, errors);
        requireDate(node, "dateOfBirth", errors);

        String gender = optionalText(node, "gender");
        if (gender != null && !GENDERS.contains(gender.toUpperCase())) {
            errors.put("gender", "must be one of MALE, FEMALE or OTHER");
        }

        requireText(node, "profession", 2, 80, errors);
        requireText(node, "sourceOfFunds", 2, 120, errors);
        requireText(node, "presentAddress", 5, 300, errors);

        // THE THREE DROPDOWNS ARE CHECKED AGAINST THE TENANT'S OWN OPTIONS.
        //
        // The customer picks from a list the bank publishes, so the answer must be one of
        // that list's codes. An answer that is not — a code the bank has deactivated, or
        // one the customer invented — would be recorded as an answer the matrix cannot
        // score, and the factor would fall back to "not collected" while the case showed
        // the customer as having answered. So it is refused here, by name.
        //
        // AND WHEN THE LIST IS NOT AVAILABLE, THE FIELD IS NOT CHECKED AT ALL. The list
        // is read live, and a list that could not be read leaves the customer with no
        // dropdown to pick from; refusing their answer then would strand them on a step
        // they cannot complete. The matrix's own scoring treats an unrecognised answer
        // as an unanswered factor, which is the right degradation.
        validateRiskOption(node, "profession", RiskFactorCatalogue.PROFESSION, config, errors);
        validateRiskOption(node, "monthlyIncome", RiskFactorCatalogue.INCOME, config, errors);
        validateRiskOption(node, "sourceOfFunds", RiskFactorCatalogue.SOURCE_OF_FUNDS,
                config, errors);

        // THE INCOME, WHEN THE TENANT HAS NO OPTIONS FOR IT, IS STILL A NUMBER.
        //
        // The income is a DROPDOWN for every tenant whose matrix offers income bands, so
        // the answer is a code — "BETWEEN_25K_50K" — and the amount check below would
        // refuse it as "must be a number" while the customer was choosing from a list the
        // bank itself published. So the amount check applies only where the tenant offers
        // NO income options: there the field is still a number, and a number is what it
        // must be.
        //
        // The check is on the TENANT'S OPTIONS, not on the answer's shape, because a
        // tenant that has published bands must be told the answer is not one of them,
        // and a tenant that has published none must be told the answer is not a number.
        // The two refusals are different and the customer needs the right one.
        if (!hasOfferedOptions(config, RiskFactorCatalogue.INCOME)) {
            requireAmount(node, "monthlyIncome", BigDecimal.ZERO, MAXIMUM_MONTHLY_INCOME, errors);
        } else if (optionalText(node, "monthlyIncome") == null) {
            errors.put("monthlyIncome", "is required");
        }

        // THE PERMANENT ADDRESS, UNLESS IT IS THE PRESENT ONE.
        String sameAsPresent = optionalText(node, "sameAsPresent");
        boolean same = "true".equalsIgnoreCase(sameAsPresent);
        if (!same) {
            requireText(node, "permanentAddress", 5, 300, errors);
        }

        // THE EMAIL IS OPTIONAL, BUT IF IT IS GIVEN IT MUST LOOK LIKE ONE.
        String email = optionalText(node, "email");
        if (email != null && !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            errors.put("email", "must be a valid email address");
        }
    }

    /**
     * Checks that a dropdown answer is one of the tenant's ACTIVE options.
     *
     * <p><strong>THE LIST IS THE TENANT'S, AND IT IS READ FROM THE STEP'S
     * CONFIGURATION.</strong> The same list the renderer showed the customer, injected in
     * one place and read in one place, so an option the customer was offered can never be
     * refused and an option they were never offered can never be accepted.
     *
     * <p><strong>AND THE MESSAGE NAMES THE FIELD AND SAYS WHY, NEVER THE VALUE.</strong>
     * The customer's answer is their private data, and it must not reach an error log.
     *
     * @param node       the submitted payload
     * @param field      the field the answer is in
     * @param factorCode the factor the answer belongs to
     * @param config     the step's configuration
     * @param errors     the errors so far
     */
    private void validateRiskOption(JsonNode node, String field, String factorCode,
            Map<String, Object> config, Map<String, String> errors) {

        String answer = optionalText(node, field);
        if (answer == null) {
            // A missing answer is already reported by the required-text check above.
            return;
        }

        Set<String> offered = offeredOptionCodes(config, factorCode);
        if (offered == null || offered.isEmpty()) {
            // THE LIST IS NOT AVAILABLE, SO THE ANSWER IS NOT CHECKED.
            return;
        }

        if (!offered.contains(answer)) {
            errors.put(field, "must be one of the options the bank offers");
        }
    }

    /**
     * Whether the tenant offers any option for one factor.
     *
     * <p><strong>THIS IS WHAT DECIDES WHAT THE ANSWER LOOKS LIKE.</strong> A factor the
     * tenant has published options for is answered with one of those codes; a factor it
     * has published none for is answered with whatever the field always held. The
     * validator asks this question before it checks the answer's shape, so a dropdown
     * answer is never refused for not being a number.
     *
     * @param config     the step's configuration
     * @param factorCode the factor
     * @return true when the tenant offers at least one option for this factor
     */
    private boolean hasOfferedOptions(Map<String, Object> config, String factorCode) {
        Set<String> offered = offeredOptionCodes(config, factorCode);
        return offered != null && !offered.isEmpty();
    }

    /**
     * The codes the tenant offers for one factor, from the step's configuration.
     *
     * @param config     the step's configuration
     * @param factorCode the factor
     * @return the offered codes, or null when the list is not available
     */
    private Set<String> offeredOptionCodes(Map<String, Object> config, String factorCode) {
        if (config == null || config.isEmpty()) {
            return null;
        }

        Object options = config.get(com.ekyc.api.risk.RiskOptionCatalog.OPTIONS_KEY);
        if (!(options instanceof Map<?, ?> byFactor)) {
            return null;
        }

        Object forFactor = byFactor.get(factorCode);
        if (!(forFactor instanceof List<?> list)) {
            return null;
        }

        Set<String> codes = new LinkedHashSet<>();
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> option) {
                Object id = option.get("id");
                if (id != null) {
                    codes.add(String.valueOf(id));
                }
            }
        }
        return codes;
    }

    // ---------------------------------------------------------------------
    //  ACCOUNT_TYPE
    // ---------------------------------------------------------------------

    /**
     * Validates the account type.
     *
     * <p><strong>THE TENANT'S LIST WINS WHEN IT HAS ONE.</strong> The platform's default
     * is the five types in the PRD, but a bank that offers only two must not have a
     * customer able to pick one of the other three.
     */
    private void validateAccountType(String resultJson, Map<String, Object> config,
            Map<String, String> errors) {

        JsonNode node = readObject(resultJson, errors);
        if (node == null) {
            return;
        }

        String accountType = optionalText(node, "accountType");
        if (accountType == null) {
            errors.put("accountType", "is required");
            return;
        }

        Set<String> allowed = accountTypesFrom(config);
        if (!allowed.contains(accountType)) {
            errors.put("accountType", "must be one of " + String.join(", ", allowed));
        }
    }

    /**
     * The account types the tenant offers.
     *
     * @param config the step's configuration
     * @return the permitted account types
     */
    private Set<String> accountTypesFrom(Map<String, Object> config) {
        if (config != null) {
            Object offered = config.get("accountTypes");
            if (offered instanceof List<?> list && !list.isEmpty()) {
                Set<String> values = new LinkedHashSet<>();
                for (Object entry : list) {
                    if (entry != null) {
                        values.add(String.valueOf(entry).toUpperCase());
                    }
                }
                if (!values.isEmpty()) {
                    return values;
                }
            }
        }
        return DEFAULT_ACCOUNT_TYPES;
    }

    // ---------------------------------------------------------------------
    //  ACCOUNT_INFORMATION
    // ---------------------------------------------------------------------

    /**
     * Validates the account's money side.
     *
     * <p><strong>THE CURRENCY DEFAULTS TO THE BANK'S.</strong> A bank that operates in one
     * currency does not want the customer choosing, and the client offers the default as
     * the selected value — but the server accepts a missing currency and records the
     * default, so a client that does not send it still produces a valid account.
     */
    private void validateAccountInformation(String resultJson, Map<String, Object> config,
            Map<String, String> errors) {

        JsonNode node = readObject(resultJson, errors);
        if (node == null) {
            return;
        }

        String currency = optionalText(node, "currency");
        if (currency == null) {
            // THE MISSING CURRENCY IS NOT AN ERROR — THE ACCOUNT IS OPENED IN THE BANK'S
            // CURRENCY. BUT IT IS NOT A REASON TO STOP LOOKING. An early return here
            // would skip every other field, so a payload with no currency would never
            // have its deposit, its mode or its statement preference checked — and a
            // customer could open an account with an invalid mode of operation simply
            // by leaving the currency out. The default is applied; the step goes on.
        } else if (!currency.matches("^[A-Z]{3}$")) {
            errors.put("currency", "must be a three-letter currency code");
        }

        JsonNode deposit = node.get("initialDeposit");
        if (deposit != null && !deposit.isNull()) {
            BigDecimal amount = asAmount(deposit);
            if (amount == null) {
                errors.put("initialDeposit", "must be a number");
            } else if (amount.compareTo(MINIMUM_INITIAL_DEPOSIT) < 0
                    || amount.compareTo(MAXIMUM_INITIAL_DEPOSIT) > 0) {
                errors.put("initialDeposit", "must be between 0 and 10,000,000");
            }
        }

        String mode = optionalText(node, "modeOfOperation");
        if (mode != null && !MODE_OF_OPERATION.contains(mode.toUpperCase())) {
            errors.put("modeOfOperation", "must be either SINGLE or JOINT");
        }

        // THE STATEMENT PREFERENCE AND THE SMS ALERT ARE NOT ASKED ANY MORE.
        //
        // <p><strong>THEY WERE REMOVED FROM THE STEP, SO THE PLATFORM DOES NOT VALIDATE
        // THEM.</strong> The step does not ask the customer for them, so a submission
        // carrying them is carrying an answer the customer was never asked to give — and
        // validating it would make the platform refuse a payload for a question it no
        // longer poses.
        //
        // <p><strong>AND THE OLD ANSWERS STAY READABLE.</strong> An application answered
        // before the removal still carries both values, and the dashboard still shows
        // them — that is the bank's record of what the customer said then. Nothing is
        // deleted and nothing is rewritten.
    }

    // ---------------------------------------------------------------------
    //  NOMINEE_INFORMATION
    // ---------------------------------------------------------------------

    /**
     * Validates the nominations.
     *
     * <p><strong>THE SHARES MUST TOTAL ONE HUNDRED.</strong> A nomination that accounts
     * for ninety per cent of the balance leaves the bank with a gap it cannot pay out on,
     * and one that accounts for a hundred and ten is not a nomination at all. So the
     * total is checked, and the error names the total rather than the nominees.
     *
     * <p><strong>AND A NOMINEE UNDER EIGHTEEN NEEDS A GUARDIAN.</strong> A minor cannot
     * hold a nomination in their own right, so the guardian's name and their relationship
     * to the nominee are required.
     *
     * <p><strong>AND THE SHARE IS A WHOLE NUMBER OF PERCENT.</strong> Shares are recorded
     * as percentages, and a share of a third of a percent is not a share of anything the
     * bank could pay.
     */
    private void validateNominees(String resultJson, Map<String, String> errors) {

        JsonNode node = readObject(resultJson, errors);
        if (node == null) {
            return;
        }

        JsonNode nominees = node.get("nominees");
        if (nominees == null || nominees.isNull()) {
            errors.put("nominees", "is required");
            return;
        }
        if (!nominees.isArray()) {
            errors.put("nominees", "must be a list of nominees");
            return;
        }
        if (nominees.isEmpty()) {
            errors.put("nominees", "must contain at least one nominee");
            return;
        }

        BigDecimal total = BigDecimal.ZERO;
        boolean totalValid = true;

        for (int index = 0; index < nominees.size(); index++) {
            JsonNode nominee = nominees.get(index);
            String prefix = "nominees[" + index + "]";

            if (!nominee.isObject()) {
                errors.put(prefix, "must be an object");
                totalValid = false;
                continue;
            }

            requireText(nominee, "fullName", 3, 120, errors, prefix);
            requireText(nominee, "relationship", 2, 40, errors, prefix);
            requireText(nominee, "nidOrBirthCertificateNo", 4, 40, errors, prefix);
            requireText(nominee, "address", 5, 300, errors, prefix);

            LocalDate birthDate = dateOf(nominee, "dateOfBirth");
            if (birthDate == null) {
                errors.put(prefix + ".dateOfBirth", "is required and must be a date");
            }

            BigDecimal share = amountOf(nominee, "sharePercentage");
            if (share == null) {
                errors.put(prefix + ".sharePercentage", "is required and must be a number");
                totalValid = false;
            } else if (share.compareTo(BigDecimal.ZERO) < 0
                    || share.compareTo(new BigDecimal("100")) > 0) {
                errors.put(prefix + ".sharePercentage", "must be between 0 and 100");
                totalValid = false;
            } else if (share.stripTrailingZeros().scale() > 0) {
                errors.put(prefix + ".sharePercentage", "must be a whole number of percent");
                totalValid = false;
            } else {
                total = total.add(share);
            }

            // A NOMINEE WHO IS NOT EIGHTEEN NEEDS A GUARDIAN NAMED.
            if (birthDate != null) {
                int age = ageOn(birthDate);
                if (age < GUARDIAN_AGE) {
                    requireText(nominee, "guardianName", 3, 120, errors, prefix);
                    requireText(nominee, "guardianRelationship", 2, 40, errors, prefix);
                }
            }
        }

        if (totalValid && total.compareTo(new BigDecimal("100")) != 0) {
            errors.put("nominees", "the shares must add up to 100 — they add up to "
                    + total.stripTrailingZeros().toPlainString());
        }
    }

    /**
     * The age a person was on their last birthday.
     *
     * @param birthDate their date of birth
     * @return their age in years
     */
    private int ageOn(LocalDate birthDate) {
        LocalDate today = LocalDate.now();
        int age = today.getYear() - birthDate.getYear();
        if (today.getMonthValue() < birthDate.getMonthValue()
                || (today.getMonthValue() == birthDate.getMonthValue()
                        && today.getDayOfMonth() < birthDate.getDayOfMonth())) {
            age = age - 1;
        }
        return age;
    }

    // ---------------------------------------------------------------------
    //  SERVICE_ENROLLMENT
    // ---------------------------------------------------------------------

    /**
     * Validates the service choices.
     *
     * <p><strong>THE STEP ASKS THREE QUESTIONS, AND THIS IS THE WHOLE OF IT.</strong>
     * Internet banking, debit card and cheque — each answered either way. The customer
     * may want internet banking but not a debit card, so each is a boolean rather than a
     * box that may be left empty, and each is REQUIRED: a service left unanswered is a
     * service the platform does not know about.
     *
     * <p><strong>AND THE TERMS ARE NOT ASKED ANY MORE.</strong> The terms box was
     * removed from the step, so the platform does not require it — and it does not
     * REFUSE a payload that carries one either. An application answered before the
     * removal still carries the value, and that is the bank's record of what the
     * customer said then: nothing is deleted and nothing is rewritten.
     *
     * <p><strong>AND THE SAME IS TRUE OF THE REMOVED SERVICES.</strong> Mobile banking,
     * SMS banking and the e-statement are not validated, so an old application carrying
     * them still loads.
     */
    private void validateServiceEnrollment(String resultJson, Map<String, String> errors) {

        JsonNode node = readObject(resultJson, errors);
        if (node == null) {
            return;
        }

        requireBoolean(node, "internetBanking", errors);
        requireBoolean(node, "debitCard", errors);
        requireBoolean(node, "cheque", errors);
    }

    // ---------------------------------------------------------------------
    //  THE FIELD HELPERS
    // ---------------------------------------------------------------------

    /**
     * Reads the payload as a JSON object.
     *
     * @param resultJson the payload, as JSON
     * @param errors     the violations, to add to
     * @return the object, or null if the payload is not one
     */
    private JsonNode readObject(String resultJson, Map<String, String> errors) {
        if (resultJson == null || resultJson.isBlank()) {
            errors.put("result", "is required");
            return null;
        }
        JsonNode node;
        try {
            node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(resultJson);
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            errors.put("result", "could not be read");
            return null;
        }
        if (node == null || node.isMissingNode() || node.isNull() || !node.isObject()) {
            errors.put("result", "must be an object");
            return null;
        }
        return node;
    }

    /**
     * Reads a string field, trimmed.
     *
     * @param node  the object
     * @param field the field's name
     * @return the value, or null
     */
    private String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isValueNode()) {
            return null;
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * Requires a text field, and says what is wrong with it.
     *
     * @param node      the object
     * @param field     the field's name
     * @param minimum   the shortest acceptable value
     * @param maximum   the longest acceptable value
     * @param errors    the violations, to add to
     * @param prefix    the field's path, for a field inside a list
     */
    private void requireText(JsonNode node, String field, int minimum, int maximum,
            Map<String, String> errors, String prefix) {

        String path = prefix == null ? field : prefix + "." + field;

        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isValueNode()) {
            errors.put(path, "is required");
            return;
        }

        String text = value.asText().trim();
        if (text.isEmpty()) {
            errors.put(path, "is required");
            return;
        }
        if (text.length() < minimum) {
            errors.put(path, "must be at least " + minimum + " characters");
            return;
        }
        if (text.length() > maximum) {
            errors.put(path, "must be at most " + maximum + " characters");
        }
    }

    /**
     * Requires a text field, and says what is wrong with it.
     *
     * @param node   the object
     * @param field  the field's name
     * @param minimum the shortest acceptable value
     * @param maximum the longest acceptable value
     * @param errors the violations, to add to
     */
    private void requireText(JsonNode node, String field, int minimum, int maximum,
            Map<String, String> errors) {
        requireText(node, field, minimum, maximum, errors, null);
    }

    /**
     * Requires a date field, and says what is wrong with it.
     *
     * @param node   the object
     * @param field  the field's name
     * @param errors the violations, to add to
     */
    private void requireDate(JsonNode node, String field, Map<String, String> errors) {
        if (dateOf(node, field) == null) {
            errors.put(field, "is required and must be a date in the format YYYY-MM-DD");
        }
    }

    /**
     * Reads a date field.
     *
     * @param node  the object
     * @param field the field's name
     * @return the date, or null if it is absent or unreadable
     */
    private LocalDate dateOf(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || !value.isTextual()) {
            return null;
        }
        try {
            return LocalDate.parse(value.asText().trim());
        } catch (DateTimeParseException malformed) {
            return null;
        }
    }

    /**
     * Requires a numeric field within a range.
     *
     * @param node    the object
     * @param field   the field's name
     * @param minimum the smallest acceptable value
     * @param maximum the largest acceptable value
     * @param errors  the violations, to add to
     */
    private void requireAmount(JsonNode node, String field, BigDecimal minimum,
            BigDecimal maximum, Map<String, String> errors) {

        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            errors.put(field, "is required");
            return;
        }

        BigDecimal amount = asAmount(value);
        if (amount == null) {
            errors.put(field, "must be a number");
            return;
        }
        if (amount.compareTo(minimum) < 0 || amount.compareTo(maximum) > 0) {
            errors.put(field, "must be between " + minimum.toPlainString()
                    + " and " + maximum.toPlainString());
        }
    }

    /**
     * Reads a numeric field.
     *
     * @param node  the object
     * @param field the field's name
     * @return the amount, or null if it is absent or not a number
     */
    private BigDecimal amountOf(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return asAmount(value);
    }

    /**
     * Reads a JSON value as an amount.
     *
     * @param value the value
     * @return the amount, or null
     */
    private BigDecimal asAmount(JsonNode value) {
        if (value.isNumber()) {
            return value.decimalValue();
        }
        if (value.isTextual()) {
            try {
                return new BigDecimal(value.asText().trim());
            } catch (NumberFormatException malformed) {
                return null;
            }
        }
        return null;
    }

    /**
     * Requires a boolean field.
     *
     * @param node   the object
     * @param field  the field's name
     * @param errors the violations, to add to
     */
    private void requireBoolean(JsonNode node, String field, Map<String, String> errors) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            errors.put(field, "is required");
            return;
        }
        if (!value.isBoolean()) {
            errors.put(field, "must be true or false");
        }
    }

    /**
     * Builds the refusal.
     *
     * <p><strong>THE DETAILS CARRY THE FIELDS, AND THE MESSAGE DOES NOT CARRY THE
     * VALUES.</strong> The details are a map of field name to what is wrong with it — the
     * shape a form renders field by field. The message says how many fields are wrong and
     * names them, because a customer who is told "two fields are wrong" and sees which two
     * can fix them, and one who is told a long sentence has to find the fields themselves.
     *
     * @param errors the violations, by field
     * @return the refusal to throw
     */
    private com.ekyc.api.session.SessionExceptions.Unprocessable refusal(
            Map<String, String> errors) {

        List<String> fields = new ArrayList<>(errors.keySet());

        String message;
        if (fields.size() == 1) {
            message = "One field is not valid: " + fields.get(0) + " — "
                    + errors.get(fields.get(0)) + ".";
        } else {
            message = fields.size() + " fields are not valid: "
                    + String.join(", ", fields) + ".";
        }

        Map<String, Object> details = new LinkedHashMap<>();
        details.put("fields", Map.copyOf(errors));
        details.put("invalidFields", fields);

        return new com.ekyc.api.session.SessionExceptions.Unprocessable(
                STEP_PAYLOAD_INVALID, message, details);
    }
}
