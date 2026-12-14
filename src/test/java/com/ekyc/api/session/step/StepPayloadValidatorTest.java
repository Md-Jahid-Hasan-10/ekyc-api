package com.ekyc.api.session.step;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.session.SessionExceptions.Unprocessable;
import com.ekyc.contracts.domain.StepType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * The five account-opening steps' validation.
 *
 * <p><strong>THE PROPERTIES THAT MATTER ARE ABOUT WHAT THE SERVER ACCEPTS AND WHAT IT
 * SAYS.</strong> A step that accepts a nomination split that does not total one hundred
 * would put a bad case in front of a maker. A step that refuses a valid account would
 * strand a customer. And a refusal that does not name the FIELD leaves the customer
 * guessing, which is the failure mode that turns a two-minute form into a support ticket.
 *
 * <ol>
 *   <li><strong>EVERY RULE HAS A CASE THAT PROVES IT IS ENFORCED.</strong> The tests
 *       below are written as pairs — a payload that must be accepted and the near-miss
 *       that must be refused — because a rule that has only an accepting test can be
 *       deleted and the suite stays green.</li>
 *   <li><strong>THE REFUSAL NAMES THE FIELD.</strong> The details carry a map of field
 *       name to what is wrong with it, and the test asserts on the FIELD NAME, not on
 *       the prose — the prose can change and the field is the contract.</li>
 *   <li><strong>THE REFUSAL DOES NOT REPEAT THE VALUE.</strong> A NID number or an
 *       income is the customer's private data, and an error message that echoed it would
 *       put it into a log and a monitoring dashboard. The test asserts that the
 *       sensitive value is NOT in the message.</li>
 * </ol>
 */
class StepPayloadValidatorTest {

    /**
     * The validator under test.
     */
    private final StepPayloadValidator validator = new StepPayloadValidator();

    // ---------------------------------------------------------------------
    //  THE HELPERS
    // ---------------------------------------------------------------------

    /**
     * Validates a payload and returns the field errors it produced.
     *
     * @param stepType which step
     * @param json     the payload
     * @param config   the step's configuration
     * @return the field errors
     */
    private Map<String, String> errorsFor(StepType stepType, String json,
            Map<String, Object> config) {
        try {
            validator.validate(stepType, json, config);
        } catch (Unprocessable refusal) {
            Object fields = refusal.getDetails().get("fields");
            assertThat(fields).asInstanceOf(
                    org.assertj.core.api.InstanceOfAssertFactories.MAP)
                    .isNotEmpty();
            @SuppressWarnings("unchecked")
            Map<String, String> typed = (Map<String, String>) fields;
            return typed;
        }
        throw new AssertionError("The payload was accepted, but this test expected a refusal.");
    }

    /**
     * A payload that must be accepted.
     *
     * @param stepType which step
     * @param json     the payload
     */
    private void assertAccepted(StepType stepType, String json) {
        assertThatCode(() -> validator.validate(stepType, json, Map.of()))
                .doesNotThrowAnyException();
    }

    /**
     * A payload that must be refused, naming the field.
     *
     * @param stepType which step
     * @param json     the payload
     * @param field    the field the refusal must name
     */
    private void assertRefused(StepType stepType, String json, String field) {
        Map<String, String> errors = errorsFor(stepType, json, Map.of());
        assertThat(errors).containsKey(field);
    }

    /**
     * A complete, valid customer-information payload.
     *
     * @return the JSON
     */
    private static String validCustomerInformation() {
        return """
                {
                  "fullName": "Ayesha Rahman",
                  "fatherName": "Karim",
                  "motherName": "Nasima",
                  "dateOfBirth": "1994-03-17",
                  "gender": "FEMALE",
                  "profession": "Teacher",
                  "monthlyIncome": 45000,
                  "sourceOfFunds": "Salary",
                  "presentAddress": "Dhaka",
                  "permanentAddress": "Dhaka"
                }
                """;
    }

    /**
     * A complete, valid nomination list.
     *
     * @param json the nominee objects, without the enclosing array
     * @return the JSON
     */
    private static String nominees(String json) {
        return "{\"nominees\": [" + json + "]}";
    }

    /**
     * A complete, valid nomination.
     *
     * @param share the share percentage
     * @return the JSON
     */
    private static String validNominee(String share) {
        return """
                {
                  "fullName": "Karim Rahman",
                  "relationship": "Father",
                  "dateOfBirth": "1960-01-01",
                  "nidOrBirthCertificateNo": "1234567891",
                  "address": "Dhaka",
                  "sharePercentage": %s
                }
                """.formatted(share);
    }

    // ---------------------------------------------------------------------
    //  CUSTOMER_INFORMATION
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the customer's particulars")
    class CustomerInformation {

        @Test
        @DisplayName("accepts a complete set of particulars")
        void acceptsACompleteSet() {
            assertAccepted(StepType.CUSTOMER_INFORMATION, validCustomerInformation());
        }

        @Test
        @DisplayName("refuses a missing name, and names the field")
        void refusesAMissingName() {
            String withoutName = validCustomerInformation().replace("\"fullName\"", "\"unused\"");
            assertRefused(StepType.CUSTOMER_INFORMATION, withoutName, "fullName");
        }

        @Test
        @DisplayName("refuses a date of birth that is not a date")
        void refusesAnUnparseableDate() {
            String badDate = validCustomerInformation().replace("1994-03-17", "17th March");
            assertRefused(StepType.CUSTOMER_INFORMATION, badDate, "dateOfBirth");
        }

        @Test
        @DisplayName("refuses a gender that is not one of the three")
        void refusesAnUnknownGender() {
            String badGender = validCustomerInformation().replace("\"FEMALE\"", "\"ROBOT\"");
            assertRefused(StepType.CUSTOMER_INFORMATION, badGender, "gender");
        }

        @Test
        @DisplayName("refuses an income that is not a number")
        void refusesANonNumericIncome() {
            String badIncome = validCustomerInformation().replace("45000", "\"lots\"");
            assertRefused(StepType.CUSTOMER_INFORMATION, badIncome, "monthlyIncome");
        }

        @Test
        @DisplayName("refuses an income above the ceiling")
        void refusesAnAbsurdIncome() {
            String hugeIncome = validCustomerInformation().replace("45000", "999999999999");
            assertRefused(StepType.CUSTOMER_INFORMATION, hugeIncome, "monthlyIncome");
        }

        // ---------------------------------------------------------------------
        //  THE INCOME AS A DROPDOWN
        // ---------------------------------------------------------------------

        @Nested
        @DisplayName("the income, when the tenant publishes income bands")
        class TheIncomeAsADropdown {

            /**
             * A step configuration that offers the tenant's income bands.
             *
             * <p><strong>THE SHAPE IS THE ONE THE ENGINE WRITES.</strong> The options
             * are put on the step under the options key, keyed by the factor, and each
             * option carries the bank's own code as its id — the code is what the
             * customer sends back.
             *
             * @return the configuration
             */
            private Map<String, Object> incomeBands() {
                Map<String, Object> option = new HashMap<>();
                option.put("id", "BETWEEN_25K_50K");
                option.put("label", "25,000 to 50,000");
                Map<String, List<Map<String, Object>>> byFactor = new HashMap<>();
                byFactor.put("INCOME", List.of(option));
                Map<String, Object> config = new HashMap<>();
                config.put("options", byFactor);
                return config;
            }

            @Test
            @DisplayName("accepts the income band's own code, and does not call it a number")
            void acceptsTheIncomeBandsOwnCode() {
                String coded = validCustomerInformation()
                        .replace("\"monthlyIncome\": 45000", "\"monthlyIncome\": \"BETWEEN_25K_50K\"");

                assertThatCode(() -> validator.validate(
                        StepType.CUSTOMER_INFORMATION, coded, incomeBands()))
                        .doesNotThrowAnyException();
            }

            @Test
            @DisplayName("refuses an income that is not one of the tenant's bands")
            void refusesAnIncomeThatIsNotOneOfTheBands() {
                String invented = validCustomerInformation()
                        .replace("\"monthlyIncome\": 45000", "\"monthlyIncome\": \"BETWEEN_25K_50K\"");

                Map<String, String> errors = errorsFor(StepType.CUSTOMER_INFORMATION, invented,
                        Map.of("options", Map.of("INCOME", List.of(Map.of(
                                "id", "BELOW_25K", "label", "Below 25,000")))));

                assertThat(errors).containsKey("monthlyIncome");
            }

            @Test
            @DisplayName("still refuses a missing income when the tenant publishes bands")
            void stillRefusesAMissingIncome() {
                String missing = validCustomerInformation()
                        .replace("\"monthlyIncome\": 45000,", "");

                Map<String, String> errors = errorsFor(StepType.CUSTOMER_INFORMATION, missing,
                        incomeBands());

                assertThat(errors).containsKey("monthlyIncome");
            }
        }

        @Test
        @DisplayName("leaves the permanent address empty when it is the present one")
        void acceptsAnEmptyPermanentAddressWhenTheCustomerSaysSo() {
            // THE CUSTOMER'S OWN WORD FOR IT IS THE "SAME AS PRESENT" BOX. The platform
            // does not make the customer type the same address twice to say so.
            String same = """
                    {
                      "fullName": "Ayesha Rahman",
                      "fatherName": "Karim",
                      "motherName": "Nasima",
                      "dateOfBirth": "1994-03-17",
                      "gender": "FEMALE",
                      "profession": "Teacher",
                      "monthlyIncome": 45000,
                      "sourceOfFunds": "Salary",
                      "presentAddress": "Dhaka",
                      "sameAsPresent": "true"
                    }
                    """;
            assertAccepted(StepType.CUSTOMER_INFORMATION, same);
        }

        @Test
        @DisplayName("still refuses a missing permanent address when the customer did not say so")
        void refusesAMissingPermanentAddress() {
            String withoutEither = """
                    {
                      "fullName": "Ayesha Rahman",
                      "fatherName": "Karim",
                      "motherName": "Nasima",
                      "dateOfBirth": "1994-03-17",
                      "gender": "FEMALE",
                      "profession": "Teacher",
                      "monthlyIncome": 45000,
                      "sourceOfFunds": "Salary",
                      "presentAddress": "Dhaka"
                    }
                    """;
            assertRefused(StepType.CUSTOMER_INFORMATION, withoutEither, "permanentAddress");
        }

        @Test
        @DisplayName("leaves the spouse and the email out")
        void acceptsNoSpouseAndNoEmail() {
            // NOT EVERY CUSTOMER IS MARRIED, AND THE PHONE IS THE VERIFIED CONTACT.
            String minimal = """
                    {
                      "fullName": "Ayesha Rahman",
                      "fatherName": "Karim",
                      "motherName": "Nasima",
                      "dateOfBirth": "1994-03-17",
                      "gender": "FEMALE",
                      "profession": "Teacher",
                      "monthlyIncome": 45000,
                      "sourceOfFunds": "Salary",
                      "presentAddress": "Dhaka",
                      "permanentAddress": "Dhaka"
                    }
                    """;
            assertAccepted(StepType.CUSTOMER_INFORMATION, minimal);
        }

        @Test
        @DisplayName("refuses an email that is not an email")
        void refusesAMalformedEmail() {
            String badEmail = """
                    {
                      "fullName": "Ayesha Rahman",
                      "fatherName": "Karim",
                      "motherName": "Nasima",
                      "dateOfBirth": "1994-03-17",
                      "gender": "FEMALE",
                      "profession": "Teacher",
                      "monthlyIncome": 45000,
                      "sourceOfFunds": "Salary",
                      "presentAddress": "Dhaka",
                      "permanentAddress": "Dhaka",
                      "email": "not-an-email"
                    }
                    """;
            assertRefused(StepType.CUSTOMER_INFORMATION, badEmail, "email");
        }

        @Test
        @DisplayName("names EVERY wrong field at once")
        void namesEveryWrongField() {
            // A customer fixing three fields should not have to submit three times to find
            // the third.
            Map<String, String> errors = errorsFor(StepType.CUSTOMER_INFORMATION, """
                    {
                      "fullName": "",
                      "dateOfBirth": "not-a-date",
                      "gender": "ROBOT"
                    }
                    """, Map.of());

            assertThat(errors).containsKeys("fullName", "dateOfBirth", "gender");
        }

        @Test
        @DisplayName("does not repeat the customer's value in the refusal")
        void doesNotRepeatTheValue() {
            String badEmail = """
                    {
                      "fullName": "Ayesha Rahman",
                      "fatherName": "Karim",
                      "motherName": "Nasima",
                      "dateOfBirth": "1994-03-17",
                      "profession": "Teacher",
                      "monthlyIncome": 45000,
                      "sourceOfFunds": "Salary",
                      "presentAddress": "Dhaka",
                      "permanentAddress": "Dhaka",
                      "email": "secret-value@@example.com"
                    }
                    """;
            Map<String, String> errors = errorsFor(StepType.CUSTOMER_INFORMATION, badEmail,
                    Map.of());

            // THE EMAIL IS THE WRONG ONE HERE, AND ITS VALUE MUST NOT BE IN THE MESSAGE.
            assertThat(errors).containsKey("email");
            assertThat(errors.get("email")).doesNotContain("secret-value");
        }
    }

    // ---------------------------------------------------------------------
    //  ACCOUNT_TYPE
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the account type")
    class AccountType {

        @Test
        @DisplayName("accepts each of the platform's five types")
        void acceptsEachPlatformType() {
            for (String type : List.of("SAVINGS", "CURRENT", "STUDENT", "FIXED_DEPOSIT", "DPS")) {
                assertAccepted(StepType.ACCOUNT_TYPE, "{\"accountType\": \"" + type + "\"}");
            }
        }

        @Test
        @DisplayName("refuses a type the platform does not know")
        void refusesAnUnknownType() {
            assertRefused(StepType.ACCOUNT_TYPE, "{\"accountType\": \"CRYPTO\"}", "accountType");
        }

        @Test
        @DisplayName("refuses a missing type")
        void refusesAMissingType() {
            assertRefused(StepType.ACCOUNT_TYPE, "{}", "accountType");
        }

        @Test
        @DisplayName("accepts only the types the TENANT offers")
        void refusesATypeTheTenantDoesNotOffer() {
            // A BANK THAT OFFERS ONLY TWO MUST NOT HAVE A CUSTOMER ABLE TO PICK ONE OF
            // THE OTHER THREE.
            Map<String, Object> config = Map.of("accountTypes", List.of("SAVINGS", "CURRENT"));

            validator.validate(StepType.ACCOUNT_TYPE, "{\"accountType\": \"SAVINGS\"}", config);

            assertThatThrownBy(() -> validator.validate(StepType.ACCOUNT_TYPE,
                    "{\"accountType\": \"DPS\"}", config))
                    .isInstanceOf(Unprocessable.class);
        }
    }

    // ---------------------------------------------------------------------
    //  ACCOUNT_INFORMATION
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the account's money side")
    class AccountInformation {

        @Test
        @DisplayName("accepts a complete account")
        void acceptsACompleteAccount() {
            assertAccepted(StepType.ACCOUNT_INFORMATION, """
                    {
                      "currency": "BDT",
                      "initialDeposit": 5000,
                      "modeOfOperation": "SINGLE"
                    }
                    """);
        }

        @Test
        @DisplayName("leaves the currency out and takes the bank's")
        void acceptsAMissingCurrency() {
            assertAccepted(StepType.ACCOUNT_INFORMATION, """
                    {
                      "initialDeposit": 5000,
                      "modeOfOperation": "SINGLE"
                    }
                    """);
        }

        @Test
        @DisplayName("refuses a currency that is not a three-letter code")
        void refusesABadCurrency() {
            assertRefused(StepType.ACCOUNT_INFORMATION, "{\"currency\": \"TAKA\"}", "currency");
        }

        @Test
        @DisplayName("BREAK: refuses a currency the bank does not offer")
        void refusesACurrencyTheBankDoesNotOffer() {
            // THE OLD RULE ACCEPTED ANY THREE LETTERS, SO "XYZ" OPENED AN ACCOUNT IN A
            // CURRENCY THE DROPDOWN NEVER OFFERED. THE SERVER NOW ACCEPTS ONLY WHAT THE
            // BANK'S OWN LIST NAMES.
            assertRefused(StepType.ACCOUNT_INFORMATION,
                    "{\"currency\": \"XYZ\"}", "currency");
        }

        @Test
        @DisplayName("BREAK: accepts each currency the bank DOES offer")
        void acceptsEveryCurrencyTheBankOffers() {
            assertAccepted(StepType.ACCOUNT_INFORMATION, "{\"currency\": \"BDT\"}");
            assertAccepted(StepType.ACCOUNT_INFORMATION, "{\"currency\": \"USD\"}");
        }

        @Test
        @DisplayName("BREAK: accepts a currency the bank added beyond the platform's two")
        void acceptsABankAddedCurrency() {
            // A BANK THAT NAMES A THIRD CURRENCY GETS IT — BUT THE PLATFORM'S EUR, WHICH
            // WAS RETIRED, IS NOT ONE OF THEM.
            Map<String, Object> config = new java.util.LinkedHashMap<>();
            config.put(StepConfigCatalog.CURRENCIES_KEY, List.of("BDT", "USD", "GBP"));

            assertThatCode(() -> validator.validate(StepType.ACCOUNT_INFORMATION,
                    "{\"currency\": \"GBP\"}", config))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("BREAK: refuses the currency the platform retired")
        void refusesTheRetiredCurrency() {
            // EUR WAS IN THE BANK'S OLD LIST. THE CURRENCY LIST THE CUSTOMER WAS SHOWN
            // IS THE SAME LIST THE SERVER ACCEPTS, SO EUR IS REFUSED EVEN WHEN THE
            // STORED CONFIGURATION STILL NAMES IT.
            Map<String, Object> config = new java.util.LinkedHashMap<>();
            config.put(StepConfigCatalog.CURRENCIES_KEY, List.of("BDT", "USD", "EUR"));

            Map<String, String> errors = errorsFor(StepType.ACCOUNT_INFORMATION,
                    "{\"currency\": \"EUR\"}", config);

            assertThat(errors).containsKey("currency");
        }

        @Test
        @DisplayName("BREAK: the currencies the customer is shown are the ones accepted")
        void theShownCurrenciesAreTheAcceptedOnes() {
            // THE DROPDOWN AND THE CHECK READ ONE LIST. THE PLATFORM'S DEFAULT IS BDT AND
            // USD, IN THAT ORDER, WITH BDT THE SELECTED VALUE.
            Map<String, Object> config =
                    StepConfigCatalog.defaultConfig(StepType.ACCOUNT_INFORMATION);

            assertThat(config.get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD"));
            assertThat(config.get(StepConfigCatalog.CURRENCY_KEY)).isEqualTo("BDT");
        }

        @Test
        @DisplayName("refuses a deposit that is not a number")
        void refusesANonNumericDeposit() {
            assertRefused(StepType.ACCOUNT_INFORMATION,
                    "{\"initialDeposit\": \"five thousand\"}", "initialDeposit");
        }

        @Test
        @DisplayName("refuses a deposit above the ceiling")
        void refusesAnAbsurdDeposit() {
            assertRefused(StepType.ACCOUNT_INFORMATION,
                    "{\"initialDeposit\": 99999999}", "initialDeposit");
        }

        @Test
        @DisplayName("accepts a deposit of nothing")
        void acceptsAZeroDeposit() {
            // A STUDENT ACCOUNT MAY BE OPENED WITH NOTHING IN IT.
            assertAccepted(StepType.ACCOUNT_INFORMATION, "{\"initialDeposit\": 0}");
        }

        @Test
        @DisplayName("refuses a mode of operation that is neither single nor joint")
        void refusesABadMode() {
            assertRefused(StepType.ACCOUNT_INFORMATION,
                    "{\"modeOfOperation\": \"ANY\"}", "modeOfOperation");
        }

        @Test
        @DisplayName("does not validate the questions the step no longer asks")
        void doesNotValidateTheRemovedQuestions() {
            // THE STATEMENT PREFERENCE AND THE SMS ALERT ARE NOT ASKED ANY MORE.
            //
            // <p><strong>THE PLATFORM DOES NOT VALIDATE THEM.</strong> The step does not
            // pose the questions, so a submission carrying them is carrying an answer the
            // customer was never asked to give — and refusing a payload for a question
            // the platform no longer poses would be refusing the platform's own customer.
            //
            // <p><strong>AND THE OLD ANSWERS STILL LOAD.</strong> An application answered
            // before the removal still carries both values, and the dashboard still shows
            // them — that is the bank's record of what the customer said then. Nothing is
            // deleted and nothing is rewritten, so a payload carrying them is ACCEPTED
            // rather than refused.
            assertAccepted(StepType.ACCOUNT_INFORMATION,
                    "{\"statementPreference\": \"EMAIL\", \"smsAlert\": \"maybe\"}");
        }
    }

    // ---------------------------------------------------------------------
    //  NOMINEE_INFORMATION
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the nominations")
    class NomineeInformation {

        @Test
        @DisplayName("accepts one nominee with the whole balance")
        void acceptsOneNomineeWithEverything() {
            assertAccepted(StepType.NOMINEE_INFORMATION, nominees(validNominee("100")));
        }

        @Test
        @DisplayName("accepts two nominees whose shares total one hundred")
        void acceptsTwoNomineesThatTotalOneHundred() {
            assertAccepted(StepType.NOMINEE_INFORMATION,
                    nominees(validNominee("60") + ", " + validNominee("40")));
        }

        @Test
        @DisplayName("refuses shares that do not total one hundred")
        void refusesSharesThatDoNotTotalOneHundred() {
            // A NOMINATION THAT ACCOUNTS FOR NINETY PER CENT LEAVES THE BANK WITH A GAP
            // IT CANNOT PAY OUT ON.
            assertRefused(StepType.NOMINEE_INFORMATION,
                    nominees(validNominee("60") + ", " + validNominee("30")), "nominees");
        }

        @Test
        @DisplayName("names the total it came to")
        void namesTheTotalItCameTo() {
            Map<String, String> errors = errorsFor(StepType.NOMINEE_INFORMATION,
                    nominees(validNominee("60") + ", " + validNominee("30")), Map.of());

            assertThat(errors.get("nominees")).contains("90");
        }

        @Test
        @DisplayName("refuses shares above one hundred")
        void refusesSharesAboveOneHundred() {
            assertRefused(StepType.NOMINEE_INFORMATION,
                    nominees(validNominee("120")), "nominees[0].sharePercentage");
        }

        @Test
        @DisplayName("refuses a share that is not a whole percent")
        void refusesAFractionalShare() {
            assertRefused(StepType.NOMINEE_INFORMATION,
                    nominees(validNominee("99.5")), "nominees[0].sharePercentage");
        }

        @Test
        @DisplayName("refuses an empty list")
        void refusesAnEmptyList() {
            assertRefused(StepType.NOMINEE_INFORMATION, nominees(""), "nominees");
        }

        @Test
        @DisplayName("refuses a missing nomination")
        void refusesAMissingNomination() {
            assertRefused(StepType.NOMINEE_INFORMATION, "{}", "nominees");
        }

        @Test
        @DisplayName("requires a guardian for a nominee under eighteen")
        void requiresAGuardianForAMinor() {
            // A MINOR CANNOT HOLD A NOMINATION IN THEIR OWN RIGHT.
            String minor = """
                    {
                      "fullName": "Karim Rahman",
                      "relationship": "Son",
                      "dateOfBirth": "2015-01-01",
                      "nidOrBirthCertificateNo": "1234567891",
                      "address": "Dhaka",
                      "sharePercentage": 100
                    }
                    """;

            Map<String, String> errors = errorsFor(StepType.NOMINEE_INFORMATION,
                    nominees(minor), Map.of());
            assertThat(errors).containsKey("nominees[0].guardianName");
            assertThat(errors).containsKey("nominees[0].guardianRelationship");
        }

        @Test
        @DisplayName("accepts a minor with a guardian named")
        void acceptsAMinorWithAGuardian() {
            String minor = """
                    {
                      "fullName": "Karim Rahman",
                      "relationship": "Son",
                      "dateOfBirth": "2015-01-01",
                      "nidOrBirthCertificateNo": "1234567891",
                      "address": "Dhaka",
                      "sharePercentage": 100,
                      "guardianName": "Ayesha Rahman",
                      "guardianRelationship": "Mother"
                    }
                    """;

            assertAccepted(StepType.NOMINEE_INFORMATION, nominees(minor));
        }

        @Test
        @DisplayName("does not repeat the nominee's NID number in the refusal")
        void doesNotRepeatTheNidNumber() {
            String badNid = """
                    {
                      "fullName": "Karim Rahman",
                      "relationship": "Father",
                      "dateOfBirth": "1960-01-01",
                      "nidOrBirthCertificateNo": "12",
                      "address": "Dhaka",
                      "sharePercentage": 100
                    }
                    """;

            Map<String, String> errors = errorsFor(StepType.NOMINEE_INFORMATION,
                    nominees(badNid), Map.of());

            assertThat(errors).containsKey("nominees[0].nidOrBirthCertificateNo");
            // THE VALUE MUST NOT APPEAR — THE MESSAGE NAMES THE FIELD, NOT THE NUMBER.
            assertThat(String.join(" ", errors.values())).doesNotContain("\"12\"");
        }
    }

    // ---------------------------------------------------------------------
    //  SERVICE_ENROLLMENT
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the three services")
    class ServiceEnrollment {

        @Test
        @DisplayName("accepts the three services, each answered either way")
        void acceptsAFullSet() {
            assertAccepted(StepType.SERVICE_ENROLLMENT, """
                    {
                      "internetBanking": true,
                      "debitCard": true,
                      "cheque": false
                    }
                    """);
        }

        @Test
        @DisplayName("refuses a service that was not answered either way")
        void refusesAnUnansweredService() {
            // A SERVICE THAT IS NEITHER YES NOR NO IS NOT AN ANSWER — AND THE MISSING
            // SERVICE IS NAMED, NOT THE WHOLE STEP.
            Map<String, String> errors = errorsFor(StepType.SERVICE_ENROLLMENT, """
                    {
                      "internetBanking": true,
                      "debitCard": true
                    }
                    """, Map.of());

            assertThat(errors).containsKey("cheque");
        }

        @Test
        @DisplayName("refuses a service that is neither yes nor no")
        void refusesANonBooleanService() {
            assertRefused(StepType.SERVICE_ENROLLMENT, """
                    {
                      "internetBanking": "yes please",
                      "debitCard": true,
                      "cheque": false
                    }
                    """, "internetBanking");
        }

        @Test
        @DisplayName("does NOT validate the removed questions")
        void doesNotValidateTheRemovedQuestions() {
            // THE REMOVED QUESTIONS ARE NOT REFUSED — THEY ARE IGNORED. AN APPLICATION
            // ANSWERED BEFORE THE REMOVAL CARRIES THEM, AND THE PLATFORM MUST NOT
            // REFUSE A CUSTOMER'S OWN EARLIER ANSWERS.
            assertAccepted(StepType.SERVICE_ENROLLMENT, """
                    {
                      "internetBanking": true,
                      "debitCard": true,
                      "cheque": false,
                      "mobileBanking": true,
                      "smsBanking": false,
                      "eStatement": true,
                      "termsAccepted": true
                    }
                    """);
        }

        @Test
        @DisplayName("BREAK: the step asks for exactly three services")
        void theStepAsksForExactlyThreeServices() {
            // THE PLATFORM'S THREE — NOTHING MORE, NOTHING LESS. A FOURTH QUESTION ON THE
            // SCREEN THAT THE SERVER DOES NOT ASK FOR IS A QUESTION THE CUSTOMER CANNOT
            // ANSWER CORRECTLY, AND A MISSING QUESTION THE SERVER DEMANDS IS A DEAD END.
            List<String> names = new ArrayList<>();
            Object raw = StepConfigCatalog
                    .defaultConfig(StepType.SERVICE_ENROLLMENT)
                    .get(StepConfigCatalog.SERVICES_KEY);
            assertThat(raw).isInstanceOf(List.class);
            for (Object entry : (List<?>) raw) {
                assertThat(entry).isInstanceOf(Map.class);
                names.add(String.valueOf(((Map<?, ?>) entry).get("name")));
            }

            assertThat(names).containsExactly("internetBanking", "debitCard", "cheque");
        }

        @Test
        @DisplayName("BREAK: a missing answer names the QUESTION, not the field key")
        void aMissingAnswerNamesTheQuestionNotTheFieldKey() {
            // THE CUSTOMER READS A QUESTION. "cheque" IS THE PLATFORM'S OWN KEY — THE
            // PLUMBING. THE REFUSAL NAMES THE QUESTION BY ITS LABEL AND THE DETAILS
            // STILL CARRY THE KEY, SO THE FORM KNOWS WHICH CONTROL TO PUT IT UNDER.
            Unprocessable refusal = org.junit.jupiter.api.Assertions.assertThrows(
                    Unprocessable.class,
                    () -> validator.validate(StepType.SERVICE_ENROLLMENT,
                            "{\"internetBanking\": true, \"debitCard\": true}",
                            StepConfigCatalog.defaultConfig(StepType.SERVICE_ENROLLMENT)));

            assertThat(refusal.getMessage()).contains("চেক");
            assertThat(refusal.getMessage()).doesNotContain("cheque");

            @SuppressWarnings("unchecked")
            Map<String, String> fields =
                    (Map<String, String>) refusal.getDetails().get("fields");
            assertThat(fields).containsKey("cheque");
        }

        @Test
        @DisplayName("BREAK: an unanswered question gets a field-level error")
        void anUnansweredQuestionGetsAFieldLevelError() {
            Map<String, String> errors = errorsFor(StepType.SERVICE_ENROLLMENT,
                    "{\"internetBanking\": true, \"debitCard\": true}",
                    StepConfigCatalog.defaultConfig(StepType.SERVICE_ENROLLMENT));

            assertThat(errors).containsKey("cheque");
            assertThat(errors.get("cheque")).isNotBlank();
        }

        @Test
        @DisplayName("BREAK: all three answered succeeds")
        void allThreeAnsweredSucceeds() {
            assertAccepted(StepType.SERVICE_ENROLLMENT, """
                    {
                      "internetBanking": true,
                      "debitCard": false,
                      "cheque": true
                    }
                    """);
        }
    }

    // ---------------------------------------------------------------------
    //  BRANCH_DETAILS
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the branch the customer chose")
    class BranchDetails {

        /**
         * A step configuration that offers two open branches.
         *
         * <p><strong>THE TWO BRANCHES NAME A PLACE.</strong> The customer's cascade offers
         * the branches of the thana they chose, so an offered branch is a branch that
         * names a district and a thana. A branch with no place is a LEGACY one — it is
         * in the bank's list but in no cascade, and the customer cannot have chosen it.
         *
         * @return the configuration
         */
        private Map<String, Object> offeringTwoBranches() {
            return Map.of("branches", List.of(
                    Map.of("id", "BRANCH-001", "name", "পল্টন শাখা",
                            "districtCode", "D01", "thanaCode", "D01-0561"),
                    Map.of("id", "BRANCH-002", "name", "চট্টগ্রাম সদর শাখা",
                            "districtCode", "D17", "thanaCode", "D17-0586")));
        }

        @Test
        @DisplayName("accepts a branch the bank currently takes applications at")
        void acceptsAnOfferedBranch() {
            assertThatCode(() -> validator.validate(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"BRANCH-001\"}", offeringTwoBranches()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("BREAK: refuses a branch the bank does NOT take applications at")
        void refusesABranchThatIsNotOffered() {
            // A CLOSED BRANCH, OR A BRANCH OF ANOTHER BANK. WITHOUT THIS THE CUSTOMER
            // COULD SUBMIT ANY STRING AND IT WOULD LAND IN branch_code.
            assertThatThrownBy(() -> validator.validate(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"BRANCH-999\"}", offeringTwoBranches()))
                    .isInstanceOf(Unprocessable.class);
        }

        @Test
        @DisplayName("BREAK: refuses a payload with NO branch at all")
        void refusesAMissingBranch() {
            Map<String, String> errors = errorsFor(StepType.BRANCH_DETAILS, "{}",
                    offeringTwoBranches());

            assertThat(errors).containsKey("branchId");
        }

        @Test
        @DisplayName("BREAK: refuses a BLANK branch")
        void refusesABlankBranch() {
            Map<String, String> errors = errorsFor(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"   \"}", offeringTwoBranches());

            assertThat(errors).containsKey("branchId");
        }

        @Test
        @DisplayName("BREAK: accepts the branch under EITHER of the two names it may arrive as")
        void acceptsEitherName() {
            // THE CLIENT SENDS branchId; AN EARLIER DRAFT SENT branchCode. BOTH ARE THE
            // SAME FIELD, AND REFUSING ONE OF THEM WOULD BREAK A WORKING CLIENT.
            assertThatCode(() -> validator.validate(StepType.BRANCH_DETAILS,
                    "{\"branchCode\": \"BRANCH-002\"}", offeringTwoBranches()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("BREAK: refuses a LEGACY branch — one the customer was never offered")
        void refusesALegacyBranch() {
            // A BRANCH WITH NO THANa IS IN NO CASCADE. The customer's screen showed them a
            // district, then a thana, then the branches of that thana — and a legacy
            // branch is in none of them, so it was never on their screen.
            //
            // WITHOUT THIS THE CUSTOMER COULD FILE AN APPLICATION AT A BRANCH THEY WERE
            // NEVER SHOWN, AND A MAKER WOULD BE TOLD TO ROUTE IT THERE.
            Map<String, String> errors = errorsFor(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"BRANCH-003\"}",
                    Map.of("branches", List.of(
                            Map.of("id", "BRANCH-003", "name", "ঢাকা বিভাগীয় শাখা"),
                            Map.of("id", "BRANCH-001", "name", "পল্টন শাখা",
                                    "districtCode", "D01", "thanaCode", "D01-0561"))));

            assertThat(errors).containsKey("branchId");
        }

        @Test
        @DisplayName("BREAK: refuses a branch when EVERY branch of the bank is legacy")
        void refusesWhenEveryBranchIsLegacy() {
            // A BANK WITH ONLY LEGACY BRANCHES HAS A LIST, AND THE LIST IS EMPTY OF
            // PLACES. The customer was shown a cascade with no branch in it, so they
            // could not have chosen one — and any branch they send is one they were not
            // offered.
            //
            // "NO LIST, NO CHECK" IS FOR A LIST THAT COULD NOT BE READ. IT IS NOT FOR A
            // LIST THAT WAS READ AND HOLDS NOTHING THE CUSTOMER COULD CHOOSE.
            Map<String, String> errors = errorsFor(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"BRANCH-003\"}",
                    Map.of("branches", List.of(
                            Map.of("id", "BRANCH-003", "name", "ঢাকা বিভাগীয় শাখা"))));

            assertThat(errors).containsKey("branchId");
        }

        @Test
        @DisplayName("BREAK: refuses a district and thana that disagree with the branch")
        void refusesAMismatchedPlace() {
            // THE CUSTOMER NAMED A PLACE, AND IT IS NOT THE PLACE THE BRANCH IS IN.
            Map<String, String> errors = errorsFor(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"BRANCH-001\", \"districtCode\": \"D01\","
                            + " \"thanaCode\": \"D01-0005\"}",
                    offeringTwoBranches());

            assertThat(errors).containsKey("districtCode");
        }

        @Test
        @DisplayName("BREAK: a server that could not read the list does NOT refuse the customer")
        void aMissingListDoesNotRefuseTheCustomer() {
            // NO LIST, NO CHECK. IF THE LIST COULD NOT BE READ THE CUSTOMER MUST STILL BE
            // ABLE TO FINISH — A SERVER-SIDE READ FAILURE MUST NOT STRAND THEM.
            assertThatCode(() -> validator.validate(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"BRANCH-001\"}", Map.of()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("BREAK: a malformed list does not refuse the customer either")
        void aMalformedListDoesNotRefuseTheCustomer() {
            assertThatCode(() -> validator.validate(StepType.BRANCH_DETAILS,
                    "{\"branchId\": \"BRANCH-001\"}",
                    Map.of("branches", "not-a-list")))
                    .doesNotThrowAnyException();
        }
    }

    // ---------------------------------------------------------------------
    //  THE STEPS THIS CLASS DOES NOT KNOW
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("a step the validator does not know")
    class UnknownStep {

        @Test
        @DisplayName("is passed through untouched")
        void isPassedThrough() {
            // A VALIDATOR THAT REFUSED EVERY PAYLOAD IT DID NOT RECOGNISE WOULD BREAK THE
            // STEPS THAT WORK.
            assertThatCode(() -> validator.validate(StepType.PHONE_OTP,
                    "{\"code\": \"111111\"}", Map.of()))
                    .doesNotThrowAnyException();

            assertThatCode(() -> validator.validate(StepType.QUESTIONNAIRE,
                    "{\"answers\": {}}", Map.of()))
                    .doesNotThrowAnyException();
        }

        @Test
        @DisplayName("is not refused for carrying no recognised field")
        void doesNotRefuseAnEmptyPayload() {
            assertThatCode(() -> validator.validate(StepType.EMAIL_OTP, "{}", Map.of()))
                    .doesNotThrowAnyException();
        }
    }

    // ---------------------------------------------------------------------
    //  THE REFUSAL'S SHAPE
    // ---------------------------------------------------------------------

    @Test
    @DisplayName("the refusal carries the fields as a map and the names as a list")
    void theRefusalCarriesBothShapes() {
        // A FORM RENDERS FIELD BY FIELD, SO THE MAP IS THE SHAPE THAT MATTERS; THE LIST
        // IS WHAT THE MESSAGE IS BUILT FROM.
        Unprocessable refusal = org.junit.jupiter.api.Assertions.assertThrows(
                Unprocessable.class,
                () -> validator.validate(StepType.ACCOUNT_TYPE,
                        "{\"accountType\": \"CRYPTO\"}", Map.of()));

        Map<String, Object> details = refusal.getDetails();
        assertThat(details).containsKeys("fields", "invalidFields");

        @SuppressWarnings("unchecked")
        Map<String, String> fields = (Map<String, String>) details.get("fields");
        assertThat(fields).containsKey("accountType");

        @SuppressWarnings("unchecked")
        List<String> names = (List<String>) details.get("invalidFields");
        assertThat(names).containsExactly("accountType");
    }

    @Test
    @DisplayName("the refusal's code is the platform's step-payload code")
    void theRefusalCarriesThePlatformCode() {
        Unprocessable refusal = org.junit.jupiter.api.Assertions.assertThrows(
                Unprocessable.class,
                () -> validator.validate(StepType.ACCOUNT_TYPE,
                        "{\"accountType\": \"CRYPTO\"}", Map.of()));

        assertThat(refusal.getCode()).isEqualTo(StepPayloadValidator.STEP_PAYLOAD_INVALID);
    }

    @Test
    @DisplayName("the refusal's message names the field without repeating the value")
    void theMessageNamesTheFieldWithoutTheValue() {
        Unprocessable refusal = org.junit.jupiter.api.Assertions.assertThrows(
                Unprocessable.class,
                () -> validator.validate(StepType.ACCOUNT_TYPE,
                        "{\"accountType\": \"CRYPTO\"}", Map.of()));

        assertThat(refusal.getMessage()).contains("accountType");
        assertThat(refusal.getMessage()).doesNotContain("CRYPTO");
    }

    @Test
    @DisplayName("the message counts the wrong fields")
    void theMessageCountsTheWrongFields() {
        Unprocessable refusal = org.junit.jupiter.api.Assertions.assertThrows(
                Unprocessable.class,
                () -> validator.validate(StepType.SERVICE_ENROLLMENT,
                        "{\"internetBanking\": \"maybe\"}", new HashMap<>()));

        assertThat(refusal.getMessage()).contains("cheque");
    }
}
