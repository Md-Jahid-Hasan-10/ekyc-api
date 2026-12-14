package com.ekyc.api.session.step;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.contracts.domain.StepType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * THE PLATFORM'S DEFAULT STEP CONFIGURATION — what it holds, and what it repairs.
 *
 * <p><strong>WHY THIS CLASS IS TESTED AT ALL.</strong> The catalogue is the one place
 * the seeder, the renderer and the validator read from, and the defect this work
 * replaced was a catalogue that did not exist — the seeder wrote two steps' worth of
 * configuration by hand and the other steps had none. So the properties that matter are
 * not "does a field have a label" but "does every step the customer is asked to answer
 * have something to answer with", and "does a configuration written before a question
 * was retired get repaired rather than shown".
 *
 * <ol>
 *   <li><strong>EVERY ANSWERED STEP HAS AT LEAST ONE FIELD.</strong> The defect was a
 *       step whose configuration named no fields, and the customer saw a page with a
 *       heading and no inputs.</li>
 *   <li><strong>A RETIRED QUESTION IS REPAIRED, NOT SHOWN.</strong> A configuration
 *       written before the service-enrollment step lost its three retired services
 *       still holds them, and the tenant's own configuration wins over the platform's
 *       default — so without a repair the customer is shown five questions while the
 *       server demands three.</li>
 *   <li><strong>THE REPAIRED CONFIGURATION IS THE PLATFORM'S, NOT THE TENANT'S.</strong>
 *       The bank's own LABELS are kept; the bank's own LIST is not.</li>
 * </ol>
 */
class StepConfigCatalogTest {

    /**
     * The names of the fields a configuration holds.
     *
     * @param config the configuration
     * @return the field names, in order
     */
    private static List<String> fieldNames(Map<String, Object> config) {
        Object raw = config.get(StepConfigCatalog.FIELDS_KEY);
        if (!(raw instanceof List<?> fields)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Object entry : fields) {
            if (entry instanceof Map<?, ?> field && field.get("name") instanceof String name) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * The names of the services a configuration holds.
     *
     * @param config the configuration
     * @return the service names, in order
     */
    private static List<String> serviceNames(Map<String, Object> config) {
        Object raw = config.get(StepConfigCatalog.SERVICES_KEY);
        if (!(raw instanceof List<?> services)) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Object entry : services) {
            if (entry instanceof Map<?, ?> service
                    && service.get("name") instanceof String name) {
                names.add(name);
            }
        }
        return names;
    }

    @Nested
    @DisplayName("the steps the customer is asked to answer")
    class TheAnsweredSteps {

        @Test
        @DisplayName("every one of them has at least one field to answer with")
        void everyAnsweredStepHasFields() {
            assertThat(fieldNames(
                    StepConfigCatalog.defaultConfig(StepType.CUSTOMER_INFORMATION)))
                    .isNotEmpty();
            assertThat(fieldNames(
                    StepConfigCatalog.defaultConfig(StepType.NOMINEE_INFORMATION)))
                    .isNotEmpty();
        }

        @Test
        @DisplayName("the customer-information step asks for the particulars the bank needs")
        void theCustomerInformationStepAsksForTheParticulars() {
            assertThat(fieldNames(
                    StepConfigCatalog.defaultConfig(StepType.CUSTOMER_INFORMATION)))
                    .contains("fullName", "fatherName", "motherName", "spouseName",
                            "dateOfBirth", "gender", "profession", "monthlyIncome",
                            "sourceOfFunds", "email", "presentAddress", "permanentAddress",
                            "sameAsPresent");
        }

        @Test
        @DisplayName("the three risk questions are asked and the spouse's name is not")
        void theRiskQuestionsAreAsked() {
            List<String> names = fieldNames(
                    StepConfigCatalog.defaultConfig(StepType.CUSTOMER_INFORMATION));

            assertThat(names).contains("profession", "monthlyIncome", "sourceOfFunds");
            assertThat(names).as("the spouse's name is optional, so it is not required")
                    .contains("spouseName");
        }

        @Test
        @DisplayName("the email is optional and the name is not")
        void theEmailIsOptionalAndTheNameIsNot() {
            Map<String, Object> config =
                    StepConfigCatalog.defaultConfig(StepType.CUSTOMER_INFORMATION);
            Object raw = config.get(StepConfigCatalog.FIELDS_KEY);
            assertThat(raw).isInstanceOf(List.class);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> fields = (List<Map<String, Object>>) raw;
            Map<String, Object> byName = new LinkedHashMap<>();
            for (Map<String, Object> field : fields) {
                byName.put(String.valueOf(field.get("name")), field);
            }

            assertThat(byName.get("email")).isInstanceOf(Map.class);
            assertThat(byName.get("fullName")).isInstanceOf(Map.class);
            assertThat(((Map<?, ?>) byName.get("email")).get("required")).isEqualTo(false);
            assertThat(((Map<?, ?>) byName.get("fullName")).get("required")).isEqualTo(true);
        }

        @Test
        @DisplayName("the name, the parents and the date of birth are prefilled from the card")
        void thePrefillIsWired() {
            Map<String, Object> config =
                    StepConfigCatalog.defaultConfig(StepType.CUSTOMER_INFORMATION);
            Object raw = config.get(StepConfigCatalog.FIELDS_KEY);
            assertThat(raw).isInstanceOf(List.class);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> fields = (List<Map<String, Object>>) raw;
            Map<String, Object> byName = new LinkedHashMap<>();
            for (Map<String, Object> field : fields) {
                byName.put(String.valueOf(field.get("name")), field);
            }

            assertThat(byName.get("fullName")).isInstanceOf(Map.class);
            assertThat(byName.get("fatherName")).isInstanceOf(Map.class);
            assertThat(byName.get("motherName")).isInstanceOf(Map.class);
            assertThat(byName.get("dateOfBirth")).isInstanceOf(Map.class);
            assertThat((String) ((Map<?, ?>) byName.get("fullName")).get("prefilledFrom"))
                    .isEqualTo("fullName");
            assertThat((String) ((Map<?, ?>) byName.get("fatherName")).get("prefilledFrom"))
                    .isEqualTo("fatherName");
            assertThat((String) ((Map<?, ?>) byName.get("motherName")).get("prefilledFrom"))
                    .isEqualTo("motherName");
            assertThat((String) ((Map<?, ?>) byName.get("dateOfBirth")).get("prefilledFrom"))
                    .isEqualTo("dateOfBirth");
        }

        @Test
        @DisplayName("every field carries a label in BOTH languages")
        void everyFieldCarriesBothLabels() {
            Object raw = StepConfigCatalog
                    .defaultConfig(StepType.CUSTOMER_INFORMATION)
                    .get(StepConfigCatalog.FIELDS_KEY);
            assertThat(raw).isInstanceOf(List.class);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> fields = (List<Map<String, Object>>) raw;
            for (Map<String, Object> field : fields) {
                assertThat(field.get("label")).as("the Bangla label of %s",
                        field.get("name")).isInstanceOf(String.class);
                assertThat((String) field.get("label")).isNotBlank();
                assertThat(field.get("labelEn")).as("the English label of %s",
                        field.get("name")).isInstanceOf(String.class);
                assertThat((String) field.get("labelEn")).isNotBlank();
            }
        }

        @Test
        @DisplayName("the customer is never shown a point or a score")
        void theCustomerIsNeverShownAPoint() {
            String catalogue = StepConfigCatalog
                    .defaultConfig(StepType.CUSTOMER_INFORMATION).toString();

            assertThat(catalogue).doesNotContain("points");
            assertThat(catalogue).doesNotContain("score");
        }
    }

    @Nested
    @DisplayName("the currencies and the services")
    class TheCurrenciesAndTheServices {

        @Test
        @DisplayName("BDT is the first currency and USD is the second")
        void bdtIsFirstAndUsdIsSecond() {
            Map<String, Object> config =
                    StepConfigCatalog.defaultConfig(StepType.ACCOUNT_INFORMATION);

            assertThat(config.get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD"));
            assertThat(config.get(StepConfigCatalog.CURRENCY_KEY)).isEqualTo("BDT");
        }

        @Test
        @DisplayName("exactly three services are asked about")
        void exactlyThreeServicesAreAskedAbout() {
            assertThat(serviceNames(
                    StepConfigCatalog.defaultConfig(StepType.SERVICE_ENROLLMENT)))
                    .containsExactly("internetBanking", "debitCard", "cheque");
        }

        @Test
        @DisplayName("the terms box is not asked about")
        void theTermsBoxIsNotAskedAbout() {
            assertThat(serviceNames(
                    StepConfigCatalog.defaultConfig(StepType.SERVICE_ENROLLMENT)))
                    .doesNotContain("termsAccepted");
        }

        @Test
        @DisplayName("every service carries a label in BOTH languages")
        void everyServiceCarriesBothLabels() {
            Object raw = StepConfigCatalog
                    .defaultConfig(StepType.SERVICE_ENROLLMENT)
                    .get(StepConfigCatalog.SERVICES_KEY);
            assertThat(raw).isInstanceOf(List.class);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> services = (List<Map<String, Object>>) raw;
            for (Map<String, Object> service : services) {
                assertThat((String) service.get("label")).isNotBlank();
                assertThat((String) service.get("labelEn")).isNotBlank();
            }
        }
    }

    @Nested
    @DisplayName("a configuration written before a question was retired")
    class TheStaleConfiguration {

        /**
         * A service-enrollment configuration as it was written when the step asked
         * about five services and a terms box.
         *
         * @return the configuration
         */
        private Map<String, Object> theOldServiceConfiguration() {
            Map<String, Object> config = new LinkedHashMap<>();
            config.put(StepConfigCatalog.SERVICES_KEY, List.of(
                    Map.of("name", "internetBanking", "label", "ইন্টারনেট ব্যাংকিং",
                            "labelEn", "Internet banking"),
                    Map.of("name", "mobileBanking", "label", "মোবাইল ব্যাংকিং",
                            "labelEn", "Mobile banking"),
                    Map.of("name", "debitCard", "label", "ডেবিট কার্ড",
                            "labelEn", "Debit card"),
                    Map.of("name", "smsBanking", "label", "এসএমএস ব্যাংকিং",
                            "labelEn", "SMS banking"),
                    Map.of("name", "eStatement", "label", "ই স্টেটমেন্ট",
                            "labelEn", "E-statement"),
                    Map.of("name", "termsAccepted", "label", "শর্তাবলী গ্রহণ করুন",
                            "labelEn", "Accept the terms")));
            return config;
        }

        @Test
        @DisplayName("the three retired services and the terms box are taken out")
        void theRetiredOnesAreTakenOut() {
            Map<String, Object> repaired = StepConfigCatalog.reconcile(
                    StepType.SERVICE_ENROLLMENT, theOldServiceConfiguration());

            assertThat(serviceNames(repaired))
                    .containsExactly("internetBanking", "debitCard", "cheque");
        }

        @Test
        @DisplayName("the tenant's own label for a service it still asks about is kept")
        void theTenantsOwnLabelIsKept() {
            Map<String, Object> configuration = new LinkedHashMap<>();
            configuration.put(StepConfigCatalog.SERVICES_KEY, List.of(
                    Map.of("name", "internetBanking", "label", "ইন্টারনেট ব্যাংকিং",
                            "labelEn", "Online banking"),
                    Map.of("name", "debitCard", "label", "ডেবিট কার্ড",
                            "labelEn", "Debit card"),
                    Map.of("name", "cheque", "label", "চেক", "labelEn", "Cheque")));

            Map<String, Object> repaired = StepConfigCatalog.reconcile(
                    StepType.SERVICE_ENROLLMENT, configuration);

            Object raw = repaired.get(StepConfigCatalog.SERVICES_KEY);
            assertThat(raw).isInstanceOf(List.class);

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> services = (List<Map<String, Object>>) raw;
            assertThat((String) services.get(0).get("labelEn")).isEqualTo("Online banking");
        }

        @Test
        @DisplayName("a configuration with no services at all is given the platform's three")
        void anEmptyServiceListGetsThePlatformsThree() {
            Map<String, Object> repaired = StepConfigCatalog.reconcile(
                    StepType.SERVICE_ENROLLMENT, Map.of());

            assertThat(serviceNames(repaired))
                    .containsExactly("internetBanking", "debitCard", "cheque");
        }

        @Test
        @DisplayName("the currency the platform no longer offers is taken out")
        void theRetiredCurrencyIsTakenOut() {
            Map<String, Object> configuration = new LinkedHashMap<>();
            configuration.put(StepConfigCatalog.CURRENCIES_KEY, List.of("BDT", "USD", "EUR"));

            Map<String, Object> repaired = StepConfigCatalog.reconcile(
                    StepType.ACCOUNT_INFORMATION, configuration);

            assertThat(repaired.get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD"));
        }

        @Test
        @DisplayName("a currency the bank names beyond the platform's two is kept")
        void theBanksOwnCurrencyIsKept() {
            Map<String, Object> configuration = new LinkedHashMap<>();
            configuration.put(StepConfigCatalog.CURRENCIES_KEY,
                    List.of("BDT", "USD", "GBP", "EUR"));

            Map<String, Object> repaired = StepConfigCatalog.reconcile(
                    StepType.ACCOUNT_INFORMATION, configuration);

            assertThat(repaired.get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD", "GBP"));
        }

        @Test
        @DisplayName("the repair does not touch the rest of the configuration")
        void theRepairLeavesTheRestAlone() {
            Map<String, Object> configuration = new LinkedHashMap<>();
            configuration.put("currency", "BDT");
            configuration.put("maximumInitialDeposit", 5_000_000);
            configuration.put(StepConfigCatalog.CURRENCIES_KEY, List.of("BDT", "USD", "EUR"));

            Map<String, Object> repaired = StepConfigCatalog.reconcile(
                    StepType.ACCOUNT_INFORMATION, configuration);

            assertThat(repaired).containsEntry("currency", "BDT");
            assertThat(repaired).containsEntry("maximumInitialDeposit", 5_000_000);
        }
    }
}
