package com.ekyc.api.session.step;

import com.ekyc.contracts.domain.StepType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * THE PLATFORM'S DEFAULT STEP CONFIGURATION — what a customer is asked on each step, and
 * what they may answer.
 *
 * <p><strong>WHY THIS LIST LIVES HERE AND NOT IN THE SEEDER ALONE.</strong> Three things
 * need it and they must not be allowed to disagree:
 *
 * <ul>
 *   <li>the payload the platform writes for a tenant that was onboarded without a journey
 *       — {@link com.ekyc.api.client.DefaultJourneySeeder};
 *   <li>the configuration a step is RENDERED with when the tenant's published version
 *       carries none — {@link StepEngine};
 *   <li>the set the server ACCEPTS — {@link StepPayloadValidator}.
 * </ul>
 *
 * <p>Two of the three are the same list read in the same process, and the third is the
 * same list read by a different one. A drift between them is a customer asked a question
 * whose answers the server refuses, or a step whose options never appeared at all — which
 * is exactly the defect this class exists to end.
 *
 * <p><strong>AND THE DEFECT IT ENDED WAS REAL, AND IT WAS THREE STEPS WIDE.</strong> The
 * seeder wrote a {@code stepConfig} for two steps only — the branch step's mode and the
 * account types. So a tenant onboarded through the platform's own default journey got a
 * {@code CUSTOMER_INFORMATION} step with no field list (the page rendered its title and
 * its sentence and NO inputs), an {@code ACCOUNT_INFORMATION} step with no currency list
 * (a dropdown that opened onto nothing), and a {@code SERVICE_ENROLLMENT} step with no
 * service list (no radios, so the customer could not answer, and the server refused with
 * three raw field names).
 *
 * <p>So the default is here, in full, and the seeder writes ALL of it. And because a
 * published version is a record of what a customer was verified under, it is never
 * rewritten in place — the renderer falls back to this catalog for a step the tenant's
 * version says nothing about, and the tenant's own configuration always wins over it.
 *
 * <p><strong>THE LABELS ARE IN BOTH LANGUAGES, THE WAY THE PLATFORM WRITES THEM.</strong>
 * {@code label} is the Bangla label and {@code labelEn} the English one. A reader that
 * always prefers {@code label} shows an English customer "সঞ্চয়" — and a customer who
 * cannot read the question cannot answer it.
 *
 * <p><strong>AND THE CUSTOMER NEVER SEES A POINT.</strong> The three customer-answered
 * risk factors are dropdowns, and their options carry a code and a label and NOTHING
 * ELSE. The points live on the matrix, and a dropdown that read "Salaried — 1 point"
 * would tell the customer how to game the bank's scoring.
 */
public final class StepConfigCatalog {

    /**
     * The key a step's field list is written under.
     */
    public static final String FIELDS_KEY = "fields";

    /**
     * The key a step's choice list is written under.
     */
    public static final String OPTIONS_KEY = "options";

    /**
     * The key the risk option lists are written under.
     */
    public static final String RISK_OPTIONS_KEY = "options";

    /**
     * The key the services list is written under.
     */
    public static final String SERVICES_KEY = "services";

    /**
     * The key the currency list is written under.
     */
    public static final String CURRENCIES_KEY = "currencies";

    /**
     * The key the currency the account is opened in is written under.
     */
    public static final String CURRENCY_KEY = "currency";

    /**
     * THE PLATFORM'S CURRENCIES, IN THE ORDER THEY ARE OFFERED.
     *
     * <p><strong>BDT FIRST, BDT THE DEFAULT.</strong> A Bangladesh bank opens its accounts
     * in taka, and the first option is the one a customer who does not read the list
     * would get — so the first option has to be the right one. USD is second, because a
     * remittance account is opened in dollars often enough to be worth offering.
     *
     * <p><strong>AND THE LIST LIVES IN ONE PLACE.</strong> The dropdown the customer is
     * offered, the set the server accepts and the payload written at onboarding are all
     * this one list — so a currency cannot be offered and then refused.
     */
    public static final List<String> DEFAULT_CURRENCIES = List.of("BDT", "USD");

    /**
     * The currency an account is opened in when the bank names none.
     */
    public static final String DEFAULT_CURRENCY = "BDT";

    /**
     * THE THREE SERVICES THE CUSTOMER IS ASKED ABOUT.
     *
     * <p><strong>EXACTLY THREE, AND EACH ONE ANSWERED EITHER WAY.</strong> Internet
     * banking, a debit card and a cheque. A customer may want internet banking but not a
     * debit card, so each is a yes or a no rather than a box that may be left empty — and
     * each is required, because a service the platform does not know about is a service
     * the bank cannot reach the customer through.
     *
     * <p><strong>AND THERE ARE NO TERMS.</strong> The terms checkbox was removed from the
     * step, so it is not configured, not asked and not mentioned.
     */
    public static final List<String> DEFAULT_SERVICE_NAMES = List.of(
            "internetBanking",
            "debitCard",
            "cheque");

    /**
     * The names of the fields the account-information step asks for.
     */
    public static final List<String> ACCOUNT_INFORMATION_FIELD_NAMES = List.of(
            "currency",
            "initialDeposit",
            "modeOfOperation");

    /**
     * THE SERVICES THAT WERE REMOVED FROM THE SERVICE-ENROLLMENT STEP.
     *
     * <p><strong>THEY ARE NOT ASKED, AND THEY ARE NOT ACCEPTED.</strong> Mobile banking,
     * SMS banking and e-statement were taken off the step, and the terms checkbox with
     * them. A customer whose journey started before the removal still has a saved answer
     * carrying them — and that answer must stay on the record — but the step must not
     * ask the question again, and the submission must not carry the value forward.
     *
     * <p>So the retired names are KNOWN here, and a configuration that still carries one
     * is repaired rather than shown.
     */
    public static final List<String> RETIRED_SERVICE_NAMES = List.of(
            "mobileBanking",
            "smsBanking",
            "eStatement",
            "termsAccepted");

    /**
     * THE CURRENCIES THAT ARE NO LONGER OFFERED.
     *
     * <p><strong>A CURRENCY THE PLATFORM NO LONGER OFFERS MUST NOT BE OFFERED OR
     * ACCEPTED.</strong> The platform's list is BDT and USD. A configuration written
     * before that was settled still names EUR, and a customer offered EUR would be
     * refused for it by the server — a currency the bank never actually offers.
     */
    public static final List<String> RETIRED_CURRENCIES = List.of("EUR");

    private StepConfigCatalog() {
    }

    /**
     * Reconciles a tenant's stored step configuration with the platform's current one.
     *
     * <p><strong>WHY A STORED CONFIGURATION NEEDS REPAIRING AND NOT JUST FALLING BACK.</strong>
     * The tenant's own configuration always wins over the platform's default — that is
     * what "the bank configured it" means. But some of what an OLD configuration holds is
     * no longer a choice the platform offers at all: the service-enrollment step once
     * asked about mobile banking, SMS banking and e-statements, and it once carried a
     * terms checkbox. A tenant whose configuration was written then and never rewritten
     * would be shown five questions — three of them retired — while the server demands
     * exactly three, and the customer who answered all five would still be refused.
     *
     * <p>So the RETIRED names are removed and the platform's own list stands. This is not
     * the bank losing its say: the bank may still configure its own labels, its own
     * field list and its own currency list — it just cannot offer a service the
     * platform has stopped asking about.
     *
     * @param stepType the step
     * @param config   the configuration as it is stored
     * @return the configuration, repaired
     */
    public static Map<String, Object> reconcile(StepType stepType, Map<String, Object> config) {
        if (stepType == null) {
            return config == null ? Map.of() : config;
        }

        Map<String, Object> result = new LinkedHashMap<>(config == null ? Map.of() : config);

        if (stepType == StepType.SERVICE_ENROLLMENT) {
            result.put(SERVICES_KEY, platformServicesWithTenantLabels(config == null
                    ? null : config.get(SERVICES_KEY)));
        }

        if (stepType == StepType.ACCOUNT_INFORMATION) {
            result.put(CURRENCIES_KEY, reconciledCurrencies(config == null
                    ? null : config.get(CURRENCIES_KEY)));
        }

        if (stepType == StepType.CUSTOMER_INFORMATION) {
            result.put(FIELDS_KEY, reconciledFields(config == null
                    ? null : config.get(FIELDS_KEY)));
        }

        return result;
    }

    /**
     * The services, in the platform's order, with the tenant's own labels where it
     * configured them.
     *
     * <p><strong>WHY THE PLATFORM'S THREE STAND BENEATH THE TENANT'S.</strong> A tenant
     * whose configuration was written before the retirement still names two of the
     * three services it asks about — the third was added later. A tenant that named
     * none of them names none at all. So the platform's three are the base, and the
     * tenant's own entries replace the base by NAME, keeping the tenant's label. A
     * service the tenant never heard of and the platform does not ask about is not
     * offered.
     *
     * @param raw the stored service list
     * @return the services, in the platform's order
     */
    public static List<Object> platformServicesWithTenantLabels(Object raw) {
        Map<String, Map<String, Object>> byName = new LinkedHashMap<>();

        for (Map<String, Object> service : defaultServicesList()) {
            byName.put(String.valueOf(service.get("name")), service);
        }

        if (raw instanceof List<?> stored) {
            for (Object entry : stored) {
                if (!(entry instanceof Map<?, ?> rawService)) {
                    continue;
                }
                Object name = rawService.get("name");
                if (!(name instanceof String serviceName)
                        || !DEFAULT_SERVICE_NAMES.contains(serviceName)) {
                    continue;
                }
                Map<String, Object> replacement = new LinkedHashMap<>();
                for (Map.Entry<?, ?> pair : rawService.entrySet()) {
                    replacement.put(String.valueOf(pair.getKey()), pair.getValue());
                }
                byName.put(serviceName, replacement);
            }
        }

        return new ArrayList<>(byName.values());
    }

    /**
     * The currency list, without the currencies the platform no longer offers.
     *
     * <p><strong>BDT FIRST, AND USD SECOND.</strong> The platform's list is BDT and USD,
     * in that order, and that is the order a tenant's list is put into as well — a
     * customer who does not read the list gets taka, which is the right answer for a
     * Bangladesh bank. A tenant's own currency beyond those two is kept, after them.
     *
     * @param raw the stored currency list
     * @return the currencies, in the platform's order
     */
    private static List<String> reconciledCurrencies(Object raw) {
        List<String> stored = new ArrayList<>();
        if (raw instanceof List<?> entries) {
            for (Object entry : entries) {
                if (entry instanceof String currency
                        && !RETIRED_CURRENCIES.contains(currency)
                        && !stored.contains(currency)) {
                    stored.add(currency);
                }
            }
        }

        List<String> result = new ArrayList<>();
        for (String currency : DEFAULT_CURRENCIES) {
            if (stored.contains(currency)) {
                result.add(currency);
            }
        }
        for (String currency : stored) {
            if (!result.contains(currency)) {
                result.add(currency);
            }
        }
        return result;
    }

    /**
     * The field list, without the retired questions.
     *
     * @param raw the stored field list
     * @return the fields, in the stored order
     */
    private static List<Object> reconciledFields(Object raw) {
        if (!(raw instanceof List<?> stored)) {
            return List.of();
        }

        List<Object> result = new ArrayList<>();
        for (Object entry : stored) {
            if (!(entry instanceof Map<?, ?> field)) {
                result.add(entry);
                continue;
            }
            Object name = field.get("name");
            if (name instanceof String fieldName
                    && RETIRED_SERVICE_NAMES.contains(fieldName)) {
                continue;
            }
            result.add(entry);
        }
        return result;
    }

    /**
     * The platform's default configuration for one step.
     *
     * <p><strong>THE STEPS THAT NEED NO CONFIGURATION ARE NOT IN HERE.</strong> The phone
     * step asks for a number and the code; the account-type step carries its types
     * separately, because the account-type catalogue owns them; and the nominee step's
     * numbers — the minimum and maximum number of nominees, the total share, the
     * guardian's age — are its own.
     *
     * @param stepType the step
     * @return the step's default configuration, or an empty map when it has none
     */
    public static Map<String, Object> defaultConfig(StepType stepType) {
        if (stepType == null) {
            return Map.of();
        }

        return switch (stepType) {
            case CUSTOMER_INFORMATION -> customerInformationConfig();
            case ACCOUNT_INFORMATION -> accountInformationConfig();
            case NOMINEE_INFORMATION -> nomineeInformationConfig();
            case SERVICE_ENROLLMENT -> serviceEnrollmentConfig();
            case NID_VERIFICATION -> nidVerificationConfig();
            case FACE_VERIFICATION -> faceVerificationConfig();
            default -> Map.of();
        };
    }

    /**
     * The customer-information step's default fields.
     *
     * <p><strong>THE THREE RISK FACTORS ARE FIELDS HERE, AND THEY CARRY NO OPTIONS.</strong>
     * Their options are the TENANT's, read live from the matrix when the step is
     * rendered, and the tenant's matrix always wins over the platform's default. A field
     * with no options at render time keeps the platform's default options, so a customer
     * is never shown an empty dropdown on a required question.
     *
     * @return the step's configuration
     */
    private static Map<String, Object> customerInformationConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put(FIELDS_KEY, List.of(
                field("fullName", "পূর্ণ নাম", "Full name", true, null, "fullName"),
                field("fatherName", "পিতার নাম", "Father's name", true, null, "fatherName"),
                field("motherName", "মাতার নাম", "Mother's name", true, null, "motherName"),
                field("spouseName", "স্বামী/স্ত্রীর নাম", "Spouse's name", false, null, null),
                field("dateOfBirth", "জন্ম তারিখ", "Date of birth", true, "DATE", "dateOfBirth"),
                field("gender", "লিঙ্গ", "Gender", true, "SINGLE_SELECT", null,
                        List.of(
                                option("MALE", "পুরুষ", "Male"),
                                option("FEMALE", "মহিলা", "Female"),
                                option("OTHER", "অন্যান্য", "Other"))),
                field("profession", "পেশা", "Profession", true, null, null),
                field("monthlyIncome", "মাসিক আয়", "Monthly income", true, null, null),
                field("sourceOfFunds", "আয়ের উৎস", "Source of funds", true, null, null),
                field("email", "ইমেইল", "Email", false, "EMAIL", null),
                field("presentAddress", "বর্তমান ঠিকানা", "Present address", true, null,
                        "presentAddress"),
                field("permanentAddress", "স্থায়ী ঠিকানা", "Permanent address", false, null, null),
                field("sameAsPresent", "স্থায়ী ঠিকানা বর্তমানের মতো",
                        "Permanent address is the same as the present address", false, "BOOLEAN",
                        null)));
        return config;
    }

    /**
     * The account-information step's default configuration.
     *
     * @return the step's configuration
     */
    private static Map<String, Object> accountInformationConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put(CURRENCY_KEY, DEFAULT_CURRENCY);
        config.put(CURRENCIES_KEY, DEFAULT_CURRENCIES);
        config.put("modeOfOperation", List.of("SINGLE", "JOINT"));
        config.put("maximumInitialDeposit", 10_000_000);
        return config;
    }

    /**
     * The nominee-information step's default configuration.
     *
     * @return the step's configuration
     */
    private static Map<String, Object> nomineeInformationConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("minimumNominees", 1);
        config.put("maximumNominees", 4);
        config.put("totalSharePercentage", 100);
        config.put("guardianAge", 18);
        config.put(FIELDS_KEY, List.of(
                field("fullName", "নাম", "Full name", true, null, null),
                field("relationship", "সম্পর্ক", "Relationship", true, null, null),
                field("dateOfBirth", "জন্ম তারিখ", "Date of birth", true, "DATE", null),
                field("nidOrBirthCertificateNo", "নিড বা জন্ম নিবন্ধন নম্বর",
                        "NID or birth certificate number", true, null, null),
                field("address", "ঠিকানা", "Address", true, null, null),
                field("sharePercentage", "শতাংশ", "Share percentage", true, "NUMBER", null),
                field("guardianName", "অভিভাবকের নাম", "Guardian's name", false, null, null),
                field("guardianRelationship", "অভিভাবকের সম্পর্ক",
                        "Guardian's relationship", false, null, null)));
        return config;
    }

    /**
     * The service-enrollment step's default configuration.
     *
     * @return the step's configuration
     */
    private static Map<String, Object> serviceEnrollmentConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put(SERVICES_KEY, defaultServicesList());
        return config;
    }

    /**
     * The platform's three services, as the configuration holds them.
     *
     * @return the services, in the order they are asked
     */
    private static List<Map<String, Object>> defaultServicesList() {
        return List.of(
                service("internetBanking", "ইন্টারনেট ব্যাংকিং", "Internet banking"),
                service("debitCard", "ডেবিট কার্ড", "Debit card"),
                service("cheque", "চেক", "Cheque"));
    }

    /**
     * The identity-document step's default configuration.
     *
     * @return the step's configuration
     */
    private static Map<String, Object> nidVerificationConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("documentTypes", List.of("NID"));
        config.put("acceptedFormats", List.of("image/jpeg", "image/png"));
        config.put("sides", List.of("FRONT", "BACK"));
        return config;
    }

    /**
     * The face-verification step's default configuration.
     *
     * @return the step's configuration
     */
    private static Map<String, Object> faceVerificationConfig() {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("acceptedFormats", List.of("image/jpeg", "image/png"));
        config.put("side", "SELFIE");
        return config;
    }

    /**
     * One field of a step.
     *
     * @param name          the field's name — the key in the submitted payload
     * @param label         the Bangla label
     * @param labelEn       the English label
     * @param required      whether the customer must fill it in
     * @param type          the control to render it as, or null for a text input
     * @param prefilledFrom the name of the NID result field it is prefilled from
     * @param options       the choices, for a select field
     * @return the field, as the configuration holds it
     */
    private static Map<String, Object> field(String name, String label, String labelEn,
            boolean required, String type, String prefilledFrom) {
        return field(name, label, labelEn, required, type, prefilledFrom, null);
    }

    /**
     * One field of a step, with its choices.
     *
     * @param name          the field's name — the key in the submitted payload
     * @param label         the Bangla label
     * @param labelEn       the English label
     * @param required      whether the customer must fill it in
     * @param type          the control to render it as, or null for a text input
     * @param prefilledFrom the name of the NID result field it is prefilled from
     * @param options       the choices, for a select field
     * @return the field, as the configuration holds it
     */
    private static Map<String, Object> field(String name, String label, String labelEn,
            boolean required, String type, String prefilledFrom, List<Map<String, Object>> options) {

        Map<String, Object> field = new LinkedHashMap<>();
        field.put("name", name);
        if (type != null) {
            field.put("type", type);
        }
        field.put("label", label);
        field.put("labelEn", labelEn);
        field.put("required", required);
        if (prefilledFrom != null) {
            field.put("prefilledFrom", prefilledFrom);
        }
        if (options != null) {
            field.put(OPTIONS_KEY, options);
        }
        return field;
    }

    /**
     * One choice of a select field.
     *
     * @param value   the value that is submitted
     * @param label   the Bangla label
     * @param labelEn the English label
     * @return the choice, as the configuration holds it
     */
    private static Map<String, Object> option(String value, String label, String labelEn) {
        Map<String, Object> option = new LinkedHashMap<>();
        option.put("value", value);
        option.put("label", label);
        option.put("labelEn", labelEn);
        return option;
    }

    /**
     * One service the customer is asked about.
     *
     * @param name    the service's name — the key in the submitted payload
     * @param label   the Bangla label
     * @param labelEn the English label
     * @return the service, as the configuration holds it
     */
    private static Map<String, Object> service(String name, String label, String labelEn) {
        Map<String, Object> service = new LinkedHashMap<>();
        service.put("name", name);
        service.put("label", label);
        service.put("labelEn", labelEn);
        return service;
    }

    /**
     * The service names in the platform's default configuration.
     *
     * @return the names, in the order they are asked
     */
    public static List<String> defaultServiceNames() {
        return new ArrayList<>(DEFAULT_SERVICE_NAMES);
    }
}
